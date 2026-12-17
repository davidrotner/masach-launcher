"""Strict bounded wire adapters for the 3.0 mirroring trial.

This module only adapts the in-memory coordinator and endpoint cutoff guard to
an explicit control-plane message format. It does not open sockets, expose
endpoints, authenticate callers, carry media frames, or relay media.

Security boundary: callers MUST pass an authenticated transport context
(``AuthenticatedMirroringPrincipal`` on the hub and
``AuthenticatedMirroringEndpoint`` on a device). Those objects must be built by
the real authenticated transport (for example the existing mTLS/session layer),
never decoded from a wire frame. The wire format carries no credentials,
absolute monotonic timestamps, wall clocks, or media payloads.
"""

from __future__ import annotations

import json
import math
import re
import time
from dataclasses import dataclass
from decimal import Decimal
from typing import Any, Callable, Final

from .coordinator import (
    AuthorizationDecision,
    EndpointCutoffGuard,
    InvalidProbeError,
    InvalidSequenceError,
    InvalidStateError,
    MirroringCoordinator,
    MirroringError,
    MirroringParty,
    PolicyViolationError,
    SessionState,
    StaleProbeError,
    StaleReplayError,
)

WIRE_PROTOCOL_VERSION: Final[str] = "3.0"
MAX_WIRE_FRAME_BYTES: Final[int] = 2048
MAX_WIRE_ID_LENGTH: Final[int] = 64
MAX_WIRE_SEQUENCE: Final[int] = 2_147_483_647
MAX_VALID_FOR_MILLIS: Final[int] = 5000
MAX_CHECK_INTERVAL_MILLIS: Final[int] = 1000

_ID_RE = re.compile(r"[A-Za-z0-9._:-]{1,64}\Z")
_PARTY_VALUES = frozenset({"tv", "ios"})
_STATE_VALUES = frozenset({"pending_approval", "ready", "active", "stopped"})
_REASON_VALUES = frozenset(
    {
        "active",
        "not_started",
        "stopped_by_tv",
        "stopped_by_ios",
        "device_locked",
        "permission_revoked",
        "authorization_revoked",
        "tv_disconnected",
        "ios_disconnected",
        "media_disconnected",
        "authorization_timeout",
    }
)
_ERROR_CODES = frozenset({"denied"})

_PROBE_KEYS = (
    "protocolVersion",
    "type",
    "probeId",
    "sessionId",
    "ownerId",
    "roomId",
    "party",
    "deviceId",
    "sequence",
)
_DECISION_KEYS = (
    "protocolVersion",
    "type",
    "probeId",
    "sessionId",
    "ownerId",
    "roomId",
    "party",
    "deviceId",
    "state",
    "allowed",
    "reason",
    "sequence",
    "validForMillis",
    "checkIntervalMillis",
    "freshnessWasOverdue",
    "stopLocal",
    "clearFrame",
    "stopCapture",
    "autoRestart",
)
_ERROR_KEYS = ("protocolVersion", "type", "probeId", "code")


class WireFormatError(ValueError):
    """A bounded wire frame was rejected with a stable cross-language code."""

    def __init__(self, code: str) -> None:
        self.code = code
        super().__init__(f"wire_format:{code}")


class MirroringWireAuthenticationError(MirroringError):
    """The adapter was called without an explicit authenticated boundary."""


class MirroringWireBindingError(MirroringError):
    """A decision frame did not match the authenticated local binding."""

    _CODES = frozenset(
        {"WRONG_SESSION", "WRONG_OWNER", "WRONG_ROOM", "WRONG_DEVICE", "WRONG_PARTY"}
    )

    def __init__(self, code: str) -> None:
        if code not in self._CODES:
            code = "WRONG_SESSION"
        self.code = code
        super().__init__("decision does not match authenticated endpoint boundary")


class _DuplicateKeyError(ValueError):
    pass


