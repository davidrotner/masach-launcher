package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.DnsLinkResolver
import io.github.davidrotner.masach.remote.links.DnsResolutionResult
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.ResolverFailure
import io.github.davidrotner.masach.remote.links.ResolverOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class AndroidHostResolverTest {
    private val link = mediaParseLink("https://media.example.com/synthetic/video")

    @Test
    fun returnsAllIpv4AndIpv6AnswersForPolicyToCheck() {
        val resolver = AndroidHostResolver(
            AddressLookup {
                listOf("93.184.216.34", "2606:4700:4700::1111", "93.184.216.34")
            },
            timeoutMs = 2_000L
        )
        val outcome = resolver.resolve("media.example.com") as ResolverOutcome.Answers
        assertEquals(
            listOf("93.184.216.34", "2606:4700:4700::1111", "93.184.216.34"),
            outcome.addresses.map { it.canonicalText }
        )
        val target = (DnsLinkResolver().resolve(link, resolver) as DnsResolutionResult.Success).target
        assertEquals("media.example.com", target.originalTlsName)
        assertEquals(
            listOf("93.184.216.34", "2606:4700:4700::1111"),
            target.pinnedAddresses.map { it.canonicalText }
        )
    }

    @Test
    fun mixedPublicAndPrivateAnswersRejectWholeResolution() {
        val resolver = AndroidHostResolver(
            AddressLookup { listOf("93.184.216.34", "10.0.0.9", "2606:4700:4700::1111") },
            timeoutMs = 2_000L
        )
        val result = DnsLinkResolver().resolve(link, resolver) as DnsResolutionResult.Failure
        assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, result.reason)
    }

    @Test
    fun emptyAndFailedLookupsFailClosed() {
        val empty = AndroidHostResolver(AddressLookup { emptyList() }, timeoutMs = 2_000L)
        val noAnswers = DnsLinkResolver().resolve(link, empty) as DnsResolutionResult.Failure
        assertEquals(LinkRejectionReason.RESOLVER_NO_ANSWERS, noAnswers.reason)

        val failed = AndroidHostResolver(
            AddressLookup { throw UnknownHostException("synthetic unresolved") },
            timeoutMs = 2_000L
        )
        assertEquals(
            ResolverFailure.NETWORK_UNAVAILABLE,
            (failed.resolve("media.example.com") as ResolverOutcome.Failure).failure
        )

        val malformed = AndroidHostResolver(
            AddressLookup { listOf("93.184.216.34", "not-an-address") },
            timeoutMs = 2_000L
        )
        assertEquals(
            ResolverFailure.UNKNOWN,
            (malformed.resolve("media.example.com") as ResolverOutcome.Failure).failure
        )
    }

    @Test
    fun timeoutAndInvalidHostFailWithoutHanging() {
        val latch = CountDownLatch(1)
        val slow = AndroidHostResolver(
            AddressLookup {
                latch.await(5, TimeUnit.SECONDS)
                listOf("93.184.216.34")
            },
            timeoutMs = 40L
        )
        try {
            val outcome = slow.resolve("media.example.com") as ResolverOutcome.Failure
            assertEquals(ResolverFailure.TIMEOUT, outcome.failure)
        } finally {
            latch.countDown()
        }

        var calls = 0
        val invalidHost = AndroidHostResolver(
            AddressLookup {
                calls += 1
                listOf("93.184.216.34")
            },
            timeoutMs = 1_000L
        )
        val rejected = invalidHost.resolve("bad host/with/slash") as ResolverOutcome.Failure
        assertEquals(ResolverFailure.UNKNOWN, rejected.failure)
        assertTrue(calls == 0)
    }
}
