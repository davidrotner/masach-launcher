package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RemoteHomeRegistryTest {
    private class RecordingActions : RemoteHomeActions {
        val calls = ArrayList<String>()
        override fun moveLeft() { calls.add("left") }
        override fun moveRight() { calls.add("right") }
        override fun moveUp() { calls.add("up") }
        override fun moveDown() { calls.add("down") }
        override fun select() { calls.add("select") }
        override fun back() { calls.add("back") }
        override fun openVisibleApp(packageId: String): Boolean {
            calls.add("open:$packageId")
            return true
        }
    }

    private class Listener : RemoteHomeRuntimeListener {
        val states = ArrayList<RemoteHomeState>()
        val opened = ArrayList<LocalApprovalKind>()
        val closed = ArrayList<Pair<LocalApprovalKind, String>>()
        var throwOnState = false

        override fun onRemoteHomeState(state: RemoteHomeState) {
            if (throwOnState) throw IllegalStateException("listener")
            states += state
        }

        override fun onLocalApprovalModalOpened(kind: LocalApprovalKind) {
            opened += kind
        }

        override fun onLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String) {
            closed += kind to outcome
        }
    }

    private fun active() = resolveRemoteHomeState(
        RemoteHomeUiInput(
            lifecycleResumed = true,
            rootFocused = true,
            loadStatus = RemoteHomeLoadStatus.Loaded,
            visibleApps = listOf(AppEntry("com.example.a", "com.example.a.Main", "A", "generic")),
            roomName = "סלון",
        )
    )

    private fun paused() = resolveRemoteHomeState(
        RemoteHomeUiInput(lifecycleResumed = false, loadStatus = RemoteHomeLoadStatus.Loaded),
    )

    @Before
    fun setUp() = RemoteHomeRegistry.resetForTests()

    @After
    fun tearDown() = RemoteHomeRegistry.resetForTests()

    @Test
    fun registryPublishesStateAndDelegatesPortLifecycleSafely() {
        val actions = RecordingActions()
        val listener = Listener()
        val handle = RemoteHomeRegistry.attachRuntime(listener)
        assertEquals(RemoteHomeState.detached(), listener.states.single())
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.navigate(NavigationDirection.LEFT)
        }

        val registration = RemoteHomeRegistry.register(actions, initialState = active())
        assertEquals(active(), listener.states.last())
        assertEquals(active(), handle.initialState)
        assertEquals(active(), RemoteHomeRegistry.currentState())

        handle.port.navigate(NavigationDirection.LEFT)
        assertEquals(listOf("left"), actions.calls)
        assertTrue(handle.port.openApp("com.example.a"))
        assertEquals(listOf("left", "open:com.example.a"), actions.calls)

        registration.update(paused())
        assertEquals(paused(), listener.states.last())
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.select()
        }

        registration.close()
        assertEquals(RemoteHomeState.detached(), listener.states.last())
        assertEquals(RemoteHomeState.detached(), RemoteHomeRegistry.currentState())
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.back()
        }
        // Close is idempotent.
        registration.close()
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.navigate(NavigationDirection.DOWN)
        }
        handle.close()
        handle.close()
    }

    @Test
    fun replacementInvalidatesOldPortUpdateAndLateDispose() {
        val firstActions = RecordingActions()
        val secondActions = RecordingActions()
        val listener = Listener()
        val handle = RemoteHomeRegistry.attachRuntime(listener)
        val first = RemoteHomeRegistry.register(firstActions, initialState = active())
        val firstPort = first.port
        val firstState = first.state
        assertEquals(RemoteHomePhase.Active, firstState.phase)

        val second = RemoteHomeRegistry.register(secondActions, initialState = paused())
        assertEquals(RemoteHomePhase.Detached, first.state.phase)
        assertThrows(RemoteHomeUnavailableException::class.java) {
            firstPort.select()
        }
        first.update(active())
        assertEquals(paused(), RemoteHomeRegistry.currentState())
        assertEquals(paused(), listener.states.last())

        // A late dispose of the replaced registration must not clear the new one.
        first.close()
        assertEquals(paused(), RemoteHomeRegistry.currentState())
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.navigate(NavigationDirection.RIGHT)
        }
        second.update(active())
        handle.port.navigate(NavigationDirection.RIGHT)
        assertEquals(listOf("right"), secondActions.calls)
        assertTrue(firstActions.calls.isEmpty())

        assertEquals(active(), listener.states.last())
        second.close()
        assertEquals(RemoteHomeState.detached(), RemoteHomeRegistry.currentState())
    }

    @Test
    fun approvalModalHooksForwardOnlyForCurrentRegistrationAndListenerFailuresAreContained() {
        val firstBad = Listener().apply { throwOnState = true }
        val listener = Listener()
        val handle1 = RemoteHomeRegistry.attachRuntime(firstBad)
        val handle2 = RemoteHomeRegistry.attachRuntime(listener)

        val first = RemoteHomeRegistry.register(RecordingActions(), initialState = paused())
        assertEquals(paused(), listener.states.last())
        first.notifyLocalApprovalModalOpened(LocalApprovalKind.PAIRING)
        first.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, "approved")
        assertEquals(listOf(LocalApprovalKind.PAIRING), listener.opened)
        assertEquals(listOf(LocalApprovalKind.PAIRING to "approved"), listener.closed)

        val second = RemoteHomeRegistry.register(RecordingActions(), initialState = paused())
        val openedBefore = listener.opened.size
        first.notifyLocalApprovalModalOpened(LocalApprovalKind.PAIRING)
        first.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, "dismissed")
        assertEquals(openedBefore, listener.opened.size)

        second.notifyLocalApprovalModalOpened(LocalApprovalKind.PAIRING)
        assertEquals(openedBefore + 1, listener.opened.size)

        handle2.close()
        second.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, "rejected")
        assertTrue(listener.closed.none { it.second == "rejected" })
        handle1.close()
    }

    @Test
    fun closedRuntimeHandleStopsReceivingStateAndRejectsPort() {
        val actions = RecordingActions()
        val listener = Listener()
        val registration = RemoteHomeRegistry.register(actions, initialState = active())
        val handle = RemoteHomeRegistry.attachRuntime(listener)
        val statesBefore = listener.states.size

        handle.close()
        registration.update(paused())
        assertEquals(statesBefore, listener.states.size)
        assertThrows(RemoteHomeUnavailableException::class.java) {
            handle.port.navigate(NavigationDirection.UP)
        }
        assertFalse(actions.calls.contains("up"))
        registration.close()
    }
}
