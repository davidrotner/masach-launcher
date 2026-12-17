package io.github.davidrotner.masach.ui.personalwallpaper

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFormat
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLimits
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRecord
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPixels
import io.github.davidrotner.masach.remote.transfers.AndroidDecodedTransferImage
import io.github.davidrotner.masach.remote.transfers.DecodedTransferImage

/** Decoded sanitized image for Home background or the local M1 preview. */
class AndroidPersonalWallpaperHomeImage(
    val bitmap: Bitmap,
    override val width: Int,
    override val height: Int,
) : PersonalWallpaperHomeImage {
    private val lock = Any()
    private var closed = false

    val isRecycled: Boolean
        get() = synchronized(lock) { closed || bitmap.isRecycled }

    override fun recycle() {
        synchronized(lock) {
            if (closed) return
            closed = true
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }
}

/**
 * Bounded Android decoder for sanitized personal-wallpaper bytes. It checks
 * encoded size and bounds before allocating the full bitmap, requires exact
 * format/dimensions and never applies EXIF orientation (stored bytes carry
 * none; M1 orientation is applied once by the core pipeline before encoding).
 */
object AndroidPersonalWallpaperDisplayDecoder : PersonalWallpaperHomeDecoder {
    override fun decode(
        record: PersonalWallpaperRecord,
        sanitizedBytes: ByteArray,
    ): PersonalWallpaperHomeImage? = decodeSanitized(
        encoded = sanitizedBytes,
        format = record.format,
        expectedWidth = record.width,
        expectedHeight = record.height,
    )

    fun decodeSanitized(
        encoded: ByteArray,
        format: PersonalWallpaperFormat,
        expectedWidth: Int,
        expectedHeight: Int,
    ): AndroidPersonalWallpaperHomeImage? {
        if (encoded.isEmpty() || encoded.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES) return null
        if (expectedWidth !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
        if (expectedHeight !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
        if (expectedWidth.toLong() * expectedHeight.toLong() > PersonalWallpaperLimits.MAX_PIXELS) {
            return null
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        } catch (_: Exception) {
            return null
        } catch (_: OutOfMemoryError) {
            return null
        }
        if (bounds.outWidth != expectedWidth || bounds.outHeight != expectedHeight) return null
        if (!bounds.outMimeType.equals(format.mimeType, ignoreCase = true)) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = 1
            inScaled = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = try {
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size, options)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } ?: return null
        if (bitmap.width != expectedWidth || bitmap.height != expectedHeight) {
            if (!bitmap.isRecycled) bitmap.recycle()
            return null
        }
        return AndroidPersonalWallpaperHomeImage(
            bitmap = bitmap,
            width = bitmap.width,
            height = bitmap.height,
        )
    }
}

/**
 * Copies bounded ARGB pixels out of an already verified/decoded M1 transfer
 * image. The transfer decoder has already applied EXIF orientation once, so
 * callers pass NORMAL to the wallpaper pipeline. The decoded image must be the
 * concrete Android wrapper; guest or stale states are rejected before reading.
 */
object AndroidPersonalWallpaperM1Pixels {
    fun fromState(state: io.github.davidrotner.masach.remote.transfers.TransferReceiverState): WallpaperPixels? {
        val source = PersonalWallpaperM1Source.fromState(state) ?: return null
        val image: DecodedTransferImage = state.image ?: return null
        val decoded = image as? AndroidDecodedTransferImage ?: return null
        if (decoded.isRecycled) return null
        val width = decoded.bitmap.width
        val height = decoded.bitmap.height
        if (width != source.width || height != source.height) return null
        if (width !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
        if (height !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
        if (width.toLong() * height.toLong() > PersonalWallpaperLimits.MAX_PIXELS) return null
        val argb = IntArray(width * height)
        return try {
            if (decoded.isRecycled) return null
            decoded.bitmap.getPixels(argb, 0, width, 0, 0, width, height)
            WallpaperPixels.fromVerified(width, height, argb)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            argb.fill(0)
        }
    }
}
