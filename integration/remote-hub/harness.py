from __future__ import annotations

import asyncio
import atexit
import base64
import hashlib
import json
import os
import shutil
import ssl
import subprocess
import sys
import tempfile
import time
import unittest
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any

import aiohttp
from aiohttp import WSMsgType
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, utils as ec_utils

REPO_ROOT = Path(__file__).resolve().parents[2]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from hub.config import HubConfig, Timing  # noqa: E402
from hub.crypto import b64url_encode, pairing_transcript  # noqa: E402
from hub.server import HubServer  # noqa: E402
from hub.tls_dev import generate_test_pki  # noqa: E402

COOKIE_NAME = "__Host-masach_session"
DRIVER = Path(__file__).resolve().parent / "remote_driver.mjs"
ANDROID_HARNESS_SOURCE = Path(__file__).resolve().parent / "android" / "AndroidWireCheck.kt"
ANDROID_COMMANDS_DIR = REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/commands"

# Snapshot the actual remote UI once per test process so parallel edits to
# remote/** cannot make static serving and Node-imported JS inconsistent.
_REMOTE_SNAPSHOT_TMP = tempfile.TemporaryDirectory(prefix="masach-remote-hub-snapshot-")
REMOTE_SNAPSHOT_DIR = Path(_REMOTE_SNAPSHOT_TMP.name) / "remote"
shutil.copytree(REPO_ROOT / "remote", REMOTE_SNAPSHOT_DIR)
atexit.register(_REMOTE_SNAPSHOT_TMP.cleanup)


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")


def free_port() -> int:
    import socket

    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    return port


def gen_key_jwk() -> tuple[ec.EllipticCurvePrivateKey, dict[str, str]]:
    key = ec.generate_private_key(ec.SECP256R1())
    nums = key.public_key().public_numbers()
    jwk = {
        "kty": "EC",
        "crv": "P-256",
        "x": b64url_encode(nums.x.to_bytes(32, "big")),
        "y": b64url_encode(nums.y.to_bytes(32, "big")),
    }
    return key, jwk


def sign_proof(key: ec.EllipticCurvePrivateKey, message: bytes) -> dict[str, str]:
    der = key.sign(message, ec.ECDSA(hashes.SHA256()))
    r, s = ec_utils.decode_dss_signature(der)
    return {"alg": "ES256", "signature": b64url_encode(r.to_bytes(32, "big") + s.to_bytes(32, "big"))}


def default_capabilities() -> dict[str, Any]:
    return {
        "supportedActions": [
            "nav.left", "nav.right", "nav.up", "nav.down",
            "select", "back", "openApp", "openLink", "stopPlayback",
        ],
        "link": {
            "serviceAppRouting": True,
            "builtInPlayer": True,
            "externalBrowser": True,
            "headPreflight": True,
            "rangePreflight": True,
        },
        "updates": {
            "supported": True,
            "modes": ["manual", "check_notify", "check_auto_download"],
            "tvOnlyInstallApproval": True,
        },
        "profile": {"etag": True, "revision": True},
    }


def hello_payload(device_id: str, instance_id: str, state_revision: int = 1) -> dict[str, Any]:
    return {
        "type": "hello",
        "protocolVersion": "1.0",
        "supportedProtocol": {"min": "1.0", "max": "1.0"},
        "instanceId": instance_id,
        "deviceId": device_id,
        "app": {
            "versionName": "2.0.0",
            "versionCode": 3,
            "channel": "stable",
            "gitRevision": "abcdef0",
        },
        "capabilities": default_capabilities(),
        "stateRevision": state_revision,
        "sentAt": now_iso(),
    }


def state_payload(
    device_id: str,
    instance_id: str,
    *,
    revision: int,
    profile_revision: int = 0,
    foreground: str = "home",
    remote_status: str = "active",
    accepting: bool = True,
    reason: str | None = None,
    local_active: bool = False,
    approval_kind: str | None = None,
) -> dict[str, Any]:
    return {
        "type": "state",
        "protocolVersion": "1.0",
        "deviceId": device_id,
        "instanceId": instance_id,
        "state": {
            "stateRevision": revision,
            "reportedAt": now_iso(),
            "foreground": foreground,
            "remote": {
                "status": remote_status,
                "acceptingCommands": accepting,
                "reason": reason,
            },
            "playback": {
                "status": "idle",
                "route": None,
                "requestId": None,
                "errorCode": None,
                "firstFrameAt": None,
                "updatedAt": now_iso(),
            },
            "localApproval": {"active": local_active, "kind": approval_kind},
            "profileRevision": profile_revision,
            "capabilities": default_capabilities(),
        },
    }


