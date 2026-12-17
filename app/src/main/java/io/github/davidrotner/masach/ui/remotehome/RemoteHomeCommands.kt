package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.LocalFieldControlPort
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.NavigationDirection

/**
 * Direct Home actions used by the remote adapter. Names are physical
 * directions: [moveLeft]/[moveRight] delegate to the existing Home RTL-aware
 * actions, never synthesized key events. None of these methods can open a
 * long-press flow, control panel or administrative screen.
 */
interface RemoteHomeActions {
    fun moveLeft()
    fun moveRight()
    fun moveUp()
    fun moveDown()
    fun select()
    fun back()

    /** Launches exactly the currently visible, allowed app; false if unavailable. */
    fun openVisibleApp(packageId: String): Boolean

    /**
     * Replaces only the focused local nickname draft with validated remote
     * text. Must never save/persist or modify another field/input target.
     */
    fun applyNicknameDraft(focusId: String, text: String): Boolean = false
}

/**
 * Marshals a command onto the context that owns Compose state and returns the
 * result synchronously. Implementations may throw
 * [RemoteHomeUnavailableException] when the context cannot run the command.
 */
interface RemoteHomeCommandExecutor {
    fun <T> execute(block: () -> T): T
}

object DirectRemoteHomeCommandExecutor : RemoteHomeCommandExecutor {
    override fun <T> execute(block: () -> T): T = block()
}

/**
 * Deliberately an [IllegalStateException]: `CommandDispatcher` catches runtime
 * failures from ports and maps them to a truthful `device_busy` rejection
 * instead of reporting an action that never happened.
 */
class RemoteHomeUnavailableException : IllegalStateException("remote_home_unavailable")

/**
 * Real [HomeControlPort] for one registered Home composition. It validates the
 * observable phase under a lock, then re-validates on the executor's context
 * (the main thread in production) so a queued/stale callback after a modal,
 * lifecycle change, replacement or detachment cannot mutate Home. The Home
 * action callbacks perform one final check against current Compose state.
 */
internal class RemoteHomeController(
    private val actions: RemoteHomeActions,
    private val executor: RemoteHomeCommandExecutor = DirectRemoteHomeCommandExecutor,
    initialState: RemoteHomeState = RemoteHomeState.detached(),
    private val onStateChanged: (RemoteHomeState) -> Unit = {},
) : HomeControlPort {

    private val lock = Any()
    private var state: RemoteHomeState = initialState
    private var closed: Boolean = false

    val stateSnapshot: RemoteHomeState
        get() = synchronized(lock) { state }

    fun updateState(newState: RemoteHomeState) {
        val changed = synchronized(lock) {
            if (closed || state == newState) return
            state = newState
            newState
        }
        onStateChanged(changed)
    }

    fun close() {
        val changed = synchronized(lock) {
            if (closed) return
            closed = true
            state = RemoteHomeState.detached()
            state
        }
        onStateChanged(changed)
    }

    /** Registry-owned detach path; the registry publishes the single detached snapshot. */
    fun closeWithoutPublish() {
        synchronized(lock) {
            if (closed) return
            closed = true
            state = RemoteHomeState.detached()
        }
    }

    private fun requireActive(): RemoteHomeState = synchronized(lock) {
        if (closed) throw RemoteHomeUnavailableException()
        val current = state
        if (current.phase != RemoteHomePhase.Active) throw RemoteHomeUnavailableException()
        current
    }

    private fun requireCommandable(): RemoteHomeState {
        val current = requireActive()
        if (current.localField != null) throw RemoteHomeUnavailableException()
        return current
    }

    private fun requireField(fieldToken: LocalFieldToken, focusId: String): RemoteHomeState = synchronized(lock) {
        if (closed) throw RemoteHomeUnavailableException()
        val current = state
        val field = current.localField
        if (current.phase != RemoteHomePhase.Active || field == null ||
            field.token != fieldToken || field.focusId != focusId
        ) {
            throw RemoteHomeUnavailableException()
        }
        current
    }

    private fun runGuarded(block: () -> Unit) {
        requireCommandable()
        executor.execute {
            requireCommandable()
            block()
        }
    }

    /** Draft-only field update bound to the exact current focus/token/owner-checked command. */
    fun applyLocalFieldText(fieldToken: LocalFieldToken, focusId: String, text: String): Boolean {
        return try {
            requireField(fieldToken, focusId)
            executor.execute {
                requireField(fieldToken, focusId)
                actions.applyNicknameDraft(focusId, text)
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun navigate(direction: NavigationDirection) {
        runGuarded {
            when (direction) {
                NavigationDirection.LEFT -> actions.moveLeft()
                NavigationDirection.RIGHT -> actions.moveRight()
                NavigationDirection.UP -> actions.moveUp()
                NavigationDirection.DOWN -> actions.moveDown()
            }
        }
    }

    override fun select() {
        runGuarded { actions.select() }
    }

    override fun back() {
        runGuarded { actions.back() }
    }

    override fun openApp(packageId: String): Boolean {
        val initial = requireCommandable()
        if (initial.apps.none { it.packageId == packageId }) return false
        return executor.execute {
            val current = requireCommandable()
            if (current.apps.none { it.packageId == packageId }) {
                false
            } else {
                actions.openVisibleApp(packageId)
            }
        }
    }
}

/**
 * Small lifecycle-safe slot owned by Home composition. Stale lifecycle hooks
 * call through this slot and are ignored once the current registration is
 * detached; it is never shared across Activities.
 */
internal class RemoteHomeRegistrationSlot {
    private val lock = Any()
    private var registration: RemoteHomeRegistration? = null

    fun attach(newRegistration: RemoteHomeRegistration) {
        val previous = synchronized(lock) {
            val old = registration
            registration = newRegistration
            old
        }
        if (previous != null && previous !== newRegistration) previous.close()
    }

    fun update(state: RemoteHomeState) {
        val current = synchronized(lock) { registration } ?: return
        current.update(state)
    }

    fun notifyLocalApprovalModalOpened(kind: io.github.davidrotner.masach.remote.commands.LocalApprovalKind) {
        val current = synchronized(lock) { registration } ?: return
        current.notifyLocalApprovalModalOpened(kind)
    }

    fun notifyLocalApprovalModalClosed(
        kind: io.github.davidrotner.masach.remote.commands.LocalApprovalKind,
        outcome: String,
    ) {
        val current = synchronized(lock) { registration } ?: return
        current.notifyLocalApprovalModalClosed(kind, outcome)
    }

    fun detach(expected: RemoteHomeRegistration) {
        synchronized(lock) {
            if (registration !== expected) return
            registration = null
        }
        expected.close()
    }

    fun close() {
        val current = synchronized(lock) {
            val old = registration
            registration = null
            old
        }
        current?.close()
    }
}
