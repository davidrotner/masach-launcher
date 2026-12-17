package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.util.HebrewDate

/**
 * Non-destructive migration from the raw 1.0/1.1 `masach` preference keys.
 * Legacy keys are left untouched for rollback; the versioned profile key wins
 * once it exists.
 */
internal object ProfileMigration {
    const val KEY_WALLPAPER_INDEX = "wallpaper_index"
    const val KEY_MOTION_ENABLED = "motion_enabled"
    const val KEY_VISIBLE_PACKAGES = "visible_packages"
    const val KEY_ORDER = "order"
    const val KEY_RECENT = "recent"
    const val KEY_NICKNAME = "profile_nickname"

    fun from(preferences: ProfilePreferences): StoredProfile {
        // The original 1.0 order is Wallpapers.all; keep its stable ids, not the index.
        val legacyIndex = preferences.getInt(KEY_WALLPAPER_INDEX, Wallpapers.DEFAULT_INDEX)
        val wallpaperId = Wallpapers.all[Wallpapers.clamp(legacyIndex)].id
        val motionEnabled = preferences.getBoolean(KEY_MOTION_ENABLED, false)

        val rawSelection = if (preferences.contains(KEY_VISIBLE_PACKAGES)) {
            preferences.getStringSet(KEY_VISIBLE_PACKAGES, null)
        } else {
            null
        }
        // Missing selection means all. A present empty set is an explicit empty selected mode.
        val selectionMode = if (rawSelection == null) SelectionMode.ALL else SelectionMode.SELECTED
        val selectedPackages = rawSelection.orEmpty()
            .mapNotNull { normalizePackage(it) }
            .toSet()

        val order = decodeList(preferences.getString(KEY_ORDER, null))
            .mapNotNull { normalizePackage(it) }
            .distinct()

        val recent = decodeList(preferences.getString(KEY_RECENT, null))
            .mapNotNull { normalizePackage(it) }

        val nickname = HebrewDate.cleanNickname(preferences.getString(KEY_NICKNAME, ""))
        val snapshot = ProfileSnapshot(
            schemaVersion = ProfileSchema.CURRENT_VERSION,
            wallpaperId = wallpaperId,
            motionEnabled = motionEnabled,
            selectionMode = selectionMode,
            selectedPackages = selectedPackages,
            order = order,
            nickname = nickname,
        )
        return StoredProfile(snapshot, recent)
    }

    private fun decodeList(raw: String?): List<String> =
        raw.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    private fun normalizePackage(raw: String): String? =
        raw.trim().takeIf { ProfileValidator.isValidPackageId(it) }
}
