"""Deterministic 2.2 video integration: real hub + sandbox worker + remote JS.

Runs the actual loopback HTTPS/WSS hub (ephemeral test PKI, temporary SQLite),
its real transfer engine and sandboxed offline MP4 worker over a short locally
generated synthetic >4 MiB moov-at-end MP4, the actual remote browser upload
API/media runner modules via Node, and an authenticated synthetic mTLS TV for
single-range content reads and seeking.

No Gradle, browser, devices, external network, real secrets, or production
services. Synthetic media is generated at test time; nothing is committed.
"""
from __future__ import annotations

import asyncio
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
from hub.transfers.video import resolve_video_tools  # noqa: E402

DRIVER = HERE / "remote_video_driver.mjs"
MAX_CHUNK_BYTES = 4_194_304
MIN_SOURCE_BYTES = 4_300_000
MARKER = b"SYNTHETIC-VIDEO-22-INTEGRATION-MARKER-7c31d9"


def video_caps() -> dict[str, Any]:
    caps = copy.deepcopy(default_capabilities())
    caps["transfers"] = {"supported": True, "images": True, "video": True}
    return caps


def no_video_caps() -> dict[str, Any]:
    caps = copy.deepcopy(default_capabilities())
    # Explicitly omit "video": lack of opt-in must prevent video.
    caps["transfers"] = {"supported": True, "images": True}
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


