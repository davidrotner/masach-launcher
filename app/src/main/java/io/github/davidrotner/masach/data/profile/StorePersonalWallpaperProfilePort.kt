package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperProfilePort
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperValidation

/**
 * Production [PersonalWallpaperProfilePort] over the real versioned profile
 * store. Selection commits are compare-and-swap inside the same profile lock
 * and SharedPreferences commit as the rest of the profile, preserving recent
 * history, secrets and remote 2.1 revision/baseline/receipt state.
 */
class StorePersonalWallpaperProfilePort(
    private val settings: Settings,
) : PersonalWallpaperProfilePort {
    override fun commitWallpaperSelection(
        transactionId: String,
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean {
        if (!PersonalWallpaperValidation.isLowerHex(transactionId, 32)) return false
        return settings.commitPersonalWallpaperSelection(expectedCurrent, next)
    }

    override fun readCommittedSelection(): PersonalWallpaperSelection? =
        settings.readPersonalWallpaperSelectionForPort()
}

/** Result of a confirmed backup restore that atomically replaces profile + selection. */
sealed interface PersonalWallpaperRestoreCommitResult {
    data object Success : PersonalWallpaperRestoreCommitResult
    data class Stale(
        val currentProfile: ProfileSnapshot,
        val currentSelection: PersonalWallpaperSelection?,
    ) : PersonalWallpaperRestoreCommitResult
    data class Rejected(val errors: List<ProfileValidationError>) : PersonalWallpaperRestoreCommitResult
    data object StorageFailure : PersonalWallpaperRestoreCommitResult
}
