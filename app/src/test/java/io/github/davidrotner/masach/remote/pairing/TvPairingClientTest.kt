package io.github.davidrotner.masach.remote.pairing

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPairingClientTest {
    private val primary = SyntheticPki.identity("protocol-primary")
    private val secondary = SyntheticPki.identity("protocol-secondary")
    private val nonceBytes = ByteArray(32) { (it + 1).toByte() }
    private val nonce = PairingBase64Url.encodeNoPadding(nonceBytes)
    private val now = Instant.now().plusSeconds(300)
    private val clock = MutableClock(now)
    private val config = PairingConfig()
    private val tvInfo = TvVersionInfo("2.0.0", 3, "stable", "abcdef0")

    private fun jsonResponse(status: Int, body: String) = testBlankResponse(status, body)

    private fun challengeBody(
        id: String = "challenge_synthetic_0001",
        expiry: Instant = now.plusSeconds(120),
        purpose: String = "tv_claim",
        nonceValue: String = nonce,
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "challengeId" to JsonValue.Str(id),
        "nonce" to JsonValue.Str(nonceValue),
        "purpose" to JsonValue.Str(purpose),
        "expiresAt" to JsonValue.Str(expiry.toString()),
    )

    private fun pendingBody(
        kind: String = "tv",
        status: String = if (kind == "tv") "pending_console_approval" else "pending_physical_approval",
        claimId: String = "claim_synthetic_tv_0001",
        verification: String = "307914",
        expiry: Instant = now.plusSeconds(100),
        secret: String = "c3ludGhldGljLXBvbGwtc2VjcmV0LW5vdC1yZWFsLTAwMDAwMDAwMDE",
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "claimId" to JsonValue.Str(claimId),
        "pollSecret" to JsonValue.Str(secret),
        "kind" to JsonValue.Str(kind),
        "status" to JsonValue.Str(status),
        "verificationNumber" to JsonValue.Str(verification),
        "expiresAt" to JsonValue.Str(expiry.toString()),
    )

    private fun approvedBody(identity: TestIdentity, deviceId: String = "dev_synthetic_tv_0001"): String =
        PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str("1.0"),
            "claimId" to JsonValue.Str("claim_synthetic_tv_0001"),
            "kind" to JsonValue.Str("tv"),
            "status" to JsonValue.Str("approved"),
            "enrollment" to PairingJson.parse(identity.enrollmentJson(deviceId = deviceId)),
        )

    private fun pendingForTest(secret: String = "c3ludGhldGljLXBvbGwtc2VjcmV0LW5vdC1yZWFsLTAwMDAwMDAwMDE"): TvClaimPending {
        val transport = RecordingTransport { error("not configured") }
        transport.handler = { req ->
            when (req.path) {
                "/v1/pairings/challenges" -> jsonResponse(201, challengeBody())
                "/v1/pairings/claim" -> jsonResponse(202, pendingBody(secret = secret))
                else -> error("unexpected ${req.path}")
            }
        }
        val client = TvPairingClient(transport, clock, config)
        val challenge = client.requestChallenge()
        return client.claimTv("48291357", challenge, primary.key, tvInfo)
    }

    @Test
    fun challengeAndClaimUseCanonicalTranscriptAndPublicJwkOnly() {
        val transport = RecordingTransport { req ->
            when (req.path) {
                "/v1/pairings/challenges" -> jsonResponse(201, challengeBody())
                "/v1/pairings/claim" -> jsonResponse(202, pendingBody())
                else -> error("unexpected ${req.path}")
            }
        }
        val client = TvPairingClient(transport, clock, config)
        val challenge = client.requestChallenge()
        assertEquals("challenge_synthetic_0001", challenge.challengeId)
        assertEquals(32, PairingBase64Url.decode(challenge.nonce).size)
        assertEquals(PairingPurpose.TV_CLAIM, challenge.purpose)
        assertEquals(now.plusSeconds(120), challenge.expiresAt)

        val pending = client.claimTv("48291357", challenge, primary.key, tvInfo)
        assertEquals("pending_console_approval", pending.status)
        assertEquals("307914", pending.verificationNumber)
        assertEquals(PairingClaimKind.TV, pending.kind)
        assertEquals(2, transport.requests.size)

        val challengeReq = transport.requests[0]
        assertEquals("POST", challengeReq.method)
        assertEquals("""{"protocolVersion":"1.0","purpose":"tv_claim"}""", challengeReq.body)

        val claimReq = transport.requests[1]
        assertEquals("/v1/pairings/claim", claimReq.path)
        val claimObj = PairingJson.objectValue(claimReq.body!!)
        assertEquals("1.0", (claimObj["protocolVersion"] as JsonValue.Str).value)
        assertEquals("tv", (claimObj["kind"] as JsonValue.Str).value)
        assertEquals("48291357", (claimObj["code"] as JsonValue.Str).value)
        assertEquals("challenge_synthetic_0001", (claimObj["challengeId"] as JsonValue.Str).value)
        val jwkObj = (claimObj["clientPublicKey"] as JsonValue.Obj).values
        assertEquals(setOf("kty", "crv", "x", "y"), jwkObj.keys)
        assertNull(jwkObj["d"])
        assertEquals(primary.key.publicKeyJwk(), PublicKeyJwk.parse(claimObj["clientPublicKey"]!!))
        val proof = ProofSignature.parse(claimObj["proof"]!!)
        val transcript = PairingProofTranscript.canonical(
            "challenge_synthetic_0001", nonce, PairingPurpose.TV_CLAIM, "48291357",
        )
        assertTrue(Es256.verifyRaw(primary.leaf.publicKey, transcript, proof.rawBytes()))
        assertFalse(Es256.verifyRaw(secondary.leaf.publicKey, transcript, proof.rawBytes()))
        assertNotNull(claimObj["tvInfo"])
    }

    @Test
    fun challengeResponseRejectsBadNoncePurposeExpiryAndProtocol() {
        fun clientReturning(body: String): TvPairingClient {
            val t = RecordingTransport { jsonResponse(201, body) }
            return TvPairingClient(t, clock, config)
        }
        val base = challengeBody()
        val badNonce = clientReturning(challengeBody(nonceValue = "A".repeat(42)))
        assertFailure(PairingFailureReason.INVALID_RESPONSE) { badNonce.requestChallenge() }
        val badPurpose = clientReturning(challengeBody(purpose = "browser_claim"))
        assertFailure(PairingFailureReason.INVALID_RESPONSE) { badPurpose.requestChallenge() }
        val expired = clientReturning(challengeBody(expiry = now))
        assertFailure(PairingFailureReason.CHALLENGE_EXPIRED) { expired.requestChallenge() }
        val tooLong = clientReturning(challengeBody(expiry = now.plusSeconds(121).plus(config.clockSkew).plusSeconds(1)))
        assertFailure(PairingFailureReason.INVALID_RESPONSE) { tooLong.requestChallenge() }
        val badProtocol = clientReturning(base.replace("\"1.0\"", "\"2.0\""))
        assertFailure(PairingFailureReason.PROTOCOL_MISMATCH) { badProtocol.requestChallenge() }
        val invalidJson = clientReturning("{")
        assertFailure(PairingFailureReason.INVALID_RESPONSE) { invalidJson.requestChallenge() }
    }

    @Test
    fun claimRejectsMalformedCodeAndExpiredChallengeWithoutNetwork() {
        val transport = RecordingTransport {
            jsonResponse(201, challengeBody())
        }
        val client = TvPairingClient(transport, clock, config)
        val challenge = client.requestChallenge()
        val before = transport.requests.size
        assertFailure(PairingFailureReason.CODE_INVALID) {
            client.claimTv("1234567", challenge, primary.key, tvInfo)
        }
        assertFailure(PairingFailureReason.CODE_INVALID) {
            client.claimTv("1234567a", challenge, primary.key, tvInfo)
        }
        clock.advance(Duration.ofSeconds(121))
        assertFailure(PairingFailureReason.CHALLENGE_EXPIRED) {
            client.claimTv("48291357", challenge, primary.key, tvInfo)
        }
        assertEquals(before, transport.requests.size)
    }

    @Test
    fun pendingMustBePendingOnlyForTvAndBounded() {
        fun claimClient(body: String): TvPairingClient {
            val t = RecordingTransport { req ->
                when (req.path) {
                    "/v1/pairings/challenges" -> jsonResponse(201, challengeBody())
                    else -> jsonResponse(202, body)
                }
            }
            return TvPairingClient(t, clock, config)
        }
        val wrongStatus = claimClient(pendingBody(status = "pending_physical_approval"))
        val ch1 = wrongStatus.requestChallenge()
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            wrongStatus.claimTv("48291357", ch1, primary.key, tvInfo)
        }
        val browserKind = claimClient(pendingBody(kind = "browser", status = "pending_physical_approval"))
        val ch2 = browserKind.requestChallenge()
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            browserKind.claimTv("48291357", ch2, primary.key, tvInfo)
        }
        val tooLong = claimClient(pendingBody(expiry = now.plusSeconds(126)))
        val ch3 = tooLong.requestChallenge()
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            tooLong.claimTv("48291357", ch3, primary.key, tvInfo)
        }
        val badSecret = claimClient(pendingBody(secret = "short"))
        val ch4 = badSecret.requestChallenge()
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            badSecret.claimTv("48291357", ch4, primary.key, tvInfo)
        }
        val badVerification = claimClient(pendingBody(verification = "12345"))
        val ch5 = badVerification.requestChallenge()
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            badVerification.claimTv("48291357", ch5, primary.key, tvInfo)
        }
    }

    @Test
    fun pollUsesBodySecretNeverUrlAndAcceptsValidatedEnrollment() {
        val pending = pendingForTest()
        val transport = RecordingTransport {
            jsonResponse(200, approvedBody(primary))
        }
        val client = TvPairingClient(transport, clock, config)
        val result = client.pollTvClaim(pending, primary.key)
        assertTrue(result is TvClaimPollResult.Approved)
        val enrollment = (result as TvClaimPollResult.Approved).enrollment
        assertEquals("dev_synthetic_tv_0001", enrollment.deviceId)
        assertEquals("room_synthetic_living", enrollment.roomId)
        assertEquals(primary.fingerprint, enrollment.certificateFingerprintSha256)
        assertEquals(primary.key.publicKeyJwk(), enrollment.leafPublicKey)
        val req = transport.requests.single()
        assertEquals("POST", req.method)
        assertEquals("/v1/pairings/claims/claim_synthetic_tv_0001/status", req.path)
        assertFalse(req.path.contains("c3ludGhldGlj"))
        assertFalse(req.path.contains("307914"))
        val body = PairingJson.objectValue(req.body!!)
        assertEquals("c3ludGhldGljLXBvbGwtc2VjcmV0LW5vdC1yZWFsLTAwMDAwMDAwMDE", (body["pollSecret"] as JsonValue.Str).value)
        assertEquals(setOf("protocolVersion", "pollSecret"), body.keys)
    }

    @Test
    fun approvedChainMustBindKeyFingerprintAndValidity() {
        val pending = pendingForTest()
        fun pollWith(enrollmentJson: String): TvPairingClient {
            val body = PairingJson.stringifyObject(
                "protocolVersion" to JsonValue.Str("1.0"),
                "claimId" to JsonValue.Str("claim_synthetic_tv_0001"),
                "kind" to JsonValue.Str("tv"),
                "status" to JsonValue.Str("approved"),
                "enrollment" to PairingJson.parse(enrollmentJson),
            )
            val t = RecordingTransport { jsonResponse(200, body) }
            return TvPairingClient(t, clock, config)
        }
        // Server returns the certificate for a different key than the claimed Keystore key.
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            pollWith(secondary.enrollmentJson()).pollTvClaim(pending, primary.key)
        }
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            pollWith(primary.enrollmentJson(fingerprintOverride = "a".repeat(64))).pollTvClaim(pending, primary.key)
        }
        val tamperedBase = (PairingJson.parse(primary.enrollmentJson()) as JsonValue.Obj).values
        val tamperedMap = LinkedHashMap(tamperedBase)
        tamperedMap["certificateChainPem"] = JsonValue.Arr(
            listOf(
                JsonValue.Str(primary.certificateChainPem[0]),
                JsonValue.Str(secondary.certificateChainPem[0]),
            )
        )
        val tamperedChain = PairingJson.stringify(JsonValue.Obj(tamperedMap))
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            pollWith(tamperedChain).pollTvClaim(pending, primary.key)
        }
        // Valid bundle, but injected clock is years later: certificate expired.
        val lateClock = MutableClock(now.plus(Duration.ofDays(4000)))
        val latePending = TvClaimPending(
            claimId = pending.claimId,
            pollSecret = pending.pollSecret,
            kind = pending.kind,
            status = pending.status,
            verificationNumber = pending.verificationNumber,
            expiresAt = lateClock.now.plusSeconds(100),
            receivedAt = lateClock.now,
        )
        val lateBody = approvedBody(primary)
        val lateTransport = RecordingTransport { jsonResponse(200, lateBody) }
        val expiredClient = TvPairingClient(lateTransport, lateClock, config)
        assertFailure(PairingFailureReason.CERTIFICATE_EXPIRED) {
            expiredClient.pollTvClaim(latePending, primary.key)
        }
    }

    @Test
    fun pendingPollCannotExtendDeadlineAndChecksMatchingNumber() {
        val pending = pendingForTest()
        val extendedBody = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str("1.0"),
            "claimId" to JsonValue.Str("claim_synthetic_tv_0001"),
            "kind" to JsonValue.Str("tv"),
            "status" to JsonValue.Str("pending_console_approval"),
            "verificationNumber" to JsonValue.Str("307914"),
            "expiresAt" to JsonValue.Str(now.plusSeconds(110).toString()),
        )
        val t1 = RecordingTransport { jsonResponse(200, extendedBody) }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(t1, clock, config).pollTvClaim(pending, primary.key)
        }
        val wrongNumber = extendedBody.replace("307914", "307915")
        val t2 = RecordingTransport { jsonResponse(200, wrongNumber) }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(t2, clock, config).pollTvClaim(pending, primary.key)
        }
        val samePending = extendedBody.replace(now.plusSeconds(110).toString(), now.plusSeconds(100).toString())
        val t3 = RecordingTransport { jsonResponse(200, samePending) }
        val child = TvPairingClient(t3, clock, config).pollTvClaim(pending, primary.key)
        assertTrue(child is TvClaimPollResult.Pending)
        assertEquals("307914", (child as TvClaimPollResult.Pending).pending.verificationNumber)
    }

    @Test
    fun terminalPollStatusesAreHandledWithoutGrantOrEnrollment() {
        val pending = pendingForTest()
        fun pollFor(status: String, extra: String = ""): PairingResponse {
            val body = """{"protocolVersion":"1.0","claimId":"claim_synthetic_tv_0001","kind":"tv","status":"$status"$extra}"""
            return jsonResponse(200, body)
        }
        val rejected = TvPairingClient(
            RecordingTransport { pollFor("rejected", ",\"reason\":\"console_rejected\"") }, clock, config,
        ).pollTvClaim(pending, primary.key)
        assertTrue(rejected is TvClaimPollResult.Rejected)
        val wrongRejectReason = TvPairingClient(
            RecordingTransport { pollFor("rejected", ",\"reason\":\"tv_rejected\"") }, clock, config,
        )
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            wrongRejectReason.pollTvClaim(pending, primary.key)
        }
        val consumed = TvPairingClient(RecordingTransport { pollFor("consumed") }, clock, config)
            .pollTvClaim(pending, primary.key)
        assertTrue(consumed is TvClaimPollResult.Consumed)
        val expired = TvPairingClient(RecordingTransport { pollFor("expired") }, clock, config)
            .pollTvClaim(pending, primary.key)
        assertTrue(expired is TvClaimPollResult.Expired)
        // Local clock expiry blocks polling without touching the network.
        val transport = RecordingTransport { error("should not send") }
        val localExpired = TvPairingClient(transport, MutableClock(now.plusSeconds(200)), config)
            .pollTvClaim(pending, primary.key)
        assertTrue(localExpired is TvClaimPollResult.Expired)
        assertTrue(transport.requests.isEmpty())
        // Approved response for a browser claim or missing enrollment is invalid.
        val badApproved = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str("1.0"),
            "claimId" to JsonValue.Str("claim_synthetic_tv_0001"),
            "kind" to JsonValue.Str("tv"),
            "status" to JsonValue.Str("approved"),
        )
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(RecordingTransport { jsonResponse(200, badApproved) }, clock, config)
                .pollTvClaim(pending, primary.key)
        }
    }

    private fun renewalChallengeBody(
        id: String = "challenge_synthetic_0003",
        expiry: Instant = now.plusSeconds(120),
        purpose: String = "tv_renewal",
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
        authFingerprint: String = primary.fingerprint,
        nonceValue: String = nonce,
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "challengeId" to JsonValue.Str(id),
        "nonce" to JsonValue.Str(nonceValue),
        "purpose" to JsonValue.Str(purpose),
        "deviceId" to JsonValue.Str(deviceId),
        "roomId" to JsonValue.Str(roomId),
        "authCertificateFingerprintSha256" to JsonValue.Str(authFingerprint),
        "expiresAt" to JsonValue.Str(expiry.toString()),
    )

    private fun renewalBinding(
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
        authFingerprint: String = primary.fingerprint,
    ) = TvRenewalBinding(deviceId, roomId, authFingerprint)

    private fun renewResponseBody(
        identity: TestIdentity,
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
        renewedAt: Instant = now,
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "renewedAt" to JsonValue.Str(renewedAt.toString()),
        "enrollment" to PairingJson.parse(identity.enrollmentJson(deviceId = deviceId, roomId = roomId)),
    )

    private fun renewalChallenge(
        purpose: PairingPurpose = PairingPurpose.TV_RENEWAL,
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
        authFingerprint: String = primary.fingerprint,
        expiresAt: Instant = now.plusSeconds(100),
        receivedAt: Instant = now,
        nonceValue: String = nonce,
    ) = TvRenewalChallenge(
        challengeId = "challenge_synthetic_0003",
        nonce = nonceValue,
        purpose = purpose,
        deviceId = deviceId,
        roomId = roomId,
        authCertificateFingerprintSha256 = authFingerprint,
        expiresAt = expiresAt,
        receivedAt = receivedAt,
    )

    @Test
    fun renewalChallengeUsesMtlsRenewalEndpointAndBindsIdentity() {
        val transport = RecordingTransport {
            jsonResponse(201, renewalChallengeBody())
        }
        val client = TvPairingClient(transport, clock, config)
        val challenge = client.requestRenewalChallenge(renewalBinding())
        assertEquals("challenge_synthetic_0003", challenge.challengeId)
        assertEquals(nonce, challenge.nonce)
        assertEquals(PairingPurpose.TV_RENEWAL, challenge.purpose)
        assertEquals("dev_synthetic_tv_0001", challenge.deviceId)
        assertEquals("room_synthetic_living", challenge.roomId)
        assertEquals(primary.fingerprint, challenge.authCertificateFingerprintSha256)
        assertEquals(now.plusSeconds(120), challenge.expiresAt)
        assertFalse(challenge.toString().contains(nonce))

        val req = transport.requests.single()
        assertEquals("POST", req.method)
        assertEquals("/v1/tv/certificates/renewal-challenges", req.path)
        assertTrue(req.requiresMtls)
        assertEquals("""{"protocolVersion":"1.0","purpose":"tv_renewal"}""", req.body)

        // The unauthenticated enrollment challenge endpoint never accepts tv_renewal.
        val noNetwork = RecordingTransport { error("must not hit network") }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(noNetwork, clock, config).requestChallenge(PairingPurpose.TV_RENEWAL)
        }
        assertTrue(noNetwork.requests.isEmpty())

        fun challengeClientReturning(body: String): TvPairingClient =
            TvPairingClient(RecordingTransport { jsonResponse(201, body) }, clock, config)
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            challengeClientReturning(renewalChallengeBody(nonceValue = "A".repeat(42)))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            challengeClientReturning(renewalChallengeBody(purpose = "tv_claim"))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            challengeClientReturning(renewalChallengeBody(deviceId = "dev_synthetic_other"))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            challengeClientReturning(renewalChallengeBody(roomId = "room_synthetic_other"))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            challengeClientReturning(renewalChallengeBody(authFingerprint = secondary.fingerprint))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.CHALLENGE_EXPIRED) {
            challengeClientReturning(renewalChallengeBody(expiry = now))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            challengeClientReturning(
                renewalChallengeBody(expiry = now.plusSeconds(121).plus(config.clockSkew).plusSeconds(1)),
            ).requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.PROTOCOL_MISMATCH) {
            challengeClientReturning(renewalChallengeBody().replace("\"1.0\"", "\"2.0\""))
                .requestRenewalChallenge(renewalBinding())
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            challengeClientReturning("{").requestRenewalChallenge(renewalBinding())
        }
        val malformedBindingTransport = RecordingTransport { error("must reject before network") }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(malformedBindingTransport, clock, config)
                .requestRenewalChallenge(renewalBinding(authFingerprint = "not-a-fingerprint"))
        }
        assertTrue(malformedBindingTransport.requests.isEmpty())
    }

    @Test
    fun renewalSignsDomainSeparatedProofAndValidatesResponse() {
        val newIdentity = SyntheticPki.identity("protocol-renewed")
        val transport = RecordingTransport { req ->
            when (req.path) {
                "/v1/tv/certificates/renewal-challenges" -> jsonResponse(201, renewalChallengeBody())
                "/v1/tv/certificates/renew" -> jsonResponse(200, renewResponseBody(newIdentity))
                else -> error("unexpected ${req.path}")
            }
        }
        val client = TvPairingClient(transport, clock, config)
        val binding = renewalBinding()
        val challenge = client.requestRenewalChallenge(binding)
        val enrollment = client.renewCertificate(binding, newIdentity.key, challenge)
        assertEquals(newIdentity.fingerprint, enrollment.certificateFingerprintSha256)
        assertEquals(newIdentity.key.publicKeyJwk(), enrollment.leafPublicKey)
        assertEquals("dev_synthetic_tv_0001", enrollment.deviceId)
        assertEquals("room_synthetic_living", enrollment.roomId)

        assertEquals(2, transport.requests.size)
        val challengeReq = transport.requests[0]
        assertEquals("/v1/tv/certificates/renewal-challenges", challengeReq.path)
        assertTrue(challengeReq.requiresMtls)
        assertEquals("""{"protocolVersion":"1.0","purpose":"tv_renewal"}""", challengeReq.body)

        val renewReq = transport.requests[1]
        assertEquals("POST", renewReq.method)
        assertEquals("/v1/tv/certificates/renew", renewReq.path)
        assertTrue(renewReq.requiresMtls)
        val body = PairingJson.objectValue(renewReq.body!!)
        assertEquals(setOf("protocolVersion", "challengeId", "clientPublicKey", "proof"), body.keys)
        assertEquals("challenge_synthetic_0003", (body["challengeId"] as JsonValue.Str).value)
        val jwk = PublicKeyJwk.parse(body["clientPublicKey"]!!)
        assertEquals(newIdentity.key.publicKeyJwk(), jwk)
        assertNull((body["clientPublicKey"] as JsonValue.Obj).values["d"])
        val proof = ProofSignature.parse(body["proof"]!!)
        val transcript = PairingProofTranscript.renewal(
            challengeId = "challenge_synthetic_0003",
            nonce = nonce,
            purpose = PairingPurpose.TV_RENEWAL,
            deviceId = "dev_synthetic_tv_0001",
            roomId = "room_synthetic_living",
            authCertificateFingerprintSha256 = primary.fingerprint,
            newPublicKeyThumbprintSha256 = newIdentity.key.publicKeyJwk().thumbprintSha256Hex(),
        )
        assertTrue(Es256.verifyRaw(newIdentity.leaf.publicKey, transcript, proof.rawBytes()))
        assertFalse(Es256.verifyRaw(primary.leaf.publicKey, transcript, proof.rawBytes()))
        val legacyTranscript = PairingProofTranscript.canonical(
            "challenge_synthetic_0003", nonce, PairingPurpose.TV_CLAIM, "",
        )
        assertFalse(transcript.contentEquals(legacyTranscript))
        assertFalse(Es256.verifyRaw(newIdentity.leaf.publicKey, legacyTranscript, proof.rawBytes()))
        assertEquals(newIdentity.key.publicKeyJwk().thumbprintSha256Hex(), jwk.thumbprintSha256Hex())

        // Omitting the challenge requests a fresh mTLS renewal challenge first.
        val autoTransport = RecordingTransport { req ->
            when (req.path) {
                "/v1/tv/certificates/renewal-challenges" -> jsonResponse(201, renewalChallengeBody())
                "/v1/tv/certificates/renew" -> jsonResponse(200, renewResponseBody(newIdentity))
                else -> error("unexpected ${req.path}")
            }
        }
        TvPairingClient(autoTransport, clock, config).renewCertificate(binding, newIdentity.key)
        assertEquals(
            listOf("/v1/tv/certificates/renewal-challenges", "/v1/tv/certificates/renew"),
            autoTransport.requests.map { it.path },
        )

        // Device/room change must be rejected even with a valid chain and proof.
        val changedDevice = RecordingTransport { req ->
            when (req.path) {
                "/v1/tv/certificates/renewal-challenges" -> jsonResponse(201, renewalChallengeBody())
                else -> jsonResponse(200, renewResponseBody(newIdentity, deviceId = "dev_synthetic_other"))
            }
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            TvPairingClient(changedDevice, clock, config)
                .renewCertificate(binding, newIdentity.key)
        }
        // New key must match returned leaf key.
        val wrongKeyTransport = RecordingTransport { req ->
            when (req.path) {
                "/v1/tv/certificates/renewal-challenges" -> jsonResponse(201, renewalChallengeBody())
                else -> jsonResponse(200, renewResponseBody(newIdentity))
            }
        }
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            TvPairingClient(wrongKeyTransport, clock, config)
                .renewCertificate(binding, primary.key)
        }
    }

    @Test
    fun renewalRejectsWrongPurposeExpiredOrUnboundChallengeWithoutNetwork() {
        val transport = RecordingTransport { error("must not hit network") }
        val client = TvPairingClient(transport, clock, config)
        val binding = renewalBinding()
        val key = SyntheticPki.identity("protocol-renewal-negative").key

        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            client.renewCertificate(binding, key, renewalChallenge(purpose = PairingPurpose.TV_CLAIM))
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            client.renewCertificate(binding, key, renewalChallenge(deviceId = "dev_synthetic_other"))
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            client.renewCertificate(binding, key, renewalChallenge(roomId = "room_synthetic_other"))
        }
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            client.renewCertificate(binding, key, renewalChallenge(authFingerprint = secondary.fingerprint))
        }
        assertFailure(PairingFailureReason.CHALLENGE_EXPIRED) {
            client.renewCertificate(binding, key, renewalChallenge(expiresAt = now))
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            client.renewCertificate(
                binding,
                key,
                renewalChallenge(expiresAt = now.plusSeconds(500)),
            )
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            client.renewCertificate(binding, key, renewalChallenge(nonceValue = "short"))
        }
        @Suppress("DEPRECATION")
        assertFailure(PairingFailureReason.RENEWAL_FAILED) {
            client.renewCertificate("dev_synthetic_tv_0001", "room_synthetic_living", key, null)
        }
        assertTrue(transport.requests.isEmpty())
    }

    @Test
    fun renewalMapsAuthFailuresToGenericHebrewFailureWithoutLeakingSecrets() {
        val newIdentity = SyntheticPki.identity("protocol-renewal-errors")
        fun failure(status: Int, body: String): PairingException {
            val transport = RecordingTransport {
                PairingResponse(
                    status,
                    mapOf("Cache-Control" to listOf("no-store")),
                    body,
                )
            }
            val client = TvPairingClient(transport, clock, config)
            return assertThrows(PairingException::class.java) {
                client.renewCertificate(
                    renewalBinding(),
                    newIdentity.key,
                    renewalChallenge(),
                )
            }
        }
        val pairingFailed = failure(
            401,
            """{"error":{"code":"pairing_failed","message":"renewal rejected","supportCode":"SUP-ABC123","retryable":false}}""",
        )
        assertEquals(PairingFailureReason.RENEWAL_FAILED, pairingFailed.reason)
        assertEquals(401, pairingFailed.httpStatus)
        assertEquals("pairing_failed", pairingFailed.serverErrorCode)
        assertEquals("SUP-ABC123", pairingFailed.supportCode)
        assertTrue(pairingFailed.message!!.any { it in '\u0590'..'\u05FF' })
        assertFalse(pairingFailed.toString().contains("challenge_synthetic_0003"))

        val expired = failure(
            401,
            """{"error":{"code":"session_expired","message":"expired","retryable":false}}""",
        )
        assertEquals(PairingFailureReason.RENEWAL_FAILED, expired.reason)
        assertEquals("session_expired", expired.serverErrorCode)

        val rateLimited = failure(
            429,
            """{"error":{"code":"rate_limited","message":"rate","retryable":true}}""",
        )
        assertEquals(PairingFailureReason.RATE_LIMITED, rateLimited.reason)
        assertEquals(429, rateLimited.httpStatus)
    }

    @Test
    fun httpFailuresMapWithoutLeakingSecretsAndRequireNoStore() {
        val pending = pendingForTest()
        val errorBody = """
            {"error":{"code":"rate_limited","message":"יותר מדי ניסיונות","supportCode":"SUP-ABC123","retryable":true}}
        """.trimIndent()
        val t = RecordingTransport {
            PairingResponse(
                429,
                mapOf("Retry-After" to listOf("30"), "Cache-Control" to listOf("no-store")),
                errorBody,
            )
        }
        val error = assertThrows(PairingException::class.java) {
            TvPairingClient(t, clock, config).pollTvClaim(pending, primary.key)
        }
        assertEquals(PairingFailureReason.RATE_LIMITED, error.reason)
        assertEquals(429, error.httpStatus)
        assertEquals("rate_limited", error.serverErrorCode)
        assertEquals("SUP-ABC123", error.supportCode)
        assertEquals(30, error.retryAfterSeconds)
        assertTrue(error.message!!.any { it in '\u0590'..'\u05FF' })
        assertFalse(error.toString().contains(pending.pollSecret))
        assertFalse(error.message!!.contains(pending.pollSecret))

        val missingNoStore = RecordingTransport {
            PairingResponse(200, emptyMap(), """{"x":1}""")
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingClient(missingNoStore, clock, config).pollTvClaim(pending, primary.key)
        }
        val leakyError = RecordingTransport {
            PairingResponse(
                400,
                mapOf("Cache-Control" to listOf("no-store")),
                """{"error":{"code":"invalid_request","message":"48291357","supportCode":"SUP-ABC123","retryable":false}}""",
            )
        }
        val leaky = assertThrows(PairingException::class.java) {
            TvPairingClient(leakyError, clock, config).pollTvClaim(pending, primary.key)
        }
        assertNull(leaky.serverErrorCode)
        assertFalse(leaky.toString().contains("48291357"))
    }

    @Test
    fun serverOriginRejectsInsecureAndNonOwnerHosts() {
        assertEquals("https://hub.example.com", ServerOrigin.parse("https://hub.example.com/").baseUrl)
        assertEquals("https://hub.example.com:8443", ServerOrigin.parse("https://hub.example.com:8443").baseUrl)
        for (bad in listOf(
            "http://hub.example.com",
            "https://user:pass@hub.example.com",
            "https://hub.example.com/path",
            "https://hub.example.com?x=1",
            "https://hub.example.com#frag",
            "https://127.0.0.1",
            "https://[::1]",
            "https://localhost",
            "https://hub",
            "https://hub.example.com:99999",
        )) {
            assertFailure(PairingFailureReason.HTTPS_REQUIRED) { ServerOrigin.parse(bad) }
        }
    }

    private fun assertFailure(reason: PairingFailureReason, block: () -> Unit) {
        val error = assertThrows(PairingException::class.java) { block() }
        assertEquals(reason, error.reason)
    }
}
