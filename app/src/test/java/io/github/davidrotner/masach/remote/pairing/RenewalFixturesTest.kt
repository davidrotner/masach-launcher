package io.github.davidrotner.masach.remote.pairing

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Compatibility tests against contracts/v1 shared renewal fixtures (no private keys). */
class RenewalFixturesTest {
    private val fixtureRoot = PairingJson.objectValue(
        repoFile("contracts/v1/fixtures/protocol-cases.json").readText(Charsets.UTF_8)
    )

    private fun obj(value: JsonValue?): Map<String, JsonValue> =
        (value as? JsonValue.Obj)?.values ?: error("expected object")

    private fun arr(value: JsonValue?): List<JsonValue> =
        (value as? JsonValue.Arr)?.values ?: error("expected array")

    private fun str(value: JsonValue?): String =
        (value as? JsonValue.Str)?.value ?: error("expected string")

    private fun bool(value: JsonValue?): Boolean =
        (value as? JsonValue.Bool)?.value ?: error("expected boolean")

    private fun keys(): Map<String, PublicKeyJwk> {
        val root = obj(fixtureRoot["keys"])
        return root.mapValues { (_, value) -> PublicKeyJwk.parse(value) }
    }

    private fun renewalFieldsTranscript(fields: Map<String, JsonValue>): ByteArray =
        PairingProofTranscript.renewal(
            challengeId = str(fields["challengeId"]),
            nonce = str(fields["nonce"]),
            purpose = PairingPurpose.fromWire(str(fields["purpose"]))!!,
            deviceId = str(fields["deviceId"]),
            roomId = str(fields["roomId"]),
            authCertificateFingerprintSha256 = str(fields["authCertificateFingerprintSha256"]),
            newPublicKeyThumbprintSha256 = str(fields["newPublicKeyThumbprintSha256"]),
        )

    private fun canonicalTranscriptFromChallengeAndKey(
        case: Map<String, JsonValue>,
        jwk: PublicKeyJwk,
    ): ByteArray {
        val challenge = obj(case["challenge"])
        val mtls = obj(case["mtls"])
        val deviceId = str(mtls["deviceId"])
        val roomId = str(mtls["roomId"])
        val authFingerprint = str(mtls["certificateFingerprintSha256"])
        assertEquals(deviceId, str(challenge["deviceId"]))
        assertEquals(roomId, str(challenge["roomId"]))
        assertEquals(authFingerprint, str(challenge["authCertificateFingerprintSha256"]))
        return PairingProofTranscript.renewal(
            challengeId = str(challenge["challengeId"]),
            nonce = str(challenge["nonce"]),
            purpose = PairingPurpose.TV_RENEWAL,
            deviceId = deviceId,
            roomId = roomId,
            authCertificateFingerprintSha256 = authFingerprint,
            newPublicKeyThumbprintSha256 = jwk.thumbprintSha256Hex(),
        )
    }

    @Test
    fun fixturePublicKeyThumbprintsMatchRfc7638CanonicalJson() {
        val parsedKeys = keys()
        val thumbs = obj(fixtureRoot["keyThumbprintsSha256"])
        assertEquals(parsedKeys.keys, thumbs.keys)
        for ((name, jwk) in parsedKeys) {
            assertEquals(name, str(thumbs[name]), jwk.thumbprintSha256Hex())
            assertTrue(Regex("^[0-9a-f]{64}$").matches(jwk.thumbprintSha256Hex()))
            // Thumbprint canonical JSON is sorted crv,kty,x,y, not serialization order.
            val canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"${jwk.x}\",\"y\":\"${jwk.y}\"}"
            assertEquals(PairingHash.sha256Hex(canonical.toByteArray(Charsets.UTF_8)), jwk.thumbprintSha256Hex())
        }
    }

