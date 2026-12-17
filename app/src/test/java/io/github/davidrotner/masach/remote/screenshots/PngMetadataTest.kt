package io.github.davidrotner.masach.remote.screenshots

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class PngMetadataTest {
    private val validOneByOne: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII=",
    )

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        fun writeInt(value: Int) {
            out.write((value ushr 24) and 0xFF)
            out.write((value ushr 16) and 0xFF)
            out.write((value ushr 8) and 0xFF)
            out.write(value and 0xFF)
        }
        writeInt(data.size)
        out.write(typeBytes)
        out.write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        writeInt(crc.value.toInt())
        return out.toByteArray()
    }

    private fun ihdr(
        width: Int = 1,
        height: Int = 1,
        bitDepth: Int = 8,
        colorType: Int = 6,
        compression: Int = 0,
        filter: Int = 0,
        interlace: Int = 0,
    ): ByteArray {
        val data = ByteArray(13)
        fun putInt(offset: Int, value: Int) {
            data[offset] = (value ushr 24).toByte()
            data[offset + 1] = (value ushr 16).toByte()
            data[offset + 2] = (value ushr 8).toByte()
            data[offset + 3] = value.toByte()
        }
        putInt(0, width)
        putInt(4, height)
        data[8] = bitDepth.toByte()
        data[9] = colorType.toByte()
        data[10] = compression.toByte()
        data[11] = filter.toByte()
        data[12] = interlace.toByte()
        return data
    }

    private fun png(vararg chunks: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
        chunks.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun validPng(): ByteArray = png(
        chunk("IHDR", ihdr()),
        chunk("IDAT", byteArrayOf(1, 2, 3, 4)),
        chunk("IEND", ByteArray(0)),
    )

    @Test
    fun validFixtureAndCrcCheckedStreamInspect() {
        val fixture = PngInspector.inspect(validOneByOne)
        assertNotNull(fixture)
        assertEquals(1, fixture!!.width)
        assertEquals(1, fixture.height)
        assertEquals(68, fixture.bytes)

        val custom = validPng()
        val meta = PngInspector.inspect(custom)
        assertNotNull(meta)
        assertEquals(1, meta!!.width)
        assertEquals(custom.size, meta.bytes)
        assertEquals(PngInspector.sha256Hex(custom), meta.sha256)

        val withAncillary = png(
            chunk("IHDR", ihdr(width = 2, height = 3)),
            chunk("tEXt", "comment\u0000synthetic".toByteArray()),
            chunk("IDAT", byteArrayOf(1, 2)),
            chunk("IEND", ByteArray(0)),
        )
        val ancillaryMeta = PngInspector.inspect(withAncillary)
        assertEquals(2, ancillaryMeta?.width)
        assertEquals(3, ancillaryMeta?.height)
    }

    @Test
    fun corruptedCrcInAnyChunkIsRejected() {
        val original = validPng()
        // Flip the last CRC byte of IHDR, IDAT or IEND.
        val ihdrCrcOffset = 8 + 8 + 13 + 3
        val idatEnd = original.size - 12
        for (offset in listOf(ihdrCrcOffset, idatEnd - 1, original.size - 1)) {
            val tampered = original.copyOf()
            tampered[offset] = (tampered[offset].toInt() xor 0x01).toByte()
            assertNull("offset $offset", PngInspector.inspect(tampered))
        }
        // Tampered data with a now-stale CRC is also rejected.
        val tamperedData = original.copyOf()
        tamperedData[8 + 8] = (tamperedData[8 + 8].toInt() xor 0x01).toByte()
        assertNull(PngInspector.inspect(tamperedData))
    }

    @Test
    fun boundsTruncationAndTrailingBytesAreRejected() {
        val original = validPng()
        assertNull(PngInspector.inspect(ByteArray(0)))
        assertNull(PngInspector.inspect(original.copyOf(8)))
        assertNull(PngInspector.inspect(original.copyOf(original.size - 1)))
        assertNull(PngInspector.inspect(original.copyOf(original.size - 12)))
        assertNull(PngInspector.inspect(original + byteArrayOf(0)))
        assertNull(PngInspector.inspect(original, maxBytes = original.size - 1))
        assertNull(PngInspector.inspect(original, maxWidth = 0))
        assertNull(PngInspector.inspect(original, maxWidth = 0, maxHeight = 0))
        val oversized = png(chunk("IHDR", ihdr(width = 2, height = 2)), chunk("IEND", ByteArray(0)))
        assertNull(PngInspector.inspect(oversized, maxWidth = 1))
        // Length field claiming more bytes than remain is rejected before
        // offset arithmetic; no exception/negative seek is possible.
        val badLength = original.copyOf()
        badLength[8] = 0x7F
        badLength[9] = 0xFF.toByte()
        badLength[10] = 0xFF.toByte()
        badLength[11] = 0xFF.toByte()
        assertNull(PngInspector.inspect(badLength))
    }

    @Test
    fun structuralOrderAllowlistAndHeaderCombinationsAreRejected() {
        val iend = chunk("IEND", ByteArray(0))
        val idat = chunk("IDAT", byteArrayOf(1))
        val header = chunk("IHDR", ihdr())

        assertNull(PngInspector.inspect(png(idat, header, iend)))
        assertNull(PngInspector.inspect(png(header, idat, header, iend)))
        assertNull(PngInspector.inspect(png(header, iend)))
        assertNull(PngInspector.inspect(png(header, chunk("IEND", byteArrayOf(1)))))
        assertNull(PngInspector.inspect(png(header, idat, chunk("IEND", ByteArray(0)), iend)))
        // Multiple contiguous IDAT chunks are valid.
        assertNotNull(PngInspector.inspect(png(header, idat, idat, iend)))
        // Non-contiguous IDAT after ancillary chunk is rejected.
        assertNull(
            PngInspector.inspect(
                png(header, idat, chunk("tEXt", "a\u0000b".toByteArray()), idat, iend),
            ),
        )
        // Unknown critical chunk (uppercase first letter) is rejected; known
        // ancillary chunk is accepted.
        assertNull(PngInspector.inspect(png(header, chunk("ABCD", byteArrayOf(1)), idat, iend)))
        assertNotNull(PngInspector.inspect(png(header, chunk("abcd", byteArrayOf(1)), idat, iend)))
        // Invalid chunk type characters are rejected.
        assertNull(PngInspector.inspect(png(header, chunk("ab1d", byteArrayOf(1)), idat, iend)))
        // PLTE ordering/length/palette requirement.
        assertNotNull(PngInspector.inspect(png(header, chunk("PLTE", ByteArray(3)), idat, iend)))
        assertNull(PngInspector.inspect(png(header, idat, chunk("PLTE", ByteArray(3)), iend)))
        assertNull(PngInspector.inspect(png(header, chunk("PLTE", ByteArray(4)), idat, iend)))
        assertNull(PngInspector.inspect(png(header, chunk("PLTE", ByteArray(771)), idat, iend)))
        assertNull(
            PngInspector.inspect(
                png(chunk("IHDR", ihdr(colorType = 3)), idat, iend),
            ),
        )
        assertNotNull(
            PngInspector.inspect(
                png(chunk("IHDR", ihdr(colorType = 3)), chunk("PLTE", ByteArray(3)), idat, iend),
            ),
        )
        // Invalid header combinations/bounds.
        assertNotNull(PngInspector.inspect(png(chunk("IHDR", ihdr(bitDepth = 16, colorType = 0)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(bitDepth = 4, colorType = 2)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(colorType = 7)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(compression = 1)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(filter = 1)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(interlace = 2)), idat, iend)))
        assertNull(PngInspector.inspect(png(chunk("IHDR", ihdr(width = 0)), idat, iend)))
    }
}
