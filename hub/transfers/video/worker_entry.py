"""Sandboxed offline MP4/H.264/AAC verification entrypoint.

Executed alone inside the Linux sandbox as an unprivileged UID.  The uploaded
object is received only as a read-only stdin file descriptor.  This script:
  1. verifies the exact file size against the declared size and SPEC limit;
  2. parses the ISO-BMFF/MP4 box structure with bounded random-access reads
     (no full-file load into RAM), rejecting unexpected streams, external
     data references, DRM/encryption boxes, fragmented/streaming containers and
     non-MP4/playlist/MOV/HEIC/AVIF inputs;
  3. runs the local vetted ffprobe/ffmpeg binaries inside the same sandbox
     to verify H.264 video, optional AAC audio, 1080p30 SDR, and a bounded full
     decode to the null muxer with single-thread limits;
  4. writes one small typed JSON object to stdout.  Metadata tags, media
     bytes and decoder stderr are never emitted.
"""

import json
import os
import posixpath
import selectors
import signal
import stat
import subprocess
import sys
import time

PROTOCOL_VERSION = 1
MAX_OUTPUT_BYTES = 1024
MAX_FFPROBE_OUTPUT_BYTES = 65_536
READ_BLOCK = 65_536

ALLOWED_BRANDS = frozenset({
    b"isom", b"iso2", b"iso3", b"iso4", b"iso5", b"iso6", b"iso7",
    b"iso8", b"iso9", b"mp41", b"mp42", b"mp71", b"avc1", b"avc3",
    b"M4V ", b"maxi",
})
PLAYLIST_BRANDS = frozenset({b"dash", b"msdh", b"msix"})
UNSAFE_BRANDS = frozenset({
    b"qt  ", b"mqt ", b"heic", b"heix", b"heim", b"heis", b"hevc",
    b"hevx", b"mif1", b"msf1", b"avif", b"avis", b"M4A ", b"M4B ",
    b"M4P ", b"3gp4", b"3gp5", b"3gp6", b"3g2a", b"f4v ", b"isml",
})
TOP_LEVEL_TYPES = frozenset({
    b"ftyp", b"moov", b"mdat", b"free", b"skip", b"wide",
})
FRAGMENTED_TYPES = frozenset({
    b"moof", b"mvex", b"sidx", b"styp", b"mfra", b"tfhd", b"tfdt",
    b"trun", b"trex", b"mehd", b"mfhd", b"pdin",
})
DRM_TYPES = frozenset({
    b"pssh", b"sinf", b"schm", b"schi", b"tenc", b"encv", b"enca",
    b"senc", b"saiz", b"saio", b"frma", b"priv", b"sign", b"cenc",
    b"seig", b"piff", b"drm ", b"hdcp", b"adkm", b"ahdr",
})
HDR_BOX_TYPES = frozenset({b"mdcv", b"clli"})
VIDEO_SAMPLE_ENTRIES = frozenset({b"avc1", b"avc3"})
AUDIO_SAMPLE_ENTRIES = frozenset({b"mp4a"})
VIDEO_CHILD_TYPES = frozenset({
    b"avcC", b"pasp", b"colr", b"btrt", b"clap", b"fiel", b"gama",
    b"free", b"skip",
})
AUDIO_CHILD_TYPES = frozenset({b"esds", b"btrt", b"free", b"skip"})
ALLOWED_VIDEO_PROFILES = frozenset({
    "Constrained Baseline", "Baseline", "Main", "High", "Extended",
})
HDR_TRANSFERS = frozenset({
    "smpte2084", "arib-std-b67", "smpte428", "smpte428_1",
})
HDR_COLOR_PRIMARIES = frozenset({"bt2020"})
HDR_COLOR_SPACES = frozenset({"bt2020nc", "bt2020c"})


class _Reject(Exception):
    def __init__(self, reason):
        self.reason = reason
        super().__init__(reason)


def _emit(payload):
    encoded = json.dumps(
        payload, separators=(",", ":"), ensure_ascii=True
    ).encode("ascii")
    if len(encoded) > MAX_OUTPUT_BYTES:
        encoded = json.dumps(
            {
                "version": PROTOCOL_VERSION,
                "status": "rejected",
                "reason": "worker_output_too_large",
            },
            separators=(",", ":"),
        ).encode("ascii")
    os.write(1, encoded)


def _reject(reason):
    _emit({"version": PROTOCOL_VERSION, "status": "rejected", "reason": reason})
    return 0


