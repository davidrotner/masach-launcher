package io.github.davidrotner.masach.remote.pairing

import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.spec.EllipticCurve
import java.util.Base64

internal object PairingBase64Url {
    private val ALPHABET = Regex("^[A-Za-z0-9_-]+$")

    fun encodeNoPadding(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun decode(value: String): ByteArray {
        if (value.isEmpty() || !ALPHABET.matches(value)) {
            throw IllegalArgumentException("invalid_base64url")
        }
        val decoded = try {
            Base64.getUrlDecoder().decode(value)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("invalid_base64url", e)
        }
        // Reject non-canonical trailing bits.
        if (encodeNoPadding(decoded) != value) throw IllegalArgumentException("non_canonical_base64url")
        return decoded
    }

    fun decodeExact(value: String, byteLength: Int): ByteArray {
        val decoded = decode(value)
        if (decoded.size != byteLength) throw IllegalArgumentException("wrong_length")
        return decoded
    }
}

internal object PairingHash {
    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = hex(sha256(bytes))

    fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            append(HEX[v ushr 4])
            append(HEX[v and 0x0F])
        }
    }

    private const val HEX = "0123456789abcdef"
}

/** ES256 signatures are raw R||S (64 bytes), never ASN.1 DER, on the wire. */
internal object Es256 {
    private const val COORDINATE_BYTES = 32
    const val RAW_SIGNATURE_BYTES = 64

    fun signRaw(privateKey: PrivateKey, message: ByteArray): ByteArray {
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(privateKey)
        signer.update(message)
        return derToRaw(signer.sign())
    }

    fun verifyRaw(publicKey: PublicKey, message: ByteArray, rawSignature: ByteArray): Boolean {
        if (rawSignature.size != RAW_SIGNATURE_BYTES) return false
        return try {
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(publicKey)
            verifier.update(message)
            verifier.verify(rawToDer(rawSignature))
        } catch (_: GeneralSecurityException) {
            false
        }
    }

    fun rawToDer(raw: ByteArray): ByteArray {
        require(raw.size == RAW_SIGNATURE_BYTES) { "raw_signature_size" }
        val r = derInteger(raw.copyOfRange(0, COORDINATE_BYTES))
        val s = derInteger(raw.copyOfRange(COORDINATE_BYTES, RAW_SIGNATURE_BYTES))
        val contentLength = r.size + s.size
        val out = ByteArray(2 + contentLength)
        out[0] = 0x30
        out[1] = contentLength.toByte()
        r.copyInto(out, 2)
        s.copyInto(out, 2 + r.size)
        return out
    }

    fun derToRaw(der: ByteArray): ByteArray {
        var index = 0
        if (der.size < 8 || der[0] != 0x30.toByte()) throw GeneralSecurityException("bad_der")
        index++
        val seqLength = readDerLength(der, index)
        index = seqLength.second
        if (seqLength.first != der.size - index) throw GeneralSecurityException("bad_der_length")
        val r = readDerInteger(der, index)
        index = r.second
        val s = readDerInteger(der, index)
        index = s.second
        if (index != der.size) throw GeneralSecurityException("bad_der_trailing")
        val out = ByteArray(RAW_SIGNATURE_BYTES)
        writeCoordinate(r.first, out, 0)
        writeCoordinate(s.first, out, COORDINATE_BYTES)
        return out
    }

    private fun derInteger(value: ByteArray): ByteArray {
        var start = 0
        while (start < value.size - 1 && value[start] == 0.toByte()) start++
        var unsigned = value.copyOfRange(start, value.size)
        if (unsigned.isEmpty()) unsigned = byteArrayOf(0)
        val needsPad = (unsigned[0].toInt() and 0x80) != 0
        val length = unsigned.size + if (needsPad) 1 else 0
        val out = ByteArray(2 + length)
        out[0] = 0x02
        out[1] = length.toByte()
        if (needsPad) {
            unsigned.copyInto(out, 3)
        } else {
            unsigned.copyInto(out, 2)
        }
        return out
    }

