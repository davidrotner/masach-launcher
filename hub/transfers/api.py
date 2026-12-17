"""Masach 2.2 JPEG/PNG/MP4 transfer HTTP/WSS integration.

This module is the only bridge between the aiohttp hub and the isolated
temporary transfer storage engine, the bounded offline image worker and the
bounded offline MP4 video worker.  It keeps all media out of the event loop:
completion hashes/opens the engine's private read-only FD and runs the
sandboxed worker in a thread, then submits evidence bound to the engine's
actual full-file SHA-256 and size. Video verification concurrency is bounded
so one CPU is not oversubscribed by parallel full decodes.

No media bytes, client file names, paths, hashes, or validation detail are
logged.  Any TransferError is mapped to the existing closed error envelope by
the web layer using fixed reason codes only.
"""

from __future__ import annotations

import asyncio
import functools
import json
import time
from dataclasses import dataclass
from datetime import timedelta
from pathlib import Path
from typing import Any

from ..util import ApiError, iso, make_id, now_dt, now_iso
from . import video as video_module
from .engine import ContentHandle, MaintenanceReport, TransferStorageEngine, utc_now
from .models import (
    ALLOWED_MEDIA_TYPES,
    ID_PATTERN,
    ActorAuthorization,
    CompleteTransferRequest,
    CreateTransferRequest,
    GuestSingleItemScope,
    MediaType,
    ReceiverAuthorization,
    Role,
    TargetDeviceBinding,
    TransferError,
    TransferKind,
    TransferLimits,
    TransferState,
    format_timestamp,
    unsupported,
)
from .worker import WorkerResult, make_validation_evidence, verify_fd
from .video import (
    VideoWorkerResult,
    make_validation_evidence as make_video_validation_evidence,
)
from .video import validator as video_validator_module

_IMAGE_TYPES = frozenset({MediaType.IMAGE_JPEG, MediaType.IMAGE_PNG})
_VIDEO_TYPES = frozenset({MediaType.VIDEO_MP4})
DEFAULT_VIDEO_VERIFICATION_CONCURRENCY = 1
MAX_CONCURRENT_VIDEO_VERIFICATIONS = DEFAULT_VIDEO_VERIFICATION_CONCURRENCY
# Kept as a module attribute so tests/callers can substitute or spy on the
# video worker call; the default delegates to hub.transfers.video.verify_fd.
_DEFAULT_VERIFY_VIDEO_FD = video_module.verify_fd
_DEFAULT_VALIDATOR_VERIFY_FD = video_validator_module.verify_fd
verify_video_fd = _DEFAULT_VERIFY_VIDEO_FD


@dataclass
class _PendingGuestApproval:
    approval_id: str
    fingerprint: str
    device_id: str
    room_id: str
    grant_id: str
    session_id: str
    media_type: str
    size_bytes: int
    sha256: str
    expires_mono: float
    expires_at: str
    status: str = "pending"  # pending | approved | rejected
    decided_at: str | None = None