def _parse_args(argv):
    expected = (
        "--media-type",
        "--declared-size",
        "--max-bytes",
        "--max-long-side",
        "--max-short-side",
        "--max-fps",
        "--max-moov-bytes",
        "--ffmpeg",
        "--ffprobe",
        "--cpu-seconds",
        "--decode-timeout",
    )
    values = {}
    index = 0
    while index < len(argv):
        key = argv[index]
        if key not in expected or key in values or index + 1 >= len(argv):
            raise ValueError("invalid arguments")
        values[key] = argv[index + 1]
        index += 2
    if set(values) != set(expected):
        raise ValueError("missing arguments")
    media_type = values["--media-type"]
    if media_type != "video/mp4":
        raise _Reject("unsupported_media_type")

    def positive(name, high=1_000_000_000):
        raw = values[name]
        if not isinstance(raw, str) or not raw.isdigit() or len(raw) > 12:
            raise ValueError("invalid number")
        number = int(raw)
        if number < 1 or number > high:
            raise ValueError("number out of range")
        return number

    def tool_path(name):
        raw = values[name]
        if (
            not isinstance(raw, str)
            or not (raw.startswith("/usr/") or raw.startswith("/bin/"))
            or "\x00" in raw
            or posixpath.normpath(raw) != raw
        ):
            raise ValueError("invalid tool path")
        return raw

    return {
        "media_type": media_type,
        "declared_size": positive("--declared-size", 2_147_483_647),
        "max_bytes": positive("--max-bytes", 2_147_483_647),
        "max_long_side": positive("--max-long-side", 7680),
        "max_short_side": positive("--max-short-side", 4320),
        "max_fps": positive("--max-fps", 120),
        "max_moov_bytes": positive("--max-moov-bytes", 64 * 1024 * 1024),
        "ffmpeg": tool_path("--ffmpeg"),
        "ffprobe": tool_path("--ffprobe"),
        "cpu_seconds": positive("--cpu-seconds", 120),
        "decode_timeout": positive("--decode-timeout", 180),
    }


def _pread(fd, offset, length):
    chunks = []
    remaining = length
    position = offset
    while remaining > 0:
        try:
            chunk = os.pread(fd, remaining, position)
        except OSError:
            raise _Reject("source_unreadable")
        if not chunk:
            break
        chunks.append(chunk)
        remaining -= len(chunk)
        position += len(chunk)
    return b"".join(chunks)


def _read_exact(fd, offset, length):
    data = _pread(fd, offset, length)
    if len(data) != length:
        raise _Reject("truncated_mp4")
    return data


def _check_type(typ):
    if typ in DRM_TYPES:
        raise _Reject("drm_not_allowed")
    if typ in FRAGMENTED_TYPES:
        raise _Reject("fragmented_mp4_unsupported")


def _box_header(data, pos, end):
    if end - pos < 8:
        raise _Reject("malformed_mp4")
    size32 = int.from_bytes(data[pos:pos + 4], "big")
    typ = data[pos + 4:pos + 8]
    header = 8
    if size32 == 1:
        if end - pos < 16:
            raise _Reject("malformed_mp4")
        size = int.from_bytes(data[pos + 8:pos + 16], "big")
        header = 16
    elif size32 == 0:
        raise _Reject("malformed_mp4")
    else:
        size = size32
    if size < header or pos + size > end:
        raise _Reject("malformed_mp4")
    return size, typ, header


def _iter_boxes(data, start, end):
    pos = start
    count = 0
    while pos < end:
        count += 1
        if count > 100_000:
            raise _Reject("malformed_mp4")
        size, typ, header = _box_header(data, pos, end)
        _check_type(typ)
        yield typ, pos, pos + size, pos + header, pos + size
        pos += size
    if pos != end:
        raise _Reject("malformed_mp4")


def _iter_top_boxes(fd, file_size):
    offset = 0
    count = 0
    while offset < file_size:
        count += 1
        if count > 4096:
            raise _Reject("malformed_mp4")
        remaining = file_size - offset
        if remaining < 8:
            raise _Reject("trailing_data")
        header = _read_exact(fd, offset, min(16, remaining))
        size32 = int.from_bytes(header[0:4], "big")
        typ = header[4:8]
        box_header = 8
        if size32 == 1:
            if len(header) < 16:
                raise _Reject("truncated_mp4")
            size = int.from_bytes(header[8:16], "big")
            box_header = 16
        elif size32 == 0:
            size = remaining
        else:
            size = size32
        if size < box_header:
            raise _Reject("malformed_mp4")
        if offset + size > file_size:
            raise _Reject("truncated_mp4")
        yield typ, offset, offset + size, offset + box_header, offset + size
        offset += size
    if offset != file_size:
        raise _Reject("trailing_data")


def _read_small_box(fd, payload_start, payload_end, limit=4096):
    length = payload_end - payload_start
    if length < 0 or length > limit:
        raise _Reject("malformed_mp4")
    return _read_exact(fd, payload_start, length)


