"""Strict bounded typed protocol for the offline MP4 video worker.

The worker receives only a read-only source descriptor and fixed limits.  It
returns one small JSON object with an exact key set and a closed rejection
vocabulary; no filename, path, metadata tags, decoded samples, or decoder
stderr is ever accepted back into the hub.
"""

from __future__ import annotations

import json
from dataclasses import dataclass

VIDEO_WORKER_PROTOCOL_VERSION = 1
VIDEO_VALIDATOR_NAME = "hub.transfers.video.OfflineVideoValidator"

VIDEO_REJECTION_REASONS = frozenset({
    "audio_codec_mismatch",
    "audio_format_invalid",
    "decode_failed",
    "decode_timeout",
    "decoder_limited",
    "dependency_missing",
    "drm_not_allowed",
    "external_reference",
    "fragmented_mp4_unsupported",
    "frame_rate_exceeded",
    "frame_rate_invalid",
    "hdr_not_allowed",
    "interlaced_not_allowed",
    "invalid_dimensions",
    "invalid_frame_rate",
    "invalid_signature",
    "malformed_mp4",
    "media_type_mismatch",
    "missing_media_data",
    "missing_video_stream",
    "playlist_not_allowed",
    "sandbox_failed",
    "sandbox_unavailable",
    "size_mismatch",
    "source_not_regular",
    "source_read_only_required",
    "source_truncated",
    "source_unreadable",
    "trailing_data",
    "truncated_mp4",
    "unexpected_stream",
    "unsupported_audio_codec",
    "unsupported_bit_depth",
    "unsupported_container",
    "unsupported_media_type",
    "unsupported_pixel_format",
    "unsupported_video_codec",
    "unsupported_video_profile",
    "video_dimensions_exceeded",
    "video_size_exceeded",
    "worker_exception",
    "worker_nonzero_exit",
    "worker_output_invalid",
    "worker_output_too_large",
    "worker_timeout",
})

# Kept as a safe alias for callers that mirror the image worker API.
REJECTION_REASONS = VIDEO_REJECTION_REASONS


class VideoProtocolError(ValueError):
    """Invalid bounded worker output; the reason is always a safe code."""

    def __init__(self, reason: str) -> None:
        self.reason = (
            reason if reason in VIDEO_REJECTION_REASONS else "worker_output_invalid"
        )
        super().__init__(self.reason)


@dataclass(frozen=True)
class VideoWorkerResult:
    """Metadata-free typed result returned by the offline video worker."""

    accepted: bool
    media_type: str | None = None
    width: int | None = None
    height: int | None = None
    size_bytes: int | None = None
    rejection_reason: str | None = None
    validator: str = VIDEO_VALIDATOR_NAME

    @classmethod
    def rejected(
        cls,
        reason: str,
        *,
        validator: str | None = None,
    ) -> "VideoWorkerResult":
        safe = reason if reason in VIDEO_REJECTION_REASONS else "worker_exception"
        return cls(
            accepted=False,
            rejection_reason=safe,
            validator=validator or cls.validator,
        )


# Short alias with the same shape as the image worker result.
WorkerResult = VideoWorkerResult
WorkerViewResult = VideoWorkerResult


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _object_without_duplicates(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise VideoProtocolError("worker_output_invalid")
        result[key] = value
    return result


def _valid_dimensions(
    width: int,
    height: int,
    *,
    max_long_side: int,
    max_short_side: int,
) -> bool:
    if width < 1 or height < 1:
        return False
    long_side = max(width, height)
    short_side = min(width, height)
    return long_side <= max_long_side and short_side <= max_short_side


def decode_video_output(
    raw: bytes,
    *,
    expected_media_type: str = "video/mp4",
    expected_size_bytes: int,
    max_long_side: int = 1920,
    max_short_side: int = 1080,
    max_output_bytes: int = 1024,
) -> VideoWorkerResult:
    """Strictly decode the worker's bounded stdout into a typed result."""

    if not isinstance(raw, bytes):
        raise VideoProtocolError("worker_output_invalid")
    if len(raw) > max_output_bytes:
        raise VideoProtocolError("worker_output_too_large")
    if not raw:
        raise VideoProtocolError("worker_output_invalid")
    try:
        text = raw.decode("utf-8")
        parsed = json.loads(
            text,
            object_pairs_hook=_object_without_duplicates,
            parse_constant=lambda _value: (_ for _ in ()).throw(
                VideoProtocolError("worker_output_invalid")
            ),
        )
    except VideoProtocolError:
        raise
    except (UnicodeDecodeError, ValueError, TypeError):
        raise VideoProtocolError("worker_output_invalid")
    if not isinstance(parsed, dict):
        raise VideoProtocolError("worker_output_invalid")
    if set(parsed.keys()) not in (
        {"version", "status", "reason"},
        {"version", "status", "mediaType", "width", "height", "bytes"},
    ):
        raise VideoProtocolError("worker_output_invalid")
    if (
        not _is_int(parsed.get("version"))
        or parsed["version"] != VIDEO_WORKER_PROTOCOL_VERSION
    ):
        raise VideoProtocolError("worker_output_invalid")
    status = parsed.get("status")
    if status == "rejected":
        reason = parsed.get("reason")
        if not isinstance(reason, str) or reason not in VIDEO_REJECTION_REASONS:
            raise VideoProtocolError("worker_output_invalid")
        return VideoWorkerResult.rejected(reason)
    if status != "accepted":
        raise VideoProtocolError("worker_output_invalid")
    media_type = parsed.get("mediaType")
    width = parsed.get("width")
    height = parsed.get("height")
    size_bytes = parsed.get("bytes")
    if media_type != expected_media_type:
        raise VideoProtocolError("worker_output_invalid")
    if not (_is_int(width) and _is_int(height)):
        raise VideoProtocolError("worker_output_invalid")
    if not _valid_dimensions(
        width,
        height,
        max_long_side=max_long_side,
        max_short_side=max_short_side,
    ):
        raise VideoProtocolError("worker_output_invalid")
    if not (_is_int(size_bytes) and size_bytes == expected_size_bytes):
        raise VideoProtocolError("worker_output_invalid")
    return VideoWorkerResult(
        accepted=True,
        media_type=media_type,
        width=width,
        height=height,
        size_bytes=size_bytes,
    )


# Compatibility aliases mirroring the image worker protocol names.
WORKER_PROTOCOL_VERSION = VIDEO_WORKER_PROTOCOL_VERSION
WorkerProtocolError = VideoProtocolError
decode_worker_output = decode_video_output

__all__ = [
    "REJECTION_REASONS",
    "VIDEO_REJECTION_REASONS",
    "VIDEO_VALIDATOR_NAME",
    "VIDEO_WORKER_PROTOCOL_VERSION",
    "WORKER_PROTOCOL_VERSION",
    "VideoProtocolError",
    "VideoWorkerResult",
    "WorkerProtocolError",
    "WorkerResult",
    "WorkerViewResult",
    "decode_video_output",
    "decode_worker_output",
]
