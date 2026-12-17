package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.profile.ProfileExportError
import io.github.davidrotner.masach.backup.profile.ProfileImportPreview
import io.github.davidrotner.masach.backup.profile.ProfilePreviewError
import io.github.davidrotner.masach.backup.storage.BackupStorageFailure
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.profile.ProfileValidationError
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

internal object BackupFailureText {
    private val EXPORTED_AT_FORMATTER: DateTimeFormatter = DateTimeFormatter
        .ofPattern("dd/MM/yyyy HH:mm 'UTC'", Locale.US)
        .withZone(ZoneOffset.UTC)

    fun formatExportedAt(instant: Instant): String = EXPORTED_AT_FORMATTER.format(instant)

    fun sourceVersionLine(preview: ProfileImportPreview): String =
        "גרסת מקור: ${preview.sourceVersionName} (קוד ${preview.sourceVersionCode})"

    fun exportedAtLine(preview: ProfileImportPreview): String =
        "תאריך ייצוא: ${formatExportedAt(preview.exportedAt)}"

    fun selectionModeLabel(mode: SelectionMode): String = when (mode) {
        SelectionMode.ALL -> "כל האפליקציות"
        SelectionMode.SELECTED -> "בחירה מפורשת"
    }

    fun wallpaperLabel(id: String): String =
        Wallpapers.all.firstOrNull { it.id == id }?.let { "${it.title} ($id)" } ?: id

    fun previewDiffLines(preview: ProfileImportPreview): List<String> {
        val diff = preview.diff
        if (!diff.hasChanges) {
            return listOf("אין שינויים בפרופיל המקומי לעומת הגיבוי.")
        }
        val lines = mutableListOf<String>()
        diff.wallpaper?.let { change ->
            lines += "רקע: ${wallpaperLabel(change.before)} → ${wallpaperLabel(change.after)}"
        }
        diff.motionEnabled?.let { change ->
            lines += "תנועת רקע: ${motionLabel(change.before)} → ${motionLabel(change.after)}"
        }
        diff.nickname?.let { change ->
            lines += "כינוי: \"${nicknameLabel(change.before)}\" → \"${nicknameLabel(change.after)}\""
        }
        if (diff.selection.hasChanges) {
            if (diff.selection.modeChanged) {
                lines += "בחירת אפליקציות: " +
                    "${selectionModeLabel(diff.selection.beforeMode)} → " +
                    selectionModeLabel(diff.selection.afterMode)
            }
            if (diff.selection.addedPackages.isNotEmpty()) {
                lines += "אפליקציות שנוספו לבחירה: " +
                    diff.selection.addedPackages.joinToString(", ")
            }
            if (diff.selection.removedPackages.isNotEmpty()) {
                lines += "אפליקציות שהוסרו מהבחירה: " +
                    diff.selection.removedPackages.joinToString(", ")
            }
            if (preview.target.selectionMode == SelectionMode.SELECTED &&
                preview.target.selectedPackages.isEmpty()
            ) {
                lines += "בחירה מפורשת ריקה: מסך הבית לא יציג אפליקציות (זה אינו מצב \"כל האפליקציות\")."
            }
        }
        if (diff.order.hasChanges) {
            if (diff.order.reordered) {
                lines += "סדר האפליקציות השתנה."
                lines += "סדר קודם: ${diff.order.before.joinToString(", ").ifEmpty { "(ריק)" }}"
                lines += "סדר חדש: ${diff.order.after.joinToString(", ").ifEmpty { "(ריק)" }}"
            }
            if (diff.order.added.isNotEmpty()) {
                lines += "אפליקציות שנוספו לסדר: ${diff.order.added.joinToString(", ")}"
            }
            if (diff.order.removed.isNotEmpty()) {
                lines += "אפליקציות שהוסרו מהסדר: ${diff.order.removed.joinToString(", ")}"
            }
        }
        if (diff.personalWallpaperIncluded) {
            val preview = preview.personalWallpaperPreview
            val details = if (preview != null) {
                " (${preview.width}×${preview.height}, ${preview.format.mimeType}, " +
                    "${preview.byteCount} בתים)"
            } else {
                ""
            }
            lines += "תמונת רקע אישית תיכלל בשחזור לאחר אישור מקומי מפורש$details. " +
                "היא מפוענחת מחדש ללא מטא-נתונים ומחליפה את הרקע האישי הקיים."
        }
        return lines
    }

