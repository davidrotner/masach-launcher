package io.github.davidrotner.masach.update.verification

import java.math.BigInteger
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec

/**
 * Pinned public key used to authenticate TV update metadata.
 *
 * The app must inject the production key explicitly. This module never generates
 * keys, never reads private keys and never embeds a production trust anchor.
 */
class UpdateTrustAnchor private constructor(
    val keyId: String,
    val publicKey: RSAPublicKey,
) {
    /** RSA PKCS#1 v1.5 signatures are exactly as long as the modulus, in bytes. */
    val signatureLengthBytes: Int = (publicKey.modulus.bitLength() + 7) / 8

    companion object {
        const val MIN_RSA_BITS = 2048
        const val MAX_RSA_BITS = 8192
        const val MAX_SPKI_DER_BYTES = 4096
        const val KEY_ID_PATTERN = "^[a-z0-9][a-z0-9-]{0,31}$"

        private val KEY_ID_REGEX = Regex(KEY_ID_PATTERN)
        private val MIN_EXPONENT = BigInteger.valueOf(3)

        /** Validates and wraps an injected RSA public key. */
        fun fromPublicKey(keyId: String, publicKey: PublicKey): UpdateTrustAnchor {
            require(KEY_ID_REGEX.matches(keyId)) { "Invalid update trust anchor keyId" }
            require(publicKey is RSAPublicKey) { "Update trust anchor must be RSA" }
            val bits = publicKey.modulus.bitLength()
            require(bits in MIN_RSA_BITS..MAX_RSA_BITS) {
                "Update trust anchor RSA key must be $MIN_RSA_BITS..$MAX_RSA_BITS bits"
            }
            val exponent = publicKey.publicExponent
            require(exponent >= MIN_EXPONENT && exponent.testBit(0)) {
                "Update trust anchor RSA exponent must be odd and at least 3"
            }
            return UpdateTrustAnchor(keyId, publicKey)
        }

        /**
         * Parses an X.509 SubjectPublicKeyInfo DER RSA public key.
         * Returns null on any malformed, weak or unsupported anchor (fail closed).
         */
        fun fromSpkiDer(keyId: String, spkiDer: ByteArray): UpdateTrustAnchor? {
            if (spkiDer.isEmpty() || spkiDer.size > MAX_SPKI_DER_BYTES) return null
            return try {
                val parsed = KeyFactory.getInstance("RSA")
                    .generatePublic(X509EncodedKeySpec(spkiDer))
                fromPublicKey(keyId, parsed)
            } catch (_: GeneralSecurityException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}
