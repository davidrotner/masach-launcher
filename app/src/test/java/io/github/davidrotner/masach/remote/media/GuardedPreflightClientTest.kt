package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.MediaEvidenceClassifier
import io.github.davidrotner.masach.remote.links.MediaEvidenceResult
import io.github.davidrotner.masach.remote.links.MediaFormat
import io.github.davidrotner.masach.remote.links.NoMediaEvidenceReason
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.TransportFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardedPreflightClientTest {
    private val resolver = MediaFakeResolver(
        mapOf(
            "media.example.com" to mediaPublicAnswers("93.184.216.34", "2606:4700:4700::1111"),
            "cdn.example.com" to mediaPublicAnswers("151.101.1.140"),
            "private.example.com" to mediaPublicAnswers("10.0.0.5")
        )
    )

    @Test
    fun validMp4UsesBoundedHeadThenRangeGetWithPinnedOriginalNames() {
        val transport = FakeGuardedLinkTransport()
        val url = "https://media.example.com/synthetic/video?token=synthetic-secret-parameter"
        transport.on(url) { request ->
            when (request.method) {
                PinHttpMethod.HEAD -> mediaTransportResponse(
                    statusCode = 405,
                    contentType = "video/mp4",
                    contentLength = 12,
                    elapsedMs = 20
                )
                PinHttpMethod.GET -> mediaTransportResponse(
                    statusCode = 206,
                    contentType = "video/mp4",
                    contentRange = "bytes 0-11/12",
                    contentLength = 12,
                    body = mp4MagicBody(),
                    elapsedMs = 60
                )
            }
        }
        val client = GuardedPreflightClient(resolver, transport, LinkPolicyConfig(), clockMs = { 0L })
        val result = client.probe(url) as GuardedPreflightResult.Observed
        val evidence = (result.classification as MediaEvidenceResult.Evidence).evidence
        assertEquals(MediaFormat.MP4, evidence.format)
        assertEquals("video/mp4", evidence.mimeType)
        assertEquals(2, result.routingTrace.observations.size)
        assertEquals(12, result.routingTrace.totalGetBytes)
        assertTrue(result.routingTrace.totalElapsedMs <= 2000L)
        assertEquals("HEAD", result.routingTrace.observations[0].method.name)
        assertEquals(0, result.routingTrace.observations[0].bodySize)
        assertEquals("GET", result.routingTrace.observations[1].method.name)
        assertEquals(206, result.routingTrace.observations[1].statusCode)

        assertEquals(2, transport.requests.size)
        val head = transport.requests[0]
        val get = transport.requests[1]
        assertEquals(PinHttpMethod.HEAD, head.method)
        assertEquals(0, head.maxResponseBytes)
        assertEquals(PinHttpMethod.GET, get.method)
        assertEquals(65536, get.maxResponseBytes)
        assertEquals("bytes=0-65535", get.headers.valueOf("range"))
        assertTrue(get.timeoutMs in 1L..2000L)
        for (request in transport.requests) {
            assertEquals("media.example.com", request.originalTlsName)
            assertEquals(
                listOf("93.184.216.34", "2606:4700:4700::1111"),
                request.pinnedAddresses.map { it.canonicalText }
            )
            assertEquals(null, request.headers.valueOf("authorization"))
            assertEquals(null, request.headers.valueOf("cookie"))
        }
        assertEquals(listOf("media.example.com"), resolver.calls)
        assertFalse(result.toString().contains("synthetic-secret-parameter"))
        assertFalse(result.toString().contains("synthetic-secret"))
    }

    @Test
    fun validHlsAndFakeVideoClassificationAreSeparated() {
        val hlsTransport = FakeGuardedLinkTransport()
        val hlsUrl = "https://media.example.com/live/master.m3u8"
        hlsTransport.on(hlsUrl) { request ->
            if (request.method == PinHttpMethod.HEAD) {
                mediaTransportResponse(405, contentType = "application/vnd.apple.mpegurl", elapsedMs = 10)
            } else {
                mediaTransportResponse(
                    200,
                    contentType = "application/vnd.apple.mpegurl",
                    contentLength = hlsBody().size.toLong(),
                    body = hlsBody(),
                    elapsedMs = 20
                )
            }
        }
        val hlsClient = GuardedPreflightClient(resolver, hlsTransport, clockMs = { 0L })
        val hls = hlsClient.probe(hlsUrl) as GuardedPreflightResult.Observed
        assertEquals(MediaFormat.HLS, (hls.classification as MediaEvidenceResult.Evidence).evidence.format)

        val fakeTransport = FakeGuardedLinkTransport()
        val fakeUrl = "https://media.example.com/page"
        fakeTransport.on(fakeUrl) { request ->
            if (request.method == PinHttpMethod.HEAD) {
                mediaTransportResponse(200, contentType = "video/mp4", elapsedMs = 10)
            } else {
                mediaTransportResponse(
                    200,
                    contentType = "video/mp4",
                    body = "<html>not a video</html>".toByteArray(),
                    elapsedMs = 10
                )
            }
        }
        val fake = GuardedPreflightClient(resolver, fakeTransport, clockMs = { 0L })
            .probe(fakeUrl) as GuardedPreflightResult.Observed
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH),
            fake.classification
        )
    }

    @Test
    fun redirectsAreRevalidatedResolvedPerHopAndPinnedToNewTlsName() {
        val transport = FakeGuardedLinkTransport()
        val start = "https://media.example.com/start"
        val final = "https://cdn.example.com/final.mp4"
        transport.on(start) {
            mediaTransportResponse(302, locationHeader = final, elapsedMs = 5)
        }
        transport.on(final) { request ->
            if (request.method == PinHttpMethod.HEAD) {
                mediaTransportResponse(405, contentType = "video/mp4", elapsedMs = 5)
            } else {
                mediaTransportResponse(
                    206,
                    contentType = "video/mp4",
                    contentRange = "bytes 0-11/12",
                    contentLength = 12,
                    body = mp4MagicBody(),
                    elapsedMs = 5
                )
            }
        }
        val result = GuardedPreflightClient(resolver, transport, clockMs = { 0L }).probe(start)
        assertTrue(result is GuardedPreflightResult.Observed)
        assertEquals(3, transport.requests.size)
        assertEquals("media.example.com", transport.requests[0].originalTlsName)
        assertEquals("cdn.example.com", transport.requests[1].originalTlsName)
        assertEquals("cdn.example.com", transport.requests[2].originalTlsName)
        assertEquals(listOf("151.101.1.140"), transport.requests[1].pinnedAddresses.map { it.canonicalText })
        assertEquals(listOf("151.101.1.140"), transport.requests[2].pinnedAddresses.map { it.canonicalText })
        assertEquals(listOf("media.example.com", "cdn.example.com"), resolver.calls)
    }

    @Test
    fun redirectToPrivateTargetAndTooManyRedirectsFailClosed() {
        val privateTransport = FakeGuardedLinkTransport()
        privateTransport.on("https://media.example.com/to-private") {
            mediaTransportResponse(302, locationHeader = "https://private.example.com/video.mp4")
        }
        val privateResult = GuardedPreflightClient(resolver, privateTransport, clockMs = { 0L })
            .probe("https://media.example.com/to-private") as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.REDIRECT_FORBIDDEN_TARGET, privateResult.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, privateResult.rejection.failureCode)
        assertEquals(listOf("media.example.com", "private.example.com"), resolver.calls)
        assertEquals(1, privateTransport.requests.size)

        val chainResolver = MediaFakeResolver(
            mapOf("media.example.com" to mediaPublicAnswers("93.184.216.34"))
        )
        val chainTransport = FakeGuardedLinkTransport()
        for (index in 0..3) {
            val current = "https://media.example.com/$index"
            val next = "https://media.example.com/${index + 1}"
            chainTransport.on(current) {
                mediaTransportResponse(302, locationHeader = next, elapsedMs = 1)
            }
        }
        val tooMany = GuardedPreflightClient(chainResolver, chainTransport, clockMs = { 0L })
            .probe("https://media.example.com/0") as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.REDIRECT_TOO_MANY, tooMany.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, tooMany.rejection.failureCode)
        assertEquals(4, chainTransport.requests.size)
        assertTrue(chainTransport.requests.all { it.method == PinHttpMethod.HEAD })
    }

    @Test
    fun preflightTimeoutIsBoundedAndRoutesToTimeoutClassification() {
        val transport = FakeGuardedLinkTransport()
        val url = "https://media.example.com/slow.mp4"
        transport.on(url) { request ->
            if (request.method == PinHttpMethod.HEAD) {
                mediaTransportResponse(405, contentType = "video/mp4", elapsedMs = 1_900)
            } else {
                mediaTransportResponse(
                    206,
                    contentType = "video/mp4",
                    contentRange = "bytes 0-11/12",
                    contentLength = 12,
                    body = mp4MagicBody(),
                    elapsedMs = 200
                )
            }
        }
        val result = GuardedPreflightClient(resolver, transport, clockMs = { 0L }).probe(url)
            as GuardedPreflightResult.TimedOut
        assertEquals(2, transport.requests.size)
        assertTrue(transport.requests[1].timeoutMs in 1L..100L)
        val classification = MediaEvidenceClassifier().classify(result.routingTrace)
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.TIMEOUT_EXCEEDED),
            classification
        )

        val timeoutTransport = FakeGuardedLinkTransport()
        timeoutTransport.on(url) {
            io.github.davidrotner.masach.remote.links.GuardedTransportResult.Failure(TransportFailure.TIMEOUT)
        }
        val failed = GuardedPreflightClient(resolver, timeoutTransport, clockMs = { 0L }).probe(url)
        assertTrue(failed is GuardedPreflightResult.TimedOut)
        assertEquals(1, timeoutTransport.requests.size)
    }

    @Test
    fun invalidForbiddenAndTransportFailuresRejectBeforeUnsafeRequests() {
        val transport = FakeGuardedLinkTransport()
        val client = GuardedPreflightClient(resolver, transport, clockMs = { 0L })
        val forbidden = client.probe("https://127.0.0.1/synthetic.mp4") as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, forbidden.rejection.reason)
        val invalid = client.probe("javascript:alert(1)") as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.INVALID_URL, invalid.rejection.reason)
        val insecure = client.probe("http://media.example.com/synthetic.mp4") as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.INVALID_URL, insecure.rejection.reason)
        assertTrue(transport.requests.isEmpty())
        assertTrue(resolver.calls.isEmpty())

        val tlsTransport = FakeGuardedLinkTransport()
        val url = "https://media.example.com/tls.mp4"
        tlsTransport.on(url) {
            io.github.davidrotner.masach.remote.links.GuardedTransportResult.Failure(
                TransportFailure.TLS_VERIFICATION_FAILED
            )
        }
        val rejected = GuardedPreflightClient(resolver, tlsTransport, clockMs = { 0L }).probe(url)
            as GuardedPreflightResult.Rejected
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, rejected.rejection.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, rejected.rejection.failureCode)
    }
}
