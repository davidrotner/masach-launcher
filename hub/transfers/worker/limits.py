"""Bounded resource limits for the offline transfer verification worker.

The defaults fit the frozen 2.2 image contract (25 MiB / 50 MP) without
allowing an uploaded file to consume unbounded CPU, address space, file
descriptors, temporary space, or wall-clock time.  Nothing here decodes media
in the hub process.
"""

from __future__ import annotations

from dataclasses import dataclass

from ..models import IMAGE_MAX_BYTES, IMAGE_MAX_PIXELS

DEFAULT_CPU_SECONDS = 10
DEFAULT_WALL_TIMEOUT_SECONDS = 15
DEFAULT_MEMORY_BYTES = 1_073_741_824  # 1 GiB address-space cap
DEFAULT_MAX_FDS = 32
DEFAULT_MAX_OUTPUT_BYTES = 1024
DEFAULT_TMPFS_BYTES = 134_217_728  # 128 MiB sandbox /tmp
DEFAULT_DECODE_TIMEOUT_SECONDS = 10


@dataclass(frozen=True)
class WorkerLimits:
    max_bytes: int = IMAGE_MAX_BYTES
    max_pixels: int = IMAGE_MAX_PIXELS
    cpu_seconds: int = DEFAULT_CPU_SECONDS
    wall_timeout_seconds: int = DEFAULT_WALL_TIMEOUT_SECONDS
    memory_bytes: int = DEFAULT_MEMORY_BYTES
    max_fds: int = DEFAULT_MAX_FDS
    max_output_bytes: int = DEFAULT_MAX_OUTPUT_BYTES
    tmpfs_bytes: int = DEFAULT_TMPFS_BYTES
    decode_timeout_seconds: int = DEFAULT_DECODE_TIMEOUT_SECONDS

    def __post_init__(self) -> None:
        bounded_ints = (
            ("max_bytes", 1, IMAGE_MAX_BYTES),
            ("max_pixels", 1, IMAGE_MAX_PIXELS),
            ("cpu_seconds", 1, 60),
            ("wall_timeout_seconds", 1, 120),
            ("memory_bytes", 64 * 1024 * 1024, 4 * 1024 * 1024 * 1024),
            ("max_fds", 8, 256),
            ("max_output_bytes", 256, 8192),
            ("tmpfs_bytes", 16 * 1024 * 1024, 512 * 1024 * 1024),
            ("decode_timeout_seconds", 1, 120),
        )
        for name, low, high in bounded_ints:
            value = getattr(self, name)
            if isinstance(value, bool) or not isinstance(value, int):
                raise ValueError(f"{name} must be an integer")
            if value < low or value > high:
                raise ValueError(f"{name} must be between {low} and {high}")

    @property
    def max_file_write_bytes(self) -> int:
        # Bounded headroom for ImageMagick's internal temp stream copy while
        # keeping the sandbox filesystem write ceiling tied to the input cap.
        return self.max_bytes + 4 * 1024 * 1024


__all__ = ["WorkerLimits"]
