from __future__ import annotations

import errno
import hashlib
import json
import logging
import os
import stat
import struct
import tempfile
import unittest
import zlib
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

from hub.config import DEFAULT_CONTRACTS_DIR
from hub.contracts import Contracts
from hub.transfers import (
    ABSOLUTE_EXPIRY_SECONDS,
    ABANDONED_UPLOAD_DELETE_SECONDS,
    CLEANUP_SWEEP_SECONDS,
    IMAGE_MAX_BYTES,
    IMAGE_MAX_PIXELS,
    MAX_CHUNK_BYTES,
    MAX_CONCURRENT_PER_HOME,
    MAX_CONCURRENT_PER_ROOM,
    RESERVED_FREE_DISK_BYTES,
    TEMP_QUOTA_BYTES,
    UNUSED_TEMP_DELETE_SECONDS,
    VIDEO_MAX_BYTES,
    ActorAuthorization,
    CompleteTransferRequest,
    CreateTransferRequest,
    GuestSingleItemScope,
    MediaType,
    ReceiverAuthorization,
    Role,
    SafeHeaderValidator,
    TargetDeviceBinding,
    TransferCompleteResponse,
    TransferError,
    TransferKind,
    TransferLimits,
    TransferState,
    TransferStorageEngine,
    ValidationEvidence,
    make_prefix_reader,
    parse_content_range,
    validate_chunk_hash_header,
)

ROOM1 = "room_synthetic_0001"
ROOM2 = "room_synthetic_0002"
ROOM3 = "room_synthetic_0003"
TARGET1 = "dev_target_0001"
TARGET2 = "dev_target_0002"
TARGET3 = "dev_target_0003"
GRANT1 = "grant_owner_0001"
GRANT2 = "grant_owner_0002"
GRANT3 = "grant_owner_0003"
GRANT4 = "grant_owner_0004"
SESSION1 = "session_owner_0001"
SESSION2 = "session_owner_0002"
SESSION3 = "session_owner_0003"
SESSION4 = "session_owner_0004"
MEDIA_MARKER = b"SYNTHETIC-RAW-MEDIA-MARKER-NOT-A-REAL-MEDIA-FILE"


def make_png(width: int = 4, height: int = 3) -> bytes:
    signature = b"\x89PNG\r\n\x1a\n"
    ihdr_data = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    ihdr_type = b"IHDR"
    ihdr = (
        struct.pack(">I", len(ihdr_data))
        + ihdr_type
        + ihdr_data
        + struct.pack(">I", zlib.crc32(ihdr_type + ihdr_data) & 0xFFFFFFFF)
    )
    iend = b"\x00\x00\x00\x00IEND\xaeB`\x82"
    return signature + ihdr + iend + b"synthetic-png-data"


def make_jpeg(width: int = 4, height: int = 3) -> bytes:
    app0_payload = b"JFIF\x00" + b"\x00" * 9
    app0 = b"\xff\xe0" + struct.pack(">H", len(app0_payload) + 2) + app0_payload
    sof_payload = (
        bytes([8])
        + struct.pack(">HH", height, width)
        + bytes([3])
        + bytes([1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1])
    )
    sof = b"\xff\xc0" + struct.pack(">H", len(sof_payload) + 2) + sof_payload
    return b"\xff\xd8" + app0 + sof + b"\xff\xd9" + b"synthetic-jpeg-data"


def make_mp4() -> bytes:
    ftyp_payload = b"isom" + b"\x00\x00\x00\x00" + b"mp42"
    ftyp = struct.pack(">I", len(ftyp_payload) + 8) + b"ftyp" + ftyp_payload
    moov = struct.pack(">I", 8) + b"moov"
    return ftyp + moov + b"synthetic-mp4-data"


def make_bytes(size: int, seed: str = "synthetic-media") -> bytes:
    chunks = []
    counter = 0
    while sum(len(c) for c in chunks) < size:
        chunks.append(hashlib.sha256(f"{seed}:{counter}".encode()).digest())
        counter += 1
    return b"".join(chunks)[:size]


class ManualClock:
    def __init__(self) -> None:
        self.now = datetime(2026, 12, 16, 10, 0, 0, tzinfo=timezone.utc)

    def __call__(self) -> datetime:
        return self.now

    def advance(self, seconds: float) -> None:
        self.now = self.now + timedelta(seconds=seconds)


def owner_actor(
    room_id: str = ROOM1,
    grant_id: str = GRANT1,
    session_id: str | None = SESSION1,
    **overrides,
) -> ActorAuthorization:
    values = {
        "role": Role.ROOM_OWNER,
        "room_id": room_id,
        "grant_id": grant_id,
        "session_id": session_id,
        "permissions": frozenset({"transfer.create"}),
    }
    values.update(overrides)
    return ActorAuthorization(**values)


def target(device_id: str = TARGET1, room_id: str = ROOM1, **overrides) -> TargetDeviceBinding:
    values = {"device_id": device_id, "room_id": room_id, "active": True, "revoked": False}
    values.update(overrides)
    return TargetDeviceBinding(**values)


def receiver(device_id: str = TARGET1, room_id: str = ROOM1, **overrides) -> ReceiverAuthorization:
    values = {"device_id": device_id, "room_id": room_id, "cert_active": True, "revoked": False}
    values.update(overrides)
    return ReceiverAuthorization(**values)


