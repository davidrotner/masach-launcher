package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.backup.storage.BackupCancellation
import io.github.davidrotner.masach.backup.storage.BackupContentException
import io.github.davidrotner.masach.backup.storage.BackupContentGateway
import io.github.davidrotner.masach.backup.storage.BackupExportResult
import io.github.davidrotner.masach.backup.storage.BackupPickerOutcome
import io.github.davidrotner.masach.backup.storage.BackupReadHandle
import io.github.davidrotner.masach.backup.storage.BackupRestoreResult
import io.github.davidrotner.masach.backup.storage.BackupStorage
import io.github.davidrotner.masach.backup.storage.BackupStorageFailure
import io.github.davidrotner.masach.backup.storage.BackupWriteHandle
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.profile.ProfileCodec
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileStore
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.data.profile.StoredProfile
import io.github.davidrotner.masach.ui.backup.BackupCommand
import io.github.davidrotner.masach.ui.backup.BackupFileGateway
import io.github.davidrotner.masach.ui.backup.BackupFlowController
import io.github.davidrotner.masach.ui.backup.BackupKey
import io.github.davidrotner.masach.ui.backup.BackupPurpose
import io.github.davidrotner.masach.ui.backup.BackupUiState
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Integrated P2/P3 data-path checks with an Android-like prefs fake.
 *
 * Android's SharedPreferences commit() first mutates its in-memory map and
 * only then attempts the disk write; a failed commit returns false but leaves
 * memory changed. The fake below mirrors that ordering and keeps a separate
 * "disk" map so restart behavior can be checked after failures.
 */
class ProfileRestoreIntegrationTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")
    private val fixedUri = "content://com.example.documents/document/backup"

    private class AndroidLikePreferences(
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

        fun restart(): AndroidLikePreferences =
            AndroidLikePreferences(memory = disk, disk = disk)

        override fun contains(key: String): Boolean = memory.containsKey(key)

        override fun getString(key: String, defaultValue: String?): String? {
            val value = when (val raw = memory[key]) {
                null -> defaultValue
                is String -> raw
                else -> defaultValue
            }
            if (key == ProfileStore.KEY_PROFILE) {
                afterStringRead?.invoke(key)
            }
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
                // Android mutates memory before the disk write; failure does not undo it.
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

    private class RecordingFileGateway : BackupFileGateway {
        var exportCalls = 0
        var lastExportDocument: BackupDocument? = null
        var lastExportPassword: CharArray? = null

        override suspend fun exportToNewDocument(
            contentUri: String,
            document: BackupDocument,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupExportResult {
            exportCalls++
            lastExportDocument = document
            lastExportPassword = password.copyOf()
            return BackupExportResult.Exported(128)
        }

        override suspend fun readForPreview(
            contentUri: String,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupRestoreResult = BackupRestoreResult.Rejected(
            BackupStorageFailure.OPEN_FAILED,
        )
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
    fun controllerExportWithSubsecondClockReachesGatewayAndTruncatesToSeconds() = runBlocking {
        val prefs = AndroidLikePreferences()
        val settings = Settings(prefs)
        assertSuccess(
            settings.importProfile(profile(wallpaperId = "leaf", nickname = "דנה"))
        )
        val gateway = RecordingFileGateway()
        val controller = BackupFlowController(
            settings = settings,
            storage = gateway,
            installedPackages = { emptySet() },
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            // Instant.now() in BackupScreen's default controller carries sub-second precision.
            now = { Instant.parse("2026-12-16T12:34:56.123456789Z") },
            ioDispatcher = Dispatchers.Unconfined,
        )
        val open = controller.onKey(BackupKey.Ok)
        assertTrue(open is BackupCommand.OpenPicker)
        controller.onPickerResult(BackupPurpose.Export, BackupPickerOutcome.Selected(fixedUri))

        controller.run(BackupCommand.Export("correct-horse".toCharArray()))

        val state = controller.state.value
        assertTrue(
            "Sub-second clock must not reject export; state=$state gatewayCalls=${gateway.exportCalls}",
            state is BackupUiState.Exported,
        )
        assertEquals(1, gateway.exportCalls)
        assertEquals(fixedDate, gateway.lastExportDocument?.exportedAt)
    }

    @Test
    fun concurrentProfileEditBetweenPreviewCheckAndCommitIsStaleAndPreserved() {
        val prefs = AndroidLikePreferences()
        val settings = Settings(prefs)
        val baseline = profile(wallpaperId = "mountains", nickname = "דנה")
        assertSuccess(settings.importProfile(baseline))
        val preview = ProfileBackupAdapter.previewDocument(
            document = document(
                wallpaperId = "jellyfish",
                selection = BackupAppSelection.Selected(setOf("com.example.b")),
                order = listOf("com.example.b"),
                nickname = "נועה",
            ),
            settings = settings,
            installedPackages = setOf("com.example.b"),
        ) as ProfilePreviewResult.Ready

        val concurrent = profile(
            wallpaperId = "leaf",
            motion = true,
            selectionMode = SelectionMode.SELECTED,
            selected = setOf("com.example.concurrent"),
            order = listOf("com.example.concurrent"),
            nickname = "מקומי חדש",
        )
        val concurrentRaw = rawProfile(concurrent, listOf("com.example.recent"))
        // Interleave after applyImport's baseline check has read the old value
        // and before Settings.importProfile reads the current state to merge recent.
        prefs.afterStringRead = { key ->
            if (key == ProfileStore.KEY_PROFILE) {
                prefs.afterStringRead = null
                prefs.memory[ProfileStore.KEY_PROFILE] = concurrentRaw
            }
        }

        val result = ProfileBackupAdapter.applyImport(preview.preview, settings)

        assertTrue("Concurrent edit must not be overwritten: $result", result is ProfileImportApplyResult.StalePreview)
        assertEquals(concurrent, settings.profileSnapshot())
        assertEquals(listOf("com.example.recent"), settings.recent)
        val restarted = Settings(prefs.restart())
        assertEquals(concurrent, restarted.profileSnapshot())
    }

    @Test
    fun malformedStoredProfileIsNotSilentlyOverwrittenByOrdinaryEdit() {
        val malformed = """{"schema":1,"wallpaperId":"""
        val prefs = AndroidLikePreferences().apply {
            seed("wallpaper_index", 1)
            seed(ProfileStore.KEY_PROFILE, malformed)
        }
        val settings = Settings(prefs)

        runCatching { settings.motionEnabled = true }

        assertEquals(malformed, prefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(malformed, prefs.disk[ProfileStore.KEY_PROFILE])
    }

    @Test
    fun futureSchemaStoredProfileIsNotSilentlyDowngradedByOrdinaryEdit() {
        val future = rawProfile(
            profile(wallpaperId = "city", motion = true, nickname = "עתיד"),
            listOf("com.example.future"),
        ).replace("\"schema\":1", "\"schema\":2")
        val prefs = AndroidLikePreferences().apply {
            seed("wallpaper_index", 1)
            seed(ProfileStore.KEY_PROFILE, future)
        }
        val settings = Settings(prefs)

        runCatching { settings.nickname = "נועה" }

        assertEquals(future, prefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(future, prefs.disk[ProfileStore.KEY_PROFILE])
    }

    @Test
    fun failedImportWithAndroidMutateThenFailCommitRestoresMemoryDiskAndHistory() {
        val prefs = AndroidLikePreferences()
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
        prefs.seed("pairing_private_key", "secret-key")
        val oldRaw = prefs.memory[ProfileStore.KEY_PROFILE]

        prefs.failDiskWrites = true
        val result = settings.importProfile(
            profile(
                wallpaperId = "jellyfish",
                selectionMode = SelectionMode.SELECTED,
                selected = setOf("com.example.new"),
                order = listOf("com.example.new"),
                nickname = "נועה",
            )
        )

        assertEquals(ProfileImportResult.StorageFailure, result)
        // Rollback commit also fails on this disk, but Android still applies the rollback in memory.
        assertEquals(old, settings.profileSnapshot())
        assertEquals(listOf("com.example.keep.recent"), settings.recent)
        assertEquals("secret-key", prefs.memory["pairing_private_key"])
        assertEquals(oldRaw, prefs.memory[ProfileStore.KEY_PROFILE])
        assertEquals(oldRaw, prefs.disk[ProfileStore.KEY_PROFILE])
        val restartedPrefs = prefs.restart()
        val restarted = Settings(restartedPrefs)
        assertEquals(old, restarted.profileSnapshot())
        assertEquals(listOf("com.example.keep.recent"), restarted.recent)
        assertEquals("secret-key", restartedPrefs.disk["pairing_private_key"])
    }

    @Test
    fun missingPackagesStayInProfileWhileLocalHistorySecretsAndUnrelatedPrefsSurvive() {
        val source = Settings(AndroidLikePreferences())
        val desiredSource = profile(
            wallpaperId = "city",
            motion = true,
            selectionMode = SelectionMode.SELECTED,
            selected = setOf("com.example.present", "com.example.missing"),
            order = listOf("com.example.missing", "com.example.present"),
            nickname = "נועה",
        )
        assertSuccess(source.importProfile(desiredSource))
        val document = (ProfileBackupAdapter.exportDocument(
            settings = source,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            exportedAt = fixedDate,
        ) as ProfileExportResult.Success).value
        val file = BackupCodec.encrypt(document, "correct-horse".toCharArray())

        val targetPrefs = AndroidLikePreferences()
        val target = Settings(targetPrefs)
        assertSuccess(target.importProfile(profile(wallpaperId = "leaf", nickname = "דנה")))
        target.recent = listOf("com.example.recent.keep")
        targetPrefs.seed("pairing_private_key", "target-secret")
        targetPrefs.seed("unrelated_preference", "keep-me")
        val beforePreview = targetPrefs.snapshotMemory()
        val commitsBefore = targetPrefs.commitCalls
        val appliesBefore = targetPrefs.applyCalls

        val preview = ProfileBackupAdapter.previewEncrypted(
            file = file,
            password = "correct-horse".toCharArray(),
            settings = target,
            installedPackages = setOf("com.example.present"),
        ) as ProfilePreviewResult.Ready
        assertEquals(listOf("com.example.missing"), preview.preview.missingPackages)
        assertEquals(listOf("com.example.missing"), preview.preview.missingSelectedPackages)
        assertEquals(listOf("com.example.missing"), preview.preview.missingOrderPackages)
        assertEquals(beforePreview, targetPrefs.snapshotMemory())
        assertEquals(commitsBefore, targetPrefs.commitCalls)
        assertEquals(appliesBefore, targetPrefs.applyCalls)

        assertEquals(
            ProfileImportApplyResult.Applied(desiredSource),
            ProfileBackupAdapter.applyImport(preview.preview, target),
        )
        assertEquals(desiredSource, target.profileSnapshot())
        assertEquals(listOf("com.example.recent.keep"), target.recent)
        assertEquals("target-secret", targetPrefs.memory["pairing_private_key"])
        assertEquals("keep-me", targetPrefs.memory["unrelated_preference"])
        assertEquals("target-secret", targetPrefs.disk["pairing_private_key"])
        assertEquals("keep-me", targetPrefs.disk["unrelated_preference"])

        val restarted = Settings(targetPrefs.restart())
        assertEquals(desiredSource, restarted.profileSnapshot())
        assertEquals(listOf("com.example.recent.keep"), restarted.recent)
    }

    @Test
    fun abortingExportAfterSafDocumentOpenedDoesNotClaimNoFileWasCreated() = runBlocking {
        val gateway = CancelOnOpenGateway()
        val storage = BackupStorage.forTesting(
            gateway = gateway,
            ioDispatcher = Dispatchers.Unconfined,
        )
        val document = document()

        val result = storage.exportToNewDocument(
            contentUri = fixedUri,
            document = document,
            password = "correct-horse".toCharArray(),
            cancellation = BackupCancellation { gateway.cancelled },
        )

        assertTrue(result is BackupExportResult.Failed)
        val failed = result as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.CANCELLED, failed.failure)
        assertEquals(0L, failed.bytesWritten)
        assertTrue(gateway.openedWrites.isNotEmpty())
        assertTrue(
            "SAF destination was opened/created before cancellation; partialWrite must be truthful",
            failed.partialWrite,
        )
    }

    private class CancelOnOpenGateway : BackupContentGateway {
        val openedWrites = mutableListOf<String>()
        var cancelled = false

        override fun openRead(uri: String): BackupReadHandle {
            throw BackupContentException(BackupStorageFailure.OPEN_FAILED)
        }

        override fun openWrite(uri: String): BackupWriteHandle {
            openedWrites += uri
            cancelled = true
            val stream = ByteArrayOutputStream()
            return object : BackupWriteHandle {
                override val output: OutputStream = stream
                override fun flush() = Unit
                override fun close() = Unit
            }
        }
    }
}
