package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.time.Instant

internal val FIXED_DATE: Instant = Instant.parse("2026-12-16T12:34:56Z")

internal fun testPassword(): CharArray = "סיסמה-בדיקה-123".toCharArray()

internal fun testProfile(
    personalWallpaper: ByteArray? = null,
    nickname: String = "דנה",
    selection: BackupAppSelection = BackupAppSelection.All,
    order: List<String> = emptyList(),
): BackupProfile = BackupProfile(
    wallpaperId = "mountains",
    motionEnabled = true,
    nickname = nickname,
    selection = selection,
    order = order,
    personalWallpaper = personalWallpaper,
)

internal fun testDocument(
    profile: BackupProfile = testProfile(),
    exportedAt: Instant = FIXED_DATE,
    versionName: String = "1.1.0",
    versionCode: Int = 2,
): BackupDocument = BackupDocument(
    exportedAt = exportedAt,
    sourceVersionName = versionName,
    sourceVersionCode = versionCode,
    profile = profile,
)

internal fun pngHeaderBytes(
    width: Int,
    height: Int,
    bitDepth: Int = 8,
    colorType: Int = 2,
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    writeU32(out, 13)
    out.write("IHDR".toByteArray(Charsets.US_ASCII))
    writeU32(out, width)
    writeU32(out, height)
    out.write(bitDepth)
    out.write(colorType)
    out.write(0) // compression
    out.write(0) // filter
    out.write(0) // interlace
    out.write(ByteArray(4)) // CRC (not needed for bounds validation)
    return out.toByteArray()
}

internal fun jpegHeaderBytes(width: Int, height: Int): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    out.write(byteArrayOf(0xFF.toByte(), 0xE0.toByte())) // APP0
    out.write(byteArrayOf(0x00, 0x04, 0x00, 0x00)) // length 4, payload 2
    out.write(byteArrayOf(0xFF.toByte(), 0xC0.toByte())) // SOF0
    out.write(byteArrayOf(0x00, 0x0B)) // length 11 = 2 + 1 + 2 + 2 + 1 + 3
    out.write(8) // precision
    out.write((height ushr 8) and 0xFF)
    out.write(height and 0xFF)
    out.write((width ushr 8) and 0xFF)
    out.write(width and 0xFF)
    out.write(3) // components
    out.write(byteArrayOf(1, 0x11, 0, 2, 0x11, 0))
    out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

private fun writeU32(out: ByteArrayOutputStream, value: Int) {
    out.write((value ushr 24) and 0xFF)
    out.write((value ushr 16) and 0xFF)
    out.write((value ushr 8) and 0xFF)
    out.write(value and 0xFF)
}

internal class FailingInputStream(
    private val data: ByteArray,
    private val failAfterBytes: Int = -1,
    private val failOnClose: Boolean = false,
    private val onRead: (Int) -> Unit = {},
) : InputStream() {
    private var position = 0
    var readCalls = 0
    var closed = false

    override fun read(): Int = read(ByteArray(1), 0, 1).let { if (it < 0) -1 else 0 }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        readCalls++
        if (failAfterBytes >= 0 && position >= failAfterBytes) {
            throw IOException("synthetic read failure")
        }
        if (position >= data.size) return -1
        var limit = minOf(len, data.size - position)
        if (failAfterBytes >= 0) {
            limit = minOf(limit, failAfterBytes - position)
            if (limit <= 0) throw IOException("synthetic read failure")
        }
        System.arraycopy(data, position, b, off, limit)
        position += limit
        onRead(limit)
        return limit
    }

    override fun close() {
        closed = true
        if (failOnClose) throw IOException("synthetic close failure")
    }
}

internal class MemoryOutputStream(
    private val failAfterBytes: Int = Int.MAX_VALUE,
    private val failOnFlush: Boolean = false,
    private val failOnClose: Boolean = false,
    var onWrite: (ByteArray, Int, Int) -> Unit = { _, _, _ -> },
) : OutputStream() {
    private val buffer = ByteArrayOutputStream()
    var flushCalls = 0
    var closeCalls = 0
    private var failed = false

    val writtenBytes: Int
        get() = buffer.size()

    fun toByteArray(): ByteArray = buffer.toByteArray()

    override fun write(b: Int) {
        write(byteArrayOf(b.toByte()), 0, 1)
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (failed) throw IOException("synthetic stream already failed")
        val remaining = failAfterBytes.toLong() - buffer.size().toLong()
        if (remaining < len.toLong()) {
            val allowed = remaining.coerceAtLeast(0L).toInt()
            if (allowed > 0) {
                buffer.write(b, off, allowed)
                onWrite(b, off, allowed)
            }
            failed = true
            throw IOException("synthetic write failure")
        }
        buffer.write(b, off, len)
        onWrite(b, off, len)
    }

    override fun flush() {
        flushCalls++
        if (failOnFlush) throw IOException("synthetic flush failure")
    }

    override fun close() {
        closeCalls++
        if (failOnClose) throw IOException("synthetic close failure")
    }
}

internal class FakeReadHandle(
    override val declaredSize: Long?,
    override val mimeType: String?,
    override val input: InputStream,
    private val failOnClose: Boolean = false,
) : BackupReadHandle {
    var closed = false

    override fun close() {
        closed = true
        var failure: IOException? = null
        try {
            input.close()
        } catch (e: IOException) {
            failure = e
        }
        if (failOnClose) failure = IOException("synthetic handle close failure")
        if (failure != null) throw failure
    }
}

internal class FakeWriteHandle(
    override val output: OutputStream,
    private val failOnFlush: Boolean = false,
    private val failOnClose: Boolean = false,
) : BackupWriteHandle {
    var closed = false

    override fun flush() {
        if (failOnFlush) throw IOException("synthetic flush failure")
        output.flush()
    }

    override fun close() {
        closed = true
        var failure: IOException? = null
        try {
            output.close()
        } catch (e: IOException) {
            failure = e
        }
        if (failOnClose) failure = IOException("synthetic handle close failure")
        if (failure != null) throw failure
    }
}

internal class FakeGateway : BackupContentGateway {
    var readHandler: (String) -> BackupReadHandle = {
        throw BackupContentException(BackupStorageFailure.OPEN_FAILED)
    }
    var writeHandler: (String) -> BackupWriteHandle = {
        throw BackupContentException(BackupStorageFailure.EXPORT_OPEN_FAILED)
    }
    val openedReads = mutableListOf<String>()
    val openedWrites = mutableListOf<String>()

    override fun openRead(uri: String): BackupReadHandle {
        openedReads += uri
        if (!BackupContentUri.isValid(uri)) {
            throw BackupContentException(BackupStorageFailure.INVALID_URI)
        }
        return readHandler(uri)
    }

    override fun openWrite(uri: String): BackupWriteHandle {
        openedWrites += uri
        if (!BackupContentUri.isValid(uri)) {
            throw BackupContentException(BackupStorageFailure.INVALID_URI)
        }
        return writeHandler(uri)
    }
}