    private fun readDerLength(der: ByteArray, start: Int): Pair<Int, Int> {
        if (start >= der.size) throw GeneralSecurityException("bad_der_length")
        val first = der[start].toInt() and 0xFF
        if (first < 0x80) return first to (start + 1)
        val count = first and 0x7F
        if (count == 0 || count > 2 || start + 1 + count > der.size) {
            throw GeneralSecurityException("bad_der_length")
        }
        var length = 0
        for (i in 0 until count) {
            length = (length shl 8) or (der[start + 1 + i].toInt() and 0xFF)
        }
        if (length < 0x80) throw GeneralSecurityException("non_minimal_der_length")
        return length to (start + 1 + count)
    }

    private fun readDerInteger(der: ByteArray, start: Int): Pair<ByteArray, Int> {
        if (start + 2 > der.size || der[start] != 0x02.toByte()) {
            throw GeneralSecurityException("bad_der_integer")
        }
        val length = der[start + 1].toInt() and 0xFF
        if (length == 0 || length > 33 || start + 2 + length > der.size) {
            throw GeneralSecurityException("bad_der_integer")
        }
        val value = der.copyOfRange(start + 2, start + 2 + length)
        if ((value[0].toInt() and 0x80) != 0) throw GeneralSecurityException("negative_integer")
        if (value.size > 1 && value[0] == 0.toByte() && (value[1].toInt() and 0x80) == 0) {
            throw GeneralSecurityException("non_minimal_integer")
        }
        val unsigned = if (value.size > 1 && value[0] == 0.toByte()) value.copyOfRange(1, value.size) else value
        if (unsigned.size > COORDINATE_BYTES) throw GeneralSecurityException("integer_too_large")
        if (BigInteger(1, unsigned) >= P256.order) throw GeneralSecurityException("integer_out_of_range")
        return unsigned to (start + 2 + length)
    }

    private fun writeCoordinate(unsigned: ByteArray, out: ByteArray, offset: Int) {
        if (unsigned.size > COORDINATE_BYTES) throw GeneralSecurityException("coordinate_too_large")
        unsigned.copyInto(out, offset + (COORDINATE_BYTES - unsigned.size))
    }
}

internal object P256 {
    val params: ECParameterSpec by lazy {
        val parameters = AlgorithmParameters.getInstance("EC")
        parameters.init(ECGenParameterSpec("secp256r1"))
        parameters.getParameterSpec(ECParameterSpec::class.java)
    }

    val order: BigInteger get() = params.order
    private val fieldPrime: BigInteger get() = (params.curve.field as ECFieldFp).p

    fun isP256(spec: ECParameterSpec): Boolean {
        if (spec.order != params.order || spec.cofactor != params.cofactor) return false
        if (spec.generator.affineX != params.generator.affineX) return false
        if (spec.generator.affineY != params.generator.affineY) return false
        return sameCurve(spec.curve, params.curve)
    }

    private fun sameCurve(a: EllipticCurve, b: EllipticCurve): Boolean {
        val fa = a.field as? ECFieldFp ?: return false
        val fb = b.field as? ECFieldFp ?: return false
        return fa.p == fb.p && a.a == b.a && a.b == b.b
    }

    fun isPointOnCurve(x: BigInteger, y: BigInteger): Boolean {
        val p = fieldPrime
        if (x.signum() < 0 || y.signum() < 0 || x >= p || y >= p) return false
        val left = y.multiply(y).mod(p)
        val right = x.multiply(x).multiply(x)
            .add(params.curve.a.multiply(x))
            .add(params.curve.b)
            .mod(p)
        return left == right
    }

    fun validatePublicKey(key: PublicKey): ECPublicKey {
        val ec = key as? ECPublicKey ?: throw IllegalArgumentException("not_ec")
        if (!isP256(ec.params)) throw IllegalArgumentException("not_p256")
        val w = ec.w
        if (w == ECPoint.POINT_INFINITY || !isPointOnCurve(w.affineX, w.affineY)) {
            throw IllegalArgumentException("off_curve")
        }
        return ec
    }

