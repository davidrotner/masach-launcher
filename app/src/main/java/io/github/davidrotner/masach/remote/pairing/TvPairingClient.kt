package io.github.davidrotner.masach.remote.pairing

import java.security.GeneralSecurityException
import java.time.Clock
import java.time.Instant

internal object PairingClaimPayloads {
    fun build(
        kind: PairingClaimKind,
        code: String,
        challenge: PairingChallenge,
        key: PairingKey,
        tvInfo: TvVersionInfo? = null,
    ): String {
        if (!PairingPatterns.PAIRING_CODE.matches(code)) {
            throw PairingException(PairingFailureReason.CODE_INVALID)
        }
        if (challenge.purpose != kind.challengePurpose) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (!PairingPatterns.OPAQUE_ID.matches(challenge.challengeId)) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val transcript = PairingProofTranscript.canonical(
            challengeId = challenge.challengeId,
            nonce = challenge.nonce,
            purpose = challenge.purpose,
            code = code,
        )
        val proof = try {
            key.signProof(transcript)
        } catch (_: GeneralSecurityException) {
            throw PairingException(PairingFailureReason.KEY_LOST)
        } catch (_: RuntimeException) {
            throw PairingException(PairingFailureReason.KEY_LOST)
        }
        val fields = linkedMapOf<String, JsonValue>(
            "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
            "kind" to JsonValue.Str(kind.wire),
            "code" to JsonValue.Str(code),
            "challengeId" to JsonValue.Str(challenge.challengeId),
            "clientPublicKey" to key.publicKeyJwk().toJsonValue(),
            "proof" to proof.toJsonValue(),
        )
        if (kind == PairingClaimKind.TV) {
            val info = tvInfo ?: throw IllegalArgumentException("tvInfo_required")
            fields["tvInfo"] = info.toJsonValue()
        }
        return PairingJson.stringify(JsonValue.Obj(fields))
    }
}

/** Device/room/mTLS-certificate binding expected for a renewal challenge. */
data class TvRenewalBinding(
    val deviceId: String,
    val roomId: String,
    val authCertificateFingerprintSha256: String,
) {
    internal fun validate() {
        PairingValidation.requirePattern(deviceId, PairingPatterns.OPAQUE_ID)
        PairingValidation.requirePattern(roomId, PairingPatterns.OPAQUE_ID)
        PairingValidation.requirePattern(authCertificateFingerprintSha256, PairingPatterns.SHA256_HEX)
    }

    override fun toString(): String =
        "TvRenewalBinding(deviceId=$deviceId, roomId=$roomId)"
}

private fun TvClientIdentity.toRenewalBinding(): TvRenewalBinding =
    TvRenewalBinding(deviceId, roomId, certificateFingerprintSha256)

/**
 * TV bootstrap, console-approval polling and certificate renewal over an
 * injected verified-HTTPS transport. All server responses are schema-checked
 * and lifetime-bounded; no response is trusted before approval/binding checks.
 */
