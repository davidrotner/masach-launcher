package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.ui.GridFocus
import java.time.Instant
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingControllerConsoleTest {
    @Test
    fun overviewLoadsUnpairedThenPairedAndNotifiesHome() {
        val unpaired = harness()
        assertTrue((unpaired.controller.state.value as PairingUiState.Overview).loading)
        unpaired.controller.refresh()
        val u = unpaired.controller.state.value as PairingUiState.Overview
        assertFalse(u.loading)
        assertNull(u.paired)
        assertEquals(listOf(OverviewAction.CONSOLE_PAIRING), overviewActions(u.paired))
        assertEquals(listOf(false to null), unpaired.hooks.statuses)

        val paired = harness(paired = samplePaired())
        paired.controller.refresh()
        val p = paired.controller.state.value as PairingUiState.Overview
        assertNotNull(p.paired)
        assertEquals("סלון", p.paired!!.roomName)
        assertEquals("hub.example.com", p.paired!!.serverHost)
        assertEquals(
            listOf(OverviewAction.PHONE_PAIRING, OverviewAction.GRANTS_AND_UNPAIR),
            overviewActions(p.paired),
        )
        assertEquals(listOf(true to "סלון"), paired.hooks.statuses)

        paired.controller.key(PairingKey.Back)
        assertEquals(1, paired.closed.size)
    }

    @Test
    fun overviewLoadErrorIsTruthfulAndDoesNotClaimPaired() {
        val h = harness()
        h.repository.loadError = pairingFailure(PairingFailureReason.STORAGE_ERROR)
        h.controller.refresh()
        val state = h.controller.state.value as PairingUiState.Overview
        assertNull(state.paired)
        assertEquals(PairingMessageKind.Error, state.message!!.kind)
        assertEquals(PairingFailureReason.STORAGE_ERROR.hebrewMessage + " קוד תמיכה: SUP-ABC123", state.message!!.text)
        assertTrue(h.hooks.statuses.isEmpty())
    }

    @Test
    fun hubHostnameNormalizationUsesHttpsOwnerOriginRules() {
        assertEquals("https://hub.example.com", normalizeHubOrigin("hub.example.com"))
        assertEquals("https://hub.example.com", normalizeHubOrigin("https://HUB.example.com/"))
        assertEquals("https://hub.example.com:8443", normalizeHubOrigin("hub.example.com:8443"))
        assertEquals("hub.example.com:8443", hubDisplayHost("https://hub.example.com:8443"))
        for (bad in listOf(
            "",
            "http://hub.example.com",
            "https://192.168.1.5",
            "localhost",
            "https://hub.example.com?x=1",
            "https://hub.example.com/path",
            "https://user@hub.example.com",
            "hub example.com",
            "https://[::1]",
        )) {
            try {
                normalizeHubOrigin(bad)
                throw AssertionError("expected rejection for $bad")
            } catch (e: PairingException) {
                assertEquals(PairingFailureReason.HTTPS_REQUIRED, e.reason)
            }
        }
    }

    @Test
    fun hostEntryRejectsInvalidAndEmptyWithoutNetwork() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        assertTrue(h.controller.state.value is PairingUiState.ConsoleHost)

        // Submit immediately with an empty draft.
        hostAction(h.controller, HostAction.Submit)
        h.controller.key(PairingKey.Ok)
        val empty = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals("יש להזין שם שרת.", empty.message!!.text)
        assertTrue(h.console.lastStartCode == null)

        submitHostname(h.controller, "localhost")
        val invalid = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(PairingFailureReason.HTTPS_REQUIRED.hebrewMessage, invalid.message!!.text)
        submitHostname(h.controller, "hub.example.com")
        val code = h.controller.state.value as PairingUiState.ConsoleCode
        assertEquals("hub.example.com", code.hostInput)
        assertEquals("https://hub.example.com", code.serverBaseUrl)
        assertEquals(0, code.codeLength)
    }

    @Test
    fun consoleClaimPendingApprovedCompletesAndNotifiesHome() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        assertFalse(command.toString().contains("12345678"))
        assertTrue(command.toString().contains("<redacted>"))
        assertEquals("12345678", String(command.code))
        assertTrue(h.controller.state.value is PairingUiState.ConsoleStarting)

        h.controller.runBlocking(command)
        assertTrue(command.code.all { it == '\u0000' })
        assertEquals("https://hub.example.com", h.console.lastStartBaseUrl)
        assertEquals("12345678", h.console.lastStartCode)
        assertEquals("1.1.0", h.console.lastStartInfo!!.versionName)
        val pending = h.controller.state.value as PairingUiState.ConsolePending
        assertEquals("654321", pending.verificationNumber)
        assertEquals(TEST_NOW.plusSeconds(120), pending.expiresAt)
        assertFalse(pending.toString().contains("12345678"))

        h.console.pollOutcomes += PairingConsolePoll.Pending("654321", TEST_NOW.plusSeconds(90))
        h.controller.runBlocking(PairingCommand.PollConsoleClaim)
        val updated = h.controller.state.value as PairingUiState.ConsolePending
        assertEquals(TEST_NOW.plusSeconds(90), updated.expiresAt)

        h.console.pollOutcomes += PairingConsolePoll.Approved
        h.controller.runBlocking(PairingCommand.PollConsoleClaim)
        assertEquals(1, h.console.completeCalls)
        val approved = h.controller.state.value as PairingUiState.ConsoleApproved
        assertEquals("סלון", approved.paired.roomName)
        assertEquals(listOf(false to null, true to "סלון"), h.hooks.statuses)

        h.controller.key(PairingKey.Ok)
        val overview = h.controller.state.value as PairingUiState.Overview
        assertEquals("סלון", overview.paired!!.roomName)
        assertEquals(
            listOf(OverviewAction.PHONE_PAIRING, OverviewAction.GRANTS_AND_UNPAIR),
            overviewActions(overview.paired),
        )
    }

    @Test
    fun consolePollRejectsExtendedExpiryAndNeverCompletes() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        h.controller.runBlocking(command)
        h.console.pollOutcomes += PairingConsolePoll.Pending("654321", TEST_NOW.plusSeconds(121))
        h.controller.runBlocking(PairingCommand.PollConsoleClaim)
        val state = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(PairingFailureReason.INVALID_RESPONSE.hebrewMessage, state.message!!.text)
        assertTrue(h.console.cancelCalls.contains("claim_00000001"))
        assertEquals(0, h.console.completeCalls)
    }

    @Test
    fun consoleRejectedExpiredConsumedAndPollErrorCleanUpTruthfully() {
        val cases = listOf(
            Triple(
                PairingConsolePoll.Rejected,
                null,
                PairingFailureReason.CLAIM_REJECTED.hebrewMessage,
            ),
            Triple(
                PairingConsolePoll.Expired,
                null,
                PairingFailureReason.CLAIM_EXPIRED.hebrewMessage,
            ),
            Triple(
                PairingConsolePoll.Consumed,
                null,
                PairingFailureReason.CLAIM_CONSUMED.hebrewMessage,
            ),
            Triple(
                PairingConsolePoll.Pending("654321", TEST_NOW.plusSeconds(30)),
                pairingFailure(PairingFailureReason.NETWORK_UNAVAILABLE),
                PairingFailureReason.NETWORK_UNAVAILABLE.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            ),
        )
        for ((outcome, error, expectedText) in cases) {
            val h = harness()
            h.controller.refresh()
            h.controller.key(PairingKey.Ok)
            val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
            h.controller.runBlocking(command)
            if (error != null) {
                h.console.pollError = error
            } else {
                h.console.pollOutcomes += outcome
            }
            h.controller.runBlocking(PairingCommand.PollConsoleClaim)
            val state = h.controller.state.value as PairingUiState.ConsoleHost
            assertEquals(expectedText, state.message!!.text)
            assertFalse(state.message!!.text.contains("12345678"))
            assertEquals(0, h.console.completeCalls)
            if (error != null) {
                assertTrue(h.console.cancelCalls.contains("claim_00000001"))
            }
        }
    }

    @Test
    fun consoleBackCancellationCleansPendingKeyAndReturnsWithoutGrant() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        h.controller.runBlocking(command)
        val cancel = h.controller.key(PairingKey.Back)
        assertEquals(PairingCommand.CancelConsoleClaim, cancel)
        assertTrue((h.controller.state.value as PairingUiState.ConsolePending).cancelling)
        h.controller.runBlocking(PairingCommand.CancelConsoleClaim)
        val state = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(PairingMessageKind.Info, state.message!!.kind)
        assertTrue(h.console.cancelCalls.contains("claim_00000001"))
        assertEquals(0, h.console.completeCalls)
        assertEquals(listOf(false to null), h.hooks.statuses)
    }

    @Test
    fun consoleTickExpiresPendingAndCleansUp() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        h.controller.runBlocking(command)
        h.clock.now = TEST_NOW.plusSeconds(120)
        h.controller.tickBlocking()
        val state = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(PairingFailureReason.CLAIM_EXPIRED.hebrewMessage, state.message!!.text)
        assertTrue(h.console.cancelCalls.contains("claim_00000001"))
        assertEquals(0, h.console.completeCalls)
    }

    @Test
    fun consoleClaimStartFailureIsTruthfulAndDiscardsNoGrant() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        h.console.startError = pairingFailure(PairingFailureReason.RATE_LIMITED)
        h.controller.runBlocking(command)
        val state = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(
            PairingFailureReason.RATE_LIMITED.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            state.message!!.text,
        )
        assertTrue(command.code.all { it == '\u0000' })
        assertEquals(0, h.console.completeCalls)
        assertEquals(listOf(false to null), h.hooks.statuses)
    }

    @Test
    fun consoleStartingCancelDiscardsLateClaimWithoutEnteringPending() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        assertTrue(h.controller.state.value is PairingUiState.ConsoleStarting)
        h.controller.key(PairingKey.Back)
        val cancelled = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(PairingMessageKind.Info, cancelled.message!!.kind)
        h.controller.runBlocking(command)
        assertTrue(h.console.cancelCalls.contains("claim_00000001"))
        assertTrue(h.controller.state.value is PairingUiState.ConsoleHost)
        assertEquals(0, h.console.completeCalls)
    }

    @Test
    fun consoleCodeIsNeverInUiStateAndBufferWipesRemovedDigits() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        submitHostname(h.controller, "hub.example.com")
        typeCode(h.controller, "12345678")
        val state = h.controller.state.value as PairingUiState.ConsoleCode
        assertEquals(8, state.codeLength)
        assertFalse(state.toString().contains("12345678"))
        assertTrue(maskedConsoleCode(0).contains("·"))
        assertEquals(8, maskedConsoleCode(8).count { it == '●' })

        codeActionFocus(h.controller, CodeAction.Submit)
        val command = h.controller.key(PairingKey.Ok)
        assertTrue(command is PairingCommand.ClaimConsole)
        command as PairingCommand.ClaimConsole
        assertTrue(command.toString().contains("<redacted>"))
        assertFalse(command.toString().contains("12345678"))
        h.controller.runBlocking(command)
        assertTrue(command.code.all { it == '\u0000' })
        assertFalse(h.controller.state.value.toString().contains("12345678"))

        val buffer = PairingCodeBuffer()
        assertTrue(buffer.appendDigit('7'))
        assertTrue(buffer.appendDigit('8'))
        assertTrue(buffer.backspace())
        assertEquals('\u0000', buffer.rawForTest()[1])
        assertFalse(buffer.toString().contains("78"))
        assertFalse(buffer.toString().contains("7"))
        buffer.clear()
        assertTrue(buffer.rawForTest().all { it == '\u0000' })
        assertFalse(buffer.appendDigit('x'))
    }

    @Test
    fun rtlDpadNavigationMovesItemsInVisualDirection() {
        // Host keyboard row index 0 is the rightmost visual key.
        assertEquals(GridFocus(0, 1), moveHostFocus(GridFocus(0, 0), PairingKey.Left))
        assertEquals(GridFocus(0, 0), moveHostFocus(GridFocus(0, 0), PairingKey.Right))
        assertEquals(GridFocus(1, 0), moveHostFocus(GridFocus(0, 0), PairingKey.Down))
        assertEquals(GridFocus(0, 0), moveHostFocus(GridFocus(0, 0), PairingKey.Up))
        assertEquals(HostKey.Char("a"), hostKeyAt(GridFocus(0, 0)))
        // Code keypad row 0 is 1,2,3 (index 0 rightmost).
        assertEquals(CodeKey.Digit("2"), codeKeyAt(moveCodeFocus(GridFocus(0, 0), PairingKey.Left)))
        assertEquals(CodeKey.Digit("1"), codeKeyAt(GridFocus(0, 0)))
        // Typed directions actually update the controller focus.
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        h.controller.key(PairingKey.Left)
        h.controller.key(PairingKey.Down)
        val state = h.controller.state.value as PairingUiState.ConsoleHost
        assertEquals(GridFocus(1, 1), state.focus)
    }

    @Test
    fun gatewayCallsUseInjectedIoDispatcherNotCallerThread() {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "pairing-io-test")
        }
        val dispatcher = executor.asCoroutineDispatcher()
        try {
            val h = harness(paired = samplePaired(), ioDispatcher = dispatcher)
            val caller = Thread.currentThread().name
            runBlocking { h.controller.run(PairingCommand.RefreshOverview) }
            assertTrue(h.repository.lastCallThread!!.startsWith("pairing-io-test"))
            assertFalse(caller == h.repository.lastCallThread)

            h.controller.key(PairingKey.Left)
            val loadGrants = h.controller.key(PairingKey.Ok)
            assertTrue(loadGrants is PairingCommand.LoadGrants)
            runBlocking { h.controller.run(loadGrants!!) }
            assertTrue(h.grants.lastCallThread!!.startsWith("pairing-io-test"))
        } finally {
            dispatcher.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun disposeCleansPendingConsoleWork() {
        val h = harness()
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = startConsoleClaim(h.controller, "hub.example.com", "12345678")
        h.controller.runBlocking(command)
        h.controller.dispose()
        assertEquals(1, h.console.cleanupCalls)
        assertEquals(1, h.phone.cleanupCalls)
        assertNull(h.controller.onKey(PairingKey.Ok))
    }
}