class TVActor:
    def __init__(self, env: "IntegrationEnv", tv: dict[str, Any]) -> None:
        self.env = env
        self.tv = tv
        self.ws: aiohttp.ClientWebSocketResponse | None = None
        self.connection_id: str | None = None
        self.revision = 0
        self.profile_revision = 0
        self.frames: list[dict[str, Any]] = []
        self.raw_frames: list[tuple[str, str]] = []
        self.pairing_pending: list[dict[str, Any]] = []
        self.revoked_messages: list[dict[str, Any]] = []
        self.errors: list[dict[str, Any]] = []
        self.close_code: int | None = None
        self.task: asyncio.Task[Any] | None = None
        self.send_lock = asyncio.Lock()
        self.closing = False
        self.held_request_ids: set[str] = set()
        self.reject_back = True
        self.restore_tasks: list[asyncio.Task[Any]] = []
        # Test-only knob: how long the synthetic TV spends in the guest link
        # physical approval modal before sending the terminal result.
        self.guest_link_delay = 0.15

    async def send_json(self, payload: dict[str, Any]) -> None:
        if self.ws is None or self.ws.closed:
            return
        async with self.send_lock:
            await self.ws.send_str(json.dumps(payload, ensure_ascii=False, separators=(",", ":")))

    async def send_home(self) -> None:
        self.revision += 1
        await self.send_json(state_payload(
            self.tv["device_id"], self.tv["instance_id"], revision=self.revision,
            profile_revision=self.profile_revision,
        ))

    async def send_update_state(self) -> None:
        example_path = REPO_ROOT / "contracts/v1/examples/valid/update-state-verified.json"
        us = json.loads(example_path.read_text(encoding="utf-8"))
        us["updatedAt"] = now_iso()
        await self.send_json({
            "type": "update.state",
            "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"],
            "instanceId": self.tv["instance_id"],
            "updateState": us,
        })

    async def send_app_catalog(self) -> None:
        # Live TV visible-app catalog required by hub openApp authorization.
        await self.send_json({
            "type": "app.catalog",
            "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"],
            "instanceId": self.tv["instance_id"],
            "catalogRevision": 1,
            "reportedAt": now_iso(),
            "visibleApps": [
                {"packageId": "com.example.synthetic.player", "label": "נגן"},
                {"packageId": "com.example.synthetic.settings", "label": "הגדרות"},
                {"packageId": "com.example.synthetic.gallery", "label": "גלריה"},
            ],
        })

    async def connect(self) -> None:
        self.ws = await self.env.http.ws_connect(
            f"wss://localhost:{self.env.port}/v1/tv", ssl=self.tv["ssl"],
        )
        await self.ws.send_str(json.dumps(hello_payload(self.tv["device_id"], self.tv["instance_id"]), ensure_ascii=False))
        ack = await self.ws.receive_json(timeout=5)
        if ack.get("type") != "hello.ack":
            raise RuntimeError(f"TV hello failed: {ack}")
        self.connection_id = ack["connectionId"]
        await self.send_home()
        await asyncio.sleep(0.03)
        await self.send_update_state()
        await asyncio.sleep(0.03)
        await self.send_app_catalog()
        await asyncio.sleep(0.03)
        self.task = asyncio.create_task(self._receive_loop())

    async def _restore_after_cancel(self) -> None:
        await asyncio.sleep(0.01)
        if not self.closing:
            await self.send_home()

    async def _receive_loop(self) -> None:
        assert self.ws is not None
        try:
            while not self.closing:
                msg = await self.ws.receive()
                if msg.type == WSMsgType.TEXT:
                    raw = msg.data
                    try:
                        data = json.loads(raw)
                    except Exception:
                        self.frames.append({"type": "invalid_json", "raw": raw})
                        continue
                    self.raw_frames.append((data.get("type"), raw))
                    self.frames.append(data)
                    await self._handle_frame(data)
                elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.CLOSED):
                    self.close_code = self.ws.close_code
                    break
                elif msg.type == WSMsgType.ERROR:
                    self.errors.append({"type": "ws_error", "error": str(self.ws.exception())})
                    break
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            if not self.closing:
                self.errors.append({"type": "actor_exception", "error": repr(exc)})

    async def _handle_frame(self, data: dict[str, Any]) -> None:
        kind = data.get("type")
        if kind == "pairing.pending":
            self.pairing_pending.append(data)
            return
        if kind == "revoked":
            self.revoked_messages.append(data)
            return
        if kind == "error":
            self.errors.append(data)
            return
        if kind == "command":
            action = data.get("action")
            params = data.get("params") or {}
            request_id = data.get("requestId")
            if isinstance(request_id, str) and request_id.startswith("req_hold_"):
                self.held_request_ids.add(request_id)
                await self.send_json(state_payload(
                    self.tv["device_id"], self.tv["instance_id"], revision=self._next_rev(),
                    profile_revision=self.profile_revision,
                    foreground="approval_modal", remote_status="approval_modal",
                    accepting=False, reason="approval_modal_active",
                    local_active=True, approval_kind="guest_link",
                ))
                return
            if action == "openLink" and params.get("approvalMode") == "tv_physical_per_item":
                # Keep the guest grant alive long enough for a concurrent status
                # poll to observe the pending window deterministically.
                if self.guest_link_delay > 0:
                    await asyncio.sleep(self.guest_link_delay)
            if action == "back" and self.reject_back:
                status = "rejected"
                result = None
                rejection = {"code": "not_foreground", "retryable": True}
            else:
                status = "applied"
                rejection = None
                if action and action.startswith("nav."):
                    result = {"outcome": "navigated", "disposition": None, "handedOff": False}
                elif action == "select":
                    result = {"outcome": "selected", "disposition": None, "handedOff": False}
                elif action == "back":
                    result = {"outcome": "back_pressed", "disposition": None, "handedOff": False}
                elif action == "openApp":
                    result = {"outcome": "app_launched", "disposition": None, "handedOff": False}
                elif action == "stopPlayback":
                    result = {"outcome": "playback_stopped", "disposition": None, "handedOff": False}
                elif action == "openLink":
                    if params.get("approvalMode") == "tv_physical_per_item":
                        result = {"outcome": "link_opened", "disposition": "service_app_handoff", "handedOff": True}
                    else:
                        result = {"outcome": "link_opened", "disposition": "built_in_player_opening", "handedOff": False}
                else:
                    result = {"outcome": "navigated", "disposition": None, "handedOff": False}
            await self.send_json({
                "type": "command.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": data["requestId"],
                "sequence": data["sequence"],
                "status": status,
                "completedAt": now_iso(),
                "duplicate": False,
                "result": result,
                "rejection": rejection,
            })
            return
        if kind == "command.cancel":
            request_id = data.get("requestId")
            if isinstance(request_id, str) and request_id in self.held_request_ids:
                self.held_request_ids.discard(request_id)
                task = asyncio.create_task(self._restore_after_cancel())
                self.restore_tasks.append(task)
            return
        if kind == "profile.commit":
            expected = data.get("expectedRevision")
            new_rev = int(expected) + 1
            self.profile_revision = new_rev
            await self.send_json({
                "type": "profile.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": data["requestId"],
                "status": "applied",
                "completedAt": now_iso(),
                "duplicate": False,
                "revision": new_rev,
                "etag": f'"masach-profile-v1:{new_rev}:owner"',
                "rejection": None,
            })
            await self.send_home()
            return
        if kind == "update.command":
            action = data.get("action")
            if action == "setMode":
                status = "rejected"
                rejection = {"code": "mode_invalid", "retryable": False}
            else:
                status = "applied"
                rejection = None
            await self.send_json({
                "type": "update.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": data["requestId"],
                "sequence": data["sequence"],
                "action": action,
                "status": status,
                "completedAt": now_iso(),
                "duplicate": False,
                "rejection": rejection,
            })
            return

    def _next_rev(self) -> int:
        self.revision += 1
        return self.revision

    async def close(self) -> None:
        self.closing = True
        for task in self.restore_tasks:
            task.cancel()
        if self.ws is not None and not self.ws.closed:
            try:
                await self.ws.close()
            except Exception:
                pass
        if self.task is not None:
            self.task.cancel()
            try:
                await self.task
            except (asyncio.CancelledError, Exception):
                pass