    @Test
    fun renewalPositiveVectorsMatchExactTranscriptAndEs256Proof() {
        val renewal = obj(fixtureRoot["renewal"])
        assertEquals(PairingProofTranscript.RENEWAL_PREFIX, str(renewal["domainPrefix"]))
        assertEquals("tv_renewal", str(renewal["challengePurpose"]))
        assertEquals(
            listOf(
                "challengeId",
                "nonce",
                "purpose",
                "deviceId",
                "roomId",
                "authCertificateFingerprintSha256",
                "newPublicKeyThumbprintSha256",
            ),
            arr(renewal["fieldsInOrder"]).map { str(it) },
        )
        assertFalse(bool(renewal["trailingNewline"]))
        assertEquals("UTF-8", str(renewal["encoding"]))
        assertNotEquals(PairingProofTranscript.PREFIX, PairingProofTranscript.RENEWAL_PREFIX)

        val parsedKeys = keys()
        val positives = arr(renewal["positive"])
        assertTrue(positives.size >= 2)
        for (caseValue in positives) {
            val case = obj(caseValue)
            val fields = obj(case["fields"])
            val transcript = renewalFieldsTranscript(fields)
            assertEquals(str(case["transcriptUtf8"]), transcript.toString(Charsets.UTF_8))
            assertEquals(str(case["transcriptBytesHex"]), PairingHash.hex(transcript))
            assertEquals(str(case["transcriptSha256"]), PairingHash.sha256Hex(transcript))
            assertFalse(transcript.decodeToString().endsWith("\n"))

            val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
            assertEquals(jwk.thumbprintSha256Hex(), str(fields["newPublicKeyThumbprintSha256"]))
            assertEquals(str(fields["authCertificateFingerprintSha256"]), str(obj(case["mtls"])["certificateFingerprintSha256"]))
            val proof = ProofSignature.parse(case["proof"]!!)
            assertTrue(str(case["id"]), Es256.verifyRaw(jwk.toEcPublicKey(), transcript, proof.rawBytes()))
            assertFalse(Es256.verifyRaw(jwk.toEcPublicKey(), transcript + '\n'.code.toByte(), proof.rawBytes()))
        }
    }

