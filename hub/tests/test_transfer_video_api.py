"""End-to-end 2.2 MP4 transfer API tests on ephemeral loopback hub.

Synthetic local ffmpeg clips (including a >1 MiB moov-at-end MP4), temporary
PKI/SQLite on loopback only: no real network, devices, services, JVM, secrets,
commits or delegation.
"""
from __future__ import annotations

import asyncio
import copy
import hashlib
import json
import logging
import shutil
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import zlib
from pathlib import Path
from unittest import mock

from hub.config import Timing
from hub.tests.support import HubEnv, default_capabilities, state_payload
from hub.transfers import TransferLimits
from hub.transfers import api as transfer_api
from hub.transfers import video as video_module
from hub.transfers.video import VideoWorkerResult, resolve_video_tools


def png_chunk(kind: bytes, data: bytes) -> bytes:
    return (
        struct.pack(">I", len(data))
        + kind
        + data
        + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    )


def make_png(width: int = 4, height: int = 3) -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    raw = b"".join(bytes([0]) + b"\xff\x00\x00" * width for _ in range(height))
    return (
        b"\x89PNG\r\n\x1a\n"
        + png_chunk(b"IHDR", ihdr)
        + png_chunk(b"IDAT", zlib.compress(raw))
        + png_chunk(b"IEND", b"")
    )


def video_caps(*, supported: bool = True, images: bool = True, video: bool = True) -> dict:
    caps = copy.deepcopy(default_capabilities())
    transfers: dict = {"supported": supported, "images": images}
    if video is not None:
        transfers["video"] = video
    caps["transfers"] = transfers
    return caps


def image_caps() -> dict:
    return video_caps(supported=True, images=True, video=False)


def make_body(data: bytes, *, kind: str = "image", media_type: str = "image/png") -> dict:
    return {
        "protocolVersion": "1.0",
        "kind": kind,
        "mediaType": media_type,
        "sizeBytes": len(data),
        "sha256": hashlib.sha256(data).hexdigest(),
    }


def mp4_boxes(data: bytes) -> list[tuple[bytes, int, int]]:
    boxes: list[tuple[bytes, int, int]] = []
    offset = 0
    while offset + 8 <= len(data):
        size = int.from_bytes(data[offset:offset + 4], "big")
        kind = data[offset + 4:offset + 8]
        if size < 8 or offset + size > len(data):
            break
        boxes.append((kind, offset, offset + size))
        offset += size
    return boxes


def _box(kind: bytes, payload: bytes) -> bytes:
    return struct.pack(">I4s", 8 + len(payload), kind) + payload


def pad_before_moov_with_free(clip: bytes, *, marker: bytes, min_size: int = 1_350_000) -> bytes:
    """Add a top-level free box between mdat and moov (>1MiB, moov stays last).

    Inserting after mdat preserves existing mdat/stco file offsets in moov.
    """
    boxes = mp4_boxes(clip)
    moov = next(box for box in boxes if box[0] == b"moov")
    payload_size = max(0, min_size - len(clip) - 8)
    payload = marker + b"\x00" * max(0, payload_size - len(marker))
    free = _box(b"free", payload)
    padded = clip[:moov[1]] + free + clip[moov[1]:]
    padded_boxes = mp4_boxes(padded)
    kinds = [box[0] for box in padded_boxes]
    assert kinds[0] == b"ftyp"
    assert kinds[-1] == b"moov", kinds
    assert kinds.index(b"mdat") < kinds.index(b"moov"), kinds
    assert len(padded) >= min_size
    return padded


def generate_tiny_mp4(directory: Path) -> bytes:
    tools = resolve_video_tools()
    if not (tools.ffmpeg and tools.ffprobe and tools.bwrap and tools.prlimit):
        raise unittest.SkipTest("video worker sandbox tools unavailable")
    output = directory / "synthetic-moov-end.mp4"
    proc = subprocess.run(
        [
            tools.ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
            "-f", "lavfi", "-i", "testsrc=size=64x48:rate=10:duration=0.25",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.25",
            "-c:v", "libx264", "-preset", "ultrafast", "-threads", "1",
            "-pix_fmt", "yuv420p", "-profile:v", "baseline",
            "-c:a", "aac", "-b:a", "32k", "-shortest",
            str(output),
        ],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        timeout=40,
        check=False,
    )
    if proc.returncode != 0 or not output.is_file():
        raise AssertionError(f"synthetic MP4 generation failed: {proc.stderr[:300]!r}")
    return output.read_bytes()


