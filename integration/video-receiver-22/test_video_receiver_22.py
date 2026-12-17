"""Deterministic 2.2 video receiver integration: real Node remote upload +
real sandboxed hub loopback + actual Kotlin video receiver classes.

Combines the existing integration/video-22 real Node remote upload driver and
real loopback HTTPS/WSS HubServer (ephemeral test PKI/SQLite, bounded
Bubblewrap/prlimit/ffprobe/ffmpeg MP4 worker) with the actual Kotlin
VideoTransferWire, VideoTransferServerSession,
OkHttpVideoRangeTransport/VideoRangeStreamOpener/VideoRangeResponseValidator,
OkHttpTransferApprovalTransport and VideoTransferReceiverController.

The Kotlin playback engine is synthetic: it performs real single-range mTLS
reads over the production private-hub transport (including moov-at-end) and
emits synthetic track/size/duration/first-frame callbacks. No Media3, Android
runtime, decoder, codec or display is exercised or claimed.

No Gradle, devices/ADB, external network, browser, real keys or production
services are used. Synthetic media is generated at test time; nothing is
committed.
"""
from __future__ import annotations

import asyncio
import base64
import copy
import hashlib
import json
import os
import shutil
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from pathlib import Path
from typing import Any
from unittest import mock

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
if str(REPO_ROOT) not in sys.path:
    sys.path.insert(0, str(REPO_ROOT))

from hub.config import Timing  # noqa: E402
from hub.tests.support import HubEnv, default_capabilities  # noqa: E402
from hub.transfers import api as transfer_api  # noqa: E402
from hub.transfers import video as video_module  # noqa: E402
from hub.transfers.models import TransferState  # noqa: E402

KOTLIN_HARNESS = HERE / "android" / "VideoReceiver22Check.kt"
REMOTE_DRIVER = REPO_ROOT / "integration" / "video-22" / "remote_video_driver.mjs"
PAIRING_DIR = REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/pairing"
TRANSFERS_DIR = REPO_ROOT / "app/src/main/java/io/github/davidrotner/masach/remote/transfers"
TRANSFERS_VIDEO_DIR = TRANSFERS_DIR / "video"
MAIN_CLASS = "io.github.davidrotner.masach.remote.transfers.video.VideoReceiver22CheckKt"

MAX_CHUNK_BYTES = 4_194_304
MIN_SOURCE_BYTES = 4_300_000
MARKER = b"SYNTHETIC-VIDEO-22-INTEGRATION-MARKER-7c31d9"


def video_caps() -> dict[str, Any]:
    caps = copy.deepcopy(default_capabilities())
    caps["transfers"] = {"supported": True, "images": True, "video": True}
    return caps


def _box(kind: bytes, payload: bytes) -> bytes:
    return (8 + len(payload)).to_bytes(4, "big") + kind + payload


def mp4_boxes(data: bytes) -> list[tuple[bytes, int, int]]:
    boxes: list[tuple[bytes, int, int]] = []
    offset = 0
    while offset + 8 <= len(data):
        size = int.from_bytes(data[offset:offset + 4], "big")
        kind = data[offset + 4:offset + 8]
        header = 8
        if size == 1:
            if offset + 16 > len(data):
                raise AssertionError("truncated extended box")
            size = int.from_bytes(data[offset + 8:offset + 16], "big")
            header = 16
        elif size == 0:
            size = len(data) - offset
        if size < header or offset + size > len(data):
            raise AssertionError(f"invalid MP4 box {kind!r} at {offset}")
        boxes.append((kind, offset, offset + size))
        offset += size
    if offset != len(data):
        raise AssertionError("trailing bytes after MP4 boxes")
    return boxes


def pad_before_moov_with_free(
    clip: bytes, *, marker: bytes = MARKER, min_size: int = MIN_SOURCE_BYTES,
) -> bytes:
    """Add a top-level free box after mdat before moov (>4 MiB, moov stays last)."""
    boxes = mp4_boxes(clip)
    moov = next(box for box in boxes if box[0] == b"moov")
    payload_size = max(0, min_size - len(clip) - 8)
    if payload_size < len(marker):
        raise AssertionError("synthetic clip too large for requested free padding")
    payload = marker + b"\x00" * (payload_size - len(marker))
    free = _box(b"free", payload)
    padded = clip[:moov[1]] + free + clip[moov[1]:]
    padded_boxes = mp4_boxes(padded)
    kinds = [box[0] for box in padded_boxes]
    if kinds[0] != b"ftyp" or kinds[-1] != b"moov":
        raise AssertionError(f"unexpected synthetic MP4 layout: {kinds}")
    if kinds.index(b"mdat") >= kinds.index(b"moov"):
        raise AssertionError("mdat must precede moov for moov-at-end seek test")
    if len(padded) != min_size:
        raise AssertionError("padded synthetic MP4 size mismatch")
    if len(padded) <= MAX_CHUNK_BYTES:
        raise AssertionError("synthetic MP4 must exceed one 4 MiB upload chunk")
    return padded


def generate_synthetic_mp4(output: Path) -> bytes:
    from hub.transfers.video import resolve_video_tools

    tools = resolve_video_tools()
    if not (tools.ffmpeg and tools.ffprobe and tools.bwrap and tools.prlimit):
        raise unittest.SkipTest("video worker sandbox tools unavailable")
    env = {**os.environ, "OMP_NUM_THREADS": "1"}
    command = [
        tools.ffmpeg,
        "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
        "-threads", "1", "-filter_threads", "1",
        "-f", "lavfi", "-i", "testsrc=size=64x48:rate=10:duration=0.25",
        "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.25",
        "-c:v", "libx264", "-preset", "ultrafast", "-threads", "1",
        "-pix_fmt", "yuv420p", "-profile:v", "baseline",
        "-c:a", "aac", "-b:a", "32k", "-shortest",
        str(output),
    ]
    proc = subprocess.run(
        command,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        timeout=40,
        check=False,
        env=env,
    )
    if proc.returncode != 0 or not output.is_file():
        raise AssertionError(f"synthetic MP4 generation failed: {proc.stderr[:300]!r}")
    clip = output.read_bytes()
    return pad_before_moov_with_free(clip)


