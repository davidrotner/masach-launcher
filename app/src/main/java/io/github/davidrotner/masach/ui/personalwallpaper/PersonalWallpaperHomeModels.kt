package io.github.davidrotner.masach.ui.personalwallpaper

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.HomeWallpaperLoad
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLifecycleProvider
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLimits
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRecord
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperTokenSource
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperValidation
import io.github.davidrotner.masach.data.personalwallpaper.SecureRandomPersonalWallpaperTokens
import io.github.davidrotner.masach.data.profile.PersonalWallpaperProfileCommitResult
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID

/**
 * One decoded Home wallpaper. Implementations own native memory and must
 * release it exactly when the state is replaced, cleared or disposed.
 */
interface PersonalWallpaperHomeImage {
    val width: Int
    val height: Int
    fun recycle()
}

/**
 * Home-facing wallpaper presentation. Only [Personal] holds a decoded private
 * image; [Bundled] and [BundledFallback] always render the bundled wallpaper
 * and never attempt to read the private file directly.
 */
sealed interface PersonalWallpaperHomeUiState {
    data object Loading : PersonalWallpaperHomeUiState

    data class Bundled(
        val wallpaperId: String,
    ) : PersonalWallpaperHomeUiState

    data class BundledFallback(
        val wallpaperId: String,
        val failure: PersonalWallpaperFailure,
    ) : PersonalWallpaperHomeUiState

    data class Personal(
        val recordId: String,
        val width: Int,
        val height: Int,
        val image: PersonalWallpaperHomeImage,
    ) : PersonalWallpaperHomeUiState
}

fun interface PersonalWallpaperHomeDecoder {
    /**
     * Decodes sanitized stored bytes with a bounded allocation. The caller
     * wipes [sanitizedBytes] immediately after this call, so implementations
     * must not retain the input array.
     */
    fun decode(record: PersonalWallpaperRecord, sanitizedBytes: ByteArray): PersonalWallpaperHomeImage?
}

fun PersonalWallpaperHomeUiState.releaseHomeImage() {
    if (this is PersonalWallpaperHomeUiState.Personal) {
        runCatching { image.recycle() }
    }
}

/**
 * Replaces the visible wallpaper state and releases the previous private
 * bitmap synchronously so Home never retains more than one decoded personal
 * wallpaper at a time.
 */
fun replacePersonalWallpaperHomeState(
    previous: PersonalWallpaperHomeUiState,
    next: PersonalWallpaperHomeUiState,
): PersonalWallpaperHomeUiState {
    val previousImage = (previous as? PersonalWallpaperHomeUiState.Personal)?.image
    val nextImage = (next as? PersonalWallpaperHomeUiState.Personal)?.image
    if (previousImage != null && previousImage !== nextImage) {
        runCatching { previousImage.recycle() }
    }
    return next
}

/**
 * Runs the Home resolution on the caller's background dispatcher: one recover
 * pass is handled by Home, then [load] resolves committed profile selection,
 * bounds-decodes only sanitized stored bytes, wipes those bytes in finally, and
 * falls back honestly to the bundled wallpaper on corruption or decode failure.
 */