class TransferVideoApiTestBase(unittest.IsolatedAsyncioTestCase):
    transfer_limits = None
    clips: dict[str, bytes] = {}

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls._fixture_tmp = tempfile.TemporaryDirectory(prefix="masach-video-api-fixtures-")
        tiny = generate_tiny_mp4(Path(cls._fixture_tmp.name))
        boxes = mp4_boxes(tiny)
        assert boxes[0][0] == b"ftyp"
        assert boxes[-1][0] == b"moov"
        assert next(b for b in boxes if b[0] == b"mdat")[1] < boxes[-1][1]
        marker = b"SYNTHETIC-VIDEO-RAW-MEDIA-MARKER-API-5f2c71"
        big = pad_before_moov_with_free(tiny, marker=marker, min_size=1_350_000)
        cls.clips = {"small": tiny, "big": big, "marker": marker}

    @classmethod
    def tearDownClass(cls) -> None:
        cls._fixture_tmp.cleanup()
        super().tearDownClass()

    async def asyncSetUp(self) -> None:
        self.env = HubEnv(
            timing=Timing(transfer_guest_approval_seconds=1.5),
            transfer_limits=self.transfer_limits,
        )
        await self.env.start()
        self.tv = await self.env.enroll_tv("סלון")
        self.tv2 = await self.env.enroll_tv("חדר שינה")
        self.owner = await self.env.pair_browser(self.tv, "room_owner")
        self.family = await self.env.pair_browser(self.tv, "family_remote")
        self.guest = await self.env.pair_browser(self.tv, "guest_share")
        self.owner2 = await self.env.pair_browser(self.tv2, "room_owner")
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=video_caps())
        self.ws2 = await self.env.open_tv_ws(self.tv2, capabilities=video_caps())

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    @property
    def temp_dir(self) -> Path:
        return self.env.config.data_dir / "incoming-transfers"

    def temp_files(self) -> list[Path]:
        if not self.temp_dir.exists():
            return []
        return sorted(self.temp_dir.iterdir())

    def assert_schema(self, ref: str, body: dict) -> None:
        self.assertEqual(
            self.env.server.hub.contracts.errors(
                f"transfer.schema.json#/$defs/{ref}", body
            ),
            [],
            body,
        )

    async def create(self, who: dict, device_id: str, body: dict):
        return await self.env.request(
            "POST", f"/v1/devices/{device_id}/transfers",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body=body,
        )

    async def status(self, who: dict, transfer_id: str):
        return await self.env.request(
            "GET", f"/v1/transfers/{transfer_id}", cookie=who["cookie"],
        )

    async def put_chunk(self, who: dict, transfer_id: str, chunk: bytes,
                        *, start: int, total: int):
        end = start + len(chunk) - 1
        return await self.env.request(
            "PUT", f"/v1/transfers/{transfer_id}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            headers={
                "Content-Range": f"bytes {start}-{end}/{total}",
                "X-Masach-Chunk-SHA256": hashlib.sha256(chunk).hexdigest(),
            },
            raw_data=chunk, content_type="application/octet-stream",
        )

    async def upload_all(self, who: dict, transfer_id: str, data: bytes,
                         *, chunk_size: int = 524_288) -> None:
        offset = 0
        while offset < len(data):
            chunk = data[offset:offset + chunk_size]
            status, body, _, _ = await self.put_chunk(
                who, transfer_id, chunk, start=offset, total=len(data)
            )
            self.assertEqual(status, 200, body)
            offset += len(chunk)

    async def complete(self, who: dict, transfer_id: str, data: bytes):
        return await self.env.request(
            "POST", f"/v1/transfers/{transfer_id}/complete",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "sha256": hashlib.sha256(data).hexdigest(),
                "sizeBytes": len(data),
            },
        )

    async def cancel(self, who: dict, transfer_id: str):
        return await self.env.request(
            "DELETE", f"/v1/transfers/{transfer_id}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
        )

    async def create_and_ready_video(self, data: bytes, *, who=None, tv=None):
        who = who or self.owner
        tv = tv or self.tv
        status, created, _, _ = await self.create(
            who, tv["device_id"], make_body(data, kind="video", media_type="video/mp4")
        )
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.upload_all(who, tid, data)
        status, completed, _, _ = await self.complete(who, tid, data)
        self.assertEqual(status, 202, completed)
        self.assertEqual(completed["state"], "verifying", completed)
        status, ready, _, _ = await self.wait_terminal_status(
            who, tid, states=("ready_for_target", "rejected")
        )
        self.assertEqual(ready["state"], "ready_for_target", ready)
        return tid, ready

    async def wait_terminal_status(self, who: dict, transfer_id: str,
                                   states=("ready_for_target", "rejected", "expired", "cancelled"),
                                   timeout: float = 5.0):
        deadline = asyncio.get_running_loop().time() + timeout
        while True:
            status, body, headers, cookies = await self.status(who, transfer_id)
            if status == 200 and body.get("state") in states:
                return status, body, headers, cookies
            if asyncio.get_running_loop().time() >= deadline:
                self.fail(f"transfer did not reach {states}: {status} {body}")
            await asyncio.sleep(0.02)

    async def fetch_raw(self, tv: dict, transfer_id: str, *, range_header: str | None = None):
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

    async def receive_type(self, ws, wanted: str, timeout: float = 3.0) -> dict:
        async def _wait():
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

    async def send_caps(self, ws, tv: dict, revision: int, caps: dict) -> None:
        await ws.send_str(json.dumps(state_payload(
            tv["device_id"], tv["instance_id"], revision=revision, capabilities=caps,
        )))
        await asyncio.sleep(0.03)

    async def stop_playback(self, who: dict, tv: dict):
        return await self.env.request(
            "POST", f"/v1/devices/{tv['device_id']}/commands",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
            json_body={
                "protocolVersion": "1.0",
                "requestId": f"req_stop_{int(time.time() * 1000) % 100000000:08d}",
                "action": "stopPlayback",
                "params": {},
            },
        )


