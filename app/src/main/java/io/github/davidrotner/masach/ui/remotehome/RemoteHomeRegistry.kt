package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalFieldControlPort
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runtime-facing listener for the current Home composition.
 *
 * [onRemoteHomeState] is invoked synchronously whenever the effective state
 * changes (including attachment, pause, modal, replacement and detachment).
 * [onLocalApprovalModalOpened]/[onLocalApprovalModalClosed] are the explicit
 * hooks the later socket runtime must forward to
 * `CommandGate.onLocalApprovalModalOpened/Closed` before a local approval
 * window can accept physical keys. This API contains no approval command and
 * never creates a physical remote event.
 */
internal interface RemoteHomeRuntimeListener {
    fun onRemoteHomeState(state: RemoteHomeState)
    fun onLocalApprovalModalOpened(kind: LocalApprovalKind) {}
    fun onLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String) {}
}

internal class RemoteHomeRuntimeHandle internal constructor(
    val port: HomeControlPort,
    val localFieldPort: LocalFieldControlPort,
    private val stateProvider: () -> RemoteHomeState,
    private val closeAction: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    /** Current Home state exposed for runtime status wiring. */
    val initialState: RemoteHomeState get() = stateProvider()

    override fun close() {
        if (closed.compareAndSet(false, true)) closeAction()
    }
}

/**
 * Lifecycle-safe process bridge between the mounted Compose Home and the
 * future socket/command runtime.
 *
 * Registration replaces any previous Home session atomically and closes it, so
 * a late callback from an old composition cannot mutate the new Home. Calling
 * `close()` on an old registration is identity-checked and never clears a newer
 * one. Runtime listeners receive a synchronous initial snapshot on attach and
 * then ordered state/modals notifications; a runtime handle owns a stable
 * [HomeControlPort] proxy that rejects whenever no Home is attached.
 */
internal object RemoteHomeRegistry {
    private val lock = Any()
    private var current: RemoteHomeRegistration? = null
    private val listeners = LinkedHashSet<RuntimeAttachment>()
    private var nextAttachmentId = 0L

    internal fun register(
        actions: RemoteHomeActions,
        executor: RemoteHomeCommandExecutor = DirectRemoteHomeCommandExecutor,
        initialState: RemoteHomeState = RemoteHomeState.detached(),
    ): RemoteHomeRegistration {
        lateinit var controller: RemoteHomeController
        controller = RemoteHomeController(
            actions = actions,
            executor = executor,
            initialState = initialState,
            onStateChanged = { newState -> publishState(controller, newState) },
        )
        val registration = RemoteHomeRegistration(controller)
        val replaced: RemoteHomeRegistration?
        synchronized(lock) {
            replaced = current
            current = registration
        }
        replaced?.close()
        synchronized(lock) {
            if (current?.controller === controller) {
                notifyStateLocked(controller.stateSnapshot)
            }
        }
        return registration
    }

    internal fun unregister(registration: RemoteHomeRegistration) {
        val wasCurrent: Boolean
        synchronized(lock) {
            if (current !== registration) {
                // A newer registration already replaced this one; its close is
                // handled by register(). Never clear or notify for stale close.
                wasCurrent = false
            } else {
                current = null
                wasCurrent = true
            }
        }
        if (!wasCurrent) {
            registration.controller.close()
            return
        }
        // Mark the controller detached first, then notify listeners once.
        registration.controller.closeWithoutPublish()
        synchronized(lock) {
            if (current == null) notifyStateLocked(RemoteHomeState.detached())
        }
    }

