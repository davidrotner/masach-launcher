"""Bounded typed protocol between the hub and the offline image worker.

The worker never receives a filename, URL, client metadata, or decoded pixel
buffer.  Its stdout is a single small JSON object with a fixed key set and a
fixed rejection-reason vocabulary.  The parent rejects oversized, malformed,
extra-field, or wrong-type output before constructing ``ValidationEvidence``.
"""

from __future__ import annotations

import json
from dataclasses import dataclass

WORKER_PROTOCOL_VERSION = 1

REJECTION_REASONS = frozenset({
    "animated_image",
    "decode_failed",
    "decode_timeout",
    "decoder_limited",
    "dependency_missing",
    "image_pixels_exceeded",
    "image_size_exceeded",
    "invalid_dimensions",
    "invalid_png_chunk",
    "invalid_png_crc",
    "invalid_png_header",
    "invalid_signature",
    "malformed_jpeg",
    "malformed_png",
    "media_type_mismatch",
    "missing_dimensions",
    "sandbox_failed",
    "sandbox_unavailable",
    "size_mismatch",
    "source_not_regular",
    "source_read_only_required",
    "source_truncated",
    "source_unreadable",
    "trailing_data",
    "truncated_jpeg",
    "truncated_png",
    "unsupported_jpeg_precision",
    "unsupported_media_type",
    "worker_exception",
    "worker_nonzero_exit",
    "worker_output_invalid",
    "worker_output_too_large",
    "worker_timeout",
})

_DUPLICATE = object()


class WorkerProtocolError(ValueError):
    """Invalid bounded worker output; reason is always a safe code."""

    def __init__(self, reason: str) -> None:
        self.reason = reason if reason in REJECTION_REASONS else "worker_output_invalid"
        super().__init__(self.reason)


@dataclass(frozen=True)
class WorkerResult:
    """Typed, metadata-free result returned by the offline image worker."""

    accepted: bool
    media_type: str | None = None
    width: int | None = None
    height: int | None = None
    orientation: int | None = None
    size_bytes: int | None = None
    rejection_reason: str | None = None
    validator: str = "hub.transfers.worker.OfflineImageValidator"

    @classmethod
    def rejected(cls, reason: str, *, validator: str | None = None) -> "WorkerResult":
        safe = reason if reason in REJECTION_REASONS else "worker_exception"
        return cls(
            accepted=False,
            rejection_reason=safe,
            validator=validator or cls.validator,
        )


def _is_int(value: object) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def _object_without_duplicates(pairs: list[tuple[str, object]]) -> dict[str, object]:
    result: dict[str, object] = {}
    for key, value in pairs:
        if key in result:
            raise WorkerProtocolError("worker_output_invalid")
        result[key] = value
    return result


def decode_worker_output(
    raw: bytes,
    *,
    expected_media_type: str,
    expected_size_bytes: int,
    max_pixels: int,
    max_output_bytes: int,
) -> WorkerResult:
    """Strictly decode the worker's bounded stdout into a ``WorkerResult``."""

    if not isinstance(raw, bytes):
        raise WorkerProtocolError("worker_output_invalid")
    if len(raw) > max_output_bytes:
        raise WorkerProtocolError("worker_output_too_large")
    if not raw:
        raise WorkerProtocolError("worker_output_invalid")
    try:
        text = raw.decode("utf-8")
        parsed = json.loads(
            text,
            object_pairs_hook=_object_without_duplicates,
            parse_constant=lambda _value: (_ for _ in ()).throw(
                WorkerProtocolError("worker_output_invalid")
            ),
        )
    except WorkerProtocolError:
        raise
    except (UnicodeDecodeError, ValueError, TypeError):
        raise WorkerProtocolError("worker_output_invalid")
    if not isinstance(parsed, dict):
        raise WorkerProtocolError("worker_output_invalid")
    if set(parsed.keys()) not in (
        {"version", "status", "reason"},
        {"version", "status", "mediaType", "width", "height", "orientation", "bytes"},
    ):
        raise WorkerProtocolError("worker_output_invalid")
    if not _is_int(parsed.get("version")) or parsed["version"] != WORKER_PROTOCOL_VERSION:
        raise WorkerProtocolError("worker_output_invalid")
    status = parsed.get("status")
    if status == "rejected":
        reason = parsed.get("reason")
        if not isinstance(reason, str) or reason not in REJECTION_REASONS:
            raise WorkerProtocolError("worker_output_invalid")
        return WorkerResult.rejected(reason)
    if status != "accepted":
        raise WorkerProtocolError("worker_output_invalid")
    media_type = parsed.get("mediaType")
    width = parsed.get("width")
    height = parsed.get("height")
    orientation = parsed.get("orientation")
    size_bytes = parsed.get("bytes")
    if media_type != expected_media_type:
        raise WorkerProtocolError("worker_output_invalid")
    if not (_is_int(width) and _is_int(height) and width >= 1 and height >= 1):
        raise WorkerProtocolError("worker_output_invalid")
    if width * height > max_pixels:
        raise WorkerProtocolError("worker_output_invalid")
    if not (_is_int(orientation) and 1 <= orientation <= 8):
        raise WorkerProtocolError("worker_output_invalid")
    if not (_is_int(size_bytes) and size_bytes == expected_size_bytes):
        raise WorkerProtocolError("worker_output_invalid")
    return WorkerResult(
        accepted=True,
        media_type=media_type,
        width=width,
        height=height,
        orientation=orientation,
        size_bytes=size_bytes,
    )


__all__ = [
    "REJECTION_REASONS",
    "WORKER_PROTOCOL_VERSION",
    "WorkerProtocolError",
    "WorkerResult",
    "decode_worker_output",
]
