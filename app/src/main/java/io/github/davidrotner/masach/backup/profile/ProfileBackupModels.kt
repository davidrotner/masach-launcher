package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.data.personalwallpaper.BoundedWallpaperDecoder
import io.github.davidrotner.masach.data.personalwallpaper.MonotonicClock
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperBackupExport
import io.github.davidrotner.masach.data.personalwallpaper.SystemMonotonicClock
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileValidationError
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant

/** Named profile areas that can differ between local and imported state. */
enum class ProfileField {
    WALLPAPER,
    MOTION,
    NICKNAME,
    SELECTION,
    ORDER,
    PERSONAL_WALLPAPER,
}

/** A field that differs, with both values so the UI can render a precise diff. */
data class ProfileFieldChange<T>(
    val before: T,
    val after: T,
)

/** Explicit app-selection difference; an empty selected set is not "all". */
data class ProfileSelectionDiff(
    val beforeMode: SelectionMode,
    val afterMode: SelectionMode,
    val addedPackages: List<String>,
    val removedPackages: List<String>,
) {
    val modeChanged: Boolean
        get() = beforeMode != afterMode

    val hasChanges: Boolean
        get() = modeChanged || addedPackages.isNotEmpty() || removedPackages.isNotEmpty()
}

/** Display-order difference, preserving the exact incoming order. */
data class ProfileOrderDiff(
    val before: List<String>,
    val after: List<String>,
    val added: List<String>,
    val removed: List<String>,
    val reordered: Boolean,
) {
    val hasChanges: Boolean
        get() = reordered || added.isNotEmpty() || removed.isNotEmpty()
}

/** Typed differences between the preview-time profile and the backup target. */
data class ProfileDiff(
    val wallpaper: ProfileFieldChange<String>?,
    val motionEnabled: ProfileFieldChange<Boolean>?,
    val nickname: ProfileFieldChange<String>?,
    val selection: ProfileSelectionDiff,
    val order: ProfileOrderDiff,
    val personalWallpaperIncluded: Boolean = false,
) {
    val changedFields: Set<ProfileField>
        get() = buildSet {
            if (wallpaper != null) add(ProfileField.WALLPAPER)
            if (motionEnabled != null) add(ProfileField.MOTION)
            if (nickname != null) add(ProfileField.NICKNAME)
            if (selection.hasChanges) add(ProfileField.SELECTION)
            if (order.hasChanges) add(ProfileField.ORDER)
            if (personalWallpaperIncluded) add(ProfileField.PERSONAL_WALLPAPER)
        }

    val hasChanges: Boolean
        get() = changedFields.isNotEmpty()
}

/**
 * Side-effect-free preview of an encrypted backup import.
 *
 * The preview captures [baseline] at preview time. Confirmation is a separate
 * call to [ProfileBackupAdapter.applyImport], which rejects the preview as
 * stale if the current profile no longer equals [baseline].
 *
 * [missingPackages] is informational: packages referenced by the backup that
 * are absent from the installed-package set supplied by the caller. Import
 * never filters them out, matching P2's absent-package and empty-selection
 * behavior. History and secrets are never part of this preview. When a
 * personal wallpaper is explicitly restored through the personal-wallpaper
 * integration, only bounded sanitized metadata is kept and its bytes stay
 * memory-only inside the controller until confirmed.
 */
data class ProfileImportPreview(
    val sourceVersionName: String,
    val sourceVersionCode: Int,
    val exportedAt: Instant,
    val baseline: ProfileSnapshot,
    val target: ProfileSnapshot,
    val diff: ProfileDiff,
    val missingPackages: List<String>,
    val missingSelectedPackages: List<String>,
    val missingOrderPackages: List<String>,
    val personalWallpaperPreview: WallpaperPreview? = null,
    val personalWallpaperBaselineSelection: PersonalWallpaperSelection? = null,
) {
    val hasChanges: Boolean
        get() = diff.hasChanges

    val includesPersonalWallpaper: Boolean
        get() = personalWallpaperPreview != null
}

sealed interface ProfileExportResult<out T> {
    data class Success<T>(val value: T) : ProfileExportResult<T>
    data class Rejected(val error: ProfileExportError) : ProfileExportResult<Nothing>
}

sealed interface ProfileExportError {
    data class InvalidProfile(val errors: List<ProfileValidationError>) : ProfileExportError
    data class InvalidBackupDocument(val failure: BackupFailure) : ProfileExportError
    data class PersonalWallpaper(val failure: PersonalWallpaperFailure) : ProfileExportError
}

sealed interface ProfilePreviewResult {
    data class Ready(val preview: ProfileImportPreview) : ProfilePreviewResult
    data class Rejected(val error: ProfilePreviewError) : ProfilePreviewResult
}

sealed interface ProfilePreviewError {
    data class BackupFormat(val failure: BackupFailure) : ProfilePreviewError
    data class InvalidProfile(val errors: List<ProfileValidationError>) : ProfilePreviewError

    /** No restore integration/controller was supplied; rejected, never silently stripped. */
    data object UnsupportedPersonalWallpaper : ProfilePreviewError

    /** The supplied personal-wallpaper restore pipeline rejected the bounded image. */
    data class PersonalWallpaper(val failure: PersonalWallpaperFailure) : ProfilePreviewError
}

sealed interface ProfileImportApplyResult {
    data class Applied(val snapshot: ProfileSnapshot) : ProfileImportApplyResult
    data object NoChanges : ProfileImportApplyResult

    data class StalePreview(
        val expectedProfile: ProfileSnapshot,
        val currentProfile: ProfileSnapshot,
    ) : ProfileImportApplyResult

    data class Rejected(val errors: List<ProfileValidationError>) : ProfileImportApplyResult
    data class PersonalWallpaperRejected(val failure: PersonalWallpaperFailure) :
        ProfileImportApplyResult
    data object Cancelled : ProfileImportApplyResult
    data object StorageFailure : ProfileImportApplyResult
}

/** Explicit export provider adapter; default-off callers pass include=false. */
fun interface PersonalWallpaperExportSource {
    fun exportForBackup(include: Boolean): PersonalWallpaperBackupExport
}

/**
 * Shared integration object for backup export/restore over the real personal
 * wallpaper controller. [monotonicClock] must be the same clock the controller
 * uses so local physical confirmations satisfy preview monotonic bounds.
 */
data class PersonalWallpaperBackupConfig(
    val controller: PersonalWallpaperController,
    val owner: PersonalWallpaperOwnerContext = PersonalWallpaperOwnerContext(
        roomId = "local-backup",
        lifecycleId = "backup-preview",
        role = PersonalWallpaperRole.OWNER,
    ),
    val decoder: BoundedWallpaperDecoder,
    val monotonicClock: MonotonicClock = SystemMonotonicClock,
    val imageId: String = "backup-restore",
) {
    fun exportSource(): PersonalWallpaperExportSource =
        PersonalWallpaperExportSource { include -> controller.exportForBackup(include) }
}
