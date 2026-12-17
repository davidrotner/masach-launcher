package io.github.davidrotner.masach.remote.pairing

import java.net.URI
import java.time.Clock
import java.time.Instant

/**
 * UI/integration hook for the local physical approval modal.
 *
 * [onApprovalModalOpened] MUST synchronously pause remote control, clear the
 * network command queue and expose state foreground=approval_modal,
 * remote.status=approval_modal, acceptingCommands=false,
 * localApproval.active=true before the modal accepts physical keys.
 */
interface PairingApprovalHost {
    fun onApprovalModalOpened(kind: String)
    fun onApprovalModalClosed(kind: String, outcome: String)
}

/**
 * Only the physical remote key dispatcher may use these instances. There is
 * deliberately no public constructor and no network/command path that produces
 * a [PhysicalRemoteEvent].
 */
class PhysicalRemoteEvent private constructor(internal val decision: TvClaimDecision) {
    companion object {
        @JvmField
        val OK = PhysicalRemoteEvent(TvClaimDecision.APPROVE)

        @JvmField
        val BACK = PhysicalRemoteEvent(TvClaimDecision.REJECT)
    }
}

sealed interface PhysicalApprovalState {
    data object Idle : PhysicalApprovalState

    data class Active(
        val session: TvPairingSession,
        val claim: PendingBrowserClaim,
        val openedAt: Instant,
        val deadline: Instant,
        val verificationNumber: String,
    ) : PhysicalApprovalState

    data class Decided(
        val claimId: String,
        val decision: TvClaimDecision,
        val decidedAt: Instant,
        val result: PairingDecisionResult,
    ) : PhysicalApprovalState

    data class Expired(val claimId: String, val at: Instant) : PhysicalApprovalState
}

/**
 * Browser pairing session + physical approval state machine for the TV.
 * Every response is lifetime-bounded; the approval decision endpoint is only
 * called from [onPhysicalRemoteEvent].
 */
