"""Hub-side adapter for the bounded offline MP4 verification worker.

This module contains no media decoder.  It validates a read-only descriptor
or a complete in-memory object by launching one sandboxed subprocess, strictly
decodes bounded typed output, and maps the result onto the existing
``ValidationEvidence`` gate.  Non-MP4 media fail closed as unsupported.
"""

from __future__ import annotations

import fcntl
import os
import stat

from ..models import MediaType, ValidationEvidence
from ..validation import TransferValidator, ValidationContext
from .limits import VideoLimits
from .protocol import (
    VIDEO_REJECTION_REASONS,
    VIDEO_VALIDATOR_NAME,
    VideoProtocolError,
    VideoWorkerResult,
    decode_video_output,
)
from .sandbox import VideoSandboxTools, run_video_worker

VALIDATOR_NAME = VIDEO_VALIDATOR_NAME
_VIDEO_TYPES = frozenset({MediaType.VIDEO_MP4})


class _SourceReject(Exception):
    def __init__(self, reason: str) -> None:
        self.reason = reason
        super().__init__(reason)


def _normalize_video_type(media_type: object) -> MediaType | None:
    try:
        normalized = (
            media_type
            if isinstance(media_type, MediaType)
            else MediaType(media_type)
        )
    except (TypeError, ValueError):
        return None
    if normalized not in _VIDEO_TYPES:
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
    limits: VideoLimits,
    tools: VideoSandboxTools | None,
) -> VideoWorkerResult:
    if declared_size > limits.max_bytes:
        return VideoWorkerResult.rejected("video_size_exceeded")
    execution = run_video_worker(
        readonly_fd=fd,
        media_type=media_type.value,
        declared_size=declared_size,
        limits=limits,
        tools=tools,
    )
    if execution.failure_reason is not None:
        return VideoWorkerResult.rejected(execution.failure_reason)
    try:
        return decode_video_output(
            execution.stdout,
            expected_media_type=media_type.value,
            expected_size_bytes=declared_size,
            max_long_side=limits.max_long_side,
            max_short_side=limits.max_short_side,
            max_output_bytes=limits.max_output_bytes,
        )
    except VideoProtocolError as error:
        return VideoWorkerResult.rejected(error.reason)


def verify_fd(
    source_fd: int,
    media_type: MediaType | str,
    *,
    declared_size: int,
    limits: VideoLimits | None = None,
    tools: VideoSandboxTools | None = None,
) -> VideoWorkerResult:
    """Verify an already-open read-only regular-file descriptor.

    The descriptor is reopened as a fresh read-only file description so the
    worker starts at offset zero and can never write the source.  Media bytes
    never enter an in-process decoder; they are read only inside the sandbox.
    """

    active_limits = limits or VideoLimits()
    normalized = _normalize_video_type(media_type)
    if normalized is None:
        return VideoWorkerResult.rejected("unsupported_media_type")
    if (
        isinstance(declared_size, bool)
        or not isinstance(declared_size, int)
        or declared_size < 1
    ):
        return VideoWorkerResult.rejected("size_mismatch")
    if declared_size > active_limits.max_bytes:
        return VideoWorkerResult.rejected("video_size_exceeded")
    try:
        duplicate = _readonly_dup(source_fd)
    except _SourceReject as error:
        return VideoWorkerResult.rejected(error.reason)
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


# Short alias matching the image validator API.
verify_video_fd = verify_fd


def verify_bytes(
    data: bytes,
    media_type: MediaType | str,
    *,
    limits: VideoLimits | None = None,
    tools: VideoSandboxTools | None = None,
) -> VideoWorkerResult:
    """Verify an immutable in-memory object through a sealed-like read-only FD."""

    active_limits = limits or VideoLimits()
    normalized = _normalize_video_type(media_type)
    if normalized is None:
        return VideoWorkerResult.rejected("unsupported_media_type")
    if not isinstance(data, (bytes, bytearray, memoryview)):
        return VideoWorkerResult.rejected("source_unreadable")
    payload = bytes(data)
    if len(payload) == 0:
        return VideoWorkerResult.rejected("invalid_signature")
    if len(payload) > active_limits.max_bytes:
        return VideoWorkerResult.rejected("video_size_exceeded")
    try:
        memfd = os.memfd_create(
            "masach-video-worker-input",
            getattr(os, "MFD_CLOEXEC", 0),
        )
    except (AttributeError, OSError):
        return VideoWorkerResult.rejected("sandbox_unavailable")
    try:
        view = memoryview(payload)
        written = 0
        while written < len(view):
            try:
                count = os.write(memfd, view[written:])
            except OSError:
                return VideoWorkerResult.rejected("source_unreadable")
            if count <= 0:
                return VideoWorkerResult.rejected("source_unreadable")
            written += count
        os.lseek(memfd, 0, os.SEEK_SET)
        try:
            duplicate = _reopen_readonly(memfd)
        except _SourceReject as error:
            return VideoWorkerResult.rejected(error.reason)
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


