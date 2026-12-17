package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.backup.profile.ProfileImportApplyResult
import io.github.davidrotner.masach.backup.profile.ProfileImportPreview
import io.github.davidrotner.masach.backup.storage.BackupCancellation
import io.github.davidrotner.masach.backup.storage.BackupExportResult
import io.github.davidrotner.masach.backup.storage.BackupPickerFailure
import io.github.davidrotner.masach.backup.storage.BackupPickerLaunchResult
import io.github.davidrotner.masach.backup.storage.BackupPickerOutcome
import io.github.davidrotner.masach.backup.storage.BackupRestorePreview
import io.github.davidrotner.masach.backup.storage.BackupRestoreResult
import io.github.davidrotner.masach.backup.storage.BackupStorageFailure
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridFocus
import java.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFlowControllerTest {
    private val fixedDate = Instant.parse("2026-12-16T12:34:56Z")
    private val fixedUri = "content://com.example.documents/document/backup"

    private class FakePreferences : ProfilePreferences {
        val values = LinkedHashMap<String, Any>()
        var commitAttempts = 0
        var applyCount = 0
        var failNextCommit = false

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
                if (shouldFail) return false
                applyOps()
                return true
            }

            override fun apply() {
                applyCount++
                applyOps()
            }
        }
    }

    private class FakeFileGateway : BackupFileGateway {
        var exportCalls = 0
        var previewCalls = 0
        var lastExportUri: String? = null
        var lastPreviewUri: String? = null
        var lastExportDocument: BackupDocument? = null
        var lastExportPassword: CharArray? = null
        var lastPreviewPassword: CharArray? = null
        var exportHandler: suspend (
            String,
            BackupDocument,
            CharArray,
            BackupCancellation,
        ) -> BackupExportResult = { _, _, _, _ -> BackupExportResult.Exported(256) }
        var previewHandler: suspend (
            String,
            CharArray,
            BackupCancellation,
        ) -> BackupRestoreResult = { _, _, _ ->
            BackupRestoreResult.Rejected(BackupStorageFailure.OPEN_FAILED)
        }

        override suspend fun exportToNewDocument(
            contentUri: String,
            document: BackupDocument,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupExportResult {
            exportCalls++
            lastExportUri = contentUri
            lastExportDocument = document
            lastExportPassword = password.copyOf()
            return exportHandler(contentUri, document, password, cancellation)
        }

        override suspend fun readForPreview(
            contentUri: String,
            password: CharArray,
            cancellation: BackupCancellation,
        ): BackupRestoreResult {
            previewCalls++
            lastPreviewUri = contentUri
            lastPreviewPassword = password.copyOf()
            return previewHandler(contentUri, password, cancellation)
        }
    }

    private fun controller(
        settings: Settings,
        gateway: FakeFileGateway,
        installed: Set<String> = setOf("com.example.present"),
        installedProvider: () -> Set<String>? = { installed },
        onRestored: (ProfileSnapshot) -> Unit = {},
        onClose: () -> Unit = {},
        now: () -> Instant = { fixedDate },
    ): BackupFlowController = BackupFlowController(
        settings = settings,
        storage = gateway,
        installedPackages = installedProvider,
        sourceVersionName = "1.1.0",
        sourceVersionCode = 2,
        now = now,
        ioDispatcher = Dispatchers.Unconfined,
        onRestored = onRestored,
        onClose = onClose,
    )

    private fun seedProfile(settings: Settings) {
        assertEquals(
            ProfileImportResult.Success,
            settings.importProfile(
                ProfileSnapshot(
                    wallpaperId = "mountains",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    selectedPackages = emptySet(),
                    order = listOf("com.example.present"),
                    nickname = "דנה",
                )
            ),
        )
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

    private fun openPassword(
        controller: BackupFlowController,
        purpose: BackupPurpose,
        uri: String = fixedUri,
    ) {
        menuSelect(controller, if (purpose == BackupPurpose.Export) 0 else 1)
        val command = controller.onKey(BackupKey.Ok)
        assertTrue(command is BackupCommand.OpenPicker)
        assertEquals(purpose, (command as BackupCommand.OpenPicker).purpose)
        val awaiting = controller.state.value as BackupUiState.AwaitingPicker
        assertEquals(purpose, awaiting.purpose)
        controller.onPickerLaunchResult(purpose, BackupPickerLaunchResult.Launched)
        assertTrue(controller.state.value is BackupUiState.AwaitingPicker)
        controller.onPickerResult(purpose, BackupPickerOutcome.Selected(uri))
        assertTrue(controller.state.value is BackupUiState.PasswordEntry)
    }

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
                // Try a vertical detour if a row-size clamp blocked horizontal movement.
                val detour = if (focus.row > 0) {
                    BackupKey.Up
                } else {
                    BackupKey.Down
                }
                controller.onKey(detour)
            } else {
                controller.onKey(key)
            }
        }
    }

    private fun typeText(controller: BackupFlowController, text: String) {
        var state = controller.state.value as BackupUiState.PasswordEntry
        if (state.focus is PasswordFocus.Field) {
            controller.onKey(BackupKey.Down)
        }
        for (ch in text) {
            state = controller.state.value as BackupUiState.PasswordEntry
            val rows = passwordKeyRows(state.page, state.upper)
            val label = ch.toString()
            val row = rows.indexOfFirst { it.contains(label) }
            require(row >= 0) { "No key for '$ch' on page ${state.page}" }
            val col = rows[row].indexOf(label)
            focusAt(controller, row, col)
            controller.onKey(BackupKey.Ok)
        }
    }

    private fun tapAction(controller: BackupFlowController, action: PasswordAction) {
        val state = controller.state.value as BackupUiState.PasswordEntry
        val rows = passwordKeyRows(state.page, state.upper).size
        val col = passwordActions(state.purpose).indexOf(action)
        require(col >= 0) { "Action $action unavailable" }
        focusAt(controller, rows, col)
        controller.onKey(BackupKey.Ok)
    }

    private fun typeAndSubmitImport(
        controller: BackupFlowController,
        password: String,
    ): BackupCommand {
        typeText(controller, password)
        val state = controller.state.value as BackupUiState.PasswordEntry
        val rows = passwordKeyRows(state.page, state.upper).size
        val col = passwordActions(state.purpose).indexOf(PasswordAction.Submit)
        focusAt(controller, rows, col)
        val focusState = controller.state.value as BackupUiState.PasswordEntry
        assertTrue(focusState.focus is PasswordFocus.Key)
        val command = controller.onKey(BackupKey.Ok)
        assertNotNull(command)
        return command!!
    }

    @Test
    fun menuNavigationCloseAndHonestPickerErrors() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val gateway = FakeFileGateway()
        var closes = 0
        val c = controller(settings, gateway, onClose = { closes++ })

        val initial = c.state.value as BackupUiState.Menu
        assertEquals(0, initial.selectedAction)
        assertNull(initial.message)
        c.onKey(BackupKey.Left)
        assertEquals(1, (c.state.value as BackupUiState.Menu).selectedAction)
        c.onKey(BackupKey.Left)
        assertEquals(1, (c.state.value as BackupUiState.Menu).selectedAction)
        c.onKey(BackupKey.Right)
        assertEquals(0, (c.state.value as BackupUiState.Menu).selectedAction)

        // Export picker missing / unavailable are distinct and truthful.
        c.onKey(BackupKey.Ok)
        assertTrue(c.state.value is BackupUiState.AwaitingPicker)
        c.onPickerLaunchResult(BackupPurpose.Export, BackupPickerLaunchResult.MissingPicker)
        val missingExport = c.state.value as BackupUiState.Menu
        assertTrue(missingExport.message!!.text.contains("לא נמצא בורר קבצים"))
        assertTrue(missingExport.message!!.text.contains("לא נוצר קובץ"))

        c.onKey(BackupKey.Ok)
        c.onPickerLaunchResult(BackupPurpose.Export, BackupPickerLaunchResult.Unavailable)
        val unavailableExport = c.state.value as BackupUiState.Menu
        assertTrue(unavailableExport.message!!.text.contains("אינו זמין"))
        assertEquals(0, gateway.exportCalls)

        // Import cancel and invalid URI preserve local state and explain honestly.
        c.onKey(BackupKey.Left)
        c.onKey(BackupKey.Ok)
        c.onPickerResult(BackupPurpose.Import, BackupPickerOutcome.Cancelled)
        val cancelled = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Info, cancelled.message!!.kind)
        assertTrue(cancelled.message!!.text.contains("הבחירה בוטלה"))
        assertTrue(cancelled.message!!.text.contains("לא בוצע שינוי"))

        c.onKey(BackupKey.Ok)
        c.onPickerResult(
            BackupPurpose.Import,
            BackupPickerOutcome.Failed(BackupPickerFailure.INVALID_URI),
        )
        val invalid = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, invalid.message!!.kind)
        assertTrue(invalid.message!!.text.contains("לא נבחר קובץ גיבוי תקין"))
        // Menu remembers Import; reopening picker then gets a stale Export result.
        c.onKey(BackupKey.Ok)
        assertTrue(c.state.value is BackupUiState.AwaitingPicker)
        c.onPickerResult(BackupPurpose.Export, BackupPickerOutcome.Selected(fixedUri))
        val stillAwaiting = c.state.value as BackupUiState.AwaitingPicker
        assertEquals(BackupPurpose.Import, stillAwaiting.purpose)
        c.onPickerResult(BackupPurpose.Import, BackupPickerOutcome.Cancelled)
        assertTrue(c.state.value is BackupUiState.Menu)

        // Leaving a stuck picker state with Back safely cancels it too.
        c.onKey(BackupKey.Ok)
        assertTrue(c.state.value is BackupUiState.AwaitingPicker)
        c.onKey(BackupKey.Back)
        val pickerBack = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Info, pickerBack.message!!.kind)
        assertTrue(pickerBack.message!!.text.contains("הבחירה בוטלה"))

        c.onKey(BackupKey.Back)
        assertEquals(1, closes)
        assertTrue(prefs.snapshot().isEmpty())
        assertFalse(c.state.value.toString().contains(fixedUri))
    }

    @Test
    fun exportRequiresMaskedConfirmationAndWritesOnlyAllowlistedDocument() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        prefs.seedString("recent", "com.example.present,com.example.secret")
        prefs.seedString("pairing_token", "do-not-export")
        prefs.seedString("custom_unrelated", "preserve-me")
        val gateway = FakeFileGateway()
        val c = controller(settings, gateway)
        val prefsBefore = prefs.snapshot()

        openPassword(c, BackupPurpose.Export)
        val entry = c.state.value as BackupUiState.PasswordEntry
        assertEquals(BackupPurpose.Export, entry.purpose)
        assertEquals(0, entry.passwordLength)
        assertEquals(0, entry.confirmationLength)

        // Empty password is rejected without a command or gateway call.
        val actionCol = passwordActions(entry.purpose).indexOf(PasswordAction.Submit)
        val keyRow = passwordKeyRows(entry.page, entry.upper).size
        focusAt(c, keyRow, actionCol)
        val emptyCommand = c.onKey(BackupKey.Ok)
        assertNull(emptyCommand)
        val emptyState = c.state.value as BackupUiState.PasswordEntry
        assertTrue(emptyState.message!!.text.contains("יש להזין סיסמה"))
        assertNull(emptyState.focus as? PasswordFocus.Key)

        // Mismatched confirmation clears only confirmation and requires retry.
        typeText(c, "abc123")
        assertEquals(6, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
        tapAction(c, PasswordAction.SwitchField)
        typeText(c, "abc124")
        val confirmState = c.state.value as BackupUiState.PasswordEntry
        focusAt(
            c,
            passwordKeyRows(confirmState.page, confirmState.upper).size,
            passwordActions(confirmState.purpose).indexOf(PasswordAction.Submit),
        )
        val mismatch = c.onKey(BackupKey.Ok)
        assertNull(mismatch)
        val mismatchState = c.state.value as BackupUiState.PasswordEntry
        assertTrue(mismatchState.message!!.text.contains("אינן תואמות"))
        assertEquals(6, mismatchState.passwordLength)
        assertEquals(0, mismatchState.confirmationLength)
        assertEquals(PasswordFocus.Field(1), mismatchState.focus)
        assertEquals(0, gateway.exportCalls)

        typeText(c, "abc123")
        val focusState = c.state.value as BackupUiState.PasswordEntry
        val rows = passwordKeyRows(focusState.page, focusState.upper).size
        focusAt(c, rows, passwordActions(focusState.purpose).indexOf(PasswordAction.Submit))
        val command = c.onKey(BackupKey.Ok)
        assertTrue(command is BackupCommand.Export)
        command as BackupCommand.Export
        val busy = c.state.value
        assertEquals(BackupUiState.Busy(BackupBusyKind.Export), busy)
        assertFalse(busy.toString().contains("abc123"))
        assertFalse(command.toString().contains("abc123"))

        c.run(command)
        assertTrue(command.password.all { it == '\u0000' })
        assertEquals(BackupUiState.Exported(256), c.state.value)
        assertEquals(fixedUri, gateway.lastExportUri)
        assertArrayEquals("abc123".toCharArray(), gateway.lastExportPassword)
        val document = gateway.lastExportDocument!!
        assertEquals(fixedDate, document.exportedAt)
        assertEquals("1.1.0", document.sourceVersionName)
        assertEquals(2, document.sourceVersionCode)
        assertEquals("mountains", document.profile.wallpaperId)
        assertEquals(false, document.profile.motionEnabled)
        assertEquals("דנה", document.profile.nickname)
        assertEquals(BackupAppSelection.All, document.profile.selection)
        assertEquals(listOf("com.example.present"), document.profile.order)
        assertNull(document.profile.personalWallpaper)
        // Export never mutates local preferences or touches non-profile keys.
        assertEquals(prefsBefore, prefs.snapshot())
        assertFalse(c.state.value.toString().contains(fixedUri))

        // Success screen closes only on OK/Back through the callback.
        var closes = 0
        val c2 = controller(settings, gateway, onClose = { closes++ })
        openPassword(c2, BackupPurpose.Export)
        typeText(c2, "a")
        tapAction(c2, PasswordAction.SwitchField)
        typeText(c2, "a")
        val rows2 = passwordKeyRows(
            (c2.state.value as BackupUiState.PasswordEntry).page,
            (c2.state.value as BackupUiState.PasswordEntry).upper,
        ).size
        focusAt(
            c2,
            rows2,
            passwordActions(BackupPurpose.Export).indexOf(PasswordAction.Submit),
        )
        val exportCommand = c2.onKey(BackupKey.Ok) as BackupCommand.Export
        c2.run(exportCommand)
        assertTrue(c2.state.value is BackupUiState.Exported)
        c2.onKey(BackupKey.Ok)
        assertEquals(1, closes)
    }

    @Test
    fun exportControllerAcceptsRealInstantNowWithFractionalNanoseconds() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        val gateway = FakeFileGateway()
        // Use a genuine Instant.now() value that carries fractional seconds.
        val realFractionalNow = generateSequence { Instant.now() }.first { it.nano != 0 }
        val c = controller(settings, gateway, now = { realFractionalNow })
        openPassword(c, BackupPurpose.Export)
        c.run(exportCommand(c, "abc"))

        val state = c.state.value
        assertTrue("Fractional Instant.now must not reject export; state=$state", state is BackupUiState.Exported)
        assertEquals(1, gateway.exportCalls)
        val exportedAt = gateway.lastExportDocument!!.exportedAt
        assertEquals(0, exportedAt.nano)
        assertEquals(realFractionalNow.truncatedTo(java.time.temporal.ChronoUnit.SECONDS), exportedAt)
    }

    @Test
    fun unavailablePackageCatalogIsDistinctFromKnownEmptyCatalogDuringPreview() = runBlocking {
        val unavailableProviders = listOf<() -> Set<String>?>(
            { null },
            { throw IllegalStateException("catalog still loading") },
        )
        for (provider in unavailableProviders) {
            val settings = Settings(FakePreferences())
            seedProfile(settings)
            val gateway = FakeFileGateway()
            val c = controller(settings, gateway, installedProvider = provider)
            val previewState = reachPreview(c, gateway, targetDocument())

            assertFalse(previewState.packageCatalogAvailable)
            assertTrue(previewState.preview.missingPackages.isEmpty())
            assertTrue(previewState.preview.missingSelectedPackages.isEmpty())
            assertTrue(previewState.preview.missingOrderPackages.isEmpty())
            val unavailableLines = BackupFailureText.previewMissingLines(previewState)
            assertTrue(unavailableLines.any { it.contains("לא ניתן היה לבדוק") })
            assertTrue(unavailableLines.any { it.contains("אינה מוצגת") })
            assertFalse(unavailableLines.any { it.contains("מותקנות במכשיר היעד") })
            assertEquals("mountains", settings.profileSnapshot().wallpaperId)
        }

        // A genuinely empty installed catalog is still known-empty, not unknown.
        val emptySettings = Settings(FakePreferences())
        seedProfile(emptySettings)
        val emptyGateway = FakeFileGateway()
        val emptyController = controller(
            emptySettings,
            emptyGateway,
            installedProvider = { emptySet() },
        )
        val knownEmpty = reachPreview(emptyController, emptyGateway, targetDocument())
        assertTrue(knownEmpty.packageCatalogAvailable)
        assertEquals(
            listOf("com.example.missing", "com.example.present"),
            knownEmpty.preview.missingPackages,
        )
        assertEquals(
            listOf("com.example.missing", "com.example.present"),
            knownEmpty.preview.missingSelectedPackages,
        )
        assertEquals(
            listOf("com.example.missing", "com.example.present"),
            knownEmpty.preview.missingOrderPackages,
        )
        val missingLines = BackupFailureText.previewMissingLines(knownEmpty)
        assertTrue(missingLines.any { it.contains("אפליקציות חסרות במכשיר היעד (2)") })
    }

    @Test
    fun cancelOrProviderFailureAfterOpenWithZeroBytesNeverClaimsNoFileWasCreated() = runBlocking {
        val settings = Settings(FakePreferences())
        seedProfile(settings)
        val gateway = FakeFileGateway()
        val c = controller(settings, gateway)

        gateway.exportHandler = { _, _, _, _ ->
            BackupExportResult.Failed(
                failure = BackupStorageFailure.CANCELLED,
                bytesWritten = 0L,
                partialWrite = true,
            )
        }
        openPassword(c, BackupPurpose.Export)
        c.run(exportCommand(c, "abc"))
        val cancelled = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, cancelled.message!!.kind)
        assertTrue(cancelled.message!!.text.contains("ריק"))
        assertTrue(cancelled.message!!.text.contains("קובץ חלק או לא מאומת"))
        assertFalse(cancelled.message!!.text.contains("לא נוצר קובץ"))

        gateway.exportHandler = { _, _, _, _ ->
            BackupExportResult.Failed(
                failure = BackupStorageFailure.EXPORT_WRITE_FAILED,
                bytesWritten = 0L,
                partialWrite = true,
            )
        }
        openPassword(c, BackupPurpose.Export)
        c.run(exportCommand(c, "abc"))
        val providerFailed = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, providerFailed.message!!.kind)
        assertTrue(providerFailed.message!!.text.contains("ריק"))
        assertTrue(providerFailed.message!!.text.contains("קובץ חלק או לא מאומת"))
        assertFalse(providerFailed.message!!.text.contains("לא נוצר קובץ"))
    }

    @Test
    fun exportWriteFailurePartialWriteAndCancellationAreReportedTruthfully() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        val gateway = FakeFileGateway()

        gateway.exportHandler = { _, _, _, _ ->
            BackupExportResult.Failed(
                failure = BackupStorageFailure.EXPORT_WRITE_FAILED,
                bytesWritten = 77,
                partialWrite = true,
            )
        }
        val c = controller(settings, gateway)
        openPassword(c, BackupPurpose.Export)
        val cmd = exportCommand(c, "abc")
        c.run(cmd)
        val failed = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, failed.message!!.kind)
        assertTrue(failed.message!!.text.contains("קובץ חלק או לא מאומת"))
        assertTrue(failed.message!!.text.contains("77"))

        gateway.exportHandler = { _, _, _, _ ->
            BackupExportResult.Failed(BackupStorageFailure.EXPORT_OPEN_FAILED)
        }
        openPassword(c, BackupPurpose.Export)
        val openFailCmd = exportCommand(c, "abc")
        c.run(openFailCmd)
        val openFailed = c.state.value as BackupUiState.Menu
        assertTrue(openFailed.message!!.text.contains("לא ניתן לפתוח את היעד"))
        assertFalse(openFailed.message!!.text.contains("חלק"))

        // Cancellation while the gateway is still running flips to cancelling,
        // waits, then reports the partial write honestly.
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.exportHandler = { _, _, _, cancellation ->
            started.complete(Unit)
            release.await()
            if (cancellation.isCancelled()) {
                BackupExportResult.Failed(
                    failure = BackupStorageFailure.CANCELLED,
                    bytesWritten = 40,
                    partialWrite = true,
                )
            } else {
                BackupExportResult.Exported(100)
            }
        }
        openPassword(c, BackupPurpose.Export)
        val cancelCmd = exportCommand(c, "abc")
        val job = launch(Dispatchers.Unconfined) { c.run(cancelCmd) }
        started.await()
        c.onKey(BackupKey.Back)
        assertEquals(
            BackupUiState.Busy(BackupBusyKind.Export, cancelling = true),
            c.state.value,
        )
        // Repeated Back while cancelling is consumed without changes.
        c.onKey(BackupKey.Back)
        release.complete(Unit)
        job.join()
        assertTrue(cancelCmd.password.all { it == '\u0000' })
        val canceledState = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, canceledState.message!!.kind)
        assertTrue(canceledState.message!!.text.contains("הייצוא בוטל"))
        assertTrue(canceledState.message!!.text.contains("קובץ חלק"))
    }

    private fun exportCommand(c: BackupFlowController, password: String): BackupCommand.Export {
        typeText(c, password)
        tapAction(c, PasswordAction.SwitchField)
        typeText(c, password)
        val state = c.state.value as BackupUiState.PasswordEntry
        val row = passwordKeyRows(state.page, state.upper).size
        val col = passwordActions(state.purpose).indexOf(PasswordAction.Submit)
        focusAt(c, row, col)
        val command = c.onKey(BackupKey.Ok)
        assertTrue(command is BackupCommand.Export)
        return command as BackupCommand.Export
    }

    private fun targetDocument(
        nickname: String = "נועה",
        wallpaperId: String = "leaf",
        motion: Boolean = true,
        selection: BackupAppSelection = BackupAppSelection.Selected(
            setOf("com.example.present", "com.example.missing")
        ),
        order: List<String> = listOf("com.example.missing", "com.example.present"),
        personalWallpaper: ByteArray? = null,
        exportedAt: Instant = fixedDate,
        versionName: String = "1.1.0",
        versionCode: Int = 2,
    ): BackupDocument = BackupDocument(
        exportedAt = exportedAt,
        sourceVersionName = versionName,
        sourceVersionCode = versionCode,
        profile = BackupProfile(
            wallpaperId = wallpaperId,
            motionEnabled = motion,
            nickname = nickname,
            selection = selection,
            order = order,
            personalWallpaper = personalWallpaper,
        ),
    )

    private suspend fun reachPreview(
        controller: BackupFlowController,
        gateway: FakeFileGateway,
        document: BackupDocument,
        password: String = "abc123",
    ): BackupUiState.Preview {
        gateway.previewHandler = { _, _, _ ->
            BackupRestoreResult.Ready(BackupRestorePreview(document))
        }
        openPassword(controller, BackupPurpose.Import)
        val cmd = typeAndSubmitImport(controller, password)
        assertTrue(cmd is BackupCommand.PreviewImport)
        controller.run(cmd)
        return (controller.state.value as? BackupUiState.Preview)
            ?: error("Expected Preview but was ${controller.state.value}")
    }

    @Test
    fun importRetriesWrongPasswordAndPreviewShowsTypedDiffWithoutSideEffects() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        prefs.seedString("recent", "com.example.present")
        prefs.seedString("pairing_token", "untouched")
        val before = prefs.snapshot()
        val gateway = FakeFileGateway()
        val c = controller(
            settings,
            gateway,
            installed = setOf("com.example.present"),
        )

        openPassword(c, BackupPurpose.Import)
        val entry = c.state.value as BackupUiState.PasswordEntry
        assertEquals(BackupPurpose.Import, entry.purpose)
        assertEquals(0, entry.passwordLength)

        gateway.previewHandler = { _, _, _ ->
            BackupRestoreResult.Rejected(BackupStorageFailure.AUTHENTICATION_FAILED)
        }
        val wrong = typeAndSubmitImport(c, "wrong")
        assertTrue(wrong is BackupCommand.PreviewImport)
        val wrongCommand = wrong as BackupCommand.PreviewImport
        assertFalse(wrongCommand.toString().contains("wrong"))
        c.run(wrongCommand)
        assertTrue(wrongCommand.password.all { it == '\u0000' })
        val retry = c.state.value as BackupUiState.PasswordEntry
        assertEquals(BackupPurpose.Import, retry.purpose)
        assertTrue(retry.message!!.text.contains("הסיסמה שגויה"))
        assertEquals(0, retry.passwordLength)
        assertEquals(0, retry.confirmationLength)
        assertEquals(fixedUri, gateway.lastPreviewUri)
        assertEquals(before, prefs.snapshot())

        // Retry preserves the already chosen file URL without reopening the picker.
        gateway.previewHandler = { _, _, _ ->
            BackupRestoreResult.Ready(
                BackupRestorePreview(
                    targetDocument(
                        exportedAt = Instant.parse("2026-12-15T08:09:10Z"),
                        versionName = "9.9.9",
                        versionCode = 99,
                    )
                )
            )
        }
        val good = typeAndSubmitImport(c, "right")
        val goodCommand = good as BackupCommand.PreviewImport
        assertEquals(fixedUri, gateway.lastPreviewUri)
        c.run(goodCommand)
        val previewState = c.state.value as BackupUiState.Preview
        assertEquals(1, previewState.decisionIndex)
        val preview = previewState.preview
        assertEquals("9.9.9", preview.sourceVersionName)
        assertEquals(99, preview.sourceVersionCode)
        assertEquals(Instant.parse("2026-12-15T08:09:10Z"), preview.exportedAt)
        assertEquals(listOf("com.example.missing"), preview.missingPackages)
        assertEquals("leaf", preview.target.wallpaperId)
        assertTrue(preview.diff.hasChanges)
        assertEquals("before preview must not write", before, prefs.snapshot())
        assertTrue(goodCommand.password.all { it == '\u0000' })
        assertFalse(previewState.toString().contains("right"))
        assertFalse(previewState.toString().contains(fixedUri))

        // Default focus is cancel: OK preserves local profile.
        assertNull(c.onKey(BackupKey.Ok))
        val cancelled = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Info, cancelled.message!!.kind)
        assertTrue(cancelled.message!!.text.contains("השחזור בוטל"))
        assertEquals(before, prefs.snapshot())
    }

    @Test
    fun confirmedApprovalReplacesOnlyProfileAtomicallyAndCallsRestored() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        prefs.seedString("recent", "com.example.present")
        prefs.seedString("pairing_token", "untouched")
        val gateway = FakeFileGateway()
        val restored = mutableListOf<ProfileSnapshot>()
        var closes = 0
        val c = controller(
            settings,
            gateway,
            installed = setOf("com.example.present"),
            onRestored = { restored += it },
            onClose = { closes++ },
        )
        val preview = reachPreview(c, gateway, targetDocument())
        assertTrue(restored.isEmpty())
        assertFalse(preview.preview.diff.selection.addedPackages.isEmpty())

        // Back also cancels and never calls restored.
        c.onKey(BackupKey.Back)
        assertTrue(c.state.value is BackupUiState.Menu)
        assertTrue(restored.isEmpty())

        val preview2 = reachPreview(c, gateway, targetDocument())
        // Right moves from the safe cancel button to approve under RTL.
        c.onKey(BackupKey.Right)
        assertEquals(0, (c.state.value as BackupUiState.Preview).decisionIndex)
        val applyCommand = c.onKey(BackupKey.Ok)
        assertTrue(applyCommand is BackupCommand.Apply)
        assertEquals(BackupUiState.Applying, c.state.value)
        // Back is ignored once atomic replacement started.
        assertNull(c.onKey(BackupKey.Back))
        assertEquals(BackupUiState.Applying, c.state.value)
        c.run(applyCommand!!)
        val restoredState = c.state.value as BackupUiState.Restored
        assertEquals(preview2.preview.target, restoredState.snapshot)
        assertEquals(1, restored.size)
        assertEquals(preview2.preview.target, restored.single())
        assertEquals("leaf", settings.profileSnapshot().wallpaperId)
        assertEquals(true, settings.profileSnapshot().motionEnabled)
        assertEquals("נועה", settings.profileSnapshot().nickname)
        assertEquals(SelectionMode.SELECTED, settings.profileSnapshot().selectionMode)
        assertEquals(
            setOf("com.example.present", "com.example.missing"),
            settings.profileSnapshot().selectedPackages,
        )
        assertEquals(listOf("com.example.missing", "com.example.present"), settings.order)
        assertEquals("com.example.present", prefs.values["recent"])
        assertEquals("untouched", prefs.values["pairing_token"])
        assertFalse(restoredState.toString().contains(fixedUri))
        c.onKey(BackupKey.Back)
        assertEquals(1, closes)
        assertTrue(c.state.value is BackupUiState.Restored)
    }

    @Test
    fun stalePreviewStorageFailureNoChangesAndUnsupportedWallpaperPreserveLocalState() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        val gateway = FakeFileGateway()
        val restored = mutableListOf<ProfileSnapshot>()
        val c = controller(
            settings,
            gateway,
            installed = setOf("com.example.present"),
            onRestored = { restored += it },
        )

        // Stale preview: local profile changes after preview, apply refuses it.
        reachPreview(c, gateway, targetDocument())
        settings.nickname = "מקומי חדש"
        c.onKey(BackupKey.Right)
        val staleCommand = c.onKey(BackupKey.Ok) as BackupCommand.Apply
        c.run(staleCommand)
        val stale = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, stale.message!!.kind)
        assertTrue(stale.message!!.text.contains("השתנה מאז התצוגה המקדימה"))
        assertEquals("מקומי חדש", settings.nickname)
        assertEquals("mountains", settings.profileSnapshot().wallpaperId)
        assertTrue(restored.isEmpty())

        // No changes preview still requires explicit approval and performs no write.
        val same = targetDocument(
            nickname = settings.profileSnapshot().nickname,
            wallpaperId = settings.profileSnapshot().wallpaperId,
            motion = settings.profileSnapshot().motionEnabled,
            selection = BackupAppSelection.All,
            order = settings.profileSnapshot().order,
        )
        reachPreview(c, gateway, same)
        c.onKey(BackupKey.Right)
        val noChangeCommand = c.onKey(BackupKey.Ok) as BackupCommand.Apply
        c.run(noChangeCommand)
        val noChanges = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Info, noChanges.message!!.kind)
        assertTrue(noChanges.message!!.text.contains("לא נמצאו שינויים"))
        assertTrue(restored.isEmpty())

        // Storage failure during apply leaves previous profile intact.
        reachPreview(c, gateway, targetDocument())
        prefs.failNextCommit = true
        c.onKey(BackupKey.Right)
        val failApply = c.onKey(BackupKey.Ok) as BackupCommand.Apply
        c.run(failApply)
        val storageFailed = c.state.value as BackupUiState.Menu
        assertTrue(storageFailed.message!!.text.contains("המצב הקודם נשמר"))
        assertEquals("מקומי חדש", settings.nickname)
        assertTrue(restored.isEmpty())

        // Personal wallpaper backup is rejected honestly and its byte buffer wiped.
        val wallpaper = byteArrayOf(1, 2, 3, 4, 5)
        val wallpaperDocument = targetDocument(personalWallpaper = wallpaper)
        gateway.previewHandler = { _, _, _ ->
            BackupRestoreResult.Ready(BackupRestorePreview(wallpaperDocument))
        }
        openPassword(c, BackupPurpose.Import)
        val wallpaperCmd = typeAndSubmitImport(c, "abc")
        c.run(wallpaperCmd)
        val rejected = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Error, rejected.message!!.kind)
        assertTrue(rejected.message!!.text.contains("רקע אישי"))
        assertTrue(rejected.message!!.text.contains("אינו נתמך"))
        assertTrue(wallpaper.all { it == 0.toByte() })
        assertEquals("מקומי חדש", settings.nickname)
        assertTrue(restored.isEmpty())

        // Corrupt / unsupported storage errors never modify profile.
        gateway.previewHandler = { _, _, _ ->
            BackupRestoreResult.Rejected(BackupStorageFailure.UNSUPPORTED_BACKUP_VERSION)
        }
        openPassword(c, BackupPurpose.Import)
        val corruptCmd = typeAndSubmitImport(c, "abc")
        c.run(corruptCmd)
        val corrupt = c.state.value as BackupUiState.Menu
        assertTrue(corrupt.message!!.text.contains("גרסת המעטפת"))
        assertEquals("מקומי חדש", settings.nickname)
    }

    @Test
    fun cancellationDuringPreviewAndEditBufferWipeOnCancel() = runBlocking {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        seedProfile(settings)
        val gateway = FakeFileGateway()
        val c = controller(settings, gateway)

        // Type a secret, cancel, reopen: old edit buffer must be empty.
        openPassword(c, BackupPurpose.Export)
        typeText(c, "abc")
        assertEquals(3, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
        c.onKey(BackupKey.Back)
        val cancelled = c.state.value as BackupUiState.Menu
        assertEquals(BackupMessageKind.Info, cancelled.message!!.kind)
        openPassword(c, BackupPurpose.Export)
        val fresh = c.state.value as BackupUiState.PasswordEntry
        assertEquals(0, fresh.passwordLength)
        assertEquals(0, fresh.confirmationLength)
        val row = passwordKeyRows(fresh.page, fresh.upper).size
        val col = passwordActions(fresh.purpose).indexOf(PasswordAction.Submit)
        focusAt(c, row, col)
        assertNull(c.onKey(BackupKey.Ok))
        val emptyError = c.state.value as BackupUiState.PasswordEntry
        assertTrue(emptyError.message!!.text.contains("יש להזין סיסמה"))
        c.onKey(BackupKey.Back)

        // Cancel while preview IO is in flight preserves state and wipes snapshot.
        openPassword(c, BackupPurpose.Import)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        gateway.previewHandler = { _, _, cancellation ->
            started.complete(Unit)
            release.await()
            if (cancellation.isCancelled()) {
                BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED)
            } else {
                BackupRestoreResult.Ready(BackupRestorePreview(targetDocument()))
            }
        }
        val cmd = typeAndSubmitImport(c, "abc") as BackupCommand.PreviewImport
        val job = launch(Dispatchers.Unconfined) { c.run(cmd) }
        started.await()
        c.onKey(BackupKey.Back)
        assertEquals(
            BackupUiState.Busy(BackupBusyKind.PreviewImport, cancelling = true),
            c.state.value,
        )
        release.complete(Unit)
        job.join()
        assertTrue(cmd.password.all { it == '\u0000' })
        val stateAfterCancel = c.state.value as BackupUiState.Menu
        assertTrue(stateAfterCancel.message!!.text.contains("השחזור בוטל"))
        assertEquals(SelectionMode.ALL, settings.profileSnapshot().selectionMode)
    }

    @Test
    fun passwordKeyboardSupportsHebrewSymbolsShiftBackspaceClearAndPageClamp() {
        val prefs = FakePreferences()
        val settings = Settings(prefs)
        val gateway = FakeFileGateway()
        val c = controller(settings, gateway)
        openPassword(c, BackupPurpose.Import)

        // Cycle page: Letters -> Symbols -> Hebrew -> Letters.
        assertEquals(PasswordKeyPage.Letters, (c.state.value as BackupUiState.PasswordEntry).page)
        tapAction(c, PasswordAction.Page)
        assertEquals(PasswordKeyPage.Symbols, (c.state.value as BackupUiState.PasswordEntry).page)
        tapAction(c, PasswordAction.Page)
        assertEquals(PasswordKeyPage.Hebrew, (c.state.value as BackupUiState.PasswordEntry).page)
        typeText(c, "אב")
        val hebrewState = c.state.value as BackupUiState.PasswordEntry
        assertEquals(2, hebrewState.passwordLength)
        assertEquals(4, SecretChars().apply { append('א'); append('ב') }.utf8Bytes)
        tapAction(c, PasswordAction.Page)
        assertEquals(PasswordKeyPage.Letters, (c.state.value as BackupUiState.PasswordEntry).page)

        // Shift produces uppercase and Clear wipes the active field.
        tapAction(c, PasswordAction.Shift)
        assertTrue((c.state.value as BackupUiState.PasswordEntry).upper)
        // Character coordinates change case labels; type 'A' on upper page is not needed:
        focusAt(c, 0, 0)
        c.onKey(BackupKey.Ok) // appends 'A'
        tapAction(c, PasswordAction.Clear)
        assertEquals(0, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
        tapAction(c, PasswordAction.Shift)
        typeText(c, "xy")
        assertEquals(2, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
        tapAction(c, PasswordAction.Backspace)
        assertEquals(1, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
    }

    @Test
    fun commandAndStateStringsNeverExposePasswordsOrUri() {
        val c = BackupFlowController(
            settings = Settings(FakePreferences()),
            storage = FakeFileGateway(),
            installedPackages = { emptySet() },
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            now = { fixedDate },
            ioDispatcher = Dispatchers.Unconfined,
        )
        openPassword(c, BackupPurpose.Export)
        typeText(c, "topsecret")
        assertEquals("topsecret".length, (c.state.value as BackupUiState.PasswordEntry).passwordLength)
        assertFalse(c.state.value.toString().contains("topsecret"))
        typeText(c, "more")
        assertFalse(c.state.value.toString().contains("topsecret"))
        assertFalse(c.state.value.toString().contains(fixedUri))
        val secret = SecretChars().apply { "topsecret".forEach { append(it) } }
        assertEquals("SecretChars(redacted)", secret.toString())
        assertTrue(secret.rawForTest().copyOf(9).contentEquals("topsecret".toCharArray()))
    }
}