class PersonalWallpaperHomeLoader(
    private val controller: PersonalWallpaperController,
    private val decoder: PersonalWallpaperHomeDecoder,
) {
    fun load(bundledWallpaperId: String): PersonalWallpaperHomeUiState {
        val bundledId = bundledWallpaperId.ifBlank { "mountains" }
        val resolved = try {
            controller.resolveForHome(bundledId)
        } catch (_: Exception) {
            return PersonalWallpaperHomeUiState.BundledFallback(
                bundledId,
                PersonalWallpaperFailure.STORAGE_FAILED,
            )
        } catch (_: OutOfMemoryError) {
            return PersonalWallpaperHomeUiState.BundledFallback(
                bundledId,
                PersonalWallpaperFailure.DECODE_FAILED,
            )
        }
        return when (resolved) {
            is HomeWallpaperLoad.Bundled -> PersonalWallpaperHomeUiState.Bundled(resolved.wallpaperId)
            is HomeWallpaperLoad.BundledFallback -> PersonalWallpaperHomeUiState.BundledFallback(
                resolved.wallpaperId,
                resolved.failure,
            )
            is HomeWallpaperLoad.Personal -> decodePersonal(bundledId, resolved)
        }
    }

    private fun decodePersonal(
        bundledId: String,
        resolved: HomeWallpaperLoad.Personal,
    ): PersonalWallpaperHomeUiState {
        val wallpaper = resolved.wallpaper
        val record = wallpaper.record
        val bytes = wallpaper.sanitizedBytes
        var image: PersonalWallpaperHomeImage? = null
        try {
            if (bytes.isEmpty() || bytes.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES) {
                return PersonalWallpaperHomeUiState.BundledFallback(
                    bundledId,
                    PersonalWallpaperFailure.DECODE_FAILED,
                )
            }
            image = decoder.decode(record, bytes)
        } catch (_: Exception) {
            image = null
        } catch (_: OutOfMemoryError) {
            image = null
        } finally {
            bytes.fill(0)
        }
        val decoded = image ?: return PersonalWallpaperHomeUiState.BundledFallback(
            bundledId,
            PersonalWallpaperFailure.DECODE_FAILED,
        )
        if (decoded.width != record.width || decoded.height != record.height) {
            runCatching { decoded.recycle() }
            return PersonalWallpaperHomeUiState.BundledFallback(
                bundledId,
                PersonalWallpaperFailure.DECODE_FAILED,
            )
        }
        return PersonalWallpaperHomeUiState.Personal(
            recordId = record.id,
            width = record.width,
            height = record.height,
            image = decoded,
        )
    }
}

/** Truthful, category-only UI copy; never includes paths, bytes or hashes. */
fun personalWallpaperFailureMessage(failure: PersonalWallpaperFailure): String = when (failure) {
    PersonalWallpaperFailure.CORRUPT_STATE ->
        "הרקע האישי פגום או חסר — מוצג רקע רגיל."
    PersonalWallpaperFailure.STORAGE_UNAVAILABLE ->
        "אחסון הרקע האישי אינו זמין — מוצג רקע רגיל."
    PersonalWallpaperFailure.STORAGE_FAILED ->
        "שמירת הרקע האישי נכשלה — הרקע הקודם נשאר."
    PersonalWallpaperFailure.PROFILE_COMMIT_FAILED ->
        "שמירת הרקע האישי נכשלה והפרופיל לא נשמר — הרקע הקודם נשאר."
    PersonalWallpaperFailure.DECODE_FAILED ->
        "לא ניתן לפענח את הרקע האישי — מוצג רקע רגיל."
    PersonalWallpaperFailure.ENCODE_FAILED,
    PersonalWallpaperFailure.ENCODED_INVALID,
    PersonalWallpaperFailure.ENCODED_TOO_LARGE,
    -> "לא ניתן להכין את התמונה לרקע — נסו תמונה אחרת."
    PersonalWallpaperFailure.INVALID_PIXELS ->
        "התמונה אינה מתאימה לשימוש כרקע אישי."
    PersonalWallpaperFailure.NOT_OWNER ->
        "רק בעל הבית יכול לשמור רקע אישי."
    PersonalWallpaperFailure.LIFECYCLE_CHANGED ->
        "הפעולה בוטלה כי מצב מסך הבית השתנה."
    PersonalWallpaperFailure.PREVIEW_EXPIRED ->
        "פג הזמן לתצוגה המקדימה — יש לפתוח תצוגה חדשה."
    PersonalWallpaperFailure.PREVIEW_NOT_FOUND,
    PersonalWallpaperFailure.CONFIRMATION_REJECTED,
    PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
    PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL,
    PersonalWallpaperFailure.CONFIRMATION_EXPIRED,
    PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED,
    PersonalWallpaperFailure.NOT_CONFIRMED,
    -> "האישור הפיזי לא התקבל — הרקע הקודם נשאר."
    PersonalWallpaperFailure.INVALID_CONTEXT ->
        "אין הקשר תקף לשמירת הרקע האישי."
    PersonalWallpaperFailure.NOT_CHOSEN,
    PersonalWallpaperFailure.NO_ACTIVE_WALLPAPER,
    -> "לא נבחר רקע אישי."
}

