package io.github.davidrotner.masach.remote.pairing

import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date

/**
 * Verified TV enrollment. Only constructed after chain signatures, validity,
 * leaf key binding, fingerprint and server fields have been checked.
 */
class ValidatedTvEnrollment internal constructor(
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val certificateChainPem: List<String>,
    val certificateFingerprintSha256: String,
    val notBefore: Instant,
    val notAfter: Instant,
    val leafPublicKey: PublicKeyJwk,
    val certificates: List<X509Certificate>,
) {
    val leafCertificate: X509Certificate get() = certificates.first()

    override fun toString(): String =
        "ValidatedTvEnrollment(deviceId=$deviceId, roomId=$roomId, notAfter=$notAfter)"
}

/**
 * Validates returned client identity chains and binds the leaf certificate to
 * the Keystore public key. No custom trust-manager or hostname-verifier bypass
 * exists anywhere in this package.
 *
 * The hub CA is still an open contract choice; when [trustedRootsPem] is
 * configured the chain must also anchor to one of those pinned roots.
 */
class TvEnrollmentVerifier(
    trustedRootsPem: List<String> = emptyList(),
) {
    private val trustedRoots: List<X509Certificate> = trustedRootsPem.map { pem ->
        val root = try {
            PemCertificate.parse(pem)
        } catch (e: Exception) {
            throw IllegalArgumentException("invalid_trusted_root", e)
        }
        if (root.basicConstraints < 0) throw IllegalArgumentException("trusted_root_not_ca")
        root
    }

    internal fun verify(
        obj: Map<String, JsonValue>,
        expectedPublicKey: PublicKeyJwk,
        now: Instant,
        expectedDeviceId: String? = null,
        expectedRoomId: String? = null,
    ): ValidatedTvEnrollment {
        val deviceId = PairingValidation.requirePattern(
            PairingValidation.requireString(obj, "deviceId"),
            PairingPatterns.OPAQUE_ID,
        )
        val roomId = PairingValidation.requirePattern(
            PairingValidation.requireString(obj, "roomId"),
            PairingPatterns.OPAQUE_ID,
        )
        val roomName = PairingValidation.requireRoomName(PairingValidation.requireString(obj, "roomName"))
        if (expectedDeviceId != null && deviceId != expectedDeviceId) {
            throw PairingException(PairingFailureReason.RENEWAL_MISMATCH)
        }
        if (expectedRoomId != null && roomId != expectedRoomId) {
            throw PairingException(PairingFailureReason.RENEWAL_MISMATCH)
        }

        val chainValues = (obj["certificateChainPem"] as? JsonValue.Arr)?.values
            ?: throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        if (chainValues.size !in 1..4) throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        val pemChain = chainValues.map { value ->
            (value as? JsonValue.Str)?.value ?: throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }

        val certificates = pemChain.map { pem ->
            try {
                PemCertificate.parse(pem)
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
        }

        // Validate every certificate's validity window at the injected clock.
        val nowDate = Date.from(now)
        for (cert in certificates) {
            try {
                cert.checkValidity(nowDate)
            } catch (_: CertificateExpiredException) {
                throw PairingException(PairingFailureReason.CERTIFICATE_EXPIRED)
            } catch (_: CertificateNotYetValidException) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
        }

        val leaf = certificates.first()
        // Client leaf must not be a CA certificate.
        if (leaf.basicConstraints >= 0) throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        val leafKeyUsage = leaf.keyUsage
        if (leafKeyUsage != null && !leafKeyUsage.getOrNull(0).let { it == true }) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }
        val eku = try {
            leaf.extendedKeyUsage
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }
        if (eku != null && eku.isNotEmpty() && "1.3.6.1.5.5.7.3.2" !in eku) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }

        // Bind leaf certificate public key to the expected Keystore/claim key.
        val leafJwk = try {
            PublicKeyJwk.fromPublicKey(leaf.publicKey)
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }
        if (leafJwk != expectedPublicKey) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }

        // Verify leaf -> intermediate -> ... signatures, issuer names, CA constraints.
        for (i in 0 until certificates.size - 1) {
            val child = certificates[i]
            val issuer = certificates[i + 1]
            if (child.issuerX500Principal != issuer.subjectX500Principal) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
            try {
                child.verify(issuer.publicKey)
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
            if (issuer.basicConstraints < 0) throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            val issuerKu = issuer.keyUsage
            if (issuerKu != null && !issuerKu.getOrNull(5).let { it == true }) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
            val pathLen = issuer.basicConstraints
            if (pathLen >= 0 && i > pathLen) {
                throw PairingException(PairingFailureReason.IDENTITY_INVALID)
            }
        }

        if (trustedRoots.isNotEmpty()) {
            verifyTrustAnchor(certificates, nowDate)
        }

        val fingerprint = PairingHash.sha256Hex(leaf.encoded)
        val suppliedFingerprint = PairingValidation.requireString(obj, "certificateFingerprintSha256")
        if (!PairingPatterns.SHA256_HEX.matches(suppliedFingerprint) || suppliedFingerprint != fingerprint) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }

        val notBefore = PairingValidation.requireTimestamp(obj, "notBefore")
        val notAfter = PairingValidation.requireTimestamp(obj, "notAfter")
        if (!notBefore.isBefore(notAfter)) throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        val leafNotBefore = leaf.notBefore.toInstant()
        val leafNotAfter = leaf.notAfter.toInstant()
        if (notBefore != leafNotBefore || notAfter != leafNotAfter) {
            throw PairingException(PairingFailureReason.IDENTITY_INVALID)
        }

        return ValidatedTvEnrollment(
            deviceId = deviceId,
            roomId = roomId,
            roomName = roomName,
            certificateChainPem = pemChain,
            certificateFingerprintSha256 = fingerprint,
            notBefore = notBefore,
            notAfter = notAfter,
            leafPublicKey = leafJwk,
            certificates = certificates,
        )
    }

    private fun verifyTrustAnchor(certificates: List<X509Certificate>, nowDate: Date) {
        val last = certificates.last()
        var anchored = false
        for (root in trustedRoots) {
            try {
                root.checkValidity(nowDate)
            } catch (_: Exception) {
                continue
            }
            if (last.encoded.contentEquals(root.encoded)) {
                anchored = true
                break
            }
            if (last.issuerX500Principal == root.subjectX500Principal) {
                try {
                    last.verify(root.publicKey)
                    anchored = true
                    break
                } catch (_: Exception) {
                    // Try next root.
                }
            }
        }
        if (!anchored) throw PairingException(PairingFailureReason.IDENTITY_INVALID)
    }
}
