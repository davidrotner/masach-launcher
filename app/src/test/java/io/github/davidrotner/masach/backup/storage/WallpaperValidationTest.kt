package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperValidationTest {
    private val inspector = PersonalWallpaperInspector()

    private fun invalidFailure(result: WallpaperValidation): BackupStorageFailure {
        assertTrue("Expected Invalid but was $result", result is WallpaperValidation.Invalid)
        return (result as WallpaperValidation.Invalid).failure
    }

    @Test
    fun absentWallpaperIsValidAndEmptyOrOversizeBytesAreRejected() {
        assertEquals(WallpaperValidation.Absent, inspector.validate(null))
        assertEquals(
            BackupStorageFailure.WALLPAPER_SIZE_INVALID,
            invalidFailure(inspector.validate(ByteArray(0))),
        )
        assertEquals(
            BackupStorageFailure.WALLPAPER_SIZE_INVALID,
            invalidFailure(inspector.validate(ByteArray(BackupFormat.MAX_PERSONAL_WALLPAPER_BYTES + 1))),
        )
    }

    @Test
    fun onlyJpegAndPngMagicWithBoundedDimensionsAreAccepted() {
        val validPng = inspector.validate(pngHeaderBytes(1920, 1080))
        assertTrue(validPng is WallpaperValidation.Valid)
        val png = (validPng as WallpaperValidation.Valid).wallpaper
        assertEquals(BackupWallpaperFormat.PNG, png.format)
        assertEquals("image/png", png.format.mimeType)
        assertEquals(1920, png.width)
        assertEquals(1080, png.height)
        assertEquals(pngHeaderBytes(1920, 1080).size, png.byteCount)
        assertEquals(1920L * 1080L, png.pixelCount)

        val validJpeg = inspector.validate(jpegHeaderBytes(1280, 720))
        assertTrue(validJpeg is WallpaperValidation.Valid)
        val jpeg = (validJpeg as WallpaperValidation.Valid).wallpaper
        assertEquals(BackupWallpaperFormat.JPEG, jpeg.format)
        assertEquals("image/jpeg", jpeg.format.mimeType)
        assertEquals(1280, jpeg.width)
        assertEquals(720, jpeg.height)

        assertEquals(
            BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED,
            invalidFailure(inspector.validate("GIF89a".toByteArray() + ByteArray(64))),
        )
        assertEquals(
            BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED,
            invalidFailure(inspector.validate(byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray())),
        )
        assertEquals(
            BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED,
            invalidFailure(inspector.validate("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray())),
        )
    }

    @Test
    fun corruptTruncatedAndImpossibleHeadersAreRejected() {
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(pngHeaderBytes(100, 100).copyOfRange(0, 20))),
        )
        val badPngChunk = pngHeaderBytes(100, 100).copyOf().also { it[11] = 12 }
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(badPngChunk)),
        )
        val zeroPng = pngHeaderBytes(0, 100)
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(zeroPng)),
        )
        val badDepth = pngHeaderBytes(100, 100, bitDepth = 3, colorType = 2)
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(badDepth)),
        )
        val truncatedJpeg = jpegHeaderBytes(100, 100).copyOfRange(0, 8)
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(truncatedJpeg)),
        )
        val noSof = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        assertEquals(
            BackupStorageFailure.WALLPAPER_CORRUPT,
            invalidFailure(inspector.validate(noSof)),
        )
    }

    @Test
    fun dimensionAndPixelBudgetsAreEnforcedBeforeDecode() {
        assertEquals(
            BackupStorageFailure.WALLPAPER_DIMENSIONS_TOO_LARGE,
            invalidFailure(inspector.validate(pngHeaderBytes(PersonalWallpaperInspector.MAX_DIMENSION + 1, 100))),
        )
        assertEquals(
            BackupStorageFailure.WALLPAPER_DIMENSIONS_TOO_LARGE,
            invalidFailure(inspector.validate(jpegHeaderBytes(100, PersonalWallpaperInspector.MAX_DIMENSION + 1))),
        )
        // 4096x2160 exceeds the 4K UHD pixel budget even though each side is <= 4096.
        assertEquals(
            BackupStorageFailure.WALLPAPER_PIXEL_BUDGET_EXCEEDED,
            invalidFailure(inspector.validate(pngHeaderBytes(4096, 2160))),
        )
        // 3840x2160 is exactly at the pixel budget.
        val edge = inspector.validate(pngHeaderBytes(3840, 2160))
        assertTrue(edge is WallpaperValidation.Valid)
    }

    @Test
    fun decodeVerifierRunsOnlyAfterBoundsAndFailuresAreReported() {
        var called = false
        var observedWidth = 0
        var observedHeight = 0
        val inspector = PersonalWallpaperInspector { _, _, width, height ->
            called = true
            observedWidth = width
            observedHeight = height
            true
        }
        assertTrue(inspector.validate(pngHeaderBytes(800, 600)) is WallpaperValidation.Valid)
        assertTrue(called)
        assertEquals(800, observedWidth)
        assertEquals(600, observedHeight)

        called = false
        invalidFailure(inspector.validate(pngHeaderBytes(4096, 2160)))
        assertFalse("Decode verification must not run past the pixel budget", called)

        val rejecting = PersonalWallpaperInspector { _, _, _, _ -> false }
        assertEquals(
            BackupStorageFailure.WALLPAPER_DECODE_FAILED,
            invalidFailure(rejecting.validate(jpegHeaderBytes(640, 360))),
        )
        val throwing = PersonalWallpaperInspector { _, _, _, _ -> throw IllegalArgumentException("bad") }
        assertEquals(
            BackupStorageFailure.WALLPAPER_DECODE_FAILED,
            invalidFailure(throwing.validate(jpegHeaderBytes(640, 360))),
        )
    }
}
