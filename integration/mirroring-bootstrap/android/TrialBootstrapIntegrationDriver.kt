package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.pairing.Es256
import io.github.davidrotner.masach.remote.pairing.FilePairingStorage
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingRequest
import io.github.davidrotner.masach.remote.pairing.PairingKey
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvEnrollmentVerifier
import io.github.davidrotner.masach.remote.pairing.TvPairingKeyStore
import io.github.davidrotner.masach.remote.pairing.TvPairingRepository
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import java.io.File
import java.net.Socket
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Instant
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager

/**
 * Harness-only JSON-lines JVM driver. It executes the actual trial receiver
 * bootstrap, owner-pairing controller, TrialHubClient and AndroidTrialHubTransport
 * against an ephemeral loopback hub. Only hardware/keystore are faked and only
 * ephemeral test trust is injected through the existing internal test seams.
 */
private class HarnessKey(
    override val alias: String,
    val keyPair: KeyPair,
) : PairingKey {
    override fun publicKeyJwk(): PublicKeyJwk = PublicKeyJwk.fromPublicKey(keyPair.public)
    override fun signRaw(message: ByteArray): ByteArray = Es256.signRaw(keyPair.private, message)
}

private class HarnessKeyStore : TvPairingKeyStore {
    val keys = LinkedHashMap<String, HarnessKey>()
    val createdAliases = ArrayList<String>()
    val deletedAliases = ArrayList<String>()
    private var counter = 0

    override fun createKey(): PairingKey {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val keyPair = generator.generateKeyPair()
        counter += 1
        val alias = "masach-tv-harness-$counter"
        val key = HarnessKey(alias, keyPair)
        keys[alias] = key
        createdAliases += alias
        return key
    }

    override fun loadKey(alias: String, publicKeyJwk: PublicKeyJwk): PairingKey? =
        keys[alias]?.takeIf { it.publicKeyJwk() == publicKeyJwk }

    override fun deleteKey(alias: String) {
        if (keys.remove(alias) != null) deletedAliases += alias
    }

    override fun createKeyManager(
        alias: String,
        certificateChain: List<X509Certificate>,
    ): X509ExtendedKeyManager {
        val keyAlias = alias
        val chain = certificateChain.toTypedArray()
        return object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(keyAlias)

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String = keyAlias

            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String = keyAlias

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == keyAlias) chain.copyOf() else null

            override fun getPrivateKey(alias: String?): PrivateKey? {
                if (alias != keyAlias) return null
                return keys[keyAlias]?.keyPair?.private
            }
        }
    }
}

private class HarnessApprovalHost : PairingApprovalHost {
    val events = ArrayList<String>()

    override fun onApprovalModalOpened(kind: String) {
        events += "open:$kind"
    }

    override fun onApprovalModalClosed(kind: String, outcome: String) {
        events += "close:$kind:$outcome"
    }
}

