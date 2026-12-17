package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.HttpsPairingTransport
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.executePairingHttps
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingChallenge
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingHttp
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingJsonException
import io.github.davidrotner.masach.remote.pairing.PairingKey
import io.github.davidrotner.masach.remote.pairing.PairingPatterns
import io.github.davidrotner.masach.remote.pairing.PairingRequest
import io.github.davidrotner.masach.remote.pairing.PairingResponse
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PairingValidation
import io.github.davidrotner.masach.remote.pairing.PhysicalApprovalState
import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.StoredTvPairing
import io.github.davidrotner.masach.remote.pairing.TvClaimPending
import io.github.davidrotner.masach.remote.pairing.TvClaimPollResult
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvPairingClient
import io.github.davidrotner.masach.remote.pairing.TvPairingRepository
import io.github.davidrotner.masach.remote.pairing.TvPairingSession
import io.github.davidrotner.masach.remote.pairing.TvPairingSessions
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.pairing.ValidatedTvEnrollment
import java.time.Clock

internal fun StoredTvPairing.toUiPairedInfo(): PairingPairedInfo {
    val origin = ServerOrigin.parse(serverBaseUrl)
    val host = if (origin.port == 443) origin.host else "${origin.host}:${origin.port}"
    return PairingPairedInfo(
        deviceId = deviceId,
        roomId = roomId,
        roomName = roomName,
        serverBaseUrl = serverBaseUrl,
        serverHost = host,
        certificateNotBefore = notBefore,
        certificateNotAfter = notAfter,
        pairedAt = pairedAt,
    )
}

internal class AndroidPairingRepositoryGateway(
    private val repository: TvPairingRepository,
) : PairingRepositoryGateway {
    override fun loadCurrent(): PairingPairedInfo? =
        repository.loadCurrentOrNull()?.toUiPairedInfo()

    override fun unpair() = repository.unpair()
}

/**
 * Production console-enrollment gateway over [TvPairingClient] and
 * [TvPairingRepository]. The pending Keystore key, poll secret and server
 * approved enrollment never leave this adapter; only the displayed
 * verification number and expiry cross the seam.
 */
