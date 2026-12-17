package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.socket.PairingPendingEvent
import io.github.davidrotner.masach.ui.pairing.PAIRING_APPROVAL_KIND
import io.github.davidrotner.masach.ui.pairing.PairingHomeHooks
import io.github.davidrotner.masach.ui.pairing.PairingRemoteApprovalState
import java.util.LinkedHashSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Home implementation of [PairingHomeHooks]. Only the pairing kind is
 * forwarded; the callbacks update observable Home state and the runtime modal
 * hooks synchronously. There is deliberately no method that accepts a phone
 * or server approval.
 */
internal class RemoteHomePairingHooks(
    private val onApprovalOpened: () -> Unit,
    private val onApprovalClosed: (outcome: String) -> Unit,
    private val onStatusChanged: (paired: Boolean, roomName: String?) -> Unit,
) : PairingHomeHooks {
    override fun onPairingApprovalModalOpened(kind: String, state: PairingRemoteApprovalState) {
        if (kind != PAIRING_APPROVAL_KIND) return
        onApprovalOpened()
    }

    override fun onPairingApprovalModalClosed(kind: String, outcome: String) {
        if (kind != PAIRING_APPROVAL_KIND) return
        onApprovalClosed(outcome)
    }

    override fun onPairingStatusChanged(paired: Boolean, roomName: String?) {
        onStatusChanged(paired, roomName)
    }
}

/**
 * Advisory hook surface for the later socket runtime's `pairing.pending`
 * event. It only fans a typed notification out to currently attached local
 * listeners; it never approves a claim, never creates a physical remote event,
 * never calls the pairing repository/network and never persists the event.
 *
 * Follow-up owner: PairingScreen/PairingController currently discovers pending
 * claims only through their authoritative mTLS session-poll GET. They do not
 * yet subscribe to this hint to trigger an immediate poll; until that wiring is
 * added the existing poll remains authoritative and this hook safely returns 0
 * when no listener is attached.
 */
internal fun interface RemoteHomePairingPendingListener {
    fun onPairingPending(pending: PairingPendingEvent)
}

internal class RemoteHomePairingPendingHandle internal constructor(
    internal val listener: RemoteHomePairingPendingListener,
    private val closeAction: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    internal val isClosed: Boolean get() = closed.get()

    override fun close() {
        if (closed.compareAndSet(false, true)) closeAction()
    }
}

internal object RemoteHomePairingPendingRuntime {
    private val lock = Any()
    private val listeners = LinkedHashSet<RemoteHomePairingPendingHandle>()

    internal fun registerListener(listener: RemoteHomePairingPendingListener): RemoteHomePairingPendingHandle {
        lateinit var handle: RemoteHomePairingPendingHandle
        handle = RemoteHomePairingPendingHandle(listener) {
            synchronized(lock) { listeners.remove(handle) }
        }
        synchronized(lock) { listeners.add(handle) }
        return handle
    }

    /** Called by socket runtime; returns how many local listeners received the advisory hint. */
    internal fun submitFromSocket(pending: PairingPendingEvent): Int {
        val snapshot = synchronized(lock) { listeners.toList() }
        var delivered = 0
        for (handle in snapshot) {
            if (handle.isClosed) continue
            val result = runCatching { handle.listener.onPairingPending(pending) }
            if (result.isSuccess) delivered++
        }
        return delivered
    }

    internal fun clearForTests() {
        synchronized(lock) { listeners.clear() }
    }
}
