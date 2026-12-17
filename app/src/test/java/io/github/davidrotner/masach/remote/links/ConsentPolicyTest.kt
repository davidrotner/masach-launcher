package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConsentPolicyTest {
    private val config = LinkPolicyConfig(guestApprovalMaxAgeMs = 1_000L)
    private val policy = LinkConsentPolicy(config)
    private val fingerprint = parseLink("https://media.example.com/videos/synthetic.mp4").fingerprint()

    private fun evaluate(
        command: LinkOpenCommand,
        state: ReceiverLinkState = homeState(),
        approval: PhysicalApprovalState = PhysicalApprovalState.NotRequested,
        nowMs: Long = 2_000L,
        handlingStartedAtMs: Long = 2_000L,
        fp: LinkFingerprint = fingerprint
    ) = policy.evaluate(command, state, approval, fp, nowMs, handlingStartedAtMs)

    private fun guestApproved(
        approvedAtMs: Long = 2_000L,
        command: LinkOpenCommand = guestCommand(),
        fp: LinkFingerprint = fingerprint,
        source: PhysicalApprovalSource = PhysicalApprovalSource.PHYSICAL_REMOTE,
        kind: LocalApprovalKind = LocalApprovalKind.GUEST_LINK,
        consumed: Boolean = false
    ) = PhysicalApprovalState.Approved(
        kind = kind,
        source = source,
        requestId = command.requestId,
        fingerprint = fp,
        approvedAtMs = approvedAtMs,
        consumed = consumed
    )

    @Test
    fun ownerSendsOnceWhenHomeForegroundAndFreshWithoutExtraApproval() {
        val result = evaluate(ownerCommand())
        assertEquals(
            LinkConsentResult.Granted(LinkRole.ROOM_OWNER, consumeGuestApproval = false),
            result
        )
        // Owner consent is independent of stale/unrelated physical approval state.
        assertTrue(evaluate(ownerCommand(), approval = PhysicalApprovalState.Rejected) is LinkConsentResult.Granted)
        assertTrue(evaluate(ownerCommand(), approval = PhysicalApprovalState.Expired) is LinkConsentResult.Granted)
    }

    @Test
    fun familyRemoteAndRoleApprovalMismatchesAreRejected() {
        val family = evaluate(ownerCommand().copy(role = LinkRole.FAMILY_REMOTE))
        val rejectedFamily = family as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.ROLE_NOT_ALLOWED, rejectedFamily.rejection.reason)
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, rejectedFamily.rejection.commandRejectionCode)

        val ownerPhysical = evaluate(ownerCommand(approvalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM))
        assertEquals(
            LinkRejectionReason.APPROVAL_MODE_MISMATCH,
            (ownerPhysical as LinkConsentResult.Rejected).rejection.reason
        )
        assertEquals(CommandRejectionCode.INVALID_PARAMS, ownerPhysical.rejection.commandRejectionCode)

        val guestNone = evaluate(guestCommand(approvalMode = LinkApprovalMode.NONE))
        assertEquals(
            LinkRejectionReason.APPROVAL_MODE_MISMATCH,
            (guestNone as LinkConsentResult.Rejected).rejection.reason
        )
    }

    @Test
    fun guestRequiresPhysicalPerItemApprovalAndChallengeIsRedacted() {
        val command = guestCommand()
        val initial = evaluate(command)
        val requires = initial as LinkConsentResult.RequiresGuestApproval
        assertEquals(command.requestId, requires.challenge.requestId)
        assertEquals(fingerprint, requires.challenge.fingerprint)
        assertEquals(2_000L, requires.challenge.requestedAtMs)
        assertFalse(requires.challenge.toString().contains("example.com"))
        assertFalse(requires.challenge.toString().contains("https://"))
        assertFalse(requires.challenge.toString().contains(fingerprint.hex))
        assertTrue(evaluate(command, approval = PhysicalApprovalState.Pending) is LinkConsentResult.RequiresGuestApproval)
    }

    @Test
    fun guestPhysicalApprovalGrantsOnceOnlyAndMustBindRequestAndFingerprint() {
        val command = guestCommand()
        val approval = guestApproved(command = command)
        val granted = evaluate(command, approval = approval, nowMs = 2_500L, handlingStartedAtMs = 2_000L)
        assertEquals(
            LinkConsentResult.Granted(LinkRole.GUEST_SHARE, consumeGuestApproval = true),
            granted
        )
        assertEquals(
            LinkRejectionReason.GUEST_APPROVAL_CONSUMED,
            (evaluate(
                command,
                approval = approval.markedConsumed(),
                nowMs = 2_500L,
                handlingStartedAtMs = 2_000L
            ) as LinkConsentResult.Rejected).rejection.reason
        )

        val otherFingerprint = parseLink("https://media.example.com/other.mp4").fingerprint()
        val badBinding = evaluate(
            command,
            approval = guestApproved(command = command, fp = otherFingerprint),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_BINDING_MISMATCH, badBinding.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_REJECTED, badBinding.rejection.failureCode)

        val otherRequest = guestCommand(requestId = "req_synthetic_guest_other")
        val badRequest = evaluate(
            command,
            approval = guestApproved(command = otherRequest),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_BINDING_MISMATCH, badRequest.rejection.reason)
    }

    @Test
    fun networkCommandCanNeverApproveGuestItem() {
        val command = guestCommand()
        val network = evaluate(
            command,
            approval = guestApproved(command = command, source = PhysicalApprovalSource.NETWORK_COMMAND),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL, network.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_REJECTED, network.rejection.failureCode)
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, network.rejection.commandRejectionCode)

        val wrongKind = evaluate(
            command,
            approval = guestApproved(command = command, kind = LocalApprovalKind.SCREENSHOT),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_REJECTED, wrongKind.rejection.reason)
    }

    @Test
    fun guestApprovalRejectedExpiredOrFutureIsRejected() {
        val command = guestCommand()
        val rejectedState = evaluate(command, approval = PhysicalApprovalState.Rejected) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_REJECTED, rejectedState.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_REJECTED, rejectedState.rejection.failureCode)
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, rejectedState.rejection.commandRejectionCode)

        val expiredState = evaluate(command, approval = PhysicalApprovalState.Expired) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_EXPIRED, expiredState.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_EXPIRED, expiredState.rejection.failureCode)
        assertEquals(CommandRejectionCode.APPROVAL_EXPIRED, expiredState.rejection.commandRejectionCode)

        val stale = evaluate(
            command,
            approval = guestApproved(command = command, approvedAtMs = 2_000L),
            nowMs = 3_001L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_EXPIRED, stale.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_EXPIRED, stale.rejection.failureCode)

        val future = evaluate(
            command,
            approval = guestApproved(command = command, approvedAtMs = 3_000L),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_FUTURE, future.rejection.reason)

        val beforeHandling = evaluate(
            command,
            approval = guestApproved(command = command, approvedAtMs = 1_500L),
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_EXPIRED, beforeHandling.rejection.reason)
    }

    @Test
    fun commandFreshnessAndExpiryWindowAreEnforced() {
        val command = ownerCommand(issuedAtMs = 1_000L, expiresAtMs = 11_000L)
        val early = evaluate(command, nowMs = 999L, handlingStartedAtMs = 999L) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.COMMAND_NOT_YET_VALID, early.rejection.reason)
        assertEquals(CommandRejectionCode.INVALID_PARAMS, early.rejection.commandRejectionCode)

        val expired = evaluate(command, nowMs = 11_000L, handlingStartedAtMs = 11_000L) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.COMMAND_EXPIRED, expired.rejection.reason)
        assertEquals(CommandRejectionCode.EXPIRED, expired.rejection.commandRejectionCode)

        val tooLong = ownerCommand(issuedAtMs = 1_000L, expiresAtMs = 11_001L)
        val invalidWindow = evaluate(tooLong, nowMs = 2_000L, handlingStartedAtMs = 2_000L) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.COMMAND_EXPIRY_INVALID, invalidWindow.rejection.reason)
        assertEquals(CommandRejectionCode.INVALID_PARAMS, invalidWindow.rejection.commandRejectionCode)

        val backwards = ownerCommand(issuedAtMs = 1_000L, expiresAtMs = 1_000L)
        assertEquals(
            LinkRejectionReason.COMMAND_EXPIRY_INVALID,
            (evaluate(backwards, nowMs = 1_000L, handlingStartedAtMs = 1_000L) as LinkConsentResult.Rejected).rejection.reason
        )

        val timeTravel = evaluate(command, nowMs = 1_999L, handlingStartedAtMs = 2_000L) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.COMMAND_NOT_YET_VALID, timeTravel.rejection.reason)
    }

    @Test
    fun guestApprovalMayArriveAfterCommandExpiryIfHandlingStartedInTime() {
        val command = guestCommand(issuedAtMs = 1_000L, expiresAtMs = 11_000L)
        val initial = evaluate(command, nowMs = 2_000L, handlingStartedAtMs = 2_000L)
        assertTrue(initial is LinkConsentResult.RequiresGuestApproval)
        val approved = guestApproved(command = command, approvedAtMs = 12_000L)
        val granted = evaluate(
            command,
            approval = approved,
            nowMs = 12_200L,
            handlingStartedAtMs = 2_000L
        )
        assertEquals(
            LinkConsentResult.Granted(LinkRole.GUEST_SHARE, consumeGuestApproval = true),
            granted
        )
        // Owner handling that started in time also remains valid after expiry.
        assertTrue(
            evaluate(
                ownerCommand(),
                nowMs = 12_000L,
                handlingStartedAtMs = 2_000L
            ) is LinkConsentResult.Granted
        )
    }

    @Test
    fun foregroundAndApprovalModalStateAreEnforced() {
        val command = ownerCommand()
        val notHome = listOf(
            ForegroundState.EXTERNAL_APP,
            ForegroundState.BUILTIN_PLAYER,
            ForegroundState.SCREEN_OFF,
            ForegroundState.UNKNOWN
        )
        for (foreground in notHome) {
            val result = evaluate(command, state = homeState().copy(foreground = foreground)) as LinkConsentResult.Rejected
            assertEquals(LinkRejectionReason.NOT_FOREGROUND, result.rejection.reason)
            assertEquals(LinkFailureCode.NOT_FOREGROUND, result.rejection.failureCode)
            assertEquals(CommandRejectionCode.NOT_FOREGROUND, result.rejection.commandRejectionCode)
        }
        val paused = evaluate(command, state = homeState().copy(remoteStatus = RemoteControlStatus.PAUSED))
            as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.NOT_FOREGROUND, paused.rejection.reason)
        val ended = evaluate(command, state = homeState().copy(remoteStatus = RemoteControlStatus.ENDED))
            as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.NOT_FOREGROUND, ended.rejection.reason)
        val notAccepting = evaluate(command, state = homeState().copy(acceptingCommands = false))
            as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.NOT_FOREGROUND, notAccepting.rejection.reason)

        val modal = evaluate(
            command,
            state = homeState().copy(localApprovalActive = true, localApprovalKind = LocalApprovalKind.GUEST_LINK)
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.APPROVAL_MODAL_ACTIVE, modal.rejection.reason)
        assertEquals(LinkFailureCode.APPROVAL_MODAL_ACTIVE, modal.rejection.failureCode)
        assertEquals(CommandRejectionCode.APPROVAL_MODAL_ACTIVE, modal.rejection.commandRejectionCode)

        val modalForeground = evaluate(
            command,
            state = homeState().copy(foreground = ForegroundState.APPROVAL_MODAL)
        ) as LinkConsentResult.Rejected
        assertEquals(LinkRejectionReason.APPROVAL_MODAL_ACTIVE, modalForeground.rejection.reason)
    }
}
