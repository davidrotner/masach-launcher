package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingDecisionResult
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PairingTransport
import io.github.davidrotner.masach.remote.pairing.PendingBrowserClaim
import io.github.davidrotner.masach.remote.pairing.PhysicalApprovalState
import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvPairingSession
import io.github.davidrotner.masach.remote.pairing.TvPairingSessionStatus
import io.github.davidrotner.masach.remote.pairing.TvPairingSessions
import java.time.Clock
import java.time.Instant

sealed interface TrialOwnerPairingPoll {
    data class Waiting(val sessionStatus: TvPairingSessionStatus) : TrialOwnerPairingPoll
    data class ClaimPending(
        val sessionStatus: TvPairingSessionStatus,
        val claim: PendingBrowserClaim,
    ) : TrialOwnerPairingPoll
    data class Closed(
        val status: String,
        val reason: PairingFailureReason? = null,
    ) : TrialOwnerPairingPoll
}

/**
 * Trial-only owner-phone pairing session over the paired TV mTLS identity.
 * A browser claim is approved/rejected only from the local physical modal by
 * explicit OK/Back; dismissal sends no decision. Cancellation, expiry and
 * revocation clear local state and never leave an active approval modal.
 */
class TrialOwnerPairingController(
    private val clock: Clock,
    val config: PairingConfig = PairingConfig(),
    private val approvalHost: PairingApprovalHost? = null,
    private val lanRoute: TrialLanRoute? = TrialLanRoute.fromBuildConfig(),
    private val transportFactory: (TvClientIdentity, PairingConfig) -> PairingTransport = { identity, config ->
        TrialPairingTransport(identity.serverOrigin, config, identity.keyManager, lanRoute)
    },
) {
    private var sessions: TvPairingSessions? = null
    private var session: TvPairingSession? = null
    private var activeClaim: PendingBrowserClaim? = null

    fun currentSession(): TvPairingSession? = session

    fun hasActiveClaim(): Boolean = activeClaim != null

    fun createSession(
        identity: TvClientIdentity,
        role: PairingRole = PairingRole.ROOM_OWNER,
    ): TvPairingSession {
        cancelLocal()
        val transport = transportFactory(identity, config)
        val createdSessions = TvPairingSessions(transport, clock, config, approvalHost)
        val created = createdSessions.createSession(role)
        sessions = createdSessions
        session = created
        return created
    }

    fun poll(): TrialOwnerPairingPoll {
        val currentSessions = sessions ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        val current = session ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        val now = Instant.now(clock)
        if (current.isExpired(now)) {
            cancelLocal()
            return TrialOwnerPairingPoll.Closed("expired", PairingFailureReason.CLAIM_EXPIRED)
        }
        val status = try {
            currentSessions.getSessionStatus(current)
        } catch (error: PairingException) {
            if (error.reason in TERMINAL_REASONS) {
                cancelLocal()
                return TrialOwnerPairingPoll.Closed(
                    if (error.reason == PairingFailureReason.CLAIM_EXPIRED) "expired" else "closed",
                    error.reason,
                )
            }
            throw error
        }
        if (!status.isOpen) {
            val statusName = status.status
            cancelLocal()
            return TrialOwnerPairingPoll.Closed(
                statusName,
                if (statusName == "expired") PairingFailureReason.CLAIM_EXPIRED else null,
            )
        }
        val claim = status.claims.firstOrNull()
        return if (claim == null) {
            TrialOwnerPairingPoll.Waiting(status)
        } else {
            TrialOwnerPairingPoll.ClaimPending(status, claim)
        }
    }

    fun presentClaim(claim: PendingBrowserClaim): PhysicalApprovalState.Active {
        val currentSessions = sessions ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        val current = session ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        val active = currentSessions.presentForPhysicalApproval(current, claim)
        activeClaim = claim
        return active
    }

    fun approveActive(): PairingDecisionResult = decideActive(PhysicalRemoteEvent.OK)

    fun rejectActive(): PairingDecisionResult = decideActive(PhysicalRemoteEvent.BACK)

    fun dismissActive() {
        val currentSessions = sessions
        activeClaim = null
        currentSessions?.dismissLocalModal()
    }

    fun expireIfNeeded(): PhysicalApprovalState? {
        val currentSessions = sessions ?: return null
        val state = currentSessions.expireIfNeeded()
        if (state !is PhysicalApprovalState.Active) {
            activeClaim = null
        }
        return state
    }

    fun cancelLocal() {
        val currentSessions = sessions
        activeClaim = null
        sessions = null
        session = null
        runCatching { currentSessions?.dismissLocalModal() }
    }

    private fun decideActive(event: PhysicalRemoteEvent): PairingDecisionResult {
        val currentSessions = sessions ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        return try {
            currentSessions.onPhysicalRemoteEvent(event)
        } finally {
            activeClaim = null
        }
    }

    private companion object {
        val TERMINAL_REASONS: Set<PairingFailureReason> = setOf(
            PairingFailureReason.CLAIM_EXPIRED,
            PairingFailureReason.CLAIM_REJECTED,
            PairingFailureReason.CLAIM_CONSUMED,
            PairingFailureReason.APPROVAL_EXPIRED,
            PairingFailureReason.INVALID_RESPONSE,
            PairingFailureReason.IDENTITY_INVALID,
            PairingFailureReason.PROTOCOL_MISMATCH,
            PairingFailureReason.HTTP_ERROR,
        )
    }
}