def find_jar(module: str, artifact: str, preferred_version: str | None = None) -> Path | None:
    root = Path.home() / ".gradle/caches/modules-2/files-2.1" / module / artifact
    candidates = sorted(root.glob("*/*/*.jar")) if root.exists() else []
    version = preferred_version
    if version is None and candidates:
        version = candidates[-1].parent.parent.name
    if version:
        exact = [
            p for p in candidates
            if p.parent.parent.name == version and p.name == f"{artifact}-{version}.jar"
        ]
        if exact:
            return exact[-1]
        matching = [p for p in candidates if p.parent.parent.name == version]
        if matching:
            return matching[-1]
    if candidates:
        exact_any = [p for p in candidates if p.name == f"{artifact}-{p.parent.parent.name}.jar"]
        if exact_any:
            return exact_any[-1]
        return candidates[-1]
    wrapper = Path.home() / ".gradle/wrapper/dists"
    alt = sorted(wrapper.glob(f"**/{artifact}-*.jar"))
    return alt[-1] if alt else None


_KOTLIN_CACHE: dict[str, Any] | None = None


def _java_bin() -> str:
    home = os.environ.get("JAVA_HOME")
    if home:
        candidate = Path(home) / "bin" / "java"
        if candidate.is_file():
            return str(candidate)
    found = shutil.which("java")
    if not found:
        raise RuntimeError("java executable missing")
    return found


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
    android_sdk = Path(os.environ.get("ANDROID_HOME") or "/home/david/Android/Sdk")
    android_jar = android_sdk / "platforms" / "android-34" / "android.jar"
    required = [compiler, stdlib, script, daemon, coroutines, annotations, okhttp, okio]
    if any(p is None or not p.is_file() for p in required):
        raise RuntimeError("required Kotlin/OkHttp/Android jars missing locally")
    if not android_jar.is_file():
        raise RuntimeError(f"Android platform jar missing: {android_jar}")

    sources = sorted(PAIRING_DIR.glob("*.kt")) + sorted(
        p for p in TRANSFERS_DIR.glob("*.kt") if p.name != "TransferImageScreen.kt"
    ) + sorted(
        p for p in TRANSFERS_VIDEO_DIR.glob("*.kt")
        if p.name not in ("AndroidMedia3VideoEngine.kt", "VideoTransferScreen.kt")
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
    cache_root = work_base / "masach-video-receiver-22-kotlin-cache"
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
            _java_bin(),
            "-cp", compiler_cp,
            "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
            "-no-reflect", "-no-stdlib",
            "-cp", compile_cp,
            "-d", str(temp_classes),
            *[str(p) for p in sources],
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
        if proc.returncode != 0:
            shutil.rmtree(temp_build, ignore_errors=True)
            raise RuntimeError(
                "Kotlin video receiver harness compile failed:\n"
                f"{proc.stdout}\n{proc.stderr}"
            )
        try:
            os.replace(temp_build, cached)
        except OSError:
            shutil.rmtree(temp_build, ignore_errors=True)
            class_file = classes / (MAIN_CLASS.replace(".", "/") + ".class")
    if not class_file.is_file():
        raise RuntimeError("Kotlin video receiver harness class file missing")
    runtime_cp = ":".join(
        str(p) for p in [classes, stdlib, coroutines, okhttp, okio, annotations]
    )
    _KOTLIN_CACHE = {
        "java": _java_bin(),
        "cp": runtime_cp,
        "main": MAIN_CLASS,
    }
    return _KOTLIN_CACHE


def make_video_body(data: bytes) -> dict[str, Any]:
    return {
        "protocolVersion": "1.0",
        "kind": "video",
        "mediaType": "video/mp4",
        "sizeBytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


class VideoReceiver22IntegrationTest(unittest.IsolatedAsyncioTestCase):
    data: bytes
    sha256: str
    boxes: dict[bytes, tuple[int, int]]
    clip_path: Path
    remote_snapshot: Path
    node_bin: str
    kotlin: dict[str, Any]

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        node_bin = os.environ.get("NODE_BIN") or shutil.which("node")
        if not node_bin:
            raise unittest.SkipTest("node executable missing")
        if not REMOTE_DRIVER.is_file():
            raise unittest.SkipTest("integration/video-22 real Node remote driver missing")
        cls.node_bin = node_bin
        cls.kotlin = ensure_kotlin_harness()
        work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else None
        cls._fixture_tmp = tempfile.TemporaryDirectory(
            prefix="masach-video-receiver-22-fixtures-",
            dir=str(work_base) if work_base is not None else None,
        )
        fixture = Path(cls._fixture_tmp.name)
        cls.clip_path = fixture / "synthetic-large-moov-end.mp4"
        cls.data = generate_synthetic_mp4(cls.clip_path)
        cls.clip_path.write_bytes(cls.data)
        cls.sha256 = hashlib.sha256(cls.data).hexdigest()
        parsed = mp4_boxes(cls.data)
        cls.boxes = {box[0]: (box[1], box[2]) for box in parsed}
        cls.remote_snapshot = fixture / "remote"
        shutil.copytree(REPO_ROOT / "remote", cls.remote_snapshot)

    @classmethod
    def tearDownClass(cls) -> None:
        if hasattr(cls, "_fixture_tmp"):
            cls._fixture_tmp.cleanup()
        super().tearDownClass()

    async def asyncSetUp(self) -> None:
        self.assertGreater(len(self.data), MAX_CHUNK_BYTES)
        self.assertEqual(len(self.data), MIN_SOURCE_BYTES)
        self.assertEqual(self.boxes[b"moov"][1], len(self.data))
        self.assertIn(MARKER, self.data)

        self.env = HubEnv(timing=Timing(transfer_guest_approval_seconds=5.0))
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.tv_other = await self.env.enroll_tv("חדר אחר")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=video_caps())
        await self.wait_device_video_capability(self.owner, self.tv["device_id"], True)
        self.fixture_dir = Path(tempfile.mkdtemp(prefix="masach-video-receiver-22-"))
        self.addCleanup(lambda: shutil.rmtree(self.fixture_dir, ignore_errors=True))
        self.temp_kotlin = self.fixture_dir / "receiver-temp"
        self.temp_kotlin.mkdir()

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    @property
    def hub_temp_dir(self) -> Path:
        return self.env.config.data_dir / "incoming-transfers"

    def temp_files(self) -> list[Path]:
        if not self.hub_temp_dir.exists():
            return []
        return sorted(self.hub_temp_dir.iterdir())

    async def wait_for(self, predicate, timeout: float = 5.0) -> None:
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            if predicate():
                return
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError("condition not reached in time")
            await asyncio.sleep(0.02)

    async def wait_device_video_capability(
        self, who: dict[str, Any], device_id: str, expected: bool,
    ) -> dict[str, Any]:
        deadline = asyncio.get_running_loop().time() + 3.0
        while True:
            status, payload, _, _ = await self.env.request(
                "GET", f"/v1/devices/{device_id}", cookie=who["cookie"],
            )
            if status == 200:
                caps = payload["device"].get("capabilities") or {}
                transfers = caps.get("transfers") if isinstance(caps, dict) else None
                video = isinstance(transfers, dict) and transfers.get("video") is True
                if video is expected:
                    return payload["device"]
            if asyncio.get_running_loop().time() >= deadline:
                raise AssertionError("device video capability did not converge")
            await asyncio.sleep(0.02)

    async def receive_type(self, ws, wanted: str, timeout: float = 5.0) -> dict[str, Any]:
        async def _wait() -> dict[str, Any]:
            while True:
                msg = await ws.receive_json(timeout=timeout)
                if msg.get("type") == wanted:
                    return msg
                if msg.get("type") in ("heartbeat.ack", "pairing.pending"):
                    continue
                raise AssertionError(
                    f"unexpected ws message {msg.get('type')} waiting for {wanted}: {msg}"
                )
        return await asyncio.wait_for(_wait(), timeout=timeout)

    def driver_config(self, who: dict[str, Any], device_id: str) -> dict[str, Any]:
        return {
            "publicOrigin": self.env.base,
            "connectHost": "127.0.0.1",
            "caPath": str(self.env.pki["ca_cert"]),
            "ownerCookie": who["cookie"],
            "deviceId": device_id,
            "sourcePath": str(self.clip_path),
            "sizeBytes": len(self.data),
            "sha256": self.sha256,
        }

    async def run_driver(
        self, mode: str, config: dict[str, Any], *, timeout: float = 60.0,
    ) -> dict[str, Any]:
        config_path = self.fixture_dir / f"node-{mode}-{time.time_ns()}.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        proc = await asyncio.create_subprocess_exec(
            self.node_bin,
            str(REMOTE_DRIVER),
            mode,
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
            raise AssertionError(f"video driver timeout for {mode}")
        out_text = stdout.decode("utf-8", errors="replace")
        err_text = stderr.decode("utf-8", errors="replace")
        try:
            result = json.loads(out_text) if out_text else None
        except Exception:
            result = None
        if proc.returncode != 0 or not isinstance(result, dict):
            raise AssertionError(
                f"video driver {mode} failed (rc={proc.returncode})\n"
                f"STDERR:\n{err_text}\nSTDOUT:\n{out_text[:4000]}"
            )
        self.assertNotIn(self.sha256, err_text)
        return result

    def pki_config(self, tv: dict[str, Any]) -> dict[str, Any]:
        return {
            "baseUrl": self.env.base,
            "caCertPath": str(self.env.pki["ca_cert"]),
            "clientCertPath": str(tv["cert_path"]),
            "clientKeyPath": str(tv["key_path"]),
            "deviceId": tv["device_id"],
            "roomId": tv["room_id"],
            "roomName": tv["room_name"],
        }

    def source_config(self) -> dict[str, Any]:
        return {
            "path": str(self.clip_path),
            "size": len(self.data),
            "sha256": self.sha256,
            "moovStart": self.boxes[b"moov"][0],
            "mdatStart": self.boxes[b"mdat"][0],
            "chunkBytes": MAX_CHUNK_BYTES,
        }

    def kotlin_config(
        self, ready_frame: dict[str, Any], *, include_negatives: bool = True,
    ) -> dict[str, Any]:
        config = {
            **self.pki_config(self.tv),
            "otherTv": self.pki_config(self.tv_other),
            "connectionId": self.tv["connection_id"],
            "instanceId": self.tv["instance_id"],
            "source": self.source_config(),
            "readyFrame": json.dumps(ready_frame, ensure_ascii=False),
            "tempRoot": str(self.temp_kotlin),
        }
        if include_negatives:
            wrong_room = copy.deepcopy(ready_frame)
            wrong_room["roomId"] = "room_other_000001"
            wrong_device = copy.deepcopy(ready_frame)
            wrong_device["deviceId"] = "dev_other_tv_0001"
            wrong_target = copy.deepcopy(ready_frame)
            wrong_target["receipt"]["targetDeviceId"] = "dev_other_tv_0001"
            wrong_connection = copy.deepcopy(ready_frame)
            wrong_connection["connectionId"] = "conn_other_000001"
            wrong_instance = copy.deepcopy(ready_frame)
            wrong_instance["targetInstanceId"] = "instance_other_0001"
            config["negativeFrames"] = {
                "wrong-room": json.dumps(wrong_room, ensure_ascii=False),
                "wrong-device": json.dumps(wrong_device, ensure_ascii=False),
                "wrong-target": json.dumps(wrong_target, ensure_ascii=False),
                "wrong-connection": json.dumps(wrong_connection, ensure_ascii=False),
                "wrong-instance": json.dumps(wrong_instance, ensure_ascii=False),
            }
            config["negativeFailures"] = {
                "wrong-room": "ROOM_MISMATCH",
                "wrong-device": "TARGET_DEVICE_MISMATCH",
                "wrong-target": "TARGET_DEVICE_MISMATCH",
                "wrong-connection": "STALE_SESSION",
                "wrong-instance": "STALE_SESSION",
            }
        return config

    async def run_kotlin(
        self, mode: str, config: dict[str, Any], *, timeout: float = 120.0,
    ) -> str:
        config_path = self.fixture_dir / f"kconfig-{mode}-{os.urandom(4).hex()}.json"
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
            f"Kotlin receiver harness {mode} failed rc={proc.returncode}\n"
            f"STDOUT:\n{out_text}\nSTDERR:\n{err_text}",
        )
        self.assertNotIn("FAIL\t", out_text + err_text)
        self.assertNotIn(self.sha256, out_text)
        return out_text

    def assert_authenticated_mutations(self, requests: list[dict[str, Any]]) -> None:
        mutations = [
            item for item in requests
            if item.get("method") in ("POST", "PUT", "DELETE")
            and item.get("status") is not None
        ]
        self.assertTrue(mutations)
        for item in mutations:
            self.assertTrue(item.get("hasOrigin"), item)
            self.assertTrue(item.get("hasCsrf"), item)
            self.assertTrue(item.get("hasCookie"), item)

    async def fetch_content(
        self, tv: dict[str, Any], transfer_id: str, *, range_header: str | None = None,
    ) -> tuple[int, bytes, Any]:
        assert self.env.http is not None
        headers = {}
        if range_header is not None:
            headers["Range"] = range_header
        async with self.env.http.request(
            "GET", f"{self.env.base}/v1/transfers/{transfer_id}/content",
            ssl=tv["ssl"], headers=headers,
        ) as resp:
            raw = await resp.read()
            return resp.status, raw, resp.headers.copy()

    def assert_receipt_exact(self, receipt: dict[str, Any], transfer_id: str) -> None:
        self.assertEqual(set(receipt.keys()), {
            "receiptId", "transferId", "targetDeviceId", "mediaType", "sizeBytes",
            "sha256", "readyAt", "expiresAt",
        })
        self.assertEqual(receipt["transferId"], transfer_id)
        self.assertEqual(receipt["targetDeviceId"], self.tv["device_id"])
        self.assertEqual(receipt["mediaType"], "video/mp4")
        self.assertEqual(receipt["sizeBytes"], len(self.data))
        self.assertEqual(receipt["sha256"], self.sha256)
        self.assertEqual(
            self.env.server.hub.contracts.errors(
                "transfer.schema.json#/$defs/TransferReceipt", receipt,
            ),
            [],
        )

    def assert_owner_output(self, out: str) -> None:
        for expected in (
            "OK\tstrict-wire\tREADY ",
            "OK\tnegative-wrong-room\tREJECTED ROOM_MISMATCH NO_NETWORK",
            "OK\tnegative-wrong-device\tREJECTED TARGET_DEVICE_MISMATCH NO_NETWORK",
            "OK\tnegative-wrong-target\tREJECTED TARGET_DEVICE_MISMATCH NO_NETWORK",
            "OK\tnegative-wrong-connection\tREJECTED STALE_SESSION NO_NETWORK",
            "OK\tnegative-wrong-instance\tREJECTED STALE_SESSION NO_NETWORK",
            "OK\tnegative-other-identity\tREJECTED ROOM_MISMATCH NO_NETWORK",
            "OK\toffered\tREADY_TO_PLAY ",
            "OK\tfirst-frame-truth-opening\tOPENING_NOT_PLAYING CALLBACKS=0",
            "OK\towner-ranges\tCOUNT=6\t",
            "MOOV_BYTE_EQUAL=true",
            "FULL_BYTE_EQUAL=true",
            "NO_FULL_RANGE=true",
            "ENDPOINT_EXACT=true",
            "HEADERS_OK=true",
            "OK\tfirst-frame-truth\tPLAYING_AFTER_SYNTHETIC_CALLBACK CALLBACK_ONCE=true",
            "OK\tseek\tFORWARD_10000=true BACK_0=true",
            "OK\tphysical-stop\tSTOPPED PHYSICAL_STOP ENGINE_STOPPED=true CALLBACK=true STALE_IGNORED=true NO_TEMP=true",
            "OK\tconnection-lost-cleanup\tSTOPPED CONNECTION_LOST CALLBACK=true ENGINE_STOPPED=true STALE_IGNORED=true NO_TEMP=true",
            "OK\tpairing-revoked-cleanup\tSTOPPED PAIRING_REVOKED CALLBACK=true ENGINE_STOPPED=true STALE_IGNORED=true NO_TEMP=true",
            "OK\tauthorization-revoked-cleanup\tSTOPPED AUTHORIZATION_REVOKED CALLBACK=true ENGINE_STOPPED=true STALE_IGNORED=true NO_TEMP=true",
            "OK\tlifecycle-stop-cleanup\tSTOPPED LIFECYCLE_STOP CALLBACK=true ENGINE_STOPPED=true STALE_IGNORED=true NO_TEMP=true",
            "OK\tmidstream-cancel\tSTOPPED PHYSICAL_STOP OUTCOME=CANCELLED RESPONSE_CLOSED=true CALLBACK=true NO_TEMP=true",
            "DONE\towner",
        ):
            self.assertIn(expected, out)
        moov_start, moov_end = self.boxes[b"moov"]
        mdat_start = self.boxes[b"mdat"][0]
        for range_label, start, end in (
            ("prefix", 0, 65_535),
            ("moov-at-end-seek", moov_start, len(self.data) - 1),
            ("mdat-seek", mdat_start, mdat_start + 63),
            ("cross-chunk", MAX_CHUNK_BYTES - 24, MAX_CHUNK_BYTES + 40),
            ("reassemble-prefix", 0, MAX_CHUNK_BYTES - 1),
            ("reassemble-suffix", MAX_CHUNK_BYTES, len(self.data) - 1),
        ):
            self.assertIn(
                f"RANGE\towner-{range_label}\t{start}-{end}\tequal=true\theaders=true",
                out,
            )

    async def create_owner_video_gated_delayed(self) -> tuple[str, dict[str, Any], dict[str, Any]]:
        env = self.env
        dev = self.tv["device_id"]
        gateway = env.server.hub.transfers
        started = threading.Event()
        release = threading.Event()
        verify_seen = threading.Event()
        lock = threading.Lock()
        calls: list[int] = []
        timeline: list[tuple[str, str, bool]] = []
        real_verify = video_module.verify_fd

        def gated_worker(fd, media_type, **kwargs):
            with lock:
                calls.append(threading.get_ident())
            started.set()
            if not release.wait(timeout=15.0):
                raise RuntimeError("delayed verification gate timed out")
            return real_verify(fd, media_type, **kwargs)

        real_get_status = gateway.get_status

        def observed_status(ctx, transfer_id):
            result = real_get_status(ctx, transfer_id)
            state = str(result.get("state"))
            has_receipt = result.get("receipt") is not None
            with lock:
                timeline.append((transfer_id, state, has_receipt))
            if state == "verifying" and not has_receipt:
                verify_seen.set()
            return result

        config = {
            **self.driver_config(self.owner, dev),
            "dropCompleteResponseOnce": True,
        }
        with mock.patch.object(
            transfer_api, "verify_video_fd", side_effect=gated_worker,
        ), mock.patch.object(gateway, "get_status", side_effect=observed_status):
            task = asyncio.create_task(self.run_driver("delayed", config))
            try:
                self.assertTrue(
                    await asyncio.to_thread(started.wait, 10.0),
                    "real worker never started",
                )
                self.assertTrue(
                    await asyncio.to_thread(verify_seen.wait, 10.0),
                    "Node runner never polled real verifying status",
                )
                self.assertEqual(len(self.temp_files()), 1)
                with lock:
                    snapshot = list(timeline)
                self.assertFalse(any(
                    state in ("ready_for_target", "rejected", "expired", "cancelled")
                    for _tid, state, _receipt in snapshot
                ), snapshot)
                release.set()
                result = await asyncio.wait_for(task, timeout=30.0)
            finally:
                release.set()
                if not task.done():
                    task.cancel()
                    try:
                        await task
                    except BaseException:
                        pass
        self.assertEqual(len(calls), 1)
        self.assertNotEqual(calls[0], threading.get_ident())
        with lock:
            states = [(state, has_receipt) for _tid, state, has_receipt in timeline]
        self.assertIn(("verifying", False), states)
        self.assertIn(("ready_for_target", True), states)
        self.assertEqual(result["result"]["outcome"], "ready")
        self.assertEqual(result["result"]["state"], "ready_for_target")
        self.assertEqual(result["result"]["stages"].count("verifying"), 1)
        self.assertTrue(result["lostResponseTriggered"])
        self.assertEqual(result["videoVerifyPollTimeoutMs"], 120000)
        self.assertEqual(result["defaultVerifyTimeoutMs"], 120000)
        tid = result["created"]["transferId"]
        receipt = result["result"]["receipt"]
        self.assert_receipt_exact(receipt, tid)
        complete_requests = [
            item for item in result["requests"]
            if item["method"] == "POST"
            and item["path"].endswith(f"/transfers/{tid}/complete")
        ]
        self.assertEqual(len(complete_requests), 1)
        self.assertEqual(complete_requests[0]["status"], 202)
        self.assertEqual(
            complete_requests[0].get("failed"),
            "synthetic_lost_complete_response",
        )
        self.assert_authenticated_mutations(result["requests"])

        frame = await self.receive_type(self.ws, "transfer.ready")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferReadyMessage", frame,
            ),
            [],
        )
        self.assertEqual(frame["connectionId"], self.tv["connection_id"])
        self.assertEqual(frame["targetInstanceId"], self.tv["instance_id"])
        self.assertEqual(frame["deviceId"], dev)
        self.assertEqual(frame["roomId"], self.tv["room_id"])
        self.assertEqual(frame["requesterRole"], "room_owner")
        self.assertEqual(frame["receipt"], receipt)
        return tid, frame, result

    async def create_owner_video_upload(self, who: dict[str, Any]) -> tuple[str, dict[str, Any], dict[str, Any]]:
        env = self.env
        dev = self.tv["device_id"]
        config = {
            **self.driver_config(who, dev),
            "interruptSecondPutOnce": True,
        }
        result = await self.run_driver("upload", config)
        tid = result["created"]["transferId"]
        self.assertEqual(result["first"]["outcome"], "paused")
        self.assertEqual(result["first"]["receivedBytes"], MAX_CHUNK_BYTES)
        self.assertEqual(result["beforeResume"]["nextOffset"], MAX_CHUNK_BYTES)
        self.assertEqual(result["second"]["outcome"], "ready")
        self.assertIn("verifying", result["second"]["stages"])
        receipt = result["receipt"]
        self.assert_receipt_exact(receipt, tid)
        self.assert_authenticated_mutations(result["requests"])
        frame = await self.receive_type(self.ws, "transfer.ready")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferReadyMessage", frame,
            ),
            [],
        )
        self.assertEqual(frame["deviceId"], dev)
        self.assertEqual(frame["roomId"], self.tv["room_id"])
        self.assertEqual(frame["requesterRole"], "room_owner")
        self.assertEqual(frame["receipt"], receipt)
        return tid, frame, result

    async def drain_stop_playback_command(self, request_id: str) -> dict[str, Any]:
        msg = await self.receive_type(self.ws, "command")
        self.assertEqual(msg["action"], "stopPlayback")
        self.assertEqual(msg["requestId"], request_id)
        self.assertEqual(
            self.env.server.hub.contracts.errors("ws-server.schema.json", msg),
            [],
        )
        await self.ws.send_str(json.dumps({
            "type": "command.result",
            "protocolVersion": "1.0",
            "deviceId": self.tv["device_id"],
            "instanceId": self.tv["instance_id"],
            "requestId": msg["requestId"],
            "sequence": msg["sequence"],
            "status": "applied",
            "completedAt": "2026-12-16T10:00:01Z",
            "duplicate": False,
            "result": {
                "outcome": "playback_stopped",
                "disposition": None,
                "handedOff": False,
            },
            "rejection": None,
        }))
        await asyncio.sleep(0.03)
        return msg

    async def stop_playback_for_tv(self, who: dict[str, Any]) -> str:
        request_id = f"req_stop_{int(time.time() * 1000) % 100000000:08d}"
        status, receipt, _, _ = await self.env.request(
            "POST", f"/v1/devices/{self.tv['device_id']}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "requestId": request_id,
                "action": "stopPlayback",
                "params": {},
            },
        )
        self.assertEqual(status, 202, receipt)
        await self.drain_stop_playback_command(request_id)
        return request_id

    async def assert_content_conflict(self, transfer_id: str) -> None:
        status, raw, _ = await self.fetch_content(self.tv, transfer_id)
        self.assertEqual(status, 409, raw[:100])
        self.assertNotIn(MARKER, raw)
        parsed = json.loads(raw.decode("utf-8"))
        self.assertEqual(parsed["error"]["code"], "conflict")

    async def test_owner_node_upload_async_verify_kotlin_ranges_first_frame_cancel_and_revoked(
        self,
    ) -> None:
        env = self.env
        tid, frame, _upload = await self.create_owner_video_gated_delayed()
        self.assertEqual(len(self.temp_files()), 1)

        output = await self.run_kotlin("owner", self.kotlin_config(frame))
        self.assert_owner_output(output)
        self.assertIn(f"READY {tid}", output)
        # Real Kotlin range reads do not consume/cancel the hub video receipt.
        self.assertEqual(len(self.temp_files()), 1)

        # Real Node remote cancel cleans the hub video transfer/receipt/bytes.
        cancel = await self.run_driver("cancel", {
            **self.driver_config(self.owner, self.tv["device_id"]),
            "transferId": tid,
        })
        self.assertEqual(cancel["before"]["state"], "ready_for_target")
        self.assertTrue(cancel["cancel"]["valid"])
        self.assertEqual(cancel["cancel"]["state"], "cancelled")
        self.assertTrue(cancel["cancel"]["cancelledAt"])
        self.assertTrue(cancel["after"]["valid"])
        self.assertEqual(cancel["after"]["state"], "cancelled")
        self.assertIsNone(cancel["after"]["receipt"])
        self.assert_authenticated_mutations(cancel["requests"])
        self.assertEqual(self.temp_files(), [])
        await self.assert_content_conflict(tid)

        # Kotlin receiver with the pre-cancel real ready frame fails closed on
        # the real hub 409 with no false first frame/playing.
        revoked_cfg = self.kotlin_config(frame, include_negatives=False)
        revoked_out = await self.run_kotlin("revoked", revoked_cfg)
        for expected in (
            "OK\trevoked-fetch\tFAILED CONFLICT NO_FIRST_FRAME CALLBACK_FAILED=true ENGINE_STOPPED=true NO_TEMP=true",
            "DONE\trevoked",
        ):
            self.assertIn(expected, revoked_out)

    async def test_upload_resume_stop_and_grant_revoke_disconnect_cleanup(self) -> None:
        env = self.env
        dev = self.tv["device_id"]

        # Interrupted/resumed real Node upload -> ready -> Kotlin receiver.
        tid_b, frame_b, _ = await self.create_owner_video_upload(self.owner)
        self.assertEqual(len(self.temp_files()), 1)
        out_b = await self.run_kotlin("owner", self.kotlin_config(frame_b))
        self.assert_owner_output(out_b)
        self.assertIn(f"READY {tid_b}", out_b)
        self.assertEqual(len(self.temp_files()), 1)

        # Hub stopPlayback cleanup deletes ready video temp/receipt.
        await self.stop_playback_for_tv(self.owner)
        await self.wait_for(lambda: self.temp_files() == [])
        status, st, _, _ = await env.request(
            "GET", f"/v1/transfers/{tid_b}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(st["state"], "cancelled")
        self.assertIsNone(st["receipt"])
        await self.assert_content_conflict(tid_b)

        # Second owner session uploads; revoking its grant cleans video bytes.
        owner_b = await env.pair_browser(self.tv, "room_owner")
        tid_r, frame_r, _ = await self.create_owner_video_upload(owner_b)
        self.assertEqual(len(self.temp_files()), 1)
        status, revoked, _ = await env.console(
            "DELETE", f"/v1/devices/{dev}/grants/{owner_b['grant']['grantId']}",
        )
        self.assertEqual(status, 200, revoked)
        await self.wait_for(lambda: self.temp_files() == [])
        await self.assert_content_conflict(tid_r)
        revoked_out = await self.run_kotlin(
            "revoked", self.kotlin_config(frame_r, include_negatives=False),
        )
        self.assertIn(
            "OK\trevoked-fetch\tFAILED CONFLICT NO_FIRST_FRAME CALLBACK_FAILED=true ENGINE_STOPPED=true NO_TEMP=true",
            revoked_out,
        )

        # Final ready video is cleaned when the TV WSS disconnects.
        tid_d, _frame_d, _ = await self.create_owner_video_upload(self.owner)
        self.assertEqual(len(self.temp_files()), 1)
        await self.ws.close()
        await self.wait_for(lambda: self.temp_files() == [])
        status, st_d, _, _ = await env.request(
            "GET", f"/v1/transfers/{tid_d}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(st_d["state"], "cancelled")
        self.assertIsNone(st_d["receipt"])
        await self.assert_content_conflict(tid_d)

    async def guest_chunk(
        self, who: dict[str, Any], tid: str, chunk: bytes, *, start: int, total: int,
    ) -> None:
        end = start + len(chunk) - 1
        status, body, _, _ = await self.env.request(
            "PUT", f"/v1/transfers/{tid}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            headers={
                "Content-Range": f"bytes {start}-{end}/{total}",
                "X-Masach-Chunk-SHA256": hashlib.sha256(chunk).hexdigest(),
            },
            raw_data=chunk,
            content_type="application/octet-stream",
        )
        self.assertEqual(status, 200, body)

    async def guest_upload(self, who: dict[str, Any], tid: str) -> None:
        offset = 0
        while offset < len(self.data):
            chunk = self.data[offset:offset + 1_048_576]
            await self.guest_chunk(who, tid, chunk, start=offset, total=len(self.data))
            offset += len(chunk)

    async def test_guest_video_physical_approval_kotlin_ranges_and_stop_cleanup(
        self,
    ) -> None:
        env = self.env
        dev = self.tv["device_id"]
        guest = await env.pair_browser(self.tv, "guest_share")
        body = make_video_body(self.data)
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/transfers",
            cookie=guest["cookie"], origin=env.config.public_origin,
            csrf=guest["csrf"], json_body=body,
        )
        self.assertEqual(status, 403, err)
        details = err["error"]["details"]
        self.assertEqual(details["reason"], "guest_approval_required")
        approval_id = details["approvalId"]
        self.assertEqual(self.temp_files(), [])

        approval_frame = await self.receive_type(self.ws, "transfer.approval_required")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferApprovalRequiredMessage",
                approval_frame,
            ),
            [],
        )
        self.assertEqual(approval_frame["requestId"], approval_id)
        self.assertEqual(approval_frame["mediaType"], "video/mp4")
        self.assertEqual(approval_frame["sizeBytes"], len(self.data))
        self.assertEqual(approval_frame["sha256"], self.sha256)
        self.assertEqual(approval_frame["role"], "guest_share")
        self.assertEqual(approval_frame["approvalMode"], "tv_physical_per_item")

        config = {
            **self.pki_config(self.tv),
            "connectionId": self.tv["connection_id"],
            "instanceId": self.tv["instance_id"],
            "source": self.source_config(),
            "approvalFrame": json.dumps(approval_frame, ensure_ascii=False),
            "tempRoot": str(self.temp_kotlin),
        }
        config_path = self.fixture_dir / "kconfig-guest.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        proc = await asyncio.create_subprocess_exec(
            self.kotlin["java"], "-cp", self.kotlin["cp"], self.kotlin["main"],
            "guest", str(config_path),
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )

        async def read_line(timeout: float = 30.0) -> str:
            assert proc.stdout is not None
            raw = await asyncio.wait_for(proc.stdout.readline(), timeout)
            if not raw:
                stderr = (
                    (await proc.stderr.read()).decode("utf-8", errors="replace")
                    if proc.stderr else ""
                )
                raise AssertionError(f"Kotlin guest harness exited early: {stderr}")
            return raw.decode("utf-8", errors="replace").rstrip("\n")

        try:
            self.assertEqual(await read_line(), f"PROMPT\t{approval_id}\tNO_FETCH")
            self.assertEqual(
                await read_line(),
                "OK\tguest-network-decision\tREJECTED GUEST_APPROVAL_SOURCE_NOT_PHYSICAL NO_NETWORK=true",
            )
            self.assertEqual(
                await read_line(), f"APPROVED\t{approval_id}\tMUTUAL_TLS=true",
            )
            self.assertEqual(self.temp_files(), [])

            status, created, _, _ = await env.request(
                "POST", f"/v1/devices/{dev}/transfers",
                cookie=guest["cookie"], origin=env.config.public_origin,
                csrf=guest["csrf"], json_body=body,
            )
            self.assertEqual(status, 201, created)
            guest_tid = created["transferId"]
            self.assertEqual(len(self.temp_files()), 1)
            await self.guest_upload(guest, guest_tid)
            status, completed, _, _ = await env.request(
                "POST", f"/v1/transfers/{guest_tid}/complete",
                cookie=guest["cookie"], origin=env.config.public_origin,
                csrf=guest["csrf"],
                json_body={
                    "protocolVersion": "1.0",
                    "sha256": self.sha256,
                    "sizeBytes": len(self.data),
                },
            )
            self.assertEqual(status, 202, completed)
            self.assertEqual(completed["state"], "verifying")
            self.assertIsNone(completed.get("receipt"))
            deadline = asyncio.get_running_loop().time() + 15.0
            while True:
                status, st, _, _ = await env.request(
                    "GET", f"/v1/transfers/{guest_tid}", cookie=guest["cookie"],
                )
                self.assertEqual(status, 200, st)
                if st["state"] == "ready_for_target":
                    break
                if st["state"] == "verifying":
                    self.assertIsNone(st["receipt"])
                self.assertIn(st["state"], ("verifying", "ready_for_target"), st)
                if asyncio.get_running_loop().time() >= deadline:
                    raise AssertionError("guest video verification timeout")
                await asyncio.sleep(0.02)
            self.assert_receipt_exact(st["receipt"], guest_tid)

            guest_ready = await self.receive_type(self.ws, "transfer.ready")
            self.assertEqual(
                env.server.hub.contracts.errors(
                    "ws-server.schema.json#/$defs/TransferReadyMessage", guest_ready,
                ),
                [],
            )
            self.assertEqual(guest_ready["requesterRole"], "guest_share")
            self.assertEqual(guest_ready["roomId"], self.tv["room_id"])
            self.assertEqual(guest_ready["deviceId"], dev)
            self.assertEqual(guest_ready["receipt"]["transferId"], guest_tid)
            self.assertEqual(guest_ready["receipt"]["sha256"], self.sha256)

            assert proc.stdin is not None
            frame_b64 = base64.b64encode(
                json.dumps(guest_ready, ensure_ascii=False).encode("utf-8")
            ).decode("ascii")
            proc.stdin.write(f"READY\t{frame_b64}\n".encode("ascii"))
            await proc.stdin.drain()
            lines: list[str] = []
            while True:
                line = await read_line(timeout=60.0)
                lines.append(line)
                if line == "DONE\tguest":
                    break
            text = "\n".join(lines)
            self.assertIn(f"READY_ACCEPTED\t{guest_tid}\tGUEST_APPROVED=true", lines)
            for expected in (
                "OK\tguest-first-frame-truth-opening\tOPENING_NOT_PLAYING CALLBACKS=0",
                "OK\tguest-ranges\tCOUNT=6\t",
                "MOOV_BYTE_EQUAL=true",
                "FULL_BYTE_EQUAL=true",
                "NO_FULL_RANGE=true",
                "ENDPOINT_EXACT=true",
                "HEADERS_OK=true",
                "OK\tguest-first-frame-truth\tPLAYING_AFTER_SYNTHETIC_CALLBACK CALLBACK_ONCE=true",
                "OK\tguest-stop\tSTOPPED PHYSICAL_STOP CALLBACK=true ENGINE_STOPPED=true NO_TEMP=true",
                "DONE\tguest",
            ):
                self.assertIn(expected, text)
            self.assertNotIn(self.sha256, text)
            moov_start, _moov_end = self.boxes[b"moov"]
            self.assertIn(
                f"RANGE\tguest-moov-at-end-seek\t{moov_start}-{len(self.data) - 1}\tequal=true\theaders=true",
                text,
            )
            proc.stdin.close()
            rc = await asyncio.wait_for(proc.wait(), timeout=20.0)
            stderr_text = (
                (await proc.stderr.read()).decode("utf-8", errors="replace")
                if proc.stderr else ""
            )
            self.assertEqual(rc, 0, f"Kotlin guest harness failed: {stderr_text}")
        finally:
            if proc.returncode is None:
                proc.kill()
                await proc.wait()

        # Video content reads do not consume the guest grant/bytes; stop cleanup
        # deletes target video temp, cancels transfer and revokes the grant.
        self.assertEqual(len(self.temp_files()), 1)
        await self.stop_playback_for_tv(self.owner)
        await self.wait_for(lambda: self.temp_files() == [])
        await self.assert_content_conflict(guest_tid)
        status, err, _, _ = await env.request("GET", "/v1/session", cookie=guest["cookie"])
        self.assertEqual(status, 401, err)
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200, grants)
        guest_grant = next(
            g for g in grants["grants"] if g["grantId"] == guest["grant"]["grantId"]
        )
        self.assertEqual(guest_grant["status"], "revoked")
        self.assertEqual(guest_grant["scope"]["remainingItems"], 0)
        # Guest transfer metadata stays scoped to the guest grant/session;
        # the owner cannot read it, while the hub engine records terminal
        # cancellation with no receipt.
        status, guest_status_err, _, _ = await env.request(
            "GET", f"/v1/transfers/{guest_tid}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 403, guest_status_err)
        self.assertEqual(guest_status_err["error"]["code"], "forbidden")
        record = env.server.hub.transfers.engine._records[guest_tid]
        self.assertIs(record.state, TransferState.CANCELLED)
        self.assertIsNone(record.receipt)


if __name__ == "__main__":
    unittest.main()
