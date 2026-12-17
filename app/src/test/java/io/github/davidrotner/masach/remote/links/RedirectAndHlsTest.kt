package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RedirectAndHlsTest {
    private val config = LinkPolicyConfig()
    private val resolver = FakeResolver(
        mapOf(
            "media.example.com" to publicAnswers("93.184.216.34", "2606:4700:4700::1111"),
            "cdn.example.com" to publicAnswers("151.101.1.140"),
            "private.example.com" to publicAnswers("10.0.0.5")
        )
    )
    private val guard = RedirectGuard(resolver, config)

    @Test
    fun initialResolutionAndRelativeRedirectsRevalidateAndPinEachHop() {
        val link = parseLink("https://media.example.com/a/b/start.mp4")
        val start = guard.start(link) as RedirectStartResult.Started
        assertEquals(0, start.chain.redirectCount)
        assertEquals("media.example.com", start.chain.current.originalTlsName)
        assertEquals(listOf("93.184.216.34", "2606:4700:4700::1111"), start.chain.current.pinnedAddresses.map { it.canonicalText })

        val relative = guard.follow(start.chain, "../video.mp4?x=1") as RedirectFollowResult.Followed
        assertEquals(1, relative.chain.redirectCount)
        assertEquals("https://media.example.com/a/video.mp4?x=1", relative.chain.current.link.canonicalUrl())
        assertEquals("media.example.com", relative.chain.current.originalTlsName)
        assertTrue(relative.chain.sameOriginAsInitial)
        assertEquals(2, resolver.calls.count { it == "media.example.com" })

        val cross = guard.follow(relative.chain, "https://cdn.example.com/next") as RedirectFollowResult.Followed
        assertEquals(2, cross.chain.redirectCount)
        assertEquals("cdn.example.com", cross.chain.current.originalTlsName)
        assertEquals("cdn.example.com", cross.chain.current.link.canonicalHost.canonicalName)
        assertEquals(listOf("151.101.1.140"), cross.chain.current.pinnedAddresses.map { it.canonicalText })
        assertFalse(cross.chain.sameOriginAsInitial)
        assertEquals("media.example.com", cross.chain.initial.originalTlsName)
    }

    @Test
    fun redirectToPrivateOrForbiddenTargetIsRejectedOnEveryHop() {
        val link = parseLink("https://media.example.com/start")
        val chain = (guard.start(link) as RedirectStartResult.Started).chain
        val privateDns = guard.follow(chain, "https://private.example.com/v.mp4") as RedirectFollowResult.Rejected
        assertEquals(LinkRejectionReason.REDIRECT_FORBIDDEN_TARGET, privateDns.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, privateDns.rejection.failureCode)
        assertEquals(CommandRejectionCode.LINK_FORBIDDEN_TARGET, privateDns.rejection.commandRejectionCode)

        val forbiddenLiteral = guard.follow(chain, "https://127.0.0.1/v.mp4") as RedirectFollowResult.Rejected
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, forbiddenLiteral.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, forbiddenLiteral.rejection.failureCode)

        val localHost = guard.follow(chain, "https://printer.local/v.mp4") as RedirectFollowResult.Rejected
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, localHost.rejection.reason)
    }

    @Test
    fun atMostThreeRedirectsAreAllowed() {
        val link = parseLink("https://media.example.com/0")
        var chain = (guard.start(link) as RedirectStartResult.Started).chain
        for (i in 1..3) {
            val followed = guard.follow(chain, "/$i") as RedirectFollowResult.Followed
            chain = followed.chain
            assertEquals(i, chain.redirectCount)
        }
        val fourth = guard.follow(chain, "/4") as RedirectFollowResult.Rejected
        assertEquals(LinkRejectionReason.REDIRECT_TOO_MANY, fourth.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, fourth.rejection.failureCode)
        assertEquals(CommandRejectionCode.LINK_FORBIDDEN_TARGET, fourth.rejection.commandRejectionCode)
    }

    @Test
    fun invalidOrUnsafeRedirectLocationsAreRejected() {
        val link = parseLink("https://media.example.com/a/start")
        val chain = (guard.start(link) as RedirectStartResult.Started).chain
        val badLocations = listOf(
            "",
            "http://media.example.com/a",
            "javascript:alert(1)",
            "data:text/html,hello",
            "//user@media.example.com/a",
            "https://media.example.com\\@127.0.0.1/",
            "https://media.example.com/%0d%0aSet-Cookie:x",
            "https://media.example.com/space here",
            "https:///no-host",
            "https://media.example.com:8443/a"
        )
        for (location in badLocations) {
            val result = guard.follow(chain, location)
            assertTrue("expected rejected location: $location", result is RedirectFollowResult.Rejected)
            assertEquals(LinkRejectionReason.REDIRECT_INVALID, (result as RedirectFollowResult.Rejected).rejection.reason)
            assertEquals(LinkFailureCode.INVALID_URL, result.rejection.failureCode)
        }
        assertTrue(guard.follow(chain, null) is RedirectFollowResult.Rejected)
    }

    @Test
    fun relativeLocationFormsResolveSafely() {
        val link = parseLink("https://media.example.com/a/b/start?old=1")
        val chain = (guard.start(link) as RedirectStartResult.Started).chain
        assertEquals(
            "https://media.example.com/a/b/next?old=1",
            (guard.follow(chain, "next?old=1") as RedirectFollowResult.Followed).chain.current.link.canonicalUrl()
        )
        assertEquals(
            "https://media.example.com/a/b/start?new=2",
            (guard.follow(chain, "?new=2") as RedirectFollowResult.Followed).chain.current.link.canonicalUrl()
        )
        assertEquals(
            "https://media.example.com/a/b/start?old=1",
            (guard.follow(chain, "#frag") as RedirectFollowResult.Followed).chain.current.link.canonicalUrl()
        )
        assertEquals(
            "https://cdn.example.com/proto",
            (guard.follow(chain, "//cdn.example.com/proto") as RedirectFollowResult.Followed).chain.current.link.canonicalUrl()
        )
        val badProto = guard.follow(chain, "//127.0.0.1/x") as RedirectFollowResult.Rejected
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, badProto.rejection.reason)
    }

    @Test
    fun preResolvedTargetMustMatchLinkHost() {
        val link = parseLink("https://media.example.com/a")
        val wrong = (DnsLinkResolver().resolve(parseLink("https://cdn.example.com/a"), resolver) as DnsResolutionResult.Success).target
        val result = guard.start(link, wrong)
        assertTrue(result is RedirectStartResult.Rejected)
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, (result as RedirectStartResult.Rejected).rejection.reason)
    }

    @Test
    fun hlsChildResourcesUseSameUrlDnsAndCrossOriginPolicy() {
        val playlist = parseLink("https://media.example.com/hls/master.m3u8")
        val hop = (guard.start(playlist) as RedirectStartResult.Started).chain.current
        val policy = HlsResourcePolicy(resolver, config)

        val segment = policy.validate(HlsResourceKind.SEGMENT, "seg-1.ts", hop) as HlsResourceResult.Approved
        assertEquals("https://media.example.com/hls/seg-1.ts", segment.resource.link.canonicalUrl())
        assertEquals("media.example.com", segment.resource.originalTlsName)
        assertTrue(segment.resource.sameOriginAsSource)
        assertFalse(segment.resource.toString().contains("seg-1"))

        val key = policy.validate(HlsResourceKind.KEY, "https://cdn.example.com/key.bin", hop) as HlsResourceResult.Approved
        assertEquals("cdn.example.com", key.resource.originalTlsName)
        assertFalse(key.resource.sameOriginAsSource)
        assertTrue(
            key.resource.createRequest(
                desiredHeaders = mapOf("Authorization" to "Bearer synthetic"),
                maxResponseBytes = 1024,
                timeoutMs = 1000
            ) is RequestCreationResult.Rejected
        )
        assertTrue(
            key.resource.createRequest(
                desiredHeaders = mapOf("Range" to "bytes=0-15"),
                maxResponseBytes = 16,
                timeoutMs = 1000
            ) is RequestCreationResult.Approved
        )

        val subtitle = policy.validate(
            HlsResourceKind.SUBTITLE,
            "https://media.example.com/hls/sub.vtt",
            hop
        ) as HlsResourceResult.Approved
        assertEquals("media.example.com", subtitle.resource.originalTlsName)

        val nestedPlaylist = policy.validate(
            HlsResourceKind.PLAYLIST,
            "level-1/index.m3u8",
            hop
        ) as HlsResourceResult.Approved
        assertEquals("https://media.example.com/hls/level-1/index.m3u8", nestedPlaylist.resource.link.canonicalUrl())
    }

    @Test
    fun hlsPrivateNonHttpsAndInvalidResourcesAreRejected() {
        val playlist = parseLink("https://media.example.com/hls/master.m3u8")
        val hop = (guard.start(playlist) as RedirectStartResult.Started).chain.current
        val policy = HlsResourcePolicy(resolver, config)
        val privateResult = policy.validate(
            HlsResourceKind.SEGMENT,
            "https://private.example.com/seg.ts",
            hop
        ) as HlsResourceResult.Rejected
        assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, privateResult.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, privateResult.rejection.failureCode)

        for (kind in HlsResourceKind.entries) {
            val nonHttps = policy.validate(kind, "http://media.example.com/seg", hop)
            assertTrue(nonHttps is HlsResourceResult.Rejected)
            assertEquals(LinkRejectionReason.REDIRECT_INVALID, (nonHttps as HlsResourceResult.Rejected).rejection.reason)
        }
        val malformed = policy.validate(HlsResourceKind.KEY, "", hop)
        assertTrue(malformed is HlsResourceResult.Rejected)
        assertEquals(LinkRejectionReason.REDIRECT_INVALID, (malformed as HlsResourceResult.Rejected).rejection.reason)
    }
}
