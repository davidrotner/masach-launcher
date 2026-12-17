package io.github.davidrotner.masach.remote.pairing

import java.time.Clock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** End-to-end renewal compatibility against an isolated local hub on loopback. */
class RenewalHubE2eTest {
    private data class EnrolledTv(
        val repository: TvPairingRepository,
        val keyStore: FakePairingKeyStore,
        val storage: PairingStorage,
        val identity: TvClientIdentity,
        val mtlsTransport: HttpsPairingTransport,
        val client: TvPairingClient,
        val config: PairingConfig,
        val verifier: TvEnrollmentVerifier,
        val clock: Clock,
    )

    private fun enroll(hub: LocalHub, config: PairingConfig = PairingConfig()): EnrolledTv {
        val clock = Clock.systemUTC()
        val keyStore = FakePairingKeyStore()
        keyStore.nextKeyFactory = { generateSoftwarePairingKey() }
        val storage = FilePairingStorage(TestStorage.tempFile(), allowLoopbackTestOrigin = true)
        val verifier = TvEnrollmentVerifier(listOf(hub.caPem))
        val repository = TvPairingRepository(storage, keyStore, clock, config, verifier, true)
        val origin = hub.origin
        val bootstrapTransport = HttpsPairingTransport.forTestTrust(origin, config, null, listOf(hub.caPem))
        val bootstrapClient = TvPairingClient(bootstrapTransport, clock, config, verifier)
        val code = hub.invite("סלון בדיקה")
        val key = repository.createPendingKey()
        val challenge = bootstrapClient.requestChallenge(PairingPurpose.TV_CLAIM)
        val pending = bootstrapClient.claimTv(
            code,
            challenge,
            key,
            TvVersionInfo("2.0.0", 3, "stable", "abcdef0"),
        )
        hub.approveTvClaim(pending.claimId, pending.verificationNumber)
        var enrollment: ValidatedTvEnrollment? = null
        for (attempt in 0 until 20) {
            when (val polled = bootstrapClient.pollTvClaim(pending, key)) {
                is TvClaimPollResult.Approved -> {
                    enrollment = polled.enrollment
                    break
                }
                is TvClaimPollResult.Pending -> Thread.sleep(50)
                else -> fail("unexpected enrollment poll result: $polled")
            }
        }
        val approved = enrollment ?: error("missing enrollment")
        val record = repository.completeEnrollment(origin, key, approved)
        val identity = repository.createMtlsIdentity()
        assertEquals(record.certificateFingerprintSha256, identity.certificateFingerprintSha256)
        val mtlsTransport = HttpsPairingTransport.forTestTrust(origin, config, identity.keyManager, listOf(hub.caPem))
        val mtlsClient = TvPairingClient(mtlsTransport, clock, config, verifier)
        return EnrolledTv(
            repository = repository,
            keyStore = keyStore,
            storage = storage,
            identity = identity,
            mtlsTransport = mtlsTransport,
            client = mtlsClient,
            config = config,
            verifier = verifier,
            clock = clock,
        )
    }

    private fun rawError(response: PairingResponse): PairingException {
        val error = assertThrows(PairingException::class.java) {
            PairingHttp.parseObject(response, expectedStatus = 200)
        }
        return error
    }

    @Test
    fun endToEndRenewalRotationBoundedRecoveryAndReplayRejection() {
        LocalHub().use { hub ->
            val tv = enroll(hub)
            val oldDeviceId = tv.identity.deviceId
            val oldRoomId = tv.identity.roomId
            val oldFingerprint = tv.identity.certificateFingerprintSha256
            val oldKeyAlias = tv.identity.keyAlias

            // Enrollment endpoint never accepts tv_renewal even over mTLS.
            val enrollmentEndpoint = tv.mtlsTransport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/pairings/challenges",
                    body = """{"protocolVersion":"1.0","purpose":"tv_renewal"}""",
                    requiresMtls = true,
                )
            )
            assertEquals(400, enrollmentEndpoint.status)
            assertEquals("invalid_request", rawError(enrollmentEndpoint).serverErrorCode)

