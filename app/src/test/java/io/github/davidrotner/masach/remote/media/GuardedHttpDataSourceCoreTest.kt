package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.HlsResourceKind
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.RedirectLocationResolver
import io.github.davidrotner.masach.remote.links.ResolverFailure
import io.github.davidrotner.masach.remote.links.ResolverOutcome
import io.github.davidrotner.masach.remote.links.TransportFailure
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream

class GuardedHttpDataSourceCoreTest {
    private val resolver = MediaFakeResolver(
        mapOf(
            "media.example.com" to mediaPublicAnswers("93.184.216.34", "2606:4700:4700::1111"),
            "cdn.example.com" to mediaPublicAnswers("151.101.1.140"),
            "keys.example.com" to mediaPublicAnswers("151.101.1.141"),
            "private.example.com" to mediaPublicAnswers("10.0.0.5"),
            "mixed.example.com" to ResolverOutcome.Answers(
                listOf(
                    io.github.davidrotner.masach.remote.links.IpAddress.parseStrict("93.184.216.34")!!,
                    io.github.davidrotner.masach.remote.links.IpAddress.parseStrict("192.168.1.2")!!
                )
            )
        )
    )

    @Test
    fun rangeStreamingSendsOnlyRangeAndCapsReads() {
        val transport = FakeGuardedStreamingTransport()
        val url = "https://media.example.com/range.mp4"
        val payload = ByteArray(200) { index -> (index % 251).toByte() }
        transport.on(url) { request ->
            assertEquals("bytes=100-299", request.headers.valueOf("range"))
            streamResult(
                statusCode = 206,
                contentType = "video/mp4",
                contentRange = "bytes 100-299/1000",
                contentLength = 200,
                body = payload
            )
        }
        val opener = GuardedStreamOpener(resolver, transport)
        val opened = opener.open(url, position = 100L, length = 200L, resourceKind = HlsResourceKind.SEGMENT)
        assertEquals("https://media.example.com/range.mp4", opened.finalLink.canonicalUrl())
        assertEquals(206, opened.statusCode)
        assertEquals("video/mp4", opened.contentType)
        assertEquals(200L, opened.contentLength)
        assertArrayEquals(payload, readAll(opened))
        assertEquals(-1, opened.read(ByteArray(1), 0, 1))
        opened.close()

        val request = transport.requests.single()
        assertEquals(setOf("range"), request.headers.names())
        assertEquals("media.example.com", request.originalTlsName)
        assertEquals(
            listOf("93.184.216.34", "2606:4700:4700::1111"),
            request.pinnedAddresses.map { it.canonicalText }
        )
        assertEquals(null, request.headers.valueOf("authorization"))
        assertEquals(null, request.headers.valueOf("cookie"))
        assertEquals(listOf("media.example.com"), resolver.calls)
    }

    @Test
    fun streamCapsBodyToRequestedLengthEvenIfResponseHasExtraBytes() {
        val transport = FakeGuardedStreamingTransport()
        val url = "https://media.example.com/cap.mp4"
        val body = ByteArray(100) { it.toByte() }
        transport.on(url) {
            streamResult(
                statusCode = 206,
                contentType = "video/mp4",
                contentRange = "bytes 0-49/100",
                contentLength = 50,
                body = body
            )
        }
        val opened = GuardedStreamOpener(resolver, transport).open(url, position = 0L, length = 50L)
        assertArrayEquals(body.copyOf(50), readAll(opened))
        opened.close()
    }

