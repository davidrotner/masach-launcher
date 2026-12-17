package io.github.davidrotner.masach.backup.storage

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupIntentsAndNamingTest {
    @Test
    fun suggestedFileNameIsDeterministicSafeAndDescriptive() {
        val now = Instant.parse("2026-12-16T12:34:56Z")
        val name = BackupFileNaming.suggestedName(now)
        assertEquals("masach-backup-20261216-123456.msbackup", name)
        assertTrue(name.endsWith("." + BackupFileNaming.EXTENSION))
        assertEquals(
            "masach-backup.msbackup",
            BackupFileNaming.sanitizeSuggestedName("  ../\u0000  "),
        )
        val sanitized = BackupFileNaming.sanitizeSuggestedName("../../evil\nname.msbackup")
        assertFalse(sanitized.contains('/'))
        assertFalse(sanitized.contains('\\'))
        assertFalse(sanitized.contains('\n'))
        assertTrue(sanitized.endsWith(".msbackup"))
        assertTrue(BackupFileNaming.sanitizeSuggestedName("a".repeat(500)).length <= 128)
    }

    @Test
    fun intentsUseUserInitiatedSafCreateAndOpenWithoutPersistableGrants() {
        val export = BackupSafIntentSpecs.createExport("masach-backup-test.msbackup")
        assertEquals("android.intent.action.CREATE_DOCUMENT", export.action)
        assertEquals(listOf("android.intent.category.OPENABLE"), export.categories)
        assertEquals(BackupFileNaming.FALLBACK_MIME_TYPE, export.mimeType)
        assertEquals("masach-backup-test.msbackup", export.title)
        assertTrue(export.extraMimeTypes.isEmpty())
        assertFalse(export.toString().contains("PERSISTABLE"))
        assertFalse(export.toString().contains("GRANT"))

        val open = BackupSafIntentSpecs.createOpen()
        assertEquals("android.intent.action.OPEN_DOCUMENT", open.action)
        assertEquals(listOf("android.intent.category.OPENABLE"), open.categories)
        assertEquals("*/*", open.mimeType)
        assertTrue(open.extraMimeTypes.contains(BackupFileNaming.FALLBACK_MIME_TYPE))
        assertTrue(open.extraMimeTypes.contains(BackupFileNaming.MIME_TYPE))
        assertEquals(null, open.title)
    }

    @Test
    fun contentUriValidationRejectsEveryNonContentAndMalformedValue() {
        assertTrue(BackupContentUri.isValid("content://authority/document/1"))
        assertTrue(BackupContentUri.isValid("content://authority/path?mode=read"))
        assertFalse(BackupContentUri.isValid(null))
        assertFalse(BackupContentUri.isValid(""))
        assertFalse(BackupContentUri.isValid("file:///sdcard/backup.msbackup"))
        assertFalse(BackupContentUri.isValid("http://example.com/backup"))
        assertFalse(BackupContentUri.isValid("content://"))
        assertFalse(BackupContentUri.isValid("content:///path"))
        assertFalse(BackupContentUri.isValid("content://user@authority/path"))
        assertFalse(BackupContentUri.isValid("content://authority:123/path"))
        assertFalse(BackupContentUri.isValid("content://authority/path#fragment"))
        assertFalse(BackupContentUri.isValid("content://authority/path\nnext"))
        assertFalse(BackupContentUri.isValid("content://authority/path with space"))
        assertFalse(BackupContentUri.isValid("content://authority/" + "a".repeat(5000)))
        assertFalse(BackupContentUri.isValid("CONTENT://authority/path"))
    }
}
