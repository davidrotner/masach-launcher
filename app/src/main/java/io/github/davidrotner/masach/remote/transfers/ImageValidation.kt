package io.github.davidrotner.masach.remote.transfers

import java.io.File
import java.io.InputStream
import java.util.zip.CRC32

/** EXIF orientation values 1..8 with the axis swap needed for display checks. */
enum class JpegOrientation(val exifValue: Int, val swapsAxes: Boolean) {
    NORMAL(1, false),
    FLIP_HORIZONTAL(2, false),
    ROTATE_180(3, false),
    FLIP_VERTICAL(4, false),
    TRANSPOSE(5, true),
    ROTATE_90(6, true),
    TRANSVERSE(7, true),
    ROTATE_270(8, true);

    companion object {
        fun fromExif(value: Int): JpegOrientation? =
            values().firstOrNull { it.exifValue == value }
    }
}

data class ParsedImageHeader(
    val mediaType: TransferMediaType,
    val width: Int,
    val height: Int,
    val orientation: JpegOrientation = JpegOrientation.NORMAL,
) {
    init {
        require(width in 1..TransferContract.MAX_IMAGE_SIDE) { "width" }
        require(height in 1..TransferContract.MAX_IMAGE_SIDE) { "height" }
        require(width.toLong() * height.toLong() <= TransferContract.IMAGE_MAX_PIXELS) { "pixels" }
    }
}

sealed interface ImageHeaderResult {
    data class Valid(val header: ParsedImageHeader) : ImageHeaderResult
    data class Invalid(val failure: TransferFailureCode) : ImageHeaderResult
}

/** Bounded power-of-two decode plan for the display-sized image. */
data class BoundedDecodePlan(
    val sampleSize: Int,
    val sourceWidth: Int,
    val sourceHeight: Int,
    val decodedWidthCeiling: Int,
    val decodedHeightCeiling: Int,
) {
    init {
        require(sampleSize >= 1 && sampleSize and (sampleSize - 1) == 0) { "sampleSize" }
    }
}

/**
 * Pure structural JPEG/PNG guard and bounded decode plan. It never decodes
 * pixels, never trusts the declared MIME alone, and rejects fake/HTML/APK/
 * archive files, wrong magic, malformed headers, bad PNG CRCs, oversize
 * dimensions and unsupported PNG color/bit-depth combinations.
 */