class TransferStorageTestCase(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.contracts = Contracts(DEFAULT_CONTRACTS_DIR)

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-transfer-test-")
        self.addCleanup(self.tmp.cleanup)
        self.clock = ManualClock()
        self.disk_free = 10**12
        self.engine = self._new_engine()
        self.actor = owner_actor()
        self.target = target()

    def _new_engine(self, *, limits: TransferLimits | None = None, validator=None,
                    temp_dir: Path | None = None) -> TransferStorageEngine:
        directory = temp_dir or (Path(self.tmp.name) / "incoming-transfers")
        engine = TransferStorageEngine(
            directory,
            clock=self.clock,
            disk_free_bytes=lambda _path: self.disk_free,
            limits=limits,
            validator=validator,
        )
        self.addCleanup(lambda: engine.close() if not engine.closed else None)
        return engine

    def assert_no_error(self, ref: str, body: dict) -> None:
        self.assertEqual(
            self.contracts.errors(f"transfer.schema.json#/$defs/{ref}", body),
            [],
            body,
        )

    def assert_transfer_error(self, fn, *args, code: str | None = None,
                              status: int | None = None, reason: str | None = None,
                              **kwargs) -> TransferError:
        with self.assertRaises(TransferError) as ctx:
            fn(*args, **kwargs)
        error = ctx.exception
        if code is not None:
            self.assertEqual(error.code, code, error)
        if status is not None:
            self.assertEqual(error.status, status, error)
        if reason is not None:
            self.assertEqual(error.reason, reason, error)
        self.assertNotIn("SYNTHETIC-RAW-MEDIA", str(error))
        return error

    def create_request(
        self,
        data: bytes,
        *,
        kind: TransferKind = TransferKind.IMAGE,
        media_type: MediaType = MediaType.IMAGE_PNG,
        size: int | None = None,
        sha: str | None = None,
    ) -> CreateTransferRequest:
        return CreateTransferRequest(
            kind=kind,
            media_type=media_type,
            size_bytes=len(data) if size is None else size,
            sha256=hashlib.sha256(data).hexdigest() if sha is None else sha,
        )

    def create_transfer(
        self,
        data: bytes,
        *,
        actor: ActorAuthorization | None = None,
        target_binding: TargetDeviceBinding | None = None,
        kind: TransferKind = TransferKind.IMAGE,
        media_type: MediaType = MediaType.IMAGE_PNG,
        size: int | None = None,
        sha: str | None = None,
        engine: TransferStorageEngine | None = None,
    ):
        eng = engine or self.engine
        return eng.create_transfer(
            actor or self.actor,
            target_binding or self.target,
            self.create_request(
                data, kind=kind, media_type=media_type, size=size, sha=sha
            ),
        )

    def upload(self, transfer_id: str, data: bytes, *, chunk_size: int = 64,
               actor: ActorAuthorization | None = None,
               engine: TransferStorageEngine | None = None,
               offset: int = 0, total: int | None = None) -> None:
        eng = engine or self.engine
        who = actor or self.actor
        total_bytes = len(data) + offset if total is None else total
        index = 0
        while index < len(data):
            chunk = data[index:index + chunk_size]
            start = offset + index
            end = start + len(chunk) - 1
            eng.put_chunk(
                who,
                transfer_id,
                f"bytes {start}-{end}/{total_bytes}",
                hashlib.sha256(chunk).hexdigest(),
                chunk,
            )
            index += len(chunk)

    def complete_request(self, data: bytes, *, size: int | None = None,
                         sha: str | None = None) -> CompleteTransferRequest:
        return CompleteTransferRequest(
            sha256=hashlib.sha256(data).hexdigest() if sha is None else sha,
            size_bytes=len(data) if size is None else size,
        )

    def evidence(
        self,
        transfer_id: str,
        data: bytes,
        media_type: MediaType,
        *,
        accepted: bool = True,
        width: int | None = 4,
        height: int | None = 3,
        rejection_reason: str | None = None,
        validator: str = "synthetic-offline-worker",
    ) -> ValidationEvidence:
        return ValidationEvidence(
            transfer_id=transfer_id,
            sha256=hashlib.sha256(data).hexdigest(),
            size_bytes=len(data),
            media_type=media_type,
            accepted=accepted,
            width=width,
            height=height,
            rejection_reason=rejection_reason,
            validator=validator,
        )

    def ready_transfer(
        self,
        data: bytes,
        *,
        actor: ActorAuthorization | None = None,
        target_binding: TargetDeviceBinding | None = None,
        media_type: MediaType = MediaType.IMAGE_PNG,
        width: int | None = 4,
        height: int | None = 3,
        engine: TransferStorageEngine | None = None,
        chunk_size: int = 64,
    ) -> tuple[str, TransferCompleteResponse]:
        eng = engine or self.engine
        who = actor or self.actor
        created = self.create_transfer(
            data,
            actor=who,
            target_binding=target_binding,
            media_type=media_type,
            engine=eng,
        )
        self.upload(created.transfer_id, data, chunk_size=chunk_size, actor=who, engine=eng)
        eng.complete_transfer(who, created.transfer_id, self.complete_request(data))
        final = eng.submit_validation_result(
            self.evidence(
                created.transfer_id, data, media_type, width=width, height=height
            )
        )
        self.assertEqual(final.state, TransferState.READY_FOR_TARGET)
        return created.transfer_id, final

    def stored_files(self, engine: TransferStorageEngine | None = None) -> list[Path]:
        eng = engine or self.engine
        return sorted(eng.temp_dir.iterdir())


class TransferContractAndAuthorizationTest(TransferStorageTestCase):
    def test_defaults_match_frozen_contract_constants(self) -> None:
        constants = json.loads(
            (DEFAULT_CONTRACTS_DIR / "policies" / "constants.json").read_text(
                encoding="utf-8"
            )
        )["transfers"]
        limits = TransferLimits()
        self.assertEqual(limits.image_max_bytes, IMAGE_MAX_BYTES)
        self.assertEqual(limits.image_max_bytes, constants["imageMaxBytes"])
        self.assertEqual(limits.image_max_pixels, constants["imageMaxPixels"])
        self.assertEqual(limits.video_max_bytes, constants["videoMaxBytes"])
        self.assertEqual(
            limits.max_concurrent_per_room, constants["maxConcurrentUploadsPerRoom"]
        )
        self.assertEqual(
            limits.max_concurrent_per_home, constants["maxConcurrentUploadsPerHome"]
        )
        self.assertEqual(limits.temporary_quota_bytes, constants["temporaryQuotaBytes"])
        self.assertEqual(
            limits.reserved_free_disk_bytes, constants["reservedFreeDiskBytes"]
        )
        self.assertEqual(limits.max_chunk_bytes, constants["maxChunkBytes"])
        self.assertEqual(
            limits.abandoned_delete_seconds, constants["abandonedUploadDeleteSeconds"]
        )
        self.assertEqual(
            limits.unused_temp_delete_seconds, constants["unusedTempDeleteSeconds"]
        )
        self.assertEqual(
            limits.absolute_expiry_seconds, constants["absoluteExpirySeconds"]
        )
        self.assertEqual(limits.cleanup_sweep_seconds, constants["cleanupSweepSeconds"])
        quota = limits.quota().to_dict()
        self.assertEqual(quota["temporaryQuotaBytes"], TEMP_QUOTA_BYTES)
        self.assertEqual(quota["reservedFreeDiskBytes"], RESERVED_FREE_DISK_BYTES)
        self.assertEqual(quota["maxChunkBytes"], MAX_CHUNK_BYTES)
        self.assertEqual(quota["maxConcurrentPerRoom"], MAX_CONCURRENT_PER_ROOM)
        self.assertEqual(quota["maxConcurrentPerHome"], MAX_CONCURRENT_PER_HOME)
        self.assertEqual(quota["absoluteExpirySeconds"], ABSOLUTE_EXPIRY_SECONDS)
        self.assertEqual(
            quota["abandonedDeleteSeconds"], ABANDONED_UPLOAD_DELETE_SECONDS
        )
        self.assertEqual(
            quota["unusedTempDeleteSeconds"], UNUSED_TEMP_DELETE_SECONDS
        )
        self.assertEqual(CLEANUP_SWEEP_SECONDS, 300)
        self.assertEqual({m.value for m in MediaType}, {
            "image/jpeg", "image/png", "video/mp4"
        })

    def test_create_wire_contract_and_private_storage(self) -> None:
        data = make_png()
        created = self.create_transfer(data)
        body = created.to_dict()
        self.assert_no_error("TransferCreateResponse", body)
        self.assertEqual(body["state"], "created")
        self.assertEqual(body["deviceId"], TARGET1)
        self.assertEqual(body["kind"], "image")
        self.assertEqual(body["mediaType"], "image/png")
        self.assertEqual(body["sizeBytes"], len(data))
        self.assertEqual(body["sha256"], hashlib.sha256(data).hexdigest())
        self.assertEqual(body["expiresAt"], "2026-12-16T12:00:00.000Z")
        self.assertEqual(self.clock.now, datetime(2026, 12, 16, 10, 0, 0, tzinfo=timezone.utc))
        temp_dir = self.engine.temp_dir
        self.assertEqual(stat.S_IMODE(os.stat(temp_dir).st_mode), 0o700)
        files = self.stored_files()
        self.assertEqual(len(files), 1)
        self.assertRegex(files[0].name, r"^[0-9a-f]{64}\.part$")
        self.assertNotIn("png", files[0].name)
        self.assertNotIn("jpeg", files[0].name)
        self.assertEqual(stat.S_IMODE(os.stat(files[0]).st_mode), 0o600)
        status = self.engine.get_status(self.actor, created.transfer_id)
        status_body = status.to_dict()
        self.assert_no_error("TransferStatusResponse", status_body)
        self.assertEqual(status_body["state"], "created")
        self.assertEqual(status_body["receivedBytes"], 0)
        self.assertEqual(status_body["nextOffset"], 0)
        self.assertIsNone(status_body["receipt"])

    def test_request_validation_rejects_arbitrary_types_names_and_sizes(self) -> None:
        data = make_png()
        good_sha = hashlib.sha256(data).hexdigest()
        valid_payload = {
            "protocolVersion": "1.0",
            "kind": "image",
            "mediaType": "image/png",
            "sizeBytes": len(data),
            "sha256": good_sha,
        }
        parsed = CreateTransferRequest.from_mapping(valid_payload)
        self.assertEqual(parsed.media_type, MediaType.IMAGE_PNG)
        # Extra fields such as a client filename are rejected, not ignored.
        for extra in (
            {"filename": "photo.png"},
            {"fileName": "photo.png"},
            {"path": "/tmp/photo.png"},
            {"contentType": "image/png"},
        ):
            payload = dict(valid_payload, **extra)
            self.assert_transfer_error(
                CreateTransferRequest.from_mapping, payload,
                code="invalid_request", status=400,
            )
        bad_cases = [
            (dict(valid_payload, protocolVersion="2.0"), "invalid_request", 400),
            (dict(valid_payload, kind="audio"), "invalid_request", 400),
            (dict(valid_payload, mediaType="image/svg+xml"), "unsupported_media_type", 415),
            (dict(valid_payload, mediaType="text/html"), "unsupported_media_type", 415),
            (dict(valid_payload, mediaType="application/zip"), "unsupported_media_type", 415),
            (dict(valid_payload, mediaType="image/heic"), "unsupported_media_type", 415),
            (dict(valid_payload, mediaType="image/gif"), "unsupported_media_type", 415),
            (dict(valid_payload, kind="video", mediaType="image/png"), "unsupported_media_type", 415),
            (dict(valid_payload, kind="image", mediaType="video/mp4"), "unsupported_media_type", 415),
            (dict(valid_payload, sizeBytes=0), "invalid_request", 400),
            (dict(valid_payload, sizeBytes=-1), "invalid_request", 400),
            (dict(valid_payload, sizeBytes=True), "invalid_request", 400),
            (dict(valid_payload, sizeBytes="10"), "invalid_request", 400),
            (dict(valid_payload, sha256=good_sha.upper()), "invalid_request", 400),
            (dict(valid_payload, sha256="abc"), "invalid_request", 400),
        ]
        for payload, code, status in bad_cases:
            self.assert_transfer_error(
                CreateTransferRequest.from_mapping, payload,
                code=code, status=status,
            )
        # Engine also enforces kind size maxima and enum values directly.
        over_image = self.create_request(
            data, size=IMAGE_MAX_BYTES + 1
        )
        self.assert_transfer_error(
            self.engine.create_transfer, self.actor, self.target, over_image,
            code="payload_too_large", status=413, reason="size_limit_exceeded",
        )
        over_video = self.create_request(
            data, kind=TransferKind.VIDEO, media_type=MediaType.VIDEO_MP4,
            size=VIDEO_MAX_BYTES + 1,
        )
        self.assert_transfer_error(
            self.engine.create_transfer, self.actor, self.target, over_video,
            code="payload_too_large", status=413, reason="size_limit_exceeded",
        )
        bad_direct = CreateTransferRequest(
            kind=TransferKind.IMAGE,
            media_type="image/gif",  # type: ignore[arg-type]
            size_bytes=1,
            sha256=good_sha,
        )
        self.assert_transfer_error(
            self.engine.create_transfer, self.actor, self.target, bad_direct,
            code="unsupported_media_type", status=415,
        )
        self.assertEqual(self.stored_files(), [])

    def test_owner_guest_family_room_and_target_authorization_binding(self) -> None:
        data = make_png()
        # Family and guest never create transfers.
        family = ActorAuthorization(
            role=Role.FAMILY_REMOTE,
            room_id=ROOM1,
            grant_id=GRANT2,
            session_id=SESSION2,
            permissions=frozenset({"device.read", "remote.control"}),
        )
        self.assert_transfer_error(
            self.create_transfer, data, actor=family,
            code="forbidden", status=403,
        )
        guest = ActorAuthorization(
            role=Role.GUEST_SHARE,
            room_id=ROOM1,
            grant_id=GRANT3,
            session_id=SESSION3,
            permissions=frozenset({"link.share"}),
            guest_scope=GuestSingleItemScope(),
        )
        self.assert_transfer_error(
            self.create_transfer, data, actor=guest,
            code="forbidden", status=403,
        )
        # Even a forged permission does not bypass the role boundary.
        forged_guest = ActorAuthorization(
            role=Role.GUEST_SHARE,
            room_id=ROOM1,
            grant_id=GRANT3,
            session_id=SESSION3,
            permissions=frozenset({"transfer.create"}),
            guest_scope=GuestSingleItemScope(),
        )
        self.assert_transfer_error(
            self.create_transfer, data, actor=forged_guest,
            code="forbidden", status=403,
        )
        # Single-item guest scope is strictly validated.
        for bad_scope in (
            None,
            GuestSingleItemScope(kind="room"),
            GuestSingleItemScope(remaining_items=2),
            GuestSingleItemScope(remaining_items=-1),
            GuestSingleItemScope(remaining_items=True),  # type: ignore[arg-type]
            GuestSingleItemScope(requires_tv_approval_per_item=False),
        ):
            malformed = ActorAuthorization(
                role=Role.GUEST_SHARE,
                room_id=ROOM1,
                grant_id=GRANT3,
                session_id=SESSION3,
                permissions=frozenset({"link.share"}),
                guest_scope=bad_scope,  # type: ignore[arg-type]
            )
            self.assert_transfer_error(
                self.create_transfer, data, actor=malformed,
                code="forbidden", status=403, reason="invalid_guest_scope",
            )
        # Owner needs transfer.create, active/non-expired binding.
        no_perm = owner_actor(permissions=frozenset())
        self.assert_transfer_error(
            self.create_transfer, data, actor=no_perm, code="forbidden", status=403
        )
        self.assert_transfer_error(
            self.create_transfer, data, actor=owner_actor(revoked=True),
            code="forbidden", status=403, reason="authorization_revoked",
        )
        self.assert_transfer_error(
            self.create_transfer, data,
            actor=owner_actor(expires_at=self.clock.now - timedelta(seconds=1)),
            code="forbidden", status=403, reason="authorization_expired",
        )
        # Target is bound to same room and must be active/not revoked.
        for bad_target in (
            target(room_id=ROOM2),
            target(active=False),
            target(revoked=True),
            target(device_id="x"),  # invalid label
        ):
            self.assert_transfer_error(
                self.create_transfer, data, target_binding=bad_target,
                code="not_found", status=404,
            )
        self.assertEqual(self.stored_files(), [])
        # Created transfer is bound to the exact room/grant/session and target.
        created = self.create_transfer(data)
        tid = created.transfer_id
        other_grant = owner_actor(grant_id=GRANT2)
        other_session = owner_actor(session_id=SESSION2)
        other_room = owner_actor(room_id=ROOM2, grant_id=GRANT2, session_id=SESSION2)
        for who, reason in (
            (other_grant, "transfer_not_owned"),
            (other_session, "transfer_not_owned"),
        ):
            self.assert_transfer_error(
                self.engine.get_status, who, tid,
                code="forbidden", status=403, reason=reason,
            )
            self.assert_transfer_error(
                self.engine.cancel_transfer, who, tid,
                code="forbidden", status=403, reason=reason,
            )
        self.assert_transfer_error(
            self.engine.get_status, other_room, tid, code="not_found", status=404
        )
        self.assert_transfer_error(
            self.engine.get_status, family, tid, code="forbidden", status=403
        )
        self.assert_transfer_error(
            self.engine.get_status, guest, tid, code="forbidden", status=403
        )
        self.assert_transfer_error(
            self.engine.get_status, self.actor, "tr_unknown_0001",
            code="not_found", status=404,
        )
        # Content is not readable by an arbitrary identity or wrong target.
        self.assert_transfer_error(
            self.engine.open_content, receiver(), tid,
            code="conflict", status=409, reason="transfer_not_ready",
        )


class TransferChunkUploadTest(TransferStorageTestCase):
    def test_ordered_resumable_chunks_hash_and_range_checks(self) -> None:
        data = make_bytes(300)
        created = self.create_transfer(data)
        tid = created.transfer_id
        total = len(data)
        chunk1 = data[0:64]
        response = self.engine.put_chunk(
            self.actor, tid, f"bytes 0-63/{total}",
            hashlib.sha256(chunk1).hexdigest(), chunk1,
        )
        body = response.to_dict()
        self.assert_no_error("TransferChunkResponse", body)
        self.assertEqual(body["state"], "uploading")
        self.assertEqual(body["receivedBytes"], 64)
        self.assertEqual(body["nextOffset"], 64)
        self.assertEqual(body["maxChunkBytes"], MAX_CHUNK_BYTES)
        # Gap and overlap are rejected without changing state or bytes.
        for range_header in (
            f"bytes 65-127/{total}",
            f"bytes 32-95/{total}",
        ):
            self.assert_transfer_error(
                self.engine.put_chunk, self.actor, tid, range_header,
                hashlib.sha256(data[65:128]).hexdigest(), data[65:128],
                code="conflict", status=409, reason="offset_mismatch",
            )
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, tid, f"bytes 64-127/{total - 1}",
            hashlib.sha256(data[64:128]).hexdigest(), data[64:128],
            code="conflict", status=409, reason="size_mismatch",
        )
        # Malformed range/hash/body are rejected before writing.
        for bad_range in (
            "bytes 64-127", "bytes 64-127/300/extra", "bytes 64-63/300",
            "bytes 64-299/300", "bytes 64-127/0", "items 64-127/300",
        ):
            self.assert_transfer_error(
                self.engine.put_chunk, self.actor, tid, bad_range,
                hashlib.sha256(data[64:128]).hexdigest(), data[64:128],
                code="invalid_request", status=400,
            )
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, tid, f"bytes 64-127/{total}",
            "A" * 64, data[64:128], code="invalid_request", status=400,
        )
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, tid, f"bytes 64-127/{total}",
            hashlib.sha256(b"wrong").hexdigest(), data[64:128],
            code="invalid_request", status=400, reason="chunk_sha256_mismatch",
        )
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, tid, f"bytes 64-127/{total}",
            hashlib.sha256(data[64:128]).hexdigest(), data[64:127],
            code="invalid_request", status=400, reason="chunk_length_mismatch",
        )
        status = self.engine.get_status(self.actor, tid).to_dict()
        self.assertEqual(status["receivedBytes"], 64)
        self.assertEqual(status["nextOffset"], 64)
        self.assertEqual(self.stored_files()[0].stat().st_size, 64)
        # Resume from nextOffset to completion.
        self.upload(tid, data[64:], chunk_size=64, offset=64, total=total)
        status = self.engine.get_status(self.actor, tid).to_dict()
        self.assertEqual(status["state"], "uploading")
        self.assertEqual(status["receivedBytes"], total)
        self.assertEqual(status["nextOffset"], total)
        ready = self.engine.complete_transfer(
            self.actor, tid, self.complete_request(data)
        )
        self.assertEqual(ready.state, TransferState.VERIFYING)
        final = self.engine.submit_validation_result(
            self.evidence(tid, data, MediaType.IMAGE_PNG)
        )
        self.assertEqual(final.state, TransferState.READY_FOR_TARGET)
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, tid, f"bytes {total}-{total}/{total + 1}",
            hashlib.sha256(b"x").hexdigest(), b"x",
            code="conflict", status=409, reason="invalid_transfer_state",
        )

    def test_chunk_size_limit_and_complete_incomplete_and_rejections(self) -> None:
        limits = TransferLimits(max_chunk_bytes=8, reserved_free_disk_bytes=0)
        engine = self._new_engine(limits=limits, temp_dir=Path(self.tmp.name) / "small")
        data = make_bytes(20)
        created = self.create_transfer(data, engine=engine)
        tid = created.transfer_id
        # 9 bytes over the configured 8-byte chunk limit.
        self.assert_transfer_error(
            engine.put_chunk, self.actor, tid, f"bytes 0-8/{len(data)}",
            hashlib.sha256(data[0:9]).hexdigest(), data[0:9],
            code="payload_too_large", status=413, reason="chunk_too_large",
        )
        # Explicit completion before all bytes is a conflict, not data loss.
        self.upload(tid, data[:8], chunk_size=8, engine=engine,
                    offset=0, total=len(data))
        self.assert_transfer_error(
            engine.complete_transfer, self.actor, tid, self.complete_request(data),
            code="conflict", status=409, reason="upload_incomplete",
        )
        self.assertEqual(engine.get_status(self.actor, tid).state, TransferState.UPLOADING)
        self.upload(
            tid, data[8:], chunk_size=8, engine=engine,
            offset=8, total=len(data),
        )
        # Declared metadata mismatch rejects and immediately deletes bytes.
        bad_complete = CompleteTransferRequest(
            sha256=hashlib.sha256(b"other").hexdigest(),
            size_bytes=len(data),
        )
        rejected = engine.complete_transfer(self.actor, tid, bad_complete)
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertIsNone(rejected.receipt)
        self.assertEqual(rejected.rejection_reason, "declared_metadata_mismatch")
        self.assertEqual(list(engine.temp_dir.iterdir()), [])
        body = rejected.to_dict()
        self.assert_no_error("TransferCompleteResponse", body)
        self.assertEqual(body["state"], "rejected")
        self.assertIsNone(body["receipt"])
        again = engine.complete_transfer(self.actor, tid, self.complete_request(data))
        self.assertEqual(again.state, TransferState.REJECTED)
        status = engine.get_status(self.actor, tid)
        self.assertEqual(status.state, TransferState.REJECTED)
        self.assertIsNone(status.receipt)

    def test_full_sha256_mismatch_rejects_and_deletes_temp_file(self) -> None:
        data = make_bytes(130)
        declared_sha = hashlib.sha256(b"different-content").hexdigest()
        created = self.create_transfer(data, sha=declared_sha)
        tid = created.transfer_id
        self.upload(tid, data)
        self.assertEqual(len(list(self.engine.temp_dir.iterdir())), 1)
        result = self.engine.complete_transfer(
            self.actor, tid,
            CompleteTransferRequest(sha256=declared_sha, size_bytes=len(data)),
        )
        self.assertEqual(result.state, TransferState.REJECTED)
        self.assertEqual(result.rejection_reason, "sha256_mismatch")
        self.assertIsNone(result.receipt)
        self.assertEqual(list(self.engine.temp_dir.iterdir()), [])
        status = self.engine.get_status(self.actor, tid).to_dict()
        self.assert_no_error("TransferStatusResponse", status)
        self.assertEqual(status["state"], "rejected")
        self.assertIsNone(status["receipt"])


