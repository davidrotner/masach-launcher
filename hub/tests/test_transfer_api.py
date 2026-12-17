"""End-to-end 2.2 JPEG/PNG transfer API tests on ephemeral loopback hub.

Uses only synthetic images, temporary PKI/SQLite on loopback, no real network,
devices, secrets, deployment, Gradle or delegation.
"""
from __future__ import annotations

import asyncio
import base64
import copy
import hashlib
import json
import logging
import struct
import threading
import unittest
import zlib
from unittest import mock

from hub.config import Timing
from hub.tests.support import (
    HubEnv,
    default_capabilities,
    state_payload,
)
from hub.transfers import TransferLimits
from hub.transfers import api as transfer_api

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
VALID_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAMCAgICAgMCAgIDAwMDBAYEBAQEBAgGBgUG"
    "CQgKCgkICQkKDA8MCgsOCwkJDRENDg8QEBEQCgwSExIQEw8QEBD/2wBDAQMDAwQDBAgE"
    "BAgQCwkLEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ"
    "EBAQEBAQEBD/wAARCAADAAQDAREAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACP"
    "/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAVAQEBAAAAAAAAAAAAAAAAAAAHCf/EABQRAQ"
    "AAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/ADoDFU3/2Q=="
)


def png_chunk(kind: bytes, data: bytes) -> bytes:
    return (
        struct.pack(">I", len(data))
        + kind
        + data
        + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    )


def make_png(width: int = 4, height: int = 3, *, extra_chunks: tuple[bytes, ...] = ()) -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    raw = b"".join(
        bytes([0]) + b"\xff\x00\x00" * width for _ in range(height)
    )
    chunks = [
        png_chunk(b"IHDR", ihdr),
        *extra_chunks,
        png_chunk(b"IDAT", zlib.compress(raw)),
        png_chunk(b"IEND", b""),
    ]
    return PNG_SIGNATURE + b"".join(chunks)


def make_large_png(marker: bytes) -> bytes:
    text = b"Comment\x00" + marker + b"x" * (1_250_000)
    return make_png(4, 3, extra_chunks=(png_chunk(b"tEXt", text),))


def transfer_caps() -> dict:
    caps = copy.deepcopy(default_capabilities())
    caps["transfers"] = {"supported": True, "images": True, "video": False}
    return caps


def make_body(data: bytes, *, kind: str = "image", media_type: str = "image/png",
              size: int | None = None, sha: str | None = None) -> dict:
    return {
        "protocolVersion": "1.0",
        "kind": kind,
        "mediaType": media_type,
        "sizeBytes": len(data) if size is None else size,
        "sha256": hashlib.sha256(data).hexdigest() if sha is None else sha,
    }


