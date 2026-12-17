package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.profile.ProfileCodec
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileStore
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.data.profile.StoredProfile
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileRestoreSafetyTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")

    private class DualPreferences(
        memory: Map<String, Any?> = emptyMap(),
        disk: Map<String, Any?> = memory,
    ) : ProfilePreferences {
        val memory = LinkedHashMap<String, Any?>(memory)
        val disk = LinkedHashMap<String, Any?>(disk)
        var failDiskWrites = false
        var commitCalls = 0
        var applyCalls = 0
        var afterStringRead: ((String) -> Unit)? = null

        fun seed(key: String, value: Any?) {
            if (value == null) memory.remove(key) else memory[key] = value
            if (value == null) disk.remove(key) else disk[key] = value
        }

        fun snapshotMemory(): Map<String, Any?> = memory.toMap()

        fun restart(): DualPreferences = DualPreferences(memory = disk, disk = disk)

        override fun contains(key: String): Boolean = memory.containsKey(key)

        override fun getString(key: String, defaultValue: String?): String? {
            val value = when (val raw = memory[key]) {
                null -> defaultValue
                is String -> raw
                else -> defaultValue
            }
            if (key == ProfileStore.KEY_PROFILE) afterStringRead?.invoke(key)
            return value
        }

        override fun getInt(key: String, defaultValue: Int): Int =
            when (val raw = memory[key]) {
                is Int -> raw
                else -> defaultValue
            }

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            when (val raw = memory[key]) {
                is Boolean -> raw
                else -> defaultValue
            }

        override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
            when (val raw = memory[key]) {
                is Set<*> -> raw.mapNotNull { it as? String }.toSet()
                else -> defaultValue
            }

        override fun edit(): ProfilePreferences.Editor = EditorImpl()

        private inner class EditorImpl : ProfilePreferences.Editor {
            private val updates = LinkedHashMap<String, String?>()

            override fun putString(key: String, value: String?): ProfilePreferences.Editor {
                updates[key] = value
                return this
            }

            override fun remove(key: String): ProfilePreferences.Editor {
                updates[key] = null
                return this
            }

            private fun mutateMemory() {
                for ((key, value) in updates) {
                    if (value == null) memory.remove(key) else memory[key] = value
                }
            }

            private fun writeDiskIfPossible(): Boolean {
                if (failDiskWrites) return false
                disk.clear()
                disk.putAll(memory)
                return true
            }

            override fun commit(): Boolean {
                commitCalls++
                mutateMemory()
                return writeDiskIfPossible()
            }

            override fun apply() {
                applyCalls++
                mutateMemory()
                if (!failDiskWrites) {
                    disk.clear()
                    disk.putAll(memory)
                }
            }
        }
    }

    private fun profile(
        wallpaperId: String = "mountains",
        motion: Boolean = false,
        selectionMode: SelectionMode = SelectionMode.ALL,
        selected: Set<String> = emptySet(),
        order: List<String> = emptyList(),
        nickname: String = "",
    ) = ProfileSnapshot(
        wallpaperId = wallpaperId,
        motionEnabled = motion,
        selectionMode = selectionMode,
        selectedPackages = selected,
        order = order,
        nickname = nickname,
    )

    private fun document(
        wallpaperId: String = "city",
        motion: Boolean = true,
        selection: BackupAppSelection = BackupAppSelection.All,
        order: List<String> = emptyList(),
        nickname: String = "נועה",
    ) = BackupDocument(
        exportedAt = fixedDate,
        sourceVersionName = "1.1.0",
        sourceVersionCode = 2,
        profile = BackupProfile(
            wallpaperId = wallpaperId,
            motionEnabled = motion,
            nickname = nickname,
            selection = selection,
            order = order,
        ),
    )

    private fun rawProfile(snapshot: ProfileSnapshot, recent: List<String>): String =
        ProfileCodec.encodeLocal(StoredProfile(snapshot, recent))

    private fun assertSuccess(result: ProfileImportResult) {
        assertEquals(ProfileImportResult.Success, result)
    }

    @Test
    fun unknownFieldStoredProfileIsPreservedAndRefusesEditAndImport() {
        val valid = rawProfile(profile(wallpaperId = "city", nickname = "דנה"), listOf("com.example.r"))
        val unknown = valid.dropLast(1) + ",\"futureSetting\":true}"
        val prefs = DualPreferences().apply {
            seed("wallpaper_index", 1)
            seed("pairing_private_key", "secret")
            seed(ProfileStore.KEY_PROFILE, unknown)
        }
        val settings = Settings(prefs)

        val edit = runCatching { settings.motionEnabled = true }
        assertTrue("Unknown-field stored profile must refuse ordinary edits", edit.isFailure)

        val result = settings.importProfile(profile(wallpaperId = "leaf", nickname = "נועה"))
        assertEquals(ProfileImportResult.StorageFailure, result)
        assertEquals(unknown, prefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(unknown, prefs.disk[ProfileStore.KEY_PROFILE])
        assertEquals("secret", prefs.memory["pairing_private_key"])
        assertEquals(0, prefs.commitCalls)
        assertEquals(0, prefs.applyCalls)
    }

    @Test
    fun malformedAndFutureStoredProfilesFailImportTruthfullyWithoutWrites() {
        val malformed = """{"schema":1,"wallpaperId":"""
        val malformedPrefs = DualPreferences().apply {
            seed(ProfileStore.KEY_PROFILE, malformed)
        }
        val malformedResult = Settings(malformedPrefs).importProfile(profile(wallpaperId = "leaf"))
        assertEquals(ProfileImportResult.StorageFailure, malformedResult)
        assertEquals(malformed, malformedPrefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(malformed, malformedPrefs.disk[ProfileStore.KEY_PROFILE])
        assertEquals(0, malformedPrefs.commitCalls)
        assertEquals(0, malformedPrefs.applyCalls)

        val future = rawProfile(profile(wallpaperId = "city", motion = true), listOf("com.example.f"))
            .replace("\"schema\":1", "\"schema\":2")
        val futurePrefs = DualPreferences().apply {
            seed(ProfileStore.KEY_PROFILE, future)
        }
        val futureResult = Settings(futurePrefs).importProfile(profile(wallpaperId = "leaf"))
        assertEquals(ProfileImportResult.StorageFailure, futureResult)
        assertEquals(future, futurePrefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(future, futurePrefs.disk[ProfileStore.KEY_PROFILE])
        assertEquals(0, futurePrefs.commitCalls)
        assertEquals(0, futurePrefs.applyCalls)
    }

    @Test
    fun previewOnLegacyStorageIsReadOnlyAndApplyPreservesLegacyHistoryAndSecrets() {
        val prefs = DualPreferences().apply {
            seed("wallpaper_index", 4)
            seed("motion_enabled", true)
            seed("recent", "com.example.legacy.recent")
            seed("pairing_private_key", "legacy-secret")
        }
        val settings = Settings(prefs)
        val before = prefs.snapshotMemory()

        val preview = ProfileBackupAdapter.previewDocument(
            document = document(wallpaperId = "city", motion = false, nickname = "נועה"),
            settings = settings,
            installedPackages = emptySet(),
        ) as ProfilePreviewResult.Ready

        assertEquals("jellyfish", preview.preview.baseline.wallpaperId)
        assertTrue(preview.preview.baseline.motionEnabled)
        assertEquals(before, prefs.snapshotMemory())
        assertEquals(0, prefs.commitCalls)
        assertEquals(0, prefs.applyCalls)
        assertNull(prefs.memory[ProfileStore.KEY_PROFILE])

        assertEquals(
            ProfileImportApplyResult.Applied(preview.preview.target),
            ProfileBackupAdapter.applyImport(preview.preview, settings),
        )
        assertEquals(preview.preview.target, settings.profileSnapshot())
        assertEquals(listOf("com.example.legacy.recent"), settings.recent)
        assertEquals("legacy-secret", prefs.memory["pairing_private_key"])
        assertEquals(4, prefs.memory["wallpaper_index"])

        val restarted = Settings(prefs.restart())
        assertEquals(preview.preview.target, restarted.profileSnapshot())
        assertEquals(listOf("com.example.legacy.recent"), restarted.recent)
        assertEquals("legacy-secret", prefs.disk["pairing_private_key"])
    }

    @Test
    fun concurrentOrdinaryEditFromSecondSettingsIsStaleAndNotRewritten() {
        val prefs = DualPreferences()
        val first = Settings(prefs)
        val second = Settings(prefs)
        val baseline = profile(wallpaperId = "mountains", nickname = "דנה")
        assertSuccess(first.importProfile(baseline))
        first.recent = listOf("com.example.keep.recent")
        prefs.seed("pairing_private_key", "secret")

        val preview = ProfileBackupAdapter.previewDocument(
            document = document(wallpaperId = "city", nickname = "נועה"),
            settings = first,
            installedPackages = emptySet(),
        ) as ProfilePreviewResult.Ready

        var writeCountsAfterConcurrentEdit = 0L to 0L
        prefs.afterStringRead = { key ->
            if (key == ProfileStore.KEY_PROFILE) {
                prefs.afterStringRead = null
                second.nickname = "מהתהליך השני"
                writeCountsAfterConcurrentEdit = prefs.commitCalls.toLong() to prefs.applyCalls.toLong()
            }
        }

        val result = ProfileBackupAdapter.applyImport(preview.preview, first)

        val stale = result as ProfileImportApplyResult.StalePreview
        assertEquals(baseline, stale.expectedProfile)
        assertEquals("מהתהליך השני", stale.currentProfile.nickname)
        assertEquals(writeCountsAfterConcurrentEdit, prefs.commitCalls.toLong() to prefs.applyCalls.toLong())
        assertEquals("מהתהליך השני", first.nickname)
        assertEquals("מהתהליך השני", second.nickname)
        assertEquals(listOf("com.example.keep.recent"), first.recent)
        assertEquals("secret", prefs.memory["pairing_private_key"])
        val restarted = Settings(prefs.restart())
        assertEquals("מהתהליך השני", restarted.nickname)
        assertEquals(listOf("com.example.keep.recent"), restarted.recent)
        assertEquals("secret", prefs.disk["pairing_private_key"])
    }

    @Test
    fun casImportStorageFailureRollsBackAndPreservesHistoryAndSecrets() {
        val prefs = DualPreferences()
        val settings = Settings(prefs)
        val old = profile(
            wallpaperId = "leaf",
            motion = true,
            selectionMode = SelectionMode.SELECTED,
            selected = setOf("com.example.old"),
            order = listOf("com.example.old"),
            nickname = "דנה",
        )
        assertSuccess(settings.importProfile(old))
        settings.recent = listOf("com.example.keep.recent")
        prefs.seed("pairing_private_key", "secret")
        val oldRaw = prefs.memory[ProfileStore.KEY_PROFILE]

        val preview = ProfileBackupAdapter.previewDocument(
            document = document(
                wallpaperId = "jellyfish",
                selection = BackupAppSelection.Selected(setOf("com.example.new")),
                order = listOf("com.example.new"),
                nickname = "נועה",
            ),
            settings = settings,
            installedPackages = emptySet(),
        ) as ProfilePreviewResult.Ready

        prefs.failDiskWrites = true
        val result = ProfileBackupAdapter.applyImport(preview.preview, settings)

        assertEquals(ProfileImportApplyResult.StorageFailure, result)
        assertEquals(old, settings.profileSnapshot())
        assertEquals(listOf("com.example.keep.recent"), settings.recent)
        assertEquals("secret", prefs.memory["pairing_private_key"])
        assertEquals(oldRaw, prefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(oldRaw, prefs.disk[ProfileStore.KEY_PROFILE])
        val restartedPrefs = prefs.restart()
        val restarted = Settings(restartedPrefs)
        assertEquals(old, restarted.profileSnapshot())
        assertEquals(listOf("com.example.keep.recent"), restarted.recent)
        assertEquals("secret", restartedPrefs.disk["pairing_private_key"])
    }

    @Test
    fun encryptedExportNormalizesSubsecondInstantToWholeSeconds() {
        val settings = Settings(DualPreferences())
        assertSuccess(settings.importProfile(profile(wallpaperId = "leaf", nickname = "דנה")))

        val encrypted = ProfileBackupAdapter.exportEncrypted(
            settings = settings,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            password = "correct-horse".toCharArray(),
            exportedAt = fixedDate.plusNanos(987_654_321),
        ) as ProfileExportResult.Success

        val document = BackupCodec.decrypt(encrypted.value, "correct-horse".toCharArray())
        assertEquals(fixedDate, document.exportedAt)
        assertEquals(0, document.exportedAt.nano)
        assertFalse(encrypted.value.isEmpty())
    }
}
