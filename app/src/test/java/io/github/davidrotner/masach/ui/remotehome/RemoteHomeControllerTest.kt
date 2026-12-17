package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteHomeControllerTest {
    private class RecordingActions : RemoteHomeActions {
        val calls = ArrayList<String>()
        var openResult: Boolean = true

        override fun moveLeft() { calls.add("left") }
        override fun moveRight() { calls.add("right") }
        override fun moveUp() { calls.add("up") }
        override fun moveDown() { calls.add("down") }
        override fun select() { calls.add("select") }
        override fun back() { calls.add("back") }
        override fun openVisibleApp(packageId: String): Boolean {
            calls.add("open:$packageId")
            return openResult
        }
    }

    private class HookExecutor : RemoteHomeCommandExecutor {
        var before: (() -> Unit)? = null
        var runs = 0

        override fun <T> execute(block: () -> T): T {
            runs++
            before?.invoke()
            return block()
        }
    }

    private fun app(packageName: String, label: String = packageName) = AppEntry(
        packageName = packageName,
        activityName = "$packageName.MainActivity",
        label = label,
        glyph = "generic",
    )

    private val active = resolveRemoteHomeState(
        RemoteHomeUiInput(
            lifecycleResumed = true,
            rootFocused = true,
            loadStatus = RemoteHomeLoadStatus.Loaded,
            visibleApps = listOf(app("com.example.a", "A"), app("com.example.b", "B")),
        )
    )

    private val paused = resolveRemoteHomeState(
        RemoteHomeUiInput(lifecycleResumed = false, loadStatus = RemoteHomeLoadStatus.Loaded)
    )

    private val modal = resolveRemoteHomeState(
        RemoteHomeUiInput(
            lifecycleResumed = true,
            rootFocused = true,
            loadStatus = RemoteHomeLoadStatus.Loaded,
            visibleApps = listOf(app("com.example.a", "A")),
            modal = RemoteHomeModal.Pairing,
        )
    )

    @Test
    fun physicalDirectionsMapToExistingHomeActionsAndOpenAppIsExact() {
        val actions = RecordingActions()
        val controller = RemoteHomeController(actions)
        controller.updateState(active)

        controller.navigate(NavigationDirection.LEFT)
        controller.navigate(NavigationDirection.RIGHT)
        controller.navigate(NavigationDirection.UP)
        controller.navigate(NavigationDirection.DOWN)
        controller.select()
        controller.back()
        assertEquals(listOf("left", "right", "up", "down", "select", "back"), actions.calls)

        assertTrue(controller.openApp("com.example.a"))
        assertFalse(controller.openApp("com.example.missing"))
        actions.openResult = false
        assertFalse(controller.openApp("com.example.b"))
        assertEquals(
            listOf("left", "right", "up", "down", "select", "back", "open:com.example.a", "open:com.example.b"),
            actions.calls,
        )
    }

    @Test
    fun privateWallpaperActiveHomeStillExecutesNavigationAndOpenAppButPreviewBlocks() {
        val privateState = resolveRemoteHomeState(
            RemoteHomeUiInput(
                lifecycleResumed = true,
                rootFocused = true,
                loadStatus = RemoteHomeLoadStatus.Loaded,
                visibleApps = listOf(app("com.example.a", "A"), app("com.example.b", "B")),
                privateWallpaperVisible = true,
            ),
        )
        assertFalse(privateState.captureEligible)
        assertTrue(privateState.acceptingCommands)
        val actions = RecordingActions()
        val controller = RemoteHomeController(actions)
        controller.updateState(privateState)

        controller.navigate(NavigationDirection.LEFT)
        controller.navigate(NavigationDirection.DOWN)
        controller.select()
        controller.back()
        assertTrue(controller.openApp("com.example.a"))
        assertEquals(
            listOf("left", "down", "select", "back", "open:com.example.a"),
            actions.calls,
        )

        val preview = resolveRemoteHomeState(
            RemoteHomeUiInput(
                lifecycleResumed = true,
                rootFocused = true,
                loadStatus = RemoteHomeLoadStatus.Loaded,
                visibleApps = listOf(app("com.example.a", "A")),
                modal = RemoteHomeModal.PersonalWallpaperPreview,
                personalWallpaperPreviewActive = true,
                privateWallpaperVisible = true,
            ),
        )
        controller.updateState(preview)
        assertThrows(RemoteHomeUnavailableException::class.java) {
            controller.navigate(NavigationDirection.LEFT)
        }
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.select() }
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.openApp("com.example.a") }
        assertEquals(5, actions.calls.size)
    }

    @Test
    fun pausedModalAndDetachedStatesRejectEveryCommandWithoutCallingActions() {
        for (blocked in listOf(paused, modal, RemoteHomeState.detached())) {
            val actions = RecordingActions()
            val controller = RemoteHomeController(actions)
            controller.updateState(blocked)
            assertThrows(RemoteHomeUnavailableException::class.java) {
                controller.navigate(NavigationDirection.LEFT)
            }
            assertThrows(RemoteHomeUnavailableException::class.java) { controller.select() }
            assertThrows(RemoteHomeUnavailableException::class.java) { controller.back() }
            assertThrows(RemoteHomeUnavailableException::class.java) { controller.openApp("com.example.a") }
            assertTrue(actions.calls.isEmpty())
        }
    }

    @Test
    fun staleTransitionBetweenValidationAndExecutionIsRejectedOrRefused() {
        val actions = RecordingActions()
        val executor = HookExecutor()
        val controller = RemoteHomeController(actions, executor)
        controller.updateState(active)

        // Modal opens after the port pre-check but before the main-thread action runs.
        executor.before = { controller.updateState(modal) }
        assertThrows(RemoteHomeUnavailableException::class.java) {
            controller.navigate(NavigationDirection.LEFT)
        }
        assertTrue(actions.calls.isEmpty())
        assertEquals(1, executor.runs)

        // Detachment/replacement closes the controller before a queued action runs.
        controller.updateState(active)
        executor.before = { controller.close() }
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.select() }
        assertTrue(actions.calls.isEmpty())
        assertEquals(RemoteHomePhase.Detached, controller.stateSnapshot.phase)

        // App list changes between openApp validation and execution: no launch.
        val controller2 = RemoteHomeController(actions, executor)
        controller2.updateState(active)
        executor.before = {
            controller2.updateState(
                active.copy(
                    apps = emptyList(),
                    phase = RemoteHomePhase.Paused,
                    reason = RemoteHomeBlockReason.Empty,
                    captureEligible = false,
                ),
            )
        }
        assertThrows(RemoteHomeUnavailableException::class.java) {
            controller2.openApp("com.example.a")
        }
        assertTrue(actions.calls.isEmpty())

        // Same app removed while still Active: exact check returns false.
        val controller3 = RemoteHomeController(actions, executor)
        controller3.updateState(active)
        executor.before = {
            controller3.updateState(
                active.copy(apps = listOf(RemoteHomeApp("com.example.b", "B")))
            )
        }
        assertFalse(controller3.openApp("com.example.a"))
        assertTrue(actions.calls.isEmpty())
    }

    @Test
    fun updatesAreDeduplicatedClosedStopsNotificationsAndActionFailurePropagates() {
        val actions = RecordingActions()
        val changes = ArrayList<RemoteHomeState>()
        val controller = RemoteHomeController(actions, onStateChanged = { changes.add(it) })
        controller.updateState(active)
        controller.updateState(active)
        assertEquals(listOf(active), changes)

        controller.updateState(paused)
        assertEquals(2, changes.size)
        controller.close()
        assertEquals(3, changes.size)
        assertEquals(RemoteHomePhase.Detached, controller.stateSnapshot.phase)
        controller.close()
        controller.updateState(active)
        assertEquals(3, changes.size)
        assertEquals(RemoteHomePhase.Detached, controller.stateSnapshot.phase)
        assertThrows(RemoteHomeUnavailableException::class.java) { controller.back() }
    }

    @Test
    fun registrationSlotIgnoresStaleDetachAndClosesReplacedRegistration() {
        RemoteHomeRegistry.resetForTests()
        val action1 = RecordingActions()
        val action2 = RecordingActions()
        val first = RemoteHomeController(action1)
        val second = RemoteHomeController(action2)
        first.updateState(active)
        second.updateState(active)
        val registration1 = RemoteHomeRegistration(first)
        val registration2 = RemoteHomeRegistration(second)
        val slot = RemoteHomeRegistrationSlot()

        slot.attach(registration1)
        slot.update(paused)
        assertEquals(RemoteHomePhase.Paused, first.stateSnapshot.phase)

        slot.attach(registration2)
        assertEquals(RemoteHomePhase.Detached, first.stateSnapshot.phase)
        slot.update(active)
        assertEquals(RemoteHomePhase.Active, second.stateSnapshot.phase)

        slot.detach(registration1)
        assertEquals(RemoteHomePhase.Active, second.stateSnapshot.phase)
        second.navigate(NavigationDirection.LEFT)
        assertTrue(action2.calls.contains("left"))
        slot.detach(registration2)
        assertEquals(RemoteHomePhase.Detached, second.stateSnapshot.phase)
        assertThrows(RemoteHomeUnavailableException::class.java) {
            second.navigate(NavigationDirection.LEFT)
        }
    }
}
