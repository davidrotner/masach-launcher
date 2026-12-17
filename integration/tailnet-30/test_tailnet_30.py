"""Overnight loopback integration for the real tailnet trial helper.

Exercises the actual `scripts/mirroring-trial/tailnet/tailnet_trial.py`
validated config/artifacts/guard/server helpers with the real Python hub
(SQLite, console Unix socket, pairing/enrollment, mTLS, mirroring routes) and
the actual unmodified Safari sender JS API through Node.

Safety boundary:
  * synthetic `*.ts.net` hostname and ephemeral synthetic certificates only;
  * listener is an isolated ephemeral IPv4/IPv6 loopback socket, never a
    tailnet/LAN/wildcard bind and never a real Tailscale command;
  * test-only address mapping maps the synthetic phone/TV/unapproved peers to
    distinct loopback source addresses (`127.0.0.2`, `127.0.0.3`,
    `127.0.0.4`, `::1`); production allowlist validation is separately
    asserted to still reject loopback addresses;
  * no devices/ADB, browser, JVM, services, real credentials, commits,
    delegation, or external networking.
"""
from __future__ import annotations

import asyncio
import copy
import json
import logging
import os
import secrets
import shutil
import socket
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
TOOL_DIR = REPO_ROOT / "scripts" / "mirroring-trial" / "tailnet"
for entry in (REPO_ROOT, TOOL_DIR):
    if str(entry) not in sys.path:
        sys.path.insert(0, str(entry))

import aiohttp  # noqa: E402
from aiohttp.abc import AbstractResolver  # noqa: E402
from cryptography.hazmat.primitives import serialization  # noqa: E402

import tailnet_trial as tt  # noqa: E402
from hub.config import load_config  # noqa: E402
from hub.crypto import pairing_transcript  # noqa: E402
from hub.mirroring import (  # noqa: E402
    MIRRORING_PROTOCOL_VERSION,
    SessionState,
    WireProbe,
    decode_decision,
    decode_error,
    encode_probe,
)
from hub.mirroring.trial import _TRIAL_APP_KEY  # noqa: E402
from hub.tests.support import gen_key_jwk, sign_proof  # noqa: E402
from hub.tls_dev import generate_test_pki  # noqa: E402
from hub.web import COOKIE_NAME  # noqa: E402

SYNTHETIC_HOST = "nuc-overnight.tail12345.ts.net"
PUBLIC_ORIGIN = f"https://{SYNTHETIC_HOST}:8454"
EXPECTED_HOST = f"{SYNTHETIC_HOST}:8454"

TAILNET_NUC_IP = "100.100.1.2"
LAN_NUC_IP = "192.168.1.20"
PHONE_TAILNET_IP = "100.100.1.3"
TV_LAN_IP = "192.168.1.50"

# Test-only address mapping: synthetic peer address -> loopback source address.
PHONE_LOCAL = "127.0.0.2"
TV_LOCAL = "127.0.0.3"
WRONG_LOCAL = "127.0.0.4"
SERVER_LOCAL = "127.0.0.1"

DRIVER = HERE / "sender_driver.mjs"
TAILNET_SCRIPT = TOOL_DIR / "tailnet_trial.py"

APPROVAL_BODY = {
    "protocolVersion": MIRRORING_PROTOCOL_VERSION,
    "physicalRemoteConfirmed": True,
    "approvalChannel": "physical_remote_local_modal",
}


def temp_root_parent() -> str | None:
    preferred = Path("/tmp/opencode")
    return str(preferred) if preferred.is_dir() else None


def base_trial_dict(**overrides: Any) -> dict[str, Any]:
    raw: dict[str, Any] = {
        "schema": tt.TRIAL_SCHEMA,
        "explicit_opt_in": True,
        "nuc_host": SYNTHETIC_HOST,
        "bind_port": 8454,
        "tailnet_ip": TAILNET_NUC_IP,
        "lan_ip": LAN_NUC_IP,
        "approved_peers": [
            {"label": "iphone", "address": PHONE_TAILNET_IP, "network": "tailnet"},
            {"label": "tv", "address": TV_LAN_IP, "network": "lan"},
        ],
        "lifetime_seconds": 900,
    }
    raw.update(overrides)
    return raw


def valid_status(trial: tt.TrialConfig) -> dict[str, Any]:
    return {
        "BackendState": "Running",
        "Self": {
            "DNSName": trial.nuc_host + ".",
            "TailscaleIPs": [trial.tailnet_ip],
            "Online": True,
            "PublicKey": "synthetic-status-key-do-not-echo",
        },
        "Peer": {
            "nodekey:synthetic-iphone": {
                "DNSName": "iphone.tail12345.ts.net.",
                "TailscaleIPs": [
                    peer.address for peer in trial.approved_peers if peer.network == "tailnet"
                ],
                "PublicKey": "synthetic-peer-key-do-not-echo",
            }
        },
    }


def free_port(host: str = SERVER_LOCAL, family: int = socket.AF_INET) -> int:
    sock = socket.socket(family, socket.SOCK_STREAM)
    sock.bind((host, 0))
    port = int(sock.getsockname()[1])
    sock.close()
    return port


def free_dual_port() -> int:
    for _ in range(50):
        s6 = socket.socket(socket.AF_INET6, socket.SOCK_STREAM)
        s4 = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            s6.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s4.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            s6.bind(("::1", 0))
            port = int(s6.getsockname()[1])
            s4.bind(("127.0.0.1", port))
            return port
        except OSError:
            continue
        finally:
            s6.close()
            s4.close()
    raise RuntimeError("could not find a loopback port free on both IPv4 and IPv6")


class SyntheticLoopbackResolver(AbstractResolver):
    """Test-only DNS mapping for the synthetic ts.net hostname to loopback."""

    def __init__(self, mapping: dict[str, str]) -> None:
        self._mapping = dict(mapping)

    async def resolve(
        self,
        host: str,
        port: int = 0,
        family: int = socket.AF_INET,
    ) -> list[dict[str, Any]]:
        target = self._mapping.get(host)
        if target is None:
            raise OSError(f"unmapped synthetic host: {host}")
        resolved_family = socket.AF_INET6 if ":" in target else socket.AF_INET
        return [
            {
                "hostname": host,
                "host": target,
                "port": port,
                "family": resolved_family,
                "proto": socket.IPPROTO_TCP,
                "flags": socket.AI_NUMERICHOST,
            }
        ]

    async def close(self) -> None:
        return None