    @Test
    fun ignoredOrMismatchedRangeAndBadStatusFailClosed() {
        val url = "https://media.example.com/ignored.mp4"
        val cases = listOf<Pair<(FakeGuardedStreamingTransport) -> Unit, LinkRejectionReason>>(
            Pair(
                { transport ->
                    transport.on(url) {
                        streamResult(200, contentType = "video/mp4", contentLength = 100, body = ByteArray(100))
                    }
                },
                LinkRejectionReason.UNSUPPORTED
            ),
            Pair(
                { transport ->
                    transport.on(url) {
                        streamResult(
                            206,
                            contentType = "video/mp4",
                            contentRange = "bytes 90-99/100",
                            contentLength = 10,
                            body = ByteArray(10)
                        )
                    }
                },
                LinkRejectionReason.UNSUPPORTED
            ),
            Pair(
                { transport ->
                    transport.on(url) {
                        streamResult(
                            206,
                            contentType = "video/mp4",
                            contentRange = "bytes nope",
                            contentLength = 10,
                            body = ByteArray(10)
                        )
                    }
                },
                LinkRejectionReason.UNSUPPORTED
            ),
            Pair(
                { transport ->
                    transport.on(url) {
                        streamResult(403, contentType = "text/plain", body = "forbidden".toByteArray())
                    }
                },
                LinkRejectionReason.UNSUPPORTED
            )
        )
        for ((configure, expectedReason) in cases) {
            val transport = FakeGuardedStreamingTransport()
            configure(transport)
            try {
                GuardedStreamOpener(resolver, transport).open(
                    "https://media.example.com/ignored.mp4",
                    position = 50L,
                    length = 10L
                )
                fail("expected guarded rejection for $expectedReason")
            } catch (failure: GuardedMediaStreamException) {
                assertEquals(expectedReason, failure.rejection.reason)
                assertEquals(LinkFailureCode.INVALID_URL, failure.rejection.failureCode)
                assertFalse(failure.message.orEmpty().contains("ignored.mp4"))
            }
        }
    }

    @Test
    fun crossOriginRedirectRevalidatesDnsAndPinsNewTlsName() {
        val transport = FakeGuardedStreamingTransport()
        val start = "https://media.example.com/start"
        val final = "https://cdn.example.com/final.mp4"
        transport.on(start) {
            streamResult(302, locationHeader = final)
        }
        transport.on(final) { request ->
            assertEquals("bytes=0-3", request.headers.valueOf("range"))
            streamResult(
                206,
                contentType = "video/mp4",
                contentRange = "bytes 0-3/4",
                contentLength = 4,
                body = "abcd".toByteArray()
            )
        }
        val opened = GuardedStreamOpener(resolver, transport).open(start, position = 0L, length = 4L)
        assertEquals("https://cdn.example.com/final.mp4", opened.finalLink.canonicalUrl())
        assertEquals("abcd", String(readAll(opened), Charsets.US_ASCII))
        opened.close()
        assertEquals(2, transport.requests.size)
        assertEquals("media.example.com", transport.requests[0].originalTlsName)
        assertEquals("cdn.example.com", transport.requests[1].originalTlsName)
        assertEquals(listOf("151.101.1.140"), transport.requests[1].pinnedAddresses.map { it.canonicalText })
        assertEquals(listOf("media.example.com", "cdn.example.com"), resolver.calls)
    }

    @Test
    fun redirectToPrivateOrInsecureOrTooManyFailsClosed() {
        val privateTransport = FakeGuardedStreamingTransport()
        privateTransport.on("https://media.example.com/private-redirect") {
            streamResult(302, locationHeader = "https://private.example.com/v.mp4")
        }
        try {
            GuardedStreamOpener(resolver, privateTransport).open("https://media.example.com/private-redirect")
            fail("expected private redirect rejection")
        } catch (failure: GuardedMediaStreamException) {
            assertEquals(LinkFailureCode.FORBIDDEN_TARGET, failure.rejection.failureCode)
            assertEquals(
                io.github.davidrotner.masach.remote.links.CommandRejectionCode.LINK_FORBIDDEN_TARGET,
                failure.rejection.commandRejectionCode
            )
        }
        assertEquals(1, privateTransport.requests.size)
        assertEquals(listOf("media.example.com", "private.example.com"), resolver.calls)

        val insecureTransport = FakeGuardedStreamingTransport()
        insecureTransport.on("https://media.example.com/http-redirect") {
            streamResult(302, locationHeader = "http://media.example.com/v.mp4")
        }
        try {
            GuardedStreamOpener(resolver, insecureTransport).open("https://media.example.com/http-redirect")
            fail("expected insecure redirect rejection")
        } catch (failure: GuardedMediaStreamException) {
            assertEquals(LinkRejectionReason.REDIRECT_INVALID, failure.rejection.reason)
            assertEquals(LinkFailureCode.INVALID_URL, failure.rejection.failureCode)
        }

        val chainResolver = MediaFakeResolver(
            mapOf("media.example.com" to mediaPublicAnswers("93.184.216.34"))
        )
        val chainTransport = FakeGuardedStreamingTransport()
        for (index in 0..3) {
            val current = "https://media.example.com/$index"
            chainTransport.on(current) {
                streamResult(302, locationHeader = "https://media.example.com/${index + 1}")
            }
        }
        try {
            GuardedStreamOpener(chainResolver, chainTransport).open("https://media.example.com/0")
            fail("expected redirect limit rejection")
        } catch (failure: GuardedMediaStreamException) {
            assertEquals(LinkRejectionReason.REDIRECT_TOO_MANY, failure.rejection.reason)
            assertEquals(LinkFailureCode.FORBIDDEN_TARGET, failure.rejection.failureCode)
        }
        assertEquals(4, chainTransport.requests.size)
    }