@dataclass(frozen=True)
class AuthenticatedMirroringPrincipal:
    """Hub-side identity supplied by an authenticated transport, never a frame."""

    owner_id: str
    room_id: str
    party: MirroringParty | str
    device_id: str

    def __repr__(self) -> str:
        return "AuthenticatedMirroringPrincipal(redacted)"


@dataclass(frozen=True)
class AuthenticatedMirroringEndpoint:
    """Device-side binding supplied by an authenticated transport, never a frame."""

    session_id: str
    owner_id: str
    room_id: str
    party: MirroringParty | str
    device_id: str

    def __repr__(self) -> str:
        return "AuthenticatedMirroringEndpoint(redacted)"


@dataclass(frozen=True)
class WireProbe:
    probe_id: str
    session_id: str
    owner_id: str
    room_id: str
    party: str
    device_id: str
    sequence: int

    def __repr__(self) -> str:
        return "WireProbe(redacted)"


@dataclass(frozen=True)
class WireDecision:
    probe_id: str
    session_id: str
    owner_id: str
    room_id: str
    party: str
    device_id: str
    state: str
    allowed: bool
    reason: str
    sequence: int
    valid_for_millis: int
    check_interval_millis: int
    freshness_was_overdue: bool
    stop_local: bool
    clear_frame: bool
    stop_capture: bool
    auto_restart: bool

    def __repr__(self) -> str:
        return "WireDecision(redacted)"


@dataclass(frozen=True)
class WireError:
    probe_id: str
    code: str = "denied"

    def __repr__(self) -> str:
        return "WireError(redacted)"


