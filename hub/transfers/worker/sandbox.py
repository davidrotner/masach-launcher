"""Linux process isolation and bounded execution for the transfer worker.

The hub process only builds a fixed argv list, passes the media object as a
read-only stdin descriptor, and reads bounded worker stdout.  It never runs a
shell and never decodes image bytes itself.  Bubblewrap creates new user, pid,
network, mount, ipc, uts and cgroup namespaces, drops capabilities, maps the
worker to UID/GID 65534, exposes only read-only system binaries/libraries plus
a small tmpfs, and ``prlimit`` applies CPU, address-space, file-descriptor,
file-size and core limits before exec.  Missing prerequisites fail closed.
"""

from __future__ import annotations

import fcntl
import json
import os
import selectors
import shutil
import signal
import stat
import subprocess
import sys
import time
from dataclasses import dataclass
from pathlib import Path

from .limits import WorkerLimits

WORKER_UID = 65534
WORKER_GID = 65534
PROBE_MAX_OUTPUT_BYTES = 4096
_PYTHON_BIN = Path(__file__).with_name("entry.py")
_PROBE_BIN = Path(__file__).with_name("probe.py")


@dataclass(frozen=True)
class SandboxTools:
    bwrap: str | None
    prlimit: str | None
    magick: str | None
    python: str | None


@dataclass(frozen=True)
class ExecutionResult:
    stdout: bytes = b""
    failure_reason: str | None = None
    exit_code: int | None = None


def _bound_tool(name: str) -> str | None:
    found = shutil.which(name)
    if not found:
        return None
    real = os.path.realpath(found)
    if not os.path.isfile(real) or not os.access(real, os.X_OK):
        return None
    if not (real.startswith("/usr/") or real.startswith("/bin/")):
        return None
    return real


def resolve_tools() -> SandboxTools:
    python = _bound_tool("python3")
    if python is None:
        candidate = os.path.realpath(sys.executable)
        if ((candidate.startswith("/usr/") or candidate.startswith("/bin/"))
                and os.path.isfile(candidate) and os.access(candidate, os.X_OK)):
            python = candidate
    bwrap_found = shutil.which("bwrap")
    prlimit_found = shutil.which("prlimit")
    bwrap = os.path.realpath(bwrap_found) if bwrap_found else None
    prlimit = os.path.realpath(prlimit_found) if prlimit_found else None
    if bwrap and not (os.path.isfile(bwrap) and os.access(bwrap, os.X_OK)):
        bwrap = None
    if prlimit and not (os.path.isfile(prlimit) and os.access(prlimit, os.X_OK)):
        prlimit = None
    return SandboxTools(
        bwrap=bwrap,
        prlimit=prlimit,
        magick=_bound_tool("magick"),
        python=python,
    )


def _sandbox_prefix(
    tools: SandboxTools,
    limits: WorkerLimits,
    script_path: Path,
    script_destination: str,
) -> list[str]:
    if not (sys.platform.startswith("linux")
            and tools.bwrap and tools.prlimit and tools.python):
        raise RuntimeError("sandbox_unavailable")
    command = [
        tools.prlimit,
        f"--cpu={limits.cpu_seconds}:{limits.cpu_seconds}",
        f"--as={limits.memory_bytes}:{limits.memory_bytes}",
        f"--nofile={limits.max_fds}:{limits.max_fds}",
        f"--fsize={limits.max_file_write_bytes}:{limits.max_file_write_bytes}",
        "--core=0:0",
        "--",
        tools.bwrap,
        "--unshare-all",
        "--unshare-user",
        "--disable-userns",
        "--die-with-parent",
        "--new-session",
        "--clearenv",
        "--setenv", "LANG", "C",
        "--setenv", "LC_ALL", "C",
        "--setenv", "HOME", "/tmp",
        "--setenv", "TMPDIR", "/tmp",
        "--setenv", "MAGICK_TEMPORARY_PATH", "/tmp",
        "--ro-bind", "/usr", "/usr",
        "--ro-bind-try", "/lib", "/lib",
        "--ro-bind-try", "/lib64", "/lib64",
        "--ro-bind-try", "/bin", "/bin",
        "--dir", "/worker",
        "--ro-bind", str(script_path), script_destination,
        "--proc", "/proc",
        "--dev", "/dev",
        "--size", str(limits.tmpfs_bytes),
        "--tmpfs", "/tmp",
        "--uid", str(WORKER_UID),
        "--gid", str(WORKER_GID),
        "--cap-drop", "ALL",
        "--",
        tools.python,
        "-I",
        "-S",
        "-B",
        script_destination,
    ]
    return command


