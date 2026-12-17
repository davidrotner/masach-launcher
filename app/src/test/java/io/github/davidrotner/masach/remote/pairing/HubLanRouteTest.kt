package io.github.davidrotner.masach.remote.pairing

import io.github.davidrotner.masach.BuildConfig
import okhttp3.Dns
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class HubLanRouteTest {
    @Test
    fun matchesExactHostAndPortOnly() {
        val route = HubLanRoute("nuc-1.tailnet-name.ts.net", "192.168.1.20", 8454)
        assertTrue(route.matches("nuc-1.tailnet-name.ts.net", 8454))
        assertTrue(route.matches("NUC-1.TAILNET-NAME.TS.NET.", 8454))
        assertFalse(route.matches("nuc-1.tailnet-name.ts.net", 443))
        assertFalse(route.matches("other.tailnet-name.ts.net", 8454))
        assertFalse(route.matches("nuc-1.tailnet-name.ts.net.example", 8454))
    }

    @Test
    fun dnsMapsOnlyExactHostAndFallsBackForOthers() {
        val fallbackHosts = mutableListOf<String>()
        val fallback = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                fallbackHosts.add(hostname)
                return listOf(InetAddress.getByAddress(hostname, byteArrayOf(192.toByte(), 0, 2, 1)))
            }
        }
        val route = HubLanRoute("nuc-1.tailnet-name.ts.net", "192.168.1.20", 8454)
        val dns = HubLanRouteDns(route, fallback)
        val mapped = dns.lookup("nuc-1.tailnet-name.ts.net")
        assertEquals(1, mapped.size)
        assertArrayEquals(byteArrayOf(192.toByte(), 168.toByte(), 1, 20), mapped[0].address)
        assertTrue(fallbackHosts.isEmpty())

        val other = dns.lookup("example.org")
        assertEquals(listOf("example.org"), fallbackHosts)
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 1), other[0].address)
    }

    @Test
    fun disabledOrMissingRouteUsesSystemFallback() {
        val dns = HubLanRouteDns(null, object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                listOf(InetAddress.getByAddress(hostname, byteArrayOf(127, 0, 0, 1)))
        })
        assertEquals("127.0.0.1", dns.lookup("nuc-1.tailnet-name.ts.net")[0].hostAddress)
    }

    @Test
    fun ipv4ValidationRejectsMalformedAndOutOfRange() {
        assertArrayEquals(byteArrayOf(10, 0, 0, 5), HubLanRoute.parseIpv4("10.0.0.5"))
        for (bad in listOf("10.0.0", "10.0.0.256", "10.0.0.-1", "10.0.0.5.6", "a.b.c.d", "")) {
            assertFalse(bad, runCatching { HubLanRoute.parseIpv4(bad) }.isSuccess)
        }
    }

    @Test
    fun buildConfigRouteMatchesCompiledProperties() {
        val route = HubLanRoute.fromBuildConfig()
        if (!BuildConfig.MASACH_HUB_LAN_ROUTE_ENABLED) {
            assertNull(route)
            return
        }
        assertNotNull(route)
        assertEquals(BuildConfig.MASACH_HUB_LAN_HOST, route!!.host)
        assertEquals(BuildConfig.MASACH_HUB_LAN_IP, route.lanIp)
        assertEquals(8454, route.port)
    }

    @org.junit.Test
    fun storedRouteIsValidatedBeforeUse() {
        assertEquals(HubLanRoute("hub.example.net", "192.168.1.20", 8454), HubLanRoute.validated("Hub.Example.Net.", "192.168.1.20"))
        assertEquals(null, HubLanRoute.validated("hub.example.net", "8.8.8.8"))
        assertEquals(null, HubLanRoute.validated("hub.example.net/x", "10.0.0.2"))
        assertEquals(null, HubLanRoute.validated(null, "10.0.0.2"))
        assertEquals(null, HubLanRoute.validated("hub.example.net", ""))
    }
}
