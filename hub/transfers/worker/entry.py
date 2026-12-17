"""Sandboxed worker entrypoint: structural checks plus full offline decode.

This file is executed alone inside the Linux sandbox as an unprivileged UID.
It receives the uploaded object on stdin (a read-only file descriptor), never
sees a filename or path, performs bounded JPEG/PNG container validation, then
forces ImageMagick/libjpeg/libpng to fully decode the image to raw pixels sent
to ``/dev/null``.  It writes one small JSON object to stdout; all decoder
stderr is discarded and no metadata bytes (EXIF/GPS/ICC/text) are returned.
"""

import json
import os
import resource
import struct
import subprocess
import sys
import zlib

PROTOCOL_VERSION = 1
MAX_OUTPUT_BYTES = 1024
PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
JPEG_SOF_MARKERS = frozenset({
    0xC0, 0xC1, 0xC2, 0xC3,
    0xC5, 0xC6, 0xC7,
    0xC9, 0xCA, 0xCB,
    0xCD, 0xCE, 0xCF,
})
PNG_COLOR_CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
PNG_ALLOWED_DEPTHS = {
    0: frozenset({1, 2, 4, 8, 16}),
    2: frozenset({8, 16}),
    3: frozenset({1, 2, 4, 8}),
    4: frozenset({8, 16}),
    6: frozenset({8, 16}),
}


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
            {"version": PROTOCOL_VERSION, "status": "rejected",
             "reason": "worker_output_too_large"},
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
        "--max-pixels",
        "--magick",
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
    if media_type not in ("image/jpeg", "image/png"):
        raise _Reject("unsupported_media_type")
    def positive(name, high=1_000_000_000):
        raw = values[name]
        if not isinstance(raw, str) or not raw.isdigit() or len(raw) > 12:
            raise ValueError("invalid number")
        number = int(raw)
        if number < 1 or number > high:
            raise ValueError("number out of range")
        return number
    magick = values["--magick"]
    if not isinstance(magick, str) or not magick.startswith("/usr/"):
        raise ValueError("invalid magick path")
    return {
        "media_type": media_type,
        "declared_size": positive("--declared-size", 2_147_483_647),
        "max_bytes": positive("--max-bytes", 2_147_483_647),
        "max_pixels": positive("--max-pixels", 1_000_000_000),
        "magick": magick,
        "cpu_seconds": positive("--cpu-seconds", 120),
        "decode_timeout": positive("--decode-timeout", 120),
    }


def _read_source(max_bytes):
    chunks = []
    total = 0
    try:
        while total <= max_bytes:
            chunk = os.read(0, min(65536, max_bytes + 1 - total))
            if not chunk:
                break
            chunks.append(chunk)
            total += len(chunk)
    except OSError:
        raise _Reject("source_unreadable")
    if total > max_bytes:
        raise _Reject("image_size_exceeded")
    return b"".join(chunks)


def _u16be(data, offset):
    return int.from_bytes(data[offset:offset + 2], "big")


def _u32be(data, offset):
    return int.from_bytes(data[offset:offset + 4], "big")


def _jpeg_orientation(payload):
    """Read only the EXIF orientation tag; never emit any other metadata."""
    try:
        if not payload.startswith(b"Exif\x00\x00"):
            return 1
        tiff = payload[6:]
        if len(tiff) < 8:
            return 1
        byte_order = tiff[:2]
        if byte_order == b"II":
            order = "little"
        elif byte_order == b"MM":
            order = "big"
        else:
            return 1
        def u16(offset):
            return int.from_bytes(tiff[offset:offset + 2], order)
        def u32(offset):
            return int.from_bytes(tiff[offset:offset + 4], order)
        if u16(2) != 42:
            return 1
        ifd = u32(4)
        if ifd < 8 or ifd + 2 > len(tiff):
            return 1
        count = u16(ifd)
        if count > 512:
            return 1
        for index in range(count):
            entry = ifd + 2 + index * 12
            if entry + 12 > len(tiff):
                return 1
            tag = u16(entry)
            if tag == 0x0112:
                typ = u16(entry + 2)
                entry_count = u32(entry + 4)
                if typ != 3 or entry_count != 1:
                    return 1
                value = u16(entry + 8)
                if 1 <= value <= 8:
                    return value
                return 1
        return 1
    except Exception:
        return 1


