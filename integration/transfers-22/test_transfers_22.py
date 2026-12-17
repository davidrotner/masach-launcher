"""Deterministic 2.2 transfer integration: real hub + worker + Android receiver.

Runs the actual loopback HTTPS/WSS hub (ephemeral test PKI, temporary SQLite),
its real transfer engine and sandboxed offline worker over synthetic JPEG/PNG
fixtures (>1 MiB), and a directly-compiled JVM harness exercising the real
Kotlin `remote/transfers` receiver and its real mTLS OkHttp content/approval
transports against that live hub.

No Gradle, devices, external network, real secrets, or production services.
"""
from __future__ import annotations

import asyncio
import base64
import copy
import hashlib
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import unittest
import zlib
from pathlib import Path
from typing import Any

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from hub.config import Timing  # noqa: E402
from hub.tests.support import HubEnv, default_capabilities  # noqa: E402

KOTLIN_HARNESS = HERE / "android" / "TransferReceiverCheck.kt"
PAIRING_DIR = REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing"
TRANSFERS_DIR = REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/transfers"
MAIN_CLASS = "io.github.davidrotner.masach.remote.transfers.TransferReceiverCheckKt"


def transfer_caps() -> dict[str, Any]:
    caps = copy.deepcopy(default_capabilities())
    caps["transfers"] = {"supported": True, "images": True, "video": False}
    return caps


def png_chunk(kind: bytes, data: bytes) -> bytes:
    return (
        struct.pack(">I", len(data))
        + kind
        + data
        + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    )


def synthetic_png(width: int, height: int, seed: bytes) -> bytes:
    pixels = hashlib.shake_256(seed).digest(width * height * 3)
    rows = bytearray()
    stride = width * 3
    for y in range(height):
        rows.append(0)
        rows += pixels[y * stride:(y + 1) * stride]
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", ihdr)
        + png_chunk(b"IDAT", zlib.compress(bytes(rows), 6))
        + png_chunk(b"IEND", b"")
    )


def synthetic_jpeg(width: int, height: int, seed: bytes, magick: str) -> bytes:
    raw = hashlib.shake_256(seed).digest(width * height * 3)
    proc = subprocess.run(
        [
            magick, "-size", f"{width}x{height}", "-depth", "8", "rgb:-",
            "-quality", "95", "-strip", "jpeg:-",
        ],
        input=raw,
        capture_output=True,
        timeout=60,
    )
    if proc.returncode != 0 or not proc.stdout:
        raise RuntimeError(f"synthetic jpeg encoder failed: {proc.stderr[:200]!r}")
    return proc.stdout


def find_jar(module: str, artifact: str, preferred_version: str | None = None) -> Path | None:
    root = Path.home() / ".gradle/caches/modules-2/files-2.1" / module / artifact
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
    if candidates:
        return candidates[-1]
    wrapper = Path.home() / ".gradle/wrapper/dists"
    alt = sorted(wrapper.glob(f"**/{artifact}-*.jar"))
    return alt[-1] if alt else None


_KOTLIN_CACHE: dict[str, Any] | None = None


