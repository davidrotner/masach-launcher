package io.github.davidrotner.masach.remote.links

data class LinkOpenCommand(
    val requestId: String,
    val role: LinkRole,
    val openMode: LinkOpenMode,
    val approvalMode: LinkApprovalMode,
    val issuedAtMs: Long,
    val expiresAtMs: Long
)

data class ReceiverLinkState(
    val foreground: ForegroundState,
    val remoteStatus: RemoteControlStatus,
    val acceptingCommands: Boolean,
    val localApprovalActive: Boolean,
    val localApprovalKind: LocalApprovalKind? = null
)

enum class PhysicalApprovalSource {
    PHYSICAL_REMOTE,
    NETWORK_COMMAND
}

sealed interface PhysicalApprovalState {
    data object NotRequested : PhysicalApprovalState
    data object Pending : PhysicalApprovalState

    data class Approved(
        val kind: LocalApprovalKind,
        val source: PhysicalApprovalSource,
        val requestId: String,
        val fingerprint: LinkFingerprint,
        val approvedAtMs: Long,
        val consumed: Boolean
    ) : PhysicalApprovalState {
        fun markedConsumed(): Approved = copy(consumed = true)
        override fun toString(): String =
            "Approved(kind=$kind, source=$source, requestId=$requestId, consumed=$consumed, redacted)"
    }

    data object Rejected : PhysicalApprovalState
    data object Expired : PhysicalApprovalState
}

/** Non-sensitive ticket that opens the local guest_link physical modal. */
class GuestLinkApprovalChallenge internal constructor(
    val requestId: String,
    val fingerprint: LinkFingerprint,
    val requestedAtMs: Long
) {
    override fun equals(other: Any?): Boolean =
        other is GuestLinkApprovalChallenge &&
            other.requestId == requestId &&
            other.fingerprint == fingerprint &&
            other.requestedAtMs == requestedAtMs

    override fun hashCode(): Int =
        (requestId.hashCode() * 31 + fingerprint.hashCode()) * 31 + requestedAtMs.hashCode()

    override fun toString(): String =
        "GuestLinkApprovalChallenge(requestId=$requestId, requestedAtMs=$requestedAtMs, redacted)"
}

sealed interface LinkConsentResult {
    data class Granted(
        val role: LinkRole,
        val consumeGuestApproval: Boolean
    ) : LinkConsentResult

    data class RequiresGuestApproval(
        val challenge: GuestLinkApprovalChallenge
    ) : LinkConsentResult

    data class Rejected(val rejection: LinkRejection) : LinkConsentResult
}

/**
 * Pure consent gate: role separation (owner vs family vs guest), approval mode,
 * command freshness, foreground/queue-active state, and guest physical-remote
 * per-item approval bound to an in-memory link fingerprint. It never accepts a
 * network command as approval.
 */
class LinkConsentPolicy(private val config: LinkPolicyConfig = LinkPolicyConfig()) {

    fun evaluate(
        command: LinkOpenCommand,
        state: ReceiverLinkState,
        approval: PhysicalApprovalState,
        fingerprint: LinkFingerprint,
        nowMs: Long,
        handlingStartedAtMs: Long = nowMs
    ): LinkConsentResult {
        when (command.role) {
            LinkRole.FAMILY_REMOTE -> return LinkConsentResult.Rejected(
                rejection(
                    LinkRejectionReason.ROLE_NOT_ALLOWED,
                    null,
                    CommandRejectionCode.ACTION_NOT_SUPPORTED
                )
            )
            LinkRole.ROOM_OWNER -> {
                if (command.approvalMode != LinkApprovalMode.NONE) {
                    return mismatch()
                }
            }
            LinkRole.GUEST_SHARE -> {
                if (command.approvalMode != LinkApprovalMode.TV_PHYSICAL_PER_ITEM) {
                    return mismatch()
                }
            }
        }

        // Command expiry is measured to the moment handling began; approval can
        // occur after expiresAt once the local modal was opened in time.
        val expiry = validateFreshness(command, nowMs, handlingStartedAtMs)
        if (expiry != null) return LinkConsentResult.Rejected(expiry)

        if (state.localApprovalActive ||
            state.foreground == ForegroundState.APPROVAL_MODAL ||
            state.remoteStatus == RemoteControlStatus.APPROVAL_MODAL
        ) {
            return LinkConsentResult.Rejected(
                rejection(
                    LinkRejectionReason.APPROVAL_MODAL_ACTIVE,
                    LinkFailureCode.APPROVAL_MODAL_ACTIVE,
                    CommandRejectionCode.APPROVAL_MODAL_ACTIVE
                )
            )
        }
        if (state.foreground != ForegroundState.HOME ||
            state.remoteStatus != RemoteControlStatus.ACTIVE ||
            !state.acceptingCommands
        ) {
            return LinkConsentResult.Rejected(
                rejection(
                    LinkRejectionReason.NOT_FOREGROUND,
                    LinkFailureCode.NOT_FOREGROUND,
                    CommandRejectionCode.NOT_FOREGROUND
                )
            )
        }

        return when (command.role) {
            LinkRole.ROOM_OWNER -> LinkConsentResult.Granted(
                role = LinkRole.ROOM_OWNER,
                consumeGuestApproval = false
            )
            LinkRole.GUEST_SHARE -> evaluateGuest(
                command = command,
                approval = approval,
                fingerprint = fingerprint,
                nowMs = nowMs,
                handlingStartedAtMs = handlingStartedAtMs
            )
            LinkRole.FAMILY_REMOTE -> LinkConsentResult.Rejected(
                rejection(
                    LinkRejectionReason.ROLE_NOT_ALLOWED,
                    null,
                    CommandRejectionCode.ACTION_NOT_SUPPORTED
                )
            )
        }
    }

