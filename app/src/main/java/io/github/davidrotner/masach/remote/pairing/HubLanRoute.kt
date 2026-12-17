package io.github.davidrotner.masach.remote.pairing

import android.content.Context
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
            return validated(BuildConfig.MASACH_HUB_LAN_HOST, BuildConfig.MASACH_HUB_LAN_IP)
        }

        /** Exact hostname + one RFC1918 IPv4 on the fixed hub port, or null. */
        fun validated(rawHost: String?, ip: String?): HubLanRoute? {
            val host = normalizeHost(rawHost ?: return null)
            if (host.isEmpty() || ip.isNullOrEmpty()) return null
            if (host.length > 253 || !host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return null
            val octets = runCatching { parseIpv4(ip) }.getOrNull() ?: return null
            val first = octets[0].toInt() and 0xFF
            val second = octets[1].toInt() and 0xFF
            val rfc1918 = first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
            if (!rfc1918) return null
            return HubLanRoute(host, ip, HUB_PORT)
        }

        private const val PREFS = "masach_hub_route"
        private const val KEY_HOST = "host"
        private const val KEY_IP = "lan_ip"

        @Volatile
        private var installed: HubLanRoute? = null

        /**
         * Public builds carry no hub address. A private build (with the
         * build-time route) persists its route on-device so a later public
         * update keeps reaching the same hub. The prefs file is excluded from
         * Android backup like every other app domain.
         */
        fun install(context: Context) {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val built = fromBuildConfig()
            if (built != null) {
                prefs.edit().putString(KEY_HOST, built.host).putString(KEY_IP, built.lanIp).apply()
                installed = built
                return
            }
            installed = validated(prefs.getString(KEY_HOST, null), prefs.getString(KEY_IP, null))
        }

        val default: HubLanRoute?
            get() = installed ?: fromBuildConfig()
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