def _parse_ftyp(payload):
    if len(payload) < 8 or (len(payload) - 8) % 4 != 0:
        raise _Reject("malformed_mp4")
    major = payload[0:4]
    if major in PLAYLIST_BRANDS:
        raise _Reject("playlist_not_allowed")
    if major in UNSAFE_BRANDS or major not in ALLOWED_BRANDS:
        raise _Reject("unsupported_container")
    compatible = [
        payload[index:index + 4]
        for index in range(8, len(payload), 4)
    ]
    if not compatible:
        raise _Reject("malformed_mp4")
    for brand in compatible:
        if brand in PLAYLIST_BRANDS:
            raise _Reject("playlist_not_allowed")
        if brand in UNSAFE_BRANDS or brand not in ALLOWED_BRANDS:
            raise _Reject("unsupported_container")
    return major, compatible


def _parse_mvhd(data, payload_start, payload_end):
    payload = data[payload_start:payload_end]
    if len(payload) < 4:
        raise _Reject("malformed_mp4")
    version = payload[0]
    if version == 0:
        if len(payload) < 20:
            raise _Reject("malformed_mp4")
        timescale = int.from_bytes(payload[12:16], "big")
        duration = int.from_bytes(payload[16:20], "big")
    elif version == 1:
        if len(payload) < 32:
            raise _Reject("malformed_mp4")
        timescale = int.from_bytes(payload[20:24], "big")
        duration = int.from_bytes(payload[24:32], "big")
    else:
        raise _Reject("malformed_mp4")
    if timescale <= 0 or duration <= 0:
        raise _Reject("malformed_mp4")


def _parse_mdhd(data, payload_start, payload_end):
    _parse_mvhd(data, payload_start, payload_end)


def _parse_hdlr(data, payload_start, payload_end):
    payload = data[payload_start:payload_end]
    if len(payload) < 12:
        raise _Reject("malformed_mp4")
    handler = payload[8:12]
    if handler not in (b"vide", b"soun"):
        raise _Reject("unexpected_stream")
    return "video" if handler == b"vide" else "audio"


def _parse_dref(data, payload_start, payload_end):
    if payload_end - payload_start < 12:
        raise _Reject("malformed_mp4")
    header = data[payload_start:payload_start + 8]
    if header[0] != 0:
        raise _Reject("malformed_mp4")
    entry_count = int.from_bytes(header[4:8], "big")
    if entry_count != 1:
        raise _Reject("external_reference")
    entries = list(_iter_boxes(data, payload_start + 8, payload_end))
    if len(entries) != 1:
        raise _Reject("external_reference")
    typ, box_start, box_end, p_start, p_end = entries[0]
    if typ != b"url ":
        raise _Reject("external_reference")
    payload = data[p_start:p_end]
    if len(payload) != 4 or payload[0] != 0:
        raise _Reject("external_reference")
    flags = int.from_bytes(payload[1:4], "big")
    if flags != 1:  # self-contained, no external location string
        raise _Reject("external_reference")


def _parse_dinf(data, start, end):
    saw_dref = 0
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ == b"dref":
            saw_dref += 1
            _parse_dref(data, p_start, p_end)
        elif typ in (b"free", b"skip"):
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_dref != 1:
        raise _Reject("malformed_mp4")


def _parse_colr(data, payload_start, payload_end):
    payload = data[payload_start:payload_end]
    if len(payload) < 10:
        raise _Reject("malformed_mp4")
    colour_type = payload[0:4]
    if colour_type not in (b"nclx", b"nclc"):
        return
    primaries = int.from_bytes(payload[4:6], "big")
    transfer = int.from_bytes(payload[6:8], "big")
    if transfer in (16, 17, 18):  # PQ, SMPTE 428, HLG
        raise _Reject("hdr_not_allowed")
    if primaries == 9:  # BT.2020
        raise _Reject("hdr_not_allowed")


def _parse_avcc(payload):
    if len(payload) < 7 or payload[0] != 1:
        raise _Reject("malformed_mp4")
    profile_idc = payload[1]
    if profile_idc not in (66, 77, 88, 100):
        raise _Reject("unsupported_video_profile")
    if (payload[4] & 0x03) != 3:
        raise _Reject("malformed_mp4")
    num_sps = payload[5] & 0x1F
    if num_sps < 1:
        raise _Reject("malformed_mp4")
    offset = 6
    for _ in range(num_sps):
        if offset + 2 > len(payload):
            raise _Reject("malformed_mp4")
        length = int.from_bytes(payload[offset:offset + 2], "big")
        offset += 2
        if length < 1 or offset + length > len(payload):
            raise _Reject("malformed_mp4")
        offset += length
    if offset >= len(payload):
        raise _Reject("malformed_mp4")
    num_pps = payload[offset]
    offset += 1
    if num_pps < 1:
        raise _Reject("malformed_mp4")
    for _ in range(num_pps):
        if offset + 2 > len(payload):
            raise _Reject("malformed_mp4")
        length = int.from_bytes(payload[offset:offset + 2], "big")
        offset += 2
        if length < 1 or offset + length > len(payload):
            raise _Reject("malformed_mp4")
        offset += length