private class HarnessDriver(
    private val storageDir: String,
) {
    private val storageFile = File(File(storageDir, TRIAL_PAIRING_DIR), "identity.json")
    private val storage = FilePairingStorage(storageFile)
    private val keyStore = HarnessKeyStore()
    private val clock: Clock = Clock.systemUTC()
    private val config = PairingConfig()
    private val verifier = TvEnrollmentVerifier()
    private val tvInfo = TvVersionInfo("0.1.0-trial", 1, "debug")

    private var bootstrap: TrialBootstrapController = newBootstrap()
    private var ownerPairing: TrialOwnerPairingController? = null
    private var ownerApprovalHost: HarnessApprovalHost? = null
    private var lastClaim: io.github.davidrotner.masach.remote.pairing.PendingBrowserClaim? = null
    private var identity: TvClientIdentity? = null
    private var hubClient: TrialHubClient? = null
    private val statusCache = LinkedHashMap<String, TrialSessionStatus>()

    private fun newBootstrap(): TrialBootstrapController = TrialBootstrapController(
        repository = TvPairingRepository(storage, keyStore, clock, config, verifier),
        clock = clock,
        config = config,
        enrollmentVerifier = verifier,
        tvInfoProvider = { tvInfo },
    )

    private fun ensureIdentity(): TvClientIdentity =
        identity ?: bootstrap.createMtlsIdentity().also { identity = it }

    private fun ensureHubClient(): TrialHubClient {
        hubClient?.let { return it }
        val tvIdentity = ensureIdentity()
        // Actual production factory: OkHttp + AndroidTrialHubTransport + the
        // paired identity's mTLS SSLContext and platform trust (ephemeral test
        // CA is installed process-wide only in this harness JVM).
        val created = TrialMtlsClientFactory.create(tvIdentity, config)
        hubClient = created
        return created
    }

    private fun statusMap(status: TrialSessionStatus): Map<String, Any?> {
        statusCache[status.sessionId] = status
        return linkedMapOf(
            "sessionId" to status.sessionId,
            "ownerId" to status.ownerId,
            "roomId" to status.roomId,
            "tvDeviceId" to status.tvDeviceId,
            "state" to status.state,
            "tvPhysicalApproved" to status.tvPhysicalApproved,
            "iosConsentGranted" to status.iosConsentGranted,
            "canStart" to status.canStart,
            "mediaAllowed" to status.mediaAllowed,
            "stopRequired" to status.stopRequired,
            "clearFrame" to status.clearFrame,
            "stopCapture" to status.stopCapture,
            "stopReason" to status.stopReason,
            "autoRestart" to status.autoRestart,
        )
    }

    private fun candidateMap(candidate: SignalingCandidate): Map<String, Any?> = linkedMapOf(
        "candidate" to candidate.candidate,
        "sdpMid" to candidate.sdpMid,
        "sdpMLineIndex" to candidate.sdpMLineIndex,
    )

    private fun signalingMap(payload: TrialSignalingPayload): Map<String, Any?> = linkedMapOf(
        "offer" to payload.offer,
        "answer" to payload.answer,
        "revision" to payload.revision,
        "iosCandidates" to payload.iosCandidates.map(::candidateMap),
        "tvCandidates" to payload.tvCandidates.map(::candidateMap),
    )

    private fun pairedMap(controller: TrialBootstrapController, state: TrialBootstrapState.Paired): Map<String, Any?> =
        linkedMapOf(
            "state" to "paired",
            "deviceId" to state.deviceId,
            "roomId" to state.roomId,
            "roomName" to state.roomName,
            "notAfter" to state.notAfter.toString(),
            "serverBaseUrl" to state.serverBaseUrl,
            "keyAlias" to state.keyAlias,
            "storagePresent" to storageFile.isFile,
            "keyCount" to keyStore.keys.size,
            "identityFingerprint" to controller.createMtlsIdentity().certificateFingerprintSha256,
            "identityRoomId" to controller.createMtlsIdentity().roomId,
            "identityDeviceId" to controller.createMtlsIdentity().deviceId,
        )

    private fun stateMap(controller: TrialBootstrapController, state: TrialBootstrapState): Map<String, Any?> =
        when (state) {
            is TrialBootstrapState.Unpaired -> linkedMapOf(
                "state" to "unpaired",
                "reason" to state.reason?.code,
                "storagePresent" to storageFile.isFile,
                "keyCount" to keyStore.keys.size,
            )
            is TrialBootstrapState.Pending -> linkedMapOf(
                "state" to "pending",
                "verificationNumber" to state.verificationNumber,
                "expiresAt" to state.expiresAt.toString(),
                "hasPending" to controller.hasPending(),
                "storagePresent" to storageFile.isFile,
                "keyCount" to keyStore.keys.size,
            )
            is TrialBootstrapState.Paired -> pairedMap(controller, state)
        }

    private fun claimMap(claim: io.github.davidrotner.masach.remote.pairing.PendingBrowserClaim): Map<String, Any?> =
        linkedMapOf(
            "claimId" to claim.claimId,
            "requestedRole" to claim.requestedRole.wire,
            "roomId" to claim.room.id,
            "roomName" to claim.room.name,
            "verificationNumber" to claim.verificationNumber,
            "expiresAt" to claim.expiresAt.toString(),
        )

    fun handle(cmd: String, req: Map<String, JsonValue>): Any? = when (cmd) {
        "ping" -> linkedMapOf("ready" to true)
        "bootstrap_start" -> {
            val pending = bootstrap.start(reqStr(req, "origin"), reqStr(req, "code"))
            linkedMapOf(
                "state" to "pending",
                "verificationNumber" to pending.verificationNumber,
                "expiresAt" to pending.expiresAt.toString(),
                "hasPending" to bootstrap.hasPending(),
                "storagePresent" to storageFile.isFile,
                "keyCount" to keyStore.keys.size,
                "createdAliases" to keyStore.createdAliases.toList(),
            )
        }
        "bootstrap_poll" -> {
            val state = bootstrap.poll()
            if (state is TrialBootstrapState.Paired) {
                identity = bootstrap.createMtlsIdentity()
                hubClient = null
                pairedMap(bootstrap, state)
            } else {
                stateMap(bootstrap, state)
            }
        }
        "bootstrap_state" -> stateMap(bootstrap, bootstrap.loadState())
        "bootstrap_reload" -> {
            bootstrap = newBootstrap()
            identity = null
            hubClient = null
            statusCache.clear()
            val state = bootstrap.loadState()
            if (state is TrialBootstrapState.Paired) {
                identity = bootstrap.createMtlsIdentity()
                pairedMap(bootstrap, state)
            } else {
                stateMap(bootstrap, state)
            }
        }
        "bootstrap_unpair" -> {
            bootstrap.unpair()
            identity = null
            hubClient = null
            ownerPairing = null
            statusCache.clear()
            linkedMapOf(
                "storagePresent" to storageFile.isFile,
                "keyCount" to keyStore.keys.size,
                "deletedAliases" to keyStore.deletedAliases.toList(),
            )
        }
        "hub_client_identity" -> {
            val tvIdentity = ensureIdentity()
            linkedMapOf(
                "deviceId" to tvIdentity.deviceId,
                "roomId" to tvIdentity.roomId,
                "roomName" to tvIdentity.roomName,
                "serverBaseUrl" to tvIdentity.serverOrigin.baseUrl,
                "keyAlias" to tvIdentity.keyAlias,
                "fingerprint" to tvIdentity.certificateFingerprintSha256,
            )
        }
        "physical_policy" -> linkedMapOf(
            "EXPLICIT_APPROVE" to PhysicalApprovalPolicy.outcome(ApprovalUserAction.EXPLICIT_APPROVE).name,
            "EXPLICIT_REJECT" to PhysicalApprovalPolicy.outcome(ApprovalUserAction.EXPLICIT_REJECT).name,
            "DISMISS" to PhysicalApprovalPolicy.outcome(ApprovalUserAction.DISMISS).name,
            "BACK" to PhysicalApprovalPolicy.outcome(ApprovalUserAction.BACK).name,
            "TIMEOUT" to PhysicalApprovalPolicy.outcome(ApprovalUserAction.TIMEOUT).name,
            "approvalRequestBody" to PhysicalApprovalPolicy.approvalRequestBody().toString(Charsets.UTF_8),
        )
        "owner_create_session" -> {
            val tvIdentity = ensureIdentity()
            val host = HarnessApprovalHost()
            // Production controller/default transportFactory:
            // TrialPairingTransport(identity.serverOrigin, config, identity.keyManager, lanRoute).
            val controller = TrialOwnerPairingController(
                clock = clock,
                config = config,
                approvalHost = host,
            )
            val session = controller.createSession(tvIdentity, PairingRole.ROOM_OWNER)
            ownerPairing = controller
            ownerApprovalHost = host
            lastClaim = null
            linkedMapOf(
                "pairingSessionId" to session.pairingSessionId,
                "roomId" to session.room.id,
                "roomName" to session.room.name,
                "requestedRole" to session.requestedRole.wire,
                "code" to session.code,
                "verificationNumber" to session.verificationNumber,
                "fixedUrl" to session.fixedUrl,
                "expiresAt" to session.expiresAt.toString(),
                "maxAttempts" to session.maxAttempts,
                "events" to host.events.toList(),
            )
        }
        "owner_poll" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            when (val result = controller.poll()) {
                is TrialOwnerPairingPoll.Waiting -> linkedMapOf(
                    "kind" to "waiting",
                    "status" to result.sessionStatus.status,
                    "pairingSessionId" to result.sessionStatus.pairingSessionId,
                    "expiresAt" to result.sessionStatus.expiresAt.toString(),
                )
                is TrialOwnerPairingPoll.ClaimPending -> {
                    lastClaim = result.claim
                    linkedMapOf(
                        "kind" to "claim_pending",
                        "status" to result.sessionStatus.status,
                        "pairingSessionId" to result.sessionStatus.pairingSessionId,
                        "expiresAt" to result.sessionStatus.expiresAt.toString(),
                        "claim" to claimMap(result.claim),
                    )
                }
                is TrialOwnerPairingPoll.Closed -> linkedMapOf(
                    "kind" to "closed",
                    "status" to result.status,
                    "reason" to result.reason?.code,
                    "currentSessionPresent" to (controller.currentSession() != null),
                )
            }
        }
        "owner_present" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            val claim = lastClaim ?: error("no_claim")
            val active = controller.presentClaim(claim)
            linkedMapOf(
                "kind" to "active",
                "openedAt" to active.openedAt.toString(),
                "deadline" to active.deadline.toString(),
                "verificationNumber" to active.verificationNumber,
                "claimId" to active.claim.claimId,
                "events" to (ownerApprovalHost?.events?.toList() ?: emptyList<String>()),
            )
        }
        "owner_approve" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            val decision = controller.approveActive()
            lastClaim = null
            linkedMapOf(
                "claimId" to decision.claimId,
                "status" to decision.status,
                "decidedAt" to decision.decidedAt.toString(),
                "grantId" to decision.grantId,
                "hasActiveClaim" to controller.hasActiveClaim(),
                "events" to (ownerApprovalHost?.events?.toList() ?: emptyList<String>()),
            )
        }
        "owner_reject" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            val decision = controller.rejectActive()
            lastClaim = null
            linkedMapOf(
                "claimId" to decision.claimId,
                "status" to decision.status,
                "decidedAt" to decision.decidedAt.toString(),
                "grantId" to decision.grantId,
                "hasActiveClaim" to controller.hasActiveClaim(),
                "events" to (ownerApprovalHost?.events?.toList() ?: emptyList<String>()),
            )
        }
        "owner_dismiss" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            controller.dismissActive()
            lastClaim = null
            linkedMapOf(
                "hasActiveClaim" to controller.hasActiveClaim(),
                "events" to (ownerApprovalHost?.events?.toList() ?: emptyList<String>()),
            )
        }
        "owner_cancel" -> {
            val controller = ownerPairing ?: error("owner_not_created")
            controller.cancelLocal()
            lastClaim = null
            linkedMapOf(
                "hasActiveClaim" to controller.hasActiveClaim(),
                "currentSessionPresent" to (controller.currentSession() != null),
                "events" to (ownerApprovalHost?.events?.toList() ?: emptyList<String>()),
            )
        }
        "hub_list_sessions" -> {
            val sessions = ensureHubClient().listSessions()
            linkedMapOf("sessions" to sessions.map(::statusMap))
        }
        "hub_get_status" -> {
            val status = ensureHubClient().getStatus(reqStr(req, "sessionId"))
            statusMap(status)
        }
        "hub_approve_physical" -> {
            if (PhysicalApprovalPolicy.outcome(ApprovalUserAction.EXPLICIT_APPROVE) != ApprovalOutcome.SEND_PHYSICAL_APPROVAL) {
                error("physical_policy_failed")
            }
            val status = ensureHubClient().approvePhysical(reqStr(req, "sessionId"))
            statusMap(status)
        }
        "hub_get_signaling" ->
            signalingMap(ensureHubClient().getSignaling(reqStr(req, "sessionId")))
        "hub_post_answer" ->
            signalingMap(ensureHubClient().postAnswer(reqStr(req, "sessionId"), reqStr(req, "sdp")))
        "hub_post_candidate" -> {
            val candidate = SignalingCandidate(
                candidate = reqStr(req, "candidate"),
                sdpMid = optStr(req, "sdpMid"),
                sdpMLineIndex = optInt(req, "sdpMLineIndex"),
            )
            signalingMap(ensureHubClient().postCandidate(reqStr(req, "sessionId"), candidate))
        }
        "hub_post_probe" -> {
            val sessionId = reqStr(req, "sessionId")
            val ownerId = optStr(req, "ownerId")
            val roomId = optStr(req, "roomId")
            val tvDeviceId = optStr(req, "tvDeviceId")
            val binding = if (ownerId != null && roomId != null && tvDeviceId != null) {
                MirroringReceiverBinding(sessionId, ownerId, roomId, tvDeviceId)
            } else {
                val status = statusCache[sessionId]
                    ?: ensureHubClient().getStatus(sessionId).also { statusMap(it) }
                MirroringReceiverBinding(sessionId, status.ownerId, status.roomId, status.tvDeviceId)
            }
            val frame = ensureHubClient().postProbe(
                sessionId = sessionId,
                binding = binding,
                probeId = reqStr(req, "probeId"),
                sequence = reqLong(req, "sequence"),
            )
            when (val mapped = WireDecisionMapper.decodeForBinding(frame, binding)) {
                is DecisionFrameResult.Decision -> {
                    val decision = mapped.decision
                    linkedMapOf(
                        "kind" to "decision",
                        "sessionId" to decision.sessionId,
                        "ownerId" to decision.ownerId,
                        "roomId" to decision.roomId,
                        "tvDeviceId" to decision.tvDeviceId,
                        "party" to decision.party.wireValue,
                        "state" to decision.state.wireValue,
                        "allowed" to decision.allowed,
                        "reason" to decision.reason,
                        "sequence" to decision.sequence,
                        "validForSeconds" to decision.validForSeconds,
                        "checkIntervalSeconds" to decision.checkIntervalSeconds,
                        "stopLocal" to decision.stopLocal,
                        "clearFrame" to decision.clearFrame,
                        "stopCapture" to decision.stopCapture,
                        "freshnessWasOverdue" to decision.freshnessWasOverdue,
                        "autoRestart" to decision.autoRestart,
                        "probeId" to decision.probeId,
                    )
                }
                is DecisionFrameResult.ErrorFrame -> linkedMapOf(
                    "kind" to "error",
                    "probeId" to mapped.error.probeId,
                    "code" to mapped.error.code,
                )
                is DecisionFrameResult.Rejected -> linkedMapOf(
                    "kind" to "rejected",
                    "code" to mapped.code,
                )
            }
        }
        "hub_stop_action" -> {
            val action = when (val raw = reqStr(req, "action")) {
                "STOP" -> TrialStopAction.STOP
                "LOCK" -> TrialStopAction.LOCK
                "DISCONNECT" -> TrialStopAction.DISCONNECT
                "MEDIA_DISCONNECT" -> TrialStopAction.MEDIA_DISCONNECT
                "PERMISSION_REVOKED" -> TrialStopAction.PERMISSION_REVOKED
                else -> error("unknown_action:$raw")
            }
            statusMap(ensureHubClient().stopAction(reqStr(req, "sessionId"), action))
        }
        "lan_route_parse" -> routeSummary(TrialLanRoute.parse(reqStr(req, "host"), reqStr(req, "lanIp")))
        "lan_route_properties" -> {
            val route = TrialLanRoute.fromOptionalProperties(optStr(req, "host"), optStr(req, "lanIp"))
            route?.let { routeSummary(it) }
        }
        "lan_route_check" -> {
            val route = TrialLanRoute.parse(reqStr(req, "host"), reqStr(req, "lanIp"))
            val exactOrigin = ServerOrigin.parse(route.originBaseUrl)
            val otherHostOrigin = ServerOrigin.parse("https://other.masach.test:8454")
            val otherPortOrigin = ServerOrigin.parse("https://${route.host}:8443")
            val fallback = RecordingFallbackDns()
            val routeDns = TrialLanRouteDns(route, fallback)
            val exactLookup = routeDns.lookup(route.host)
            val fallbackAfterExact = fallback.lookups.toList()
            val otherLookup = routeDns.lookup("other.masach.test")
            val pairingExact = TrialOkHttpRouting.pairingClient(exactOrigin, config, null, route)
            val pairingOtherHost = TrialOkHttpRouting.pairingClient(otherHostOrigin, config, null, route)
            val pairingOtherPort = TrialOkHttpRouting.pairingClient(otherPortOrigin, config, null, route)
            val pairingNoRoute = TrialOkHttpRouting.pairingClient(exactOrigin, config, null, null)
            val mtlsExact = TrialOkHttpRouting.mtlsClient(exactOrigin, SSLContext.getDefault(), 1_000, 1_000, route)
            val mtlsOtherPort = TrialOkHttpRouting.mtlsClient(otherPortOrigin, SSLContext.getDefault(), 1_000, 1_000, route)
            val exactUrl = exactOrigin.url("/v1/pairings/challenges")
            linkedMapOf(
                "route" to routeSummary(route),
                "matchesExactOrigin" to route.matches(exactOrigin),
                "matchesExactHostPort" to route.matches(route.host, TRIAL_LAN_PORT),
                "matchesOtherHost" to route.matches("other.masach.test", TRIAL_LAN_PORT),
                "matchesOtherPort" to route.matches(route.host, 8443),
                "routeAppliesExact" to TrialOkHttpRouting.routeApplies(exactOrigin, route),
                "routeAppliesOtherHost" to TrialOkHttpRouting.routeApplies(otherHostOrigin, route),
                "routeAppliesOtherPort" to TrialOkHttpRouting.routeApplies(otherPortOrigin, route),
                "exactLookupCount" to exactLookup.size,
                "exactLookupHostName" to exactLookup[0].hostName,
                "exactLookupAddress" to exactLookup[0].address.map { it.toInt() and 0xff },
                "fallbackAfterExact" to fallbackAfterExact,
                "fallbackAll" to fallback.lookups.toList(),
                "otherLookupAddress" to otherLookup[0].address.map { it.toInt() and 0xff },
                "exactUrlHost" to exactUrl.host,
                "exactUrlPort" to exactUrl.port,
                "exactUrlContainsLanIp" to exactUrl.toString().contains(route.lanIp),
                "pairingExact" to clientFlags(pairingExact),
                "pairingOtherHost" to clientFlags(pairingOtherHost),
                "pairingOtherPort" to clientFlags(pairingOtherPort),
                "pairingNoRoute" to clientFlags(pairingNoRoute),
                "mtlsExact" to clientFlags(mtlsExact),
                "mtlsOtherPort" to clientFlags(mtlsOtherPort),
                "buildConfigRouteAbsent" to (TrialLanRoute.fromBuildConfig() == null),
            )
        }
        "pairing_probe" -> {
            val origin = ServerOrigin.parse(reqStr(req, "origin"))
            val transport = TrialPairingTransport(origin, config, keyManager = null, route = null)
            val response = transport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/pairings/challenges",
                    body = """{"protocolVersion":"1.0","purpose":"tv_claim"}""",
                )
            )
            linkedMapOf(
                "status" to response.status,
                "hasBody" to (response.body?.isNotEmpty() == true),
            )
        }
        "pairing_mtls_without_key" -> {
            val origin = ServerOrigin.parse(reqStr(req, "origin"))
            val transport = TrialPairingTransport(origin, config, keyManager = null, route = null)
            transport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/tv/pairing-sessions",
                    body = """{"protocolVersion":"1.0","requestedRole":"room_owner"}""",
                    requiresMtls = true,
                )
            )
            linkedMapOf("unexpectedSuccess" to true)
        }
        "hub_probe_origin" -> {
            val origin = ServerOrigin.parse(reqStr(req, "origin"))
            val tvIdentity = ensureIdentity()
            val transport = AndroidTrialHubTransport(
                origin,
                tvIdentity.createMtlsSslContext(),
                5_000,
                10_000,
                null,
            )
            TrialHubClient(transport).listSessions()
            linkedMapOf("unexpectedSuccess" to true)
        }
        "hub_list_sessions_no_cert" -> {
            val origin = ensureIdentity().serverOrigin
            val context = SSLContext.getInstance("TLS")
            context.init(null, null, null)
            val transport = AndroidTrialHubTransport(origin, context, 5_000, 10_000, null)
            val sessions = TrialHubClient(transport).listSessions()
            linkedMapOf("sessions" to sessions.map(::statusMap))
        }
        else -> error("unknown_command:$cmd")
    }
}

