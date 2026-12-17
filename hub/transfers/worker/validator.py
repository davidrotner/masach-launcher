"""Hub-side adapter for the bounded offline image verification worker.

This module contains no image decoder.  It converts bytes/FD input into one
sandboxed subprocess call, strictly decodes bounded typed output, and maps the
result onto the existing ``ValidationEvidence`` gate.  Non-JPEG/PNG media
(HEIC, MP4/video) fail closed as unsupported until separately validated.
"""

from __future__ import annotations

import fcntl
import os
import stat

from ..models import MediaType, ValidationEvidence
from ..validation import TransferValidator, ValidationContext
from .limits import WorkerLimits
from .protocol import (
    WorkerProtocolError,
    WorkerResult,
    decode_worker_output,
)
from .sandbox import SandboxTools, run_worker

VALIDATOR_NAME = "hub.transfers.worker.OfflineImageValidator"
_IMAGE_TYPES = frozenset({MediaType.IMAGE_JPEG, MediaType.IMAGE_PNG})


class _SourceReject(Exception):
    def __init__(self, reason: str) -> None:
        self.reason = reason
        super().__init__(reason)


def _normalize_image_type(media_type: object) -> MediaType | None:
    try:
        normalized = media_type if isinstance(media_type, MediaType) else MediaType(media_type)
    except (TypeError, ValueError):
        return None
    if normalized not in _IMAGE_TYPES:
        return None
    return normalized


def _reopen_readonly(fd: int) -> int:
    try:
        source_stat = os.fstat(fd)
    except OSError:
        raise _SourceReject("source_unreadable")
    if not stat.S_ISREG(source_stat.st_mode):
        raise _SourceReject("source_not_regular")
    try:
        duplicate = os.open(
            f"/proc/self/fd/{fd}",
            os.O_RDONLY | getattr(os, "O_CLOEXEC", 0),
        )
    except OSError:
        raise _SourceReject("source_unreadable")
    try:
        duplicate_stat = os.fstat(duplicate)
        if (
            not stat.S_ISREG(duplicate_stat.st_mode)
            or duplicate_stat.st_dev != source_stat.st_dev
            or duplicate_stat.st_ino != source_stat.st_ino
        ):
            raise _SourceReject("source_unreadable")
        os.lseek(duplicate, 0, os.SEEK_SET)
        return duplicate
    except BaseException:
        os.close(duplicate)
        raise


def _readonly_dup(fd: int) -> int:
    if isinstance(fd, bool) or not isinstance(fd, int) or fd < 0:
        raise _SourceReject("source_unreadable")
    try:
        source_stat = os.fstat(fd)
    except OSError:
        raise _SourceReject("source_unreadable")
    if not stat.S_ISREG(source_stat.st_mode):
        raise _SourceReject("source_not_regular")
    try:
        access_mode = fcntl.fcntl(fd, fcntl.F_GETFL) & os.O_ACCMODE
    except OSError:
        raise _SourceReject("source_unreadable")
    if access_mode != os.O_RDONLY:
        raise _SourceReject("source_read_only_required")
    return _reopen_readonly(fd)


def _verify_readonly_fd(
    fd: int,
    media_type: MediaType,
    declared_size: int,
    *,
    limits: WorkerLimits,
    tools: SandboxTools | None,
) -> WorkerResult:
    if declared_size > limits.max_bytes:
        return WorkerResult.rejected("image_size_exceeded")
    execution = run_worker(
        readonly_fd=fd,
        media_type=media_type.value,
        declared_size=declared_size,
        limits=limits,
        tools=tools,
    )
    if execution.failure_reason is not None:
        return WorkerResult.rejected(execution.failure_reason)
    try:
        return decode_worker_output(
            execution.stdout,
            expected_media_type=media_type.value,
            expected_size_bytes=declared_size,
            max_pixels=limits.max_pixels,
            max_output_bytes=limits.max_output_bytes,
        )
    except WorkerProtocolError as error:
        return WorkerResult.rejected(error.reason)


def verify_fd(
    source_fd: int,
    media_type: MediaType | str,
    *,
    declared_size: int,
    limits: WorkerLimits | None = None,
    tools: SandboxTools | None = None,
) -> WorkerResult:
    """Verify an already-open read-only regular-file descriptor.

    The descriptor is reopened as a fresh read-only file description so the
    worker starts at offset zero and cannot write to the source.  Media bytes
    never enter an in-process decoder; they are read only inside the sandbox.
    """

    active_limits = limits or WorkerLimits()
    normalized = _normalize_image_type(media_type)
    if normalized is None:
        return WorkerResult.rejected("unsupported_media_type")
    if isinstance(declared_size, bool) or not isinstance(declared_size, int) or declared_size < 1:
        return WorkerResult.rejected("size_mismatch")
    if declared_size > active_limits.max_bytes:
        return WorkerResult.rejected("image_size_exceeded")
    try:
        duplicate = _readonly_dup(source_fd)
    except _SourceReject as error:
        return WorkerResult.rejected(error.reason)
    try:
        return _verify_readonly_fd(
            duplicate,
            normalized,
            declared_size,
            limits=active_limits,
            tools=tools,
        )
    finally:
        try:
            os.close(duplicate)
        except OSError:
            pass


