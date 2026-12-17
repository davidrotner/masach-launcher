package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRequest
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import okhttp3.CookieJar
import okhttp3.Dns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.Proxy
import javax.net.ssl.SSLContext

private class RecordingFallbackDns : Dns {
    val lookups = ArrayList<String>()
    private val syntheticAddress = InetAddress.getByAddress(
        byteArrayOf(198.toByte(), 51, 100.toByte(), 9),
    )

    override fun lookup(hostname: String): List<InetAddress> {
        lookups += hostname
        return listOf(syntheticAddress)
    }
}

class TrialLanRouteTest {
    private val host = "nuc.tailnet.test"
    private val lanIp = "192.168.1.50"

    @Test
    fun absentPropertiesKeepNormalDefaultWithoutDnsOverride() {
        assertNull(TrialLanRoute.fromOptionalProperties(null, null))

        val origin = ServerOrigin.parse("https://$host:8454")
        val pairingClient = TrialOkHttpRouting.pairingClient(origin, PairingConfig(), null, null)
        assertSame(Dns.SYSTEM, pairingClient.dns)
        assertStrictClient(pairingClient)

        val hubClient = TrialOkHttpRouting.mtlsClient(
            origin,
            SSLContext.getDefault(),
            1_000,
            2_000,
            null,
        )
        assertSame(Dns.SYSTEM, hubClient.dns)
        assertStrictClient(hubClient)
    }

    @Test
    fun buildConfigRouteIsOptInAndMatchesExactProperties() {
        val route = TrialLanRoute.fromBuildConfig()
        if (BuildConfig.MASACH_TRIAL_LAN_ROUTE_ENABLED) {
            assertNotNull(route)
            assertEquals(BuildConfig.MASACH_TRIAL_HOST, route!!.host)
            assertEquals(BuildConfig.MASACH_TRIAL_LAN_IP, route.lanIp)
            assertEquals(BuildConfig.MASACH_TRIAL_LAN_PORT, route.port)
            assertEquals("https://${route.host}:8454", route.originBaseUrl)
        } else {
            assertNull(route)
            assertEquals("", BuildConfig.MASACH_TRIAL_HOST)
            assertEquals("", BuildConfig.MASACH_TRIAL_LAN_IP)
        }
    }

    @Test
    fun exactHostAndFixedPortUseConfiguredSingleRfc1918AddressOnly() {
        val route = TrialLanRoute.fromOptionalProperties(host.uppercase(), lanIp)!!
        assertEquals(host, route.host)
        assertEquals(lanIp, route.lanIp)
        assertEquals(TRIAL_LAN_PORT, route.port)
        assertEquals("https://$host:8454", route.originBaseUrl)

        val origin = ServerOrigin.parse(route.originBaseUrl)
        assertEquals(host, origin.host)
        assertEquals(8454, origin.port)
        assertTrue(route.matches(origin))
        assertTrue(route.matches(host, 8454))
        assertFalse(route.matches(host, 8443))
        assertFalse(route.matches(host, 443))
        assertFalse(route.matches(host.uppercase(), 8454))

        val context = SSLContext.getDefault()
        val hubClient = TrialOkHttpRouting.mtlsClient(origin, context, 1_000, 2_000, route)
        assertTrue(hubClient.dns is TrialLanRouteDns)
        assertNotNull(hubClient.sslSocketFactory)
        assertNotNull(hubClient.hostnameVerifier)
        assertStrictClient(hubClient)

        val resolved = hubClient.dns.lookup(host)
        assertEquals(1, resolved.size)
        assertEquals(host, resolved[0].hostName)
        assertArrayEquals(
            byteArrayOf(192.toByte(), 168.toByte(), 1, 50),
            resolved[0].address,
        )

        // The pairing bootstrap/phone-enrollment client keeps the DNS hostname
        // in the URL while connecting to the configured LAN address.
        val pairingClient = TrialOkHttpRouting.pairingClient(origin, PairingConfig(), null, route)
        assertTrue(pairingClient.dns is TrialLanRouteDns)
        assertStrictClient(pairingClient)
        val pairingUrl = origin.url("/v1/pairings/challenges")
        assertEquals(host, pairingUrl.host)
        assertEquals(8454, pairingUrl.port)
        assertFalse(pairingUrl.toString().contains(lanIp))
    }

