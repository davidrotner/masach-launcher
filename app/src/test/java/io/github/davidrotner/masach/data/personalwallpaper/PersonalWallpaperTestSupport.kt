package io.github.davidrotner.masach.data.personalwallpaper

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.zip.CRC32

class SimulatedCrashError : Error("simulated process crash")

class FakeClock(var now: Long = 10_000L) : MonotonicClock {
    override fun nowMs(): Long = now
}

class FakeLifecycle(
    var state: PersonalWallpaperLifecycle? = PersonalWallpaperLifecycle(
        roomId = "living-room",
        lifecycleId = "life-1",
        active = true,
    ),
) : PersonalWallpaperLifecycleProvider {
    override fun current(): PersonalWallpaperLifecycle? = state
}

class FakeTokens(private var next: Int = 1) : PersonalWallpaperTokenSource {
    override fun nextHex(byteCount: Int): String {
        val width = byteCount * 2
        val value = next++.toString(16).padStart(width, '0')
        return if (value.length > width) value.takeLast(width) else value
    }
}

enum class PortMode {
    SUCCEED,
    FAIL,
    THROW,
    CRASH_BEFORE_COMMIT,
    CRASH_AFTER_COMMIT,
}

class FakeProfilePort(var committed: PersonalWallpaperSelection? = null) : PersonalWallpaperProfilePort {
    var mode: PortMode = PortMode.SUCCEED
    var commitCalls: Int = 0
    var lastTransactionId: String? = null
    var lastExpected: PersonalWallpaperSelection? = null
    var lastNext: PersonalWallpaperSelection? = null

    override fun commitWallpaperSelection(
        transactionId: String,
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean {
        commitCalls++
        lastTransactionId = transactionId
        lastExpected = expectedCurrent
        lastNext = next
        if (expectedCurrent != committed) return false
        return when (mode) {
            PortMode.SUCCEED -> {
                committed = next
                true
            }

            PortMode.FAIL -> false
            PortMode.THROW -> throw IOException("fake profile write failure")
            PortMode.CRASH_BEFORE_COMMIT -> throw SimulatedCrashError()
            PortMode.CRASH_AFTER_COMMIT -> {
                committed = next
                throw SimulatedCrashError()
            }
        }
    }

    override fun readCommittedSelection(): PersonalWallpaperSelection? = committed
}

class FakeBackend : PersonalWallpaperFileBackend {
    val files = linkedMapOf<String, ByteArray>()
    var unavailable: Boolean = false
    var failWriteNew: Boolean = false
    var failWriteAtomic: Boolean = false
    var failRename: Boolean = false
    var failDelete: Boolean = false
    var failRead: Boolean = false
    var throwOnRename: Boolean = false
    var throwOnWriteAtomicName: String? = null
    var throwOnDeleteName: String? = null

    override fun ensureRoot(): Boolean = !unavailable

    override fun exists(name: String): Boolean = !unavailable && files.containsKey(name)

    override fun writeNew(name: String, bytes: ByteArray): Boolean {
        if (unavailable || failWriteNew || name in files) return false
        files[name] = bytes.copyOf()
        return true
    }

    override fun writeAtomic(name: String, bytes: ByteArray): Boolean {
        if (throwOnWriteAtomicName == name) {
            throwOnWriteAtomicName = null
            throw SimulatedCrashError()
        }
        if (unavailable || failWriteAtomic) return false
        files[name] = bytes.copyOf()
        return true
    }

    override fun read(name: String, maxBytes: Int): ByteArray? {
        if (unavailable || failRead) return null
        val bytes = files[name] ?: return null
        if (bytes.size > maxBytes) return null
        return bytes.copyOf()
    }

    override fun rename(from: String, to: String): Boolean {
        if (throwOnRename) throw SimulatedCrashError()
        if (unavailable || failRename) return false
        val bytes = files.remove(from) ?: return false
        files[to] = bytes
        return true
    }

    override fun delete(name: String): Boolean {
        if (throwOnDeleteName == name) {
            throwOnDeleteName = null
            throw SimulatedCrashError()
        }
        if (unavailable || failDelete) return false
        files.remove(name)
        return true
    }

    override fun list(): List<String> = if (unavailable) emptyList() else files.keys.sorted()

    override fun size(name: String): Long? = files[name]?.size?.toLong()

