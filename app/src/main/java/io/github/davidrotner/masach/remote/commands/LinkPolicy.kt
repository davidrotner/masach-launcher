package io.github.davidrotner.masach.remote.commands

import java.net.Inet6Address
import java.net.InetAddress

/**
 * M6 public-HTTPS link validation shared by command parsing and local gate
 * defense-in-depth. It performs no DNS or network I/O and never includes the
 * raw URL in a result or error.
 */
internal object LinkPolicy {
    private val IPV4_LITERAL_SHAPE = Regex("^[0-9.]+$")
    private val HEX_INTEGER = Regex("^0[xX][0-9a-fA-F]+$")
    private val DECIMAL_INTEGER = Regex("^[0-9]+$")
    private val LABEL = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val TLD = Regex("^[a-z]{2,63}$")
    private val PUNYCODE_TLD = Regex("^xn--[a-z0-9-]{2,59}$")
    private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")

    private val BLOCKED_HOST_EXACT = setOf("localhost")
    private val BLOCKED_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".localdomain",
        ".lan",
        ".home.arpa",
    )

    fun validate(raw: String): LinkValidation {
        if (raw.length !in 9..CommandContract.MAX_LINK_LENGTH) return invalid()
        for (index in raw.indices) {
            val c = raw[index]
            if (c.code <= 0x20 || c.code == 0x7F || c == '\\') return invalid()
        }
        if (containsEncodedControl(raw)) return invalid()
        if (!raw.startsWith("https://")) return invalid()

        val afterScheme = raw.substring(8)
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
            .let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty() || '@' in authority) return invalid()

        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1) return invalid()
            val remainder = authority.substring(close + 1)
            if (remainder.isNotEmpty()) {
                if (!remainder.startsWith(":") || remainder.substring(1) != "443") return invalid()
            }
            val inner = authority.substring(1, close)
            if (inner.isEmpty() || !IPV6_CHARS.matches(inner) || ':' !in inner) return invalid()
            if ('.' in inner) {
                val lastColon = inner.lastIndexOf(':')
                if (lastColon <= 0) return invalid()
                val prefix = inner.substring(0, lastColon + 1)
                val ipv4Literal = inner.substring(lastColon + 1)
                if (prefix != "::ffff:" && prefix != "::") return invalid()
                val embedded = parseIpv4Literal(ipv4Literal) ?: return invalid()
                return if (isForbiddenIpv4(embedded)) forbidden() else valid(raw)
            }
            val address = try {
                InetAddress.getByName("[$inner]")
            } catch (_: Exception) {
                return invalid()
            }
            if (address !is Inet6Address || address.address.size != 16) return invalid()
            return if (isForbiddenIpv6(address.address)) forbidden() else valid(raw)
        }

        if (authority.count { it == ':' } > 1) return invalid()
        val colon = authority.indexOf(':')
        val rawHost = if (colon >= 0) {
            if (authority.substring(colon + 1) != "443") return invalid()
            authority.substring(0, colon)
        } else {
            authority
        }
        if (rawHost.isEmpty() || rawHost.length > 253 || rawHost.any { it.code > 0x7F }) return invalid()
        val host = rawHost.lowercase()

        if (DECIMAL_INTEGER.matches(host) || HEX_INTEGER.matches(host)) return forbidden()
        if (IPV4_LITERAL_SHAPE.matches(host)) {
            val bytes = parseIpv4Literal(host) ?: return forbidden()
            return if (isForbiddenIpv4(bytes)) forbidden() else valid(raw)
        }
        if (host.any { it !in 'a'..'z' && it !in '0'..'9' && it != '.' && it != '-' }) return invalid()
        if (host.startsWith('.') || host.endsWith('.') || ".." in host) return invalid()
        if (isBlockedLocalName(host)) return forbidden()

        val labels = host.split('.')
        if (labels.size < 2) return forbidden()
        if (labels.any { !LABEL.matches(it) }) return invalid()
        val tld = labels.last()
        if (!TLD.matches(tld) && !PUNYCODE_TLD.matches(tld)) return invalid()
        return valid(raw)
    }

    private fun containsEncodedControl(raw: String): Boolean {
        var index = 0
        while (index < raw.length) {
            if (raw[index] == '%' && index + 2 < raw.length) {
                val hi = hex(raw[index + 1])
                val lo = hex(raw[index + 2])
                if (hi >= 0 && lo >= 0) {
                    val value = hi * 16 + lo
                    if (value <= 0x1F || value == 0x7F) return true
                    index += 3
                    continue
                }
            }
            index++
        }
        return false
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun isBlockedLocalName(host: String): Boolean =
        host in BLOCKED_HOST_EXACT || BLOCKED_HOST_SUFFIXES.any { host.endsWith(it) }

    private fun parseIpv4Literal(host: String): IntArray? {
        val parts = host.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((index, part) in parts.withIndex()) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            if (part.any { it !in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[index] = value
        }
        return out
    }

    private fun isForbiddenIpv4(ip: IntArray): Boolean {
        val a = ip[0]
        val b = ip[1]
        val c = ip[2]
        return a == 0 ||
            a == 10 ||
            a == 127 ||
            a >= 224 ||
            (a == 100 && b in 64..127) ||
            (a == 169 && b == 254) ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168) ||
            (a == 192 && b == 0 && c == 0) ||
            (a == 192 && b == 0 && c == 2) ||
            (a == 192 && b == 88 && c == 99) ||
            (a == 198 && b in 18..19) ||
            (a == 198 && b == 51 && c == 100) ||
            (a == 203 && b == 0 && c == 113)
    }

    private fun isForbiddenIpv6(ip: ByteArray): Boolean {
        fun u(index: Int): Int = ip[index].toInt() and 0xFF
        val allZeroPrefix15 = (0 until 15).all { u(it) == 0 }
        if (allZeroPrefix15 && (u(15) == 0 || u(15) == 1)) return true // :: and ::1
        if (u(0) == 0xFF) return true // ff00::/8 multicast
        if (u(0) == 0xFE && (u(1) and 0xC0) == 0x80) return true // fe80::/10 link-local
        if (u(0) == 0xFE && (u(1) and 0xC0) == 0xC0) return true // fec0::/10 site-local
        if ((u(0) and 0xFE) == 0xFC) return true // fc00::/7 unique local
        if (u(0) == 0x20 && u(1) == 0x01 && u(2) == 0x0D && u(3) == 0xB8) return true // documentation
        val zeroFirst10 = (0 until 10).all { u(it) == 0 }
        if (zeroFirst10 && (u(10) == 0 && u(11) == 0 || u(10) == 0xFF && u(11) == 0xFF)) {
            val embedded = intArrayOf(u(12), u(13), u(14), u(15))
            return isForbiddenIpv4(embedded)
        }
        return false
    }

    private fun valid(raw: String): LinkValidation =
        LinkValidation.Valid(LinkUrl.fromValidated(raw))

    private fun forbidden(): LinkValidation =
        LinkValidation.Rejected(LinkValidationFailure.FORBIDDEN_TARGET)

    private fun invalid(): LinkValidation =
        LinkValidation.Rejected(LinkValidationFailure.INVALID)
}