def build_worker_command(
    tools: SandboxTools,
    limits: WorkerLimits,
    *,
    media_type: str,
    declared_size: int,
) -> list[str]:
    if not tools.magick:
        raise RuntimeError("dependency_missing")
    if not _PYTHON_BIN.is_file():
        raise RuntimeError("sandbox_unavailable")
    command = _sandbox_prefix(
        tools, limits, _PYTHON_BIN, "/worker/entry.py"
    )
    command.extend([
        "--media-type", media_type,
        "--declared-size", str(declared_size),
        "--max-bytes", str(limits.max_bytes),
        "--max-pixels", str(limits.max_pixels),
        "--magick", tools.magick,
        "--cpu-seconds", str(limits.cpu_seconds),
        "--decode-timeout", str(
            min(limits.cpu_seconds, limits.decode_timeout_seconds)
        ),
    ])
    return command


def _kill_process_group(process: subprocess.Popen) -> None:
    try:
        os.killpg(process.pid, signal.SIGKILL)
    except (ProcessLookupError, PermissionError, OSError):
        pass
    try:
        process.wait(timeout=1)
    except subprocess.TimeoutExpired:
        try:
            process.kill()
        except OSError:
            pass
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            pass


def _run_bounded(
    command: list[str],
    *,
    stdin_fd: int,
    limits: WorkerLimits,
    max_output_bytes: int,
) -> ExecutionResult:
    environment = {"PATH": "/usr/bin:/bin", "LANG": "C", "LC_ALL": "C"}
    try:
        process = subprocess.Popen(
            command,
            stdin=stdin_fd,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            close_fds=True,
            start_new_session=True,
            env=environment,
            shell=False,
        )
    except OSError:
        return ExecutionResult(failure_reason="sandbox_failed")
    stdout_fd = process.stdout.fileno() if process.stdout is not None else -1
    selector = None
    failure = None
    chunks: list[bytes] = []
    total = 0
    deadline = time.monotonic() + float(limits.wall_timeout_seconds)
    try:
        if stdout_fd < 0:
            failure = "worker_output_invalid"
        else:
            os.set_blocking(stdout_fd, False)
            selector = selectors.DefaultSelector()
            selector.register(stdout_fd, selectors.EVENT_READ)
            eof = False
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    failure = "worker_timeout"
                    break
                events = selector.select(timeout=min(0.05, remaining))
                if events:
                    try:
                        chunk = os.read(stdout_fd, max_output_bytes + 1 - total)
                    except BlockingIOError:
                        chunk = b""
                    except OSError:
                        chunk = b""
                    if chunk:
                        chunks.append(chunk)
                        total += len(chunk)
                        if total > max_output_bytes:
                            failure = "worker_output_too_large"
                            break
                    else:
                        eof = True
                if eof:
                    remaining = max(0.0, deadline - time.monotonic())
                    try:
                        process.wait(timeout=remaining if remaining > 0 else 0.001)
                    except subprocess.TimeoutExpired:
                        failure = "worker_timeout"
                    break
                if process.poll() is not None and not events:
                    # The process may have exited while the pipe still has
                    # buffered output; select() wakes on EOF shortly.  This
                    # branch only prevents a busy spin on a closed pipe.
                    time.sleep(0.005)
    finally:
        if selector is not None:
            try:
                selector.close()
            except Exception:
                pass
        if process.stdout is not None:
            try:
                process.stdout.close()
            except OSError:
                pass
    if failure is not None:
        _kill_process_group(process)
        return ExecutionResult(failure_reason=failure)
    try:
        exit_code = process.wait(timeout=0.2)
    except subprocess.TimeoutExpired:
        _kill_process_group(process)
        return ExecutionResult(failure_reason="worker_timeout")
    if exit_code != 0:
        return ExecutionResult(
            failure_reason="worker_nonzero_exit",
            exit_code=exit_code,
        )
    return ExecutionResult(stdout=b"".join(chunks), exit_code=0)