    fun publicKeyFromCoordinates(x: BigInteger, y: BigInteger): ECPublicKey {
        if (!isPointOnCurve(x, y)) throw IllegalArgumentException("off_curve")
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        val key = KeyFactory.getInstance("EC").generatePublic(spec) as? ECPublicKey
            ?: throw IllegalArgumentException("not_ec")
        return validatePublicKey(key)
    }

    fun coordinateBytes(value: BigInteger): ByteArray {
        if (value.signum() < 0) throw IllegalArgumentException("negative_coordinate")
        val raw = value.toByteArray()
        val unsigned = if (raw.size > 1 && raw[0] == 0.toByte()) raw.copyOfRange(1, raw.size) else raw
        if (unsigned.size > 32) throw IllegalArgumentException("coordinate_too_large")
        val out = ByteArray(32)
        unsigned.copyInto(out, 32 - unsigned.size)
        return out
    }
}

/** Canonical public EC P-256 JWK: exactly kty/crv/x/y, never a private `d`. */
class PublicKeyJwk private constructor(val x: String, val y: String) {
    private val xBytes: ByteArray = PairingBase64Url.decodeExact(x, 32)
    private val yBytes: ByteArray = PairingBase64Url.decodeExact(y, 32)

    init {
        P256.publicKeyFromCoordinates(BigInteger(1, xBytes), BigInteger(1, yBytes))
    }

    fun toEcPublicKey(): ECPublicKey =
        P256.publicKeyFromCoordinates(BigInteger(1, xBytes), BigInteger(1, yBytes))

    fun xBytes(): ByteArray = xBytes.copyOf()
    fun yBytes(): ByteArray = yBytes.copyOf()

    fun toJson(): String = PairingJson.stringifyObject(
        "kty" to JsonValue.Str("EC"),
        "crv" to JsonValue.Str("P-256"),
        "x" to JsonValue.Str(x),
        "y" to JsonValue.Str(y),
    )

    internal fun toJsonValue(): JsonValue.Obj = JsonValue.Obj(
        linkedMapOf(
            "kty" to JsonValue.Str("EC"),
            "crv" to JsonValue.Str("P-256"),
            "x" to JsonValue.Str(x),
            "y" to JsonValue.Str(y),
        )
    )

    /** RFC 7638 JWK thumbprint over the canonical required members. */
    fun thumbprintSha256Hex(): String {
        val canonical = "{\"crv\":\"P-256\",\"kty\":\"EC\",\"x\":\"$x\",\"y\":\"$y\"}"
        return PairingHash.sha256Hex(canonical.toByteArray(Charsets.UTF_8))
    }

    override fun equals(other: Any?): Boolean =
        other is PublicKeyJwk && x == other.x && y == other.y

    override fun hashCode(): Int = 31 * x.hashCode() + y.hashCode()

    override fun toString(): String = "PublicKeyJwk($x,$y)"

