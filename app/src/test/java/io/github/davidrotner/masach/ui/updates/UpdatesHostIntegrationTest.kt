package io.github.davidrotner.masach.ui.updates

import io.github.davidrotner.masach.ui.ABOUT_UPDATES_SUBTITLE
import io.github.davidrotner.masach.ui.AboutEntry
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.backupInstalledPackages
import io.github.davidrotner.masach.ui.dpadScrollTarget
import io.github.davidrotner.masach.ui.homeShouldHandleInput
import io.github.davidrotner.masach.ui.moveAboutEntryFocus
import io.github.davidrotner.masach.ui.AppsLoadState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesHostIntegrationTest {
    private fun resolveProjectFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    @Test
    fun inputGateDropsStaleRepeatsLongPressAndHeldOkUntilRelease() {
        val gate = UpdatesInputGate()
        assertNull(gate.onKeyDown(UpdatesKey.Ok, 0, false))
        gate.markReady()
        assertEquals(UpdatesKey.Down, gate.onKeyDown(UpdatesKey.Down, 0, false))
        assertNull(gate.onKeyDown(UpdatesKey.Down, 1, false))
        assertNull(gate.onKeyDown(UpdatesKey.Down, 0, true))
        assertNull(gate.onKeyDown(null, 0, false))

        assertEquals(UpdatesKey.Ok, gate.onKeyDown(UpdatesKey.Ok, 0, false))
        // Held/stale OK cannot fire a second action until release.
        assertNull(gate.onKeyDown(UpdatesKey.Ok, 0, false))
        gate.onKeyUp(UpdatesKey.Ok)
        assertEquals(UpdatesKey.Ok, gate.onKeyDown(UpdatesKey.Ok, 0, false))

        gate.suspend()
        gate.onKeyUp(UpdatesKey.Ok)
        assertNull(gate.onKeyDown(UpdatesKey.Ok, 0, false))
        gate.markReady()
        assertEquals(UpdatesKey.Back, gate.onKeyDown(UpdatesKey.Back, 0, false))
    }

    @Test
    fun dPadScrollTargetClampsToBoundsAndHandlesZeroHeight() {
        assertEquals(0, dpadScrollTarget(0, 0, 120, 1))
        assertEquals(0, dpadScrollTarget(50, -1, 120, -1))
        assertEquals(0, dpadScrollTarget(0, 500, 120, -1))
        assertEquals(120, dpadScrollTarget(0, 500, 120, 1))
        assertEquals(240, dpadScrollTarget(120, 500, 120, 1))
        assertEquals(120, dpadScrollTarget(240, 500, 120, -1))
        assertEquals(500, dpadScrollTarget(480, 500, 120, 1))
        assertEquals(500, dpadScrollTarget(900, 500, 120, 1))
        assertEquals(380, dpadScrollTarget(500, 500, 120, -1))
        assertEquals(240, dpadScrollTarget(240, 500, 0, 1))
    }

    @Test
    fun aboutEntryOffersCreditsAndUpdatesWithRtlFocusAndUpdatesReturnTarget() {
        // RTL row: Credits is right (index 0), Updates is left (index 1).
        assertEquals(AboutEntry.Updates, moveAboutEntryFocus(AboutEntry.Credits, NavDirection.Left))
        assertEquals(AboutEntry.Credits, moveAboutEntryFocus(AboutEntry.Credits, NavDirection.Right))
        assertEquals(AboutEntry.Updates, moveAboutEntryFocus(AboutEntry.Updates, NavDirection.Left))
        assertEquals(AboutEntry.Credits, moveAboutEntryFocus(AboutEntry.Updates, NavDirection.Right))
        assertEquals(AboutEntry.Credits, moveAboutEntryFocus(AboutEntry.Credits, NavDirection.Up))
        assertTrue(ABOUT_UPDATES_SUBTITLE.contains("GitHub"))
    }

    @Test
    fun homeGatesParentKeysWhileUpdatesIsOpenAndReturnsFocusToAboutUpdatesEntry() {
        val home = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt",
        ).readText()
        assertTrue(home.contains("if (!homeShouldHandleInput(backupOpen)) return@onPreviewKeyEvent false"))
        assertTrue(home.contains("if (overlay == Overlay.Updates) return@onPreviewKeyEvent false"))
        assertTrue(home.contains("Overlay.Updates -> UpdatesProcessHostScreen(onClose = { closeUpdates() })"))
        assertTrue(home.contains("aboutEntry = AboutEntry.Updates"))
        assertTrue(home.contains("if (overlay != Overlay.Updates)"))
        assertTrue(home.contains("BackupScreen("))
        assertTrue(home.contains("BACKUP_CARD_INDEX = 9"))
        assertTrue(home.contains("backupInstalledPackages(loadState, installedCatalogPackages)"))
        val catalog = setOf("com.example.tv", "io.github.davidrotner.masach")
        assertEquals(catalog, backupInstalledPackages(AppsLoadState.Loaded, catalog))
        assertNull(backupInstalledPackages(AppsLoadState.Loading, catalog))
        assertNull(backupInstalledPackages(AppsLoadState.Error, catalog))
        assertFalse(homeShouldHandleInput(backupOpen = false, updatesOpen = true))
        assertFalse(homeShouldHandleInput(backupOpen = true, updatesOpen = false))
        assertTrue(homeShouldHandleInput(backupOpen = false, updatesOpen = false))
    }

    @Test
    fun aboutScreenWiresCreditsAndUpdatesWithoutLosingCredits() {
        val about = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/InfoScreens.kt",
        ).readText()
        assertTrue(about.contains("enum class AboutEntry"))
        assertTrue(about.contains("Credits(\"קרדיטים ורישיונות\")"))
        assertTrue(about.contains("Updates(\"עדכונים\")"))
        assertTrue(about.contains("moveAboutEntryFocus"))
        assertTrue(about.contains("AboutEntry.Credits"))
        assertTrue(about.contains("AboutEntry.Updates"))
        assertTrue(about.contains("CREDITS_TABS"))
        assertTrue(about.contains("CREDITS_TABS = listOf(\"מאגר GitHub\", \"הודעות גופנים\", \"SIL OFL 1.1\")"))
    }

    @Test
    fun runtimeProviderUsesCurrentAndroidUpdateEngineApiAndUnavailableFallback() {
        val runtime = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/updates/UpdatesRuntime.kt",
        ).readText()
        assertTrue(runtime.contains("AndroidUpdateEngine.installBackgroundRuntime"))
        assertTrue(runtime.contains("AndroidUpdateEngine.localInstallApproval(activity)"))
        assertTrue(runtime.contains("AndroidUpdateEngine.onForegroundLost()"))
        assertTrue(runtime.contains("CoordinatorUpdatesBackend(coordinator)"))
        assertTrue(runtime.contains("UpdatesPresentationAdapter("))
        assertTrue(runtime.contains("onLeaveForeground"))
        assertTrue(runtime.contains("runtimeAvailable = false"))
        assertTrue(runtime.contains("RUNTIME_UNAVAILABLE"))
        assertTrue(runtime.contains("Application.onCreate"))
        assertTrue(runtime.contains("UpdatesProcessRegistry"))
        assertTrue(runtime.contains("MasachApplication"))
        assertTrue(runtime.contains("app.updateEngine"))

        val binding = unavailableUpdatesBinding {
            UpdatesPermissions(deviceApi = 28, internetGranted = false)
        }
        val snapshot = binding.port.currentSnapshot()
        assertFalse(snapshot.runtimeAvailable)
        assertTrue(snapshot.initialized)
        assertFalse(snapshot.permissions.internetGranted)
        assertEquals(28, snapshot.permissions.deviceApi)
        binding.onLeaveForeground()
        assertTrue(
            binding.port.dispatch(UpdatesPortCommand.DownloadUpdate)
                is UpdatesCommandOutcome.Rejected,
        )
    }

    @Test
    fun screenWiresPermissionsLifecycleFocusAndExplicitLocalApprovalArming() {
        val screen = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/updates/UpdatesScreen.kt",
        ).readText()
        val binding = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/updates/UpdatesBinding.kt",
        ).readText()
        assertTrue(screen.contains("LifecycleEventObserver"))
        assertTrue(screen.contains("Lifecycle.Event.ON_RESUME"))
        assertTrue(screen.contains("Lifecycle.Event.ON_STOP"))
        assertTrue(screen.contains("leaveForeground()"))
        assertTrue(screen.contains("port.refresh()"))
        assertTrue(screen.contains("focusRequester.requestFocus()"))
        assertTrue(screen.contains("armLocalInstallConfirmation(target)"))
        assertTrue(screen.contains("exactInstallTarget()"))
        assertTrue(screen.contains("invalidateLocalInstallConfirmation()"))
        assertTrue(screen.contains("UpdatesPortCommand.ApproveLocalInstall"))
        assertTrue(screen.contains("gate.onKeyDown("))
        assertTrue(screen.contains("notesScroll"))
        assertTrue(screen.contains("dpadScrollTarget("))
        assertTrue(binding.contains("ACTION_MANAGE_UNKNOWN_APP_SOURCES"))
        assertTrue(binding.contains("requestPermissions("))
        assertTrue(binding.contains("POST_NOTIFICATIONS"))
        assertTrue(binding.contains("ACTION_APP_NOTIFICATION_SETTINGS"))
        assertTrue(binding.contains("AndroidUpdateEngine.onForegroundLost()"))
        assertTrue(binding.contains("installAndroidUpdatesProcessProvider"))
    }
}