    fun previewMissingLines(
        preview: ProfileImportPreview,
        packageCatalogAvailable: Boolean = true,
    ): List<String> {
        if (!packageCatalogAvailable) {
            return listOf(
                "לא ניתן היה לבדוק את רשימת האפליקציות במכשיר היעד " +
                    "(קטלוג האפליקציות אינו זמין כרגע). " +
                    "רשימת האפליקציות החסרות לא נבדקה ואינה מוצגת כלל; " +
                    "הרשומות נשמרות ואינן נמחקות. " +
                    "השחזור אינו מתקין אפליקציות ואינו יוצר צימוד."
            )
        }
        if (preview.missingPackages.isEmpty()) {
            return listOf("כל האפליקציות המוזכרות בגיבוי מותקנות במכשיר היעד.")
        }
        val lines = mutableListOf(
            "אפליקציות חסרות במכשיר היעד (${preview.missingPackages.size}): " +
                preview.missingPackages.joinToString(", ")
        )
        if (preview.missingSelectedPackages.isNotEmpty()) {
            lines += "חסרות בבחירה המפורשת: " +
                preview.missingSelectedPackages.joinToString(", ")
        }
        if (preview.missingOrderPackages.isNotEmpty()) {
            lines += "חסרות בסדר האפליקציות: " +
                preview.missingOrderPackages.joinToString(", ")
        }
        lines += "הרשומות נשמרות ואינן נמחקות. השחזור אינו מתקין אפליקציות ואינו יוצר צימוד."
        return lines
    }

    fun previewMissingLines(state: BackupUiState.Preview): List<String> =
        previewMissingLines(state.preview, state.packageCatalogAvailable)

    private fun motionLabel(enabled: Boolean): String = if (enabled) "פעילה" else "כבויה"

    private fun nicknameLabel(value: String): String = value.ifEmpty { "(ללא כינוי)" }

    fun exportFailureMessage(
        failure: BackupStorageFailure,
        partialWrite: Boolean,
        bytesWritten: Long,
    ): String = when {
        partialWrite -> "הגיבוי לא הושלם אחרי שהיעד נוצר או נפתח. " +
            "ייתכן שנוצר קובץ ריק, או קובץ חלק או לא מאומת ביעד" +
            "${if (bytesWritten > 0L) " ($bytesWritten בתים)" else ""}; " +
            "אין להשתמש בו כגיבוי."
        failure == BackupStorageFailure.EXPORT_OPEN_FAILED ->
            "לא ניתן לפתוח את היעד לשמירת הגיבוי. לא נוצר קובץ."
        failure == BackupStorageFailure.INVALID_URI ->
            "כתובת היעד שנבחרה אינה תקינה. לא נוצר קובץ."
        failure == BackupStorageFailure.CANCELLED ->
            "הייצוא בוטל. לא נוצר קובץ."
        failure == BackupStorageFailure.CRYPTO_UNAVAILABLE ->
            "הצפנה מקומית אינה זמינה במכשיר. לא נוצר קובץ."
        else -> "שמירת הגיבוי נכשלה (${failure.name}). לא נוצר גיבוי מאומת."
    }