    @Test
    fun renewalNegativeVectorsAreRejectedByDomainBindingAndEncodingRules() {
        val parsedKeys = keys()
        val renewal = obj(fixtureRoot["renewal"])
        val negatives = arr(renewal["negative"])
        val ids = negatives.map { str(obj(it)["id"]) }.toSet()
        assertTrue("renewal-legacy-tv-claim-empty-code" in ids)
        assertTrue("renewal-private-jwk-field" in ids)
        assertTrue("renewal-recovery-cert-expired" in ids)

        for (caseValue in negatives) {
            val case = obj(caseValue)
            val id = str(case["id"])
            val expect = obj(case["expect"])
            assertFalse(id, bool(expect["accepted"]))
            when (id) {
                "renewal-wrong-purpose-tv-claim" -> {
                    val fields = obj(case["fields"])
                    try {
                        renewalFieldsTranscript(fields)
                        fail("tv_claim renewal transcript must be refused")
                    } catch (_: IllegalArgumentException) {
                        // expected
                    }
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    val proof = ProofSignature.parse(case["proof"]!!)
                    assertFalse(Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                }
                "renewal-legacy-tv-claim-empty-code" -> {
                    val fields = obj(case["fields"])
                    val legacy = str(case["legacyTranscriptUtf8"])
                    val canonicalLegacy = PairingProofTranscript.canonical(
                        challengeId = str(fields["challengeId"]),
                        nonce = str(fields["nonce"]),
                        purpose = PairingPurpose.TV_CLAIM,
                        code = str(fields["code"]),
                    ).toString(Charsets.UTF_8)
                    assertEquals(canonicalLegacy, legacy)
                    assertEquals(str(case["legacyTranscriptBytesHex"]), PairingHash.hex(legacy.toByteArray()))
                    assertEquals(str(case["legacyTranscriptSha256"]), PairingHash.sha256Hex(legacy.toByteArray()))
                    assertTrue(legacy.startsWith(PairingProofTranscript.PREFIX + "\n"))
                    assertFalse(legacy.startsWith(PairingProofTranscript.RENEWAL_PREFIX))
                    assertTrue(legacy.endsWith("\n"))
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    val proof = ProofSignature.parse(case["proof"]!!)
                    assertTrue(Es256.verifyRaw(jwk.toEcPublicKey(), legacy.toByteArray(), proof.rawBytes()))
                    assertFalse(Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                }
                "renewal-wrong-domain-prefix-enrollment",
                "renewal-trailing-newline",
                "renewal-wrong-field-order",
                -> {
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val proof = ProofSignature.parse(case["proof"]!!)
                    val wrongTranscript = str(case["proofTranscriptUtf8"])
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    assertTrue(id, Es256.verifyRaw(jwk.toEcPublicKey(), wrongTranscript.toByteArray(), proof.rawBytes()))
                    assertFalse(id, Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                    assertNotEquals(id, String(canonical), wrongTranscript)
                }
                "renewal-wrong-device-binding",
                "renewal-wrong-room-binding",
                "renewal-wrong-auth-cert-binding",
                "renewal-wrong-new-key-binding",
                -> {
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val proof = ProofSignature.parse(case["proof"]!!)
                    val wrongTranscript = str(case["transcriptUtf8"])
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    assertTrue(id, Es256.verifyRaw(jwk.toEcPublicKey(), wrongTranscript.toByteArray(), proof.rawBytes()))
                    assertFalse(id, Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                    assertNotEquals(id, String(canonical), wrongTranscript)
                }
                "renewal-wrong-signing-key" -> {
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val proof = ProofSignature.parse(case["proof"]!!)
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    assertFalse(Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                    val other = parsedKeys.getValue("unrelatedKey")
                    assertTrue(Es256.verifyRaw(other.toEcPublicKey(), canonical, proof.rawBytes()))
                }
                "renewal-challenge-purpose-mismatch" -> {
                    assertEquals("tv_claim", str(obj(case["challenge"])["purpose"]))
                    assertEquals("tv_renewal", str(obj(case["fields"])["purpose"]))
                }
                "renewal-nonce-mismatch" -> {
                    val fieldsNonce = str(obj(case["fields"])["nonce"])
                    assertNotEquals(fieldsNonce, str(obj(case["challenge"])["nonce"]))
                    val jwk = parsedKeys.getValue(str(case["clientPublicKey"]))
                    val proof = ProofSignature.parse(case["proof"]!!)
                    val canonical = canonicalTranscriptFromChallengeAndKey(case, jwk)
                    assertTrue(Es256.verifyRaw(jwk.toEcPublicKey(), str(case["transcriptUtf8"]).toByteArray(), proof.rawBytes()))
                    assertFalse(Es256.verifyRaw(jwk.toEcPublicKey(), canonical, proof.rawBytes()))
                }
                "renewal-replayed-challenge" -> assertTrue(bool(obj(case["challenge"])["used"]))
                "renewal-expired-challenge" -> {
                    val authenticatedAt = Instant.parse(str(obj(case["request"])["authenticatedAt"]))
                    val expiresAt = Instant.parse(str(obj(case["challenge"])["expiresAt"]))
                    assertFalse(expiresAt.isAfter(authenticatedAt))
                }
                "renewal-empty-code-field-forbidden" -> {
                    val fields = obj(case["fields"])
                    assertTrue(fields.containsKey("code"))
                    val renewalRequestKeys = setOf("protocolVersion", "challengeId", "clientPublicKey", "proof")
                    assertFalse(renewalRequestKeys.contains("code"))
                    val proofTranscript = str(case["proofTranscriptUtf8"])
                    assertEquals(
                        PairingProofTranscript.canonical(
                            str(fields["challengeId"]),
                            str(fields["nonce"]),
                            PairingPurpose.TV_CLAIM,
                            "",
                        ).toString(Charsets.UTF_8),
                        proofTranscript,
                    )
                }
                "renewal-private-jwk-field" -> {
                    val privateJwk = obj(case["clientPublicKey"])
                    assertTrue(privateJwk.containsKey("d"))
                    try {
                        PublicKeyJwk.parse(JsonValue.Obj(privateJwk))
                        fail("private JWK member d must be rejected")
                    } catch (_: IllegalArgumentException) {
                        // expected
                    }
                }
                "renewal-recovery-cert-on-wss" -> {
                    assertEquals("/v1/tv", str(obj(case["request"])["endpoint"]))
                    assertEquals("recovery", str(obj(case["mtls"])["certStatus"]))
                    assertEquals(401, expect["httpStatus"]?.let { (it as JsonValue.Num).value.toInt() })
                }
                "renewal-recovery-cert-expired" -> {
                    val mtls = obj(case["mtls"])
                    val authenticatedAt = Instant.parse(str(obj(case["request"])["authenticatedAt"]))
                    val recoveryUntil = Instant.parse(str(mtls["recoveryUntil"]))
                    assertFalse(recoveryUntil.isAfter(authenticatedAt))
                }
                "renewal-revoked-device" -> {
                    assertTrue(bool(obj(case["mtls"])["deviceRevoked"]))
                    assertEquals(403, expect["httpStatus"]?.let { (it as JsonValue.Num).value.toInt() })
                    assertEquals("forbidden", str(expect["errorCode"]))
                }
                else -> fail("unhandled renewal negative fixture: $id")
            }
        }
    }

    @Test
    fun sharedRenewalChallengeExamplesMatchClientRequestAndValidation() {
        val clock = MutableClock(Instant.parse("2026-12-16T10:00:00Z"))
        val config = PairingConfig()
        val validResponse = PairingJson.objectValue(
            repoFile("contracts/v1/examples/valid/tv-certificate-renewal-challenge-response.json")
                .readText(Charsets.UTF_8)
        )
        val transport = RecordingTransport {
            testBlankResponse(201, PairingJson.stringify(JsonValue.Obj(validResponse)))
        }
        val client = TvPairingClient(transport, clock, config)
        val challenge = client.requestRenewalChallenge(
            TvRenewalBinding(
                deviceId = str(validResponse["deviceId"]),
                roomId = str(validResponse["roomId"]),
                authCertificateFingerprintSha256 = str(validResponse["authCertificateFingerprintSha256"]),
            )
        )
        assertEquals("challenge_synthetic_0003", challenge.challengeId)
        assertEquals(PairingPurpose.TV_RENEWAL, challenge.purpose)
        val requestBody = PairingJson.objectValue(transport.requests.single().body!!)
        val validRequest = PairingJson.objectValue(
            repoFile("contracts/v1/examples/valid/tv-certificate-renewal-challenge-request.json")
                .readText(Charsets.UTF_8)
        )
        assertEquals(validRequest, requestBody)
        assertTrue(transport.requests.single().requiresMtls)

        val invalidFiles = listOf(
            "tv-certificate-renewal-challenge-response-bad-nonce.json",
            "tv-certificate-renewal-challenge-response-wrong-purpose.json",
        )
        for (file in invalidFiles) {
            val invalid = PairingJson.objectValue(
                repoFile("contracts/v1/examples/invalid/$file").readText(Charsets.UTF_8)
            )
            val badTransport = RecordingTransport {
                testBlankResponse(201, PairingJson.stringify(JsonValue.Obj(invalid)))
            }
            val badClient = TvPairingClient(badTransport, clock, config)
            try {
                badClient.requestRenewalChallenge(
                    TvRenewalBinding(
                        deviceId = str(invalid["deviceId"]),
                        roomId = str(invalid["roomId"]),
                        authCertificateFingerprintSha256 = str(invalid["authCertificateFingerprintSha256"]),
                    )
                )
                fail("expected invalid renewal challenge fixture rejection: $file")
            } catch (e: PairingException) {
                assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
            }
        }

        val validRenewalRequest = PairingJson.objectValue(
            repoFile("contracts/v1/examples/valid/tv-certificate-renewal-request.json")
                .readText(Charsets.UTF_8)
        )
        assertEquals(setOf("protocolVersion", "challengeId", "clientPublicKey", "proof"), validRenewalRequest.keys)
        val requestJwk = obj(validRenewalRequest["clientPublicKey"])
        assertEquals(setOf("kty", "crv", "x", "y"), requestJwk.keys)
        assertFalse(requestJwk.containsKey("d"))
        val positive = arr(obj(fixtureRoot["renewal"])["positive"]).first().let { obj(it) }
        val transcript = str(positive["transcriptUtf8"]).toByteArray(Charsets.UTF_8)
        val jwk = PublicKeyJwk.parse(validRenewalRequest["clientPublicKey"]!!)
        val proof = ProofSignature.parse(validRenewalRequest["proof"]!!)
        assertTrue(Es256.verifyRaw(jwk.toEcPublicKey(), transcript, proof.rawBytes()))
    }
}