internal class DefaultPairingConsoleGateway(
    private val repository: TvPairingRepository,
    private val clock: Clock,
    private val config: PairingConfig = repository.config,
) : PairingConsoleGateway {
    private class PendingConsole(
        val origin: ServerOrigin,
        val key: PairingKey,
        var claim: TvClaimPending,
        val client: TvPairingClient,
        var approved: ValidatedTvEnrollment? = null,
    )

    private val lock = Any()
    private val pending = LinkedHashMap<String, PendingConsole>()

    override fun startClaim(
        serverBaseUrl: String,
        code: String,
        tvInfo: TvVersionInfo,
    ): PairingConsoleClaimInfo {
        if (!PairingPatterns.PAIRING_CODE.matches(code)) {
            throw PairingException(PairingFailureReason.CODE_INVALID)
        }
        val origin = ServerOrigin.parse(serverBaseUrl)
        val transport = HttpsPairingTransport(origin, config)
        val client = TvPairingClient(transport, clock, config)
        val key = repository.createPendingKey()
        val claim = try {
            val challenge: PairingChallenge = client.requestChallenge()
            client.claimTv(code, challenge, key, tvInfo)
        } catch (e: Throwable) {
            runCatching { repository.discardPendingKey(key) }
            throw e
        }
        synchronized(lock) {
            pending[claim.claimId] = PendingConsole(origin, key, claim, client)
        }
        return PairingConsoleClaimInfo(
            claimId = claim.claimId,
            verificationNumber = claim.verificationNumber,
            expiresAt = claim.expiresAt,
        )
    }

    override fun pollClaim(claimId: String): PairingConsolePoll {
        val entry = synchronized(lock) { pending[claimId] }
            ?: throw PairingException(PairingFailureReason.CLAIM_CONSUMED)
        val result = try {
            entry.client.pollTvClaim(entry.claim, entry.key)
        } catch (e: Throwable) {
            discardPending(claimId)
            throw e
        }
        return when (result) {
            is TvClaimPollResult.Pending -> {
                synchronized(lock) {
                    if (pending[claimId] === entry) entry.claim = result.pending
                }
                PairingConsolePoll.Pending(
                    verificationNumber = result.pending.verificationNumber,
                    expiresAt = result.pending.expiresAt,
                )
            }
            is TvClaimPollResult.Approved -> {
                synchronized(lock) {
                    if (pending[claimId] === entry) entry.approved = result.enrollment
                }
                PairingConsolePoll.Approved
            }
            is TvClaimPollResult.Rejected -> {
                discardPending(claimId)
                PairingConsolePoll.Rejected
            }
            is TvClaimPollResult.Expired -> {
                discardPending(claimId)
                PairingConsolePoll.Expired
            }
            is TvClaimPollResult.Consumed -> {
                discardPending(claimId)
                PairingConsolePoll.Consumed
            }
        }
    }

    override fun completeClaim(claimId: String): PairingPairedInfo {
        val entry = synchronized(lock) { pending[claimId] }
            ?: throw PairingException(PairingFailureReason.CLAIM_CONSUMED)
        val enrollment = entry.approved
            ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        return try {
            val record = repository.completeEnrollment(entry.origin, entry.key, enrollment)
            synchronized(lock) { pending.remove(claimId) }
            record.toUiPairedInfo()
        } catch (e: Throwable) {
            discardPending(claimId)
            throw e
        }
    }

    override fun cancelClaim(claimId: String) {
        discardPending(claimId)
    }

    override fun cleanup() {
        val all = synchronized(lock) {
            val values = pending.values.toList()
            pending.clear()
            values
        }
        for (entry in all) runCatching { repository.discardPendingKey(entry.key) }
    }

    private fun discardPending(claimId: String) {
        val entry = synchronized(lock) { pending.remove(claimId) } ?: return
        runCatching { repository.discardPendingKey(entry.key) }
    }
}

/**
 * Production phone-session gateway over [TvPairingSessions]. The real state
 * machine creates the fixed `/pair` session over mTLS, keeps the browser claim
 * secret server-side, and is the only code path that sends a physical
 * decision request after a [PhysicalRemoteEvent].
 */