def _parse_jpeg(data, max_pixels):
    if len(data) < 4 or data[:2] != b"\xff\xd8":
        raise _Reject("invalid_signature")
    length = len(data)
    index = 2
    width = None
    height = None
    orientation = 1
    has_sos = False
    sof_count = 0
    while True:
        if index >= length:
            raise _Reject("truncated_jpeg")
        if data[index] != 0xFF:
            raise _Reject("malformed_jpeg")
        while index < length and data[index] == 0xFF:
            index += 1
        if index >= length:
            raise _Reject("truncated_jpeg")
        marker = data[index]
        index += 1
        if marker == 0xD9:
            if index != length:
                raise _Reject("trailing_data")
            break
        if marker in (0x00, 0xD8):
            raise _Reject("malformed_jpeg")
        if marker == 0x01 or 0xD0 <= marker <= 0xD7:
            continue
        if index + 2 > length:
            raise _Reject("truncated_jpeg")
        segment_length = _u16be(data, index)
        if segment_length < 2:
            raise _Reject("malformed_jpeg")
        segment_end = index + segment_length
        if segment_end > length:
            raise _Reject("truncated_jpeg")
        if marker in JPEG_SOF_MARKERS:
            if sof_count:
                raise _Reject("malformed_jpeg")
            sof_count += 1
            if segment_length < 8:
                raise _Reject("malformed_jpeg")
            precision = data[index + 2]
            if precision != 8:
                raise _Reject("unsupported_jpeg_precision")
            height = _u16be(data, index + 3)
            width = _u16be(data, index + 5)
            components = data[index + 7]
            if components < 1 or components > 4:
                raise _Reject("malformed_jpeg")
            if segment_length != 8 + 3 * components:
                raise _Reject("malformed_jpeg")
            if width < 1 or height < 1:
                raise _Reject("invalid_dimensions")
            if width * height > max_pixels:
                raise _Reject("image_pixels_exceeded")
        elif marker == 0xDA:
            if width is None or height is None:
                raise _Reject("missing_dimensions")
            if segment_length < 6:
                raise _Reject("malformed_jpeg")
            component_count = data[index + 2]
            if component_count < 1 or component_count > 4:
                raise _Reject("malformed_jpeg")
            if segment_length != 6 + 2 * component_count:
                raise _Reject("malformed_jpeg")
            has_sos = True
            index = segment_end
            while True:
                if index >= length:
                    raise _Reject("truncated_jpeg")
                if data[index] != 0xFF:
                    index += 1
                    continue
                run = index + 1
                while run < length and data[run] == 0xFF:
                    run += 1
                if run >= length:
                    raise _Reject("truncated_jpeg")
                next_marker = data[run]
                if next_marker == 0x00:
                    if run != index + 1:
                        raise _Reject("malformed_jpeg")
                    index = run + 1
                    continue
                if 0xD0 <= next_marker <= 0xD7:
                    index = run + 1
                    continue
                index = run - 1
                break
            continue
        elif marker == 0xE1 and orientation == 1:
            orientation = _jpeg_orientation(data[index + 2:segment_end])
        index = segment_end
    if width is None or height is None:
        raise _Reject("missing_dimensions")
    if not has_sos:
        raise _Reject("malformed_jpeg")
    return width, height, orientation


def _png_expected_bytes(width, height, bit_depth, color_type, interlace):
    channels = PNG_COLOR_CHANNELS[color_type]
    bits = channels * bit_depth
    if interlace == 0:
        row = (width * bits + 7) // 8
        return (row + 1) * height
    passes = (
        (0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8),
        (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2),
    )
    total = 0
    for x0, y0, dx, dy in passes:
        pass_width = 0 if width <= x0 else (width - x0 + dx - 1) // dx
        pass_height = 0 if height <= y0 else (height - y0 + dy - 1) // dy
        if pass_width == 0 or pass_height == 0:
            continue
        row = (pass_width * bits + 7) // 8
        total += (row + 1) * pass_height
    return total