def run_worker(
    *,
    readonly_fd: int,
    media_type: str,
    declared_size: int,
    limits: WorkerLimits | None = None,
    tools: SandboxTools | None = None,
) -> ExecutionResult:
    """Run one bounded verification subprocess over a read-only source FD."""

    active_limits = limits or WorkerLimits()
    try:
        source_stat = os.fstat(readonly_fd)
    except OSError:
        return ExecutionResult(failure_reason="source_unreadable")
    if not stat.S_ISREG(source_stat.st_mode):
        return ExecutionResult(failure_reason="source_not_regular")
    try:
        access_mode = fcntl.fcntl(readonly_fd, fcntl.F_GETFL) & os.O_ACCMODE
    except OSError:
        return ExecutionResult(failure_reason="source_unreadable")
    if access_mode != os.O_RDONLY:
        return ExecutionResult(failure_reason="source_read_only_required")
    if not sys.platform.startswith("linux"):
        return ExecutionResult(failure_reason="sandbox_unavailable")
    active_tools = tools or resolve_tools()
    if not (active_tools.bwrap and active_tools.prlimit and active_tools.python
            and _PYTHON_BIN.is_file()):
        return ExecutionResult(failure_reason="sandbox_unavailable")
    if not active_tools.magick:
        return ExecutionResult(failure_reason="dependency_missing")
    try:
        command = build_worker_command(
            active_tools,
            active_limits,
            media_type=media_type,
            declared_size=declared_size,
        )
    except RuntimeError as error:
        reason = str(error)
        return ExecutionResult(
            failure_reason=reason if reason in (
                "sandbox_unavailable", "dependency_missing"
            ) else "sandbox_unavailable"
        )
    return _run_bounded(
        command,
        stdin_fd=readonly_fd,
        limits=active_limits,
        max_output_bytes=active_limits.max_output_bytes,
    )


def _parse_probe_output(raw: bytes) -> dict:
    if len(raw) > PROBE_MAX_OUTPUT_BYTES or not raw:
        raise RuntimeError("probe_output_invalid")
    try:
        parsed = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        raise RuntimeError("probe_output_invalid")
    required = {
        "version", "uid", "gid", "pid", "capEff", "noNewPrivs",
        "namespaces", "rootEntries", "homeVisible", "etcVisible",
        "rootWriteBlocked", "tmpWritable", "networkBlocked", "networkErrno",
        "rlimits",
    }
    if not isinstance(parsed, dict) or set(parsed.keys()) != required:
        raise RuntimeError("probe_output_invalid")
    if parsed.get("version") != 1 or parsed.get("uid") != WORKER_UID:
        raise RuntimeError("probe_output_invalid")
    return parsed


def run_probe(
    *,
    limits: WorkerLimits | None = None,
    tools: SandboxTools | None = None,
) -> dict:
    """Execute the isolation probe inside the same sandbox and return it."""

    active_limits = limits or WorkerLimits()
    active_tools = tools or resolve_tools()
    if not (active_tools.bwrap and active_tools.prlimit and active_tools.python
            and _PROBE_BIN.is_file()):
        raise RuntimeError("sandbox_unavailable")
    try:
        command = _sandbox_prefix(
            active_tools, active_limits, _PROBE_BIN, "/worker/probe.py"
        )
    except RuntimeError:
        raise RuntimeError("sandbox_unavailable")
    result = _run_bounded(
        command,
        stdin_fd=subprocess.DEVNULL,
        limits=active_limits,
        max_output_bytes=PROBE_MAX_OUTPUT_BYTES,
    )
    if result.failure_reason is not None:
        raise RuntimeError(result.failure_reason)
    return _parse_probe_output(result.stdout)


__all__ = [
    "ExecutionResult",
    "SandboxTools",
    "WORKER_GID",
    "WORKER_UID",
    "build_worker_command",
    "resolve_tools",
    "run_probe",
    "run_worker",
]