class TransferApiTestBase(unittest.IsolatedAsyncioTestCase):
    transfer_limits = None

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
        self.ws = await self.env.open_tv_ws(self.tv, capabilities=transfer_caps())
        self.ws2 = await self.env.open_tv_ws(self.tv2, capabilities=transfer_caps())

    async def asyncTearDown(self) -> None:
        await self.env.stop()

    @property
    def temp_dir(self):
        return self.env.config.data_dir / "incoming-transfers"

    def temp_files(self):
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
                        *, start: int, total: int, sha: str | None = None):
        end = start + len(chunk) - 1
        headers = {
            "Content-Range": f"bytes {start}-{end}/{total}",
            "X-Masach-Chunk-SHA256": sha or hashlib.sha256(chunk).hexdigest(),
        }
        return await self.env.request(
            "PUT", f"/v1/transfers/{transfer_id}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], headers=headers,
            raw_data=chunk, content_type="application/octet-stream",
        )

    async def upload_all(self, who: dict, transfer_id: str, data: bytes,
                         *, chunk_size: int = 524288, start_offset: int = 0):
        offset = start_offset
        last = None
        while offset < len(data):
            chunk = data[offset:offset + chunk_size]
            status, last, _, _ = await self.put_chunk(
                who, transfer_id, chunk, start=offset, total=len(data)
            )
            self.assertEqual(status, 200, last)
            offset += len(chunk)
        return last

    async def complete(self, who: dict, transfer_id: str, data: bytes,
                       *, sha: str | None = None, size: int | None = None):
        body = {
            "protocolVersion": "1.0",
            "sha256": sha or hashlib.sha256(data).hexdigest(),
            "sizeBytes": len(data) if size is None else size,
        }
        return await self.env.request(
            "POST", f"/v1/transfers/{transfer_id}/complete",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"], json_body=body,
        )

    async def cancel(self, who: dict, transfer_id: str):
        return await self.env.request(
            "DELETE", f"/v1/transfers/{transfer_id}",
            cookie=who["cookie"], origin=self.env.config.public_origin,
            csrf=who["csrf"],
        )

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

    async def fetch_raw(self, tv: dict, transfer_id: str):
        assert self.env.http is not None
        async with self.env.http.request(
            "GET", f"{self.env.base}/v1/transfers/{transfer_id}/content",
            ssl=tv["ssl"],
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
                raise AssertionError(f"unexpected ws message {msg.get('type')} waiting for {wanted}")
        return await asyncio.wait_for(_wait(), timeout=timeout)


class TransferApiFlowTest(TransferApiTestBase):
    async def test_owner_large_png_ordered_resume_worker_fetch_receipt_cancel_and_jpeg(self) -> None:
        env = self.env
        marker = b"SYNTHETIC-RAW-MEDIA-MARKER-API-FLOW-9f3a71"
        png = make_large_png(marker)
        self.assertGreater(len(png), 1_048_576)
        self.assertIn(marker, png)
        sha = hashlib.sha256(png).hexdigest()
        dev = self.tv["device_id"]

        logs: list[str] = []
        handler = logging.Handler()
        handler.emit = lambda record: logs.append(record.getMessage())  # type: ignore[method-assign]
        root = logging.getLogger()
        old_level = root.level
        root.addHandler(handler)
        root.setLevel(logging.DEBUG)
        try:
            status, created, _, _ = await self.create(
                self.owner, dev, make_body(png)
            )
            self.assertEqual(status, 201, created)
            self.assert_schema("TransferCreateResponse", created)
            self.assertEqual(created["state"], "created")
            self.assertEqual(created["deviceId"], dev)
            tid = created["transferId"]

            status, st, _, _ = await self.status(self.owner, tid)
            self.assertEqual(status, 200, st)
            self.assert_schema("TransferStatusResponse", st)
            self.assertEqual((st["receivedBytes"], st["nextOffset"], st["state"]), (0, 0, "created"))

            # Auth/role/room isolation on status.
            status, err, _, _ = await self.status(self.family, tid)
            self.assertEqual(status, 403, err)
            status, err, _, _ = await self.status(self.owner2, tid)
            self.assertEqual(status, 404, err)
            self.assertEqual(err["error"]["code"], "not_found")

            chunk1 = png[:524288]
            # Wrong offset fails closed with nextOffset, no media echo.
            status, err, _, _ = await self.put_chunk(
                self.owner, tid, chunk1, start=1, total=len(png)
            )
            self.assertEqual(status, 409, err)
            self.assertEqual(err["error"]["code"], "conflict")
            self.assertEqual(err["error"]["details"].get("expectedNextOffset"), 0)
            self.assertNotIn(marker.decode(), json.dumps(err, ensure_ascii=False))
            # Wrong chunk hash fails before writing.
            status, err, _, _ = await self.put_chunk(
                self.owner, tid, chunk1, start=0, total=len(png), sha="0" * 64
            )
            self.assertEqual(status, 400, err)
            self.assertEqual(err["error"]["details"].get("reason"), "chunk_sha256_mismatch")
            self.assertEqual(self.temp_files()[0].stat().st_size, 0)
            # Wrong content type/body header fail closed.
            status, err, _, _ = await env.request(
                "PUT", f"/v1/transfers/{tid}",
                cookie=self.owner["cookie"], origin=env.config.public_origin,
                csrf=self.owner["csrf"], headers={"Content-Range": f"bytes 0-{len(chunk1)-1}/{len(png)}"},
                raw_data=chunk1, content_type="application/octet-stream",
            )
            self.assertEqual(status, 400, err)
            status, err, _, _ = await env.request(
                "PUT", f"/v1/transfers/{tid}",
                cookie=self.owner["cookie"], origin=env.config.public_origin,
                csrf=self.owner["csrf"],
                headers={
                    "Content-Range": f"bytes 0-{len(chunk1)-1}/{len(png)}",
                    "X-Masach-Chunk-SHA256": hashlib.sha256(chunk1).hexdigest(),
                },
                raw_data=chunk1, content_type="application/json",
            )
            self.assertEqual(status, 415, err)

            status, chunk_resp, _, _ = await self.put_chunk(
                self.owner, tid, chunk1, start=0, total=len(png)
            )
            self.assertEqual(status, 200, chunk_resp)
            self.assert_schema("TransferChunkResponse", chunk_resp)
            self.assertEqual(chunk_resp["nextOffset"], len(chunk1))
            # Duplicate/overlap rejected at exact nextOffset.
            status, err, _, _ = await self.put_chunk(
                self.owner, tid, chunk1, start=0, total=len(png)
            )
            self.assertEqual(status, 409, err)
            self.assertEqual(err["error"]["details"].get("expectedNextOffset"), len(chunk1))
            await self.upload_all(
                self.owner, tid, png, chunk_size=524288,
                start_offset=len(chunk1),
            )

            real_verify = transfer_api.verify_fd
            calls: list[int] = []

            def wrapped(fd, media_type, **kwargs):
                calls.append(threading.get_ident())
                return real_verify(fd, media_type, **kwargs)

            with mock.patch("hub.transfers.api.verify_fd", side_effect=wrapped):
                status, completed, _, _ = await self.complete(self.owner, tid, png)
                self.assertEqual(status, 202, completed)
                self.assert_schema("TransferCompleteResponse", completed)
                self.assertEqual(completed["state"], "verifying", completed)
                self.assertIsNone(completed["receipt"])
                status, st, _, _ = await self.wait_terminal_status(
                    self.owner, tid, states=("ready_for_target",)
                )
            self.assertEqual(status, 200, st)
            self.assert_schema("TransferStatusResponse", st)
            self.assertEqual(st["state"], "ready_for_target")
            self.assertIsNotNone(st["receipt"])
            self.assert_schema("TransferReceipt", st["receipt"])
            self.assertEqual(st["receipt"]["targetDeviceId"], dev)
            self.assertEqual(st["receipt"]["sha256"], sha)
            self.assertEqual(st["receipt"]["sizeBytes"], len(png))
            self.assertEqual(len(calls), 1)
            self.assertNotEqual(calls[0], threading.get_ident(),
                                "sandbox worker must run outside the event-loop thread")

            notify = await self.receive_type(self.ws, "transfer.ready")
            self.assertEqual(
                env.server.hub.contracts.errors(
                    "ws-server.schema.json#/$defs/TransferReadyMessage", notify
                ),
                [], notify,
            )
            self.assertEqual(notify["receipt"]["transferId"], tid)
            self.assertEqual(notify["receipt"]["receiptId"], st["receipt"]["receiptId"])
            self.assertEqual(notify["deviceId"], dev)
            self.assertNotIn(marker.decode(), json.dumps(notify, ensure_ascii=False))

            status, st, _, _ = await self.status(self.owner, tid)
            self.assertEqual(status, 200, st)
            self.assert_schema("TransferStatusResponse", st)
            self.assertEqual(st["state"], "ready_for_target")

            status, raw, headers = await self.fetch_raw(self.tv, tid)
            self.assertEqual(status, 200)
            self.assertEqual(raw, png)
            self.assertEqual(headers.get("Cache-Control"), "no-store")
            self.assertEqual(headers.get("Content-Type"), "application/octet-stream")
            self.assertEqual(headers.get("Content-Length"), str(len(png)))
            self.assertEqual(headers.get("X-Content-Type-Options"), "nosniff")

            # Foreign room TV and browser/no-cert are rejected.
            status, err, _, _ = await env.request(
                "GET", f"/v1/transfers/{tid}/content", ssl_ctx=self.tv2["ssl"]
            )
            self.assertEqual(status, 404, err)
            status, err, _, _ = await env.request(
                "GET", f"/v1/transfers/{tid}/content"
            )
            self.assertEqual(status, 401, err)

            # Ready content remains until explicit cancellation; cancel deletes.
            self.assertEqual(len(self.temp_files()), 1)
            status, cancelled, _, _ = await self.cancel(self.owner, tid)
            self.assertEqual(status, 200, cancelled)
            self.assert_schema("TransferCancelResponse", cancelled)
            self.assertEqual(cancelled["state"], "cancelled")
            self.assertEqual(self.temp_files(), [])
            status, cancelled2, _, _ = await self.cancel(self.owner, tid)
            self.assertEqual(status, 200, cancelled2)
            self.assertEqual(cancelled2["cancelledAt"], cancelled["cancelledAt"])
            status, err, _, _ = await env.request(
                "GET", f"/v1/transfers/{tid}/content", ssl_ctx=self.tv["ssl"]
            )
            self.assertEqual(status, 409, err)
            status, st, _, _ = await self.status(self.owner, tid)
            self.assertEqual(st["state"], "cancelled")

            # JPEG is also accepted and delivered by the real worker.
            status, created_j, _, _ = await self.create(
                self.owner, dev, make_body(VALID_JPEG, media_type="image/jpeg")
            )
            self.assertEqual(status, 201, created_j)
            jid = created_j["transferId"]
            await self.upload_all(self.owner, jid, VALID_JPEG, chunk_size=1024)
            status, completed_j, _, _ = await self.complete(self.owner, jid, VALID_JPEG)
            self.assertEqual(status, 202, completed_j)
            self.assertEqual(completed_j["state"], "verifying", completed_j)
            status, ready_j, _, _ = await self.wait_terminal_status(
                self.owner, jid, states=("ready_for_target",)
            )
            self.assertEqual(ready_j["state"], "ready_for_target", ready_j)
            await self.receive_type(self.ws, "transfer.ready")
            status, raw_j, _headers = await self.fetch_raw(self.tv, jid)
            self.assertEqual((status, raw_j), (200, VALID_JPEG))
            status, _, _, _ = await self.cancel(self.owner, jid)
            self.assertEqual(status, 200)
            self.assertEqual(self.temp_files(), [])

            # No media marker or temp path in logs/audit/SQLite.
            audits = env.server.store.fetchall("SELECT * FROM audit")
            for row in audits:
                rec = {
                    "occurredAt": row["occurred_at"], "actionId": row["action_id"],
                    "actionType": row["action_type"], "result": row["result"],
                }
                self.assertEqual(
                    env.server.hub.contracts.errors(
                        "audit.schema.json#/$defs/AuditRecord", rec
                    ),
                    [], rec,
                )
            self.assertNotIn(marker.decode(), "\n".join(logs))
            self.assertNotIn(marker.decode(), json.dumps(audits, ensure_ascii=False))
            db_bytes = (env.config.data_dir / "hub.sqlite3").read_bytes()
            self.assertNotIn(marker, db_bytes)
            self.assertNotIn(str(self.temp_dir), "\n".join(logs))
        finally:
            root.removeHandler(handler)
            root.setLevel(old_level)


class TransferApiVerificationAndIsolationTest(TransferApiTestBase):
    async def test_failed_verification_full_hash_and_unsupported_media_fail_closed(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        marker = b"SYNTHETIC-RAW-MEDIA-MARKER-API-FAIL-4c8d"
        logs: list[str] = []
        handler = logging.Handler()
        handler.emit = lambda record: logs.append(record.getMessage())  # type: ignore[method-assign]
        root = logging.getLogger()
        old_level = root.level
        root.addHandler(handler)
        root.setLevel(logging.DEBUG)
        try:
            # Fake HTML declared as PNG is rejected by the sandbox worker.
            fake = b"<html>" + marker + b"</html>"
            status, created, _, _ = await self.create(
                self.owner, dev, make_body(fake, media_type="image/png")
            )
            self.assertEqual(status, 201, created)
            tid = created["transferId"]
            await self.upload_all(self.owner, tid, fake, chunk_size=8)
            status, completing, _, _ = await self.complete(self.owner, tid, fake)
            self.assertEqual(status, 202, completing)
            self.assert_schema("TransferCompleteResponse", completing)
            self.assertEqual(completing["state"], "verifying", completing)
            status, rejected, _, _ = await self.wait_terminal_status(
                self.owner, tid, states=("rejected",)
            )
            self.assertEqual(status, 200, rejected)
            self.assert_schema("TransferStatusResponse", rejected)
            self.assertEqual(rejected["state"], "rejected", rejected)
            self.assertIsNone(rejected["receipt"])
            self.assertEqual(self.temp_files(), [])
            status, err, _, _ = await env.request(
                "GET", f"/v1/transfers/{tid}/content", ssl_ctx=self.tv["ssl"]
            )
            self.assertEqual(status, 409, err)
            self.assertNotIn(marker.decode(), json.dumps(err, ensure_ascii=False))

            # Truncated PNG fails decode/container verification and deletes.
            png = make_png()
            truncated = png[:-5]
            status, created, _, _ = await self.create(
                self.owner, dev, make_body(truncated)
            )
            self.assertEqual(status, 201, created)
            tid2 = created["transferId"]
            await self.upload_all(self.owner, tid2, truncated, chunk_size=16)
            status, completing, _, _ = await self.complete(self.owner, tid2, truncated)
            self.assertEqual(status, 202, completing)
            self.assertEqual(completing["state"], "verifying")
            status, rejected, _, _ = await self.wait_terminal_status(
                self.owner, tid2, states=("rejected",)
            )
            self.assertEqual(rejected["state"], "rejected")
            self.assertEqual(self.temp_files(), [])

            # Actual full-file hash mismatch rejects even when complete matches
            # the declared wrong hash, deleting the temp bytes.
            status, created, _, _ = await self.create(
                self.owner, dev, make_body(png, sha="0" * 64)
            )
            self.assertEqual(status, 201, created)
            tid3 = created["transferId"]
            await self.upload_all(self.owner, tid3, png, chunk_size=16)
            status, rejected, _, _ = await self.complete(
                self.owner, tid3, png, sha="0" * 64
            )
            self.assertEqual(status, 202, rejected)
            self.assertEqual(rejected["state"], "rejected")
            self.assertEqual(rejected["rejectionReason"], "sha256_mismatch")
            self.assertEqual(self.temp_files(), [])

            # Declared metadata mismatch on complete rejects before worker.
            status, created, _, _ = await self.create(
                self.owner, dev, make_body(png)
            )
            self.assertEqual(status, 201, created)
            tid4 = created["transferId"]
            await self.upload_all(self.owner, tid4, png, chunk_size=16)
            status, rejected, _, _ = await self.complete(
                self.owner, tid4, png, sha="f" * 64
            )
            self.assertEqual(status, 202, rejected)
            self.assertEqual(rejected["state"], "rejected")
            self.assertEqual(rejected["rejectionReason"], "declared_metadata_mismatch")
            self.assertEqual(self.temp_files(), [])

            # An images-only TV (video false/absent) rejects video strict
            # opt-in before quota/temp allocation; HEIC stays 415.
            status, err, _, _ = await self.create(
                self.owner, dev,
                make_body(b"fake-video", kind="video", media_type="video/mp4"),
            )
            self.assertEqual(status, 409, err)
            self.assertEqual(err["error"]["code"], "not_supported")
            status, err, _, _ = await self.create(
                self.owner, dev,
                make_body(b"fake-heic", media_type="image/heic"),
            )
            self.assertEqual(status, 415, err)
            status, err, _, _ = await self.create(
                self.owner, dev, dict(make_body(png), filename="photo.png"),
            )
            self.assertEqual(status, 400, err)
            self.assertEqual(self.temp_files(), [])
            self.assertNotIn(marker.decode(), "\n".join(logs))
            self.assertNotIn(marker.decode(), json.dumps(
                env.server.store.fetchall("SELECT * FROM audit"), ensure_ascii=False
            ))
        finally:
            root.removeHandler(handler)
            root.setLevel(old_level)

    async def test_capability_gating_roles_and_explicit_guest_approval(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        png = make_png()
        # Missing capability fails closed before transfer allocation.
        await self.ws.send_str(json.dumps(state_payload(
            dev, self.tv["instance_id"], revision=2,
            capabilities=default_capabilities(),
        )))
        await asyncio.sleep(0.03)
        status, err, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "not_supported")
        self.assertEqual(self.temp_files(), [])
        # Restore transfer capability.
        await self.ws.send_str(json.dumps(state_payload(
            dev, self.tv["instance_id"], revision=3,
            capabilities=transfer_caps(),
        )))
        await asyncio.sleep(0.03)

        # Auth/role/room isolation.
        status, err, _, _ = await self.create(self.family, dev, make_body(png))
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "forbidden")
        status, err, _, _ = await self.create(self.owner2, dev, make_body(png))
        self.assertEqual(status, 404, err)
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/transfers",
            cookie=self.owner["cookie"], json_body=make_body(png),
        )
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "origin_not_allowed")
        status, err, _, _ = await env.request(
            "POST", f"/v1/devices/{dev}/transfers",
            cookie=self.owner["cookie"], origin=env.config.public_origin,
            json_body=make_body(png),
        )
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["code"], "csrf_invalid")

        # Guest without explicit physical TV approval is rejected immediately
        # (no transfer allocated), and the TV receives an approval request.
        guest_body = make_body(png)
        status, err, _, _ = await self.create(self.guest, dev, guest_body)
        self.assertEqual(status, 403, err)
        details = err["error"]["details"]
        self.assertEqual(details["reason"], "guest_approval_required")
        approval_id = details["approvalId"]
        self.assertEqual(self.temp_files(), [])
        msg = await self.receive_type(self.ws, "transfer.approval_required")
        self.assertEqual(
            env.server.hub.contracts.errors(
                "ws-server.schema.json#/$defs/TransferApprovalRequiredMessage", msg
            ),
            [], msg,
        )
        self.assertEqual(msg["requestId"], approval_id)
        self.assertEqual(msg["approvalMode"], "tv_physical_per_item")
        self.assertEqual(msg["mediaType"], "image/png")
        # Only the addressed target TV can decide.
        decision = {
            "protocolVersion": "1.0", "decision": "approve",
            "physicalRemoteConfirmed": True,
            "approvalChannel": "physical_remote_local_modal",
        }
        status, err, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv2["ssl"], json_body=decision,
        )
        self.assertEqual(status, 404, err)
        # Physical approval missing proof fails closed.
        status, err, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv["ssl"],
            json_body=dict(decision, physicalRemoteConfirmed=False),
        )
        self.assertEqual(status, 400, err)
        status, approved, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{approval_id}",
            ssl_ctx=self.tv["ssl"], json_body=decision,
        )
        self.assertEqual(status, 200, approved)
        self.assert_schema("TransferGuestApprovalDecisionResponse", approved)
        self.assertEqual(approved["decision"], "approve")

        # Guest retries the identical request once and gets one transfer.
        status, created, _, _ = await self.create(self.guest, dev, guest_body)
        self.assertEqual(status, 201, created)
        self.assert_schema("TransferCreateResponse", created)
        tid = created["transferId"]
        self.assertEqual(len(self.temp_files()), 1)
        # Single-item scope is reserved; second create fails closed.
        status, err, _, _ = await self.create(self.guest, dev, guest_body)
        self.assertEqual(status, 403, err)
        # Guest can upload/complete its approved transfer.
        await self.upload_all(self.guest, tid, png, chunk_size=16)
        status, completed, _, _ = await self.complete(self.guest, tid, png)
        self.assertEqual(status, 202, completed)
        self.assertEqual(completed["state"], "verifying", completed)
        status, ready, _, _ = await self.wait_terminal_status(
            self.guest, tid, states=("ready_for_target",)
        )
        self.assertEqual(ready["state"], "ready_for_target", ready)
        await self.receive_type(self.ws, "transfer.ready")
        status, raw, _headers = await self.fetch_raw(self.tv, tid)
        self.assertEqual((status, raw), (200, png))
        # Delivery consumes and revokes the one-time guest grant/session and
        # deletes the temporary object.
        self.assertEqual(self.temp_files(), [])
        status, err, _, _ = await env.request(
            "GET", "/v1/session", cookie=self.guest["cookie"]
        )
        self.assertEqual(status, 401, err)
        status, grants, _, _ = await env.request(
            "GET", f"/v1/devices/{dev}/grants", cookie=self.owner["cookie"]
        )
        self.assertEqual(status, 200, grants)
        guest_grant = next(
            g for g in grants["grants"]
            if g["grantId"] == self.guest["grant"]["grantId"]
        )
        self.assertEqual(guest_grant["status"], "revoked")
        self.assertEqual(guest_grant["scope"]["remainingItems"], 0)

        # Rejected guest approval creates no transfer and denies retry.
        guest2 = await env.pair_browser(self.tv, "guest_share")
        status, err, _, _ = await self.create(guest2, dev, guest_body)
        self.assertEqual(status, 403, err)
        appr2 = err["error"]["details"]["approvalId"]
        msg2 = await self.receive_type(self.ws, "transfer.approval_required")
        self.assertEqual(msg2["requestId"], appr2)
        status, rejected_decision, _, _ = await env.request(
            "POST", f"/v1/tv/transfers/approvals/{appr2}",
            ssl_ctx=self.tv["ssl"], json_body=dict(decision, decision="reject"),
        )
        self.assertEqual(status, 200, rejected_decision)
        status, err, _, _ = await self.create(guest2, dev, guest_body)
        self.assertEqual(status, 403, err)
        self.assertEqual(err["error"]["details"]["reason"], "guest_approval_rejected")
        self.assertEqual(self.temp_files(), [])

        # Capability is also required for mTLS fetch.
        status, created, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 201, created)
        oid = created["transferId"]
        await self.upload_all(self.owner, oid, png, chunk_size=16)
        status, completed, _, _ = await self.complete(self.owner, oid, png)
        self.assertEqual(status, 202, completed)
        self.assertEqual(completed["state"], "verifying")
        await self.wait_terminal_status(self.owner, oid, states=("ready_for_target",))
        await self.receive_type(self.ws, "transfer.ready")
        await self.ws.send_str(json.dumps(state_payload(
            dev, self.tv["instance_id"], revision=4,
            capabilities=default_capabilities(),
        )))
        await asyncio.sleep(0.03)
        status, err, _, _ = await env.request(
            "GET", f"/v1/transfers/{oid}/content", ssl_ctx=self.tv["ssl"]
        )
        self.assertEqual(status, 409, err)
        self.assertEqual(err["error"]["code"], "not_supported")
        await self.ws.send_str(json.dumps(state_payload(
            dev, self.tv["instance_id"], revision=5,
            capabilities=transfer_caps(),
        )))
        await asyncio.sleep(0.03)
        status, raw, _headers = await self.fetch_raw(self.tv, oid)
        self.assertEqual((status, raw), (200, png))
        status, _, _, _ = await self.cancel(self.owner, oid)
        self.assertEqual(status, 200)

    async def test_cancellation_revocation_logout_and_device_revoke_cleanup(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        png = make_png()

        # Cancel partial deletes bytes.
        status, created, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        status, _, _, _ = await self.put_chunk(
            self.owner, tid, png[:16], start=0, total=len(png)
        )
        self.assertEqual(status, 200)
        self.assertEqual(len(self.temp_files()), 1)
        status, cancelled, _, _ = await self.cancel(self.owner, tid)
        self.assertEqual(status, 200, cancelled)
        self.assertEqual(self.temp_files(), [])

        # Logout cancels transfers bound to that session.
        owner_b = await env.pair_browser(self.tv, "room_owner")
        status, created, _, _ = await self.create(owner_b, dev, make_body(png))
        self.assertEqual(status, 201, created)
        status, _, _, _ = await self.put_chunk(
            owner_b, created["transferId"], png[:8], start=0, total=len(png)
        )
        self.assertEqual(status, 200)
        self.assertEqual(len(self.temp_files()), 1)
        status, out, _, _ = await env.request(
            "DELETE", "/v1/session", cookie=owner_b["cookie"],
            origin=env.config.public_origin, csrf=owner_b["csrf"],
        )
        self.assertEqual(status, 200, out)
        self.assertEqual(self.temp_files(), [])
        status, err, _, _ = await self.status(owner_b, created["transferId"])
        self.assertEqual(status, 401, err)

        # Grant revocation deletes partial bytes and invalidates its session.
        status, created, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 201, created)
        status, _, _, _ = await self.put_chunk(
            self.owner, created["transferId"], png[:12], start=0, total=len(png)
        )
        self.assertEqual(status, 200)
        self.assertEqual(len(self.temp_files()), 1)
        status, revoked, _ = await env.console(
            "DELETE", f"/v1/devices/{dev}/grants/{self.owner['grant']['grantId']}"
        )
        self.assertEqual(status, 200, revoked)
        self.assertEqual(self.temp_files(), [])
        status, err, _, _ = await self.status(self.owner, created["transferId"])
        self.assertEqual(status, 401, err)

        # Device revocation deletes target-bound temp bytes and blocks fetch.
        owner_c = await env.pair_browser(self.tv, "room_owner")
        status, created, _, _ = await self.create(owner_c, dev, make_body(png))
        self.assertEqual(status, 201, created)
        status, _, _, _ = await self.put_chunk(
            owner_c, created["transferId"], png[:20], start=0, total=len(png)
        )
        self.assertEqual(status, 200)
        self.assertEqual(len(self.temp_files()), 1)
        status, revoked, _ = await env.console(
            "POST", f"/v1/console/devices/{dev}/revoke", json_body={}
        )
        self.assertEqual(status, 200, revoked)
        self.assertEqual(self.temp_files(), [])
        status, err, _, _ = await env.request(
            "GET", f"/v1/transfers/{created['transferId']}/content",
            ssl_ctx=self.tv["ssl"],
        )
        self.assertEqual(status, 403, err)