    fun importFailureMessage(failure: BackupStorageFailure): String = when (failure) {
        BackupStorageFailure.CANCELLED ->
            "הפעולה בוטלה. הפרופיל המקומי לא השתנה."
        BackupStorageFailure.INVALID_URI ->
            "כתובת הקובץ שנבחרה אינה תקינה. לא בוצע שינוי."
        BackupStorageFailure.OPEN_FAILED ->
            "לא ניתן לפתוח את הקובץ שנבחר. לא בוצע שינוי."
        BackupStorageFailure.READ_FAILED ->
            "לא ניתן לקרוא את הקובץ. לא בוצע שינוי."
        BackupStorageFailure.FILE_TOO_LARGE ->
            "קובץ הגיבוי גדול מהמותר (עד 27 MiB). לא בוצע שינוי."
        BackupStorageFailure.INVALID_BACKUP_FIELD ->
            "שדה בגיבוי אינו תקין. לא בוצע שינוי."
        BackupStorageFailure.BACKUP_SIZE_UNSUPPORTED ->
            "גודל או מבנה הקובץ אינם נתמכים. לא בוצע שינוי."
        BackupStorageFailure.INVALID_BACKUP_FORMAT ->
            "מבנה הקובץ אינו תקין או שהוא פגום. לא בוצע שינוי."
        BackupStorageFailure.UNSUPPORTED_BACKUP_VERSION ->
            "גרסת המעטפת של הגיבוי אינה נתמכת בגרסה הזו. לא בוצע שינוי."
        BackupStorageFailure.UNSUPPORTED_BACKUP_ALGORITHM ->
            "אלגוריתם ההצפנה של הגיבוי אינו נתמך. לא בוצע שינוי."
        BackupStorageFailure.AUTHENTICATION_FAILED ->
            "הסיסמה שגויה או שקובץ הגיבוי פגום. לא בוצע שינוי."
        BackupStorageFailure.UNKNOWN_SCHEMA ->
            "סכמת הגיבוי אינה מוכרת. לא בוצע שינוי."
        BackupStorageFailure.UNSUPPORTED_SCHEMA_VERSION ->
            "גרסת סכמת הגיבוי אינה נתמכת בגרסה הזו. לא בוצע שינוי."
        BackupStorageFailure.CRYPTO_UNAVAILABLE ->
            "הצפנה מקומית אינה זמינה במכשיר. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_SIZE_INVALID ->
            "גודל הרקע האישי בגיבוי אינו תקין. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED ->
            "סוג הרקע האישי בגיבוי אינו נתמך. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_CORRUPT ->
            "קובץ הרקע האישי בגיבוי פגום. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_DIMENSIONS_TOO_LARGE ->
            "ממדי הרקע האישי בגיבוי גדולים מהמותר. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_PIXEL_BUDGET_EXCEEDED ->
            "רזולוציית הרקע האישי בגיבוי חורגת מהתקציב המותר. לא בוצע שינוי."
        BackupStorageFailure.WALLPAPER_DECODE_FAILED ->
            "לא ניתן לפענח את הרקע האישי בגיבוי. לא בוצע שינוי."
        BackupStorageFailure.EXPORT_OPEN_FAILED,
        BackupStorageFailure.EXPORT_WRITE_FAILED ->
            "פעולת קובץ אינה זמינה לקריאה. לא בוצע שינוי."
    }

    fun profileExportErrorMessage(error: ProfileExportError): String = when (error) {
        is ProfileExportError.InvalidProfile ->
            "הפרופיל המקומי אינו תקין לייצוא (${validationSummary(error.errors)}). לא נוצר קובץ."
        is ProfileExportError.InvalidBackupDocument ->
            "לא ניתן לאמת את מסמך הגיבוי לפני הצפנה: ${backupFailureMessage(error.failure)}"
        is ProfileExportError.PersonalWallpaper ->
            "לא ניתן לכלול את הרקע האישי בייצוא " +
                "(${personalWallpaperFailureMessage(error.failure)}). לא נוצר קובץ."
    }

    fun profilePreviewErrorMessage(error: ProfilePreviewError): String = when (error) {
        is ProfilePreviewError.BackupFormat ->
            backupFailureMessage(error.failure)
        is ProfilePreviewError.InvalidProfile ->
            "הנתונים בגיבוי אינם פרופיל תקין (${validationSummary(error.errors)}). לא בוצע שינוי."
        ProfilePreviewError.UnsupportedPersonalWallpaper ->
            "הגיבוי כולל תמונת רקע אישית. שחזור רקע אישי אינו נתמך בגרסה הזו, " +
                "ולכן הגיבוי לא יובא. לא בוצע שינוי."
        is ProfilePreviewError.PersonalWallpaper ->
            "לא ניתן להכין את תצוגת הרקע האישי בגיבוי " +
                "(${personalWallpaperFailureMessage(error.failure)}). לא בוצע שינוי."
    }