            // Legacy tv_claim + empty-code proof is rejected by the real hub.
            val legacyKey = tv.repository.createPendingKey()
            val legacyChallenge = tv.client.requestRenewalChallenge(tv.identity)
            val legacyTranscript = PairingProofTranscript.canonical(
                legacyChallenge.challengeId,
                legacyChallenge.nonce,
                PairingPurpose.TV_CLAIM,
                "",
            )
            val legacyProof = legacyKey.signProof(legacyTranscript)
            val legacyBody = PairingJson.stringify(
                JsonValue.Obj(
                    linkedMapOf(
                        "protocolVersion" to JsonValue.Str("1.0"),
                        "challengeId" to JsonValue.Str(legacyChallenge.challengeId),
                        "clientPublicKey" to legacyKey.publicKeyJwk().toJsonValue(),
                        "proof" to legacyProof.toJsonValue(),
                    )
                )
            )
            val legacyResponse = tv.mtlsTransport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/tv/certificates/renew",
                    body = legacyBody,
                    requiresMtls = true,
                )
            )
            val legacyError = rawError(legacyResponse)
            assertEquals(401, legacyError.httpStatus)
            assertEquals("pairing_failed", legacyError.serverErrorCode)
            tv.repository.discardPendingKey(legacyKey)

            // Valid renewal over old mTLS with a fresh new Keystore key.
            val newKey = tv.repository.createPendingKey()
            val challenge = tv.client.requestRenewalChallenge(tv.identity)
            assertEquals(oldDeviceId, challenge.deviceId)
            assertEquals(oldRoomId, challenge.roomId)
            assertEquals(oldFingerprint, challenge.authCertificateFingerprintSha256)
            assertEquals(PairingPurpose.TV_RENEWAL, challenge.purpose)
            val renewal = tv.client.renewCertificate(tv.identity, newKey, challenge)
            assertEquals(oldDeviceId, renewal.deviceId)
            assertEquals(oldRoomId, renewal.roomId)
            assertEquals(newKey.publicKeyJwk(), renewal.leafPublicKey)
            assertNotEquals(oldFingerprint, renewal.certificateFingerprintSha256)

            // Replaying the consumed challenge with the old recovery certificate
            // is rejected and issues no second rotation.
            val replayError = assertThrows(PairingException::class.java) {
                tv.client.renewCertificate(tv.identity, newKey, challenge, tv.mtlsTransport)
            }
            assertEquals(PairingFailureReason.RENEWAL_FAILED, replayError.reason)
            assertEquals(401, replayError.httpStatus)
            assertEquals("pairing_failed", replayError.serverErrorCode)

            // Old certificate is recovery-only: never accepted on ordinary TV APIs.
            val oldCertGrants = tv.mtlsTransport.execute(
                PairingRequest(
                    method = "GET",
                    path = "/v1/devices/$oldDeviceId/grants",
                    requiresMtls = true,
                )
            )
            assertEquals(401, oldCertGrants.status)

            val updated = tv.repository.completeRenewal(newKey, renewal)
            assertEquals(oldDeviceId, updated.deviceId)
            assertEquals(oldRoomId, updated.roomId)
            assertEquals(newKey.alias, updated.keyAlias)
            assertEquals(renewal.certificateFingerprintSha256, updated.certificateFingerprintSha256)
            assertEquals(setOf(newKey.alias), tv.keyStore.keys.keys)
            assertFalse(tv.keyStore.keys.containsKey(oldKeyAlias))
            val updatedRecord = tv.repository.loadCurrentOrNull()
            assertEquals(updated, updatedRecord)

            // Lost response after the server commits rotation: TV keeps old record/key,
            // discards the pending key, then recovers with a fresh challenge/cert within grace.
            val updatedIdentity = tv.repository.createMtlsIdentity()
            val updatedTransport = HttpsPairingTransport.forTestTrust(
                updatedIdentity.serverOrigin,
                tv.config,
                updatedIdentity.keyManager,
                listOf(hub.caPem),
            )
            val updatedClient = TvPairingClient(updatedTransport, tv.clock, tv.config, tv.verifier)
            var dropped = false
            val droppingTransport = object : PairingTransport {
                override fun execute(request: PairingRequest): PairingResponse {
                    val response = updatedTransport.execute(request)
                    if (request.path == "/v1/tv/certificates/renew") {
                        dropped = true
                        throw PairingException(PairingFailureReason.NETWORK_UNAVAILABLE)
                    }
                    return response
                }
            }
            val dropError = assertThrows(PairingException::class.java) {
                tv.repository.renewCurrent(updatedClient, droppingTransport)
            }
            assertEquals(PairingFailureReason.NETWORK_UNAVAILABLE, dropError.reason)
            assertTrue(dropped)
            val afterDrop = tv.repository.loadCurrentOrNull()
            assertEquals(updated, afterDrop)
            assertEquals(setOf(updated.keyAlias), tv.keyStore.keys.keys)

            // Fresh challenge over old (now recovery) mTLS identity recovers the rotation.
            val recovered = tv.repository.renewCurrent(updatedClient, updatedTransport)
            assertEquals(oldDeviceId, recovered.deviceId)
            assertEquals(oldRoomId, recovered.roomId)
            assertNotEquals(updated.certificateFingerprintSha256, recovered.certificateFingerprintSha256)
            assertEquals(setOf(recovered.keyAlias), tv.keyStore.keys.keys)
            val recoveredIdentity = tv.repository.createMtlsIdentity()
            assertEquals(recovered.certificateFingerprintSha256, recoveredIdentity.certificateFingerprintSha256)
            val recoveredGrants = HttpsPairingTransport.forTestTrust(
                recoveredIdentity.serverOrigin,
                tv.config,
                recoveredIdentity.keyManager,
                listOf(hub.caPem),
            ).execute(
                PairingRequest(
                    method = "GET",
                    path = "/v1/devices/$oldDeviceId/grants",
                    requiresMtls = true,
                )
            )
            assertEquals(200, recoveredGrants.status)
        }
    }

    @Test
    fun expiredRecoveryGraceClearsLocalPairingAndRequiresNewEnrollment() {
        val timing = mapOf<String, JsonValue>(
            "recovery_grace_seconds" to JsonValue.Num("0.4", 0.4),
            "sweep_interval_seconds" to JsonValue.Num("0.05", 0.05),
        )
        LocalHub(timing).use { hub ->
            val tv = enroll(hub)
            val oldDeviceId = tv.identity.deviceId
            val droppingTransport = object : PairingTransport {
                override fun execute(request: PairingRequest): PairingResponse {
                    val response = tv.mtlsTransport.execute(request)
                    if (request.path == "/v1/tv/certificates/renew") {
                        throw PairingException(PairingFailureReason.NETWORK_UNAVAILABLE)
                    }
                    return response
                }
            }
            val dropError = assertThrows(PairingException::class.java) {
                tv.repository.renewCurrent(tv.client, droppingTransport)
            }
            assertEquals(PairingFailureReason.NETWORK_UNAVAILABLE, dropError.reason)
            assertEquals(tv.identity.certificateFingerprintSha256, tv.repository.loadCurrentOrNull()!!.certificateFingerprintSha256)

            Thread.sleep(900)
            val expiredError = assertThrows(PairingException::class.java) {
                tv.repository.renewCurrent(tv.client, tv.mtlsTransport)
            }
            assertEquals(PairingFailureReason.RENEWAL_FAILED, expiredError.reason)
            assertEquals(401, expiredError.httpStatus)
            assertTrue(
                expiredError.serverErrorCode == "session_expired" ||
                    expiredError.serverErrorCode == "unauthenticated",
            )
            assertNull(tv.repository.loadCurrentOrNull())
            assertNull(tv.storage.load())
            assertTrue(tv.keyStore.keys.isEmpty())
            assertThrows(PairingException::class.java) { tv.repository.createMtlsIdentity() }

            // A fresh console pairing with a new deviceId restores service.
            val reenrolled = enroll(hub)
            assertNotEquals(oldDeviceId, reenrolled.identity.deviceId)
            assertEquals(
                reenrolled.identity.certificateFingerprintSha256,
                reenrolled.repository.loadCurrentOrNull()!!.certificateFingerprintSha256,
            )
        }
    }
}
