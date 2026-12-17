package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import okhttp3.Dns
import java.net.InetAddress

const val TRIAL_LAN_PORT: Int = 8454

class TrialLanRouteException(message: String) : IllegalArgumentException(message)

/**
 * Opt-in build-time route for a TV that has no Tailscale connection.
 *
 * The URL origin remains the verified hostname (for example
 * https://<host>:8454). Only an exact (host, port) match is resolved to the
 * configured single RFC1918 IPv4 address; no wildcard, suffix, prefix or IP
 * URL is accepted. TLS SNI, platform trust and hostname verification still use
 * the URL hostname. This class never installs a private CA or trust override.
 */
class TrialLanRoute private constructor(
    val host: String,
    val lanIp: String,
) {
    private val lanAddressBytes: ByteArray = parseLanIp(lanIp).map { it.toByte() }.toByteArray()

    val port: Int get() = TRIAL_LAN_PORT

    /** Hostname URL used by the trial UI; the IP is never placed in the URL. */
    val originBaseUrl: String get() = "https://$host:$TRIAL_LAN_PORT"

    /** Exact match only: same normalized hostname and the fixed TCP port 8454. */
    fun matches(host: String, port: Int): Boolean = port == TRIAL_LAN_PORT && host == this.host

    fun matches(origin: ServerOrigin): Boolean = matches(origin.host, origin.port)

    internal fun addressForExactHost(hostname: String): InetAddress? {
        if (hostname != host) return null
        return InetAddress.getByAddress(host, lanAddressBytes.copyOf())
    }

    override fun toString(): String = "TrialLanRoute(host=$host, port=$TRIAL_LAN_PORT)"

    companion object {
        private const val MAX_HOST_LENGTH = 253
        private const val MAX_LABEL_LENGTH = 63

        private val HOST_LABEL = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
        private val IPV4_OCTET = Regex("^(?:0|[1-9][0-9]{0,2})$")

        /**
         * Build configuration is absent only when both properties are missing.
         * Supplying only one property, or an empty/malformed value, fails closed.
         */
        fun fromOptionalProperties(host: String?, lanIp: String?): TrialLanRoute? {
            if (host == null && lanIp == null) return null
            if (host == null || lanIp == null) {
                throw TrialLanRouteException("masachTrialHost and masachTrialLanIp must be set together")
            }
            return parse(host, lanIp)
        }

        fun parse(host: String, lanIp: String): TrialLanRoute {
            val normalizedHost = parseHost(host)
            parseLanIp(lanIp)
            return TrialLanRoute(normalizedHost, lanIp)
        }

        internal fun fromBuildConfig(): TrialLanRoute? {
            if (!BuildConfig.MASACH_TRIAL_LAN_ROUTE_ENABLED) return null
            return parse(BuildConfig.MASACH_TRIAL_HOST, BuildConfig.MASACH_TRIAL_LAN_IP)
        }

        private fun parseHost(raw: String): String {
            if (raw.isEmpty() || raw.length > MAX_HOST_LENGTH) {
                throw TrialLanRouteException("invalid masachTrialHost")
            }
            if (raw.any { it.code < 0x21 || it.code > 0x7E }) {
                throw TrialLanRouteException("invalid masachTrialHost")
            }
            val host = raw.lowercase()
            if (host == "localhost") throw TrialLanRouteException("invalid masachTrialHost")
            val labels = host.split('.')
            if (labels.size < 2) throw TrialLanRouteException("invalid masachTrialHost")
            if (labels.any { it.isEmpty() || it.length > MAX_LABEL_LENGTH || !HOST_LABEL.matches(it) }) {
                throw TrialLanRouteException("invalid masachTrialHost")
            }
            // Reject IPv4 literals and all-numeric TLDs; IPv6/brackets/colons were
            // already excluded by the label grammar above.
            if (labels.last().all { it.isDigit() }) {
                throw TrialLanRouteException("invalid masachTrialHost")
            }
            return host
        }

        private fun parseLanIp(raw: String): List<Int> {
            val parts = raw.split('.')
            if (parts.size != 4 || parts.any { !IPV4_OCTET.matches(it) }) {
                throw TrialLanRouteException("invalid masachTrialLanIp")
            }
            val octets = parts.map { it.toInt() }
            if (octets.any { it !in 0..255 }) {
                throw TrialLanRouteException("invalid masachTrialLanIp")
            }
            val isRfc1918 =
                octets[0] == 10 ||
                    (octets[0] == 172 && octets[1] in 16..31) ||
                    (octets[0] == 192 && octets[1] == 168)
            if (!isRfc1918) {
                throw TrialLanRouteException("masachTrialLanIp must be a single RFC1918 IPv4 address")
            }
            return octets
        }
    }
}

/**
 * OkHttp Dns that overrides only the exact configured hostname to the single
 * configured RFC1918 address. Any other hostname is delegated unchanged to
 * the normal platform resolver. Because OkHttp passes only the hostname, the
 * client factory applies this Dns only for origins whose host and port(8454)
 * both match the opt-in route.
 */
internal class TrialLanRouteDns(
    private val route: TrialLanRoute,
    private val fallback: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val exact = route.addressForExactHost(hostname)
        if (exact != null) return listOf(exact)
        return fallback.lookup(hostname)
    }
}
