package io.github.davidrotner.masach.remote.transfers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageValidationTest {
    private fun validJpeg(
        width: Int,
        height: Int,
        orientation: JpegOrientation = JpegOrientation.NORMAL,
    ): ParsedImageHeader {
        val result = TransferImageValidator.parseHeader(
            jpegBytes(width, height, orientation.exifValue),
            TransferMediaType.JPEG,
        )
        assertTrue(result is ImageHeaderResult.Valid)
        return (result as ImageHeaderResult.Valid).header
    }

    @Test
    fun parsesValidPngAndJpegHeaders() {
        val png = TransferImageValidator.parseHeader(
            pngBytes(1920, 1080),
            TransferMediaType.PNG,
        ) as ImageHeaderResult.Valid
        assertEquals(TransferMediaType.PNG, png.header.mediaType)
        assertEquals(1920, png.header.width)
        assertEquals(1080, png.header.height)
        assertEquals(JpegOrientation.NORMAL, png.header.orientation)

        val jpeg = validJpeg(400, 200, JpegOrientation.ROTATE_90)
        assertEquals(TransferMediaType.JPEG, jpeg.mediaType)
        assertEquals(400, jpeg.width)
        assertEquals(200, jpeg.height)
        assertEquals(JpegOrientation.ROTATE_90, jpeg.orientation)
        assertTrue(jpeg.orientation.swapsAxes)
        assertEquals(JpegOrientation.ROTATE_270, validJpeg(10, 10, JpegOrientation.ROTATE_270).orientation)
        val bigEndian = TransferImageValidator.parseHeader(
            jpegBytes(320, 240, 8, bigEndianExif = true),
            TransferMediaType.JPEG,
        ) as ImageHeaderResult.Valid
        assertEquals(JpegOrientation.ROTATE_270, bigEndian.header.orientation)
    }

    @Test
    fun rejectsMimeMagicMismatchAndFakeFiles() {
        assertInvalid(
            TransferFailureCode.MIME_MAGIC_MISMATCH,
            TransferImageValidator.parseHeader(pngBytes(10, 10), TransferMediaType.JPEG),
        )
        assertInvalid(
            TransferFailureCode.MIME_MAGIC_MISMATCH,
            TransferImageValidator.parseHeader(jpegBytes(10, 10), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.MIME_MAGIC_MISMATCH,
            TransferImageValidator.parseHeader(
                "<html><body>not an image</body></html>".toByteArray(),
                TransferMediaType.PNG,
            ),
        )
        assertInvalid(
            TransferFailureCode.MIME_MAGIC_MISMATCH,
            TransferImageValidator.parseHeader(byteArrayOf(0x50, 0x4B, 0x03, 0x04), TransferMediaType.JPEG),
        )
    }

    @Test
    fun rejectsMalformedTruncatedAndBadCrcHeaders() {
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(pngBytes(10, 10).copyOf(20), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(pngBytes(10, 10, corruptCrc = true), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(pngBytes(10, 10, bitDepth = 3), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(jpegBytes(10, 10, includeSof = false), TransferMediaType.JPEG),
        )
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(jpegBytes(10, 10).copyOf(2), TransferMediaType.JPEG),
        )
        assertInvalid(
            TransferFailureCode.MALFORMED_IMAGE,
            TransferImageValidator.parseHeader(jpegBytes(10, 10, orientation = 9), TransferMediaType.JPEG),
        )
    }

    @Test
    fun enforcesFiftyMegapixelAndSideDimensionGuards() {
        val maxPixels = TransferImageValidator.parseHeader(
            pngBytes(10_000, 5_000),
            TransferMediaType.PNG,
        )
        assertTrue(maxPixels is ImageHeaderResult.Valid)
        assertInvalid(
            TransferFailureCode.INVALID_DIMENSIONS,
            TransferImageValidator.parseHeader(pngBytes(10_000, 5_001), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.INVALID_DIMENSIONS,
            TransferImageValidator.parseHeader(pngBytes(0, 5), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.INVALID_DIMENSIONS,
            TransferImageValidator.parseHeader(pngBytes(40_000, 1), TransferMediaType.PNG),
        )
        assertInvalid(
            TransferFailureCode.INVALID_DIMENSIONS,
            TransferImageValidator.parseHeader(pngBytes(40_001, 1), TransferMediaType.PNG),
        )
    }

    @Test
    fun decodePlanIsBoundedAndValidatesOrientationAwareDimensions() {
        val small = TransferImageValidator.planBoundedDecode(800, 600)
        assertEquals(1, small.sampleSize)
        assertEquals(800, small.decodedWidthCeiling)

        val huge = TransferImageValidator.planBoundedDecode(10_000, 5_000)
        assertTrue(huge.sampleSize > 1)
        assertTrue(huge.decodedWidthCeiling <= TransferContract.DECODED_MAX_SIDE)
        assertTrue(huge.decodedHeightCeiling <= TransferContract.DECODED_MAX_SIDE)
        assertTrue(
            huge.decodedWidthCeiling.toLong() * huge.decodedHeightCeiling.toLong() <=
                TransferContract.DECODED_MAX_PIXELS
        )

        val header = ParsedImageHeader(
            TransferMediaType.JPEG,
            4_000,
            2_000,
            JpegOrientation.ROTATE_90,
        )
        val plan = TransferImageValidator.planBoundedDecode(4_000, 2_000)
        assertTrue(
            TransferImageValidator.decodedDimensionsMatch(
                header,
                plan,
                decodedWidth = plan.decodedHeightCeiling,
                decodedHeight = plan.decodedWidthCeiling,
            )
        )
        assertFalse(
            TransferImageValidator.decodedDimensionsMatch(
                header,
                plan,
                decodedWidth = plan.decodedWidthCeiling,
                decodedHeight = plan.decodedHeightCeiling,
            )
        )
        assertFalse(
            TransferImageValidator.decodedDimensionsMatch(header, plan, 1, 1)
        )
        assertFalse(TransferImageValidator.decodedDimensionsMatch(header, plan, 0, 100))
    }

    private fun assertInvalid(expected: TransferFailureCode, result: ImageHeaderResult) {
        assertTrue(result is ImageHeaderResult.Invalid)
        assertEquals(expected, (result as ImageHeaderResult.Invalid).failure)
    }
}