def _parse_png(data, max_pixels):
    if len(data) < 8 or data[:8] != PNG_SIGNATURE:
        raise _Reject("invalid_signature")
    length = len(data)
    offset = 8
    header = None
    expected_total = None
    decompressor = None
    decompressed_total = 0
    zlib_ended = False
    idat_started = False
    idat_finished = False
    saw_plte = False
    saw_iend = False
    chunk_count = 0
    while offset < length:
        if offset + 12 > length:
            raise _Reject("truncated_png")
        chunk_length = _u32be(data, offset)
        if chunk_length > 0x7FFFFFFF or offset + 12 + chunk_length > length:
            raise _Reject("truncated_png")
        chunk_type = data[offset + 4:offset + 8]
        if len(chunk_type) != 4 or not all(
            65 <= byte <= 90 or 97 <= byte <= 122 for byte in chunk_type
        ):
            raise _Reject("invalid_png_chunk")
        chunk_data_start = offset + 8
        chunk_data_end = chunk_data_start + chunk_length
        chunk_data = data[chunk_data_start:chunk_data_end]
        crc = _u32be(data, chunk_data_end)
        if (zlib.crc32(chunk_type + chunk_data) & 0xFFFFFFFF) != crc:
            raise _Reject("invalid_png_crc")
        chunk_count += 1
        if chunk_count > 1_000_000:
            raise _Reject("malformed_png")
        if chunk_type == b"acTL" or chunk_type == b"fcTL" or chunk_type == b"fdAT":
            raise _Reject("animated_image")
        if header is None:
            if chunk_type != b"IHDR" or chunk_length != 13:
                raise _Reject("malformed_png")
            width = _u32be(chunk_data, 0)
            height = _u32be(chunk_data, 4)
            bit_depth = chunk_data[8]
            color_type = chunk_data[9]
            compression = chunk_data[10]
            filter_method = chunk_data[11]
            interlace = chunk_data[12]
            if width < 1 or height < 1 or width > 0x7FFFFFFF or height > 0x7FFFFFFF:
                raise _Reject("invalid_dimensions")
            if width * height > max_pixels:
                raise _Reject("image_pixels_exceeded")
            if color_type not in PNG_ALLOWED_DEPTHS:
                raise _Reject("invalid_png_header")
            if bit_depth not in PNG_ALLOWED_DEPTHS[color_type]:
                raise _Reject("invalid_png_header")
            if compression != 0 or filter_method != 0 or interlace not in (0, 1):
                raise _Reject("invalid_png_header")
            header = (width, height, bit_depth, color_type, interlace)
            expected_total = _png_expected_bytes(*header)
            decompressor = zlib.decompressobj()
            offset = chunk_data_end + 4
            continue
        if idat_started and not idat_finished and chunk_type != b"IDAT":
            idat_finished = True
        if chunk_type == b"IHDR":
            raise _Reject("malformed_png")
        if chunk_type == b"PLTE":
            if saw_plte or idat_started or header[3] in (0, 4):
                raise _Reject("invalid_png_header")
            if chunk_length == 0 or chunk_length % 3 != 0 or chunk_length > 768:
                raise _Reject("invalid_png_header")
            entries = chunk_length // 3
            if header[3] == 3 and entries > (1 << header[2]):
                raise _Reject("invalid_png_header")
            saw_plte = True
        elif chunk_type == b"IDAT":
            if idat_finished:
                raise _Reject("malformed_png")
            if header[3] == 3 and not saw_plte:
                raise _Reject("invalid_png_header")
            idat_started = True
            if decompressor is None:
                raise _Reject("malformed_png")
            remaining = chunk_data
            if zlib_ended:
                if remaining:
                    raise _Reject("trailing_data")
            else:
                while True:
                    room = expected_total - decompressed_total + 1
                    if room <= 0:
                        raise _Reject("malformed_png")
                    limit = min(65536, room)
                    try:
                        output = decompressor.decompress(remaining, limit)
                    except zlib.error:
                        raise _Reject("malformed_png")
                    decompressed_total += len(output)
                    if decompressed_total > expected_total:
                        raise _Reject("malformed_png")
                    if decompressor.eof:
                        if decompressor.unused_data or decompressor.unconsumed_tail:
                            raise _Reject("trailing_data")
                        zlib_ended = True
                        break
                    if decompressor.unconsumed_tail:
                        remaining = decompressor.unconsumed_tail
                        continue
                    if len(output) >= limit:
                        remaining = b""
                        continue
                    break
        elif chunk_type == b"IEND":
            if chunk_length != 0:
                raise _Reject("malformed_png")
            if header is None or not idat_started:
                raise _Reject("malformed_png")
            if not zlib_ended:
                while True:
                    room = expected_total - decompressed_total + 1
                    if room <= 0:
                        raise _Reject("malformed_png")
                    limit = min(65536, room)
                    try:
                        output = decompressor.decompress(b"", limit)
                    except zlib.error:
                        raise _Reject("malformed_png")
                    decompressed_total += len(output)
                    if decompressed_total > expected_total:
                        raise _Reject("malformed_png")
                    if decompressor.eof:
                        if decompressor.unused_data or decompressor.unconsumed_tail:
                            raise _Reject("trailing_data")
                        zlib_ended = True
                        break
                    if not output:
                        raise _Reject("truncated_png")
            if decompressed_total != expected_total:
                raise _Reject("truncated_png")
            saw_iend = True
            offset = chunk_data_end + 4
            if offset != length:
                raise _Reject("trailing_data")
            break
        elif chunk_type[0] < 97:
            raise _Reject("invalid_png_chunk")
        offset = chunk_data_end + 4
    if not saw_iend or header is None:
        if header is not None and idat_started and not zlib_ended:
            raise _Reject("truncated_png")
        raise _Reject("truncated_png")
    return header[0], header[1], 1


