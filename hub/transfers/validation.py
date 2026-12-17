"""Bounded, non-decoding structural checks and the validation-gate protocol.

The hub never decodes pixels, video frames, or audio.  ``SafeHeaderValidator``
only reads a bounded prefix and inspects container headers (PNG signature and
IHDR, JPEG SOF marker, MP4 ftyp marker).  A real deployment should still run a
bounded, offline, no-network validator worker for full dimensions, orientation,
EXIF/location handling, and MP4/H.264/AAC compatibility; its result is applied
through the engine's explicit validation gate.
"""

from __future__ import annotations

import zlib
from dataclasses import dataclass
from typing import Callable, Protocol

from .models import MediaType, ValidationEvidence

MAX_HEADER_BYTES = 1_048_576
VALIDATOR_NAME = "hub.transfers.validation.SafeHeaderValidator"

_JPEG_SOF_MARKERS = frozenset({
    0xC0, 0xC1, 0xC2, 0xC3,
    0xC5, 0xC6, 0xC7,
    0xC9, 0xCA, 0xCB,
    0xCD, 0xCE, 0xCF,
})
_PNG_ALLOWED_BIT_DEPTHS = frozenset({1, 2, 4, 8, 16})
_PNG_ALLOWED_COLOR_TYPES = frozenset({0, 2, 3, 4, 6})
_MP4_ALLOWED_BRANDS = frozenset({
    b"isom", b"iso2", b"iso5", b"iso6",
    b"mp41", b"mp42", b"mp71",
    b"avc1", b"M4V ", b"dash", b"msdh", b"msix",
})
_MP4_BOX_TYPES = frozenset({b"moov", b"mdat", b"free", b"wide", b"skip", b"uuid"})


@dataclass(frozen=True)
class ValidationContext:
    transfer_id: str
    media_type: MediaType
    size_bytes: int
    sha256: str
    read_prefix: Callable[[int], bytes]


class TransferValidator(Protocol):
    def validate(self, context: ValidationContext) -> ValidationEvidence: ...


