from __future__ import annotations

import base64
import hashlib
import json
import logging
import os
import struct
import subprocess
import sys
import tempfile
import time
import unittest
import zlib
from pathlib import Path
from unittest import mock

from hub.transfers import (
    MAX_HEADER_BYTES,
    ActorAuthorization,
    CompleteTransferRequest,
    CreateTransferRequest,
    MediaType,
    ReceiverAuthorization,
    Role,
    TargetDeviceBinding,
    TransferKind,
    TransferState,
    TransferStorageEngine,
    ValidationContext,
    make_prefix_reader,
)
from hub.transfers.worker import (
    OfflineImageValidator,
    REJECTION_REASONS,
    SandboxTools,
    WorkerLimits,
    WorkerProtocolError,
    WorkerResult,
    build_worker_command,
    decode_worker_output,
    make_validation_evidence,
    resolve_tools,
    run_probe,
    run_worker,
    verify_bytes,
    verify_fd,
)
from hub.transfers.worker import sandbox as worker_sandbox

ROOM = "room_worker_test_0001"
GRANT = "grant_worker_test_0001"
SESSION = "session_worker_test_0001"
DEVICE = "device_worker_test_0001"

VALID_JPEG = base64.b64decode(
    "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAMCAgICAgMCAgIDAwMDBAYEBAQEBAgGBgUG"
    "CQgKCgkICQkKDA8MCgsOCwkJDRENDg8QEBEQCgwSExIQEw8QEBD/2wBDAQMDAwQDBAgE"
    "BAgQCwkLEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQ"
    "EBAQEBAQEBD/wAARCAADAAQDAREAAhEBAxEB/8QAFAABAAAAAAAAAAAAAAAAAAAACP"
    "/EABQQAQAAAAAAAAAAAAAAAAAAAAD/xAAVAQEBAAAAAAAAAAAAAAAAAAAHCf/EABQRAQ"
    "AAAAAAAAAAAAAAAAAAAAD/2gAMAwEAAhEDEQA/ADoDFU3/2Q=="
)

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _png_chunk(kind: bytes, data: bytes) -> bytes:
    return (
        struct.pack(">I", len(data))
        + kind
        + data
        + struct.pack(">I", zlib.crc32(kind + data) & 0xFFFFFFFF)
    )


def make_png(width: int = 4, height: int = 3, *, extra_chunks: tuple[bytes, ...] = (),
             filter_byte: int = 0, raw_override: bytes | None = None,
             trailing: bytes = b"") -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    if raw_override is None:
        raw = b"".join(
            bytes([filter_byte]) + b"\xff\x00\x00" * width
            for _ in range(height)
        )
        compressed = zlib.compress(raw)
    else:
        compressed = raw_override
    chunks = [_png_chunk(b"IHDR", ihdr), *extra_chunks,
              _png_chunk(b"IDAT", compressed), _png_chunk(b"IEND", b"")]
    return PNG_SIGNATURE + b"".join(chunks) + trailing


def make_bomb_png(width: int = 50000, height: int = 50000) -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0)
    return (
        PNG_SIGNATURE
        + _png_chunk(b"IHDR", ihdr)
        + _png_chunk(b"IDAT", zlib.compress(b""))
        + _png_chunk(b"IEND", b"")
    )


def make_exif_jpeg(orientation: int = 6, marker: bytes = b"") -> bytes:
    tiff = b"II*\x00" + struct.pack("<I", 8)
    ifd = (
        struct.pack("<H", 1)
        + struct.pack("<HHI", 0x0112, 3, 1)
        + struct.pack("<H", orientation)
        + b"\x00\x00"
        + struct.pack("<I", 0)
    )
    payload = b"Exif\x00\x00" + tiff + ifd
    app1 = b"\xff\xe1" + struct.pack(">H", len(payload) + 2) + payload
    comment = b""
    if marker:
        comment = b"\xff\xfe" + struct.pack(">H", len(marker) + 2) + marker
    return VALID_JPEG[:2] + app1 + comment + VALID_JPEG[2:]


def make_sof_jpeg(width: int, height: int) -> bytes:
    sof_payload = (
        bytes([8])
        + struct.pack(">HH", height, width)
        + bytes([3, 1, 0x22, 0, 2, 0x11, 1, 3, 0x11, 1])
    )
    sof = b"\xff\xc0" + struct.pack(">H", len(sof_payload) + 2) + sof_payload
    return b"\xff\xd8" + sof