def _parse_video_sample_entry(data, box_start, box_end, p_start, p_end):
    if p_end - p_start < 78:
        raise _Reject("malformed_mp4")
    if data[p_start + 6:p_start + 8] != b"\x00\x01":
        raise _Reject("external_reference")
    width = int.from_bytes(data[p_start + 24:p_start + 26], "big")
    height = int.from_bytes(data[p_start + 26:p_start + 28], "big")
    if width < 1 or height < 1:
        raise _Reject("invalid_dimensions")
    child_start = p_start + 78
    saw_avcc = 0
    for typ, _bs, _be, cp_start, cp_end in _iter_boxes(data, child_start, p_end):
        if typ in HDR_BOX_TYPES:
            raise _Reject("hdr_not_allowed")
        if typ == b"avcC":
            saw_avcc += 1
            _parse_avcc(data[cp_start:cp_end])
        elif typ == b"colr":
            _parse_colr(data, cp_start, cp_end)
        elif typ in VIDEO_CHILD_TYPES:
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_avcc != 1:
        raise _Reject("malformed_mp4")
    return width, height


def _parse_audio_sample_entry(data, box_start, box_end, p_start, p_end):
    if p_end - p_start < 28:
        raise _Reject("malformed_mp4")
    if data[p_start + 6:p_start + 8] != b"\x00\x01":
        raise _Reject("external_reference")
    version = int.from_bytes(data[p_start + 8:p_start + 10], "big")
    if version != 0:
        raise _Reject("malformed_mp4")
    channels = int.from_bytes(data[p_start + 16:p_start + 18], "big")
    sample_size = int.from_bytes(data[p_start + 18:p_start + 20], "big")
    sample_rate = int.from_bytes(data[p_start + 24:p_start + 28], "big") >> 16
    if channels < 1 or channels > 8 or sample_size not in (16, 0):
        raise _Reject("audio_format_invalid")
    if sample_rate < 8000 or sample_rate > 192000:
        raise _Reject("audio_format_invalid")
    child_start = p_start + 28
    saw_esds = 0
    for typ, _bs, _be, cp_start, cp_end in _iter_boxes(data, child_start, p_end):
        if typ == b"esds":
            saw_esds += 1
            if cp_end - cp_start < 6:
                raise _Reject("malformed_mp4")
        elif typ in AUDIO_CHILD_TYPES:
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_esds != 1:
        raise _Reject("malformed_mp4")
    return channels, sample_rate


def _parse_stsd(data, start, end, handler):
    if end - start < 16:
        raise _Reject("malformed_mp4")
    header = data[start:start + 8]
    if header[0] != 0:
        raise _Reject("malformed_mp4")
    entry_count = int.from_bytes(header[4:8], "big")
    if entry_count != 1:
        raise _Reject("unexpected_stream")
    entries = list(_iter_boxes(data, start + 8, end))
    if len(entries) != 1:
        raise _Reject("malformed_mp4")
    typ, box_start, box_end, p_start, p_end = entries[0]
    if typ in DRM_TYPES:
        raise _Reject("drm_not_allowed")
    if handler == "video":
        if typ not in VIDEO_SAMPLE_ENTRIES:
            raise _Reject("unsupported_video_codec")
        return _parse_video_sample_entry(
            data, box_start, box_end, p_start, p_end
        )
    if typ not in AUDIO_SAMPLE_ENTRIES:
        raise _Reject("unsupported_audio_codec")
    return _parse_audio_sample_entry(
        data, box_start, box_end, p_start, p_end
    )


def _parse_stbl(data, start, end, handler):
    counts = {
        b"stsd": 0,
        b"stts": 0,
        b"stsc": 0,
        b"stsz": 0,
        b"stz2": 0,
        b"stco": 0,
        b"co64": 0,
    }
    allowed = frozenset({
        b"stsd", b"stts", b"ctts", b"stsc", b"stsz", b"stz2", b"stco",
        b"co64", b"stss", b"sdtp", b"sgpd", b"sbgp", b"cslg", b"free",
        b"skip",
    })
    info = None
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ not in allowed:
            raise _Reject("malformed_mp4")
        if typ in counts:
            counts[typ] += 1
        if typ == b"stsd":
            info = _parse_stsd(data, p_start, p_end, handler)
    if (
        counts[b"stsd"] != 1
        or counts[b"stts"] != 1
        or counts[b"stsc"] != 1
        or counts[b"stsz"] + counts[b"stz2"] != 1
        or counts[b"stco"] + counts[b"co64"] != 1
    ):
        raise _Reject("malformed_mp4")
    return info


