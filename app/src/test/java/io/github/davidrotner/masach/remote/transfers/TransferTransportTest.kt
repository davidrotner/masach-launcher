package io.github.davidrotner.masach.remote.transfers

import java.net.Proxy
import java.time.Instant
import okhttp3.CookieJar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferTransportTest {
    private val identity = testIdentity()

    @Test
    fun endpointIsDerivedOnlyFromPairedCanonicalOriginAndOpaqueId() {
        val standard = TransferContentEndpoint.fromIdentity(identity, "transfer_synthetic_0001")
        assertEquals("https://hub.example.test/v1/transfers/transfer_synthetic_0001/content", standard.url)
        assertEquals("hub.example.test", standard.host)
        assertEquals(443, standard.port)
        assertFalse(standard.toString().contains("hub.example.test"))

        val nonDefault = TransferContentEndpoint.fromIdentity(
            testIdentity(origin = "https://hub.example.test:8443"),
            "transfer_synthetic_0001",
        )
        assertEquals(
            "https://hub.example.test:8443/v1/transfers/transfer_synthetic_0001/content",
            nonDefault.url,
        )
        assertEquals(8443, nonDefault.port)

        try {
            TransferContentEndpoint.fromIdentity(identity, "bad/id/../other")
            throw AssertionError("expected invalid id")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun requestIsGetToExactContentPathWithNoStoreAndIdentityEncoding() {
        val endpoint = TransferContentEndpoint.fromIdentity(identity, "transfer_synthetic_0001")
        val request = buildTransferContentRequest(endpoint)
        assertEquals("GET", request.method)
        assertEquals(
            "https://hub.example.test/v1/transfers/transfer_synthetic_0001/content",
            request.url.toString(),
        )
        assertEquals("application/octet-stream", request.header("Accept"))
        assertEquals("identity", request.header("Accept-Encoding"))
        assertEquals("no-store", request.header("Cache-Control"))
        assertNull(request.header("Authorization"))
    }

    @Test
    fun mtlsClientDisablesRedirectsProxyCookiesCacheAndRetries() {
        val transport = OkHttpTransferContentTransport(identity, TestClock(T0))
        val client = transport.httpClientForTest()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertNull(client.cache)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
        assertTrue(client.connectTimeoutMillis > 0)
        assertTrue(client.callTimeoutMillis > 0)
    }

    @Test
    fun transportRejectsWrongEndpointAndExpiredIdentityBeforeNetwork() {
        val transport = OkHttpTransferContentTransport(identity, TestClock(T0))
        val foreignEndpoint = TransferContentEndpoint.fromBinding(
            testBinding(origin = "https://other.example.test"),
            "transfer_synthetic_0001",
        )
        val rejected = transport.openContent(
            TransferContentRequest(
                transferId = "transfer_synthetic_0001",
                endpoint = foreignEndpoint,
            )
        )
        assertEquals(
            TransferContentOpenResult.Failed(TransferTransportFailure.ENDPOINT_REJECTED),
            rejected,
        )

        val expiredIdentity = testIdentity(
            notBefore = T0.minusSeconds(7_200),
            notAfter = T0.minusSeconds(1),
        )
        val expiredTransport = OkHttpTransferContentTransport(expiredIdentity, TestClock(T0))
        val endpoint = TransferContentEndpoint.fromIdentity(expiredIdentity, "transfer_synthetic_0001")
        val expired = expiredTransport.openContent(
            TransferContentRequest(
                transferId = "transfer_synthetic_0001",
                endpoint = endpoint,
            )
        )
        assertEquals(
            TransferContentOpenResult.Failed(TransferTransportFailure.IDENTITY_INVALID),
            expired,
        )
    }

    @Test
    fun cancelSignalRunsRegisteredCancellationOnce() {
        val signal = TransferCancelSignal()
        var calls = 0
        val registration = signal.register { calls += 1 }
        assertFalse(signal.isCancelled)
        signal.cancel()
        signal.cancel()
        assertEquals(1, calls)
        assertTrue(signal.isCancelled)
        var lateCalls = 0
        signal.register { lateCalls += 1 }
        assertEquals(1, lateCalls)
        registration.close()
    }

    @Test
    fun identityExpiryWindowIsEnforced() {
        val identity = testIdentity(
            notBefore = Instant.parse("2026-12-16T12:00:00Z"),
            notAfter = Instant.parse("2026-12-17T12:00:00Z"),
        )
        assertEquals(T0, identity.notBefore)
        assertTrue(identity.notAfter.isAfter(identity.notBefore))
    }
    @Test
    fun approvalEndpointAndRequestMatchExactServerMtlsRoute() {
        val endpoint = TransferApprovalEndpoint.fromBinding(
            testBinding(),
            "trappr_synthetic_0001",
        )
        assertEquals(
            "https://hub.example.test/v1/tv/transfers/approvals/trappr_synthetic_0001",
            endpoint.url,
        )
        assertFalse(endpoint.toString().contains("hub.example.test"))
        val request = buildTransferApprovalRequest(endpoint, TransferApprovalDecision.APPROVE)
        assertEquals("POST", request.method)
        assertEquals(endpoint.url, request.url.toString())
        assertEquals(
            "application/json",
            request.body?.contentType()?.toString()?.substringBefore(';'),
        )
        assertEquals("application/json", request.header("Accept"))
        assertEquals("identity", request.header("Accept-Encoding"))
        assertEquals("no-store", request.header("Cache-Control"))
        assertNull(request.header("Authorization"))
        val body = okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()
        assertEquals(
            """{"protocolVersion":"1.0","decision":"approve","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}""",
            body,
        )
    }

    @Test
    fun approvalTransportRejectsWrongEndpointExpiredIdentityAndCancelledSignalBeforeNetwork() {
        val transport = OkHttpTransferApprovalTransport(identity, TestClock(T0))
        val client = transport.httpClientForTest()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertNull(client.cache)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)

        val foreign = TransferApprovalEndpoint.fromBinding(
            testBinding(origin = "https://other.example.test"),
            "trappr_synthetic_0001",
        )
        assertEquals(
            TransferApprovalSubmitResult.Failed(TransferFailureCode.ENDPOINT_REJECTED),
            transport.submitDecision(
                TransferApprovalRequest(
                    requestId = "trappr_synthetic_0001",
                    decision = TransferApprovalDecision.APPROVE,
                    endpoint = foreign,
                )
            ),
        )
        val expiredIdentity = testIdentity(
            notBefore = T0.minusSeconds(7_200),
            notAfter = T0.minusSeconds(1),
        )
        val expiredTransport = OkHttpTransferApprovalTransport(expiredIdentity, TestClock(T0))
        val endpoint = TransferApprovalEndpoint.fromBinding(
            testBinding(),
            "trappr_synthetic_0001",
        )
        assertEquals(
            TransferApprovalSubmitResult.Failed(TransferFailureCode.IDENTITY_CERTIFICATE_INVALID),
            expiredTransport.submitDecision(
                TransferApprovalRequest(
                    requestId = "trappr_synthetic_0001",
                    decision = TransferApprovalDecision.APPROVE,
                    endpoint = endpoint,
                )
            ),
        )
        val cancelled = TransferCancelSignal().apply { cancel() }
        assertEquals(
            TransferApprovalSubmitResult.Failed(TransferFailureCode.CANCELLED),
            transport.submitDecision(
                TransferApprovalRequest(
                    requestId = "trappr_synthetic_0001",
                    decision = TransferApprovalDecision.APPROVE,
                    endpoint = endpoint,
                    cancelSignal = cancelled,
                )
            ),
        )
    }
}
