package io.github.davidrotner.masach.data.personalwallpaper

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Fixed safety bounds for the personal-wallpaper pipeline. They match the
 * M1/M3 image limits and the P3 backup blob limit so no stage can silently
 * accept a larger image or store a larger sanitized copy.
 */
object PersonalWallpaperLimits {
    const val MAX_SIDE = 4096
    const val MAX_PIXELS = 8_294_400L
    const val MAX_ENCODED_BYTES = 26_214_400
    const val DEFAULT_PREVIEW_TTL_MS = 120_000L
    const val MAX_ROOM_ID_LENGTH = 128
    const val MAX_IMAGE_ID_LENGTH = 128
}

/**
 * EXIF orientation values 1..8. The transform is applied exactly once to the
 * decoded pixel grid before re-encoding. Sanitized output carries no EXIF, so
 * loading stored bytes must never rotate them again.
 */
enum class PersonalWallpaperOrientation(val exifValue: Int, val swapsAxes: Boolean) {
    NORMAL(1, false),
    FLIP_HORIZONTAL(2, false),
    ROTATE_180(3, false),
    FLIP_VERTICAL(4, false),
    TRANSPOSE(5, true),
    ROTATE_90(6, true),
    TRANSVERSE(7, true),
    ROTATE_270(8, true);

    companion object {
        fun fromExif(value: Int): PersonalWallpaperOrientation? =
            entries.firstOrNull { it.exifValue == value }
    }
}

/** Image formats accepted for sanitized personal-wallpaper storage. */
enum class PersonalWallpaperFormat(val mimeType: String) {
    PNG("image/png"),
    JPEG("image/jpeg"),
}

/** Stable, non-sensitive failure categories safe to map to UI text. */
enum class PersonalWallpaperFailure {
    NOT_OWNER,
    INVALID_CONTEXT,
    INVALID_PIXELS,
    LIFECYCLE_CHANGED,
    DECODE_FAILED,
    ENCODE_FAILED,
    ENCODED_INVALID,
    ENCODED_TOO_LARGE,
    PREVIEW_NOT_FOUND,
    PREVIEW_EXPIRED,
    CONFIRMATION_REJECTED,
    CONFIRMATION_MISMATCH,
    CONFIRMATION_NOT_PHYSICAL,
    CONFIRMATION_EXPIRED,
    CONFIRMATION_ALREADY_USED,
    NOT_CONFIRMED,
    STORAGE_UNAVAILABLE,
    STORAGE_FAILED,
    CORRUPT_STATE,
    PROFILE_COMMIT_FAILED,
    NOT_CHOSEN,
    NO_ACTIVE_WALLPAPER,
}

/**
 * A bounded decoded pixel grid. Construct only through [fromVerified] after the
 * M1/M3 receiver has verified SHA-256, structure, dimensions and codecs. This
 * type deliberately has no path to the original encoded bytes/EXIF/metadata.
 */