    @Test
    fun routeIsIsolatedToExactHostAndPortNoWildcardOrSuffix() {
        val route = TrialLanRoute.parse(host, "10.20.30.40")
        val nonMatchingOrigins = listOf(
            "https://other.tailnet.test:8454",
            "https://$host.evil.example:8454",
            "https://evil.$host:8454",
            "https://tailnet.test:8454",
            "https://$host:8443",
            "https://$host:443",
        )
        for (raw in nonMatchingOrigins) {
            val origin = ServerOrigin.parse(raw)
            assertFalse("route must not match $raw", route.matches(origin))
            val client = TrialOkHttpRouting.mtlsClient(
                origin,
                SSLContext.getDefault(),
                1_000,
                1_000,
                route,
            )
            assertSame("no DNS override for $raw", Dns.SYSTEM, client.dns)
            assertStrictClient(client)
        }

        val fallback = RecordingFallbackDns()
        val dns = TrialLanRouteDns(route, fallback)
        val exact = dns.lookup(host)
        assertEquals(1, exact.size)
        assertArrayEquals(byteArrayOf(10, 20, 30, 40), exact[0].address)
        assertTrue(fallback.lookups.isEmpty())

        val nonExact = listOf(
            "other.tailnet.test",
            "$host.evil.example",
            "evil.$host",
            "tailnet.test",
            host.uppercase(),
            "$host.",
        )
        for (lookupHost in nonExact) {
            val result = dns.lookup(lookupHost)
            assertEquals(1, result.size)
            assertFalse("fallback must not return configured LAN address for $lookupHost",
                result[0].address.contentEquals(byteArrayOf(10, 20, 30, 40)))
            assertEquals(lookupHost, fallback.lookups.last())
        }
    }

    @Test
    fun gradlePropertyPairMustBeCompleteAndMalformedInputsFailClosed() {
        val badPairs = listOf<Pair<String?, String?>>(
            host to null,
            null to lanIp,
            "" to lanIp,
            host to "",
            host to null,
        )
        for ((pairHost, pairIp) in badPairs) {
            try {
                TrialLanRoute.fromOptionalProperties(pairHost, pairIp)
                fail("expected incomplete property pair rejection")
            } catch (_: TrialLanRouteException) {
            }
        }

        val malformedHosts = listOf(
            "",
            "localhost",
            "nuc",
            "192.168.1.10",
            "1.2.3.4",
            "https://nuc.tailnet.test",
            "nuc.tailnet.test:8454",
            "nuc.tailnet.test/path",
            "nuc..tailnet.test",
            ".nuc.tailnet.test",
            "nuc.tailnet.test.",
            "-nuc.tailnet.test",
            "nuc-.tailnet.test",
            "nuc_tailnet.test",
            "*.nuc.tailnet.test",
            " nuc.tailnet.test",
            "nuc.tailnet.test ",
            "nuc.tailnet.test\n",
            "bücher.example",
            "example.123",
            "[::1]",
            "nuc.tailnet.test,other.tailnet.test",
            "a".repeat(64) + ".example",
            "a".repeat(60) + "." + "b".repeat(60) + "." + "c".repeat(60) + "." +
                "d".repeat(60) + "." + "e".repeat(20),
        )
        for (badHost in malformedHosts) {
            try {
                TrialLanRoute.parse(badHost, lanIp)
                fail("expected malformed host rejection: $badHost")
            } catch (_: TrialLanRouteException) {
            }
        }

        val malformedOrNonPrivateIps = listOf(
            "",
            "127.0.0.1",
            "169.254.1.1",
            "100.64.0.1",
            "172.15.255.255",
            "172.32.0.1",
            "192.167.255.255",
            "192.169.0.1",
            "10.0.0",
            "10.0.0.1/24",
            "10.0.0.1:8454",
            "010.0.0.1",
            "256.0.0.1",
            "0.0.0.0",
            "224.0.0.1",
            "::1",
            "fd00::1",
            "192.168.1.10,10.0.0.1",
            "192.168.1.10 ",
            "example.com",
        )
        for (badIp in malformedOrNonPrivateIps) {
            try {
                TrialLanRoute.parse(host, badIp)
                fail("expected malformed LAN IP rejection: $badIp")
            } catch (_: TrialLanRouteException) {
            }
        }

        val validRfc1918Boundaries = listOf(
            "10.0.0.1",
            "10.255.255.254",
            "172.16.0.1",
            "172.31.255.254",
            "192.168.0.1",
            "192.168.255.254",
        )
        for (ip in validRfc1918Boundaries) {
            assertEquals(ip, TrialLanRoute.parse(host, ip).lanIp)
        }
    }