class PeerClient:
    """One fake phone/TV/unapproved loopback peer with test-only mapping."""

    def __init__(
        self,
        *,
        source_address: str,
        server_port: int,
        ssl_ctx: ssl.SSLContext,
        target_address: str = SERVER_LOCAL,
        family: int = socket.AF_INET,
    ) -> None:
        self.source_address = source_address
        self.base_url = f"https://{SYNTHETIC_HOST}:{server_port}"
        connector = aiohttp.TCPConnector(
            ssl=ssl_ctx,
            resolver=SyntheticLoopbackResolver({SYNTHETIC_HOST: target_address}),
            local_addr=(source_address, 0),
            family=family,
            use_dns_cache=False,
        )
        self.session = aiohttp.ClientSession(
            cookie_jar=aiohttp.DummyCookieJar(), connector=connector
        )

    async def close(self) -> None:
        await self.session.close()

    async def request(
        self,
        method: str,
        path: str,
        *,
        cookie: str | None = None,
        csrf: str | None = None,
        json_body: Any | None = None,
        raw_data: bytes | None = None,
        content_type: str | None = None,
        headers: dict[str, str] | None = None,
        origin: str | None = None,
        host: str | None = None,
    ) -> tuple[int, Any, Any, list[str]]:
        hdrs = dict(headers or {})
        hdrs["Host"] = EXPECTED_HOST if host is None else host
        if cookie is not None:
            hdrs["Cookie"] = f"{COOKIE_NAME}={cookie}"
        if origin is not None:
            hdrs["Origin"] = origin
        if csrf is not None:
            hdrs["X-Masach-CSRF"] = csrf
        kwargs: dict[str, Any] = {"headers": hdrs}
        if raw_data is not None:
            kwargs["data"] = raw_data
            if content_type:
                kwargs["headers"]["Content-Type"] = content_type
        elif json_body is not None:
            kwargs["json"] = json_body
        async with self.session.request(
            method, self.base_url + path, **kwargs
        ) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return (
                resp.status,
                body,
                resp.headers.copy(),
                resp.headers.getall("Set-Cookie", []),
            )


class ConsoleClient:
    def __init__(self, socket_path: Path, token_path: Path) -> None:
        self.token = token_path.read_text(encoding="utf-8").strip()
        self.session = aiohttp.ClientSession(
            connector=aiohttp.UnixConnector(path=str(socket_path))
        )

    async def close(self) -> None:
        await self.session.close()

    async def request(
        self, method: str, path: str, *, json_body: Any | None = None
    ) -> tuple[int, Any, Any]:
        headers = {"X-Masach-Console-Session": self.token}
        kwargs: dict[str, Any] = {"headers": headers}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.session.request(
            method, "http://localhost" + path, **kwargs
        ) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body, resp.headers.copy()


