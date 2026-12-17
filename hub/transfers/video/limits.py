"""Bounded limits for the offline MP4/H.264/AAC verification worker.

Defaults match the frozen Masach 2.2 / SPEC M2-M3 video contract: at most
500 MiB, one H.264 video stream up to 1080p at 30 fps, SDR only, with optional
AAC audio.  These limits bound both the hub-side launcher and the sandboxed
worker; the hub process never decodes media itself.
"""

from __future__ import annotations

from dataclasses import dataclass

from ..models import VIDEO_MAX_BYTES

DEFAULT_CPU_SECONDS = 30
DEFAULT_WALL_TIMEOUT_SECONDS = 45
DEFAULT_MEMORY_BYTES = 1_073_741_824  # 1 GiB address-space cap per process
DEFAULT_MAX_FDS = 64
DEFAULT_MAX_OUTPUT_BYTES = 1024
DEFAULT_TMPFS_BYTES = 67_108_864  # 64 MiB sandbox /tmp
DEFAULT_DECODE_TIMEOUT_SECONDS = 30
DEFAULT_MAX_MOOV_BYTES = 16_777_216  # 16 MiB metadata atom cap
DEFAULT_MAX_LONG_SIDE = 1920
DEFAULT_MAX_SHORT_SIDE = 1080
DEFAULT_MAX_FPS = 30


@dataclass(frozen=True)
class VideoLimits:
    max_bytes: int = VIDEO_MAX_BYTES
    max_long_side: int = DEFAULT_MAX_LONG_SIDE
    max_short_side: int = DEFAULT_MAX_SHORT_SIDE
    max_fps: int = DEFAULT_MAX_FPS
    max_moov_bytes: int = DEFAULT_MAX_MOOV_BYTES
    cpu_seconds: int = DEFAULT_CPU_SECONDS
    wall_timeout_seconds: int = DEFAULT_WALL_TIMEOUT_SECONDS
    memory_bytes: int = DEFAULT_MEMORY_BYTES
    max_fds: int = DEFAULT_MAX_FDS
    max_output_bytes: int = DEFAULT_MAX_OUTPUT_BYTES
    tmpfs_bytes: int = DEFAULT_TMPFS_BYTES
    decode_timeout_seconds: int = DEFAULT_DECODE_TIMEOUT_SECONDS

    def __post_init__(self) -> None:
        bounded_ints = (
            ("max_bytes", 1, VIDEO_MAX_BYTES),
            ("max_long_side", 16, 7680),
            ("max_short_side", 16, 4320),
            ("max_fps", 1, 120),
            ("max_moov_bytes", 1024, 64 * 1024 * 1024),
            ("cpu_seconds", 1, 120),
            ("wall_timeout_seconds", 1, 180),
            ("memory_bytes", 64 * 1024 * 1024, 4 * 1024 * 1024 * 1024),
            ("max_fds", 8, 256),
            ("max_output_bytes", 256, 8192),
            ("tmpfs_bytes", 16 * 1024 * 1024, 512 * 1024 * 1024),
            ("decode_timeout_seconds", 1, 180),
        )
        for name, low, high in bounded_ints:
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, int):
                raise ValueError(f"{name} must be an integer")
            if value < low or value > high:
                raise ValueError(f"{name} must be between {low} and {high}")

    @property
    def max_file_write_bytes(self) -> int:
        # Decoder/muxer temp files remain bounded; the source is read-only.
        return 16 * 1024 * 1024


__all__ = [
    "DEFAULT_CPU_SECONDS",
    "DEFAULT_DECODE_TIMEOUT_SECONDS",
    "DEFAULT_MAX_FDS",
    "DEFAULT_MAX_FPS",
    "DEFAULT_MAX_LONG_SIDE",
    "DEFAULT_MAX_MOOV_BYTES",
    "DEFAULT_MAX_OUTPUT_BYTES",
    "DEFAULT_MAX_SHORT_SIDE",
    "DEFAULT_MEMORY_BYTES",
    "DEFAULT_TMPFS_BYTES",
    "DEFAULT_WALL_TIMEOUT_SECONDS",
    "VideoLimits",
]
