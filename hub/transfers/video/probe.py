"""Actual isolation probe run inside the video worker sandbox.

Diagnostic used by tests and recorded proof.  It uses only fixed paths and no
external I/O; the network check targets TEST-NET-1 inside an isolated network
namespace, where a correct sandbox reports ENETUNREACH without sending a packet.
"""

import errno
import json
import os
import resource
import socket
import sys

MAX_OUTPUT_BYTES = 4096


def _rlimit(name):
    value = resource.getrlimit(name)
    return [None if item == resource.RLIM_INFINITY else int(item) for item in value]


def _namespace_inode(name):
    try:
        target = os.readlink("/proc/self/ns/" + name)
        return target.rsplit("[", 1)[-1].rstrip("]")
    except OSError:
        return None


def _status_value(key):
    try:
        with open("/proc/self/status", "r", encoding="ascii") as handle:
            for line in handle:
                if line.startswith(key + ":"):
                    return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return None


def _root_write_blocked():
    try:
        fd = os.open(
            "/usr/.masach-video-worker-write-probe",
            os.O_WRONLY | os.O_CREAT | os.O_EXCL,
            0o600,
        )
    except OSError:
        return True
    try:
        os.close(fd)
    finally:
        try:
            os.unlink("/usr/.masach-video-worker-write-probe")
        except OSError:
            pass
    return False


def _tmp_writable():
    try:
        fd = os.open(
            "/tmp/.masach-video-worker-tmp-probe",
            os.O_WRONLY | os.O_CREAT | os.O_EXCL,
            0o600,
        )
        try:
            os.write(fd, b"x")
        finally:
            os.close(fd)
        os.unlink("/tmp/.masach-video-worker-tmp-probe")
        return True
    except OSError:
        return False


def _network_blocked():
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            sock.settimeout(0.2)
            sock.connect(("192.0.2.1", 9))
            return False, None
        finally:
            sock.close()
    except OSError as error:
        blocked = error.errno in (
            errno.ENETUNREACH,
            errno.EHOSTUNREACH,
            errno.EACCES,
            errno.EPERM,
            errno.ETIMEDOUT,
        )
        return blocked, error.errno
    except Exception:
        return True, None


def _etc_entries():
    try:
        return sorted(os.listdir("/etc"))
    except OSError:
        return []


def main():
    net_blocked, net_errno = _network_blocked()
    names = ("net", "user", "pid", "ipc", "uts", "cgroup")
    payload = {
        "version": 1,
        "uid": os.getuid(),
        "gid": os.getgid(),
        "pid": os.getpid(),
        "capEff": _status_value("CapEff"),
        "noNewPrivs": _status_value("NoNewPrivs"),
        "namespaces": {name: _namespace_inode(name) for name in names},
        "rootEntries": sorted(os.listdir("/")),
        "homeVisible": os.path.exists("/home"),
        "etcEntries": _etc_entries(),
        "rootWriteBlocked": _root_write_blocked(),
        "tmpWritable": _tmp_writable(),
        "networkBlocked": bool(net_blocked),
        "networkErrno": net_errno,
        "rlimits": {
            "cpu": _rlimit(resource.RLIMIT_CPU),
            "as": _rlimit(resource.RLIMIT_AS),
            "nofile": _rlimit(resource.RLIMIT_NOFILE),
            "fsize": _rlimit(resource.RLIMIT_FSIZE),
            "core": _rlimit(resource.RLIMIT_CORE),
        },
    }
    encoded = json.dumps(payload, separators=(",", ":"), ensure_ascii=True).encode("ascii")
    if len(encoded) > MAX_OUTPUT_BYTES:
        encoded = b'{"version":1,"error":"probe_output_too_large"}'
    os.write(1, encoded)
    return 0


if __name__ == "__main__":
    try:
        code = main()
    except BaseException:
        try:
            os.write(1, b'{"version":1,"error":"probe_failed"}')
        except Exception:
            pass
        code = 1
    sys.exit(code)