class TransferValidationGateTest(TransferStorageTestCase):
    def test_explicit_validation_gate_before_consumption(self) -> None:
        data = make_png(4, 3)
        created = self.create_transfer(data)
        tid = created.transfer_id
        self.upload(tid, data)
        completing = self.engine.complete_transfer(
            self.actor, tid, self.complete_request(data)
        )
        self.assertEqual(completing.state, TransferState.VERIFYING)
        self.assertIsNone(completing.receipt)
        self.assert_no_error("TransferCompleteResponse", completing.to_dict())
        self.assertEqual(
            self.engine.get_status(self.actor, tid).state, TransferState.VERIFYING
        )
        # Consumption is blocked while verifying and no receipt exists.
        self.assert_transfer_error(
            self.engine.open_content, receiver(), tid,
            code="conflict", status=409, reason="validation_pending",
        )
        # Evidence must bind to exact transfer id/hash/size/media type.
        good = self.evidence(tid, data, MediaType.IMAGE_PNG)
        self.assert_transfer_error(
            self.engine.submit_validation_result,
            ValidationEvidence(
                transfer_id="tr_other_0001", sha256=good.sha256,
                size_bytes=good.size_bytes, media_type=MediaType.IMAGE_PNG,
                accepted=True, width=4, height=3,
            ),
            code="not_found", status=404,
        )
        for bad in (
            ValidationEvidence(
                transfer_id=tid, sha256=hashlib.sha256(b"x").hexdigest(),
                size_bytes=good.size_bytes, media_type=MediaType.IMAGE_PNG,
                accepted=True, width=4, height=3,
            ),
            ValidationEvidence(
                transfer_id=tid, sha256=good.sha256,
                size_bytes=good.size_bytes + 1, media_type=MediaType.IMAGE_PNG,
                accepted=True, width=4, height=3,
            ),
            ValidationEvidence(
                transfer_id=tid, sha256=good.sha256,
                size_bytes=good.size_bytes, media_type=MediaType.IMAGE_JPEG,
                accepted=True, width=4, height=3,
            ),
        ):
            error = self.assert_transfer_error(
                self.engine.submit_validation_result, bad,
                code="conflict", status=409, reason="validation_evidence_mismatch",
            )
            self.assertNotIn(good.sha256, str(error))
        self.assertEqual(
            self.engine.get_status(self.actor, tid).state, TransferState.VERIFYING
        )
        # Accepted evidence yields a target-bound receipt and contract shape.
        accepted = self.engine.submit_validation_result(good)
        self.assertEqual(accepted.state, TransferState.READY_FOR_TARGET)
        self.assertIsNotNone(accepted.receipt)
        body = accepted.to_dict()
        self.assert_no_error("TransferCompleteResponse", body)
        status = self.engine.get_status(self.actor, tid).to_dict()
        self.assert_no_error("TransferStatusResponse", status)
        self.assertEqual(status["state"], "ready_for_target")
        self.assertEqual(status["receipt"]["targetDeviceId"], TARGET1)
        self.assertEqual(status["receipt"]["mediaType"], "image/png")
        self.assertEqual(status["receipt"]["sizeBytes"], len(data))
        # Only the receipt target device in the same room can read content.
        self.assert_transfer_error(
            self.engine.open_content, receiver(device_id=TARGET2), tid,
            code="forbidden", status=403, reason="receipt_target_mismatch",
        )
        self.assert_transfer_error(
            self.engine.open_content, receiver(room_id=ROOM2), tid,
            code="not_found", status=404,
        )
        self.assert_transfer_error(
            self.engine.open_content, receiver(cert_active=False), tid,
            code="forbidden", status=403, reason="receiver_revoked",
        )
        self.assert_transfer_error(
            self.engine.open_content, receiver(revoked=True), tid,
            code="forbidden", status=403, reason="receiver_revoked",
        )
        with self.engine.open_content(receiver(), tid) as content:
            self.assertEqual(content.transfer_id, tid)
            self.assertEqual(content.media_type, MediaType.IMAGE_PNG)
            self.assertEqual(content.size_bytes, len(data))
            self.assertEqual(content.sha256, hashlib.sha256(data).hexdigest())
            self.assertEqual(content.read(0, 8), data[:8])
            self.assertEqual(content.read(8, 16), data[8:24])
            self.assertEqual(b"".join(content.iter_chunks(chunk_size=17)), data)
            self.assertEqual(content.read(len(data), 10), b"")
            self.assert_transfer_error(
                content.read, -1, 1, code="invalid_request", status=400
            )
        self.assert_transfer_error(
            content.read, 0, 1, code="conflict", status=409, reason="content_closed"
        )
        # Repeating complete after ready is idempotent with the same receipt.
        repeat = self.engine.complete_transfer(
            self.actor, tid, self.complete_request(data)
        )
        self.assertEqual(repeat.state, TransferState.READY_FOR_TARGET)
        self.assertEqual(repeat.receipt, accepted.receipt)
        # Revoking the target immediately removes bytes and invalidates reads.
        handle = self.engine.open_content(receiver(), tid)
        report = self.engine.revoke_device(TARGET1)
        self.assertIn(tid, report.affected_transfer_ids)
        self.assertEqual(report.files_removed, 1)
        self.assertEqual(list(self.engine.temp_dir.iterdir()), [])
        self.assert_transfer_error(
            handle.read, 0, 1, code="forbidden", status=403, reason="receiver_revoked"
        )
        handle.close()

    def test_validator_exception_fails_closed_without_leaking_data(self) -> None:
        class RaisingValidator:
            def validate(self, context):
                raise RuntimeError(MEDIA_MARKER.decode("ascii"))

        engine = self._new_engine(
            validator=RaisingValidator(),
            temp_dir=Path(self.tmp.name) / "raising",
        )
        data = make_png()
        created = self.create_transfer(data, engine=engine)
        self.upload(created.transfer_id, data, engine=engine)
        rejected = engine.complete_transfer(
            self.actor, created.transfer_id, self.complete_request(data)
        )
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertEqual(rejected.rejection_reason, "validator_error")
        self.assertIsNone(rejected.receipt)
        self.assertNotIn("SYNTHETIC-RAW-MEDIA", str(rejected))
        self.assertEqual(list(engine.temp_dir.iterdir()), [])

    def test_validation_rejection_and_dimension_limits(self) -> None:
        data = make_png(4, 3)
        tid, _ = self.ready_transfer(data)
        self.assertEqual(len(list(self.engine.temp_dir.iterdir())), 1)
        # Rejected evidence deletes content and returns rejected with no receipt.
        data2 = make_png(5, 3)
        created2 = self.create_transfer(data2)
        tid2 = created2.transfer_id
        self.upload(tid2, data2)
        self.engine.complete_transfer(self.actor, tid2, self.complete_request(data2))
        rejected = self.engine.submit_validation_result(
            self.evidence(
                tid2, data2, MediaType.IMAGE_PNG, accepted=False,
                rejection_reason="injected_fake_png",
            )
        )
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertEqual(rejected.rejection_reason, "injected_fake_png")
        self.assertIsNone(rejected.receipt)
        remaining = self.engine.temp_dir.iterdir()
        remaining_files = list(remaining)
        self.assertEqual(len(remaining_files), 1)
        self.assertEqual(remaining_files[0].stat().st_size, len(data))
        # Pixel limit is enforced even if a validator says accepted.
        data3 = make_png(10000, 6000)  # 60 MP > 50 MP
        created3 = self.create_transfer(data3)
        tid3 = created3.transfer_id
        self.upload(tid3, data3)
        self.engine.complete_transfer(self.actor, tid3, self.complete_request(data3))
        too_many = self.engine.submit_validation_result(
            self.evidence(tid3, data3, MediaType.IMAGE_PNG, width=10000, height=6000)
        )
        self.assertEqual(too_many.state, TransferState.REJECTED)
        self.assertEqual(too_many.rejection_reason, "image_pixels_exceeded")
        self.assertIsNone(too_many.receipt)
        # Missing image dimensions fails closed.
        data4 = make_png(6, 3)
        created4 = self.create_transfer(data4)
        tid4 = created4.transfer_id
        self.upload(tid4, data4)
        self.engine.complete_transfer(self.actor, tid4, self.complete_request(data4))
        missing = self.engine.submit_validation_result(
            self.evidence(tid4, data4, MediaType.IMAGE_PNG, width=None, height=None)
        )
        self.assertEqual(missing.state, TransferState.REJECTED)
        self.assertEqual(missing.rejection_reason, "invalid_validation_dimensions")
        # Video dimensions beyond 1920 max side are rejected when reported.
        video = make_mp4()
        created5 = self.create_transfer(
            video, kind=TransferKind.VIDEO, media_type=MediaType.VIDEO_MP4
        )
        tid5 = created5.transfer_id
        self.upload(tid5, video)
        self.engine.complete_transfer(self.actor, tid5, self.complete_request(video))
        huge_video = self.engine.submit_validation_result(
            self.evidence(
                tid5, video, MediaType.VIDEO_MP4, width=3840, height=2160
            )
        )
        self.assertEqual(huge_video.state, TransferState.REJECTED)
        self.assertEqual(huge_video.rejection_reason, "video_dimensions_exceeded")
        self.assertIsNone(huge_video.receipt)
        # The untouched ready transfer from the start is still readable.
        with self.engine.open_content(receiver(), tid) as content:
            self.assertEqual(content.read(), data)

    def test_safe_header_validator_synthetic_media_and_fake_files(self) -> None:
        validator = SafeHeaderValidator()
        # Direct validator shapes.
        png = make_png(7, 5)
        ev = validator.validate(_context("tr_direct_0001", png, MediaType.IMAGE_PNG))
        self.assertTrue(ev.accepted)
        self.assertEqual((ev.width, ev.height), (7, 5))
        jpeg = make_jpeg(8, 6)
        ev = validator.validate(_context("tr_direct_0002", jpeg, MediaType.IMAGE_JPEG))
        self.assertTrue(ev.accepted)
        self.assertEqual((ev.width, ev.height), (8, 6))
        mp4 = make_mp4()
        ev = validator.validate(_context("tr_direct_0003", mp4, MediaType.VIDEO_MP4))
        self.assertTrue(ev.accepted)
        self.assertIsNone(ev.width)
        self.assertIsNone(ev.height)
        for bad_data, media, reason in (
            (b"<html><body>not an image</body></html>", MediaType.IMAGE_PNG, "invalid_png_signature"),
            (b"\xff\xd8\xff\xd9", MediaType.IMAGE_JPEG, "missing_dimensions"),
            (b"<html>" + MEDIA_MARKER + b"</html>", MediaType.VIDEO_MP4, "invalid_mp4_signature"),
            (struct.pack(">I", 24) + b"ftypheic" + b"\x00" * 12 + struct.pack(">I", 8) + b"moov",
             MediaType.VIDEO_MP4, "unsupported_mp4_brand"),
        ):
            rejected = validator.validate(_context("tr_direct_0004", bad_data, media))
            self.assertFalse(rejected.accepted, (media, reason))
            self.assertEqual(rejected.rejection_reason, reason)
        # PNG with bad CRC is rejected by safe header validation.
        broken_png = bytearray(png)
        broken_png[29] ^= 0xFF
        rejected = validator.validate(
            _context("tr_direct_0005", bytes(broken_png), MediaType.IMAGE_PNG)
        )
        self.assertFalse(rejected.accepted)
        self.assertEqual(rejected.rejection_reason, "invalid_png_crc")
        # Engine with validator rejects fake files and deletes them.
        engine = self._new_engine(
            validator=validator, temp_dir=Path(self.tmp.name) / "validated"
        )
        fake = b"<html>" + MEDIA_MARKER + b"</html>"
        created = self.create_transfer(fake, engine=engine)
        self.upload(created.transfer_id, fake, engine=engine)
        rejected = engine.complete_transfer(
            self.actor, created.transfer_id, self.complete_request(fake)
        )
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertEqual(rejected.rejection_reason, "invalid_png_signature")
        self.assertIsNone(rejected.receipt)
        self.assertEqual(list(engine.temp_dir.iterdir()), [])
        # Valid synthetic JPEG/PNG/MP4 pass the header gate and are ready.
        for data, kind, media, dims in (
            (make_png(4, 3), TransferKind.IMAGE, MediaType.IMAGE_PNG, (4, 3)),
            (make_jpeg(4, 3), TransferKind.IMAGE, MediaType.IMAGE_JPEG, (4, 3)),
            (make_mp4(), TransferKind.VIDEO, MediaType.VIDEO_MP4, (None, None)),
        ):
            created = self.create_transfer(
                data, kind=kind, media_type=media, engine=engine
            )
            self.upload(created.transfer_id, data, engine=engine)
            done = engine.complete_transfer(
                self.actor, created.transfer_id, self.complete_request(data)
            )
            self.assertEqual(done.state, TransferState.READY_FOR_TARGET, (media, done))
            self.assertIsNotNone(done.receipt)
            self.assertEqual(
                done.receipt.media_type, media
            )
            self.assertIsNone(done.rejection_reason)
            # Release/cleanup so concurrency/quota stay small between cases.
            engine.cancel_transfer(self.actor, created.transfer_id)
        # Oversized header dimensions still pass through explicit gate + limit.
        big_jpeg = make_jpeg(10000, 6000)
        created = self.create_transfer(
            big_jpeg, media_type=MediaType.IMAGE_JPEG, engine=engine
        )
        self.upload(created.transfer_id, big_jpeg, engine=engine)
        rejected = engine.complete_transfer(
            self.actor, created.transfer_id, self.complete_request(big_jpeg)
        )
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertEqual(rejected.rejection_reason, "image_pixels_exceeded")


