package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingControllerGrantsTest {
    private fun openGrantsLoaded(h: ControllerHarness): PairingUiState.Grants {
        h.controller.refresh()
        val command = openGrants(h.controller)
        h.controller.runBlocking(command)
        return h.controller.state.value as PairingUiState.Grants
    }

    private fun focusRevokeConfirm(h: ControllerHarness): PairingUiState.Grants {
        val before = h.controller.state.value as PairingUiState.Grants
        if (before.confirm == null && before.focus.area == GrantsArea.Actions) {
            // Actions -> Up moves to the last active grant row.
            h.controller.key(PairingKey.Up)
        }
        h.controller.key(PairingKey.Ok)
        val state = h.controller.state.value as PairingUiState.Grants
        assertTrue(state.confirm?.kind is GrantsConfirmKind.Revoke)
        return state
    }

    private fun focusUnpairConfirm(h: ControllerHarness): PairingUiState.Grants {
        var guard = 0
        while (true) {
            check(guard++ < 20)
            val state = h.controller.state.value as PairingUiState.Grants
            if (state.confirm != null) break
            if (state.focus.area != GrantsArea.Actions) {
                h.controller.key(PairingKey.Down)
                continue
            }
            if (state.focus.index < 1) {
                h.controller.key(PairingKey.Left)
            } else if (state.focus.index > 1) {
                h.controller.key(PairingKey.Right)
            } else {
                h.controller.key(PairingKey.Ok)
                break
            }
        }
        val state = h.controller.state.value as PairingUiState.Grants
        assertEquals(GrantsConfirmKind.Unpair, state.confirm?.kind)
        assertEquals(1, state.confirm?.focus) // safe default cancel
        return state
    }

    @Test
    fun grantsLoadShowsActiveAndKeepsUnpairReachableAfterLoadFailure() {
        val h = harness(paired = samplePaired())
        val state = openGrantsLoaded(h)
        assertEquals(1, h.grants.listCalls)
        assertEquals(1, state.grants.size)
        assertTrue(state.grants.single().active)
        assertEquals("grant_00000001", state.grants.single().grantId)
        assertFalse(state.loading)

        val failed = harness(paired = samplePaired())
        failed.grants.listError = pairingFailure(PairingFailureReason.NETWORK_UNAVAILABLE)
        val failedState = openGrantsLoaded(failed)
        assertTrue(failedState.grants.isEmpty())
        assertEquals(GrantsArea.Actions, failedState.focus.area)
        assertEquals(0, failedState.focus.index)
        assertEquals(
            PairingFailureReason.NETWORK_UNAVAILABLE.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            failedState.message!!.text,
        )
        assertEquals("סלון", failedState.paired.roomName)

        // Local unpair is still possible without server access.
        val confirm = focusUnpairConfirm(failed)
        assertEquals(1, confirm.confirm!!.focus)
    }

    @Test
    fun grantsLoadRejectsDuplicateGrantIdsAsInvalidResponse() {
        val h = harness(paired = samplePaired())
        h.grants.listResult = listOf(sampleGrant("grant_00000001"), sampleGrant("grant_00000001"))
        val state = openGrantsLoaded(h)
        assertTrue(state.grants.isEmpty())
        assertEquals(
            PairingFailureReason.INVALID_RESPONSE.hebrewMessage,
            state.message!!.text,
        )
    }

    @Test
    fun revokeConfirmDefaultsToCancelAndRequiresExplicitConfirm() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        focusRevokeConfirm(h)
        // Default focus is 1 = cancel/back on the left.
        val state = h.controller.state.value as PairingUiState.Grants
        assertEquals(1, state.confirm!!.focus)
        assertEquals(PairingKey.Ok.let { h.controller.key(it) }, null)
        val afterCancel = h.controller.state.value as PairingUiState.Grants
        assertNull(afterCancel.confirm)
        assertTrue(h.grants.revokeCalls.isEmpty())
        assertFalse(afterCancel.busy)

        // Back also cancels the confirmation without revoking.
        focusRevokeConfirm(h)
        h.controller.key(PairingKey.Back)
        assertNull((h.controller.state.value as PairingUiState.Grants).confirm)
        assertTrue(h.grants.revokeCalls.isEmpty())

        // Explicit Right moves to confirm (focus 0), then OK emits the revoke.
        focusRevokeConfirm(h)
        h.controller.key(PairingKey.Right)
        assertEquals(0, (h.controller.state.value as PairingUiState.Grants).confirm!!.focus)
        val command = h.controller.key(PairingKey.Ok)
        assertEquals(PairingCommand.RevokeGrant("grant_00000001"), command)
        val busy = h.controller.state.value as PairingUiState.Grants
        assertTrue(busy.busy)
        assertNull(busy.confirm)
        // Busy state ignores keys, preventing duplicate destructive commands.
        assertNull(h.controller.key(PairingKey.Ok))
        assertNull(h.controller.key(PairingKey.Back))
        h.controller.runBlocking(command!!)
        assertEquals(listOf("grant_00000001"), h.grants.revokeCalls.toList())
        val done = h.controller.state.value as PairingUiState.Grants
        assertFalse(done.busy)
        assertFalse(done.grants.single().active)
        assertEquals(TEST_NOW, done.grants.single().revokedAt)
        assertEquals(PairingMessageKind.Success, done.message!!.kind)
        assertTrue(done.message!!.text.contains("בוטלה"))
        assertEquals(GrantsArea.Actions, done.focus.area)
    }

    @Test
    fun revokeFailureIsTruthfulAndDoesNotClaimTheGrantWasRevoked() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        focusRevokeConfirm(h)
        h.controller.key(PairingKey.Right)
        val command = h.controller.key(PairingKey.Ok) as PairingCommand.RevokeGrant
        h.grants.revokeError = pairingFailure(PairingFailureReason.RATE_LIMITED)
        h.controller.runBlocking(command)
        val done = h.controller.state.value as PairingUiState.Grants
        assertFalse(done.busy)
        assertTrue(done.grants.single().active)
        assertEquals(PairingMessageKind.Error, done.message!!.kind)
        assertEquals(
            PairingFailureReason.RATE_LIMITED.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            done.message!!.text,
        )
    }

    @Test
    fun revokeResponseMismatchedGrantIdIsRejected() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        focusRevokeConfirm(h)
        h.controller.key(PairingKey.Right)
        val command = h.controller.key(PairingKey.Ok) as PairingCommand.RevokeGrant
        h.grants.revokeResult = PairingGrantRevocation(
            grantId = "grant_other0001",
            deviceId = "dev_00000001",
            revokedAt = TEST_NOW,
        )
        h.controller.runBlocking(command)
        val done = h.controller.state.value as PairingUiState.Grants
        assertTrue(done.grants.single().active)
        assertEquals(PairingFailureReason.INVALID_RESPONSE.hebrewMessage, done.message!!.text)
    }

    @Test
    fun unpairConfirmDefaultsToCancelThenUnpairsAndPreservesHomeHooks() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        focusUnpairConfirm(h)
        // Default OK cancels.
        assertEquals(null, h.controller.key(PairingKey.Ok))
        val cancelled = h.controller.state.value as PairingUiState.Grants
        assertNull(cancelled.confirm)
        assertEquals(0, h.repository.unpairCalls)
        assertEquals(listOf(true to "סלון"), h.hooks.statuses)

        // Back cancels too.
        focusUnpairConfirm(h)
        h.controller.key(PairingKey.Back)
        assertNull((h.controller.state.value as PairingUiState.Grants).confirm)
        assertEquals(0, h.repository.unpairCalls)

        // Explicit Right + OK confirms unpair.
        focusUnpairConfirm(h)
        h.controller.key(PairingKey.Right)
        val command = h.controller.key(PairingKey.Ok)
        assertEquals(PairingCommand.Unpair, command)
        assertTrue((h.controller.state.value as PairingUiState.Grants).busy)
        h.controller.runBlocking(command!!)
        assertEquals(1, h.repository.unpairCalls)
        val overview = h.controller.state.value as PairingUiState.Overview
        assertNull(overview.paired)
        assertEquals(PairingMessageKind.Success, overview.message!!.kind)
        assertTrue(overview.message!!.text.contains("מסך הבית"))
        assertTrue(overview.message!!.text.contains("נשמר"))
        assertEquals(listOf(true to "סלון", false to null), h.hooks.statuses)
        assertEquals(listOf(OverviewAction.CONSOLE_PAIRING), overviewActions(overview.paired))
    }

    @Test
    fun unpairFailureIsTruthfulAndKeepsPairingState() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        focusUnpairConfirm(h)
        h.controller.key(PairingKey.Right)
        val command = h.controller.key(PairingKey.Ok) as PairingCommand.Unpair
        h.repository.unpairError = pairingFailure(PairingFailureReason.STORAGE_ERROR)
        h.controller.runBlocking(command)
        val state = h.controller.state.value as PairingUiState.Grants
        assertFalse(state.busy)
        assertEquals("סלון", state.paired.roomName)
        assertEquals(PairingMessageKind.Error, state.message!!.kind)
        assertEquals(
            PairingFailureReason.STORAGE_ERROR.hebrewMessage + " קוד תמיכה: SUP-ABC123",
            state.message!!.text,
        )
        assertEquals(listOf(true to "סלון"), h.hooks.statuses)
    }

    @Test
    fun grantsActionNavigationBackAndRefreshUseRtlDirections() {
        val h = harness(paired = samplePaired())
        openGrantsLoaded(h)
        val initial = h.controller.state.value as PairingUiState.Grants
        assertEquals(GrantsArea.Actions, initial.focus.area)
        assertEquals(0, initial.focus.index)

        h.controller.key(PairingKey.Left)
        assertEquals(1, (h.controller.state.value as PairingUiState.Grants).focus.index)
        h.controller.key(PairingKey.Left)
        assertEquals(2, (h.controller.state.value as PairingUiState.Grants).focus.index)
        h.controller.key(PairingKey.Left)
        assertEquals(2, (h.controller.state.value as PairingUiState.Grants).focus.index)
        h.controller.key(PairingKey.Right)
        h.controller.key(PairingKey.Right)
        assertEquals(0, (h.controller.state.value as PairingUiState.Grants).focus.index)

        val refresh = h.controller.key(PairingKey.Ok)
        assertEquals(PairingCommand.LoadGrants, refresh)
        assertTrue((h.controller.state.value as PairingUiState.Grants).loading)
        h.controller.runBlocking(refresh!!)
        assertEquals(2, h.grants.listCalls)

        // Back action index 2 returns to overview.
        h.controller.key(PairingKey.Left)
        h.controller.key(PairingKey.Left)
        assertEquals(2, (h.controller.state.value as PairingUiState.Grants).focus.index)
        assertEquals(null, h.controller.key(PairingKey.Ok))
        assertTrue(h.controller.state.value is PairingUiState.Overview)

        // Back key also returns to overview.
        val again = harness(paired = samplePaired())
        openGrantsLoaded(again)
        again.controller.key(PairingKey.Back)
        assertTrue(again.controller.state.value is PairingUiState.Overview)
        assertEquals("סלון", (again.controller.state.value as PairingUiState.Overview).paired!!.roomName)
    }

    @Test
    fun grantRoleRoomAndActionsAreRenderedFromContractFields() {
        val h = harness(paired = samplePaired())
        h.grants.listResult = listOf(
            sampleGrant("grant_00000001", role = PairingRole.ROOM_OWNER, roomName = "סלון"),
            sampleGrant(
                "grant_00000002",
                role = PairingRole.GUEST_SHARE,
                roomName = "סלון",
                status = "revoked",
            ),
        )
        val state = openGrantsLoaded(h)
        assertEquals(1, state.activeGrants.size)
        assertEquals(PairingRole.ROOM_OWNER, state.activeGrants.single().role)
        assertEquals("סלון", state.activeGrants.single().roomName)
        assertEquals(listOf("device.read", "remote.control"), state.activeGrants.single().permissions)
    }
}
