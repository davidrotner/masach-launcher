package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.socket.PairingPendingEvent
import io.github.davidrotner.masach.ui.pairing.PAIRING_APPROVAL_KIND
import io.github.davidrotner.masach.ui.pairing.PAIRING_APPROVAL_REQUIRED_STATE
import java.time.Instant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingRuntimeHooksTest {
    private val pending = PairingPendingEvent(
        pairingSessionId = "sess_00000001",
        claimId = "claim_00000001",
        requestedRole = PairingRole.FAMILY_REMOTE,
        roomId = "room_00000001",
        roomName = "סלון",
        verificationNumber = "603914",
        status = "pending_physical_approval",
        expiresAt = Instant.parse("2026-12-16T12:02:00Z"),
        receivedAt = Instant.parse("2026-12-16T12:00:00Z"),
    )

    @After
    fun tearDown() = RemoteHomePairingPendingRuntime.clearForTests()

    @Test
    fun pairingHomeHooksForwardOnlyPairingKindOutcomeAndStatus() {
        var opened = 0
        val closed = ArrayList<String>()
        val statuses = ArrayList<Pair<Boolean, String?>>()
        val hooks = RemoteHomePairingHooks(
            onApprovalOpened = { opened++ },
            onApprovalClosed = { closed += it },
            onStatusChanged = { paired, room -> statuses += paired to room },
        )

        hooks.onPairingApprovalModalOpened(PAIRING_APPROVAL_KIND, PAIRING_APPROVAL_REQUIRED_STATE)
        hooks.onPairingApprovalModalOpened("other", PAIRING_APPROVAL_REQUIRED_STATE)
        assertEquals(1, opened)

        hooks.onPairingApprovalModalClosed(PAIRING_APPROVAL_KIND, "approved")
        hooks.onPairingApprovalModalClosed("other", "ignored")
        assertEquals(listOf("approved"), closed)

        hooks.onPairingStatusChanged(true, "סלון")
        hooks.onPairingStatusChanged(false, null)
        assertEquals(listOf(true to "סלון", false to null), statuses)
    }

    @Test
    fun pendingHookIsAdvisoryFanoutWithLifecycleAndFaultIsolation() {
        val received = ArrayList<PairingPendingEvent>()
        val first = RemoteHomePairingPendingRuntime.registerListener { received += it }
        val second = RemoteHomePairingPendingRuntime.registerListener {
            throw IllegalStateException("listener")
        }
        val third = RemoteHomePairingPendingRuntime.registerListener { received += it }

        assertEquals(2, RemoteHomePairingPendingRuntime.submitFromSocket(pending))
        assertEquals(2, received.size)
        assertSame(pending, received[0])
        assertSame(pending, received[1])

        first.close()
        first.close()
        received.clear()
        assertEquals(1, RemoteHomePairingPendingRuntime.submitFromSocket(pending))
        assertEquals(1, received.size)

        third.close()
        second.close()
        received.clear()
        assertEquals(0, RemoteHomePairingPendingRuntime.submitFromSocket(pending))
        assertTrue(received.isEmpty())
        assertFalse(pending.toString().contains("603914"))
    }
}
