"""Typed models and wire-compatible request/response shapes for 2.2 transfers.

This module is intentionally isolated from the aiohttp server and the existing
hub store.  The authenticated gateway constructs these types from server
context and validates ``to_dict()`` results against the 2.2 transfer contracts.
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from datetime import datetime, timezone
from enum import Enum
from typing import Any, Mapping

PROTOCOL_VERSION = "1.0"

# Frozen values from contracts/v1/policies/constants.json ("transfers").
IMAGE_MAX_BYTES = 26_214_400
IMAGE_MAX_PIXELS = 50_000_000
VIDEO_MAX_BYTES = 524_288_000
TEMP_QUOTA_BYTES = 2_147_483_648
RESERVED_FREE_DISK_BYTES = 1_073_741_824
MAX_CHUNK_BYTES = 4_194_304
MAX_CONCURRENT_PER_ROOM = 1
MAX_CONCURRENT_PER_HOME = 2
ABANDONED_UPLOAD_DELETE_SECONDS = 600
UNUSED_TEMP_DELETE_SECONDS = 900
ABSOLUTE_EXPIRY_SECONDS = 7200
CLEANUP_SWEEP_SECONDS = 300

ID_PATTERN = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
SHA256_PATTERN = re.compile(r"^[0-9a-f]{64}$")
CONTENT_RANGE_PATTERN = re.compile(
    r"^bytes ([0-9]{1,9})-([0-9]{1,9})/([0-9]{1,9})$"
)
# HTTP single byte-range request (RFC 9110 Range). Multi-range requests are
# intentionally rejected by the fullmatch (no comma) and map to 416.
HTTP_RANGE_PATTERN = re.compile(
    r"^bytes=([0-9]{1,12})?-([0-9]{1,12})?$", re.IGNORECASE
)
SAFE_REASON_PATTERN = re.compile(r"^[a-z0-9_]{1,64}$")
SAFE_LABEL_PATTERN = re.compile(r"^[^\x00-\x1f\x7f]{1,128}$")


class TransferError(Exception):
    """Engine error mapped to the closed v1 error vocabulary.

    ``reason`` is a fixed, data-free machine code safe for redacted logs and
    optional error details.  It must never contain media bytes, a filename,
    a URL, a hash, or user-supplied text.
    """

    def __init__(
        self,
        code: str,
        status: int,
        reason: str,
        details: dict[str, Any] | None = None,
    ) -> None:
        self.code = code
        self.status = status
        self.reason = reason
        self.details = details
        super().__init__(f"{code}:{reason}")


def invalid(reason: str = "invalid_request") -> TransferError:
    return TransferError("invalid_request", 400, reason)


def forbidden(reason: str = "forbidden") -> TransferError:
    return TransferError("forbidden", 403, reason)


def not_found() -> TransferError:
    return TransferError("not_found", 404, "not_found")


def conflict(reason: str, details: dict[str, Any] | None = None) -> TransferError:
    return TransferError("conflict", 409, reason, details=details)


def too_large(reason: str = "payload_too_large") -> TransferError:
    return TransferError("payload_too_large", 413, reason)


def unsupported(reason: str = "unsupported_media_type") -> TransferError:
    return TransferError("unsupported_media_type", 415, reason)


def range_not_satisfiable() -> TransferError:
    # Mapped by the web layer to HTTP 416 with Content-Range: bytes */<size>.
    return TransferError(
        "invalid_request", 416, "range_not_satisfiable"
    )


def format_timestamp(value: datetime) -> str:
    if value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc).isoformat(
        timespec="milliseconds"
    ).replace("+00:00", "Z")


def is_sha256_hex(value: Any) -> bool:
    return isinstance(value, str) and bool(SHA256_PATTERN.fullmatch(value))


def _require_mapping(payload: Any, reason: str) -> Mapping[str, Any]:
    if not isinstance(payload, Mapping):
        raise invalid(reason)
    return payload


class TransferKind(str, Enum):
    IMAGE = "image"
    VIDEO = "video"


class MediaType(str, Enum):
    IMAGE_JPEG = "image/jpeg"
    IMAGE_PNG = "image/png"
    VIDEO_MP4 = "video/mp4"


ALLOWED_MEDIA_TYPES = {
    TransferKind.IMAGE: frozenset({MediaType.IMAGE_JPEG, MediaType.IMAGE_PNG}),
    TransferKind.VIDEO: frozenset({MediaType.VIDEO_MP4}),
}


class TransferState(str, Enum):
    CREATED = "created"
    UPLOADING = "uploading"
    VERIFYING = "verifying"
    READY_FOR_TARGET = "ready_for_target"
    REJECTED = "rejected"
    EXPIRED = "expired"
    CANCELLED = "cancelled"


ACTIVE_UPLOAD_STATES = frozenset({
    TransferState.CREATED,
    TransferState.UPLOADING,
    TransferState.VERIFYING,
})
RESERVED_STATES = ACTIVE_UPLOAD_STATES | frozenset({TransferState.READY_FOR_TARGET})
TERMINAL_STATES = frozenset({
    TransferState.REJECTED,
    TransferState.EXPIRED,
    TransferState.CANCELLED,
})


class Role(str, Enum):
    ROOM_OWNER = "room_owner"
    FAMILY_REMOTE = "family_remote"
    GUEST_SHARE = "guest_share"


@dataclass(frozen=True)
class GuestSingleItemScope:
    """The only permitted scope for a guest share authorization."""

    kind: str = "single_link_item"
    remaining_items: int = 1
    requires_tv_approval_per_item: bool = True


@dataclass(frozen=True)
class ActorAuthorization:
    """Server-derived browser/console authorization, never client supplied.

    ``room_id`` and ``grant_id`` are the authoritative room/grant binding.  If
    a session id is present it is part of the binding as well.  Guest shares
    are represented here so the engine can explicitly reject them (their
    contract permission is only ``link.share``) and enforce single-item scope.
    """

    role: Role | str
    room_id: str
    grant_id: str
    permissions: frozenset[str] = field(default_factory=frozenset)
    session_id: str | None = None
    revoked: bool = False
    expires_at: datetime | None = None
    guest_scope: GuestSingleItemScope | None = None
    # Set only by the server after an explicit physical TV approval for one
    # guest_share single item.  Defaults to False so direct callers/forged
    # grant permissions can never enable guest uploads.
    guest_approved: bool = False


@dataclass(frozen=True)
class TargetDeviceBinding:
    """The single target TV/device selected at creation time."""

    device_id: str
    room_id: str
    active: bool = True
    revoked: bool = False


@dataclass(frozen=True)
class ReceiverAuthorization:
    """Authenticated mTLS receiver identity for content reads."""

    device_id: str
    room_id: str
    cert_active: bool = True
    revoked: bool = False


@dataclass(frozen=True)
class TransferLimits:
    temporary_quota_bytes: int = TEMP_QUOTA_BYTES
    reserved_free_disk_bytes: int = RESERVED_FREE_DISK_BYTES
    max_chunk_bytes: int = MAX_CHUNK_BYTES
    max_concurrent_per_room: int = MAX_CONCURRENT_PER_ROOM
    max_concurrent_per_home: int = MAX_CONCURRENT_PER_HOME
    image_max_bytes: int = IMAGE_MAX_BYTES
    image_max_pixels: int = IMAGE_MAX_PIXELS
    video_max_bytes: int = VIDEO_MAX_BYTES
    absolute_expiry_seconds: float = ABSOLUTE_EXPIRY_SECONDS
    abandoned_delete_seconds: float = ABANDONED_UPLOAD_DELETE_SECONDS
    unused_temp_delete_seconds: float = UNUSED_TEMP_DELETE_SECONDS
    cleanup_sweep_seconds: float = CLEANUP_SWEEP_SECONDS
    video_max_dimension: int = 1920

    def __post_init__(self) -> None:
        positive_ints = (
            "temporary_quota_bytes",
            "max_chunk_bytes",
            "max_concurrent_per_room",
            "max_concurrent_per_home",
            "image_max_bytes",
            "image_max_pixels",
            "video_max_bytes",
            "video_max_dimension",
        )
        for name in positive_ints:
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, int) or value < 1:
                raise ValueError(f"{name} must be a positive integer")
        if isinstance(self.reserved_free_disk_bytes, bool) or not isinstance(
            self.reserved_free_disk_bytes, int
        ) or self.reserved_free_disk_bytes < 0:
            raise ValueError("reserved_free_disk_bytes must be a non-negative integer")
        for name in (
            "absolute_expiry_seconds",
            "abandoned_delete_seconds",
            "unused_temp_delete_seconds",
            "cleanup_sweep_seconds",
        ):
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, (int, float)) or value <= 0:
                raise ValueError(f"{name} must be positive")

    def quota(self) -> "TransferQuota":
        return TransferQuota(
            temporary_quota_bytes=self.temporary_quota_bytes,
            reserved_free_disk_bytes=self.reserved_free_disk_bytes,
            max_chunk_bytes=self.max_chunk_bytes,
            max_concurrent_per_room=self.max_concurrent_per_room,
            max_concurrent_per_home=self.max_concurrent_per_home,
            absolute_expiry_seconds=self.absolute_expiry_seconds,
            abandoned_delete_seconds=self.abandoned_delete_seconds,
            unused_temp_delete_seconds=self.unused_temp_delete_seconds,
        )


@dataclass(frozen=True)
class TransferQuota:
    temporary_quota_bytes: int
    reserved_free_disk_bytes: int
    max_chunk_bytes: int
    max_concurrent_per_room: int
    max_concurrent_per_home: int
    absolute_expiry_seconds: float
    abandoned_delete_seconds: float
    unused_temp_delete_seconds: float

    def to_dict(self) -> dict[str, Any]:
        return {
            "temporaryQuotaBytes": self.temporary_quota_bytes,
            "reservedFreeDiskBytes": self.reserved_free_disk_bytes,
            "maxChunkBytes": self.max_chunk_bytes,
            "maxConcurrentPerRoom": self.max_concurrent_per_room,
            "maxConcurrentPerHome": self.max_concurrent_per_home,
            "absoluteExpirySeconds": self.absolute_expiry_seconds,
            "abandonedDeleteSeconds": self.abandoned_delete_seconds,
            "unusedTempDeleteSeconds": self.unused_temp_delete_seconds,
        }


@dataclass(frozen=True)
class CreateTransferRequest:
    kind: TransferKind
    media_type: MediaType
    size_bytes: int
    sha256: str
    protocol_version: str = PROTOCOL_VERSION

    @classmethod
    def from_mapping(cls, payload: Any) -> "CreateTransferRequest":
        data = _require_mapping(payload, "invalid_create_payload")
        required = {"protocolVersion", "kind", "mediaType", "sizeBytes", "sha256"}
        if set(data.keys()) != required:
            # Explicitly rejects client file names and unknown properties.
            raise invalid("invalid_create_fields")
        if data["protocolVersion"] != PROTOCOL_VERSION:
            raise invalid("protocol_version_mismatch")
        try:
            kind = TransferKind(data["kind"])
        except (TypeError, ValueError):
            raise invalid("invalid_kind")
        try:
            media_type = MediaType(data["mediaType"])
        except (TypeError, ValueError):
            raise unsupported("unsupported_media_type")
        if media_type not in ALLOWED_MEDIA_TYPES[kind]:
            raise unsupported("media_type_kind_mismatch")
        size = data["sizeBytes"]
        if isinstance(size, bool) or not isinstance(size, int) or size < 1:
            raise invalid("invalid_size")
        sha = data["sha256"]
        if not is_sha256_hex(sha):
            raise invalid("invalid_sha256")
        return cls(
            kind=kind,
            media_type=media_type,
            size_bytes=size,
            sha256=sha,
            protocol_version=PROTOCOL_VERSION,
        )


@dataclass(frozen=True)
class CompleteTransferRequest:
    sha256: str
    size_bytes: int
    protocol_version: str = PROTOCOL_VERSION

    @classmethod
    def from_mapping(cls, payload: Any) -> "CompleteTransferRequest":
        data = _require_mapping(payload, "invalid_complete_payload")
        required = {"protocolVersion", "sha256", "sizeBytes"}
        if set(data.keys()) != required:
            raise invalid("invalid_complete_fields")
        if data["protocolVersion"] != PROTOCOL_VERSION:
            raise invalid("protocol_version_mismatch")
        sha = data["sha256"]
        if not is_sha256_hex(sha):
            raise invalid("invalid_sha256")
        size = data["sizeBytes"]
        if isinstance(size, bool) or not isinstance(size, int) or size < 1:
            raise invalid("invalid_size")
        return cls(sha256=sha, size_bytes=size, protocol_version=PROTOCOL_VERSION)


@dataclass(frozen=True)
class ContentRange:
    start: int
    end: int
    total: int

    @property
    def length(self) -> int:
        return self.end - self.start + 1


def parse_content_range(value: Any) -> ContentRange:
    if not isinstance(value, str):
        raise invalid("invalid_content_range")
    match = CONTENT_RANGE_PATTERN.fullmatch(value)
    if match is None:
        raise invalid("invalid_content_range")
    start, end, total = (int(part) for part in match.groups())
    if total < 1 or start > end or end >= total:
        raise invalid("invalid_content_range")
    return ContentRange(start=start, end=end, total=total)


def parse_http_range(value: Any, total: int) -> ContentRange:
    """Parse exactly one HTTP byte range against a known object size.

    Supported forms: ``bytes=start-end``, ``bytes=start-`` and ``bytes=-suffix``.
    Malformed, multi-range, reversed, zero-suffix and unsatisfiable ranges all
    fail closed with the same fixed 416 reason. An end past EOF is clamped to
    the last byte as required by HTTP Range semantics.
    """
    if (
        isinstance(total, bool)
        or not isinstance(total, int)
        or total < 1
        or not isinstance(value, str)
        or len(value) > 64
    ):
        raise range_not_satisfiable()
    match = HTTP_RANGE_PATTERN.fullmatch(value)
    if match is None:
        raise range_not_satisfiable()
    start_text, end_text = match.groups()
    if start_text is None and end_text is None:
        raise range_not_satisfiable()
    if start_text is None:
        suffix = int(end_text or "0")
        if suffix <= 0:
            raise range_not_satisfiable()
        start = max(0, total - suffix)
        end = total - 1
    else:
        start = int(start_text)
        if start >= total:
            raise range_not_satisfiable()
        if end_text is None:
            end = total - 1
        else:
            end = int(end_text)
            if end < start:
                raise range_not_satisfiable()
            if end >= total:
                end = total - 1
    return ContentRange(start=start, end=end, total=total)


def validate_chunk_hash_header(value: Any) -> str:
    if not is_sha256_hex(value):
        raise invalid("invalid_chunk_sha256")
    return value


@dataclass(frozen=True)
class ValidationEvidence:
    """Result from a bounded offline validator; never raw decoded media."""

    transfer_id: str
    sha256: str
    size_bytes: int
    media_type: MediaType | str
    accepted: bool
    width: int | None = None
    height: int | None = None
    rejection_reason: str | None = None
    validator: str = "external"

    def normalized_media_type(self) -> MediaType:
        return MediaType(self.media_type)


@dataclass(frozen=True)
class TransferReceipt:
    receipt_id: str
    transfer_id: str
    target_device_id: str
    media_type: MediaType
    size_bytes: int
    sha256: str
    ready_at: str
    expires_at: str

    def to_dict(self) -> dict[str, Any]:
        return {
            "receiptId": self.receipt_id,
            "transferId": self.transfer_id,
            "targetDeviceId": self.target_device_id,
            "mediaType": self.media_type.value,
            "sizeBytes": self.size_bytes,
            "sha256": self.sha256,
            "readyAt": self.ready_at,
            "expiresAt": self.expires_at,
        }


@dataclass(frozen=True)
class TransferCreateResponse:
    transfer_id: str
    device_id: str
    kind: TransferKind
    media_type: MediaType
    size_bytes: int
    sha256: str
    state: TransferState
    created_at: str
    expires_at: str
    quota: TransferQuota
    protocol_version: str = PROTOCOL_VERSION

    def to_dict(self) -> dict[str, Any]:
        return {
            "protocolVersion": self.protocol_version,
            "transferId": self.transfer_id,
            "deviceId": self.device_id,
            "kind": self.kind.value,
            "mediaType": self.media_type.value,
            "sizeBytes": self.size_bytes,
            "sha256": self.sha256,
            "state": self.state.value,
            "createdAt": self.created_at,
            "expiresAt": self.expires_at,
            "quota": self.quota.to_dict(),
        }


@dataclass(frozen=True)
class TransferChunkResponse:
    transfer_id: str
    state: TransferState
    received_bytes: int
    next_offset: int
    max_chunk_bytes: int
    updated_at: str
    expires_at: str
    protocol_version: str = PROTOCOL_VERSION

    def to_dict(self) -> dict[str, Any]:
        return {
            "protocolVersion": self.protocol_version,
            "transferId": self.transfer_id,
            "state": self.state.value,
            "receivedBytes": self.received_bytes,
            "nextOffset": self.next_offset,
            "maxChunkBytes": self.max_chunk_bytes,
            "updatedAt": self.updated_at,
            "expiresAt": self.expires_at,
        }


@dataclass(frozen=True)
class TransferCancelResponse:
    transfer_id: str
    state: TransferState
    cancelled_at: str
    protocol_version: str = PROTOCOL_VERSION

    def to_dict(self) -> dict[str, Any]:
        return {
            "protocolVersion": self.protocol_version,
            "transferId": self.transfer_id,
            "state": self.state.value,
            "cancelledAt": self.cancelled_at,
        }


@dataclass(frozen=True)
class TransferCompleteResponse:
    transfer_id: str
    device_id: str
    state: TransferState
    receipt: TransferReceipt | None
    rejection_reason: str | None = None
    protocol_version: str = PROTOCOL_VERSION

    def to_dict(self) -> dict[str, Any]:
        body: dict[str, Any] = {
            "protocolVersion": self.protocol_version,
            "transferId": self.transfer_id,
            "deviceId": self.device_id,
            "state": self.state.value,
            "receipt": self.receipt.to_dict() if self.receipt is not None else None,
        }
        if self.rejection_reason is not None:
            body["rejectionReason"] = self.rejection_reason
        return body


@dataclass(frozen=True)
class TransferStatusResponse:
    transfer_id: str
    device_id: str
    kind: TransferKind
    media_type: MediaType
    size_bytes: int
    state: TransferState
    received_bytes: int
    next_offset: int
    created_at: str
    expires_at: str
    receipt: TransferReceipt | None
    protocol_version: str = PROTOCOL_VERSION

    def to_dict(self) -> dict[str, Any]:
        return {
            "protocolVersion": self.protocol_version,
            "transferId": self.transfer_id,
            "deviceId": self.device_id,
            "kind": self.kind.value,
            "mediaType": self.media_type.value,
            "sizeBytes": self.size_bytes,
            "state": self.state.value,
            "receivedBytes": self.received_bytes,
            "nextOffset": self.next_offset,
            "createdAt": self.created_at,
            "expiresAt": self.expires_at,
            "receipt": self.receipt.to_dict() if self.receipt is not None else None,
        }


@dataclass(frozen=True)
class MaintenanceReport:
    affected_transfer_ids: tuple[str, ...] = ()
    files_removed: int = 0
    bytes_freed: int = 0
    pruned_records: int = 0