class TvPairingSessions(
    private val transport: PairingTransport,
    private val clock: Clock,
    val config: PairingConfig = PairingConfig(),
    private val approvalHost: PairingApprovalHost? = null,
) {
    private var approvalState: PhysicalApprovalState = PhysicalApprovalState.Idle
    private var approvalKindOpen = false

    val physicalApprovalState: PhysicalApprovalState
        get() = expireIfNeeded()

    fun createSession(requestedRole: PairingRole): TvPairingSession {
        val body = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
            "requestedRole" to JsonValue.Str(requestedRole.wire),
        )
        val response = transport.execute(
            PairingRequest(
                method = "POST",
                path = "/v1/tv/pairing-sessions",
                body = body,
                requiresMtls = true,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 201)
        val now = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            val sessionId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "pairingSessionId"),
                PairingPatterns.OPAQUE_ID,
            )
            val room = parseRoom(root["room"])
            val responseRole = PairingValidation.requireString(root, "requestedRole")
            if (responseRole != requestedRole.wire) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val code = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "code"),
                PairingPatterns.PAIRING_CODE,
            )
            val verification = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "verificationNumber"),
                PairingPatterns.VERIFICATION_NUMBER,
            )
            val fixedUrl = validateFixedPairUrl(PairingValidation.requireString(root, "fixedUrl"))
            val expiresAt = PairingValidation.requireBoundedDeadline(
                expiresAt = PairingValidation.requireTimestamp(root, "expiresAt"),
                now = now,
                maxLifetime = config.codeTtl,
                skew = config.clockSkew,
                expiredReason = PairingFailureReason.CLAIM_EXPIRED,
            )
            val maxAttempts = root["maxAttempts"]?.let { value ->
                (value as? JsonValue.Num)?.value?.takeIf { it == it.toInt().toDouble() }?.toInt()
            } ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            if (maxAttempts != PairingConst.MAX_ATTEMPTS) {
                throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            return TvPairingSession(
                pairingSessionId = sessionId,
                room = room,
                requestedRole = requestedRole,
                code = code,
                verificationNumber = verification,
                fixedUrl = fixedUrl,
                expiresAt = expiresAt,
                maxAttempts = maxAttempts,
                receivedAt = now,
            )
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    fun getSessionStatus(session: TvPairingSession): TvPairingSessionStatus {
        PairingValidation.requirePattern(session.pairingSessionId, PairingPatterns.OPAQUE_ID)
        val response = transport.execute(
            PairingRequest(
                method = "GET",
                path = "/v1/tv/pairing-sessions/${session.pairingSessionId}",
                requiresMtls = true,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 200)
        val now = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            val sessionId = PairingValidation.requireString(root, "pairingSessionId")
            if (sessionId != session.pairingSessionId) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val status = PairingValidation.requireString(root, "status")
            if (status !in setOf("open", "consumed", "expired", "cancelled")) {
                throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            val expiresAt = PairingValidation.requireTimestamp(root, "expiresAt")
            if (status == "open") {
                if (!expiresAt.isAfter(now)) throw PairingException(PairingFailureReason.CLAIM_EXPIRED)
                if (expiresAt.isAfter(now.plus(config.codeTtl).plus(config.clockSkew)) ||
                    expiresAt.isAfter(session.expiresAt.plus(config.clockSkew))
                ) {
                    throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                }
            } else {
                val latest = now.plus(config.codeTtl).plus(config.clockSkew)
                if (expiresAt.isAfter(latest)) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            val claimValues = (root["claims"] as? JsonValue.Arr)?.values
                ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            if (claimValues.size > 16) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val claims = ArrayList<PendingBrowserClaim>()
            for (value in claimValues) {
                val obj = (value as? JsonValue.Obj)?.values
                    ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                val claimId = PairingValidation.requirePattern(
                    PairingValidation.requireString(obj, "claimId"),
                    PairingPatterns.OPAQUE_ID,
                )
                val roleWire = PairingValidation.requireString(obj, "requestedRole")
                val role = PairingRole.fromWire(roleWire)
                    ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                val room = parseRoom(obj["room"])
                val verification = PairingValidation.requirePattern(
                    PairingValidation.requireString(obj, "verificationNumber"),
                    PairingPatterns.VERIFICATION_NUMBER,
                )
                val claimStatus = PairingValidation.requireString(obj, "status")
                if (claimStatus != "pending_physical_approval") {
                    throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                }
                val claimExpires = PairingValidation.parseTimestamp(PairingValidation.requireString(obj, "expiresAt"))
                if (claimExpires.isAfter(now.plus(config.codeTtl).plus(config.clockSkew))) {
                    throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                }
                if (claimExpires.isAfter(session.expiresAt.plus(config.clockSkew))) {
                    throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                }
                if (room.id != session.room.id || room.name != session.room.name ||
                    role != session.requestedRole || verification != session.verificationNumber
                ) {
                    throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                }
                // Expired pending claims are not actionable and are never shown.
                if (claimExpires.isAfter(now)) {
                    claims.add(
                        PendingBrowserClaim(
                            claimId = claimId,
                            requestedRole = role,
                            room = room,
                            verificationNumber = verification,
                            expiresAt = claimExpires,
                        )
                    )
                }
            }
            return TvPairingSessionStatus(
                pairingSessionId = session.pairingSessionId,
                status = status,
                expiresAt = expiresAt,
                claims = claims,
            )
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    /**
     * Opens the physical approval modal for one pending claim. The modal is
     * bounded to the earlier of the claim/session expiry and
     * [PairingConfig.localApprovalWindow].
     */
    fun presentForPhysicalApproval(
        session: TvPairingSession,
        claim: PendingBrowserClaim,
    ): PhysicalApprovalState.Active {
        expireIfNeeded()
        if (approvalState is PhysicalApprovalState.Active) {
            throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        }
        val now = Instant.now(clock)
        if (!session.expiresAt.isAfter(now)) throw PairingException(PairingFailureReason.CLAIM_EXPIRED)
        if (!claim.expiresAt.isAfter(now)) throw PairingException(PairingFailureReason.CLAIM_EXPIRED)
        if (claim.verificationNumber != session.verificationNumber) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (claim.room.id != session.room.id || claim.room.name != session.room.name ||
            claim.requestedRole != session.requestedRole
        ) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val localDeadline = now.plus(config.localApprovalWindow)
        val deadline = earliest(claim.expiresAt, session.expiresAt, localDeadline)
        if (!deadline.isAfter(now)) throw PairingException(PairingFailureReason.APPROVAL_EXPIRED)
        val active = PhysicalApprovalState.Active(
            session = session,
            claim = claim,
            openedAt = now,
            deadline = deadline,
            verificationNumber = session.verificationNumber,
        )
        approvalState = active
        if (!approvalKindOpen) {
            approvalKindOpen = true
            approvalHost?.onApprovalModalOpened(APPROVAL_KIND)
        }
        return active
    }

    /**
     * Closes an expired modal locally. Safe to call from a periodic UI tick.
     */
    fun expireIfNeeded(): PhysicalApprovalState {
        val active = approvalState as? PhysicalApprovalState.Active ?: return approvalState
        val now = Instant.now(clock)
        if (!active.deadline.isAfter(now) ||
            !active.claim.expiresAt.isAfter(now) ||
            !active.session.expiresAt.isAfter(now)
        ) {
            val expired = PhysicalApprovalState.Expired(active.claim.claimId, now)
            approvalState = expired
            closeModal("expired")
            return expired
        }
        return active
    }

    /**
     * The ONLY path that sends a TV physical approval decision. It requires an
     * active bounded modal and an authentic physical remote event; caller
     * cannot supply verification number or physical confirmation fields.
     */
    fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent): PairingDecisionResult {
        val active = approvalState as? PhysicalApprovalState.Active
            ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        val now = Instant.now(clock)
        if (!active.deadline.isAfter(now) ||
            !active.claim.expiresAt.isAfter(now) ||
            !active.session.expiresAt.isAfter(now)
        ) {
            expireIfNeeded()
            throw PairingException(PairingFailureReason.APPROVAL_EXPIRED)
        }
        val payload = TvPairingDecisionPayload(
            claimId = active.claim.claimId,
            decision = event.decision,
            verificationNumber = active.verificationNumber,
        )
        return try {
            val response = transport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/tv/pairing-claims/${active.claim.claimId}/decision",
                    body = payload.toJson(),
                    requiresMtls = true,
                )
            )
            val root = PairingHttp.parseObject(response, expectedStatus = 200)
            val result = parseDecisionResponse(root, payload)
            approvalState = PhysicalApprovalState.Decided(
                claimId = payload.claimId,
                decision = payload.decision,
                decidedAt = result.decidedAt,
                result = result,
            )
            closeModal(if (payload.decision == TvClaimDecision.APPROVE) "approved" else "rejected")
            result
        } catch (e: PairingException) {
            // The physical decision was attempted; never keep an approval modal
            // open for an unauthorized retry.
            approvalState = PhysicalApprovalState.Expired(active.claim.claimId, Instant.now(clock))
            closeModal("failed")
            throw e
        } catch (e: RuntimeException) {
            approvalState = PhysicalApprovalState.Expired(active.claim.claimId, Instant.now(clock))
            closeModal("failed")
            throw e
        }
    }

    /** Local dismissal (e.g. screen off/background); no server decision is sent. */
    fun dismissLocalModal() {
        val active = approvalState as? PhysicalApprovalState.Active ?: return
        approvalState = PhysicalApprovalState.Expired(active.claim.claimId, Instant.now(clock))
        closeModal("dismissed")
    }

    private fun closeModal(outcome: String) {
        if (approvalKindOpen) {
            approvalKindOpen = false
            approvalHost?.onApprovalModalClosed(APPROVAL_KIND, outcome)
        }
    }

    private fun parseDecisionResponse(
        root: Map<String, JsonValue>,
        payload: TvPairingDecisionPayload,
    ): PairingDecisionResult {
        try {
            PairingValidation.requireProtocolVersion(root)
            val claimId = PairingValidation.requireString(root, "claimId")
            if (claimId != payload.claimId) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val status = PairingValidation.requireString(root, "status")
            val expectedStatus = if (payload.decision == TvClaimDecision.APPROVE) "approved" else "rejected"
            if (status != expectedStatus) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val decidedAt = PairingValidation.requireTimestamp(root, "decidedAt")
            val grantId = when (val value = root["grantId"]) {
                null, JsonValue.Null -> null
                is JsonValue.Str -> PairingValidation.requirePattern(value.value, PairingPatterns.OPAQUE_ID)
                else -> throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            return PairingDecisionResult(claimId, status, decidedAt, grantId)
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    private fun parseRoom(value: JsonValue?): PairingRoom {
        val obj = (value as? JsonValue.Obj)?.values
            ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        val id = PairingValidation.requirePattern(
            PairingValidation.requireString(obj, "id"),
            PairingPatterns.OPAQUE_ID,
        )
        val name = PairingValidation.requireRoomName(PairingValidation.requireString(obj, "name"))
        return PairingRoom(id, name)
    }

    private fun validateFixedPairUrl(value: String): String {
        if (value.length !in 9..4096 || value.any { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val uri = try {
            URI(value)
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (uri.rawPath != PairingConst.FIXED_PAIR_PATH) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val host = uri.host?.lowercase() ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        val portPart = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        // Reuse the owner-controlled HTTPS origin validation (rejects IP/localhost).
        try {
            ServerOrigin.parse("https://$host$portPart")
        } catch (_: PairingException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        return value
    }

    private fun earliest(vararg values: Instant): Instant = values.minOrNull() ?: values[0]

    private companion object {
        const val APPROVAL_KIND = "pairing"
    }
}
