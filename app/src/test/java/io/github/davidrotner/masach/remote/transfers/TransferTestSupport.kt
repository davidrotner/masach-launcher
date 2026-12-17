package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.zip.CRC32
import javax.net.ssl.X509KeyManager

internal const val TEST_DEVICE = "dev_synthetic_tv_0001"
internal const val TEST_ROOM = "room_synthetic_living"
internal const val TEST_HUB = "https://hub.example.test"
internal val T0: Instant = Instant.parse("2026-12-16T12:00:00Z")

internal class TestClock(var now: Instant = T0) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
}

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun testBinding(
    deviceId: String = TEST_DEVICE,
    roomId: String = TEST_ROOM,
    origin: String = TEST_HUB,
    notBefore: Instant = T0.minusSeconds(3_600),
    notAfter: Instant = T0.plusSeconds(86_400),
): TransferReceiverBinding = TransferReceiverBinding(
    deviceId = deviceId,
    roomId = roomId,
    roomName = "סלון בדיקה",
    serverOrigin = ServerOrigin.parse(origin),
    notBefore = notBefore,
    notAfter = notAfter,
)

internal fun testReceipt(
    transferId: String = "transfer_synthetic_0001",
    receiptId: String = "receipt_synthetic_0001",
    targetDeviceId: String = TEST_DEVICE,
    mediaType: TransferMediaType = TransferMediaType.PNG,
    bytes: ByteArray = pngBytes(800, 600),
    sha256Override: String? = null,
    sizeOverride: Long? = null,
    readyAt: Instant = T0,
    expiresAt: Instant = T0.plusSeconds(900),
): TransferReceipt = TransferReceipt(
    receiptId = receiptId,
    transferId = transferId,
    targetDeviceId = targetDeviceId,
    mediaType = mediaType,
    sizeBytes = sizeOverride ?: bytes.size.toLong(),
    sha256 = sha256Override ?: sha256Hex(bytes),
    readyAt = readyAt,
    expiresAt = expiresAt,
)

internal fun testIncoming(
    receipt: TransferReceipt = testReceipt(),
    roomId: String = TEST_ROOM,
    role: TransferRequesterRole = TransferRequesterRole.ROOM_OWNER,
): IncomingTransfer = IncomingTransfer(receipt, roomId, role)

private fun writeU32(out: ByteArrayOutputStream, value: Long) {
    out.write(((value ushr 24) and 0xFF).toInt())
    out.write(((value ushr 16) and 0xFF).toInt())
    out.write(((value ushr 8) and 0xFF).toInt())
    out.write((value and 0xFF).toInt())
}