def _pairs_hook(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    result: dict[str, Any] = {}
    for key, value in pairs:
        if key in result:
            raise _DuplicateKeyError()
        result[key] = value
    return result


def _reject_constant(_value: str) -> Any:
    raise ValueError("non-finite JSON number")


def _json_depth_exceeds(text: str, maximum: int = 32) -> bool:
    depth = 0
    in_string = False
    escaped = False
    for char in text:
        if in_string:
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif char == '"':
                in_string = False
            continue
        if char == '"':
            in_string = True
        elif char in "{[":
            depth += 1
            if depth > maximum:
                return True
        elif char in "}]":
            if depth > 0:
                depth -= 1
    return False


def _parse_frame(frame: bytes | bytearray | str) -> dict[str, Any]:
    if isinstance(frame, str):
        try:
            raw = frame.encode("utf-8")
        except UnicodeEncodeError:
            raise WireFormatError("INVALID_UTF8") from None
    elif isinstance(frame, (bytes, bytearray)):
        raw = bytes(frame)
    else:
        raise WireFormatError("INVALID_SCHEMA")
    if len(raw) > MAX_WIRE_FRAME_BYTES:
        raise WireFormatError("FRAME_TOO_LARGE")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        raise WireFormatError("INVALID_UTF8") from None
    if _json_depth_exceeds(text):
        raise WireFormatError("INVALID_JSON")
    try:
        parsed = json.loads(
            text,
            object_pairs_hook=_pairs_hook,
            parse_constant=_reject_constant,
        )
    except _DuplicateKeyError:
        raise WireFormatError("DUPLICATE_KEY") from None
    except json.JSONDecodeError:
        raise WireFormatError("INVALID_JSON") from None
    except (ValueError, RecursionError):
        raise WireFormatError("INVALID_JSON") from None
    if not isinstance(parsed, dict):
        raise WireFormatError("INVALID_SCHEMA")
    return parsed


def _require_keys(obj: dict[str, Any], keys: tuple[str, ...]) -> None:
    if set(obj.keys()) != set(keys):
        raise WireFormatError("INVALID_SCHEMA")


def _req_str(obj: dict[str, Any], key: str) -> str:
    value = obj[key]
    if not isinstance(value, str):
        raise WireFormatError("INVALID_SCHEMA")
    return value


def _req_bool(obj: dict[str, Any], key: str) -> bool:
    value = obj[key]
    if type(value) is not bool:
        raise WireFormatError("INVALID_SCHEMA")
    return value


def _req_int(obj: dict[str, Any], key: str) -> int:
    value = obj[key]
    if type(value) is not int:
        raise WireFormatError("INVALID_SCHEMA")
    return value


def _req_id(obj: dict[str, Any], key: str) -> str:
    value = _req_str(obj, key)
    if _ID_RE.fullmatch(value) is None:
        raise WireFormatError("INVALID_FIELD")
    return value


def _validate_header(obj: dict[str, Any], expected_type: str) -> None:
    if _req_str(obj, "protocolVersion") != WIRE_PROTOCOL_VERSION:
        raise WireFormatError("INVALID_FIELD")
    if _req_str(obj, "type") != expected_type:
        raise WireFormatError("INVALID_FIELD")


def _validate_probe_dict(obj: dict[str, Any]) -> WireProbe:
    _require_keys(obj, _PROBE_KEYS)
    _validate_header(obj, "mirroring.probe")
    probe_id = _req_id(obj, "probeId")
    session_id = _req_id(obj, "sessionId")
    owner_id = _req_id(obj, "ownerId")
    room_id = _req_id(obj, "roomId")
    party = _req_str(obj, "party")
    if party not in _PARTY_VALUES:
        raise WireFormatError("INVALID_FIELD")
    device_id = _req_id(obj, "deviceId")
    sequence = _req_int(obj, "sequence")
    if not 1 <= sequence <= MAX_WIRE_SEQUENCE:
        raise WireFormatError("INVALID_FIELD")
    return WireProbe(
        probe_id=probe_id,
        session_id=session_id,
        owner_id=owner_id,
        room_id=room_id,
        party=party,
        device_id=device_id,
        sequence=sequence,
    )


def _validate_decision_dict(obj: dict[str, Any]) -> WireDecision:
    _require_keys(obj, _DECISION_KEYS)
    _validate_header(obj, "mirroring.decision")
    probe_id = _req_id(obj, "probeId")
    session_id = _req_id(obj, "sessionId")
    owner_id = _req_id(obj, "ownerId")
    room_id = _req_id(obj, "roomId")
    party = _req_str(obj, "party")
    if party not in _PARTY_VALUES:
        raise WireFormatError("INVALID_FIELD")
    device_id = _req_id(obj, "deviceId")
    state = _req_str(obj, "state")
    if state not in _STATE_VALUES:
        raise WireFormatError("INVALID_FIELD")
    allowed = _req_bool(obj, "allowed")
    reason = _req_str(obj, "reason")
    if reason not in _REASON_VALUES:
        raise WireFormatError("INVALID_FIELD")
    sequence = _req_int(obj, "sequence")
    if not 1 <= sequence <= MAX_WIRE_SEQUENCE:
        raise WireFormatError("INVALID_FIELD")
    valid_for_millis = _req_int(obj, "validForMillis")
    if not 0 <= valid_for_millis <= MAX_VALID_FOR_MILLIS:
        raise WireFormatError("INVALID_FIELD")
    check_interval_millis = _req_int(obj, "checkIntervalMillis")
    if not 1 <= check_interval_millis <= MAX_CHECK_INTERVAL_MILLIS:
        raise WireFormatError("INVALID_FIELD")
    freshness_was_overdue = _req_bool(obj, "freshnessWasOverdue")
    stop_local = _req_bool(obj, "stopLocal")
    clear_frame = _req_bool(obj, "clearFrame")
    stop_capture = _req_bool(obj, "stopCapture")
    auto_restart = _req_bool(obj, "autoRestart")
    if auto_restart:
        raise WireFormatError("INVALID_FIELD")
    if allowed:
        if (
            state != "active"
            or reason != "active"
            or stop_local
            or clear_frame
            or stop_capture
            or valid_for_millis < 1
        ):
            raise WireFormatError("INVALID_FIELD")
    else:
        if (
            state == "active"
            or reason == "active"
            or not (stop_local and clear_frame and stop_capture)
            or valid_for_millis != 0
        ):
            raise WireFormatError("INVALID_FIELD")
    return WireDecision(
        probe_id=probe_id,
        session_id=session_id,
        owner_id=owner_id,
        room_id=room_id,
        party=party,
        device_id=device_id,
        state=state,
        allowed=allowed,
        reason=reason,
        sequence=sequence,
        valid_for_millis=valid_for_millis,
        check_interval_millis=check_interval_millis,
        freshness_was_overdue=freshness_was_overdue,
        stop_local=stop_local,
        clear_frame=clear_frame,
        stop_capture=stop_capture,
        auto_restart=auto_restart,
    )


def _validate_error_dict(obj: dict[str, Any]) -> WireError:
    _require_keys(obj, _ERROR_KEYS)
    _validate_header(obj, "mirroring.error")
    probe_id = _req_id(obj, "probeId")
    code = _req_str(obj, "code")
    if code not in _ERROR_CODES:
        raise WireFormatError("INVALID_FIELD")
    return WireError(probe_id=probe_id, code=code)


def _serialize(obj: dict[str, Any]) -> bytes:
    raw = json.dumps(
        obj,
        ensure_ascii=False,
        separators=(",", ":"),
        allow_nan=False,
    ).encode("utf-8")
    if len(raw) > MAX_WIRE_FRAME_BYTES:
        raise WireFormatError("FRAME_TOO_LARGE")
    return raw


def encode_probe(probe: WireProbe) -> bytes:
    obj = {
        "protocolVersion": WIRE_PROTOCOL_VERSION,
        "type": "mirroring.probe",
        "probeId": probe.probe_id,
        "sessionId": probe.session_id,
        "ownerId": probe.owner_id,
        "roomId": probe.room_id,
        "party": probe.party,
        "deviceId": probe.device_id,
        "sequence": probe.sequence,
    }
    _validate_probe_dict(obj)
    return _serialize(obj)


def encode_decision(decision: WireDecision) -> bytes:
    obj = {
        "protocolVersion": WIRE_PROTOCOL_VERSION,
        "type": "mirroring.decision",
        "probeId": decision.probe_id,
        "sessionId": decision.session_id,
        "ownerId": decision.owner_id,
        "roomId": decision.room_id,
        "party": decision.party,
        "deviceId": decision.device_id,
        "state": decision.state,
        "allowed": decision.allowed,
        "reason": decision.reason,
        "sequence": decision.sequence,
        "validForMillis": decision.valid_for_millis,
        "checkIntervalMillis": decision.check_interval_millis,
        "freshnessWasOverdue": decision.freshness_was_overdue,
        "stopLocal": decision.stop_local,
        "clearFrame": decision.clear_frame,
        "stopCapture": decision.stop_capture,
        "autoRestart": decision.auto_restart,
    }
    _validate_decision_dict(obj)
    return _serialize(obj)


def encode_error(error: WireError) -> bytes:
    obj = {
        "protocolVersion": WIRE_PROTOCOL_VERSION,
        "type": "mirroring.error",
        "probeId": error.probe_id,
        "code": error.code,
    }
    _validate_error_dict(obj)
    return _serialize(obj)


def decode_probe(frame: bytes | bytearray | str) -> WireProbe:
    return _validate_probe_dict(_parse_frame(frame))


def decode_decision(frame: bytes | bytearray | str) -> WireDecision:
    return _validate_decision_dict(_parse_frame(frame))


def decode_error(frame: bytes | bytearray | str) -> WireError:
    return _validate_error_dict(_parse_frame(frame))


def _normalize_party(party: MirroringParty | str) -> str:
    try:
        return MirroringParty(party).value
    except (TypeError, ValueError):
        raise MirroringWireAuthenticationError("authenticated party is invalid") from None


def _require_wire_id(value: object) -> str:
    if not isinstance(value, str) or _ID_RE.fullmatch(value) is None:
        raise MirroringWireAuthenticationError("authenticated identity is invalid for wire")
    return value


def _seconds_to_millis(value: object, *, minimum: int, maximum: int) -> int:
    if (
        isinstance(value, bool)
        or not isinstance(value, (int, float))
        or not math.isfinite(value)
    ):
        raise WireFormatError("INVALID_FIELD")
    scaled = Decimal(str(value)) * 1000
    if scaled != scaled.to_integral_value():
        raise WireFormatError("INVALID_FIELD")
    millis = int(scaled)
    if millis < minimum or millis > maximum:
        raise WireFormatError("INVALID_FIELD")
    return millis


class MirroringWireServerAdapter:
    """Hub-side protocol adapter around the existing coordinator.

    Every call requires an explicit ``AuthenticatedMirroringPrincipal`` from the
    authenticated transport boundary. Malformed frames raise
    ``WireFormatError``; identity/coordinator failures return the same bounded
    generic ``mirroring.error`` frame (``code: denied``) without revealing
    whether a session or device exists. No media is accepted or transported.
    """

    def __init__(self, coordinator: MirroringCoordinator) -> None:
        if not isinstance(coordinator, MirroringCoordinator):
            raise TypeError("coordinator must be a MirroringCoordinator")
        self._coordinator = coordinator

    def handle_probe(
        self,
        principal: AuthenticatedMirroringPrincipal,
        frame: bytes | bytearray | str,
    ) -> bytes:
        if not isinstance(principal, AuthenticatedMirroringPrincipal):
            raise MirroringWireAuthenticationError(
                "authenticated transport principal is required"
            )
        principal_owner = _require_wire_id(principal.owner_id)
        principal_room = _require_wire_id(principal.room_id)
        principal_party = _normalize_party(principal.party)
        principal_device = _require_wire_id(principal.device_id)
        probe = decode_probe(frame)
        if (
            probe.owner_id != principal_owner
            or probe.room_id != principal_room
            or probe.party != principal_party
            or probe.device_id != principal_device
        ):
            return encode_error(WireError(probe_id=probe.probe_id, code="denied"))
        try:
            decision = self._coordinator.check_authorization(
                session_id=probe.session_id,
                owner_id=principal_owner,
                room_id=principal_room,
                party=MirroringParty(principal_party),
                device_id=principal_device,
                sequence=probe.sequence,
            )
        except MirroringError:
            return encode_error(WireError(probe_id=probe.probe_id, code="denied"))
        return encode_decision(
            self._wire_decision(probe, decision, principal_party)
        )

    @staticmethod
    def _wire_decision(
        probe: WireProbe,
        decision: AuthorizationDecision,
        authenticated_party: str,
    ) -> WireDecision:
        if (
            decision.session_id != probe.session_id
            or decision.party.value != authenticated_party
            or decision.sequence != probe.sequence
        ):
            raise WireFormatError("INVALID_FIELD")
        allowed = bool(decision.allowed)
        valid_for_millis = _seconds_to_millis(
            decision.valid_for_seconds,
            minimum=1 if allowed else 0,
            maximum=MAX_VALID_FOR_MILLIS,
        )
        check_interval_millis = _seconds_to_millis(
            decision.check_interval_seconds,
            minimum=1,
            maximum=MAX_CHECK_INTERVAL_MILLIS,
        )
        try:
            state = SessionState(decision.state).value
        except (TypeError, ValueError):
            raise WireFormatError("INVALID_FIELD") from None
        reason = decision.reason
        if not isinstance(reason, str) or reason not in _REASON_VALUES:
            raise WireFormatError("INVALID_FIELD")
        return WireDecision(
            probe_id=probe.probe_id,
            session_id=probe.session_id,
            owner_id=probe.owner_id,
            room_id=probe.room_id,
            party=authenticated_party,
            device_id=probe.device_id,
            state=state,
            allowed=allowed,
            reason=reason,
            sequence=decision.sequence,
            valid_for_millis=valid_for_millis,
            check_interval_millis=check_interval_millis,
            freshness_was_overdue=bool(decision.freshness_was_overdue),
            stop_local=bool(decision.stop_local),
            clear_frame=bool(decision.clear_frame),
            stop_capture=bool(decision.stop_capture),
            auto_restart=bool(decision.auto_restart),
        )


class MirroringWireEndpointAdapter:
    """Device-side wire adapter around the existing endpoint cutoff guard.

    The boundary is supplied by the authenticated transport, never decoded from
    a frame. Probe replies are bound to locally recorded probe send time so a
    delayed reply cannot extend authorization past five seconds from send time.
    No media callbacks extend authorization and no media is carried here.
    """

    def __init__(
        self,
        boundary: AuthenticatedMirroringEndpoint,
        *,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        if not isinstance(boundary, AuthenticatedMirroringEndpoint):
            raise MirroringWireAuthenticationError(
                "authenticated endpoint boundary is required"
            )
        self._boundary = AuthenticatedMirroringEndpoint(
            session_id=_require_wire_id(boundary.session_id),
            owner_id=_require_wire_id(boundary.owner_id),
            room_id=_require_wire_id(boundary.room_id),
            party=_normalize_party(boundary.party),
            device_id=_require_wire_id(boundary.device_id),
        )
        self._guard = EndpointCutoffGuard(
            session_id=self._boundary.session_id,
            party=self._boundary.party,
            clock=clock,
        )

    @property
    def boundary(self) -> AuthenticatedMirroringEndpoint:
        return self._boundary

    @property
    def guard(self) -> EndpointCutoffGuard:
        return self._guard

    def begin_probe(
        self,
        probe_id: str,
        *,
        now: float | None = None,
    ) -> WireProbe:
        sequence = self._guard.begin_probe(probe_id, now=now)
        return WireProbe(
            probe_id=probe_id,
            session_id=self._boundary.session_id,
            owner_id=self._boundary.owner_id,
            room_id=self._boundary.room_id,
            party=self._boundary.party,
            device_id=self._boundary.device_id,
            sequence=sequence,
        )

    def accept_decision(
        self,
        frame: bytes | bytearray | str,
        *,
        now: float | None = None,
    ) -> bool:
        decoded = decode_decision(frame)
        if decoded.session_id != self._boundary.session_id:
            raise MirroringWireBindingError("WRONG_SESSION")
        if decoded.owner_id != self._boundary.owner_id:
            raise MirroringWireBindingError("WRONG_OWNER")
        if decoded.room_id != self._boundary.room_id:
            raise MirroringWireBindingError("WRONG_ROOM")
        if decoded.device_id != self._boundary.device_id:
            raise MirroringWireBindingError("WRONG_DEVICE")
        if decoded.party != self._boundary.party:
            raise MirroringWireBindingError("WRONG_PARTY")
        decision = AuthorizationDecision(
            session_id=decoded.session_id,
            party=MirroringParty(decoded.party),
            state=SessionState(decoded.state),
            allowed=decoded.allowed,
            reason=decoded.reason,
            sequence=decoded.sequence,
            checked_at_mono=0.0,
            valid_for_seconds=decoded.valid_for_millis / 1000.0,
            check_interval_seconds=decoded.check_interval_millis / 1000.0,
            authorization_deadline_mono=None,
            next_check_due_mono=None,
            freshness_was_overdue=decoded.freshness_was_overdue,
            stop_local=decoded.stop_local,
            clear_frame=decoded.clear_frame,
            stop_capture=decoded.stop_capture,
            auto_restart=decoded.auto_restart,
        )
        return self._guard.accept_decision(
            decision,
            probe_id=decoded.probe_id,
            now=now,
        )

    def media_allowed(self, now: float | None = None) -> bool:
        return self._guard.media_allowed(now=now)

    def should_cutoff(self, now: float | None = None) -> bool:
        return self._guard.should_cutoff(now=now)

    def refresh_due(self, now: float | None = None) -> bool:
        return self._guard.refresh_due(now=now)

    def stop(self, reason: str) -> None:
        self._guard.stop(reason)