def ensure_kotlin_harness() -> dict[str, Any]:
    global _KOTLIN_CACHE
    if _KOTLIN_CACHE is not None:
        return _KOTLIN_CACHE
    compiler = find_jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable", "2.0.21")
    if compiler is None:
        compiler = find_jar("org.jetbrains.kotlin", "kotlin-compiler-embeddable")
    if compiler is None:
        raise RuntimeError("Kotlin compiler jar not found in local Gradle cache")
    version = compiler.parent.parent.name
    stdlib = find_jar("org.jetbrains.kotlin", "kotlin-stdlib", version)
    script = find_jar("org.jetbrains.kotlin", "kotlin-script-runtime", version)
    daemon = find_jar("org.jetbrains.kotlin", "kotlin-daemon-embeddable", version)
    coroutines = find_jar("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm", "1.7.3")
    annotations = find_jar("org.jetbrains", "annotations", "23.0.0")
    trove = find_jar("org.jetbrains.intellij.deps", "trove4j")
    okhttp = find_jar("com.squareup.okhttp3", "okhttp", "4.12.1")
    okio = find_jar("com.squareup.okio", "okio-jvm", "3.6.0")
    android_jar = Path("/home/david/Android/Sdk/platforms/android-34/android.jar")
    required = [compiler, stdlib, script, daemon, coroutines, annotations, okhttp, okio]
    if any(p is None or not p.is_file() for p in required):
        raise RuntimeError("required Kotlin/OkHttp/Android jars missing locally")
    if not android_jar.is_file():
        raise RuntimeError(f"Android platform jar missing: {android_jar}")

    sources = sorted(PAIRING_DIR.glob("*.kt")) + sorted(
        p for p in TRANSFERS_DIR.glob("*.kt") if p.name != "TransferImageScreen.kt"
    ) + [HERE / "android" / "HarnessBuildConfig.kt", KOTLIN_HARNESS]
    digest = hashlib.sha256()
    digest.update(version.encode())
    for source in sources:
        digest.update(source.name.encode())
        digest.update(b"\0")
        digest.update(source.read_bytes())
        digest.update(b"\0")
    digest_hex = digest.hexdigest()[:24]
    work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else Path(tempfile.gettempdir())
    cache_root = work_base / "masach-transfers-22-kotlin-cache"
    cache_root.mkdir(parents=True, exist_ok=True)
    cached = cache_root / digest_hex
    classes = cached / "classes"
    class_file = classes / (MAIN_CLASS.replace(".", "/") + ".class")
    if not class_file.is_file():
        temp_build = Path(tempfile.mkdtemp(prefix="build-", dir=str(cache_root)))
        temp_classes = temp_build / "classes"
        temp_classes.mkdir()
        compiler_cp = ":".join(
            str(p) for p in [compiler, stdlib, script, daemon, coroutines, annotations, trove]
            if p is not None and p.is_file()
        )
        compile_cp = ":".join(
            str(p) for p in [stdlib, coroutines, okhttp, okio, annotations, android_jar]
        )
        cmd = [
            shutil.which("java") or "java",
            "-cp", compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-reflect", "-no-stdlib",
            "-cp", compile_cp,
            "-d", str(temp_classes),
            *[str(p) for p in sources],
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=240)
        if proc.returncode != 0:
            shutil.rmtree(temp_build, ignore_errors=True)
            raise RuntimeError(
                "Kotlin receiver harness compile failed:\n"
                f"{proc.stdout}\n{proc.stderr}"
            )
        try:
            os.replace(temp_build, cached)
        except OSError:
            shutil.rmtree(temp_build, ignore_errors=True)
            class_file = classes / (MAIN_CLASS.replace(".", "/") + ".class")
    if not class_file.is_file():
                raise
    runtime_cp = ":".join(
        str(p) for p in [classes, stdlib, coroutines, okhttp, okio, annotations]
    )
    _KOTLIN_CACHE = {
        "java": shutil.which("java") or "java",
        "cp": runtime_cp,
        "main": MAIN_CLASS,
    }
    return _KOTLIN_CACHE


