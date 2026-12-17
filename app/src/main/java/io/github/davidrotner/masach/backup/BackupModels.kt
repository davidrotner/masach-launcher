package io.github.davidrotner.masach.backup

import java.time.Instant

/**
 * Versioned plaintext document carried inside an encrypted backup.
 *
 * This is an independent DTO: it does not reference Android, `Settings`, or
 * the UI model. A P2 adapter maps the local profile to [BackupProfile] and
 * supplies the source app version and export timestamp when creating a file.
 */
data class BackupDocument(
    val exportedAt: Instant,
    val sourceVersionName: String,
    val sourceVersionCode: Int,
    val profile: BackupProfile,
    val schemaVersion: Int = BackupFormat.SCHEMA_VERSION,
)

/**
 * Explicit app visibility mode from P2.
 *
 * [All] intentionally carries no package list. [Selected] with an empty set
 * is valid and preserves the "last visible app removed" state instead of
 * silently revealing all apps.
 */
sealed interface BackupAppSelection {
    data object All : BackupAppSelection

    data class Selected(val packages: Set<String>) : BackupAppSelection {
        override fun toString(): String = "Selected(packages=${packages.size})"
    }
}

/**
 * Allowlisted personal settings that may be exported.
 *
 * Deliberately absent: recent/history, usage stats, permissions, pairing,
 * keys, network addresses, room names, and any server identifiers.
 *
 * [personalWallpaper] is null unless the owner explicitly chose to include
 * the optional image. When present it must be 1..MAX_PERSONAL_WALLPAPER_BYTES.
 */
data class BackupProfile(
    val wallpaperId: String,
    val motionEnabled: Boolean,
    val nickname: String,
    val selection: BackupAppSelection,
    val order: List<String> = emptyList(),
    val personalWallpaper: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is BackupProfile) return false
        if (wallpaperId != other.wallpaperId) return false
        if (motionEnabled != other.motionEnabled) return false
        if (nickname != other.nickname) return false
        if (selection != other.selection) return false
        if (order != other.order) return false
        return when {
            personalWallpaper === other.personalWallpaper -> true
            personalWallpaper == null || other.personalWallpaper == null -> false
            else -> personalWallpaper.contentEquals(other.personalWallpaper)
        }
    }

    override fun hashCode(): Int {
        var result = wallpaperId.hashCode()
        result = 31 * result + motionEnabled.hashCode()
        result = 31 * result + nickname.hashCode()
        result = 31 * result + selection.hashCode()
        result = 31 * result + order.hashCode()
        result = 31 * result + (personalWallpaper?.contentHashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "BackupProfile(wallpaperId=$wallpaperId, motionEnabled=$motionEnabled, " +
            "nickname=<redacted>, selection=$selection, orderCount=${order.size}, " +
            "personalWallpaperBytes=${personalWallpaper?.size ?: 0})"
}
