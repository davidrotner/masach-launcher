package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicLinkValidatorContractTest {
    private val validator = PublicLinkValidator()

    @Test
    fun contractValidFixturesAreAccepted() {
        assertEquals(6, ContractLinkFixtures.valid.size)
        for (raw in ContractLinkFixtures.valid) {
            val result = validator.validate(raw)
            assertTrue("expected valid: $raw, got $result", result is UrlValidationResult.Valid)
            val link = (result as UrlValidationResult.Valid).link
            assertFalse(link.toString().contains("https://"))
            assertFalse(link.canonicalUrl().isEmpty())
        }
    }

    @Test
    fun contractInvalidFixturesAreRejected() {
        assertEquals(46, ContractLinkFixtures.invalid.size)
        assertEquals(4100, ContractLinkFixtures.invalid.last().length)
        for (raw in ContractLinkFixtures.invalid) {
            val result = validator.validate(raw)
            assertTrue("expected invalid: ${raw.take(80)}, got $result", result is UrlValidationResult.Invalid)
            assertFalse(result.toString().contains("https://"))
            assertFalse(result.toString().contains(raw.take(20)))
        }
    }

    @Test
    fun canonicalHostAndUrlDropDefaultPortAndFragment() {
        val result = validator.validate("https://EXAMPLE.COM:443/Path/To?x=1#frag")
        assertTrue(result is UrlValidationResult.Valid)
        val link = (result as UrlValidationResult.Valid).link
        assertEquals("example.com", link.canonicalHost.canonicalName)
        assertEquals(HostKind.DNS_NAME, link.canonicalHost.kind)
        assertEquals("example.com", link.canonicalHost.tlsServerName)
        assertEquals("example.com", link.canonicalHost.hostHeader)
        assertEquals("https://example.com/Path/To?x=1", link.canonicalUrl())
        assertEquals("/Path/To?x=1", link.pathAndQuery)
        assertEquals("frag", link.fragment)
        assertFalse(link.toString().contains("Path"))
        assertFalse(link.toString().contains("x=1"))
    }

    @Test
    fun fragmentDoesNotChangeFingerprintAndFingerprintIsOpaque() {
        val a = parseLink("https://example.com/path?q=synthetic#one")
        val b = parseLink("https://example.com/path?q=synthetic#two")
        val c = parseLink("https://example.com/path?q=other")
        assertEquals(a.fingerprint(), b.fingerprint())
        assertNotEquals(a.fingerprint(), c.fingerprint())
        assertEquals(64, a.fingerprint().hex.length)
        assertEquals("LinkFingerprint(redacted)", a.fingerprint().toString())
        assertFalse(a.fingerprint().toString().contains("example.com"))
    }

    @Test
    fun maxLengthBoundaryIsExact() {
        val prefix = "https://example.com/"
        val exact = prefix + "a".repeat(4096 - prefix.length)
        assertEquals(4096, exact.length)
        assertTrue(validator.validate(exact) is UrlValidationResult.Valid)
        val tooLong = exact + "a"
        val result = validator.validate(tooLong)
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.TOO_LONG), result)
    }

    @Test
    fun publicIpLiteralsAreTypedAndCanonicalized() {
        val ipv4 = (validator.validate("https://8.8.8.8/x") as UrlValidationResult.Valid).link
        assertEquals(HostKind.IPV4, ipv4.canonicalHost.kind)
        assertEquals("8.8.8.8", ipv4.canonicalHost.tlsServerName)
        assertEquals("https://8.8.8.8/x", ipv4.canonicalUrl())

        val ipv6 = (validator.validate(
            "https://[2606:4700:0000:0000:0000:0000:0000:1111]:443/x"
        ) as UrlValidationResult.Valid).link
        assertEquals(HostKind.IPV6, ipv6.canonicalHost.kind)
        assertEquals("2606:4700::1111", ipv6.canonicalHost.canonicalName)
        assertEquals("[2606:4700::1111]", ipv6.canonicalHost.hostHeader)
        assertEquals("2606:4700::1111", ipv6.canonicalHost.tlsServerName)
        assertEquals("https://[2606:4700::1111]/x", ipv6.canonicalUrl())
    }

    @Test
    fun socketAndHeaderInjectionsAndEncodingsAreRejected() {
        val bad = listOf(
            "https://example.com/%5c",
            "https://example.com/%5C",
            "https://example.com/%7f",
            "https://example.com/%2",
            "https://example.com/%zz",
            "https://example.com/path#frag%00",
            "https://example.com/p\u00e1th",
            "https://example.com/\"quote\"",
            "https://example.com/<tag>",
            "https://example.com/path\u007f",
            "https://example.com/path\t",
            " https://example.com/",
            "https://example.com/ ",
            "https://[2001:db8::1]/",
            "https://[64:ff9b::1.2.3.4]/",
            "https://[2001:2::1]/",
            "https://[::ffff:8.8.8.8]/",
            "https://0x08080808/",
            "https://134744072/",
            "https://8.8.8.08/",
            "https://foo.home.arpa/",
            "https://foo.example/",
            "https://foo.onion/",
            "https://singlelabel/"
        )
        for (raw in bad) {
            assertTrue("expected invalid: $raw", validator.validate(raw) is UrlValidationResult.Invalid)
        }
    }

    @Test
    fun forbiddenHostClassificationIsSpecific() {
        val privateV6 = validator.validate("https://[fc00::1]/")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.FORBIDDEN_ADDRESS), privateV6)
        val localhost = validator.validate("https://metadata.google.internal/")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.FORBIDDEN_HOST), localhost)
        val obfuscated = validator.validate("https://2130706433/")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.OBFUSCATED_HOST), obfuscated)
        val http = validator.validate("http://example.com/")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.SCHEME_NOT_HTTPS), http)
        val backslash = validator.validate("https://example.com\\@127.0.0.1/")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.BACKSLASH), backslash)
        val empty = validator.validate("")
        assertEquals(UrlValidationResult.Invalid(UrlValidationFailure.EMPTY), empty)
    }

    @Test
    fun percentEncodedSpaceIsAllowedButEncodedControlAndBackslashAreNot() {
        assertTrue(validator.validate("https://example.com/a%20b") is UrlValidationResult.Valid)
        assertTrue(validator.validate("https://example.com/a%09b") is UrlValidationResult.Invalid)
        assertTrue(validator.validate("https://example.com/a%5Cb") is UrlValidationResult.Invalid)
        assertTrue(validator.validate("https://example.com/a%80b") is UrlValidationResult.Invalid)
        assertTrue(validator.validate("https://example.com/a%c2%a0b") is UrlValidationResult.Valid)
    }

    @Test
    fun signedUrlHintsAreDetectedWithoutBreakingOrdinaryLinks() {
        assertTrue(SignedLinkDetector.looksSigned(parseLink("https://cdn.example.com/v.mp4?X-Amz-Signature=abc123&Expires=99")))
        assertTrue(SignedLinkDetector.looksSigned(parseLink("https://cdn.example.com/v.mp4?token=synthetic")))
        assertTrue(SignedLinkDetector.looksSigned(parseLink("https://cdn.example.com/v.mp4?sig=synthetic")))
        assertFalse(SignedLinkDetector.looksSigned(parseLink("https://media.example.com/videos/synthetic.mp4")))
        assertFalse(SignedLinkDetector.looksSigned(parseLink("https://www.example.org/watch?v=synthetic123")))
        assertFalse(SignedLinkDetector.looksSigned(parseLink("https://cdn.example.com/some/long-article-slug-with-many-words")))
        val longToken = "https://cdn.example.com/AbCdEfGhIjKlMnOpQrStUvWxYz0123456789AbCdEfGhIjKlMnOpQrStUvWxYz/video"
        assertTrue(SignedLinkDetector.looksSigned(parseLink(longToken)))
    }

    @Test
    fun queryParameterNamesAreDecodedAndDeduplicated() {
        val link = parseLink("https://example.com/a?Token=one&x=1&token=two")
        assertEquals(setOf("token", "x"), link.queryParameterNames())
    }
}