def make_body(data: bytes, *, media_type: str = "image/png") -> dict[str, Any]:
    return {
        "protocolVersion": "1.0",
        "kind": "image",
        "mediaType": media_type,
        "sizeBytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


class Transfers22IntegrationTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self) -> None:
        self.kotlin = ensure_kotlin_harness()
        self.magick = shutil.which("magick")
        if not self.magick:
            self.skipTest("ImageMagick sandbox worker dependency missing")
        self.env = HubEnv(timing=Timing(transfer_guest_approval_seconds=5.0))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=transfer_caps())
        self.fixture_dir = Path(tempfile.mkdtemp(prefix="masach-transfers22-fixtures-"))
        self.addCleanup(lambda: shutil.rmtree(self.fixture_dir, ignore_errors=True))
        self.temp_kotlin = self.fixture_dir / "receiver-temp"
        self.temp_kotlin.mkdir()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    @property
    def hub_temp_dir(self) -> Path:
        return self.env.config.data_dir / "incoming-transfers"

    def hub_temp_files(self) -> list[Path]:
        if not self.hub_temp_dir.exists():
            return []
        return sorted(self.hub_temp_dir.iterdir())

    async def wait_for(self, predicate, timeout: float = 3.0) -> None:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            if predicate():
                return
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError("condition not reached in time")
            await asyncio.sleep(0.02)

    async def receive_type(self, ws, wanted: str, timeout: float = 5.0) -> dict[str, Any]:
        async def _wait() -> dict[str, Any]:
            while True:
                msg = await ws.receive_json(timeout=timeout)
                if msg.get("type") == wanted:
                    return msg
                if msg.get("type") in ("heartbeat.ack", "pairing.pending"):
                    continue
                raise AssertionError(f"unexpected ws message {msg.get('type')} waiting for {wanted}")
        return await asyncio.wait_for(_wait(), timeout=timeout)

    async def owner_create(self, who: dict[str, Any], body: dict[str, Any]):
        return await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/transfers",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body=body,
        )

    async def owner_chunk(
        self, who: dict[str, Any], tid: str, chunk: bytes, *, start: int, total: int,
        chunk_sha: str | None = None,
    ):
        end = start + len(chunk) - 1
        return await self.env.request(
            "PUT", f"/v1/transfers/{tid}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            headers={
                "Content-Range": f"bytes {start}-{end}/{total}",
                "X-Masach-Chunk-SHA256": chunk_sha or hashlib.sha256(chunk).hexdigest(),
            },
            raw_data=chunk,
            content_type="application/octet-stream",
        )

    async def owner_upload(self, who: dict[str, Any], tid: str, data: bytes) -> None:
        offset = 0
        while offset < len(data):
            chunk = data[offset:offset + 1_048_576]
            status, body, _, _ = await self.owner_chunk(
                who, tid, chunk, start=offset, total=len(data),
            )
            self.assertEqual(status, 200, body)
            offset += len(chunk)

    async def owner_complete(self, who: dict[str, Any], tid: str, data: bytes):
        return await self.env.request(
            "POST", f"/v1/transfers/{tid}/complete",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "sha256": hashlib.sha256(data).hexdigest(),
                "sizeBytes": len(data),
            },
        )

    async def owner_cancel(self, who: dict[str, Any], tid: str):
        return await self.env.request(
            "DELETE", f"/v1/transfers/{tid}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
        )

    async def wait_ready(self, who: dict[str, Any], tid: str, *, timeout: float = 15.0):
        loop = asyncio.get_running_loop()
        deadline = loop.time() + timeout
        last = None
        while True:
            status, body, _, _ = await self.env.request(
                "GET", f"/v1/transfers/{tid}", cookie=who["cookie"],
            )
            self.assertEqual(status, 200, body)
            last = body
            if body.get("state") != "verifying":
                return body
            if loop.time() >= deadline:
                self.fail(f"transfer verification did not finish: {last}")
            await asyncio.sleep(0.02)

    async def upload_and_ready(
        self,
        who: dict[str, Any],
        data: bytes,
        media_type: str,
        *,
        expect_role: str = "room_owner",
    ) -> tuple[str, dict[str, Any]]:
        status, created, _, _ = await self.owner_create(who, make_body(data, media_type=media_type))
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.owner_upload(who, tid, data)
        status, completed, _, _ = await self.owner_complete(who, tid, data)
        self.assertEqual(status, 202, completed)
        self.assertIn(completed["state"], ("verifying", "ready_for_target"), completed)
        if completed["state"] == "verifying":
            completed = await self.wait_ready(who, tid)
        self.assertEqual(completed["state"], "ready_for_target", completed)
        self.assertEqual(completed["receipt"]["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual(completed["receipt"]["sizeBytes"], len(data))
        self.assertEqual(self.env.server.hub.contracts.errors(
            "transfer.schema.json#/$defs/TransferReceipt", completed["receipt"]
        ), [])
        frame = await self.receive_type(self.ws, "transfer.ready")
        self.assertEqual(self.env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/TransferReadyMessage", frame
        ), [], frame)
        self.assertEqual(frame["connectionId"], self.tv["connection_id"])
        self.assertEqual(frame["targetInstanceId"], self.tv["instance_id"])
        self.assertEqual(frame["deviceId"], self.tv["device_id"])
        self.assertEqual(frame["roomId"], self.tv["room_id"])
        self.assertEqual(frame["requesterRole"], expect_role)
        self.assertEqual(frame["receipt"]["transferId"], tid)
        self.assertEqual(frame["receipt"]["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual(frame["receipt"]["sizeBytes"], len(data))
        return tid, frame

    def base_config(self) -> dict[str, Any]:
        return {
            "baseUrl": self.env.base,
            "caCertPath": str(self.env.pki["ca_cert"]),
            "clientCertPath": str(self.tv["cert_path"]),
            "clientKeyPath": str(self.tv["key_path"]),
            "deviceId": self.tv["device_id"],
            "roomId": self.tv["room_id"],
            "roomName": self.tv["room_name"],
            "connectionId": self.tv["connection_id"],
            "instanceId": self.tv["instance_id"],
            "tempRoot": str(self.temp_kotlin),
        }

    async def run_kotlin(self, mode: str, config: dict[str, Any], *, timeout: float = 120.0):
        config_path = self.fixture_dir / f"config-{mode}-{os.urandom(4).hex()}.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        proc = await asyncio.create_subprocess_exec(
            self.kotlin["java"], "-cp", self.kotlin["cp"], self.kotlin["main"],
            mode, str(config_path),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        stdout, stderr = await asyncio.wait_for(proc.communicate(), timeout=timeout)
        out_text = stdout.decode("utf-8", errors="replace")
        err_text = stderr.decode("utf-8", errors="replace")
        self.assertEqual(
            proc.returncode, 0,
            f"Kotlin harness {mode} failed rc={proc.returncode}\nSTDOUT:\n{out_text}\nSTDERR:\n{err_text}",
        )
        self.assertNotIn("FAIL\t", out_text + err_text)
        return out_text

    async def test_real_hub_worker_loopback_tls_kotlin_receiver_and_guest_flow(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        png = synthetic_png(1024, 768, b"masach-transfers22-png-v1")
        jpeg = synthetic_jpeg(1200, 900, b"masach-transfers22-jpeg-v1", self.magick)
        self.assertGreater(len(png), 1_048_576)
        self.assertGreater(len(jpeg), 1_048_576)
        png_path = self.fixture_dir / "synthetic-large.png"
        jpeg_path = self.fixture_dir / "synthetic-large.jpg"
        png_path.write_bytes(png)
        jpeg_path.write_bytes(jpeg)

        png_tid, png_frame = await self.upload_and_ready(self.owner, png, "image/png")
        jpeg_tid, jpeg_frame = await self.upload_and_ready(self.owner, jpeg, "image/jpeg")
        self.assertEqual(len(self.hub_temp_files()), 2)

        # Store the actual server payloads as fixtures consumed by Kotlin.
        (self.fixture_dir / "ready-png.json").write_text(
            json.dumps(png_frame, ensure_ascii=False, indent=2), encoding="utf-8"
        )
        (self.fixture_dir / "ready-jpeg.json").write_text(
            json.dumps(jpeg_frame, ensure_ascii=False, indent=2), encoding="utf-8"
        )

        wrong_room = copy.deepcopy(png_frame)
        wrong_room["roomId"] = "room_other_0001"
        wrong_device = copy.deepcopy(png_frame)
        wrong_device["deviceId"] = "dev_other_tv_0001"
        wrong_target = copy.deepcopy(png_frame)
        wrong_target["receipt"]["targetDeviceId"] = "dev_other_tv_0001"
        wrong_connection = copy.deepcopy(png_frame)
        wrong_connection["connectionId"] = "conn_other_0001"
        wrong_instance = copy.deepcopy(png_frame)
        wrong_instance["targetInstanceId"] = "instance_other_0001"
        tampered_digest = copy.deepcopy(png_frame)
        tampered_digest["receipt"]["sha256"] = "b" * 64
        tampered_size = copy.deepcopy(png_frame)
        tampered_size["receipt"]["sizeBytes"] = len(png) - 1

        config = self.base_config()
        config.update({
            "png": {
                "path": str(png_path),
                "size": len(png),
                "sha256": hashlib.sha256(png).hexdigest(),
                "width": 1024,
                "height": 768,
                "readyFrame": json.dumps(png_frame, ensure_ascii=False),
            },
            "jpeg": {
                "path": str(jpeg_path),
                "size": len(jpeg),
                "sha256": hashlib.sha256(jpeg).hexdigest(),
                "width": 1200,
                "height": 900,
                "readyFrame": json.dumps(jpeg_frame, ensure_ascii=False),
            },
            "negativeFrames": {
                "wrong-room": json.dumps(wrong_room, ensure_ascii=False),
                "wrong-device": json.dumps(wrong_device, ensure_ascii=False),
                "wrong-target": json.dumps(wrong_target, ensure_ascii=False),
                "wrong-connection": json.dumps(wrong_connection, ensure_ascii=False),
                "wrong-instance": json.dumps(wrong_instance, ensure_ascii=False),
            },
            "negativeFailures": {
                "wrong-room": "ROOM_MISMATCH",
                "wrong-device": "TARGET_DEVICE_MISMATCH",
                "wrong-target": "TARGET_DEVICE_MISMATCH",
                "wrong-connection": "STALE_SESSION",
                "wrong-instance": "STALE_SESSION",
            },
            "tamperedDigestFrame": json.dumps(tampered_digest, ensure_ascii=False),
            "tamperedSizeFrame": json.dumps(tampered_size, ensure_ascii=False),
        })
        out = await self.run_kotlin("owner", config)
        for expected in (
            "OK\tnegative-wrong-room\tREJECTED ROOM_MISMATCH NO_FETCH",
            "OK\tnegative-wrong-device\tREJECTED TARGET_DEVICE_MISMATCH NO_FETCH",
            "OK\tnegative-wrong-target\tREJECTED TARGET_DEVICE_MISMATCH NO_FETCH",
            "OK\tnegative-wrong-connection\tREJECTED STALE_SESSION NO_FETCH",
            "OK\tnegative-wrong-instance\tREJECTED STALE_SESSION NO_FETCH",
            "OK\ttampered-digest\tFAILED DIGEST_MISMATCH NO_DISPLAY",
            "OK\ttampered-size\tFAILED SIZE_MISMATCH NO_DISPLAY",
            "OK\towner-png\tDISPLAYED 1024x768",
            "OK\towner-png-physical-stop\tSTOPPED PHYSICAL_STOP NO_DISPLAY",
            "OK\tmidstream-cancel\tSTOPPED PHYSICAL_STOP NO_DISPLAY",
            "OK\tstale-decode\tSTOPPED PHYSICAL_STOP NO_DISPLAY",
            "DONE\towner",
        ):
            self.assertIn(expected, out)
        for hook in ("connection-lost", "pairing-revoked", "authorization-revoked", "lifecycle-stop"):
            self.assertIn(f"OK\tjpeg-{hook}\tDISPLAYED 1200x900", out)
            self.assertIn(f"OK\tjpeg-{hook}-cleanup\tSTOPPED", out)

        # Hub temp bytes remain until explicit cancel; cancel deletes both.
        self.assertEqual(len(self.hub_temp_files()), 2)
        for tid in (png_tid, jpeg_tid):
            status, cancelled, _, _ = await self.owner_cancel(self.owner, tid)
            self.assertEqual(status, 200, cancelled)
            self.assertEqual(cancelled["state"], "cancelled")
        self.assertEqual(self.hub_temp_files(), [])

        # Guest flow: physical TV approval must happen before any create/temp,
        # and only then does the guest retry create and the TV fetch/display.
        guest = await env.pair_browser(self.tv, "guest_share")
        guest_body = make_body(png, media_type="image/png")
        status, err, _, _ = await self.owner_create(guest, guest_body)
        self.assertEqual(status, 403, err)
        details = err["error"]["details"]
        self.assertEqual(details["reason"], "guest_approval_required")
        approval_id = details["approvalId"]
        self.assertEqual(self.hub_temp_files(), [])
        approval_frame = await self.receive_type(self.ws, "transfer.approval_required")
        self.assertEqual(env.server.hub.contracts.errors(
            "ws-server.schema.json#/$defs/TransferApprovalRequiredMessage", approval_frame
        ), [], approval_frame)
        self.assertEqual(approval_frame["requestId"], approval_id)
        self.assertEqual(approval_frame["mediaType"], "image/png")
        self.assertEqual(approval_frame["sizeBytes"], len(png))
        self.assertEqual(approval_frame["sha256"], hashlib.sha256(png).hexdigest())

        guest_config = self.base_config()
        guest_config.update({
            "approvalFrame": json.dumps(approval_frame, ensure_ascii=False),
            "png": {
                "path": str(png_path),
                "size": len(png),
                "sha256": hashlib.sha256(png).hexdigest(),
                "width": 1024,
                "height": 768,
            },
        })
        guest_config_path = self.fixture_dir / "config-guest.json"
        guest_config_path.write_text(json.dumps(guest_config, ensure_ascii=False), encoding="utf-8")
        proc = await asyncio.create_subprocess_exec(
            self.kotlin["java"], "-cp", self.kotlin["cp"], self.kotlin["main"],
            "guest", str(guest_config_path),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )

        async def read_line(timeout: float = 20.0) -> str:
            assert proc.stdout is not None
            raw = await asyncio.wait_for(proc.stdout.readline(), timeout)
            if not raw:
                stderr = (await proc.stderr.read()).decode("utf-8", errors="replace") if proc.stderr else ""
                raise AssertionError(f"Kotlin guest harness exited early: {stderr}")
            return raw.decode("utf-8", errors="replace").rstrip("\n")

        try:
            self.assertEqual(await read_line(), f"PROMPT\t{approval_id}\tNO_FETCH")
            self.assertEqual(await read_line(), f"APPROVED\t{approval_id}")
            self.assertEqual(self.hub_temp_files(), [])
            status, created, _, _ = await self.owner_create(guest, guest_body)
            self.assertEqual(status, 201, created)
            guest_tid = created["transferId"]
            self.assertEqual(len(self.hub_temp_files()), 1)
            await self.owner_upload(guest, guest_tid, png)
            status, completed, _, _ = await self.owner_complete(guest, guest_tid, png)
            self.assertEqual(status, 202, completed)
            self.assertIn(completed["state"], ("verifying", "ready_for_target"), completed)
            if completed["state"] == "verifying":
                completed = await self.wait_ready(guest, guest_tid)
            self.assertEqual(completed["state"], "ready_for_target", completed)
            guest_ready = await self.receive_type(self.ws, "transfer.ready")
            self.assertEqual(env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferReadyMessage", guest_ready
            ), [], guest_ready)
            self.assertEqual(guest_ready["requesterRole"], "guest_share")
            self.assertEqual(guest_ready["roomId"], self.tv["room_id"])
            self.assertEqual(guest_ready["receipt"]["transferId"], guest_tid)
            self.assertEqual(guest_ready["receipt"]["sha256"], hashlib.sha256(png).hexdigest())
            self.assertIsNotNone(proc.stdin)
            frame_b64 = base64.b64encode(
                json.dumps(guest_ready, ensure_ascii=False).encode("utf-8")
            ).decode("ascii")
            proc.stdin.write(f"READY\t{frame_b64}\n".encode("ascii"))
            await proc.stdin.drain()
            lines: list[str] = []
            while True:
                line = await read_line(timeout=60.0)
                lines.append(line)
                if line == "DISPLAYED_AND_STOPPED":
                    break
            self.assertIn("READY_ACCEPTED", lines)
            self.assertIn("OK\tguest-png\tDISPLAYED 1024x768", lines)
            self.assertIn("OK\tguest-png-stop\tSTOPPED PHYSICAL_STOP NO_DISPLAY", lines)
            proc.stdin.close()
            rc = await asyncio.wait_for(proc.wait(), timeout=20.0)
            stderr_text = (await proc.stderr.read()).decode("utf-8", errors="replace") if proc.stderr else ""
            self.assertEqual(rc, 0, f"Kotlin guest harness failed: {stderr_text}")
        finally:
            if proc.returncode is None:
                proc.kill()
                await proc.wait()

        # Delivery consumes/revokes the guest grant and deletes temp bytes.
        await self.wait_for(lambda: self.hub_temp_files() == [])
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=guest["cookie"])
        self.assertEqual(status, 401, err)
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200, grants)
        guest_grant = next(
            g for g in grants["grants"] if g["grantId"] == guest["grant"]["grantId"]
        )
        self.assertEqual(guest_grant["status"], "revoked")
        self.assertEqual(guest_grant["scope"]["remainingItems"], 0)

        # Hub revocation deletes partial temp bytes immediately.
        owner_b = await env.pair_browser(self.tv, "room_owner")
        status, created, _, _ = await self.owner_create(owner_b, make_body(png))
        self.assertEqual(status, 201, created)
        pid = created["transferId"]
        status, chunk_resp, _, _ = await self.owner_chunk(
            owner_b, pid, png[:4096], start=0, total=len(png)
        )
        self.assertEqual(status, 200, chunk_resp)
        self.assertEqual(len(self.hub_temp_files()), 1)
        status, revoked, _ = await env.console(
            "DELETE", f"/v1/devices/{dev}/grants/{owner_b['grant']['grantId']}"
        )
        self.assertEqual(status, 200, revoked)
        self.assertEqual(self.hub_temp_files(), [])
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=owner_b["cookie"])
        self.assertEqual(status, 401, err)


if __name__ == "__main__":
    unittest.main()