class TransferApiSweepCleanupTest(TransferApiTestBase):
    transfer_limits = TransferLimits(
        abandoned_delete_seconds=0.8,
        unused_temp_delete_seconds=0.05,
        absolute_expiry_seconds=60,
    )

    async def test_hub_sweep_expires_abandoned_and_unused_temp_files(self) -> None:
        env = self.env
        dev = self.tv["device_id"]
        png = make_png()
        status, created, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 201, created)
        tid = created["transferId"]
        self.assertEqual(len(self.temp_files()), 1)
        await asyncio.sleep(0.85)
        await env.server.hub.sweep()
        self.assertEqual(self.temp_files(), [])
        status, st, _, _ = await self.status(self.owner, tid)
        self.assertEqual(status, 200, st)
        self.assertEqual(st["state"], "expired")

        # Ready but unused temp bytes also expire on sweep.
        status, created2, _, _ = await self.create(self.owner, dev, make_body(png))
        self.assertEqual(status, 201, created2)
        tid2 = created2["transferId"]
        await self.upload_all(self.owner, tid2, png, chunk_size=16)
        status, completed, _, _ = await self.complete(self.owner, tid2, png)
        self.assertEqual(status, 202, completed)
        self.assertEqual(completed["state"], "verifying", completed)
        status, ready, _, _ = await self.wait_terminal_status(
            self.owner, tid2, states=("ready_for_target",)
        )
        self.assertEqual(ready["state"], "ready_for_target", ready)
        await self.receive_type(self.ws, "transfer.ready")
        await asyncio.sleep(0.08)
        await env.server.hub.sweep()
        self.assertEqual(self.temp_files(), [])
        status, st2, _, _ = await self.status(self.owner, tid2)
        self.assertEqual(status, 200, st2)
        self.assertEqual(st2["state"], "expired")


if __name__ == "__main__":
    unittest.main()