private class RecordingFallbackDns : okhttp3.Dns {
    val lookups = ArrayList<String>()

    override fun lookup(hostname: String): List<java.net.InetAddress> {
        lookups += hostname
        return listOf(
            java.net.InetAddress.getByAddress(
                byteArrayOf(198.toByte(), 51, 100, 9),
            ),
        )
    }
}

private fun routeSummary(route: TrialLanRoute): Map<String, Any?> = linkedMapOf(
    "host" to route.host,
    "lanIp" to route.lanIp,
    "port" to route.port,
    "originBaseUrl" to route.originBaseUrl,
)

private fun clientFlags(client: okhttp3.OkHttpClient): Map<String, Any?> = linkedMapOf(
    "dnsIsSystem" to (client.dns === okhttp3.Dns.SYSTEM),
    "dnsIsRoute" to (client.dns is TrialLanRouteDns),
    "followRedirects" to client.followRedirects,
    "followSslRedirects" to client.followSslRedirects,
    "proxyNoProxy" to (client.proxy === java.net.Proxy.NO_PROXY),
    "cacheNull" to (client.cache == null),
    "noCookies" to (client.cookieJar === okhttp3.CookieJar.NO_COOKIES),
    "retryOnConnectionFailure" to client.retryOnConnectionFailure,
)

