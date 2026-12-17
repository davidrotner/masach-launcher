package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.backup.profile.PersonalWallpaperBackupConfig
import io.github.davidrotner.masach.backup.storage.BackupCancellation
import io.github.davidrotner.masach.backup.storage.BackupExportResult
import io.github.davidrotner.masach.backup.storage.BackupPickerLaunchResult
import io.github.davidrotner.masach.backup.storage.BackupPickerOutcome
import io.github.davidrotner.masach.backup.storage.BackupRestorePreview
import io.github.davidrotner.masach.backup.storage.BackupRestoreResult
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.BoundedWallpaperDecoder
import io.github.davidrotner.masach.data.personalwallpaper.DecodedWallpaperPixels
import io.github.davidrotner.masach.data.personalwallpaper.FakeBackend
import io.github.davidrotner.masach.data.personalwallpaper.FakeClock
import io.github.davidrotner.masach.data.personalwallpaper.FakeEncoder
import io.github.davidrotner.masach.data.personalwallpaper.FakeLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.FakeTokens
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperStorage
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.personalwallpaper.jpegBytes
import io.github.davidrotner.masach.data.personalwallpaper.makePixels
import io.github.davidrotner.masach.data.personalwallpaper.pngBytes
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridFocus
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWallpaperBackupFlowTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")
    private val fixedUri = "content://com.example.documents/document/backup"

    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any?>()

        override fun contains(key: String): Boolean = values.containsKey(key)

        override fun getString(key: String, defaultValue: String?): String? =
            values[key] as? String ?: defaultValue

        override fun getInt(key: String, defaultValue: Int): Int =
            values[key] as? Int ?: defaultValue

        override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
            values[key] as? Boolean ?: defaultValue

        override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
            (values[key] as? Set<*>)?.mapNotNull { it as? String }?.toSet() ?: defaultValue

        override fun edit(): ProfilePreferences.Editor = object : ProfilePreferences.Editor {
            private val updates = LinkedHashMap<String, String?>()

            override fun putString(key: String, value: String?): ProfilePreferences.Editor {
                updates[key] = value
                return this
            }

            override fun remove(key: String): ProfilePreferences.Editor {
                updates[key] = null
                return this
            }

            override fun commit(): Boolean {
                for ((key, value) in updates) {
                    if (value == null) values.remove(key) else values[key] = value
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private class FakeGateway : BackupFileGateway {
        var lastExportDocument: BackupDocument? = null
        var capturedPersonalBytes: ByteArray? = null
        var previewHandler: suspend () -> BackupRestoreResult = {
            BackupRestoreResult.Rejected(
                io.github.davidrotner.masach.backup.storage.BackupStorageFailure.OPEN_FAILED
            )
        }

        override suspend fun exportToNewDocument(
            contentUri: String,
            document: BackupDocument,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupExportResult {
            lastExportDocument = document
            capturedPersonalBytes = document.profile.personalWallpaper?.copyOf()
            return BackupExportResult.Exported(128)
        }

        override suspend fun readForPreview(
            contentUri: String,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupRestoreResult = previewHandler()
    }

    private class Env {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val backend = FakeBackend()
        val clock = FakeClock()
        val lifecycle = FakeLifecycle()
        val tokens = FakeTokens()
        val storage = PersonalWallpaperStorage(
            backend = backend,
            profilePort = settings.personalWallpaperProfilePort(),
            tokens = tokens,
        )
        val controller = PersonalWallpaperController(
            storage = storage,
            encoder = FakeEncoder(),
            lifecycle = lifecycle,
            clock = clock,
            tokens = tokens,
        )
        val config = PersonalWallpaperBackupConfig(
            controller = controller,
            owner = PersonalWallpaperOwnerContext(
                roomId = "living-room",
                lifecycleId = "life-1",
                role = PersonalWallpaperRole.OWNER,
            ),
            decoder = BoundedWallpaperDecoder {
                DecodedWallpaperPixels(
                    pixels = makePixels(width = 3, height = 2, seed = 5),
                    orientation = PersonalWallpaperOrientation.NORMAL,
                )
            },
            monotonicClock = clock,
        )

        fun saveWallpaper(confirmationId: String = "confirm-1"): ByteArray {
            val prepared = controller.preparePreview(
                config.owner,
                "image-1",
                makePixels(width = 2, height = 2, seed = 1),
                PersonalWallpaperOrientation.NORMAL,
            ) as PersonalWallpaperPreviewResult.Ready
            val preview = prepared.preview
            val confirmation = PhysicalOwnerConfirmation(
                confirmationId = confirmationId,
                previewId = preview.previewId,
                roomId = preview.roomId,
                lifecycleId = preview.lifecycleId,
                imageId = preview.imageId,
                imageSha256 = preview.sha256,
                source = PhysicalInputSource.LOCAL_PHYSICAL_OK,
                approved = true,
                occurredAtMonotonicMs = clock.now,
            )
            val confirmed = controller.confirmPhysically(preview, config.owner, confirmation)
                as io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Confirmed
            val saved = controller.saveConfirmed(config.owner, confirmed.confirmed)
            assertTrue(saved is PersonalWallpaperSaveResult.Saved)
            return pngBytes(2, 2)
        }
    }

    private fun controller(
        env: Env,
        gateway: FakeGateway,
        installed: Set<String> = setOf("com.example.present"),
    ): BackupFlowController = BackupFlowController(
        settings = env.settings,
        storage = gateway,
        installedPackages = { installed },
        sourceVersionName = "1.1.0",
        sourceVersionCode = 2,
        now = { fixedDate },
        ioDispatcher = Dispatchers.Unconfined,
        personalWallpaperConfig = env.config,
        localConfirmationId = { "flow-local-confirmation" },
    )

    private fun focusAt(controller: BackupFlowController, row: Int, col: Int) {
        var guard = 0
        while (true) {
            guard++
            check(guard < 200) { "Navigation did not converge" }
            val state = controller.state.value as? BackupUiState.PasswordEntry ?: return
            val focus = state.focus
            if (focus is PasswordFocus.Field) {
                controller.onKey(BackupKey.Down)
                continue
            }
            focus as PasswordFocus.Key
            if (focus.row == row && focus.col == col) return
            val rows = passwordGridRowSizes(state.page, state.upper, state.purpose)
            val grid = GridFocus(focus.row, focus.col)
            val next: GridFocus
            val key: BackupKey
            when {
                focus.row < row -> {
                    key = BackupKey.Down
                    next = moveGridFocus(grid, rows, NavDirection.Down, rtl = false)
                }
                focus.row > row -> {
                    key = BackupKey.Up
                    next = moveGridFocus(grid, rows, NavDirection.Up, rtl = false)
                }
                focus.col < col -> {
                    key = BackupKey.Right
                    next = moveGridFocus(grid, rows, NavDirection.Right, rtl = false)
                }
                focus.col > col -> {
                    key = BackupKey.Left
                    next = moveGridFocus(grid, rows, NavDirection.Left, rtl = false)
                }
                else -> return
            }
            if (next == grid) {
                controller.onKey(if (focus.row > 0) BackupKey.Up else BackupKey.Down)
            } else {
                controller.onKey(key)
            }
        }
    }

    private fun openPassword(
        controller: BackupFlowController,
        purpose: BackupPurpose,
        togglePersonalWallpaper: Boolean = false,
    ) {
        menuSelect(controller, if (purpose == BackupPurpose.Export) 0 else 1)
        if (togglePersonalWallpaper) controller.onKey(BackupKey.Up)
        val open = controller.onKey(BackupKey.Ok)
        assertTrue(open is BackupCommand.OpenPicker)
        controller.onPickerLaunchResult(purpose, BackupPickerLaunchResult.Launched)
        controller.onPickerResult(purpose, BackupPickerOutcome.Selected(fixedUri))
        assertTrue(controller.state.value is BackupUiState.PasswordEntry)
    }

    private fun menuSelect(controller: BackupFlowController, action: Int) {
        val state = controller.state.value as BackupUiState.Menu
        if (state.selectedAction == 0 && action == 1) {
            controller.onKey(BackupKey.Left)
        } else if (state.selectedAction == 1 && action == 0) {
            controller.onKey(BackupKey.Right)
        }
        assertEquals(action, (controller.state.value as BackupUiState.Menu).selectedAction)
    }

    private fun typeChar(controller: BackupFlowController, ch: Char) {
        val state = controller.state.value as BackupUiState.PasswordEntry
        if (state.focus is PasswordFocus.Field) controller.onKey(BackupKey.Down)
        val current = controller.state.value as BackupUiState.PasswordEntry
        val rows = passwordKeyRows(current.page, current.upper)
        val row = rows.indexOfFirst { it.contains(ch.toString()) }
        val col = rows[row].indexOf(ch.toString())
        focusAt(controller, row, col)
        controller.onKey(BackupKey.Ok)
    }

    private fun submitImport(controller: BackupFlowController, text: String = "a"): BackupCommand {
        text.forEach { typeChar(controller, it) }
        val state = controller.state.value as BackupUiState.PasswordEntry
        val rows = passwordKeyRows(state.page, state.upper).size
        val col = passwordActions(state.purpose).indexOf(PasswordAction.Submit)
        focusAt(controller, rows, col)
        val command = controller.onKey(BackupKey.Ok)
        assertNotNull(command)
        return command!!
    }

    private fun submitExport(controller: BackupFlowController, text: String = "a"): BackupCommand {
        text.forEach { typeChar(controller, it) }
        val state = controller.state.value as BackupUiState.PasswordEntry
        focusAt(
            controller,
            passwordKeyRows(state.page, state.upper).size,
            passwordActions(state.purpose).indexOf(PasswordAction.SwitchField),
        )
        controller.onKey(BackupKey.Ok)
        text.forEach { typeChar(controller, it) }
        val confirmState = controller.state.value as BackupUiState.PasswordEntry
        focusAt(
            controller,
            passwordKeyRows(confirmState.page, confirmState.upper).size,
            passwordActions(confirmState.purpose).indexOf(PasswordAction.Submit),
        )
        val command = controller.onKey(BackupKey.Ok)
        assertNotNull(command)
        return command!!
    }

    @Test
    fun exportOptInIsOffByDefaultAndExplicitToggleIncludesSanitizedBytesThenWipes() = runBlocking {
        val env = Env()
        val sanitized = env.saveWallpaper()
        val gateway = FakeGateway()

        // Default-off export omits the active private wallpaper.
        val c = controller(env, gateway)
        openPassword(c, BackupPurpose.Export)
        val defaultCommand = submitExport(c) as BackupCommand.Export
        assertFalse(defaultCommand.includePersonalWallpaper)
        c.run(defaultCommand)
        assertTrue(c.state.value is BackupUiState.Exported)
        assertNull(gateway.lastExportDocument!!.profile.personalWallpaper)
        assertNull(gateway.capturedPersonalBytes)

        // Explicit menu toggle opts in for this export only.
        val c2 = controller(env, gateway)
        openPassword(c2, BackupPurpose.Export, togglePersonalWallpaper = true)
        assertTrue((c2.state.value as BackupUiState.PasswordEntry).includePersonalWallpaper)
        val optIn = submitExport(c2) as BackupCommand.Export
        assertTrue(optIn.includePersonalWallpaper)
        c2.run(optIn)
        assertTrue(c2.state.value is BackupUiState.Exported)
        assertArrayEquals(sanitized, gateway.capturedPersonalBytes)
        assertTrue(
            "caller document bytes must be wiped after the gateway returns",
            gateway.lastExportDocument!!.profile.personalWallpaper!!.all { it == 0.toByte() },
        )
        assertArrayEquals(
            sanitized,
            (env.controller.loadActiveForHome() as
                io.github.davidrotner.masach.data.personalwallpaper.ActiveWallpaperLoad.Active)
                .wallpaper.sanitizedBytes,
        )
    }

    @Test
    fun restorePreviewRequiresExplicitLocalApplyAndCancelWipesPreviewWithoutWrites() = runBlocking {
        val env = Env()
        env.saveWallpaper()
        val oldSelection = env.settings.personalWallpaperSelection!!
        val oldKeys = env.backend.files.keys.toSet()

        val rawBackup = jpegBytes(width = 2, height = 3)
        val document = BackupDocument(
            exportedAt = fixedDate,
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            profile = BackupProfile(
                wallpaperId = "city",
                motionEnabled = true,
                nickname = "נועה",
                selection = BackupAppSelection.Selected(setOf("com.example.present")),
                order = listOf("com.example.present"),
                personalWallpaper = rawBackup,
            ),
        )
        val encrypted = BackupCodec.encrypt(document, "a".toCharArray())
        rawBackup.fill(0)

        val gateway = FakeGateway().apply {
            previewHandler = {
                val decrypted = BackupCodec.decrypt(encrypted, "a".toCharArray())
                try {
                    BackupRestoreResult.Ready(BackupRestorePreview(decrypted))
                } catch (e: Throwable) {
                    decrypted.profile.personalWallpaper?.fill(0)
                    throw e
                }
            }
        }
        val c = controller(env, gateway)

        // First preview then Back cancels and wipes memory-only sanitized preview.
        openPassword(c, BackupPurpose.Import)
        val cancelCommand = submitImport(c) as BackupCommand.PreviewImport
        c.run(cancelCommand)
        val firstPreview = (c.state.value as BackupUiState.Preview).preview
        assertTrue(firstPreview.includesPersonalWallpaper)
        val firstWp = firstPreview.personalWallpaperPreview!!
        assertEquals(oldKeys, env.backend.files.keys.toSet())
        c.onKey(BackupKey.Back)
        assertTrue((c.state.value as BackupUiState.Menu).message!!.text.contains("בוטל"))
        assertTrue(
            env.controller.confirmPhysically(
                firstWp,
                env.config.owner,
                PhysicalOwnerConfirmation(
                    confirmationId = "after-cancel",
                    previewId = firstWp.previewId,
                    roomId = firstWp.roomId,
                    lifecycleId = firstWp.lifecycleId,
                    imageId = firstWp.imageId,
                    imageSha256 = firstWp.sha256,
                    source = PhysicalInputSource.LOCAL_PHYSICAL_OK,
                    approved = true,
                    occurredAtMonotonicMs = env.clock.now,
                ),
            ) is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Rejected
        )
        assertEquals(oldSelection, env.settings.personalWallpaperSelection)
        assertEquals(oldKeys, env.backend.files.keys.toSet())

        // New preview: explicit local OK applies profile + wallpaper atomically.
        openPassword(c, BackupPurpose.Import)
        val applyCommand = submitImport(c) as BackupCommand.PreviewImport
        c.run(applyCommand)
        val previewState = c.state.value as BackupUiState.Preview
        assertEquals(1, previewState.decisionIndex)
        assertTrue(previewState.preview.diff.personalWallpaperIncluded)
        c.onKey(BackupKey.Right)
        assertEquals(0, (c.state.value as BackupUiState.Preview).decisionIndex)
        val apply = c.onKey(BackupKey.Ok)
        assertTrue(apply is BackupCommand.Apply)
        c.run(apply!!)
        assertTrue(c.state.value is BackupUiState.Restored)
        assertEquals("city", env.settings.profileSnapshot().wallpaperId)
        assertEquals("נועה", env.settings.profileSnapshot().nickname)
        val newSelection = env.settings.personalWallpaperSelection!!
        assertEquals(previewState.preview.personalWallpaperPreview!!.sha256, newSelection.sha256)
        assertEquals(setOf("state.v1", "wallpaper-${newSelection.id}.img"), env.backend.files.keys)
        assertFalse(env.backend.files.containsKey("wallpaper-${oldSelection.id}.img"))
        assertArrayEquals(pngBytes(3, 2), env.backend.files.getValue("wallpaper-${newSelection.id}.img"))
    }
}
