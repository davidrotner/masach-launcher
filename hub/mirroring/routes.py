"""Opt-in aiohttp control-plane endpoints for the 3.0 mirroring trial.

The default hub remains unchanged: nothing imports or calls
``install_mirroring_routes`` unless a caller opts in explicitly (for example a
test-only registration on an isolated loopback hub).  The installer reuses the
real hub browser cookie/session/grant checks and the real TV mTLS identity.  It
never accepts caller-supplied roles, owners, device identities, or a phone
claiming physical TV approval.

Only authorization control frames are accepted.  There is no media upload,
frame relay, capture, recording, persistence, or logging of session IDs,
credentials, frames, or request bodies.  The coordinator + strict ``wire.py``
adapter remain the source of truth for both-party consent, one-second probes,
the five-second stop, teardown, and no automatic restart.
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import math
import time
from dataclasses import dataclass
from typing import Any, Callable, Final

from aiohttp import web

from ..config import HubConfig
from ..util import ApiError, constant_time_equal, now_dt, parse_iso
from ..web import COOKIE_NAME, apply_security_headers, json_response, read_json
from .coordinator import (
    ApprovalRequiredError,
    ConcurrentSessionError,
    ConsentRequiredError,
    InvalidPartyError,
    InvalidSequenceError,
    InvalidStateError,
    MAX_RETAINED_SESSIONS,
    MirroringCoordinator,
    MirroringError,
    MirroringParty,
    PhysicalApprovalRequiredError,
    PolicyViolationError,
    RegistrationError,
    SessionAccessDeniedError,
    SessionState,
    StaleReplayError,
    TvApprovalSource,
)
from .wire import (
    MAX_WIRE_FRAME_BYTES,
    AuthenticatedMirroringPrincipal,
    MirroringWireServerAdapter,
    WireError,
    WireFormatError,
    decode_probe,
    encode_error,
)
from .signaling import (
    MAX_SIGNALING_JSON_BYTES,
    SIGNALING_PROTOCOL_VERSION,
    MirroringSignalingStore,
    SignalingFormatError,
    SignalingStateError,
    parse_signaling_json,
    validate_answer_request,
    validate_candidate_request,
    validate_offer_request,
)

MIRRORING_PROTOCOL_VERSION = "3.0"
MIRRORING_CONTROL_MAX_BYTES = 2048
MIRRORING_MONITOR_INTERVAL_SECONDS = 0.1
SIGNALING_BODY_MAX_BYTES = MAX_SIGNALING_JSON_BYTES
SIGNALING_CANDIDATE_BODY_MAX_BYTES = 4096
# Trial receiver SignalingPolicy.parseSessionList rejects lists over 64.
MAX_TV_SESSION_LIST: Final[int] = MAX_RETAINED_SESSIONS


@dataclass(frozen=True)
class _MirroringBinding:
    """Exact authenticated phone/room/TV binding for one coordinator session."""

    session_id: str
    owner_id: str
    room_id: str
    tv_device_id: str
    ios_device_id: str
    phone_token_hash: str
    phone_session_id: str
    phone_grant_id: str


class MirroringRouteService:
    """Route handlers plus per-install in-memory bindings and monitor."""

    def __init__(
        self,
        hub: Any,
        config: HubConfig,
        *,
        coordinator: MirroringCoordinator | None = None,
        clock: Callable[[], float] | None = None,
        monitor_interval_seconds: float = MIRRORING_MONITOR_INTERVAL_SECONDS,
    ) -> None:
        if coordinator is not None and clock is not None:
            raise ValueError("pass either coordinator or clock, not both")
        if coordinator is None:
            coordinator = MirroringCoordinator(clock=clock or time.monotonic)
        if not isinstance(coordinator, MirroringCoordinator):
            raise TypeError("coordinator must be a MirroringCoordinator")
        if (
            isinstance(monitor_interval_seconds, bool)
            or not isinstance(monitor_interval_seconds, (int, float))
            or not math.isfinite(monitor_interval_seconds)
            or not (0.0 < float(monitor_interval_seconds) <= 5.0)
        ):
            raise ValueError("monitor_interval_seconds must be in (0, 5]")
        self._hub = hub
        self._config = config
        self._coordinator = coordinator
        self._adapter = MirroringWireServerAdapter(coordinator)
        self._signaling = MirroringSignalingStore()
        self._monitor_interval_seconds = float(monitor_interval_seconds)
        self._bindings: dict[str, _MirroringBinding] = {}
        self._lock = asyncio.Lock()
        self._monitor_task: asyncio.Task[None] | None = None

    @property
    def coordinator(self) -> MirroringCoordinator:
        return self._coordinator

    @property
    def signaling(self) -> MirroringSignalingStore:
        return self._signaling

    # ------------------------------------------------------------------
    # Lifecycle monitor for logout/grant/device revocation
    # ------------------------------------------------------------------
    async def _on_startup(self, _app: web.Application) -> None:
        if self._monitor_task is None or self._monitor_task.done():
            self._monitor_task = asyncio.create_task(self._monitor_loop())

    async def _on_cleanup(self, _app: web.Application) -> None:
        task = self._monitor_task
        self._monitor_task = None
        if task is not None and not task.done():
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass
            except Exception:
                pass

    async def _monitor_loop(self) -> None:
        try:
            while True:
                async with self._lock:
                    try:
                        self._sync_locked()
                    except Exception:
                        pass
                await asyncio.sleep(self._monitor_interval_seconds)
        except asyncio.CancelledError:
            raise

    # ------------------------------------------------------------------
    # Authentication: real hub cookie/grant and real TV mTLS identity
    # ------------------------------------------------------------------
    def _check_transport(self, request: web.Request) -> None:
        # The real network middleware already enforces these; keep the route
        # module fail-closed if a future installer mounts it differently.
        if not request.secure:
            raise ApiError("forbidden", status=403)
        host = request.headers.get("Host")
        if not host or host != self._config.expected_host:
            raise ApiError("host_not_allowed")
        origin = request.headers.get("Origin")
        if origin is not None and origin != self._config.public_origin:
            raise ApiError("origin_not_allowed")

    async def _phone_auth(self, request: web.Request, *, mutation: bool) -> dict[str, Any]:
        self._check_transport(request)
        token = request.cookies.get(COOKIE_NAME)
        if not token:
            raise ApiError("unauthenticated")
        ctx = await self._hub.authenticate_session(token)
        if mutation:
            origin = request.headers.get("Origin")
            if origin is None or origin != self._config.public_origin:
                raise ApiError("origin_not_allowed")
            csrf = request.headers.get("X-Masach-CSRF")
            if not constant_time_equal(csrf, ctx["session"]["csrf_token"]):
                raise ApiError("csrf_invalid")
        return ctx

    def _tv_auth(self, request: web.Request) -> dict[str, Any]:
        self._check_transport(request)
        transport = request.transport
        if transport is None:
            raise ApiError("unauthenticated")
        ssl_obj = transport.get_extra_info("ssl_object")
        if ssl_obj is None:
            raise ApiError("unauthenticated")
        try:
            der = ssl_obj.getpeercert(binary_form=True)
        except Exception:
            der = None
        fingerprint = hashlib.sha256(der).hexdigest() if der else None
        try:
            device = self._hub.authenticate_tv(fingerprint)
        except ApiError:
            raise
        except Exception:
            raise ApiError("unauthenticated") from None
        if not isinstance(device, dict):
            raise ApiError("unauthenticated")
        if not device.get("id") or not device.get("room_id") or device.get("revoked_at"):
            raise ApiError("forbidden")
        return device

    # ------------------------------------------------------------------
    # Store-backed session/grant/device validation
    # ------------------------------------------------------------------
    def _phone_owner_active_locked(
        self,
        *,
        token_hash: str,
        phone_session_id: str,
        grant_id: str,
        room_id: str,
        device_id: str,
    ) -> bool:
        try:
            store = self._hub.store
            now = now_dt()
            sess = store.fetchone(
                "SELECT * FROM sessions WHERE token_hash=?", (token_hash,)
            )
            if not sess or sess.get("session_id") != phone_session_id:
                return False
            if parse_iso(sess["idle_expires_at"]) <= now:
                return False
            if parse_iso(sess["absolute_expires_at"]) <= now:
                return False
            mapped = store.fetchone(
                "SELECT 1 AS x FROM session_grants WHERE session_id=? AND grant_id=?",
                (phone_session_id, grant_id),
            )
            if not mapped:
                return False
            grant = store.fetchone(
                "SELECT * FROM grants WHERE grant_id=?", (grant_id,)
            )
            if (
                not grant
                or grant.get("status") != "active"
                or grant.get("revoked_at")
                or grant.get("role") != "room_owner"
                or grant.get("device_id") != device_id
                or grant.get("room_id") != room_id
            ):
                return False
            if grant.get("expires_at") and parse_iso(grant["expires_at"]) <= now:
                return False
            try:
                permissions = json.loads(grant.get("permissions_json") or "[]")
            except Exception:
                return False
            if not isinstance(permissions, list) or "device.read" not in permissions:
                return False
            device = store.fetchone(
                "SELECT id, room_id, revoked_at FROM devices WHERE id=?", (device_id,)
            )
            if (
                not device
                or device.get("room_id") != room_id
                or device.get("revoked_at")
            ):
                return False
            return True
        except Exception:
            return False

    def _binding_auth_valid_locked(self, binding: _MirroringBinding) -> bool:
        return self._phone_owner_active_locked(
            token_hash=binding.phone_token_hash,
            phone_session_id=binding.phone_session_id,
            grant_id=binding.phone_grant_id,
            room_id=binding.room_id,
            device_id=binding.tv_device_id,
        )

    def _tv_active_locked(self, device: dict[str, Any]) -> bool:
        try:
            row = self._hub.store.fetchone(
                "SELECT id, room_id, revoked_at FROM devices WHERE id=?",
                (device.get("id"),),
            )
        except Exception:
            return False
        return bool(
            row
            and not row.get("revoked_at")
            and row.get("room_id") == device.get("room_id")
        )

    def _resolve_phone_owner(
        self, ctx: dict[str, Any], device_id: str
    ) -> tuple[dict[str, Any], dict[str, Any]]:
        try:
            device = self._hub.store.fetchone(
                "SELECT * FROM devices WHERE id=?", (device_id,)
            )
        except Exception:
            raise ApiError("internal_error", status=500) from None
        grants = ctx.get("grants") or []
        device_grants = [
            g for g in grants if isinstance(g, dict) and g.get("device_id") == device_id
        ]
        if not device_grants:
            raise ApiError("not_found")
        if not device or device.get("revoked_at"):
            raise ApiError("not_found")
        owner = None
        for grant in device_grants:
            if (
                grant.get("role") == "room_owner"
                and grant.get("status") == "active"
                and grant.get("room_id") == device.get("room_id")
                and not grant.get("revoked_at")
            ):
                try:
                    permissions = json.loads(grant.get("permissions_json") or "[]")
                except Exception:
                    permissions = []
                if isinstance(permissions, list) and "device.read" in permissions:
                    owner = grant
                    break
        if owner is None:
            raise ApiError("forbidden")
        return device, owner

    def _sync_locked(self) -> None:
        self._coordinator.tick()
        active_sessions: set[str] = set()
        for binding in list(self._bindings.values()):
            try:
                snapshot = self._coordinator.get_session(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                )
            except MirroringError:
                self._signaling.clear(binding.session_id)
                self._bindings.pop(binding.session_id, None)
                continue
            if snapshot.state is SessionState.STOPPED:
                self._signaling.clear(binding.session_id)
                continue
            if not self._binding_auth_valid_locked(binding):
                try:
                    self._coordinator.revoke_authorization(
                        session_id=binding.session_id,
                        owner_id=binding.owner_id,
                        room_id=binding.room_id,
                    )
                except MirroringError:
                    pass
                self._signaling.clear(binding.session_id)
                continue
            if snapshot.state is SessionState.ACTIVE and snapshot.media_allowed:
                active_sessions.add(binding.session_id)
            else:
                self._signaling.clear(binding.session_id)
        self._signaling.retain(active_sessions)

    @staticmethod
    def _owner_id(room_id: str) -> str:
        return f"owner:{room_id}"

    @staticmethod
    def _ios_device_id(
        *,
        token_hash: str,
        phone_session_id: str,
        grant_id: str,
        room_id: str,
        tv_device_id: str,
    ) -> str:
        digest = hashlib.sha256(
            (
                "masach-mirroring-ios-v1\0"
                + token_hash
                + "\0"
                + phone_session_id
                + "\0"
                + grant_id
                + "\0"
                + room_id
                + "\0"
                + tv_device_id
            ).encode("utf-8")
        ).hexdigest()
        return "ios_" + digest[:24]

    def _new_binding(
        self,
        *,
        session_id: str,
        ctx: dict[str, Any],
        device: dict[str, Any],
        grant: dict[str, Any],
    ) -> _MirroringBinding:
        room_id = str(device["room_id"])
        tv_device_id = str(device["id"])
        owner_id = self._owner_id(room_id)
        phone_token_hash = str(ctx["token_hash"])
        phone_session_id = str(ctx["session"]["session_id"])
        phone_grant_id = str(grant["grant_id"])
        ios_device_id = self._ios_device_id(
            token_hash=phone_token_hash,
            phone_session_id=phone_session_id,
            grant_id=phone_grant_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
        )
        return _MirroringBinding(
            session_id=session_id,
            owner_id=owner_id,
            room_id=room_id,
            tv_device_id=tv_device_id,
            ios_device_id=ios_device_id,
            phone_token_hash=phone_token_hash,
            phone_session_id=phone_session_id,
            phone_grant_id=phone_grant_id,
        )

    def _lookup_phone_locked(
        self, ctx: dict[str, Any], device_id: str, session_id: str
    ) -> _MirroringBinding:
        binding = self._bindings.get(session_id)
        if binding is None or binding.tv_device_id != device_id:
            raise ApiError("not_found")
        if (
            binding.phone_token_hash != str(ctx["token_hash"])
            or binding.phone_session_id != str(ctx["session"]["session_id"])
        ):
            raise ApiError("not_found")
        if not self._phone_owner_active_locked(
            token_hash=binding.phone_token_hash,
            phone_session_id=binding.phone_session_id,
            grant_id=binding.phone_grant_id,
            room_id=binding.room_id,
            device_id=binding.tv_device_id,
        ):
            raise ApiError("not_found")
        return binding

    def _lookup_tv_locked(
        self, device: dict[str, Any], session_id: str
    ) -> _MirroringBinding:
        binding = self._bindings.get(session_id)
        if (
            binding is None
            or binding.tv_device_id != device.get("id")
            or binding.room_id != device.get("room_id")
        ):
            raise ApiError("not_found")
        if not self._tv_active_locked(device):
            raise ApiError("forbidden")
        return binding

    # ------------------------------------------------------------------
    # Control JSON and wire frame readers
    # ------------------------------------------------------------------
    @staticmethod
    async def _read_protocol_only(request: web.Request) -> None:
        body = await read_json(request, max_bytes=MIRRORING_CONTROL_MAX_BYTES)
        if set(body.keys()) != {"protocolVersion"}:
            raise ApiError("invalid_request")
        if body.get("protocolVersion") != MIRRORING_PROTOCOL_VERSION:
            raise ApiError("invalid_request")

    @staticmethod
    async def _read_consent(request: web.Request) -> None:
        body = await read_json(request, max_bytes=MIRRORING_CONTROL_MAX_BYTES)
        if set(body.keys()) != {"protocolVersion", "consent"}:
            raise ApiError("invalid_request")
        if body.get("protocolVersion") != MIRRORING_PROTOCOL_VERSION:
            raise ApiError("invalid_request")
        if body.get("consent") is not True:
            raise ApiError("invalid_request")

    @staticmethod
    async def _read_tv_approval(request: web.Request) -> None:
        body = await read_json(request, max_bytes=MIRRORING_CONTROL_MAX_BYTES)
        if set(body.keys()) != {
            "protocolVersion",
            "physicalRemoteConfirmed",
            "approvalChannel",
        }:
            raise ApiError("invalid_request")
        if body.get("protocolVersion") != MIRRORING_PROTOCOL_VERSION:
            raise ApiError("invalid_request")
        if body.get("physicalRemoteConfirmed") is not True:
            raise ApiError("invalid_request")
        if body.get("approvalChannel") != "physical_remote_local_modal":
            raise ApiError("invalid_request")

    @staticmethod
    async def _read_wire_frame(request: web.Request) -> bytes:
        ctype = (request.headers.get("Content-Type") or "").split(";", 1)[0]
        if ctype.strip().lower() != "application/json":
            raise ApiError("unsupported_media_type")
        cl = request.headers.get("Content-Length")
        if cl is not None:
            try:
                if int(cl) > MAX_WIRE_FRAME_BYTES:
                    raise ApiError("payload_too_large")
            except ValueError:
                raise ApiError("invalid_request") from None
        raw = await request.content.read(MAX_WIRE_FRAME_BYTES + 1)
        if len(raw) > MAX_WIRE_FRAME_BYTES:
            raise ApiError("payload_too_large")
        if not raw:
            raise ApiError("invalid_request")
        return raw

    @staticmethod
    async def _read_signaling_body(
        request: web.Request, *, max_bytes: int
    ) -> dict[str, Any]:
        ctype = (request.headers.get("Content-Type") or "").split(";", 1)[0]
        if ctype.strip().lower() != "application/json":
            raise ApiError("unsupported_media_type")
        cl = request.headers.get("Content-Length")
        if cl is not None:
            try:
                if int(cl) > max_bytes:
                    raise ApiError("payload_too_large")
            except ValueError:
                raise ApiError("invalid_request") from None
        raw = await request.content.read(max_bytes + 1)
        if len(raw) > max_bytes:
            raise ApiError("payload_too_large")
        try:
            return parse_signaling_json(raw, max_bytes=max_bytes)
        except SignalingFormatError as exc:
            if exc.code == "FRAME_TOO_LARGE":
                raise ApiError("payload_too_large") from None
            raise ApiError("invalid_request") from None

    @staticmethod
    def _signaling_error(exc: SignalingFormatError) -> ApiError:
        if exc.code in ("FRAME_TOO_LARGE", "FIELD_TOO_LARGE"):
            return ApiError("payload_too_large")
        return ApiError("invalid_request")

    @staticmethod
    def _signaling_state_error(_exc: SignalingStateError) -> ApiError:
        return ApiError("conflict")

    def _signaling_payload(self, binding: _MirroringBinding) -> dict[str, Any]:
        snapshot = self._signaling.snapshot(binding.session_id) or {
            "offer": None,
            "answer": None,
            "revision": 0,
            "iceCandidates": {"ios": [], "tv": []},
        }
        return {
            "protocolVersion": SIGNALING_PROTOCOL_VERSION,
            "offer": snapshot["offer"],
            "answer": snapshot["answer"],
            "revision": snapshot["revision"],
            "iceCandidates": {
                "ios": list(snapshot["iceCandidates"]["ios"]),
                "tv": list(snapshot["iceCandidates"]["tv"]),
            },
        }

    def _require_signaling_active_locked(self, binding: _MirroringBinding) -> None:
        try:
            snapshot = self._coordinator.get_session(
                session_id=binding.session_id,
                owner_id=binding.owner_id,
                room_id=binding.room_id,
            )
        except MirroringError as exc:
            self._signaling.clear(binding.session_id)
            raise self._mirroring_api_error(exc) from None
        if (
            snapshot.state is not SessionState.ACTIVE
            or not snapshot.media_allowed
            or snapshot.stop_required
        ):
            self._signaling.clear(binding.session_id)
            raise ApiError("conflict")

    # ------------------------------------------------------------------
    # Response and error mapping helpers
    # ------------------------------------------------------------------
    @staticmethod
    def _mirroring_api_error(exc: MirroringError) -> ApiError:
        if isinstance(exc, SessionAccessDeniedError):
            return ApiError("not_found")
        if isinstance(
            exc,
            (
                ConcurrentSessionError,
                InvalidStateError,
                ApprovalRequiredError,
                StaleReplayError,
                ConsentRequiredError,
                PhysicalApprovalRequiredError,
            ),
        ):
            return ApiError("conflict")
        if isinstance(
            exc, (PolicyViolationError, RegistrationError, InvalidPartyError, InvalidSequenceError)
        ):
            return ApiError("invalid_request")
        return ApiError("conflict")

    @staticmethod
    def _payload(
        binding: _MirroringBinding,
        snapshot: Any,
        party: str,
    ) -> dict[str, Any]:
        constraints = snapshot.constraints
        return {
            "protocolVersion": MIRRORING_PROTOCOL_VERSION,
            "sessionId": snapshot.session_id,
            "state": snapshot.state.value,
            "tvPhysicalApproved": bool(snapshot.tv_physical_approved),
            "iosConsentGranted": bool(snapshot.ios_consent_granted),
            "canStart": bool(snapshot.can_start),
            "mediaAllowed": bool(snapshot.media_allowed),
            "stopRequired": bool(snapshot.stop_required),
            "clearFrame": bool(snapshot.clear_frame),
            "stopCapture": bool(snapshot.stop_capture),
            "autoRestart": False,
            "stopReason": snapshot.stop_reason.value if snapshot.stop_reason else None,
            "tvDeviceId": snapshot.tv_device_id,
            "constraints": {
                "directEncryptedHomeLan": bool(constraints.direct_encrypted_home_lan),
                "recording": bool(constraints.recording),
                "microphone": bool(constraints.microphone),
                "camera": bool(constraints.camera),
                "hubTransportsMedia": bool(constraints.hub_transports_media),
                "autoRestart": bool(constraints.auto_restart),
            },
            "identity": {
                "sessionId": snapshot.session_id,
                "ownerId": binding.owner_id,
                "roomId": binding.room_id,
                "party": party,
                "deviceId": binding.tv_device_id if party == "tv" else binding.ios_device_id,
            },
        }

    @staticmethod
    def _wire_response(frame: bytes) -> web.Response:
        resp = web.Response(body=frame, content_type="application/json")
        apply_security_headers(resp)
        return resp

    def _handle_probe(
        self,
        binding: _MirroringBinding,
        principal: AuthenticatedMirroringPrincipal,
        raw: bytes,
    ) -> bytes:
        try:
            probe = decode_probe(raw)
        except WireFormatError as exc:
            if exc.code == "FRAME_TOO_LARGE":
                raise ApiError("payload_too_large") from None
            raise ApiError("invalid_request") from None
        if probe.session_id != binding.session_id:
            return encode_error(WireError(probe_id=probe.probe_id, code="denied"))
        try:
            return self._adapter.handle_probe(principal, raw)
        except WireFormatError as exc:
            if exc.code == "FRAME_TOO_LARGE":
                raise ApiError("payload_too_large") from None
            raise ApiError("invalid_request") from None

    # ------------------------------------------------------------------
    # Phone/browser endpoints
    # ------------------------------------------------------------------
    async def handle_phone_create(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        device, grant = self._resolve_phone_owner(ctx, device_id)
        await self._read_protocol_only(request)
        async with self._lock:
            if not self._phone_owner_active_locked(
                token_hash=str(ctx["token_hash"]),
                phone_session_id=str(ctx["session"]["session_id"]),
                grant_id=str(grant["grant_id"]),
                room_id=str(device["room_id"]),
                device_id=device_id,
            ):
                raise ApiError("not_found")
            self._sync_locked()
            room_id = str(device["room_id"])
            tv_device_id = str(device["id"])
            owner_id = self._owner_id(room_id)
            ios_device_id = self._ios_device_id(
                token_hash=str(ctx["token_hash"]),
                phone_session_id=str(ctx["session"]["session_id"]),
                grant_id=str(grant["grant_id"]),
                room_id=room_id,
                tv_device_id=tv_device_id,
            )
            try:
                self._coordinator.register_room(room_id, owner_id)
                self._coordinator.register_tv_device(tv_device_id, room_id)
                self._coordinator.register_ios_device(ios_device_id, room_id)
                snapshot = self._coordinator.request_session(
                    owner_id=owner_id,
                    room_id=room_id,
                    tv_device_id=tv_device_id,
                    ios_device_id=ios_device_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            binding = self._new_binding(
                session_id=snapshot.session_id,
                ctx=ctx,
                device=device,
                grant=grant,
            )
            self._bindings[snapshot.session_id] = binding
            # Drop bindings for any terminal sessions just evicted by the
            # coordinator's bounded retention before returning the new session.
            self._sync_locked()
            return json_response(self._payload(binding, snapshot, "ios"), status=201)

    async def handle_phone_status(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=False)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            try:
                snapshot = self._coordinator.get_session(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "ios"))

    async def handle_phone_consent(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        await self._read_consent(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            try:
                snapshot = self._coordinator.consent_ios(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                    ios_device_id=binding.ios_device_id,
                    consent=True,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "ios"))

    async def handle_phone_start(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        await self._read_protocol_only(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            try:
                snapshot = self._coordinator.start_session(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                    tv_device_id=binding.tv_device_id,
                    ios_device_id=binding.ios_device_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "ios"))

    async def handle_phone_probe(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        raw = await self._read_wire_frame(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            principal = AuthenticatedMirroringPrincipal(
                owner_id=binding.owner_id,
                room_id=binding.room_id,
                party=MirroringParty.IOS,
                device_id=binding.ios_device_id,
            )
            frame = self._handle_probe(binding, principal, raw)
            return self._wire_response(frame)

    async def handle_phone_signaling(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=False)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            return json_response(self._signaling_payload(binding))

    async def handle_phone_signaling_offer(self, request: web.Request) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        body = await self._read_signaling_body(
            request, max_bytes=SIGNALING_BODY_MAX_BYTES
        )
        try:
            sdp = validate_offer_request(body)
        except SignalingFormatError as exc:
            raise self._signaling_error(exc) from None
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            try:
                self._signaling.store_offer(binding.session_id, sdp)
            except SignalingFormatError as exc:
                raise self._signaling_error(exc) from None
            except SignalingStateError as exc:
                raise self._signaling_state_error(exc) from None
            return json_response(self._signaling_payload(binding))

    async def handle_phone_signaling_candidates(
        self, request: web.Request
    ) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        body = await self._read_signaling_body(
            request, max_bytes=SIGNALING_CANDIDATE_BODY_MAX_BYTES
        )
        try:
            candidate = validate_candidate_request(body)
        except SignalingFormatError as exc:
            raise self._signaling_error(exc) from None
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            try:
                self._signaling.add_candidate(
                    binding.session_id, MirroringParty.IOS.value, candidate
                )
            except SignalingFormatError as exc:
                raise self._signaling_error(exc) from None
            except SignalingStateError as exc:
                code = (
                    "payload_too_large" if exc.code == "CANDIDATE_LIMIT" else "conflict"
                )
                raise ApiError(code) from None
            return json_response(self._signaling_payload(binding))

    async def _phone_teardown(self, request: web.Request, action: str) -> web.Response:
        ctx = await self._phone_auth(request, mutation=True)
        device_id = request.match_info["id"]
        self._resolve_phone_owner(ctx, device_id)
        await self._read_protocol_only(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_phone_locked(ctx, device_id, session_id)
            self._sync_locked()
            try:
                snapshot = self._apply_teardown(
                    action=action,
                    binding=binding,
                    party=MirroringParty.IOS,
                    device_id=binding.ios_device_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "ios"))

    def _apply_teardown(
        self,
        *,
        action: str,
        binding: _MirroringBinding,
        party: MirroringParty,
        device_id: str,
    ) -> Any:
        common = {
            "session_id": binding.session_id,
            "owner_id": binding.owner_id,
            "room_id": binding.room_id,
        }
        if action == "stop":
            snapshot = self._coordinator.stop_session(
                **common, party=party, device_id=device_id
            )
        elif action == "lock":
            snapshot = self._coordinator.lock_session(
                **common, party=party, device_id=device_id
            )
        elif action == "disconnect":
            snapshot = self._coordinator.disconnect_session(
                **common, party=party, device_id=device_id
            )
        elif action == "media-disconnect":
            snapshot = self._coordinator.report_media_disconnect(
                **common, party=party, device_id=device_id
            )
        elif action == "permission-revoked":
            snapshot = self._coordinator.report_permission_revoked(
                **common, party=party, device_id=device_id
            )
        elif action == "revoke":
            if party is not MirroringParty.IOS:
                raise InvalidPartyError("only owner phone may revoke authorization")
            snapshot = self._coordinator.revoke_authorization(**common)
        else:
            raise InvalidPartyError("unknown teardown action")
        if snapshot.state is SessionState.STOPPED:
            self._signaling.clear(binding.session_id)
        return snapshot

    async def handle_phone_stop(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "stop")

    async def handle_phone_lock(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "lock")

    async def handle_phone_disconnect(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "disconnect")

    async def handle_phone_media_disconnect(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "media-disconnect")

    async def handle_phone_permission_revoked(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "permission-revoked")

    async def handle_phone_revoke(self, request: web.Request) -> web.Response:
        return await self._phone_teardown(request, "revoke")

    # ------------------------------------------------------------------
    # TV mTLS endpoints
    # ------------------------------------------------------------------
    async def handle_tv_list(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        async with self._lock:
            if not self._tv_active_locked(device):
                raise ApiError("forbidden")
            self._sync_locked()
            entries: list[tuple[_MirroringBinding, Any]] = []
            for binding in self._bindings.values():
                if (
                    binding.tv_device_id != device["id"]
                    or binding.room_id != device["room_id"]
                ):
                    continue
                try:
                    snapshot = self._coordinator.get_session(
                        session_id=binding.session_id,
                        owner_id=binding.owner_id,
                        room_id=binding.room_id,
                    )
                except MirroringError:
                    continue
                entries.append((binding, snapshot))
            if len(entries) > MAX_TV_SESSION_LIST:
                # Defense in depth: eligible non-terminal sessions always win
                # slots over retained stopped sessions.
                eligible = [
                    entry
                    for entry in entries
                    if entry[1].state is not SessionState.STOPPED
                ]
                keep_ids = {
                    entry[0].session_id for entry in eligible[:MAX_TV_SESSION_LIST]
                }
                remaining = MAX_TV_SESSION_LIST - len(keep_ids)
                if remaining > 0:
                    stopped = [
                        entry
                        for entry in entries
                        if entry[1].state is SessionState.STOPPED
                    ]
                    keep_ids.update(
                        entry[0].session_id for entry in stopped[-remaining:]
                    )
                entries = [
                    entry for entry in entries if entry[0].session_id in keep_ids
                ]
            sessions = [
                self._payload(binding, snapshot, "tv")
                for binding, snapshot in entries
            ]
            return json_response(
                {"protocolVersion": MIRRORING_PROTOCOL_VERSION, "sessions": sessions}
            )

    async def handle_tv_status(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            try:
                snapshot = self._coordinator.get_session(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "tv"))

    async def handle_tv_approve(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        await self._read_tv_approval(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            try:
                snapshot = self._coordinator.approve_tv_physical(
                    session_id=binding.session_id,
                    owner_id=binding.owner_id,
                    room_id=binding.room_id,
                    tv_device_id=binding.tv_device_id,
                    source=TvApprovalSource.PHYSICAL_TV,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "tv"))

    async def handle_tv_probe(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        raw = await self._read_wire_frame(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            principal = AuthenticatedMirroringPrincipal(
                owner_id=binding.owner_id,
                room_id=binding.room_id,
                party=MirroringParty.TV,
                device_id=binding.tv_device_id,
            )
            frame = self._handle_probe(binding, principal, raw)
            return self._wire_response(frame)

    async def handle_tv_signaling(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            return json_response(self._signaling_payload(binding))

    async def handle_tv_signaling_answer(self, request: web.Request) -> web.Response:
        device = self._tv_auth(request)
        body = await self._read_signaling_body(
            request, max_bytes=SIGNALING_BODY_MAX_BYTES
        )
        try:
            sdp = validate_answer_request(body)
        except SignalingFormatError as exc:
            raise self._signaling_error(exc) from None
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            try:
                self._signaling.store_answer(binding.session_id, sdp)
            except SignalingFormatError as exc:
                raise self._signaling_error(exc) from None
            except SignalingStateError as exc:
                raise self._signaling_state_error(exc) from None
            return json_response(self._signaling_payload(binding))

    async def handle_tv_signaling_candidates(
        self, request: web.Request
    ) -> web.Response:
        device = self._tv_auth(request)
        body = await self._read_signaling_body(
            request, max_bytes=SIGNALING_CANDIDATE_BODY_MAX_BYTES
        )
        try:
            candidate = validate_candidate_request(body)
        except SignalingFormatError as exc:
            raise self._signaling_error(exc) from None
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            self._require_signaling_active_locked(binding)
            try:
                self._signaling.add_candidate(
                    binding.session_id, MirroringParty.TV.value, candidate
                )
            except SignalingFormatError as exc:
                raise self._signaling_error(exc) from None
            except SignalingStateError as exc:
                code = (
                    "payload_too_large" if exc.code == "CANDIDATE_LIMIT" else "conflict"
                )
                raise ApiError(code) from None
            return json_response(self._signaling_payload(binding))

    async def _tv_teardown(self, request: web.Request, action: str) -> web.Response:
        device = self._tv_auth(request)
        await self._read_protocol_only(request)
        session_id = request.match_info["sessionId"]
        async with self._lock:
            binding = self._lookup_tv_locked(device, session_id)
            self._sync_locked()
            try:
                snapshot = self._apply_teardown(
                    action=action,
                    binding=binding,
                    party=MirroringParty.TV,
                    device_id=binding.tv_device_id,
                )
            except MirroringError as exc:
                raise self._mirroring_api_error(exc) from None
            return json_response(self._payload(binding, snapshot, "tv"))

    async def handle_tv_stop(self, request: web.Request) -> web.Response:
        return await self._tv_teardown(request, "stop")

    async def handle_tv_lock(self, request: web.Request) -> web.Response:
        return await self._tv_teardown(request, "lock")

    async def handle_tv_disconnect(self, request: web.Request) -> web.Response:
        return await self._tv_teardown(request, "disconnect")

    async def handle_tv_media_disconnect(self, request: web.Request) -> web.Response:
        return await self._tv_teardown(request, "media-disconnect")

    async def handle_tv_permission_revoked(self, request: web.Request) -> web.Response:
        return await self._tv_teardown(request, "permission-revoked")


_APP_KEY: web.AppKey["MirroringRouteService"] = web.AppKey(
    "masach_mirroring_routes_service", MirroringRouteService
)


def install_mirroring_routes(
    app: web.Application,
    hub: Any,
    config: HubConfig,
    *,
    coordinator: MirroringCoordinator | None = None,
    clock: Callable[[], float] | None = None,
    monitor_interval_seconds: float = MIRRORING_MONITOR_INTERVAL_SECONDS,
) -> MirroringRouteService:
    """Install mirroring control-plane routes on an existing network app.

    This is intentionally opt-in and default-disabled: callers (for example an
    isolated test-only loopback hub) must invoke it before the aiohttp app is
    started.  ``app`` must be the real ``NetworkWeb(...).app()`` application so
    the existing TLS/Host/Origin middleware remains in front of these routes.
    The returned service exposes the coordinator for tests/observers.
    """
    if not isinstance(app, web.Application):
        raise TypeError("app must be an aiohttp.web.Application")
    if _APP_KEY in app:
        raise RuntimeError("mirroring routes are already installed on this app")
    if not isinstance(config, HubConfig):
        raise TypeError("config must be a HubConfig")
    service = MirroringRouteService(
        hub,
        config,
        coordinator=coordinator,
        clock=clock,
        monitor_interval_seconds=monitor_interval_seconds,
    )
    router = app.router
    base = "/v1/devices/{id}/mirroring/sessions"
    router.add_post(base, service.handle_phone_create)
    router.add_get(base + "/{sessionId}", service.handle_phone_status)
    router.add_post(base + "/{sessionId}/consent", service.handle_phone_consent)
    router.add_post(base + "/{sessionId}/start", service.handle_phone_start)
    router.add_post(base + "/{sessionId}/probe", service.handle_phone_probe)
    router.add_get(base + "/{sessionId}/signaling", service.handle_phone_signaling)
    router.add_post(
        base + "/{sessionId}/signaling/offer",
        service.handle_phone_signaling_offer,
    )
    router.add_post(
        base + "/{sessionId}/signaling/candidates",
        service.handle_phone_signaling_candidates,
    )
    router.add_post(base + "/{sessionId}/stop", service.handle_phone_stop)
    router.add_post(base + "/{sessionId}/lock", service.handle_phone_lock)
    router.add_post(base + "/{sessionId}/disconnect", service.handle_phone_disconnect)
    router.add_post(
        base + "/{sessionId}/media-disconnect", service.handle_phone_media_disconnect
    )
    router.add_post(
        base + "/{sessionId}/permission-revoked",
        service.handle_phone_permission_revoked,
    )
    router.add_post(base + "/{sessionId}/revoke", service.handle_phone_revoke)

    tv_base = "/v1/tv/mirroring/sessions"
    router.add_get(tv_base, service.handle_tv_list)
    router.add_get(tv_base + "/{sessionId}", service.handle_tv_status)
    router.add_post(tv_base + "/{sessionId}/approve", service.handle_tv_approve)
    router.add_post(tv_base + "/{sessionId}/probe", service.handle_tv_probe)
    router.add_get(tv_base + "/{sessionId}/signaling", service.handle_tv_signaling)
    router.add_post(
        tv_base + "/{sessionId}/signaling/answer",
        service.handle_tv_signaling_answer,
    )
    router.add_post(
        tv_base + "/{sessionId}/signaling/candidates",
        service.handle_tv_signaling_candidates,
    )
    router.add_post(tv_base + "/{sessionId}/stop", service.handle_tv_stop)
    router.add_post(tv_base + "/{sessionId}/lock", service.handle_tv_lock)
    router.add_post(tv_base + "/{sessionId}/disconnect", service.handle_tv_disconnect)
    router.add_post(
        tv_base + "/{sessionId}/media-disconnect",
        service.handle_tv_media_disconnect,
    )
    router.add_post(
        tv_base + "/{sessionId}/permission-revoked",
        service.handle_tv_permission_revoked,
    )
    app[_APP_KEY] = service
    app.on_startup.append(service._on_startup)
    app.on_cleanup.append(service._on_cleanup)
    return service
