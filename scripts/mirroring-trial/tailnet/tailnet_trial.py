#!/usr/bin/env python3
"""Private mirroring-3.0 tailnet trial preparation helper (dry-run first).

This helper prepares an explicitly opt-in, temporary, directly-TLS hub
listener for a mirroring 3.0 trial where the iPhone is already on Tailscale
and the Android TV is on the home LAN.

Safety boundary:
  * preflight is read-only and never opens a listener, issues certificates,
    reads private-key files, or changes Tailscale/network/service state;
  * start requires explicit confirmation and writes only inside its own
    temporary runtime directory plus one state file, runs a bounded timer,
    never uses a wildcard bind address, never configures Funnel/Serve/proxy,
    and never touches existing services;
  * cleanup stops only the exact process recorded in its state file and
    removes only its own marked runtime directory.

The only Tailscale side-effecting command is ``tailscale cert`` invoked during
an explicit ``start``; status/serve inspection is read-only.  No real
certificates or secrets are created by tests or preflight.
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import ipaddress
import json
import os
import re
import secrets
import shutil
import signal
import stat
import subprocess
import sys
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Iterable

REPO_ROOT = Path(__file__).resolve().parents[3]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

TRIAL_SCHEMA = "masach-tailnet-trial/v1"
PREFLIGHT_SCHEMA = "masach-tailnet-trial-preflight/v1"
STATE_SCHEMA = "masach-tailnet-trial-state/v1"
RUN_MARKER_NAME = ".masach-tailnet-trial-run"
APPROVED_PORT = 8454
# Explicit, fixed allowlist for the one pre-existing unrelated Funnel mapping on
# NUC-1.  Default preflight remains strict (any Funnel blocks); the separate
# opt-in scoped validation only accepts this exact host:8443 -> 127.0.0.1:8790
# HTTPS mapping and rejects any other port, proxy target, path, wildcard or
# ambiguous/unknown Serve/Funnel shape.
DISJOINT_FUNNEL_LISTEN_PORT = 8443
DISJOINT_FUNNEL_HANDLER_PATH = "/"
DISJOINT_FUNNEL_PROXY_URL = "http://127.0.0.1:8790"
DISJOINT_FUNNEL_TOP_LEVEL_KEYS = frozenset({"TCP", "Web", "AllowFunnel"})
MIN_LIFETIME_SECONDS = 60
MAX_LIFETIME_SECONDS = 3600
MAX_TRIAL_CONFIG_BYTES = 64 * 1024
MAX_STATUS_JSON_BYTES = 2 * 1024 * 1024
MAX_STATE_BYTES = 16 * 1024
MAX_APPROVED_PEERS = 16
RUN_ID_RE = re.compile(r"^[0-9a-f]{16}$")
HOST_LABEL_RE = re.compile(r"^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
LABEL_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

TAILNET_V4 = ipaddress.ip_network("100.64.0.0/10")
TAILNET_V6 = ipaddress.ip_network("fd7a:115c:a1e0::/48")
RFC1918_NETWORKS = (
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
)

REQUIRED_TRIAL_KEYS = frozenset({
    "schema",
    "explicit_opt_in",
    "nuc_host",
    "bind_port",
    "tailnet_ip",
    "lan_ip",
    "approved_peers",
    "lifetime_seconds",
})
REQUIRED_PEER_KEYS = frozenset({"label", "address", "network"})
REQUIRED_STATE_KEYS = frozenset({
    "schema",
    "run_id",
    "pid",
    "pid_start_time",
    "run_dir",
    "lifetime_seconds",
    "expires_at",
})


class TrialError(ValueError):
    """Fail-closed validation/runtime error with a safe, non-secret message."""


@dataclass(frozen=True)
class Peer:
    label: str
    address: str
    network: str


@dataclass(frozen=True)
class TrialConfig:
    nuc_host: str
    bind_port: int
    tailnet_ip: str
    lan_ip: str
    approved_peers: tuple[Peer, ...]
    lifetime_seconds: int


# ---------------------------------------------------------------------------
# Strict JSON and primitive validation
# ---------------------------------------------------------------------------

def _reject_constant(value: str) -> None:
    raise TrialError("invalid_json_constant")


def _no_duplicate_pairs(pairs: list[tuple[str, Any]]) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for key, value in pairs:
        if key in out:
            raise TrialError("duplicate_json_key")
        out[key] = value
    return out


def _load_strict_json(path: str | os.PathLike[str], max_bytes: int) -> Any:
    p = Path(path)
    try:
        st = os.lstat(p)
    except OSError as exc:
        raise TrialError(f"file_unreadable:{p.name}") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise TrialError(f"file_not_regular:{p.name}")
    if st.st_size > max_bytes:
        raise TrialError(f"file_too_large:{p.name}")
    try:
        with open(p, "rb") as handle:
            raw = handle.read(max_bytes + 1)
    except OSError as exc:
        raise TrialError(f"file_unreadable:{p.name}") from exc
    if len(raw) > max_bytes:
        raise TrialError(f"file_too_large:{p.name}")
    try:
        text = raw.decode("utf-8")
        return json.loads(
            text,
            object_pairs_hook=_no_duplicate_pairs,
            parse_constant=_reject_constant,
        )
    except TrialError:
        raise
    except Exception as exc:
        raise TrialError(f"invalid_json:{p.name}") from exc


def _require_exact_keys(obj: Any, required: frozenset[str], name: str) -> None:
    if not isinstance(obj, dict):
        raise TrialError(f"{name}_must_be_object")
    keys = set(obj)
    if keys != set(required):
        missing = sorted(set(required) - keys)
        extra = sorted(keys - set(required))
        if missing:
            raise TrialError(f"{name}_missing_keys:{','.join(missing)}")
        raise TrialError(f"{name}_unexpected_keys:{','.join(extra)}")


def _require_int(value: Any, name: str) -> int:
    if type(value) is not int:
        raise TrialError(f"{name}_must_be_integer")
    return value


def _parse_canonical_ip(value: Any, name: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address:
    if type(value) is not str or not value or any(ch.isspace() for ch in value) or "%" in value:
        raise TrialError(f"{name}_must_be_exact_ip")
    if "/" in value or "*" in value or "[" in value or "]" in value:
        raise TrialError(f"{name}_wildcard_or_cidr_forbidden")
    try:
        ip = ipaddress.ip_address(value)
    except ValueError as exc:
        raise TrialError(f"{name}_invalid_ip") from exc
    if str(ip) != value:
        raise TrialError(f"{name}_must_be_canonical_ip")
    return ip


def _is_tailnet_ip(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    if isinstance(ip, ipaddress.IPv4Address):
        return ip in TAILNET_V4
    return ip in TAILNET_V6


def _is_rfc1918(ip: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    return isinstance(ip, ipaddress.IPv4Address) and any(ip in net for net in RFC1918_NETWORKS)


def _validate_nuc_host(value: Any) -> str:
    if type(value) is not str or not value or len(value) > 253:
        raise TrialError("nuc_host_invalid")
    if value != value.lower() or value.endswith(".") or "*" in value:
        raise TrialError("nuc_host_must_be_exact_lowercase_ts_net")
    if any(ch in value for ch in "/:@[] \t\r\n"):
        raise TrialError("nuc_host_must_be_bare_hostname")
    labels = value.split(".")
    if len(labels) < 4 or labels[-2:] != ["ts", "net"]:
        raise TrialError("nuc_host_must_be_exact_ts_net_host")
    if any(not HOST_LABEL_RE.fullmatch(label) for label in labels):
        raise TrialError("nuc_host_invalid_label")
    return value


def validate_lifetime_seconds(value: Any) -> int:
    seconds = _require_int(value, "lifetime_seconds")
    if seconds < MIN_LIFETIME_SECONDS or seconds > MAX_LIFETIME_SECONDS:
        raise TrialError("lifetime_seconds_out_of_bounds")
    return seconds


def validate_tailnet_ip(value: Any, name: str = "tailnet_ip") -> str:
    ip = _parse_canonical_ip(value, name)
    if not _is_tailnet_ip(ip):
        raise TrialError(f"{name}_must_be_tailnet_cgnat_or_ula")
    return str(ip)


def validate_lan_ip(value: Any, name: str = "lan_ip") -> str:
    ip = _parse_canonical_ip(value, name)
    if not _is_rfc1918(ip):
        raise TrialError(f"{name}_must_be_rfc1918_ipv4")
    return str(ip)


def validate_trial_config_dict(raw: Any) -> TrialConfig:
    _require_exact_keys(raw, REQUIRED_TRIAL_KEYS, "config")
    if raw["schema"] != TRIAL_SCHEMA:
        raise TrialError("config_schema_mismatch")
    if raw["explicit_opt_in"] is not True:
        raise TrialError("explicit_opt_in_true_required")
    nuc_host = _validate_nuc_host(raw["nuc_host"])
    bind_port = _require_int(raw["bind_port"], "bind_port")
    if bind_port != APPROVED_PORT:
        raise TrialError("bind_port_must_be_8454")
    tailnet_ip = validate_tailnet_ip(raw["tailnet_ip"])
    lan_ip = validate_lan_ip(raw["lan_ip"])
    if tailnet_ip == lan_ip:
        raise TrialError("bind_addresses_must_be_distinct")
    lifetime = validate_lifetime_seconds(raw["lifetime_seconds"])

    peers_raw = raw["approved_peers"]
    if not isinstance(peers_raw, list) or not peers_raw or len(peers_raw) > MAX_APPROVED_PEERS:
        raise TrialError("approved_peers_must_be_bounded_nonempty_list")
    peers: list[Peer] = []
    seen_addresses: set[str] = set()
    seen_labels: set[str] = set()
    bind_addresses = {tailnet_ip, lan_ip}
    for index, item in enumerate(peers_raw):
        _require_exact_keys(item, REQUIRED_PEER_KEYS, f"approved_peers[{index}]")
        label = item["label"]
        if type(label) is not str or not LABEL_RE.fullmatch(label):
            raise TrialError(f"approved_peers[{index}].label_invalid")
        if label in seen_labels:
            raise TrialError("duplicate_approved_peer_label")
        seen_labels.add(label)
        network = item["network"]
        if network not in ("tailnet", "lan"):
            raise TrialError(f"approved_peers[{index}].network_invalid")
        if network == "tailnet":
            address = validate_tailnet_ip(item["address"], f"approved_peers[{index}].address")
        else:
            address = validate_lan_ip(item["address"], f"approved_peers[{index}].address")
        if address in seen_addresses:
            raise TrialError("duplicate_approved_peer_address")
        if address in bind_addresses:
            raise TrialError("approved_peer_must_not_be_bind_address")
        seen_addresses.add(address)
        peers.append(Peer(label=label, address=address, network=network))
    return TrialConfig(
        nuc_host=nuc_host,
        bind_port=bind_port,
        tailnet_ip=tailnet_ip,
        lan_ip=lan_ip,
        approved_peers=tuple(peers),
        lifetime_seconds=lifetime,
    )


def load_trial_config(path: str | os.PathLike[str]) -> TrialConfig:
    raw = _load_strict_json(path, MAX_TRIAL_CONFIG_BYTES)
    return validate_trial_config_dict(raw)


# ---------------------------------------------------------------------------
# Generated hub config and runtime artifact paths
# ---------------------------------------------------------------------------

def runtime_artifact_paths(runtime_dir: str | os.PathLike[str]) -> dict[str, Path]:
    rt = Path(runtime_dir)
    if not rt.is_absolute():
        raise TrialError("runtime_dir_must_be_absolute")
    pki = rt / "pki"
    return {
        "runtime_dir": rt,
        "pki_dir": pki,
        "data_dir": rt / "data",
        "server_cert": pki / "server_cert.pem",
        "server_key": pki / "server_key.pem",
        "client_ca_cert": pki / "client_ca_cert.pem",
        "client_ca_key": pki / "client_ca_key.pem",
        "console_socket": rt / "console.sock",
        "console_token_file": rt / "console.token",
        "hub_config": rt / "hub_config.json",
        "marker": rt / RUN_MARKER_NAME,
    }


def tailscale_cert_argv(
    trial: TrialConfig,
    runtime_dir: str | os.PathLike[str],
) -> list[str]:
    paths = runtime_artifact_paths(runtime_dir)
    return [
        "tailscale",
        "cert",
        f"--cert-file={paths['server_cert']}",
        f"--key-file={paths['server_key']}",
        trial.nuc_host,
    ]


def build_hub_config_dict(
    trial: TrialConfig,
    runtime_dir: str | os.PathLike[str],
    *,
    repo_root: str | os.PathLike[str] = REPO_ROOT,
) -> dict[str, Any]:
    paths = runtime_artifact_paths(runtime_dir)
    root = Path(repo_root)
    return {
        "public_origin": f"https://{trial.nuc_host}:{APPROVED_PORT}",
        "bind_hosts": [trial.tailnet_ip, trial.lan_ip],
        "bind_port": APPROVED_PORT,
        "data_dir": str(paths["data_dir"]),
        "remote_dir": str(root / "remote"),
        "contracts_dir": str(root / "contracts" / "v1"),
        "tls_cert": str(paths["server_cert"]),
        "tls_key": str(paths["server_key"]),
        "client_ca_cert": str(paths["client_ca_cert"]),
        "client_ca_key": str(paths["client_ca_key"]),
        "console_socket": str(paths["console_socket"]),
        "console_token_file": str(paths["console_token_file"]),
        "mirroring_trial_enabled": True,
        "mirroring_trial_safari_dir": str(root / "scripts" / "mirroring-trial" / "safari"),
    }


def validate_generated_hub_config(
    raw: Any,
    trial: TrialConfig,
    runtime_dir: str | os.PathLike[str],
    *,
    repo_root: str | os.PathLike[str] = REPO_ROOT,
) -> None:
    expected = build_hub_config_dict(trial, runtime_dir, repo_root=repo_root)
    if not isinstance(raw, dict):
        raise TrialError("generated_hub_config_must_be_object")
    if set(raw) != set(expected):
        raise TrialError("generated_hub_config_keys_mismatch")
    if raw != expected:
        raise TrialError("generated_hub_config_values_mismatch")
    if raw["mirroring_trial_enabled"] is not True:
        raise TrialError("mirroring_trial_must_be_explicitly_enabled")
    bind_hosts = raw["bind_hosts"]
    if not isinstance(bind_hosts, list) or len(bind_hosts) != 2:
        raise TrialError("bind_hosts_must_list_exact_two_addresses")
    if any(host in ("0.0.0.0", "::", "*", "") for host in bind_hosts):
        raise TrialError("wildcard_bind_forbidden")
    validate_tailnet_ip(bind_hosts[0], "bind_hosts[0]")
    validate_lan_ip(bind_hosts[1], "bind_hosts[1]")
    paths = runtime_artifact_paths(runtime_dir)
    if Path(raw["tls_cert"]) == Path(raw["client_ca_cert"]):
        raise TrialError("client_ca_must_be_separate_from_server_cert")
    if Path(raw["tls_key"]) == Path(raw["client_ca_key"]):
        raise TrialError("client_ca_key_must_be_separate_from_server_key")
    # Validate against the real HubConfig constructor without touching files.
    try:
        from hub.config import HubConfig

        HubConfig(
            public_origin=raw["public_origin"],
            bind_hosts=tuple(raw["bind_hosts"]),
            bind_port=raw["bind_port"],
            data_dir=Path(raw["data_dir"]),
            remote_dir=Path(raw["remote_dir"]),
            contracts_dir=Path(raw["contracts_dir"]),
            tls_cert=Path(raw["tls_cert"]),
            tls_key=Path(raw["tls_key"]),
            client_ca_cert=Path(raw["client_ca_cert"]),
            client_ca_key=Path(raw["client_ca_key"]),
            console_socket=Path(raw["console_socket"]),
            console_token_file=Path(raw["console_token_file"]),
            mirroring_trial_enabled=True,
            mirroring_trial_safari_dir=Path(raw["mirroring_trial_safari_dir"]),
        )
    except Exception as exc:
        raise TrialError("hub_config_constructor_rejected_generated_config") from exc
    if Path(raw["console_socket"]) != paths["console_socket"]:
        raise TrialError("generated_console_socket_mismatch")


# ---------------------------------------------------------------------------
# Read-only Tailscale status / Serve conflict inspection
# ---------------------------------------------------------------------------

def _mentions_port_8454(text: str) -> bool:
    if text.strip() == str(APPROVED_PORT):
        return True
    return bool(re.search(r"(?<!\d)8454(?!\d)", text))


def _has_truthy_funnel(obj: Any) -> bool:
    if isinstance(obj, dict):
        for key, value in obj.items():
            if isinstance(key, str) and "funnel" in key.lower():
                if isinstance(value, bool) and value:
                    return True
                if isinstance(value, (int, float)) and not isinstance(value, bool) and value:
                    return True
                if isinstance(value, str) and value.strip():
                    return True
                if isinstance(value, list) and value:
                    return True
                if isinstance(value, dict) and any(bool(v) for v in value.values()):
                    return True
            if _has_truthy_funnel(value):
                return True
    elif isinstance(obj, list):
        return any(_has_truthy_funnel(item) for item in obj)
    return False


def _has_effective_serve_entry(obj: Any) -> bool:
    if isinstance(obj, dict):
        return any(_has_effective_serve_entry(v) for v in obj.values())
    if isinstance(obj, list):
        return any(_has_effective_serve_entry(v) for v in obj)
    if isinstance(obj, str):
        return bool(obj.strip())
    if isinstance(obj, bool):
        return obj
    if isinstance(obj, (int, float)):
        return True
    return False


def _scan_serve_8454(obj: Any) -> bool:
    if isinstance(obj, dict):
        for key, value in obj.items():
            key_text = str(key)
            if key_text.isdigit() and int(key_text) == APPROVED_PORT:
                return True
            if _mentions_port_8454(key_text):
                return True
            if (
                isinstance(key, str)
                and key.lower() in {"port", "targetport", "portnumber", "listenport"}
                and type(value) is int
                and value == APPROVED_PORT
            ):
                return True
            # Any numeric port-like value (including Foreground configs such as
            # LocalPort/TargetPort or nested port maps) equal to 8454 conflicts.
            if type(value) is int and value == APPROVED_PORT:
                return True
            if isinstance(value, str) and _mentions_port_8454(value):
                return True
            if _scan_serve_8454(value):
                return True
    elif isinstance(obj, list):
        return any(_scan_serve_8454(item) for item in obj)
    return False


def _parse_canonical_port_text(text: Any) -> int | None:
    if type(text) is not str or not text or len(text) > 5:
        return None
    if not text.isdigit():
        return None
    if len(text) > 1 and text.startswith("0"):
        return None
    port = int(text)
    if port < 1 or port > 65535:
        return None
    return port


def _has_key_containing(obj: Any, needle: str) -> bool:
    if isinstance(obj, dict):
        for key, value in obj.items():
            if isinstance(key, str) and needle in key.lower():
                return True
            if _has_key_containing(value, needle):
                return True
    elif isinstance(obj, list):
        return any(_has_key_containing(item, needle) for item in obj)
    return False


def _validate_disjoint_funnel_scope(data: Any, trial: TrialConfig) -> str | None:
    """Return None only for the exact fixed disjoint Funnel mapping.

    This is never used by default.  It exists so an operator can explicitly
    opt in to ignoring one proven-unrelated existing Funnel mapping while the
    direct trial listener remains on port 8454 with no proxy/Funnel changes.
    Anything unknown, nested, wildcarded, path-alias/forwarder-like or aimed
    at the trial port/target fails closed.
    """
    if not isinstance(data, dict):
        return "serve_status_not_object"
    if "Foreground" in data:
        return "foreground_present"
    for key in data:
        if not isinstance(key, str):
            return "non_string_top_level_key"
        if key != "AllowFunnel" and "funnel" in key.lower():
            return "unknown_funnel_key"
        if key not in DISJOINT_FUNNEL_TOP_LEVEL_KEYS:
            return "unknown_top_level_key"
    allow = data.get("AllowFunnel")
    tcp = data.get("TCP")
    web = data.get("Web")
    if not isinstance(allow, dict) or not allow:
        return "allow_funnel_missing_or_empty"
    if not isinstance(tcp, dict) or not isinstance(web, dict):
        return "serve_maps_invalid"
    for mapping in (allow, tcp, web):
        for key in mapping:
            if not isinstance(key, str):
                return "non_string_mapping_key"
            if "*" in key:
                return "wildcard_entry_forbidden"
    # Reject nested/alternate Funnel declarations anywhere (for example inside
    # a handler or Foreground-like object), even if their value is false-like.
    for nested in (tcp, web):
        if _has_key_containing(nested, "funnel"):
            return "nested_funnel_key_forbidden"
        if _has_key_containing(nested, "foreground"):
            return "nested_foreground_key_forbidden"
    if len(allow) != 1:
        return "allow_funnel_not_single_fixed_mapping"
    for key, value in allow.items():
        if value is not True:
            return "allow_funnel_value_not_exact_true"
        if key != key.strip() or any(ch.isspace() for ch in key):
            return "allow_funnel_key_invalid"
        host, sep, port_text = key.rpartition(":")
        if not sep or not host:
            return "allow_funnel_key_invalid"
        if "*" in host or host.endswith("."):
            return "wildcard_or_noncanonical_funnel_host"
        port = _parse_canonical_port_text(port_text)
        if port is None:
            return "allow_funnel_port_invalid"
        if port == APPROVED_PORT:
            return "funnel_trial_port_forbidden"
        if host != trial.nuc_host:
            return "funnel_host_not_exact_trial_host"
        if port != DISJOINT_FUNNEL_LISTEN_PORT:
            return "funnel_port_not_in_fixed_disjoint_allowlist"
        tcp_entry = tcp.get(port_text)
        if not isinstance(tcp_entry, dict):
            return "funnel_tcp_entry_missing_or_invalid"
        if set(tcp_entry) != {"HTTPS"} or tcp_entry.get("HTTPS") is not True:
            return "funnel_tcp_not_exact_https_only"
        web_entry = web.get(key)
        if not isinstance(web_entry, dict):
            return "funnel_web_entry_missing_or_invalid"
        if set(web_entry) != {"Handlers"}:
            return "funnel_web_unknown_fields"
        handlers = web_entry.get("Handlers")
        if not isinstance(handlers, dict):
            return "funnel_handlers_invalid"
        if set(handlers) != {DISJOINT_FUNNEL_HANDLER_PATH}:
            return "funnel_handler_path_not_exact_root"
        handler = handlers[DISJOINT_FUNNEL_HANDLER_PATH]
        if not isinstance(handler, dict) or set(handler) != {"Proxy"}:
            return "funnel_handler_not_exact_proxy"
        if handler.get("Proxy") != DISJOINT_FUNNEL_PROXY_URL:
            return "funnel_proxy_not_fixed_disjoint_loopback"
    return None


def check_serve_status(
    data: Any,
    *,
    trial: TrialConfig | None = None,
    allow_disjoint_funnel: bool = False,
) -> tuple[list[str], list[str]]:
    blockers: list[str] = []
    warnings: list[str] = []
    if not isinstance(data, dict):
        return ["tailscale_serve_status_invalid"], warnings
    if _has_truthy_funnel(data):
        if allow_disjoint_funnel:
            if trial is None:
                blockers.append("funnel_forbidden")
                blockers.append("funnel_disjoint_scope_rejected:missing_trial_context")
            else:
                reason = _validate_disjoint_funnel_scope(data, trial)
                if reason is None:
                    warnings.append("existing_disjoint_funnel_left_untouched")
                else:
                    blockers.append("funnel_forbidden")
                    blockers.append(f"funnel_disjoint_scope_rejected:{reason}")
        else:
            blockers.append("funnel_forbidden")
    if _scan_serve_8454(data):
        blockers.append("serve_port_8454_conflict")
    if _has_effective_serve_entry(data):
        warnings.append("tailscale_serve_other_entries_present_left_untouched")
    return blockers, warnings


def check_tailscale_status(data: Any, trial: TrialConfig) -> tuple[list[str], list[str]]:
    blockers: list[str] = []
    warnings: list[str] = []
    if not isinstance(data, dict):
        return ["tailscale_status_invalid"], warnings
    if data.get("BackendState") != "Running":
        blockers.append("tailscale_backend_not_running")
    self_info = data.get("Self")
    if not isinstance(self_info, dict):
        blockers.append("tailscale_self_missing")
    else:
        dns_name = self_info.get("DNSName")
        if not isinstance(dns_name, str) or dns_name.rstrip(".") != trial.nuc_host:
            blockers.append("nuc_host_mismatch_with_tailscale_self")
        raw_ips = self_info.get("TailscaleIPs")
        assigned: set[str] = set()
        if isinstance(raw_ips, list):
            for item in raw_ips:
                try:
                    assigned.add(str(ipaddress.ip_address(str(item))))
                except ValueError:
                    continue
        if trial.tailnet_ip not in assigned:
            blockers.append("tailnet_ip_not_assigned_to_self")
        if self_info.get("Online") is False:
            blockers.append("tailscale_self_offline")

    peers_raw = data.get("Peer")
    peer_ips: set[str] = set()
    if isinstance(peers_raw, dict):
        for peer in peers_raw.values():
            if not isinstance(peer, dict):
                continue
            arr = peer.get("TailscaleIPs")
            if not isinstance(arr, list):
                continue
            for item in arr:
                try:
                    peer_ips.add(str(ipaddress.ip_address(str(item))))
                except ValueError:
                    continue
    elif peers_raw is not None:
        blockers.append("tailscale_peer_map_invalid")

    tailnet_peers = [peer for peer in trial.approved_peers if peer.network == "tailnet"]
    if tailnet_peers:
        if not isinstance(peers_raw, dict) or not peers_raw:
            blockers.append("tailscale_peers_unavailable")
        for peer in tailnet_peers:
            if peer.address not in peer_ips:
                blockers.append(f"approved_tailnet_peer_not_visible:{peer.label}")
    if not any(peer.network == "lan" for peer in trial.approved_peers):
        warnings.append("no_lan_approved_peer_configured")
    if not tailnet_peers:
        warnings.append("no_tailnet_approved_peer_configured")
    return blockers, warnings


# ---------------------------------------------------------------------------
# Dry-run plan / preflight evaluation
# ---------------------------------------------------------------------------

def default_runtime_root(uid: int | None = None) -> Path:
    owner = os.getuid() if uid is None else uid
    return Path(f"/tmp/masach-tailnet-trial-{owner}")


def build_preflight_plan(
    trial: TrialConfig,
    *,
    runtime_root: str | os.PathLike[str] | None = None,
    repo_root: str | os.PathLike[str] = REPO_ROOT,
) -> tuple[dict[str, Any], dict[str, Any]]:
    root = Path(runtime_root) if runtime_root is not None else default_runtime_root()
    if not root.is_absolute():
        raise TrialError("runtime_root_must_be_absolute")
    preview_runtime = root / "run-preview"
    hub_config = build_hub_config_dict(trial, preview_runtime, repo_root=repo_root)
    validate_generated_hub_config(hub_config, trial, preview_runtime, repo_root=repo_root)
    cert_argv = tailscale_cert_argv(trial, preview_runtime)
    paths = runtime_artifact_paths(preview_runtime)
    plan = {
        "public_origin": hub_config["public_origin"],
        "bind_hosts": hub_config["bind_hosts"],
        "bind_port": APPROVED_PORT,
        "listener": "direct TLS; exact tailnet IP and RFC1918 LAN IP only; no wildcard",
        "proxy": "none; original Host and Origin are not rewritten",
        "funnel": "forbidden and never enabled",
        "approved_peers": [
            {"label": peer.label, "address": peer.address, "network": peer.network}
            for peer in trial.approved_peers
        ],
        "client_tls": "TV mTLS uses a separate ephemeral client CA generated per run",
        "lifetime_seconds": trial.lifetime_seconds,
        "runtime_root": str(root),
        "runtime_dir_template": str(root / "run-<run-id>"),
        "hub_config_preview": hub_config,
        "hub_config_validated": True,
        "tailscale_cert_argv": cert_argv,
        "tailscale_read_only_checks": [
            ["tailscale", "status", "--json"],
            ["tailscale", "serve", "status", "--json"],
        ],
        "tailscale_cert_only_on_explicit_start": True,
        "tailscale_serve_or_funnel_changes": False,
        "existing_services_modified": False,
        "ephemeral_paths": {key: str(value) for key, value in paths.items()},
        "explicit_start_requires_flag": "--confirm-live-start",
        "cleanup_removes_runtime_and_ephemeral_ca": True,
    }
    return plan, hub_config


def evaluate_preflight(
    trial: TrialConfig,
    *,
    tailscale_status: Any | None = None,
    serve_status: Any | None = None,
    tailscale_status_checked: bool = False,
    serve_status_checked: bool = False,
    allow_disjoint_funnel: bool = False,
    runtime_root: str | os.PathLike[str] | None = None,
    repo_root: str | os.PathLike[str] = REPO_ROOT,
) -> dict[str, Any]:
    blockers: list[str] = []
    warnings: list[str] = []
    plan: dict[str, Any] | None = None
    generated_config_error: str | None = None
    try:
        plan, _ = build_preflight_plan(trial, runtime_root=runtime_root, repo_root=repo_root)
    except TrialError as exc:
        blockers.append(f"generated_config_invalid:{exc}")
        generated_config_error = str(exc)

    if tailscale_status_checked:
        if tailscale_status is None:
            blockers.append("tailscale_status_unavailable")
        else:
            found, warns = check_tailscale_status(tailscale_status, trial)
            blockers.extend(found)
            warnings.extend(warns)
    else:
        warnings.append("live_tailscale_status_not_checked")

    if serve_status_checked:
        if serve_status is None:
            blockers.append("tailscale_serve_status_unavailable")
        else:
            found, warns = check_serve_status(
                serve_status,
                trial=trial,
                allow_disjoint_funnel=allow_disjoint_funnel,
            )
            blockers.extend(found)
            warnings.extend(warns)
    else:
        warnings.append("live_tailscale_serve_status_not_checked")

    # Deduplicate deterministically while preserving order.
    blockers = list(dict.fromkeys(blockers))
    warnings = list(dict.fromkeys(warnings))
    return {
        "schema": PREFLIGHT_SCHEMA,
        "dry_run": True,
        "ok": not blockers and generated_config_error is None,
        "live_checks_performed": bool(tailscale_status_checked and serve_status_checked),
        "blockers": blockers,
        "warnings": warnings,
        "plan": plan,
    }


# ---------------------------------------------------------------------------
# Ephemeral client CA and certificate validation
# ---------------------------------------------------------------------------

def _write_exclusive(path: Path, data: bytes, mode: int) -> None:
    flags = os.O_WRONLY | os.O_CREAT | os.O_EXCL
    try:
        fd = os.open(path, flags, mode)
    except FileExistsError as exc:
        raise TrialError(f"refusing_to_overwrite:{path.name}") from exc
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(data)
        os.chmod(path, mode)
    except Exception:
        try:
            path.unlink()
        except OSError:
            pass
        raise


def generate_ephemeral_client_ca(
    cert_path: str | os.PathLike[str],
    key_path: str | os.PathLike[str],
    *,
    lifetime_seconds: int,
) -> dict[str, Path]:
    """Generate a fresh, run-scoped client CA separate from server TLS."""
    lifetime = validate_lifetime_seconds(lifetime_seconds)
    cert_p = Path(cert_path)
    key_p = Path(key_path)
    if cert_p == key_p:
        raise TrialError("client_ca_cert_and_key_must_differ")
    if cert_p.exists() or key_p.exists():
        raise TrialError("client_ca_refusing_overwrite")
    cert_p.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    key_p.parent.mkdir(parents=True, exist_ok=True, mode=0o700)

    from cryptography import x509
    from cryptography.hazmat.primitives import hashes, serialization
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.x509.oid import NameOID

    now = datetime.now(timezone.utc)
    key = ec.generate_private_key(ec.SECP256R1())
    subject = x509.Name([
        x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Masach tailnet trial (ephemeral)"),
        x509.NameAttribute(NameOID.COMMON_NAME, "Masach Tailnet Trial Ephemeral Client CA"),
    ])
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(subject)
        .public_key(key.public_key())
        .serial_number(secrets.randbits(127) | 1)
        .not_valid_before(now - timedelta(minutes=2))
        .not_valid_after(now + timedelta(seconds=lifetime + 300))
        .add_extension(x509.BasicConstraints(ca=True, path_length=0), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(
            x509.KeyUsage(
                digital_signature=True,
                content_commitment=False,
                key_encipherment=False,
                data_encipherment=False,
                key_agreement=False,
                key_cert_sign=True,
                crl_sign=True,
                encipher_only=False,
                decipher_only=False,
            ),
            critical=True,
        )
        .sign(key, hashes.SHA256())
    )
    cert_pem = cert.public_bytes(serialization.Encoding.PEM)
    key_pem = key.private_bytes(
        serialization.Encoding.PEM,
        serialization.PrivateFormat.PKCS8,
        serialization.NoEncryption(),
    )
    _write_exclusive(cert_p, cert_pem, 0o644)
    try:
        _write_exclusive(key_p, key_pem, 0o600)
    except Exception:
        try:
            cert_p.unlink()
        except OSError:
            pass
        raise
    return {"ca_cert": cert_p, "ca_key": key_p}


def validate_tailscale_server_certificate(
    cert_path: str | os.PathLike[str],
    trial: TrialConfig,
    *,
    now: datetime | None = None,
) -> None:
    """Validate only the public certificate; never reads the private key."""
    p = Path(cert_path)
    st = os.lstat(p)
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise TrialError("server_certificate_not_regular_file")
    if st.st_size > 1024 * 1024:
        raise TrialError("server_certificate_too_large")
    from cryptography import x509

    try:
        cert = x509.load_pem_x509_certificate(p.read_bytes())
    except Exception as exc:
        raise TrialError("server_certificate_invalid_pem") from exc
    current = now or datetime.now(timezone.utc)
    if cert.not_valid_before_utc > current + timedelta(minutes=5):
        raise TrialError("server_certificate_not_yet_valid")
    if cert.not_valid_after_utc < current + timedelta(seconds=trial.lifetime_seconds):
        raise TrialError("server_certificate_expires_before_trial_end")
    try:
        san = cert.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
        dns_names = san.get_values_for_type(x509.DNSName)
    except x509.ExtensionNotFound as exc:
        raise TrialError("server_certificate_missing_san") from exc
    if trial.nuc_host not in dns_names:
        raise TrialError("server_certificate_host_mismatch")
    if any("*" in name for name in dns_names):
        raise TrialError("server_certificate_wildcard_forbidden")


def validate_server_key_file_stat(key_path: str | os.PathLike[str]) -> None:
    """Check key file metadata only (never reads or returns key bytes)."""
    p = Path(key_path)
    st = os.lstat(p)
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
        raise TrialError("server_key_not_regular_file")
    if st.st_size <= 0:
        raise TrialError("server_key_empty")
    if st.st_mode & 0o777 != 0o600:
        os.chmod(p, 0o600)


# ---------------------------------------------------------------------------
# Direct TLS server with approved-peer guard
# ---------------------------------------------------------------------------

def _normalize_remote(remote: Any) -> str | None:
    if not isinstance(remote, str) or not remote:
        return None
    try:
        ip = ipaddress.ip_address(remote)
    except ValueError:
        return None
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    return str(ip)


def normalize_peer_allowlist(
    peers: Iterable[str],
    *,
    allow_loopback_for_tests: bool = False,
) -> frozenset[str]:
    normalized: set[str] = set()
    items = list(peers)
    if not items or len(items) > MAX_APPROVED_PEERS:
        raise TrialError("peer_allowlist_must_be_bounded_nonempty")
    for value in items:
        ip = _parse_canonical_ip(value, "approved_peer")
        if allow_loopback_for_tests and ip.is_loopback:
            normalized.add(str(ip))
            continue
        if ip.is_loopback or ip.is_link_local or ip.is_multicast or ip.is_unspecified:
            raise TrialError("peer_allowlist_forbidden_address_class")
        if not (_is_tailnet_ip(ip) or _is_rfc1918(ip)):
            raise TrialError("peer_must_be_tailnet_or_rfc1918")
        normalized.add(str(ip))
    return frozenset(normalized)


def make_peer_guard_middleware(allowed_peers: frozenset[str]):
    from aiohttp import web

    @web.middleware
    async def guard(request: web.Request, handler):
        remote = _normalize_remote(request.remote)
        if remote is None or remote not in allowed_peers:
            resp = web.json_response(
                {"error": {"code": "peer_not_allowed", "message": "forbidden"}},
                status=403,
            )
            try:
                from hub.web import apply_security_headers

                apply_security_headers(resp)
            except Exception:
                resp.headers.setdefault("Cache-Control", "no-store")
                resp.headers.setdefault("X-Content-Type-Options", "nosniff")
            return resp
        return await handler(request)

    return guard


def _trial_hub_server_class():
    from hub.server import HubServer

    class TrialHubServer(HubServer):
        def __init__(
            self,
            config: Any,
            allowed_peers: Iterable[str],
            *,
            allow_loopback_for_tests: bool = False,
        ) -> None:
            normalized = normalize_peer_allowlist(
                allowed_peers,
                allow_loopback_for_tests=allow_loopback_for_tests,
            )
            super().__init__(config)
            self.allowed_peer_addresses = normalized
            self.network_app.middlewares.insert(
                0, make_peer_guard_middleware(normalized)
            )

    return TrialHubServer


def make_trial_hub_server(
    config: Any,
    allowed_peers: Iterable[str],
    *,
    allow_loopback_for_tests: bool = False,
):
    server_cls = _trial_hub_server_class()
    return server_cls(
        config,
        allowed_peers,
        allow_loopback_for_tests=allow_loopback_for_tests,
    )


async def serve_until_stop(
    server: Any,
    lifetime_seconds: float,
    *,
    stop_event: asyncio.Event | None = None,
) -> None:
    if not isinstance(lifetime_seconds, (int, float)) or isinstance(lifetime_seconds, bool):
        raise TrialError("lifetime_invalid")
    if lifetime_seconds <= 0:
        raise TrialError("lifetime_invalid")
    stop = stop_event or asyncio.Event()
    loop = asyncio.get_running_loop()
    timer = loop.call_later(float(lifetime_seconds), stop.set)
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop.set)
        except (NotImplementedError, RuntimeError):
            pass
    try:
        await server.start()
        await stop.wait()
    finally:
        timer.cancel()
        await server.stop()


# ---------------------------------------------------------------------------
# Process / runtime root / cleanup helpers
# ---------------------------------------------------------------------------

def ensure_runtime_root(path: str | os.PathLike[str]) -> Path:
    root = Path(path)
    if not root.is_absolute():
        raise TrialError("runtime_root_must_be_absolute")
    if root == Path("/"):
        raise TrialError("runtime_root_refuses_filesystem_root")
    try:
        st = os.lstat(root)
    except FileNotFoundError:
        root.mkdir(parents=True, mode=0o700)
        st = os.lstat(root)
    except OSError as exc:
        raise TrialError("runtime_root_unreadable") from exc
    if stat.S_ISLNK(st.st_mode) or not stat.S_ISDIR(st.st_mode):
        raise TrialError("runtime_root_must_be_real_directory")
    if st.st_uid != os.getuid():
        raise TrialError("runtime_root_owner_mismatch")
    if st.st_mode & 0o077:
        os.chmod(root, 0o700)
    return root


def _read_proc_stat_parts(pid: int) -> list[str] | None:
    try:
        raw = Path(f"/proc/{pid}/stat").read_text(encoding="ascii", errors="replace")
    except OSError:
        return None
    close = raw.rfind(")")
    if close < 0:
        return None
    tail = raw[close + 2 :].split()
    if len(tail) < 20:
        return None
    return tail


def read_process_start_time(pid: int) -> str | None:
    parts = _read_proc_stat_parts(pid)
    if parts is None:
        return None
    return parts[19]


def process_matches_recorded_trial(pid: int, expected_start_time: str) -> bool:
    if type(pid) is not int or pid <= 1:
        return False
    start_time = read_process_start_time(pid)
    if start_time is None or start_time != expected_start_time:
        return False
    try:
        raw = Path(f"/proc/{pid}/cmdline").read_bytes()
    except OSError:
        return False
    args = [part.decode("utf-8", errors="replace") for part in raw.split(b"\x00") if part]
    has_script = any(arg.endswith("tailnet_trial.py") for arg in args)
    has_start = "start" in args
    return has_script and has_start


def _safe_remove_run_dir(
    runtime_root: Path,
    run_dir: Path,
    run_id: str,
) -> bool:
    if not run_dir.is_absolute():
        raise TrialError("run_dir_must_be_absolute")
    if run_dir.name != f"run-{run_id}":
        raise TrialError("run_dir_name_must_match_run_id")
    try:
        root_lstat = os.lstat(runtime_root)
        if stat.S_ISLNK(root_lstat.st_mode) or not stat.S_ISDIR(root_lstat.st_mode):
            raise TrialError("runtime_root_not_real_directory")
    except FileNotFoundError:
        return False
    root_resolved = runtime_root.resolve(strict=True)
    if run_dir.parent.resolve(strict=False) != root_resolved:
        raise TrialError("run_dir_outside_runtime_root")
    try:
        rd_lstat = os.lstat(run_dir)
    except FileNotFoundError:
        return False
    if stat.S_ISLNK(rd_lstat.st_mode) or not stat.S_ISDIR(rd_lstat.st_mode):
        raise TrialError("run_dir_refuses_symlink_or_non_directory")
    marker = run_dir / RUN_MARKER_NAME
    try:
        marker_lstat = os.lstat(marker)
    except OSError as exc:
        raise TrialError("run_marker_missing") from exc
    if stat.S_ISLNK(marker_lstat.st_mode) or not stat.S_ISREG(marker_lstat.st_mode):
        raise TrialError("run_marker_not_regular")
    if marker_lstat.st_size > 128:
        raise TrialError("run_marker_invalid")
    if marker.read_text(encoding="ascii", errors="strict").strip() != run_id:
        raise TrialError("run_marker_mismatch")
    shutil.rmtree(run_dir)
    return True


def _state_path_for(runtime_root: Path, state_file: str | os.PathLike[str] | None) -> Path:
    if state_file is None:
        return runtime_root / "active-run.json"
    p = Path(state_file)
    if not p.is_absolute():
        p = runtime_root / p
    return p


def _write_state_exclusive(path: Path, state: dict[str, Any]) -> None:
    data = json.dumps(state, ensure_ascii=False, indent=2, sort_keys=True).encode("utf-8") + b"\n"
    _write_exclusive(path, data, 0o600)


def validate_state_dict(raw: Any) -> dict[str, Any]:
    _require_exact_keys(raw, REQUIRED_STATE_KEYS, "state")
    if raw["schema"] != STATE_SCHEMA:
        raise TrialError("state_schema_mismatch")
    run_id = raw["run_id"]
    if type(run_id) is not str or not RUN_ID_RE.fullmatch(run_id):
        raise TrialError("state_run_id_invalid")
    pid = raw["pid"]
    if type(pid) is not int or pid <= 1:
        raise TrialError("state_pid_invalid")
    start_time = raw["pid_start_time"]
    if type(start_time) is not str or not start_time.isdigit():
        raise TrialError("state_pid_start_time_invalid")
    run_dir = raw["run_dir"]
    if type(run_dir) is not str or not Path(run_dir).is_absolute():
        raise TrialError("state_run_dir_invalid")
    validate_lifetime_seconds(raw["lifetime_seconds"])
    if type(raw["expires_at"]) is not str or not raw["expires_at"]:
        raise TrialError("state_expires_at_invalid")
    return raw


def cleanup_recorded_run(
    runtime_root: str | os.PathLike[str],
    *,
    state_file: str | os.PathLike[str] | None = None,
    kill_timeout: float = 5.0,
) -> dict[str, Any]:
    root = Path(runtime_root)
    if not root.is_absolute():
        raise TrialError("runtime_root_must_be_absolute")
    state_path = _state_path_for(root, state_file)
    if not state_path.exists():
        return {
            "schema": "masach-tailnet-trial-cleanup/v1",
            "cleaned": False,
            "reason": "no_active_run",
        }
    raw = _load_strict_json(state_path, MAX_STATE_BYTES)
    state = validate_state_dict(raw)
    run_id = state["run_id"]
    run_dir = Path(state["run_dir"])
    killed = False
    stale_pid_skipped = False
    pid = state["pid"]
    if process_matches_recorded_trial(pid, state["pid_start_time"]):
        try:
            os.kill(pid, signal.SIGTERM)
            killed = True
        except ProcessLookupError:
            killed = False
        except PermissionError as exc:
            raise TrialError("cleanup_permission_denied") from exc
        deadline = time.monotonic() + max(0.1, float(kill_timeout))
        while time.monotonic() < deadline:
            if not process_matches_recorded_trial(pid, state["pid_start_time"]):
                break
            time.sleep(0.05)
        if process_matches_recorded_trial(pid, state["pid_start_time"]):
            try:
                os.kill(pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            time.sleep(0.05)
    else:
        stale_pid_skipped = True

    removed_dir = _safe_remove_run_dir(root, run_dir, run_id)
    try:
        st = os.lstat(state_path)
        if stat.S_ISLNK(st.st_mode) or not stat.S_ISREG(st.st_mode):
            raise TrialError("state_file_refuses_symlink_or_non_regular")
        state_path.unlink()
    except FileNotFoundError:
        pass
    return {
        "schema": "masach-tailnet-trial-cleanup/v1",
        "cleaned": True,
        "run_id": run_id,
        "process_terminated": killed,
        "stale_pid_skipped": stale_pid_skipped,
        "runtime_dir_removed": removed_dir,
    }


# ---------------------------------------------------------------------------
# Read-only Tailscale invocation and live start (never called by tests)
# ---------------------------------------------------------------------------

def _run_json_command(argv: list[str], *, timeout: float = 15.0) -> Any:
    try:
        result = subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=timeout,
            check=False,
        )
    except Exception as exc:
        raise TrialError("tailscale_read_only_command_failed") from exc
    if result.returncode != 0:
        raise TrialError("tailscale_read_only_command_rejected")
    if len(result.stdout) > MAX_STATUS_JSON_BYTES:
        raise TrialError("tailscale_status_too_large")
    try:
        text = result.stdout.decode("utf-8")
        return json.loads(
            text if text.strip() else "{}",
            object_pairs_hook=_no_duplicate_pairs,
            parse_constant=_reject_constant,
        )
    except TrialError:
        raise
    except Exception as exc:
        raise TrialError("tailscale_status_invalid_json") from exc


def inspect_tailscale_live() -> tuple[Any | None, Any | None, list[str]]:
    blockers: list[str] = []
    status: Any | None = None
    serve: Any | None = None
    try:
        status = _run_json_command(["tailscale", "status", "--json"])
    except TrialError as exc:
        blockers.append(f"tailscale_status_command_failed:{exc}")
    try:
        serve = _run_json_command(["tailscale", "serve", "status", "--json"])
    except TrialError as exc:
        blockers.append(f"tailscale_serve_status_command_failed:{exc}")
    return status, serve, blockers


def _issue_tailscale_cert(trial: TrialConfig, runtime_dir: Path) -> None:
    argv = tailscale_cert_argv(trial, runtime_dir)
    try:
        result = subprocess.run(
            argv,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=90,
            check=False,
        )
    except Exception as exc:
        raise TrialError("tailscale_cert_command_failed") from exc
    if result.returncode != 0:
        raise TrialError("tailscale_cert_command_rejected")


def start_trial(
    trial: TrialConfig,
    *,
    runtime_root: str | os.PathLike[str] | None = None,
    state_file: str | os.PathLike[str] | None = None,
    allow_disjoint_funnel: bool = False,
    repo_root: str | os.PathLike[str] = REPO_ROOT,
) -> int:
    root = ensure_runtime_root(
        runtime_root if runtime_root is not None else default_runtime_root()
    )
    state_path = _state_path_for(root, state_file)
    if state_path.exists():
        try:
            existing = validate_state_dict(_load_strict_json(state_path, MAX_STATE_BYTES))
            if process_matches_recorded_trial(existing["pid"], existing["pid_start_time"]):
                raise TrialError("already_running_run_cleanup_first")
            raise TrialError("stale_state_requires_explicit_cleanup")
        except TrialError:
            raise

    status, serve, command_blockers = inspect_tailscale_live()
    preflight = evaluate_preflight(
        trial,
        tailscale_status=status,
        serve_status=serve,
        tailscale_status_checked=status is not None,
        serve_status_checked=serve is not None,
        allow_disjoint_funnel=allow_disjoint_funnel,
        runtime_root=root,
        repo_root=repo_root,
    )
    blockers = command_blockers + preflight["blockers"]
    if blockers:
        raise TrialError("preflight_blocked:" + ",".join(dict.fromkeys(blockers)))

    run_id = secrets.token_hex(8)
    run_dir = root / f"run-{run_id}"
    run_dir.mkdir(mode=0o700)
    marker = run_dir / RUN_MARKER_NAME
    _write_exclusive(marker, (run_id + "\n").encode("ascii"), 0o600)
    paths = runtime_artifact_paths(run_dir)
    paths["pki_dir"].mkdir(mode=0o700, parents=True, exist_ok=True)
    state_written = False
    try:
        generate_ephemeral_client_ca(
            paths["client_ca_cert"],
            paths["client_ca_key"],
            lifetime_seconds=trial.lifetime_seconds,
        )
        _issue_tailscale_cert(trial, run_dir)
        validate_tailscale_server_certificate(paths["server_cert"], trial)
        validate_server_key_file_stat(paths["server_key"])

        hub_config_dict = build_hub_config_dict(trial, run_dir, repo_root=repo_root)
        validate_generated_hub_config(
            hub_config_dict, trial, run_dir, repo_root=repo_root
        )
        config_bytes = (
            json.dumps(hub_config_dict, ensure_ascii=False, indent=2, sort_keys=True)
            .encode("utf-8")
            + b"\n"
        )
        _write_exclusive(paths["hub_config"], config_bytes, 0o600)

        from hub.config import load_config

        loaded_config = load_config(paths["hub_config"])
        if not loaded_config.mirroring_trial_enabled:
            raise TrialError("mirroring_trial_not_enabled")
        if loaded_config.bind_hosts != (trial.tailnet_ip, trial.lan_ip):
            raise TrialError("bind_hosts_mismatch")
        if loaded_config.bind_port != APPROVED_PORT:
            raise TrialError("bind_port_mismatch")

        start_time = read_process_start_time(os.getpid())
        if start_time is None:
            raise TrialError("cannot_read_process_start_time")
        expires_at = (
            datetime.now(timezone.utc) + timedelta(seconds=trial.lifetime_seconds)
        ).isoformat(timespec="seconds").replace("+00:00", "Z")
        state = {
            "schema": STATE_SCHEMA,
            "run_id": run_id,
            "pid": os.getpid(),
            "pid_start_time": start_time,
            "run_dir": str(run_dir),
            "lifetime_seconds": trial.lifetime_seconds,
            "expires_at": expires_at,
        }
        _write_state_exclusive(state_path, state)
        state_written = True

        server = make_trial_hub_server(
            loaded_config,
            [peer.address for peer in trial.approved_peers],
            allow_loopback_for_tests=False,
        )

        async def runner() -> None:
            stop = asyncio.Event()
            loop = asyncio.get_running_loop()
            timer = loop.call_later(trial.lifetime_seconds, stop.set)
            for sig in (signal.SIGINT, signal.SIGTERM):
                try:
                    loop.add_signal_handler(sig, stop.set)
                except (NotImplementedError, RuntimeError):
                    pass
            try:
                await server.start()
                print(
                    json.dumps(
                        {
                            "event": "trial_started",
                            "public_origin": hub_config_dict["public_origin"],
                            "bind_hosts": hub_config_dict["bind_hosts"],
                            "bind_port": APPROVED_PORT,
                            "lifetime_seconds": trial.lifetime_seconds,
                            "expires_at": expires_at,
                            "client_ca": "ephemeral_separate",
                        },
                        ensure_ascii=False,
                    ),
                    flush=True,
                )
                await stop.wait()
            finally:
                timer.cancel()
                await server.stop()
                print(json.dumps({"event": "trial_stopped"}), flush=True)

        asyncio.run(runner())
        return 0
    finally:
        # Remove only this run's marked directory and our own state file.
        try:
            _safe_remove_run_dir(root, run_dir, run_id)
        finally:
            if state_written:
                try:
                    st = os.lstat(state_path)
                    if stat.S_ISREG(st.st_mode) and not stat.S_ISLNK(st.st_mode):
                        state_path.unlink()
                except OSError:
                    pass


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def _print_json(obj: Any) -> None:
    print(json.dumps(obj, ensure_ascii=False, indent=2, sort_keys=True))


def _load_fixture(path: str, name: str) -> tuple[Any | None, list[str]]:
    try:
        return _load_strict_json(path, MAX_STATUS_JSON_BYTES), []
    except TrialError as exc:
        return None, [f"{name}_fixture_invalid:{exc}"]


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="tailnet_trial.py",
        description="Masach mirroring 3.0 tailnet trial dry-run/preflight helper",
    )
    sub = parser.add_subparsers(dest="command", required=True)
    pf = sub.add_parser("preflight", help="read-only dry-run preflight")
    pf.add_argument("--config", required=True)
    pf.add_argument("--tailscale-status-json")
    pf.add_argument("--serve-status-json")
    pf.add_argument("--live", action="store_true", help="run read-only tailscale status/serve commands")
    pf.add_argument(
        "--allow-disjoint-existing-funnel",
        action="store_true",
        help="explicitly accept only the fixed unrelated existing Funnel mapping (strict default otherwise)",
    )
    pf.add_argument("--runtime-root")
    st = sub.add_parser("start", help="explicit temporary trial start (bounded lifetime)")
    st.add_argument("--config", required=True)
    st.add_argument("--confirm-live-start", action="store_true")
    st.add_argument(
        "--allow-disjoint-existing-funnel",
        action="store_true",
        help="explicitly accept only the fixed unrelated existing Funnel mapping (strict default otherwise)",
    )
    st.add_argument("--runtime-root")
    st.add_argument("--state-file")
    cl = sub.add_parser("cleanup", help="cleanup only the recorded temporary trial")
    cl.add_argument("--runtime-root")
    cl.add_argument("--state-file")
    return parser


def _cli_preflight(args: argparse.Namespace) -> int:
    if args.live and (args.tailscale_status_json or args.serve_status_json):
        _print_json({
            "schema": PREFLIGHT_SCHEMA,
            "dry_run": True,
            "ok": False,
            "blockers": ["live_flag_cannot_combine_with_fixture_paths"],
            "warnings": [],
            "plan": None,
        })
        return 2
    try:
        trial = load_trial_config(args.config)
    except TrialError as exc:
        _print_json({
            "schema": PREFLIGHT_SCHEMA,
            "dry_run": True,
            "ok": False,
            "blockers": [f"invalid_config:{exc}"],
            "warnings": [],
            "plan": None,
        })
        return 2

    extra_blockers: list[str] = []
    status_checked = False
    serve_checked = False
    tailscale_status: Any | None = None
    serve_status: Any | None = None

    if args.live:
        tailscale_status, serve_status, command_blockers = inspect_tailscale_live()
        extra_blockers.extend(command_blockers)
        status_checked = tailscale_status is not None
        serve_checked = serve_status is not None
    else:
        if args.tailscale_status_json:
            tailscale_status, errs = _load_fixture(
                args.tailscale_status_json, "tailscale_status"
            )
            extra_blockers.extend(errs)
            status_checked = not errs
        if args.serve_status_json:
            serve_status, errs = _load_fixture(args.serve_status_json, "serve_status")
            extra_blockers.extend(errs)
            serve_checked = not errs

    try:
        result = evaluate_preflight(
            trial,
            tailscale_status=tailscale_status,
            serve_status=serve_status,
            tailscale_status_checked=status_checked,
            serve_status_checked=serve_checked,
            allow_disjoint_funnel=args.allow_disjoint_existing_funnel,
            runtime_root=args.runtime_root,
        )
    except TrialError as exc:
        result = {
            "schema": PREFLIGHT_SCHEMA,
            "dry_run": True,
            "ok": False,
            "blockers": [f"preflight_invalid:{exc}"],
            "warnings": [],
            "plan": None,
        }
    if extra_blockers:
        result["blockers"] = list(dict.fromkeys(extra_blockers + result["blockers"]))
        result["ok"] = False
    result["ok"] = result["ok"] and not result["blockers"]
    _print_json(result)
    if result["ok"]:
        return 0
    return 1


def _cli_start(args: argparse.Namespace) -> int:
    if not args.confirm_live_start:
        _print_json({
            "started": False,
            "reason": "explicit_confirmation_required",
            "hint": "run preflight.sh first; start requires --confirm-live-start",
            "live_side_effects_performed": False,
        })
        return 2
    try:
        trial = load_trial_config(args.config)
        return start_trial(
            trial,
            runtime_root=args.runtime_root,
            state_file=args.state_file,
            allow_disjoint_funnel=args.allow_disjoint_existing_funnel,
        )
    except TrialError as exc:
        _print_json({
            "started": False,
            "error": str(exc),
            "live_side_effects_performed": False,
        })
        return 1


def _cli_cleanup(args: argparse.Namespace) -> int:
    try:
        root = args.runtime_root
        if root is None:
            root = default_runtime_root()
        result = cleanup_recorded_run(root, state_file=args.state_file)
        _print_json(result)
        return 0
    except TrialError as exc:
        _print_json({
            "schema": "masach-tailnet-trial-cleanup/v1",
            "cleaned": False,
            "error": str(exc),
        })
        return 1


def main(argv: list[str] | None = None) -> int:
    parser = _build_parser()
    args = parser.parse_args(argv)
    if args.command == "preflight":
        return _cli_preflight(args)
    if args.command == "start":
        return _cli_start(args)
    if args.command == "cleanup":
        return _cli_cleanup(args)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