def _parse_minf(data, start, end, handler):
    expected_header = b"vmhd" if handler == "video" else b"smhd"
    saw_header = 0
    saw_dinf = 0
    saw_stbl = 0
    info = None
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ == expected_header:
            saw_header += 1
        elif typ == b"dinf":
            saw_dinf += 1
            _parse_dinf(data, p_start, p_end)
        elif typ == b"stbl":
            saw_stbl += 1
            info = _parse_stbl(data, p_start, p_end, handler)
        elif typ in (b"free", b"skip"):
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_header != 1 or saw_dinf != 1 or saw_stbl != 1:
        raise _Reject("malformed_mp4")
    return info


def _parse_mdia(data, start, end):
    saw_mdhd = 0
    saw_hdlr = 0
    saw_minf = 0
    handler = None
    info = None
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ == b"mdhd":
            saw_mdhd += 1
            _parse_mdhd(data, p_start, p_end)
        elif typ == b"hdlr":
            saw_hdlr += 1
            handler = _parse_hdlr(data, p_start, p_end)
        elif typ == b"minf":
            saw_minf += 1
            if handler is None:
                raise _Reject("malformed_mp4")
            info = _parse_minf(data, p_start, p_end, handler)
        elif typ in (b"free", b"skip"):
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_mdhd != 1 or saw_hdlr != 1 or saw_minf != 1 or handler is None:
        raise _Reject("malformed_mp4")
    return handler, info


def _scan_metadata(data, start, end, depth=0):
    if depth > 4:
        raise _Reject("malformed_mp4")
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ == b"meta":
            if p_end - p_start < 4:
                raise _Reject("malformed_mp4")
            _scan_metadata(data, p_start + 4, p_end, depth + 1)
        elif typ == b"udta":
            _scan_metadata(data, p_start, p_end, depth + 1)
        elif typ == b"ilst":
            continue
        else:
            # Metadata leaf boxes are inert and never emitted.
            continue


def _parse_trak(data, start, end):
    saw_tkhd = 0
    saw_mdia = 0
    handler = None
    info = None
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, start, end):
        if typ == b"tkhd":
            saw_tkhd += 1
            if p_end - p_start < 8:
                raise _Reject("malformed_mp4")
        elif typ == b"edts":
            for subtyp, _sbs, _sbe, sp_start, sp_end in _iter_boxes(
                data, p_start, p_end
            ):
                if subtyp == b"elst":
                    if sp_end - sp_start < 8:
                        raise _Reject("malformed_mp4")
                elif subtyp in (b"free", b"skip"):
                    continue
                else:
                    raise _Reject("malformed_mp4")
        elif typ == b"mdia":
            saw_mdia += 1
            handler, info = _parse_mdia(data, p_start, p_end)
        elif typ in (b"udta", b"meta"):
            _scan_metadata(data, p_start, p_end)
        elif typ in (b"free", b"skip"):
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_tkhd != 1 or saw_mdia != 1 or handler is None:
        raise _Reject("malformed_mp4")
    return handler, info


def _parse_moov(data, max_moov_bytes):
    if len(data) > max_moov_bytes:
        raise _Reject("malformed_mp4")
    saw_mvhd = 0
    tracks = []
    for typ, _bs, _be, p_start, p_end in _iter_boxes(data, 0, len(data)):
        if typ == b"mvhd":
            saw_mvhd += 1
            _parse_mvhd(data, p_start, p_end)
        elif typ == b"trak":
            tracks.append(_parse_trak(data, p_start, p_end))
        elif typ in (b"udta", b"meta"):
            _scan_metadata(data, p_start, p_end)
        elif typ in (b"free", b"skip"):
            continue
        else:
            raise _Reject("malformed_mp4")
    if saw_mvhd != 1:
        raise _Reject("malformed_mp4")
    video_tracks = [item for item in tracks if item[0] == "video"]
    audio_tracks = [item for item in tracks if item[0] == "audio"]
    if len(video_tracks) == 0:
        raise _Reject("missing_video_stream")
    if len(video_tracks) > 1 or len(audio_tracks) > 1:
        raise _Reject("unexpected_stream")
    if len(tracks) != len(video_tracks) + len(audio_tracks):
        raise _Reject("unexpected_stream")
    return {
        "video": video_tracks[0][1],
        "audio": audio_tracks[0][1] if audio_tracks else None,
    }