internal class DefaultPairingPhoneGateway(
    private val repository: TvPairingRepository,
    private val clock: Clock,
    private val config: PairingConfig = repository.config,
    private val approvalHost: PairingApprovalHost? = null,
) : PairingPhoneGateway {
    private val lock = Any()
    private var currentSession: TvPairingSession? = null
    private var sessions: TvPairingSessions? = null
    private var claims: Map<String, io.github.davidrotner.masach.remote.pairing.PendingBrowserClaim> = emptyMap()
    private var activeApprovalClaimId: String? = null

    override fun createSession(role: PairingRole): PhoneSessionView {
        val identity: TvClientIdentity = repository.createMtlsIdentity()
        val transport = HttpsPairingTransport(identity.serverOrigin, config, identity.keyManager)
        val stateMachine = TvPairingSessions(transport, clock, config, approvalHost)
        val session = stateMachine.createSession(role)
        synchronized(lock) {
            currentSession = session
            sessions = stateMachine
            claims = emptyMap()
            activeApprovalClaimId = null
        }
        return PhoneSessionView(
            pairingSessionId = session.pairingSessionId,
            roomId = session.room.id,
            roomName = session.room.name,
            role = session.requestedRole,
            code = session.code,
            verificationNumber = session.verificationNumber,
            fixedUrl = session.fixedUrl,
            expiresAt = session.expiresAt,
            receivedAt = session.receivedAt,
        )
    }

    override fun getSessionStatus(sessionId: String): PhoneSessionStatusInfo {
        val pair = synchronized(lock) {
            val session = currentSession?.takeIf { it.pairingSessionId == sessionId }
            val stateMachine = sessions
            if (session != null && stateMachine != null) session to stateMachine else null
        } ?: throw PairingException(PairingFailureReason.CLAIM_CONSUMED)
        val status = pair.second.getSessionStatus(pair.first)
        val mappedClaims = status.claims.map { claim ->
            PhonePendingClaimInfo(
                claimId = claim.claimId,
                requestedRole = claim.requestedRole,
                roomId = claim.room.id,
                roomName = claim.room.name,
                verificationNumber = claim.verificationNumber,
                expiresAt = claim.expiresAt,
            )
        }
        synchronized(lock) {
            if (currentSession?.pairingSessionId == sessionId) {
                claims = status.claims.associateBy { it.claimId }
            }
        }
        return PhoneSessionStatusInfo(
            pairingSessionId = status.pairingSessionId,
            status = status.status,
            expiresAt = status.expiresAt,
            claims = mappedClaims,
        )
    }

    override fun presentForPhysicalApproval(sessionId: String, claimId: String): PhoneApprovalInfo {
        val snapshot = synchronized(lock) {
            val session = currentSession?.takeIf { it.pairingSessionId == sessionId }
            val stateMachine = sessions
            val claim = claims[claimId]
            if (session != null && stateMachine != null && claim != null) {
                Triple(session, stateMachine, claim)
            } else {
                null
            }
        } ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        val active = snapshot.second.presentForPhysicalApproval(snapshot.first, snapshot.third)
        synchronized(lock) {
            if (currentSession?.pairingSessionId == sessionId) {
                activeApprovalClaimId = active.claim.claimId
            }
        }
        return PhoneApprovalInfo(
            claimId = active.claim.claimId,
            sessionId = sessionId,
            roomName = active.claim.room.name,
            role = active.claim.requestedRole,
            verificationNumber = active.verificationNumber,
            openedAt = active.openedAt,
            deadline = active.deadline,
        )
    }

    override fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent): PhoneDecisionInfo {
        val stateMachine = synchronized(lock) { sessions }
            ?: throw PairingException(PairingFailureReason.APPROVAL_NOT_ACTIVE)
        return try {
            val result = stateMachine.onPhysicalRemoteEvent(event)
            PhoneDecisionInfo(
                claimId = result.claimId,
                approved = result.status == "approved",
                status = result.status,
                decidedAt = result.decidedAt,
            )
        } finally {
            synchronized(lock) {
                activeApprovalClaimId = null
                claims = emptyMap()
            }
        }
    }

    override fun expireApprovalIfNeeded(): PhoneApprovalExpiry {
        val stateMachine = synchronized(lock) { sessions } ?: return PhoneApprovalExpiry.NoActive
        val expected = synchronized(lock) { activeApprovalClaimId }
        val state = stateMachine.expireIfNeeded()
        return when (state) {
            is PhysicalApprovalState.Active -> PhoneApprovalExpiry.StillActive
            is PhysicalApprovalState.Expired -> {
                synchronized(lock) { activeApprovalClaimId = null }
                if (expected != null && state.claimId == expected) {
                    PhoneApprovalExpiry.Expired(state.claimId)
                } else {
                    PhoneApprovalExpiry.NoActive
                }
            }
            is PhysicalApprovalState.Decided -> {
                synchronized(lock) { activeApprovalClaimId = null }
                PhoneApprovalExpiry.NoActive
            }
            PhysicalApprovalState.Idle -> PhoneApprovalExpiry.NoActive
        }
    }

    override fun dismissLocalApproval() {
        val stateMachine = synchronized(lock) { sessions }
        stateMachine?.dismissLocalModal()
        synchronized(lock) { activeApprovalClaimId = null }
    }

    override fun discardSession(sessionId: String) {
        val stateMachine: TvPairingSessions?
        synchronized(lock) {
            if (currentSession?.pairingSessionId != sessionId) return
            stateMachine = sessions
            currentSession = null
            sessions = null
            claims = emptyMap()
            activeApprovalClaimId = null
        }
        stateMachine?.dismissLocalModal()
    }

    override fun cleanup() {
        val stateMachine: TvPairingSessions?
        synchronized(lock) {
            stateMachine = sessions
            currentSession = null
            sessions = null
            claims = emptyMap()
            activeApprovalClaimId = null
        }
        stateMachine?.dismissLocalModal()
    }
}

