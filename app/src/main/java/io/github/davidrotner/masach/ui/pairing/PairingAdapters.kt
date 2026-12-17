package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo

/**
 * Narrow injectable seams over the real pairing facilities. Production
 * implementations live in PairingProductionAdapters.kt and delegate every
 * network/Keystore/storage operation to `io.github.davidrotner.masach.remote.pairing`.
 *
 * All methods are blocking; [PairingController] always invokes them on its
 * injected IO dispatcher (except the purely local main-thread hook paths that
 * are documented below), and tests inject synthetic gateways without network,
 * Keystore or Android framework dependencies.
 */

internal interface PairingRepositoryGateway {
    /** Loads and re-validates the current local record; returns null if unpaired. */
    fun loadCurrent(): PairingPairedInfo?

    /** Deletes the local Keystore key and pairing record. Never touches Home. */
    fun unpair()
}

internal interface PairingConsoleGateway {
    /**
     * Creates a pending TV Keystore key, requests a challenge and submits the
     * console invitation code. Must discard the pending key if any step fails.
     */
    fun startClaim(
        serverBaseUrl: String,
        code: String,
        tvInfo: TvVersionInfo,
    ): PairingConsoleClaimInfo

    /**
     * Polls the pending console claim. On [PairingConsolePoll.Approved] the
     * adapter keeps the verified enrollment and its key in private state until
     * [completeClaim] or [cancelClaim]. [PairingConsolePoll.Rejected],
     * `Expired` and `Consumed` must already discard the pending key.
     */
    fun pollClaim(claimId: String): PairingConsolePoll

    /**
     * Persists the verified enrollment from a previous Approved poll and
     * removes pending state. On failure it discards the pending key.
     */
    fun completeClaim(claimId: String): PairingPairedInfo

    /** Cancels/expires a local claim and discards the pending key. Idempotent. */
    fun cancelClaim(claimId: String)

    /** Best-effort cleanup of every pending key; used on screen dispose. */
    fun cleanup()
}

internal interface PairingPhoneGateway {
    /**
     * Creates a browser pairing session over the current TV mTLS identity.
     * The adapter retains the real session object and its code privately.
     */
    fun createSession(role: PairingRole): PhoneSessionView

    /** Authoritative mTLS GET of session status and pending physical claims. */
    fun getSessionStatus(sessionId: String): PhoneSessionStatusInfo

    /**
     * Opens the local physical approval modal through the real sessions state
     * machine, invoking the Home approval hook synchronously before returning.
     * Purely local (no network); called on the controller's caller context.
     */
    fun presentForPhysicalApproval(sessionId: String, claimId: String): PhoneApprovalInfo

    /**
     * Sends the physical decision over mTLS. Only the controller's local key
     * path supplies [PhysicalRemoteEvent.OK]/[PhysicalRemoteEvent.BACK].
     */
    fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent): PhoneDecisionInfo

    /** Local expiry tick; closes the real modal and notifies the host. */
    fun expireApprovalIfNeeded(): PhoneApprovalExpiry

    /** Local modal dismissal without a server decision. */
    fun dismissLocalApproval()

    /** Discards local session/code state. Idempotent. */
    fun discardSession(sessionId: String)

    /** Best-effort cleanup of any active modal/session; used on dispose. */
    fun cleanup()
}

internal interface PairingGrantsGateway {
    /** Lists grants for the paired device over mTLS. */
    fun listGrants(): List<PairingGrantView>

    /** Revokes one browser grant immediately and idempotently over mTLS. */
    fun revokeGrant(grantId: String): PairingGrantRevocation
}

internal data class PairingGateways(
    val repository: PairingRepositoryGateway,
    val console: PairingConsoleGateway,
    val phone: PairingPhoneGateway,
    val grants: PairingGrantsGateway,
)
