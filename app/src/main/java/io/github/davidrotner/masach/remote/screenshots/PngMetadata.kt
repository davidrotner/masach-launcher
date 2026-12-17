package io.github.davidrotner.masach.remote.screenshots

import io.github.davidrotner.masach.remote.commands.CommandContract
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.zip.CRC32

data class PngMetadata(
    val width: Int,
    val height: Int,
    val bytes: Int,
    val sha256: String,
)

/**
 * Bounded, structural PNG checker for freshly encoded TV screenshots (no
 * external decoder). Verifies the signature, chunk bounds/order, critical
 * chunk allowlist, IHDR field combinations and every chunk CRC-32 before
 * accepting an exact IEND-terminated stream.
 */
object PngInspector {
    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    fun inspect(
        raw: ByteArray,
        maxBytes: Int = ScreenshotContract.MAX_BYTES,
        maxWidth: Int = ScreenshotContract.MAX_DIMENSION,
        maxHeight: Int = ScreenshotContract.MAX_DIMENSION,
    ): PngMetadata? {
        if (maxBytes <= 0 || maxWidth <= 0 || maxHeight <= 0) return null
        if (raw.size < MIN_PNG_BYTES || raw.size > maxBytes) return null
        for (index in SIGNATURE.indices) {
            if (raw[index] != SIGNATURE[index]) return null
        }
        var offset = SIGNATURE.size
        var width = 0
        var height = 0
        var colorType = 0
        var sawHeader = false
        var sawPalette = false
        var sawData = false
        var dataClosed = false
        var chunkIndex = 0
        while (offset <= raw.size - CHUNK_OVERHEAD) {
            val length = readInt(raw, offset)
            val typeOffset = offset + 4
            val dataOffset = offset + 8
            // Reject negative/overflowing lengths before touching data or
            // computing the next chunk offset (all arithmetic stays bounded).
            if (length < 0 || length > raw.size - offset - CHUNK_OVERHEAD) return null
            if (!isValidChunkType(raw, typeOffset)) return null
            val crcOffset = dataOffset + length
            val storedCrc = readInt(raw, crcOffset)
            val crc = CRC32()
            crc.update(raw, typeOffset, 4 + length)
            if (crc.value.toInt() != storedCrc) return null
            val type = String(raw, typeOffset, 4, Charsets.US_ASCII)
            if (chunkIndex == 0) {
                if (type != "IHDR" || length != 13) return null
                width = readInt(raw, dataOffset)
                height = readInt(raw, dataOffset + 4)
                if (width !in 1..maxWidth || height !in 1..maxHeight) return null
                val bitDepth = raw[dataOffset + 8].toInt() and 0xFF
                colorType = raw[dataOffset + 9].toInt() and 0xFF
                val compression = raw[dataOffset + 10].toInt() and 0xFF
                val filter = raw[dataOffset + 11].toInt() and 0xFF
                val interlace = raw[dataOffset + 12].toInt() and 0xFF
                if (!validHeader(colorType, bitDepth, compression, filter, interlace)) return null
                sawHeader = true
            } else {
                if (!sawHeader) return null
                when (type) {
                    "IHDR" -> return null
                    "PLTE" -> {
                        if (sawPalette || sawData || colorType !in setOf(2, 3, 6)) return null
                        if (length < 3 || length > 768 || length % 3 != 0) return null
                        sawPalette = true
                    }
                    "IDAT" -> {
                        if (dataClosed) return null
                        if (colorType == 3 && !sawPalette) return null
                        sawData = true
                    }
                    "IEND" -> {
                        if (length != 0 || !sawData) return null
                        if (offset + CHUNK_OVERHEAD != raw.size) return null
                        return PngMetadata(
                            width = width,
                            height = height,
                            bytes = raw.size,
                            sha256 = sha256Hex(raw),
                        )
                    }
                    else -> {
                        // Critical chunks are uppercase first letter; only the
                        // four standard critical chunks above are accepted.
                        if ((raw[typeOffset].toInt() and 0x20) == 0) return null
                        if (sawData) dataClosed = true
                    }
                }
            }
            offset += CHUNK_OVERHEAD + length
            chunkIndex++
        }
        return null
    }

    private fun validHeader(
        colorType: Int,
        bitDepth: Int,
        compression: Int,
        filter: Int,
        interlace: Int,
    ): Boolean {
        if (compression != 0 || filter != 0 || interlace !in 0..1) return false
        return when (colorType) {
            0 -> bitDepth in setOf(1, 2, 4, 8, 16)
            2, 4, 6 -> bitDepth in setOf(8, 16)
            3 -> bitDepth in setOf(1, 2, 4, 8)
            else -> false
        }
    }

    private fun isValidChunkType(raw: ByteArray, offset: Int): Boolean {
        for (index in 0 until 4) {
            val value = raw[offset + index].toInt() and 0xFF
            val letter = value in 0x41..0x5A || value in 0x61..0x7A
            if (!letter) return false
        }
        return true
    }

