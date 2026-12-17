package io.github.davidrotner.masach.data.personalwallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.SystemClock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File

/** Pure path helper so callers/tests can verify the no-backup root without Context. */
object PersonalWallpaperStoragePaths {
    const val ROOT_DIRECTORY_NAME = "personal-wallpaper"

    fun underNoBackup(noBackupFilesDir: File): File =
        File(noBackupFilesDir, ROOT_DIRECTORY_NAME)
}

/**
 * Android production clock: elapsedRealtime is monotonic and advances during
 * deep sleep, so preview/confirmation deadlines cannot be moved by wall-clock
 * changes.
 */
object AndroidElapsedRealtimeClock : MonotonicClock {
    override fun nowMs(): Long = SystemClock.elapsedRealtime()
}

/**
 * Android re-encoder: receives already-oriented opaque pixels and compresses
 * them to a bare JPEG (or PNG) with no EXIF/GPS/text. The core pipeline still
 * runs [SanitizedImageVerifier] on the result and rejects any metadata/oversize
 * output before anything is staged.
 */
class AndroidBitmapSanitizedEncoder(
    private val format: PersonalWallpaperFormat = PersonalWallpaperFormat.JPEG,
    jpegQuality: Int = 90,
) : SanitizedWallpaperEncoder {
    private val quality = jpegQuality.coerceIn(70, 95)

    override fun encode(oriented: WallpaperPixels): EncodedWallpaperImage? {
        val pixels = oriented.copyArgb()
        val bitmap = try {
            Bitmap.createBitmap(pixels, oriented.width, oriented.height, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            pixels.fill(0)
        } ?: return null
        return try {
            val output = ByteArrayOutputStream()
            val compressFormat = when (format) {
                PersonalWallpaperFormat.PNG -> Bitmap.CompressFormat.PNG
                PersonalWallpaperFormat.JPEG -> Bitmap.CompressFormat.JPEG
            }
            val ok = try {
                bitmap.compress(compressFormat, quality, output)
            } catch (_: Exception) {
                false
            } catch (_: OutOfMemoryError) {
                false
            }
            if (!ok) {
                output.reset()
                null
            } else {
                EncodedWallpaperImage(format = format, bytes = output.toByteArray())
            }
        } finally {
            bitmap.recycle()
        }
    }
}

/**
 * Bounded Android decoder for the optional encrypted backup/restore path.
 * Bounds are checked before any full allocation; decode is full-resolution
 * only within the fixed pixel budget. The returned grid does NOT have the
 * orientation applied yet so the core pipeline applies it exactly once.
 */
class AndroidBoundedWallpaperDecoder : BoundedWallpaperDecoder {
    override fun decode(encoded: ByteArray): DecodedWallpaperPixels? {
        if (encoded.isEmpty() || encoded.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES) return null
        val isJpeg = encoded.size >= 2 &&
            (encoded[0].toInt() and 0xFF) == 0xFF &&
            (encoded[1].toInt() and 0xFF) == 0xD8
        val isPng = encoded.size >= 8 &&
            (encoded[0].toInt() and 0xFF) == 0x89 &&
            encoded[1] == 0x50.toByte() && encoded[2] == 0x4E.toByte() &&
            encoded[3] == 0x47.toByte()
        if (!isJpeg && !isPng) return null

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        } catch (_: Exception) {
            return null
        } catch (_: OutOfMemoryError) {
            return null
        }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width !in 1..PersonalWallpaperLimits.MAX_SIDE ||
            height !in 1..PersonalWallpaperLimits.MAX_SIDE ||
            width.toLong() * height.toLong() > PersonalWallpaperLimits.MAX_PIXELS
        ) {
            return null
        }
        val mime = bounds.outMimeType
        if (!mime.equals(if (isJpeg) "image/jpeg" else "image/png", ignoreCase = true)) {
            return null
        }
        val orientation = if (isJpeg) {
            val value = try {
                ExifInterface(ByteArrayInputStream(encoded))
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } catch (_: Exception) {
                return null
            }
            PersonalWallpaperOrientation.fromExif(value) ?: return null
        } else {
            PersonalWallpaperOrientation.NORMAL
        }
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
        return try {
            if (bitmap.width != width || bitmap.height != height) return null
            val argb = IntArray(width * height)
            bitmap.getPixels(argb, 0, width, 0, 0, width, height)
            try {
                val pixels = WallpaperPixels.fromVerified(width, height, argb)
                    ?: return null
                DecodedWallpaperPixels(pixels = pixels, orientation = orientation)
            } finally {
                argb.fill(0)
            }
        } finally {
            bitmap.recycle()
        }
    }
}

/** Android production wiring helper; storage always lives under noBackupFilesDir. */
object AndroidPersonalWallpaper {
    fun rootDirectory(context: Context): File =
        PersonalWallpaperStoragePaths.underNoBackup(context.applicationContext.noBackupFilesDir)

    fun fileBackend(context: Context): PersonalWallpaperFileBackend =
        JavaPersonalWallpaperFileBackend(rootDirectory(context))

    fun storage(
        context: Context,
        profilePort: PersonalWallpaperProfilePort,
        tokens: PersonalWallpaperTokenSource = SecureRandomPersonalWallpaperTokens(),
    ): PersonalWallpaperStorage = PersonalWallpaperStorage(
        backend = fileBackend(context),
        profilePort = profilePort,
        tokens = tokens,
    )

    fun controller(
        context: Context,
        profilePort: PersonalWallpaperProfilePort,
        lifecycle: PersonalWallpaperLifecycleProvider,
        encoder: SanitizedWallpaperEncoder = AndroidBitmapSanitizedEncoder(),
        clock: MonotonicClock = AndroidElapsedRealtimeClock,
        tokens: PersonalWallpaperTokenSource = SecureRandomPersonalWallpaperTokens(),
    ): PersonalWallpaperController = PersonalWallpaperController(
        storage = storage(context, profilePort, tokens),
        encoder = encoder,
        lifecycle = lifecycle,
        clock = clock,
        tokens = tokens,
    )
}
