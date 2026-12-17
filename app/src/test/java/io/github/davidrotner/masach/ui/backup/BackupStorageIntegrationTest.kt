package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.storage.BackupPickerLaunchResult
import io.github.davidrotner.masach.backup.storage.BackupPickerOutcome
import io.github.davidrotner.masach.backup.storage.BackupStorage
import io.github.davidrotner.masach.backup.storage.FailingInputStream
import io.github.davidrotner.masach.backup.storage.FakeGateway
import io.github.davidrotner.masach.backup.storage.FakeReadHandle
import io.github.davidrotner.masach.backup.storage.FakeWriteHandle
import io.github.davidrotner.masach.backup.storage.MemoryOutputStream
import io.github.davidrotner.masach.data.Settings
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wires the screen controller through the real storage agent's
 * [BackupStorage] and codec using an in-memory SAF gateway (no devices,
 * ContentResolver, network or external files).
 */
class BackupStorageIntegrationTest {
    private val uri = "content://com.example.documents/document/backup-1"

    private class Prefs : ProfilePreferences {
        val values = LinkedHashMap<String, Any>()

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
                updates.forEach { (k, v) -> if (v == null) values.remove(k) else values[k] = v }
                return true
            }
            override fun apply() {
                commit()
            }
        }
    }

    private fun moveTo(controller: BackupFlowController, row: Int, col: Int) {
        var guard = 0
        while (guard++ < 200) {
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
            if (focus.row < row) {
                val next = moveGridFocus(grid, rows, NavDirection.Down, rtl = false)
                controller.onKey(BackupKey.Down)
                if (next == grid) controller.onKey(BackupKey.Right)
            } else if (focus.row > row) {
                controller.onKey(BackupKey.Up)
            } else if (focus.col < col) {
                controller.onKey(BackupKey.Right)
            } else {
                controller.onKey(BackupKey.Left)
            }
        }
        error("Could not reach key $row,$col")
    }

    private fun type(controller: BackupFlowController, text: String) {
        val initial = controller.state.value as BackupUiState.PasswordEntry
        if (initial.focus is PasswordFocus.Field) controller.onKey(BackupKey.Down)
        for (ch in text) {
            val state = controller.state.value as BackupUiState.PasswordEntry
            val rows = passwordKeyRows(state.page, state.upper)
            val row = rows.indexOfFirst { it.contains(ch.toString()) }
            check(row >= 0) { "No key for $ch" }
            val col = rows[row].indexOf(ch.toString())
            moveTo(controller, row, col)
            controller.onKey(BackupKey.Ok)
        }
    }

    private fun submit(controller: BackupFlowController): BackupCommand? {
        val state = controller.state.value as BackupUiState.PasswordEntry
        val row = passwordKeyRows(state.page, state.upper).size
        val col = passwordActions(state.purpose).indexOf(PasswordAction.Submit)
        moveTo(controller, row, col)
        return controller.onKey(BackupKey.Ok)
    }

    @Test
    fun encryptedRoundTripThroughControllerAndRealStorageRestoresOnAnotherTarget() = runBlocking {
        val source = Settings(Prefs())
        assertEquals(
            ProfileImportResult.Success,
            source.importProfile(
                ProfileSnapshot(
                    wallpaperId = "city",
                    motionEnabled = true,
                    selectionMode = SelectionMode.SELECTED,
                    selectedPackages = setOf("com.example.present", "com.example.missing"),
                    order = listOf("com.example.missing", "com.example.present"),
                    nickname = "דנה",
                )
            ),
        )
        source.recent = listOf("com.example.present")
        val fixedDate = Instant.parse("2026-12-16T12:34:56Z")
        val safGateway = FakeGateway()
        val written = mutableListOf<Byte>()
        val output = MemoryOutputStream()
        safGateway.writeHandler = {
            FakeWriteHandle(output).also {
                output.onWrite = { bytes, offset, count ->
                    written += bytes.copyOfRange(offset, offset + count).toList()
                }
            }
        }
        val storage = BackupStorage.forTesting(
            gateway = safGateway,
            ioDispatcher = Dispatchers.Unconfined,
        )

        fun controllerFor(settings: Settings): BackupFlowController = BackupFlowController(
            settings = settings,
            storage = StorageBackupFileGateway(storage),
            installedPackages = { setOf("com.example.present") },
            sourceVersionName = "1.1.0",
            sourceVersionCode = 2,
            now = { fixedDate },
            ioDispatcher = Dispatchers.Unconfined,
        )

        val exporter = controllerFor(source)
        exporter.onKey(BackupKey.Ok)
        exporter.onPickerLaunchResult(BackupPurpose.Export, BackupPickerLaunchResult.Launched)
        exporter.onPickerResult(BackupPurpose.Export, BackupPickerOutcome.Selected(uri))
        type(exporter, "abc")
        assertTrue(passwordActions(BackupPurpose.Export).contains(PasswordAction.SwitchField))
        val entry = exporter.state.value as BackupUiState.PasswordEntry
        moveTo(
            exporter,
            passwordKeyRows(entry.page, entry.upper).size,
            passwordActions(entry.purpose).indexOf(PasswordAction.SwitchField),
        )
        exporter.onKey(BackupKey.Ok)
        type(exporter, "abc")
        val exportCommand = submit(exporter)
        assertTrue(exportCommand is BackupCommand.Export)
        exporter.run(exportCommand!!)
        val exportedState = exporter.state.value as BackupUiState.Exported
        val ciphertext = written.toByteArray()
        assertEquals(ciphertext.size, exportedState.bytesWritten)
        assertTrue(ciphertext.size > 49)
        assertEquals("MSCHBAK\u0000", String(ciphertext.copyOfRange(0, 8), Charsets.US_ASCII))
        assertFalse(ciphertext.containsSubarray("com.example.missing".toByteArray()))
        assertFalse(ciphertext.containsSubarray("דנה".toByteArray(Charsets.UTF_8)))

        val target = Settings(Prefs())
        assertTrue(target.profileSnapshot().wallpaperId == "mountains")
        safGateway.readHandler = {
            FakeReadHandle(
                declaredSize = ciphertext.size.toLong(),
                mimeType = "application/octet-stream",
                input = FailingInputStream(ciphertext),
            )
        }
        val importer = controllerFor(target)
        fun openImport() {
            val menu = importer.state.value as? BackupUiState.Menu ?: return
            if (menu.selectedAction == 0) importer.onKey(BackupKey.Left)
            importer.onKey(BackupKey.Ok)
            importer.onPickerLaunchResult(BackupPurpose.Import, BackupPickerLaunchResult.Launched)
            importer.onPickerResult(BackupPurpose.Import, BackupPickerOutcome.Selected(uri))
        }

        openImport()
        type(importer, "zzz")
        val wrong = submit(importer)
        assertTrue(wrong is BackupCommand.PreviewImport)
        val wrongCommand = wrong as BackupCommand.PreviewImport
        importer.run(wrongCommand)
        val retry = importer.state.value as BackupUiState.PasswordEntry
        assertTrue(retry.message!!.text.contains("הסיסמה שגויה"))
        assertEquals("mountains", target.profileSnapshot().wallpaperId)
        assertTrue(wrongCommand.password.all { it == '\u0000' })

        type(importer, "abc")
        val right = submit(importer)
        assertTrue(right is BackupCommand.PreviewImport)
        importer.run(right!!)
        val preview = importer.state.value as BackupUiState.Preview
        assertEquals("1.1.0", preview.preview.sourceVersionName)
        assertEquals(2, preview.preview.sourceVersionCode)
        assertEquals(fixedDate, preview.preview.exportedAt)
        assertEquals(listOf("com.example.missing"), preview.preview.missingPackages)
        assertEquals("mountains", target.profileSnapshot().wallpaperId)

        importer.onKey(BackupKey.Right)
        val apply = importer.onKey(BackupKey.Ok)
        assertTrue(apply is BackupCommand.Apply)
        importer.run(apply!!)
        assertTrue(importer.state.value is BackupUiState.Restored)
        assertEquals(source.profileSnapshot(), target.profileSnapshot())
        assertTrue(target.recent.isEmpty())
    }

    private fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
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
}
