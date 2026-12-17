package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.ActiveWallpaperLoad
import io.github.davidrotner.masach.data.personalwallpaper.BoundedWallpaperDecoder
import io.github.davidrotner.masach.data.personalwallpaper.DecodedWallpaperPixels
import io.github.davidrotner.masach.data.personalwallpaper.FakeBackend
import io.github.davidrotner.masach.data.personalwallpaper.FakeClock
import io.github.davidrotner.masach.data.personalwallpaper.FakeEncoder
import io.github.davidrotner.masach.data.personalwallpaper.FakeLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.FakeTokens
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperBackupExport
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperStorage
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.data.personalwallpaper.jpegBytes
import io.github.davidrotner.masach.data.personalwallpaper.makePixels
import io.github.davidrotner.masach.data.personalwallpaper.pngBytes
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWallpaperBackupIntegrationTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")
    private val password = "סיסמת-בדיקה-123".toCharArray()

    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any?>()
        var commitAttempts = 0
        var applyCount = 0
        var failNextCommit = false
        var mutateBeforeFailure = false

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

        fun snapshot(): Map<String, Any?> = values.mapValues { (_, value) ->
            if (value is Set<*>) value.toSet() else value
        }

        override fun edit(): ProfilePreferences.Editor = Editor()

        private inner class Editor : ProfilePreferences.Editor {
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

    private class Env {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val backend = FakeBackend()
        val clock = FakeClock()
        val lifecycle = FakeLifecycle()
        val tokens = FakeTokens()
        val encoder = FakeEncoder()
        val storage = PersonalWallpaperStorage(
            backend = backend,
            profilePort = settings.personalWallpaperProfilePort(),
            tokens = tokens,
        )
        val controller = PersonalWallpaperController(
            storage = storage,
            encoder = encoder,
            lifecycle = lifecycle,
            clock = clock,
            tokens = tokens,
        )
        var decoder: BoundedWallpaperDecoder = BoundedWallpaperDecoder {
            DecodedWallpaperPixels(
                pixels = makePixels(width = 3, height = 2, seed = 4),
                orientation = PersonalWallpaperOrientation.NORMAL,
            )
        }
        val config: PersonalWallpaperBackupConfig get() = PersonalWallpaperBackupConfig(
            controller = controller,
            owner = PersonalWallpaperOwnerContext(
                roomId = "living-room",
                lifecycleId = "life-1",
                role = PersonalWallpaperRole.OWNER,
            ),
            decoder = decoder,
            monotonicClock = clock,
            imageId = "backup-restore",
        )
    }

    private fun saveWallpaper(
        env: Env,
        imageId: String = "image-1",
        seed: Int = 1,
        confirmationId: String = "confirm-1",
    ) {
        val prepared = env.controller.preparePreview(
            env.config.owner,
            imageId,
            makePixels(width = 2, height = 2, seed = seed),
            PersonalWallpaperOrientation.NORMAL,
        )
        assertTrue("prepare failed: $prepared", prepared is PersonalWallpaperPreviewResult.Ready)
        val preview = (prepared as PersonalWallpaperPreviewResult.Ready).preview
        val confirmed = env.controller.confirmPhysically(
            preview,
            env.config.owner,
            localConfirmation(env, preview, confirmationId),
        )
        assertTrue(confirmed is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Confirmed)
        val saved = env.controller.saveConfirmed(
            env.config.owner,
            (confirmed as io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Confirmed).confirmed,
        )
        assertTrue("save failed: $saved", saved is PersonalWallpaperSaveResult.Saved)
    }

    private fun localConfirmation(
        env: Env,
        preview: WallpaperPreview,
        id: String,
        source: PhysicalInputSource = PhysicalInputSource.LOCAL_PHYSICAL_OK,
        approved: Boolean = true,
    ): PhysicalOwnerConfirmation = PhysicalOwnerConfirmation(
        confirmationId = id,
        previewId = preview.previewId,
        roomId = preview.roomId,
        lifecycleId = preview.lifecycleId,
        imageId = preview.imageId,
        imageSha256 = preview.sha256,
        source = source,
        approved = approved,
        occurredAtMonotonicMs = env.clock.now,
    )

    private fun document(
        wallpaperId: String = "city",
        nickname: String = "נועה",
        personalWallpaper: ByteArray? = null,
    ): BackupDocument = BackupDocument(
        exportedAt = fixedDate,
        sourceVersionName = "1.1.0",
        sourceVersionCode = 2,
        profile = BackupProfile(
            wallpaperId = wallpaperId,
            motionEnabled = true,
            nickname = nickname,
            selection = BackupAppSelection.Selected(setOf("com.example.present")),
            order = listOf("com.example.present"),
            personalWallpaper = personalWallpaper,
        ),
    )

    @Test
    fun exportIsExplicitOptInDefaultOffUsesOnlySanitizedBytesAndWipesCopies() {
        val env = Env()
        saveWallpaper(env)
        val active = env.controller.loadActiveForHome() as ActiveWallpaperLoad.Active
        val sanitized = active.wallpaper.sanitizedBytes
        assertArrayEquals(pngBytes(2, 2), sanitized)

        val defaultExport = ProfileBackupAdapter.exportDocument(
            settings = env.settings,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            exportedAt = fixedDate,
            includePersonalWallpaper = false,
            personalWallpaperSource = env.config.exportSource(),
        ) as ProfileExportResult.Success
        assertNull(defaultExport.value.profile.personalWallpaper)

        val optIn = ProfileBackupAdapter.exportDocument(
            settings = env.settings,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            exportedAt = fixedDate,
            includePersonalWallpaper = true,
            personalWallpaperSource = env.config.exportSource(),
        ) as ProfileExportResult.Success
        assertArrayEquals(sanitized, optIn.value.profile.personalWallpaper)
        optIn.value.profile.personalWallpaper?.fill(0)

        // Explicit inclusion without an available controller fails closed while
        // an active private selection exists.
        assertEquals(
            ProfileExportResult.Rejected(
                ProfileExportError.PersonalWallpaper(PersonalWallpaperFailure.STORAGE_UNAVAILABLE)
            ),
            ProfileBackupAdapter.exportDocument(
                settings = env.settings,
                sourceVersionName = "1.1.0",
                sourceVersionCode = 2,
                exportedAt = fixedDate,
                includePersonalWallpaper = true,
                personalWallpaperSource = null,
            ),
        )

        var captured: ByteArray? = null
        val source = PersonalWallpaperExportSource {
            val bytes = sanitized.copyOf()
            captured = bytes
            PersonalWallpaperBackupExport.Exported(bytes)
        }
        val encrypted = ProfileBackupAdapter.exportEncrypted(
            settings = env.settings,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            password = password,
            exportedAt = fixedDate,
            includePersonalWallpaper = true,
            personalWallpaperSource = source,
        ) as ProfileExportResult.Success
        assertTrue("exported copy must be wiped after encryption", captured!!.all { it == 0.toByte() })
        val decrypted = BackupCodec.decrypt(encrypted.value, password)
        assertArrayEquals(sanitized, decrypted.profile.personalWallpaper)
        decrypted.profile.personalWallpaper?.fill(0)
        assertArrayEquals(sanitized, (env.controller.loadActiveForHome() as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes)
    }

    @Test
    fun restorePreviewAndExplicitLocalConfirmationReplaceProfileAndWallpaperAtomically() {
        val env = Env()
        saveWallpaper(env, imageId = "old-image", seed = 1, confirmationId = "old-confirm")
        val oldSelection = env.settings.personalWallpaperSelection!!
        val oldFiles = env.backend.snapshotFiles()
        val oldState = oldFiles.getValue("state.v1")
        val oldFile = oldFiles.getValue("wallpaper-${oldSelection.id}.img")

        val rawBackup = jpegBytes(
            width = 2,
            height = 3,
            extraSegments = listOf(0xE1 to "Exif\u0000GPS-secret-location".toByteArray()),
        )
        val expectedRaw = rawBackup.copyOf()
        var decodeCalls = 0
        env.decoder = BoundedWallpaperDecoder { encoded ->
            decodeCalls++
            assertArrayEquals(expectedRaw, encoded)
            DecodedWallpaperPixels(
                pixels = makePixels(width = 2, height = 3, seed = 7),
                orientation = PersonalWallpaperOrientation.ROTATE_270,
            )
        }
        val backupDocument = document(personalWallpaper = rawBackup)
        val file = BackupCodec.encrypt(backupDocument, password)
        rawBackup.fill(0)
        backupDocument.profile.personalWallpaper?.fill(0)

        val preview = (ProfileBackupAdapter.previewEncrypted(
            file = file,
            password = password,
            settings = env.settings,
            installedPackages = setOf("com.example.present"),
            personalWallpaperConfig = env.config,
        ) as ProfilePreviewResult.Ready).preview
        assertEquals(1, decodeCalls)
        assertTrue(preview.includesPersonalWallpaper)
        assertTrue(preview.personalWallpaperPreview != null)
        assertEquals(3, preview.personalWallpaperPreview!!.width)
        assertEquals(2, preview.personalWallpaperPreview!!.height)
        assertTrue(ProfileField.PERSONAL_WALLPAPER in preview.diff.changedFields)
        assertTrue(preview.diff.changedFields.contains(ProfileField.PERSONAL_WALLPAPER))
        expectedRaw.fill(0)
        assertEquals(oldSelection, preview.personalWallpaperBaselineSelection)
        assertEquals(oldFiles.keys, env.backend.files.keys)
        assertTrue(env.backend.files.values.none { bytes ->
            bytes.containsSubsequence("GPS-secret".toByteArray())
        })

        // Preview alone never writes or commits.
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertEquals("mountains", env.settings.profileSnapshot().wallpaperId)

        // No local physical confirmation -> no save.
        assertEquals(
            ProfileImportApplyResult.PersonalWallpaperRejected(PersonalWallpaperFailure.NOT_CONFIRMED),
            ProfileBackupAdapter.applyImport(preview, env.settings, env.config, null),
        )
        val wpPreview = preview.personalWallpaperPreview!!
        assertEquals(
            ProfileImportApplyResult.PersonalWallpaperRejected(PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL),
            ProfileBackupAdapter.applyImport(
                preview,
                env.settings,
                env.config,
                localConfirmation(env, wpPreview, "net-1", source = PhysicalInputSource.NETWORK_COMMAND),
            ),
        )
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertEquals(oldFiles.keys, env.backend.files.keys)
        assertArrayEquals(oldState, env.backend.files.getValue("state.v1"))
        assertArrayEquals(oldFile, env.backend.files.getValue("wallpaper-${oldSelection.id}.img"))

        val applied = ProfileBackupAdapter.applyImport(
            preview,
            env.settings,
            env.config,
            localConfirmation(env, wpPreview, "local-1"),
        )
        assertEquals(ProfileImportApplyResult.Applied(preview.target), applied)
        assertEquals("city", env.settings.profileSnapshot().wallpaperId)
        assertEquals("נועה", env.settings.profileSnapshot().nickname)
        val newSelection = env.settings.personalWallpaperSelection!!
        assertEquals(preview.personalWallpaperPreview!!.sha256, newSelection.sha256)
        assertEquals(
            setOf("state.v1", "wallpaper-${newSelection.id}.img"),
            env.backend.files.keys,
        )
        assertFalse(env.backend.files.containsKey("wallpaper-${oldSelection.id}.img"))
        assertArrayEquals(pngBytes(3, 2), env.backend.files.getValue("wallpaper-${newSelection.id}.img"))
        assertTrue(env.backend.files.values.none { bytes ->
            bytes.containsSubsequence("GPS-secret".toByteArray())
        })

        val active = env.controller.loadActiveForHome()
        assertTrue(active is ActiveWallpaperLoad.Active)
        val activeWallpaper = (active as ActiveWallpaperLoad.Active).wallpaper
        assertEquals(3, activeWallpaper.record.width)
        assertEquals(2, activeWallpaper.record.height)
        assertArrayEquals(pngBytes(3, 2), activeWallpaper.sanitizedBytes)
        val home = env.controller.resolveForHome("mountains")
        assertTrue(home is io.github.davidrotner.masach.data.personalwallpaper.HomeWallpaperLoad.Personal)
        assertArrayEquals(pngBytes(3, 2), (home as io.github.davidrotner.masach.data.personalwallpaper.HomeWallpaperLoad.Personal).wallpaper.sanitizedBytes)
    }

    @Test
    fun restoreCancellationStalePreviewAndDurableCommitFailureRollBackAtomically() {
        val env = Env()
        saveWallpaper(env, imageId = "old-image", seed = 2, confirmationId = "old-confirm")
        val oldSelection = env.settings.personalWallpaperSelection!!
        val oldFiles = env.backend.snapshotFiles()
        val oldState = oldFiles.getValue("state.v1")
        val oldFile = oldFiles.getValue("wallpaper-${oldSelection.id}.img")
        val oldSnapshot = env.settings.profileSnapshot()

        fun backupDocument() = document(personalWallpaper = jpegBytes(width = 2, height = 3))

        // Cancellation wipes the memory-only preview and writes nothing.
        val cancelDocument = backupDocument()
        val cancelPreview = (ProfileBackupAdapter.previewDocument(
            cancelDocument,
            env.settings,
            emptySet(),
            env.config,
        ) as ProfilePreviewResult.Ready).preview
        cancelDocument.profile.personalWallpaper?.fill(0)
        val cancelWp = cancelPreview.personalWallpaperPreview!!
        assertEquals(
            io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperCancelResult.Cancelled,
            env.config.controller.cancelPreview(cancelWp, env.config.owner),
        )
        assertEquals(
            ProfileImportApplyResult.PersonalWallpaperRejected(PersonalWallpaperFailure.PREVIEW_NOT_FOUND),
            ProfileBackupAdapter.applyImport(
                cancelPreview,
                env.settings,
                env.config,
                localConfirmation(env, cancelWp, "after-cancel"),
            ),
        )
        assertEquals(oldSnapshot, env.settings.profileSnapshot())
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertEquals(oldFiles.keys, env.backend.files.keys)

        // Stale preview (local profile changed after preview) modifies nothing.
        val staleDocument = backupDocument()
        val stalePreview = (ProfileBackupAdapter.previewDocument(
            staleDocument,
            env.settings,
            emptySet(),
            env.config,
        ) as ProfilePreviewResult.Ready).preview
        staleDocument.profile.personalWallpaper?.fill(0)
        env.settings.nickname = "מקומי חדש"
        val changedSnapshot = env.settings.profileSnapshot()
        val staleResult = ProfileBackupAdapter.applyImport(
            stalePreview,
            env.settings,
            env.config,
            localConfirmation(env, stalePreview.personalWallpaperPreview!!, "stale-confirm"),
        )
        assertTrue(staleResult is ProfileImportApplyResult.StalePreview)
        assertEquals(changedSnapshot, env.settings.profileSnapshot())
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertArrayEquals(oldState, env.backend.files.getValue("state.v1"))
        assertArrayEquals(oldFile, env.backend.files.getValue("wallpaper-${oldSelection.id}.img"))

        // Durable profile commit failure rolls back candidate/journal and leaves
        // the previous profile, selection, state and wallpaper bytes untouched.
        val beforeFailSnapshot = env.settings.profileSnapshot()
        val failDocument = backupDocument()
        val failPreview = (ProfileBackupAdapter.previewDocument(
            failDocument,
            env.settings,
            emptySet(),
            env.config,
        ) as ProfilePreviewResult.Ready).preview
        failDocument.profile.personalWallpaper?.fill(0)
        val beforeFailPrefs = env.prefs.snapshot()
        env.prefs.failNextCommit = true
        env.prefs.mutateBeforeFailure = true
        val failed = ProfileBackupAdapter.applyImport(
            failPreview,
            env.settings,
            env.config,
            localConfirmation(env, failPreview.personalWallpaperPreview!!, "fail-confirm"),
        )
        assertEquals(ProfileImportApplyResult.StorageFailure, failed)
        assertEquals(beforeFailSnapshot, env.settings.profileSnapshot())
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertEquals(beforeFailPrefs, env.prefs.snapshot())
        assertEquals(setOf("state.v1", "wallpaper-${oldSelection.id}.img"), env.backend.files.keys)
        assertArrayEquals(oldState, env.backend.files.getValue("state.v1"))
        assertArrayEquals(oldFile, env.backend.files.getValue("wallpaper-${oldSelection.id}.img"))
        assertFalse(env.backend.files.keys.any { it.startsWith("candidate-") || it == "pending.v1" })
    }

    @Test
    fun restoreFailsClosedWithoutIntegrationOrOnDecodeFailureAndProfileOnlyKeepsPrivateSelection() {
        val env = Env()
        saveWallpaper(env)
        val oldSelection = env.settings.personalWallpaperSelection!!
        val oldFiles = env.backend.snapshotFiles()

        val badBytes = byteArrayOf(1, 2, 3, 4)
        val badDocument = document(personalWallpaper = badBytes)
        // Without a controller the document is rejected, never silently stripped.
        assertEquals(
            ProfilePreviewResult.Rejected(ProfilePreviewError.UnsupportedPersonalWallpaper),
            ProfileBackupAdapter.previewDocument(badDocument, env.settings, emptySet()),
        )
        // With a controller whose bounded decoder rejects the bytes, fail closed.
        env.decoder = BoundedWallpaperDecoder { null }
        assertEquals(
            ProfilePreviewResult.Rejected(
                ProfilePreviewError.PersonalWallpaper(PersonalWallpaperFailure.DECODE_FAILED)
            ),
            ProfileBackupAdapter.previewDocument(badDocument, env.settings, emptySet(), env.config),
        )
        assertEquals(oldFiles.keys, env.backend.files.keys)
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        badBytes.fill(0)

        // Profile-only restore without personal wallpaper preserves the local
        // private image selection and active file.
        val profileOnly = (ProfileBackupAdapter.previewDocument(
            document(),
            env.settings,
            emptySet(),
        ) as ProfilePreviewResult.Ready).preview
        assertFalse(profileOnly.includesPersonalWallpaper)
        assertEquals(
            ProfileImportApplyResult.Applied(profileOnly.target),
            ProfileBackupAdapter.applyImport(profileOnly, env.settings),
        )
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        val active = env.controller.loadActiveForHome()
        assertTrue(active is ActiveWallpaperLoad.Active)
        assertArrayEquals(
            oldFiles.getValue("wallpaper-${oldSelection.id}.img"),
            (active as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes,
        )
    }
}

private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean {
    if (needle.isEmpty()) return true
    if (needle.size > size) return false
    outer@ for (start in 0..(size - needle.size)) {
        for (i in needle.indices) {
            if (this[start + i] != needle[i]) continue@outer
        }
        return true
    }
    return false
}
