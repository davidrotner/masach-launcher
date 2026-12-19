#!/usr/bin/env python3
"""Permanent private Masach home hub on NUC-1 (remote control + mirroring).

This is the long-lived counterpart of the bounded tailnet trial helper.  It
keeps one private state directory (0700) with:

  * a persistent client CA used for TV mTLS certificates,
  * the persistent hub SQLite database (rooms, devices, sessions, grants),
  * the public Tailscale certificate for the exact hub hostname,
  * a generated hub_config.json for the existing local hub.

The HTTPS listener binds only the configured tailnet IPv4 and LAN IPv4 on
port 8454 and accepts requests only from the explicit peer allowlist
(one tailnet iPhone + the two LAN TVs).  The local console stays on a Unix
socket with a 0600 token file.

No secrets are logged.  No wildcard bind addresses are allowed.
"""

from __future__ import annotations

import argparse
import asyncio
import contextlib
import hashlib
import ipaddress
import json
import os
import re
import secrets
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from functools import partial
from pathlib import Path
from typing import Any, Callable

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))
TAILNET_HELPERS_DIR = REPO_ROOT / "scripts" / "mirroring-trial" / "tailnet"
if str(TAILNET_HELPERS_DIR) not in sys.path:
    sys.path.insert(0, str(TAILNET_HELPERS_DIR))

SCHEMA = "masach-private-hub/v1"
APPROVED_PORT = 8454
DEFAULT_STATE_DIR = Path.home() / ".local" / "share" / "masach" / "private-hub"
MAX_CONFIG_BYTES = 64 * 1024
MAX_PEERS = 16
RENEW_BEFORE = timedelta(days=14)
TLS_CLIENT_CERT_VALIDITY_SECONDS = 365 * 24 * 60 * 60

HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
LABEL_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

TAILNET_V4 = ipaddress.ip_network("100.64.0.0/10")
RFC1918_NETWORKS = (
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
)

REQUIRED_CONFIG_KEYS = frozenset({
    "schema",
    "explicit_opt_in",
    "nuc_host",
    "bind_port",
    "tailnet_ip",
    "lan_ip",
    "approved_peers",
})
REQUIRED_PEER_KEYS = frozenset({"label", "address", "network"})


class PrivateHubError(ValueError):
    """Fail-closed validation/runtime error with a non-secret message."""


@dataclass(frozen=True)
class Peer:
    label: str
    address: str
    network: str


@dataclass(frozen=True)
class PrivateConfig:
    nuc_host: str
    bind_port: int
    tailnet_ip: str
    lan_ip: str
    approved_peers: tuple[Peer, ...]
    owner_session_days: int = 0


# ---------------------------------------------------------------------------
# Strict JSON and config validation
# ---------------------------------------------------------------------------

def _reject_constant(value: str) -> None:
    raise PrivateHubError("invalid_json_constant")


