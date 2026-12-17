"""Private temporary storage engine for the reserved 2.2 media transfers.

Design boundaries:

* No HTTP routes, SQLite store access, network access, or media decoding live
  here.  Callers provide already-authenticated actor/target/receiver bindings.
* Client media never determines a filename or extension.  Files live only in
  the engine's dedicated private directory with server-derived hex names and
  0600 permissions; the directory is recreated/cleaned on startup with 0700.
* Declared size reserves quota and disk space before bytes arrive.  Cached
  chunks are ordered, bounded, hashed, and written exactly at ``nextOffset``.
* Completion streams the full SHA-256, transitions to ``verifying`` and never
  becomes consumable until explicit validation evidence passes the gate.
* Expiry, abandoned/unused cleanup, revocation hooks, startup cleanup, lazy
  sweeps, and ``close()`` delete temporary bytes promptly.  No raw media,
  hashes, bytes, or paths are logged by this module.
"""

from __future__ import annotations

import errno
import hashlib
import hmac
import os
import secrets
import shutil
import stat
import threading
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable, Iterator

from .models import (
    ABSOLUTE_EXPIRY_SECONDS,
    ACTIVE_UPLOAD_STATES,
    ALLOWED_MEDIA_TYPES,
    ID_PATTERN,
    PROTOCOL_VERSION,
    RESERVED_STATES,
    SAFE_REASON_PATTERN,
    TERMINAL_STATES,
    ActorAuthorization,
    CompleteTransferRequest,
    ContentRange,
    CreateTransferRequest,
    GuestSingleItemScope,
    MaintenanceReport,
    MediaType,
    ReceiverAuthorization,
    Role,
    TargetDeviceBinding,
    TransferCancelResponse,
    TransferChunkResponse,
    TransferCompleteResponse,
    TransferCreateResponse,
    TransferError,
    TransferKind,
    TransferLimits,
    TransferReceipt,
    TransferState,
    TransferStatusResponse,
    ValidationEvidence,
    conflict,
    forbidden,
    format_timestamp,
    invalid,
    is_sha256_hex,
    not_found,
    parse_content_range,
    too_large,
    unsupported,
    validate_chunk_hash_header,
)
from .validation import MAX_HEADER_BYTES, TransferValidator, ValidationContext

DEFAULT_TERMINAL_RETENTION_SECONDS = 86_400
DEFAULT_READ_CHUNK_BYTES = 65_536


def utc_now() -> datetime:
    return datetime.now(timezone.utc)


def _default_disk_free(path: Path) -> int:
    return int(shutil.disk_usage(path).free)


def _default_id_factory(prefix: str) -> str:
    return f"{prefix}_{secrets.token_urlsafe(18)}"


@dataclass
class _TransferRecord:
    transfer_id: str
    target_device_id: str
    room_id: str
    owner_grant_id: str
    owner_session_id: str | None
    kind: TransferKind
    media_type: MediaType
    size_bytes: int
    sha256: str
    state: TransferState
    created_at: datetime
    updated_at: datetime
    expires_at: datetime
    last_activity_at: datetime
    file_name: str
    has_file: bool = True
    received_bytes: int = 0
    verified_sha256: str | None = None
    verification_started_at: datetime | None = None
    ready_at: datetime | None = None
    receipt: TransferReceipt | None = None
    receipt_expires_at: datetime | None = None
    validation: ValidationEvidence | None = None
    cancelled_at: datetime | None = None
    terminal_at: datetime | None = None
    terminal_reason: str | None = None
    rejection_reason: str | None = None


class ContentHandle:
    """Streaming, target-bound reader over one verified temporary object.

    The underlying file descriptor is private and never exposes a path.  Every
    read rechecks state, expiry, target binding, and revocation under the
    engine lock.
    """

    def __init__(
        self,
        engine: "TransferStorageEngine",
        record: _TransferRecord,
        fd: int,
        receiver: ReceiverAuthorization,
    ) -> None:
        self._engine = engine
        self._transfer_id = record.transfer_id
        self._media_type = record.media_type
        self._size_bytes = record.size_bytes
        self._sha256 = record.sha256
        self._receipt = record.receipt
        self._receiver = receiver
        self._fd: int | None = fd
        self._closed = False

    @property
    def transfer_id(self) -> str:
        return self._transfer_id

    @property
    def media_type(self) -> MediaType:
        return self._media_type

    @property
    def size_bytes(self) -> int:
        return self._size_bytes

    @property
    def sha256(self) -> str:
        return self._sha256

    def read(self, offset: int = 0, length: int | None = None) -> bytes:
        if self._closed or self._fd is None:
            raise conflict("content_closed")
        if isinstance(offset, bool) or not isinstance(offset, int) or offset < 0:
            raise invalid("invalid_content_offset")
        if length is None:
            length = self._size_bytes - offset
        if isinstance(length, bool) or not isinstance(length, int) or length < 0:
            raise invalid("invalid_content_length")
        length = min(length, self._size_bytes - offset)
        if length <= 0:
            return b""
        return self._engine._read_content(
            self._transfer_id, self._receiver, self._fd, offset, length
        )

    def iter_chunks(self, chunk_size: int = DEFAULT_READ_CHUNK_BYTES) -> Iterator[bytes]:
        if isinstance(chunk_size, bool) or not isinstance(chunk_size, int) or chunk_size < 1:
            raise invalid("invalid_chunk_size")
        offset = 0
        while offset < self._size_bytes:
            data = self.read(offset, min(chunk_size, self._size_bytes - offset))
            if not data:
                break
            offset += len(data)
            yield data

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        fd = self._fd
        self._fd = None
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass

    def __enter__(self) -> "ContentHandle":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()


class VerificationSource:
    """Read-only FD plus the engine's actual full-object bindings.

    Only available while a transfer is in ``verifying``.  The FD is opened
    ``O_RDONLY``/``O_NOFOLLOW`` on the private server-derived temp file and is
    passed directly to the bounded sandbox worker; no path is exposed.
    """

    def __init__(
        self,
        transfer_id: str,
        fd: int,
        media_type: MediaType,
        sha256: str,
        size_bytes: int,
    ) -> None:
        self.transfer_id = transfer_id
        self._fd: int | None = fd
        self.media_type = media_type
        self.sha256 = sha256
        self.size_bytes = size_bytes

    @property
    def fd(self) -> int:
        if self._fd is None:
            raise conflict("source_closed")
        return self._fd

    def close(self) -> None:
        if self._fd is None:
            return
        fd = self._fd
        self._fd = None
        try:
            os.close(fd)
        except OSError:
            pass

    def __enter__(self) -> "VerificationSource":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()