def verify_bytes(
    data: bytes,
    media_type: MediaType | str,
    *,
    limits: WorkerLimits | None = None,
    tools: SandboxTools | None = None,
) -> WorkerResult:
    """Verify an immutable in-memory object by copying it to a sealed-like FD."""

    active_limits = limits or WorkerLimits()
    normalized = _normalize_image_type(media_type)
    if normalized is None:
        return WorkerResult.rejected("unsupported_media_type")
    if not isinstance(data, (bytes, bytearray, memoryview)):
        return WorkerResult.rejected("source_unreadable")
    payload = bytes(data)
    if len(payload) == 0:
        return WorkerResult.rejected("invalid_signature")
    if len(payload) > active_limits.max_bytes:
        return WorkerResult.rejected("image_size_exceeded")
    try:
        memfd = os.memfd_create(
            "masach-transfer-worker-input",
            getattr(os, "MFD_CLOEXEC", 0),
        )
    except (AttributeError, OSError):
        return WorkerResult.rejected("sandbox_unavailable")
    try:
        view = memoryview(payload)
        written = 0
        while written < len(view):
            try:
                count = os.write(memfd, view[written:])
            except OSError:
                return WorkerResult.rejected("source_unreadable")
            if count <= 0:
                return WorkerResult.rejected("source_unreadable")
            written += count
        os.lseek(memfd, 0, os.SEEK_SET)
        try:
            duplicate = _reopen_readonly(memfd)
        except _SourceReject as error:
            return WorkerResult.rejected(error.reason)
        try:
            return _verify_readonly_fd(
                duplicate,
                normalized,
                len(payload),
                limits=active_limits,
                tools=tools,
            )
        finally:
            try:
                os.close(duplicate)
            except OSError:
                pass
    finally:
        try:
            os.close(memfd)
        except OSError:
            pass


def validate_context(
    context: ValidationContext,
    *,
    limits: WorkerLimits | None = None,
    tools: SandboxTools | None = None,
) -> ValidationEvidence:
    """Validate a ``ValidationContext`` using the offline worker.

    The current engine ``ValidationContext`` exposes only a bounded
    ``read_prefix`` clamped to 1 MiB.  If the callback does not return the
    complete declared object, the request fails closed as ``source_truncated``
    rather than accepting a partial decode.  A future server integration can
    use ``verify_fd`` over an engine-owned read-only FD and apply the returned
    evidence through ``TransferStorageEngine.submit_validation_result``.
    """

    active_limits = limits or WorkerLimits()
    normalized = _normalize_image_type(context.media_type)
    if normalized is None:
        return _rejected_evidence(context, "unsupported_media_type")
    size_bytes = context.size_bytes
    if (isinstance(size_bytes, bool) or not isinstance(size_bytes, int)
            or size_bytes < 1):
        return _rejected_evidence(context, "size_mismatch")
    if size_bytes > active_limits.max_bytes:
        return _rejected_evidence(context, "image_size_exceeded")
    try:
        data = context.read_prefix(size_bytes)
    except Exception:
        return _rejected_evidence(context, "source_unreadable")
    if not isinstance(data, bytes):
        return _rejected_evidence(context, "source_unreadable")
    if len(data) < size_bytes:
        return _rejected_evidence(context, "source_truncated")
    if len(data) > size_bytes:
        return _rejected_evidence(context, "size_mismatch")
    result = verify_bytes(
        data,
        normalized,
        limits=active_limits,
        tools=tools,
    )
    return make_validation_evidence(
        result,
        transfer_id=context.transfer_id,
        sha256=context.sha256,
        size_bytes=size_bytes,
        media_type=normalized,
    )


def _rejected_evidence(
    context: ValidationContext,
    reason: str,
) -> ValidationEvidence:
    result = WorkerResult.rejected(reason)
    return make_validation_evidence(
        result,
        transfer_id=context.transfer_id,
        sha256=context.sha256,
        size_bytes=context.size_bytes,
        media_type=context.media_type,
    )


def make_validation_evidence(
    result: WorkerResult,
    *,
    transfer_id: str,
    sha256: str,
    size_bytes: int,
    media_type: MediaType | str,
) -> ValidationEvidence:
    if not isinstance(result, WorkerResult):
        result = WorkerResult.rejected("worker_exception")
    if not result.accepted:
        return ValidationEvidence(
            transfer_id=transfer_id,
            sha256=sha256,
            size_bytes=size_bytes,
            media_type=media_type,
            accepted=False,
            width=None,
            height=None,
            rejection_reason=result.rejection_reason or "worker_exception",
            validator=result.validator,
        )
    return ValidationEvidence(
        transfer_id=transfer_id,
        sha256=sha256,
        size_bytes=size_bytes,
        media_type=media_type,
        accepted=True,
        width=result.width,
        height=result.height,
        rejection_reason=None,
        validator=result.validator,
    )


class OfflineImageValidator(TransferValidator):
    """Existing-engine validator adapter backed by the bounded worker."""

    def __init__(
        self,
        *,
        limits: WorkerLimits | None = None,
        tools: SandboxTools | None = None,
    ) -> None:
        self._limits = limits or WorkerLimits()
        self._tools = tools

    @property
    def limits(self) -> WorkerLimits:
        return self._limits

    def validate(self, context: ValidationContext) -> ValidationEvidence:
        try:
            return validate_context(
                context,
                limits=self._limits,
                tools=self._tools,
            )
        except Exception:
            return _rejected_evidence(context, "worker_exception")


__all__ = [
    "OfflineImageValidator",
    "VALIDATOR_NAME",
    "make_validation_evidence",
    "validate_context",
    "verify_bytes",
    "verify_fd",
]