private fun writeU16(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

private fun writeLeU16(out: ByteArrayOutputStream, value: Int) {
    out.write(value and 0xFF)
    out.write((value ushr 8) and 0xFF)
}

private fun writeLeU32(out: ByteArrayOutputStream, value: Long) {
    out.write((value and 0xFF).toInt())
    out.write(((value ushr 8) and 0xFF).toInt())
    out.write(((value ushr 16) and 0xFF).toInt())
    out.write(((value ushr 24) and 0xFF).toInt())
}

internal fun pngChunk(type: String, data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    writeU32(out, data.size.toLong())
    val typeBytes = type.toByteArray(Charsets.US_ASCII)
    out.write(typeBytes)
    out.write(data)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(data)
    writeU32(out, crc.value)
    return out.toByteArray()
}

internal fun pngBytes(
    width: Int,
    height: Int,
    bitDepth: Int = 8,
    colorType: Int = 2,
    corruptCrc: Boolean = false,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    val ihdr = ByteArrayOutputStream().apply {
        writeU32(this, width.toLong())
        writeU32(this, height.toLong())
        write(bitDepth)
        write(colorType)
        write(0)
        write(0)
        write(0)
    }.toByteArray()
    val chunk = pngChunk("IHDR", ihdr)
    if (corruptCrc) {
        chunk[chunk.size - 1] = (chunk[chunk.size - 1].toInt() xor 0xFF).toByte()
    }
    out.write(chunk)
    out.write(pngChunk("IEND", ByteArray(0)))
    return out.toByteArray()
}

internal fun jpegBytes(
    width: Int,
    height: Int,
    orientation: Int? = null,
    includeSof: Boolean = true,
    bigEndianExif: Boolean = false,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(0xFF)
    out.write(0xD8)
    if (orientation != null) {
        val exif = ByteArrayOutputStream()
        exif.write("Exif".toByteArray(Charsets.US_ASCII))
        exif.write(0)
        exif.write(0)
        if (bigEndianExif) {
            exif.write('M'.code)
            exif.write('M'.code)
            writeU16(exif, 42)
            writeU32(exif, 8)
        } else {
            exif.write('I'.code)
            exif.write('I'.code)
            writeLeU16(exif, 42)
            writeLeU32(exif, 8)
        }
        if (bigEndianExif) {
            writeU16(exif, 1)
            writeU16(exif, 0x0112)
            writeU16(exif, 3)
            writeU32(exif, 1)
            writeU16(exif, orientation)
            writeU16(exif, 0)
            writeU32(exif, 0)
        } else {
            writeLeU16(exif, 1)
            writeLeU16(exif, 0x0112)
            writeLeU16(exif, 3)
            writeLeU32(exif, 1)
            writeLeU16(exif, orientation)
            writeLeU16(exif, 0)
            writeLeU32(exif, 0)
        }
        val payload = exif.toByteArray()
        out.write(0xFF)
        out.write(0xE1)
        writeU16(out, payload.size + 2)
        out.write(payload)
    }
    if (includeSof) {
        out.write(0xFF)
        out.write(0xC0)
        writeU16(out, 17)
        out.write(8)
        writeU16(out, height)
        writeU16(out, width)
        out.write(3)
        for (component in 1..3) {
            out.write(component)
            out.write(0x11)
            out.write(0)
        }
    }
    out.write(0xFF)
    out.write(0xD9)
    return out.toByteArray()
}

internal class FakeResponse(
    override val statusCode: Int = 200,
    override val contentType: String? = "application/octet-stream",
    private val body: ByteArray = ByteArray(0),
    override val contentLength: Long? = body.size.toLong(),
    override val contentEncoding: String? = null,
    override val location: String? = null,
    private val providedStream: InputStream? = null,
) : TransferContentResponse {
    override val bodyStream: InputStream = providedStream ?: ByteArrayInputStream(body)
    var closed: Boolean = false

    override fun close() {
        if (closed) return
        closed = true
        runCatching { bodyStream.close() }
    }
}

internal class FakeTransport(
    var handler: (TransferContentRequest) -> TransferContentOpenResult,
) : TransferContentTransport {
    val requests = ArrayList<TransferContentRequest>()
    val results = ArrayList<TransferContentOpenResult>()

    override fun openContent(request: TransferContentRequest): TransferContentOpenResult {
        requests += request
        val result = handler(request)
        results += result
        return result
    }
}

internal data class DecoderCall(
    val file: File,
    val mediaType: TransferMediaType,
    val width: Int,
    val height: Int,
    val orientation: JpegOrientation,
)

internal class FakeImage(
    override val width: Int,
    override val height: Int,
) : DecodedTransferImage {
    var closedCount: Int = 0

    override fun close() {
        closedCount += 1
    }
}

internal class FakeDecoder(
    var handler: (DecoderCall) -> DecodedTransferImage = { call ->
        if (call.orientation.swapsAxes) {
            FakeImage(call.height, call.width)
        } else {
            FakeImage(call.width, call.height)
        }
    },
) : TransferImageDecoder {
    val calls = ArrayList<DecoderCall>()

    override fun decode(
        file: File,
        mediaType: TransferMediaType,
        width: Int,
        height: Int,
        orientation: JpegOrientation,
    ): DecodedTransferImage {
        val call = DecoderCall(file, mediaType, width, height, orientation)
        calls += call
        return handler(call)
    }
}

internal class TrackingTempStore(
    root: File = Files.createTempDirectory("masach-transfer-test").toFile().resolve("root"),
) : TransferTempStore {
    private val delegate = PrivateTransferTempStore(root)
    val root: File = root.absoluteFile
    val created = ArrayList<File>()
    var failCreate: Boolean = false
    var failDelete: Boolean = false

    override fun createFile(transferId: String): File {
        if (failCreate) throw java.io.IOException("synthetic_storage_failure")
        val file = delegate.createFile(transferId)
        created += file
        return file
    }

    override fun delete(file: File): Boolean {
        if (failDelete) return false
        return delegate.delete(file)
    }

    override fun sweep() = delegate.sweep()

    fun remainingFiles(): List<File> =
        root.listFiles()?.filter { it.isFile }?.toList() ?: emptyList()
}

internal class StubKeyManager : X509KeyManager {
    override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseClientAlias(
        keyType: Array<out String>?,
        issuers: Array<out Principal>?,
        socket: java.net.Socket?,
    ): String? = null

    override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
    override fun chooseServerAlias(
        keyType: String?,
        issuers: Array<out Principal>?,
        socket: java.net.Socket?,
    ): String? = null

    override fun getCertificateChain(alias: String?): Array<X509Certificate>? = null
    override fun getPrivateKey(alias: String?): PrivateKey? = null
}

internal fun testIdentity(
    origin: String = TEST_HUB,
    deviceId: String = TEST_DEVICE,
    roomId: String = TEST_ROOM,
    notBefore: Instant = T0.minusSeconds(3_600),
    notAfter: Instant = T0.plusSeconds(86_400),
): TvClientIdentity {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val keyPair = generator.generateKeyPair()
    return TvClientIdentity(
        serverOrigin = ServerOrigin.parse(origin),
        deviceId = deviceId,
        roomId = roomId,
        roomName = "סלון בדיקה",
        keyAlias = "synthetic-test-key",
        publicKeyJwk = PublicKeyJwk.fromPublicKey(keyPair.public),
        certificateChainPem = listOf("-----BEGIN CERTIFICATE-----\nAA==\n-----END CERTIFICATE-----"),
        certificateFingerprintSha256 = "0".repeat(64),
        notBefore = notBefore,
        notAfter = notAfter,
        keyManager = StubKeyManager(),
    )
}