class WallpaperPixels private constructor(
    val width: Int,
    val height: Int,
    private val argb: IntArray,
) {
    fun copyArgb(): IntArray = argb.copyOf()

    /** Destroys the internal pixel buffer; the object cannot be reused afterwards. */
    fun wipe() {
        argb.fill(0)
    }

    override fun toString(): String =
        "WallpaperPixels(${width}x$height, pixels=<redacted>)"

    companion object {
        fun fromVerified(width: Int, height: Int, argb: IntArray): WallpaperPixels? {
            if (width !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
            if (height !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
            if (width.toLong() * height.toLong() > PersonalWallpaperLimits.MAX_PIXELS) return null
            if (argb.size != width * height) return null
            return WallpaperPixels(width, height, argb.copyOf())
        }

        internal fun fromOwned(width: Int, height: Int, argb: IntArray): WallpaperPixels =
            WallpaperPixels(width, height, argb)
    }
}

/**
 * Applies [orientation] once to a copy of [source]. The source buffer is not
 * modified here; callers consume/wipe it after the encode completes.
 */
fun applyOrientationOnce(
    source: WallpaperPixels,
    orientation: PersonalWallpaperOrientation,
): WallpaperPixels {
    val w = source.width
    val h = source.height
    val src = source.copyArgb()
    val outW = if (orientation.swapsAxes) h else w
    val outH = if (orientation.swapsAxes) w else h
    val out = IntArray(outW * outH)
    try {
        for (y in 0 until outH) {
            for (x in 0 until outW) {
                val sx: Int
                val sy: Int
                when (orientation) {
                    PersonalWallpaperOrientation.NORMAL -> { sx = x; sy = y }
                    PersonalWallpaperOrientation.FLIP_HORIZONTAL -> { sx = w - 1 - x; sy = y }
                    PersonalWallpaperOrientation.ROTATE_180 -> { sx = w - 1 - x; sy = h - 1 - y }
                    PersonalWallpaperOrientation.FLIP_VERTICAL -> { sx = x; sy = h - 1 - y }
                    PersonalWallpaperOrientation.TRANSPOSE -> { sx = y; sy = x }
                    PersonalWallpaperOrientation.ROTATE_90 -> { sx = y; sy = h - 1 - x }
                    PersonalWallpaperOrientation.TRANSVERSE -> { sx = w - 1 - y; sy = h - 1 - x }
                    PersonalWallpaperOrientation.ROTATE_270 -> { sx = w - 1 - y; sy = x }
                }
                out[y * outW + x] = src[sy * w + sx]
            }
        }
    } finally {
        src.fill(0)
    }
    return WallpaperPixels.fromOwned(outW, outH, out)
}

/** Role of the actor that initiated a wallpaper action. Only OWNER may save. */
enum class PersonalWallpaperRole {
    OWNER,
    FAMILY,
    GUEST,
}

/** Room + lifecycle binding supplied by the caller and checked on every step. */
data class PersonalWallpaperOwnerContext(
    val roomId: String,
    val lifecycleId: String,
    val role: PersonalWallpaperRole,
) {
    override fun toString(): String =
        "PersonalWallpaperOwnerContext(roomId=$roomId, lifecycleId=$lifecycleId, role=$role)"
}

/** Current lifecycle of the active room. Inactive/null invalidates everything. */
data class PersonalWallpaperLifecycle(
    val roomId: String,
    val lifecycleId: String,
    val active: Boolean,
)

fun interface PersonalWallpaperLifecycleProvider {
    fun current(): PersonalWallpaperLifecycle?
}

fun interface MonotonicClock {
    fun nowMs(): Long
}

object SystemMonotonicClock : MonotonicClock {
    override fun nowMs(): Long = System.nanoTime() / 1_000_000L
}

fun interface PersonalWallpaperTokenSource {
    /** Returns lowercase hex of [byteCount] random bytes. */
    fun nextHex(byteCount: Int): String
}

class SecureRandomPersonalWallpaperTokens : PersonalWallpaperTokenSource {
    private val random = SecureRandom()

    override fun nextHex(byteCount: Int): String {
        require(byteCount in 1..64) { "byteCount" }
        val bytes = ByteArray(byteCount)
        try {
            random.nextBytes(bytes)
            return bytes.toLowerHex()
        } finally {
            bytes.fill(0)
        }
    }
}

/** Port that decodes bounded backup bytes to pixels + orientation; never returns the original. */
fun interface BoundedWallpaperDecoder {
    fun decode(encoded: ByteArray): DecodedWallpaperPixels?
}

/** Decoder output: verified bounded pixels plus the orientation still to apply. */
data class DecodedWallpaperPixels(
    val pixels: WallpaperPixels,
    val orientation: PersonalWallpaperOrientation,
)

/**
 * Encodes already-oriented opaque pixels into a metadata-free PNG/JPEG.
 * Implementations must not retain pixels or output beyond the call.
 */
fun interface SanitizedWallpaperEncoder {
    fun encode(oriented: WallpaperPixels): EncodedWallpaperImage?
}

class EncodedWallpaperImage(
    val format: PersonalWallpaperFormat,
    val bytes: ByteArray,
) {
    override fun toString(): String =
        "EncodedWallpaperImage(format=$format, bytes=<redacted:${bytes.size}>)"
}

/** Persisted, sanitized wallpaper metadata. No original filename/metadata is kept. */
data class PersonalWallpaperRecord(
    val id: String,
    val sha256: String,
    val format: PersonalWallpaperFormat,
    val width: Int,
    val height: Int,
    val byteCount: Int,
) {
    init {
        require(PersonalWallpaperValidation.isLowerHex(id, 32)) { "id" }
        require(PersonalWallpaperValidation.isLowerHex(sha256, 64)) { "sha256" }
        require(width in 1..PersonalWallpaperLimits.MAX_SIDE) { "width" }
        require(height in 1..PersonalWallpaperLimits.MAX_SIDE) { "height" }
        require(width.toLong() * height.toLong() <= PersonalWallpaperLimits.MAX_PIXELS) { "pixels" }
        require(byteCount in 1..PersonalWallpaperLimits.MAX_ENCODED_BYTES) { "byteCount" }
    }

    fun selection(): PersonalWallpaperSelection =
        PersonalWallpaperSelection(id = id, sha256 = sha256)
}

data class PersonalWallpaperSelection(
    val id: String,
    val sha256: String,
) {
    init {
        require(PersonalWallpaperValidation.isLowerHex(id, 32)) { "id" }
        require(PersonalWallpaperValidation.isLowerHex(sha256, 64)) { "sha256" }
    }
}

/**
 * Profile integration hook. The adapter must atomically persist the personal
 * wallpaper selection together with the profile in one durable commit,
 * compare-and-swap against [expectedCurrent], and return true only after the
 * commit is durable. On false/exception it must leave the previous profile and
 * selection untouched. [readCommittedSelection] is used only for crash
 * recovery reconciliation and must be side-effect free.
 */
interface PersonalWallpaperProfilePort {
    fun commitWallpaperSelection(
        transactionId: String,
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean

    fun readCommittedSelection(): PersonalWallpaperSelection?
}

/**
 * Narrow commit hook used when a replacement must be committed together with
 * another profile operation (for example an atomic P3 restore that replaces
 * both profile fields and the private wallpaper selection in one commit).
 */
fun interface PersonalWallpaperSelectionCommitter {
    fun commit(
        transactionId: String,
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean
}

/** Sanitized image returned to Home; [sanitizedBytes] is safe to decode/display. */
class ActivePersonalWallpaper(
    val record: PersonalWallpaperRecord,
    val sanitizedBytes: ByteArray,
) {
    override fun toString(): String =
        "ActivePersonalWallpaper(id=${record.id}, ${record.width}x${record.height}, " +
            "format=${record.format}, bytes=<redacted:${sanitizedBytes.size}>)"
}

sealed interface ActiveWallpaperLoad {
    data class Active(val wallpaper: ActivePersonalWallpaper) : ActiveWallpaperLoad
    data object None : ActiveWallpaperLoad
    data class Unavailable(val failure: PersonalWallpaperFailure) : ActiveWallpaperLoad
}

/**
 * Home-facing resolution that always keeps the bundled wallpaper available:
 * no personal selection falls back to bundled, and corruption/unavailability
 * falls back honestly while reporting the failure so Home never silently hides it.
 */
sealed interface HomeWallpaperLoad {
    data class Personal(val wallpaper: ActivePersonalWallpaper) : HomeWallpaperLoad
    data class Bundled(val wallpaperId: String) : HomeWallpaperLoad
    data class BundledFallback(
        val wallpaperId: String,
        val failure: PersonalWallpaperFailure,
    ) : HomeWallpaperLoad

    fun bundledWallpaperIdOrNull(): String? = when (this) {
        is Personal -> null
        is Bundled -> wallpaperId
        is BundledFallback -> wallpaperId
    }
}

sealed interface PersonalWallpaperPreviewResult {
    data class Ready(val preview: WallpaperPreview) : PersonalWallpaperPreviewResult
    data class Rejected(val failure: PersonalWallpaperFailure) : PersonalWallpaperPreviewResult
}

/** Preview metadata only; image bytes are read explicitly for the local preview UI. */
data class WallpaperPreview(
    val previewId: String,
    val roomId: String,
    val lifecycleId: String,
    val imageId: String,
    val sha256: String,
    val format: PersonalWallpaperFormat,
    val width: Int,
    val height: Int,
    val byteCount: Int,
    val expiresAtMonotonicMs: Long,
) {
    override fun toString(): String =
        "WallpaperPreview(id=$previewId, room=$roomId, lifecycle=$lifecycleId, " +
            "image=$imageId, digest=${sha256.take(12)}…, ${width}x$height, bytes=$byteCount)"
}

sealed interface PreviewBytesResult {
    class Ready(val bytes: ByteArray) : PreviewBytesResult {
        override fun toString(): String = "PreviewBytesResult.Ready(bytes=<redacted:${bytes.size}>)"
    }

    data class Rejected(val failure: PersonalWallpaperFailure) : PreviewBytesResult
}

enum class PhysicalInputSource {
    LOCAL_PHYSICAL_OK,
    NETWORK_COMMAND,
    AUTOMATED,
}

/**
 * Explicit physical owner approval event. Only the local TV D-pad OK handler
 * may create this with [PhysicalInputSource.LOCAL_PHYSICAL_OK]; network/remote
 * paths must never construct or forward one. Back/cancel uses [approved] false
 * (or simply never calls confirm).
 */
data class PhysicalOwnerConfirmation(
    val confirmationId: String,
    val previewId: String,
    val roomId: String,
    val lifecycleId: String,
    val imageId: String,
    val imageSha256: String,
    val source: PhysicalInputSource,
    val approved: Boolean,
    val occurredAtMonotonicMs: Long,
) {
    override fun toString(): String =
        "PhysicalOwnerConfirmation(id=$confirmationId, preview=$previewId, room=$roomId, " +
            "lifecycle=$lifecycleId, image=$imageId, source=$source, approved=$approved)"
}

/** Opaque result of a validated physical confirmation; single-use at save time. */
class ConfirmedPersonalWallpaper internal constructor(
    val previewId: String,
    val roomId: String,
    val lifecycleId: String,
    val imageId: String,
    val sha256: String,
    val format: PersonalWallpaperFormat,
    val width: Int,
    val height: Int,
    val byteCount: Int,
    val confirmationId: String,
    internal val commitToken: String,
) {
    override fun toString(): String =
        "ConfirmedPersonalWallpaper(preview=$previewId, room=$roomId, lifecycle=$lifecycleId, " +
            "image=$imageId, digest=${sha256.take(12)}…, confirmation=$confirmationId)"
}

sealed interface PersonalWallpaperConfirmationResult {
    data class Confirmed(val confirmed: ConfirmedPersonalWallpaper) :
        PersonalWallpaperConfirmationResult
    data class Rejected(val failure: PersonalWallpaperFailure) :
        PersonalWallpaperConfirmationResult
}

sealed interface PersonalWallpaperSaveResult {
    data class Saved(val record: PersonalWallpaperRecord) : PersonalWallpaperSaveResult
    data class Rejected(val failure: PersonalWallpaperFailure) : PersonalWallpaperSaveResult
}

sealed interface PersonalWallpaperCancelResult {
    data object Cancelled : PersonalWallpaperCancelResult
    data class Rejected(val failure: PersonalWallpaperFailure) : PersonalWallpaperCancelResult
}

sealed interface PersonalWallpaperRecoveryResult {
    data object Clean : PersonalWallpaperRecoveryResult
    data object RolledBack : PersonalWallpaperRecoveryResult
    data object Finalized : PersonalWallpaperRecoveryResult
    data class Failed(val failure: PersonalWallpaperFailure) : PersonalWallpaperRecoveryResult
}

sealed interface PersonalWallpaperBackupExport {
    data object NotChosen : PersonalWallpaperBackupExport
    data object Absent : PersonalWallpaperBackupExport
    class Exported(val sanitizedBytes: ByteArray) : PersonalWallpaperBackupExport {
        override fun toString(): String =
            "PersonalWallpaperBackupExport.Exported(bytes=<redacted:${sanitizedBytes.size}>)"
    }

    data class Rejected(val failure: PersonalWallpaperFailure) : PersonalWallpaperBackupExport
}

object PersonalWallpaperValidation {
    private val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$")
    private val HEX = Regex("^[0-9a-f]+$")

    fun isValidOpaqueId(value: String, maxLength: Int = 128): Boolean =
        value.length in 1..maxLength && OPAQUE_ID.matches(value)

    fun isLowerHex(value: String, length: Int): Boolean =
        value.length == length && HEX.matches(value)

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()

    fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8),
        )
}

internal fun ByteArray.toLowerHex(): String {
    val alphabet = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = alphabet[v ushr 4]
        out[i * 2 + 1] = alphabet[v and 0x0F]
    }
    return String(out)
}

internal fun String.lowerHexToBytes(expectedLength: Int): ByteArray? {
    if (length != expectedLength * 2) return null
    val out = ByteArray(expectedLength)
    for (i in 0 until expectedLength) {
        val hi = hexNibble(this[i * 2])
        val lo = hexNibble(this[i * 2 + 1])
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private fun hexNibble(c: Char): Int = when (c) {
    in '0'..'9' -> c - '0'
    in 'a'..'f' -> c - 'a' + 10
    else -> -1
}