object TransferImageValidator {
    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )
    private val PNG_ALLOWED_BIT_DEPTHS = setOf(1, 2, 4, 8, 16)
    private val PNG_ALLOWED_COLOR_TYPES = setOf(0, 2, 3, 4, 6)
    private val JPEG_SOF_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3,
        0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB,
        0xCD, 0xCE, 0xCF,
    )

    fun parseHeader(prefix: ByteArray, expected: TransferMediaType): ImageHeaderResult {
        val actual = detectMagic(prefix)
            ?: return ImageHeaderResult.Invalid(TransferFailureCode.MIME_MAGIC_MISMATCH)
        if (actual != expected) {
            return ImageHeaderResult.Invalid(TransferFailureCode.MIME_MAGIC_MISMATCH)
        }
        return when (expected) {
            TransferMediaType.PNG -> parsePng(prefix)
            TransferMediaType.JPEG -> parseJpeg(prefix)
        }
    }

    private fun detectMagic(bytes: ByteArray): TransferMediaType? {
        if (bytes.size >= 8 && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] }) {
            return TransferMediaType.PNG
        }
        if (bytes.size >= 2 && u8(bytes[0]) == 0xFF && u8(bytes[1]) == 0xD8) {
            return TransferMediaType.JPEG
        }
        return null
    }

    private fun parsePng(data: ByteArray): ImageHeaderResult {
        if (data.size < 33) return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        if (!PNG_SIGNATURE.indices.all { data[it] == PNG_SIGNATURE[it] }) {
            return ImageHeaderResult.Invalid(TransferFailureCode.MIME_MAGIC_MISMATCH)
        }
        val length = u32(data, 8)
        if (length != 13L) return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        if (data[12] != 'I'.code.toByte() || data[13] != 'H'.code.toByte() ||
            data[14] != 'D'.code.toByte() || data[15] != 'R'.code.toByte()
        ) {
            return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        }
        val width = u32(data, 16)
        val height = u32(data, 20)
        if (width < 1L || height < 1L || width > Int.MAX_VALUE || height > Int.MAX_VALUE) {
            return ImageHeaderResult.Invalid(TransferFailureCode.INVALID_DIMENSIONS)
        }
        val bitDepth = u8(data[24])
        val colorType = u8(data[25])
        val compression = u8(data[26])
        val filter = u8(data[27])
        val interlace = u8(data[28])
        if (bitDepth !in PNG_ALLOWED_BIT_DEPTHS ||
            colorType !in PNG_ALLOWED_COLOR_TYPES ||
            compression != 0 || filter != 0 || interlace !in 0..1
        ) {
            return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        }
        val crc = CRC32()
        crc.update(data, 12, 17)
        val expectedCrc = u32(data, 29)
        if (crc.value != expectedCrc) {
            return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        }
        if (!dimensionsWithinGuard(width, height)) {
            return ImageHeaderResult.Invalid(TransferFailureCode.INVALID_DIMENSIONS)
        }
        return ImageHeaderResult.Valid(
            ParsedImageHeader(
                mediaType = TransferMediaType.PNG,
                width = width.toInt(),
                height = height.toInt(),
            )
        )
    }

    private fun parseJpeg(data: ByteArray): ImageHeaderResult {
        if (data.size < 4) return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
        var index = 2
        var width = -1
        var height = -1
        var orientation = JpegOrientation.NORMAL
        while (index < data.size) {
            if (index + 2 > data.size || u8(data[index]) != 0xFF) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            while (index < data.size && u8(data[index]) == 0xFF) index++
            if (index >= data.size) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            val marker = u8(data[index])
            index++
            if (marker == 0xD9) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            if (marker == 0x01 || marker in 0xD0..0xD7) continue
            if (marker == 0xDA) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            if (index + 2 > data.size) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            val segmentLength = u16(data, index)
            if (segmentLength < 2) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            val segmentEnd = index + segmentLength
            if (segmentEnd > data.size) {
                return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
            }
            val contentStart = index + 2
            if (marker in JPEG_SOF_MARKERS) {
                if (segmentLength < 8) {
                    return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
                }
                val precision = u8(data[contentStart])
                if (precision !in 2..16) {
                    return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
                }
                val components = u8(data[contentStart + 5])
                if (components !in 1..4 || segmentLength != 8 + 3 * components) {
                    return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
                }
                height = u16(data, contentStart + 1)
                width = u16(data, contentStart + 3)
                if (width < 1 || height < 1) {
                    return ImageHeaderResult.Invalid(TransferFailureCode.INVALID_DIMENSIONS)
                }
                if (!dimensionsWithinGuard(width.toLong(), height.toLong())) {
                    return ImageHeaderResult.Invalid(TransferFailureCode.INVALID_DIMENSIONS)
                }
            } else if (marker == 0xE1) {
                val exif = parseExifOrientation(data, contentStart, segmentEnd)
                when (exif) {
                    is ExifOrientationResult.Parsed -> orientation = exif.orientation
                    is ExifOrientationResult.Malformed ->
                        return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
                    is ExifOrientationResult.NotExif -> Unit
                }
            }
            index = segmentEnd
            if (width > 0 && height > 0 && marker in JPEG_SOF_MARKERS) {
                // SOF carries dimensions; EXIF APP1 must appear before SOF.
                return ImageHeaderResult.Valid(
                    ParsedImageHeader(
                        mediaType = TransferMediaType.JPEG,
                        width = width,
                        height = height,
                        orientation = orientation,
                    )
                )
            }
        }
        return ImageHeaderResult.Invalid(TransferFailureCode.MALFORMED_IMAGE)
    }

    private sealed interface ExifOrientationResult {
        data class Parsed(val orientation: JpegOrientation) : ExifOrientationResult
        data class NotExif(val unused: Unit = Unit) : ExifOrientationResult
        data class Malformed(val reason: String = "exif") : ExifOrientationResult
    }

    private fun parseExifOrientation(
        data: ByteArray,
        start: Int,
        end: Int,
    ): ExifOrientationResult {
        val minHeader = 6
        if (end - start < minHeader) return ExifOrientationResult.NotExif()
        val isExif = data[start] == 'E'.code.toByte() &&
            data[start + 1] == 'x'.code.toByte() &&
            data[start + 2] == 'i'.code.toByte() &&
            data[start + 3] == 'f'.code.toByte() &&
            data[start + 4] == 0.toByte() &&
            data[start + 5] == 0.toByte()
        if (!isExif) return ExifOrientationResult.NotExif()

        val tiffStart = start + 6
        val tiffEnd = end
        if (tiffEnd - tiffStart < 8) return ExifOrientationResult.Malformed()
        val little: Boolean
        when {
            data[tiffStart] == 'I'.code.toByte() && data[tiffStart + 1] == 'I'.code.toByte() -> little = true
            data[tiffStart] == 'M'.code.toByte() && data[tiffStart + 1] == 'M'.code.toByte() -> little = false
            else -> return ExifOrientationResult.Malformed()
        }
        if (u16Exif(data, tiffStart + 2, little) != 42) return ExifOrientationResult.Malformed()
        val ifdOffsetLong = u32Exif(data, tiffStart + 4, little)
        if (ifdOffsetLong < 8 || ifdOffsetLong > Int.MAX_VALUE) return ExifOrientationResult.Malformed()
        val ifdStart = tiffStart + ifdOffsetLong.toInt()
        if (ifdStart < tiffStart || ifdStart + 2 > tiffEnd) return ExifOrientationResult.Malformed()
        val entryCount = u16Exif(data, ifdStart, little)
        if (entryCount > 1_024) return ExifOrientationResult.Malformed()
        var entriesStart = ifdStart + 2
        if (entriesStart + entryCount * 12L > tiffEnd) return ExifOrientationResult.Malformed()
        var orientation = JpegOrientation.NORMAL
        for (i in 0 until entryCount) {
            val entry = entriesStart + i * 12
            val tag = u16Exif(data, entry, little)
            if (tag == 0x0112) {
                val type = u16Exif(data, entry + 2, little)
                val count = u32Exif(data, entry + 4, little)
                if (type != 3 || count != 1L) return ExifOrientationResult.Malformed()
                val value = u16Exif(data, entry + 8, little)
                orientation = JpegOrientation.fromExif(value) ?: return ExifOrientationResult.Malformed()
                return ExifOrientationResult.Parsed(orientation)
            }
        }
        return ExifOrientationResult.Parsed(orientation)
    }

    private fun dimensionsWithinGuard(width: Long, height: Long): Boolean {
        if (width < 1L || height < 1L) return false
        if (width > TransferContract.MAX_IMAGE_SIDE.toLong() ||
            height > TransferContract.MAX_IMAGE_SIDE.toLong()
        ) {
            return false
        }
        return width <= Long.MAX_VALUE / height && width * height <= TransferContract.IMAGE_MAX_PIXELS
    }

    fun planBoundedDecode(
        width: Int,
        height: Int,
        maxSide: Int = TransferContract.DECODED_MAX_SIDE,
        maxPixels: Long = TransferContract.DECODED_MAX_PIXELS,
    ): BoundedDecodePlan {
        require(width in 1..TransferContract.MAX_IMAGE_SIDE) { "width" }
        require(height in 1..TransferContract.MAX_IMAGE_SIDE) { "height" }
        require(width.toLong() * height.toLong() <= TransferContract.IMAGE_MAX_PIXELS) { "pixels" }
        var sample = 1
        while (sample <= 1 shl 20) {
            val decodedWidth = ceilDiv(width, sample)
            val decodedHeight = ceilDiv(height, sample)
            if (decodedWidth <= maxSide &&
                decodedHeight <= maxSide &&
                decodedWidth.toLong() * decodedHeight.toLong() <= maxPixels
            ) {
                return BoundedDecodePlan(
                    sampleSize = sample,
                    sourceWidth = width,
                    sourceHeight = height,
                    decodedWidthCeiling = decodedWidth,
                    decodedHeightCeiling = decodedHeight,
                )
            }
            sample *= 2
        }
        throw IllegalArgumentException("decode_plan_unbounded")
    }

    /**
     * Validates a decoder result against the header and sample plan. The
     * decoder must produce the final orientation-applied dimensions; either
     * floor or ceiling division per axis is accepted because platform decoders
     * differ by at most one pixel when sampling.
     */
    fun decodedDimensionsMatch(
        header: ParsedImageHeader,
        plan: BoundedDecodePlan,
        decodedWidth: Int,
        decodedHeight: Int,
    ): Boolean {
        if (decodedWidth < 1 || decodedHeight < 1) return false
        if (decodedWidth.toLong() * decodedHeight.toLong() > TransferContract.DECODED_MAX_PIXELS) {
            return false
        }
        val expectedWidth = if (header.orientation.swapsAxes) header.height else header.width
        val expectedHeight = if (header.orientation.swapsAxes) header.width else header.height
        val minWidth = floorDiv(expectedWidth, plan.sampleSize).coerceAtLeast(1)
        val maxWidth = ceilDiv(expectedWidth, plan.sampleSize)
        val minHeight = floorDiv(expectedHeight, plan.sampleSize).coerceAtLeast(1)
        val maxHeight = ceilDiv(expectedHeight, plan.sampleSize)
        return decodedWidth in minWidth..maxWidth && decodedHeight in minHeight..maxHeight
    }

    private fun u8(byte: Byte): Int = byte.toInt() and 0xFF

    private fun u16(data: ByteArray, offset: Int): Int =
        (u8(data[offset]) shl 8) or u8(data[offset + 1])

    private fun u32(data: ByteArray, offset: Int): Long =
        (u8(data[offset]).toLong() shl 24) or
            (u8(data[offset + 1]).toLong() shl 16) or
            (u8(data[offset + 2]).toLong() shl 8) or
            u8(data[offset + 3]).toLong()

    private fun u16Exif(data: ByteArray, offset: Int, little: Boolean): Int =
        if (little) {
            u8(data[offset]) or (u8(data[offset + 1]) shl 8)
        } else {
            (u8(data[offset]) shl 8) or u8(data[offset + 1])
        }

    private fun u32Exif(data: ByteArray, offset: Int, little: Boolean): Long =
        if (little) {
            u8(data[offset]).toLong() or
                (u8(data[offset + 1]).toLong() shl 8) or
                (u8(data[offset + 2]).toLong() shl 16) or
                (u8(data[offset + 3]).toLong() shl 24)
        } else {
            (u8(data[offset]).toLong() shl 24) or
                (u8(data[offset + 1]).toLong() shl 16) or
                (u8(data[offset + 2]).toLong() shl 8) or
                u8(data[offset + 3]).toLong()
        }

    private fun ceilDiv(value: Int, divisor: Int): Int = (value + divisor - 1) / divisor

    private fun floorDiv(value: Int, divisor: Int): Int = value / divisor
}