/**
 * Selecting a bundled wallpaper is an owner action that atomically stores the
 * chosen bundled id and clears any private personal-wallpaper selection in the
 * same durable profile commit (preserving recent history, secrets and remote
 * revision/baseline/receipt). On failure nothing changes.
 */
fun selectBundledWallpaper(
    settings: Settings,
    bundledWallpaperId: String,
    controller: PersonalWallpaperController? = null,
): Boolean {
    return try {
        val baseline = settings.profileSnapshot()
        val currentSelection = settings.readPersonalWallpaperSelectionForPort()
        val result = settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
            expectedBaseline = baseline,
            snapshot = baseline.copy(wallpaperId = bundledWallpaperId),
            expectedSelection = currentSelection,
            nextSelection = null,
        )
        if (result !is PersonalWallpaperProfileCommitResult.Success) {
            false
        } else {
            if (controller != null) {
                runCatching { controller.discardUnselectedWallpaper() }
            }
            true
        }
    } catch (_: Exception) {
        false
    }
}

/** Deterministic opaque room id derived only from paired room identity. */
object PersonalWallpaperHomeIdentity {
    private const val LOCAL_ROOM_ID = "local-home"

    fun roomId(paired: Boolean, roomName: String): String {
        val name = if (paired) roomName.trim() else ""
        if (name.isEmpty()) return LOCAL_ROOM_ID
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(name.toByteArray(StandardCharsets.UTF_8))
        val builder = StringBuilder("room-")
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append("0123456789abcdef"[value ushr 4])
            builder.append("0123456789abcdef"[value and 0x0F])
            if (builder.length >= 37) break
        }
        return builder.toString()
    }
}

/**
 * Lifecycle provider shared by the Home controller and the backup preview
 * config. Every transition mints a fresh, never-reused opaque lifecycleId so a
 * stale preview/confirmation cannot survive pause/resume, room/identity change
 * or receiver-session change. Home calls `onLifecycleChanged()` immediately
 * after [transition] to wipe in-memory preview bytes.
 */
class HomePersonalWallpaperLifecycle(
    private val tokens: PersonalWallpaperTokenSource = SecureRandomPersonalWallpaperTokens(),
) : PersonalWallpaperLifecycleProvider {
    private val lock = Any()
    private var currentLifecycle: PersonalWallpaperLifecycle? = null
    private var sequence: Long = 0L

    fun transition(roomId: String, active: Boolean): PersonalWallpaperLifecycle =
        synchronized(lock) {
            val safeRoomId = if (PersonalWallpaperValidation.isValidOpaqueId(
                    roomId,
                    PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
                )
            ) {
                roomId
            } else {
                PersonalWallpaperHomeIdentity.roomId(paired = true, roomName = roomId)
            }
            sequence += 1L
            val token = try {
                tokens.nextHex(8)
            } catch (_: Exception) {
                ""
            }
            var lifecycleId = "life-$sequence-$token"
            if (!PersonalWallpaperValidation.isValidOpaqueId(
                    lifecycleId,
                    PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
                )
            ) {
                lifecycleId = "life-$sequence-${UUID.randomUUID()}"
            }
            val next = PersonalWallpaperLifecycle(
                roomId = safeRoomId,
                lifecycleId = lifecycleId,
                active = active,
            )
            currentLifecycle = next
            next
        }

    override fun current(): PersonalWallpaperLifecycle? = synchronized(lock) { currentLifecycle }

    /** Current owner context; controller still revalidates active lifecycle on every call. */
    fun ownerContext(): PersonalWallpaperOwnerContext? {
        val lifecycle = current() ?: return null
        return PersonalWallpaperOwnerContext(
            roomId = lifecycle.roomId,
            lifecycleId = lifecycle.lifecycleId,
            role = PersonalWallpaperRole.OWNER,
        )
    }

    fun activeOwnerContext(): PersonalWallpaperOwnerContext? {
        val lifecycle = current() ?: return null
        if (!lifecycle.active) return null
        return PersonalWallpaperOwnerContext(
            roomId = lifecycle.roomId,
            lifecycleId = lifecycle.lifecycleId,
            role = PersonalWallpaperRole.OWNER,
        )
    }
}