class Video22IntegrationTest(unittest.IsolatedAsyncioTestCase):
    data: bytes
    sha256: str
    boxes: dict[bytes, tuple[int, int]]
    clip_path: Path
    remote_snapshot: Path
    node_bin: str

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        node_bin = os.environ.get("NODE_BIN") or shutil.which("node")
        if not node_bin:
            raise unittest.SkipTest("node executable missing")
        work_base = Path("/tmp/opencode") if Path("/tmp/opencode").is_dir() else None
        cls._fixture_tmp = tempfile.TemporaryDirectory(
            prefix="masach-video22-fixtures-",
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
        cls.node_bin = node_bin

    @classmethod
    def tearDownClass(cls) -> None:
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
        self.owner_other = await self.env.pair_browser(self.tv_other, "room_owner")
        # Wrong-room TV is explicitly video-capable so its content denial is
        # the generic foreign-room 404, not an earlier capability 409.
        self.ws_other = await self.env.open_tv_ws(
            self.tv_other, capabilities=video_caps(),
        )
        # Main TV initially opts into images only and omits explicit video.
        self.ws_main_initial = await self.env.open_tv_ws(
            self.tv, capabilities=no_video_caps(), state_revision=1,
        )

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    @property
    def hub_temp_dir(self) -> Path:
        return self.env.config.data_dir / "incoming-transfers"

    def temp_files(self) -> list[Path]:
        if not self.hub_temp_dir.exists():
            return []
        return sorted(self.hub_temp_dir.iterdir())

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
                    f"unexpected ws message {msg.get('type')} waiting for {wanted}"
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
        config_path = self.env.root / f"video22-{mode}-{time.time_ns()}.json"
        config_path.write_text(json.dumps(config, ensure_ascii=False), encoding="utf-8")
        proc = await asyncio.create_subprocess_exec(
            self.node_bin,
            str(DRIVER),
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

    def assert_content_headers(self, headers: Any, length: int) -> None:
        self.assertEqual(headers.get("Content-Type"), "application/octet-stream")
        self.assertEqual(headers.get("Content-Length"), str(length))
        self.assertEqual(headers.get("Accept-Ranges"), "bytes")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")
        self.assertNotIn("Content-Disposition", headers)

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

    async def test_video_22_real_hub_remote_runner_sandbox_tv_ranges_and_cleanup(self) -> None:
        env = self.env
        dev = self.tv["device_id"]

        # ---- Missing explicit video capability prevents video ------------
        device_without_video = await self.wait_device_video_capability(
            self.owner, dev, False,
        )
        transfers = device_without_video["capabilities"]["transfers"]
        self.assertTrue(transfers.get("supported"))
        self.assertTrue(transfers.get("images"))
        self.assertNotIn("video", transfers)
        self.assertEqual(self.temp_files(), [])

        capability_config = self.driver_config(self.owner, dev)
        capability = await self.run_driver("capability", capability_config)
        self.assertEqual(capability["session"]["role"], "room_owner")
        self.assertTrue(capability["session"]["hasTransferCreate"])
        self.assertEqual(
            capability["device"]["capabilitiesTransfers"],
            {"supported": True, "images": True},
        )
        self.assertFalse(capability["selection"]["videoCapability"]["supported"])
        self.assertFalse(capability["selection"]["videoCapability"]["video"])
        self.assertFalse(capability["selection"]["canStartVideo"])
        self.assertEqual(
            capability["selection"]["policy"],
            {"allowImages": True, "allowVideo": False},
        )
        self.assertFalse(capability["selection"]["checked"]["ok"])
        self.assertEqual(capability["selection"]["checked"]["reason"], "video")
        self.assertFalse(capability["panel"]["hasVideoInput"])
        self.assertTrue(capability["panel"]["showsVideoNotOffered"])
        self.assertFalse(capability["panel"]["hasVideoMeta"])
        self.assertFalse(capability["create"]["ok"])
        self.assertEqual(capability["create"]["error"]["code"], "not_supported")
        self.assertEqual(capability["create"]["error"]["status"], 409)
        self.assertEqual(self.temp_files(), [])

        # ---- Reconnect same paired TV with explicit video capability ------
        self.ws = await env.open_tv_ws(
            self.tv, capabilities=video_caps(), state_revision=2,
        )
        await self.wait_device_video_capability(self.owner, dev, True)

        # ---- Real remote JS owner hash/create/interrupted upload/resume ----
        upload_config = {
            **self.driver_config(self.owner, dev),
            "interruptSecondPutOnce": True,
        }
        upload = await self.run_driver("upload", upload_config)
        self.assertEqual(upload["session"]["role"], "room_owner")
        self.assertTrue(upload["session"]["hasTransferCreate"])
        self.assertTrue(upload["selection"]["videoCapability"]["supported"])
        self.assertTrue(upload["selection"]["videoCapability"]["video"])
        self.assertTrue(upload["selection"]["canStartVideo"])
        self.assertTrue(upload["selection"]["checked"]["ok"])
        self.assertEqual(upload["selection"]["checked"]["kind"], "video")
        self.assertEqual(upload["selection"]["checked"]["mediaType"], "video/mp4")
        self.assertEqual(upload["source"]["byteLength"], len(self.data))
        self.assertEqual(upload["source"]["sha256"], self.sha256)
        self.assertEqual(upload["source"]["hashSliceCount"], 5)
        self.assertEqual(upload["source"]["hashLastHashedBytes"], len(self.data))

        created = upload["created"]
        self.assertTrue(created["valid"])
        self.assertEqual(created["kind"], "video")
        self.assertEqual(created["mediaType"], "video/mp4")
        self.assertEqual(created["state"], "created")
        self.assertEqual(created["sizeBytes"], len(self.data))
        self.assertEqual(created["maxChunkBytes"], MAX_CHUNK_BYTES)
        tid = created["transferId"]

        first = upload["first"]
        self.assertEqual(first["outcome"], "paused")
        self.assertEqual(first["phase"], "chunk")
        self.assertEqual(first["receivedBytes"], MAX_CHUNK_BYTES)
        self.assertEqual(first["error"]["code"], "network")
        self.assertFalse(first["hasReceipt"])
        self.assertEqual(len(self.temp_files()), 1)
        # The runner performs a real GET after the interrupted chunk; the hub
        # reports the exact nextOffset and no ready/display receipt yet.
        before_resume = upload["beforeResume"]
        self.assertTrue(before_resume["valid"])
        self.assertEqual(before_resume["state"], "uploading")
        self.assertEqual(before_resume["receivedBytes"], MAX_CHUNK_BYTES)
        self.assertEqual(before_resume["nextOffset"], MAX_CHUNK_BYTES)
        self.assertFalse(before_resume["hasReceipt"])

        second = upload["second"]
        self.assertEqual(second["outcome"], "ready")
        self.assertEqual(second["state"], "ready_for_target")
        self.assertIn("uploading", second["stages"])
        self.assertIn("completing", second["stages"])
        self.assertIn("verifying", second["stages"])
        self.assertTrue(second["verificationPollingUsed"])
        self.assertEqual(upload["constants"]["videoVerifyPollTimeoutMs"], 120000)
        self.assertGreaterEqual(
            upload["constants"]["videoVerifyPollTimeoutMs"],
            2 * 45000,
        )
        receipt = upload["receipt"]
        self.assertEqual(set(receipt.keys()), {
            "receiptId", "transferId", "targetDeviceId", "mediaType", "sizeBytes",
            "sha256", "readyAt", "expiresAt",
        })
        self.assertEqual(receipt["transferId"], tid)
        self.assertEqual(receipt["targetDeviceId"], dev)
        self.assertEqual(receipt["mediaType"], "video/mp4")
        self.assertEqual(receipt["sizeBytes"], len(self.data))
        self.assertEqual(receipt["sha256"], self.sha256)
        self.assertEqual(
            env.server.hub.contracts.errors(
                "transfer.schema.json#/$defs/TransferReceipt", receipt,
            ),
            [],
        )
        self.assertEqual(
            env.server.hub.contracts.errors(
                "transfer.schema.json#/$defs/TransferCompleteResponse",
                {
                    "protocolVersion": "1.0", "transferId": tid,
                    "deviceId": dev, "state": "ready_for_target",
                    "receipt": receipt,
                },
            ),
            [],
        )
        self.assertTrue(upload["readyStatus"]["valid"])
        self.assertEqual(upload["readyStatus"]["state"], "ready_for_target")
        self.assertTrue(upload["readyStatus"]["hasReceipt"])
        self.assert_authenticated_mutations(upload["requests"])
        tid_path = f"/v1/transfers/{tid}"
        transfer_mutations = [
            (item["method"], item["path"], item["status"])
            for item in upload["requests"]
            if item["method"] in ("POST", "PUT", "DELETE")
        ]
        self.assertEqual(
            transfer_mutations,
            [
                ("POST", f"/v1/devices/{dev}/transfers", 201),
                ("PUT", tid_path, 200),
                ("PUT", tid_path, None),
                ("PUT", tid_path, 200),
                ("POST", tid_path + "/complete", 202),
            ],
        )
        complete_index = next(
            index for index, item in enumerate(upload["requests"])
            if item["method"] == "POST" and item["path"] == tid_path + "/complete"
        )
        post_complete_gets = [
            item for item in upload["requests"][complete_index + 1:]
            if item["method"] == "GET" and item["path"] == tid_path
            and item["status"] == 200
        ]
        self.assertGreaterEqual(len(post_complete_gets), 1)
        self.assertTrue(
            any(item.get("failed") == "synthetic_loopback_interruption"
                for item in upload["requests"])
        )

        # No false "displayed/played" claim in the browser UI or receipt shape.
        ready_panel = upload["readyPanel"]
        self.assertTrue(ready_panel["hasReadyVideoStatus"])
        self.assertTrue(ready_panel["hasReceiptMeta"])
        self.assertFalse(ready_panel["hasVideoElement"])
        self.assertFalse(ready_panel["hasAutoplay"])
        self.assertFalse(ready_panel["hasBlobUrl"])
        self.assertFalse(ready_panel["hasDataVideoUrl"])
        self.assertFalse(ready_panel["hasReceiptDisplayedClaim"])

        # ---- Real WSS ready notification (receipt, not display ack) --------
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

        # ---- Prove actual sandbox video worker supplied the evidence -------
        self.assertIs(transfer_api.verify_video_fd, video_module.verify_fd)
        engine = env.server.hub.transfers.engine
        self.assertIsNone(engine._validator)
        record = engine._records[tid]
        self.assertIsNotNone(record.validation)
        self.assertTrue(record.validation.accepted)
        self.assertEqual(
            record.validation.validator, "hub.transfers.video.OfflineVideoValidator",
        )
        self.assertEqual(record.validation.media_type.value, "video/mp4")
        self.assertEqual((record.validation.width, record.validation.height), (64, 48))
        self.assertEqual(record.validation.sha256, self.sha256)
        self.assertEqual(record.validation.size_bytes, len(self.data))

        # ---- Authenticated synthetic TV full/range reads and seek ---------
        self.assertEqual(len(self.temp_files()), 1)
        status, full, headers = await self.fetch_content(self.tv, tid)
        self.assertEqual(status, 200)
        self.assertEqual(full, self.data)
        self.assert_content_headers(headers, len(self.data))
        self.assertNotIn("Content-Range", headers)
        self.assertNotIn("Content-Disposition", headers)

        chunk = MAX_CHUNK_BYTES
        moov_start, moov_end_excl = self.boxes[b"moov"]
        mdat_start = self.boxes[b"mdat"][0]
        range_cases = [
            (0, 99),
            (chunk - 24, chunk + 40),  # crosses the 4 MiB upload chunk boundary
            (moov_start, moov_end_excl - 1),  # moov-at-end seek
            (mdat_start, mdat_start + 63),
        ]
        for start, end in range_cases:
            status, piece, headers = await self.fetch_content(
                self.tv, tid, range_header=f"bytes={start}-{end}",
            )
            self.assertEqual(status, 206, piece[:80])
            self.assertEqual(piece, self.data[start:end + 1])
            self.assert_content_headers(headers, end - start + 1)
            self.assertEqual(
                headers.get("Content-Range"),
                f"bytes {start}-{end}/{len(self.data)}",
            )
            self.assertNotIn("Content-Disposition", headers)

        # Reassemble the entire source from two 206 range responses across the
        # chunk boundary and require exact byte equality.
        status, prefix, headers = await self.fetch_content(
            self.tv, tid, range_header=f"bytes=0-{chunk - 1}",
        )
        self.assertEqual(status, 206)
        self.assertEqual(prefix, self.data[:chunk])
        self.assert_content_headers(headers, chunk)
        self.assertEqual(
            headers.get("Content-Range"), f"bytes 0-{chunk - 1}/{len(self.data)}",
        )
        status, suffix, headers = await self.fetch_content(
            self.tv, tid, range_header=f"bytes={chunk}-{len(self.data) - 1}",
        )
        self.assertEqual(status, 206)
        self.assertEqual(suffix, self.data[chunk:])
        self.assert_content_headers(headers, len(self.data) - chunk)
        self.assertEqual(
            headers.get("Content-Range"),
            f"bytes {chunk}-{len(self.data) - 1}/{len(self.data)}",
        )
        self.assertEqual(prefix + suffix, self.data)

        # Malformed multi-range fails closed without bytes or cleanup.
        status, bad_body, headers = await self.fetch_content(
            self.tv, tid, range_header="bytes=0-1,2-3",
        )
        self.assertEqual(status, 416)
        self.assertEqual(
            headers.get("Content-Range"), f"bytes */{len(self.data)}",
        )
        self.assertEqual(headers.get("Accept-Ranges"), "bytes")
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertNotIn(MARKER, bad_body)
        parsed = json.loads(bad_body.decode("utf-8"))
        self.assertEqual(parsed["error"]["code"], "invalid_request")
        self.assertEqual(
            parsed["error"]["details"].get("reason"), "range_not_satisfiable",
        )

        # Multiple ranges must not consume the video receipt/bytes.
        self.assertEqual(len(self.temp_files()), 1)
        status, ready_status, _, _ = await env.request(
            "GET", f"/v1/transfers/{tid}", cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 200)
        self.assertEqual(ready_status["state"], "ready_for_target")
        self.assertEqual(ready_status["receipt"], receipt)

        # ---- Wrong-room and unauthenticated content denial ----------------
        status, err, _, _ = await env.request(
            "GET", f"/v1/transfers/{tid}", cookie=self.owner_other["cookie"],
        )
        self.assertEqual(status, 404, err)
        self.assertEqual(err["error"]["code"], "not_found")
        status, err, _, _ = await env.request(
            "DELETE", f"/v1/transfers/{tid}",
            cookie=self.owner_other["cookie"],
            origin=env.config.public_origin, csrf=self.owner_other["csrf"],
        )
        self.assertEqual(status, 404, err)
        self.assertEqual(err["error"]["code"], "not_found")
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/transfers",
            cookie=self.owner_other["cookie"],
            origin=env.config.public_origin, csrf=self.owner_other["csrf"],
            json_body={
                "protocolVersion": "1.0", "kind": "video",
                "mediaType": "video/mp4", "sizeBytes": len(self.data),
                "sha256": self.sha256,
            },
        )
        self.assertEqual(status, 404, err)
        status, denied, _ = await self.fetch_content(self.tv_other, tid)
        self.assertEqual(status, 404)
        self.assertNotIn(MARKER, denied)
        denied_json = json.loads(denied.decode("utf-8"))
        self.assertEqual(denied_json["error"]["code"], "not_found")
        status, browser_body, _, _ = await env.request(
            "GET", f"/v1/transfers/{tid}/content",
            cookie=self.owner["cookie"],
        )
        self.assertEqual(status, 401, browser_body)
        self.assertEqual(len(self.temp_files()), 1)

        # ---- Real remote JS cancel + hub cleanup returns no stale receipt --
        cancel_config = {
            **self.driver_config(self.owner, dev),
            "transferId": tid,
        }
        cancelled = await self.run_driver("cancel", cancel_config)
        self.assertEqual(cancelled["before"]["state"], "ready_for_target")
        self.assertTrue(cancelled["before"]["hasReceipt"])
        self.assertTrue(cancelled["cancel"]["valid"])
        self.assertEqual(cancelled["cancel"]["state"], "cancelled")
        self.assertTrue(cancelled["cancel"]["cancelledAt"])
        self.assertTrue(cancelled["after"]["valid"])
        self.assertEqual(cancelled["after"]["state"], "cancelled")
        self.assertIsNone(cancelled["after"]["receipt"])
        self.assert_authenticated_mutations(cancelled["requests"])
        self.assertTrue(
            any(item["method"] == "DELETE" and item["status"] == 200
                for item in cancelled["requests"])
        )
        self.assertEqual(self.temp_files(), [])
        status, after_fetch, _ = await self.fetch_content(self.tv, tid)
        self.assertEqual(status, 409, after_fetch[:80])
        after_json = json.loads(after_fetch.decode("utf-8"))
        self.assertEqual(after_json["error"]["code"], "conflict")
        self.assertNotIn(MARKER, after_fetch)

    async def test_delayed_verification_and_lost_complete_response_real_js_loopback(self) -> None:
        """Gate the real worker, observe verifying polls, and drop one
        complete response after the hub accepted it. Timing is deterministic:
        the driver advances only after Python observes a real verifying GET,
        and the gate is released only after that observation.
        """
        env = self.env
        dev = self.tv["device_id"]
        self.ws = await env.open_tv_ws(
            self.tv, capabilities=video_caps(), state_revision=3,
        )
        await self.wait_device_video_capability(self.owner, dev, True)
        gateway = env.server.hub.transfers

        for drop_complete in (False, True):
            with self.subTest(drop_complete=drop_complete):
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
                    if not release.wait(timeout=6.0):
                        raise RuntimeError("delayed verification gate timed out")
                    return real_verify(fd, media_type, **kwargs)

                real_get_status = gateway.get_status

                def observed_status(ctx, transfer_id):
                    result = real_get_status(ctx, transfer_id)
                    state = str(result.get("state"))
                    has_receipt = result.get("receipt") is not None
                    timeline.append((transfer_id, state, has_receipt))
                    if state == "verifying" and not has_receipt:
                        verify_seen.set()
                    return result

                config = {
                    **self.driver_config(self.owner, dev),
                    "dropCompleteResponseOnce": drop_complete,
                }
                with mock.patch.object(
                    transfer_api, "verify_video_fd", side_effect=gated_worker
                ), mock.patch.object(
                    gateway, "get_status", side_effect=observed_status
                ):
                    task = asyncio.create_task(self.run_driver("delayed", config))
                    try:
                        self.assertTrue(
                            await asyncio.to_thread(started.wait, 5.0),
                            "real worker never started",
                        )
                        self.assertTrue(
                            await asyncio.to_thread(verify_seen.wait, 5.0),
                            "runner never polled the real verifying state",
                        )
                        self.assertEqual(len(self.temp_files()), 1)
                        self.assertFalse(any(
                            state in ("ready_for_target", "rejected", "expired", "cancelled")
                            for _tid, state, _receipt in timeline
                        ), timeline)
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
                timeline_states = [state for _tid, state, _has in timeline]
                self.assertIn("verifying", timeline_states)
                self.assertTrue(any(
                    state == "verifying" and not has_receipt
                    for _tid, state, has_receipt in timeline
                ))
                self.assertEqual(result["result"]["outcome"], "ready")
                self.assertEqual(result["result"]["state"], "ready_for_target")
                self.assertEqual(result["result"]["stages"].count("verifying"), 1)
                self.assertIn("uploading", result["result"]["stages"])
                self.assertIn("completing", result["result"]["stages"])
                self.assertEqual(result["defaultVerifyTimeoutMs"], 120000)
                self.assertEqual(result["videoVerifyPollTimeoutMs"], 120000)
                self.assertEqual(result["videoWorkerWallTimeoutMs"], 45000)
                self.assertGreaterEqual(
                    result["videoVerifyPollTimeoutMs"],
                    2 * result["videoWorkerWallTimeoutMs"],
                )
                receipt = result["result"]["receipt"]
                self.assertEqual(set(receipt.keys()), {
                    "receiptId", "transferId", "targetDeviceId", "mediaType",
                    "sizeBytes", "sha256", "readyAt", "expiresAt",
                })
                tid = result["created"]["transferId"]
                self.assertEqual(receipt["transferId"], tid)
                self.assertEqual(receipt["targetDeviceId"], dev)
                self.assertEqual(receipt["mediaType"], "video/mp4")
                self.assertEqual(receipt["sizeBytes"], len(self.data))
                self.assertEqual(receipt["sha256"], self.sha256)
                self.assertEqual(
                    env.server.hub.contracts.errors(
                        "transfer.schema.json#/$defs/TransferReceipt", receipt,
                    ),
                    [],
                )
                complete_requests = [
                    item for item in result["requests"]
                    if item["method"] == "POST"
                    and item["path"].endswith(f"/transfers/{tid}/complete")
                ]
                self.assertEqual(len(complete_requests), 1)
                self.assertEqual(complete_requests[0]["status"], 202)
                if drop_complete:
                    self.assertTrue(result["lostResponseTriggered"])
                    self.assertEqual(
                        complete_requests[0].get("failed"),
                        "synthetic_lost_complete_response",
                    )
                    status_gets = [
                        item for item in result["requests"]
                        if item["method"] == "GET"
                        and item["path"] == f"/v1/transfers/{tid}"
                    ]
                    self.assertGreaterEqual(len(status_gets), 2)
                    self.assertTrue(all(item["status"] == 200 for item in status_gets))
                else:
                    self.assertFalse(result["lostResponseTriggered"])
                    self.assertIsNone(complete_requests[0].get("failed"))
                self.assert_authenticated_mutations(result["requests"])

                frame = await self.receive_type(self.ws, "transfer.ready")
                self.assertEqual(
                    env.server.hub.contracts.errors(
                        "ws-server.schema.json#/$defs/TransferReadyMessage", frame,
                    ),
                    [],
                )
                self.assertEqual(frame["receipt"], receipt)
                status, cancelled, _, _ = await env.request(
                    "DELETE", f"/v1/transfers/{tid}",
                    cookie=self.owner["cookie"],
                    origin=env.config.public_origin,
                    csrf=self.owner["csrf"],
                )
                self.assertEqual(status, 200, cancelled)
                self.assertEqual(cancelled["state"], "cancelled")
                self.assertEqual(self.temp_files(), [])
                await asyncio.sleep(0.05)
                self.assertEqual(dict(gateway._verification_tasks), {})


if __name__ == "__main__":
    unittest.main()