internal class DefaultPairingGrantsGateway(
    private val repository: TvPairingRepository,
    private val config: PairingConfig = repository.config,
) : PairingGrantsGateway {
    override fun listGrants(): List<PairingGrantView> {
        val identity = repository.createMtlsIdentity()
        val transport = HttpsPairingTransport(identity.serverOrigin, config, identity.keyManager)
        val response = transport.execute(
            PairingRequest(
                method = "GET",
                path = "/v1/devices/${identity.deviceId}/grants",
                requiresMtls = true,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 200)
        return parseGrantsResponse(root, expectedDeviceId = identity.deviceId)
    }

    override fun revokeGrant(grantId: String): PairingGrantRevocation {
        PairingValidation.requirePattern(grantId, PairingPatterns.OPAQUE_ID)
        val identity = repository.createMtlsIdentity()
        val response = executeMtlsDelete(
            origin = identity.serverOrigin,
            keyManager = identity.keyManager,
            path = "/v1/devices/${identity.deviceId}/grants/$grantId",
            config = config,
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 200)
        return parseGrantRevocationResponse(
            root = root,
            expectedDeviceId = identity.deviceId,
            expectedGrantId = grantId,
        )
    }
}

// ---------------------------------------------------------------------------
// Contract parsing (pure, kept internal for focused offline tests)
// ---------------------------------------------------------------------------

private val ALLOWED_PERMISSIONS = setOf(
    "device.read",
    "remote.control",
    "remote.open_app",
    "apps.list_visible",
    "link.share",
    "profile.read",
    "profile.write",
    "grant.read",
    "grant.revoke",
    "update.read",
    "update.request",
    "transfer.create",
)

internal fun parseGrantsResponse(
    root: Map<String, JsonValue>,
    expectedDeviceId: String,
): List<PairingGrantView> {
    try {
        PairingValidation.requireProtocolVersion(root)
        val deviceId = PairingValidation.requirePattern(
            PairingValidation.requireString(root, "deviceId"),
            PairingPatterns.OPAQUE_ID,
        )
        if (deviceId != expectedDeviceId) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        val values = (root["grants"] as? JsonValue.Arr)?.values
            ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        if (values.size > 128) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        return values.map { value -> parseGrant(value, expectedDeviceId) }
    } catch (e: PairingException) {
        throw e
    } catch (_: PairingJsonException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    } catch (_: IllegalArgumentException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
}

private fun parseGrant(value: JsonValue, expectedDeviceId: String): PairingGrantView {
    val obj = (value as? JsonValue.Obj)?.values
        ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val grantId = PairingValidation.requirePattern(
        PairingValidation.requireString(obj, "grantId"),
        PairingPatterns.OPAQUE_ID,
    )
    val deviceId = PairingValidation.requirePattern(
        PairingValidation.requireString(obj, "deviceId"),
        PairingPatterns.OPAQUE_ID,
    )
    if (deviceId != expectedDeviceId) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val roomObj = (obj["room"] as? JsonValue.Obj)?.values
        ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val roomId = PairingValidation.requirePattern(
        PairingValidation.requireString(roomObj, "id"),
        PairingPatterns.OPAQUE_ID,
    )
    val roomName = PairingValidation.requireRoomName(
        PairingValidation.requireString(roomObj, "name")
    )
    val roleWire = PairingValidation.requireString(obj, "role")
    val role = PairingRole.fromWire(roleWire)
        ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val permissionValues = (obj["permissions"] as? JsonValue.Arr)?.values
        ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    if (permissionValues.isEmpty() || permissionValues.size > ALLOWED_PERMISSIONS.size) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    val permissions = permissionValues.map { permission ->
        val text = (permission as? JsonValue.Str)?.value
            ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        if (text !in ALLOWED_PERMISSIONS) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        text
    }
    if (permissions.toSet().size != permissions.size) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    val scopeObj = (obj["scope"] as? JsonValue.Obj)?.values
        ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val scopeKind = PairingValidation.requireString(scopeObj, "kind")
    if (scopeKind != "room" && scopeKind != "single_link_item") {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    if (scopeKind == "single_link_item") {
        val remaining = (scopeObj["remainingItems"] as? JsonValue.Num)?.value
        val requiresApproval = (scopeObj["requiresTvApprovalPerItem"] as? JsonValue.Bool)?.value
        if (remaining == null || remaining != remaining.toInt().toDouble() ||
            remaining !in 0.0..1.0 || requiresApproval != true
        ) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }
    val status = PairingValidation.requireString(obj, "status")
    if (status != "active" && status != "revoked") {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    val createdAt = PairingValidation.requireTimestamp(obj, "createdAt")
    val expiresAt = parseNullableTimestamp(obj, "expiresAt")
    val revokedAt = parseNullableTimestamp(obj, "revokedAt")
    return PairingGrantView(
        grantId = grantId,
        deviceId = deviceId,
        roomId = roomId,
        roomName = roomName,
        role = role,
        permissions = permissions,
        status = status,
        createdAt = createdAt,
        expiresAt = expiresAt,
        revokedAt = revokedAt,
    )
}

internal fun parseGrantRevocationResponse(
    root: Map<String, JsonValue>,
    expectedDeviceId: String,
    expectedGrantId: String,
): PairingGrantRevocation {
    try {
        PairingValidation.requireProtocolVersion(root)
        val grantId = PairingValidation.requirePattern(
            PairingValidation.requireString(root, "grantId"),
            PairingPatterns.OPAQUE_ID,
        )
        val deviceId = PairingValidation.requirePattern(
            PairingValidation.requireString(root, "deviceId"),
            PairingPatterns.OPAQUE_ID,
        )
        val status = PairingValidation.requireString(root, "status")
        if (grantId != expectedGrantId || deviceId != expectedDeviceId || status != "revoked") {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val revokedAt = PairingValidation.requireTimestamp(root, "revokedAt")
        return PairingGrantRevocation(grantId, deviceId, revokedAt)
    } catch (e: PairingException) {
        throw e
    } catch (_: PairingJsonException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    } catch (_: IllegalArgumentException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
}

private fun parseNullableTimestamp(obj: Map<String, JsonValue>, name: String): java.time.Instant? =
    when (val value = obj[name]) {
        null, JsonValue.Null -> null
        is JsonValue.Str -> PairingValidation.parseTimestamp(value.value)
        else -> throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }

// ---------------------------------------------------------------------------
// Minimal bounded mTLS DELETE transport for idempotent grant revocation
// ---------------------------------------------------------------------------

/**
 * `HttpsPairingTransport` only permits GET/POST. Grant revocation is the one
 * required DELETE endpoint; this helper uses the same verified origin, system
 * trust store, platform hostname verification, client key manager, no redirect,
 * no cache, bounded read and secret-free error mapping without relaxing TLS.
 */
private fun executeMtlsDelete(
    origin: ServerOrigin,
    keyManager: javax.net.ssl.X509KeyManager,
    path: String,
    config: PairingConfig,
): PairingResponse = executePairingHttps(
    origin = origin,
    config = config,
    keyManager = keyManager,
    testTrustedRootsPem = null,
    request = PairingRequest(
        method = "DELETE",
        path = path,
        requiresMtls = true,
    ),
)
