package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.BuildConfig
import io.github.davidrotner.masach.backup.profile.ProfileBackupAdapter
import io.github.davidrotner.masach.backup.profile.ProfileExportResult
import io.github.davidrotner.masach.backup.profile.ProfileImportApplyResult
import io.github.davidrotner.masach.backup.profile.ProfilePreviewResult
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.SystemMetrics
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.data.profile.ProfileImportResult
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.ui.BACKUP_CARD_INDEX
import io.github.davidrotner.masach.ui.PAIRING_CARD_INDEX
import io.github.davidrotner.masach.ui.ControlCardCount
import io.github.davidrotner.masach.ui.ControlColumns
import io.github.davidrotner.masach.ui.HomeInputMode
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.OkDownDecision
import io.github.davidrotner.masach.ui.OkLongPressState
import io.github.davidrotner.masach.ui.OkPressTarget
import io.github.davidrotner.masach.ui.OkUpDecision
import io.github.davidrotner.masach.ui.Zone
import io.github.davidrotner.masach.ui.backupReturnFocus
import io.github.davidrotner.masach.ui.homeControlCards
import io.github.davidrotner.masach.ui.homeShouldHandleInput
import io.github.davidrotner.masach.ui.launcherInstalledPackages
import io.github.davidrotner.masach.ui.moveGridIndex
import io.github.davidrotner.masach.ui.onOkDown
import io.github.davidrotner.masach.ui.onOkTimer
import io.github.davidrotner.masach.ui.onOkUp
import io.github.davidrotner.masach.ui.restoredProfileHomeState
import java.io.File
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupHomeIntegrationTest {

    private class IntegrationPrefs : ProfilePreferences {
        val values = LinkedHashMap<String, Any>()
        var writeCount = 0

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
                writeCount++
                updates.forEach { (key, value) ->
                    if (value == null) values.remove(key) else values[key] = value
                }
                return true
            }

            override fun apply() {
                commit()
            }
        }
    }

    private fun app(packageName: String) = AppEntry(
        packageName = packageName,
        activityName = "$packageName.MainActivity",
        label = packageName.substringAfterLast('.'),
        glyph = "generic",
    )

    private fun exportedDocument(
        settings: Settings,
        exportedAt: Instant = Instant.parse("2026-12-16T12:34:56Z"),
    ) = (ProfileBackupAdapter.exportDocument(
        settings = settings,
        sourceVersionName = BuildConfig.VERSION_NAME,
        sourceVersionCode = BuildConfig.VERSION_CODE,
        exportedAt = exportedAt,
    ) as ProfileExportResult.Success).value

    @Test
    fun controlCentreAddsBackupCardWithoutMovingExistingCards() {
        val snapshot = SystemMetrics.Snapshot(
            usedMemMb = 1024,
            totalMemMb = 4096,
            freeStorageGb = 12.5f,
            totalStorageGb = 32f,
            temperatureC = 41f,
        )
        val cards = homeControlCards(snapshot, motionEnabled = false, appCount = 7, nickname = "דנה")

        assertEquals(ControlCardCount, cards.size)
        assertEquals(PAIRING_CARD_INDEX, cards.lastIndex)
        assertEquals(
            listOf(
                "מסך הבית",
                "זיכרון",
                "אחסון",
                "טמפרטורה",
                "תנועת רקע",
                "בדיקת שלט",
                "רקע",
                "כינוי לברכה",
                "אודות",
                "גיבוי ושחזור",
                "צימוד וחיבור",
            ),
            cards.map { it.label },
        )
        assertEquals("פתח", cards[BACKUP_CARD_INDEX].action)
        assertTrue(cards[BACKUP_CARD_INDEX].detail.contains("מוצפן"))
        assertEquals(
            BACKUP_CARD_INDEX,
            moveGridIndex(4, ControlCardCount, ControlColumns, NavDirection.Down),
        )
        assertEquals(
            4,
            moveGridIndex(BACKUP_CARD_INDEX, ControlCardCount, ControlColumns, NavDirection.Up),
        )
        assertEquals(
            BACKUP_CARD_INDEX,
            moveGridIndex(8, ControlCardCount, ControlColumns, NavDirection.Left),
        )
        assertEquals(
            8,
            moveGridIndex(BACKUP_CARD_INDEX, ControlCardCount, ControlColumns, NavDirection.Right),
        )
    }

    @Test
    fun backupHostBlocksParentKeysFocusAndBackTimersAndRestoresPreviousFocus() {
        assertFalse(homeShouldHandleInput(backupOpen = true))
        assertTrue(homeShouldHandleInput(backupOpen = false))

        val backupTarget = OkPressTarget(HomeInputMode.Backup, Zone.Dock, 0, reordering = false)
        val (down, decision) = OkLongPressState().onOkDown(1_000L, 0, false, backupTarget)
        assertEquals(OkDownDecision.Schedule, decision)
        val timer = down.onOkTimer(down.serial, backupTarget)
        assertFalse(timer.fire)
        assertFalse(timer.state.held)
        assertEquals(OkUpDecision.Consume, timer.state.onOkUp(1_600L, backupTarget).second)

        val focus = backupReturnFocus(BACKUP_CARD_INDEX)
        assertTrue(focus.panelOpen)
        assertEquals(BACKUP_CARD_INDEX, focus.panelIndex)
        assertEquals(ControlCardCount - 1, backupReturnFocus(99).panelIndex)
    }

    @Test
    fun restoredProfileStateRefreshesEveryFieldIncludingEmptySelection() {
        val baseCatalog = listOf(app("com.a"), app("com.b"), app("com.c"))
        val oldOrdered = listOf(app("com.b"), app("com.a"), app("com.c"))
        val snapshot = ProfileSnapshot(
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = emptySet(),
            order = listOf("com.c", "com.a"),
            nickname = "דנה",
        )

        val state = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = baseCatalog,
            currentCatalog = oldOrdered,
            currentPackage = "com.b",
        )

        assertEquals(Wallpapers.all.indexOfFirst { it.id == "city" }, state.wallpaperIndex)
        assertTrue(state.motionEnabled)
        assertEquals("דנה", state.nickname)
        assertEquals(emptySet<String>(), state.visibleSelection)
        assertEquals(listOf("com.c", "com.a", "com.b"), state.catalog.map { it.packageName })
        assertTrue(state.apps.isEmpty())
        assertEquals(0, state.dockIndex)
    }

    @Test
    fun restoredProfileStateRestoresAllEmptyOrderAndFocus() {
        val baseCatalog = listOf(app("com.c"), app("com.a"), app("com.b"))
        val oldOrdered = listOf(app("com.a"), app("com.b"), app("com.c"))
        val snapshot = ProfileSnapshot(
            wallpaperId = "horizon",
            motionEnabled = false,
            selectionMode = SelectionMode.ALL,
            selectedPackages = emptySet(),
            order = emptyList(),
            nickname = "",
        )

        val state = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = baseCatalog,
            currentCatalog = oldOrdered,
            currentPackage = "com.b",
        )

        assertEquals(0, state.wallpaperIndex)
        assertFalse(state.motionEnabled)
        assertEquals("", state.nickname)
        assertNull(state.visibleSelection)
        assertEquals(baseCatalog.map { it.packageName }, state.catalog.map { it.packageName })
        assertEquals(baseCatalog, state.apps)
        assertEquals(2, state.dockIndex)
    }

    @Test
    fun restoredProfileStateAppliesSelectedPackagesAndOrderImmediately() {
        val baseCatalog = listOf(app("com.a"), app("com.b"), app("com.c"))
        val snapshot = ProfileSnapshot(
            wallpaperId = "jellyfish",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.b", "com.removed"),
            order = listOf("com.b", "com.a"),
            nickname = "נועה",
        )

        val state = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = baseCatalog,
            currentCatalog = emptyList(),
            currentPackage = "com.b",
        )

        assertEquals(Wallpapers.all.indexOfFirst { it.id == "jellyfish" }, state.wallpaperIndex)
        assertEquals(setOf("com.b", "com.removed"), state.visibleSelection)
        assertEquals(listOf("com.b", "com.a", "com.c"), state.catalog.map { it.packageName })
        assertEquals(listOf("com.b"), state.apps.map { it.packageName })
        assertEquals(0, state.dockIndex)
    }

    @Test
    fun installedCatalogIncludesHiddenAppsForMissingPackagePreview() {
        val source = Settings(IntegrationPrefs())
        val desired = ProfileSnapshot(
            wallpaperId = "city",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.visible", "com.hidden", "com.missing"),
            order = listOf("com.hidden", "com.visible", "com.missing"),
            nickname = "דנה",
        )
        assertEquals(ProfileImportResult.Success, source.importProfile(desired))
        val document = exportedDocument(source)

        val catalog = listOf(app("com.visible"), app("com.hidden"), app("com.new"))
        val installed = launcherInstalledPackages(catalog)
        assertTrue("com.hidden" in installed)
        assertTrue("com.new" in installed)

        val previewResult = ProfileBackupAdapter.previewDocument(
            document = document,
            settings = Settings(IntegrationPrefs()),
            installedPackages = installed,
        )
        val preview = (previewResult as ProfilePreviewResult.Ready).preview
        assertEquals(listOf("com.missing"), preview.missingPackages)
        assertEquals(listOf("com.missing"), preview.missingSelectedPackages)
        assertEquals(listOf("com.missing"), preview.missingOrderPackages)
        assertEquals(BuildConfig.VERSION_NAME, preview.sourceVersionName)
        assertEquals(BuildConfig.VERSION_CODE, preview.sourceVersionCode)
    }

    @Test
    fun applyingSnapshotPreservesRecentAndHomeRefreshDoesNotRewritePreferences() {
        val targetPrefs = IntegrationPrefs()
        val target = Settings(targetPrefs)
        assertEquals(
            ProfileImportResult.Success,
            target.importProfile(
                ProfileSnapshot(
                    wallpaperId = "mountains",
                    motionEnabled = false,
                    selectionMode = SelectionMode.ALL,
                    order = emptyList(),
                    nickname = "",
                )
            ),
        )
        target.recent = listOf("com.recent")
        targetPrefs.values["unrelated_preference"] = "keep"

        val source = Settings(IntegrationPrefs())
        val desired = ProfileSnapshot(
            wallpaperId = "jellyfish",
            motionEnabled = true,
            selectionMode = SelectionMode.SELECTED,
            selectedPackages = setOf("com.b"),
            order = listOf("com.b", "com.a"),
            nickname = "נועה",
        )
        assertEquals(ProfileImportResult.Success, source.importProfile(desired))
        val catalog = listOf(app("com.a"), app("com.b"))
        val previewResult = ProfileBackupAdapter.previewDocument(
            document = exportedDocument(source),
            settings = target,
            installedPackages = launcherInstalledPackages(catalog),
        ) as ProfilePreviewResult.Ready
        val preview = previewResult.preview

        assertEquals(
            ProfileImportApplyResult.Applied(desired),
            ProfileBackupAdapter.applyImport(preview, target),
        )
        val writesAfterApply = targetPrefs.writeCount
        val rawAfterApply = targetPrefs.getString("profile", null)

        val restored = restoredProfileHomeState(
            snapshot = desired,
            baseCatalog = catalog,
            currentCatalog = catalog,
            currentPackage = "com.b",
        )

        assertEquals(Wallpapers.all.indexOfFirst { it.id == "jellyfish" }, restored.wallpaperIndex)
        assertTrue(restored.motionEnabled)
        assertEquals("נועה", restored.nickname)
        assertEquals(setOf("com.b"), restored.visibleSelection)
        assertEquals(listOf("com.b", "com.a"), restored.catalog.map { it.packageName })
        assertEquals(listOf("com.b"), restored.apps.map { it.packageName })
        assertEquals(0, restored.dockIndex)

        assertEquals(desired, target.profileSnapshot())
        assertEquals(listOf("com.recent"), target.recent)
        assertEquals("keep", targetPrefs.values["unrelated_preference"])
        assertEquals(rawAfterApply, targetPrefs.getString("profile", null))
        assertEquals(writesAfterApply, targetPrefs.writeCount)
    }

    @Test
    fun homeHostWiresRemembersHostAndKeepsPersonalWallpaperExplicit() {
        val home = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt"
        ).readText()
        assertTrue(home.contains("val backupStorage = remember(context) { BackupStorage.forAndroid(context) }"))
        assertTrue(home.contains("storage = backupStorage"))
        assertTrue(home.contains("sourceVersionName = BuildConfig.VERSION_NAME"))
        assertTrue(home.contains("sourceVersionCode = BuildConfig.VERSION_CODE"))
        assertTrue(home.contains("backupInstalledPackages(loadState, installedCatalogPackages)"))
        assertTrue(home.contains("if (!homeShouldHandleInput(backupOpen)) return@onPreviewKeyEvent false"))
        assertTrue(home.contains("if (homeShouldHandleInput(backupOpen))"))
        assertTrue(home.contains("LaunchedEffect(backupOpen)"))
        assertTrue(home.contains("panelIndex = target.panelIndex"))
        assertTrue(home.contains("focusRequester.requestFocus()"))
        assertTrue(home.contains("onRestored = { snapshot -> applyRestoredProfile(snapshot) }"))

        val backupScreen = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/backup/BackupScreen.kt"
        ).readText()
        assertTrue(backupScreen.contains("רקע אישי"))
        assertTrue(backupScreen.contains("כבוי כברירת מחדל"))
        assertTrue(backupScreen.contains("↑ ↓"))
    }

    private fun resolveProjectFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }
}
