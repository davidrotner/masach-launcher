package io.github.davidrotner.masach.remote.profile

import io.github.davidrotner.masach.data.profile.ProfileSchema
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileValidationError
import io.github.davidrotner.masach.data.profile.ProfileValidator
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.util.HebrewDate

/**
 * Maps a validated 2.1 wire profile into the local versioned profile.
 *
 * The local build only renders five bundled wallpaper IDs while the v1
 * contract accepts any pattern. A known ID maps directly; "default" or an
 * unknown remote ID falls back to a known local wallpaper while keeping the
 * exact remote value in [ProfileSnapshot.remoteWallpaperId] so a later commit
 * is still compared/applied faithfully.
 */
object RemoteProfileMapper {
    fun toLocalSnapshot(
        fields: ProfileEditableFields,
        current: ProfileSnapshot,
    ): ProfileSnapshot {
        val localWallpaper = when {
            ProfileValidator.isKnownWallpaperId(fields.wallpaperId) -> fields.wallpaperId
            fields.wallpaperId == "default" -> ProfileSchema.DEFAULT_WALLPAPER_ID
            ProfileValidator.isKnownWallpaperId(current.wallpaperId) -> current.wallpaperId
            else -> ProfileSchema.DEFAULT_WALLPAPER_ID
        }
        val remoteWallpaperId = if (ProfileValidator.isKnownWallpaperId(fields.wallpaperId)) {
            null
        } else {
            fields.wallpaperId
        }
        val selected = when (fields.selectionMode) {
            SelectionMode.ALL -> emptySet()
            SelectionMode.SELECTED -> fields.order.filterNot { it in fields.hidden }.toSet()
        }
        return ProfileSnapshot(
            schemaVersion = ProfileSchema.CURRENT_VERSION,
            wallpaperId = localWallpaper,
            motionEnabled = fields.motionEnabled,
            selectionMode = fields.selectionMode,
            selectedPackages = selected,
            order = fields.order.toList(),
            // Contract nicknames may contain surrounding spaces; local policy
            // normalizes consistently (trim + <=32 code points, no controls).
            nickname = HebrewDate.cleanNickname(fields.nickname),
            hiddenPackages = fields.hidden.toSet(),
            roomName = fields.roomName,
            remoteWallpaperId = remoteWallpaperId,
        )
    }

    /** Local validation errors after schema mapping (known local wallpaper, nickname, package IDs...). */
    fun validateLocalSnapshot(snapshot: ProfileSnapshot): List<ProfileValidationError> =
        ProfileValidator.validate(snapshot)
}
