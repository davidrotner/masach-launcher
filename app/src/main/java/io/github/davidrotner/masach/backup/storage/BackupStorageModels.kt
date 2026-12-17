package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupDocument

/**
 * Stable failure categories for the local-file backup layer.
 *
 * These values are safe to show or map to localized UI text. They never
 * contain a URI, password, document field, or key material.
 */
enum class BackupStorageFailure {
    CANCELLED,
    INVALID_URI,
    OPEN_FAILED,
    READ_FAILED,
    FILE_TOO_LARGE,
    EXPORT_OPEN_FAILED,
    EXPORT_WRITE_FAILED,
    INVALID_BACKUP_FIELD,
    BACKUP_SIZE_UNSUPPORTED,
    INVALID_BACKUP_FORMAT,
    UNSUPPORTED_BACKUP_VERSION,
    UNSUPPORTED_BACKUP_ALGORITHM,
    AUTHENTICATION_FAILED,
    UNKNOWN_SCHEMA,
    UNSUPPORTED_SCHEMA_VERSION,
    CRYPTO_UNAVAILABLE,
    WALLPAPER_SIZE_INVALID,
    WALLPAPER_TYPE_UNSUPPORTED,
    WALLPAPER_CORRUPT,
    WALLPAPER_DIMENSIONS_TOO_LARGE,
    WALLPAPER_PIXEL_BUDGET_EXCEEDED,
    WALLPAPER_DECODE_FAILED,
}

/** Image formats accepted for an optional personal wallpaper. */
enum class BackupWallpaperFormat(val mimeType: String) {
    JPEG("image/jpeg"),
    PNG("image/png"),
}

/** Metadata produced only after the wallpaper bytes passed all validation. */
data class ValidatedWallpaper(
    val format: BackupWallpaperFormat,
    val width: Int,
    val height: Int,
    val byteCount: Int,
) {
    val pixelCount: Long
        get() = width.toLong() * height.toLong()
}

/**
 * Fully validated backup ready for preview and explicit user confirmation.
 *
 * Creating this value performs no apply/replace/pairing action. The caller
 * decides whether and when to pass [document] to the profile store.
 */
data class BackupRestorePreview(
    val document: BackupDocument,
    val wallpaper: ValidatedWallpaper? = null,
)

sealed interface BackupRestoreResult {
    /** Complete validation succeeded; nothing has been applied yet. */
    data class Ready(val preview: BackupRestorePreview) : BackupRestoreResult

    /** No document is exposed on any failure or cancellation. */
    data class Rejected(val failure: BackupStorageFailure) : BackupRestoreResult
}

sealed interface BackupExportResult {
    /** The encrypted bytes were fully written and flushed/closed. */
    data class Exported(val bytesWritten: Int) : BackupExportResult

    /**
     * Export did not complete.
     *
     * [partialWrite] is true when the destination was opened/created or bytes
     * were written, so the selected document may contain an empty, partial or
     * unconfirmed backup (even when [bytesWritten] is zero). The layer never
     * deletes the selected/created document or unrelated documents and leaves
     * cleanup decisions to the owner.
     */
    data class Failed(
        val failure: BackupStorageFailure,
        val bytesWritten: Long = 0L,
        val partialWrite: Boolean = false,
    ) : BackupExportResult
}

enum class BackupPickerFailure {
    INVALID_URI,
}

sealed interface BackupPickerOutcome {
    data class Selected(val uri: String) : BackupPickerOutcome {
        override fun toString(): String = "Selected(uri=<redacted>)"
    }

    data object Cancelled : BackupPickerOutcome

    data class Failed(val failure: BackupPickerFailure) : BackupPickerOutcome
}

sealed interface BackupPickerLaunchResult {
    data object Launched : BackupPickerLaunchResult

    /** No SAF document picker activity is available on this device. */
    data object MissingPicker : BackupPickerLaunchResult

    /** The picker could not be started (for example, blocked by policy). */
    data object Unavailable : BackupPickerLaunchResult
}

/** Cooperative cancellation checked between bounded read/write operations. */
fun interface BackupCancellation {
    fun isCancelled(): Boolean

    companion object {
        val NONE: BackupCancellation = BackupCancellation { false }
    }
}