    companion object {
        fun fromCoordinates(x: ByteArray, y: ByteArray): PublicKeyJwk {
            if (x.size != 32 || y.size != 32) throw IllegalArgumentException("coordinate_size")
            return PublicKeyJwk(
                PairingBase64Url.encodeNoPadding(x),
                PairingBase64Url.encodeNoPadding(y),
            )
        }

        fun fromPublicKey(publicKey: PublicKey): PublicKeyJwk {
            val ec = P256.validatePublicKey(publicKey)
            return fromCoordinates(
                P256.coordinateBytes(ec.w.affineX),
                P256.coordinateBytes(ec.w.affineY),
            )
        }

        internal fun parse(value: JsonValue): PublicKeyJwk {
            val obj = (value as? JsonValue.Obj)?.values
                ?: throw IllegalArgumentException("jwk_not_object")
            val allowed = setOf("kty", "crv", "x", "y", "use", "alg", "ext", "key_ops")
            if (!allowed.containsAll(obj.keys)) throw IllegalArgumentException("jwk_extra_field")
            if (obj["kty"] != JsonValue.Str("EC") || obj["crv"] != JsonValue.Str("P-256")) {
                throw IllegalArgumentException("jwk_type")
            }
            obj["use"]?.let { if (it != JsonValue.Str("sig")) throw IllegalArgumentException("jwk_use") }
            obj["alg"]?.let { if (it != JsonValue.Str("ES256")) throw IllegalArgumentException("jwk_alg") }
            obj["ext"]?.let { if (it != JsonValue.Bool(true)) throw IllegalArgumentException("jwk_ext") }
            obj["key_ops"]?.let {
                val arr = (it as? JsonValue.Arr)?.values ?: throw IllegalArgumentException("jwk_key_ops")
                if (arr.size != 1 || arr[0] != JsonValue.Str("verify")) {
                    throw IllegalArgumentException("jwk_key_ops")
                }
            }
            val x = (obj["x"] as? JsonValue.Str)?.value
                ?: throw IllegalArgumentException("jwk_x")
            val y = (obj["y"] as? JsonValue.Str)?.value
                ?: throw IllegalArgumentException("jwk_y")
            if (x.length != 43 || y.length != 43) throw IllegalArgumentException("jwk_coordinate_length")
            return PublicKeyJwk(x, y)
        }
    }
}

class ProofSignature private constructor(val signature: String) {
    init {
        if (signature.length != 86) throw IllegalArgumentException("signature_length")
        PairingBase64Url.decodeExact(signature, Es256.RAW_SIGNATURE_BYTES)
    }

    fun rawBytes(): ByteArray = PairingBase64Url.decodeExact(signature, Es256.RAW_SIGNATURE_BYTES)

    internal fun toJsonValue(): JsonValue.Obj = JsonValue.Obj(
        linkedMapOf(
            "alg" to JsonValue.Str("ES256"),
            "signature" to JsonValue.Str(signature),
        )
    )

    override fun equals(other: Any?): Boolean = other is ProofSignature && signature == other.signature
    override fun hashCode(): Int = signature.hashCode()
    override fun toString(): String = "ProofSignature(redacted)"

    companion object {
        fun fromRaw(raw: ByteArray): ProofSignature {
            if (raw.size != Es256.RAW_SIGNATURE_BYTES) throw IllegalArgumentException("signature_size")
            return ProofSignature(PairingBase64Url.encodeNoPadding(raw))
        }

        internal fun parse(value: JsonValue): ProofSignature {
            val obj = (value as? JsonValue.Obj)?.values
                ?: throw IllegalArgumentException("proof_not_object")
            if (obj.keys != setOf("alg", "signature")) throw IllegalArgumentException("proof_fields")
            if (obj["alg"] != JsonValue.Str("ES256")) throw IllegalArgumentException("proof_alg")
            val signature = (obj["signature"] as? JsonValue.Str)?.value
                ?: throw IllegalArgumentException("proof_signature")
            return ProofSignature(signature)
        }
    }
}

/** Raw P-256 key handle whose private material never leaves Keystore in production. */
interface PairingKey {
    val alias: String
    fun publicKeyJwk(): PublicKeyJwk
    fun signRaw(message: ByteArray): ByteArray
}

fun PairingKey.signProof(message: ByteArray): ProofSignature =
    ProofSignature.fromRaw(signRaw(message))

enum class PairingPurpose(val wire: String) {
    TV_CLAIM("tv_claim"),
    BROWSER_CLAIM("browser_claim"),
    /** Renewal-only challenge purpose; never accepted by enrollment endpoints. */
    TV_RENEWAL("tv_renewal");

    companion object {
        fun fromWire(value: String): PairingPurpose? = values().firstOrNull { it.wire == value }
    }
}