class TvPairingClient(
    private val transport: PairingTransport,
    private val clock: Clock,
    val config: PairingConfig = PairingConfig(),
    private val enrollmentVerifier: TvEnrollmentVerifier = TvEnrollmentVerifier(),
) {
    fun requestChallenge(purpose: PairingPurpose = PairingPurpose.TV_CLAIM): PairingChallenge {
        if (purpose == PairingPurpose.TV_RENEWAL) {
            // Enrollment challenges are tv_claim/browser_claim only.
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val requestBody = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
            "purpose" to JsonValue.Str(purpose.wire),
        )
        val response = transport.execute(
            PairingRequest(
                method = "POST",
                path = "/v1/pairings/challenges",
                body = requestBody,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 201)
        val now = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            val challengeId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "challengeId"),
                PairingPatterns.OPAQUE_ID,
            )
            val nonce = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "nonce"),
                PairingPatterns.NONCE,
            )
            PairingBase64Url.decodeExact(nonce, 32)
            val responsePurpose = PairingValidation.requireString(root, "purpose")
            if (responsePurpose != purpose.wire) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val expiresAt = PairingValidation.requireBoundedDeadline(
                expiresAt = PairingValidation.requireTimestamp(root, "expiresAt"),
                now = now,
                maxLifetime = config.challengeTtl,
                skew = config.clockSkew,
                expiredReason = PairingFailureReason.CHALLENGE_EXPIRED,
            )
            return PairingChallenge(challengeId, nonce, purpose, expiresAt, now)
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    fun claimTv(
        code: String,
        challenge: PairingChallenge,
        key: PairingKey,
        tvInfo: TvVersionInfo,
    ): TvClaimPending {
        if (!PairingPatterns.PAIRING_CODE.matches(code)) {
            throw PairingException(PairingFailureReason.CODE_INVALID)
        }
        if (challenge.purpose != PairingPurpose.TV_CLAIM) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val now = Instant.now(clock)
        if (challenge.isExpired(now)) {
            throw PairingException(PairingFailureReason.CHALLENGE_EXPIRED)
        }
        val body = PairingClaimPayloads.build(PairingClaimKind.TV, code, challenge, key, tvInfo)
        val response = transport.execute(
            PairingRequest(
                method = "POST",
                path = "/v1/pairings/claim",
                body = body,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 202)
        return parsePending(root, PairingClaimKind.TV, Instant.now(clock))
    }

    fun pollTvClaim(pending: TvClaimPending, key: PairingKey): TvClaimPollResult {
        if (pending.kind != PairingClaimKind.TV) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (!PairingPatterns.OPAQUE_ID.matches(pending.claimId)) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        val now = Instant.now(clock)
        if (pending.isExpired(now)) {
            return TvClaimPollResult.Expired(pending.expiresAt)
        }
        val body = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
            "pollSecret" to JsonValue.Str(pending.pollSecret),
        )
        // pollSecret is sent only in the JSON body, never in the URL.
        val response = transport.execute(
            PairingRequest(
                method = "POST",
                path = "/v1/pairings/claims/${pending.claimId}/status",
                body = body,
            )
        )
        val root = PairingHttp.parseObject(response, expectedStatus = 200)
        val nowAfter = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            val claimId = PairingValidation.requireString(root, "claimId")
            if (claimId != pending.claimId) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val kind = PairingValidation.requireString(root, "kind")
            if (kind != PairingClaimKind.TV.wire) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            return when (val status = PairingValidation.requireString(root, "status")) {
                "pending_console_approval" -> {
                    val verificationNumber = PairingValidation.requirePattern(
                        PairingValidation.requireString(root, "verificationNumber"),
                        PairingPatterns.VERIFICATION_NUMBER,
                    )
                    if (verificationNumber != pending.verificationNumber) {
                        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                    }
                    val expiresAt = PairingValidation.requireBoundedDeadline(
                        expiresAt = PairingValidation.requireTimestamp(root, "expiresAt"),
                        now = nowAfter,
                        maxLifetime = config.codeTtl,
                        skew = config.clockSkew,
                        expiredReason = PairingFailureReason.CLAIM_EXPIRED,
                    )
                    // A poll must not extend the original bounded claim lifetime.
                    if (expiresAt.isAfter(pending.expiresAt.plus(config.clockSkew))) {
                        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                    }
                    TvClaimPollResult.Pending(
                        TvClaimPending(
                            claimId = pending.claimId,
                            pollSecret = pending.pollSecret,
                            kind = PairingClaimKind.TV,
                            status = status,
                            verificationNumber = verificationNumber,
                            expiresAt = expiresAt,
                            receivedAt = nowAfter,
                        )
                    )
                }
                "approved" -> {
                    if (root["enrollment"] !is JsonValue.Obj) {
                        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                    }
                    val enrollmentObj = (root["enrollment"] as JsonValue.Obj).values
                    val enrollment = enrollmentVerifier.verify(
                        obj = enrollmentObj,
                        expectedPublicKey = key.publicKeyJwk(),
                        now = nowAfter,
                    )
                    TvClaimPollResult.Approved(enrollment)
                }
                "rejected" -> {
                    val reason = PairingValidation.requireString(root, "reason")
                    if (reason != "console_rejected") {
                        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
                    }
                    TvClaimPollResult.Rejected(reason)
                }
                "expired" -> TvClaimPollResult.Expired(pending.expiresAt)
                "consumed" -> TvClaimPollResult.Consumed(pending.claimId)
                else -> throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    /**
     * Requests a single-use TV renewal challenge over the current TV mTLS
     * transport. The response must bind the current device, room and mTLS
     * certificate fingerprint and be lifetime-bounded.
     */
    fun requestRenewalChallenge(
        binding: TvRenewalBinding,
        mtlsTransport: PairingTransport = transport,
    ): TvRenewalChallenge {
        binding.validate()
        val requestBody = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
            "purpose" to JsonValue.Str(PairingPurpose.TV_RENEWAL.wire),
        )
        val response = try {
            mtlsTransport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/tv/certificates/renewal-challenges",
                    body = requestBody,
                    requiresMtls = true,
                )
            )
        } catch (e: PairingException) {
            throw mapRenewalFailure(e)
        }
        val root = try {
            PairingHttp.parseObject(response, expectedStatus = 201)
        } catch (e: PairingException) {
            throw mapRenewalFailure(e)
        }
        val now = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            val challengeId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "challengeId"),
                PairingPatterns.OPAQUE_ID,
            )
            val nonce = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "nonce"),
                PairingPatterns.NONCE,
            )
            PairingBase64Url.decodeExact(nonce, 32)
            val responsePurpose = PairingValidation.requireString(root, "purpose")
            if (responsePurpose != PairingPurpose.TV_RENEWAL.wire) {
                throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            val deviceId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "deviceId"),
                PairingPatterns.OPAQUE_ID,
            )
            val roomId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "roomId"),
                PairingPatterns.OPAQUE_ID,
            )
            if (deviceId != binding.deviceId || roomId != binding.roomId) {
                throw PairingException(PairingFailureReason.RENEWAL_MISMATCH)
            }
            val authFingerprint = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "authCertificateFingerprintSha256"),
                PairingPatterns.SHA256_HEX,
            )
            if (authFingerprint != binding.authCertificateFingerprintSha256) {
                throw PairingException(PairingFailureReason.RENEWAL_MISMATCH)
            }
            val expiresAt = PairingValidation.requireBoundedDeadline(
                expiresAt = PairingValidation.requireTimestamp(root, "expiresAt"),
                now = now,
                maxLifetime = config.renewalChallengeTtl,
                skew = config.clockSkew,
                expiredReason = PairingFailureReason.CHALLENGE_EXPIRED,
            )
            return TvRenewalChallenge(
                challengeId = challengeId,
                nonce = nonce,
                purpose = PairingPurpose.TV_RENEWAL,
                deviceId = deviceId,
                roomId = roomId,
                authCertificateFingerprintSha256 = authFingerprint,
                expiresAt = expiresAt,
                receivedAt = now,
            )
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    fun requestRenewalChallenge(
        identity: TvClientIdentity,
        mtlsTransport: PairingTransport = transport,
    ): TvRenewalChallenge = requestRenewalChallenge(identity.toRenewalBinding(), mtlsTransport)

    fun requestRenewalChallenge(
        currentDeviceId: String,
        currentRoomId: String,
        authCertificateFingerprintSha256: String,
        mtlsTransport: PairingTransport = transport,
    ): TvRenewalChallenge = requestRenewalChallenge(
        TvRenewalBinding(currentDeviceId, currentRoomId, authCertificateFingerprintSha256),
        mtlsTransport,
    )

    /**
     * Renews the current certificate over the old mTLS transport. The proof is
     * signed by [newKey] over the domain-separated renewal transcript bound to
     * the authenticated device, room, old certificate fingerprint and new key
     * thumbprint. The returned bundle must match the same device/room and bind
     * [newKey] before it is accepted.
     */
    fun renewCertificate(
        binding: TvRenewalBinding,
        newKey: PairingKey,
        challenge: TvRenewalChallenge? = null,
        mtlsTransport: PairingTransport = transport,
    ): ValidatedTvEnrollment {
        binding.validate()
        val now = Instant.now(clock)
        val activeChallenge = challenge ?: requestRenewalChallenge(binding, mtlsTransport)
        if (activeChallenge.purpose != PairingPurpose.TV_RENEWAL) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        validateRenewalChallenge(activeChallenge, binding, now)
        if (activeChallenge.isExpired(now)) {
            throw PairingException(PairingFailureReason.CHALLENGE_EXPIRED)
        }
        val newKeyJwk = newKey.publicKeyJwk()
        val newKeyThumbprint = newKeyJwk.thumbprintSha256Hex()
        val transcript = PairingProofTranscript.renewal(
            challengeId = activeChallenge.challengeId,
            nonce = activeChallenge.nonce,
            purpose = activeChallenge.purpose,
            deviceId = binding.deviceId,
            roomId = binding.roomId,
            authCertificateFingerprintSha256 = binding.authCertificateFingerprintSha256,
            newPublicKeyThumbprintSha256 = newKeyThumbprint,
        )
        val proof = try {
            newKey.signProof(transcript)
        } catch (_: GeneralSecurityException) {
            throw PairingException(PairingFailureReason.KEY_LOST)
        } catch (_: RuntimeException) {
            throw PairingException(PairingFailureReason.KEY_LOST)
        }
        val body = PairingJson.stringify(JsonValue.Obj(
            linkedMapOf(
                "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
                "challengeId" to JsonValue.Str(activeChallenge.challengeId),
                "clientPublicKey" to newKeyJwk.toJsonValue(),
                "proof" to proof.toJsonValue(),
            )
        ))
        val response = try {
            mtlsTransport.execute(
                PairingRequest(
                    method = "POST",
                    path = "/v1/tv/certificates/renew",
                    body = body,
                    requiresMtls = true,
                )
            )
        } catch (e: PairingException) {
            throw mapRenewalFailure(e)
        }
        val root = try {
            PairingHttp.parseObject(response, expectedStatus = 200)
        } catch (e: PairingException) {
            throw mapRenewalFailure(e)
        }
        val nowAfter = Instant.now(clock)
        try {
            PairingValidation.requireProtocolVersion(root)
            PairingValidation.requireTimestamp(root, "renewedAt")
            val enrollmentObj = (root["enrollment"] as? JsonValue.Obj)?.values
                ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            return enrollmentVerifier.verify(
                obj = enrollmentObj,
                expectedPublicKey = newKeyJwk,
                now = nowAfter,
                expectedDeviceId = binding.deviceId,
                expectedRoomId = binding.roomId,
            )
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    fun renewCertificate(
        identity: TvClientIdentity,
        newKey: PairingKey,
        challenge: TvRenewalChallenge? = null,
        mtlsTransport: PairingTransport = transport,
    ): ValidatedTvEnrollment =
        renewCertificate(identity.toRenewalBinding(), newKey, challenge, mtlsTransport)

    fun renewCertificate(
        currentDeviceId: String,
        currentRoomId: String,
        authCertificateFingerprintSha256: String,
        newKey: PairingKey,
        challenge: TvRenewalChallenge? = null,
        mtlsTransport: PairingTransport = transport,
    ): ValidatedTvEnrollment = renewCertificate(
        TvRenewalBinding(currentDeviceId, currentRoomId, authCertificateFingerprintSha256),
        newKey,
        challenge,
        mtlsTransport,
    )

    /**
     * Legacy entry point kept for source compatibility only. It never requests
     * a tv_claim challenge and never signs the old empty-code transcript.
     */
    @Deprecated("Use requestRenewalChallenge/renewCertificate with a TvClientIdentity or TvRenewalBinding")
    fun renewCertificate(
        currentDeviceId: String,
        currentRoomId: String,
        newKey: PairingKey,
        challenge: PairingChallenge? = null,
    ): ValidatedTvEnrollment {
        throw PairingException(PairingFailureReason.RENEWAL_FAILED)
    }

    private fun validateRenewalChallenge(
        challenge: TvRenewalChallenge,
        binding: TvRenewalBinding,
        now: Instant,
    ) {
        try {
            PairingValidation.requirePattern(challenge.challengeId, PairingPatterns.OPAQUE_ID)
            PairingValidation.requirePattern(challenge.nonce, PairingPatterns.NONCE)
            PairingBase64Url.decodeExact(challenge.nonce, 32)
            PairingValidation.requirePattern(challenge.deviceId, PairingPatterns.OPAQUE_ID)
            PairingValidation.requirePattern(challenge.roomId, PairingPatterns.OPAQUE_ID)
            PairingValidation.requirePattern(
                challenge.authCertificateFingerprintSha256,
                PairingPatterns.SHA256_HEX,
            )
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (challenge.deviceId != binding.deviceId ||
            challenge.roomId != binding.roomId ||
            challenge.authCertificateFingerprintSha256 != binding.authCertificateFingerprintSha256
        ) {
            throw PairingException(PairingFailureReason.RENEWAL_MISMATCH)
        }
        val latest = try {
            challenge.receivedAt.plus(config.renewalChallengeTtl).plus(config.clockSkew)
        } catch (_: ArithmeticException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (challenge.expiresAt.isAfter(latest)) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        if (!challenge.expiresAt.isAfter(now)) {
            throw PairingException(PairingFailureReason.CHALLENGE_EXPIRED)
        }
    }

    private fun mapRenewalFailure(error: PairingException): PairingException {
        if (error.httpStatus == 401) {
            return PairingException(
                reason = PairingFailureReason.RENEWAL_FAILED,
                httpStatus = error.httpStatus,
                serverErrorCode = error.serverErrorCode,
                supportCode = error.supportCode,
                retryAfterSeconds = error.retryAfterSeconds,
                cause = error,
            )
        }
        return error
    }

    private fun parsePending(
        root: Map<String, JsonValue>,
        expectedKind: PairingClaimKind,
        now: Instant,
    ): TvClaimPending {
        try {
            PairingValidation.requireProtocolVersion(root)
            val claimId = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "claimId"),
                PairingPatterns.OPAQUE_ID,
            )
            val pollSecret = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "pollSecret"),
                PairingPatterns.POLL_SECRET,
            )
            val kind = PairingValidation.requireString(root, "kind")
            if (kind != expectedKind.wire) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            val status = PairingValidation.requireString(root, "status")
            if (status != expectedKind.pendingStatus) {
                throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            val verificationNumber = PairingValidation.requirePattern(
                PairingValidation.requireString(root, "verificationNumber"),
                PairingPatterns.VERIFICATION_NUMBER,
            )
            val expiresAt = PairingValidation.requireBoundedDeadline(
                expiresAt = PairingValidation.requireTimestamp(root, "expiresAt"),
                now = now,
                maxLifetime = config.codeTtl,
                skew = config.clockSkew,
                expiredReason = PairingFailureReason.CLAIM_EXPIRED,
            )
            return TvClaimPending(
                claimId = claimId,
                pollSecret = pollSecret,
                kind = expectedKind,
                status = status,
                verificationNumber = verificationNumber,
                expiresAt = expiresAt,
                receivedAt = now,
            )
        } catch (e: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        } catch (e: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }
}