class TransferStorageEngine:
    """In-process temporary media storage with typed 2.2 contract responses."""

    def __init__(
        self,
        temp_dir: Path | str,
        *,
        clock: Callable[[], datetime] = utc_now,
        disk_free_bytes: Callable[[Path], int] = _default_disk_free,
        id_factory: Callable[[str], str] | None = None,
        limits: TransferLimits | None = None,
        validator: TransferValidator | None = None,
    ) -> None:
        self._clock = clock
        self._disk_free_bytes = disk_free_bytes
        self._id_factory = id_factory or _default_id_factory
        self._limits = limits or TransferLimits()
        self._validator = validator
        self._lock = threading.RLock()
        self._records: dict[str, _TransferRecord] = {}
        self._used_ids: set[str] = set()
        self._revoked_grants: set[str] = set()
        self._revoked_sessions: set[str] = set()
        self._revoked_devices: set[str] = set()
        self._revoked_rooms: set[str] = set()
        self._closed = False
        self._temp_dir = self._prepare_private_directory(Path(temp_dir))

    # ------------------------------------------------------------------
    # Public properties / lifecycle
    # ------------------------------------------------------------------
    @property
    def temp_dir(self) -> Path:
        return self._temp_dir

    @property
    def limits(self) -> TransferLimits:
        return self._limits

    @property
    def closed(self) -> bool:
        return self._closed

    def __enter__(self) -> "TransferStorageEngine":
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()

    def close(self) -> MaintenanceReport:
        """Delete every temporary object and mark the engine unusable."""
        with self._lock:
            if self._closed:
                return MaintenanceReport()
            now = self._now()
            files_removed = 0
            bytes_freed = 0
            affected: list[str] = []
            for record in self._records.values():
                removed, freed = self._delete_record_file_locked(record)
                if removed:
                    files_removed += 1
                    bytes_freed += freed
                    affected.append(record.transfer_id)
                if record.state not in TERMINAL_STATES:
                    record.state = TransferState.CANCELLED
                    record.cancelled_at = record.cancelled_at or now
                    record.updated_at = now
                    record.receipt = None
            orphan_files, orphan_bytes = self._remove_orphan_files_locked(set())
            files_removed += orphan_files
            bytes_freed += orphan_bytes
            self._records.clear()
            self._closed = True
            return MaintenanceReport(
                affected_transfer_ids=tuple(affected),
                files_removed=files_removed,
                bytes_freed=bytes_freed,
            )

    def sweep(self) -> MaintenanceReport:
        """Run expiry/abandoned/unused and filesystem-orphan cleanup now."""
        with self._lock:
            self._require_open()
            return self._sweep_locked(self._now())

    # ------------------------------------------------------------------
    # Authorization / binding checks
    # ------------------------------------------------------------------
    @staticmethod
    def _valid_label(value: object) -> bool:
        return isinstance(value, str) and bool(ID_PATTERN.fullmatch(value))

    def _normalize_role(self, role: Role | str) -> Role:
        try:
            return role if isinstance(role, Role) else Role(role)
        except (TypeError, ValueError):
            raise forbidden("invalid_authorization")

    def _validate_guest_scope(self, scope: GuestSingleItemScope | None) -> None:
        if not isinstance(scope, GuestSingleItemScope):
            raise forbidden("invalid_guest_scope")
        if scope.kind != "single_link_item":
            raise forbidden("invalid_guest_scope")
        if (
            isinstance(scope.remaining_items, bool)
            or not isinstance(scope.remaining_items, int)
            or scope.remaining_items < 0
            or scope.remaining_items > 1
        ):
            raise forbidden("invalid_guest_scope")
        if scope.requires_tv_approval_per_item is not True:
            raise forbidden("invalid_guest_scope")

    def _require_actor(self, actor: ActorAuthorization) -> Role:
        if not isinstance(actor, ActorAuthorization):
            raise forbidden("invalid_authorization")
        if actor.revoked:
            raise forbidden("authorization_revoked")
        now = self._now()
        if actor.expires_at is not None:
            expires = actor.expires_at
            if expires.tzinfo is None:
                expires = expires.replace(tzinfo=timezone.utc)
            if now >= expires.astimezone(timezone.utc):
                raise forbidden("authorization_expired")
        if not (
            self._valid_label(actor.room_id)
            and self._valid_label(actor.grant_id)
            and (actor.session_id is None or self._valid_label(actor.session_id))
        ):
            raise forbidden("invalid_authorization")
        role = self._normalize_role(actor.role)
        if role is Role.GUEST_SHARE:
            self._validate_guest_scope(actor.guest_scope)
        if actor.grant_id in self._revoked_grants:
            raise forbidden("authorization_revoked")
        if actor.session_id is not None and actor.session_id in self._revoked_sessions:
            raise forbidden("authorization_revoked")
        if actor.room_id in self._revoked_rooms:
            raise forbidden("authorization_revoked")
        if role is Role.GUEST_SHARE:
            # Guest media is allowed only when the server has recorded an
            # explicit per-item physical TV approval.  Scope validity was
            # checked above; forged permissions do not bypass this gate.
            if actor.guest_approved is not True:
                raise forbidden("forbidden")
            return role
        if role is not Role.ROOM_OWNER:
            raise forbidden("forbidden")
        permissions = actor.permissions or frozenset()
        if "transfer.create" not in frozenset(permissions):
            raise forbidden("forbidden")
        return role

    def _require_target_binding(
        self, target: TargetDeviceBinding, room_id: str
    ) -> None:
        if not isinstance(target, TargetDeviceBinding):
            raise not_found()
        if not self._valid_label(target.device_id) or not self._valid_label(target.room_id):
            raise not_found()
        if target.room_id != room_id:
            raise not_found()
        if not target.active or target.revoked:
            raise not_found()
        if target.device_id in self._revoked_devices or target.room_id in self._revoked_rooms:
            raise not_found()

    def _require_receiver(self, receiver: ReceiverAuthorization) -> None:
        if not isinstance(receiver, ReceiverAuthorization):
            raise forbidden("receiver_unauthenticated")
        if not self._valid_label(receiver.device_id) or not self._valid_label(receiver.room_id):
            raise forbidden("receiver_unauthenticated")
        if not receiver.cert_active or receiver.revoked:
            raise forbidden("receiver_revoked")
        if receiver.device_id in self._revoked_devices or receiver.room_id in self._revoked_rooms:
            raise forbidden("receiver_revoked")

    def _require_owned_record_locked(
        self, actor: ActorAuthorization, transfer_id: str
    ) -> _TransferRecord:
        if not isinstance(transfer_id, str) or not ID_PATTERN.fullmatch(transfer_id):
            raise not_found()
        record = self._records.get(transfer_id)
        if record is None or record.room_id != actor.room_id:
            raise not_found()
        if (
            record.owner_grant_id != actor.grant_id
            or record.owner_session_id != actor.session_id
        ):
            raise forbidden("transfer_not_owned")
        if (record.owner_grant_id in self._revoked_grants
                or (record.owner_session_id is not None
                    and record.owner_session_id in self._revoked_sessions)
                or record.room_id in self._revoked_rooms):
            raise forbidden("authorization_revoked")
        return record

    # ------------------------------------------------------------------
    # Directory / filesystem helpers
    # ------------------------------------------------------------------
    def _prepare_private_directory(self, directory: Path) -> Path:
        try:
            if directory.exists() or directory.is_symlink():
                st = os.lstat(directory)
                if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
                    raise ValueError("transfer temp path must be a real directory")
            else:
                directory.mkdir(parents=True, mode=0o700, exist_ok=True)
                st = os.lstat(directory)
                if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
                    raise ValueError("transfer temp path must be a real directory")
            os.chmod(directory, 0o700)
            # Startup cleanup: never follow symlinks, remove all prior
            # temporary files, refuse unexpected subdirectories/devices.
            with os.scandir(directory) as entries:
                for entry in entries:
                    entry_path = Path(entry.path)
                    entry_stat = os.lstat(entry_path)
                    if stat.S_ISREG(entry_stat.st_mode) or stat.S_ISLNK(entry_stat.st_mode):
                        try:
                            os.unlink(entry_path)
                        except FileNotFoundError:
                            pass
                    else:
                        raise ValueError(
                            "transfer temp directory must contain only transfer files"
                        )
        except ValueError:
            raise
        except OSError:
            raise ValueError("transfer temp directory is not usable")
        return directory

    def _storage_name(self, transfer_id: str) -> str:
        # Internal name depends only on server-generated id; no client name or
        # media extension ever reaches the filesystem.
        return hashlib.sha256(transfer_id.encode("utf-8")).hexdigest() + ".part"

    def _path_for(self, record: _TransferRecord) -> Path:
        return self._temp_dir / record.file_name

    def _create_empty_file_locked(self, record: _TransferRecord) -> None:
        path = self._path_for(record)
        flags = os.O_RDWR | os.O_CREAT | os.O_EXCL | os.O_CLOEXEC
        flags |= getattr(os, "O_NOFOLLOW", 0)
        try:
            fd = os.open(path, flags, 0o600)
        except OSError:
            raise conflict("storage_unavailable")
        try:
            os.fchmod(fd, 0o600)
        finally:
            os.close(fd)

    def _delete_record_file_locked(self, record: _TransferRecord) -> tuple[bool, int]:
        if not record.has_file:
            return False, 0
        path = self._path_for(record)
        freed = 0
        removed = False
        try:
            st = os.lstat(path)
        except FileNotFoundError:
            record.has_file = False
            return False, 0
        except OSError:
            record.has_file = False
            return False, 0
        if stat.S_ISREG(st.st_mode):
            freed = int(st.st_size)
        try:
            os.unlink(path)
            removed = True
        except FileNotFoundError:
            removed = False
        except OSError:
            removed = False
        record.has_file = False
        return removed, freed

    def _remove_orphan_files_locked(self, expected_names: set[str]) -> tuple[int, int]:
        files_removed = 0
        bytes_freed = 0
        try:
            with os.scandir(self._temp_dir) as entries:
                for entry in entries:
                    if entry.name in expected_names:
                        continue
                    entry_path = Path(entry.path)
                    try:
                        st = os.lstat(entry_path)
                    except FileNotFoundError:
                        continue
                    except OSError:
                        continue
                    if stat.S_ISREG(st.st_mode):
                        bytes_freed += int(st.st_size)
                        try:
                            os.unlink(entry_path)
                            files_removed += 1
                        except OSError:
                            pass
                    elif stat.S_ISLNK(st.st_mode):
                        try:
                            os.unlink(entry_path)
                            files_removed += 1
                        except OSError:
                            pass
        except OSError:
            pass
        return files_removed, bytes_freed

    def _free_bytes_locked(self) -> int:
        try:
            value = self._disk_free_bytes(self._temp_dir)
        except OSError:
            raise conflict("insufficient_disk_space")
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise conflict("insufficient_disk_space")
        return value

    def _open_record_path(self, record: _TransferRecord, flags: int) -> int:
        path = self._path_for(record)
        flags |= os.O_CLOEXEC | getattr(os, "O_NOFOLLOW", 0)
        try:
            fd = os.open(path, flags)
        except OSError:
            raise conflict("storage_unavailable")
        try:
            st = os.fstat(fd)
            if not stat.S_ISREG(st.st_mode):
                raise conflict("storage_unavailable")
        except BaseException:
            os.close(fd)
            raise
        return fd

    def _read_prefix_locked(self, record: _TransferRecord, limit: int) -> bytes:
        if isinstance(limit, bool) or not isinstance(limit, int) or limit < 0:
            raise ValueError("invalid prefix limit")
        bounded = min(limit, MAX_HEADER_BYTES)
        fd = self._open_record_path(record, os.O_RDONLY)
        try:
            chunks: list[bytes] = []
            remaining = bounded
            while remaining > 0:
                chunk = os.read(fd, remaining)
                if not chunk:
                    break
                chunks.append(chunk)
                remaining -= len(chunk)
            return b"".join(chunks)
        finally:
            os.close(fd)

    def _hash_file_locked(self, record: _TransferRecord) -> tuple[str, int]:
        fd = self._open_record_path(record, os.O_RDONLY)
        digest = hashlib.sha256()
        total = 0
        try:
            st = os.fstat(fd)
            if int(st.st_size) != record.size_bytes:
                return "", int(st.st_size)
            while True:
                chunk = os.read(fd, 1_048_576)
                if not chunk:
                    break
                total += len(chunk)
                digest.update(chunk)
            return digest.hexdigest(), total
        finally:
            os.close(fd)

    def open_verification_source(
        self, actor: ActorAuthorization, transfer_id: str
    ) -> VerificationSource:
        """Open the verifying temp object as a read-only FD for the worker.

        The returned bindings use the engine's actual full-file SHA-256 and
        size computed during completion, never the client request fields.
        """
        with self._lock:
            self._require_open()
            self._require_actor(actor)
            record = self._require_owned_record_locked(actor, transfer_id)
            if record.state is not TransferState.VERIFYING:
                raise conflict("invalid_transfer_state")
            if record.verified_sha256 is None:
                raise conflict("validation_pending")
            now = self._now()
            self._sweep_locked(now)
            if record.state is not TransferState.VERIFYING:
                raise conflict("invalid_transfer_state")
            fd = self._open_record_path(record, os.O_RDONLY)
            try:
                st = os.fstat(fd)
                if int(st.st_size) != record.size_bytes:
                    raise conflict("storage_corrupt")
            except BaseException:
                os.close(fd)
                raise
            record.last_activity_at = now
            return VerificationSource(
                transfer_id=record.transfer_id,
                fd=fd,
                media_type=record.media_type,
                sha256=record.verified_sha256,
                size_bytes=record.size_bytes,
            )

    def is_live_transfer(self, transfer_id: str) -> bool:
        """Internal maintenance check: record still reserves/quarantines bytes."""
        with self._lock:
            record = self._records.get(transfer_id)
            return record is not None and record.state in RESERVED_STATES

    # ------------------------------------------------------------------
    # Time / cleanup
    # ------------------------------------------------------------------
    def _now(self) -> datetime:
        value = self._clock()
        if value.tzinfo is None:
            value = value.replace(tzinfo=timezone.utc)
        return value.astimezone(timezone.utc)

    def _require_open(self) -> None:
        if self._closed:
            raise conflict("engine_closed")

    @staticmethod
    def _safe_reason(value: object, fallback: str) -> str:
        if isinstance(value, str) and SAFE_REASON_PATTERN.fullmatch(value):
            return value
        return fallback

    def _terminate_locked(
        self,
        record: _TransferRecord,
        state: TransferState,
        now: datetime,
        reason: str,
    ) -> tuple[bool, int]:
        removed, freed = self._delete_record_file_locked(record)
        record.state = state
        record.updated_at = now
        record.receipt = None
        record.receipt_expires_at = None
        record.terminal_at = now
        record.terminal_reason = self._safe_reason(reason, "terminal")
        if state is TransferState.CANCELLED:
            record.cancelled_at = record.cancelled_at or now
        elif state is TransferState.REJECTED:
            record.rejection_reason = self._safe_reason(reason, "validation_rejected")
        return removed, freed

    def _expire_due_locked(
        self, record: _TransferRecord, now: datetime
    ) -> tuple[bool, bool, int]:
        if record.state in TERMINAL_STATES:
            return False, False, 0
        if now >= record.expires_at:
            removed, freed = self._terminate_locked(
                record, TransferState.EXPIRED, now, "absolute_expiry"
            )
            return True, removed, freed
        abandoned_seconds = float(self._limits.abandoned_delete_seconds)
        unused_seconds = float(self._limits.unused_temp_delete_seconds)
        if record.state is TransferState.CREATED:
            if (now - record.created_at).total_seconds() >= abandoned_seconds:
                removed, freed = self._terminate_locked(
                    record, TransferState.EXPIRED, now, "abandoned_upload"
                )
                return True, removed, freed
        elif record.state in (TransferState.UPLOADING, TransferState.VERIFYING):
            reference = (
                record.verification_started_at
                if record.state is TransferState.VERIFYING
                and record.verification_started_at is not None
                else record.last_activity_at
            )
            if (now - reference).total_seconds() >= abandoned_seconds:
                removed, freed = self._terminate_locked(
                    record, TransferState.EXPIRED, now, "abandoned_upload"
                )
                return True, removed, freed
        elif record.state is TransferState.READY_FOR_TARGET:
            receipt_expired = (
                record.receipt_expires_at is not None
                and now >= record.receipt_expires_at
            )
            unused = (now - record.last_activity_at).total_seconds() >= unused_seconds
            if receipt_expired or unused:
                removed, freed = self._terminate_locked(
                    record, TransferState.EXPIRED, now, "unused_temp"
                )
                return True, removed, freed
        return False, False, 0

    def _sweep_locked(self, now: datetime) -> MaintenanceReport:
        affected: list[str] = []
        files_removed = 0
        bytes_freed = 0
        pruned = 0
        for transfer_id, record in list(self._records.items()):
            if record.state in TERMINAL_STATES:
                if (
                    record.terminal_at is not None
                    and (now - record.terminal_at).total_seconds()
                    >= DEFAULT_TERMINAL_RETENTION_SECONDS
                ):
                    self._records.pop(transfer_id, None)
                    pruned += 1
                continue
            changed, removed, freed = self._expire_due_locked(record, now)
            if changed:
                affected.append(transfer_id)
                if removed:
                    files_removed += 1
                    bytes_freed += freed
        expected = {
            record.file_name
            for record in self._records.values()
            if record.has_file and record.state in RESERVED_STATES
        }
        orphan_files, orphan_bytes = self._remove_orphan_files_locked(expected)
        files_removed += orphan_files
        bytes_freed += orphan_bytes
        return MaintenanceReport(
            affected_transfer_ids=tuple(affected),
            files_removed=files_removed,
            bytes_freed=bytes_freed,
            pruned_records=pruned,
        )

    # ------------------------------------------------------------------
    # Identity / validation helpers
    # ------------------------------------------------------------------
    def _new_id_locked(self, prefix: str) -> str:
        for _ in range(16):
            candidate = self._id_factory(prefix)
            if (
                isinstance(candidate, str)
                and ID_PATTERN.fullmatch(candidate)
                and candidate not in self._used_ids
                and candidate not in self._records
            ):
                self._used_ids.add(candidate)
                return candidate
        raise TransferError("internal_error", 500, "id_generation_failed")

    def _validated_create_request(
        self, request: CreateTransferRequest
    ) -> tuple[TransferKind, MediaType, int, str]:
        if not isinstance(request, CreateTransferRequest):
            raise invalid("invalid_create_payload")
        if request.protocol_version != PROTOCOL_VERSION:
            raise invalid("protocol_version_mismatch")
        try:
            kind = (
                request.kind
                if isinstance(request.kind, TransferKind)
                else TransferKind(request.kind)
            )
        except (TypeError, ValueError):
            raise invalid("invalid_kind")
        try:
            media_type = (
                request.media_type
                if isinstance(request.media_type, MediaType)
                else MediaType(request.media_type)
            )
        except (TypeError, ValueError):
            raise unsupported("unsupported_media_type")
        if media_type not in ALLOWED_MEDIA_TYPES[kind]:
            raise unsupported("media_type_kind_mismatch")
        size = request.size_bytes
        if isinstance(size, bool) or not isinstance(size, int) or size < 1:
            raise invalid("invalid_size")
        max_bytes = (
            self._limits.image_max_bytes
            if kind is TransferKind.IMAGE
            else self._limits.video_max_bytes
        )
        if size > max_bytes:
            raise too_large("size_limit_exceeded")
        if not is_sha256_hex(request.sha256):
            raise invalid("invalid_sha256")
        return kind, media_type, size, request.sha256

    def _validated_complete_request(self, request: CompleteTransferRequest) -> None:
        if not isinstance(request, CompleteTransferRequest):
            raise invalid("invalid_complete_payload")
        if request.protocol_version != PROTOCOL_VERSION:
            raise invalid("protocol_version_mismatch")
        if not is_sha256_hex(request.sha256):
            raise invalid("invalid_sha256")
        size = request.size_bytes
        if isinstance(size, bool) or not isinstance(size, int) or size < 1:
            raise invalid("invalid_size")

    def _reserved_bytes_locked(self) -> int:
        return sum(
            record.size_bytes
            for record in self._records.values()
            if record.state in RESERVED_STATES
        )

    def _active_upload_count_locked(self, room_id: str | None = None) -> int:
        return sum(
            1
            for record in self._records.values()
            if record.state in ACTIVE_UPLOAD_STATES
            and (room_id is None or record.room_id == room_id)
        )

    # ------------------------------------------------------------------
    # Endpoint-facing operations
    # ------------------------------------------------------------------
    def create_transfer(
        self,
        actor: ActorAuthorization,
        target: TargetDeviceBinding,
        request: CreateTransferRequest,
    ) -> TransferCreateResponse:
        with self._lock:
            self._require_open()
            role = self._require_actor(actor)
            if (
                role is Role.GUEST_SHARE
                and isinstance(actor.guest_scope, GuestSingleItemScope)
                and actor.guest_scope.remaining_items < 1
            ):
                raise forbidden("guest_item_consumed")
            kind, media_type, size_bytes, sha256 = self._validated_create_request(request)
            self._require_target_binding(target, actor.room_id)
            now = self._now()
            self._sweep_locked(now)
            if self._active_upload_count_locked(actor.room_id) >= self._limits.max_concurrent_per_room:
                raise conflict("room_concurrency_limit")
            if self._active_upload_count_locked() >= self._limits.max_concurrent_per_home:
                raise conflict("home_concurrency_limit")
            if self._reserved_bytes_locked() + size_bytes > self._limits.temporary_quota_bytes:
                raise conflict("temporary_quota_exceeded")
            if self._free_bytes_locked() < size_bytes + self._limits.reserved_free_disk_bytes:
                raise conflict("insufficient_disk_space")
            transfer_id = self._new_id_locked("tr")
            record = _TransferRecord(
                transfer_id=transfer_id,
                target_device_id=target.device_id,
                room_id=actor.room_id,
                owner_grant_id=actor.grant_id,
                owner_session_id=actor.session_id,
                kind=kind,
                media_type=media_type,
                size_bytes=size_bytes,
                sha256=sha256,
                state=TransferState.CREATED,
                created_at=now,
                updated_at=now,
                expires_at=now + timedelta(seconds=self._limits.absolute_expiry_seconds),
                last_activity_at=now,
                file_name=self._storage_name(transfer_id),
            )
            self._create_empty_file_locked(record)
            self._records[transfer_id] = record
            return TransferCreateResponse(
                transfer_id=record.transfer_id,
                device_id=record.target_device_id,
                kind=record.kind,
                media_type=record.media_type,
                size_bytes=record.size_bytes,
                sha256=record.sha256,
                state=record.state,
                created_at=format_timestamp(record.created_at),
                expires_at=format_timestamp(record.expires_at),
                quota=self._limits.quota(),
            )

    def put_chunk(
        self,
        actor: ActorAuthorization,
        transfer_id: str,
        content_range: str | ContentRange,
        chunk_sha256: str,
        data: bytes | bytearray | memoryview,
    ) -> TransferChunkResponse:
        with self._lock:
            self._require_open()
            self._require_actor(actor)
            if isinstance(content_range, ContentRange):
                parsed_range = content_range
                if (
                    parsed_range.total < 1
                    or parsed_range.start > parsed_range.end
                    or parsed_range.end >= parsed_range.total
                ):
                    raise invalid("invalid_content_range")
            else:
                parsed_range = parse_content_range(content_range)
            expected_hash = validate_chunk_hash_header(chunk_sha256)
            if not isinstance(data, (bytes, bytearray, memoryview)):
                raise invalid("invalid_chunk_body")
            chunk = bytes(data)
            now = self._now()
            self._sweep_locked(now)
            record = self._require_owned_record_locked(actor, transfer_id)
            if record.state not in (TransferState.CREATED, TransferState.UPLOADING):
                raise conflict("invalid_transfer_state")
            if parsed_range.total != record.size_bytes:
                raise conflict("size_mismatch")
            if parsed_range.start != record.received_bytes:
                raise conflict(
                    "offset_mismatch",
                    details={"expectedNextOffset": record.received_bytes},
                )
            if parsed_range.length > self._limits.max_chunk_bytes:
                raise too_large("chunk_too_large")
            if len(chunk) != parsed_range.length:
                raise invalid("chunk_length_mismatch")
            actual_hash = hashlib.sha256(chunk).hexdigest()
            if not hmac.compare_digest(actual_hash, expected_hash):
                raise invalid("chunk_sha256_mismatch")
            if self._free_bytes_locked() < len(chunk) + self._limits.reserved_free_disk_bytes:
                raise conflict("insufficient_disk_space")
            expected_offset = record.received_bytes
            fd = self._open_record_path(
                record, os.O_WRONLY | os.O_APPEND
            )
            try:
                st = os.fstat(fd)
                if int(st.st_size) != expected_offset:
                    raise conflict("storage_corrupt")
                written = 0
                try:
                    view = memoryview(chunk)
                    while written < len(view):
                        count = os.write(fd, view[written:])
                        if count <= 0:
                            raise OSError(errno.EIO, "short write")
                        written += count
                except OSError:
                    try:
                        os.ftruncate(fd, expected_offset)
                    except OSError:
                        pass
                    raise conflict("insufficient_disk_space")
            finally:
                os.close(fd)
            record.received_bytes = parsed_range.end + 1
            record.updated_at = now
            record.last_activity_at = now
            record.state = TransferState.UPLOADING
            return TransferChunkResponse(
                transfer_id=record.transfer_id,
                state=TransferState.UPLOADING,
                received_bytes=record.received_bytes,
                next_offset=record.received_bytes,
                max_chunk_bytes=self._limits.max_chunk_bytes,
                updated_at=format_timestamp(record.updated_at),
                expires_at=format_timestamp(record.expires_at),
            )

    def get_status(
        self, actor: ActorAuthorization, transfer_id: str
    ) -> TransferStatusResponse:
        with self._lock:
            self._require_open()
            self._require_actor(actor)
            now = self._now()
            self._sweep_locked(now)
            record = self._require_owned_record_locked(actor, transfer_id)
            return self._status_response_locked(record)

    def _status_response_locked(self, record: _TransferRecord) -> TransferStatusResponse:
        return TransferStatusResponse(
            transfer_id=record.transfer_id,
            device_id=record.target_device_id,
            kind=record.kind,
            media_type=record.media_type,
            size_bytes=record.size_bytes,
            state=record.state,
            received_bytes=record.received_bytes,
            next_offset=record.received_bytes,
            created_at=format_timestamp(record.created_at),
            expires_at=format_timestamp(record.expires_at),
            receipt=record.receipt,
        )

    def cancel_transfer(
        self, actor: ActorAuthorization, transfer_id: str
    ) -> TransferCancelResponse:
        with self._lock:
            self._require_open()
            self._require_actor(actor)
            now = self._now()
            self._sweep_locked(now)
            record = self._require_owned_record_locked(actor, transfer_id)
            if record.state is TransferState.CANCELLED:
                assert record.cancelled_at is not None
                return TransferCancelResponse(
                    transfer_id=record.transfer_id,
                    state=TransferState.CANCELLED,
                    cancelled_at=format_timestamp(record.cancelled_at),
                )
            if record.state in (TransferState.REJECTED, TransferState.EXPIRED):
                raise conflict("transfer_terminal")
            self._terminate_locked(
                record, TransferState.CANCELLED, now, "cancelled"
            )
            assert record.cancelled_at is not None
            return TransferCancelResponse(
                transfer_id=record.transfer_id,
                state=TransferState.CANCELLED,
                cancelled_at=format_timestamp(record.cancelled_at),
            )

    def complete_transfer(
        self,
        actor: ActorAuthorization,
        transfer_id: str,
        request: CompleteTransferRequest,
    ) -> TransferCompleteResponse:
        with self._lock:
            self._require_open()
            self._require_actor(actor)
            self._validated_complete_request(request)
            now = self._now()
            self._sweep_locked(now)
            record = self._require_owned_record_locked(actor, transfer_id)
            if record.state is TransferState.READY_FOR_TARGET:
                return self._complete_response_locked(record)
            if record.state is TransferState.VERIFYING:
                return self._complete_response_locked(record)
            if record.state is TransferState.REJECTED:
                return self._complete_response_locked(record)
            if record.state is TransferState.EXPIRED:
                return self._complete_response_locked(record)
            if record.state is TransferState.CANCELLED:
                raise conflict("transfer_cancelled")
            if (
                request.size_bytes != record.size_bytes
                or not hmac.compare_digest(request.sha256, record.sha256)
            ):
                self._terminate_locked(
                    record, TransferState.REJECTED, now, "declared_metadata_mismatch"
                )
                return self._complete_response_locked(record)
            if record.received_bytes != record.size_bytes:
                raise conflict("upload_incomplete")
            try:
                actual_hash, actual_size = self._hash_file_locked(record)
            except (OSError, TransferError):
                self._terminate_locked(
                    record, TransferState.REJECTED, now, "storage_unavailable"
                )
                return self._complete_response_locked(record)
            if actual_size != record.size_bytes:
                self._terminate_locked(
                    record, TransferState.REJECTED, now, "size_mismatch"
                )
                return self._complete_response_locked(record)
            if not hmac.compare_digest(actual_hash, record.sha256):
                self._terminate_locked(
                    record, TransferState.REJECTED, now, "sha256_mismatch"
                )
                return self._complete_response_locked(record)
            record.verified_sha256 = actual_hash
            record.verification_started_at = now
            record.updated_at = now
            record.last_activity_at = now
            record.state = TransferState.VERIFYING
            if self._validator is not None:
                evidence = self._run_validator_locked(record)
                return self._apply_validation_locked(record, evidence, now)
            return self._complete_response_locked(record)

    def _run_validator_locked(self, record: _TransferRecord) -> ValidationEvidence:
        context = ValidationContext(
            transfer_id=record.transfer_id,
            media_type=record.media_type,
            size_bytes=record.size_bytes,
            sha256=record.sha256,
            read_prefix=lambda limit: self._read_prefix_locked(record, limit),
        )
        try:
            assert self._validator is not None
            evidence = self._validator.validate(context)
        except Exception:
            # Never log validator exception detail or media bytes.
            return ValidationEvidence(
                transfer_id=record.transfer_id,
                sha256=record.sha256,
                size_bytes=record.size_bytes,
                media_type=record.media_type,
                accepted=False,
                rejection_reason="validator_error",
                validator="validator_exception",
            )
        if not isinstance(evidence, ValidationEvidence):
            return ValidationEvidence(
                transfer_id=record.transfer_id,
                sha256=record.sha256,
                size_bytes=record.size_bytes,
                media_type=record.media_type,
                accepted=False,
                rejection_reason="invalid_validation_evidence",
                validator="invalid",
            )
        return evidence

    def submit_validation_result(
        self, evidence: ValidationEvidence
    ) -> TransferCompleteResponse:
        """Explicit validation gate used by the bounded offline worker.

        This is an internal server integration method, not a browser endpoint.
        It only succeeds while the transfer is ``verifying`` and evidence is
        bound to the exact transfer, hash, size, and media type.
        """
        with self._lock:
            self._require_open()
            if not isinstance(evidence, ValidationEvidence):
                raise invalid("invalid_validation_evidence")
            if (
                not isinstance(evidence.transfer_id, str)
                or not ID_PATTERN.fullmatch(evidence.transfer_id)
            ):
                raise invalid("invalid_validation_evidence")
            record = self._records.get(evidence.transfer_id)
            if record is None:
                raise not_found()
            if record.state is not TransferState.VERIFYING:
                raise conflict("invalid_transfer_state")
            now = self._now()
            self._sweep_locked(now)
            if record.state is not TransferState.VERIFYING:
                raise conflict("invalid_transfer_state")
            return self._apply_validation_locked(record, evidence, now)

    def _apply_validation_locked(
        self,
        record: _TransferRecord,
        evidence: ValidationEvidence,
        now: datetime,
    ) -> TransferCompleteResponse:
        if not isinstance(evidence, ValidationEvidence):
            raise invalid("invalid_validation_evidence")
        try:
            evidence_media = evidence.normalized_media_type()
        except (TypeError, ValueError):
            raise conflict("validation_evidence_mismatch")
        if (
            evidence.transfer_id != record.transfer_id
            or not is_sha256_hex(evidence.sha256)
            or not hmac.compare_digest(evidence.sha256, record.sha256)
            or evidence.size_bytes != record.size_bytes
            or evidence_media is not record.media_type
        ):
            raise conflict("validation_evidence_mismatch")
        if not isinstance(evidence.accepted, bool):
            raise invalid("invalid_validation_evidence")
        if not evidence.accepted:
            reason = self._safe_reason(
                evidence.rejection_reason, "validation_rejected"
            )
            self._terminate_locked(
                record, TransferState.REJECTED, now, reason
            )
            return self._complete_response_locked(record)
        width = evidence.width
        height = evidence.height
        if record.media_type in (MediaType.IMAGE_JPEG, MediaType.IMAGE_PNG):
            if (
                isinstance(width, bool)
                or isinstance(height, bool)
                or not isinstance(width, int)
                or not isinstance(height, int)
                or width < 1
                or height < 1
            ):
                self._terminate_locked(
                    record,
                    TransferState.REJECTED,
                    now,
                    "invalid_validation_dimensions",
                )
                return self._complete_response_locked(record)
            if width * height > self._limits.image_max_pixels:
                self._terminate_locked(
                    record,
                    TransferState.REJECTED,
                    now,
                    "image_pixels_exceeded",
                )
                return self._complete_response_locked(record)
        else:
            if (width is None) != (height is None):
                self._terminate_locked(
                    record,
                    TransferState.REJECTED,
                    now,
                    "invalid_validation_dimensions",
                )
                return self._complete_response_locked(record)
            if width is not None and height is not None:
                if (
                    isinstance(width, bool)
                    or isinstance(height, bool)
                    or not isinstance(width, int)
                    or not isinstance(height, int)
                    or width < 1
                    or height < 1
                    or max(width, height) > self._limits.video_max_dimension
                ):
                    self._terminate_locked(
                        record,
                        TransferState.REJECTED,
                        now,
                        "video_dimensions_exceeded",
                    )
                    return self._complete_response_locked(record)
        receipt_expires = min(
            record.expires_at,
            now + timedelta(seconds=self._limits.unused_temp_delete_seconds),
        )
        receipt_id = self._new_id_locked("rcpt")
        receipt = TransferReceipt(
            receipt_id=receipt_id,
            transfer_id=record.transfer_id,
            target_device_id=record.target_device_id,
            media_type=record.media_type,
            size_bytes=record.size_bytes,
            sha256=record.sha256,
            ready_at=format_timestamp(now),
            expires_at=format_timestamp(receipt_expires),
        )
        record.state = TransferState.READY_FOR_TARGET
        record.ready_at = now
        record.receipt = receipt
        record.receipt_expires_at = receipt_expires
        record.validation = evidence
        record.updated_at = now
        record.last_activity_at = now
        return self._complete_response_locked(record)

    def _complete_response_locked(
        self, record: _TransferRecord
    ) -> TransferCompleteResponse:
        state = record.state
        receipt = record.receipt if state is TransferState.READY_FOR_TARGET else None
        rejection = (
            record.rejection_reason
            if state is TransferState.REJECTED
            else None
        )
        return TransferCompleteResponse(
            transfer_id=record.transfer_id,
            device_id=record.target_device_id,
            state=state,
            receipt=receipt,
            rejection_reason=rejection,
        )

    # ------------------------------------------------------------------
    # Target-only content access
    # ------------------------------------------------------------------
    def open_content(
        self, receiver: ReceiverAuthorization, transfer_id: str
    ) -> ContentHandle:
        with self._lock:
            self._require_open()
            self._require_receiver(receiver)
            if not isinstance(transfer_id, str) or not ID_PATTERN.fullmatch(transfer_id):
                raise not_found()
            record = self._records.get(transfer_id)
            if record is None or record.room_id != receiver.room_id:
                raise not_found()
            if record.target_device_id != receiver.device_id:
                raise forbidden("receipt_target_mismatch")
            now = self._now()
            self._sweep_locked(now)
            if record.state is TransferState.VERIFYING:
                raise conflict("validation_pending")
            if (
                record.state is not TransferState.READY_FOR_TARGET
                or record.receipt is None
                or record.validation is None
                or not record.validation.accepted
            ):
                raise conflict("transfer_not_ready")
            if record.receipt.target_device_id != receiver.device_id:
                raise forbidden("receipt_target_mismatch")
            if (
                now >= record.expires_at
                or (record.receipt_expires_at is not None
                    and now >= record.receipt_expires_at)
            ):
                self._terminate_locked(
                    record, TransferState.EXPIRED, now, "unused_temp"
                )
                raise conflict("transfer_expired")
            fd = self._open_record_path(record, os.O_RDONLY)
            try:
                st = os.fstat(fd)
                if int(st.st_size) != record.size_bytes:
                    raise conflict("storage_corrupt")
            except BaseException:
                os.close(fd)
                raise
            record.last_activity_at = now
            return ContentHandle(self, record, fd, receiver)

    def _read_content(
        self,
        transfer_id: str,
        receiver: ReceiverAuthorization,
        fd: int,
        offset: int,
        length: int,
    ) -> bytes:
        with self._lock:
            self._require_open()
            self._require_receiver(receiver)
            record = self._records.get(transfer_id)
            if record is None or record.room_id != receiver.room_id:
                raise conflict("content_closed")
            if (
                record.target_device_id != receiver.device_id
                or record.state is not TransferState.READY_FOR_TARGET
                or record.receipt is None
                or record.validation is None
                or not record.validation.accepted
            ):
                raise conflict("transfer_not_ready")
            now = self._now()
            self._sweep_locked(now)
            if (
                record.state is not TransferState.READY_FOR_TARGET
                or record.receipt_expires_at is None
                or now >= record.receipt_expires_at
                or now >= record.expires_at
            ):
                raise conflict("transfer_expired")
            try:
                data = os.pread(fd, length, offset)
            except OSError:
                raise conflict("content_unavailable")
            record.last_activity_at = now
            return data

    # ------------------------------------------------------------------
    # Revocation / reset hooks
    # ------------------------------------------------------------------
    def _cancel_matching_locked(
        self, predicate: Callable[[_TransferRecord], bool], reason: str
    ) -> MaintenanceReport:
        now = self._now()
        self._sweep_locked(now)
        affected: list[str] = []
        files_removed = 0
        bytes_freed = 0
        for record in self._records.values():
            if record.state in TERMINAL_STATES:
                continue
            if not predicate(record):
                continue
            removed, freed = self._terminate_locked(
                record, TransferState.CANCELLED, now, reason
            )
            affected.append(record.transfer_id)
            if removed:
                files_removed += 1
                bytes_freed += freed
        return MaintenanceReport(
            affected_transfer_ids=tuple(affected),
            files_removed=files_removed,
            bytes_freed=bytes_freed,
        )

    def revoke_grant(self, grant_id: str) -> MaintenanceReport:
        with self._lock:
            self._require_open()
            if not self._valid_label(grant_id):
                raise invalid("invalid_grant_id")
            self._revoked_grants.add(grant_id)
            return self._cancel_matching_locked(
                lambda record: record.owner_grant_id == grant_id,
                "authorization_revoked",
            )

    def revoke_session(self, session_id: str) -> MaintenanceReport:
        with self._lock:
            self._require_open()
            if not self._valid_label(session_id):
                raise invalid("invalid_session_id")
            self._revoked_sessions.add(session_id)
            return self._cancel_matching_locked(
                lambda record: record.owner_session_id == session_id,
                "authorization_revoked",
            )

    def revoke_device(self, device_id: str) -> MaintenanceReport:
        with self._lock:
            self._require_open()
            if not self._valid_label(device_id):
                raise invalid("invalid_device_id")
            self._revoked_devices.add(device_id)
            return self._cancel_matching_locked(
                lambda record: record.target_device_id == device_id,
                "target_revoked",
            )

    def revoke_room(self, room_id: str) -> MaintenanceReport:
        with self._lock:
            self._require_open()
            if not self._valid_label(room_id):
                raise invalid("invalid_room_id")
            self._revoked_rooms.add(room_id)
            return self._cancel_matching_locked(
                lambda record: record.room_id == room_id,
                "room_revoked",
            )

    def cancel_target_transfers(
        self,
        device_id: str,
        *,
        media_types: frozenset[MediaType] | set[MediaType] | tuple[MediaType, ...] | None = None,
        reason: str = "target_cleanup",
    ) -> MaintenanceReport:
        """Cancel/delete live transfers for one target device without revoking it.

        Used for receiver-side lifecycle cleanup (playback stop, WSS disconnect,
        supersede) while the paired device remains valid for future transfers.
        The device binding itself is not added to the revoked set.
        """
        with self._lock:
            self._require_open()
            if not self._valid_label(device_id):
                raise invalid("invalid_device_id")
            selected_types: frozenset[MediaType] | None
            if media_types is None:
                selected_types = None
            else:
                normalized = set()
                for media_type in media_types:
                    try:
                        normalized.add(
                            media_type
                            if isinstance(media_type, MediaType)
                            else MediaType(media_type)
                        )
                    except (TypeError, ValueError):
                        raise invalid("invalid_media_type")
                selected_types = frozenset(normalized)
            safe_reason = self._safe_reason(reason, "target_cleanup")
            now = self._now()
            self._sweep_locked(now)
            affected: list[str] = []
            files_removed = 0
            bytes_freed = 0
            for record in self._records.values():
                if record.state in TERMINAL_STATES:
                    continue
                if record.target_device_id != device_id:
                    continue
                if selected_types is not None and record.media_type not in selected_types:
                    continue
                removed, freed = self._terminate_locked(
                    record, TransferState.CANCELLED, now, safe_reason
                )
                affected.append(record.transfer_id)
                if removed:
                    files_removed += 1
                    bytes_freed += freed
            return MaintenanceReport(
                affected_transfer_ids=tuple(affected),
                files_removed=files_removed,
                bytes_freed=bytes_freed,
            )

    def purge_all(self) -> MaintenanceReport:
        """Delete all transfer bytes for server reset (records cleared)."""
        with self._lock:
            self._require_open()
            now = self._now()
            affected: list[str] = []
            files_removed = 0
            bytes_freed = 0
            for record in self._records.values():
                removed, freed = self._delete_record_file_locked(record)
                if removed:
                    files_removed += 1
                    bytes_freed += freed
                if record.state not in TERMINAL_STATES:
                    record.state = TransferState.CANCELLED
                    record.cancelled_at = record.cancelled_at or now
                    record.updated_at = now
                    record.receipt = None
                affected.append(record.transfer_id)
            orphan_files, orphan_bytes = self._remove_orphan_files_locked(set())
            files_removed += orphan_files
            bytes_freed += orphan_bytes
            self._records.clear()
            return MaintenanceReport(
                affected_transfer_ids=tuple(affected),
                files_removed=files_removed,
                bytes_freed=bytes_freed,
            )


__all__ = [
    "ContentHandle",
    "DEFAULT_READ_CHUNK_BYTES",
    "DEFAULT_TERMINAL_RETENTION_SECONDS",
    "TransferStorageEngine",
    "VerificationSource",
    "utc_now",
]