/**
 * Canonical UTF-8 transcripts: one line per field, no trailing newline.
 *
 * Enrollment: `masach-pairing-claim-v1\n<challengeId>\n<nonce>\n<purpose>\n<code>`
 * Renewal: distinct domain prefix and seven bound fields, never an empty code.
 */
object PairingProofTranscript {
    const val PREFIX = "masach-pairing-claim-v1"
    const val RENEWAL_PREFIX = "masach-tv-certificate-renewal-v1"

    fun canonical(
        challengeId: String,
        nonce: String,
        purpose: PairingPurpose,
        code: String,
    ): ByteArray {
        require(challengeId.isNotEmpty() && !challengeId.contains('\n') && !challengeId.contains('\r'))
        require(nonce.isNotEmpty() && !nonce.contains('\n') && !nonce.contains('\r'))
        require(!code.contains('\n') && !code.contains('\r'))
        return "$PREFIX\n$challengeId\n$nonce\n${purpose.wire}\n$code".toByteArray(Charsets.UTF_8)
    }

    /**
     * Domain-separated TV certificate renewal transcript. Every line binds the
     * mTLS-authenticated device/room/certificate and the new public key; there
     * is no code field and no legacy enrollment fallback.
     */
    fun renewal(
        challengeId: String,
        nonce: String,
        purpose: PairingPurpose,
        deviceId: String,
        roomId: String,
        authCertificateFingerprintSha256: String,
        newPublicKeyThumbprintSha256: String,
    ): ByteArray {
        require(purpose == PairingPurpose.TV_RENEWAL) { "renewal_purpose" }
        requireLineField("challengeId", challengeId)
        requireLineField("nonce", nonce)
        requireLineField("deviceId", deviceId)
        requireLineField("roomId", roomId)
        require(PairingPatterns.SHA256_HEX.matches(authCertificateFingerprintSha256)) {
            "auth_certificate_fingerprint"
        }
        require(PairingPatterns.SHA256_HEX.matches(newPublicKeyThumbprintSha256)) {
            "new_public_key_thumbprint"
        }
        return listOf(
            RENEWAL_PREFIX,
            challengeId,
            nonce,
            purpose.wire,
            deviceId,
            roomId,
            authCertificateFingerprintSha256,
            newPublicKeyThumbprintSha256,
        ).joinToString("\n").toByteArray(Charsets.UTF_8)
    }

    private fun requireLineField(name: String, value: String) {
        require(value.isNotEmpty() && !value.contains('\n') && !value.contains('\r')) { name }
    }
}

internal object PemCertificate {
    private val PEM_REGEX = Regex(
        "^-----BEGIN CERTIFICATE-----\\n[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----$"
    )

    fun parse(pem: String): X509Certificate {
        if (pem.length !in 64..16_384) throw IllegalArgumentException("pem_length")
        // Accept the conventional trailing newline returned by the hub (and
        // certificate tooling) while rejecting any other trailing bytes.
        val normalized = when {
            pem.endsWith("\r\n") -> pem.dropLast(2)
            pem.endsWith("\n") -> pem.dropLast(1)
            else -> pem
        }
        if (normalized.length !in 64..16_384) throw IllegalArgumentException("pem_length")
        if (!PEM_REGEX.matches(normalized)) throw IllegalArgumentException("pem_format")
        val body = normalized
            .removePrefix("-----BEGIN CERTIFICATE-----\n")
            .removeSuffix("-----END CERTIFICATE-----")
        val compact = body.filterNot { it.isWhitespace() }
        if (compact.isEmpty()) throw IllegalArgumentException("pem_empty")
        val der = try {
            Base64.getDecoder().decode(compact)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("pem_base64", e)
        }
        val factory = CertificateFactory.getInstance("X.509")
        val parsed = factory.generateCertificate(ByteArrayInputStream(normalized.toByteArray(Charsets.UTF_8)))
        val cert = parsed as? X509Certificate ?: throw IllegalArgumentException("pem_x509")
        if (!cert.encoded.contentEquals(der)) throw IllegalArgumentException("pem_der_mismatch")
        return cert
    }
}
