package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingControllerPhoneTest {
    private fun preparePhoneSession(
        h: ControllerHarness,
        role: PairingRole = PairingRole.FAMILY_REMOTE,
    ): PhoneSessionView {
        h.controller.refresh()
        h.controller.key(PairingKey.Ok) // PHONE_PAIRING is the first paired overview action
        while ((h.controller.state.value as PairingUiState.PhoneRole).selectedRole != role) {
            val current = (h.controller.state.value as PairingUiState.PhoneRole).selectedRole
            if (PAIRING_ROLES.indexOf(role) > PAIRING_ROLES.indexOf(current)) {
                h.controller.key(PairingKey.Left)
            } else {
                h.controller.key(PairingKey.Right)
            }
        }
        val view = sampleSession(role = role)
        h.phone.sessionView = view
        h.phone.status = statusFor(view)
        h.phone.approvalInfo = sampleApproval(view)
        val command = h.controller.key(PairingKey.Ok)
        assertTrue(command is PairingCommand.CreatePhoneSession)
        assertEquals(role, (command as PairingCommand.CreatePhoneSession).role)
        h.controller.runBlocking(command)
        return view
    }

    private fun claimArrives(h: ControllerHarness): PhoneSessionView {
        val session = preparePhoneSession(h)
        h.phone.status = statusFor(session, status = "open", claims = listOf(sampleClaim(session)))
        h.phone.approvalInfo = sampleApproval(session)
        h.controller.runBlocking(PairingCommand.PollPhoneSession)
        return session
    }

    @Test
    fun phoneClaimIsApprovedOnTheTvWithoutASecondConfirmation() {
        val h = harness(paired = samplePaired())
        h.phone.decisionInfo = PhoneDecisionInfo("claim_00000001", approved = true, status = "approved", decidedAt = TEST_NOW)
        claimArrives(h)
        assertEquals(1, h.phone.presentCalls)
        assertSame(PhysicalRemoteEvent.OK, h.phone.events.single())
        val outcome = (h.controller.state.value as PairingUiState.PhoneResult).outcome as PhoneOutcome.Approved
        assertEquals("סלון", outcome.roomName)
        assertTrue(h.phone.discardCalls.contains("sess_00000001"))
    }

    @Test
    fun phoneAutoApprovalFailureIsTruthfulAndNeverRetries() {
        val h = harness(paired = samplePaired())
        h.phone.decisionError = pairingFailure(PairingFailureReason.NETWORK_UNAVAILABLE)
        claimArrives(h)
        assertTrue((h.controller.state.value as PairingUiState.PhoneResult).outcome is PhoneOutcome.Failed)
        h.controller.runBlocking(PairingCommand.PollPhoneSession)
        h.controller.tickBlocking()
        assertEquals(1, h.phone.events.size)
    }

    @Test
    fun phoneAutoApprovalInconsistentResponseIsNotReportedAsApproved() {
        val h = harness(paired = samplePaired())
        h.phone.decisionInfo = PhoneDecisionInfo("claim_other0001", approved = true, status = "approved", decidedAt = TEST_NOW)
        claimArrives(h)
        val failed = (h.controller.state.value as PairingUiState.PhoneResult).outcome as PhoneOutcome.Failed
        assertEquals(PairingFailureReason.INVALID_RESPONSE.hebrewMessage, failed.text)
    }

    @Test
    fun phoneRoleDefaultsToFamilyRemoteAndNavigatesInRtl() {
        val h = harness(paired = samplePaired())
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val role = h.controller.state.value as PairingUiState.PhoneRole
        assertEquals(PairingRole.FAMILY_REMOTE, role.selectedRole)
        assertEquals(0, h.phone.createCalls)

        // Roles row is laid out in RTL: index 0 is rightmost, Left moves forward.
        h.controller.key(PairingKey.Left)
        assertEquals(PairingRole.GUEST_SHARE, (h.controller.state.value as PairingUiState.PhoneRole).selectedRole)
        h.controller.key(PairingKey.Right)
        assertEquals(PairingRole.FAMILY_REMOTE, (h.controller.state.value as PairingUiState.PhoneRole).selectedRole)
        h.controller.key(PairingKey.Right)
        assertEquals(PairingRole.ROOM_OWNER, (h.controller.state.value as PairingUiState.PhoneRole).selectedRole)
        val command = h.controller.key(PairingKey.Ok) as PairingCommand.CreatePhoneSession
        assertEquals(PairingRole.ROOM_OWNER, command.role)
        h.phone.sessionView = sampleSession(role = PairingRole.ROOM_OWNER)
        h.phone.status = statusFor(h.phone.sessionView)
        h.phone.approvalInfo = sampleApproval(h.phone.sessionView)
        h.controller.runBlocking(command)
        assertEquals(PairingRole.ROOM_OWNER, h.phone.lastCreatedRole)
        assertTrue(h.controller.state.value is PairingUiState.PhoneSession)

        val back = harness(paired = samplePaired())
        back.controller.refresh()
        back.controller.key(PairingKey.Ok)
        back.controller.key(PairingKey.Back)
        assertTrue(back.controller.state.value is PairingUiState.Overview)
        assertEquals(0, back.phone.createCalls)
    }

    @Test
    fun phoneSessionShowsFixedPairUrlAndSeparateCodeWithoutSecretsInStrings() {
        val h = harness(paired = samplePaired())
        val session = preparePhoneSession(h)
        val state = h.controller.state.value as PairingUiState.PhoneSession
        assertEquals("https://hub.example.com/pair", state.session.fixedUrl)
        assertFalse(state.session.fixedUrl.contains("?"))
        assertFalse(state.session.fixedUrl.contains("#"))
        assertFalse(state.session.fixedUrl.contains(session.code))
        assertEquals("48291736", state.session.code)
        assertEquals("603914", state.session.verificationNumber)
        assertEquals(PairingRole.FAMILY_REMOTE, state.session.role)
        assertEquals(1, h.phone.createCalls)
        assertEquals(PairingRole.FAMILY_REMOTE, h.phone.lastCreatedRole)
        assertFalse(state.session.toString().contains(session.code))
        assertFalse(state.toString().contains(session.code))
        assertFalse(session.toString().contains(session.code))
        assertEquals("48  29  17  36", spacedPhoneCode(session.code))
        assertEquals("6 0 3 9 1 4", spacedMatchingNumber(session.verificationNumber))
    }

    @Test
    fun phoneSessionRejectsNonFixedUrlOrWrongRoleAndDiscards() {
        for (bad in listOf(
            sampleSession(fixedUrl = "http://hub.example.com/pair"),
            sampleSession(fixedUrl = "https://hub.example.com/pair?secret=1"),
            sampleSession(fixedUrl = "https://hub.example.com/other"),
            sampleSession(role = PairingRole.GUEST_SHARE),
        )) {
            val h = harness(paired = samplePaired())
            h.controller.refresh()
            h.controller.key(PairingKey.Ok)
            h.phone.sessionView = bad
            h.phone.status = statusFor(bad)
            h.phone.approvalInfo = sampleApproval(bad)
            val command = h.controller.key(PairingKey.Ok) as PairingCommand.CreatePhoneSession
            h.controller.runBlocking(command)
            val state = h.controller.state.value as PairingUiState.PhoneRole
            assertTrue(state.message!!.kind == PairingMessageKind.Error)
            assertTrue(
                state.message!!.text == PairingFailureReason.INVALID_RESPONSE.hebrewMessage ||
                    state.message!!.text == PairingFailureReason.CLAIM_EXPIRED.hebrewMessage
            )
            assertTrue(h.phone.discardCalls.contains(bad.pairingSessionId))
            assertEquals(0, h.phone.statusCalls)
        }
    }

    @Test
    fun phonePollRejectsMismatchedClaimAndExpiredClaim() {
        val mismatch = harness(paired = samplePaired())
        val session = preparePhoneSession(mismatch)
        val badClaim = sampleClaim(session).copy(verificationNumber = "111111")
        mismatch.phone.status = statusFor(session, claims = listOf(badClaim))
        mismatch.controller.runBlocking(PairingCommand.PollPhoneSession)
        val failed = mismatch.controller.state.value as PairingUiState.PhoneResult
        assertEquals(
            PairingFailureReason.INVALID_RESPONSE.hebrewMessage,
            (failed.outcome as PhoneOutcome.Failed).text,
        )
        assertTrue(mismatch.phone.discardCalls.contains(session.pairingSessionId))
        assertEquals(0, mismatch.phone.presentCalls)

        val expired = harness(paired = samplePaired())
        val session2 = preparePhoneSession(expired)
        val expiredClaim = sampleClaim(session2, expiresAt = TEST_NOW.minusSeconds(1))
        expired.phone.status = statusFor(session2, claims = listOf(expiredClaim))
        expired.controller.runBlocking(PairingCommand.PollPhoneSession)
        val failed2 = expired.controller.state.value as PairingUiState.PhoneResult
        assertEquals(
            PairingFailureReason.CLAIM_EXPIRED.hebrewMessage,
            (failed2.outcome as PhoneOutcome.Failed).text,
        )
        assertEquals(0, expired.phone.presentCalls)
        assertTrue(expired.phone.discardCalls.contains(session2.pairingSessionId))
    }

    @Test
    fun phoneSessionCancelClosedStatusAndPollErrorDiscardTruthfully() {
        val cancel = harness(paired = samplePaired())
        preparePhoneSession(cancel)
        val cancelCommand = cancel.controller.key(PairingKey.Back)
        assertEquals(PairingCommand.CancelPhoneSession, cancelCommand)
        assertTrue((cancel.controller.state.value as PairingUiState.PhoneSession).cancelling)
        cancel.controller.runBlocking(cancelCommand!!)
        val cancelled = cancel.controller.state.value as PairingUiState.PhoneResult
        assertEquals(PairingRole.FAMILY_REMOTE, (cancelled.outcome as PhoneOutcome.Cancelled).role)
        assertTrue(cancel.phone.discardCalls.contains("sess_00000001"))
        assertEquals(0, cancel.phone.statusCalls)

        val closed = harness(paired = samplePaired())
        val closedSession = preparePhoneSession(closed)
        closed.phone.status = statusFor(closedSession, status = "consumed")
        closed.controller.runBlocking(PairingCommand.PollPhoneSession)
        val closedOutcome = (closed.controller.state.value as PairingUiState.PhoneResult).outcome
        assertEquals("consumed", (closedOutcome as PhoneOutcome.Closed).status)
        assertEquals(PairingRole.FAMILY_REMOTE, closedOutcome.role)
        assertTrue(closed.phone.discardCalls.contains("sess_00000001"))
        val (title, _) = phoneOutcomeText(closedOutcome)
        assertTrue(title.contains("כבר אינו פעיל"))

        val error = harness(paired = samplePaired())
        preparePhoneSession(error)
        error.phone.statusError = pairingFailure(PairingFailureReason.NETWORK_UNAVAILABLE)
        error.controller.runBlocking(PairingCommand.PollPhoneSession)
        val failed = (error.controller.state.value as PairingUiState.PhoneResult).outcome as PhoneOutcome.Failed
        assertEquals(
            PairingFailureReason.NETWORK_UNAVAILABLE.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            failed.text,
        )
        assertTrue(error.phone.discardCalls.contains("sess_00000001"))
    }

    @Test
    fun phonePresentFailureIsTruthfulAndDiscardsSession() {
        val h = harness(paired = samplePaired())
        val session = preparePhoneSession(h)
        h.phone.status = statusFor(session, claims = listOf(sampleClaim(session)))
        h.phone.presentError = pairingFailure(PairingFailureReason.CLAIM_EXPIRED)
        h.controller.runBlocking(PairingCommand.PollPhoneSession)
        val failed = (h.controller.state.value as PairingUiState.PhoneResult).outcome as PhoneOutcome.Failed
        assertEquals(
            PairingFailureReason.CLAIM_EXPIRED.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            failed.text,
        )
        assertTrue(h.phone.discardCalls.contains("sess_00000001"))
        assertEquals(0, h.phone.events.size)
    }

    @Test
    fun phoneStartingCancelAndCreateFailureAreTruthfulWithCleanup() {
        val h = harness(paired = samplePaired())
        h.controller.refresh()
        h.controller.key(PairingKey.Ok)
        val command = h.controller.key(PairingKey.Ok) as PairingCommand.CreatePhoneSession
        assertTrue(h.controller.state.value is PairingUiState.PhoneStarting)
        h.controller.key(PairingKey.Back)
        val cancelled = h.controller.state.value as PairingUiState.PhoneRole
        assertEquals(PairingMessageKind.Info, cancelled.message!!.kind)
        h.controller.runBlocking(command)
        assertEquals(1, h.phone.createCalls)
        assertTrue(h.phone.discardCalls.contains("sess_00000001"))
        assertTrue(h.controller.state.value is PairingUiState.PhoneRole)

        val failed = harness(paired = samplePaired())
        failed.controller.refresh()
        failed.controller.key(PairingKey.Ok)
        failed.phone.createError = pairingFailure(PairingFailureReason.HTTPS_REQUIRED)
        val failedCommand = failed.controller.key(PairingKey.Ok) as PairingCommand.CreatePhoneSession
        failed.controller.runBlocking(failedCommand)
        val state = failed.controller.state.value as PairingUiState.PhoneRole
        assertEquals(
            PairingFailureReason.HTTPS_REQUIRED.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            state.message!!.text,
        )
        assertTrue(failed.phone.discardCalls.isEmpty())
        assertEquals(listOf(true to "סלון"), failed.hooks.statuses)
    }

    @Test
    fun phoneSessionCountdownAndTicksDoNotTouchSessionBeforeExpiry() {
        val h = harness(paired = samplePaired())
        preparePhoneSession(h)
        h.clock.now = TEST_NOW.plusSeconds(119)
        h.controller.tickBlocking()
        assertTrue(h.controller.state.value is PairingUiState.PhoneSession)
        assertEquals("0:01", formatCountdown(TEST_NOW.plusSeconds(120), h.clock.now))
        assertTrue(h.phone.discardCalls.isEmpty())
    }
}