/** Decoder seam; production is Android BitmapFactory with bounded sampling. */
interface TransferImageDecoder {
    fun decode(
        file: File,
        mediaType: TransferMediaType,
        width: Int,
        height: Int,
        orientation: JpegOrientation,
    ): DecodedTransferImage
}

class TransferImageDecodeException(val reason: String = "decode_failed") : Exception(reason) {
    override fun toString(): String = "TransferImageDecodeException(reason=$reason)"
}

/** Android wrapper that synchronously recycles the bitmap on [close]. */
class AndroidDecodedTransferImage(
    val bitmap: android.graphics.Bitmap,
    override val width: Int,
    override val height: Int,
) : DecodedTransferImage {
    private val lock = Any()
    private var closed = false

    val isRecycled: Boolean
        get() = synchronized(lock) { closed || bitmap.isRecycled }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}

/**
 * Production bounded JPEG/PNG decoder. Bounds-only first, exact header/dimension
 * and MIME agreement, sampled decode capped to [TransferContract.DECODED_MAX_SIDE]
 * and [TransferContract.DECODED_MAX_PIXELS], then EXIF orientation applied.
 * Any malformed, truncated or out-of-memory image fails closed.
 */
class AndroidTransferImageDecoder : TransferImageDecoder {
    override fun decode(
        file: File,
        mediaType: TransferMediaType,
        width: Int,
        height: Int,
        orientation: JpegOrientation,
    ): DecodedTransferImage {
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, bounds)
        } catch (_: OutOfMemoryError) {
            throw TransferImageDecodeException("bounds_oom")
        } catch (_: Exception) {
            throw TransferImageDecodeException("bounds_failed")
        }
        if (bounds.outWidth != width || bounds.outHeight != height) {
            throw TransferImageDecodeException("dimension_mismatch")
        }
        if (!bounds.outMimeType.equals(mediaType.wire, ignoreCase = true)) {
            throw TransferImageDecodeException("mime_mismatch")
        }
        val header = ParsedImageHeader(mediaType, width, height, orientation)
        val plan = TransferImageValidator.planBoundedDecode(width, height)
        val options = android.graphics.BitmapFactory.Options().apply {
            inSampleSize = plan.sampleSize
            inScaled = false
            inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
        }
        val raw: android.graphics.Bitmap? = try {
            android.graphics.BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Exception) {
            null
        }
        if (raw == null) throw TransferImageDecodeException("decode_failed")
        try {
            val rotated = applyOrientation(raw, orientation)
            if (rotated !== raw) raw.recycle()
            if (!TransferImageValidator.decodedDimensionsMatch(
                    header,
                    plan,
                    rotated.width,
                    rotated.height,
                )
            ) {
                rotated.recycle()
                throw TransferImageDecodeException("decoded_size_invalid")
            }
            return AndroidDecodedTransferImage(rotated, rotated.width, rotated.height)
        } catch (e: TransferImageDecodeException) {
            if (!raw.isRecycled) raw.recycle()
            throw e
        } catch (_: OutOfMemoryError) {
            if (!raw.isRecycled) raw.recycle()
            throw TransferImageDecodeException("transform_oom")
        } catch (_: Exception) {
            if (!raw.isRecycled) raw.recycle()
            throw TransferImageDecodeException("transform_failed")
        }
    }

    private fun applyOrientation(
        bitmap: android.graphics.Bitmap,
        orientation: JpegOrientation,
    ): android.graphics.Bitmap {
        if (orientation == JpegOrientation.NORMAL) return bitmap
        val matrix = android.graphics.Matrix()
        when (orientation) {
            JpegOrientation.NORMAL -> Unit
            JpegOrientation.FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
            JpegOrientation.ROTATE_180 -> matrix.setRotate(180f)
            JpegOrientation.FLIP_VERTICAL -> matrix.setScale(1f, -1f)
            JpegOrientation.TRANSPOSE -> {
                matrix.setRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            JpegOrientation.ROTATE_90 -> matrix.setRotate(90f)
            JpegOrientation.TRANSVERSE -> {
                matrix.setRotate(-90f)
                matrix.postScale(-1f, 1f)
            }
            JpegOrientation.ROTATE_270 -> matrix.setRotate(-90f)
        }
        return android.graphics.Bitmap.createBitmap(
            bitmap,
            0,
            0,
            bitmap.width,
            bitmap.height,
            matrix,
            true,
        )
    }
}

/** Bounded file prefix read for the header guard (never loads the whole file). */
internal fun readBoundedPrefix(file: File, maxBytes: Int): ByteArray {
    require(maxBytes > 0) { "maxBytes" }
    file.inputStream().use { input ->
        return readBoundedPrefix(input, maxBytes)
    }
}

internal fun readBoundedPrefix(input: InputStream, maxBytes: Int): ByteArray {
    require(maxBytes > 0) { "maxBytes" }
    val buffer = ByteArray(maxBytes)
    var total = 0
    while (total < buffer.size) {
        val read = input.read(buffer, total, buffer.size - total)
        if (read < 0) break
        if (read == 0) continue
        total += read
    }
    return buffer.copyOf(total)
}