def _parse_container(fd, file_size, max_moov_bytes):
    seen_ftyp = 0
    seen_moov = 0
    seen_mdat = 0
    major_brand = None
    moov_info = None
    for typ, box_start, box_end, p_start, p_end in _iter_top_boxes(fd, file_size):
        if typ not in TOP_LEVEL_TYPES:
            if typ in DRM_TYPES:
                raise _Reject("drm_not_allowed")
            if typ in FRAGMENTED_TYPES:
                raise _Reject("fragmented_mp4_unsupported")
            raise _Reject("unsupported_container")
        if typ == b"ftyp":
            if seen_ftyp or box_start != 0:
                raise _Reject("malformed_mp4")
            seen_ftyp += 1
            payload = _read_small_box(fd, p_start, p_end)
            major_brand, _compatible = _parse_ftyp(payload)
        elif typ == b"moov":
            if seen_moov:
                raise _Reject("malformed_mp4")
            seen_moov += 1
            if p_end - p_start > max_moov_bytes:
                raise _Reject("malformed_mp4")
            payload = _read_exact(fd, p_start, p_end - p_start)
            moov_info = _parse_moov(payload, max_moov_bytes)
        elif typ == b"mdat":
            seen_mdat += 1
            if p_end - p_start < 1:
                raise _Reject("missing_media_data")
        elif typ in (b"free", b"skip", b"wide"):
            continue
    if seen_ftyp != 1:
        raise _Reject("invalid_signature")
    if seen_moov != 1:
        raise _Reject("malformed_mp4")
    if seen_mdat < 1:
        raise _Reject("missing_media_data")
    if major_brand is None or moov_info is None:
        raise _Reject("malformed_mp4")
    return moov_info


def _run_tool(argv, max_stdout, timeout):
    try:
        process = subprocess.Popen(
            argv,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            close_fds=True,
            shell=False,
            env={
                "PATH": "/usr/bin:/bin",
                "LANG": "C",
                "LC_ALL": "C",
                "HOME": "/tmp",
                "TMPDIR": "/tmp",
                "OMP_NUM_THREADS": "1",
            },
        )
    except OSError:
        return {"spawn_error": "dependency_missing"}
    stdout_fd = process.stdout.fileno() if process.stdout is not None else -1
    selector = None
    chunks = []
    total = 0
    failure = None
    timed_out = False
    deadline = time.monotonic() + float(timeout)
    try:
        if stdout_fd < 0:
            failure = "worker_output_invalid"
        else:
            os.set_blocking(stdout_fd, False)
            selector = selectors.DefaultSelector()
            selector.register(stdout_fd, selectors.EVENT_READ)
            eof = False
            while True:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    timed_out = True
                    break
                events = selector.select(timeout=min(0.05, remaining))
                if events:
                    try:
                        chunk = os.read(stdout_fd, max_stdout + 1 - total)
                    except BlockingIOError:
                        chunk = b""
                    except OSError:
                        chunk = b""
                    if chunk:
                        chunks.append(chunk)
                        total += len(chunk)
                        if total > max_stdout:
                            failure = "decoder_output_too_large"
                            break
                    else:
                        eof = True
                if eof:
                    remaining = max(0.0, deadline - time.monotonic())
                    try:
                        process.wait(timeout=remaining if remaining > 0 else 0.001)
                    except subprocess.TimeoutExpired:
                        timed_out = True
                    break
                if process.poll() is not None and not events:
                    time.sleep(0.005)
    finally:
        if selector is not None:
            try:
                selector.close()
            except Exception:
                pass
        if process.stdout is not None:
            try:
                process.stdout.close()
            except OSError:
                pass
    if timed_out:
        try:
            process.kill()
        except OSError:
            pass
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            pass
        return {"timed_out": True}
    if failure is not None:
        try:
            process.kill()
        except OSError:
            pass
        try:
            process.wait(timeout=1)
        except subprocess.TimeoutExpired:
            pass
        return {"failure": failure}
    try:
        exit_code = process.wait(timeout=0.2)
    except subprocess.TimeoutExpired:
        try:
            process.kill()
        except OSError:
            pass
        return {"timed_out": True}
    return {"exit_code": exit_code, "stdout": b"".join(chunks)}


def _parse_ratio(value):
    if not isinstance(value, str) or "/" not in value:
        return None
    numerator_s, denominator_s = value.split("/", 1)
    if not numerator_s.isdigit() or not denominator_s.isdigit():
        return None
    numerator = int(numerator_s)
    denominator = int(denominator_s)
    if numerator < 0 or denominator <= 0:
        return None
    return numerator, denominator


def _has_hdr_side_data(stream):
    items = stream.get("side_data_list")
    if not isinstance(items, list):
        return False
    for item in items:
        if not isinstance(item, dict):
            continue
        kind = str(item.get("side_data_type", "")).casefold()
        if any(
            marker in kind
            for marker in (
                "dovi", "dolby vision", "mastering", "content light",
                "hdr", "dynamic metadata", "ambient viewing",
            )
        ):
            return True
    return False