class TransferVideoApiFlowTest(TransferVideoApiTestBase):
    async def test_real_video_fd_ranges_seeking_capability_and_stop_cleanup(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        data = self.clips["big"]
        marker = self.clips["marker"]
        self.assertGreater(len(data), 1_048_576)

        # Strict video opt-in: images-only TV rejects video, no temp allocation.
        await self.send_caps(self.ws, self.tv, 2, image_caps())
        status, err, _, _ = await self.create(
            self.owner, dev,
            make_body(self.clips["small"], kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "not_supported")
        self.assertEqual(self.temp_files(), [])
        # Missing video flag is also opt-out.
        await self.send_caps(self.ws, self.tv, 3, video_caps(video=None))
        status, err, _, _ = await self.create(
            self.owner, dev,
            make_body(self.clips["small"], kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 409, err)
        await self.send_caps(self.ws, self.tv, 4, video_caps())

        # Auth/role/room isolation at create.
        status, err, _, _ = await self.create(
            self.family, dev,
            make_body(self.clips["small"], kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 403, err)
        status, err, _, _ = await self.create(
            self.owner2, dev,
            make_body(self.clips["small"], kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 404, err)

        status, created, _, _ = await self.create(
            self.owner, dev,
            make_body(data, kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 201, created)
        self.assert_schema("TransferCreateResponse", created)
        self.assertEqual(created["kind"], "video")
        self.assertEqual(created["mediaType"], "video/mp4")
        tid = created["transferId"]
        await self.upload_all(self.owner, tid, data, chunk_size=524_288)
        status, st, _, _ = await self.status(self.owner, tid)
        self.assertEqual(status, 200, st)
        self.assertEqual(st["receivedBytes"], len(data))

        real_video_verify = video_module.verify_fd
        worker_threads: list[int] = []
        marker_logs: list[str] = []
        handler = logging.Handler()
        handler.emit = lambda record: marker_logs.append(record.getMessage())  # type: ignore[method-assign]
        root = logging.getLogger()
        old_level = root.level
        root.addHandler(handler)
        root.setLevel(logging.DEBUG)

        def wrapped_video(fd, media_type, **kwargs):
            worker_threads.append(threading.get_ident())
            return real_video_verify(fd, media_type, **kwargs)

        try:
            with mock.patch.object(
                transfer_api, "verify_video_fd", side_effect=wrapped_video
            ), mock.patch.object(
                transfer_api, "verify_fd",
                side_effect=AssertionError("image worker called for video"),
            ):
                status, completed, _, _ = await self.complete(self.owner, tid, data)
                self.assertEqual(status, 202, completed)
                self.assert_schema("TransferCompleteResponse", completed)
                self.assertEqual(completed["state"], "verifying", completed)
                self.assertIsNone(completed["receipt"])
                status, ready, _, _ = await self.wait_terminal_status(
                    self.owner, tid, states=("ready_for_target", "rejected")
                )
            self.assertEqual(status, 200, ready)
            self.assert_schema("TransferStatusResponse", ready)
            self.assertEqual(ready["state"], "ready_for_target", ready)
            self.assertIsNotNone(ready["receipt"])
            self.assert_schema("TransferReceipt", ready["receipt"])
            self.assertEqual(ready["receipt"]["mediaType"], "video/mp4")
            self.assertEqual(ready["receipt"]["targetDeviceId"], dev)
            self.assertEqual(ready["receipt"]["sizeBytes"], len(data))
            self.assertEqual(
                ready["receipt"]["sha256"], hashlib.sha256(data).hexdigest()
            )
            self.assertEqual(len(worker_threads), 1)
            self.assertNotEqual(
                worker_threads[0], threading.get_ident(),
                "video worker must run outside the event-loop thread",
            )
            self.assertEqual(len(self.temp_files()), 1)

            notify = await self.receive_type(self.ws, "transfer.ready")
            self.assertEqual(
                env.server.hub.contracts.errors(
                    "ws-server.schema.json#/$defs/TransferReadyMessage", notify
                ),
                [], notify,
            )
            self.assertEqual(notify["receipt"]["transferId"], tid)
            self.assertEqual(notify["receipt"]["mediaType"], "video/mp4")

            # Full 200 stream.
            status, raw, headers = await self.fetch_raw(self.tv, tid)
            self.assertEqual(status, 200)
            self.assertEqual(raw, data)
            self.assertEqual(headers.get("Content-Length"), str(len(data)))
            self.assertEqual(headers.get("Content-Type"), "application/octet-stream")
            self.assertEqual(headers.get("Accept-Ranges"), "bytes")
            self.assertEqual(headers.get("Cache-Control"), "no-store")
            self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")

            # Single ranges: prefix, open-ended, suffix, clamped end, moov seek.
            for value, expected_slice, expected_range in (
                ("bytes=0-99", data[0:100], f"bytes 0-99/{len(data)}"),
                ("bytes=100-", data[100:], f"bytes 100-{len(data)-1}/{len(data)}"),
                ("bytes=-257", data[-257:], f"bytes {len(data)-257}-{len(data)-1}/{len(data)}"),
                (
                    f"bytes=10-{len(data) + 500}",
                    data[10:],
                    f"bytes 10-{len(data)-1}/{len(data)}",
                ),
            ):
                status, piece, headers = await self.fetch_raw(
                    self.tv, tid, range_header=value
                )
                self.assertEqual(status, 206, (value, piece[:100]))
                self.assertEqual(piece, expected_slice, value)
                self.assertEqual(headers.get("Content-Range"), expected_range)
                self.assertEqual(headers.get("Content-Length"), str(len(expected_slice)))
                self.assertEqual(headers.get("Accept-Ranges"), "bytes")
                self.assertEqual(headers.get("Cache-Control"), "no-store")

            # moov-at-end seeking without fetching the whole clip in one range.
            boxes = mp4_boxes(data)
            moov = next(b for b in boxes if b[0] == b"moov")
            mdat = next(b for b in boxes if b[0] == b"mdat")
            status, moov_bytes, headers = await self.fetch_raw(
                self.tv, tid, range_header=f"bytes={moov[1]}-{moov[2]-1}"
            )
            self.assertEqual(status, 206)
            self.assertEqual(moov_bytes, data[moov[1]:moov[2]])
            self.assertEqual(
                headers.get("Content-Range"),
                f"bytes {moov[1]}-{moov[2]-1}/{len(data)}",
            )
            status, mdat_head, _ = await self.fetch_raw(
                self.tv, tid, range_header=f"bytes={mdat[1]}-{mdat[1] + 63}"
            )
            self.assertEqual(status, 206)
            self.assertEqual(mdat_head, data[mdat[1]:mdat[1] + 64])

            # Receipt/temp bytes survive multiple ranges.
            self.assertEqual(len(self.temp_files()), 1)
            status, st, _, _ = await self.status(self.owner, tid)
            self.assertEqual(status, 200)
            self.assertEqual(st["state"], "ready_for_target")
            self.assertEqual(st["receipt"], ready["receipt"])

            # Malformed/multi/unsatisfiable ranges all fail closed with 416.
            bad_ranges = (
                "bytes=",
                "bytes=abc",
                "items=0-1",
                "bytes=5-2",
                "bytes=0-1,2-3",
                "bytes=-0",
                "bytes= 0-1",
                f"bytes={len(data)}-",
                f"bytes={len(data)}-{len(data) + 5}",
                "bytes=0-1/10",
            )
            for value in bad_ranges:
                status, body, headers = await self.fetch_raw(
                    self.tv, tid, range_header=value
                )
                self.assertEqual(status, 416, (value, body[:100]))
                self.assertEqual(headers.get("Content-Range"), f"bytes */{len(data)}")
                self.assertEqual(headers.get("Accept-Ranges"), "bytes")
                parsed = json.loads(body.decode("utf-8"))
                self.assertEqual(parsed["error"]["code"], "invalid_request")
                self.assertEqual(
                    parsed["error"]["details"].get("reason"),
                    "range_not_satisfiable",
                )
            self.assertEqual(len(self.temp_files()), 1)

            # mTLS target and room isolation.
            status, err, _, _ = await env.request(
                "GET", f"/v1/transfers/{tid}/content"
            )
            self.assertEqual(status, 401, err)
            status, body, headers = await self.fetch_raw(self.tv2, tid)
            self.assertEqual(status, 404, json.loads(body.decode("utf-8")))

            # Capability is rechecked for fetch (video false => 409).
            await self.send_caps(self.ws, self.tv, 5, image_caps())
            status, body, _ = await self.fetch_raw(self.tv, tid)
            self.assertEqual(status, 409, body)
            self.assertEqual(json.loads(body.decode("utf-8"))["error"]["code"], "not_supported")
            self.assertEqual(len(self.temp_files()), 1)
            await self.send_caps(self.ws, self.tv, 6, video_caps())
            status, piece, _ = await self.fetch_raw(
                self.tv, tid, range_header="bytes=0-15"
            )
            self.assertEqual((status, piece), (206, data[:16]))

            # stopPlayback command cleans video bytes/receipt.
            status, receipt, _, _ = await self.stop_playback(self.owner, self.tv)
            self.assertEqual(status, 202, receipt)
            self.assertEqual(self.temp_files(), [])
            status, st, _, _ = await self.status(self.owner, tid)
            self.assertEqual(status, 200)
            self.assertEqual(st["state"], "cancelled")
            self.assertIsNone(st["receipt"])
            status, body, _ = await self.fetch_raw(self.tv, tid)
            self.assertEqual(status, 409, body)

            # No media marker in logs/audit/SQLite.
            self.assertNotIn(marker.decode(), "\n".join(marker_logs))
            audits = env.server.store.fetchall("SELECT * FROM audit")
            self.assertNotIn(marker.decode(), json.dumps(audits, ensure_ascii=False))
            self.assertNotIn(marker, (env.config.data_dir / "hub.sqlite3").read_bytes())
        finally:
            root.removeHandler(handler)
            root.setLevel(old_level)

    async def test_guest_video_approval_multi_range_then_stop_consumes_grant(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        data = self.clips["small"]
        guest_body = make_body(data, kind="video", media_type="video/mp4")

        status, err, _, _ = await self.create(self.guest, dev, guest_body)
        self.assertEqual(status, 403, err)
        details = err["error"]["details"]
        self.assertEqual(details["reason"], "guest_approval_required")
        approval_id = details["approvalId"]
        self.assertEqual(self.temp_files(), [])
        frame = await self.receive_type(self.ws, "transfer.approval_required")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferApprovalRequiredMessage", frame
            ),
            [], frame,
        )
        self.assertEqual(frame["mediaType"], "video/mp4")
        self.assertEqual(frame["sizeBytes"], len(data))

        # Video capability is rechecked at physical approval decision.
        await self.send_caps(self.ws, self.tv, 2, image_caps())
        decision = {
            "protocolVersion": "1.0", "decision": "approve",
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        status, err, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv["ssl"], json_body=decision,
        )
        self.assertEqual(status, 409, err)
        await self.send_caps(self.ws, self.tv, 3, video_caps())
        status, approved, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv["ssl"], json_body=decision,
        )
        self.assertEqual(status, 200, approved)

        status, created, _, _ = await self.create(self.guest, dev, guest_body)
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.upload_all(self.guest, tid, data, chunk_size=16384)
        status, completed, _, _ = await self.complete(self.guest, tid, data)
        self.assertEqual(status, 202, completed)
        self.assertEqual(completed["state"], "verifying", completed)
        status, guest_ready_status, _, _ = await self.wait_terminal_status(
            self.guest, tid, states=("ready_for_target", "rejected")
        )
        self.assertEqual(guest_ready_status["state"], "ready_for_target", guest_ready_status)
        self.assertIsNotNone(guest_ready_status["receipt"])
        ready = await self.receive_type(self.ws, "transfer.ready")
        self.assertEqual(ready["requesterRole"], "guest_share")
        self.assertEqual(ready["receipt"]["mediaType"], "video/mp4")

        # Multiple ranges under the same receipt must not consume the guest.
        for value in ("bytes=0-511", "bytes=512-1023", "bytes=0-"):
            status, piece, _ = await self.fetch_raw(
                self.tv, tid, range_header=value
            )
            self.assertEqual(status, 206, body if (body := piece[:80]) else None)
            self.assertTrue(len(piece) > 0)
        self.assertEqual(len(self.temp_files()), 1)
        status, sess, _, _ = await env.request(
            "GET", "/v1/session", cookie=self.guest["cookie"]
        )
        self.assertEqual(status, 200, sess)
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"]
        )
        guest_grant = next(
            g for g in grants["grants"]
            if g["grantId"] == self.guest["grant"]["grantId"]
        )
        self.assertEqual(guest_grant["status"], "active")
        self.assertEqual(guest_grant["scope"]["remainingItems"], 0)

        # Stop ends the one-time guest item and deletes temp bytes.
        status, receipt, _, _ = await self.stop_playback(self.owner, self.tv)
        self.assertEqual(status, 202, receipt)
        self.assertEqual(self.temp_files(), [])
        status, err, _, _ = await env.request(
            "GET", "/v1/session", cookie=self.guest["cookie"]
        )
        self.assertEqual(status, 401, err)
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200, grants)
        guest_grant_after = next(
            g for g in grants["grants"]
            if g["grantId"] == self.guest["grant"]["grantId"]
        )
        self.assertEqual(guest_grant_after["status"], "revoked")
        self.assertEqual(guest_grant_after["scope"]["remainingItems"], 0)


class TransferVideoApiFailureAndConcurrencyTest(TransferVideoApiTestBase):
    async def test_rejections_worker_failure_and_bounded_video_concurrency(self) -> None:
        env = self.env
        dev = self.tv["device_id"]

        # Fake HTML declared video -> worker reject and temp deletion.
        fake = b"<html>SYNTHETIC-VIDEO-FAKE-MARKER</html>"
        status, created, _, _ = await self.create(
            self.owner, dev,
            make_body(fake, kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        await self.upload_all(self.owner, tid, fake, chunk_size=8)
        status, completing, _, _ = await self.complete(self.owner, tid, fake)
        self.assertEqual(status, 202, completing)
        self.assertEqual(completing["state"], "verifying", completing)
        status, rejected, _, _ = await self.wait_terminal_status(
            self.owner, tid, states=("rejected",)
        )
        self.assertEqual(status, 200, rejected)
        self.assertEqual(rejected["state"], "rejected", rejected)
        self.assertIsNone(rejected["receipt"])
        self.assertEqual(self.temp_files(), [])

        # Worker exception fails closed, deletes temp bytes, leaks nothing.
        tiny = self.clips["small"]
        status, created2, _, _ = await self.create(
            self.owner, dev,
            make_body(tiny, kind="video", media_type="video/mp4"),
        )
        self.assertEqual(status, 201, created2)
        tid2 = created2["transferId"]
        await self.upload_all(self.owner, tid2, tiny, chunk_size=1024)
        with mock.patch.object(
            transfer_api, "verify_video_fd",
            side_effect=RuntimeError("SYNTHETIC-WORKER-EXCEPTION-MARKER"),
        ):
            status, completing2, _, _ = await self.complete(self.owner, tid2, tiny)
            self.assertEqual(status, 202, completing2)
            self.assertEqual(completing2["state"], "verifying", completing2)
            status, rejected2, _, _ = await self.wait_terminal_status(
                self.owner, tid2, states=("rejected",)
            )
        self.assertEqual(status, 200, rejected2)
        self.assertEqual(rejected2["state"], "rejected", rejected2)
        self.assertIsNone(rejected2["receipt"])
        self.assertNotIn("SYNTHETIC-WORKER-EXCEPTION-MARKER", json.dumps(rejected2))
        self.assertEqual(self.temp_files(), [])

        # Two concurrent video completions are serialized (default bound 1)
        # and both run off the event-loop thread.
        bodies = []
        for who, tv, payload in (
            (self.owner, self.tv, b"video-one"),
            (self.owner2, self.tv2, b"video-two"),
        ):
            status, created_x, _, _ = await self.create(
                who, tv["device_id"],
                make_body(payload, kind="video", media_type="video/mp4"),
            )
            self.assertEqual(status, 201, created_x)
            xid = created_x["transferId"]
            await self.upload_all(who, xid, payload, chunk_size=1024)
            bodies.append((who, payload, xid))

        lock = threading.Lock()
        active = 0
        peak = 0
        threads: list[int] = []

        def slow_worker(fd, media_type, *, declared_size, **kwargs):
            nonlocal active, peak
            with lock:
                active += 1
                peak = max(peak, active)
                threads.append(threading.get_ident())
            time.sleep(0.2)
            with lock:
                active -= 1
            return VideoWorkerResult(
                accepted=True,
                media_type="video/mp4",
                width=64,
                height=48,
                size_bytes=declared_size,
            )

        with mock.patch.object(
            transfer_api, "verify_video_fd", side_effect=slow_worker
        ):
            results = await asyncio.gather(
                *[
                    self.complete(who, xid, payload)
                    for who, payload, xid in bodies
                ]
            )
            for status, completed, _, _ in results:
                self.assertEqual(status, 202, completed)
                self.assertEqual(completed["state"], "verifying", completed)
            settled = await asyncio.gather(
                *[
                    self.wait_terminal_status(who, xid, states=("ready_for_target",))
                    for who, _payload, xid in bodies
                ]
            )
        for status, completed, _, _ in settled:
            self.assertEqual(status, 200, completed)
            self.assertEqual(completed["state"], "ready_for_target", completed)
        self.assertEqual(peak, 1)
        self.assertEqual(len(threads), 2)
        self.assertTrue(all(t != threading.get_ident() for t in threads))
        self.assertEqual(len(self.temp_files()), 2)
        for who, _payload, xid in bodies:
            status, _, _, _ = await self.cancel(who, xid)
            self.assertEqual(status, 200)
        self.assertEqual(self.temp_files(), [])

    async def test_async_verifying_retry_cancel_and_single_worker_slot(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        tiny = self.clips["small"]
        first = None
        second = None
        for who, tv, target in (
            (self.owner, self.tv, "first"),
            (self.owner2, self.tv2, "second"),
        ):
            status, created, _, _ = await self.create(
                who, tv["device_id"],
                make_body(tiny, kind="video", media_type="video/mp4"),
            )
            self.assertEqual(status, 201, created)
            tid = created["transferId"]
            await self.upload_all(who, tid, tiny, chunk_size=1024)
            if target == "first":
                first = (who, tid)
            else:
                second = (who, tid)
        assert first is not None and second is not None
        started = threading.Event()
        release = threading.Event()
        lock = threading.Lock()
        calls = 0
        active = 0
        peak = 0

        def gated_worker(fd, media_type, *, declared_size, **kwargs):
            nonlocal calls, active, peak
            with lock:
                calls += 1
                call_number = calls
                active += 1
                peak = max(peak, active)
            try:
                if call_number == 1:
                    started.set()
                    if not release.wait(timeout=5.0):
                        raise RuntimeError("test gate timed out")
                time.sleep(0.02)
                return VideoWorkerResult(
                    accepted=True, media_type="video/mp4",
                    width=64, height=48, size_bytes=declared_size,
                )
            finally:
                with lock:
                    active -= 1

        try:
            with mock.patch.object(
                transfer_api, "verify_video_fd", side_effect=gated_worker
            ):
                status, completing, _, _ = await self.complete(*first, tiny)
                self.assertEqual(status, 202, completing)
                self.assertEqual(completing["state"], "verifying", completing)
                self.assertIsNone(completing["receipt"])
                self.assertTrue(await asyncio.to_thread(started.wait, 2.0))

                # While verifying: no receipt, content denied, retry complete
                # attaches to the same single verification task.
                status, st, _, _ = await self.status(*first)
                self.assertEqual(status, 200, st)
                self.assertEqual(st["state"], "verifying")
                self.assertIsNone(st["receipt"])
                status, denied, _ = await self.fetch_raw(self.tv, first[1])
                self.assertEqual(status, 409, denied)
                status, retry, _, _ = await self.complete(*first, tiny)
                self.assertEqual(status, 202, retry)
                self.assertEqual(retry["state"], "verifying")
                self.assertIsNone(retry["receipt"])
                await asyncio.sleep(0.05)
                self.assertEqual(calls, 1)

                # A second video completion waits for the first worker's
                # actual thread completion even after the first is cancelled.
                status, second_completing, _, _ = await self.complete(*second, tiny)
                self.assertEqual(status, 202, second_completing)
                self.assertEqual(second_completing["state"], "verifying")
                await asyncio.sleep(0.1)
                self.assertEqual(calls, 1)
                status, cancelled, _, _ = await self.cancel(*first)
                self.assertEqual(status, 200, cancelled)
                self.assertEqual(cancelled["state"], "cancelled")
                status, st_first, _, _ = await self.status(*first)
                self.assertEqual(status, 200, st_first)
                self.assertEqual(st_first["state"], "cancelled")
                self.assertIsNone(st_first["receipt"])
                release.set()
                status, ready_second, _, _ = await self.wait_terminal_status(
                    second[0], second[1], states=("ready_for_target", "rejected")
                )
                self.assertEqual(status, 200, ready_second)
                self.assertEqual(ready_second["state"], "ready_for_target")
                self.assertIsNotNone(ready_second["receipt"])
                self.assertEqual(ready_second["receipt"]["targetDeviceId"], self.tv2["device_id"])
                await asyncio.sleep(0.05)
                self.assertEqual(calls, 2)
                self.assertEqual(peak, 1)
                status, st_first, _, _ = await self.status(*first)
                self.assertEqual(status, 200, st_first)
                self.assertEqual(st_first["state"], "cancelled")
                self.assertIsNone(st_first["receipt"])
                self.assertEqual(len(self.temp_files()), 1)
                status, err, _, _ = await self.complete(*first, tiny)
                self.assertEqual(status, 409, err)
                self.assertEqual(err["error"]["code"], "conflict")
                self.assertEqual(
                    err["error"]["details"].get("reason"), "transfer_cancelled"
                )
                status, repeat_second, _, _ = await self.complete(*second, tiny)
                self.assertEqual(status, 202, repeat_second)
                self.assertEqual(repeat_second["state"], "ready_for_target")
                self.assertEqual(repeat_second["receipt"], ready_second["receipt"])
                self.assertEqual(calls, 2)
                cancelled_second = await self.cancel(*second)
                self.assertEqual(cancelled_second[0], 200)
                self.assertEqual(self.temp_files(), [])
                await asyncio.sleep(0.05)
                self.assertEqual(dict(env.server.hub.transfers._verification_tasks), {})
        finally:
            release.set()

    async def test_stop_playback_and_sweep_during_verifying_never_resurrect(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        tiny = self.clips["small"]
        engine = env.server.hub.transfers.engine
        original_limits = engine._limits
        engine._limits = TransferLimits(
            abandoned_delete_seconds=0.05,
            unused_temp_delete_seconds=900,
            absolute_expiry_seconds=7200,
        )
        self.addCleanup(lambda: setattr(engine, "_limits", original_limits))
        for action in ("stop", "revoke_grant", "logout", "expiry"):
            owner = await env.pair_browser(self.tv, "room_owner")
            status, created, _, _ = await self.create(
                owner, dev,
                make_body(tiny, kind="video", media_type="video/mp4"),
            )
            self.assertEqual(status, 201, created)
            tid = created["transferId"]
            await self.upload_all(owner, tid, tiny, chunk_size=1024)
            started = threading.Event()
            release = threading.Event()

            def gated_worker(fd, media_type, *, declared_size, **kwargs):
                started.set()
                if not release.wait(timeout=5.0):
                    raise RuntimeError("test gate timed out")
                return VideoWorkerResult(
                    accepted=True, media_type="video/mp4",
                    width=64, height=48, size_bytes=declared_size,
                )

            try:
                with mock.patch.object(
                    transfer_api, "verify_video_fd", side_effect=gated_worker
                ):
                    status, completing, _, _ = await self.complete(owner, tid, tiny)
                    self.assertEqual(status, 202, completing)
                    self.assertEqual(completing["state"], "verifying")
                    self.assertTrue(await asyncio.to_thread(started.wait, 2.0))
                    if action == "stop":
                        status, stopped, _, _ = await self.stop_playback(self.owner, self.tv)
                        self.assertEqual(status, 202, stopped)
                    elif action == "revoke_grant":
                        status, revoked, _ = await env.console(
                            "DELETE",
                            f"/v1/devices/{dev}/grants/{owner['grant']['grantId']}",
                        )
                        self.assertEqual(status, 200, revoked)
                    elif action == "logout":
                        status, out, _, _ = await env.request(
                            "DELETE", "/v1/session", cookie=owner["cookie"],
                            origin=env.config.public_origin, csrf=owner["csrf"],
                        )
                        self.assertEqual(status, 200, out)
                    else:
                        await asyncio.sleep(0.08)
                        await env.server.hub.sweep()
                    release.set()
                    await asyncio.sleep(0.08)
            finally:
                release.set()
            self.assertEqual(self.temp_files(), [])
            record = env.server.hub.transfers.engine._records.get(tid)
            self.assertIsNotNone(record)
            expected_state = (
                transfer_api.TransferState.EXPIRED
                if action == "expiry"
                else transfer_api.TransferState.CANCELLED
            )
            self.assertEqual(record.state, expected_state)
            self.assertIsNone(record.receipt)
            self.assertNotIn(tid, env.server.hub.transfers._ready_announced)
            self.assertNotIn(
                tid,
                env.server.hub.transfers._pending_ready.get(dev, {}),
            )
            await asyncio.sleep(0.05)
            self.assertEqual(dict(env.server.hub.transfers._verification_tasks), {})


class TransferVideoApiLifecycleTest(TransferVideoApiTestBase):
    transfer_limits = TransferLimits(
        abandoned_delete_seconds=60,
        unused_temp_delete_seconds=2.0,
        absolute_expiry_seconds=60,
    )

    async def test_disconnect_and_expiry_cleanup_video_preserve_images(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        tiny = self.clips["small"]
        png = make_png()

        # A ready image and a ready video on the same target.
        status, created_img, _, _ = await self.create(
            self.owner, dev, make_body(png)
        )
        self.assertEqual(status, 201, created_img)
        image_tid = created_img["transferId"]
        await self.upload_all(self.owner, image_tid, png, chunk_size=16)
        status, completed_img, _, _ = await self.complete(
            self.owner, image_tid, png
        )
        self.assertEqual(status, 202, completed_img)
        self.assertEqual(completed_img["state"], "verifying")
        status, image_ready, _, _ = await self.wait_terminal_status(
            self.owner, image_tid, states=("ready_for_target",)
        )
        self.assertEqual(image_ready["state"], "ready_for_target")

        video_tid, completed_video = await self.create_and_ready_video(tiny)
        self.assertEqual(completed_video["state"], "ready_for_target", completed_video)
        self.assertEqual(len(self.temp_files()), 2)

        # TV WSS disconnect deletes only video temp bytes; image remains until
        # explicit cancel (preserved JPEG/PNG semantics).
        await self.ws.close()
        deadline = asyncio.get_running_loop().time() + 3.0
        while len(self.temp_files()) != 1:
            if asyncio.get_running_loop().time() >= deadline:
                self.fail("video transfer not cleaned after TV disconnect")
            await asyncio.sleep(0.02)
        status, st, _, _ = await self.status(self.owner, video_tid)
        self.assertEqual(status, 200)
        self.assertEqual(st["state"], "cancelled")
        self.assertIsNone(st["receipt"])
        status, body, _ = await self.fetch_raw(self.tv, video_tid)
        self.assertEqual(status, 409, body)
        status, raw, _ = await self.fetch_raw(self.tv, image_tid)
        self.assertEqual((status, raw), (200, png))
        status, _, _, _ = await self.cancel(self.owner, image_tid)
        self.assertEqual(status, 200)
        self.assertEqual(self.temp_files(), [])

        # Reconnect TV and verify unused ready video expiry sweep deletes bytes.
        self.ws = await self.env.open_tv_ws(
            self.tv, capabilities=video_caps(), state_revision=10
        )
        video_tid2, _ = await self.create_and_ready_video(tiny)
        self.assertEqual(len(self.temp_files()), 1)
        await asyncio.sleep(2.1)
        await env.server.hub.sweep()
        self.assertEqual(self.temp_files(), [])
        status, st2, _, _ = await self.status(self.owner, video_tid2)
        self.assertEqual(status, 200)
        self.assertEqual(st2["state"], "expired")
        self.assertIsNone(st2["receipt"])
        status, body, _ = await self.fetch_raw(self.tv, video_tid2)
        self.assertEqual(status, 409, body)


if __name__ == "__main__":
    unittest.main()