    private fun validateFreshness(
        command: LinkOpenCommand,
        nowMs: Long,
        handlingStartedAtMs: Long
    ): LinkRejection? {
        if (command.expiresAtMs <= command.issuedAtMs ||
            command.expiresAtMs - command.issuedAtMs > config.openLinkStartExpiryMs
        ) {
            return rejection(
                LinkRejectionReason.COMMAND_EXPIRY_INVALID,
                null,
                CommandRejectionCode.INVALID_PARAMS
            )
        }
        if (handlingStartedAtMs < command.issuedAtMs) {
            return rejection(
                LinkRejectionReason.COMMAND_NOT_YET_VALID,
                null,
                CommandRejectionCode.INVALID_PARAMS
            )
        }
        if (nowMs < handlingStartedAtMs) {
            return rejection(
                LinkRejectionReason.COMMAND_NOT_YET_VALID,
                null,
                CommandRejectionCode.INVALID_PARAMS
            )
        }
        if (handlingStartedAtMs >= command.expiresAtMs) {
            return rejection(
                LinkRejectionReason.COMMAND_EXPIRED,
                null,
                CommandRejectionCode.EXPIRED
            )
        }
        return null
    }

    private fun evaluateGuest(
        command: LinkOpenCommand,
        approval: PhysicalApprovalState,
        fingerprint: LinkFingerprint,
        nowMs: Long,
        handlingStartedAtMs: Long
    ): LinkConsentResult {
        return when (approval) {
        PhysicalApprovalState.NotRequested,
        PhysicalApprovalState.Pending -> LinkConsentResult.RequiresGuestApproval(
            GuestLinkApprovalChallenge(
                requestId = command.requestId,
                fingerprint = fingerprint,
                requestedAtMs = nowMs
            )
        )
        PhysicalApprovalState.Rejected -> LinkConsentResult.Rejected(
            rejection(
                LinkRejectionReason.GUEST_APPROVAL_REJECTED,
                LinkFailureCode.APPROVAL_REJECTED,
                CommandRejectionCode.APPROVAL_REJECTED
            )
        )
        PhysicalApprovalState.Expired -> LinkConsentResult.Rejected(
            rejection(
                LinkRejectionReason.GUEST_APPROVAL_EXPIRED,
                LinkFailureCode.APPROVAL_EXPIRED,
                CommandRejectionCode.APPROVAL_EXPIRED
            )
        )
        is PhysicalApprovalState.Approved -> {
            if (approval.source != PhysicalApprovalSource.PHYSICAL_REMOTE) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
                        LinkFailureCode.APPROVAL_REJECTED,
                        CommandRejectionCode.APPROVAL_REJECTED
                    )
                )
            }
            if (approval.kind != LocalApprovalKind.GUEST_LINK) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_REJECTED,
                        LinkFailureCode.APPROVAL_REJECTED,
                        CommandRejectionCode.APPROVAL_REJECTED
                    )
                )
            }
            if (approval.requestId != command.requestId || approval.fingerprint != fingerprint) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_BINDING_MISMATCH,
                        LinkFailureCode.APPROVAL_REJECTED,
                        CommandRejectionCode.APPROVAL_REJECTED
                    )
                )
            }
            if (approval.consumed) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_CONSUMED,
                        LinkFailureCode.APPROVAL_REJECTED,
                        CommandRejectionCode.APPROVAL_REJECTED
                    )
                )
            }
            if (approval.approvedAtMs > nowMs) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_FUTURE,
                        LinkFailureCode.APPROVAL_REJECTED,
                        CommandRejectionCode.APPROVAL_REJECTED
                    )
                )
            }
            if (approval.approvedAtMs < trimmingLowerBound(command, handlingStartedAtMs) ||
                nowMs - approval.approvedAtMs > config.guestApprovalMaxAgeMs
            ) {
                return LinkConsentResult.Rejected(
                    rejection(
                        LinkRejectionReason.GUEST_APPROVAL_EXPIRED,
                        LinkFailureCode.APPROVAL_EXPIRED,
                        CommandRejectionCode.APPROVAL_EXPIRED
                    )
                )
            }
            LinkConsentResult.Granted(
                role = LinkRole.GUEST_SHARE,
                consumeGuestApproval = true
            )
        }
        }
    }

    private fun trimmingLowerBound(command: LinkOpenCommand, handlingStartedAtMs: Long): Long =
        maxOf(command.issuedAtMs, handlingStartedAtMs)

    private fun mismatch(): LinkConsentResult.Rejected = LinkConsentResult.Rejected(
        rejection(
            LinkRejectionReason.APPROVAL_MODE_MISMATCH,
            null,
            CommandRejectionCode.INVALID_PARAMS
        )
    )
}