def _validate_ffprobe(data, limits):
    if not isinstance(data, dict):
        raise _Reject("decode_failed")
    fmt = data.get("format")
    streams = data.get("streams")
    if not isinstance(fmt, dict) or not isinstance(streams, list):
        raise _Reject("decode_failed")
    format_name = fmt.get("format_name")
    names = format_name.split(",") if isinstance(format_name, str) else []
    if "mov" not in names or "mp4" not in names:
        raise _Reject("unsupported_container")
    duration = fmt.get("duration")
    try:
        duration_value = float(duration)
    except (TypeError, ValueError):
        raise _Reject("malformed_mp4")
    if not (duration_value > 0.0) or duration_value != duration_value or duration_value == float("inf"):
        raise _Reject("malformed_mp4")
    if "nb_streams" in fmt:
        nb_streams = fmt.get("nb_streams")
        if (
            isinstance(nb_streams, bool)
            or not isinstance(nb_streams, int)
            or nb_streams != len(streams)
        ):
            raise _Reject("malformed_mp4")
    video_streams = []
    audio_streams = []
    for stream in streams:
        if not isinstance(stream, dict):
            raise _Reject("decode_failed")
        codec_type = stream.get("codec_type")
        if codec_type == "video":
            video_streams.append(stream)
        elif codec_type == "audio":
            audio_streams.append(stream)
        else:
            raise _Reject("unexpected_stream")
    if len(video_streams) == 0:
        raise _Reject("missing_video_stream")
    if len(video_streams) > 1 or len(audio_streams) > 1:
        raise _Reject("unexpected_stream")

    video = video_streams[0]
    disposition = video.get("disposition")
    if isinstance(disposition, dict) and disposition.get("attached_pic"):
        raise _Reject("unexpected_stream")
    if video.get("codec_name") != "h264":
        raise _Reject("unsupported_video_codec")
    if video.get("codec_tag_string") not in ("avc1", "avc3"):
        raise _Reject("unsupported_video_codec")
    profile = video.get("profile")
    if not isinstance(profile, str) or profile not in ALLOWED_VIDEO_PROFILES:
        raise _Reject("unsupported_video_profile")
    pix_fmt = video.get("pix_fmt")
    if pix_fmt not in ("yuv420p", "yuvj420p"):
        raise _Reject("unsupported_pixel_format")
    bits_raw = video.get("bits_per_raw_sample")
    if bits_raw not in (None, "", "0", 0, "8", 8):
        raise _Reject("unsupported_bit_depth")
    width = video.get("width")
    height = video.get("height")
    if (
        isinstance(width, bool)
        or isinstance(height, bool)
        or not isinstance(width, int)
        or not isinstance(height, int)
        or width < 1
        or height < 1
    ):
        raise _Reject("invalid_dimensions")
    if width % 2 != 0 or height % 2 != 0:
        raise _Reject("invalid_dimensions")
    long_side = max(width, height)
    short_side = min(width, height)
    if long_side > limits["max_long_side"] or short_side > limits["max_short_side"]:
        raise _Reject("video_dimensions_exceeded")
    field_order = video.get("field_order")
    if field_order not in (None, "", "progressive", "unknown"):
        raise _Reject("interlaced_not_allowed")
    avg = _parse_ratio(video.get("avg_frame_rate"))
    r_frame = _parse_ratio(video.get("r_frame_rate"))
    if avg is None or avg[0] <= 0:
        raise _Reject("invalid_frame_rate")
    if r_frame is not None and r_frame[0] <= 0:
        r_frame = None
    if avg[0] > limits["max_fps"] * avg[1]:
        raise _Reject("frame_rate_exceeded")
    if r_frame is not None and r_frame[0] > limits["max_fps"] * r_frame[1]:
        raise _Reject("frame_rate_exceeded")
    color_transfer = video.get("color_transfer")
    if isinstance(color_transfer, str) and color_transfer.casefold() in HDR_TRANSFERS:
        raise _Reject("hdr_not_allowed")
    color_primaries = video.get("color_primaries")
    if (
        isinstance(color_primaries, str)
        and color_primaries.casefold() in HDR_COLOR_PRIMARIES
    ):
        raise _Reject("hdr_not_allowed")
    color_space = video.get("color_space")
    if isinstance(color_space, str) and color_space.casefold() in HDR_COLOR_SPACES:
        raise _Reject("hdr_not_allowed")
    if _has_hdr_side_data(video):
        raise _Reject("hdr_not_allowed")

    if audio_streams:
        audio = audio_streams[0]
        if audio.get("codec_name") != "aac":
            raise _Reject("unsupported_audio_codec")
        if audio.get("codec_tag_string") != "mp4a":
            raise _Reject("unsupported_audio_codec")
        sample_rate = audio.get("sample_rate")
        channels = audio.get("channels")
        try:
            sample_rate_int = int(sample_rate)
        except (TypeError, ValueError):
            raise _Reject("audio_format_invalid")
        if (
            isinstance(channels, bool)
            or not isinstance(channels, int)
            or channels < 1
            or channels > 8
            or sample_rate_int < 8000
            or sample_rate_int > 192000
        ):
            raise _Reject("audio_format_invalid")
    return width, height