    @Test
    fun transportsRejectMalformedRequestsBeforeAnyNetworkCall() {
        val origin = ServerOrigin.parse("https://$host:8454")
        val route = TrialLanRoute.parse(host, "10.0.0.5")
        val pairing = TrialPairingTransport(origin, PairingConfig(), null, route)
        for (request in listOf(
            PairingRequest("PUT", "/v1/pairings/challenges"),
            PairingRequest("GET", "/v1/../escape"),
            PairingRequest("GET", "https://evil.example/v1/pairings/challenges"),
            PairingRequest("GET", "/v1/pairings/challenges?x=1"),
            PairingRequest("GET", "/v1/pairings/challenges", headers = mapOf("Host" to "evil.example")),
            PairingRequest("GET", "/v1/pairings/challenges", headers = mapOf("origin" to "https://evil.example")),
        )) {
            try {
                pairing.execute(request)
                fail("expected malformed pairing request rejection")
            } catch (_: IllegalArgumentException) {
            }
        }
        try {
            pairing.execute(
                PairingRequest(
                    "GET",
                    "/v1/pairings/challenges",
                    requiresMtls = true,
                ),
            )
            fail("mTLS request without key manager must fail closed")
        } catch (error: PairingException) {
            assertEquals(PairingFailureReason.PAIRING_MISSING, error.reason)
        }

        val hub = AndroidTrialHubTransport(origin, SSLContext.getDefault(), 1_000, 1_000, route)
        for (request in listOf(
            TrialHttpRequest("DELETE", "/v1/tv/mirroring/sessions", null, null, 2048),
            TrialHttpRequest("GET", "/", null, null, 2048),
            TrialHttpRequest("GET", "/v1/../escape", null, null, 2048),
            TrialHttpRequest("GET", "/v1/tv/mirroring/sessions?x=1", null, null, 2048),
            TrialHttpRequest(
                "POST",
                "/v1/tv/mirroring/sessions/session_01/probe",
                ByteArray(MAX_TRIAL_SIGNALING_JSON_BYTES + 1),
                "application/json",
                2048,
            ),
        )) {
            try {
                hub.execute(request)
                fail("expected malformed hub request rejection before network")
            } catch (error: TrialTransportException) {
                assertNotNull(error.failure)
                assertTrue(
                    error.failure == TrialTransportFailure.UNAVAILABLE ||
                        error.failure == TrialTransportFailure.UNEXPECTED_RESPONSE,
                )
            }
        }
        assertTrue(hub.client.dns is TrialLanRouteDns)
        assertStrictClient(hub.client)
    }

    private fun assertStrictClient(client: okhttp3.OkHttpClient) {
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertSame(Proxy.NO_PROXY, client.proxy)
        assertNull(client.cache)
        assertSame(CookieJar.NO_COOKIES, client.cookieJar)
        assertFalse(client.retryOnConnectionFailure)
    }
}
