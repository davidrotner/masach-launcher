package io.github.davidrotner.masach.backup.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/**
 * Bounded Android decode check after header/dimension validation.
 *
 * First decodes bounds only, confirms dimensions and MIME agree with the
 * parsed header, then decodes at a power-of-two sample size capped to a small
 * preview (at most 512 px on a side). The resulting bitmap is recycled
 * immediately; a corrupt or unsupported image fails closed.
 */
internal class AndroidWallpaperDecodeVerifier : WallpaperDecodeVerifier {
    override fun canDecode(
        bytes: ByteArray,
        format: BackupWallpaperFormat,
        width: Int,
        height: Int,
    ): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        } catch (_: Exception) {
            return false
        } catch (_: OutOfMemoryError) {
            return false
        }
        if (bounds.outWidth != width || bounds.outHeight != height) return false
        val decodedMime = bounds.outMimeType ?: return false
        if (!decodedMime.equals(format.mimeType, ignoreCase = true)) return false

        var sample = 1
        while (ceilingDiv(width, sample) > MAX_DECODED_SIDE ||
            ceilingDiv(height, sample) > MAX_DECODED_SIDE
        ) {
            if (sample >= MAX_SAMPLE_SIZE) break
            sample *= 2
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inScaled = false
        }
        val bitmap: Bitmap? = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (bitmap == null) return false
        return try {
            val w = bitmap.width
            val h = bitmap.height
            w > 0 && h > 0 &&
                ceilingDiv(width, sample) >= w &&
                ceilingDiv(height, sample) >= h &&
                w.toLong() * h.toLong() <= MAX_DECODED_PIXELS
        } finally {
            bitmap.recycle()
        }
    }

    private fun ceilingDiv(value: Int, divisor: Int): Int =
        (value + divisor - 1) / divisor

    private companion object {
        const val MAX_DECODED_SIDE = 512
        const val MAX_SAMPLE_SIZE = 1 shl 20
        const val MAX_DECODED_PIXELS = 512L * 512L
    }
}