class IntegrationEnv:
    def __init__(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-remote-hub-it-")
        self.root = Path(self.tmp.name)
        # Serve the process-wide actual remote snapshot.
        self.remote_snapshot = REMOTE_SNAPSHOT_DIR
        self.pki = generate_test_pki(self.root / "pki")
        self.port = free_port()
        self.config = HubConfig(
            public_origin=f"https://localhost:{self.port}",
            bind_hosts=("127.0.0.1",),
            bind_port=self.port,
            data_dir=self.root / "data",
            remote_dir=self.remote_snapshot,
            tls_cert=self.pki["server_cert"],
            tls_key=self.pki["server_key"],
            client_ca_cert=self.pki["ca_cert"],
            client_ca_key=self.pki["ca_key"],
            timing=Timing(),
        )
        self.server = HubServer(self.config)
        self.base = f"https://localhost:{self.port}"
        self.browser_ssl = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        self.http: aiohttp.ClientSession | None = None
        self.console_http: aiohttp.ClientSession | None = None
        self.console_token = ""
        self.tvs: list[dict[str, Any]] = []
        self.actors: list[TVActor] = []
        self.node_calls: list[dict[str, Any]] = []

    async def start(self) -> None:
        await self.server.start()
        self.http = aiohttp.ClientSession(cookie_jar=aiohttp.DummyCookieJar())
        self.console_http = aiohttp.ClientSession(
            connector=aiohttp.UnixConnector(path=str(self.config.effective_console_socket)),
        )
        self.console_token = self.config.effective_console_token_file.read_text(encoding="utf-8").strip()

    async def stop(self) -> None:
        for actor in self.actors:
            await actor.close()
        self.actors.clear()
        if self.http is not None:
            await self.http.close()
            self.http = None
        if self.console_http is not None:
            await self.console_http.close()
            self.console_http = None
        await self.server.stop()
        self.tmp.cleanup()

    async def __aenter__(self) -> "IntegrationEnv":
        await self.start()
        return self

    async def __aexit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        await self.stop()

    async def console(self, method: str, path: str, *, json_body: Any = None) -> tuple[int, Any]:
        assert self.console_http is not None
        headers = {"X-Masach-Console-Session": self.console_token}
        kwargs: dict[str, Any] = {"headers": headers}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.console_http.request(method, "http://localhost" + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body

    async def request(
        self,
        method: str,
        path: str,
        *,
        ssl_ctx: ssl.SSLContext | None = None,
        cookie: str | None = None,
        csrf: str | None = None,
        origin: str | None = None,
        headers: dict[str, str] | None = None,
        json_body: Any = None,
    ) -> tuple[int, Any, dict[str, str], list[str]]:
        assert self.http is not None
        hdrs = dict(headers or {})
        if cookie is not None:
            hdrs["Cookie"] = f"{COOKIE_NAME}={cookie}"
        if csrf is not None:
            hdrs["X-Masach-CSRF"] = csrf
        if origin is not None:
            hdrs["Origin"] = origin
        kwargs: dict[str, Any] = {"headers": hdrs, "ssl": ssl_ctx or self.browser_ssl}
        if json_body is not None:
            kwargs["json"] = json_body
        async with self.http.request(method, self.base + path, **kwargs) as resp:
            raw = await resp.read()
            try:
                body = json.loads(raw.decode("utf-8")) if raw else None
            except Exception:
                body = raw.decode("utf-8", errors="replace")
            return resp.status, body, dict(resp.headers), resp.headers.getall("Set-Cookie", [])

    async def enroll_tv(self, room_name: str, instance_id: str) -> dict[str, Any]:
        status, inv = await self.console("POST", "/v1/console/invitations", json_body={
            "protocolVersion": "1.0", "roomName": room_name,
        })
        if status != 201:
            raise RuntimeError(f"invitation failed: {status} {inv}")
        key, jwk = gen_key_jwk()
        status, challenge, _, _ = await self.request("POST", "/v1/pairings/challenges", json_body={
            "protocolVersion": "1.0", "purpose": "tv_claim",
        })
        if status != 201:
            raise RuntimeError(f"tv challenge failed: {status} {challenge}")
        transcript = pairing_transcript(
            challenge["challengeId"], challenge["nonce"], challenge["purpose"], inv["code"],
        )
        claim_body = {
            "protocolVersion": "1.0",
            "kind": "tv",
            "code": inv["code"],
            "challengeId": challenge["challengeId"],
            "clientPublicKey": jwk,
            "proof": sign_proof(key, transcript),
            "tvInfo": {
                "versionName": "2.0.0", "versionCode": 3,
                "channel": "stable", "gitRevision": "abcdef0",
            },
        }
        status, claim, _, _ = await self.request("POST", "/v1/pairings/claim", json_body=claim_body)
        if status != 202:
            raise RuntimeError(f"tv claim failed: {status} {claim}")
        status, decision = await self.console(
            "POST", f"/v1/console/pairing-claims/{claim['claimId']}/decision",
            json_body={
                "protocolVersion": "1.0", "decision": "approve",
                "verificationNumber": claim["verificationNumber"],
            },
        )
        if status != 200:
            raise RuntimeError(f"tv console decision failed: {status} {decision}")
        status, polled, _, _ = await self.request(
            "POST", f"/v1/pairings/claims/{claim['claimId']}/status",
            json_body={"protocolVersion": "1.0", "pollSecret": claim["pollSecret"]},
        )
        if status != 200 or polled["status"] != "approved":
            raise RuntimeError(f"tv poll failed: {status} {polled}")
        enrollment = polled["enrollment"]
        folder = self.root / f"tv_{len(self.tvs)}"
        folder.mkdir(parents=True, exist_ok=True)
        cert_path = folder / "client_cert.pem"
        key_path = folder / "client_key.pem"
        cert_path.write_text(enrollment["certificateChainPem"][0], encoding="ascii")
        key_path.write_bytes(key.private_bytes(
            serialization.Encoding.PEM,
            serialization.PrivateFormat.PKCS8,
            serialization.NoEncryption(),
        ))
        ssl_ctx = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        ssl_ctx.load_cert_chain(str(cert_path), str(key_path))
        tv = {
            "device_id": enrollment["deviceId"],
            "room_id": enrollment["roomId"],
            "room_name": room_name,
            "instance_id": instance_id,
            "enrollment": enrollment,
            "key": key,
            "jwk": jwk,
            "cert_path": cert_path,
            "key_path": key_path,
            "ssl": ssl_ctx,
        }
        self.tvs.append(tv)
        return tv

    async def add_tv_actor(self, tv: dict[str, Any]) -> TVActor:
        actor = TVActor(self, tv)
        await actor.connect()
        self.actors.append(actor)
        return actor

    async def run_node(self, scenario: str, timeout: float = 90.0) -> dict[str, Any]:
        config = {
            "publicOrigin": self.base,
            "connectHost": "127.0.0.1",
            "caPath": str(self.pki["ca_cert"]),
            "tvs": [
                {
                    "deviceId": tv["device_id"],
                    "roomId": tv["room_id"],
                    "roomName": tv["room_name"],
                    "instanceId": tv["instance_id"],
                    "certPath": str(tv["cert_path"]),
                    "keyPath": str(tv["key_path"]),
                }
                for tv in self.tvs
            ],
        }
        config_path = self.root / f"driver-{scenario}-{time.time_ns()}.json"
        config_path.write_text(json.dumps(config), encoding="utf-8")
        node_bin = os.environ.get("NODE_BIN") or shutil.which("node")
        if not node_bin:
            raise RuntimeError("node executable not found")
        proc = await asyncio.create_subprocess_exec(
            node_bin,
            str(DRIVER),
            scenario,
            str(config_path),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env={**os.environ, "MASACH_REMOTE_DIR": str(self.remote_snapshot)},
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise AssertionError(f"node driver timeout for {scenario}")
        out_text = stdout.decode("utf-8", errors="replace")
        err_text = stderr.decode("utf-8", errors="replace")
        try:
            result = json.loads(out_text) if out_text else None
        except Exception:
            result = None
        self.node_calls.append({
            "scenario": scenario,
            "returncode": proc.returncode,
            "stdout": out_text,
            "stderr": err_text,
            "result": result,
        })
        if proc.returncode != 0 or not isinstance(result, dict):
            raise AssertionError(
                f"node driver {scenario} failed (rc={proc.returncode})\nSTDERR:\n{err_text}\nSTDOUT:\n{out_text[:2000]}"
            )
        return result


# ---------------------------------------------------------------------------
# Android CommandWireParser / CommandGate harness compilation
# ---------------------------------------------------------------------------

_ANDROID_HARNESS: dict[str, Any] | None = None


def _gradle_cache_root() -> Path:
    return Path.home() / ".gradle/caches/modules-2/files-2.1"


def _find_jar(module: str, artifact: str, preferred_version: str | None = None) -> Path:
    root = _gradle_cache_root() / module / artifact
    candidates = sorted(root.glob("*/*/*.jar")) if root.exists() else []
    # Prefer real JVM/runtime jars over KMP metadata-only `-all` jars or docs jars.
    regular = [
        p for p in candidates
        if not p.name.endswith(("-all.jar", "-sources.jar", "-javadoc.jar"))
    ]
    if regular:
        candidates = regular
    if preferred_version:
        matching = [p for p in candidates if p.parent.parent.name == preferred_version]
        if matching:
            return matching[-1]
    if not candidates:
        # Wrapper distribution also ships some compiler/stdlib jars.
        wrapper = Path.home() / ".gradle/wrapper/dists"
        alt = sorted(wrapper.glob(f"**/{artifact}-*.jar"))
        if alt:
            return alt[-1]
        raise RuntimeError(f"required Kotlin jar not found in local Gradle cache: {module}/{artifact}")
    return candidates[-1]


def _ensure_android_harness() -> dict[str, Any]:
    global _ANDROID_HARNESS
    if _ANDROID_HARNESS is not None:
        return _ANDROID_HARNESS
    compiler_env = os.environ.get("MASACH_KOTLIN_COMPILER_JAR")
    if compiler_env:
        compiler = Path(compiler_env)
    else:
        compiler = _find_jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable")
    version = compiler.parent.parent.name
    stdlib = _find_jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    script_runtime = _find_jar("org.jetbrains.kotlin", "kotlin-script-runtime", version)
    daemon = _find_jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", version)
    coroutines = _find_jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm")
    annotations = _find_jar("org.jetbrains", "annotations")
    trove = _find_jar("org.jetbrains.intellij.deps", "trove4j") if (
        (_gradle_cache_root() / "org.jetbrains.intellij.deps/trove4j").exists()
    ) else Path()
    cp_parts = [compiler, stdlib, script_runtime, daemon, coroutines, annotations]
    if trove.is_file():
        cp_parts.append(trove)
    existing = [str(p) for p in cp_parts if p.is_file()]
    if len(existing) < 5:
        raise RuntimeError("Kotlin compiler classpath incomplete for Android wire harness")
    actual_sources = sorted(ANDROID_COMMANDS_DIR.glob("*.kt"))
    if not actual_sources:
        raise RuntimeError(f"Android command sources not found: {ANDROID_COMMANDS_DIR}")
    digest_input = hashlib.sha256()
    digest_input.update(version.encode("utf-8"))
    for source in [*actual_sources, ANDROID_HARNESS_SOURCE]:
        digest_input.update(source.name.encode("utf-8"))
        digest_input.update(b"\0")
        digest_input.update(source.read_bytes())
        digest_input.update(b"\0")
    digest = digest_input.hexdigest()[:24]
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else Path(tempfile.gettempdir())
    cache_root = work_base / "masach-android-wire-cache"
    cache_root.mkdir(parents=True, exist_ok=True)
    cached_build = cache_root / digest
    out_dir = cached_build / "classes"
    if not (out_dir / "AndroidWireCheckKt.class").is_file():
        temp_build = Path(tempfile.mkdtemp(prefix="build-", dir=str(cache_root)))
        temp_classes = temp_build / "classes"
        temp_classes.mkdir()
        compiler_cp = ":".join(existing)
        cmd = [
            shutil.which("java") or "java",
            "-cp", compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-reflect", "-no-stdlib",
            "-cp", str(stdlib),
            "-d", str(temp_classes),
            *[str(p) for p in actual_sources],
            str(ANDROID_HARNESS_SOURCE),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=120)
        if proc.returncode != 0:
            shutil.rmtree(temp_build, ignore_errors=True)
            raise RuntimeError(
                "failed to compile actual Android remote/commands sources with Kotlin harness:\n"
                f"{proc.stdout}\n{proc.stderr}"
            )
        try:
            os.replace(temp_build, cached_build)
        except OSError:
            shutil.rmtree(temp_build, ignore_errors=True)
            if not (out_dir / "AndroidWireCheckKt.class").is_file():
                raise
    java_cp = f"{out_dir}:{stdlib}"
    _ANDROID_HARNESS = {
        "dir": cached_build,
        "java_cp": java_cp,
        "main_class": "AndroidWireCheckKt",
        "java": shutil.which("java") or "java",
    }
    return _ANDROID_HARNESS


def run_android_parse(frames: list[tuple[str, str]]) -> dict[str, dict[str, Any]]:
    harness = _ensure_android_harness()
    if not frames:
        return {}
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else None
    work = Path(tempfile.mkdtemp(prefix="masach-wire-parse-", dir=str(work_base) if work_base else None))
    try:
        input_file = work / "frames.tsv"
        lines = []
        for label, raw in frames:
            encoded = base64.b64encode(raw.encode("utf-8")).decode("ascii")
            lines.append(f"{label}\t{encoded}")
        input_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
        proc = subprocess.run(
            [harness["java"], "-cp", harness["java_cp"], harness["main_class"], "parse", str(input_file)],
            capture_output=True, text=True, timeout=30,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"Android parse harness failed: {proc.stdout}\n{proc.stderr}")
        results: dict[str, dict[str, Any]] = {}
        for line in proc.stdout.splitlines():
            if not line.strip():
                continue
            parts = line.split("\t")
            if len(parts) < 3:
                continue
            results[parts[0]] = {"ok": parts[1] == "OK", "detail": parts[2]}
        return results
    finally:
        shutil.rmtree(work, ignore_errors=True)


def run_android_mixed(
    frames: list[tuple[str, str, str]],
    *,
    role_wire: str,
    connection_id: str,
    instance_id: str,
    approved_packages: set[str],
) -> dict[str, Any]:
    harness = _ensure_android_harness()
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else None
    work = Path(tempfile.mkdtemp(prefix="masach-wire-mixed-", dir=str(work_base) if work_base else None))
    try:
        input_file = work / "mixed.tsv"
        lines = []
        for label, origin_role, raw in frames:
            encoded = base64.b64encode(raw.encode("utf-8")).decode("ascii")
            lines.append(f"{label}\t{origin_role}\t{encoded}")
        input_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
        proc = subprocess.run(
            [
                harness["java"], "-cp", harness["java_cp"], harness["main_class"], "mixed",
                str(input_file), role_wire, connection_id, instance_id,
                ",".join(sorted(approved_packages)),
            ],
            capture_output=True, text=True, timeout=30,
        )
        if proc.returncode != 0:
            raise RuntimeError(f"Android mixed harness failed: {proc.stdout}\n{proc.stderr}")
        decisions: dict[str, dict[str, Any]] = {}
        counters: dict[str, str] = {}
        for line in proc.stdout.splitlines():
            if not line.strip():
                continue
            parts = line.split("\t")
            if parts[0] == "__counters__":
                for item in parts[1:]:
                    if "=" in item:
                        key, value = item.split("=", 1)
                        counters[key] = value
                continue
            if len(parts) < 4:
                continue
            label, origin_role, decision_type = parts[0], parts[1], parts[2]
            fields: dict[str, str] = {}
            for item in parts[3:]:
                if "=" in item:
                    key, value = item.split("=", 1)
                    fields[key] = value
            decisions[label] = {
                "originRole": origin_role,
                "decision": decision_type,
                "fields": fields,
            }
        return {"decisions": decisions, "counters": counters}
    finally:
        shutil.rmtree(work, ignore_errors=True)
