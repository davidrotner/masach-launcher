"""Bounded offline image verification worker for Masach 2.2 transfers.

Only JPEG and PNG are implemented.  The hub process launches a dedicated
unprivileged, no-network Linux subprocess; no media decoder is imported in the
hub process.  HEIC, animated formats, HTML/APK/archives/general documents, and
video codec validation are intentionally unsupported and fail closed.
"""

from .limits import WorkerLimits
from .protocol import (
    REJECTION_REASONS,
    WORKER_PROTOCOL_VERSION,
    WorkerProtocolError,
    WorkerResult,
    decode_worker_output,
)
from .sandbox import (
    ExecutionResult,
    SandboxTools,
    build_worker_command,
    resolve_tools,
    run_probe,
    run_worker,
)
from .validator import (
    OfflineImageValidator,
    VALIDATOR_NAME,
    make_validation_evidence,
    validate_context,
    verify_bytes,
    verify_fd,
)

__all__ = [
    "ExecutionResult",
    "OfflineImageValidator",
    "REJECTION_REASONS",
    "SandboxTools",
    "VALIDATOR_NAME",
    "WORKER_PROTOCOL_VERSION",
    "WorkerLimits",
    "WorkerProtocolError",
    "WorkerResult",
    "build_worker_command",
    "decode_worker_output",
    "make_validation_evidence",
    "resolve_tools",
    "run_probe",
    "run_worker",
    "validate_context",
    "verify_bytes",
    "verify_fd",
]