    @Test
    fun hlsPlaylistSegmentKeyAndSubtitleAllUseSameGuardedPolicy() {
        val transport = FakeGuardedStreamingTransport()
        val mediaMaster = "https://media.example.com/live/master.m3u8"
        val cdnMaster = "https://cdn.example.com/live/master.m3u8"
        val segment = "https://cdn.example.com/live/seg-1.ts"
        val key = "https://keys.example.com/aes.key"
        val subtitle = "https://media.example.com/live/subs.vtt"
        transport.on(mediaMaster) { streamResult(302, locationHeader = cdnMaster) }
        transport.on(cdnMaster) {
            streamResult(
                200,
                contentType = "application/vnd.apple.mpegurl",
                contentLength = 20,
                body = "#EXTM3U\n#EXT-X-ENDLIST\n".toByteArray()
            )
        }
        transport.on(segment) {
            streamResult(200, contentType = "video/mp2t", contentLength = 4, body = ByteArray(4))
        }
        val keyBytes = ByteArray(16) { (it + 1).toByte() }
        transport.on(key) { request ->
            assertEquals("bytes=0-15", request.headers.valueOf("range"))
            streamResult(
                206,
                contentType = "application/octet-stream",
                contentRange = "bytes 0-15/16",
                contentLength = 16,
                body = keyBytes
            )
        }
        transport.on(subtitle) {
            streamResult(200, contentType = "text/vtt", contentLength = 6, body = "WEBVTT".toByteArray())
        }

        val opener = GuardedStreamOpener(resolver, transport)
        val playlist = opener.open(mediaMaster, resourceKind = HlsResourceKind.PLAYLIST)
        assertEquals(cdnMaster, playlist.finalLink.canonicalUrl())
        playlist.close()
        // Media3 resolves relative playlist references against DataSource.getUri().
        val resolvedChild = RedirectLocationResolver().resolve(playlist.finalLink, "seg-1.ts")
        val childLink = (resolvedChild as io.github.davidrotner.masach.remote.links.LocationResolutionResult.Resolved).link
        assertEquals(segment, childLink.canonicalUrl())

        val segmentStream = opener.open(segment, resourceKind = HlsResourceKind.SEGMENT)
        assertEquals(4, readAll(segmentStream).size)
        segmentStream.close()

        val keyStream = opener.open(key, position = 0L, length = 16L, resourceKind = HlsResourceKind.KEY)
        assertArrayEquals(keyBytes, readAll(keyStream))
        keyStream.close()

        val subtitleStream = opener.open(subtitle, resourceKind = HlsResourceKind.SUBTITLE)
        assertEquals("WEBVTT", String(readAll(subtitleStream), Charsets.US_ASCII))
        subtitleStream.close()

        assertEquals(
            listOf("media.example.com", "cdn.example.com", "cdn.example.com", "keys.example.com", "media.example.com"),
            resolver.calls
        )
        val keyRequest = transport.requests.first { it.link.canonicalUrl() == key }
        assertEquals("keys.example.com", keyRequest.originalTlsName)
        assertEquals(listOf("151.101.1.141"), keyRequest.pinnedAddresses.map { it.canonicalText })
        assertEquals(setOf("range"), keyRequest.headers.names())
        for (request in transport.requests) {
            assertEquals(null, request.headers.valueOf("authorization"))
            assertEquals(null, request.headers.valueOf("cookie"))
            assertTrue(request.headers.names().all { it == "range" || it == "accept" || it == "if-range" })
        }

        // A key redirect is still subject to public-target revalidation.
        val keyRedirectTransport = FakeGuardedStreamingTransport()
        keyRedirectTransport.on(key) {
            streamResult(302, locationHeader = "https://private.example.com/key")
        }
        val keyRedirectResolver = MediaFakeResolver(
            mapOf(
                "keys.example.com" to mediaPublicAnswers("151.101.1.141"),
                "private.example.com" to mediaPublicAnswers("10.0.0.5")
            )
        )
        try {
            GuardedStreamOpener(keyRedirectResolver, keyRedirectTransport)
                .open(key, position = 0L, length = 16L, resourceKind = HlsResourceKind.KEY)
            fail("expected key redirect to private target to fail")
        } catch (failure: GuardedMediaStreamException) {
            assertEquals(LinkFailureCode.FORBIDDEN_TARGET, failure.rejection.failureCode)
        }
        assertEquals(1, keyRedirectTransport.requests.size)
        assertEquals(listOf("keys.example.com", "private.example.com"), keyRedirectResolver.calls)
    }