def _decode_with_magick(options, data, coder, width, height):
    magick = options["magick"]
    if not (os.path.isfile(magick) and os.access(magick, os.X_OK)):
        raise _Reject("dependency_missing")
    try:
        limit_as = resource.getrlimit(resource.RLIMIT_AS)[0]
    except (ValueError, OSError):
        limit_as = -1
    if limit_as and limit_as > 0:
        memory = max(32 * 1024 * 1024, min(512 * 1024 * 1024, limit_as // 3))
        map_size = max(32 * 1024 * 1024, min(512 * 1024 * 1024, limit_as // 3))
    else:
        memory = 384 * 1024 * 1024
        map_size = 384 * 1024 * 1024
    max_dimension = max(width, height)
    command = [
        magick,
        "-regard-warnings",
        "-limit", "thread", "1",
        "-limit", "memory", str(memory),
        "-limit", "map", str(map_size),
        "-limit", "disk", "0",
        "-limit", "time", str(options["decode_timeout"]),
        "-limit", "width", str(max_dimension),
        "-limit", "height", str(max_dimension),
        "-limit", "area", str(max(width * height * 2, 1024)),
        f"{coder}:-",
        "-depth", "8",
        "rgba:-",
    ]
    timeout = min(options["cpu_seconds"], options["decode_timeout"])
    try:
        result = subprocess.run(
            command,
            input=data,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=timeout,
            check=False,
            shell=False,
            close_fds=True,
        )
    except subprocess.TimeoutExpired:
        raise _Reject("decode_timeout")
    except OSError:
        raise _Reject("dependency_missing")
    if result.returncode != 0:
        if result.returncode < 0:
            raise _Reject("decoder_limited")
        raise _Reject("decode_failed")


def main(argv):
    try:
        options = _parse_args(argv)
    except _Reject as error:
        return _reject(error.reason)
    except Exception:
        return _reject("worker_exception")
    try:
        if options["declared_size"] > options["max_bytes"]:
            raise _Reject("image_size_exceeded")
        data = _read_source(options["max_bytes"])
        if len(data) != options["declared_size"]:
            raise _Reject("size_mismatch")
        media_type = options["media_type"]
        if media_type == "image/jpeg":
            if data.startswith(PNG_SIGNATURE):
                raise _Reject("media_type_mismatch")
            width, height, orientation = _parse_jpeg(
                data, options["max_pixels"]
            )
            coder = "jpeg"
        elif media_type == "image/png":
            if data.startswith(b"\xff\xd8"):
                raise _Reject("media_type_mismatch")
            width, height, orientation = _parse_png(
                data, options["max_pixels"]
            )
            coder = "png"
        else:
            raise _Reject("unsupported_media_type")
        _decode_with_magick(options, data, coder, width, height)
        _emit({
            "version": PROTOCOL_VERSION,
            "status": "accepted",
            "mediaType": media_type,
            "width": width,
            "height": height,
            "orientation": orientation,
            "bytes": len(data),
        })
        return 0
    except _Reject as error:
        return _reject(error.reason)
    except Exception:
        return _reject("worker_exception")


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except SystemExit:
        raise
    except BaseException:
        try:
            _emit({"version": PROTOCOL_VERSION, "status": "rejected",
                   "reason": "worker_exception"})
        except Exception:
            pass
        sys.exit(1)