class NodeSenderDriver:
    """Runs a Node process executing the real unmodified Safari sender API."""

    def __init__(
        self,
        *,
        cookie: str,
        connect_port: int,
        local_address: str,
        ca_cert_path: Path,
        connect_host: str = SERVER_LOCAL,
        connect_family: int = 4,
    ) -> None:
        self.cookie = cookie
        self.connect_port = connect_port
        self.local_address = local_address
        self.ca_cert_path = ca_cert_path
        self.connect_host = connect_host
        self.connect_family = connect_family
        self.proc: asyncio.subprocess.Process | None = None

    async def start(self) -> None:
        node = shutil.which("node")
        if not node:
            raise unittest.SkipTest("node is required for actual sender JS API integration")
        self.proc = await asyncio.create_subprocess_exec(
            node,
            str(DRIVER),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"),
        )
        result = await self.call("init")
        if result.get("ready") is not True:
            raise AssertionError("node sender driver initialization failed")

    async def raw(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        assert self.proc is not None and self.proc.stdin is not None
        assert self.proc.stdout is not None
        init_fields = {
            "base": PUBLIC_ORIGIN,
            "cookie": self.cookie,
            "connectHost": self.connect_host,
            "connectPort": self.connect_port,
            "connectFamily": self.connect_family,
            "localAddress": self.local_address,
            "caCertPath": str(self.ca_cert_path),
        }
        payload = json.dumps(
            {"cmd": cmd, **init_fields, **kwargs},
            ensure_ascii=False,
            separators=(",", ":"),
        ).encode("utf-8") + b"\n"
        self.proc.stdin.write(payload)
        await self.proc.stdin.drain()
        line = await asyncio.wait_for(self.proc.stdout.readline(), timeout=10)
        if not line:
            stderr = b""
            if self.proc.stderr is not None:
                stderr = await self.proc.stderr.read()
            raise AssertionError(
                f"node sender driver closed: {stderr.decode('utf-8', 'replace')}"
            )
        return json.loads(line.decode("utf-8"))

    async def call(self, cmd: str, **kwargs: Any) -> Any:
        reply = await self.raw(cmd, **kwargs)
        if not reply.get("ok"):
            raise AssertionError(f"node sender {cmd} failed: {reply.get('error')}")
        return reply["result"]

    async def expect_error(self, cmd: str, **kwargs: Any) -> dict[str, Any]:
        reply = await self.raw(cmd, **kwargs)
        if reply.get("ok"):
            raise AssertionError(f"node sender {cmd} unexpectedly succeeded")
        return reply["error"]

    async def close(self) -> None:
        proc = self.proc
        self.proc = None
        if proc is None:
            return
        try:
            if proc.stdin is not None:
                proc.stdin.close()
                await proc.stdin.wait_closed()
        except Exception:
            pass
        try:
            await asyncio.wait_for(proc.wait(), timeout=5)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
            try:
                await asyncio.wait_for(proc.wait(), timeout=2)
            except Exception:
                pass


class TrialRun:
    def __init__(
        self,
        *,
        runtime_root: Path,
        run_id: str,
        run_dir: Path,
        paths: dict[str, Path],
        trial: tt.TrialConfig,
        config: Any,
        server: Any,
        server_trust_ca: Path,
    ) -> None:
        self.runtime_root = runtime_root
        self.run_id = run_id
        self.run_dir = run_dir
        self.paths = paths
        self.trial = trial
        self.config = config
        self.server = server
        self.server_trust_ca = server_trust_ca
        self._stop_event: asyncio.Event | None = None
        self._task: asyncio.Task[None] | None = None

    @property
    def port(self) -> int:
        return int(self.config.bind_port)

    async def start(self) -> None:
        self._stop_event = asyncio.Event()
        self._task = asyncio.create_task(
            tt.serve_until_stop(
                self.server, self.trial.lifetime_seconds, stop_event=self._stop_event
            )
        )
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline:
            if self._task.done():
                await self._task
                raise AssertionError("trial server stopped before binding")
            if self.server.bound_tcp_addresses():
                return
            await asyncio.sleep(0.01)
        raise AssertionError("trial server did not bind in time")

    async def stop(self) -> None:
        if self._stop_event is not None:
            self._stop_event.set()
        if self._task is not None:
            await asyncio.wait_for(self._task, timeout=5.0)
        self._task = None
        self._stop_event = None


async def start_trial_run(
    runtime_root: Path,
    *,
    trial_raw: dict[str, Any],
    bind_hosts: list[str],
    bind_port: int,
    allowed_loopback_peers: list[str],
    allow_loopback_for_tests: bool = True,
) -> TrialRun:
    trial = tt.validate_trial_config_dict(trial_raw)
    root = tt.ensure_runtime_root(runtime_root)
    run_id = secrets.token_hex(8)
    run_dir = root / f"run-{run_id}"
    run_dir.mkdir(mode=0o700)
    marker = run_dir / tt.RUN_MARKER_NAME
    marker.write_text(run_id + "\n", encoding="ascii")
    os.chmod(marker, 0o600)
    paths = tt.runtime_artifact_paths(run_dir)
    paths["pki_dir"].mkdir(mode=0o700, parents=True, exist_ok=True)

    server_ip = bind_hosts[0] if ":" in bind_hosts[0] else "127.0.0.1"
    synthetic_pki = generate_test_pki(
        run_dir / "synthetic-server-pki", hostname=trial.nuc_host, ip=server_ip
    )
    shutil.copyfile(synthetic_pki["server_cert"], paths["server_cert"])
    os.chmod(paths["server_cert"], 0o644)
    shutil.copyfile(synthetic_pki["server_key"], paths["server_key"])
    os.chmod(paths["server_key"], 0o600)
    tt.validate_tailscale_server_certificate(paths["server_cert"], trial)
    tt.validate_server_key_file_stat(paths["server_key"])
    tt.generate_ephemeral_client_ca(
        paths["client_ca_cert"],
        paths["client_ca_key"],
        lifetime_seconds=trial.lifetime_seconds,
    )

    production_config = tt.build_hub_config_dict(trial, run_dir)
    tt.validate_generated_hub_config(production_config, trial, run_dir)
    config_bytes = (
        json.dumps(production_config, ensure_ascii=False, indent=2, sort_keys=True).encode(
            "utf-8"
        )
        + b"\n"
    )
    tt._write_exclusive(paths["hub_config"], config_bytes, 0o600)

    # Test-only loopback/ephemeral bind remap; public_origin/Host/Origin and
    # every generated production artifact path/value stay untouched.
    test_config_dict = copy.deepcopy(production_config)
    test_config_dict["bind_hosts"] = list(bind_hosts)
    test_config_dict["bind_port"] = bind_port
    test_config_path = run_dir / "test_hub_config.json"
    test_config_path.write_text(
        json.dumps(test_config_dict, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    os.chmod(test_config_path, 0o600)
    config = load_config(test_config_path)
    assert config.public_origin == production_config["public_origin"]
    assert config.expected_host == EXPECTED_HOST
    assert config.bind_hosts == tuple(bind_hosts)
    assert config.bind_port == bind_port
    assert config.mirroring_trial_enabled is True
    assert Path(config.tls_cert) == paths["server_cert"]
    assert Path(config.tls_key) == paths["server_key"]
    assert Path(config.client_ca_cert) == paths["client_ca_cert"]
    assert Path(config.client_ca_key) == paths["client_ca_key"]
    assert Path(config.effective_console_socket) == paths["console_socket"]

    server = tt.make_trial_hub_server(
        config,
        allowed_loopback_peers,
        allow_loopback_for_tests=allow_loopback_for_tests,
    )
    run = TrialRun(
        runtime_root=root,
        run_id=run_id,
        run_dir=run_dir,
        paths=paths,
        trial=trial,
        config=config,
        server=server,
        server_trust_ca=synthetic_pki["ca_cert"],
    )
    await run.start()
    return run


def cleanup_via_cli(run: TrialRun) -> dict[str, Any]:
    state = {
        "schema": tt.STATE_SCHEMA,
        "run_id": run.run_id,
        "pid": 99999999,
        "pid_start_time": "1",
        "run_dir": str(run.run_dir),
        "lifetime_seconds": run.trial.lifetime_seconds,
        "expires_at": (datetime.now(timezone.utc) + timedelta(seconds=900))
        .isoformat(timespec="seconds")
        .replace("+00:00", "Z"),
    }
    tt.validate_state_dict(state)
    state_path = run.runtime_root / "active-run.json"
    state_path.write_text(
        json.dumps(state, ensure_ascii=False, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    os.chmod(state_path, 0o600)
    result = subprocess.run(
        [
            sys.executable,
            str(TAILNET_SCRIPT),
            "cleanup",
            "--runtime-root",
            str(run.runtime_root),
        ],
        capture_output=True,
        text=True,
        env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"),
        timeout=15,
    )
    if result.returncode != 0:
        raise AssertionError(result.stderr + result.stdout)
    body = json.loads(result.stdout)
    if not (
        body.get("cleaned") is True
        and body.get("runtime_dir_removed") is True
        and body.get("stale_pid_skipped") is True
    ):
        raise AssertionError(f"unexpected cleanup result: {body}")
    if run.run_dir.exists() or state_path.exists():
        raise AssertionError("cleanup did not remove marked run dir and state file")
    return body


def browser_offer_sdp() -> str:
    lines = [
        "v=0",
        "o=- 4611731400430051336 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=extmap-allow-mixed",
        "a=msid-semantic: WMS",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98",
        "c=IN IP4 0.0.0.0",
        "a=rtcp:9 IN IP4 0.0.0.0",
        "a=ice-ufrag:iosUfrag1",
        "a=ice-pwd:iosPassword0123456789abcdef",
        "a=ice-options:trickle",
        "a=fingerprint:sha-256 " + ":".join(["AB"] * 32),
        "a=setup:actpass",
        "a=mid:0",
        "a=sendonly",
        "a=rtcp-mux",
        "a=rtcp-rsize",
        "a=rtpmap:96 H264/90000",
        "a=rtcp-fb:96 nack",
        "a=rtpmap:97 H264/90000",
        "a=rtcp-fb:97 nack",
        "a=rtpmap:98 rtx/90000",
        "a=fmtp:98 apt=97",
        "a=ssrc-group:FID 123456789 987654321",
        "a=ssrc:123456789 cname:ios-test",
        "a=ssrc:123456789 msid:stream1 track1",
        "a=ssrc:987654321 cname:ios-test",
        "a=ssrc:987654321 msid:stream1 track1",
    ]
    return "\r\n".join(lines) + "\r\n"


def receiver_answer_sdp() -> str:
    lines = [
        "v=0",
        "o=- 8765432109876543210 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=ice-options:trickle",
        "m=video 9 UDP/TLS/RTP/SAVPF 96 97 98",
        "c=IN IP4 0.0.0.0",
        "a=rtcp:9 IN IP4 0.0.0.0",
        "a=ice-ufrag:tvUfrag1",
        "a=ice-pwd:tvPassword0123456789abcdef",
        "a=fingerprint:sha-256 " + ":".join(["CD"] * 32),
        "a=setup:active",
        "a=mid:0",
        "a=recvonly",
        "a=rtcp-mux",
        "a=rtpmap:96 H264/90000",
        "a=rtcp-fb:96 nack",
        "a=rtpmap:97 H264/90000",
        "a=rtpmap:98 rtx/90000",
        "a=fmtp:98 apt=97",
    ]
    return "\r\n".join(lines) + "\r\n"


def candidate(line: str, mid: str | None = "0", index: int | None = 0) -> dict[str, Any]:
    return {"candidate": line, "sdpMid": mid, "sdpMLineIndex": index}


IOS_CANDIDATES = [
    candidate(
        "candidate:1 1 udp 2122260223 iphone-trial-7f3a.local 54321 "
        "typ host generation 0 ufrag iosUfrag1 network-cost 10"
    ),
    candidate(
        "candidate:2 1 udp 2122260223 192.168.1.42 54322 "
        "typ host generation 0 ufrag iosUfrag1 network-cost 10"
    ),
]
TV_CANDIDATES = [
    candidate(
        "candidate:1 1 udp 2122260223 192.168.1.77 60001 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50"
    ),
    candidate(
        "candidate:2 1 udp 2122260223 android-tv-trial-2b.local 60002 "
        "typ host generation 0 ufrag tvUfrag1 network-cost 50"
    ),
]


def _decision(body: dict[str, Any]) -> dict[str, Any]:
    encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    decoded = decode_decision(encoded)
    return {
        "probe_id": decoded.probe_id,
        "session_id": decoded.session_id,
        "owner_id": decoded.owner_id,
        "room_id": decoded.room_id,
        "party": decoded.party,
        "device_id": decoded.device_id,
        "state": decoded.state,
        "allowed": decoded.allowed,
        "reason": decoded.reason,
        "sequence": decoded.sequence,
        "valid_for_millis": decoded.valid_for_millis,
        "check_interval_millis": decoded.check_interval_millis,
        "freshness_was_overdue": decoded.freshness_was_overdue,
        "stop_local": decoded.stop_local,
        "clear_frame": decoded.clear_frame,
        "stop_capture": decoded.stop_capture,
        "auto_restart": decoded.auto_restart,
    }


def _error(body: dict[str, Any]) -> dict[str, Any]:
    encoded = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    decoded = decode_error(encoded)
    return {"probe_id": decoded.probe_id, "code": decoded.code}


def tv_ssl_context(
    server_ca_cert: Path, client_cert: Path, client_key: Path
) -> ssl.SSLContext:
    ctx = ssl.create_default_context(cafile=str(server_ca_cert))
    ctx.load_cert_chain(str(client_cert), str(client_key))
    return ctx


async def enroll_tv(
    console: ConsoleClient,
    tv_client: PeerClient,
    *,
    room_name: str,
    cert_dir: Path,
    server_ca_cert: Path,
) -> dict[str, Any]:
    status, inv, _ = await console.request(
        "POST",
        "/v1/console/invitations",
        json_body={"protocolVersion": "1.0", "roomName": room_name},
    )
    if status != 201:
        raise AssertionError((status, inv))
    tv_key, tv_jwk = gen_key_jwk()
    status, ch, _, _ = await tv_client.request(
        "POST",
        "/v1/pairings/challenges",
        json_body={"protocolVersion": "1.0", "purpose": "tv_claim"},
    )
    if status != 201:
        raise AssertionError((status, ch))
    transcript = pairing_transcript(
        ch["challengeId"], ch["nonce"], ch["purpose"], inv["code"]
    )
    claim_body = {
        "protocolVersion": "1.0",
        "kind": "tv",
        "code": inv["code"],
        "challengeId": ch["challengeId"],
        "clientPublicKey": tv_jwk,
        "proof": sign_proof(tv_key, transcript),
        "tvInfo": {
            "versionName": "2.0.0",
            "versionCode": 3,
            "channel": "stable",
            "gitRevision": "abcdef0",
        },
    }
    status, claim, _, _ = await tv_client.request(
        "POST", "/v1/pairings/claim", json_body=claim_body
    )
    if status != 202:
        raise AssertionError((status, claim))
    status, pending, _ = await console.request("GET", "/v1/console/pairing-claims")
    if status != 200 or not any(
        item.get("claimId") == claim["claimId"]
        for item in pending.get("claims", [])
    ):
        raise AssertionError((status, pending, claim))
    status, decision, _ = await console.request(
        "POST",
        f"/v1/console/pairing-claims/{claim['claimId']}/decision",
        json_body={
            "protocolVersion": "1.0",
            "decision": "approve",
            "verificationNumber": claim["verificationNumber"],
        },
    )
    if status != 200:
        raise AssertionError((status, decision))
    status, st, _, _ = await tv_client.request(
        "POST",
        f"/v1/pairings/claims/{claim['claimId']}/status",
        json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
    )
    if status != 200 or st.get("status") != "approved":
        raise AssertionError((status, st))
    enrollment = st["enrollment"]
    folder = Path(cert_dir)
    folder.mkdir(parents=True, exist_ok=True)
    cert_path = folder / "client_cert.pem"
    key_path = folder / "client_key.pem"
    cert_path.write_text(enrollment["certificateChainPem"][0], encoding="ascii")
    key_path.write_bytes(
        tv_key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        )
    )
    os.chmod(key_path, 0o600)
    return {
        "device_id": enrollment["deviceId"],
        "room_id": enrollment["roomId"],
        "room_name": room_name,
        "enrollment": enrollment,
        "key": tv_key,
        "jwk": tv_jwk,
        "cert_path": cert_path,
        "key_path": key_path,
        "ssl": tv_ssl_context(server_ca_cert, cert_path, key_path),
        "invitation": inv,
        "claim": claim,
    }


async def pair_room_owner(
    phone_client: PeerClient,
    tv_mtls_client: PeerClient,
    tv: dict[str, Any],
) -> dict[str, Any]:
    status, sess, _, _ = await tv_mtls_client.request(
        "POST",
        "/v1/tv/pairing-sessions",
        json_body={"protocolVersion": "1.0", "requestedRole": "room_owner"},
    )
    if status != 201:
        raise AssertionError((status, sess))
    if sess.get("fixedUrl") != PUBLIC_ORIGIN + "/pair":
        raise AssertionError(f"public origin was rewritten: {sess.get('fixedUrl')}")
    key, jwk = gen_key_jwk()
    status, ch, _, _ = await phone_client.request(
        "POST",
        "/v1/pairings/challenges",
        origin=PUBLIC_ORIGIN,
        json_body={"protocolVersion": "1.0", "purpose": "browser_claim"},
    )
    if status != 201:
        raise AssertionError((status, ch))
    transcript = pairing_transcript(
        ch["challengeId"], ch["nonce"], ch["purpose"], sess["code"]
    )
    claim_body = {
        "protocolVersion": "1.0",
        "kind": "browser",
        "code": sess["code"],
        "challengeId": ch["challengeId"],
        "clientPublicKey": jwk,
        "proof": sign_proof(key, transcript),
    }
    status, claim, _, _ = await phone_client.request(
        "POST",
        "/v1/pairings/claim",
        origin=PUBLIC_ORIGIN,
        json_body=claim_body,
    )
    if status != 202:
        raise AssertionError((status, claim))
    status, decision, _, _ = await tv_mtls_client.request(
        "POST",
        f"/v1/tv/pairing-claims/{claim['claimId']}/decision",
        json_body={
            "protocolVersion": "1.0",
            "decision": "approve",
            "verificationNumber": claim["verificationNumber"],
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        },
    )
    if status != 200:
        raise AssertionError((status, decision))
    status, st, _, set_cookies = await phone_client.request(
        "POST",
        f"/v1/pairings/claims/{claim['claimId']}/status",
        origin=PUBLIC_ORIGIN,
        json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
    )
    if status != 200 or st.get("status") != "approved":
        raise AssertionError((status, st))
    if len(set_cookies) != 1:
        raise AssertionError(set_cookies)
    cookie = set_cookies[0].split(";", 1)[0].split("=", 1)[1]
    status, session_body, _, _ = await phone_client.request(
        "GET", "/v1/session", cookie=cookie
    )
    if status != 200:
        raise AssertionError((status, session_body))
    return {
        "cookie": cookie,
        "cookie_header": set_cookies[0],
        "csrf": session_body["csrfToken"],
        "session": session_body,
        "grant": st["grant"],
        "pairing_session": sess,
        "claim": claim,
        "browser_key": key,
        "browser_jwk": jwk,
    }


class TailnetTrialIntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def test_phone_tv_full_flow_host_origin_console_enrollment_mirroring_stop_cleanup(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory(
            prefix="masach-tailnet-30-", dir=temp_root_parent()
        ) as tmp:
            root = Path(tmp)
            runtime_root = root / "runtime"
            run = await start_trial_run(
                runtime_root,
                trial_raw=base_trial_dict(),
                bind_hosts=[SERVER_LOCAL],
                bind_port=free_port(),
                allowed_loopback_peers=[PHONE_LOCAL, TV_LOCAL],
            )
            clients: list[PeerClient] = []
            console: ConsoleClient | None = None
            node: NodeSenderDriver | None = None
            try:
                self.assertEqual(
                    run.server.bound_tcp_addresses(),
                    [(SERVER_LOCAL, run.config.bind_port)],
                )
                # Production allowlist unchanged: accepts only the synthetic
                # tailnet/LAN peers; loopback is rejected without the explicit
                # test-only guard flag.
                self.assertEqual(
                    tt.normalize_peer_allowlist(
                        [peer.address for peer in run.trial.approved_peers]
                    ),
                    frozenset({PHONE_TAILNET_IP, TV_LAN_IP}),
                )
                with self.assertRaises(tt.TrialError):
                    tt.normalize_peer_allowlist([PHONE_LOCAL])

                server_ssl = ssl.create_default_context(
                    cafile=str(run.server_trust_ca)
                )
                phone = PeerClient(
                    source_address=PHONE_LOCAL,
                    server_port=run.port,
                    ssl_ctx=server_ssl,
                )
                tv_browser = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run.port,
                    ssl_ctx=server_ssl,
                )
                wrong = PeerClient(
                    source_address=WRONG_LOCAL,
                    server_port=run.port,
                    ssl_ctx=server_ssl,
                )
                clients.extend([phone, tv_browser, wrong])
                console = ConsoleClient(
                    run.paths["console_socket"], run.paths["console_token_file"]
                )

                # Strict original Host/Origin are enforced despite loopback
                # port mapping; correct synthetic host/Origin get the sender.
                status, body, headers, _ = await phone.request(
                    "GET", "/mirroring-trial/safari/sender.html"
                )
                self.assertEqual(status, 200, body)
                self.assertIn("sender.mjs", body)
                self.assertIn(
                    "display-capture=(self)", headers.get("Permissions-Policy", "")
                )
                self.assertEqual(headers.get("Cache-Control"), "no-store")
                for bad_host in ("evil.example", SYNTHETIC_HOST, EXPECTED_HOST + ":1"):
                    status, body, _, _ = await phone.request(
                        "GET",
                        "/mirroring-trial/safari/sender.html",
                        host=bad_host,
                    )
                    self.assertEqual(status, 403, (bad_host, body))
                    self.assertEqual(body["error"]["code"], "host_not_allowed")
                status, body, _, _ = await phone.request(
                    "GET",
                    "/mirroring-trial/safari/sender.html",
                    origin="https://evil.example",
                )
                self.assertEqual(status, 403, body)
                self.assertEqual(body["error"]["code"], "origin_not_allowed")
                status, body, _, _ = await phone.request(
                    "POST",
                    "/v1/pairings/challenges",
                    origin="https://evil.example",
                    json_body={"protocolVersion": "1.0", "purpose": "browser_claim"},
                )
                self.assertEqual(status, 403, body)
                self.assertEqual(body["error"]["code"], "origin_not_allowed")
                status, body, _, _ = await phone.request(
                    "POST",
                    "/v1/pairings/challenges",
                    json_body={"protocolVersion": "1.0", "purpose": "browser_claim"},
                )
                self.assertEqual(status, 403, body)
                self.assertEqual(body["error"]["code"], "origin_not_allowed")

                # Wrong (unapproved) loopback source is denied before routes,
                # while approved phone/TV peers pass the shared peer guard.
                for path in ("/mirroring-trial/safari/sender.html", "/v1/session"):
                    status, body, _, _ = await wrong.request("GET", path)
                    self.assertEqual(status, 403, (path, body))
                    self.assertEqual(body["error"]["code"], "peer_not_allowed")
                status, body, _, _ = await phone.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 401, body)
                self.assertEqual(body["error"]["code"], "unauthenticated")
                status, body, _, _ = await tv_browser.request("GET", "/v1/session")
                self.assertEqual(status, 401, body)
                self.assertEqual(body["error"]["code"], "unauthenticated")

                # Console invitation + console approval + mTLS TV enrollment
                # use shared pairing API paths from the TV LAN-mapped peer.
                tv = await enroll_tv(
                    console,
                    tv_browser,
                    room_name="סלון",
                    cert_dir=root / "tv-enrollment-run1",
                    server_ca_cert=run.server_trust_ca,
                )
                tv_mtls = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run.port,
                    ssl_ctx=tv["ssl"],
                )
                clients.append(tv_mtls)
                status, body, _, _ = await tv_mtls.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 200, body)
                self.assertEqual(body["sessions"], [])

                # Even a valid mTLS TV certificate from the wrong mapped peer
                # address is denied by the peer guard.
                wrong_mtls = PeerClient(
                    source_address=WRONG_LOCAL,
                    server_port=run.port,
                    ssl_ctx=tv["ssl"],
                )
                clients.append(wrong_mtls)
                status, body, _, _ = await wrong_mtls.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 403, body)
                self.assertEqual(body["error"]["code"], "peer_not_allowed")

                # phone room_owner pairing through the TV mTLS physical
                # approval flow.
                owner = await pair_room_owner(phone, tv_mtls, tv)
                self.assertTrue(
                    any(
                        grant.get("role") == "room_owner"
                        and grant.get("deviceId") == tv["device_id"]
                        for grant in owner["session"]["grants"]
                    )
                )
                status, body, _, _ = await tv_mtls.request("GET", "/v1/session")
                self.assertEqual(status, 401, body)
                self.assertEqual(body["error"]["code"], "unauthenticated")

                # Actual Node Safari sender API over synthetic ts.net TLS.
                node = NodeSenderDriver(
                    cookie=owner["cookie"],
                    connect_port=run.port,
                    local_address=PHONE_LOCAL,
                    ca_cert_path=run.server_trust_ca,
                )
                await node.start()
                auth = await node.call("auth")
                self.assertEqual(auth["session"]["csrfToken"], owner["csrf"])
                self.assertEqual(
                    auth["rooms"],
                    [
                        {
                            "deviceId": tv["device_id"],
                            "roomId": tv["room_id"],
                            "roomName": "סלון",
                        }
                    ],
                )

                created = await node.call("create", deviceId=tv["device_id"])
                self.assertEqual(created["state"], "pending_approval")
                self.assertEqual(created["identity"]["party"], "ios")
                sid = created["sessionId"]
                identity = created["identity"]

                # TV discovers the pending phone session over mTLS.
                status, tv_list, _, _ = await tv_mtls.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 200, tv_list)
                self.assertEqual(len(tv_list["sessions"]), 1)
                tv_status = tv_list["sessions"][0]
                self.assertEqual(tv_status["sessionId"], sid)
                self.assertEqual(tv_status["identity"]["party"], "tv")
                self.assertEqual(tv_status["identity"]["deviceId"], tv["device_id"])
                self.assertEqual(tv_status["state"], "pending_approval")

                # Physical TV approval, explicit phone consent/start.
                status, approved, _, _ = await tv_mtls.request(
                    "POST",
                    f"/v1/tv/mirroring/sessions/{sid}/approve",
                    json_body=APPROVAL_BODY,
                )
                self.assertEqual(status, 200, approved)
                self.assertTrue(approved["tvPhysicalApproved"])
                waiting = await node.call(
                    "status", deviceId=tv["device_id"], sessionId=sid
                )
                self.assertTrue(waiting["tvPhysicalApproved"])
                self.assertFalse(waiting["iosConsentGranted"])
                consented = await node.call(
                    "consent", deviceId=tv["device_id"], sessionId=sid
                )
                self.assertTrue(consented["canStart"])
                self.assertEqual(consented["state"], "ready")
                started = await node.call(
                    "start", deviceId=tv["device_id"], sessionId=sid
                )
                self.assertEqual(started["state"], "active")
                self.assertTrue(started["mediaAllowed"])
                self.assertFalse(started["autoRestart"])

                # Signaling: actual sender API offer/candidate <-> mTLS TV.
                offer_sdp = browser_offer_sdp()
                snapshot = await node.call(
                    "offer",
                    deviceId=tv["device_id"],
                    sessionId=sid,
                    sdp=offer_sdp,
                )
                self.assertEqual(snapshot["offer"], offer_sdp)
                self.assertIsNone(snapshot["answer"])
                for item in IOS_CANDIDATES:
                    snapshot = await node.call(
                        "candidate",
                        deviceId=tv["device_id"],
                        sessionId=sid,
                        candidate=item,
                    )
                self.assertEqual(len(snapshot["iceCandidates"]["ios"]), len(IOS_CANDIDATES))

                status, tv_view, _, _ = await tv_mtls.request(
                    "GET", f"/v1/tv/mirroring/sessions/{sid}/signaling"
                )
                self.assertEqual(status, 200, tv_view)
                self.assertEqual(tv_view["offer"], offer_sdp)
                answer_sdp = receiver_answer_sdp()
                status, answer_snapshot, _, _ = await tv_mtls.request(
                    "POST",
                    f"/v1/tv/mirroring/sessions/{sid}/signaling/answer",
                    json_body={
                        "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                        "type": "answer",
                        "sdp": answer_sdp,
                    },
                )
                self.assertEqual(status, 200, answer_snapshot)
                for item in TV_CANDIDATES:
                    status, answer_snapshot, _, _ = await tv_mtls.request(
                        "POST",
                        f"/v1/tv/mirroring/sessions/{sid}/signaling/candidates",
                        json_body={
                            "protocolVersion": MIRRORING_PROTOCOL_VERSION,
                            "candidate": item,
                        },
                    )
                    self.assertEqual(status, 200, answer_snapshot)
                sender_snapshot = await node.call(
                    "signaling", deviceId=tv["device_id"], sessionId=sid
                )
                validated_sig = await node.call(
                    "validateSignaling", snapshot=sender_snapshot
                )
                self.assertTrue(validated_sig["ok"], validated_sig)
                self.assertEqual(sender_snapshot["answer"], answer_sdp)
                self.assertEqual(
                    [c["candidate"] for c in sender_snapshot["iceCandidates"]["tv"]],
                    [c["candidate"] for c in TV_CANDIDATES],
                )

                # Phone + TV probes through actual sender-core/wire adapters.
                guard_probe = await node.call(
                    "guardProbe",
                    deviceId=tv["device_id"],
                    sessionId=sid,
                    identity=identity,
                    probeId="ios-1",
                )
                self.assertTrue(guard_probe["accepted"], guard_probe)
                phone_decision = _decision(guard_probe["response"])
                self.assertTrue(phone_decision["allowed"])
                self.assertEqual(phone_decision["party"], "ios")
                replay = await node.call(
                    "probe",
                    deviceId=tv["device_id"],
                    sessionId=sid,
                    identity=identity,
                    sequence=1,
                    probeId="ios-replay",
                )
                self.assertEqual(_error(replay), {"probe_id": "ios-replay", "code": "denied"})

                tv_identity = tv_status["identity"]
                tv_frame = encode_probe(
                    WireProbe(
                        probe_id="tv-1",
                        session_id=sid,
                        owner_id=tv_identity["ownerId"],
                        room_id=tv_identity["roomId"],
                        party="tv",
                        device_id=tv["device_id"],
                        sequence=1,
                    )
                )
                status, tv_decision_body, _, _ = await tv_mtls.request(
                    "POST",
                    f"/v1/tv/mirroring/sessions/{sid}/probe",
                    raw_data=tv_frame,
                    content_type="application/json",
                )
                self.assertEqual(status, 200, tv_decision_body)
                tv_decision = _decision(tv_decision_body)
                self.assertTrue(tv_decision["allowed"])
                self.assertEqual(tv_decision["party"], "tv")

                # Phone stop clears signaling and is terminal; TV observes it.
                stopped = await node.call(
                    "stop", deviceId=tv["device_id"], sessionId=sid
                )
                self.assertEqual(stopped["state"], "stopped")
                self.assertEqual(stopped["stopReason"], "stopped_by_ios")
                self.assertTrue(stopped["stopRequired"])
                self.assertTrue(stopped["clearFrame"])
                self.assertTrue(stopped["stopCapture"])
                self.assertFalse(stopped["autoRestart"])
                service = run.server.network_app[_TRIAL_APP_KEY]
                self.assertIsNone(service.signaling.snapshot(sid))
                self.assertEqual(service.signaling.session_count(), 0)
                snapshot_state = service.coordinator.get_session(
                    session_id=sid,
                    owner_id=f"owner:{tv['room_id']}",
                    room_id=tv["room_id"],
                )
                self.assertIs(snapshot_state.state, SessionState.STOPPED)
                status, tv_final, _, _ = await tv_mtls.request(
                    "GET", f"/v1/tv/mirroring/sessions/{sid}"
                )
                self.assertEqual(status, 200, tv_final)
                self.assertEqual(tv_final["state"], "stopped")
                self.assertEqual(tv_final["stopReason"], "stopped_by_ios")

                await node.close()
                node = None
                for client in clients:
                    await client.close()
                clients.clear()
                if console is not None:
                    await console.close()
                    console = None

                # Stop the trial server and run actual CLI cleanup; removes the
                # marked run dir (including ephemeral client CA) and state file.
                await run.stop()
                self.assertEqual(run.server.bound_tcp_addresses(), [])
                cleanup_via_cli(run)
                self.assertFalse(run.paths["client_ca_key"].exists())
                self.assertFalse(run.paths["client_ca_cert"].exists())
                again = subprocess.run(
                    [
                        sys.executable,
                        str(TAILNET_SCRIPT),
                        "cleanup",
                        "--runtime-root",
                        str(runtime_root),
                    ],
                    capture_output=True,
                    text=True,
                    env=dict(os.environ, PYTHONDONTWRITEBYTECODE="1"),
                    timeout=15,
                )
                self.assertEqual(again.returncode, 0, again.stderr + again.stdout)
                self.assertFalse(json.loads(again.stdout)["cleaned"])
                self.assertEqual(json.loads(again.stdout)["reason"], "no_active_run")
            finally:
                if node is not None:
                    await node.close()
                for client in clients:
                    await client.close()
                if console is not None:
                    await console.close()
                if run._task is not None:
                    await run.stop()

    async def test_stale_tv_certificate_after_restart_requires_fresh_enrollment(
        self,
    ) -> None:
        with tempfile.TemporaryDirectory(
            prefix="masach-tailnet-30-restart-", dir=temp_root_parent()
        ) as tmp:
            root = Path(tmp)
            runtime_root = root / "runtime"
            clients: list[PeerClient] = []
            consoles: list[ConsoleClient] = []
            run1: TrialRun | None = None
            run2: TrialRun | None = None
            try:
                run1 = await start_trial_run(
                    runtime_root,
                    trial_raw=base_trial_dict(),
                    bind_hosts=[SERVER_LOCAL],
                    bind_port=free_port(),
                    allowed_loopback_peers=[PHONE_LOCAL, TV_LOCAL],
                )
                server_ssl1 = ssl.create_default_context(
                    cafile=str(run1.server_trust_ca)
                )
                tv_browser1 = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run1.port,
                    ssl_ctx=server_ssl1,
                )
                clients.append(tv_browser1)
                console1 = ConsoleClient(
                    run1.paths["console_socket"], run1.paths["console_token_file"]
                )
                consoles.append(console1)
                tv1 = await enroll_tv(
                    console1,
                    tv_browser1,
                    room_name="סלון",
                    cert_dir=root / "tv-enrollment-run1",
                    server_ca_cert=run1.server_trust_ca,
                )
                tv_mtls1 = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run1.port,
                    ssl_ctx=tv1["ssl"],
                )
                clients.append(tv_mtls1)
                status, body, _, _ = await tv_mtls1.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 200, body)

                for client in clients:
                    await client.close()
                clients.clear()
                await console1.close()
                consoles.clear()
                await run1.stop()
                self.assertEqual(run1.server.bound_tcp_addresses(), [])
                cleanup_via_cli(run1)
                old_ca_cert = run1.paths["client_ca_cert"]
                old_ca_key = run1.paths["client_ca_key"]
                self.assertFalse(old_ca_cert.exists())
                self.assertFalse(old_ca_key.exists())

                run2 = await start_trial_run(
                    runtime_root,
                    trial_raw=base_trial_dict(),
                    bind_hosts=[SERVER_LOCAL],
                    bind_port=free_port(),
                    allowed_loopback_peers=[PHONE_LOCAL, TV_LOCAL],
                )
                self.assertNotEqual(run1.run_id, run2.run_id)
                # The old TV client certificate is signed by run1's deleted
                # ephemeral CA; presenting it to run2 fails TLS authentication.
                old_tv_ssl = ssl.create_default_context(
                    cafile=str(run2.server_trust_ca)
                )
                old_tv_ssl.load_cert_chain(str(tv1["cert_path"]), str(tv1["key_path"]))
                old_tv_client = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run2.port,
                    ssl_ctx=old_tv_ssl,
                )
                clients.append(old_tv_client)
                asyncio_logger = logging.getLogger("asyncio")
                previous_level = asyncio_logger.level
                asyncio_logger.setLevel(logging.CRITICAL)
                try:
                    try:
                        status, body, _, _ = await old_tv_client.request(
                            "GET", "/v1/tv/mirroring/sessions"
                        )
                    except (aiohttp.ClientError, ssl.SSLError, OSError):
                        pass
                    else:
                        self.fail(
                            f"stale TV certificate was accepted after restart: {status} {body}"
                        )
                finally:
                    asyncio_logger.setLevel(previous_level)

                # New run requires fresh enrollment under its new ephemeral CA.
                server_ssl2 = ssl.create_default_context(
                    cafile=str(run2.server_trust_ca)
                )
                tv_browser2 = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run2.port,
                    ssl_ctx=server_ssl2,
                )
                clients.append(tv_browser2)
                console2 = ConsoleClient(
                    run2.paths["console_socket"], run2.paths["console_token_file"]
                )
                consoles.append(console2)
                tv2 = await enroll_tv(
                    console2,
                    tv_browser2,
                    room_name="סלון",
                    cert_dir=root / "tv-enrollment-run2",
                    server_ca_cert=run2.server_trust_ca,
                )
                self.assertNotEqual(tv1["device_id"], tv2["device_id"])
                self.assertNotEqual(
                    tv1["enrollment"]["certificateFingerprintSha256"],
                    tv2["enrollment"]["certificateFingerprintSha256"],
                )
                tv_mtls2 = PeerClient(
                    source_address=TV_LOCAL,
                    server_port=run2.port,
                    ssl_ctx=tv2["ssl"],
                )
                clients.append(tv_mtls2)
                status, body, _, _ = await tv_mtls2.request(
                    "GET", "/v1/tv/mirroring/sessions"
                )
                self.assertEqual(status, 200, body)
                self.assertEqual(body["sessions"], [])
            finally:
                for client in clients:
                    await client.close()
                for console in consoles:
                    await console.close()
                if run1 is not None and run1._task is not None:
                    await run1.stop()
                if run2 is not None and run2._task is not None:
                    await run2.stop()

    async def test_ipv6_tailnet_binding_guard_and_shared_api_paths(self) -> None:
        ipv6_tailnet_ip = "fd7a:115c:a1e0::2"
        ipv6_phone_ip = "fd7a:115c:a1e0::3"
        raw = base_trial_dict(
            tailnet_ip=ipv6_tailnet_ip,
            approved_peers=[
                {"label": "iphone", "address": ipv6_phone_ip, "network": "tailnet"},
                {"label": "tv", "address": TV_LAN_IP, "network": "lan"},
            ],
        )
        trial = tt.validate_trial_config_dict(raw)
        preflight = tt.evaluate_preflight(
            trial,
            tailscale_status=valid_status(trial),
            serve_status={},
            tailscale_status_checked=True,
            serve_status_checked=True,
        )
        self.assertTrue(preflight["ok"], preflight)
        self.assertEqual(
            preflight["plan"]["bind_hosts"], [ipv6_tailnet_ip, LAN_NUC_IP]
        )
        self.assertEqual(
            tt.normalize_peer_allowlist([ipv6_phone_ip, TV_LAN_IP]),
            frozenset({ipv6_phone_ip, TV_LAN_IP}),
        )
        with tempfile.TemporaryDirectory(
            prefix="masach-tailnet-30-ipv6-", dir=temp_root_parent()
        ) as tmp:
            runtime_root = Path(tmp) / "runtime"
            port = free_dual_port()
            run = await start_trial_run(
                runtime_root,
                trial_raw=raw,
                bind_hosts=["::1", "127.0.0.1"],
                bind_port=port,
                allowed_loopback_peers=["::1", "127.0.0.1"],
            )
            clients: list[PeerClient] = []
            try:
                bound = set(run.server.bound_tcp_addresses())
                self.assertIn(("::1", port), bound)
                self.assertIn(("127.0.0.1", port), bound)
                server_ssl = ssl.create_default_context(
                    cafile=str(run.server_trust_ca)
                )
                phone_v6 = PeerClient(
                    source_address="::1",
                    target_address="::1",
                    family=socket.AF_INET6,
                    server_port=port,
                    ssl_ctx=server_ssl,
                )
                tv_v4 = PeerClient(
                    source_address="127.0.0.1",
                    target_address="127.0.0.1",
                    family=socket.AF_INET,
                    server_port=port,
                    ssl_ctx=server_ssl,
                )
                wrong_v4 = PeerClient(
                    source_address="127.0.0.2",
                    target_address="127.0.0.1",
                    family=socket.AF_INET,
                    server_port=port,
                    ssl_ctx=server_ssl,
                )
                clients.extend([phone_v6, tv_v4, wrong_v4])
                for label, client in (("phone-v6", phone_v6), ("tv-v4", tv_v4)):
                    status, body, _, _ = await client.request(
                        "POST",
                        "/v1/pairings/challenges",
                        json_body={"protocolVersion": "1.0", "purpose": "tv_claim"},
                    )
                    self.assertEqual(status, 201, (label, body))
                    self.assertEqual(body["purpose"], "tv_claim")
                status, body, _, _ = await phone_v6.request(
                    "GET", "/mirroring-trial/safari/sender.html"
                )
                self.assertEqual(status, 200, body)
                status, body, _, _ = await wrong_v4.request(
                    "POST",
                    "/v1/pairings/challenges",
                    json_body={"protocolVersion": "1.0", "purpose": "tv_claim"},
                )
                self.assertEqual(status, 403, body)
                self.assertEqual(body["error"]["code"], "peer_not_allowed")
                for client in clients:
                    await client.close()
                clients.clear()
                await run.stop()
                self.assertEqual(run.server.bound_tcp_addresses(), [])
                cleanup_via_cli(run)
            finally:
                for client in clients:
                    await client.close()
                if run._task is not None:
                    await run.stop()

    def test_foreground_serve_conflicts_and_funnel_are_blocked(self) -> None:
        trial = tt.validate_trial_config_dict(base_trial_dict())
        status = valid_status(trial)
        cases = [
            (
                {
                    "Foreground": {
                        f"{SYNTHETIC_HOST}:8454": {
                            "Handlers": {"/": {"Proxy": "http://127.0.0.1:9000"}}
                        }
                    }
                },
                "serve_port_8454_conflict",
            ),
            (
                {
                    "Foreground": {
                        f"{SYNTHETIC_HOST}:443": {
                            "Handlers": {"/": {"Proxy": "http://127.0.0.1:8454"}}
                        }
                    }
                },
                "serve_port_8454_conflict",
            ),
            (
                {"Foreground": {"TCP": {"8454": {"HTTP": True}}}},
                "serve_port_8454_conflict",
            ),
            (
                {"Foreground": {"LocalPort": 8454}},
                "serve_port_8454_conflict",
            ),
            (
                {"Foreground": {"Host": f"{SYNTHETIC_HOST}:443", "Funnel": True}},
                "funnel_forbidden",
            ),
        ]
        for serve, expected in cases:
            with self.subTest(serve=serve):
                result = tt.evaluate_preflight(
                    trial,
                    tailscale_status=status,
                    serve_status=serve,
                    tailscale_status_checked=True,
                    serve_status_checked=True,
                )
                self.assertFalse(result["ok"])
                self.assertIn(expected, result["blockers"])
                dumped = json.dumps(result, ensure_ascii=False)
                self.assertNotIn("synthetic-status-key-do-not-echo", dumped)
        other = {
            "Foreground": {
                f"{SYNTHETIC_HOST}:8443": {
                    "Handlers": {"/": {"Proxy": "http://127.0.0.1:9000"}}
                }
            }
        }
        result = tt.evaluate_preflight(
            trial,
            tailscale_status=status,
            serve_status=other,
            tailscale_status_checked=True,
            serve_status_checked=True,
        )
        self.assertTrue(result["ok"], result)
        self.assertIn(
            "tailscale_serve_other_entries_present_left_untouched",
            result["warnings"],
        )


if __name__ == "__main__":
    unittest.main()
