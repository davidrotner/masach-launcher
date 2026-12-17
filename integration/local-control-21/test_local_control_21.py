"""Independent integration verification for SPEC D3 local control and 2.2 image transfer overlap.

Runs the actual loopback hub + actual remote JS modules (snapshot from
integration/remote-hub/harness.py) against synthetic mTLS TVs. No Gradle/JVM,
real devices, browser automation, external network, production keys or
services are used. Android behavior is checked by static source inspection and
wire-shape parity only (no Kotlin compilation in this task).
"""
from __future__ import annotations

import asyncio
import base64
import copy
import hashlib
import json
import os
import re
import shutil
import ssl
import struct
import sys
import tempfile
import time
import unittest
import zlib
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
REMOTE_HUB_DIR = HERE.parent / "remote-hub"
for path in (str(REPO_ROOT), str(REMOTE_HUB_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

from harness import (  # noqa: E402
    IntegrationEnv,
    REMOTE_SNAPSHOT_DIR,
    TVActor,
    free_port,
    now_iso,
)
from hub.config import HubConfig, Timing  # noqa: E402
from hub.server import HubServer  # noqa: E402
from hub.tests.support import local_2_1_capabilities, state_payload  # noqa: E402
from hub.tls_dev import generate_test_pki  # noqa: E402

DRIVER = HERE / "local21_driver.mjs"
PNG_B64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII="
PNG_RAW = base64.b64decode(PNG_B64)


def local21_transfer_caps() -> dict[str, Any]:
    caps = local_2_1_capabilities()
    caps["profile"] = {"etag": True, "revision": True, "atomicCommit": True}
    caps["transfers"] = {"supported": True, "images": True, "video": False}
    return caps


def synthetic_png(width: int = 8, height: int = 6) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return (
            struct.pack(">I", len(data))
            + kind
            + data
            + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
        )

    rows = bytearray()
    for y in range(height):
        rows.append(0)
        for x in range(width):
            rows += bytes(((x * 31 + y * 17) % 256, (x * 7 + y * 53) % 256, (x * 11 + y * 3) % 256))
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(bytes(rows), 6))
        + chunk(b"IEND", b"")
    )


def screenshot_upload_payload(
    tv: dict[str, Any],
    request_id: str,
    *,
    raw: bytes = PNG_RAW,
    image_b64: str = PNG_B64,
    **overrides: Any,
) -> dict[str, Any]:
    body: dict[str, Any] = {
        "protocolVersion": "1.0",
        "requestId": request_id,
        "deviceId": tv["device_id"],
        "instanceId": tv["instance_id"],
        "capturedAt": now_iso(),
        "format": "png",
        "width": 1,
        "height": 1,
        "bytes": len(raw),
        "sha256": hashlib.sha256(raw).hexdigest(),
        "imageBase64": image_b64,
        "physicalRemoteConfirmed": True,
        "approvalChannel": "physical_remote_local_modal",
        "foreground": "home",
        "captureScope": "masach_home_window",
        "protectedContentExcluded": True,
        "externalAppExcluded": True,
    }
    body.update(overrides)
    return body


class LocalIntegrationEnv(IntegrationEnv):
    """Same loopback IntegrationEnv with configurable Timing for short TTL tests."""

    def __init__(self, timing: Timing | None = None) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-local21-it-")
        self.root = Path(self.tmp.name)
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
            timing=timing or Timing(),
        )
        self.server = HubServer(self.config)
        self.base = f"https://localhost:{self.port}"
        self.browser_ssl = ssl.create_default_context(cafile=str(self.pki["ca_cert"]))
        self.http = None
        self.console_http = None
        self.console_token = ""
        self.tvs = []
        self.actors = []
        self.node_calls = []


class LocalActor(TVActor):
    """Synthetic mTLS TV with 2.1 + 2.2 capabilities and explicit state helpers."""

    def __init__(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        *,
        initial_focus: str | None = None,
        initial_transfer_caps: bool = True,
    ) -> None:
        super().__init__(env, tv)
        self.caps = local21_transfer_caps() if initial_transfer_caps else local_2_1_capabilities()
        self.local_field = (
            {"token": "nickname", "focusId": initial_focus} if initial_focus else None
        )
        self.held_field_requests: set[str] = set()
        self.received_field_frames: list[dict[str, Any]] = []
        self.auto_ack_fields = True

    async def connect(self) -> None:
        self.ws = await self.env.http.ws_connect(
            f"wss://localhost:{self.env.port}/v1/tv", ssl=self.tv["ssl"],
        )
        hello = {
            "type": "hello",
            "protocolVersion": "1.0",
            "supportedProtocol": {"min": "1.0", "max": "1.0"},
            "instanceId": self.tv["instance_id"],
            "deviceId": self.tv["device_id"],
            "app": {
                "versionName": "2.2.0",
                "versionCode": 5,
                "channel": "stable",
                "gitRevision": "abcdef0",
            },
            "capabilities": self.caps,
            "stateRevision": 0,
            "sentAt": now_iso(),
        }
        await self.ws.send_str(json.dumps(hello, ensure_ascii=False))
        ack = await self.ws.receive_json(timeout=5)
        if ack.get("type") != "hello.ack":
            raise RuntimeError(f"TV hello failed: {ack}")
        self.connection_id = ack["connectionId"]
        self.hello_ack = ack
        await self.send_local_state(local_field=self.local_field)
        await asyncio.sleep(0.03)
        self.task = asyncio.create_task(self._receive_loop())

    async def send_local_state(
        self,
        *,
        foreground: str = "home",
        remote_status: str = "active",
        accepting: bool = True,
        reason: str | None = None,
        local_active: bool = False,
        approval_kind: str | None = None,
        local_field: dict[str, Any] | None | object = ...,
        revision: int | None = None,
    ) -> None:
        if revision is None:
            self.revision += 1
            revision = self.revision
        else:
            self.revision = max(self.revision, revision)
        if local_field is ...:
            local_field = self.local_field
        if foreground == "home" and not local_active and local_field is not None:
            self.local_field = local_field
        else:
            self.local_field = local_field if isinstance(local_field, dict) else None
        msg = state_payload(
            self.tv["device_id"],
            self.tv["instance_id"],
            revision=revision,
            foreground=foreground,
            remote_status=remote_status,
            accepting=accepting,
            reason=reason,
            local_active=local_active,
            approval_kind=approval_kind,
            capabilities=self.caps,
            local_field=local_field,
            include_local_field=True,
        )
        await self.send_json(msg)

    async def _handle_frame(self, data: dict[str, Any]) -> None:
        kind = data.get("type")
        if kind == "command" and data.get("action") == "field.type":
            self.received_field_frames.append(data)
            request_id = data.get("requestId")
            if not self.auto_ack_fields or request_id in self.held_field_requests:
                return
            await self.send_json({
                "type": "command.result",
                "protocolVersion": "1.0",
                "deviceId": self.tv["device_id"],
                "instanceId": self.tv["instance_id"],
                "requestId": request_id,
                "sequence": data["sequence"],
                "status": "applied",
                "completedAt": now_iso(),
                "duplicate": False,
                "result": {
                    "outcome": "field_typed",
                    "disposition": None,
                    "handedOff": False,
                },
                "rejection": None,
            })
            return
        if kind in ("screenshot.request", "transfer.ready", "transfer.approval_required"):
            return
        await super()._handle_frame(data)


