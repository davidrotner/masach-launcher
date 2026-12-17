package io.github.davidrotner.masach.remote.pairing

import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingCryptoTest {
    private val identity = SyntheticPki.identity("primary")
    private val key = identity.key

    @Test
    fun transcriptIsCanonicalUtf8LinesWithoutTrailingNewline() {
        val transcript = PairingProofTranscript.canonical(
            challengeId = "challenge_synthetic_0001",
            nonce = "A".repeat(43),
            purpose = PairingPurpose.TV_CLAIM,
            code = "48291357",
        )
        val expected = "masach-pairing-claim-v1\n" +
            "challenge_synthetic_0001\n" +
            "A".repeat(43) + "\n" +
            "tv_claim\n" +
            "48291357"
        assertArrayEquals(expected.toByteArray(Charsets.UTF_8), transcript)
        assertFalse(transcript.decodeToString().endsWith("\n"))
        assertNotEquals(
            String(transcript),
            String(PairingProofTranscript.canonical(
                "challenge_synthetic_0001", "A".repeat(43), PairingPurpose.BROWSER_CLAIM, "48291357",
            )),
        )
        assertNotEquals(
            String(transcript),
            String(PairingProofTranscript.canonical(
                "challenge_synthetic_0001", "A".repeat(43), PairingPurpose.TV_CLAIM, "48291358",
            )),
        )
    }

    @Test
    fun es256ProofIsRaw64ByteBase64Url86CharsAndVerifies() {
        val message = "masach-pairing-claim-v1\nid\nnonce\ntv_claim\n12345678".toByteArray()
        val proof = key.signProof(message)
        assertEquals(86, proof.signature.length)
        assertEquals(64, proof.rawBytes().size)
        assertEquals(64, PairingBase64Url.decode(proof.signature).size)
        assertFalse(proof.signature.contains('='))
        assertTrue(proof.signature.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertTrue(Es256.verifyRaw(identity.leaf.publicKey, message, proof.rawBytes()))
        assertFalse(Es256.verifyRaw(identity.leaf.publicKey, message + 'x'.code.toByte(), proof.rawBytes()))
        assertEquals("ProofSignature(redacted)", proof.toString())
    }

    @Test
    fun derRawRoundTripAcceptsValidDerAndRejectsMalformed() {
        val raw = key.signRaw("hello".toByteArray())
        val der = Es256.rawToDer(raw)
        assertArrayEquals(raw, Es256.derToRaw(der))
        // Standard JCA verifier accepts the converted DER.
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(identity.leaf.publicKey)
        verifier.update("hello".toByteArray())
        assertTrue(verifier.verify(der))
        // Stray trailing byte, wrong tag, and negative integer must fail.
        assertThrows(Exception::class.java) { Es256.derToRaw(der + byteArrayOf(0)) }
        assertThrows(Exception::class.java) { Es256.derToRaw(byteArrayOf(0x31) + der.drop(1).toByteArray()) }
        assertThrows(Exception::class.java) { Es256.rawToDer(ByteArray(63)) }
    }

    @Test
    fun jwkIsCanonicalPublicOnlyAndRejectsPrivateOrOffCurveFields() {
        val jwk = key.publicKeyJwk()
        val json = jwk.toJson()
        val parsed = PairingJson.objectValue(json)
        assertEquals(setOf("kty", "crv", "x", "y"), parsed.keys)
        assertEquals("EC", (parsed["kty"] as JsonValue.Str).value)
        assertEquals("P-256", (parsed["crv"] as JsonValue.Str).value)
        assertEquals(43, jwk.x.length)
        assertEquals(43, jwk.y.length)
        val round = PublicKeyJwk.parse(JsonValue.Obj(parsed))
        assertEquals(jwk, round)
        assertThrows(IllegalArgumentException::class.java) {
            PublicKeyJwk.parse(JsonValue.Obj(parsed + ("d" to JsonValue.Str("synthetic-private"))))
        }
        assertThrows(IllegalArgumentException::class.java) {
            PublicKeyJwk.parse(JsonValue.Obj(parsed + ("extra" to JsonValue.Str("x"))))
        }
        val badCurve = parsed + ("crv" to JsonValue.Str("P-384"))
        assertThrows(IllegalArgumentException::class.java) {
            PublicKeyJwk.parse(JsonValue.Obj(badCurve))
        }
        // A 32-byte coordinate pair that is not on P-256 must be rejected.
        val zero = PairingBase64Url.encodeNoPadding(ByteArray(32))
        assertThrows(IllegalArgumentException::class.java) { PublicKeyJwk.fromCoordinates(ByteArray(32), ByteArray(32)) }
        assertThrows(IllegalArgumentException::class.java) {
            PublicKeyJwk.parse(JsonValue.Obj(linkedMapOf(
                "kty" to JsonValue.Str("EC"),
                "crv" to JsonValue.Str("P-256"),
                "x" to JsonValue.Str(zero),
                "y" to JsonValue.Str(zero),
            )))
        }
    }

    @Test
    fun jwkThumbprintAndProofSignatureParsingAreStrict() {
        val jwk = key.publicKeyJwk()
        val thumb = jwk.thumbprintSha256Hex()
        assertTrue(Regex("^[0-9a-f]{64}$").matches(thumb))
        assertEquals(thumb, jwk.thumbprintSha256Hex())
        val proof = key.signProof("x".toByteArray())
        val proofObj = proof.toJsonValue()
        assertEquals(proof, ProofSignature.parse(proofObj))
        assertThrows(IllegalArgumentException::class.java) {
            ProofSignature.parse(JsonValue.Obj(linkedMapOf(
                "alg" to JsonValue.Str("RS256"),
                "signature" to JsonValue.Str(proof.signature),
            )))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProofSignature.parse(JsonValue.Obj(linkedMapOf(
                "alg" to JsonValue.Str("ES256"),
                "signature" to JsonValue.Str("A".repeat(85)),
            )))
        }
    }

    @Test
    fun base64UrlStrictlyRejectsPaddingNonCanonicalAndWrongLength() {
        val bytes = ByteArray(32) { it.toByte() }
        val encoded = PairingBase64Url.encodeNoPadding(bytes)
        assertArrayEquals(bytes, PairingBase64Url.decodeExact(encoded, 32))
        assertThrows(IllegalArgumentException::class.java) { PairingBase64Url.decode(encoded + "=") }
        assertThrows(IllegalArgumentException::class.java) { PairingBase64Url.decode("") }
        // Non-zero unused trailing bits are non-canonical.
        assertThrows(IllegalArgumentException::class.java) { PairingBase64Url.decode("A".repeat(42) + "B") }
        assertThrows(IllegalArgumentException::class.java) { PairingBase64Url.decodeExact("A".repeat(43), 31) }
    }

    @Test
    fun generatedP256KeyMatchesP256Parameters() {
        val generator = KeyPairGenerator.getInstance("EC")
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val jwk = PublicKeyJwk.fromPublicKey(pair.public)
        assertTrue(P256.isP256((pair.public as java.security.interfaces.ECPublicKey).params))
        val point = P256.publicKeyFromCoordinates(
            BigInteger(1, jwk.xBytes()),
            BigInteger(1, jwk.yBytes()),
        )
        assertEquals(jwk, PublicKeyJwk.fromPublicKey(point))
    }
}
