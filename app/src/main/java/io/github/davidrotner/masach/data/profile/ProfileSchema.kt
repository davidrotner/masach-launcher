package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import io.github.davidrotner.masach.util.HebrewDate
import java.time.Instant

/** Versioned local profile schema and validation rules. */
object ProfileSchema {
    const val CURRENT_VERSION = 1

    val DEFAULT_WALLPAPER_ID: String
        get() = Wallpapers.all[Wallpapers.DEFAULT_INDEX].id
}

/** Explicit selection mode; an empty [SELECTED] selection is never treated as [ALL]. */
enum class SelectionMode(val wireValue: String) {
    ALL("all"),
    SELECTED("selected");

    companion object {
        fun fromWire(value: String): SelectionMode? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/**
 * Typed, exportable profile snapshot for P3.
 *
 * Deliberately contains no launch history (`recent`), pairing data, keys or
 * other secrets. An empty [selectedPackages] with [SelectionMode.SELECTED]
 * means "nothing visible", not all apps.
 */
data class ProfileSnapshot(
    val schemaVersion: Int = ProfileSchema.CURRENT_VERSION,
    val wallpaperId: String = ProfileSchema.DEFAULT_WALLPAPER_ID,
    val motionEnabled: Boolean = false,
    val selectionMode: SelectionMode = SelectionMode.ALL,
    val selectedPackages: Set<String> = emptySet(),
    val order: List<String> = emptyList(),
    val nickname: String = "",
    val hiddenPackages: Set<String> = emptySet(),
    val roomName: String = "",
    /**
     * Exact remote wallpaper id when a 2.1 profile commit referenced an id
     * this local build does not render. [wallpaperId] remains a known local id.
     */
    val remoteWallpaperId: String? = null,
)

sealed interface ProfileValidationError {
    data object UnsupportedSchemaVersion : ProfileValidationError
    data class UnknownWallpaper(val wallpaperId: String) : ProfileValidationError
    data object SelectedPackagesInAllMode : ProfileValidationError
    data class InvalidPackageId(val field: PackageField, val value: String) : ProfileValidationError
    data class DuplicateOrderEntry(val packageName: String) : ProfileValidationError
    data class InvalidNickname(val nickname: String) : ProfileValidationError
    data class InvalidRoomName(val roomName: String) : ProfileValidationError
    data class HiddenNotInOrder(val packageName: String) : ProfileValidationError
    data class InvalidRemoteWallpaper(val wallpaperId: String) : ProfileValidationError

    enum class PackageField { SELECTED, HIDDEN, ORDER }
}

object ProfileValidator {
    // Matches the documented backup format and Android app-id segments: each
    // segment starts with an ASCII letter, then letters/digits/underscores.
    private val PACKAGE_ID = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)*$")
    private val CONTRACT_PACKAGE_ID = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val CONTRACT_WALLPAPER_ID = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    private const val MAX_PACKAGE_ID_LENGTH = 255

    fun isValidPackageId(value: String): Boolean =
        value.length in 1..MAX_PACKAGE_ID_LENGTH && PACKAGE_ID.matches(value)

    fun isContractPackageId(value: String): Boolean =
        value.length in 3..MAX_PACKAGE_ID_LENGTH && CONTRACT_PACKAGE_ID.matches(value)

    fun isContractWallpaperId(value: String): Boolean = CONTRACT_WALLPAPER_ID.matches(value)

    fun isKnownWallpaperId(value: String): Boolean =
        Wallpapers.all.any { it.id == value }

    fun validate(snapshot: ProfileSnapshot): List<ProfileValidationError> = buildList {
        if (snapshot.schemaVersion != ProfileSchema.CURRENT_VERSION) {
            add(ProfileValidationError.UnsupportedSchemaVersion)
        }
        if (!isKnownWallpaperId(snapshot.wallpaperId)) {
            add(ProfileValidationError.UnknownWallpaper(snapshot.wallpaperId))
        }
        if (snapshot.selectionMode == SelectionMode.ALL && snapshot.selectedPackages.isNotEmpty()) {
            add(ProfileValidationError.SelectedPackagesInAllMode)
        }
        snapshot.selectedPackages.forEach { pkg ->
            if (!isValidPackageId(pkg)) {
                add(
                    ProfileValidationError.InvalidPackageId(
                        ProfileValidationError.PackageField.SELECTED,
                        pkg,
                    )
                )
            }
        }
        val seenOrder = HashSet<String>()
        snapshot.order.forEach { pkg ->
            if (!isValidPackageId(pkg)) {
                add(
                    ProfileValidationError.InvalidPackageId(
                        ProfileValidationError.PackageField.ORDER,
                        pkg,
                    )
                )
            }
            if (!seenOrder.add(pkg)) {
                add(ProfileValidationError.DuplicateOrderEntry(pkg))
            }
        }
        if (snapshot.nickname != HebrewDate.cleanNickname(snapshot.nickname)) {
            add(ProfileValidationError.InvalidNickname(snapshot.nickname))
        }
        snapshot.hiddenPackages.forEach { pkg ->
            if (!isValidPackageId(pkg)) {
                add(
                    ProfileValidationError.InvalidPackageId(
                        ProfileValidationError.PackageField.HIDDEN,
                        pkg,
                    )
                )
            }
            if (pkg !in seenOrder) {
                add(ProfileValidationError.HiddenNotInOrder(pkg))
            }
        }
        if (snapshot.roomName.isNotEmpty()) {
            val count = snapshot.roomName.codePointCount(0, snapshot.roomName.length)
            if (count !in 1..64 ||
                snapshot.roomName.any { it.code < 0x20 || it.code == 0x7F }
            ) {
                add(ProfileValidationError.InvalidRoomName(snapshot.roomName))
            }
        }
        snapshot.remoteWallpaperId?.let { remote ->
            if (!isContractWallpaperId(remote)) {
                add(ProfileValidationError.InvalidRemoteWallpaper(remote))
            }
        }
    }
}

sealed interface ProfileImportResult {
    data object Success : ProfileImportResult
    data class Rejected(val errors: List<ProfileValidationError>) : ProfileImportResult
    data object StorageFailure : ProfileImportResult
}

internal enum class ProfileStorageProblem {
    MALFORMED,
    UNSUPPORTED_SCHEMA,
    UNKNOWN_FIELDS,
}

/** Read-only local profile view for backup/export/preview boundaries. */
internal sealed interface ProfileStorageRead {
    data class Ready(val snapshot: ProfileSnapshot) : ProfileStorageRead
    data class Unavailable(val problem: ProfileStorageProblem) : ProfileStorageRead
}

/** Result of an expected-baseline compare-and-swap profile import. */
internal sealed interface ProfileConditionalImportResult {
    data object Success : ProfileConditionalImportResult
    data class Rejected(val errors: List<ProfileValidationError>) : ProfileConditionalImportResult
    data class Stale(
        val expectedProfile: ProfileSnapshot,
        val currentProfile: ProfileSnapshot,
    ) : ProfileConditionalImportResult
    data object StorageFailure : ProfileConditionalImportResult
}

internal data class StoredProfile(
    val snapshot: ProfileSnapshot,
    val recent: List<String>,
    val personalWallpaperSelection: PersonalWallpaperSelection? = null,
    val remoteRevision: Long = 0L,
    val remoteBaseline: ProfileSnapshot? = null,
    val remoteAppliedReceipt: RemoteAppliedReceipt? = null,
)

/** Durable 2.1 applied-operation receipt for reconnect recovery after process death. */
internal data class RemoteAppliedReceipt(
    val requestId: String,
    val operationFingerprint: String,
    val revision: Long,
    val etag: String,
    val completedAt: Instant,
)

internal data class RemoteProfileState(
    val revision: Long,
    val snapshot: ProfileSnapshot,
    val remoteBaseline: ProfileSnapshot?,
)

internal sealed interface RemoteProfileApplyResult {
    data class Applied(
        val revision: Long,
        val snapshot: ProfileSnapshot,
    ) : RemoteProfileApplyResult

    data class Stale(
        val currentRevision: Long,
        val currentSnapshot: ProfileSnapshot,
    ) : RemoteProfileApplyResult

    data class Conflict(
        val currentRevision: Long,
        val currentSnapshot: ProfileSnapshot,
    ) : RemoteProfileApplyResult

    data class Rejected(
        val errors: List<ProfileValidationError>,
    ) : RemoteProfileApplyResult

    data object StorageFailure : RemoteProfileApplyResult
}

/** Result of atomically replacing the profile together with the private wallpaper selection. */
internal sealed interface PersonalWallpaperProfileCommitResult {
    data object Success : PersonalWallpaperProfileCommitResult

    data class Stale(
        val currentProfile: ProfileSnapshot,
        val currentSelection: PersonalWallpaperSelection?,
    ) : PersonalWallpaperProfileCommitResult

    data class Rejected(
        val errors: List<ProfileValidationError>,
    ) : PersonalWallpaperProfileCommitResult

    data object StorageFailure : PersonalWallpaperProfileCommitResult
}