class LocalControl21IntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self._temps: list[tempfile.TemporaryDirectory[str]] = []

    async def asyncTearDown(self) -> None:
        for tmp in self._temps:
            tmp.cleanup()
        self._temps.clear()

    async def start_env(
        self,
        *,
        rooms: list[str] | None = None,
        timing: Timing | None = None,
    ) -> tuple[IntegrationEnv, list[dict[str, Any]]]:
        env = LocalIntegrationEnv(timing=timing)
        await env.start()
        self._env = env
        rooms = rooms or ["סלון"]
        tvs = []
        for index, room in enumerate(rooms):
            tvs.append(await env.enroll_tv(room, f"instance_local21_{index + 1:04d}"))
        self.addAsyncCleanup(self._stop_env, env)
        return env, tvs

    async def _stop_env(self, env: IntegrationEnv) -> None:
        await env.stop()

    async def run_driver(
        self,
        env: IntegrationEnv,
        scenario: str,
        *,
        fixture_path: Path | None = None,
        timeout: float = 90.0,
    ) -> dict[str, Any]:
        sync_dir = env.root / f"sync-{scenario}-{time.time_ns()}"
        sync_dir.mkdir(parents=True, exist_ok=True)
        config: dict[str, Any] = {
            "publicOrigin": env.base,
            "connectHost": "127.0.0.1",
            "caPath": str(env.pki["ca_cert"]),
            "workDir": str(sync_dir),
            "tvs": [
                {
                    "deviceId": tv["device_id"],
                    "roomId": tv["room_id"],
                    "roomName": tv["room_name"],
                    "instanceId": tv["instance_id"],
                    "certPath": str(tv["cert_path"]),
                    "keyPath": str(tv["key_path"]),
                }
                for tv in env.tvs
            ],
        }
        if fixture_path is not None:
            config["fixturePath"] = str(fixture_path)
        config_path = env.root / f"driver-{scenario}-{time.time_ns()}.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        node_bin = os.environ.get("NODE_BIN") or shutil.which("node")
        self.assertIsNotNone(node_bin)
        proc = await asyncio.create_subprocess_exec(
            node_bin,
            str(DRIVER),
            scenario,
            str(config_path),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            env={**os.environ, "MASACH_REMOTE_DIR": str(env.remote_snapshot)},
        )
        try:
            stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        except asyncio.TimeoutError:
            proc.kill()
            await proc.wait()
            raise AssertionError(f"local21 driver timeout for {scenario}")
        out_text = stdout.decode("utf-8", errors="replace")
        err_text = stderr.decode("utf-8", errors="replace")
        try:
            result = json.loads(out_text) if out_text else None
        except Exception:
            result = None
        if proc.returncode != 0 or not isinstance(result, dict):
            raise AssertionError(
                f"local21 driver {scenario} failed (rc={proc.returncode})\n"
                f"STDERR:\n{err_text}\nSTDOUT:\n{out_text[:4000]}"
            )
        return result

    @staticmethod
    def marker_dir_for(env: IntegrationEnv) -> Path:
        # Work dirs are unique per scenario; tests use the newest sync-* dir.
        dirs = sorted(env.root.glob("sync-*"), key=lambda p: p.stat().st_mtime_ns)
        if not dirs:
            raise AssertionError("no sync dir was created by driver")
        return dirs[-1]

    async def wait_marker(self, env: IntegrationEnv, name: str, timeout: float = 8.0) -> None:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            dirs = sorted(env.root.glob("sync-*"), key=lambda p: p.stat().st_mtime_ns)
            if dirs and (dirs[-1] / name).exists():
                return
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError(f"marker {name} not created in time")
            await asyncio.sleep(0.01)

    @staticmethod
    def write_marker(env: IntegrationEnv, name: str) -> None:
        dirs = sorted(env.root.glob("sync-*"), key=lambda p: p.stat().st_mtime_ns)
        if not dirs:
            raise AssertionError("no sync dir was created by driver")
        (dirs[-1] / name).write_text("1", encoding="utf-8")

    async def next_frame(
        self,
        actor: LocalActor,
        predicate: Any,
        *,
        start: int = 0,
        timeout: float = 6.0,
    ) -> tuple[int, dict[str, Any]]:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            for index in range(start, len(actor.frames)):
                frame = actor.frames[index]
                if isinstance(frame, dict) and predicate(frame):
                    return index + 1, frame
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError(f"frame not received in time; frames={actor.frames[-4:]}")
            await asyncio.sleep(0.01)

    async def wait_for(
        self,
        predicate: Any,
        *,
        timeout: float = 4.0,
        message: str = "condition not reached",
    ) -> None:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            if predicate():
                return
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError(message)
            await asyncio.sleep(0.01)

    async def upload_screenshot(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        request_id: str,
        **overrides: Any,
    ) -> tuple[int, Any, dict[str, str], list[str]]:
        return await env.request(
            "POST",
            f"/v1/tv/screenshots/{request_id}",
            ssl_ctx=tv["ssl"],
            json_body=screenshot_upload_payload(tv, request_id, **overrides),
        )

    # ------------------------------------------------------------------
    # D3 local field typing / blur / modal / role-room / UI rendering
    # ------------------------------------------------------------------
    async def test_local_field_capabilities_owner_typing_blur_and_remote_js(self) -> None:
        env, tvs = await self.start_env(timing=Timing(command_expiry_ms=160))
        tv = tvs[0]
        actor = LocalActor(env, tv, initial_focus="fld_focus_old_0001")
        await actor.connect()
        env.actors.append(actor)

        result = await self.run_driver(env, "local_controls")
        self.assertEqual(actor.hello_ack["hubCapabilities"]["localFieldTyping"], True)
        self.assertEqual(actor.hello_ack["hubCapabilities"]["homeScreenshot"], True)
        self.assertEqual(actor.hello_ack["hubCapabilities"]["transfers"], True)
        checks = result["checks"]
        self.assertTrue(checks["owner"]["localField"]["supported"])
        self.assertEqual(checks["owner"]["localField"]["maxTextLength"], 32)
        self.assertTrue(checks["owner"]["screenshot"]["supported"])
        self.assertTrue(checks["owner"]["canType"])
        self.assertTrue(checks["owner"]["canShot"])
        self.assertTrue(checks["owner"]["transferImage"]["supported"])
        self.assertFalse(checks["family"]["canType"])
        self.assertFalse(checks["family"]["canShot"])
        self.assertFalse(checks["guest"]["canType"])
        self.assertFalse(checks["guest"]["canShot"])
        self.assertFalse(checks["oldLocalFieldSupported"])
        self.assertFalse(checks["oldScreenshotSupported"])
        html = result["html"]
        self.assertTrue(html["ownerHasField"])
        self.assertTrue(html["ownerHasScreenshot"])
        self.assertTrue(html["ownerEscapedDraft"])
        self.assertTrue(html["ownerHasImage"])
        self.assertTrue(html["familyEmpty"])
        self.assertTrue(html["guestEmpty"])
        self.assertTrue(html["oldDisabled"])
        self.assertTrue(result["text"]["valid"]["ok"])
        self.assertTrue(result["text"]["empty"]["ok"])
        self.assertFalse(result["text"]["tooLong"]["ok"])
        self.assertFalse(result["text"]["control"]["ok"])

        applied = result["applied"]
        self.assertTrue(applied["submit"]["ok"], applied)
        self.assertEqual(applied["submit"]["value"]["status"], "accepted")
        self.assertTrue(applied["status"]["ok"], applied)
        self.assertEqual(applied["status"]["value"]["status"], "applied")
        self.assertEqual(applied["status"]["value"]["result"]["outcome"], "field_typed")
        self.assertEqual(applied["status"]["value"]["result"]["disposition"], None)
        self.assertFalse(applied["status"]["value"]["result"]["handedOff"])
        self.assertEqual(applied["outcome"], {"tone": "ok", "key": "field.applied"})
        self.assertNotIn("דנה", applied["statusJson"])
        self.assertEqual(applied["afterDevice"]["localField"], {
            "token": "nickname", "focusId": "fld_focus_old_0001",
        })
        self.assertEqual(result["familyType"]["error"]["status"], 403)
        self.assertEqual(result["familyType"]["error"]["code"], "forbidden")
        self.assertEqual(result["guestType"]["error"]["status"], 403)
        self.assertEqual(result["staleFocus"]["error"]["status"], 409)
        self.assertEqual(result["staleFocus"]["error"]["code"], "field_not_active")

        # Synthetic TV received the closed command with authenticated owner envelope.
        self.assertEqual(len(actor.received_field_frames), 1)
        frame = actor.received_field_frames[0]
        self.assertEqual(frame["action"], "field.type")
        self.assertEqual(frame["role"], "room_owner")
        self.assertTrue(frame["grantId"])
        self.assertEqual(frame["params"], {
            "fieldToken": "nickname",
            "focusId": "fld_focus_old_0001",
            "text": "דנה",
        })
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", frame), [])
        stored = env.server.hub.command_index[(tv["device_id"], "fld_req_apply_0001")]
        self.assertIsNone(stored.params, "hub must clear typed text after terminal result")
        audit_blob = json.dumps(env.server.hub.store.fetchall("SELECT * FROM audit"), ensure_ascii=False)
        self.assertNotIn("דנה", audit_blob)
        self.assertTrue(result["calls"])
        self.assertTrue(all(call["cache"] == "no-store" for call in result["calls"]))
        self.assertTrue(all(call["cacheControl"] == "no-store" for call in result["calls"]))

        # Blur test: hold the first field.type in-flight, blur, stale focus fails, new focus works.
        actor.held_field_requests.add("fld_blur_first_0001")
        start_len = len(actor.frames)
        node_task = asyncio.create_task(self.run_driver(env, "field_blur"))
        try:
            start_index, cmd = await self.next_frame(
                actor,
                lambda f: f.get("type") == "command" and f.get("requestId") == "fld_blur_first_0001",
                start=start_len,
            )
            self.assertEqual(cmd["action"], "field.type")
            await actor.send_local_state(
                local_field=None, revision=actor.revision + 1,
            )
            cancel_after = await self.next_frame(
                actor,
                lambda f: f.get("type") == "command.cancel"
                and f.get("requestId") == "fld_blur_first_0001",
                start=start_index,
            )
            cancel = cancel_after[1]
            self.assertEqual(cancel["reason"], "field_blurred")
            self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", cancel), [])
            await asyncio.sleep(0.05)
            await actor.send_local_state(
                local_field={"token": "nickname", "focusId": "fld_focus_new_0002"},
                revision=actor.revision + 1,
            )
            blur_result = await asyncio.wait_for(node_task, timeout=15)
        except Exception:
            node_task.cancel()
            raise
        self.assertTrue(blur_result["firstSubmit"]["ok"], blur_result)
        self.assertEqual(blur_result["firstStatus"]["value"]["status"], "cancelled")
        self.assertEqual(blur_result["firstOutcome"], {"tone": "warn", "key": "cmd.cancelled"})
        self.assertEqual(blur_result["stale"]["error"]["status"], 409)
        self.assertEqual(blur_result["stale"]["error"]["code"], "field_not_active")
        self.assertEqual(blur_result["newDeviceFocus"], {
            "token": "nickname", "focusId": "fld_focus_new_0002",
        })
        self.assertTrue(blur_result["second"]["submit"]["ok"], blur_result["second"])
        self.assertEqual(blur_result["second"]["status"]["value"]["status"], "applied")
        self.assertEqual(blur_result["second"]["outcome"], {"tone": "ok", "key": "field.applied"})
        stored_blur = env.server.hub.command_index[(tv["device_id"], "fld_blur_first_0001")]
        self.assertEqual(stored_blur.status, "cancelled")
        self.assertEqual(stored_blur.cancel_reason, "field_blurred")
        self.assertIsNone(stored_blur.params)
        self.assertEqual(len(actor.received_field_frames), 3)
        self.assertEqual(
            [frame["params"]["focusId"] for frame in actor.received_field_frames],
            ["fld_focus_old_0001", "fld_focus_old_0001", "fld_focus_new_0002"],
        )
        audit_after = json.dumps(env.server.hub.store.fetchall("SELECT * FROM audit"), ensure_ascii=False)
        self.assertNotIn("טיוטה", audit_after)
        self.assertNotIn("אחר", audit_after)

    # ------------------------------------------------------------------
    # Screenshot owner flow, physical modal, single delivery, role/room gates
    # ------------------------------------------------------------------
    async def test_screenshot_physical_flow_single_delivery_and_role_room_boundaries(self) -> None:
        env, tvs = await self.start_env(rooms=["סלון", "חדר שינה"])
        tv0 = tvs[0]
        actor = LocalActor(env, tv0)
        await actor.connect()
        env.actors.append(actor)

        node_task = asyncio.create_task(self.run_driver(env, "screenshot_owner_flow"))
        tv_task = asyncio.create_task(self._tv_owner_screenshot_side(env, tv0, actor))
        try:
            result = await asyncio.wait_for(node_task, timeout=30)
            await asyncio.wait_for(tv_task, timeout=15)
        except Exception:
            for task in (node_task, tv_task):
                task.cancel()
            raise

        screenshot_requests = [
            f for f in actor.frames if isinstance(f, dict) and f.get("type") == "screenshot.request"
        ]
        self.assertEqual(len(screenshot_requests), 1)
        # Validate the exact live emitted request with contracts.
        request_frame = screenshot_requests[0]
        self.assertEqual(request_frame["requestId"], "shot_flow_0001")
        self.assertEqual(request_frame["role"], "room_owner")
        self.assertEqual(request_frame["approvalMode"], "physical_remote_per_capture")
        self.assertEqual(request_frame["captureScope"], "masach_home_window")
        self.assertEqual(request_frame["format"], "png")
        self.assertEqual(request_frame["maxBytes"], 4194304)
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", request_frame), [])

        checks = result["domainChecks"]
        self.assertTrue(checks["ownerCanShot"])
        self.assertFalse(checks["familyCanShot"])
        self.assertFalse(checks["guestCanShot"])
        self.assertTrue(checks["familyHtmlEmpty"])
        self.assertTrue(checks["guestHtmlEmpty"])
        self.assertTrue(result["request"]["ok"], result)
        self.assertEqual(result["request"]["value"]["status"], "pending_approval")
        self.assertFalse(result["request"]["value"]["duplicate"])
        self.assertTrue(result["duplicate"]["ok"])
        self.assertTrue(result["duplicate"]["value"]["duplicate"])
        self.assertEqual(result["familyRequest"]["error"]["status"], 403)
        self.assertEqual(result["familyRequest"]["error"]["code"], "forbidden")
        self.assertEqual(result["guestRequest"]["error"]["status"], 403)
        self.assertEqual(result["foreignRequest"]["error"]["status"], 404)
        self.assertEqual(result["foreignRequest"]["error"]["code"], "not_found")
        self.assertEqual(result["mixedRequest"]["error"]["status"], 403)
        self.assertEqual(result["mixedRequest"]["error"]["code"], "forbidden")
        modal_state = result["modalDeviceState"]
        self.assertEqual(modal_state["foreground"], "approval_modal")
        self.assertEqual(modal_state["remote"]["status"], "approval_modal")
        self.assertFalse(modal_state["remote"]["acceptingCommands"])
        self.assertEqual(modal_state["localApproval"], {"active": True, "kind": "screenshot"})
        self.assertIsNone(modal_state.get("localField"))
        during = result["duringModal"]
        self.assertEqual(during["secondRequest"]["error"]["status"], 409)
        self.assertEqual(during["secondRequest"]["error"]["code"], "approval_modal_active")
        self.assertEqual(during["nav"]["error"]["status"], 409)
        self.assertEqual(during["nav"]["error"]["code"], "approval_modal_active")
        self.assertEqual(during["field"]["error"]["status"], 409)
        self.assertEqual(during["field"]["error"]["code"], "approval_modal_active")

        ready = result["readyPoll"]
        self.assertFalse(ready["timedOut"])
        self.assertTrue(ready["derived"]["valid"])
        self.assertEqual(ready["derived"]["status"], "ready")
        self.assertEqual(ready["raw"]["image"]["sha256"], hashlib.sha256(PNG_RAW).hexdigest())
        self.assertNotIn("imageBase64", json.dumps(ready["raw"]))
        self.assertNotIn(PNG_B64, json.dumps(ready["raw"]))
        for name in ("otherOwnerStatus", "otherOwnerContent", "familyStatus", "guestStatus"):
            self.assertFalse(result["otherReads"][name]["ok"], name)
            self.assertEqual(result["otherReads"][name]["error"]["status"], 404, name)
            self.assertEqual(result["otherReads"][name]["error"]["code"], "not_found", name)
        content = result["content"]
        self.assertTrue(content["ok"], content)
        self.assertTrue(content["valid"])
        self.assertEqual(content["image"]["mimeType"], "image/png")
        self.assertEqual(content["image"]["bytes"], len(PNG_RAW))
        self.assertEqual(content["image"]["width"], 1)
        self.assertEqual(content["image"]["height"], 1)
        self.assertEqual(content["image"]["sha256"], hashlib.sha256(PNG_RAW).hexdigest())
        self.assertGreater(content["image"]["dataUrlLength"], len(PNG_B64))
        self.assertEqual(result["secondContent"]["error"]["status"], 409)
        self.assertEqual(result["secondContent"]["error"]["code"], "conflict")
        delivered = result["deliveredStatus"]["value"]
        self.assertEqual(delivered["status"], "delivered")
        self.assertIsNone(delivered["image"])
        self.assertIsNone(delivered["rejection"])
        rec = env.server.hub.screenshots[(tv0["device_id"], "shot_flow_0001")]
        self.assertEqual(rec.status, "delivered")
        self.assertIsNone(rec.image)
        self.assertIsNone(rec.meta)
        self.assertTrue(result["allCallsHaveNoStore"])
        calls = result["calls"]
        self.assertTrue(calls)
        for call in calls:
            self.assertEqual(call["cache"], "no-store", call)
            self.assertEqual(call["cacheControl"], "no-store", call)
        content_calls = [c for c in calls if c["method"] == "GET" and c["path"].endswith("/content")]
        self.assertEqual(len(content_calls), 2)
        self.assertEqual(content_calls[0]["status"], 200)
        self.assertTrue(content_calls[0]["contentType"].startswith("application/json"))
        self.assertEqual(content_calls[1]["status"], 409)
        # Metadata/content must not be in audit or SQLite logs.
        audit_blob = json.dumps(env.server.hub.store.fetchall("SELECT * FROM audit"), ensure_ascii=False)
        self.assertNotIn(PNG_B64, audit_blob)
        self.assertNotIn("shot_flow_0001", audit_blob)

    async def _tv_owner_screenshot_side(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        actor: LocalActor,
    ) -> None:
        index, frame = await self.next_frame(
            actor,
            lambda f: f.get("type") == "screenshot.request"
            and f.get("requestId") == "shot_flow_0001",
        )
        await self.wait_marker(env, "shot_requests_done")
        await actor.send_local_state(
            foreground="approval_modal",
            remote_status="approval_modal",
            accepting=False,
            reason="approval_modal_active",
            local_active=True,
            approval_kind="screenshot",
            local_field=None,
            revision=actor.revision + 1,
        )
        await self.wait_marker(env, "modal_checked")
        # Structural negative checks while the request is still pending.
        status, err, _, _ = await self.upload_screenshot(
            env, tv, "shot_flow_0001", sha256="0" * 64,
        )
        self.assertEqual(status, 400, err)
        status, err, _, _ = await self.upload_screenshot(
            env, tv, "shot_flow_0001", protectedContentExcluded=False,
        )
        self.assertEqual(status, 400, err)
        status, err, _, _ = await self.upload_screenshot(
            env, tv, "shot_flow_0001", externalAppExcluded=False,
        )
        self.assertEqual(status, 400, err)
        status, up, headers, _ = await self.upload_screenshot(env, tv, "shot_flow_0001")
        self.assertEqual(status, 200, up)
        self.assertEqual(up["status"], "ready")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(env.server.hub.contracts.errors(
            "screenshot.schema.json#/$defs/ScreenshotUploadResponse", up,
        ), [])
        await actor.send_local_state(
            local_field=None, revision=actor.revision + 1,
        )

    # ------------------------------------------------------------------
    # TTL / rejection / cancellation / no-store with remote JS polling
    # ------------------------------------------------------------------
    async def test_screenshot_timeout_delivery_ttl_external_reject_and_disconnect(self) -> None:
        env, tvs = await self.start_env(timing=Timing(
            screenshot_approval_timeout_ms=500,
            screenshot_delivery_ttl_seconds=0.5,
            command_expiry_ms=160,
        ))
        tv = tvs[0]
        actor = LocalActor(env, tv)
        await actor.connect()
        env.actors.append(actor)
        stop_event = asyncio.Event()
        watcher = asyncio.create_task(self._screenshot_ttl_watcher(env, tv, actor, stop_event))
        node_task = asyncio.create_task(self.run_driver(env, "screenshot_ttl_flow"))
        try:
            result = await asyncio.wait_for(node_task, timeout=30)
        except Exception:
            node_task.cancel()
            raise
        finally:
            await asyncio.sleep(0.05)
            stop_event.set()
            await asyncio.wait_for(watcher, timeout=5)

        self.assertTrue(result["timeoutRequest"]["ok"], result)
        timeout = result["timeout"]
        self.assertFalse(timeout["timedOut"])
        self.assertTrue(timeout["derived"]["valid"])
        self.assertEqual(timeout["derived"]["status"], "expired")
        self.assertEqual(timeout["derived"]["rejection"]["code"], "approval_expired")
        self.assertEqual(timeout["raw"]["image"], None)
        self.assertEqual(timeout["raw"]["completedAt"] is not None, True)
        self.assertEqual(
            env.server.hub.contracts.errors(
                "screenshot.schema.json#/$defs/ScreenshotStatusResponse", timeout["raw"],
            ),
            [],
        )

        ready = result["ttlReady"]
        self.assertFalse(ready["timedOut"], ready)
        self.assertTrue(ready["derived"]["valid"])
        self.assertEqual(ready["derived"]["status"], "ready")
        expired = result["ttlExpired"]
        self.assertFalse(expired["timedOut"], expired)
        self.assertEqual(expired["derived"]["status"], "expired")
        self.assertEqual(expired["derived"]["rejection"]["code"], "delivery_expired")
        self.assertEqual(expired["derived"]["image"], None)
        self.assertEqual(result["ttlContent"]["error"]["status"], 409)
        self.assertEqual(result["ttlContent"]["error"]["code"], "conflict")
        rec_ttl = env.server.hub.screenshots[(tv["device_id"], "shot_ttl_0001")]
        self.assertEqual(rec_ttl.status, "expired")
        self.assertIsNone(rec_ttl.image)
        self.assertIsNone(rec_ttl.meta)

        external = result["external"]
        self.assertFalse(external["timedOut"], external)
        self.assertEqual(external["derived"]["status"], "rejected")
        self.assertEqual(external["derived"]["rejection"]["code"], "external_app")

        back = result["back"]
        self.assertFalse(back["timedOut"], back)
        self.assertEqual(back["derived"]["status"], "rejected")
        self.assertEqual(back["derived"]["rejection"]["code"], "approval_rejected")

        disconnect = result["disconnect"]
        self.assertFalse(disconnect["timedOut"], disconnect)
        self.assertEqual(disconnect["derived"]["status"], "cancelled")
        self.assertEqual(disconnect["derived"]["rejection"]["code"], "cancelled")
        self.assertEqual(result["disconnectContent"]["error"]["status"], 409)
        rec_disc = env.server.hub.screenshots[(tv["device_id"], "shot_disc_0001")]
        self.assertEqual(rec_disc.status, "cancelled")
        self.assertIsNone(rec_disc.image)
        self.assertTrue(result["allCallsHaveNoStore"])
        for call in result["calls"]:
            self.assertEqual(call["cache"], "no-store", call)
            self.assertEqual(call["cacheControl"], "no-store", call)
        # All emitted screenshot.request frames are schema-valid.
        requests = [f for f in actor.frames if f.get("type") == "screenshot.request"]
        self.assertEqual(
            [f["requestId"] for f in requests],
            ["shot_timeout_0001", "shot_ttl_0001", "shot_external_0001", "shot_back_0001", "shot_disc_0001"],
        )
        for frame in requests:
            self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", frame), [], frame)

    async def _screenshot_ttl_watcher(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        actor: LocalActor,
        stop_event: asyncio.Event,
    ) -> None:
        processed: set[str] = set()
        while not stop_event.is_set():
            for frame in list(actor.frames):
                if not isinstance(frame, dict) or frame.get("type") != "screenshot.request":
                    continue
                request_id = frame.get("requestId")
                if request_id in processed:
                    continue
                processed.add(request_id)
                if request_id == "shot_ttl_0001":
                    status, body, _, _ = await self.upload_screenshot(env, tv, request_id)
                    self.assertEqual(status, 200, body)
                elif request_id == "shot_external_0001":
                    await actor.send_local_state(
                        foreground="external_app",
                        remote_status="paused",
                        accepting=False,
                        reason="home_not_foreground",
                        local_field=None,
                        revision=actor.revision + 1,
                    )
                    await asyncio.sleep(0.12)
                    await actor.send_local_state(
                        local_field=None, revision=actor.revision + 1,
                    )
                elif request_id == "shot_back_0001":
                    await actor.send_json({
                        "type": "screenshot.result",
                        "protocolVersion": "1.0",
                        "deviceId": tv["device_id"],
                        "instanceId": tv["instance_id"],
                        "requestId": request_id,
                        "status": "rejected",
                        "completedAt": now_iso(),
                        "duplicate": False,
                        "rejection": {"code": "approval_rejected", "retryable": True},
                    })
                elif request_id == "shot_disc_0001":
                    status, body, _, _ = await self.upload_screenshot(env, tv, request_id)
                    self.assertEqual(status, 200, body)
                    await asyncio.sleep(0.03)
                    actor.closing = True
                    if actor.ws is not None:
                        await actor.ws.close()
            await asyncio.sleep(0.01)

    # ------------------------------------------------------------------
    # Stale screenshot approval vs private owner transfer arrival
    # ------------------------------------------------------------------
    async def test_owner_transfer_ready_arrives_while_screenshot_approval_is_pending(self) -> None:
        env, tvs = await self.start_env(timing=Timing(
            screenshot_approval_timeout_ms=5000,
            screenshot_delivery_ttl_seconds=5.0,
        ))
        tv = tvs[0]
        actor = LocalActor(env, tv)
        await actor.connect()
        env.actors.append(actor)
        fixture_dir = Path(tempfile.mkdtemp(prefix="masach-local21-fixture-"))
        self.addCleanup(lambda: shutil.rmtree(fixture_dir, ignore_errors=True))
        fixture_bytes = synthetic_png(8, 6)
        fixture_path = fixture_dir / "synthetic.png"
        fixture_path.write_bytes(fixture_bytes)

        node_task = asyncio.create_task(
            self.run_driver(env, "transfer_overlap", fixture_path=fixture_path),
        )
        side_task = asyncio.create_task(self._overlap_tv_side(env, tv, actor))
        try:
            result = await asyncio.wait_for(node_task, timeout=40)
            await asyncio.wait_for(side_task, timeout=15)
        except Exception:
            for task in (node_task, side_task):
                task.cancel()
            raise

        self.assertTrue(result["shotRequest"]["ok"], result)
        self.assertEqual(result["modalDeviceState"]["foreground"], "approval_modal")
        self.assertEqual(result["modalDeviceState"]["localApproval"]["kind"], "screenshot")
        self.assertTrue(result["createdValid"], result)
        self.assertEqual(result["upload"]["outcome"], "ready", result["upload"])
        self.assertIsNotNone(result["upload"]["receipt"])
        self.assertEqual(result["upload"]["receipt"]["targetDeviceId"], tv["device_id"])
        self.assertEqual(result["upload"]["receipt"]["sha256"], hashlib.sha256(fixture_bytes).hexdigest())
        self.assertIn("completing", result["stages"])

        # Hub emits transfer.ready only after the stale screenshot was cancelled.
        index, ready_frame = await self.next_frame(
            actor,
            lambda f: f.get("type") == "transfer.ready",
            timeout=5,
        )
        self.assertEqual(ready_frame["requesterRole"], "room_owner")
        self.assertEqual(ready_frame["roomId"], tv["room_id"])
        self.assertEqual(ready_frame["deviceId"], tv["device_id"])
        self.assertEqual(ready_frame["receipt"]["targetDeviceId"], tv["device_id"])
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", ready_frame), [])
        # Pending screenshot approval was cancelled before transfer.ready; bytes
        # are cleared and stale upload/delivery are refused.
        shot_rec = env.server.hub.screenshots[(tv["device_id"], "shot_overlap_0001")]
        self.assertEqual(shot_rec.status, "cancelled")
        self.assertEqual(shot_rec.rejection, {"code": "cancelled", "retryable": True})
        self.assertIsNone(shot_rec.image)
        self.assertIsNone(shot_rec.meta)
        self.assertEqual(result["derivedShot"]["status"], "cancelled")
        self.assertEqual(result["derivedShot"]["rejection"]["code"], "cancelled")
        self.assertEqual(result["derivedShot"]["image"], None)
        self.assertEqual(result["staleContent"]["error"]["status"], 409)
        self.assertEqual(result["staleContent"]["error"]["code"], "conflict")
        self.assertEqual(result["staleUpload"]["status"], 409)
        self.assertEqual(result["staleUpload"]["body"]["error"]["code"], "conflict")
        # After the TV leaves the stale modal the updated Home state is accepted.
        self.assertEqual(result["deviceAfterState"]["foreground"], "home")
        self.assertEqual(result["deviceAfterState"]["remote"]["status"], "active")
        self.assertEqual(result["deviceAfterState"]["localApproval"], {"active": False, "kind": None})
        self.assertIn(result["deviceAfterState"]["stateRevision"], (3, 4))
        # Private transfer content is fetchable only after isolation cancel.
        transfer_id = result["created"]["transferId"]
        async with env.http.request(
            "GET", f"{env.base}/v1/transfers/{transfer_id}/content", ssl=tv["ssl"],
        ) as resp:
            raw = await resp.read()
            self.assertEqual(resp.status, 200)
            self.assertEqual(raw, fixture_bytes)
            self.assertEqual(resp.headers.get("Cache-Control"), "no-store")
            self.assertEqual(resp.headers.get("Content-Type"), "application/octet-stream")

    async def _overlap_tv_side(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        actor: LocalActor,
    ) -> None:
        await self.next_frame(
            actor,
            lambda f: f.get("type") == "screenshot.request"
            and f.get("requestId") == "shot_overlap_0001",
        )
        await actor.send_local_state(
            foreground="approval_modal",
            remote_status="approval_modal",
            accepting=False,
            reason="approval_modal_active",
            local_active=True,
            approval_kind="screenshot",
            local_field=None,
            revision=actor.revision + 1,
        )
        # Once transfer.ready arrives while the stale screenshot modal was open,
        # the TV clears the modal and reports active Home.
        await self.next_frame(
            actor,
            lambda f: f.get("type") == "transfer.ready",
            timeout=8,
        )
        await actor.send_local_state(
            local_field=None,
            revision=actor.revision + 1,
        )
        await asyncio.sleep(0.04)
        self.write_marker(env, "overlap_tv_updated")

    # ------------------------------------------------------------------
    # Nickname focus blur + stale response before owner transfer.ready
    # ------------------------------------------------------------------
    async def test_owner_transfer_ready_blurs_nickname_focus_and_cancels_screenshot_before_frame(self) -> None:
        env, tvs = await self.start_env(timing=Timing(
            screenshot_approval_timeout_ms=5000,
            screenshot_delivery_ttl_seconds=5.0,
        ))
        tv = tvs[0]
        actor = LocalActor(env, tv, initial_focus="fld_overlap_old_0001")
        actor.auto_ack_fields = False
        await actor.connect()
        env.actors.append(actor)
        fixture_dir = Path(tempfile.mkdtemp(prefix="masach-local21-fixture-"))
        self.addCleanup(lambda: shutil.rmtree(fixture_dir, ignore_errors=True))
        fixture_bytes = synthetic_png(7, 4)
        fixture_path = fixture_dir / "synthetic-focus.png"
        fixture_path.write_bytes(fixture_bytes)

        node_task = asyncio.create_task(
            self.run_driver(env, "transfer_focus_overlap", fixture_path=fixture_path),
        )
        side_task = asyncio.create_task(self._focus_overlap_tv_side(env, tv, actor))
        try:
            result = await asyncio.wait_for(node_task, timeout=40)
            await asyncio.wait_for(side_task, timeout=15)
        except Exception:
            for task in (node_task, side_task):
                task.cancel()
            raise

        self.assertTrue(result["shotRequest"]["ok"], result)
        self.assertTrue(result["fieldSubmit"]["ok"], result["fieldSubmit"])
        self.assertEqual(result["fieldSubmit"]["value"]["status"], "accepted")
        self.assertTrue(result["createdValid"], result)
        self.assertEqual(result["upload"]["outcome"], "ready", result["upload"])
        self.assertEqual(result["fieldStatus"]["value"]["status"], "cancelled")
        self.assertEqual(result["fieldStatus"]["value"]["result"], None)
        self.assertEqual(result["fieldStatus"]["value"]["rejection"], None)
        self.assertEqual(result["staleFocus"]["error"]["status"], 409)
        self.assertEqual(result["staleFocus"]["error"]["code"], "field_not_active")
        rec = env.server.hub.screenshots[(tv["device_id"], "shot_focus_overlap_0001")]
        self.assertEqual(rec.status, "cancelled")
        self.assertEqual(rec.rejection, {"code": "cancelled", "retryable": True})
        self.assertIsNone(rec.image)
        self.assertIsNone(rec.meta)
        self.assertEqual(result["derivedShot"]["status"], "cancelled")
        self.assertEqual(result["derivedShot"]["rejection"]["code"], "cancelled")
        self.assertEqual(result["staleContent"]["error"]["status"], 409)
        self.assertEqual(result["staleContent"]["error"]["code"], "conflict")
        status, err, _, _ = await self.upload_screenshot(env, tv, "shot_focus_overlap_0001")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "conflict")
        self.assertEqual(result["deviceAfterState"]["foreground"], "home")
        self.assertEqual(result["deviceAfterState"]["remote"]["status"], "active")
        self.assertEqual(result["deviceAfterState"]["localField"], None)
        self.assertEqual(result["deviceAfterState"]["stateRevision"], 2)
        # Cancel frame arrived before transfer.ready; a late applied result is
        # rejected out_of_order and does not resurrect the cancelled command.
        frame_types = [f.get("type") for f in actor.frames if isinstance(f, dict)]
        cancel_index = next(
            i for i, f in enumerate(actor.frames)
            if isinstance(f, dict) and f.get("type") == "command.cancel"
            and f.get("requestId") == "fld_overlap_0001"
        )
        ready_index = next(
            i for i, f in enumerate(actor.frames)
            if isinstance(f, dict) and f.get("type") == "transfer.ready"
        )
        self.assertLess(cancel_index, ready_index, frame_types)
        cancel_frame = actor.frames[cancel_index]
        self.assertEqual(cancel_frame["reason"], "field_blurred")
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", cancel_frame), [])
        ready_frame = actor.frames[ready_index]
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", ready_frame), [])
        self.assertEqual(ready_frame["receipt"]["transferId"], result["created"]["transferId"])
        self.assertTrue(
            any(e.get("code") == "out_of_order" for e in actor.errors),
            actor.errors,
        )
        stored = env.server.hub.command_index[(tv["device_id"], "fld_overlap_0001")]
        self.assertEqual(stored.status, "cancelled")
        self.assertEqual(stored.cancel_reason, "field_blurred")
        self.assertIsNone(stored.params)
        audit_blob = json.dumps(env.server.hub.store.fetchall("SELECT * FROM audit"), ensure_ascii=False)
        self.assertNotIn("טיוטה", audit_blob)
        self.assertNotIn("אחר", audit_blob)
        transfer_id = result["created"]["transferId"]
        async with env.http.request(
            "GET", f"{env.base}/v1/transfers/{transfer_id}/content", ssl=tv["ssl"],
        ) as resp:
            raw = await resp.read()
            self.assertEqual(resp.status, 200)
            self.assertEqual(raw, fixture_bytes)
            self.assertEqual(resp.headers.get("Cache-Control"), "no-store")

    async def _focus_overlap_tv_side(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        actor: LocalActor,
    ) -> None:
        _, field_cmd = await self.next_frame(
            actor,
            lambda f: f.get("type") == "command"
            and f.get("requestId") == "fld_overlap_0001",
            timeout=8,
        )
        self.assertIn(field_cmd["action"], ("field.type",))
        cancel_index, cancel = await self.next_frame(
            actor,
            lambda f: f.get("type") == "command.cancel"
            and f.get("requestId") == "fld_overlap_0001",
            timeout=8,
        )
        ready_index, _ = await self.next_frame(
            actor,
            lambda f: f.get("type") == "transfer.ready",
            start=cancel_index,
            timeout=8,
        )
        self.assertLess(cancel_index, ready_index)
        self.assertEqual(cancel["reason"], "field_blurred")
        # Late physical-side result for the already-cancelled field command must
        # be rejected as out_of_order, not applied.
        await actor.send_json({
            "type": "command.result",
            "protocolVersion": "1.0",
            "deviceId": tv["device_id"],
            "instanceId": tv["instance_id"],
            "requestId": field_cmd["requestId"],
            "sequence": field_cmd["sequence"],
            "status": "applied",
            "completedAt": now_iso(),
            "duplicate": False,
            "result": {"outcome": "field_typed", "disposition": None, "handedOff": False},
            "rejection": None,
        })
        await self.wait_for(
            lambda: any(e.get("code") == "out_of_order" for e in actor.errors),
            timeout=4,
            message=f"no out_of_order for late field result; errors={actor.errors}",
        )
        await actor.send_local_state(local_field=None, revision=actor.revision + 1)
        await asyncio.sleep(0.04)
        self.write_marker(env, "focus_transfer_tv_done")

    # ------------------------------------------------------------------
    # Guest transfer approval cancellation + transfer_guest state update
    # ------------------------------------------------------------------
    async def test_guest_transfer_approval_cancels_screenshot_and_accepts_transfer_guest_state(self) -> None:
        env, tvs = await self.start_env(timing=Timing(
            screenshot_approval_timeout_ms=5000,
            transfer_guest_approval_seconds=5.0,
        ))
        tv = tvs[0]
        actor = LocalActor(env, tv)
        await actor.connect()
        env.actors.append(actor)
        fixture_dir = Path(tempfile.mkdtemp(prefix="masach-local21-fixture-"))
        self.addCleanup(lambda: shutil.rmtree(fixture_dir, ignore_errors=True))
        fixture_bytes = synthetic_png(6, 5)
        fixture_path = fixture_dir / "synthetic-guest.png"
        fixture_path.write_bytes(fixture_bytes)

        node_task = asyncio.create_task(
            self.run_driver(env, "transfer_guest_overlap", fixture_path=fixture_path),
        )
        side_task = asyncio.create_task(self._guest_overlap_tv_side(env, tv, actor, fixture_bytes))
        try:
            result = await asyncio.wait_for(node_task, timeout=40)
            await asyncio.wait_for(side_task, timeout=15)
        except Exception:
            for task in (node_task, side_task):
                task.cancel()
            raise

        self.assertTrue(result["shotRequest"]["ok"], result)
        self.assertFalse(result["guestCreate"]["ok"])
        self.assertEqual(result["guestCreate"]["error"]["status"], 403)
        self.assertEqual(result["guestCreate"]["error"]["code"], "forbidden")
        self.assertEqual(result["guestCreate"]["error"]["details"]["reason"], "guest_approval_required")
        self.assertIsNotNone(result["approval"])
        self.assertTrue(result["approval"]["approvalId"])
        self.assertTrue(result["approval"]["expiresAt"])
        self.assertTrue(result["stateAttempted"])
        # The hub accepted the real Android transfer_guest modal state and
        # stored it; no invalid_message error was emitted.
        self.assertEqual(result["stateAfterAttempt"]["foreground"], "approval_modal")
        self.assertEqual(result["stateAfterAttempt"]["remote"]["status"], "approval_modal")
        self.assertEqual(result["stateAfterAttempt"]["localApproval"], {"active": True, "kind": "transfer_guest"})
        self.assertTrue(
            not any(
                e.get("code") in ("invalid_message", "unknown_type")
                for e in actor.errors
            ),
            actor.errors,
        )
        # The stale screenshot was cancelled before transfer.approval_required;
        # its late result is out_of_order and stale upload/delivery are refused.
        transfer_guest_state = state_payload(
            tv["device_id"],
            tv["instance_id"],
            revision=actor.revision,
            foreground="approval_modal",
            remote_status="approval_modal",
            accepting=False,
            reason="approval_modal_active",
            local_active=True,
            approval_kind="transfer_guest",
            capabilities=local21_transfer_caps(),
            local_field=None,
            include_local_field=True,
        )
        self.assertEqual(
            env.server.hub.contracts.errors("ws-client.schema.json#/$defs/StateMessage", transfer_guest_state),
            [],
        )
        self.assertTrue(
            any(e.get("code") == "out_of_order" for e in actor.errors),
            actor.errors,
        )
        rec = env.server.hub.screenshots[(tv["device_id"], "shot_guest_overlap_0001")]
        self.assertEqual(rec.status, "cancelled")
        self.assertEqual(rec.rejection, {"code": "cancelled", "retryable": True})
        self.assertIsNone(rec.image)
        self.assertIsNone(rec.meta)
        self.assertEqual(result["derivedShot"]["status"], "cancelled")
        self.assertEqual(result["derivedShot"]["rejection"]["code"], "cancelled")
        self.assertEqual(result["staleContent"]["error"]["status"], 409)
        self.assertEqual(result["staleContent"]["error"]["code"], "conflict")
        status, err, _, _ = await self.upload_screenshot(env, tv, "shot_guest_overlap_0001")
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "conflict")
        # Physical guest approval over mTLS still works; guest retry create succeeds once.
        self.assertTrue(result["approved"])
        self.assertTrue(result["retry"]["ok"], result["retry"])
        self.assertEqual(result["retry"]["value"]["state"], "created")
        self.assertTrue(result["cancelled"]["ok"])
        # Android/schema parity: kind exists in Kotlin and is accepted by device schema/constants.
        schema = json.loads((REPO_ROOT / "contracts/v1/schemas/device.schema.json").read_text(encoding="utf-8"))
        kinds = schema["$defs"]["LocalApprovalState"]["properties"]["kind"]["oneOf"][0]["enum"]
        self.assertIn("transfer_guest", kinds)
        constants = json.loads((REPO_ROOT / "contracts/v1/policies/constants.json").read_text(encoding="utf-8"))
        self.assertIn("transfer_guest", constants["localApproval"]["kinds"])
        kotlin_models = (REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/commands/CommandModels.kt").read_text(encoding="utf-8")
        self.assertIn('TRANSFER_GUEST("transfer_guest")', kotlin_models)

    async def _guest_overlap_tv_side(
        self,
        env: IntegrationEnv,
        tv: dict[str, Any],
        actor: LocalActor,
        fixture_bytes: bytes,
    ) -> None:
        await self.next_frame(
            actor,
            lambda f: f.get("type") == "screenshot.request"
            and f.get("requestId") == "shot_guest_overlap_0001",
        )
        await actor.send_local_state(
            foreground="approval_modal",
            remote_status="approval_modal",
            accepting=False,
            reason="approval_modal_active",
            local_active=True,
            approval_kind="screenshot",
            local_field=None,
            revision=actor.revision + 1,
        )
        _, approval_frame = await self.next_frame(
            actor,
            lambda f: f.get("type") == "transfer.approval_required",
            timeout=8,
        )
        self.assertEqual(approval_frame["role"], "guest_share")
        self.assertEqual(approval_frame["approvalMode"], "tv_physical_per_item")
        self.assertEqual(approval_frame["mediaType"], "image/png")
        self.assertEqual(approval_frame["sizeBytes"], len(fixture_bytes))
        self.assertEqual(approval_frame["sha256"], hashlib.sha256(fixture_bytes).hexdigest())
        self.assertEqual(env.server.hub.contracts.errors("ws-server.schema.json", approval_frame), [])

        self.write_marker(env, "guest_approval_frame_seen")
        await self.wait_marker(env, "guest_create_attempted")
        # The stale screenshot was already cancelled by the hub dispatch hook;
        # a late screenshot.result is out_of_order and does not alter terminal state.
        await actor.send_json({
            "type": "screenshot.result",
            "protocolVersion": "1.0",
            "deviceId": tv["device_id"],
            "instanceId": tv["instance_id"],
            "requestId": "shot_guest_overlap_0001",
            "status": "rejected",
            "completedAt": now_iso(),
            "duplicate": False,
            "rejection": {"code": "not_foreground", "retryable": True},
        })
        # Open the real Android transfer_guest modal state; hub must accept and store it.
        await actor.send_local_state(
            foreground="approval_modal",
            remote_status="approval_modal",
            accepting=False,
            reason="approval_modal_active",
            local_active=True,
            approval_kind="transfer_guest",
            local_field=None,
            revision=actor.revision + 1,
        )
        await asyncio.sleep(0.04)
        self.write_marker(env, "guest_state_attempted")
        await self.wait_marker(env, "guest_state_checked")
        # Physical guest approval via mTLS endpoint.
        status, decision, headers, _ = await env.request(
            "POST",
            f"/v1/tv/transfers/approvals/{approval_frame['requestId']}",
            ssl_ctx=tv["ssl"],
            json_body={
                "protocolVersion": "1.0",
                "decision": "approve",
                "physicalRemoteConfirmed": True,
                "approvalChannel": "physical_remote_local_modal",
            },
        )
        self.assertEqual(status, 200, decision)
        self.assertEqual(decision["decision"], "approve")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.write_marker(env, "guest_approved")

    # ------------------------------------------------------------------
    # Android static wire parity + hub isolation regression checks
    # ------------------------------------------------------------------
    def test_android_static_wire_parity_and_hub_isolation_regression_checks(self) -> None:
        repo = REPO_ROOT
        socket_protocol = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/socket/SocketProtocol.kt").read_text(encoding="utf-8")
        screenshot_models = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/screenshots/ScreenshotModels.kt").read_text(encoding="utf-8")
        png_metadata = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/screenshots/PngMetadata.kt").read_text(encoding="utf-8")
        upload_port = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/screenshots/AndroidScreenshotUploadPort.kt").read_text(encoding="utf-8")
        transfer_wire = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/transfers/TransferWire.kt").read_text(encoding="utf-8")
        runtime = (repo / "app/src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt").read_text(encoding="utf-8")
        home = (repo / "app/src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt").read_text(encoding="utf-8")
        coordinator = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/session/RemoteSessionCoordinator.kt").read_text(encoding="utf-8")
        capture_port = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/screenshots/AndroidHomeCapturePort.kt").read_text(encoding="utf-8")
        screenshot_controller = (repo / "app/src/main/java/io/github/davidrotner/masach/remote/screenshots/ScreenshotController.kt").read_text(encoding="utf-8")
        remote_main = (repo / "remote/assets/main.js").read_text(encoding="utf-8")

        ws_server = json.loads((repo / "contracts/v1/schemas/ws-server.schema.json").read_text(encoding="utf-8"))
        screenshot_schema = json.loads((repo / "contracts/v1/schemas/screenshot.schema.json").read_text(encoding="utf-8"))
        transfer_schema = json.loads((repo / "contracts/v1/schemas/transfer.schema.json").read_text(encoding="utf-8"))

        # Screenshot request parser required fields == live contract required fields.
        required_request = set(ws_server["$defs"]["ScreenshotRequestMessage"]["required"])
        parse_body = socket_protocol.split("private fun parseScreenshotRequest", 1)[1].split("private fun parseProfileCommit", 1)[0]
        parsed_fields = set(re.findall(r'required(?:OpaqueId|Instant|String|NonNegativeLong)\("([A-Za-z0-9]+)"\)', parse_body))
        parsed_fields.add("protocolVersion")
        parsed_fields.add("type")  # top-level SocketWireParser discriminator
        self.assertEqual(required_request - parsed_fields, set(), (required_request, parsed_fields))

        # Screenshot upload codec fields cover every schema-required upload field.
        required_upload = set(screenshot_schema["$defs"]["ScreenshotUploadRequest"]["required"])
        codec = png_metadata.split("object ScreenshotUploadCodec", 1)[1]
        for field in required_upload:
            self.assertRegex(
                codec,
                rf'(field\("{re.escape(field)}"|\\"{re.escape(field)}\\":)',
                field,
            )
        allowed_keys_match = re.search(r'root\.keys\.all \{ it in setOf\(([^)]*)\) \}', upload_port)
        self.assertIsNotNone(allowed_keys_match)
        ready_keys = set(re.findall(r'"([A-Za-z0-9]+)"', allowed_keys_match.group(1)))
        self.assertEqual(ready_keys, set(screenshot_schema["$defs"]["ScreenshotUploadResponse"]["required"]))

        # Transfer ready/approval_required/approval-response strict parser fields match contract.
        ready_fields = re.search(r'READY_FIELDS = setOf\((.*?)\)', transfer_wire, re.S)
        approval_fields = re.search(r'APPROVAL_REQUIRED_FIELDS = setOf\((.*?)\)', transfer_wire, re.S)
        approval_response_fields = re.search(r'APPROVAL_RESPONSE_FIELDS = setOf\((.*?)\)', transfer_wire, re.S)
        self.assertIsNotNone(ready_fields)
        self.assertIsNotNone(approval_fields)
        self.assertIsNotNone(approval_response_fields)
        self.assertEqual(
            set(re.findall(r'"([^"]+)"', ready_fields.group(1))),
            set(ws_server["$defs"]["TransferReadyMessage"]["required"]),
        )
        self.assertEqual(
            set(re.findall(r'"([^"]+)"', approval_fields.group(1))),
            set(ws_server["$defs"]["TransferApprovalRequiredMessage"]["required"]),
        )
        self.assertEqual(
            set(re.findall(r'"([^"]+)"', approval_response_fields.group(1))),
            set(transfer_schema["$defs"]["TransferGuestApprovalDecisionResponse"]["required"]),
        )
        for field in transfer_schema["$defs"]["TransferReceipt"]["required"]:
            self.assertIn(f'"{field}"', transfer_wire, f"missing receipt field {field}")
        self.assertIn('"physicalRemoteConfirmed":true', transfer_wire)
        self.assertIn('"approvalChannel":"physical_remote_local_modal"', transfer_wire)

        # Capability serialization parity strings.
        for text in (
            'LocalApprovalKind.TRANSFER_GUEST',
            'TvTransferCapabilities(supported = true, images = true, video = false)',
            'TvLocalFieldTypingCapabilities(supported = true)',
            'TvHomeScreenshotCapabilities(supported = true)',
        ):
            self.assertIn(text, runtime, text)
        self.assertIn('"localFieldTyping"', socket_protocol)
        self.assertIn('"homeScreenshot"', socket_protocol)
        self.assertIn('"transfers"', socket_protocol)
        self.assertIn('put("localField", JsonValue.Null)', socket_protocol)

        # Positive hub/contracts isolation regression checks (app/remote files
        # are intentionally untouched by this batch).
        service = (repo / "hub/service.py").read_text(encoding="utf-8")
        transfer_api = (repo / "hub/transfers/api.py").read_text(encoding="utf-8")
        self.assertIn('payload.get("type") in ("transfer.ready", "transfer.approval_required")', service)
        self.assertIn("_prepare_transfer_dispatch", service)
        self.assertIn("_cancel_screenshots_for_device(conn.device_id)", service)
        self.assertIn("async_cancel=False", service)
        self.assertIn("self.hub._send_ws", transfer_api)
        device_schema = json.loads((repo / "contracts/v1/schemas/device.schema.json").read_text(encoding="utf-8"))
        kinds = device_schema["$defs"]["LocalApprovalState"]["properties"]["kind"]["oneOf"][0]["enum"]
        self.assertIn("transfer_guest", kinds)
        constants = json.loads((repo / "contracts/v1/policies/constants.json").read_text(encoding="utf-8"))
        self.assertIn("transfer_guest", constants["localApproval"]["kinds"])
        hub_util = (repo / "hub/util.py").read_text(encoding="utf-8")
        contracts_validate = (repo / "contracts/validate.py").read_text(encoding="utf-8")
        self.assertIn("_inspect_png_structure_bounded", hub_util)
        self.assertIn("zlib.crc32", hub_util)
        self.assertIn("stored_crc != computed_crc", hub_util)
        self.assertIn("inspect_png_structure_bounded", contracts_validate)
        self.assertIn("PNG chunk CRC mismatch", contracts_validate)
        from hub.util import validate_png_screenshot
        corrupted = bytearray(PNG_RAW)
        idat_crc = corrupted.index(b"IDAT") + 4 + 11
        corrupted[idat_crc] ^= 0x01
        self.assertFalse(validate_png_screenshot(
            bytes(corrupted), 1, 1, hashlib.sha256(bytes(corrupted)).hexdigest(),
            4194304, 4096, 4096,
        ))
        self.assertTrue(validate_png_screenshot(
            PNG_RAW, 1, 1, hashlib.sha256(PNG_RAW).hexdigest(), 4194304, 4096, 4096,
        ))

        # Positive safety-path anchors for protected/foreground/room/cancel/cache checks.
        self.assertIn("ScreenshotInvalidationReason.ROOM_CHANGED", coordinator)
        self.assertIn("ScreenshotInvalidationReason.PROTECTED_CONTENT", coordinator)
        self.assertIn("ScreenshotInvalidationReason.SESSION_CHANGED", coordinator)
        self.assertIn("ScreenshotInvalidationReason.EXPLICIT_CANCEL", screenshot_controller)
        self.assertIn("protectedContent", screenshot_controller)
        self.assertIn("FLAG_SECURE", capture_port)
        self.assertIn("PixelCopy.request", capture_port)
        self.assertNotIn("MediaProjectionManager", capture_port)
        self.assertNotIn("createScreenCaptureIntent", capture_port)
        self.assertNotIn("GLOBAL_ACTION_TAKE_SCREENSHOT", capture_port)
        self.assertIn("screenshotEpoch += 1", remote_main)
        self.assertIn("localFieldEpoch += 1", remote_main)
        self.assertIn("clearQueuedCommands()", remote_main)
        self.assertIn("visibilitychange", remote_main)
        self.assertIn("window.addEventListener('blur'", remote_main)
        self.assertIn("function resetRoomRuntime()", remote_main)
        reset_block = remote_main.split("function resetRoomRuntime()", 1)[1].split("function clearSessionData", 1)[0]
        self.assertIn("localFieldEpoch += 1", reset_block)
        self.assertIn("screenshotEpoch += 1", reset_block)
        self.assertIn("state.localTools = initialLocalToolsState()", reset_block)


if __name__ == "__main__":
    unittest.main()
