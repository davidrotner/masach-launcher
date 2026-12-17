package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.GuardedTransportResult
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.TransportFailure
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import javax.net.ssl.SSLPeerUnverifiedException

class PinnedOkHttpTest {
    private val resolver = MediaFakeResolver(
        mapOf(
            "media.example.com" to mediaPublicAnswers("93.184.216.34", "2606:4700:4700::1111"),
            "other.example.com" to mediaPublicAnswers("151.101.1.140")
        )
    )

    @Test
    fun clientsDisableProxyRedirectsCookiesRetriesAndReuse() {
        val request = mediaRequest(
            "https://media.example.com/synthetic/video.mp4?token=synthetic-not-real",
            resolver,
            method = PinHttpMethod.GET,
            headers = mapOf("Range" to "bytes=0-99"),
            maxResponseBytes = 100,
            timeoutMs = 1_500L
        )
        val bounded = PinnedOkHttpClients.bounded(request)
        assertFalse(bounded.followRedirects)
        assertFalse(bounded.followSslRedirects)
        assertFalse(bounded.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, bounded.proxy)
        assertEquals(CookieJar.NO_COOKIES, bounded.cookieJar)
        assertEquals(1_500, bounded.callTimeoutMillis)

        val streaming = PinnedOkHttpClients.streaming(request)
        assertFalse(streaming.followRedirects)
        assertFalse(streaming.followSslRedirects)
        assertFalse(streaming.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, streaming.proxy)
        assertEquals(0, streaming.callTimeoutMillis)

        val otherRequest = mediaRequest(
            "https://other.example.com/other.mp4",
            resolver,
            maxResponseBytes = 1
        )
        val other = PinnedOkHttpClients.bounded(otherRequest)
        assertNotSame(bounded.connectionPool, other.connectionPool)
        assertNotSame(bounded.dns, other.dns)
    }

    @Test
    fun pinnedDnsReturnsOnlyValidatedAnswersAndRejectsOtherHosts() {
        val request = mediaRequest(
            "https://media.example.com/synthetic/video.mp4",
            resolver,
            maxResponseBytes = 32
        )
        val client = PinnedOkHttpClients.bounded(request)
        val answers = client.dns.lookup("media.example.com")
        assertEquals(2, answers.size)
        assertArrayEquals(InetAddress.getByName("93.184.216.34").address, answers[0].address)
        assertArrayEquals(InetAddress.getByName("2606:4700:4700::1111").address, answers[1].address)
        try {
            client.dns.lookup("other.example.com")
            fail("expected pinned host mismatch")
        } catch (_: PinMismatchException) {
            // expected fail-closed pin mismatch
        }
        try {
            client.dns.lookup("MEDIA.EXAMPLE.COM")
            fail("expected exact pinned host check")
        } catch (_: PinMismatchException) {
            // expected
        }
    }

    @Test
    fun boundedTransportUsesPinnedClientWithoutFollowingRedirectsAndCapsBody() {
        val captured = ArrayList<Request>()
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                captured += request
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://private.example.com/secret-target")
                    .header("Content-Type", "video/mp4")
                    .body("0123456789".toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()
        val transport = OkHttpGuardedLinkTransport(
            clockNanos = { 0L },
            clientFactory = { fakeClient }
        )
        val request = mediaRequest(
            "https://media.example.com/synthetic/video.mp4?token=synthetic-not-real",
            resolver,
            method = PinHttpMethod.GET,
            headers = mapOf("Range" to "bytes=0-3"),
            maxResponseBytes = 4,
            timeoutMs = 1_500L
        )
        val result = transport.execute(request) as GuardedTransportResult.Response
        assertEquals(302, result.value.statusCode)
        assertEquals("https://private.example.com/secret-target", result.value.locationHeader)
        assertEquals("video/mp4", result.value.contentType)
        assertEquals(4, result.value.bodySize)
        assertEquals(4, result.value.totalBytesRead)
        assertEquals("0123", String(result.value.bodyBytes(), Charsets.US_ASCII))
        assertFalse(result.value.toString().contains("synthetic-not-real"))

        val sent = captured.single()
        assertEquals("media.example.com", sent.url.host)
        assertEquals("https", sent.url.scheme)
        assertEquals("bytes=0-3", sent.header("Range"))
        assertEquals(null, sent.header("Authorization"))
        assertEquals(null, sent.header("Cookie"))
    }

    @Test
    fun boundedTransportHonorsHeadAndMapsTransportFailures() {
        val captured = ArrayList<Request>()
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                captured += request
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "video/mp4")
                    .body("ignored-body".toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()
        val transport = OkHttpGuardedLinkTransport(
            clockNanos = { 0L },
            clientFactory = { fakeClient }
        )
        val request = mediaRequest(
            "https://media.example.com/synthetic/video.mp4",
            resolver,
            method = PinHttpMethod.HEAD,
            maxResponseBytes = 0
        )
        val result = transport.execute(request) as GuardedTransportResult.Response
        assertEquals(200, result.value.statusCode)
        assertEquals(0, result.value.bodySize)
        assertEquals("HEAD", captured.single().method)

        assertEquals(TransportFailure.PIN_MISMATCH, mapTransportException(PinMismatchException()))
        assertEquals(TransportFailure.TIMEOUT, mapTransportException(InterruptedIOException("timeout")))
        assertEquals(TransportFailure.CANCELLED, mapTransportException(InterruptedIOException("canceled")))
        assertEquals(TransportFailure.TIMEOUT, mapTransportException(SocketTimeoutException()))
        assertEquals(TransportFailure.NETWORK_UNAVAILABLE, mapTransportException(ConnectException()))
        assertEquals(
            TransportFailure.TLS_VERIFICATION_FAILED,
            mapTransportException(SSLPeerUnverifiedException("synthetic"))
        )
    }

    @Test
    fun streamingTransportReturnsRedirectAndStreamsBodyWithoutFollowing() {
        val captured = ArrayList<Request>()
        val fakeClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val request = chain.request()
                captured += request
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://cdn.example.com/final")
                    .header("Content-Type", "video/mp4")
                    .body(byteArrayOf(1, 2, 3, 4).toResponseBody("video/mp4".toMediaType()))
                    .build()
            }
            .build()
        val transport = OkHttpGuardedStreamingTransport(clientFactory = { fakeClient })
        val request = mediaRequest(
            "https://media.example.com/synthetic/stream.mp4",
            resolver,
            headers = mapOf("Range" to "bytes=0-1"),
            maxResponseBytes = 2
        )
        val result = transport.execute(request) as GuardedStreamResult.Response
        val response = result.response
        assertEquals(302, response.statusCode)
        assertEquals("https://cdn.example.com/final", response.locationHeader)
        assertEquals("video/mp4", response.contentType)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), response.bodyStream.readBytes())
        response.close()

        val sent = captured.single()
        assertEquals("media.example.com", sent.url.host)
        assertEquals("bytes=0-1", sent.header("Range"))
        assertEquals(null, sent.header("Authorization"))
        assertEquals(null, sent.header("Cookie"))
    }
}