class SafeHeaderValidator:
    """Safe bounded container-header check; never decompresses or decodes."""

    def _evidence(
        self,
        context: ValidationContext,
        *,
        accepted: bool,
        width: int | None = None,
        height: int | None = None,
        rejection_reason: str | None = None,
    ) -> ValidationEvidence:
        return ValidationEvidence(
            transfer_id=context.transfer_id,
            sha256=context.sha256,
            size_bytes=context.size_bytes,
            media_type=context.media_type,
            accepted=accepted,
            width=width,
            height=height,
            rejection_reason=rejection_reason,
            validator=VALIDATOR_NAME,
        )

    def validate(self, context: ValidationContext) -> ValidationEvidence:
        media_type = context.media_type
        try:
            if media_type is MediaType.IMAGE_JPEG:
                return self._validate_jpeg(context)
            if media_type is MediaType.IMAGE_PNG:
                return self._validate_png(context)
            if media_type is MediaType.VIDEO_MP4:
                return self._validate_mp4(context)
        except (OSError, ValueError, TypeError):
            return self._evidence(
                context, accepted=False, rejection_reason="malformed_header"
            )
        return self._evidence(
            context, accepted=False, rejection_reason="unsupported_media_type"
        )

    def _validate_jpeg(self, context: ValidationContext) -> ValidationEvidence:
        data = context.read_prefix(MAX_HEADER_BYTES)
        if len(data) < 4 or data[:2] != b"\xff\xd8":
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_jpeg_signature"
            )
        index = 2
        while index < len(data):
            if data[index] != 0xFF:
                return self._evidence(
                    context, accepted=False, rejection_reason="malformed_jpeg"
                )
            while index < len(data) and data[index] == 0xFF:
                index += 1
            if index >= len(data):
                return self._evidence(
                    context, accepted=False, rejection_reason="truncated_header"
                )
            marker = data[index]
            index += 1
            if marker == 0xD9:
                return self._evidence(
                    context, accepted=False, rejection_reason="missing_dimensions"
                )
            if marker == 0x01 or 0xD0 <= marker <= 0xD7:
                continue
            if marker == 0xDA:
                return self._evidence(
                    context, accepted=False, rejection_reason="missing_dimensions"
                )
            if index + 2 > len(data):
                return self._evidence(
                    context, accepted=False, rejection_reason="truncated_header"
                )
            segment_length = int.from_bytes(data[index:index + 2], "big")
            if segment_length < 2:
                return self._evidence(
                    context, accepted=False, rejection_reason="malformed_jpeg"
                )
            if marker in _JPEG_SOF_MARKERS:
                if segment_length < 7 or index + 7 > len(data):
                    return self._evidence(
                        context, accepted=False, rejection_reason="truncated_header"
                    )
                height = int.from_bytes(data[index + 3:index + 5], "big")
                width = int.from_bytes(data[index + 5:index + 7], "big")
                if width < 1 or height < 1:
                    return self._evidence(
                        context, accepted=False, rejection_reason="invalid_dimensions"
                    )
                return self._evidence(
                    context, accepted=True, width=width, height=height
                )
            if index + segment_length > len(data):
                return self._evidence(
                    context, accepted=False, rejection_reason="truncated_header"
                )
            index += segment_length
        return self._evidence(
            context, accepted=False, rejection_reason="missing_dimensions"
        )

    def _validate_png(self, context: ValidationContext) -> ValidationEvidence:
        data = context.read_prefix(33)
        if len(data) < 33 or data[:8] != b"\x89PNG\r\n\x1a\n":
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_png_signature"
            )
        length = int.from_bytes(data[8:12], "big")
        if length != 13 or data[12:16] != b"IHDR":
            return self._evidence(
                context, accepted=False, rejection_reason="missing_ihdr"
            )
        width = int.from_bytes(data[16:20], "big")
        height = int.from_bytes(data[20:24], "big")
        bit_depth = data[24]
        color_type = data[25]
        compression = data[26]
        filter_method = data[27]
        interlace = data[28]
        if width < 1 or height < 1:
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_dimensions"
            )
        if (
            bit_depth not in _PNG_ALLOWED_BIT_DEPTHS
            or color_type not in _PNG_ALLOWED_COLOR_TYPES
            or compression != 0
            or filter_method != 0
            or interlace not in (0, 1)
        ):
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_png_header"
            )
        crc = int.from_bytes(data[29:33], "big")
        if (zlib.crc32(data[12:29]) & 0xFFFFFFFF) != crc:
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_png_crc"
            )
        return self._evidence(
            context, accepted=True, width=width, height=height
        )

    def _validate_mp4(self, context: ValidationContext) -> ValidationEvidence:
        data = context.read_prefix(4096)
        if len(data) < 16 or data[4:8] != b"ftyp":
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_mp4_signature"
            )
        box_size = int.from_bytes(data[:4], "big")
        if box_size < 16 or box_size > 2048 or box_size > context.size_bytes:
            return self._evidence(
                context, accepted=False, rejection_reason="invalid_ftyp_size"
            )
        major_brand = data[8:12]
        if major_brand not in _MP4_ALLOWED_BRANDS:
            return self._evidence(
                context, accepted=False, rejection_reason="unsupported_mp4_brand"
            )
        if len(data) < box_size + 8:
            return self._evidence(
                context, accepted=False, rejection_reason="missing_mp4_box"
            )
        next_size = int.from_bytes(data[box_size:box_size + 4], "big")
        next_type = data[box_size + 4:box_size + 8]
        if (
            next_size < 8
            or next_type not in _MP4_BOX_TYPES
            or box_size + next_size > context.size_bytes
        ):
            return self._evidence(
                context, accepted=False, rejection_reason="malformed_mp4_box"
            )
        return self._evidence(context, accepted=True)


def make_prefix_reader(data: bytes) -> Callable[[int], bytes]:
    """Small helper for tests or offline validators with already bounded data."""
    if not isinstance(data, bytes):
        raise TypeError("data must be bytes")

    def read_prefix(limit: int) -> bytes:
        if not isinstance(limit, int) or limit < 0:
            raise ValueError("limit must be non-negative")
        return data[:min(limit, MAX_HEADER_BYTES)]

    return read_prefix


__all__ = [
    "MAX_HEADER_BYTES",
    "SafeHeaderValidator",
    "TransferValidator",
    "ValidationContext",
    "make_prefix_reader",
]
