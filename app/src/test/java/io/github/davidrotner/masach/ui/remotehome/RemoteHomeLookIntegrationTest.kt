package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.ui.BACKUP_CARD_INDEX
import io.github.davidrotner.masach.ui.ControlCardCount
import io.github.davidrotner.masach.ui.PAIRING_CARD_INDEX
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteHomeLookIntegrationTest {
    private fun resolveProjectFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private fun homeSource(): String =
        resolveProjectFile("src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt").readText()

    private fun remoteHomeSources(): List<Pair<String, String>> {
        val dir = resolveProjectFile("src/main/java/io/github/davidrotner/masach/ui/remotehome")
        return dir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.name to it.readText() }
            .toList()
    }

    @Test
    fun homeRegistersRealPortLifecycleSafelyAndMapsDirectActions() {
        val home = homeSource()
        assertTrue(home.contains("RemoteHomeRegistry.register("))
        assertTrue(home.contains("executor = AndroidMainThreadRemoteHomeExecutor()"))
        assertTrue(home.contains("initialState = buildRemoteHomeState()"))
        assertTrue(home.contains("DisposableEffect(Unit)"))
        assertTrue(home.contains("remoteRegistrationSlot.detach(registration)"))
        assertTrue(home.contains("registration.close()"))
        assertTrue(home.contains("SideEffect"))
        assertTrue(home.contains("remoteRegistrationSlot.update(buildRemoteHomeState())"))
        assertTrue(home.contains("val remoteHomeActions = object : RemoteHomeActions"))
        assertTrue(home.contains("override fun moveLeft()"))
        assertTrue(home.contains("override fun moveRight()"))
        assertTrue(home.contains("override fun moveUp()"))
        assertTrue(home.contains("override fun moveDown()"))
        assertTrue(home.contains("override fun select()"))
        assertTrue(home.contains("override fun back()"))
        assertTrue(home.contains("override fun openVisibleApp(packageId: String): Boolean"))

        // Physical RTL directions remain the existing Home actions.
        assertTrue(home.contains("move((dockIndex + 1).coerceAtMost(apps.lastIndex))"))
        assertTrue(home.contains("move((dockIndex - 1).coerceAtLeast(0))"))
        // Remote Up from the top row must not open Control Center.
        val moveUp = home.substringAfter("override fun moveUp()").substringBefore("override fun moveDown()")
        assertTrue(moveUp.contains("dockIndex >= Columns"))
        assertFalse(moveUp.contains("panelOpen = true"))
        val select = home.substringAfter("override fun select()").substringBefore("override fun back()")
        assertTrue(select.contains("remoteHomeAllowedApp(app)"))
        assertTrue(select.contains("launch(app)"))
        val back = home.substringAfter("override fun back()").substringBefore("override fun openVisibleApp")
        assertFalse(back.contains("openSwitcher"))
        assertFalse(back.contains("delay"))
        val open = home.substringAfter("override fun openVisibleApp").substringBefore("val pairingHomeHooks")
        assertTrue(open.contains("apps.firstOrNull { it.packageName == packageId }"))
        assertTrue(open.contains("remoteHomeAllowedApp(app)"))
        assertTrue(open.contains("return launch(app)"))

        // Physical key handling is still intact and remote code never injects key events.
        assertTrue(home.contains("Key.DirectionLeft -> {"))
        assertTrue(home.contains("if (zone == Zone.Dock && dockIndex < Columns && original == null)"))
        assertTrue(home.contains("panelOpen = true"))
        for ((name, source) in remoteHomeSources()) {
            assertFalse("$name must not inject key events", source.contains("KeyEvent"))
            assertFalse("$name must not use instrumentation", source.contains("Instrumentation"))
            assertFalse("$name must not launch Android settings", source.contains("ACTION_SETTINGS"))
        }
    }

    @Test
    fun homeTracksLifecycleFocusLoadingModalStatesAndDetaches() {
        val home = homeSource()
        assertTrue(home.contains("val lifecycle = LocalLifecycleOwner.current.lifecycle"))
        assertTrue(home.contains("var homeResumed by remember"))
        assertTrue(home.contains("var rootFocused by remember"))
        assertTrue(home.contains("Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP"))
        assertTrue(home.contains("homeResumed = false"))
        assertTrue(home.contains("rootFocused = focusState.isFocused"))
        assertTrue(home.contains("if (changed) remoteRegistrationSlot.update(buildRemoteHomeState())"))
        assertTrue(home.contains("transition = backJob != null || okPress.held"))
        assertTrue(home.contains("RemoteHomeModal.AppPicker"))
        assertTrue(home.contains("RemoteHomeModal.Switcher"))
        assertTrue(home.contains("RemoteHomeModal.ProfileEditor"))
        assertTrue(home.contains("RemoteHomeModal.Updates"))
        assertTrue(home.contains("RemoteHomeModal.Backup"))
        assertTrue(home.contains("RemoteHomeModal.Pairing"))
        assertTrue(home.contains("RemoteHomeModal.ControlPanel"))
        assertTrue(home.contains("RemoteHomeModal.RemoteTest"))
    }

    @Test
    fun pairingEntryPreservesPreviousCardsAndFocusAndBlocksRemoteForWholeSession() {
        assertEquals(11, ControlCardCount)
        assertEquals(9, BACKUP_CARD_INDEX)
        assertEquals(10, PAIRING_CARD_INDEX)
        val home = homeSource()
        assertTrue(home.contains("internal const val PAIRING_CARD_INDEX = 10"))
        assertTrue(home.contains("PAIRING_CARD_ACTION_INDEX -> openPairing()"))
        assertTrue(home.contains("label = \"צימוד וחיבור\""))
        assertTrue(home.contains("fun openPairing()"))
        assertTrue(home.contains("overlay = Overlay.Pairing"))
        assertTrue(home.contains("pairingReturnPanelIndex = panelIndex"))
        assertTrue(home.contains("fun closePairing()"))
        assertTrue(home.contains("panelIndex = pairingReturnPanelIndex.coerceIn(0, ControlCardCount - 1)"))
        assertTrue(home.contains("if (overlay == Overlay.Pairing) return@onPreviewKeyEvent false"))
        assertTrue(home.contains("if (overlay != Overlay.Pairing)"))
        assertTrue(home.contains("homeHooks = pairingHomeHooks"))
        assertTrue(home.contains("onClose = { closePairing() }"))
        assertTrue(home.contains("Overlay.Pairing -> PairingScreen("))
        assertFalse(
            home.substringAfter("Overlay.Pairing -> PairingScreen(").substringBefore("Overlay.None -> Unit")
                .contains("gateways ="),
        )
        assertTrue(home.contains("val pairingHomeHooks = RemoteHomePairingHooks("))
        assertTrue(home.contains("remoteRegistrationSlot.notifyLocalApprovalModalOpened(LocalApprovalKind.PAIRING)"))
        assertTrue(home.contains("remoteRegistrationSlot.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, outcome)"))
        assertTrue(home.contains("LocalApprovalKind.PAIRING"))

        val pairing = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/pairing/PairingScreen.kt",
        ).readText()
        assertTrue(pairing.contains("createAndroidPairingGateways("))
        val binding = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/pairing/PairingBinding.kt",
        ).readText()
        assertTrue(binding.contains("fun createAndroidPairingGateways("))
        assertTrue(binding.contains("AndroidPairingStorage("))
        assertTrue(binding.contains("AndroidKeystorePairingKeyStore("))
    }

    @Test
    fun controlCenterStillRendersWrappedRowsAndPreservesOriginalCardOrder() {
        val center = resolveProjectFile(
            "src/main/java/io/github/davidrotner/masach/ui/ControlCenter.kt",
        ).readText()
        assertTrue(center.contains("internal const val ControlColumns = 5"))
        assertTrue(center.contains("internal const val ControlCardCount = 11"))
        assertTrue(center.contains("cards.chunked(ControlColumns)"))
    }
}
