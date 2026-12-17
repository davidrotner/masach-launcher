package io.github.davidrotner.masach.data.personalwallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWallpaperOrientationAndSanitizerTest {

    @Test
    fun allEightOrientationsTransformPixelsAndPreserveDimensions() {
        val source = WallpaperPixels.fromVerified(2, 3, intArrayOf(0, 1, 2, 3, 4, 5))!!
        data class Expected(
            val dims: Pair<Int, Int>,
            val pixels: IntArray,
        )

        val expected = mapOf(
            PersonalWallpaperOrientation.NORMAL to Expected(2 to 3, intArrayOf(0, 1, 2, 3, 4, 5)),
            PersonalWallpaperOrientation.FLIP_HORIZONTAL to Expected(2 to 3, intArrayOf(1, 0, 3, 2, 5, 4)),
            PersonalWallpaperOrientation.ROTATE_180 to Expected(2 to 3, intArrayOf(5, 4, 3, 2, 1, 0)),
            PersonalWallpaperOrientation.FLIP_VERTICAL to Expected(2 to 3, intArrayOf(4, 5, 2, 3, 0, 1)),
            PersonalWallpaperOrientation.TRANSPOSE to Expected(3 to 2, intArrayOf(0, 2, 4, 1, 3, 5)),
            PersonalWallpaperOrientation.ROTATE_90 to Expected(3 to 2, intArrayOf(4, 2, 0, 5, 3, 1)),
            PersonalWallpaperOrientation.TRANSVERSE to Expected(3 to 2, intArrayOf(5, 3, 1, 4, 2, 0)),
            PersonalWallpaperOrientation.ROTATE_270 to Expected(3 to 2, intArrayOf(1, 3, 5, 0, 2, 4)),
        )

        for ((orientation, want) in expected) {
            val result = applyOrientationOnce(source, orientation)
            assertEquals("width for $orientation", want.dims.first, result.width)
            assertEquals("height for $orientation", want.dims.second, result.height)
            assertArrayEquals("pixels for $orientation", want.pixels, result.copyArgb())
            assertEquals(orientation.exifValue, PersonalWallpaperOrientation.fromExif(orientation.exifValue)?.exifValue)
        }
        // applyOrientationOnce copies the source; it must remain untouched.
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4, 5), source.copyArgb())
        assertNull(PersonalWallpaperOrientation.fromExif(0))
        assertNull(PersonalWallpaperOrientation.fromExif(9))
    }

    @Test
    fun boundsRejectInvalidPixelInputs() {
        assertNull(WallpaperPixels.fromVerified(0, 2, IntArray(0)))
        assertNull(WallpaperPixels.fromVerified(2, 0, IntArray(0)))
        assertNull(WallpaperPixels.fromVerified(4097, 1, IntArray(0)))
        assertNull(WallpaperPixels.fromVerified(2, 2, IntArray(3)))
        // 4096 * 2026 exceeds the 8,294,400 pixel ceiling; bounds are checked first.
        assertNull(WallpaperPixels.fromVerified(4096, 2026, IntArray(0)))
        assertTrue(WallpaperPixels.fromVerified(2, 2, IntArray(4)) != null)
    }

    @Test
    fun orientationAppliedOnceBeforeEncodingAndNeverRotatedOnLoad() {
        val fixture = Fixture()
        val pixels = makePixels(width = 2, height = 3, seed = 1)
        val original = pixels.copyArgb()
        val preview = previewOnly(
            fixture = fixture,
            pixels = pixels,
            orientation = PersonalWallpaperOrientation.ROTATE_90,
        )
        assertEquals(3, fixture.encoder.lastWidth)
        assertEquals(2, fixture.encoder.lastHeight)
        assertEquals(3, preview.width)
        assertEquals(2, preview.height)
        // Controller consumed/zeroed the caller pixel buffer after encoding.
        assertTrue(pixels.copyArgb().all { it == 0 })
        assertFalse(original.all { it == 0 })
        val expectedOriented = applyOrientationOnce(
            WallpaperPixels.fromVerified(2, 3, original)!!,
            PersonalWallpaperOrientation.ROTATE_90,
        ).copyArgb()
        assertArrayEquals(expectedOriented, fixture.encoder.lastPixels)

        val expectedEncoded = pngBytes(3, 2)
        val bytes = (fixture.controller.readPreviewBytes(preview, fixture.owner()) as PreviewBytesResult.Ready).bytes
        assertArrayEquals(expectedEncoded, bytes)
        val confirmed = fixture.controller.confirmPhysically(
            preview,
            fixture.owner(),
            physicalConfirmation(preview, occurredAt = fixture.clock.now),
        ) as PersonalWallpaperConfirmationResult.Confirmed
        val saved = fixture.controller.saveConfirmed(fixture.owner(), confirmed.confirmed)
        assertTrue(saved is PersonalWallpaperSaveResult.Saved)
        // Loading sanitized bytes never re-encodes or rotates them again; the
        // stored bytes have no orientation metadata to apply a second time.
        val loaded = fixture.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        val active = (loaded as ActiveWallpaperLoad.Active).wallpaper
        assertEquals(3, active.record.width)
        assertEquals(2, active.record.height)
        assertArrayEquals(expectedEncoded, active.sanitizedBytes)
        assertEquals(1, fixture.encoder.calls)
    }

    @Test
    fun sanitizerAcceptsCleanPngAndJpegOnly() {
        val png = SanitizedImageVerifier.verify(pngBytes(64, 32), PersonalWallpaperFormat.PNG, 64, 32)
        assertTrue(png is SanitizedImageCheck.Valid)
        assertEquals(64, (png as SanitizedImageCheck.Valid).width)
        assertEquals(32, png.height)
        assertEquals(pngBytes(64, 32).size, png.byteCount)

        val jpegWithJfif = SanitizedImageVerifier.verify(jpegBytes(80, 40), PersonalWallpaperFormat.JPEG, 80, 40)
        assertTrue(jpegWithJfif is SanitizedImageCheck.Valid)
        val jpegWithoutJfif = SanitizedImageVerifier.verify(
            jpegBytes(80, 40, includeJfif = false),
            PersonalWallpaperFormat.JPEG,
            80,
            40,
        )
        assertTrue(jpegWithoutJfif is SanitizedImageCheck.Valid)

        // Wrong declared format / wrong dimensions / non-image bytes fail closed.
        assertInvalid(SanitizedImageVerifier.verify(pngBytes(4, 4), PersonalWallpaperFormat.JPEG))
        assertInvalid(SanitizedImageVerifier.verify(pngBytes(4, 4), PersonalWallpaperFormat.PNG, 5, 4))
        assertInvalid(SanitizedImageVerifier.verify(jpegBytes(4, 4), PersonalWallpaperFormat.JPEG, 4, 5))
        assertInvalid(SanitizedImageVerifier.verify(ByteArray(0)))
        assertInvalid(SanitizedImageVerifier.verify("RIFFxxxxWEBP".toByteArray()))
        assertInvalid(SanitizedImageVerifier.verify(pngBytes(4, 4, trailing = byteArrayOf(1))))
        assertInvalid(SanitizedImageVerifier.verify(jpegBytes(4, 4, trailing = byteArrayOf(1))))
    }

    @Test
    fun sanitizerStripsRejectsAllExifGpsTextAndComments() {
        // PNG text/EXIF/time/unknown chunks, before or after IDAT.
        for (type in listOf("tEXt", "zTXt", "iTXt", "eXIf", "tIME", "iCCP", "pHYs", "gAMA")) {
            val badBefore = pngBytes(16, 16, extraBeforeIdat = listOf(type to "secret".toByteArray()))
            assertInvalid(SanitizedImageVerifier.verify(badBefore, PersonalWallpaperFormat.PNG, 16, 16))
            val badAfter = pngBytes(16, 16, extraAfterIdat = listOf(type to "secret".toByteArray()))
            assertInvalid(SanitizedImageVerifier.verify(badAfter, PersonalWallpaperFormat.PNG, 16, 16))
        }
        // JPEG APP1 (EXIF/GPS/XMP), APP2/APP13 (IPTC/ICC), COM, and fake APP0.
        val exifPayload = "Exif\u0000\u0000GPS-secret-location".toByteArray()
        assertInvalid(SanitizedImageVerifier.verify(
            jpegBytes(16, 16, extraSegments = listOf(0xE1 to exifPayload)),
            PersonalWallpaperFormat.JPEG,
        ))
        for (marker in listOf(0xE1, 0xE2, 0xE5, 0xED, 0xEE, 0xEF, 0xFE)) {
            assertInvalid(SanitizedImageVerifier.verify(
                jpegBytes(16, 16, extraSegments = listOf(marker to "metadata".toByteArray())),
                PersonalWallpaperFormat.JPEG,
            ))
        }
        val badApp0 = byteArrayOf('J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'X'.code.toByte(), 0, 1, 1, 0, 0, 1, 0, 1, 0, 0)
        assertInvalid(SanitizedImageVerifier.verify(
            jpegBytes(16, 16, extraSegments = listOf(0xE0 to badApp0)),
            PersonalWallpaperFormat.JPEG,
        ))
    }

    @Test
    fun controllerRejectsEncoderMetadataWrongFormatOversizeAndNullOutput() {
        val fixture = Fixture()
        val dirtyPng = pngBytes(2, 2, extraBeforeIdat = listOf("eXIf" to byteArrayOf(1, 2, 3)))
        fixture.encoder.handler = { EncodedWallpaperImage(PersonalWallpaperFormat.PNG, dirtyPng) }
        val dirtyPixels = makePixels()
        val dirty = fixture.controller.preparePreview(
            fixture.owner(),
            "image-1",
            dirtyPixels,
            PersonalWallpaperOrientation.NORMAL,
        )
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.ENCODED_INVALID),
            dirty,
        )
        assertTrue(dirtyPixels.copyArgb().all { it == 0 })
        assertTrue(fixture.backend.files.isEmpty())

        fixture.encoder.handler = {
            EncodedWallpaperImage(PersonalWallpaperFormat.PNG, jpegBytes(2, 2))
        }
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.ENCODED_INVALID),
            fixture.controller.preparePreview(
                fixture.owner(),
                "image-1",
                makePixels(),
                PersonalWallpaperOrientation.NORMAL,
            ),
        )

        val small = Fixture(maxEncodedBytes = 40)
        small.encoder.handler = { EncodedWallpaperImage(PersonalWallpaperFormat.PNG, pngBytes(2, 2)) }
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.ENCODED_TOO_LARGE),
            small.controller.preparePreview(
                small.owner(),
                "image-1",
                makePixels(),
                PersonalWallpaperOrientation.NORMAL,
            ),
        )

        fixture.encoder.handler = { null }
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.ENCODE_FAILED),
            fixture.controller.preparePreview(
                fixture.owner(),
                "image-1",
                makePixels(),
                PersonalWallpaperOrientation.NORMAL,
            ),
        )
        assertTrue(fixture.backend.files.isEmpty())
    }

    private fun assertInvalid(check: SanitizedImageCheck) {
        assertTrue("Expected invalid, got $check", check is SanitizedImageCheck.Invalid)
    }
}
