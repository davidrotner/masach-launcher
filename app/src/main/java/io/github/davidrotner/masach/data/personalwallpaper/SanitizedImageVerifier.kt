package io.github.davidrotner.masach.data.personalwallpaper

import java.util.zip.CRC32

sealed interface SanitizedImageCheck {
    data class Valid(
        val format: PersonalWallpaperFormat,
        val width: Int,
        val height: Int,
        val byteCount: Int,
    ) : SanitizedImageCheck

    data class Invalid(val failure: PersonalWallpaperFailure) : SanitizedImageCheck
}

/**
 * Fail-closed structural verifier for sanitized personal-wallpaper output.
 *
 * It rejects any EXIF/XMP/IPTC/comment APPn marker in JPEG, all PNG text/eXIf/
 * time/unknown ancillary chunks, trailing bytes, wrong dimensions and images
 * above the storage bounds. It intentionally has a narrow allowlist rather
 * than trying to identify known metadata fields.
 */
object SanitizedImageVerifier {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val PNG_ALLOWED_CHUNKS = setOf("IHDR", "PLTE", "tRNS", "IDAT", "IEND")
    private val JPEG_SOF_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3,
        0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB,
        0xCD, 0xCE, 0xCF,
    )

    fun verify(
        bytes: ByteArray,
        expectedFormat: PersonalWallpaperFormat? = null,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
    ): SanitizedImageCheck {
        if (bytes.isEmpty()) {
            return SanitizedImageCheck.Invalid(PersonalWallpaperFailure.ENCODED_INVALID)
        }
        if (bytes.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES) {
            return SanitizedImageCheck.Invalid(PersonalWallpaperFailure.ENCODED_TOO_LARGE)
        }
        val detected = when {
            startsWith(bytes, PNG_SIGNATURE) -> PersonalWallpaperFormat.PNG
            startsWithJpeg(bytes) -> PersonalWallpaperFormat.JPEG
            else -> null
        } ?: return SanitizedImageCheck.Invalid(PersonalWallpaperFailure.ENCODED_INVALID)
        if (expectedFormat != null && detected != expectedFormat) {
            return SanitizedImageCheck.Invalid(PersonalWallpaperFailure.ENCODED_INVALID)
        }
        val result = when (detected) {
            PersonalWallpaperFormat.PNG -> parsePng(bytes, expectedWidth, expectedHeight)
            PersonalWallpaperFormat.JPEG -> parseJpeg(bytes, expectedWidth, expectedHeight)
        }
        return when (result) {
            is DimensionsResult.Valid -> SanitizedImageCheck.Valid(
                format = detected,
                width = result.width,
                height = result.height,
                byteCount = bytes.size,
            )

            is DimensionsResult.Invalid -> SanitizedImageCheck.Invalid(result.failure)
        }
    }

    private sealed interface DimensionsResult {
        data class Valid(val width: Int, val height: Int) : DimensionsResult
        data class Invalid(val failure: PersonalWallpaperFailure) : DimensionsResult
    }

    private fun parsePng(
        bytes: ByteArray,
        expectedWidth: Int?,
        expectedHeight: Int?,
    ): DimensionsResult {
        var pos = 8
        var sawIhdr = false
        var sawPlte = false
        var sawIdat = false
        var sawTrns = false
        var width = 0
        var height = 0
        var chunks = 0
        while (pos < bytes.size) {
            if (pos + 12 > bytes.size) return invalid()
            val lengthLong = u32be(bytes, pos)
            if (lengthLong > Int.MAX_VALUE - 12) return invalid()
            val length = lengthLong.toInt()
            val typeOffset = pos + 4
            val dataStart = pos + 8
            val dataEndLong = dataStart.toLong() + length.toLong()
            if (dataEndLong + 4L > bytes.size.toLong()) return invalid()
            val dataEnd = dataEndLong.toInt()
            val type = ascii(bytes, typeOffset, 4) ?: return invalid()
            if (type !in PNG_ALLOWED_CHUNKS) return invalid()
            if (chunks == 0 && type != "IHDR") return invalid()
            val crc = CRC32()
            crc.update(bytes, typeOffset, 4 + length)
            val storedCrc = u32be(bytes, dataEnd)
            if (crc.value != storedCrc) return invalid()
            when (type) {
                "IHDR" -> {
                    if (sawIhdr || length != 13) return invalid()
                    val w = u32be(bytes, dataStart)
                    val h = u32be(bytes, dataStart + 4)
                    if (w < 1L || h < 1L || w > PersonalWallpaperLimits.MAX_SIDE.toLong() ||
                        h > PersonalWallpaperLimits.MAX_SIDE.toLong()
                    ) {
                        return invalid()
                    }
                    if (w * h > PersonalWallpaperLimits.MAX_PIXELS) return invalid()
                    val bitDepth = u8(bytes, dataStart + 8)
                    val colorType = u8(bytes, dataStart + 9)
                    val compression = u8(bytes, dataStart + 10)
                    val filter = u8(bytes, dataStart + 11)
                    val interlace = u8(bytes, dataStart + 12)
                    val depthValid = when (colorType) {
                        0 -> bitDepth in setOf(1, 2, 4, 8, 16)
                        2, 4, 6 -> bitDepth in setOf(8, 16)
                        3 -> bitDepth in setOf(1, 2, 4, 8)
                        else -> false
                    }
                    if (!depthValid || compression != 0 || filter != 0 || interlace !in 0..1) {
                        return invalid()
                    }
                    width = w.toInt()
                    height = h.toInt()
                    if (expectedWidth != null && expectedWidth != width) return invalid()
                    if (expectedHeight != null && expectedHeight != height) return invalid()
                    sawIhdr = true
                }

                "PLTE" -> {
                    if (!sawIhdr || sawIdat || sawPlte || length < 3 || length > 768 || length % 3 != 0) {
                        return invalid()
                    }
                    sawPlte = true
                }

                "tRNS" -> {
                    if (!sawIhdr || sawIdat || sawTrns) return invalid()
                    sawTrns = true
                }

                "IDAT" -> {
                    if (!sawIhdr) return invalid()
                    sawIdat = true
                }

                "IEND" -> {
                    if (!sawIhdr || !sawIdat || length != 0) return invalid()
                    pos = dataEnd + 4
                    if (pos != bytes.size) return invalid()
                    return DimensionsResult.Valid(width, height)
                }
            }
            pos = dataEnd + 4
            chunks++
            if (chunks > MAX_CHUNKS) return invalid()
        }
        return invalid()
    }

    private fun parseJpeg(
        bytes: ByteArray,
        expectedWidth: Int?,
        expectedHeight: Int?,
    ): DimensionsResult {
        var pos = 2
        var width = 0
        var height = 0
        var sawSof = false
        var sawSos = false
        var markers = 0
        while (true) {
            if (markers++ > MAX_MARKERS) return invalid()
            if (pos + 2 > bytes.size) return invalid()
            if (u8(bytes, pos) != 0xFF) return invalid()
            while (pos < bytes.size && u8(bytes, pos) == 0xFF) pos++
            if (pos >= bytes.size) return invalid()
            val marker = u8(bytes, pos)
            pos++
            when {
                marker == 0xD9 -> {
                    if (!sawSof || !sawSos || pos != bytes.size) return invalid()
                    return DimensionsResult.Valid(width, height)
                }

                marker == 0xD8 -> return invalid()
                marker == 0x01 || marker in 0xD0..0xD7 -> Unit
                marker == 0xFE -> return invalid() // JPEG comment
                marker in 0xE0..0xEF -> {
                    val segment = readSegment(bytes, pos) ?: return invalid()
                    // Only a minimal JFIF APP0 is allowed; APP1..APP15 (EXIF,
                    // XMP, IPTC, ICC, etc.) are rejected outright.
                    if (marker != 0xE0 || !isCleanJfif(bytes, segment)) return invalid()
                    pos = segment.next
                }

                marker == 0xDA -> {
                    if (!sawSof) return invalid()
                    val segment = readSegment(bytes, pos) ?: return invalid()
                    if (segment.length < 6) return invalid()
                    val components = u8(bytes, segment.payloadStart)
                    if (components < 1 || components > 4) return invalid()
                    if (segment.length != 6 + 2 * components) return invalid()
                    pos = segment.next
                    sawSos = true
                    pos = scanEntropy(bytes, pos)
                    if (pos < 0) return invalid()
                }

                marker in JPEG_SOF_MARKERS -> {
                    if (sawSof) return invalid()
                    val segment = readSegment(bytes, pos) ?: return invalid()
                    if (segment.length < 8) return invalid()
                    val precision = u8(bytes, segment.payloadStart)
                    val h = (u8(bytes, segment.payloadStart + 1) shl 8) or
                        u8(bytes, segment.payloadStart + 2)
                    val w = (u8(bytes, segment.payloadStart + 3) shl 8) or
                        u8(bytes, segment.payloadStart + 4)
                    val componentCount = u8(bytes, segment.payloadStart + 5)
                    if (precision !in 2..16 || componentCount !in 1..4 ||
                        segment.length != 8 + 3 * componentCount
                    ) {
                        return invalid()
                    }
                    if (w !in 1..PersonalWallpaperLimits.MAX_SIDE ||
                        h !in 1..PersonalWallpaperLimits.MAX_SIDE ||
                        w.toLong() * h.toLong() > PersonalWallpaperLimits.MAX_PIXELS
                    ) {
                        return invalid()
                    }
                    if (expectedWidth != null && expectedWidth != w) return invalid()
                    if (expectedHeight != null && expectedHeight != h) return invalid()
                    width = w
                    height = h
                    sawSof = true
                    pos = segment.next
                }

                marker == 0xDB || marker == 0xC4 || marker == 0xCC || marker == 0xDD -> {
                    val segment = readSegment(bytes, pos) ?: return invalid()
                    if (segment.length < 2) return invalid()
                    pos = segment.next
                }

                else -> return invalid()
            }
        }
    }

    private class JpegSegment(
        val length: Int,
        val payloadStart: Int,
        val next: Int,
    )

    private fun readSegment(bytes: ByteArray, pos: Int): JpegSegment? {
        if (pos + 2 > bytes.size) return null
        val length = (u8(bytes, pos) shl 8) or u8(bytes, pos + 1)
        if (length < 2 || pos.toLong() + length.toLong() > bytes.size.toLong()) return null
        return JpegSegment(
            length = length,
            payloadStart = pos + 2,
            next = pos + length,
        )
    }

    private fun isCleanJfif(bytes: ByteArray, segment: JpegSegment): Boolean {
        val start = segment.payloadStart
        if (segment.length - 2 < 5) return false
        if (u8(bytes, start) != 'J'.code || u8(bytes, start + 1) != 'F'.code ||
            u8(bytes, start + 2) != 'I'.code || u8(bytes, start + 3) != 'F'.code ||
            u8(bytes, start + 4) != 0
        ) {
            return false
        }
        // APP0 must not carry an arbitrary trailing payload disguised as JFIF.
        return segment.length - 2 in 14..16
    }

    /** Returns the index of the next non-stuffed/non-restart marker, or -1. */
    private fun scanEntropy(bytes: ByteArray, start: Int): Int {
        var pos = start
        while (pos < bytes.size) {
            val b = u8(bytes, pos)
            pos++
            if (b != 0xFF) continue
            val markerStart = pos - 1
            if (pos >= bytes.size) return -1
            var next = u8(bytes, pos)
            while (next == 0xFF) {
                pos++
                if (pos >= bytes.size) return -1
                next = u8(bytes, pos)
            }
            pos++
            when {
                next == 0x00 -> continue
                next in 0xD0..0xD7 -> continue
                else -> return markerStart
            }
        }
        return -1
    }

    private fun startsWithJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 2 && u8(bytes, 0) == 0xFF && u8(bytes, 1) == 0xD8

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
        return true
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String? {
        if (offset < 0 || length < 0 || offset + length > bytes.size) return null
        val chars = CharArray(length)
        for (i in 0 until length) {
            val b = u8(bytes, offset + i)
            if (b !in 0x20..0x7E) return null
            chars[i] = b.toChar()
        }
        return String(chars)
    }

    private fun invalid(): DimensionsResult =
        DimensionsResult.Invalid(PersonalWallpaperFailure.ENCODED_INVALID)

    private fun u8(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xFF

    private fun u32be(bytes: ByteArray, offset: Int): Long =
        (u8(bytes, offset).toLong() shl 24) or
            (u8(bytes, offset + 1).toLong() shl 16) or
            (u8(bytes, offset + 2).toLong() shl 8) or
            u8(bytes, offset + 3).toLong()

    private const val MAX_CHUNKS = 1_000_000
    private const val MAX_MARKERS = 200_000
}