    fun personalWallpaperFailureMessage(failure: PersonalWallpaperFailure): String = when (failure) {
        PersonalWallpaperFailure.NOT_OWNER -> "רק בעל החדר רשאי לבצע את הפעולה"
        PersonalWallpaperFailure.INVALID_CONTEXT -> "הקשר הפעולה אינו תקין"
        PersonalWallpaperFailure.INVALID_PIXELS -> "התמונה שסופקה אינה תקינה"
        PersonalWallpaperFailure.LIFECYCLE_CHANGED -> "החדר או ההפעלה השתנו; יש לפתוח מחדש"
        PersonalWallpaperFailure.DECODE_FAILED -> "התמונה בגיבוי אינה נתמכת או פגומה"
        PersonalWallpaperFailure.ENCODE_FAILED -> "לא ניתן להמיר את התמונה"
        PersonalWallpaperFailure.ENCODED_INVALID -> "התמונה שהומרה אינה תקינה"
        PersonalWallpaperFailure.ENCODED_TOO_LARGE -> "התמונה גדולה מהמותר"
        PersonalWallpaperFailure.PREVIEW_NOT_FOUND -> "התצוגה המקדימה אינה זמינה"
        PersonalWallpaperFailure.PREVIEW_EXPIRED -> "פג תוקף התצוגה המקדימה; יש לפתוח מחדש"
        PersonalWallpaperFailure.CONFIRMATION_REJECTED -> "האישור המקומי נדחה"
        PersonalWallpaperFailure.CONFIRMATION_MISMATCH -> "האישור אינו תואם לתצוגה המקדימה"
        PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL -> "נדרש אישור פיזי בשלט המקומי"
        PersonalWallpaperFailure.CONFIRMATION_EXPIRED -> "פג תוקף האישור המקומי"
        PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED -> "האישור כבר נוצל"
        PersonalWallpaperFailure.NOT_CONFIRMED -> "נדרש אישור מקומי מפורש"
        PersonalWallpaperFailure.STORAGE_UNAVAILABLE -> "אחסון הרקע האישי אינו זמין"
        PersonalWallpaperFailure.STORAGE_FAILED -> "כתיבת הרקע האישי נכשלה"
        PersonalWallpaperFailure.CORRUPT_STATE -> "מצב הרקע האישי פגום"
        PersonalWallpaperFailure.PROFILE_COMMIT_FAILED -> "שמירת הפרופיל נכשלה"
        PersonalWallpaperFailure.NOT_CHOSEN -> "הרקע האישי לא נבחר לכלול בגיבוי"
        PersonalWallpaperFailure.NO_ACTIVE_WALLPAPER -> "אין רקע אישי פעיל"
    }

    fun backupFailureMessage(failure: BackupFailure): String = when (failure) {
        BackupFailure.INVALID_FIELD -> "שדה בגיבוי אינו תקין."
        BackupFailure.UNSUPPORTED_SIZE -> "גודל הגיבוי אינו נתמך."
        BackupFailure.INVALID_FORMAT -> "מבנה הגיבוי אינו תקין."
        BackupFailure.UNSUPPORTED_FORMAT_VERSION -> "גרסת מעטפת הגיבוי אינה נתמכת."
        BackupFailure.UNSUPPORTED_ALGORITHM -> "אלגוריתם ההצפנה אינו נתמך."
        BackupFailure.AUTHENTICATION_FAILED -> "אימות הסיסמה או שלמות הקובץ נכשלו."
        BackupFailure.UNKNOWN_SCHEMA -> "סכמת הגיבוי אינה מוכרת."
        BackupFailure.UNSUPPORTED_SCHEMA_VERSION -> "גרסת סכמת הגיבוי אינה נתמכת."
        BackupFailure.CRYPTO_UNAVAILABLE -> "הצפנה מקומית אינה זמינה במכשיר."
    }

    fun validationSummary(errors: List<ProfileValidationError>): String {
        val reasons = LinkedHashSet<String>()
        errors.forEach { error ->
            reasons += when (error) {
                ProfileValidationError.UnsupportedSchemaVersion -> "גרסת סכימה לא נתמכת"
                is ProfileValidationError.UnknownWallpaper -> "זיהוי רקע לא מוכר"
                ProfileValidationError.SelectedPackagesInAllMode -> "בחירה מפורשת במצב כל האפליקציות"
                is ProfileValidationError.InvalidPackageId -> "שם חבילה לא תקין"
                is ProfileValidationError.DuplicateOrderEntry -> "חבילה כפולה בסדר"
                is ProfileValidationError.InvalidNickname -> "כינוי לא מנורמל"
                is ProfileValidationError.InvalidRoomName -> "שם חדר לא תקין"
                is ProfileValidationError.HiddenNotInOrder -> "יישום מוסתר אינו בסדר היישומים"
                is ProfileValidationError.InvalidRemoteWallpaper -> "מזהה רקע מרוחק לא תקין"
            }
        }
        return reasons.joinToString("; ").ifEmpty { "שגיאת אימות" }
    }
}