    fun snapshotFiles(): Map<String, ByteArray> = files.mapValues { it.value.copyOf() }
}

class FakeEncoder(
    var handler: (WallpaperPixels) -> EncodedWallpaperImage? = { pixels ->
        EncodedWallpaperImage(
            format = PersonalWallpaperFormat.PNG,
            bytes = pngBytes(pixels.width, pixels.height),
        )
    },
) : SanitizedWallpaperEncoder {
    var calls: Int = 0
    var lastWidth: Int = -1
    var lastHeight: Int = -1
    var lastPixels: IntArray? = null

    override fun encode(oriented: WallpaperPixels): EncodedWallpaperImage? {
        calls++
        lastWidth = oriented.width
        lastHeight = oriented.height
        lastPixels = oriented.copyArgb()
        return handler(oriented)
    }
}

class Fixture(
    val backend: FakeBackend = FakeBackend(),
    val port: FakeProfilePort = FakeProfilePort(),
    val clock: FakeClock = FakeClock(),
    val lifecycle: FakeLifecycle = FakeLifecycle(),
    val tokens: FakeTokens = FakeTokens(),
    val encoder: FakeEncoder = FakeEncoder(),
    val previewTtlMs: Long = 120_000L,
    val maxEncodedBytes: Int = PersonalWallpaperLimits.MAX_ENCODED_BYTES,
) {
    val storage: PersonalWallpaperStorage = PersonalWallpaperStorage(
        backend = backend,
        profilePort = port,
        tokens = tokens,
        maxEncodedBytes = maxEncodedBytes,
    )
    val controller: PersonalWallpaperController = PersonalWallpaperController(
        storage = storage,
        encoder = encoder,
        lifecycle = lifecycle,
        clock = clock,
        tokens = tokens,
        previewTtlMs = previewTtlMs,
        maxEncodedBytes = maxEncodedBytes,
    )

    fun owner(
        roomId: String = "living-room",
        lifecycleId: String = "life-1",
        role: PersonalWallpaperRole = PersonalWallpaperRole.OWNER,
    ): PersonalWallpaperOwnerContext = PersonalWallpaperOwnerContext(roomId, lifecycleId, role)
}

fun ownerContext(
    roomId: String = "living-room",
    lifecycleId: String = "life-1",
    role: PersonalWallpaperRole = PersonalWallpaperRole.OWNER,
): PersonalWallpaperOwnerContext = PersonalWallpaperOwnerContext(roomId, lifecycleId, role)

fun makePixels(width: Int = 2, height: Int = 2, seed: Int = 0): WallpaperPixels {
    val argb = IntArray(width * height) { index ->
        val v = (index * 37 + seed * 11) and 0xFF
        (0xFF shl 24) or (v shl 16) or (((v + 50) and 0xFF) shl 8) or ((v + 100) and 0xFF)
    }
    return WallpaperPixels.fromVerified(width, height, argb)!!
}

fun physicalConfirmation(
    preview: WallpaperPreview,
    confirmationId: String = "confirm-1",
    source: PhysicalInputSource = PhysicalInputSource.LOCAL_PHYSICAL_OK,
    approved: Boolean = true,
    occurredAt: Long,
    roomId: String = preview.roomId,
    lifecycleId: String = preview.lifecycleId,
    imageId: String = preview.imageId,
    imageSha256: String = preview.sha256,
): PhysicalOwnerConfirmation = PhysicalOwnerConfirmation(
    confirmationId = confirmationId,
    previewId = preview.previewId,
    roomId = roomId,
    lifecycleId = lifecycleId,
    imageId = imageId,
    imageSha256 = imageSha256,
    source = source,
    approved = approved,
    occurredAtMonotonicMs = occurredAt,
)

fun prepareAndConfirm(
    fixture: Fixture,
    imageId: String = "image-1",
    pixels: WallpaperPixels = makePixels(),
    orientation: PersonalWallpaperOrientation = PersonalWallpaperOrientation.NORMAL,
    owner: PersonalWallpaperOwnerContext = fixture.owner(),
    confirmationId: String = "confirm-1",
): ConfirmedPersonalWallpaper {
    val prepared = fixture.controller.preparePreview(owner, imageId, pixels, orientation)
    check(prepared is PersonalWallpaperPreviewResult.Ready) { "prepare failed: $prepared" }
    val confirmation = physicalConfirmation(
        preview = prepared.preview,
        confirmationId = confirmationId,
        occurredAt = fixture.clock.now,
    )
    val confirmed = fixture.controller.confirmPhysically(
        prepared.preview,
        owner,
        confirmation,
    )
    check(confirmed is PersonalWallpaperConfirmationResult.Confirmed) {
        "confirm failed: $confirmed"
    }
    return confirmed.confirmed
}

fun previewOnly(
    fixture: Fixture,
    imageId: String = "image-1",
    pixels: WallpaperPixels = makePixels(),
    orientation: PersonalWallpaperOrientation = PersonalWallpaperOrientation.NORMAL,
    owner: PersonalWallpaperOwnerContext = fixture.owner(),
): WallpaperPreview {
    val prepared = fixture.controller.preparePreview(owner, imageId, pixels, orientation)
    check(prepared is PersonalWallpaperPreviewResult.Ready) { "prepare failed: $prepared" }
    return prepared.preview
}

fun saveNewWallpaper(
    fixture: Fixture,
    imageId: String = "image-1",
    pixels: WallpaperPixels = makePixels(),
    orientation: PersonalWallpaperOrientation = PersonalWallpaperOrientation.NORMAL,
    owner: PersonalWallpaperOwnerContext = fixture.owner(),
    confirmationId: String = "confirm-1",
): PersonalWallpaperRecord {
    val confirmed = prepareAndConfirm(
        fixture = fixture,
        imageId = imageId,
        pixels = pixels,
        orientation = orientation,
        owner = owner,
        confirmationId = confirmationId,
    )
    val saved = fixture.controller.saveConfirmed(owner, confirmed)
    check(saved is PersonalWallpaperSaveResult.Saved) { "save failed: $saved" }
    return saved.record
}

fun pngBytes(
    width: Int,
    height: Int,
    extraBeforeIdat: List<Pair<String, ByteArray>> = emptyList(),
    extraAfterIdat: List<Pair<String, ByteArray>> = emptyList(),
    trailing: ByteArray = ByteArray(0),
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    val ihdr = ByteBuffer.allocate(13)
        .putInt(width)
        .putInt(height)
        .put(8)
        .put(2)
        .put(0)
        .put(0)
        .put(0)
        .array()
    out.write(pngChunk("IHDR", ihdr))
    for ((type, data) in extraBeforeIdat) out.write(pngChunk(type, data))
    out.write(pngChunk("IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x03, 0x00, 0x00, 0x00, 0x00, 0x01)))
    for ((type, data) in extraAfterIdat) out.write(pngChunk(type, data))
    out.write(pngChunk("IEND", ByteArray(0)))
    out.write(trailing)
    return out.toByteArray()
}

private fun pngChunk(type: String, data: ByteArray): ByteArray {
    val typeBytes = type.toByteArray(StandardCharsets.US_ASCII)
    val crc = CRC32()
    crc.update(typeBytes)
    crc.update(data)
    val out = ByteBuffer.allocate(4 + 4 + data.size + 4)
    out.putInt(data.size)
    out.put(typeBytes)
    out.put(data)
    out.putInt(crc.value.toInt())
    return out.array()
}

fun jpegBytes(
    width: Int,
    height: Int,
    extraSegments: List<Pair<Int, ByteArray>> = emptyList(),
    includeJfif: Boolean = true,
    trailing: ByteArray = ByteArray(0),
): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0xFF.toByte(), 0xD8.toByte()))
    if (includeJfif) {
        val jfif = byteArrayOf(
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0,
            1, 1, 0, 0, 1, 0, 1, 0, 0,
        )
        writeJpegSegment(out, 0xE0, jfif)
    }
    for ((marker, payload) in extraSegments) writeJpegSegment(out, marker, payload)
    val sof = ByteBuffer.allocate(9)
        .put(8)
        .putShort(height.toShort())
        .putShort(width.toShort())
        .put(1)
        .put(1)
        .put(0x11)
        .put(0)
        .array()
    writeJpegSegment(out, 0xC0, sof)
    writeJpegSegment(out, 0xDA, byteArrayOf(1, 1, 0, 0, 63, 0))
    out.write(byteArrayOf(0x12, 0x34, 0xFF.toByte(), 0x00, 0x56))
    out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    out.write(trailing)
    return out.toByteArray()
}

private fun writeJpegSegment(out: ByteArrayOutputStream, marker: Int, payload: ByteArray) {
    out.write(0xFF)
    out.write(marker)
    val length = payload.size + 2
    out.write((length shr 8) and 0xFF)
    out.write(length and 0xFF)
    out.write(payload)
}