def _no_duplicate_pairs(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for key, value in pairs:
        if key in out:
            raise PrivateHubError("duplicate_json_key")
        out[key] = value
    return out


def _read_regular_file(path: Path, max_bytes: int, name: str) -> bytes:
    try:
        st = os.lstat(path)
    except OSError as exc:
        raise PrivateHubError(f"{name}_unreadable") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise PrivateHubError(f"{name}_not_regular")
    if st.st_size > max_bytes:
        raise PrivateHubError(f"{name}_too_large")
    try:
        with open(path, "rb") as handle:
            data = handle.read(max_bytes + 1)
    except OSError as exc:
        raise PrivateHubError(f"{name}_unreadable") from exc
    if len(data) > max_bytes:
        raise PrivateHubError(f"{name}_too_large")
    return data


def _load_strict_json(path: Path, max_bytes: int, name: str) -> Any:
    raw = _read_regular_file(path, max_bytes, name)
    try:
        text = raw.decode("utf-8")
        return json.loads(
            text,
            object_pairs_hook=_no_duplicate_pairs,
            parse_constant=_reject_constant,
        )
    except PrivateHubError:
        raise
    except Exception as exc:
        raise PrivateHubError(f"invalid_json:{name}") from exc


def _require_exact_keys(obj: Any, required: frozenset[str], name: str) -> None:
    if not isinstance(obj, dict):
        raise PrivateHubError(f"{name}_must_be_object")
    keys = set(obj)
    if keys != set(required):
        missing = sorted(set(required) - keys)
        extra = sorted(keys - set(required))
        if missing:
            raise PrivateHubError(f"{name}_missing_keys:{','.join(missing)}")
        raise PrivateHubError(f"{name}_unexpected_keys:{','.join(extra)}")


def _validate_host(value: Any) -> str:
    if not isinstance(value, str) or not value or value != value.strip():
        raise PrivateHubError("nuc_host_invalid")
    if len(value) > 253 or value.endswith(".") or any(c.isupper() for c in value):
        raise PrivateHubError("nuc_host_invalid")
    if "://" in value or "/" in value or ":" in value or "*" in value:
        raise PrivateHubError("nuc_host_invalid")
    labels = value.split(".")
    if len(labels) < 2 or labels[-1] in ("localhost", "local"):
        raise PrivateHubError("nuc_host_invalid")
    if any(not HOST_LABEL_RE.fullmatch(label) for label in labels):
        raise PrivateHubError("nuc_host_invalid")
    try:
        ipaddress.ip_address(value)
    except ValueError:
        return value
    raise PrivateHubError("nuc_host_invalid")


def _parse_ipv4(value: Any, name: str) -> ipaddress.IPv4Address:
    if not isinstance(value, str) or not value or value != value.strip():
        raise PrivateHubError(f"{name}_invalid")
    try:
        ip = ipaddress.ip_address(value)
    except ValueError as exc:
        raise PrivateHubError(f"{name}_invalid") from exc
    if not isinstance(ip, ipaddress.IPv4Address) or str(ip) != value:
        raise PrivateHubError(f"{name}_invalid")
    return ip


def _is_tailnet_v4(ip: ipaddress.IPv4Address) -> bool:
    return ip in TAILNET_V4


def _is_lan_v4(ip: ipaddress.IPv4Address) -> bool:
    return any(ip in net for net in RFC1918_NETWORKS)


def _validate_tailnet_ip(value: Any, name: str = "tailnet_ip") -> str:
    ip = _parse_ipv4(value, name)
    if not _is_tailnet_v4(ip):
        raise PrivateHubError(f"{name}_not_tailnet")
    return str(ip)


def _validate_lan_ip(value: Any, name: str = "lan_ip") -> str:
    ip = _parse_ipv4(value, name)
    if not _is_lan_v4(ip):
        raise PrivateHubError(f"{name}_not_rfc1918")
    return str(ip)


def validate_config_dict(raw: Any) -> PrivateConfig:
    keys = REQUIRED_CONFIG_KEYS
    if isinstance(raw, dict) and "owner_session_days" in raw:
        keys = keys | {"owner_session_days"}
    _require_exact_keys(raw, keys, "config")
    days = raw.get("owner_session_days", 0)
    if type(days) is not int or days not in (-1, 0, 1, 7):
        raise PrivateHubError("invalid_owner_session_days")
    if raw["schema"] != SCHEMA:
        raise PrivateHubError("config_schema_mismatch")
    if raw["explicit_opt_in"] is not True:
        raise PrivateHubError("explicit_opt_in_true_required")
    nuc_host = _validate_host(raw["nuc_host"])
    if type(raw["bind_port"]) is not int or raw["bind_port"] != APPROVED_PORT:
        raise PrivateHubError("bind_port_must_be_8454")
    tailnet_ip = _validate_tailnet_ip(raw["tailnet_ip"])
    lan_ip = _validate_lan_ip(raw["lan_ip"])
    peers_raw = raw["approved_peers"]
    if not isinstance(peers_raw, list) or not (1 <= len(peers_raw) <= MAX_PEERS):
        raise PrivateHubError("approved_peers_must_be_bounded_nonempty_list")
    peers: list[Peer] = []
    labels: set[str] = set()
    addresses: set[str] = set()
    for index, item in enumerate(peers_raw):
        name = f"approved_peers[{index}]"
        _require_exact_keys(item, REQUIRED_PEER_KEYS, name)
        label = item["label"]
        if not isinstance(label, str) or not LABEL_RE.fullmatch(label):
            raise PrivateHubError(f"{name}.label_invalid")
        if label.lower() in labels:
            raise PrivateHubError(f"{name}.label_duplicate")
        labels.add(label.lower())
        ip = _parse_ipv4(item["address"], f"{name}.address")
        if ip.is_loopback or ip.is_link_local or ip.is_multicast or ip.is_unspecified:
            raise PrivateHubError(f"{name}.address_forbidden_class")
        network = item["network"]
        if network == "tailnet":
            if not _is_tailnet_v4(ip):
                raise PrivateHubError(f"{name}.address_not_tailnet")
        elif network == "lan":
            if not _is_lan_v4(ip):
                raise PrivateHubError(f"{name}.address_not_rfc1918")
        else:
            raise PrivateHubError(f"{name}.network_invalid")
        address = str(ip)
        if address in (tailnet_ip, lan_ip):
            raise PrivateHubError(f"{name}.address_matches_nuc")
        if address in addresses:
            raise PrivateHubError(f"{name}.address_duplicate")
        addresses.add(address)
        peers.append(Peer(label=label, address=address, network=network))
    if tailnet_ip == lan_ip:
        raise PrivateHubError("nuc_addresses_must_differ")
    return PrivateConfig(
        nuc_host=nuc_host,
        bind_port=APPROVED_PORT,
        tailnet_ip=tailnet_ip,
        lan_ip=lan_ip,
        approved_peers=tuple(peers),
        owner_session_days=days,
    )


def load_config(path: Path) -> PrivateConfig:
    raw = _load_strict_json(path, MAX_CONFIG_BYTES, "config")
    return validate_config_dict(raw)


def write_initial_config(path: Path, config: dict[str, Any]) -> None:
    if path.exists() or path.is_symlink():
        raise PrivateHubError("config_refuses_overwrite")
    validate_config_dict(config)
    data = (json.dumps(config, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")
    atomic_write(path, data, 0o600)


# ---------------------------------------------------------------------------
# Private filesystem helpers
# ---------------------------------------------------------------------------

def state_paths(state_dir: Path) -> dict[str, Path]:
    root = Path(state_dir)
    if not root.is_absolute():
        raise PrivateHubError("state_dir_must_be_absolute")
    if root == Path("/"):
        raise PrivateHubError("state_dir_refuses_filesystem_root")
    pki = root / "pki"
    data = root / "data"
    return {
        "root": root,
        "config": root / "config.json",
        "hub_config": root / "hub_config.json",
        "pki": pki,
        "data": data,
        "server_cert": pki / "server_cert.pem",
        "server_key": pki / "server_key.pem",
        "client_ca_cert": pki / "client_ca_cert.pem",
        "client_ca_key": pki / "client_ca_key.pem",
        "console_socket": root / "console.sock",
        "console_token": root / "console.token",
        "renew_lock": root / "renew.lock",
    }


def _ensure_private_dir(path: Path, name: str) -> Path:
    try:
        st = os.lstat(path)
    except FileNotFoundError:
        path.mkdir(parents=True, mode=0o700)
        st = os.lstat(path)
    except OSError as exc:
        raise PrivateHubError(f"{name}_unreadable") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise PrivateHubError(f"{name}_must_be_real_directory")
    if st.st_uid != os.getuid():
        raise PrivateHubError(f"{name}_owner_mismatch")
    if st.st_mode & 0o077:
        os.chmod(path, 0o700)
    return path


def ensure_state_dirs(paths: dict[str, Path]) -> None:
    _ensure_private_dir(paths["root"], "state_dir")
    _ensure_private_dir(paths["pki"], "pki_dir")
    _ensure_private_dir(paths["data"], "data_dir")


def atomic_write(path: Path, data: bytes, mode: int) -> None:
    parent = path.parent
    fd, tmp_name = tempfile.mkstemp(prefix=f".{path.name}.", suffix=".tmp", dir=parent)
    tmp = Path(tmp_name)
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(tmp, mode)
        os.replace(tmp, path)
    except Exception:
        with contextlib.suppress(OSError):
            tmp.unlink()
        raise


@contextlib.contextmanager
def renew_lock(path: Path):
    import fcntl

    fd = os.open(path, os.O_CREAT | os.O_RDWR, 0o600)
    try:
        fcntl.flock(fd, fcntl.LOCK_EX)
        yield
    finally:
        with contextlib.suppress(OSError):
            fcntl.flock(fd, fcntl.LOCK_UN)
        os.close(fd)


# ---------------------------------------------------------------------------
# Certificate / CA / console token handling
# ---------------------------------------------------------------------------

def _now() -> datetime:
    return datetime.now(timezone.utc)


def _parse_public_cert(path: Path):
    from cryptography import x509

    raw = _read_regular_file(path, 1024 * 1024, path.name)
    try:
        return x509.load_pem_x509_certificate(raw)
    except Exception as exc:
        raise PrivateHubError(f"{path.name}_invalid_pem") from exc


def server_cert_status(
    cert_path: Path,
    key_path: Path,
    host: str,
    *,
    now: datetime | None = None,
) -> dict[str, Any]:
    current = now or _now()
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization

    try:
        cert = _parse_public_cert(cert_path)
        key_raw = _read_regular_file(key_path, 1024 * 1024, key_path.name)
        key = serialization.load_pem_private_key(key_raw, password=None)
    except PrivateHubError as exc:
        return {"ok": False, "reason": str(exc)}
    except Exception:
        return {"ok": False, "reason": "server_key_invalid"}
    try:
        st = os.lstat(key_path)
    except OSError:
        return {"ok": False, "reason": "server_key_unreadable"}
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        return {"ok": False, "reason": "server_key_not_regular"}
    if st.st_mode & 0o077:
        try:
            os.chmod(key_path, 0o600)
        except OSError:
            return {"ok": False, "reason": "server_key_permissions"}
    if cert.not_valid_before_utc > current + timedelta(minutes=5):
        return {"ok": False, "reason": "server_cert_not_yet_valid"}
    try:
        san = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        dns_names = san.get_values_for_type(x509.DNSName)
    except x509.ExtensionNotFound:
        dns_names = []
    if host not in dns_names:
        return {"ok": False, "reason": "server_cert_host_mismatch"}
    if any("*" in name for name in dns_names):
        return {"ok": False, "reason": "server_cert_wildcard_forbidden"}
    if cert.public_key().public_numbers() != key.public_key().public_numbers():
        return {"ok": False, "reason": "server_cert_key_mismatch"}
    remaining = cert.not_valid_after_utc - current
    if remaining <= timedelta(0):
        return {"ok": False, "reason": "server_cert_expired"}
    return {
        "ok": True,
        "reason": None,
        "not_before": cert.not_valid_before_utc.isoformat(),
        "not_after": cert.not_valid_after_utc.isoformat(),
        "days_left": round(remaining.total_seconds() / 86400.0, 2),
    }


def validate_client_ca(cert_path: Path, key_path: Path, *, now: datetime | None = None) -> None:
    current = now or _now()
    from cryptography import x509
    from cryptography.hazmat.primitives import serialization

    cert = _parse_public_cert(cert_path)
    key_raw = _read_regular_file(key_path, 1024 * 1024, key_path.name)
    try:
        key = serialization.load_pem_private_key(key_raw, password=None)
    except Exception as exc:
        raise PrivateHubError("client_ca_key_invalid") from exc
    try:
        st = os.lstat(key_path)
    except OSError as exc:
        raise PrivateHubError("client_ca_key_unreadable") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise PrivateHubError("client_ca_key_not_regular")
    if st.st_mode & 0o077:
        os.chmod(key_path, 0o600)
    if cert.public_key().public_numbers() != key.public_key().public_numbers():
        raise PrivateHubError("client_ca_cert_key_mismatch")
    try:
        ca_ext = cert.extensions.get_extension_for_class(x509.BasicConstraints).value
    except x509.ExtensionNotFound as exc:
        raise PrivateHubError("client_ca_missing_basic_constraints") from exc
    if not ca_ext.ca:
        raise PrivateHubError("client_ca_not_ca")
    if cert.not_valid_after_utc <= current + timedelta(days=1):
        raise PrivateHubError("client_ca_expiring")
    if cert.not_valid_before_utc > current + timedelta(minutes=5):
        raise PrivateHubError("client_ca_not_yet_valid")


def ensure_client_ca(paths: dict[str, Path]) -> dict[str, Any]:
    from cryptography.hazmat.primitives import serialization
    from hub.crypto import load_or_create_client_ca

    cert_path = paths["client_ca_cert"]
    key_path = paths["client_ca_key"]
    try:
        load_or_create_client_ca(paths["data"], cert_path, key_path)
    except Exception as exc:
        raise PrivateHubError("client_ca_load_failed") from exc
    validate_client_ca(cert_path, key_path)
    with contextlib.suppress(OSError):
        os.chmod(cert_path, 0o644)
    with contextlib.suppress(OSError):
        os.chmod(key_path, 0o600)
    cert = _parse_public_cert(cert_path)
    return {
        "created_or_present": True,
        "not_after": cert.not_valid_after_utc.isoformat(),
        "fingerprint_sha256": hashlib.sha256(
            cert.public_bytes(serialization.Encoding.DER)
        ).hexdigest(),
    }


def ensure_console_token(paths: dict[str, Path]) -> None:
    path = paths["console_token"]
    if path.exists() or path.is_symlink():
        raw = _read_regular_file(path, 4096, "console_token")
        try:
            token = raw.decode("utf-8").strip()
        except Exception as exc:
            raise PrivateHubError("console_token_invalid") from exc
        if len(token) < 32:
            raise PrivateHubError("console_token_too_short")
        with contextlib.suppress(OSError):
            os.chmod(path, 0o600)
        return
    token = secrets.token_urlsafe(32)
    atomic_write(path, (token + "\n").encode("utf-8"), 0o600)


def _run_capture(argv: list[str], timeout: float) -> subprocess.CompletedProcess[bytes]:
    try:
        return subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            check=False,
        )
    except Exception as exc:
        raise PrivateHubError("command_execution_failed") from exc


def issue_server_cert(
    config: PrivateConfig,
    paths: dict[str, Path],
    *,
    runner: Callable[[list[str]], Any] | None = None,
) -> dict[str, Any]:
    pki = paths["pki"]
    suffix = f"{os.getpid()}-{secrets.token_hex(4)}"
    tmp_cert = pki / f".server_cert.{suffix}.pem"
    tmp_key = pki / f".server_key.{suffix}.pem"
    argv = [
        "tailscale",
        "cert",
        f"--cert-file={tmp_cert}",
        f"--key-file={tmp_key}",
        config.nuc_host,
    ]
    try:
        if runner is None:
            result = _run_capture(argv, 90)
        else:
            result = runner(argv)
        code = getattr(result, "returncode", 1)
        if code != 0:
            raise PrivateHubError("tailscale_cert_failed")
        if tmp_cert.is_symlink() or tmp_key.is_symlink():
            raise PrivateHubError("tailscale_cert_symlink")
        if not tmp_cert.is_file() or not tmp_key.is_file():
            raise PrivateHubError("tailscale_cert_missing_output")
        try:
            os.chmod(tmp_cert, 0o644)
            os.chmod(tmp_key, 0o600)
        except OSError as exc:
            raise PrivateHubError("tailscale_cert_permissions") from exc
        status = server_cert_status(tmp_cert, tmp_key, config.nuc_host)
        if not status["ok"]:
            raise PrivateHubError(f"tailscale_cert_invalid:{status['reason']}")
        os.replace(tmp_key, paths["server_key"])
        os.replace(tmp_cert, paths["server_cert"])
        return status
    finally:
        for tmp in (tmp_cert, tmp_key):
            with contextlib.suppress(OSError):
                tmp.unlink()


def ensure_server_certificate(
    config: PrivateConfig,
    paths: dict[str, Path],
    *,
    force: bool = False,
    runner: Callable[[list[str]], Any] | None = None,
    now: datetime | None = None,
) -> dict[str, Any]:
    current = now or _now()
    if not force:
        status = server_cert_status(paths["server_cert"], paths["server_key"], config.nuc_host, now=current)
        if status["ok"]:
            remaining = datetime.fromisoformat(status["not_after"]) - current
            if remaining > RENEW_BEFORE:
                return {"renewed": False, **status}
    status = issue_server_cert(config, paths, runner=runner)
    return {"renewed": True, **status, "renewed_at": current.isoformat()}


# ---------------------------------------------------------------------------
# Live topology + hub config
# ---------------------------------------------------------------------------

def verify_live_topology(
    config: PrivateConfig,
    *,
    status_raw: bytes | None = None,
    ip_addr_raw: bytes | None = None,
) -> dict[str, Any]:
    if status_raw is None:
        result = _run_capture(["tailscale", "status", "--json"], 15)
        if result.returncode != 0:
            raise PrivateHubError("tailscale_status_failed")
        status_raw = result.stdout
    if len(status_raw) > 2 * 1024 * 1024:
        raise PrivateHubError("tailscale_status_too_large")
    try:
        status = json.loads(
            status_raw.decode("utf-8"),
            object_pairs_hook=_no_duplicate_pairs,
            parse_constant=_reject_constant,
        )
    except PrivateHubError:
        raise
    except Exception as exc:
        raise PrivateHubError("tailscale_status_invalid_json") from exc
    self_info = status.get("Self") if isinstance(status, dict) else None
    if not isinstance(self_info, dict):
        raise PrivateHubError("tailscale_status_missing_self")
    dns_name = self_info.get("DNSName")
    if not isinstance(dns_name, str):
        raise PrivateHubError("tailscale_dns_name_missing")
    normalized = dns_name.rstrip(".").lower()
    if normalized != config.nuc_host:
        raise PrivateHubError("tailscale_host_mismatch")
    ips = self_info.get("TailscaleIPs")
    if not isinstance(ips, list) or config.tailnet_ip not in ips:
        raise PrivateHubError("tailscale_ip_mismatch")

    if ip_addr_raw is None:
        result = _run_capture(["ip", "-4", "-o", "addr", "show"], 10)
        if result.returncode != 0:
            raise PrivateHubError("ip_addr_failed")
        ip_addr_raw = result.stdout
    text = ip_addr_raw.decode("utf-8", errors="replace")
    pattern = re.compile(r"\binet\s+" + re.escape(config.lan_ip) + r"/")
    if not pattern.search(text):
        raise PrivateHubError("lan_ip_not_configured")
    return {"nuc_host": config.nuc_host, "tailnet_ip": config.tailnet_ip, "lan_ip": config.lan_ip}


def build_hub_config_dict(
    config: PrivateConfig,
    paths: dict[str, Path],
    *,
    repo_root: Path = REPO_ROOT,
) -> dict[str, Any]:
    root = Path(repo_root)
    return {
        "public_origin": f"https://{config.nuc_host}:{APPROVED_PORT}",
        "bind_hosts": [config.tailnet_ip, config.lan_ip],
        "bind_port": APPROVED_PORT,
        "data_dir": str(paths["data"]),
        "remote_dir": str(root / "remote"),
        "contracts_dir": str(root / "contracts" / "v1"),
        "tls_cert": str(paths["server_cert"]),
        "tls_key": str(paths["server_key"]),
        "client_ca_cert": str(paths["client_ca_cert"]),
        "client_ca_key": str(paths["client_ca_key"]),
        "console_socket": str(paths["console_socket"]),
        "console_token_file": str(paths["console_token"]),
        "mirroring_trial_enabled": True,
        "mirroring_trial_safari_dir": str(root / "scripts" / "mirroring-trial" / "safari"),
        "timing": {
            "cert_validity_seconds": TLS_CLIENT_CERT_VALIDITY_SECONDS,
            "owner_session_days": config.owner_session_days,
        },
    }


def write_hub_config(config: PrivateConfig, paths: dict[str, Path]) -> dict[str, Any]:
    hub_config = build_hub_config_dict(config, paths)
    from hub.config import HubConfig

    try:
        HubConfig(
            public_origin=hub_config["public_origin"],
            bind_hosts=tuple(hub_config["bind_hosts"]),
            bind_port=hub_config["bind_port"],
            data_dir=Path(hub_config["data_dir"]),
            remote_dir=Path(hub_config["remote_dir"]),
            contracts_dir=Path(hub_config["contracts_dir"]),
            tls_cert=Path(hub_config["tls_cert"]),
            tls_key=Path(hub_config["tls_key"]),
            client_ca_cert=Path(hub_config["client_ca_cert"]),
            client_ca_key=Path(hub_config["client_ca_key"]),
            console_socket=Path(hub_config["console_socket"]),
            console_token_file=Path(hub_config["console_token_file"]),
            mirroring_trial_enabled=True,
            mirroring_trial_safari_dir=Path(hub_config["mirroring_trial_safari_dir"]),
        )
    except Exception as exc:
        raise PrivateHubError("hub_config_rejected") from exc
    data = (json.dumps(hub_config, ensure_ascii=False, indent=2, sort_keys=True) + "\n").encode("utf-8")
    atomic_write(paths["hub_config"], data, 0o600)
    return hub_config


def prepare_files(state_dir: Path) -> tuple[PrivateConfig, dict[str, Path]]:
    paths = state_paths(state_dir)
    ensure_state_dirs(paths)
    if not paths["config"].exists():
        raise PrivateHubError("config_missing")
    config = load_config(paths["config"])
    ensure_client_ca(paths)
    ensure_console_token(paths)
    write_hub_config(config, paths)
    return config, paths


def prepare(
    state_dir: Path,
    *,
    force_cert: bool = False,
    runner: Callable[[list[str]], Any] | None = None,
    now: datetime | None = None,
) -> dict[str, Any]:
    config, paths = prepare_files(state_dir)
    with renew_lock(paths["renew_lock"]):
        cert = ensure_server_certificate(config, paths, force=force_cert, runner=runner, now=now)
    return {
        "schema": SCHEMA,
        "state_dir": str(paths["root"]),
        "nuc_host": config.nuc_host,
        "public_origin": f"https://{config.nuc_host}:{APPROVED_PORT}",
        "bind_hosts": [config.tailnet_ip, config.lan_ip],
        "peer_count": len(config.approved_peers),
        "server_cert": cert,
    }


# ---------------------------------------------------------------------------
# Server lifecycle
# ---------------------------------------------------------------------------

def _make_peer_server(config: Any, peers: list[str]):
    import tailnet_trial as tt

    return tt.make_trial_hub_server(config, peers, allow_loopback_for_tests=False)


async def _run_server(hub_config_path: Path, state_dir: Path) -> None:
    from hub.config import load_config as load_hub_config

    loaded = load_hub_config(hub_config_path)
    raw = load_config(state_dir / "config.json")
    allowed = [peer.address for peer in raw.approved_peers]
    server = _make_peer_server(loaded, allowed)
    stop = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        with contextlib.suppress(NotImplementedError, RuntimeError):
            loop.add_signal_handler(sig, stop.set)
    navigation_task = None
    try:
        await server.start()
        primary = state_dir / "paired-navigation.json"
        # Extra rooms use native D-pad navigation and only need Home/wake.
        for route in (primary, *sorted(state_dir.glob("paired-home-*.json"))):
            if not route.is_file():
                continue
            try:
                from hub.paired_navigation import PairedNavigation
                deps = str(state_dir / "navigation-deps")
                if deps not in sys.path:
                    sys.path.append(deps)
                from androidtvremote2 import AndroidTVRemote
                target = json.loads(route.read_text())
                device_id = target["device_id"]
                if device_id in server.hub.home_remotes:
                    raise ValueError("Duplicate remote mapping")
                folder = state_dir / "google-remote" if route == primary else route.with_suffix("")
                args = ("Masach", str(folder / "cert.pem"), str(folder / "key.pem"), target["host"])
                server.hub.home_remotes[device_id] = partial(AndroidTVRemote, *args, enable_ime=False)
                if route == primary:
                    adapter = PairedNavigation(server.hub, device_id, AndroidTVRemote(*args))
                    server.hub.paired_navigation = adapter
                    navigation_task = asyncio.create_task(adapter.run())
            except Exception:
                print("Optional paired navigation unavailable", file=sys.stderr)
        print(
            json.dumps(
                {
                    "event": "private_hub_started",
                    "public_origin": loaded.public_origin,
                    "bind_hosts": list(loaded.bind_hosts),
                    "bind_port": loaded.bind_port,
                    "allowed_peer_count": len(allowed),
                    "mirroring_trial_enabled": loaded.mirroring_trial_enabled,
                },
                ensure_ascii=False,
            ),
            flush=True,
        )
        await stop.wait()
    finally:
        if navigation_task is not None:
            navigation_task.cancel()
            await asyncio.gather(navigation_task, return_exceptions=True)
        await server.stop()
        print(json.dumps({"event": "private_hub_stopped"}), flush=True)


def serve(state_dir: Path) -> int:
    config, paths = prepare_files(state_dir)
    verify_live_topology(config)
    with renew_lock(paths["renew_lock"]):
        cert = ensure_server_certificate(config, paths)
    print(
        json.dumps(
            {
                "event": "private_hub_prepared",
                "public_origin": f"https://{config.nuc_host}:{APPROVED_PORT}",
                "bind_hosts": [config.tailnet_ip, config.lan_ip],
                "server_cert_not_after": cert["not_after"],
                "server_cert_renewed": cert["renewed"],
            },
            ensure_ascii=False,
        ),
        flush=True,
    )
    asyncio.run(_run_server(paths["hub_config"], paths["root"]))
    return 0


def renew_cert(state_dir: Path, *, force: bool = False, restart_service: bool = False) -> dict[str, Any]:
    config, paths = prepare_files(state_dir)
    with renew_lock(paths["renew_lock"]):
        result = ensure_server_certificate(config, paths, force=force)
    restarted = False
    if result["renewed"] and restart_service:
        proc = _run_capture(["systemctl", "--user", "try-restart", "masach-private-hub.service"], 20)
        if proc.returncode != 0:
            raise PrivateHubError("service_restart_failed")
        restarted = True
    return {
        "schema": SCHEMA,
        "renewed": result["renewed"],
        "not_after": result["not_after"],
        "days_left": result["days_left"],
        "restarted": restarted,
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def _print_json(obj: Any) -> None:
    print(json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True))


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="private_hub.py",
        description="Permanent private Masach home hub (remote + mirroring)",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    init_p = sub.add_parser("init-config", help="write a new private config file (0600)")
    init_p.add_argument("--state-dir", default=str(DEFAULT_STATE_DIR))
    init_p.add_argument("--host", required=True)
    init_p.add_argument("--tailnet-ip", required=True)
    init_p.add_argument("--lan-ip", required=True)
    init_p.add_argument(
        "--peer",
        action="append",
        required=True,
        help="label:address:network (network = tailnet|lan)",
    )
    init_p.add_argument("--explicit-opt-in", action="store_true")

    prep = sub.add_parser("prepare", help="create persistent CA/config and issue server cert if needed")
    prep.add_argument("--state-dir", default=str(DEFAULT_STATE_DIR))
    prep.add_argument("--force-cert", action="store_true")

    srv = sub.add_parser("serve", help="run the permanent private hub in the foreground")
    srv.add_argument("--state-dir", default=str(DEFAULT_STATE_DIR))

    ren = sub.add_parser("renew-cert", help="renew the Tailscale certificate when due")
    ren.add_argument("--state-dir", default=str(DEFAULT_STATE_DIR))
    ren.add_argument("--force", action="store_true")
    ren.add_argument("--restart-service", action="store_true")

    stat = sub.add_parser("status", help="read-only state/certificate status")
    stat.add_argument("--state-dir", default=str(DEFAULT_STATE_DIR))
    return parser


def _cli_init(args: argparse.Namespace) -> int:
    paths = state_paths(Path(args.state_dir))
    ensure_state_dirs(paths)
    peers = []
    for raw in args.peer:
        parts = raw.split(":")
        if len(parts) != 3:
            raise PrivateHubError("peer_must_be_label_address_network")
        peers.append({"label": parts[0], "address": parts[1], "network": parts[2]})
    config = {
        "schema": SCHEMA,
        "explicit_opt_in": bool(args.explicit_opt_in),
        "nuc_host": args.host,
        "bind_port": APPROVED_PORT,
        "tailnet_ip": args.tailnet_ip,
        "lan_ip": args.lan_ip,
        "approved_peers": peers,
    }
    write_initial_config(paths["config"], config)
    _print_json({"schema": SCHEMA, "created": str(paths["config"]), "peer_count": len(peers)})
    return 0


def _cli_prepare(args: argparse.Namespace) -> int:
    _print_json(prepare(Path(args.state_dir), force_cert=args.force_cert))
    return 0


def _cli_serve(args: argparse.Namespace) -> int:
    return serve(Path(args.state_dir))


def _cli_renew(args: argparse.Namespace) -> int:
    _print_json(
        renew_cert(
            Path(args.state_dir),
            force=args.force,
            restart_service=args.restart_service,
        )
    )
    return 0


def _cli_status(args: argparse.Namespace) -> int:
    paths = state_paths(Path(args.state_dir))
    if not paths["root"].is_dir():
        _print_json({"schema": SCHEMA, "ready": False, "reason": "state_dir_missing"})
        return 1
    config = load_config(paths["config"])
    cert = server_cert_status(paths["server_cert"], paths["server_key"], config.nuc_host)
    ca_ok = False
    try:
        validate_client_ca(paths["client_ca_cert"], paths["client_ca_key"])
        ca_ok = True
    except PrivateHubError:
        pass
    _print_json({
        "schema": SCHEMA,
        "ready": bool(cert["ok"] and ca_ok),
        "nuc_host": config.nuc_host,
        "public_origin": f"https://{config.nuc_host}:{APPROVED_PORT}",
        "bind_hosts": [config.tailnet_ip, config.lan_ip],
        "peer_count": len(config.approved_peers),
        "server_cert": cert,
        "client_ca_ok": ca_ok,
        "db_present": (paths["data"] / "hub.sqlite3").is_file(),
    })
    return 0


def main(argv: list[str] | None = None) -> int:
    os.umask(0o077)
    parser = _build_parser()
    args = parser.parse_args(argv)
    try:
        if args.command == "init-config":
            return _cli_init(args)
        if args.command == "prepare":
            return _cli_prepare(args)
        if args.command == "serve":
            return _cli_serve(args)
        if args.command == "renew-cert":
            return _cli_renew(args)
        if args.command == "status":
            return _cli_status(args)
        return 2
    except PrivateHubError as exc:
        _print_json({"ok": False, "error": str(exc)})
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