private fun reqStr(map: Map<String, JsonValue>, key: String): String =
    (map[key] as? JsonValue.Str)?.value ?: error("missing_string:$key")

private fun optStr(map: Map<String, JsonValue>, key: String): String? =
    when (val value = map[key]) {
        null, JsonValue.Null -> null
        is JsonValue.Str -> value.value
        else -> error("invalid_string:$key")
    }

private fun reqLong(map: Map<String, JsonValue>, key: String): Long {
    val value = map[key] as? JsonValue.Num ?: error("missing_number:$key")
    if (value.raw.contains('.') || value.raw.contains('e') || value.raw.contains('E')) {
        error("invalid_integer:$key")
    }
    return value.raw.toLongOrNull() ?: error("invalid_integer:$key")
}

private fun optInt(map: Map<String, JsonValue>, key: String): Int? =
    when (val value = map[key]) {
        null, JsonValue.Null -> null
        is JsonValue.Num -> {
            if (value.raw.contains('.') || value.raw.contains('e') || value.raw.contains('E')) {
                error("invalid_integer:$key")
            }
            value.raw.toIntOrNull() ?: error("invalid_integer:$key")
        }
        else -> error("invalid_integer:$key")
    }

private fun toJson(value: Any?): String = when (value) {
    null -> "null"
    is String -> PairingJson.quote(value)
    is Boolean -> value.toString()
    is Int, is Long -> value.toString()
    is Double -> if (value.isFinite()) value.toString() else error("non_finite_number")
    is Map<*, *> -> buildString {
        append('{')
        var first = true
        for ((k, v) in value) {
            if (!first) append(',')
            first = false
            append(PairingJson.quote(k as String))
            append(':')
            append(toJson(v))
        }
        append('}')
    }
    is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]", separator = ",") { toJson(it) }
    else -> PairingJson.quote(value.toString())
}