class TransferWorkerMixin(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-worker-test-")
        self.addCleanup(self.tmp.cleanup)

    def write_temp(self, data: bytes, name: str = "input.bin") -> Path:
        path = Path(self.tmp.name) / name
        path.write_bytes(data)
        return path

    def open_readonly(self, path: Path) -> int:
        fd = os.open(str(path), os.O_RDONLY | getattr(os, "O_CLOEXEC", 0))
        self.addCleanup(lambda: os.close(fd) if self._fd_is_open(fd) else None)
        return fd

    @staticmethod
    def _fd_is_open(fd: int) -> bool:
        try:
            os.fstat(fd)
            return True
        except OSError:
            return False


class TransferWorkerDecodeTest(TransferWorkerMixin):
    def test_valid_jpeg_and_png_full_decode_dimensions_and_orientation(self) -> None:
        png = make_png(4, 3)
        result = verify_bytes(png, MediaType.IMAGE_PNG)
        self.assertTrue(result.accepted, result)
        self.assertEqual((result.width, result.height), (4, 3))
        self.assertEqual(result.orientation, 1)
        self.assertEqual(result.size_bytes, len(png))
        self.assertEqual(result.media_type, "image/png")
        jpeg = make_exif_jpeg(6)
        result = verify_bytes(jpeg, MediaType.IMAGE_JPEG)
        self.assertTrue(result.accepted, result)
        self.assertEqual((result.width, result.height), (4, 3))
        self.assertEqual(result.orientation, 6)
        self.assertEqual(result.size_bytes, len(jpeg))

    def test_rejects_truncated_trailing_animated_unsupported_and_mime_mismatch(self) -> None:
        png = make_png(4, 3)
        cases = [
            (png[:-5], "image/png", "truncated_png"),
            (png + b"TRAIL", "image/png", "trailing_data"),
            (VALID_JPEG[:-10], "image/jpeg", "truncated_jpeg"),
            (VALID_JPEG + b"TRAIL", "image/jpeg", "trailing_data"),
            (png, "image/jpeg", "media_type_mismatch"),
            (VALID_JPEG, "image/png", "media_type_mismatch"),
            (b"<html>fake</html>", "image/png", "invalid_signature"),
            (b"PK\x03\x04not-an-apk", "image/jpeg", "invalid_signature"),
            (b"GIF89a" + b"\x00" * 16, "image/png", "invalid_signature"),
            (b"RIFF\x00\x00\x00\x00WEBP" + b"\x00" * 8, "image/jpeg", "invalid_signature"),
            (b"\x00\x00\x00\x18ftypheic" + b"\x00" * 16, "image/png", "invalid_signature"),
            (make_png(4, 3, trailing=b""), "image/gif", "unsupported_media_type"),
            (png, "image/heic", "unsupported_media_type"),
            (png, "video/mp4", "unsupported_media_type"),
        ]
        for data, media_type, reason in cases:
            result = verify_bytes(data, media_type)
            self.assertFalse(result.accepted, (media_type, reason))
            self.assertIn(result.rejection_reason, REJECTION_REASONS)
            self.assertEqual(result.rejection_reason, reason, (media_type, len(data)))

        animated = make_png(
            4, 3, extra_chunks=(_png_chunk(b"acTL", struct.pack(">II", 1, 0)),)
        )
        result = verify_bytes(animated, "image/png")
        self.assertFalse(result.accepted)
        self.assertEqual(result.rejection_reason, "animated_image")

        # Structure-only fake files used by the earlier header gate must fail.
        fake_png = (
            PNG_SIGNATURE
            + _png_chunk(b"IHDR", struct.pack(">IIBBBBB", 4, 3, 8, 2, 0, 0, 0))
            + _png_chunk(b"IEND", b"")
        )
        self.assertEqual(verify_bytes(fake_png, "image/png").rejection_reason, "malformed_png")
        broken_crc = bytearray(png)
        broken_crc[29] ^= 0xFF
        self.assertEqual(verify_bytes(bytes(broken_crc), "image/png").rejection_reason, "invalid_png_crc")

    def test_full_decode_failure_and_decoder_bombs_are_bounded(self) -> None:
        # Valid PNG container/CRC/zlib size, but an invalid filter type is
        # only caught by the actual full pixel decode.
        bad_filter = make_png(4, 3, filter_byte=5)
        self.assertEqual(verify_bytes(bad_filter, "image/png").rejection_reason, "decode_failed")
        # Valid PNG structure whose compressed data expands past the declared
        # dimensions must be rejected before any decoder allocation.
        overrun = make_png(4, 3, raw_override=zlib.compress(b"A" * 100))
        self.assertEqual(verify_bytes(overrun, "image/png").rejection_reason, "malformed_png")
        bomb = make_bomb_png()
        started = time.monotonic()
        result = verify_bytes(bomb, "image/png")
        self.assertEqual(result.rejection_reason, "image_pixels_exceeded")
        self.assertLess(time.monotonic() - started, 2.0)
        jpeg_bomb = make_sof_jpeg(10000, 6000)
        self.assertEqual(
            verify_bytes(jpeg_bomb, "image/jpeg").rejection_reason,
            "image_pixels_exceeded",
        )
        small_limit = WorkerLimits(max_pixels=11)
        self.assertEqual(
            verify_bytes(make_png(4, 3), "image/png", limits=small_limit).rejection_reason,
            "image_pixels_exceeded",
        )
        zero_width = make_png(0, 3)
        self.assertEqual(verify_bytes(zero_width, "image/png").rejection_reason, "invalid_dimensions")

    def test_size_limits_declared_size_and_read_only_fd_contract(self) -> None:
        png = make_png(4, 3)
        path = self.write_temp(png)
        fd = self.open_readonly(path)
        self.assertTrue(verify_fd(fd, "image/png", declared_size=len(png)).accepted)
        self.assertEqual(
            verify_fd(fd, "image/png", declared_size=len(png) - 1).rejection_reason,
            "size_mismatch",
        )
        self.assertEqual(
            verify_fd(fd, "image/png", declared_size=len(png) + 1).rejection_reason,
            "size_mismatch",
        )
        small = WorkerLimits(max_bytes=64)
        self.assertEqual(
            verify_fd(fd, "image/png", declared_size=len(png), limits=small).rejection_reason,
            "image_size_exceeded",
        )
        # The worker itself catches an on-disk object larger than the limit
        # even when the declared size fits.
        self.assertEqual(
            verify_fd(fd, "image/png", declared_size=64, limits=small).rejection_reason,
            "image_size_exceeded",
        )
        writable_path = self.write_temp(png, "writable.bin")
        writable_fd = os.open(str(writable_path), os.O_RDWR)
        self.addCleanup(lambda: os.close(writable_fd))
        self.assertEqual(
            verify_fd(writable_fd, "image/png", declared_size=len(png)).rejection_reason,
            "source_read_only_required",
        )
        read_end, write_end = os.pipe()
        self.addCleanup(lambda: os.close(write_end))
        self.addCleanup(lambda: os.close(read_end))
        self.assertEqual(
            verify_fd(read_end, "image/png", declared_size=len(png)).rejection_reason,
            "source_not_regular",
        )
        self.assertEqual(verify_bytes(b"", "image/png").rejection_reason, "invalid_signature")

    def test_no_metadata_or_logging_leakage_from_worker(self) -> None:
        marker = b"SYNTHETIC-LOCATION-GPS-METADATA"
        jpeg = make_exif_jpeg(6, marker)
        path = self.write_temp(jpeg)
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
        result = verify_bytes(jpeg, "image/jpeg")
        self.assertTrue(result.accepted)
        self.assertEqual(result.orientation, 6)
        self.assertNotIn(marker.decode(), repr(result))
        fd = self.open_readonly(path)
        execution = run_worker(
            readonly_fd=fd,
            media_type="image/jpeg",
            declared_size=len(jpeg),
            limits=WorkerLimits(),
        )
        self.assertIsNone(execution.failure_reason, execution)
        self.assertNotIn(marker, execution.stdout)
        self.assertNotIn(b"Exif", execution.stdout)
        self.assertEqual(records, [])

    def test_protocol_strict_bounded_typed_output(self) -> None:
        accepted = json.dumps({
            "version": 1,
            "status": "accepted",
            "mediaType": "image/png",
            "width": 4,
            "height": 3,
            "orientation": 1,
            "bytes": 73,
        }, separators=(",", ":")).encode("ascii")
        result = decode_worker_output(
            accepted,
            expected_media_type="image/png",
            expected_size_bytes=73,
            max_pixels=50_000_000,
            max_output_bytes=1024,
        )
        self.assertTrue(result.accepted)
        self.assertEqual((result.width, result.height), (4, 3))
        rejected = b'{"version":1,"status":"rejected","reason":"decode_failed"}'
        result = decode_worker_output(
            rejected,
            expected_media_type="image/png",
            expected_size_bytes=73,
            max_pixels=50_000_000,
            max_output_bytes=1024,
        )
        self.assertFalse(result.accepted)
        self.assertEqual(result.rejection_reason, "decode_failed")

        bad_cases = [
            (b"", "worker_output_invalid", 1024),
            (b"{" + b" " * 100 + b"}", "worker_output_invalid", 1024),
            (b"x" * 40, "worker_output_too_large", 32),
            (b'{"version":1,"status":"rejected","reason":"decode_failed","extra":1}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"version":1,"status":"rejected","reason":"decode_failed"}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"status":"rejected","reason":"not_a_reason"}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"image/png","width":true,'
             b'"height":3,"orientation":1,"bytes":73}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"image/jpeg","width":4,'
             b'"height":3,"orientation":1,"bytes":73}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"image/png","width":50000,'
             b'"height":50000,"orientation":1,"bytes":73}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"image/png","width":4,'
             b'"height":3,"orientation":9,"bytes":73}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"image/png","width":4,'
             b'"height":3,"orientation":1,"bytes":74}', "worker_output_invalid", 1024),
            (b'{"version":NaN,"status":"rejected","reason":"decode_failed"}',
             "worker_output_invalid", 1024),
        ]
        for raw, reason, max_output in bad_cases:
            with self.assertRaises(WorkerProtocolError) as ctx:
                decode_worker_output(
                    raw,
                    expected_media_type="image/png",
                    expected_size_bytes=73,
                    max_pixels=50_000_000,
                    max_output_bytes=max_output,
                )
            self.assertEqual(ctx.exception.reason, reason, raw)

    def test_sandbox_and_dependency_missing_fails_closed_without_decode_or_spawn(self) -> None:
        tools = resolve_tools()
        self.assertIsNotNone(tools.bwrap)
        self.assertIsNotNone(tools.prlimit)
        self.assertIsNotNone(tools.magick)
        self.assertIsNotNone(tools.python)
        png = make_png(4, 3)
        for broken, reason in (
            (SandboxTools(bwrap=None, prlimit=tools.prlimit, magick=tools.magick, python=tools.python),
             "sandbox_unavailable"),
            (SandboxTools(bwrap=tools.bwrap, prlimit=None, magick=tools.magick, python=tools.python),
             "sandbox_unavailable"),
            (SandboxTools(bwrap=tools.bwrap, prlimit=tools.prlimit, magick=None, python=tools.python),
             "dependency_missing"),
            (SandboxTools(bwrap=tools.bwrap, prlimit=tools.prlimit, magick=tools.magick, python=None),
             "sandbox_unavailable"),
        ):
            with mock.patch.object(
                worker_sandbox.subprocess, "Popen",
                side_effect=AssertionError("Popen must not be called"),
            ) as popen:
                result = verify_bytes(png, "image/png", tools=broken)
            self.assertFalse(result.accepted)
            self.assertEqual(result.rejection_reason, reason)
            popen.assert_not_called()

    def test_sandbox_command_has_no_shell_filenames_or_media_markers(self) -> None:
        tools = resolve_tools()
        command = build_worker_command(
            tools,
            WorkerLimits(),
            media_type="image/png",
            declared_size=73,
        )
        self.assertIsInstance(command, list)
        self.assertTrue(all(isinstance(part, str) for part in command))
        joined = " ".join(command)
        self.assertIn("--unshare-all", command)
        self.assertIn("--clearenv", command)
        self.assertIn("/worker/entry.py", command)
        self.assertIn("--cap-drop", command)
        for sensitive in (
            "/tmp/", "SYNTHETIC", "input.bin", "photo.png", "source-path",
        ):
            self.assertNotIn(sensitive, joined)

    def test_engine_validator_interface_accepts_small_and_fails_closed_on_prefix(self) -> None:
        validator = OfflineImageValidator()
        for data, media_type, dims in (
            (make_png(4, 3), MediaType.IMAGE_PNG, (4, 3)),
            (VALID_JPEG, MediaType.IMAGE_JPEG, (4, 3)),
        ):
            context = ValidationContext(
                transfer_id="tr_worker_context_0001",
                media_type=media_type,
                size_bytes=len(data),
                sha256=hashlib.sha256(data).hexdigest(),
                read_prefix=make_prefix_reader(data),
            )
            evidence = validator.validate(context)
            self.assertTrue(evidence.accepted, evidence)
            self.assertEqual((evidence.width, evidence.height), dims)
            self.assertEqual(evidence.validator, "hub.transfers.worker.OfflineImageValidator")
        fake = b"<html>fake</html>"
        context = ValidationContext(
            transfer_id="tr_worker_context_0002",
            media_type=MediaType.IMAGE_PNG,
            size_bytes=len(fake),
            sha256=hashlib.sha256(fake).hexdigest(),
            read_prefix=make_prefix_reader(fake),
        )
        evidence = validator.validate(context)
        self.assertFalse(evidence.accepted)
        self.assertEqual(evidence.rejection_reason, "invalid_signature")
        # Simulate the current engine's 1 MiB read_prefix ceiling: fail closed,
        # never accept a partial decode.
        big = make_png(4, 3)
        context = ValidationContext(
            transfer_id="tr_worker_context_0003",
            media_type=MediaType.IMAGE_PNG,
            size_bytes=len(big) + MAX_HEADER_BYTES,
            sha256=hashlib.sha256(big).hexdigest(),
            read_prefix=lambda limit: big[:min(limit, MAX_HEADER_BYTES)],
        )
        evidence = validator.validate(context)
        self.assertFalse(evidence.accepted)
        self.assertEqual(evidence.rejection_reason, "source_truncated")
        # Unsupported video is honestly rejected by the image worker.
        mp4 = b"\x00\x00\x00\x18ftypisom" + b"\x00" * 16
        context = ValidationContext(
            transfer_id="tr_worker_context_0004",
            media_type=MediaType.VIDEO_MP4,
            size_bytes=len(mp4),
            sha256=hashlib.sha256(mp4).hexdigest(),
            read_prefix=make_prefix_reader(mp4),
        )
        evidence = validator.validate(context)
        self.assertFalse(evidence.accepted)
        self.assertEqual(evidence.rejection_reason, "unsupported_media_type")


class TransferWorkerIsolationProofTest(TransferWorkerMixin):
    def test_actual_linux_isolation_limits_and_no_network_proof(self) -> None:
        limits = WorkerLimits()
        probe = run_probe(limits=limits)
        self.assertEqual(probe["uid"], 65534)
        self.assertEqual(probe["gid"], 65534)
        self.assertEqual(probe["capEff"], "0000000000000000")
        self.assertEqual(probe["noNewPrivs"], "1")
        self.assertNotEqual(probe["pid"], os.getpid())
        self.assertTrue(probe["networkBlocked"])
        self.assertEqual(probe["networkErrno"], 101)  # ENETUNREACH
        self.assertTrue(probe["rootWriteBlocked"])
        self.assertTrue(probe["tmpWritable"])
        self.assertFalse(probe["homeVisible"])
        self.assertFalse(probe["etcVisible"])
        self.assertNotIn("home", probe["rootEntries"])
        self.assertNotIn("etc", probe["rootEntries"])
        self.assertLessEqual(
            set(probe["rootEntries"]),
            {"bin", "dev", "lib", "lib64", "proc", "tmp", "usr", "worker"},
        )
        self.assertEqual(probe["rlimits"]["cpu"], [limits.cpu_seconds, limits.cpu_seconds])
        self.assertEqual(probe["rlimits"]["as"], [limits.memory_bytes, limits.memory_bytes])
        self.assertEqual(probe["rlimits"]["nofile"], [limits.max_fds, limits.max_fds])
        self.assertEqual(
            probe["rlimits"]["fsize"],
            [limits.max_file_write_bytes, limits.max_file_write_bytes],
        )
        self.assertEqual(probe["rlimits"]["core"], [0, 0])
        for namespace in ("net", "user", "pid", "ipc", "uts", "cgroup"):
            try:
                host = os.readlink(f"/proc/self/ns/{namespace}")
            except OSError:
                continue
            host_inode = host.rsplit("[", 1)[-1].rstrip("]")
            self.assertNotEqual(probe["namespaces"].get(namespace), host_inode, namespace)
        # Actual synthetic valid/invalid media through the same sandbox.
        self.assertTrue(verify_bytes(make_png(4, 3), "image/png").accepted)
        self.assertTrue(verify_bytes(VALID_JPEG, "image/jpeg").accepted)
        self.assertEqual(
            verify_bytes(make_png(4, 3) + b"x", "image/png").rejection_reason,
            "trailing_data",
        )
        self.assertEqual(
            verify_bytes(VALID_JPEG[:-10], "image/jpeg").rejection_reason,
            "truncated_jpeg",
        )

    def test_bounded_parent_reader_enforces_output_cap_and_wall_timeout(self) -> None:
        too_large = worker_sandbox._run_bounded(
            [sys.executable, "-I", "-S", "-B", "-c",
             "import os; os.write(1,b'x'*500)"],
            stdin_fd=subprocess.DEVNULL,
            limits=WorkerLimits(),
            max_output_bytes=256,
        )
        self.assertEqual(too_large.failure_reason, "worker_output_too_large")
        started = time.monotonic()
        timed_out = worker_sandbox._run_bounded(
            [sys.executable, "-I", "-S", "-B", "-c",
             "import time; time.sleep(30)"],
            stdin_fd=subprocess.DEVNULL,
            limits=WorkerLimits(wall_timeout_seconds=1),
            max_output_bytes=1024,
        )
        self.assertEqual(timed_out.failure_reason, "worker_timeout")
        self.assertLess(time.monotonic() - started, 3.0)


class TransferWorkerEngineIntegrationTest(TransferWorkerMixin):
    def setUp(self) -> None:
        super().setUp()
        self.engine = TransferStorageEngine(
            Path(self.tmp.name) / "incoming-transfers",
            disk_free_bytes=lambda _path: 10**12,
            validator=OfflineImageValidator(),
        )
        self.addCleanup(lambda: self.engine.close() if not self.engine.closed else None)
        self.actor = ActorAuthorization(
            role=Role.ROOM_OWNER,
            room_id=ROOM,
            grant_id=GRANT,
            session_id=SESSION,
            permissions=frozenset({"transfer.create"}),
        )
        self.target = TargetDeviceBinding(device_id=DEVICE, room_id=ROOM)
        self.receiver = ReceiverAuthorization(device_id=DEVICE, room_id=ROOM)

    def _upload_and_complete(self, data: bytes, media_type: MediaType,
                             engine: TransferStorageEngine | None = None):
        eng = engine or self.engine
        kind = TransferKind.IMAGE
        created = eng.create_transfer(
            self.actor,
            self.target,
            CreateTransferRequest(
                kind=kind,
                media_type=media_type,
                size_bytes=len(data),
                sha256=hashlib.sha256(data).hexdigest(),
            ),
        )
        chunk_size = 1024 * 1024
        offset = 0
        while offset < len(data):
            chunk = data[offset:offset + chunk_size]
            end = offset + len(chunk) - 1
            eng.put_chunk(
                self.actor,
                created.transfer_id,
                f"bytes {offset}-{end}/{len(data)}",
                hashlib.sha256(chunk).hexdigest(),
                chunk,
            )
            offset += len(chunk)
        return eng.complete_transfer(
            self.actor,
            created.transfer_id,
            CompleteTransferRequest(
                sha256=hashlib.sha256(data).hexdigest(),
                size_bytes=len(data),
            ),
        )

    def test_engine_validator_accepts_valid_and_rejects_bad_media(self) -> None:
        png = make_png(4, 3)
        done = self._upload_and_complete(png, MediaType.IMAGE_PNG)
        self.assertEqual(done.state, TransferState.READY_FOR_TARGET)
        self.assertIsNotNone(done.receipt)
        self.assertEqual((done.receipt.media_type, done.receipt.size_bytes),
                         (MediaType.IMAGE_PNG, len(png)))
        with self.engine.open_content(self.receiver, done.transfer_id) as content:
            self.assertEqual(content.read(), png)
        self.engine.cancel_transfer(self.actor, done.transfer_id)

        jpeg = make_exif_jpeg(6)
        done = self._upload_and_complete(jpeg, MediaType.IMAGE_JPEG)
        self.assertEqual(done.state, TransferState.READY_FOR_TARGET)
        self.engine.cancel_transfer(self.actor, done.transfer_id)

        for data, media_type, reason in (
            (b"<html>fake</html>", MediaType.IMAGE_PNG, "invalid_signature"),
            (make_png(4, 3)[:-5], MediaType.IMAGE_PNG, "truncated_png"),
            (VALID_JPEG + b"TRAIL", MediaType.IMAGE_JPEG, "trailing_data"),
            (make_png(4, 3, extra_chunks=(
                _png_chunk(b"acTL", struct.pack(">II", 1, 0)),
            )), MediaType.IMAGE_PNG, "animated_image"),
            (make_bomb_png(), MediaType.IMAGE_PNG, "image_pixels_exceeded"),
            (make_png(4, 3, filter_byte=5), MediaType.IMAGE_PNG, "decode_failed"),
        ):
            rejected = self._upload_and_complete(data, media_type)
            self.assertEqual(rejected.state, TransferState.REJECTED, reason)
            self.assertEqual(rejected.rejection_reason, reason)
            self.assertIsNone(rejected.receipt)
            self.assertEqual(list(self.engine.temp_dir.iterdir()), [])

    def test_engine_prefix_limit_fails_closed_for_large_image(self) -> None:
        # Valid >1 MiB PNG; current ValidationContext.read_prefix clamps at
        # MAX_HEADER_BYTES, so the adapter must reject rather than accept a
        # partial decode.  Full 25 MiB support uses verify_fd + submit flow.
        text_chunk = _png_chunk(b"tEXt", b"Comment\x00" + b"x" * (MAX_HEADER_BYTES + 1024))
        big_png = make_png(4, 3, extra_chunks=(text_chunk,))
        self.assertGreater(len(big_png), MAX_HEADER_BYTES)
        done = self._upload_and_complete(big_png, MediaType.IMAGE_PNG)
        self.assertEqual(done.state, TransferState.REJECTED)
        self.assertEqual(done.rejection_reason, "source_truncated")
        self.assertIsNone(done.receipt)
        self.assertEqual(list(self.engine.temp_dir.iterdir()), [])

    def test_direct_readonly_fd_evidence_flow_for_large_image(self) -> None:
        engine = TransferStorageEngine(
            Path(self.tmp.name) / "direct-fd",
            disk_free_bytes=lambda _path: 10**12,
            validator=None,
        )
        self.addCleanup(lambda: engine.close() if not engine.closed else None)
        png = make_png(4, 3)
        created = engine.create_transfer(
            self.actor,
            self.target,
            CreateTransferRequest(
                kind=TransferKind.IMAGE,
                media_type=MediaType.IMAGE_PNG,
                size_bytes=len(png),
                sha256=hashlib.sha256(png).hexdigest(),
            ),
        )
        engine.put_chunk(
            self.actor,
            created.transfer_id,
            f"bytes 0-{len(png) - 1}/{len(png)}",
            hashlib.sha256(png).hexdigest(),
            png,
        )
        done = engine.complete_transfer(
            self.actor,
            created.transfer_id,
            CompleteTransferRequest(
                sha256=hashlib.sha256(png).hexdigest(),
                size_bytes=len(png),
            ),
        )
        self.assertEqual(done.state, TransferState.VERIFYING)
        stored = list(engine.temp_dir.iterdir())
        self.assertEqual(len(stored), 1)
        fd = self.open_readonly(stored[0])
        result = verify_fd(fd, MediaType.IMAGE_PNG, declared_size=len(png))
        self.assertTrue(result.accepted, result)
        evidence = make_validation_evidence(
            result,
            transfer_id=created.transfer_id,
            sha256=hashlib.sha256(png).hexdigest(),
            size_bytes=len(png),
            media_type=MediaType.IMAGE_PNG,
        )
        final = engine.submit_validation_result(evidence)
        self.assertEqual(final.state, TransferState.READY_FOR_TARGET)
        self.assertIsNotNone(final.receipt)
        with engine.open_content(self.receiver, created.transfer_id) as content:
            self.assertEqual(content.read(), png)


if __name__ == "__main__":
    unittest.main()