    internal fun attachRuntime(listener: RemoteHomeRuntimeListener): RemoteHomeRuntimeHandle {
        val attachment: RuntimeAttachment
        val initial: RemoteHomeState
        synchronized(lock) {
            attachment = RuntimeAttachment(++nextAttachmentId, listener)
            listeners.add(attachment)
            initial = current?.controller?.stateSnapshot ?: RemoteHomeState.detached()
            safeState(attachment, initial)
        }
        var handle: RemoteHomeRuntimeHandle? = null
        val port = object : HomeControlPort {
            override fun navigate(direction: io.github.davidrotner.masach.remote.commands.NavigationDirection) {
                requireRuntimePort(attachment).navigate(direction)
            }

            override fun select() {
                requireRuntimePort(attachment).select()
            }

            override fun back() {
                requireRuntimePort(attachment).back()
            }

            override fun openApp(packageId: String): Boolean =
                requireRuntimePort(attachment).openApp(packageId)
        }
        val fieldPort = object : LocalFieldControlPort {
            override fun applyText(fieldToken: LocalFieldToken, focusId: String, text: String): Boolean =
                requireRuntimePort(attachment).applyLocalFieldText(fieldToken, focusId, text)
        }
        handle = RemoteHomeRuntimeHandle(
            port = port,
            localFieldPort = fieldPort,
            stateProvider = { currentState() },
            closeAction = { detachRuntime(attachment) },
        )
        return handle
    }

    internal fun currentState(): RemoteHomeState =
        synchronized(lock) { current?.controller?.stateSnapshot ?: RemoteHomeState.detached() }

    internal fun notifyLocalApprovalModalOpened(controller: RemoteHomeController, kind: LocalApprovalKind) {
        synchronized(lock) {
            if (current?.controller !== controller) return
            for (attachment in listeners.toList()) {
                if (attachment.closed) continue
                runCatching { attachment.listener.onLocalApprovalModalOpened(kind) }
            }
        }
    }

    internal fun notifyLocalApprovalModalClosed(
        controller: RemoteHomeController,
        kind: LocalApprovalKind,
        outcome: String,
    ) {
        synchronized(lock) {
            if (current?.controller !== controller) return
            for (attachment in listeners.toList()) {
                if (attachment.closed) continue
                runCatching { attachment.listener.onLocalApprovalModalClosed(kind, outcome) }
            }
        }
    }

    /** Test isolation only; production replaces/closes registrations normally. */
    internal fun resetForTests() {
        val old: RemoteHomeRegistration?
        synchronized(lock) {
            old = current
            current = null
            listeners.clear()
        }
        old?.controller?.closeWithoutPublish()
    }

    private fun publishState(controller: RemoteHomeController, @Suppress("UNUSED_PARAMETER") state: RemoteHomeState) {
        synchronized(lock) {
            if (current?.controller !== controller) return
            notifyStateLocked(controller.stateSnapshot)
        }
    }

    private fun notifyStateLocked(state: RemoteHomeState) {
        for (attachment in listeners.toList()) {
            if (attachment.closed) continue
            safeState(attachment, state)
        }
    }

    private fun safeState(attachment: RuntimeAttachment, state: RemoteHomeState) {
        runCatching { attachment.listener.onRemoteHomeState(state) }
    }

    private fun requireRuntimePort(attachment: RuntimeAttachment): RemoteHomeController {
        synchronized(lock) {
            if (attachment.closed) throw RemoteHomeUnavailableException()
            return current?.controller ?: throw RemoteHomeUnavailableException()
        }
    }

    private fun detachRuntime(attachment: RuntimeAttachment) {
        synchronized(lock) {
            attachment.closed = true
            listeners.remove(attachment)
        }
    }

    private class RuntimeAttachment(
        val id: Long,
        val listener: RemoteHomeRuntimeListener,
    ) {
        @Volatile
        var closed: Boolean = false
    }
}

internal class RemoteHomeRegistration internal constructor(
    internal val controller: RemoteHomeController,
) : AutoCloseable {
    val port: HomeControlPort get() = controller
    val state: RemoteHomeState get() = controller.stateSnapshot

    /** Called by Home on every composition/state transition. */
    fun update(state: RemoteHomeState) = controller.updateState(state)

    /**
     * Explicit hook for the local physical approval modal open path. It must
     * run synchronously before the modal accepts any key. The listener is
     * expected to call `CommandGate.onLocalApprovalModalOpened` immediately.
     */
    fun notifyLocalApprovalModalOpened(kind: LocalApprovalKind) {
        RemoteHomeRegistry.notifyLocalApprovalModalOpened(controller, kind)
    }

    /** Explicit close hook; runtime forwards it to `CommandGate.onLocalApprovalModalClosed`. */
    fun notifyLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String) {
        RemoteHomeRegistry.notifyLocalApprovalModalClosed(controller, kind, outcome)
    }

    override fun close() {
        RemoteHomeRegistry.unregister(this)
    }
}