    @Test
    fun mixedDnsAndInvalidUrlsFailClosedBeforeTransportAndLeakNothing() {
        val transport = FakeGuardedStreamingTransport()
        val emptyResolverCallsBefore = resolver.calls.size
        val opener = GuardedStreamOpener(resolver, transport)

        val mixed = expectFailure { opener.open("https://mixed.example.com/v.mp4") }
        assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, mixed.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, mixed.rejection.failureCode)
        assertTrue(transport.requests.isEmpty())

        val forbidden = expectFailure { opener.open("https://127.0.0.1/v.mp4") }
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, forbidden.rejection.reason)
        val insecure = expectFailure { opener.open("http://media.example.com/v.mp4") }
        assertEquals(LinkRejectionReason.INVALID_URL, insecure.rejection.reason)
        val userInfo = expectFailure { opener.open("https://user:pass@media.example.com/v.mp4") }
        assertEquals(LinkRejectionReason.INVALID_URL, userInfo.rejection.reason)
        val malformed = expectFailure { opener.open("not a url") }
        assertEquals(LinkRejectionReason.INVALID_URL, malformed.rejection.reason)
        assertTrue(resolver.calls.size == emptyResolverCallsBefore + 1) // only mixed.example.com resolved

        val failedTransport = FakeGuardedStreamingTransport()
        val secretUrl = "https://media.example.com/path/synthetic-secret-token?token=synthetic-secret-token"
        failedTransport.on(secretUrl) {
            GuardedStreamResult.Failure(TransportFailure.NETWORK_UNAVAILABLE)
        }
        val network = expectFailure { GuardedStreamOpener(resolver, failedTransport).open(secretUrl) }
        assertEquals(LinkFailureCode.NETWORK_UNAVAILABLE, network.rejection.failureCode)
        assertFalse(network.message.orEmpty().contains("synthetic-secret-token"))
        assertFalse(network.rejection.toString().contains("synthetic-secret-token"))
        assertFalse(network.toString().contains("synthetic-secret-token"))
    }

    private fun expectFailure(block: () -> Unit): GuardedMediaStreamException {
        try {
            block()
        } catch (failure: GuardedMediaStreamException) {
            return failure
        }
        throw AssertionError("expected GuardedMediaStreamException")
    }

    private fun readAll(stream: GuardedOpenedStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(7)
        while (true) {
            val count = stream.read(buffer, 0, buffer.size)
            if (count < 0) break
            if (count > 0) out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}