verify_video_bytes = verify_bytes


def verify_source(
    source: object,
    *,
    limits: VideoLimits | None = None,
    tools: VideoSandboxTools | None = None,
) -> VideoWorkerResult:
    """Verify an engine ``VerificationSource`` (FD-bound verifying object)."""

    try:
        fd = getattr(source, "fd")
        media_type = getattr(source, "media_type")
        size_bytes = getattr(source, "size_bytes")
    except AttributeError:
        return VideoWorkerResult.rejected("source_unreadable")
    if isinstance(size_bytes, bool) or not isinstance(size_bytes, int):
        return VideoWorkerResult.rejected("size_mismatch")
    return verify_fd(
        fd,
        media_type,
        declared_size=size_bytes,
        limits=limits,
        tools=tools,
    )


def validate_context(
    context: ValidationContext,
    *,
    limits: VideoLimits | None = None,
    tools: VideoSandboxTools | None = None,
) -> ValidationEvidence:
    """Validate a ``ValidationContext`` using the offline video worker.

    The current engine ``ValidationContext`` exposes only a bounded
    ``read_prefix`` clamped to 1 MiB.  If the callback does not return the
    complete declared object, this fails closed as ``source_truncated`` rather
    than accepting a partial clip.  Full <=500 MiB support uses the engine's
    read-only FD (``open_verification_source``/``verify_source``) and applies
    evidence through ``TransferStorageEngine.submit_validation_result``.
    """

    active_limits = limits or VideoLimits()
    normalized = _normalize_video_type(context.media_type)
    if normalized is None:
        return _rejected_evidence(context, "unsupported_media_type")
    size_bytes = context.size_bytes
    if (
        isinstance(size_bytes, bool)
        or not isinstance(size_bytes, int)
        or size_bytes < 1
    ):
        return _rejected_evidence(context, "size_mismatch")
    if size_bytes > active_limits.max_bytes:
        return _rejected_evidence(context, "video_size_exceeded")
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
    result = VideoWorkerResult.rejected(reason)
    return make_validation_evidence(
        result,
        transfer_id=context.transfer_id,
        sha256=context.sha256,
        size_bytes=context.size_bytes,
        media_type=context.media_type,
    )


def make_validation_evidence(
    result: VideoWorkerResult,
    *,
    transfer_id: str,
    sha256: str,
    size_bytes: int,
    media_type: MediaType | str,
) -> ValidationEvidence:
    if not isinstance(result, VideoWorkerResult):
        result = VideoWorkerResult.rejected("worker_exception")
    if not result.accepted:
        reason = result.rejection_reason
        if reason not in VIDEO_REJECTION_REASONS:
            reason = "worker_exception"
        return ValidationEvidence(
            transfer_id=transfer_id,
            sha256=sha256,
            size_bytes=size_bytes,
            media_type=media_type,
            accepted=False,
            width=None,
            height=None,
            rejection_reason=reason,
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


make_video_validation_evidence = make_validation_evidence


class OfflineVideoValidator(TransferValidator):
    """Existing-engine validator adapter backed by the bounded video worker."""

    def __init__(
        self,
        *,
        limits: VideoLimits | None = None,
        tools: VideoSandboxTools | None = None,
    ) -> None:
        self._limits = limits or VideoLimits()
        self._tools = tools

    @property
    def limits(self) -> VideoLimits:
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
    "OfflineVideoValidator",
    "VALIDATOR_NAME",
    "make_validation_evidence",
    "make_video_validation_evidence",
    "validate_context",
    "verify_bytes",
    "verify_fd",
    "verify_source",
    "verify_video_bytes",
    "verify_video_fd",
]
