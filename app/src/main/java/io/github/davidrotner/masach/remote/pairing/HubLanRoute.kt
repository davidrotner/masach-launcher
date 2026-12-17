package io.github.davidrotner.masach.remote.pairing

import io.github.davidrotner.masach.BuildConfig
import okhttp3.Dns
import java.net.InetAddress

/**
 * Optional build-time route for the private NUC hub (property
 * `masachHubHost` + `masachHubLanIp`). Disabled by default; when enabled it
 * resolves only the exact configured hostname to one RFC1918 LAN IPv4 for the
 * hub's fixed HTTPS port. TLS hostname verification and SNI still use the
 * original hostname because the URL is unchanged.
 */
data class HubLanRoute(
    val host: String,
    val lanIp: String,
    val port: Int = HUB_PORT,
) {
    fun matches(host: String, port: Int): Boolean =
        port == this.port && normalizeHost(host) == this.host

    fun addressBytes(): ByteArray = parseIpv4(lanIp)

    companion object {
        const val HUB_PORT = 8454

        fun normalizeHost(value: String): String = value.trim().trimEnd('.').lowercase()

        fun parseIpv4(value: String): ByteArray {
            val parts = value.split('.')
            require(parts.size == 4) { "invalid_ipv4" }
            val out = ByteArray(4)
            parts.forEachIndexed { index, part ->
                require(part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() }) { "invalid_ipv4" }
                val octet = part.toInt()
                require(octet in 0..255) { "invalid_ipv4" }
                out[index] = octet.toByte()
            }
            return out
        }

        fun fromBuildConfig(): HubLanRoute? {
            if (!BuildConfig.MASACH_HUB_LAN_ROUTE_ENABLED) return null
            val host = normalizeHost(BuildConfig.MASACH_HUB_LAN_HOST)
            val ip = BuildConfig.MASACH_HUB_LAN_IP
            if (host.isEmpty() || ip.isEmpty()) return null
            val octets = runCatching { parseIpv4(ip) }.getOrNull() ?: return null
            val first = octets[0].toInt() and 0xFF
            val second = octets[1].toInt() and 0xFF
            val rfc1918 = first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
            if (!rfc1918) return null
            return HubLanRoute(host, ip, BuildConfig.MASACH_HUB_LAN_PORT)
        }

        val default: HubLanRoute? by lazy { fromBuildConfig() }
    }
}

class HubLanRouteDns(
    private val route: HubLanRoute?,
    private val fallback: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val active = route
        // OkHttp's Dns API has no port; the configured route is a single exact
        // hub hostname used only on the fixed hub HTTPS port.
        if (active != null && HubLanRoute.normalizeHost(hostname) == active.host) {
            return listOf(InetAddress.getByAddress(hostname, active.addressBytes()))
        }
        return fallback.lookup(hostname)
    }
}

fun hubLanDns(): Dns = HubLanRouteDns(HubLanRoute.default)