    private const val CHUNK_OVERHEAD = 12
    private const val MIN_PNG_BYTES = 8 + 25 + 12

    fun sha256Hex(raw: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(raw))

    private fun readInt(raw: ByteArray, offset: Int): Int =
        ((raw[offset].toInt() and 0xFF) shl 24) or
            ((raw[offset + 1].toInt() and 0xFF) shl 16) or
            ((raw[offset + 2].toInt() and 0xFF) shl 8) or
            (raw[offset + 3].toInt() and 0xFF)

    private fun hex(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        val out = CharArray(bytes.size * 2)
        for (index in bytes.indices) {
            val value = bytes[index].toInt() and 0xFF
            out[index * 2] = digits[value ushr 4]
            out[index * 2 + 1] = digits[value and 0x0F]
        }
        return String(out)
    }
}

/** Metadata for one one-shot mTLS screenshot upload; the image is never stored here. */
data class ScreenshotUploadMeta(
    val requestId: String,
    val deviceId: String,
    val instanceId: String,
    val capturedAt: Instant,
    val width: Int,
    val height: Int,
    val bytes: Int,
    val sha256: String,
) {
    init {
        require(CommandContract.isOpaqueId(requestId)) { "requestId" }
        require(CommandContract.isOpaqueId(deviceId)) { "deviceId" }
        require(CommandContract.isOpaqueId(instanceId)) { "instanceId" }
        require(width in 1..ScreenshotContract.MAX_DIMENSION) { "width" }
        require(height in 1..ScreenshotContract.MAX_DIMENSION) { "height" }
        require(bytes in 1..ScreenshotContract.MAX_BYTES) { "bytes" }
        require(Regex("^[0-9a-f]{64}$").matches(sha256)) { "sha256" }
    }

    override fun toString(): String =
        "ScreenshotUploadMeta(requestId=$requestId, bytes=$bytes, width=$width, height=$height)"
}

object ScreenshotUploadCodec {
    /** Serializes the closed ScreenshotUploadRequest JSON without exposing image data in toString/logs. */
    fun encode(meta: ScreenshotUploadMeta, png: ByteArray): ByteArray {
        require(png.size == meta.bytes) { "bytes" }
        val inspected = PngInspector.inspect(png)
            ?: throw IllegalArgumentException("invalid_png")
        require(inspected.width == meta.width && inspected.height == meta.height) { "dimensions" }
        require(inspected.sha256 == meta.sha256) { "sha256" }
        val encoded = Base64.getEncoder().encode(png)
        val out = ClearableByteArrayOutputStream(encoded.size + 512)
        try {
            fun write(text: String) = out.write(text.toByteArray(Charsets.UTF_8))
            fun field(name: String, value: String, comma: Boolean) {
                write("\"$name\":\"")
                write(escapeJson(value))
                write("\"")
                if (comma) write(",")
            }
            write("{")
            field("protocolVersion", ScreenshotContract.PROTOCOL_VERSION, true)
            field("requestId", meta.requestId, true)
            field("deviceId", meta.deviceId, true)
            field("instanceId", meta.instanceId, true)
            field("capturedAt", meta.capturedAt.toString(), true)
            field("format", ScreenshotContract.FORMAT, true)
            write("\"width\":${meta.width},")
            write("\"height\":${meta.height},")
            write("\"bytes\":${meta.bytes},")
            field("sha256", meta.sha256, true)
            write("\"imageBase64\":\"")
            out.write(encoded)
            write("\",")
            write("\"physicalRemoteConfirmed\":true,")
            field("approvalChannel", ScreenshotContract.APPROVAL_CHANNEL, true)
            field("foreground", "home", true)
            field("captureScope", ScreenshotContract.CAPTURE_SCOPE, true)
            write("\"protectedContentExcluded\":true,")
            write("\"externalAppExcluded\":true}")
            return out.toByteArray()
        } finally {
            encoded.fill(0)
            out.clearSecrets()
        }
    }

    private class ClearableByteArrayOutputStream(initialSize: Int) : ByteArrayOutputStream(initialSize) {
        fun clearSecrets() {
            runCatching { buf.fill(0) }
            runCatching { reset() }
        }
    }

    private fun escapeJson(value: String): String {
        val builder = StringBuilder(value.length)
        for (c in value) {
            when (c) {
                '"' -> builder.append("\\\"")
                '\\' -> builder.append("\\\\")
                '\b' -> builder.append("\\b")
                '\u000C' -> builder.append("\\f")
                '\n' -> builder.append("\\n")
                '\r' -> builder.append("\\r")
                '\t' -> builder.append("\\t")
                else -> if (c < ' ') {
                    builder.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                } else {
                    builder.append(c)
                }
            }
        }
        return builder.toString()
    }
}
