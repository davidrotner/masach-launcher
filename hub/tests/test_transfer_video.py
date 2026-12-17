from __future__ import annotations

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
    VIDEO_MAX_BYTES,
    make_prefix_reader,
)
from hub.transfers.video import (
    OfflineVideoValidator,
    REJECTION_REASONS,
    VideoLimits,
    VideoProtocolError,
    VideoSandboxTools,
    VideoWorkerResult,
    build_video_worker_command,
    decode_video_output,
    make_validation_evidence,
    resolve_video_tools,
    run_video_probe,
    run_video_worker,
    verify_bytes,
    verify_fd,
    verify_source,
)
from hub.transfers.video import sandbox as video_sandbox

ROOM = "room_video_test_0001"
GRANT = "grant_video_test_0001"
SESSION = "session_video_test_0001"
DEVICE = "device_video_test_0001"


def _box(box_type: bytes, payload: bytes = b"") -> bytes:
    return struct.pack(">I4s", 8 + len(payload), box_type) + payload


def _sample_entry_start(data: bytes) -> int:
    stsd = data.find(b"stsd")
    if stsd < 0:
        raise AssertionError("missing stsd")
    return stsd + 12


def _run_ffmpeg(ffmpeg: str, arguments: list[str]) -> None:
    result = subprocess.run(
        [ffmpeg, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", *arguments],
        stdout=subprocess.DEVNULL,
        stderr=subprocess.PIPE,
        timeout=40,
        check=False,
    )
    if result.returncode != 0:
        raise AssertionError(
            f"ffmpeg fixture generation failed: {result.stderr[:300]!r}"
        )


def _make_clips(directory: Path) -> dict[str, bytes]:
    tools = resolve_video_tools()
    if not tools.ffmpeg:
        raise AssertionError("ffmpeg is required to build synthetic video fixtures")
    clips: dict[str, bytes] = {}
    destination = directory

    def encode(name: str, arguments: list[str]) -> bytes:
        path = destination / name
        _run_ffmpeg(tools.ffmpeg, [*arguments, str(path)])
        data = path.read_bytes()
        clips[name] = data
        return data

    def lavfi_input(spec: str) -> list[str]:
        return ["-f", "lavfi", "-i", spec]

    base_video = [
        "-c:v", "libx264", "-preset", "ultrafast", "-threads", "1",
        "-pix_fmt", "yuv420p", "-profile:v", "baseline",
    ]
    encode(
        "tiny_faststart.mp4",
        [
            *lavfi_input("testsrc=size=64x48:rate=10:duration=0.4"),
            *lavfi_input("sine=frequency=440:sample_rate=48000:duration=0.4"),
            *base_video,
            "-c:a", "aac", "-b:a", "32k", "-shortest",
            "-movflags", "+faststart",
        ],
    )
    encode(
        "moov_at_end.mp4",
        [
            *lavfi_input("testsrc2=size=64x48:rate=10:duration=0.4"),
            *lavfi_input("sine=frequency=440:sample_rate=48000:duration=0.4"),
            *base_video,
            "-c:a", "aac", "-b:a", "32k", "-shortest",
        ],
    )
    encode(
        "full_hd_30.mp4",
        [
            *lavfi_input("color=c=black:size=1920x1080:rate=30:duration=0.1"),
            *base_video,
            "-an",
        ],
    )
    encode(
        "portrait_1080.mp4",
        [
            *lavfi_input("color=c=black:size=1080x1920:rate=30:duration=0.1"),
            *base_video,
            "-an",
        ],
    )
    encode(
        "fps_31.mp4",
        [
            *lavfi_input("color=c=black:size=64x48:rate=31:duration=0.2"),
            *base_video,
            "-an",
        ],
    )
    encode(
        "two_audio.mp4",
        [
            *lavfi_input("testsrc=size=64x48:rate=10:duration=0.3"),
            *lavfi_input("sine=frequency=440:sample_rate=48000:duration=0.3"),
            *lavfi_input("sine=frequency=660:sample_rate=48000:duration=0.3"),
            *base_video,
            "-map", "0:v:0", "-map", "1:a:0", "-map", "2:a:0",
            "-c:a", "aac", "-b:a", "32k", "-shortest",
        ],
    )
    encode(
        "dimensions_1920x1200.mp4",
        [
            *lavfi_input("color=c=black:size=1920x1200:rate=10:duration=0.1"),
            *base_video,
            "-an",
        ],
    )
    encode(
        "codec_mpeg4.mp4",
        [
            *lavfi_input("testsrc=size=64x48:rate=10:duration=0.3"),
            "-c:v", "mpeg4", "-q:v", "5", "-threads", "1", "-an",
        ],
    )
    encode(
        "audio_mp3.mp4",
        [
            *lavfi_input("testsrc=size=64x48:rate=10:duration=0.3"),
            *lavfi_input("sine=frequency=440:sample_rate=48000:duration=0.3"),
            *base_video,
            "-c:a", "libmp3lame", "-b:a", "64k", "-shortest",
        ],
    )
    encode(
        "hdr_tags.mp4",
        [
            *lavfi_input("color=c=black:size=64x48:rate=10:duration=0.1"),
            *base_video,
            "-color_trc", "smpte2084",
            "-color_primaries", "bt2020",
            "-colorspace", "bt2020nc",
            "-x264-params", "colorprim=bt2020:transfer=smpte2084:colormatrix=bt2020nc",
            "-an",
        ],
    )
    encode(
        "metadata_marker.mp4",
        [
            *lavfi_input("testsrc=size=64x48:rate=10:duration=0.3"),
            *lavfi_input("sine=frequency=440:sample_rate=48000:duration=0.3"),
            *base_video,
            "-c:a", "aac", "-b:a", "32k", "-shortest",
            "-metadata", "title=SYNTHETIC-VIDEO-METADATA-MARKER",
        ],
    )
    return clips


class VideoFixturesMixin(unittest.TestCase):
    clips: dict[str, bytes] = {}

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()
        cls._fixture_tmp = tempfile.TemporaryDirectory(prefix="masach-video-fixtures-")
        cls.clips = _make_clips(Path(cls._fixture_tmp.name))

    @classmethod
    def tearDownClass(cls) -> None:
        cls._fixture_tmp.cleanup()
        super().tearDownClass()

    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory(prefix="masach-video-test-")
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


class VideoWorkerDecodeTest(VideoFixturesMixin):
    def test_valid_h264_aac_mp4_variants_and_1080p30_sdr(self) -> None:
        tiny = self.clips["tiny_faststart.mp4"]
        result = verify_bytes(tiny, MediaType.VIDEO_MP4)
        self.assertTrue(result.accepted, result)
        self.assertEqual((result.width, result.height), (64, 48))
        self.assertEqual(result.size_bytes, len(tiny))
        self.assertEqual(result.media_type, "video/mp4")
        self.assertEqual(result.validator, "hub.transfers.video.OfflineVideoValidator")

        # moov atom after mdat (non-faststart/iPhone-style) still validates via
        # bounded random-access reads and the read-only FD path.
        moov_end = self.clips["moov_at_end.mp4"]
        path = self.write_temp(moov_end)
        fd = self.open_readonly(path)
        result = verify_fd(fd, "video/mp4", declared_size=len(moov_end))
        self.assertTrue(result.accepted, result)
        self.assertEqual((result.width, result.height), (64, 48))

        full_hd = verify_bytes(self.clips["full_hd_30.mp4"], MediaType.VIDEO_MP4)
        self.assertTrue(full_hd.accepted, full_hd)
        self.assertEqual((full_hd.width, full_hd.height), (1920, 1080))

        portrait = verify_bytes(self.clips["portrait_1080.mp4"], MediaType.VIDEO_MP4)
        self.assertTrue(portrait.accepted, portrait)
        self.assertEqual((portrait.width, portrait.height), (1080, 1920))

        limits = VideoLimits()
        self.assertEqual(limits.max_bytes, VIDEO_MAX_BYTES)
        self.assertEqual(limits.max_bytes, 500 * 1024 * 1024)
        self.assertEqual((limits.max_long_side, limits.max_short_side), (1920, 1080))
        self.assertEqual(limits.max_fps, 30)

        small = VideoLimits(max_long_side=64, max_short_side=48, max_fps=10)
        self.assertTrue(
            verify_bytes(tiny, MediaType.VIDEO_MP4, limits=small).accepted
        )

    def test_size_declared_readonly_fd_contract_and_media_type(self) -> None:
        tiny = self.clips["tiny_faststart.mp4"]
        path = self.write_temp(tiny)
        fd = self.open_readonly(path)
        self.assertTrue(
            verify_fd(fd, "video/mp4", declared_size=len(tiny)).accepted
        )
        self.assertEqual(
            verify_fd(fd, "video/mp4", declared_size=len(tiny) - 1).rejection_reason,
            "size_mismatch",
        )
        self.assertEqual(
            verify_fd(fd, "video/mp4", declared_size=len(tiny) + 1).rejection_reason,
            "size_mismatch",
        )
        self.assertEqual(
            verify_fd(fd, "video/mp4", declared_size=0).rejection_reason,
            "size_mismatch",
        )
        small = VideoLimits(max_bytes=len(tiny) - 1)
        self.assertEqual(
            verify_fd(
                fd, "video/mp4", declared_size=len(tiny), limits=small
            ).rejection_reason,
            "video_size_exceeded",
        )
        # Worker also catches an on-disk object larger than max_bytes even when
        # the declared size itself fits within the configured limit.
        exact_limit = VideoLimits(max_bytes=64)
        self.assertEqual(
            verify_fd(
                fd, "video/mp4", declared_size=64, limits=exact_limit
            ).rejection_reason,
            "video_size_exceeded",
        )
        writable_path = self.write_temp(tiny, "writable.bin")
        writable_fd = os.open(str(writable_path), os.O_RDWR)
        self.addCleanup(lambda: os.close(writable_fd))
        self.assertEqual(
            verify_fd(
                writable_fd, "video/mp4", declared_size=len(tiny)
            ).rejection_reason,
            "source_read_only_required",
        )
        read_end, write_end = os.pipe()
        self.addCleanup(lambda: os.close(write_end))
        self.addCleanup(lambda: os.close(read_end))
        self.assertEqual(
            verify_fd(
                read_end, "video/mp4", declared_size=len(tiny)
            ).rejection_reason,
            "source_not_regular",
        )
        self.assertEqual(
            verify_bytes(tiny, "video/quicktime").rejection_reason,
            "unsupported_media_type",
        )
        self.assertEqual(
            verify_bytes(tiny, MediaType.IMAGE_PNG).rejection_reason,
            "unsupported_media_type",
        )
        self.assertEqual(
            verify_bytes(b"", MediaType.VIDEO_MP4).rejection_reason,
            "invalid_signature",
        )

    def test_rejects_unsupported_codecs_dimensions_fps_and_hdr(self) -> None:
        cases = [
            ("codec_mpeg4.mp4", "unsupported_video_codec"),
            ("audio_mp3.mp4", "unsupported_audio_codec"),
            ("dimensions_1920x1200.mp4", "video_dimensions_exceeded"),
            ("fps_31.mp4", "frame_rate_exceeded"),
            ("hdr_tags.mp4", "hdr_not_allowed"),
            ("two_audio.mp4", "unexpected_stream"),
        ]
        for name, expected in cases:
            result = verify_bytes(self.clips[name], MediaType.VIDEO_MP4)
            self.assertFalse(result.accepted, name)
            self.assertEqual(result.rejection_reason, expected, name)
            self.assertIn(result.rejection_reason, REJECTION_REASONS)
        tiny = self.clips["tiny_faststart.mp4"]
        self.assertEqual(
            verify_bytes(
                tiny,
                MediaType.VIDEO_MP4,
                limits=VideoLimits(max_fps=9),
            ).rejection_reason,
            "frame_rate_exceeded",
        )
        self.assertEqual(
            verify_bytes(
                tiny,
                MediaType.VIDEO_MP4,
                limits=VideoLimits(max_short_side=47),
            ).rejection_reason,
            "video_dimensions_exceeded",
        )

    def test_rejects_containers_references_drm_playlist_and_corruption(self) -> None:
        base = self.clips["tiny_faststart.mp4"]
        ftyp_size = struct.unpack(">I", base[:4])[0]
        sample_entry = _sample_entry_start(base)
        self.assertEqual(base[sample_entry + 4:sample_entry + 8], b"avc1")
        encrypted = (
            base[:sample_entry + 4] + b"encv" + base[sample_entry + 8:]
        )
        url_index = base.find(b"url ")
        self.assertGreater(url_index, 0)
        external = bytearray(base)
        external[url_index + 7] = 0
        corrupted = bytearray(base)
        mdat_payload = base.find(b"mdat") + 4
        for index in range(mdat_payload, min(mdat_payload + 32, len(corrupted))):
            corrupted[index] ^= 0xFF
        cases = [
            (b"<!doctype html><html>fake</html>", "unsupported_container"),
            (b"#EXTM3U\n#EXT-X-VERSION:3\n", "playlist_not_allowed"),
            (b"<MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"></MPD>", "playlist_not_allowed"),
            (b"PK\x03\x04" + b"\x00" * 32, "invalid_signature"),
            (_box(b"ftyp", b"heic\x00\x00\x00\x00mif1heic") + b"\x00" * 16,
             "unsupported_container"),
            (base[:8] + b"qt  " + base[12:], "unsupported_container"),
            (base + b"TRAIL", "trailing_data"),
            (base[:-20], "truncated_mp4"),
            (base[:ftyp_size] + _box(b"pssh", b"\x00" * 20) + base[ftyp_size:],
             "drm_not_allowed"),
            (encrypted, "drm_not_allowed"),
            (bytes(external), "external_reference"),
            (base[:ftyp_size] + _box(b"moof", b"\x00" * 16) + base[ftyp_size:],
             "fragmented_mp4_unsupported"),
            (bytes(corrupted), "decode_failed"),
        ]
        for data, expected in cases:
            result = verify_bytes(data, MediaType.VIDEO_MP4)
            self.assertFalse(result.accepted, expected)
            self.assertEqual(result.rejection_reason, expected)
            self.assertIn(result.rejection_reason, REJECTION_REASONS)

    def test_no_metadata_or_logging_leakage_from_worker(self) -> None:
        marker = "SYNTHETIC-VIDEO-METADATA-MARKER"
        data = self.clips["metadata_marker.mp4"]
        self.assertIn(marker.encode(), data)
        path = self.write_temp(data)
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
        result = verify_bytes(data, MediaType.VIDEO_MP4)
        self.assertTrue(result.accepted, result)
        self.assertNotIn(marker, repr(result))
        fd = self.open_readonly(path)
        execution = run_video_worker(
            readonly_fd=fd,
            media_type="video/mp4",
            declared_size=len(data),
            limits=VideoLimits(),
        )
        self.assertIsNone(execution.failure_reason, execution)
        self.assertNotIn(marker.encode(), execution.stdout)
        self.assertIn(b'"status":"accepted"', execution.stdout)
        self.assertEqual(records, [])

    def test_protocol_strict_bounded_typed_output(self) -> None:
        accepted = json.dumps({
            "version": 1,
            "status": "accepted",
            "mediaType": "video/mp4",
            "width": 64,
            "height": 48,
            "bytes": 5400,
        }, separators=(",", ":")).encode("ascii")
        result = decode_video_output(
            accepted,
            expected_media_type="video/mp4",
            expected_size_bytes=5400,
        )
        self.assertTrue(result.accepted)
        self.assertEqual((result.width, result.height), (64, 48))
        rejected = b'{"version":1,"status":"rejected","reason":"decode_failed"}'
        result = decode_video_output(
            rejected,
            expected_media_type="video/mp4",
            expected_size_bytes=5400,
        )
        self.assertFalse(result.accepted)
        self.assertEqual(result.rejection_reason, "decode_failed")
        bad_cases = [
            (b"", "worker_output_invalid", 1024),
            (b"{" + b" " * 40 + b"}", "worker_output_invalid", 1024),
            (b"x" * 40, "worker_output_too_large", 32),
            (b'{"version":1,"status":"rejected","reason":"decode_failed","extra":1}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"version":1,"status":"rejected","reason":"decode_failed"}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"status":"rejected","reason":"not_a_reason"}',
             "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"video/mp4","width":true,'
             b'"height":48,"bytes":5400}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"video/quicktime",'
             b'"width":64,"height":48,"bytes":5400}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"video/mp4","width":3840,'
             b'"height":2160,"bytes":5400}', "worker_output_invalid", 1024),
            (b'{"version":1,"status":"accepted","mediaType":"video/mp4","width":64,'
             b'"height":48,"bytes":5399}', "worker_output_invalid", 1024),
            (b'{"version":NaN,"status":"rejected","reason":"decode_failed"}',
             "worker_output_invalid", 1024),
        ]
        for raw, reason, max_output in bad_cases:
            with self.assertRaises(VideoProtocolError) as ctx:
                decode_video_output(
                    raw,
                    expected_media_type="video/mp4",
                    expected_size_bytes=5400,
                    max_output_bytes=max_output,
                )
            self.assertEqual(ctx.exception.reason, reason, raw)
        data = self.clips["tiny_faststart.mp4"]
        refused = VideoWorkerResult.rejected("not_a_known_reason")
        evidence = make_validation_evidence(
            refused,
            transfer_id="tr_video_evidence_0001",
            sha256=hashlib.sha256(data).hexdigest(),
            size_bytes=len(data),
            media_type=MediaType.VIDEO_MP4,
        )
        self.assertFalse(evidence.accepted)
        self.assertEqual(evidence.rejection_reason, "worker_exception")

    def test_missing_tools_fail_closed_without_popen_or_fallback(self) -> None:
        tools = resolve_video_tools()
        self.assertIsNotNone(tools.bwrap)
        self.assertIsNotNone(tools.prlimit)
        self.assertIsNotNone(tools.python)
        self.assertIsNotNone(tools.ffmpeg)
        self.assertIsNotNone(tools.ffprobe)
        tiny = self.clips["tiny_faststart.mp4"]
        for broken, reason in (
            (VideoSandboxTools(None, tools.prlimit, tools.python, tools.ffmpeg, tools.ffprobe),
             "sandbox_unavailable"),
            (VideoSandboxTools(tools.bwrap, None, tools.python, tools.ffmpeg, tools.ffprobe),
             "sandbox_unavailable"),
            (VideoSandboxTools(tools.bwrap, tools.prlimit, None, tools.ffmpeg, tools.ffprobe),
             "sandbox_unavailable"),
            (VideoSandboxTools(tools.bwrap, tools.prlimit, tools.python, None, tools.ffprobe),
             "dependency_missing"),
            (VideoSandboxTools(tools.bwrap, tools.prlimit, tools.python, tools.ffmpeg, None),
             "dependency_missing"),
        ):
            with mock.patch.object(
                video_sandbox.subprocess,
                "Popen",
                side_effect=AssertionError("Popen must not be called"),
            ) as popen:
                result = verify_bytes(tiny, MediaType.VIDEO_MP4, tools=broken)
            self.assertFalse(result.accepted)
            self.assertEqual(result.rejection_reason, reason)
            popen.assert_not_called()

    def test_sandbox_command_has_no_shell_source_path_or_media_markers(self) -> None:
        tools = resolve_video_tools()
        command = build_video_worker_command(
            tools,
            VideoLimits(),
            media_type="video/mp4",
            declared_size=5400,
        )
        self.assertIsInstance(command, list)
        self.assertTrue(all(isinstance(part, str) for part in command))
        joined = " ".join(command)
        for expected in (
            "--unshare-all", "--unshare-user", "--disable-userns",
            "--new-session", "--die-with-parent", "--clearenv",
            "--cap-drop", "--uid", "65534", "--gid", "65534",
            "/worker/worker_entry.py", "--media-type", "video/mp4",
            "--ffmpeg", "--ffprobe",
        ):
            self.assertIn(expected, command)
        for sensitive in (
            "SYNTHETIC", "input.bin", "video.mp4", "metadata_marker",
            "/tmp/opencode",
        ):
            self.assertNotIn(sensitive, joined)


class VideoWorkerIsolationProofTest(VideoFixturesMixin):
    def test_actual_linux_isolation_limits_and_no_network_proof(self) -> None:
        limits = VideoLimits()
        probe = run_video_probe(limits=limits)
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
        self.assertEqual(probe["etcEntries"], ["alternatives"])
        self.assertNotIn("home", probe["rootEntries"])
        self.assertLessEqual(
            set(probe["rootEntries"]),
            {"bin", "dev", "etc", "lib", "lib64", "proc", "tmp", "usr", "worker"},
        )
        self.assertEqual(
            probe["rlimits"]["cpu"], [limits.cpu_seconds, limits.cpu_seconds]
        )
        self.assertEqual(
            probe["rlimits"]["as"], [limits.memory_bytes, limits.memory_bytes]
        )
        self.assertEqual(
            probe["rlimits"]["nofile"], [limits.max_fds, limits.max_fds]
        )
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
        self.assertTrue(
            verify_bytes(self.clips["tiny_faststart.mp4"], MediaType.VIDEO_MP4).accepted
        )
        self.assertEqual(
            verify_bytes(
                self.clips["tiny_faststart.mp4"] + b"x", MediaType.VIDEO_MP4
            ).rejection_reason,
            "trailing_data",
        )

    def test_bounded_parent_reader_enforces_output_cap_and_wall_timeout(self) -> None:
        too_large = video_sandbox._run_bounded(
            [sys.executable, "-I", "-S", "-B", "-c",
             "import os; os.write(1,b'x'*500)"],
            stdin_fd=subprocess.DEVNULL,
            limits=VideoLimits(),
            max_output_bytes=256,
        )
        self.assertEqual(too_large.failure_reason, "worker_output_too_large")
        started = time.monotonic()
        timed_out = video_sandbox._run_bounded(
            [sys.executable, "-I", "-S", "-B", "-c",
             "import time; time.sleep(30)"],
            stdin_fd=subprocess.DEVNULL,
            limits=VideoLimits(wall_timeout_seconds=1),
            max_output_bytes=1024,
        )
        self.assertEqual(timed_out.failure_reason, "worker_timeout")
        self.assertLess(time.monotonic() - started, 3.0)


class VideoEngineIntegrationTest(VideoFixturesMixin):
    def setUp(self) -> None:
        super().setUp()
        self.engine = TransferStorageEngine(
            Path(self.tmp.name) / "incoming-transfers",
            disk_free_bytes=lambda _path: 10**12,
            validator=OfflineVideoValidator(),
        )
        self.addCleanup(
            lambda: self.engine.close() if not self.engine.closed else None
        )
        self.actor = ActorAuthorization(
            role=Role.ROOM_OWNER,
            room_id=ROOM,
            grant_id=GRANT,
            session_id=SESSION,
            permissions=frozenset({"transfer.create"}),
        )
        self.target = TargetDeviceBinding(device_id=DEVICE, room_id=ROOM)
        self.receiver = ReceiverAuthorization(device_id=DEVICE, room_id=ROOM)

    def _upload_and_complete(
        self,
        data: bytes,
        media_type: MediaType,
        engine: TransferStorageEngine | None = None,
    ):
        eng = engine or self.engine
        created = eng.create_transfer(
            self.actor,
            self.target,
            CreateTransferRequest(
                kind=TransferKind.VIDEO,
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
        return created, eng.complete_transfer(
            self.actor,
            created.transfer_id,
            CompleteTransferRequest(
                sha256=hashlib.sha256(data).hexdigest(),
                size_bytes=len(data),
            ),
        )

    def test_engine_video_validator_accepts_valid_and_rejects_bad_media(self) -> None:
        tiny = self.clips["tiny_faststart.mp4"]
        _created, done = self._upload_and_complete(tiny, MediaType.VIDEO_MP4)
        self.assertEqual(done.state, TransferState.READY_FOR_TARGET)
        self.assertIsNotNone(done.receipt)
        self.assertEqual(
            (done.receipt.media_type, done.receipt.size_bytes),
            (MediaType.VIDEO_MP4, len(tiny)),
        )
        with self.engine.open_content(self.receiver, done.transfer_id) as content:
            self.assertEqual(content.read(), tiny)
        self.engine.cancel_transfer(self.actor, done.transfer_id)

        for name, reason in (
            ("fps_31.mp4", "frame_rate_exceeded"),
            ("codec_mpeg4.mp4", "unsupported_video_codec"),
            ("audio_mp3.mp4", "unsupported_audio_codec"),
        ):
            _created, rejected = self._upload_and_complete(
                self.clips[name], MediaType.VIDEO_MP4
            )
            self.assertEqual(rejected.state, TransferState.REJECTED, name)
            self.assertEqual(rejected.rejection_reason, reason, name)
            self.assertIsNone(rejected.receipt)
            self.assertEqual(list(self.engine.temp_dir.iterdir()), [])

        # The video validator intentionally fails closed for image media;
        # images are owned by the existing OfflineImageValidator worker.
        png_context = ValidationContext(
            transfer_id="tr_video_image_0001",
            media_type=MediaType.IMAGE_PNG,
            size_bytes=68,
            sha256=hashlib.sha256(b"not-an-image").hexdigest(),
            read_prefix=make_prefix_reader(b"not-an-image"),
        )
        evidence = OfflineVideoValidator().validate(png_context)
        self.assertFalse(evidence.accepted)
        self.assertEqual(evidence.rejection_reason, "unsupported_media_type")

    def test_prefix_limit_fails_closed_and_direct_verification_fd_flow(self) -> None:
        tiny = self.clips["tiny_faststart.mp4"]
        free_payload = b"\x00" * (MAX_HEADER_BYTES + 1024)
        big = tiny + _box(b"free", free_payload)
        self.assertGreater(len(big), MAX_HEADER_BYTES)
        self.assertTrue(verify_bytes(big, MediaType.VIDEO_MP4).accepted)

        _created, done = self._upload_and_complete(big, MediaType.VIDEO_MP4)
        self.assertEqual(done.state, TransferState.REJECTED)
        self.assertEqual(done.rejection_reason, "source_truncated")
        self.assertIsNone(done.receipt)
        self.assertEqual(list(self.engine.temp_dir.iterdir()), [])

        engine = TransferStorageEngine(
            Path(self.tmp.name) / "direct-fd",
            disk_free_bytes=lambda _path: 10**12,
            validator=None,
        )
        self.addCleanup(lambda: engine.close() if not engine.closed else None)
        created, done = self._upload_and_complete(
            big, MediaType.VIDEO_MP4, engine=engine
        )
        self.assertEqual(done.state, TransferState.VERIFYING)
        stored = list(engine.temp_dir.iterdir())
        self.assertEqual(len(stored), 1)
        with engine.open_verification_source(self.actor, created.transfer_id) as source:
            result = verify_source(source)
            self.assertTrue(result.accepted, result)
            evidence = make_validation_evidence(
                result,
                transfer_id=created.transfer_id,
                sha256=source.sha256,
                size_bytes=source.size_bytes,
                media_type=source.media_type,
            )
        final = engine.submit_validation_result(evidence)
        self.assertEqual(final.state, TransferState.READY_FOR_TARGET)
        self.assertIsNotNone(final.receipt)
        with engine.open_content(self.receiver, created.transfer_id) as content:
            self.assertEqual(content.read(), big)
        engine.cancel_transfer(self.actor, created.transfer_id)

        # Rejected direct-FD evidence also deletes the verifying temp object.
        created_bad, done_bad = self._upload_and_complete(
            self.clips["fps_31.mp4"], MediaType.VIDEO_MP4, engine=engine
        )
        self.assertEqual(done_bad.state, TransferState.VERIFYING)
        with engine.open_verification_source(
            self.actor, created_bad.transfer_id
        ) as source:
            bad_result = verify_fd(
                source.fd,
                source.media_type,
                declared_size=source.size_bytes,
            )
            self.assertFalse(bad_result.accepted)
            self.assertEqual(bad_result.rejection_reason, "frame_rate_exceeded")
            bad_evidence = make_validation_evidence(
                bad_result,
                transfer_id=created_bad.transfer_id,
                sha256=source.sha256,
                size_bytes=source.size_bytes,
                media_type=source.media_type,
            )
        rejected = engine.submit_validation_result(bad_evidence)
        self.assertEqual(rejected.state, TransferState.REJECTED)
        self.assertEqual(rejected.rejection_reason, "frame_rate_exceeded")
        self.assertEqual(list(engine.temp_dir.iterdir()), [])


if __name__ == "__main__":
    unittest.main()
