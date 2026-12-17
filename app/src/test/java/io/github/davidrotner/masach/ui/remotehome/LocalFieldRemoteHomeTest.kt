package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFieldRemoteHomeTest {
    private class DraftActions : RemoteHomeActions {
        val calls = ArrayList<String>()
        val drafts = ArrayList<String>()
        override fun moveLeft() { calls += "left" }
        override fun moveRight() { calls += "right" }
        override fun moveUp() { calls += "up" }
        override fun moveDown() { calls += "down" }
        override fun select() { calls += "select" }
        override fun back() { calls += "back" }
        override fun openVisibleApp(packageId: String): Boolean {
            calls += "open:$packageId"
            return true
        }
        override fun applyNicknameDraft(focusId: String, text: String): Boolean {
            calls += "field:$focusId"
            drafts += text
            return true
        }
    }

    private val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")

    private fun input(field: LocalFieldFocus?, modal: RemoteHomeModal = RemoteHomeModal.ProfileEditor) =
        RemoteHomeUiInput(
            lifecycleResumed = true,
            rootFocused = true,
            loadStatus = RemoteHomeLoadStatus.Loaded,
            visibleApps = listOf(
                AppEntry("com.example.synthetic.player", "com.example.synthetic.player.Main", "נגן", "generic")
            ),
            modal = modal,
            profileFieldFocus = field,
            roomName = "סלון",
        )

    @Test
    fun focusedNicknameFieldIsActiveHomeStateWhileOtherProfileModalStaysBlocked() {
        val active = resolveRemoteHomeState(input(focus))
        assertEquals(RemoteHomePhase.Active, active.phase)
        assertEquals(focus, active.localField)
        assertEquals(active.localField, active.toHostState().localField)
        assertEquals(true, active.acceptingCommands)

        val plainModal = resolveRemoteHomeState(input(null))
        assertEquals(RemoteHomePhase.Modal, plainModal.phase)
        assertEquals(RemoteHomeBlockReason.ProfileEditor, plainModal.reason)
        assertNull(plainModal.localField)

        val paused = resolveRemoteHomeState(input(focus).copy(lifecycleResumed = false))
        assertEquals(RemoteHomePhase.Paused, paused.phase)
        assertNull(paused.localField)

        val unfocused = resolveRemoteHomeState(input(focus).copy(rootFocused = false))
        assertEquals(RemoteHomePhase.Modal, unfocused.phase)
        assertNull(unfocused.localField)

        val wrongModal = resolveRemoteHomeState(input(focus, modal = RemoteHomeModal.About))
        assertEquals(RemoteHomePhase.Modal, wrongModal.phase)
        assertNull(wrongModal.localField)
    }

    @Test
    fun privateWallpaperKeepsFocusedNicknameFieldActiveButIneligibleForCapture() {
        val active = resolveRemoteHomeState(input(focus).copy(privateWallpaperVisible = true))
        assertEquals(RemoteHomePhase.Active, active.phase)
        assertEquals(focus, active.localField)
        assertTrue(active.acceptingCommands)
        assertFalse(active.captureEligible)
        assertFalse(remoteHomeScreenshotRequestSafe(active, windowReady = true, sensitiveOverlay = false))

        val actions = DraftActions()
        val controller = RemoteHomeController(actions)
        controller.updateState(active)
        assertTrue(controller.applyLocalFieldText(LocalFieldToken.NICKNAME, focus.focusId, "דנה"))
        assertEquals(listOf("דנה"), actions.drafts)
    }

    @Test
    fun fieldPortUpdatesOnlyExactCurrentFocusDraftAndNavigationCannotLeak() {
        val actions = DraftActions()
        val controller = RemoteHomeController(actions)
        val active = resolveRemoteHomeState(input(focus))
        controller.updateState(active)

        assertTrue(controller.applyLocalFieldText(LocalFieldToken.NICKNAME, focus.focusId, "דנה"))
        assertEquals(listOf("דנה"), actions.drafts)
        assertEquals(listOf("field:${focus.focusId}"), actions.calls)

        // Wrong focus/token or a stale blurred state never invokes the draft callback.
        assertFalse(controller.applyLocalFieldText(LocalFieldToken.NICKNAME, "fld_other_00000002", "אחר"))
        assertEquals(1, actions.drafts.size)
        controller.updateState(resolveRemoteHomeState(input(null)))
        assertFalse(controller.applyLocalFieldText(LocalFieldToken.NICKNAME, focus.focusId, "אחר"))
        assertEquals(1, actions.drafts.size)

        // While nickname field focus is active, navigation/select/openApp cannot
        // mutate Home behind the profile editor.
        controller.updateState(active)
        assertThrows(RemoteHomeUnavailableException::class.java) {
            controller.navigate(NavigationDirection.LEFT)
        }
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.select() }
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.back() }
        assertThrows(RemoteHomeUnavailableException::class.java) {
            controller.openApp("com.example.synthetic.player")
        }
        assertTrue(actions.calls.none { it.startsWith("nav") || it == "select" || it == "back" || it.startsWith("open") })
    }
}
