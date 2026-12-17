package io.github.davidrotner.masach.update.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.security.KeyPairGenerator
import java.util.Base64

class UpdateRuntimeTrustAnchorTest {
    private fun ephemeralSpkiDer(bits: Int = 2048): ByteArray {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(bits)
        return generator.generateKeyPair().public.encoded
    }

    @Test
    fun validDedicatedAssetParsesApprovedPublicAnchor() {
        val der = ephemeralSpkiDer()
        val encoded = Base64.getEncoder().encodeToString(der)
        val config = "keyId=tv-update-test-1\nspkiDerBase64=$encoded\n"

        val anchor = UpdateRuntimeTrustAnchor.parse(config.toByteArray(Charsets.US_ASCII))

        assertNotNull(anchor)
        assertEquals("tv-update-test-1", anchor!!.keyId)
        assertEquals(256, anchor.signatureLengthBytes)
        assertEquals("RSA", anchor.publicKey.algorithm)
    }

    @Test
    fun acceptsCrlfAndReversedFieldOrder() {
        val encoded = Base64.getEncoder().encodeToString(ephemeralSpkiDer())
        val config = "spkiDerBase64=$encoded\r\nkeyId=tv-update-test-1\r\n"

        val anchor = UpdateRuntimeTrustAnchor.parse(config.toByteArray(Charsets.US_ASCII))

        assertNotNull(anchor)
        assertEquals("tv-update-test-1", anchor!!.keyId)
    }

    @Test
    fun missingEmptyOversizedAndNonAsciiFailClosed() {
        assertNull(UpdateRuntimeTrustAnchor.parse(ByteArray(0)))
        assertNull(
            UpdateRuntimeTrustAnchor.parse(
                "x".repeat(UpdateRuntimeTrustAnchor.MAX_CONFIG_BYTES + 1)
                    .toByteArray(Charsets.US_ASCII),
            ),
        )
        assertNull(
            UpdateRuntimeTrustAnchor.parse(
                byteArrayOf('k'.code.toByte(), 0xC3.toByte(), 0xA9.toByte()),
            ),
        )
    }

    @Test
    fun malformedDuplicateUnknownAndUnknownKeyIdFailClosed() {
        val encoded = Base64.getEncoder().encodeToString(ephemeralSpkiDer())
        val bad = listOf(
            "keyId=tv-update-test-1",
            "spkiDerBase64=$encoded",
            "",
            "keyId=tv-update-test-1\n",
            "keyId=tv-update-test-1\nspkiDerBase64=$encoded\nextra=1\n",
            "keyId=tv-update-test-1\nkeyId=tv-update-test-1\nspkiDerBase64=$encoded\n",
            "keyId=tv-update-test-1\nspkiDerBase64=$encoded\n\n",
            "keyId=BAD\nspkiDerBase64=$encoded\n",
            "keyId=tv-update-test-1\nspkiDerBase64=not-base64!!!\n",
            "keyId=tv-update-test-1\nspkiDerBase64=\n",
            "keyId=tv-update-test-1\nspkiDerBase64= $encoded\n",
            "keyId=tv-update-test-1\nspkiDerBase64=$encoded\ntrailing\n",
        )
        for (config in bad) {
            assertNull(config, UpdateRuntimeTrustAnchor.parse(config.toByteArray(Charsets.US_ASCII)))
        }
    }

    @Test
    fun invalidOrWeakRsaKeyFailsClosed() {
        val weak = ephemeralSpkiDer(1024)
        val weakConfig = "keyId=tv-update-test-1\nspkiDerBase64=" +
            Base64.getEncoder().encodeToString(weak) + "\n"
        assertNull(UpdateRuntimeTrustAnchor.parse(weakConfig.toByteArray(Charsets.US_ASCII)))

        val junkConfig = "keyId=tv-update-test-1\nspkiDerBase64=AAAA\n"
        assertNull(UpdateRuntimeTrustAnchor.parse(junkConfig.toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun oversizedDecodedSpkiIsRejectedBeforeKeyParsing() {
        val huge = ByteArray(UpdateRuntimeTrustAnchor.MAX_CONFIG_BYTES)
        val encoded = Base64.getEncoder().encodeToString(huge)
        val config = "keyId=tv-update-test-1\nspkiDerBase64=$encoded\n"
        assertNull(UpdateRuntimeTrustAnchor.parse(config.toByteArray(Charsets.US_ASCII)))
    }
}