def _context(transfer_id: str, data: bytes, media_type: MediaType):
    from hub.transfers import ValidationContext

    return ValidationContext(
        transfer_id=transfer_id,
        media_type=media_type,
        size_bytes=len(data),
        sha256=hashlib.sha256(data).hexdigest(),
        read_prefix=make_prefix_reader(data),
    )


class TransferQuotaStorageTest(TransferStorageTestCase):
    def test_quota_concurrency_and_disk_reserve(self) -> None:
        limits = TransferLimits(
            temporary_quota_bytes=105,
            reserved_free_disk_bytes=50,
            max_chunk_bytes=1000,
        )
        engine = self._new_engine(limits=limits, temp_dir=Path(self.tmp.name) / "quota")
        data60 = make_bytes(60, "q60")
        data50 = make_bytes(50, "q50")
        data10 = make_bytes(10, "q10")
        actor1 = owner_actor(ROOM1, GRANT1, SESSION1)
        actor2 = owner_actor(ROOM2, GRANT2, SESSION2)
        actor3 = owner_actor(ROOM3, GRANT3, SESSION3)
        tgt1 = target(TARGET1, ROOM1)
        tgt2 = target(TARGET2, ROOM2)
        tgt3 = target(TARGET3, ROOM3)
        # Disk reserve is checked before allocation: 60 + 50 > 109 fails.
        self.disk_free = 109
        self.assert_transfer_error(
            self.create_transfer, data60, actor=actor1, target_binding=tgt1,
            engine=engine,
            code="conflict", status=409, reason="insufficient_disk_space",
        )
        self.assertEqual(list(engine.temp_dir.iterdir()), [])
        self.disk_free = 1000
        first = self.create_transfer(
            data60, actor=actor1, target_binding=tgt1, engine=engine
        )
        # One concurrent upload per room.
        self.assert_transfer_error(
            self.create_transfer, data10, actor=actor1, target_binding=tgt1,
            engine=engine,
            code="conflict", status=409, reason="room_concurrency_limit",
        )
        # Quota reserves declared size across rooms (60 + 50 > 105).
        self.assert_transfer_error(
            self.create_transfer, data50, actor=actor2, target_binding=tgt2,
            engine=engine,
            code="conflict", status=409, reason="temporary_quota_exceeded",
        )
        # Cancel releases quota; two uploads in different rooms fit exactly.
        cancel = engine.cancel_transfer(actor1, first.transfer_id).to_dict()
        self.assert_no_error("TransferCancelResponse", cancel)
        second = self.create_transfer(
            data50, actor=actor2, target_binding=tgt2, engine=engine
        )
        third = self.create_transfer(
            data50, actor=actor1, target_binding=tgt1, engine=engine
        )
        self.assert_transfer_error(
            self.create_transfer, data10, actor=actor3, target_binding=tgt3,
            engine=engine,
            code="conflict", status=409, reason="home_concurrency_limit",
        )
        # Disk free is rechecked on every chunk and rolls back/no mutation.
        self.upload(
            second.transfer_id, data50[:10], chunk_size=10, actor=actor2,
            engine=engine, offset=0, total=len(data50),
        )
        self.upload(
            third.transfer_id, data50[:10], chunk_size=10, actor=actor1,
            engine=engine, offset=0, total=len(data50),
        )
        self.disk_free = 50 + 9  # next chunk is 10 bytes, reserve needs 50
        self.assert_transfer_error(
            engine.put_chunk, actor2, second.transfer_id, "bytes 10-19/50",
            hashlib.sha256(data50[10:20]).hexdigest(), data50[10:20],
            code="conflict", status=409, reason="insufficient_disk_space",
        )
        status = engine.get_status(actor2, second.transfer_id)
        self.assertEqual(status.received_bytes, 10)
        self.assertEqual(status.next_offset, 10)
        self.assertEqual(sum(p.stat().st_size for p in engine.temp_dir.iterdir()), 20)
        self.disk_free = 1000
        engine.cancel_transfer(actor2, second.transfer_id)
        engine.cancel_transfer(actor1, third.transfer_id)
        # Ready content still reserves quota but not an active upload slot.
        ready_limits = TransferLimits(
            temporary_quota_bytes=100,
            reserved_free_disk_bytes=50,
            max_chunk_bytes=1000,
        )
        ready_engine = self._new_engine(
            limits=ready_limits, temp_dir=Path(self.tmp.name) / "quota-ready",
            validator=SafeHeaderValidator(),
        )
        png70 = make_png() + b"x" * 7
        png64 = make_png() + b"y"
        self.assertEqual(len(png70), 70)
        self.assertEqual(len(png64), 64)
        ready = self.create_transfer(
            png70, actor=actor1, target_binding=tgt1, engine=ready_engine
        )
        self.upload(ready.transfer_id, png70, actor=actor1, engine=ready_engine)
        done = ready_engine.complete_transfer(
            actor1, ready.transfer_id, self.complete_request(png70)
        )
        self.assertEqual(done.state, TransferState.READY_FOR_TARGET)
        # Room slot is free but quota still held by ready content.
        self.assert_transfer_error(
            self.create_transfer, png64, actor=actor1, target_binding=tgt1,
            engine=ready_engine,
            code="conflict", status=409, reason="temporary_quota_exceeded",
        )

    @staticmethod
    def _file_size(engine: TransferStorageEngine) -> int:
        files = list(engine.temp_dir.iterdir())
        assert len(files) == 1
        return files[0].stat().st_size

    def test_write_failure_rolls_back_partial_bytes(self) -> None:
        data = make_bytes(100)
        created = self.create_transfer(data)
        tid = created.transfer_id
        self.upload(tid, data[:20], chunk_size=20, offset=0, total=len(data))
        chunk = data[20:40]
        real_write = os.write

        def partial_then_fail(fd, payload):
            view = memoryview(payload)
            if len(view) > 3:
                real_write(fd, view[:3])
            raise OSError(errno.ENOSPC, "synthetic full disk")

        with mock.patch("hub.transfers.engine.os.write", side_effect=partial_then_fail):
            self.assert_transfer_error(
                self.engine.put_chunk, self.actor, tid, "bytes 20-39/100",
                hashlib.sha256(chunk).hexdigest(), chunk,
                code="conflict", status=409, reason="insufficient_disk_space",
            )
        status = self.engine.get_status(self.actor, tid)
        self.assertEqual(status.received_bytes, 20)
        self.assertEqual(status.next_offset, 20)
        self.assertEqual(self.stored_files()[0].stat().st_size, 20)
        # The same offset succeeds after the transient write failure.
        self.upload(tid, data[20:], chunk_size=20, offset=20, total=len(data))

    def test_private_temp_dir_startup_cleanup_permissions_and_symlinks(self) -> None:
        root = Path(self.tmp.name) / "restart"
        root.mkdir()
        (root / "leftover.part").write_bytes(b"leftover-old-transfer")
        sentinel = Path(self.tmp.name) / "outside-sentinel"
        sentinel.write_bytes(b"must-not-be-deleted")
        (root / "sneaky-link").symlink_to(sentinel)
        engine = TransferStorageEngine(
            root,
            clock=self.clock,
            disk_free_bytes=lambda _p: self.disk_free,
        )
        self.addCleanup(lambda: engine.close() if not engine.closed else None)
        self.assertEqual(list(root.iterdir()), [])
        self.assertTrue(sentinel.exists())
        self.assertEqual(stat.S_IMODE(os.stat(root).st_mode), 0o700)
        # Restarted engine sweeps files left behind by a crash.
        created = self.create_transfer(make_png(), engine=engine)
        self.assert_transfer_error(
            engine.put_chunk, self.actor, created.transfer_id, "bytes 0-1/8",
            hashlib.sha256(b"xx").hexdigest(), b"xx", code="conflict", status=409
        )
        files = list(root.iterdir())
        self.assertEqual(len(files), 1)
        self.assertEqual(stat.S_IMODE(os.stat(files[0]).st_mode), 0o600)
        # Replace stored file with a symlink to outside data; engine must not
        # follow it or write through it.
        os.unlink(files[0])
        files[0].symlink_to(sentinel)
        original = sentinel.read_bytes()
        self.assert_transfer_error(
            engine.put_chunk, self.actor, created.transfer_id,
            f"bytes 0-{len(make_png()) - 1}/{len(make_png())}",
            hashlib.sha256(make_png()).hexdigest(), make_png(),
            code="conflict", status=409,
        )
        self.assertEqual(sentinel.read_bytes(), original)
        engine.close()
        self.assertEqual(list(root.iterdir()), [])
        # New engine after close/restart removes a manually-created leftover.
        (root / "leftover2.part").write_bytes(b"crash-leftover")
        restarted = TransferStorageEngine(
            root, clock=self.clock, disk_free_bytes=lambda _p: self.disk_free
        )
        self.addCleanup(lambda: restarted.close() if not restarted.closed else None)
        self.assertEqual(list(root.iterdir()), [])
        # Startup fails closed on symlink root or unexpected subdirectory.
        link_root = Path(self.tmp.name) / "link-root"
        link_root.symlink_to(root)
        with self.assertRaises(ValueError):
            TransferStorageEngine(
                link_root, clock=self.clock,
                disk_free_bytes=lambda _p: self.disk_free,
            )
        sub_root = Path(self.tmp.name) / "sub-root"
        (sub_root / "nested").mkdir(parents=True)
        with self.assertRaises(ValueError):
            TransferStorageEngine(
                sub_root, clock=self.clock,
                disk_free_bytes=lambda _p: self.disk_free,
            )