class TransferGateway:
    """Authenticated transfer operations for one Hub instance."""

    def __init__(
        self,
        hub: Any,
        *,
        limits: TransferLimits | None = None,
        clock=utc_now,
        disk_free_bytes=None,
        video_verification_concurrency: int = DEFAULT_VIDEO_VERIFICATION_CONCURRENCY,
    ) -> None:
        if (
            isinstance(video_verification_concurrency, bool)
            or not isinstance(video_verification_concurrency, int)
            or video_verification_concurrency < 1
        ):
            raise ValueError("video_verification_concurrency must be a positive integer")
        self.hub = hub
        self.video_verification_concurrency = video_verification_concurrency
        self._video_semaphore: asyncio.Semaphore | None = None
        kwargs: dict[str, Any] = {"clock": clock, "validator": None}
        if limits is not None:
            kwargs["limits"] = limits
        if disk_free_bytes is not None:
            kwargs["disk_free_bytes"] = disk_free_bytes
        # The engine is always created without a synchronous validator so the
        # server cannot bypass the sandbox worker or decode in the hub process.
        self.engine = TransferStorageEngine(
            Path(hub.config.data_dir) / "incoming-transfers",
            **kwargs,
        )
        self._transfer_meta: dict[str, dict[str, Any]] = {}
        self._guest_transfers: dict[str, dict[str, Any]] = {}
        self._guest_pending: dict[str, _PendingGuestApproval] = {}
        self._guest_pending_by_key: dict[tuple[str, str, str], str] = {}
        self._pending_ready: dict[str, dict[str, dict[str, Any]]] = {}
        self._ready_announced: set[str] = set()
        # One background verification task per transfer id.  Repeating a
        # complete request while verifying must attach to this task instead of
        # launching a duplicate worker.
        self._verification_tasks: dict[str, asyncio.Task[None]] = {}

    # ------------------------------------------------------------------
    # Lifecycle and maintenance hooks
    # ------------------------------------------------------------------
    @property
    def max_chunk_bytes(self) -> int:
        return self.engine.limits.max_chunk_bytes

    def close(self) -> None:
        self._cancel_all_verifications()
        self._guest_pending.clear()
        self._guest_pending_by_key.clear()
        self._pending_ready.clear()
        self._ready_announced.clear()
        self._guest_transfers.clear()
        self._transfer_meta.clear()
        self._video_semaphore = None
        if not self.engine.closed:
            self.engine.close()

    def sweep(self) -> None:
        if self.engine.closed:
            return
        report = self.engine.sweep()
        self._cancel_verifications(report.affected_transfer_ids)
        self._purge_guest_pending()
        # A terminal/expired guest transfer releases its one-time grant.
        ended: list[str] = []
        for transfer_id, meta in list(self._guest_transfers.items()):
            if not self.engine.is_live_transfer(transfer_id):
                ended.append(transfer_id)
        for transfer_id in ended:
            self._end_guest_grant(transfer_id)
        for device_id, pending in list(self._pending_ready.items()):
            for transfer_id in list(pending):
                if not self.engine.is_live_transfer(transfer_id):
                    pending.pop(transfer_id, None)
                    self._ready_announced.discard(transfer_id)
            if not pending:
                self._pending_ready.pop(device_id, None)

    def _prune_notifications(self) -> None:
        for device_id, pending in list(self._pending_ready.items()):
            for transfer_id in list(pending):
                if not self.engine.is_live_transfer(transfer_id):
                    pending.pop(transfer_id, None)
                    self._ready_announced.discard(transfer_id)
            if not pending:
                self._pending_ready.pop(device_id, None)

    def revoke_grant(self, grant_id: str):
        self._drop_pending_for(grant_id=grant_id)
        for transfer_id, meta in list(self._guest_transfers.items()):
            if meta["grant_id"] == grant_id:
                self._guest_transfers.pop(transfer_id, None)
        report = self.engine.revoke_grant(grant_id)
        self._cancel_verifications(report.affected_transfer_ids)
        self._prune_notifications()
        return report

    def revoke_session(self, session_id: str):
        self._drop_pending_for(session_id=session_id)
        for transfer_id, meta in list(self._guest_transfers.items()):
            if meta["session_id"] == session_id:
                self._guest_transfers.pop(transfer_id, None)
        report = self.engine.revoke_session(session_id)
        self._cancel_verifications(report.affected_transfer_ids)
        self._prune_notifications()
        return report

    def revoke_device(self, device_id: str):
        self._drop_pending_for(device_id=device_id)
        for transfer_id, meta in list(self._guest_transfers.items()):
            if meta["device_id"] == device_id:
                self._guest_transfers.pop(transfer_id, None)
        report = self.engine.revoke_device(device_id)
        self._cancel_verifications(report.affected_transfer_ids)
        self._pending_ready.pop(device_id, None)
        for tid in list(self._ready_announced):
            if not self.engine.is_live_transfer(tid):
                self._ready_announced.discard(tid)
        self._prune_notifications()
        return report

    def revoke_room(self, room_id: str):
        for approval_id, pending in list(self._guest_pending.items()):
            if pending.room_id == room_id:
                self._remove_guest_pending(approval_id)
        report = self.engine.revoke_room(room_id)
        self._cancel_verifications(report.affected_transfer_ids)
        self._prune_notifications()
        return report

    def _drop_pending_for(
        self,
        *,
        grant_id: str | None = None,
        session_id: str | None = None,
        device_id: str | None = None,
    ) -> None:
        for approval_id, pending in list(self._guest_pending.items()):
            if (
                (grant_id is not None and pending.grant_id == grant_id)
                or (session_id is not None and pending.session_id == session_id)
                or (device_id is not None and pending.device_id == device_id)
            ):
                self._remove_guest_pending(approval_id)

    def _remove_guest_pending(self, approval_id: str) -> None:
        pending = self._guest_pending.pop(approval_id, None)
        if pending is None:
            return
        key = (pending.grant_id, pending.device_id, pending.fingerprint)
        if self._guest_pending_by_key.get(key) == approval_id:
            self._guest_pending_by_key.pop(key, None)

    def _purge_guest_pending(self) -> None:
        now_mono = time.monotonic()
        for approval_id, pending in list(self._guest_pending.items()):
            if now_mono >= pending.expires_mono:
                self._remove_guest_pending(approval_id)

    # ------------------------------------------------------------------
    # Authorization / capability helpers
    # ------------------------------------------------------------------
    @staticmethod
    def _session_id(ctx: dict[str, Any]) -> str:
        sess = ctx.get("session") or {}
        return str(sess.get("session_id") or ctx.get("token_hash") or "")

    @staticmethod
    def _scope(grant: dict[str, Any]) -> dict[str, Any]:
        try:
            parsed = json.loads(grant.get("scope_json") or "{}")
        except Exception:
            return {}
        return parsed if isinstance(parsed, dict) else {}

    @staticmethod
    def _permissions(grant: dict[str, Any]) -> frozenset[str]:
        try:
            parsed = json.loads(grant.get("permissions_json") or "[]")
        except Exception:
            return frozenset()
        if not isinstance(parsed, list):
            return frozenset()
        return frozenset(item for item in parsed if isinstance(item, str))

    def _actor_from_grant(
        self,
        grant: dict[str, Any],
        session_id: str,
        *,
        guest_approved: bool = False,
    ) -> ActorAuthorization:
        scope = self._scope(grant)
        role = grant["role"]
        guest_scope = None
        if role == "guest_share":
            guest_scope = GuestSingleItemScope(
                kind=scope.get("kind", ""),
                remaining_items=scope.get("remainingItems", -1),
                requires_tv_approval_per_item=scope.get(
                    "requiresTvApprovalPerItem", False
                ),
            )
        return ActorAuthorization(
            role=role,
            room_id=grant["room_id"],
            grant_id=grant["grant_id"],
            permissions=self._permissions(grant),
            session_id=session_id or None,
            guest_scope=guest_scope,
            guest_approved=guest_approved,
        )

    def _create_context(
        self, ctx: dict[str, Any], device_id: str
    ) -> tuple[dict[str, Any], dict[str, Any]]:
        device = self.hub.store.fetchone(
            "SELECT * FROM devices WHERE id=?", (device_id,)
        )
        if not device or device.get("revoked_at"):
            raise ApiError("not_found")
        grants = self.hub._active_grants_for_session(ctx)
        matching = [
            g for g in grants
            if g["device_id"] == device_id
            and g["room_id"] == device["room_id"]
            and g["status"] == "active"
        ]
        if not matching:
            raise ApiError("not_found")
        owner = next(
            (
                g for g in matching
                if g["role"] == "room_owner"
                and "transfer.create" in self._permissions(g)
            ),
            None,
        )
        if owner is not None:
            return device, owner
        guest = next((g for g in matching if g["role"] == "guest_share"), None)
        if guest is not None:
            return device, guest
        raise ApiError("forbidden")

    def _resolve_transfer_actor(
        self, ctx: dict[str, Any], transfer_id: str
    ) -> tuple[ActorAuthorization, dict[str, Any]]:
        meta = self._transfer_meta.get(transfer_id)
        if meta is None:
            raise ApiError("not_found")
        grants = self.hub._active_grants_for_session(ctx)
        same_room = [g for g in grants if g["room_id"] == meta["room_id"]]
        if not same_room:
            raise ApiError("not_found")
        grant = next(
            (g for g in same_room if g["grant_id"] == meta["grant_id"]), None
        )
        if grant is None:
            raise ApiError("forbidden")
        session_id = self._session_id(ctx)
        if session_id != meta["session_id"]:
            raise ApiError("forbidden")
        guest = bool(meta.get("guest"))
        if guest and grant["role"] != "guest_share":
            raise ApiError("forbidden")
        if not guest and grant["role"] != "room_owner":
            raise ApiError("forbidden")
        actor = self._actor_from_grant(
            grant, session_id, guest_approved=guest
        )
        return actor, meta

    def _device_capabilities(self, device_id: str) -> dict[str, Any] | None:
        row = self.hub.store.fetchone(
            "SELECT state_json, capabilities_json, revoked_at FROM devices WHERE id=?",
            (device_id,),
        )
        if not row or row.get("revoked_at"):
            return None
        caps: Any = None
        raw_state = row.get("state_json")
        if raw_state:
            try:
                state = json.loads(raw_state)
            except Exception:
                state = None
            if isinstance(state, dict) and isinstance(state.get("capabilities"), dict):
                caps = state["capabilities"]
        if caps is None and row.get("capabilities_json"):
            try:
                caps = json.loads(row["capabilities_json"])
            except Exception:
                caps = None
        return caps if isinstance(caps, dict) else None

    def device_supports_image_transfers(self, device_id: str) -> bool:
        caps = self._device_capabilities(device_id)
        if caps is None:
            return False
        transfers = caps.get("transfers")
        if not isinstance(transfers, dict):
            return False
        return (
            transfers.get("supported") is True
            and transfers.get("images") is True
        )

    def device_supports_video_transfers(self, device_id: str) -> bool:
        # Strict opt-in: an images-only TV (video absent or false) must never
        # receive or fetch video transfers.
        caps = self._device_capabilities(device_id)
        if caps is None:
            return False
        transfers = caps.get("transfers")
        if not isinstance(transfers, dict):
            return False
        return (
            transfers.get("supported") is True
            and transfers.get("video") is True
        )

    def device_supports_media_transfers(
        self, device_id: str, media_type: MediaType | str
    ) -> bool:
        try:
            normalized = (
                media_type
                if isinstance(media_type, MediaType)
                else MediaType(media_type)
            )
        except (TypeError, ValueError):
            return False
        if normalized in _IMAGE_TYPES:
            return self.device_supports_image_transfers(device_id)
        if normalized in _VIDEO_TYPES:
            return self.device_supports_video_transfers(device_id)
        return False

    def _require_capability(
        self, device_id: str, media_type: MediaType | str
    ) -> None:
        if not self.device_supports_media_transfers(device_id, media_type):
            raise ApiError("not_supported", status=409)

    @staticmethod
    def _target_binding(device: dict[str, Any]) -> TargetDeviceBinding:
        revoked = bool(device.get("revoked_at"))
        return TargetDeviceBinding(
            device_id=device["id"],
            room_id=device["room_id"],
            active=not revoked,
            revoked=revoked,
        )

    @staticmethod
    def _validate_media_request(request: CreateTransferRequest) -> None:
        try:
            kind = (
                request.kind
                if isinstance(request.kind, TransferKind)
                else TransferKind(request.kind)
            )
            media_type = (
                request.media_type
                if isinstance(request.media_type, MediaType)
                else MediaType(request.media_type)
            )
        except (TypeError, ValueError):
            raise unsupported("unsupported_media_type")
        if media_type not in ALLOWED_MEDIA_TYPES.get(kind, frozenset()):
            raise unsupported("unsupported_media_type")

    # ------------------------------------------------------------------
    # Transfer create (owner + explicitly approved single-item guest)
    # ------------------------------------------------------------------
    async def create_transfer(
        self, ctx: dict[str, Any], device_id: str, body: Any
    ) -> dict[str, Any]:
        device, grant = self._create_context(ctx, device_id)
        request = CreateTransferRequest.from_mapping(body)
        self._validate_media_request(request)
        self._require_capability(device_id, request.media_type)
        if grant["role"] == "room_owner":
            actor = self._actor_from_grant(
                grant, self._session_id(ctx)
            )
            created = self.engine.create_transfer(
                actor, self._target_binding(device), request
            )
            self._transfer_meta[created.transfer_id] = {
                "room_id": grant["room_id"],
                "grant_id": grant["grant_id"],
                "session_id": self._session_id(ctx),
                "device_id": device_id,
                "guest": False,
                "kind": request.kind.value,
                "media_type": request.media_type.value,
            }
            self.hub.audit("transfer.create", "ok")
            return created.to_dict()
        return await self._create_guest_transfer(ctx, device, grant, request)

    async def _create_guest_transfer(
        self,
        ctx: dict[str, Any],
        device: dict[str, Any],
        grant: dict[str, Any],
        request: CreateTransferRequest,
    ) -> dict[str, Any]:
        scope = self._scope(grant)
        if (
            scope.get("kind") != "single_link_item"
            or isinstance(scope.get("remainingItems"), bool)
            or not isinstance(scope.get("remainingItems"), int)
            or scope.get("remainingItems") != 1
            or scope.get("requiresTvApprovalPerItem") is not True
        ):
            raise ApiError("forbidden")
        session_id = self._session_id(ctx)
        fingerprint = self.hub._fingerprint({
            "deviceId": device["id"],
            "roomId": grant["room_id"],
            "grantId": grant["grant_id"],
            "kind": request.kind.value,
            "mediaType": request.media_type.value,
            "sizeBytes": request.size_bytes,
            "sha256": request.sha256,
        })
        key = (grant["grant_id"], device["id"], fingerprint)
        self._purge_guest_pending()
        existing_id = self._guest_pending_by_key.get(key)
        existing = self._guest_pending.get(existing_id) if existing_id else None
        if existing is not None:
            if existing.status == "pending":
                raise ApiError(
                    "forbidden",
                    details={
                        "reason": "guest_approval_required",
                        "approvalId": existing.approval_id,
                        "expiresAt": existing.expires_at,
                    },
                )
            if existing.status == "rejected":
                self._remove_guest_pending(existing.approval_id)
                raise ApiError(
                    "forbidden", details={"reason": "guest_approval_rejected"}
                )
            if existing.status == "approved":
                # Recheck the live grant once more before consuming approval.
                fresh_grant = self.hub.store.fetchone(
                    "SELECT * FROM grants WHERE grant_id=? AND status='active'",
                    (grant["grant_id"],),
                )
                fresh_scope = self._scope(fresh_grant) if fresh_grant else {}
                if (
                    fresh_grant is None
                    or fresh_grant.get("device_id") != device["id"]
                    or fresh_grant.get("room_id") != device["room_id"]
                    or fresh_scope.get("kind") != "single_link_item"
                    or fresh_scope.get("remainingItems") != 1
                    or fresh_scope.get("requiresTvApprovalPerItem") is not True
                ):
                    self._remove_guest_pending(existing.approval_id)
                    raise ApiError("forbidden")
                self._require_capability(device["id"], request.media_type)
                actor = self._actor_from_grant(
                    fresh_grant, session_id, guest_approved=True
                )
                created = self.engine.create_transfer(
                    actor, self._target_binding(device), request
                )
                self._remove_guest_pending(existing.approval_id)
                # Reserve the single item so it cannot create/open a second.
                updated_scope = dict(fresh_scope)
                updated_scope["remainingItems"] = 0
                self.hub.store.execute(
                    "UPDATE grants SET scope_json=? WHERE grant_id=? AND status='active'",
                    (json.dumps(updated_scope, ensure_ascii=False, separators=(",", ":")), fresh_grant["grant_id"]),
                )
                self._transfer_meta[created.transfer_id] = {
                    "room_id": grant["room_id"],
                    "grant_id": grant["grant_id"],
                    "session_id": session_id,
                    "device_id": device["id"],
                    "guest": True,
                    "kind": request.kind.value,
                    "media_type": request.media_type.value,
                }
                self._guest_transfers[created.transfer_id] = {
                    "grant_id": grant["grant_id"],
                    "session_id": session_id,
                    "room_id": grant["room_id"],
                    "device_id": device["id"],
                }
                self.hub.audit("transfer.create", "ok")
                return created.to_dict()
        conn = self.hub._connection_online(device["id"])
        if conn is None:
            raise ApiError("device_unavailable")
        approval_id = make_id("trappr")
        timeout = float(getattr(self.hub.timing, "transfer_guest_approval_seconds", 30.0))
        expires_mono = time.monotonic() + timeout
        expires_at = format_timestamp(now_dt() + timedelta(seconds=timeout))
        pending = _PendingGuestApproval(
            approval_id=approval_id,
            fingerprint=fingerprint,
            device_id=device["id"],
            room_id=device["room_id"],
            grant_id=grant["grant_id"],
            session_id=session_id,
            media_type=request.media_type.value,
            size_bytes=request.size_bytes,
            sha256=request.sha256,
            expires_mono=expires_mono,
            expires_at=expires_at,
        )
        self._guest_pending[approval_id] = pending
        self._guest_pending_by_key[key] = approval_id
        sent = await self.hub._send_ws(conn, {
            "type": "transfer.approval_required",
            "protocolVersion": "1.0",
            "connectionId": conn.connection_id,
            "targetInstanceId": conn.instance_id,
            "requestId": approval_id,
            "role": "guest_share",
            "grantId": grant["grant_id"],
            "approvalMode": "tv_physical_per_item",
            "mediaType": request.media_type.value,
            "sizeBytes": request.size_bytes,
            "sha256": request.sha256,
        })
        if not sent:
            self._remove_guest_pending(approval_id)
            raise ApiError("device_unavailable")
        self.hub.audit("transfer.guest_approval", "rejected")
        raise ApiError(
            "forbidden",
            details={
                "reason": "guest_approval_required",
                "approvalId": approval_id,
                "expiresAt": expires_at,
            },
        )

    def tv_decide_guest_approval(
        self,
        device: dict[str, Any],
        request_id: str,
        body: dict[str, Any],
    ) -> dict[str, Any]:
        if (
            body.get("physicalRemoteConfirmed") is not True
            or body.get("approvalChannel") != "physical_remote_local_modal"
        ):
            raise ApiError("invalid_request")
        decision = body.get("decision")
        if decision not in ("approve", "reject"):
            raise ApiError("invalid_request")
        self._purge_guest_pending()
        pending = self._guest_pending.get(request_id)
        if (
            pending is None
            or pending.device_id != device["id"]
            or pending.room_id != device["room_id"]
        ):
            raise ApiError("not_found")
        if pending.status != "pending":
            raise ApiError("conflict")
        # Require the approving TV to still advertise capability for this
        # exact pending media type (video requires explicit video=true).
        if not self.device_supports_media_transfers(
            device["id"], pending.media_type
        ):
            raise ApiError("not_supported", status=409)
        pending.status = "approved" if decision == "approve" else "rejected"
        pending.decided_at = now_iso()
        self.hub.audit("transfer.guest_approval", "ok")
        return {
            "protocolVersion": "1.0",
            "requestId": request_id,
            "decision": decision,
            "decidedAt": pending.decided_at,
        }

    # ------------------------------------------------------------------
    # Owner/guest transfer operations
    # ------------------------------------------------------------------
    def get_status(self, ctx: dict[str, Any], transfer_id: str) -> dict[str, Any]:
        actor, _meta = self._resolve_transfer_actor(ctx, transfer_id)
        response = self.engine.get_status(actor, transfer_id)
        if response.state in (
            TransferState.REJECTED,
            TransferState.EXPIRED,
            TransferState.CANCELLED,
        ):
            # Lazy expiry while a worker is still running must stop its task
            # from ever submitting late evidence.
            self._cancel_verification(transfer_id)
        return response.to_dict()

    def put_chunk(
        self,
        ctx: dict[str, Any],
        transfer_id: str,
        content_range: str | None,
        chunk_sha256: str | None,
        data: bytes,
    ) -> dict[str, Any]:
        actor, _meta = self._resolve_transfer_actor(ctx, transfer_id)
        if not isinstance(content_range, str) or not content_range:
            raise ApiError("invalid_request")
        if not isinstance(chunk_sha256, str) or not chunk_sha256:
            raise ApiError("invalid_request")
        response = self.engine.put_chunk(
            actor, transfer_id, content_range, chunk_sha256, data
        )
        return response.to_dict()

    def cancel_transfer(
        self, ctx: dict[str, Any], transfer_id: str
    ) -> dict[str, Any]:
        actor, meta = self._resolve_transfer_actor(ctx, transfer_id)
        response = self.engine.cancel_transfer(actor, transfer_id)
        self._cancel_verification(transfer_id)
        self._drop_ready_notification(transfer_id, meta.get("device_id"))
        if meta.get("guest"):
            self._end_guest_grant(transfer_id)
        self.hub.audit("transfer.cancel", "ok")
        return response.to_dict()

    def _cancel_verification(self, transfer_id: str) -> None:
        task = self._verification_tasks.get(transfer_id)
        if task is not None and not task.done():
            task.cancel()

    def _cancel_verifications(self, transfer_ids: Any) -> None:
        for transfer_id in transfer_ids or ():
            self._cancel_verification(transfer_id)

    def _cancel_all_verifications(self) -> None:
        for task in list(self._verification_tasks.values()):
            if not task.done():
                task.cancel()
        self._verification_tasks.clear()

    def _verification_task_done(
        self, transfer_id: str, task: "asyncio.Task[None]"
    ) -> None:
        if self._verification_tasks.get(transfer_id) is task:
            self._verification_tasks.pop(transfer_id, None)
        if task.cancelled():
            return
        try:
            task.exception()
        except BaseException:
            pass

    def _video_semaphore_for_loop(self) -> asyncio.Semaphore:
        if self._video_semaphore is None:
            self._video_semaphore = asyncio.Semaphore(
                self.video_verification_concurrency
            )
        return self._video_semaphore

    @staticmethod
    def _video_worker() -> Any:
        if verify_video_fd is not _DEFAULT_VERIFY_VIDEO_FD:
            return verify_video_fd
        if video_module.verify_fd is not _DEFAULT_VERIFY_VIDEO_FD:
            return video_module.verify_fd
        if video_validator_module.verify_fd is not _DEFAULT_VALIDATOR_VERIFY_FD:
            return video_validator_module.verify_fd
        return video_module.verify_fd

    async def _run_worker_off_loop(
        self, source: Any, *, video: bool
    ) -> Any:
        """Run one worker without losing the semaphore/fd on cancellation.

        If the awaiting verification task is cancelled (cancel, logout,
        revoke, stop, expiry, shutdown), the worker thread cannot be killed.
        Its concurrency slot remains held and its read-only source FD remains
        open until the thread actually finishes; the late result is discarded
        and never submitted to the engine gate.
        """
        semaphore = self._video_semaphore_for_loop() if video else None
        if semaphore is not None:
            try:
                await semaphore.acquire()
            except BaseException:
                source.close()
                raise
        worker = self._video_worker() if video else verify_fd
        loop = asyncio.get_running_loop()
        try:
            future = loop.run_in_executor(
                None,
                functools.partial(
                    worker,
                    source.fd,
                    source.media_type,
                    declared_size=source.size_bytes,
                ),
            )
        except BaseException:
            source.close()
            if semaphore is not None:
                semaphore.release()
            raise
        released = False

        def finish() -> None:
            nonlocal released
            if released:
                return
            released = True
            source.close()
            if semaphore is not None:
                semaphore.release()

        error_result = (
            VideoWorkerResult.rejected("worker_exception")
            if video
            else WorkerResult.rejected("worker_exception")
        )
        result = error_result
        try:
            result = await asyncio.shield(future)
        except asyncio.CancelledError:
            def finish_later(done_future: Any) -> None:
                if not done_future.cancelled():
                    try:
                        done_future.exception()
                    except BaseException:
                        pass
                finish()

            future.add_done_callback(finish_later)
            raise
        except Exception:
            result = error_result
        finish()
        return result

    async def _verify_source_off_loop(
        self, source: Any
    ) -> Any:
        """Run the bounded offline worker for one read-only engine FD."""
        video = source.media_type in _VIDEO_TYPES
        result = await self._run_worker_off_loop(source, video=video)
        if video:
            return make_video_validation_evidence(
                result,
                transfer_id=source.transfer_id,
                sha256=source.sha256,
                size_bytes=source.size_bytes,
                media_type=source.media_type,
            )
        return make_validation_evidence(
            result,
            transfer_id=source.transfer_id,
            sha256=source.sha256,
            size_bytes=source.size_bytes,
            media_type=source.media_type,
        )

    def _fail_closed_evidence(
        self,
        *,
        transfer_id: str,
        sha256: str,
        size_bytes: int,
        media_type: MediaType,
    ) -> Any:
        if media_type in _VIDEO_TYPES:
            return make_video_validation_evidence(
                VideoWorkerResult.rejected("worker_exception"),
                transfer_id=transfer_id,
                sha256=sha256,
                size_bytes=size_bytes,
                media_type=media_type,
            )
        return make_validation_evidence(
            WorkerResult.rejected("worker_exception"),
            transfer_id=transfer_id,
            sha256=sha256,
            size_bytes=size_bytes,
            media_type=media_type,
        )

    async def _run_verification(
        self, actor: ActorAuthorization, meta: dict[str, Any], transfer_id: str
    ) -> None:
        try:
            source = self.engine.open_verification_source(actor, transfer_id)
        except TransferError:
            return
        bindings = {
            "transfer_id": source.transfer_id,
            "sha256": source.sha256,
            "size_bytes": source.size_bytes,
            "media_type": source.media_type,
        }
        try:
            # Evidence is bound to the engine's actual full-object SHA-256/
            # size, never client-provided fields.  Both image and video workers
            # run outside the event loop; video uses the single-concurrency
            # semaphore.  The source FD is closed only after the worker thread
            # finishes, including cancellation during a running worker.
            evidence = await self._verify_source_off_loop(source)
        except asyncio.CancelledError:
            raise
        except Exception:
            evidence = self._fail_closed_evidence(**bindings)
        try:
            response = self.engine.submit_validation_result(evidence)
        except TransferError:
            # Cancelled/revoked/expired/stopped while verifying: never
            # resurrect terminal state or publish a receipt.
            return
        await self._finalize_complete_response(response, meta)

    async def _finalize_complete_response(
        self, response: Any, meta: dict[str, Any]
    ) -> None:
        transfer_id = response.transfer_id
        if (
            response.state is TransferState.READY_FOR_TARGET
            and response.receipt is not None
        ):
            self.hub.audit("transfer.complete", "ok")
            await self._announce_ready(
                response.receipt.to_dict(), response.device_id, meta
            )
        elif response.state is TransferState.REJECTED:
            self.hub.audit("transfer.complete", "rejected")
            self._drop_ready_notification(
                transfer_id, meta.get("device_id")
            )
            if meta.get("guest"):
                self._end_guest_grant(transfer_id)
        elif response.state is TransferState.EXPIRED:
            self.hub.audit("transfer.complete", "expired")
            self._drop_ready_notification(
                transfer_id, meta.get("device_id")
            )
            if meta.get("guest"):
                self._end_guest_grant(transfer_id)

    async def complete_transfer(
        self, ctx: dict[str, Any], transfer_id: str, body: Any
    ) -> dict[str, Any]:
        actor, meta = self._resolve_transfer_actor(ctx, transfer_id)
        request = CompleteTransferRequest.from_mapping(body)
        # Full-file SHA-256/size is verified off the event loop and bounded.
        response = await asyncio.to_thread(
            self.engine.complete_transfer, actor, transfer_id, request
        )
        if response.state is TransferState.VERIFYING:
            # Quick 202: start one background verification task and let the
            # client poll GET /v1/transfers/{id} with a bounded timeout.
            existing = self._verification_tasks.get(transfer_id)
            if existing is None:
                task = asyncio.create_task(
                    self._run_verification(actor, meta, transfer_id)
                )
                self._verification_tasks[transfer_id] = task
                task.add_done_callback(
                    functools.partial(self._verification_task_done, transfer_id)
                )
            return response.to_dict()
        if response.state in (
            TransferState.REJECTED,
            TransferState.EXPIRED,
            TransferState.CANCELLED,
        ):
            self._cancel_verification(transfer_id)
        await self._finalize_complete_response(response, meta)
        return response.to_dict()

    # ------------------------------------------------------------------
    # Target TV mTLS content + notification
    # ------------------------------------------------------------------
    def open_content_for_tv(
        self, device: dict[str, Any], transfer_id: str
    ) -> ContentHandle:
        row = self.hub.store.fetchone(
            "SELECT * FROM devices WHERE id=?", (device["id"],)
        )
        if not row or row.get("revoked_at"):
            raise ApiError("forbidden")
        meta = self._transfer_meta.get(transfer_id)
        media_type = (meta or {}).get("media_type")
        if not isinstance(media_type, str):
            # Preserve the legacy image-only gate for unknown/legacy ids;
            # the engine still returns generic 404/403 for foreign targets.
            media_type = MediaType.IMAGE_PNG.value
        if not self.device_supports_media_transfers(device["id"], media_type):
            raise ApiError("not_supported", status=409)
        receiver = ReceiverAuthorization(
            device_id=row["id"],
            room_id=row["room_id"],
            cert_active=row.get("revoked_at") is None,
            revoked=bool(row.get("revoked_at")),
        )
        return self.engine.open_content(receiver, transfer_id)

    async def content_delivered(
        self, transfer_id: str, device_id: str, *, complete: bool = True
    ) -> None:
        meta = self._transfer_meta.get(transfer_id)
        if meta is None or meta.get("device_id") != device_id:
            return
        self._drop_ready_notification(transfer_id, device_id)
        if meta.get("media_type") == MediaType.VIDEO_MP4.value:
            # Video players seek with multiple single-range GETs under the
            # same ready receipt. Never consume the receipt/grant or delete
            # temp bytes after the first range; cleanup happens on explicit
            # stop, disconnect, cancel, expiry or revocation.
            self.hub.audit("transfer.content", "ok")
            return
        if not complete:
            # An image range response is not full delivery/consumption.
            self.hub.audit("transfer.content", "ok")
            return
        if meta.get("guest"):
            self._end_guest_grant(transfer_id)
        self.hub.audit("transfer.content", "ok")

    async def _announce_ready(
        self,
        receipt: dict[str, Any],
        device_id: str,
        meta: dict[str, Any],
    ) -> None:
        transfer_id = receipt["transferId"]
        if transfer_id in self._ready_announced:
            return
        self._ready_announced.add(transfer_id)
        item = {
            "roomId": meta["room_id"],
            "requesterRole": "guest_share" if meta.get("guest") else "room_owner",
            "receipt": dict(receipt),
        }
        self._pending_ready.setdefault(device_id, {})[transfer_id] = item
        await self._send_ready_if_online(device_id, transfer_id, item)

    async def _send_ready_if_online(
        self,
        device_id: str,
        transfer_id: str,
        item: dict[str, Any],
    ) -> bool:
        conn = self.hub._connection_online(device_id)
        if conn is None:
            return False
        return await self.hub._send_ws(conn, {
            "type": "transfer.ready",
            "protocolVersion": "1.0",
            "connectionId": conn.connection_id,
            "targetInstanceId": conn.instance_id,
            "deviceId": device_id,
            "roomId": item["roomId"],
            "requesterRole": item["requesterRole"],
            "receipt": dict(item["receipt"]),
        })

    async def on_tv_connected(self, conn: Any) -> None:
        pending = dict(self._pending_ready.get(conn.device_id) or {})
        for transfer_id, item in pending.items():
            if not self.engine.is_live_transfer(transfer_id):
                self._pending_ready.get(conn.device_id, {}).pop(transfer_id, None)
                self._ready_announced.discard(transfer_id)
                continue
            await self._send_ready_if_online(
                conn.device_id, transfer_id, item
            )

    @staticmethod
    def _device_id_from(value: Any) -> str | None:
        if isinstance(value, str) and ID_PATTERN.fullmatch(value):
            return value
        candidate = getattr(value, "device_id", None)
        if isinstance(candidate, str) and ID_PATTERN.fullmatch(candidate):
            return candidate
        return None

    def _cleanup_video_for_target(
        self, device_id: str, reason: str
    ) -> MaintenanceReport:
        report = MaintenanceReport()
        if self.engine.closed:
            return report
        try:
            report = self.engine.cancel_target_transfers(
                device_id,
                media_types=frozenset({MediaType.VIDEO_MP4}),
                reason=reason,
            )
        except TransferError:
            return MaintenanceReport()
        for transfer_id in report.affected_transfer_ids:
            self._cancel_verification(transfer_id)
            meta = self._transfer_meta.get(transfer_id) or {}
            self._drop_ready_notification(
                transfer_id, meta.get("device_id", device_id)
            )
            if meta.get("guest"):
                self._end_guest_grant(transfer_id)
        self._prune_notifications()
        return report

    def on_tv_disconnected(self, conn_or_device: Any) -> MaintenanceReport:
        """Receiver left its live receiving state: cancel its video transfers.

        Images retain their existing explicit-cancel/expiry semantics. Video
        temp bytes and receipts are removed so a stale item cannot be fetched
        or displayed after the target disconnects. The paired device itself is
        not revoked and may connect again for new transfers.
        """
        device_id = self._device_id_from(conn_or_device)
        if device_id is None:
            return MaintenanceReport()
        self._drop_pending_for(device_id=device_id)
        return self._cleanup_video_for_target(device_id, "target_disconnected")

    def on_stop_playback(self, conn_or_device: Any) -> MaintenanceReport:
        """Stop command/playback ended: delete target video temp bytes."""
        device_id = self._device_id_from(conn_or_device)
        if device_id is None:
            return MaintenanceReport()
        return self._cleanup_video_for_target(device_id, "playback_stopped")

    def on_tv_state_changed(
        self,
        device_id: str,
        previous_state: dict[str, Any] | None,
        new_state: dict[str, Any] | None,
    ) -> MaintenanceReport:
        """Clean video temps when TV playback leaves an active state."""
        if not isinstance(new_state, dict):
            return MaintenanceReport()
        new_playback = new_state.get("playback")
        new_status = (
            new_playback.get("status")
            if isinstance(new_playback, dict)
            else None
        )
        prev_playback = (
            previous_state.get("playback")
            if isinstance(previous_state, dict)
            else None
        )
        prev_status = (
            prev_playback.get("status")
            if isinstance(prev_playback, dict)
            else None
        )
        active = ("opening_link", "playing", "handed_off_to_app")
        if new_status in ("ended", "failed") or (
            new_status == "idle" and prev_status in active
        ):
            return self.on_stop_playback(device_id)
        return MaintenanceReport()

    def _drop_ready_notification(
        self, transfer_id: str, device_id: str | None
    ) -> None:
        if device_id:
            pending = self._pending_ready.get(device_id)
            if pending:
                pending.pop(transfer_id, None)
                if not pending:
                    self._pending_ready.pop(device_id, None)
        self._ready_announced.discard(transfer_id)

    def _end_guest_grant(self, transfer_id: str) -> None:
        meta = self._guest_transfers.pop(transfer_id, None)
        if meta is None:
            return
        self._drop_ready_notification(transfer_id, meta.get("device_id"))
        grant = self.hub.store.fetchone(
            "SELECT grant_id, status FROM grants WHERE grant_id=?",
            (meta["grant_id"],),
        )
        if grant and grant.get("status") == "active":
            self.hub._revoke_grant_row(
                meta["grant_id"],
                now_iso(),
                time.monotonic(),
                "guest_media_ended",
            )


__all__ = ["TransferGateway"]
