package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupFormat

/** Platform hook that verifies the bounded image really decodes on Android. */
fun interface WallpaperDecodeVerifier {
    fun canDecode(
        bytes: ByteArray,
        format: BackupWallpaperFormat,
        width: Int,
        height: Int,
    ): Boolean

    companion object {
        /** Header-only verifier for platform-independent tests. */
        val ACCEPT: WallpaperDecodeVerifier = WallpaperDecodeVerifier { _, _, _, _ -> true }
    }
}

sealed interface WallpaperValidation {
    data object Absent : WallpaperValidation
    data class Valid(val wallpaper: ValidatedWallpaper) : WallpaperValidation
    data class Invalid(val failure: BackupStorageFailure) : WallpaperValidation
}

/**
 * Validates optional personal wallpaper bytes *before* any bitmap decode.
 *
 * Only JPEG and PNG are accepted (SPEC M3). MIME is derived from magic/header
 * bytes, not a provider-supplied name. Dimensions and the pixel budget are
 * bounded so a low-RAM TV never allocates an unbounded bitmap; after these
 * checks the injected platform verifier may perform a small sampled decode.
 */
class PersonalWallpaperInspector(
    private val decodeVerifier: WallpaperDecodeVerifier = WallpaperDecodeVerifier.ACCEPT,
) {
    fun validate(bytes: ByteArray?): WallpaperValidation {
        if (bytes == null) return WallpaperValidation.Absent
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) {
            return WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_SIZE_INVALID)
        }
        val header = when (val parsed = inspectHeader(bytes)) {
            is HeaderResult.Parsed -> parsed
            is HeaderResult.Invalid -> return WallpaperValidation.Invalid(parsed.failure)
        }
        if (header.width > MAX_DIMENSION.toLong() || header.height > MAX_DIMENSION.toLong()) {
            return WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DIMENSIONS_TOO_LARGE)
        }
        val pixels = header.width * header.height
        if (pixels > MAX_PIXELS) {
            return WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_PIXEL_BUDGET_EXCEEDED)
        }
        val width = header.width.toInt()
        val height = header.height.toInt()
        val decoded = try {
            decodeVerifier.canDecode(bytes, header.format, width, height)
        } catch (_: Exception) {
            false
        } catch (_: OutOfMemoryError) {
            false
        }
        if (!decoded) {
            return WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
        }
        return WallpaperValidation.Valid(
            ValidatedWallpaper(
                format = header.format,
                width = width,
                height = height,
                byteCount = bytes.size,
            ),
        )
    }

    private fun inspectHeader(bytes: ByteArray): HeaderResult {
        return when {
            startsWith(bytes, PNG_SIGNATURE) -> parsePng(bytes)
            startsWithJpeg(bytes) -> parseJpeg(bytes)
            else -> HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED)
        }
    }

    private fun parsePng(bytes: ByteArray): HeaderResult {
        // signature(8) + length(4) + "IHDR"(4) + width(4) + height(4)
        // + bitDepth/color/compression/filter/interlace(5) + crc(4)
        if (bytes.size < 33) return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        if (u32be(bytes, 8) != 13L) return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        if (bytes[12] != 'I'.code.toByte() ||
            bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() ||
            bytes[15] != 'R'.code.toByte()
        ) {
            return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        }
        val width = u32be(bytes, 16)
        val height = u32be(bytes, 20)
        if (width == 0L || height == 0L) {
            return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        }
        val bitDepth = u8(bytes, 24)
        val colorType = u8(bytes, 25)
        val compression = u8(bytes, 26)
        val filter = u8(bytes, 27)
        val interlace = u8(bytes, 28)
        val depthValid = when (colorType) {
            0 -> bitDepth in setOf(1, 2, 4, 8, 16)
            2, 4, 6 -> bitDepth in setOf(8, 16)
            3 -> bitDepth in setOf(1, 2, 4, 8)
            else -> false
        }
        if (!depthValid || compression != 0 || filter != 0 || interlace !in 0..1) {
            return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        }
        return HeaderResult.Parsed(BackupWallpaperFormat.PNG, width, height)
    }

    private fun parseJpeg(bytes: ByteArray): HeaderResult {
        if (bytes.size < 4) return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
        var pos = 2
        while (pos < bytes.size) {
            if (u8(bytes, pos) != 0xFF) {
                return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
            }
            while (pos < bytes.size && u8(bytes, pos) == 0xFF) pos++
            if (pos >= bytes.size) {
                return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
            }
            val marker = u8(bytes, pos)
            pos++
            when {
                marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7 -> Unit
                marker == 0xD9 || marker == 0xDA -> {
                    return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
                }
                else -> {
                    if (pos + 2 > bytes.size) {
                        return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
                    }
                    val length = (u8(bytes, pos) shl 8) or u8(bytes, pos + 1)
                    if (length < 2 || pos + length > bytes.size) {
                        return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
                    }
                    if (isSofMarker(marker)) {
                        if (length < 8) {
                            return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
                        }
                        val precision = u8(bytes, pos + 2)
                        val height = ((u8(bytes, pos + 3) shl 8) or u8(bytes, pos + 4)).toLong()
                        val width = ((u8(bytes, pos + 5) shl 8) or u8(bytes, pos + 6)).toLong()
                        val components = u8(bytes, pos + 7)
                        if (precision == 0 || height == 0L || width == 0L || components !in 1..4) {
                            return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
                        }
                        return HeaderResult.Parsed(BackupWallpaperFormat.JPEG, width, height)
                    }
                    pos += length
                }
            }
        }
        return HeaderResult.Invalid(BackupStorageFailure.WALLPAPER_CORRUPT)
    }

    private fun isSofMarker(marker: Int): Boolean = marker in setOf(
        0xC0, 0xC1, 0xC2, 0xC3,
        0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB,
        0xCD, 0xCE, 0xCF,
    )

    private fun startsWithJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 2 && u8(bytes, 0) == 0xFF && u8(bytes, 1) == 0xD8

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (index in prefix.indices) {
            if (bytes[index] != prefix[index]) return false
        }
        return true
    }

    private fun u8(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xFF

    private fun u32be(bytes: ByteArray, offset: Int): Long =
        (u8(bytes, offset).toLong() shl 24) or
            (u8(bytes, offset + 1).toLong() shl 16) or
            (u8(bytes, offset + 2).toLong() shl 8) or
            u8(bytes, offset + 3).toLong()

    private sealed interface HeaderResult {
        data class Parsed(
            val format: BackupWallpaperFormat,
            val width: Long,
            val height: Long,
        ) : HeaderResult

        data class Invalid(val failure: BackupStorageFailure) : HeaderResult
    }

    companion object {
        const val MAX_BYTES = BackupFormat.MAX_PERSONAL_WALLPAPER_BYTES

        /** Maximum side length accepted for a personal wallpaper. */
        const val MAX_DIMENSION = 4096

        /** 3840x2160 (4K UHD): ARGB_8888 is about 31.6 MiB at this budget. */
        const val MAX_PIXELS = 8_294_400L

        private val PNG_SIGNATURE = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
        )
    }
}