def _verify(limits):
    try:
        source_stat = os.fstat(0)
    except OSError:
        raise _Reject("source_unreadable")
    if not stat.S_ISREG(source_stat.st_mode):
        raise _Reject("source_not_regular")
    file_size = int(source_stat.st_size)
    if file_size <= 0:
        raise _Reject("invalid_signature")
    if file_size > limits["max_bytes"]:
        raise _Reject("video_size_exceeded")
    if file_size != limits["declared_size"]:
        raise _Reject("size_mismatch")
    if not os.path.isfile(limits["ffmpeg"]) or not os.access(limits["ffmpeg"], os.X_OK):
        raise _Reject("dependency_missing")
    if not os.path.isfile(limits["ffprobe"]) or not os.access(limits["ffprobe"], os.X_OK):
        raise _Reject("dependency_missing")

    prefix = _pread(0, 0, min(64, file_size))
    stripped = prefix.lstrip()
    if stripped.startswith(b"#EXTM3U") or stripped.startswith(b"<MPD") or stripped.startswith(b"<?xml"):
        raise _Reject("playlist_not_allowed")
    if len(prefix) >= 8 and prefix[4:8] == b"ftyp":
        pass
    elif len(prefix) >= 4 and prefix[0:4] == b"RIFF":
        raise _Reject("unsupported_container")
    elif len(prefix) >= 12 and prefix[4:12] in (b"ftypheic", b"ftypheix", b"ftypmif1", b"ftypmsf1", b"ftypavif", b"ftypqt  "):
        raise _Reject("unsupported_container")
    else:
        # Defer exact ftyp error to the parser once a plausible box exists;
        # non-MP4 text/archives/playlists fail closed here.
        if len(prefix) < 8 or prefix[4:8] != b"ftyp":
            if stripped.startswith(b"<") or stripped.startswith(b"{"):
                raise _Reject("unsupported_container")
            raise _Reject("invalid_signature")

    _parse_container(0, file_size, limits["max_moov_bytes"])

    if os.lseek(0, 0, os.SEEK_SET) < 0:
        raise _Reject("source_unreadable")
    ffprobe_argv = [
        limits["ffprobe"],
        "-hide_banner",
        "-v", "error",
        "-f", "mov",
        "-protocol_whitelist", "file",
        "-of", "json",
        "-show_format",
        "-show_streams",
        "/proc/self/fd/0",
    ]
    probe = _run_tool(
        ffprobe_argv,
        MAX_FFPROBE_OUTPUT_BYTES,
        limits["decode_timeout"],
    )
    if probe.get("spawn_error") is not None:
        raise _Reject("dependency_missing")
    if probe.get("timed_out"):
        raise _Reject("decode_timeout")
    if probe.get("failure") is not None:
        raise _Reject("decoder_limited")
    if probe.get("exit_code") != 0:
        raise _Reject("decode_failed")
    try:
        probe_json = json.loads(probe.get("stdout", b"").decode("utf-8"))
    except (UnicodeDecodeError, ValueError):
        raise _Reject("decode_failed")
    width, height = _validate_ffprobe(probe_json, limits)

    if os.lseek(0, 0, os.SEEK_SET) < 0:
        raise _Reject("source_unreadable")
    ffmpeg_argv = [
        limits["ffmpeg"],
        "-hide_banner",
        "-v", "error",
        "-nostdin",
        "-xerror",
        "-err_detect", "explode",
        "-f", "mov",
        "-protocol_whitelist", "file",
        "-threads", "1",
        "-filter_threads", "1",
        "-i", "/proc/self/fd/0",
        "-map", "0:v:0",
        "-map", "0:a?",
        "-threads", "1",
        "-f", "null",
        "-",
    ]
    decode = _run_tool(ffmpeg_argv, 1024, limits["decode_timeout"])
    if decode.get("spawn_error") is not None:
        raise _Reject("dependency_missing")
    if decode.get("timed_out"):
        raise _Reject("decode_timeout")
    if decode.get("failure") is not None:
        raise _Reject("decoder_limited")
    exit_code = decode.get("exit_code")
    if exit_code != 0:
        if exit_code in (-signal.SIGXCPU, -signal.SIGKILL, 137, 152):
            raise _Reject("decoder_limited")
        raise _Reject("decode_failed")
    if decode.get("stdout"):
        raise _Reject("decoder_limited")
    return width, height, file_size


def main(argv):
    try:
        limits = _parse_args(argv)
        width, height, file_size = _verify(limits)
    except _Reject as error:
        return _reject(error.reason)
    except BaseException:
        return _reject("worker_exception")
    _emit({
        "version": PROTOCOL_VERSION,
        "status": "accepted",
        "mediaType": "video/mp4",
        "width": int(width),
        "height": int(height),
        "bytes": int(file_size),
    })
    return 0


if __name__ == "__main__":
    try:
        code = main(sys.argv[1:])
    except BaseException:
        try:
            _reject("worker_exception")
        except Exception:
            pass
        code = 0
    sys.exit(code)
