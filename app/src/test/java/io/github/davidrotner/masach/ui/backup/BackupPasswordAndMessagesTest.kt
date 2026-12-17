package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.profile.ProfileFieldChange
import io.github.davidrotner.masach.backup.profile.ProfileDiff
import io.github.davidrotner.masach.backup.profile.ProfileImportPreview
import io.github.davidrotner.masach.backup.profile.ProfileOrderDiff
import io.github.davidrotner.masach.backup.profile.ProfilePreviewError
import io.github.davidrotner.masach.backup.profile.ProfileSelectionDiff
import io.github.davidrotner.masach.backup.profile.ProfileExportError
import io.github.davidrotner.masach.backup.storage.BackupStorageFailure
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileValidationError
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupPasswordAndMessagesTest {

    @Test
    fun secretCharsZeroesClearedAndRemovedPositionsAndCapsUtf8Bytes() {
        val secret = SecretChars(capacity = 1024)
        "abc".forEach { assertTrue(secret.append(it)) }
        assertEquals(3, secret.length)
        assertEquals(3, secret.utf8Bytes)
        assertTrue(secret.backspace())
        assertEquals(2, secret.length)
        assertEquals('\u0000', secret.rawForTest()[2])
        assertTrue(secret.copyChars().contentEquals("ab".toCharArray()))
        assertFalse(secret.toString().contains("ab"))

        val copy = secret.copyChars()
        copy.fill('x')
        assertTrue(secret.matches(SecretChars().apply { append('a'); append('b') }))
        secret.clear()
        assertEquals(0, secret.length)
        assertEquals(0, secret.utf8Bytes)
        assertTrue(secret.rawForTest().all { it == '\u0000' })

        // Hebrew characters are two UTF-8 bytes each.
        val hebrew = SecretChars()
        repeat(512) { assertTrue(hebrew.append('א')) }
        assertEquals(1024, hebrew.utf8Bytes)
        assertFalse(hebrew.append('ב'))
        assertEquals(512, hebrew.length)

        val ascii = SecretChars()
        repeat(1024) { assertTrue(ascii.append('a')) }
        assertEquals(1024, ascii.utf8Bytes)
        assertFalse(ascii.append('b'))
        assertEquals(1024, ascii.length)
    }

    @Test
    fun keyboardPagesExposeDistinctKeysAndActionsMatchPurpose() {
        val letters = passwordKeyRows(PasswordKeyPage.Letters, upper = false)
        val upper = passwordKeyRows(PasswordKeyPage.Letters, upper = true)
        assertEquals(listOf(10, 10, 10, 10), letters.map { it.size })
        assertEquals(40, upper.sumOf { it.size })
        assertEquals("a", letters[0][0])
        assertEquals("A", upper[0][0])
        assertEquals(26, letters.flatten().count { it[0] in 'a'..'z' })
        assertEquals(10, letters.flatten().count { it[0] in '0'..'9' })

        val symbols = passwordKeyRows(PasswordKeyPage.Symbols, upper = false)
        assertEquals(30, symbols.sumOf { it.size })
        assertTrue(symbols.flatten().contains("@"))

        val hebrew = passwordKeyRows(PasswordKeyPage.Hebrew, upper = false)
        assertEquals(27, hebrew.sumOf { it.size })
        assertTrue(hebrew.flatten().contains("א"))
        assertTrue(hebrew.flatten().contains("ץ"))

        assertEquals(PasswordKeyPage.Symbols, PasswordKeyPage.Letters.next())
        assertEquals(PasswordKeyPage.Hebrew, PasswordKeyPage.Symbols.next())
        assertEquals(PasswordKeyPage.Letters, PasswordKeyPage.Hebrew.next())

        assertEquals(
            listOf(PasswordAction.Backspace, PasswordAction.Clear, PasswordAction.SwitchField,
                PasswordAction.Shift, PasswordAction.Page, PasswordAction.Submit,
                PasswordAction.Cancel),
            passwordActions(BackupPurpose.Export),
        )
        assertEquals(
            listOf(PasswordAction.Backspace, PasswordAction.Clear, PasswordAction.Shift,
                PasswordAction.Page, PasswordAction.Submit, PasswordAction.Cancel),
            passwordActions(BackupPurpose.Import),
        )
        assertEquals("הצפן ושמור", passwordActionLabel(PasswordAction.Submit, BackupPurpose.Export))
        assertEquals("בדוק גיבוי", passwordActionLabel(PasswordAction.Submit, BackupPurpose.Import))

        assertEquals(
            listOf(10, 10, 10, 10, 7),
            passwordGridRowSizes(PasswordKeyPage.Letters, false, BackupPurpose.Export),
        )
        assertEquals(
            listOf(10, 10, 7, 6),
            passwordGridRowSizes(PasswordKeyPage.Hebrew, false, BackupPurpose.Import),
        )
    }

    private fun snapshot(
        nickname: String = "דנה",
        wallpaperId: String = "mountains",
        motion: Boolean = false,
        mode: SelectionMode = SelectionMode.ALL,
        selected: Set<String> = emptySet(),
        order: List<String> = emptyList(),
    ): ProfileSnapshot = ProfileSnapshot(
        wallpaperId = wallpaperId,
        motionEnabled = motion,
        selectionMode = mode,
        selectedPackages = selected,
        order = order,
        nickname = nickname,
    )

    private fun diffPreview(
        diff: ProfileDiff,
        target: ProfileSnapshot,
        missingPackages: List<String> = emptyList(),
        missingSelected: List<String> = emptyList(),
        missingOrder: List<String> = emptyList(),
    ): ProfileImportPreview = ProfileImportPreview(
        sourceVersionName = "1.1.0",
        sourceVersionCode = 2,
        exportedAt = Instant.parse("2026-12-16T12:34:56Z"),
        baseline = snapshot(),
        target = target,
        diff = diff,
        missingPackages = missingPackages,
        missingSelectedPackages = missingSelected,
        missingOrderPackages = missingOrder,
    )

    @Test
    fun previewFormattersShowVersionDateTypedDiffAndMissingPackages() {
        val before = snapshot(
            nickname = "דנה",
            wallpaperId = "mountains",
            motion = false,
            mode = SelectionMode.SELECTED,
            selected = setOf("com.example.old"),
            order = listOf("com.example.old", "com.example.present"),
        )
        val after = snapshot(
            nickname = "נועה",
            wallpaperId = "jellyfish",
            motion = true,
            mode = SelectionMode.SELECTED,
            selected = setOf("com.example.present", "com.example.missing"),
            order = listOf("com.example.missing", "com.example.present"),
        )
        val diff = ProfileDiff(
            wallpaper = ProfileFieldChange("mountains", "jellyfish"),
            motionEnabled = ProfileFieldChange(false, true),
            nickname = ProfileFieldChange("דנה", "נועה"),
            selection = ProfileSelectionDiff(
                beforeMode = SelectionMode.SELECTED,
                afterMode = SelectionMode.SELECTED,
                addedPackages = listOf("com.example.missing", "com.example.present"),
                removedPackages = listOf("com.example.old"),
            ),
            order = ProfileOrderDiff(
                before = listOf("com.example.old", "com.example.present"),
                after = listOf("com.example.missing", "com.example.present"),
                added = listOf("com.example.missing"),
                removed = listOf("com.example.old"),
                reordered = false,
            ),
        )
        val preview = ProfileImportPreview(
            sourceVersionName = "9.9.9",
            sourceVersionCode = 99,
            exportedAt = Instant.parse("2025-01-02T03:04:05Z"),
            baseline = before,
            target = after,
            diff = diff,
            missingPackages = listOf("com.example.missing"),
            missingSelectedPackages = listOf("com.example.missing"),
            missingOrderPackages = listOf("com.example.missing"),
        )
        assertEquals("גרסת מקור: 9.9.9 (קוד 99)", BackupFailureText.sourceVersionLine(preview))
        assertEquals("תאריך ייצוא: 02/01/2025 03:04 UTC", BackupFailureText.exportedAtLine(preview))

        val lines = BackupFailureText.previewDiffLines(preview)
        assertTrue(lines.any { it.contains("רקע:") && it.contains("מסע אל ההרים") && it.contains("אורות במעמקים") })
        assertTrue(lines.any { it.contains("תנועת רקע: כבויה → פעילה") })
        assertTrue(lines.any { it.contains("כינוי: \"דנה\" → \"נועה\"") })
        assertTrue(lines.any { it.contains("אפליקציות שנוספו לבחירה: com.example.missing, com.example.present") })
        assertTrue(lines.any { it.contains("אפליקציות שהוסרו מהבחירה: com.example.old") })
        assertTrue(lines.any { it.contains("אפליקציות שנוספו לסדר: com.example.missing") })
        assertTrue(lines.any { it.contains("אפליקציות שהוסרו מהסדר: com.example.old") })

        val missing = BackupFailureText.previewMissingLines(preview)
        assertTrue(missing.any { it.contains("אפליקציות חסרות במכשיר היעד (1): com.example.missing") })
        assertTrue(missing.any { it.contains("חסרות בבחירה המפורשת") })
        assertTrue(missing.any { it.contains("חסרות בסדר האפליקציות") })
        assertTrue(missing.any { it.contains("אינו מתקין אפליקציות ואינו יוצר צימוד") })
    }

    @Test
    fun previewFormattersHandleNoChangesEmptySelectionAndReorder() {
        val noChangeDiff = ProfileDiff(
            wallpaper = null,
            motionEnabled = null,
            nickname = null,
            selection = ProfileSelectionDiff(
                beforeMode = SelectionMode.ALL,
                afterMode = SelectionMode.ALL,
                addedPackages = emptyList(),
                removedPackages = emptyList(),
            ),
            order = ProfileOrderDiff(
                before = emptyList(),
                after = emptyList(),
                added = emptyList(),
                removed = emptyList(),
                reordered = false,
            ),
        )
        val noChange = diffPreview(noChangeDiff, snapshot())
        assertEquals(
            listOf("אין שינויים בפרופיל המקומי לעומת הגיבוי."),
            BackupFailureText.previewDiffLines(noChange),
        )
        assertEquals(
            listOf("כל האפליקציות המוזכרות בגיבוי מותקנות במכשיר היעד."),
            BackupFailureText.previewMissingLines(noChange),
        )

        val emptySelectedDiff = ProfileDiff(
            wallpaper = null,
            motionEnabled = null,
            nickname = null,
            selection = ProfileSelectionDiff(
                beforeMode = SelectionMode.ALL,
                afterMode = SelectionMode.SELECTED,
                addedPackages = emptyList(),
                removedPackages = emptyList(),
            ),
            order = ProfileOrderDiff(
                before = listOf("a"),
                after = listOf("b", "a"),
                added = listOf("b"),
                removed = emptyList(),
                reordered = true,
            ),
        )
        val emptySelected = diffPreview(
            diff = emptySelectedDiff,
            target = snapshot(mode = SelectionMode.SELECTED, selected = emptySet()),
        )
        val lines = BackupFailureText.previewDiffLines(emptySelected)
        assertTrue(lines.any { it.contains("כל האפליקציות → בחירה מפורשת") })
        assertTrue(lines.any { it.contains("בחירה מפורשת ריקה") })
        assertTrue(lines.any { it.contains("סדר האפליקציות השתנה.") })
        assertTrue(lines.any { it.contains("סדר קודם: a") })
        assertTrue(lines.any { it.contains("סדר חדש: b, a") })
        assertFalse(lines.any { it.contains("מסך הבית לא יציג אפליקציות") && !it.contains("בחירה מפורשת ריקה") })
    }

    @Test
    fun unavailablePackageCatalogAndZeroBytePartialWriteAreReportedTruthfully() {
        val diff = ProfileDiff(
            wallpaper = null,
            motionEnabled = null,
            nickname = null,
            selection = ProfileSelectionDiff(
                beforeMode = SelectionMode.ALL,
                afterMode = SelectionMode.ALL,
                addedPackages = emptyList(),
                removedPackages = emptyList(),
            ),
            order = ProfileOrderDiff(
                before = emptyList(),
                after = emptyList(),
                added = emptyList(),
                removed = emptyList(),
                reordered = false,
            ),
        )
        val preview = diffPreview(diff, snapshot())

        val unavailable = BackupFailureText.previewMissingLines(
            preview,
            packageCatalogAvailable = false,
        )
        assertTrue(unavailable.any { it.contains("לא ניתן היה לבדוק") })
        assertTrue(unavailable.any { it.contains("אינה מוצגת") })
        assertFalse(unavailable.any { it.contains("מותקנות במכשיר היעד") })
        assertEquals(
            unavailable,
            BackupFailureText.previewMissingLines(
                BackupUiState.Preview(preview, packageCatalogAvailable = false)
            ),
        )

        val emptyPartial = BackupFailureText.exportFailureMessage(
            failure = BackupStorageFailure.EXPORT_WRITE_FAILED,
            partialWrite = true,
            bytesWritten = 0,
        )
        assertTrue(emptyPartial.contains("ריק"))
        assertTrue(emptyPartial.contains("קובץ חלק או לא מאומת"))
        assertFalse(emptyPartial.contains("לא נוצר קובץ"))
        val cancelledPartial = BackupFailureText.exportFailureMessage(
            failure = BackupStorageFailure.CANCELLED,
            partialWrite = true,
            bytesWritten = 0,
        )
        assertTrue(cancelledPartial.contains("ריק"))
        assertTrue(cancelledPartial.contains("קובץ חלק או לא מאומת"))
        assertFalse(cancelledPartial.contains("לא נוצר קובץ"))
    }

    @Test
    fun failureMessagesAreDistinctAndSafeForUnsupportedWallpaperAndVersion() {
        assertTrue(
            BackupFailureText.importFailureMessage(BackupStorageFailure.AUTHENTICATION_FAILED)
                .contains("הסיסמה שגויה או שקובץ הגיבוי פגום")
        )
        assertTrue(
            BackupFailureText.importFailureMessage(BackupStorageFailure.UNSUPPORTED_BACKUP_VERSION)
                .contains("גרסת המעטפת")
        )
        assertTrue(
            BackupFailureText.importFailureMessage(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
                .contains("רקע האישי")
        )
        assertTrue(
            BackupFailureText.exportFailureMessage(
                failure = BackupStorageFailure.EXPORT_WRITE_FAILED,
                partialWrite = true,
                bytesWritten = 42,
            ).contains("קובץ חלק או לא מאומת")
        )
        assertFalse(
            BackupFailureText.exportFailureMessage(
                failure = BackupStorageFailure.EXPORT_OPEN_FAILED,
                partialWrite = false,
                bytesWritten = 0,
            ).contains("חלק")
        )
        assertTrue(
            BackupFailureText.profilePreviewErrorMessage(
                ProfilePreviewError.UnsupportedPersonalWallpaper
            ).contains("שחזור רקע אישי אינו נתמך")
        )
        assertTrue(
            BackupFailureText.profilePreviewErrorMessage(
                ProfilePreviewError.BackupFormat(BackupFailure.UNSUPPORTED_SCHEMA_VERSION)
            ).contains("גרסת סכמת הגיבוי אינה נתמכת")
        )
        assertTrue(
            BackupFailureText.profileExportErrorMessage(
                ProfileExportError.InvalidProfile(
                    listOf(ProfileValidationError.InvalidNickname("bad"))
                )
            ).contains("הפרופיל המקומי אינו תקין")
        )
    }
}