class TransferLifecycleCleanupTest(TransferStorageTestCase):
    def test_abandoned_unused_and_absolute_expiry_cleanup(self) -> None:
        data = make_png(4, 3)
        # Abandoned created/uploading cleanup after 10 minutes.
        created = self.create_transfer(data)
        self.assertEqual(len(self.stored_files()), 1)
        self.clock.advance(ABANDONED_UPLOAD_DELETE_SECONDS - 1)
        report = self.engine.sweep()
        self.assertEqual(report.affected_transfer_ids, ())
        self.assertEqual(len(self.stored_files()), 1)
        self.clock.advance(2)
        report = self.engine.sweep()
        self.assertIn(created.transfer_id, report.affected_transfer_ids)
        self.assertEqual(report.files_removed, 1)
        self.assertEqual(self.stored_files(), [])
        status = self.engine.get_status(self.actor, created.transfer_id)
        self.assertEqual(status.state, TransferState.EXPIRED)
        self.assertIsNone(status.receipt)
        # Abandoned partial upload after its last chunk.
        partial = self.create_transfer(data)
        self.upload(partial.transfer_id, data[:10], chunk_size=10,
                    offset=0, total=len(data))
        self.clock.advance(ABANDONED_UPLOAD_DELETE_SECONDS + 1)
        # Lazy sweep on get_status expires it even without explicit sweep().
        status = self.engine.get_status(self.actor, partial.transfer_id)
        self.assertEqual(status.state, TransferState.EXPIRED)
        self.assertEqual(self.stored_files(), [])
        # Unused ready temp expires after 15 minutes.
        tid, receipt = self.ready_transfer(data)
        self.assertEqual(len(self.stored_files()), 1)
        self.clock.advance(UNUSED_TEMP_DELETE_SECONDS - 1)
        self.assertEqual(
            self.engine.get_status(self.actor, tid).state,
            TransferState.READY_FOR_TARGET,
        )
        self.clock.advance(2)
        report = self.engine.sweep()
        self.assertIn(tid, report.affected_transfer_ids)
        self.assertEqual(self.stored_files(), [])
        status = self.engine.get_status(self.actor, tid)
        self.assertEqual(status.state, TransferState.EXPIRED)
        self.assertIsNone(status.receipt)
        self.assert_transfer_error(
            self.engine.open_content, receiver(), tid,
            code="conflict", status=409, reason="transfer_not_ready",
        )
        self.assert_transfer_error(
            self.engine.cancel_transfer, self.actor, tid,
            code="conflict", status=409, reason="transfer_terminal",
        )
        # Absolute 2h expiry overrides longer activity windows.
        limits = TransferLimits(
            absolute_expiry_seconds=100,
            abandoned_delete_seconds=1000,
            unused_temp_delete_seconds=1000,
        )
        abs_engine = self._new_engine(
            limits=limits, temp_dir=Path(self.tmp.name) / "absolute",
            validator=SafeHeaderValidator(),
        )
        created_abs = self.create_transfer(data, engine=abs_engine)
        self.upload(created_abs.transfer_id, data, engine=abs_engine)
        ready_abs = abs_engine.complete_transfer(
            self.actor, created_abs.transfer_id, self.complete_request(data)
        )
        self.assertEqual(ready_abs.state, TransferState.READY_FOR_TARGET)
        self.clock.advance(99)
        self.assertEqual(
            abs_engine.get_status(self.actor, created_abs.transfer_id).state,
            TransferState.READY_FOR_TARGET,
        )
        self.clock.advance(2)
        status = abs_engine.get_status(self.actor, created_abs.transfer_id)
        self.assertEqual(status.state, TransferState.EXPIRED)
        self.assertEqual(list(abs_engine.temp_dir.iterdir()), [])

    def test_revocation_hooks_idempotent_cancel_and_reset_cleanup(self) -> None:
        data = make_png(4, 3)
        # Grant revocation deletes partial content and blocks that grant.
        partial = self.create_transfer(data)
        self.upload(partial.transfer_id, data[:10], chunk_size=10,
                    offset=0, total=len(data))
        report = self.engine.revoke_grant(GRANT1)
        self.assertIn(partial.transfer_id, report.affected_transfer_ids)
        self.assertEqual(report.files_removed, 1)
        self.assertEqual(self.stored_files(), [])
        self.assert_transfer_error(
            self.engine.get_status, self.actor, partial.transfer_id,
            code="forbidden", status=403, reason="authorization_revoked",
        )
        self.assert_transfer_error(
            self.create_transfer, data, code="forbidden", status=403,
            reason="authorization_revoked",
        )
        # Use independent engines/actors for the remaining revocation hooks.
        for hook, value, room, grant, session, tgt in (
            ("revoke_session", SESSION2, ROOM2, GRANT2, SESSION2, target(TARGET2, ROOM2)),
            ("revoke_device", TARGET2, ROOM2, GRANT2, SESSION2, target(TARGET2, ROOM2)),
            ("revoke_room", ROOM2, ROOM2, GRANT2, SESSION2, target(TARGET2, ROOM2)),
        ):
            local_actor = owner_actor(room, grant, session)
            local_engine = self._new_engine(
                temp_dir=Path(self.tmp.name) / hook
            )
            tid, _ = self.ready_transfer(
                data, actor=local_actor, target_binding=tgt, engine=local_engine
            )
            self.assertEqual(len(list(local_engine.temp_dir.iterdir())), 1)
            report = getattr(local_engine, hook)(value)
            self.assertIn(tid, report.affected_transfer_ids)
            self.assertEqual(report.files_removed, 1)
            self.assertEqual(list(local_engine.temp_dir.iterdir()), [])
            if hook == "revoke_session":
                self.assert_transfer_error(
                    local_engine.get_status, local_actor, tid,
                    code="forbidden", status=403, reason="authorization_revoked",
                )
            elif hook == "revoke_device":
                self.assert_transfer_error(
                    local_engine.open_content, receiver(TARGET2, ROOM2), tid,
                    code="forbidden", status=403, reason="receiver_revoked",
                )
            else:
                self.assert_transfer_error(
                    local_engine.get_status, local_actor, tid,
                    code="forbidden", status=403, reason="authorization_revoked",
                )
        # Idempotent cancellation returns the same timestamp and deletes once.
        fresh = self._new_engine(temp_dir=Path(self.tmp.name) / "cancel")
        created = self.create_transfer(data, engine=fresh)
        self.upload(created.transfer_id, data, engine=fresh)
        first = fresh.cancel_transfer(self.actor, created.transfer_id).to_dict()
        self.assert_no_error("TransferCancelResponse", first)
        self.assertEqual(first["state"], "cancelled")
        second = fresh.cancel_transfer(self.actor, created.transfer_id).to_dict()
        self.assertEqual(first, second)
        self.assertEqual(list(fresh.temp_dir.iterdir()), [])
        self.assert_transfer_error(
            fresh.put_chunk, self.actor, created.transfer_id,
            f"bytes 0-{len(data) - 1}/{len(data)}",
            hashlib.sha256(data).hexdigest(), data,
            code="conflict", status=409, reason="invalid_transfer_state",
        )
        self.assert_transfer_error(
            fresh.complete_transfer, self.actor, created.transfer_id,
            self.complete_request(data),
            code="conflict", status=409, reason="transfer_cancelled",
        )
        # purge_all deletes everything and clears records for server reset.
        reset_engine = self._new_engine(
            temp_dir=Path(self.tmp.name) / "reset",
            validator=SafeHeaderValidator(),
        )
        created2 = self.create_transfer(data, engine=reset_engine)
        self.upload(created2.transfer_id, data, engine=reset_engine)
        ready = reset_engine.complete_transfer(
            self.actor, created2.transfer_id, self.complete_request(data)
        )
        self.assertEqual(ready.state, TransferState.READY_FOR_TARGET)
        report = reset_engine.purge_all()
        self.assertIn(created2.transfer_id, report.affected_transfer_ids)
        self.assertEqual(report.files_removed, 1)
        self.assertEqual(list(reset_engine.temp_dir.iterdir()), [])
        self.assert_transfer_error(
            reset_engine.get_status, self.actor, created2.transfer_id,
            code="not_found", status=404,
        )

    def test_no_raw_media_logging_and_sanitized_errors(self) -> None:
        records: list[logging.LogRecord] = []

        class Capture(logging.Handler):
            def emit(self, record: logging.LogRecord) -> None:
                records.append(record)

        handler = Capture(level=logging.DEBUG)
        root = logging.getLogger()
        old_level = root.level
        root.addHandler(handler)
        root.setLevel(logging.DEBUG)
        self.addCleanup(lambda: (root.removeHandler(handler), root.setLevel(old_level)))
        data = make_bytes(64, "synthetic-media") + MEDIA_MARKER
        created = self.create_transfer(data)
        self.upload(
            created.transfer_id, data[:80], chunk_size=40,
            offset=0, total=len(data),
        )
        # Trigger validation errors with marker-bearing data and ensure no
        # media bytes, marker, or hash appear in error strings.
        self.assert_transfer_error(
            self.engine.put_chunk, self.actor, created.transfer_id,
            f"bytes 80-100/{len(data)}", hashlib.sha256(b"wrong").hexdigest(),
            data[80:101], code="invalid_request", status=400,
        )
        self.assert_transfer_error(
            self.engine.complete_transfer, self.actor, created.transfer_id,
            self.complete_request(data),
            code="conflict", status=409, reason="upload_incomplete",
        )
        self.engine.cancel_transfer(self.actor, created.transfer_id)
        self.assertEqual(records, [])
        self.assertNotIn("SYNTHETIC-RAW-MEDIA", repr(records))

    def test_helpers_parse_content_range_and_hash(self) -> None:
        parsed = parse_content_range("bytes 0-0/1")
        self.assertEqual((parsed.start, parsed.end, parsed.total, parsed.length), (0, 0, 1, 1))
        parsed = parse_content_range("bytes 10-19/20")
        self.assertEqual(parsed.length, 10)
        for bad in (
            None, b"bytes 0-0/1", "bytes 0-0/0", "bytes 2-1/4",
            "bytes 0-4/4", "bytes 0-0/1 ",
            "bytes 0-0/1000000000", "bytes 0-100000000/1",
        ):
            self.assert_transfer_error(
                parse_content_range, bad, code="invalid_request", status=400
            )
        good_hash = "0" * 64
        self.assertEqual(validate_chunk_hash_header(good_hash), good_hash)
        for bad in ("0" * 63, "0" * 65, "A" * 64, "g" * 64, None):
            self.assert_transfer_error(
                validate_chunk_hash_header, bad,
                code="invalid_request", status=400,
            )
