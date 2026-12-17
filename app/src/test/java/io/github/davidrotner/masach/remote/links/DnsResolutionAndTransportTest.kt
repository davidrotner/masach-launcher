package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsResolutionAndTransportTest {
    private val config = LinkPolicyConfig()
    private val dns = DnsLinkResolver(config)

    @Test
    fun allIpv4AndIpv6AnswersAreCheckedAndPinnedWithOriginalTlsName() {
        val resolver = FakeResolver(
            mapOf(
                "media.example.com" to ResolverOutcome.Answers(
                    listOf(
                        IpAddress.parseStrict("93.184.216.34")!!,
                        IpAddress.parseStrict("2606:4700:4700::1111")!!,
                        IpAddress.parseStrict("93.184.216.34")!!
                    )
                )
            )
        )
        val link = parseLink("https://media.example.com/videos/synthetic.mp4")
        val result = dns.resolve(link, resolver)
        assertTrue(result is DnsResolutionResult.Success)
        val target = (result as DnsResolutionResult.Success).target
        assertEquals("media.example.com", target.originalTlsName)
        assertEquals("media.example.com", target.hostHeader)
        assertEquals(listOf("93.184.216.34", "2606:4700:4700::1111"), target.pinnedAddresses.map { it.canonicalText })
        assertEquals(listOf("media.example.com"), resolver.calls)
        assertEquals(target, dns.resolve(link, resolver).let { (it as DnsResolutionResult.Success).target })
    }

    @Test
    fun mixedPublicAndPrivateAnswersRejectTheWholeResolution() {
        val privateAnswers = listOf(
            "10.0.0.1", "127.0.0.1", "192.168.1.1", "169.254.1.1", "100.64.0.1",
            "224.0.0.1", "0.0.0.0", "255.255.255.255", "fc00::1", "fe80::1", "::1",
            "::ffff:127.0.0.1", "2001:db8::1"
        )
        for (privateText in privateAnswers) {
            val resolver = FakeResolver(
                mapOf(
                    "media.example.com" to ResolverOutcome.Answers(
                        listOf(
                            IpAddress.parseStrict("93.184.216.34")!!,
                            IpAddress.parseStrict(privateText)!!
                        )
                    )
                )
            )
            val link = parseLink("https://media.example.com/v.mp4")
            val result = dns.resolve(link, resolver)
            assertTrue("expected reject for $privateText", result is DnsResolutionResult.Failure)
            val failure = result as DnsResolutionResult.Failure
            assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, failure.reason)
            assertEquals(LinkFailureCode.FORBIDDEN_TARGET, failure.failureCode)
            assertEquals(CommandRejectionCode.LINK_FORBIDDEN_TARGET, failure.commandRejectionCode)
        }
    }

    @Test
    fun emptyFailedThrowingAndOversizedResolutionFailClosed() {
        val link = parseLink("https://media.example.com/v.mp4")
        val empty = dns.resolve(link, FakeResolver(mapOf("media.example.com" to ResolverOutcome.Answers(emptyList()))))
        assertEquals(LinkRejectionReason.RESOLVER_NO_ANSWERS, (empty as DnsResolutionResult.Failure).reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, empty.failureCode)

        for (failure in ResolverFailure.entries) {
            val failed = dns.resolve(
                link,
                FakeResolver(mapOf("media.example.com" to ResolverOutcome.Failure(failure)))
            ) as DnsResolutionResult.Failure
            assertEquals(LinkRejectionReason.RESOLVER_FAILED, failed.reason)
            assertEquals(LinkFailureCode.NETWORK_UNAVAILABLE, failed.failureCode)
        }

        val throwing = HostResolver { throw IllegalStateException("synthetic resolver error with https://secret.example") }
        val caught = dns.resolve(link, throwing) as DnsResolutionResult.Failure
        assertEquals(LinkRejectionReason.RESOLVER_FAILED, caught.reason)

        val many = ResolverOutcome.Answers(
            (1..5).map { IpAddress.parseStrict("93.184.216.$it")!! }
        )
        val limited = DnsLinkResolver(LinkPolicyConfig(maxResolverAnswers = 4))
            .resolve(link, FakeResolver(mapOf("media.example.com" to many))) as DnsResolutionResult.Failure
        assertEquals(LinkRejectionReason.RESOLVER_TOO_MANY_ANSWERS, limited.reason)
    }

    @Test
    fun ipLiteralDoesNotCallDnsResolverAndRemainsPinned() {
        val resolver = FakeResolver()
        val link = parseLink("https://8.8.8.8/video")
        val result = dns.resolve(link, resolver) as DnsResolutionResult.Success
        assertEquals(emptyList<String>(), resolver.calls)
        assertEquals("8.8.8.8", result.target.originalTlsName)
        assertEquals(listOf("8.8.8.8"), result.target.pinnedAddresses.map { it.canonicalText })

        val v6 = parseLink("https://[2606:4700:4700::1111]/video")
        val result6 = dns.resolve(v6, resolver) as DnsResolutionResult.Success
        assertEquals("2606:4700:4700::1111", result6.target.originalTlsName)
        assertEquals("[2606:4700:4700::1111]", result6.target.hostHeader)
        assertEquals(listOf("2606:4700:4700::1111"), result6.target.pinnedAddresses.map { it.canonicalText })
    }

    @Test
    fun requestCreationRetainsOriginalTlsNameAndRejectsMismatchedTarget() {
        val resolver = resolver("media.example.com", "93.184.216.34")
        val link = parseLink("https://media.example.com/secret/path?token=synthetic")
        val target = (dns.resolve(link, resolver) as DnsResolutionResult.Success).target
        val created = ApprovedHttpsRequest.create(
            link = link,
            target = target,
            method = PinHttpMethod.GET,
            desiredHeaders = mapOf("Range" to "bytes=0-65535", "Accept" to "video/mp4"),
            maxResponseBytes = 65536,
            timeoutMs = 2000
        )
        assertTrue(created is RequestCreationResult.Approved)
        val request = (created as RequestCreationResult.Approved).request
        assertEquals("media.example.com", request.originalTlsName)
        assertEquals("93.184.216.34", request.pinnedAddresses.single().canonicalText)
        assertEquals(setOf("range", "accept"), request.headers.names())
        assertEquals("bytes=0-65535", request.headers.valueOf("range"))
        assertFalse(request.toString().contains("secret"))
        assertFalse(request.toString().contains("token"))

        val otherLink = parseLink("https://other.example.com/secret")
        val otherTarget = (dns.resolve(otherLink, resolver("other.example.com", "93.184.216.34")) as DnsResolutionResult.Success).target
        val mismatch = ApprovedHttpsRequest.create(
            link = link,
            target = otherTarget,
            method = PinHttpMethod.HEAD,
            maxResponseBytes = 0,
            timeoutMs = 0
        )
        assertTrue(mismatch is RequestCreationResult.Rejected)
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, (mismatch as RequestCreationResult.Rejected).reason)
    }

    @Test
    fun crossOriginAndCredentialHeadersAreFailClosed() {
        val resolver = resolver("cdn.example.com", "93.184.216.34")
        val link = parseLink("https://cdn.example.com/v.mp4?sig=synthetic")
        val target = (dns.resolve(link, resolver) as DnsResolutionResult.Success).target
        val previous = parseLink("https://media.example.com/page") // cross-origin

        fun create(desired: Map<String, String>, previousLink: ValidatedLink? = previous) =
            ApprovedHttpsRequest.create(
                link = link,
                target = target,
                method = PinHttpMethod.GET,
                desiredHeaders = desired,
                maxResponseBytes = 1024,
                timeoutMs = 1000,
                previousLink = previousLink
            )

        val crossAuth = create(mapOf("Authorization" to "Bearer synthetic"))
        assertEquals(LinkRejectionReason.CROSS_ORIGIN_AUTH_FORBIDDEN, (crossAuth as RequestCreationResult.Rejected).reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, crossAuth.failureCode)
        assertTrue(create(mapOf("Cookie" to "session=synthetic")) is RequestCreationResult.Rejected)
        val sameAuth = create(mapOf("Authorization" to "Bearer synthetic"), link)
        assertTrue(sameAuth is RequestCreationResult.Rejected)
        assertEquals(LinkRejectionReason.UNSUPPORTED, (sameAuth as RequestCreationResult.Rejected).reason)

        assertTrue(create(mapOf("Host" to "evil.example.com")) is RequestCreationResult.Rejected)
        assertTrue(create(mapOf("Connection" to "keep-alive")) is RequestCreationResult.Rejected)
        assertTrue(create(mapOf("X-Custom" to "value")) is RequestCreationResult.Rejected)
        assertTrue(create(mapOf("Accept" to "video/mp4\r\nX: y")) is RequestCreationResult.Rejected)
        assertTrue(create(mapOf("Bad Name" to "x")) is RequestCreationResult.Rejected)
        assertTrue(create(mapOf("Accept" to "video/mp4")) is RequestCreationResult.Approved)

        val badLimits = ApprovedHttpsRequest.create(
            link = link,
            target = target,
            method = PinHttpMethod.GET,
            maxResponseBytes = -1,
            timeoutMs = 0
        )
        assertTrue(badLimits is RequestCreationResult.Rejected)
    }

    @Test
    fun crossOriginHeaderPolicyChecksSameOriginByCanonicalHost() {
        val a = parseLink("https://same.example.com/a")
        val b = parseLink("https://same.example.com/b?x=1")
        val c = parseLink("https://other.example.com/b")
        assertTrue(a.isSameOrigin(b))
        assertFalse(a.isSameOrigin(c))
        val same = CrossOriginHeaderPolicy.sanitize(mapOf("Range" to "bytes=0-1"), a, b)
        assertTrue(same is HeaderPolicyResult.Allowed)
        val cross = CrossOriginHeaderPolicy.sanitize(mapOf("Authorization" to "Bearer x"), a, c)
        assertTrue(cross is HeaderPolicyResult.Rejected)
        assertEquals(HeaderPolicyFailure.AUTH_CROSS_ORIGIN_FORBIDDEN, (cross as HeaderPolicyResult.Rejected).failure)
    }
}