private fun errorPayload(error: Throwable): Map<String, Any?> = when (error) {
    is PairingException -> linkedMapOf(
        "kind" to "PairingException",
        "reason" to error.reason.code,
        "httpStatus" to error.httpStatus,
        "serverErrorCode" to error.serverErrorCode,
    )
    is TrialTransportException -> linkedMapOf(
        "kind" to "TrialTransportException",
        "failure" to error.failure.name,
        "httpStatus" to error.httpStatus,
    )
    is SignalingFormatException -> linkedMapOf(
        "kind" to "SignalingFormatException",
        "code" to error.code,
    )
    is TrialBootstrapException -> linkedMapOf(
        "kind" to "TrialBootstrapException",
        "code" to error.code,
    )
    else -> linkedMapOf(
        "kind" to (error::class.simpleName ?: "Error"),
        "message" to (error.message ?: ""),
    )
}

fun main(args: Array<String>) {
    var caFile: String? = null
    var storageDir: String? = null
    var index = 0
    while (index < args.size) {
        when (args[index]) {
            "--ca-file" -> {
                caFile = args.getOrNull(index + 1)
                index += 2
            }
            "--storage-dir" -> {
                storageDir = args.getOrNull(index + 1)
                index += 2
            }
            else -> error("unknown_argument:${args[index]}")
        }
    }
    val caPath = caFile ?: error("missing_ca_file")
    val stateDir = storageDir ?: error("missing_storage_dir")
    if (!File(caPath).isFile) error("ca_file_missing")
    val driver = HarnessDriver(stateDir)
    val lines = generateSequence { readLine() }
    for (line in lines) {
        if (line.isBlank()) continue
        val reply = try {
            val request = PairingJson.objectValue(line)
            val cmd = reqStr(request, "cmd")
            val result = driver.handle(cmd, request)
            linkedMapOf("ok" to true, "result" to result)
        } catch (error: Throwable) {
            linkedMapOf("ok" to false, "error" to errorPayload(error))
        }
        println(toJson(reply))
        System.out.flush()
    }
}
