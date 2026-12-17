package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.BackupFormat
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSchema
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileValidationError
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileBackupAdapterTest {

    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")

    private fun password(): CharArray = "סיסמת-בדיקה-123".toCharArray()

    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any>()
        var commitAttempts = 0
        var applyCount = 0
        var failNextCommit = false
        var mutateBeforeFailure = false

        fun seedString(key: String, value: String) {
            values[key] = value
        }

        fun snapshot(): Map<String, Any> = values.mapValues { (_, value) ->
            if (value is Set<*>) value.toSet() else value
        }

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun getString(key: String, defaultValue: String?): String? =
            when (val value = values[key]) {
                null -> defaultValue
                is String -> value
                else -> defaultValue
            }

        override fun getInt(key: String, defaultValue: Int): Int =
            when (val value = values[key]) {
                null -> defaultValue
                is Int -> value
                else -> defaultValue
            }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            when (val value = values[key]) {
                null -> defaultValue
                is Boolean -> value
                else -> defaultValue
            }

        override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
            when (val value = values[key]) {
                null -> defaultValue
                is Set<*> -> value.mapNotNull { it as? String }.toSet()
                else -> defaultValue
            }

        override fun edit(): ProfilePreferences.Editor = FakeEditor()

        private inner class FakeEditor : ProfilePreferences.Editor {
            private val updates = LinkedHashMap<String, String?>()

            override fun putString(key: String, value: String?): ProfilePreferences.Editor {
                updates[key] = value
                return this
            }

            override fun remove(key: String): ProfilePreferences.Editor {
                updates[key] = null
                return this
            }

            private fun applyOps() {
                for ((key, value) in updates) {
                    if (value == null) values.remove(key) else values[key] = value
                }
            }

            override fun commit(): Boolean {
                commitAttempts++
                val shouldFail = failNextCommit
                if (shouldFail) failNextCommit = false
                if (shouldFail) {
                    if (mutateBeforeFailure) applyOps()
                    return false
                }
                applyOps()
                return true
            }

            override fun apply() {
                applyCount++
                applyOps()
            }
        }
    }

    private fun document(
        wallpaperId: String = "mountains",
        motionEnabled: Boolean = false,
        nickname: String = "דנה",
        selection: BackupAppSelection = BackupAppSelection.All,
        order: List<String> = emptyList(),
        personalWallpaper: ByteArray? = null,
        exportedAt: Instant = fixedDate,
        sourceVersionName: String = "1.1.0",
        sourceVersionCode: Int = 2,
        schemaVersion: Int = BackupFormat.SCHEMA_VERSION,
    ): BackupDocument = BackupDocument(
        exportedAt = exportedAt,
        sourceVersionName = sourceVersionName,
        sourceVersionCode = sourceVersionCode,
        profile = BackupProfile(
            wallpaperId = wallpaperId,
            motionEnabled = motionEnabled,
            nickname = nickname,
            selection = selection,
            order = order,
            personalWallpaper = personalWallpaper,
        ),
        schemaVersion = schemaVersion,
    )

    private fun requireDocument(result: ProfileExportResult<BackupDocument>): BackupDocument =
        when (result) {
            is ProfileExportResult.Success -> result.value
            is ProfileExportResult.Rejected -> throw AssertionError("Export rejected: $result")
        }

    private fun requireBytes(result: ProfileExportResult<ByteArray>): ByteArray =
        when (result) {
            is ProfileExportResult.Success -> result.value
            is ProfileExportResult.Rejected -> throw AssertionError("Export rejected: $result")
        }

    private fun requirePreview(result: ProfilePreviewResult): ProfileImportPreview =
        when (result) {
            is ProfilePreviewResult.Ready -> result.preview
            is ProfilePreviewResult.Rejected -> throw AssertionError("Preview rejected: $result")
        }

    private fun requirePreviewError(result: ProfilePreviewResult): ProfilePreviewError =
        when (result) {
            is ProfilePreviewResult.Ready -> throw AssertionError("Unexpected preview: $result")
            is ProfilePreviewResult.Rejected -> result.error
        }

    private fun ByteArray.containsUtf8(text: String): Boolean {
        val needle = text.toByteArray(Charsets.UTF_8)
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        for (start in 0..size - needle.size) {
            var match = true
            for (index in needle.indices) {
                if (this[start + index] != needle[index]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    @Test
    fun stableWallpaperIdsMapWithoutIndexConversion() {
        Wallpapers.all.map { it.id }.forEach { id ->
            val source = Settings(FakePreferences())
            assertEquals(
                ProfileImportResult.Success,
                source.importProfile(
                    ProfileSnapshot(
                        wallpaperId = id,
                        motionEnabled = true,
                        selectionMode = SelectionMode.SELECTED,
                        selectedPackages = setOf("com.example.present"),
                        order = listOf("com.example.present"),
                        nickname = "דנה",
                    )
                ),
            )
            val exported = requireDocument(
                ProfileBackupAdapter.exportDocument(source, "1.1.0", 2, fixedDate)
            )
            assertEquals(id, exported.profile.wallpaperId)
            assertEquals(
                BackupAppSelection.Selected(setOf("com.example.present")),
                exported.profile.selection,
            )
            assertEquals(listOf("com.example.present"), exported.profile.order)

            val file = BackupCodec.encrypt(exported, password())
            val target = Settings(FakePreferences())
            val preview = requirePreview(
                ProfileBackupAdapter.previewEncrypted(
                    file = file,
                    password = password(),
                    settings = target,
                    installedPackages = setOf("com.example.present"),
                )
            )
            assertEquals(id, preview.target.wallpaperId)
            assertEquals(SelectionMode.SELECTED, preview.target.selectionMode)
            assertTrue(preview.missingPackages.isEmpty())
            assertEquals(
                ProfileImportApplyResult.Applied(preview.target),
                ProfileBackupAdapter.applyImport(preview, target),
            )
            assertEquals(id, target.wallpaperId)
            assertEquals(id, target.profileSnapshot().wallpaperId)
        }
    }

    @Test
    fun allAndEmptySelectedRemainDistinctThroughRoundTrip() {
        val allSource = Settings(FakePreferences())
        assertEquals(
            ProfileImportResult.Success,
            allSource.importProfile(
                ProfileSnapshot(
                    wallpaperId = "leaf",
                    motionEnabled = true,
                    selectionMode = SelectionMode.ALL,
                    selectedPackages = emptySet(),
                    order = listOf("com.example.missing"),
                    nickname = "דנה",
                )
            ),
        )
        val allDocument = requireDocument(
            ProfileBackupAdapter.exportDocument(allSource, "1.1.0", 2, fixedDate)
        )
        assertEquals(BackupAppSelection.All, allDocument.profile.selection)
        assertEquals(listOf("com.example.missing"), allDocument.profile.order)

        val target = Settings(FakePreferences())
        val allPreview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                BackupCodec.encrypt(allDocument, password()),
                password(),
                target,
                installedPackages = setOf("com.example.installed"),
            )
        )
        assertEquals(SelectionMode.ALL, allPreview.target.selectionMode)
        assertTrue(allPreview.target.selectedPackages.isEmpty())
        assertEquals(listOf("com.example.missing"), allPreview.missingPackages)
        assertEquals(
            ProfileImportApplyResult.Applied(allPreview.target),
            ProfileBackupAdapter.applyImport(allPreview, target),
        )
        assertNull(target.visiblePackages)
        assertEquals(SelectionMode.ALL, target.profileSnapshot().selectionMode)
        assertTrue(target.profileSnapshot().selectedPackages.isEmpty())

        val emptySelectedSource = Settings(FakePreferences())
        assertEquals(
            ProfileImportResult.Success,
            emptySelectedSource.importProfile(
                ProfileSnapshot(
                    wallpaperId = "city",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = emptySet(),
                    order = listOf("com.example.removed"),
                    nickname = "נועה",
                )
            ),
        )
        val emptySelectedDocument = requireDocument(
            ProfileBackupAdapter.exportDocument(emptySelectedSource, "1.1.0", 2, fixedDate)
        )
        assertEquals(
            BackupAppSelection.Selected(emptySet()),
            emptySelectedDocument.profile.selection,
        )
        val emptySelectedPreview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                BackupCodec.encrypt(emptySelectedDocument, password()),
                password(),
                target,
                installedPackages = emptySet(),
            )
        )
        assertEquals(SelectionMode.ALL, emptySelectedPreview.baseline.selectionMode)
        assertEquals(SelectionMode.SELECTED, emptySelectedPreview.target.selectionMode)
        assertTrue(emptySelectedPreview.diff.selection.modeChanged)
        assertTrue(emptySelectedPreview.diff.selection.addedPackages.isEmpty())
        assertTrue(emptySelectedPreview.diff.selection.removedPackages.isEmpty())
        assertTrue(ProfileField.SELECTION in emptySelectedPreview.diff.changedFields)
        assertTrue(emptySelectedPreview.hasChanges)
        assertEquals(listOf("com.example.removed"), emptySelectedPreview.missingOrderPackages)

        assertEquals(
            ProfileImportApplyResult.Applied(emptySelectedPreview.target),
            ProfileBackupAdapter.applyImport(emptySelectedPreview, target),
        )
        assertEquals(emptySet<String>(), target.visiblePackages)
        assertNotNull(target.visiblePackages)
        assertEquals(SelectionMode.SELECTED, target.profileSnapshot().selectionMode)
        assertTrue(target.profileSnapshot().selectedPackages.isEmpty())
        assertEquals(listOf("com.example.removed"), target.order)
    }

    @Test
    fun selectedAbsentPackagesAndOrderArePreservedAndReportedMissing() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "horizon",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("com.example.removed", "com.example.legacy"),
                    order = listOf("com.example.removed"),
                    nickname = "דנה",
                )
            ),
        )
        val baseline = settings.profileSnapshot()
        val targetDocument = document(
            wallpaperId = "jellyfish",
            motionEnabled = true,
            nickname = "נועה",
            selection = BackupAppSelection.Selected(
                setOf(
                    "com.example.present",
                    "com.example.removed",
                    "com.example.absent",
                )
            ),
            order = listOf(
                "com.example.absent",
                "com.example.present",
                "com.example.removed",
                "com.example.extra.absent",
            ),
        )
        val file = BackupCodec.encrypt(targetDocument, password())
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount

        val preview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                file,
                password(),
                settings,
                installedPackages = setOf("com.example.present", "com.example.installedOnly"),
            )
        )
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)
        assertEquals(baseline, preview.baseline)
        assertEquals(fixedDate, preview.exportedAt)
        assertEquals("1.1.0", preview.sourceVersionName)
        assertEquals(2, preview.sourceVersionCode)
        assertTrue(
            preview.diff.changedFields.containsAll(
                setOf(
                    ProfileField.WALLPAPER,
                    ProfileField.MOTION,
                    ProfileField.NICKNAME,
                    ProfileField.SELECTION,
                    ProfileField.ORDER,
                )
            )
        )
        assertEquals("horizon", preview.diff.wallpaper?.before)
        assertEquals("jellyfish", preview.diff.wallpaper?.after)
        assertEquals(false, preview.diff.motionEnabled?.before)
        assertEquals(true, preview.diff.motionEnabled?.after)
        assertEquals("דנה", preview.diff.nickname?.before)
        assertEquals("נועה", preview.diff.nickname?.after)
        assertEquals(
            listOf("com.example.absent", "com.example.present"),
            preview.diff.selection.addedPackages,
        )
        assertEquals(
            listOf("com.example.legacy"),
            preview.diff.selection.removedPackages,
        )
        assertFalse(preview.diff.order.reordered)
        assertEquals(
            listOf(
                "com.example.absent",
                "com.example.present",
                "com.example.extra.absent",
            ),
            preview.diff.order.added,
        )
        assertEquals(
            listOf("com.example.absent", "com.example.removed"),
            preview.missingSelectedPackages,
        )
        assertEquals(
            listOf("com.example.absent", "com.example.removed", "com.example.extra.absent"),
            preview.missingOrderPackages,
        )
        assertEquals(
            listOf("com.example.absent", "com.example.extra.absent", "com.example.removed"),
            preview.missingPackages,
        )
        assertEquals(
            listOf(
                "com.example.absent",
                "com.example.present",
                "com.example.removed",
                "com.example.extra.absent",
            ),
            preview.target.order,
        )

        assertEquals(
            ProfileImportApplyResult.Applied(preview.target),
            ProfileBackupAdapter.applyImport(preview, settings),
        )
        assertEquals(
            setOf("com.example.present", "com.example.removed", "com.example.absent"),
            settings.visiblePackages,
        )
        assertEquals(
            listOf(
                "com.example.absent",
                "com.example.present",
                "com.example.removed",
                "com.example.extra.absent",
            ),
            settings.order,
        )
        assertEquals(preview.target, settings.profileSnapshot())
        assertFalse(settings.visiblePackages.orEmpty().contains("com.example.installedOnly"))
    }

    @Test
    fun diffReportsOrderReorderSeparatelyFromAdds() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "mountains",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("com.example.a", "com.example.b"),
                    order = listOf("com.example.a", "com.example.b", "com.example.c"),
                    nickname = "דנה",
                )
            ),
        )
        val reorderDocument = document(
            nickname = "דנה",
            selection = BackupAppSelection.Selected(
                setOf("com.example.b", "com.example.d")
            ),
            order = listOf("com.example.c", "com.example.a", "com.example.b"),
        )
        val reorderPreview = requirePreview(
            ProfileBackupAdapter.previewDocument(reorderDocument, settings, emptySet())
        )
        assertTrue(reorderPreview.diff.order.reordered)
        assertTrue(reorderPreview.diff.order.added.isEmpty())
        assertTrue(reorderPreview.diff.order.removed.isEmpty())
        assertEquals(
            listOf("com.example.c", "com.example.a", "com.example.b"),
            reorderPreview.diff.order.after,
        )
        assertEquals(listOf("com.example.d"), reorderPreview.diff.selection.addedPackages)
        assertEquals(listOf("com.example.a"), reorderPreview.diff.selection.removedPackages)
        assertFalse(reorderPreview.diff.selection.modeChanged)
        assertTrue(ProfileField.ORDER in reorderPreview.diff.changedFields)
        assertTrue(ProfileField.SELECTION in reorderPreview.diff.changedFields)

        val addOnlyPreview = requirePreview(
            ProfileBackupAdapter.previewDocument(
                reorderDocument.copy(
                    profile = reorderDocument.profile.copy(
                        selection = BackupAppSelection.Selected(
                            setOf("com.example.a", "com.example.b")
                        ),
                        order = listOf(
                            "com.example.a",
                            "com.example.inserted",
                            "com.example.b",
                            "com.example.c",
                        ),
                    )
                ),
                settings,
                emptySet(),
            )
        )
        assertFalse(addOnlyPreview.diff.order.reordered)
        assertEquals(listOf("com.example.inserted"), addOnlyPreview.diff.order.added)
        assertTrue(addOnlyPreview.diff.order.removed.isEmpty())
        assertTrue(ProfileField.ORDER in addOnlyPreview.diff.changedFields)
    }

    @Test
    fun previewAndCancelHaveNoSideEffects() {
        val prefs = FakePreferences()
        prefs.seedString("pairing_private_key", "secret-pair-key")
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "horizon",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    order = listOf("com.example.old"),
                    nickname = "דנה",
                )
            ),
        )
        settings.recent = listOf("com.example.recent")
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount
        val targetDocument = document(
            wallpaperId = "city",
            motionEnabled = true,
            nickname = "נועה",
            selection = BackupAppSelection.Selected(setOf("com.example.a")),
            order = listOf("com.example.a", "com.example.removed"),
        )
        val preview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                BackupCodec.encrypt(targetDocument, password()),
                password(),
                settings,
                installedPackages = emptySet(),
            )
        )
        assertTrue(preview.hasChanges)
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)

        // Cancellation is discarding the preview without calling applyImport.
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)
        assertEquals("דנה", settings.nickname)
        assertEquals("horizon", settings.wallpaperId)
    }

    @Test
    fun confirmedApplyReplacesOnlyProfileAndPreservesHistoryAndSecrets() {
        val prefs = FakePreferences()
        prefs.seedString("pairing_private_key", "secret-pair-key-marker")
        prefs.seedString("approval_id", "approval-marker")
        prefs.seedString("network_host", "192.0.2.55")
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "leaf",
                    motionEnabled = false,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("com.example.old"),
                    order = listOf("com.example.old"),
                    nickname = "דנה",
                )
            ),
        )
        settings.recent = listOf("com.unique.history")
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount

        val exportPassword = "סיסמה-מאוד-סודית-987".toCharArray()
        val exportedFile = requireBytes(
            ProfileBackupAdapter.exportEncrypted(
                settings = settings,
                sourceVersionName = "1.1.0",
                sourceVersionCode = 2,
                password = exportPassword,
                exportedAt = fixedDate,
            )
        )
        assertFalse(exportedFile.containsUtf8("secret-pair-key-marker"))
        assertFalse(exportedFile.containsUtf8("approval-marker"))
        assertFalse(exportedFile.containsUtf8("192.0.2.55"))
        assertFalse(exportedFile.containsUtf8("com.unique.history"))
        assertFalse(exportedFile.containsUtf8("סיסמה-מאוד-סודית-987"))
        assertFalse(exportedFile.containsUtf8("דנה"))
        assertTrue(exportPassword.contentEquals("סיסמה-מאוד-סודית-987".toCharArray()))
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)

        val preview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                exportedFile,
                exportPassword,
                settings,
                installedPackages = setOf("com.example.old"),
            )
        )
        assertFalse(preview.hasChanges)
        assertFalse(preview.toString().contains("secret-pair-key-marker"))
        assertFalse(preview.toString().contains("com.unique.history"))
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)

        assertEquals(
            ProfileImportApplyResult.NoChanges,
            ProfileBackupAdapter.applyImport(preview, settings),
        )
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)

        val targetDocument = document(
            wallpaperId = "jellyfish",
            motionEnabled = true,
            nickname = "נועה",
            selection = BackupAppSelection.Selected(emptySet()),
            order = listOf("com.example.removed", "com.example.old"),
        )
        val targetFile = BackupCodec.encrypt(targetDocument, password())
        val targetPreview = requirePreview(
            ProfileBackupAdapter.previewEncrypted(
                targetFile,
                password(),
                settings,
                installedPackages = setOf("com.example.old"),
            )
        )
        assertTrue(targetPreview.hasChanges)
        assertEquals(before, prefs.snapshot())
        assertEquals(
            ProfileImportApplyResult.Applied(targetPreview.target),
            ProfileBackupAdapter.applyImport(targetPreview, settings),
        )
        assertEquals(targetPreview.target, settings.profileSnapshot())
        assertEquals(emptySet<String>(), settings.visiblePackages)
        assertEquals(listOf("com.example.removed", "com.example.old"), settings.order)
        assertEquals(listOf("com.unique.history"), settings.recent)
        assertEquals("secret-pair-key-marker", prefs.values["pairing_private_key"])
        assertEquals("approval-marker", prefs.values["approval_id"])
        assertEquals("192.0.2.55", prefs.values["network_host"])
        assertEquals(before.keys, prefs.values.keys)

        val afterApply = prefs.snapshot()
        val commitsAfterApply = prefs.commitAttempts
        val secondApply = ProfileBackupAdapter.applyImport(targetPreview, settings)
        assertTrue(secondApply is ProfileImportApplyResult.StalePreview)
        assertEquals(afterApply, prefs.snapshot())
        assertEquals(commitsAfterApply, prefs.commitAttempts)
    }

    @Test
    fun stalePreviewIsRejectedIfLocalProfileChangedAfterPreview() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "leaf",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    order = listOf("com.example.old"),
                    nickname = "דנה",
                )
            ),
        )
        val targetDocument = document(
            wallpaperId = "city",
            motionEnabled = true,
            nickname = "נועה",
            selection = BackupAppSelection.Selected(setOf("com.example.a")),
            order = listOf("com.example.a"),
        )
        val preview = requirePreview(
            ProfileBackupAdapter.previewDocument(targetDocument, settings, emptySet())
        )
        val originalBaseline = preview.baseline

        settings.nickname = "משתמש אחר"
        val mutatedProfile = settings.profileSnapshot()
        assertTrue(mutatedProfile != originalBaseline)
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount

        val result = ProfileBackupAdapter.applyImport(preview, settings)
        assertTrue(result is ProfileImportApplyResult.StalePreview)
        val stale = result as ProfileImportApplyResult.StalePreview
        assertEquals(originalBaseline, stale.expectedProfile)
        assertEquals(mutatedProfile, stale.currentProfile)
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)
        assertEquals(mutatedProfile, settings.profileSnapshot())
    }

    @Test
    fun storageFailureLeavesPreviousProfileHistoryAndSecretsIntact() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val oldProfile = ProfileSnapshot(
            wallpaperId = "horizon",
            motionEnabled = false,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.example.old"),
            order = listOf("com.example.old"),
            nickname = "דנה",
        )
        assertEquals(ProfileImportResult.Success, settings.importProfile(oldProfile))
        settings.recent = listOf("com.example.recent")
        prefs.seedString("pairing_private_key", "secret")
        val targetDocument = document(
            wallpaperId = "city",
            motionEnabled = true,
            nickname = "נועה",
            selection = BackupAppSelection.Selected(emptySet()),
            order = listOf("com.example.new"),
        )
        val preview = requirePreview(
            ProfileBackupAdapter.previewDocument(targetDocument, settings, emptySet())
        )
        val before = prefs.snapshot()

        prefs.failNextCommit = true
        prefs.mutateBeforeFailure = true
        val result = ProfileBackupAdapter.applyImport(preview, settings)

        assertEquals(ProfileImportApplyResult.StorageFailure, result)
        assertEquals(oldProfile, settings.profileSnapshot())
        assertEquals(listOf("com.example.recent"), settings.recent)
        assertEquals("secret", prefs.values["pairing_private_key"])
        assertEquals(before, prefs.snapshot())
    }

    @Test
    fun invalidDocumentsPasswordsAndMetadataAreRejectedWithoutWrites() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "mountains",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    order = emptyList(),
                    nickname = "דנה",
                )
            ),
        )
        prefs.seedString("pairing_private_key", "secret")
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount

        val validFile = BackupCodec.encrypt(
            document(selection = BackupAppSelection.Selected(setOf("com.example.a"))),
            password(),
        )
        val wrongPassword = requirePreviewError(
            ProfileBackupAdapter.previewEncrypted(
                validFile,
                "סיסמה-שגויה".toCharArray(),
                settings,
                emptySet(),
            )
        )
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.AUTHENTICATION_FAILED),
            wrongPassword,
        )

        val tamperedFile = validFile.copyOf().also {
            it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0x01).toByte()
        }
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.AUTHENTICATION_FAILED),
            requirePreviewError(
                ProfileBackupAdapter.previewEncrypted(
                    tamperedFile,
                    password(),
                    settings,
                    emptySet(),
                )
            ),
        )
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.INVALID_FORMAT),
            requirePreviewError(
                ProfileBackupAdapter.previewEncrypted(
                    byteArrayOf(1, 2, 3),
                    password(),
                    settings,
                    emptySet(),
                )
            ),
        )

        val unknownWallpaperFile = BackupCodec.encrypt(
            document(wallpaperId = "missing"),
            password(),
        )
        val unknownError = requirePreviewError(
            ProfileBackupAdapter.previewEncrypted(
                unknownWallpaperFile,
                password(),
                settings,
                emptySet(),
            )
        )
        assertTrue(unknownError is ProfilePreviewError.InvalidProfile)
        assertTrue(
            (unknownError as ProfilePreviewError.InvalidProfile).errors.contains(
                ProfileValidationError.UnknownWallpaper("missing")
            )
        )

        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.INVALID_FIELD),
            requirePreviewError(
                ProfileBackupAdapter.previewDocument(
                    document(sourceVersionName = "1.1"),
                    settings,
                    emptySet(),
                )
            ),
        )
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.UNSUPPORTED_SCHEMA_VERSION),
            requirePreviewError(
                ProfileBackupAdapter.previewDocument(
                    document(schemaVersion = 2),
                    settings,
                    emptySet(),
                )
            ),
        )
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.INVALID_FIELD),
            requirePreviewError(
                ProfileBackupAdapter.previewDocument(
                    document(nickname = " דנה "),
                    settings,
                    emptySet(),
                )
            ),
        )
        assertEquals(
            ProfilePreviewError.BackupFormat(BackupFailure.INVALID_FIELD),
            requirePreviewError(
                ProfileBackupAdapter.previewDocument(
                    document(selection = BackupAppSelection.Selected(setOf("bad package"))),
                    settings,
                    emptySet(),
                )
            ),
        )

        val invalidSource = ProfileBackupAdapter.exportDocument(
            settings,
            "1.1",
            2,
            fixedDate,
        )
        assertTrue(invalidSource is ProfileExportResult.Rejected)
        assertEquals(
            ProfileExportError.InvalidBackupDocument(BackupFailure.INVALID_FIELD),
            (invalidSource as ProfileExportResult.Rejected).error,
        )
        val invalidCode = ProfileBackupAdapter.exportDocument(
            settings,
            "1.1.0",
            0,
            fixedDate,
        )
        assertEquals(
            ProfileExportError.InvalidBackupDocument(BackupFailure.INVALID_FIELD),
            (invalidCode as? ProfileExportResult.Rejected)?.error,
        )
        val subsecondDate = requireDocument(
            ProfileBackupAdapter.exportDocument(
                settings,
                "1.1.0",
                2,
                fixedDate.plusNanos(123_456_789),
            )
        )
        assertEquals(fixedDate, subsecondDate.exportedAt)
        val emptyPassword = ProfileBackupAdapter.exportEncrypted(
            settings,
            "1.1.0",
            2,
            CharArray(0),
            fixedDate,
        )
        assertEquals(
            ProfileExportError.InvalidBackupDocument(BackupFailure.INVALID_FIELD),
            (emptyPassword as? ProfileExportResult.Rejected)?.error,
        )

        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)
    }

    @Test
    fun unsupportedPersonalWallpaperIsRejectedNotDropped() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "mountains",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    order = emptyList(),
                    nickname = "דנה",
                )
            ),
        )
        val baseline = settings.profileSnapshot()
        val before = prefs.snapshot()
        val commitsBefore = prefs.commitAttempts
        val appliesBefore = prefs.applyCount
        val wallpaper = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03)

        val wallpaperDocument = document(
            wallpaperId = "city",
            selection = BackupAppSelection.Selected(setOf("com.example.a")),
            order = listOf("com.example.a"),
            personalWallpaper = wallpaper,
        )
        val file = BackupCodec.encrypt(wallpaperDocument, password())
        assertEquals(
            ProfilePreviewError.UnsupportedPersonalWallpaper,
            requirePreviewError(
                ProfileBackupAdapter.previewEncrypted(
                    file,
                    password(),
                    settings,
                    emptySet(),
                )
            ),
        )
        assertEquals(
            ProfilePreviewError.UnsupportedPersonalWallpaper,
            requirePreviewError(
                ProfileBackupAdapter.previewDocument(wallpaperDocument, settings, emptySet())
            ),
        )
        assertEquals(baseline, settings.profileSnapshot())
        assertEquals(before, prefs.snapshot())
        assertEquals(commitsBefore, prefs.commitAttempts)
        assertEquals(appliesBefore, prefs.applyCount)

        val exported = requireDocument(
            ProfileBackupAdapter.exportDocument(settings, "1.1.0", 2, fixedDate)
        )
        assertNull(exported.profile.personalWallpaper)
        assertEquals(ProfileSchema.CURRENT_VERSION, exported.schemaVersion)
    }
}
