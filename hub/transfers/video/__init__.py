"""Bounded offline MP4/H.264/AAC validation for Masach 2.2 transfers.

Only the video branch of the reserved 2.2 validation gate lives here.  The hub
process never decodes media: it launches a fixed, no-network Linux sandbox
carrying the local vetted ffprobe/ffmpeg tools over a read-only source FD and
strictly decodes bounded typed output.  JPEG/PNG are owned by the existing
``hub.transfers.worker`` package; HEIC, MOV/HEVC/HDR, DRM, external-reference
and playlist inputs remain unsupported and fail closed.  No HTTP/WSS transfer
routes are registered by this package.
"""

from .limits import VideoLimits
from .protocol import (
    REJECTION_REASONS,
    VIDEO_REJECTION_REASONS,
    VIDEO_VALIDATOR_NAME,
    VIDEO_WORKER_PROTOCOL_VERSION,
    WORKER_PROTOCOL_VERSION,
    VideoProtocolError,
    VideoWorkerResult,
    WorkerProtocolError,
    WorkerResult,
    decode_video_output,
    decode_worker_output,
)
from .sandbox import (
    ExecutionResult,
    PROBE_MAX_OUTPUT_BYTES,
    SandboxTools,
    VideoSandboxTools,
    WORKER_GID,
    WORKER_UID,
    build_video_worker_command,
    build_worker_command,
    resolve_tools,
    resolve_video_tools,
    run_probe,
    run_video_probe,
    run_video_worker,
    run_worker,
)
from .validator import (
    OfflineVideoValidator,
    VALIDATOR_NAME,
    make_validation_evidence,
    make_video_validation_evidence,
    validate_context,
    verify_bytes,
    verify_fd,
    verify_source,
    verify_video_bytes,
    verify_video_fd,
)

__all__ = [
    "ExecutionResult",
    "OfflineVideoValidator",
    "PROBE_MAX_OUTPUT_BYTES",
    "REJECTION_REASONS",
    "SandboxTools",
    "VALIDATOR_NAME",
    "VIDEO_REJECTION_REASONS",
    "VIDEO_VALIDATOR_NAME",
    "VIDEO_WORKER_PROTOCOL_VERSION",
    "VideoLimits",
    "VideoProtocolError",
    "VideoSandboxTools",
    "VideoWorkerResult",
    "WORKER_GID",
    "WORKER_PROTOCOL_VERSION",
    "WORKER_UID",
    "WorkerProtocolError",
    "WorkerResult",
    "build_video_worker_command",
    "build_worker_command",
    "decode_video_output",
    "decode_worker_output",
    "make_validation_evidence",
    "make_video_validation_evidence",
    "resolve_tools",
    "resolve_video_tools",
    "run_probe",
    "run_video_probe",
    "run_video_worker",
    "run_worker",
    "validate_context",
    "verify_bytes",
    "verify_fd",
    "verify_source",
    "verify_video_bytes",
    "verify_video_fd",
]
