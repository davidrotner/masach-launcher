package io.github.davidrotner.masach.remote.links

import java.util.Locale

enum class UrlValidationFailure {
    EMPTY,
    TOO_LONG,
    CONTROL_OR_WHITESPACE,
    FORBIDDEN_CHARACTER,
    NON_ASCII,
    BACKSLASH,
    SCHEME_NOT_HTTPS,
    INVALID_AUTHORITY,
    USERINFO_FORBIDDEN,
    INVALID_HOST,
    FORBIDDEN_HOST,
    OBFUSCATED_HOST,
    FORBIDDEN_ADDRESS,
    INVALID_PORT,
    INVALID_PERCENT_ENCODING,
    ENCODED_CONTROL_CHARACTER,
    ENCODED_BACKSLASH
}

enum class HostKind {
    DNS_NAME,
    IPV4,
    IPV6
}

class CanonicalHost private constructor(
    val canonicalName: String,
    val hostHeader: String,
    val tlsServerName: String,
    val kind: HostKind
) {
    override fun equals(other: Any?): Boolean =
        other is CanonicalHost && other.canonicalName == canonicalName && other.kind == kind

    override fun hashCode(): Int = canonicalName.hashCode() * 31 + kind.ordinal
    override fun toString(): String = "CanonicalHost(kind=$kind, redacted)"

    internal companion object {
        fun dns(name: String): CanonicalHost =
            CanonicalHost(name, name, name, HostKind.DNS_NAME)

        fun ipv4(text: String): CanonicalHost =
            CanonicalHost(text, text, text, HostKind.IPV4)

        fun ipv6(text: String): CanonicalHost =
            CanonicalHost(text, "[$text]", text, HostKind.IPV6)
    }
}

sealed interface UrlValidationResult {
    data class Valid(val link: ValidatedLink) : UrlValidationResult
    data class Invalid(val failure: UrlValidationFailure) : UrlValidationResult
}

/**
 * Strictly parsed HTTPS link. The raw input is not retained; callers must use
 * [canonicalUrl] only at the network boundary and must never log it.
 */
class ValidatedLink internal constructor(
    val canonicalHost: CanonicalHost,
    val pathAndQuery: String,
    val fragment: String?,
    val sourceLength: Int
) {
    val isIpLiteral: Boolean get() = canonicalHost.kind != HostKind.DNS_NAME
    val origin: String get() = "https://${canonicalHost.hostHeader}"

    /** Fragment is deliberately not part of a network request or binding. */
    fun canonicalUrl(): String = "https://${canonicalHost.hostHeader}$pathAndQuery"

    fun fingerprint(): LinkFingerprint = LinkFingerprint.ofCanonicalUrl(canonicalUrl())

    fun queryParameterNames(): Set<String> {
        val queryStart = pathAndQuery.indexOf('?')
        if (queryStart < 0) return emptySet()
        val query = pathAndQuery.substring(queryStart + 1)
        if (query.isEmpty()) return emptySet()
        val names = LinkedHashSet<String>()
        for (pair in query.split('&')) {
            val rawName = pair.substringBefore('=')
            if (rawName.isEmpty()) continue
            names += percentDecodeAsciiLower(rawName)
        }
        return names
    }

    fun isSameOrigin(other: ValidatedLink): Boolean =
        canonicalHost.kind == other.canonicalHost.kind &&
            canonicalHost.canonicalName == other.canonicalHost.canonicalName

    override fun equals(other: Any?): Boolean =
        other is ValidatedLink &&
            other.canonicalHost == canonicalHost &&
            other.pathAndQuery == pathAndQuery

    override fun hashCode(): Int = canonicalHost.hashCode() * 31 + pathAndQuery.hashCode()

    override fun toString(): String =
        "ValidatedLink(kind=${canonicalHost.kind}, targetLength=${pathAndQuery.length}, redacted)"

    private fun percentDecodeAsciiLower(input: String): String {
        val bytes = ArrayList<Byte>(input.length)
        var index = 0
        while (index < input.length) {
            val ch = input[index]
            if (ch == '%' && index + 2 < input.length) {
                val hi = input[index + 1].digitToIntOrNull(16)
                val lo = input[index + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    bytes += ((hi shl 4) or lo).toByte()
                    index += 3
                    continue
                }
            }
            if (ch.code <= 0x7F) bytes += ch.code.toByte() else bytes += '?'.code.toByte()
            index++
        }
        return buildString(bytes.size) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xFF
                if (value in 0x41..0x5A) append((value + 0x20).toChar()) else append(value.toChar())
            }
        }
    }
}

class PublicLinkValidator(private val config: LinkPolicyConfig = LinkPolicyConfig()) {

    fun validate(rawUrl: String): UrlValidationResult {
        if (rawUrl.isEmpty()) return UrlValidationResult.Invalid(UrlValidationFailure.EMPTY)
        if (rawUrl.length > config.maxLinkLengthChars) {
            return UrlValidationResult.Invalid(UrlValidationFailure.TOO_LONG)
        }

        for (ch in rawUrl) {
            val code = ch.code
            when {
                code <= 0x20 || code == 0x7F -> return UrlValidationResult.Invalid(
                    UrlValidationFailure.CONTROL_OR_WHITESPACE
                )
                code > 0x7E -> return UrlValidationResult.Invalid(UrlValidationFailure.NON_ASCII)
                ch == '\\' -> return UrlValidationResult.Invalid(UrlValidationFailure.BACKSLASH)
                ch in FORBIDDEN_PRINTABLE -> return UrlValidationResult.Invalid(
                    UrlValidationFailure.FORBIDDEN_CHARACTER
                )
            }
        }

        if (!rawUrl.startsWith("https://")) {
            return UrlValidationResult.Invalid(UrlValidationFailure.SCHEME_NOT_HTTPS)
        }
        if (rawUrl.length <= "https://".length) {
            return UrlValidationResult.Invalid(UrlValidationFailure.INVALID_AUTHORITY)
        }

        val afterScheme = rawUrl.substring("https://".length)
        var authorityEnd = 0
        while (authorityEnd < afterScheme.length &&
            afterScheme[authorityEnd] != '/' &&
            afterScheme[authorityEnd] != '?' &&
            afterScheme[authorityEnd] != '#'
        ) {
            authorityEnd++
        }
        val authority = afterScheme.substring(0, authorityEnd)
        val suffix = afterScheme.substring(authorityEnd)
        if (authority.isEmpty()) {
            return UrlValidationResult.Invalid(UrlValidationFailure.INVALID_AUTHORITY)
        }
        if (authority.contains('@')) {
            return UrlValidationResult.Invalid(UrlValidationFailure.USERINFO_FORBIDDEN)
        }

        val host = when (val result = parseAuthorityHost(authority)) {
            is HostParse.Failure -> return UrlValidationResult.Invalid(result.failure)
            is HostParse.Success -> result.host
        }

        when (val suffixCheck = validateSuffix(suffix)) {
            is SuffixCheck.Failure -> return UrlValidationResult.Invalid(suffixCheck.failure)
            else -> Unit
        }

        val hashIndex = suffix.indexOf('#')
        val beforeFragment = if (hashIndex >= 0) suffix.substring(0, hashIndex) else suffix
        val fragment = if (hashIndex >= 0) suffix.substring(hashIndex + 1) else null
        val pathAndQuery = when {
            beforeFragment.isEmpty() -> "/"
            beforeFragment.startsWith("/") -> beforeFragment
            beforeFragment.startsWith("?") -> "/$beforeFragment"
            else -> return UrlValidationResult.Invalid(UrlValidationFailure.INVALID_AUTHORITY)
        }
        return UrlValidationResult.Valid(
            ValidatedLink(
                canonicalHost = host,
                pathAndQuery = pathAndQuery,
                fragment = fragment,
                sourceLength = rawUrl.length
            )
        )
    }

    private sealed interface HostParse {
        data class Success(val host: CanonicalHost) : HostParse
        data class Failure(val failure: UrlValidationFailure) : HostParse
    }

    private sealed interface SuffixCheck {
        data class Success(val unused: Unit = Unit) : SuffixCheck
        data class Failure(val failure: UrlValidationFailure) : SuffixCheck
    }

    private fun parseAuthorityHost(authority: String): HostParse {
        if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close <= 1 || authority.indexOf('[', 1) >= 0) {
                return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            }
            val remainder = authority.substring(close + 1)
            if (remainder.isNotEmpty()) {
                if (!remainder.startsWith(":") || remainder != ":443") {
                    return HostParse.Failure(
                        if (remainder.startsWith(":")) UrlValidationFailure.INVALID_PORT
                        else UrlValidationFailure.INVALID_AUTHORITY
                    )
                }
            }
            val inner = authority.substring(1, close)
            if (inner.isEmpty() || inner.contains('%')) {
                return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            }
            val bytes = IpAddressCore.parseIpv6Literal(inner)
                ?: return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            val ip = IpAddress.Ipv6(bytes.first, bytes.second)
            if (!PublicAddressPolicy.isPublic(ip)) {
                return HostParse.Failure(UrlValidationFailure.FORBIDDEN_ADDRESS)
            }
            return HostParse.Success(CanonicalHost.ipv6(ip.canonicalText))
        }

        if (authority.contains('[') || authority.contains(']')) {
            return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
        }
        val colon = authority.indexOf(':')
        val hostPart: String
        if (colon >= 0) {
            if (colon == 0) {
                return HostParse.Failure(UrlValidationFailure.INVALID_AUTHORITY)
            }
            if (authority.indexOf(':', colon + 1) >= 0) {
                return HostParse.Failure(UrlValidationFailure.INVALID_PORT)
            }
            hostPart = authority.substring(0, colon)
            val port = authority.substring(colon + 1)
            if (port != "443") return HostParse.Failure(UrlValidationFailure.INVALID_PORT)
        } else {
            hostPart = authority
        }
        if (hostPart.isEmpty()) {
            return HostParse.Failure(UrlValidationFailure.INVALID_AUTHORITY)
        }
        for (ch in hostPart) {
            if (ch.code > 0x7F || ch == '%') {
                return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            }
        }

        val lower = asciiLower(hostPart)
        if (lower == "localhost" || lower.endsWith(".localhost")) {
            return HostParse.Failure(UrlValidationFailure.FORBIDDEN_HOST)
        }

        if (STRICT_IPV4_PATTERN.matches(lower)) {
            val ipValue = IpAddressCore.parseIpv4StrictOctets(lower)
                ?: return HostParse.Failure(UrlValidationFailure.OBFUSCATED_HOST)
            val ip = IpAddress.Ipv4(ipValue)
            if (!PublicAddressPolicy.isPublic(ip)) {
                return HostParse.Failure(UrlValidationFailure.FORBIDDEN_ADDRESS)
            }
            return HostParse.Success(CanonicalHost.ipv4(ip.canonicalText))
        }

        val labels = lower.split('.')
        if (looksLikeObfuscatedIp(lower, labels)) {
            return HostParse.Failure(UrlValidationFailure.OBFUSCATED_HOST)
        }
        if (lower.startsWith('.') || lower.endsWith('.') || lower.contains("..")) {
            return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
        }
        if (labels.size < 2 || lower.length > 253) {
            return HostParse.Failure(
                if (labels.size < 2) UrlValidationFailure.FORBIDDEN_HOST
                else UrlValidationFailure.INVALID_HOST
            )
        }
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) {
                return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            }
            if (label.first() == '-' || label.last() == '-') {
                return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
            }
            for (ch in label) {
                if (!(ch in 'a'..'z' || ch in '0'..'9' || ch == '-')) {
                    return HostParse.Failure(UrlValidationFailure.INVALID_HOST)
                }
            }
        }
        val last = labels.last()
        if (last.all { it in '0'..'9' } || last.contains("0x")) {
            return HostParse.Failure(UrlValidationFailure.OBFUSCATED_HOST)
        }
        if (isForbiddenSuffix(lower)) {
            return HostParse.Failure(UrlValidationFailure.FORBIDDEN_HOST)
        }
        return HostParse.Success(CanonicalHost.dns(lower))
    }

    private fun looksLikeObfuscatedIp(lower: String, labels: List<String>): Boolean {
        val last = labels.lastOrNull() ?: return false
        if (last.isNotEmpty() && last.all { it in '0'..'9' }) return true
        if (lower.startsWith("0x") || lower.startsWith("0X")) return true
        if (labels.lastOrNull()?.startsWith("0x") == true) return true
        // All-numeric/hex/dot forms that are not a strict four-octet IPv4.
        val numericish = labels.size <= 4 && labels.all { label ->
            label.isNotEmpty() && (label.all { it in '0'..'9' } ||
                (label.startsWith("0x") && label.length > 2 && label.drop(2).all { it in '0'..'9' || it in 'a'..'f' }))
        }
        return numericish
    }

    private fun isForbiddenSuffix(host: String): Boolean {
        if (FORBIDDEN_HOST_EXACT.any { host == it }) return true
        return FORBIDDEN_HOST_SUFFIXES.any { host.endsWith(it) }
    }

    private fun validateSuffix(suffix: String): SuffixCheck {
        var index = 0
        while (index < suffix.length) {
            val ch = suffix[index]
            if (ch == '%') {
                if (index + 2 >= suffix.length) {
                    return SuffixCheck.Failure(UrlValidationFailure.INVALID_PERCENT_ENCODING)
                }
                val hi = suffix[index + 1].digitToIntOrNull(16)
                val lo = suffix[index + 2].digitToIntOrNull(16)
                if (hi == null || lo == null) {
                    return SuffixCheck.Failure(UrlValidationFailure.INVALID_PERCENT_ENCODING)
                }
                val decoded = (hi shl 4) or lo
                if (decoded <= 0x1F || decoded == 0x7F || decoded in 0x80..0x9F) {
                    return SuffixCheck.Failure(UrlValidationFailure.ENCODED_CONTROL_CHARACTER)
                }
                if (decoded == 0x5C) {
                    return SuffixCheck.Failure(UrlValidationFailure.ENCODED_BACKSLASH)
                }
                index += 3
            } else {
                index++
            }
        }
        return SuffixCheck.Success()
    }

    private fun asciiLower(text: String): String = buildString(text.length) {
        for (ch in text) append(if (ch in 'A'..'Z') (ch.code + 32).toChar() else ch)
    }

    internal companion object {
        private val FORBIDDEN_PRINTABLE = setOf('"', '<', '>', '^', '`', '{', '|', '}')
        private val STRICT_IPV4_PATTERN = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")
        private val FORBIDDEN_HOST_EXACT = setOf(
            "localhost",
            "local",
            "localdomain",
            "internal",
            "lan",
            "home",
            "corp",
            "intranet",
            "private",
            "test",
            "invalid",
            "example",
            "home.arpa",
            "onion",
            "i2p"
        )
        private val FORBIDDEN_HOST_SUFFIXES = setOf(
            ".localhost",
            ".local",
            ".localdomain",
            ".internal",
            ".lan",
            ".home",
            ".corp",
            ".intranet",
            ".private",
            ".test",
            ".invalid",
            ".example",
            ".home.arpa",
            ".onion",
            ".i2p"
        )
    }
}

sealed class IpAddress {
    abstract val canonicalText: String

    data class Ipv4(val value: Int) : IpAddress() {
        override val canonicalText: String = buildString {
            append((value ushr 24) and 0xFF)
            append('.')
            append((value ushr 16) and 0xFF)
            append('.')
            append((value ushr 8) and 0xFF)
            append('.')
            append(value and 0xFF)
        }
        override fun toString(): String = canonicalText
    }

    class Ipv6 internal constructor(internal val high: Long, internal val low: Long) : IpAddress() {
        override val canonicalText: String = IpAddressCore.formatIpv6(high, low)

        override fun equals(other: Any?): Boolean =
            other is Ipv6 && other.high == high && other.low == low

        override fun hashCode(): Int = (high * 31 + low).hashCode()
        override fun toString(): String = canonicalText
    }

    companion object {
        /**
         * Strict parser for resolver answer text. IPv4 must be four decimal
         * octets without leading-zero ambiguity; IPv6 is bare (no brackets/zone).
         */
        fun parseStrict(text: String): IpAddress? {
            if (text.isEmpty() || text.any { it.code > 0x7F } || text.contains('%')) return null
            if (text.contains(':')) {
                val bytes = IpAddressCore.parseIpv6Literal(text) ?: return null
                return Ipv6(bytes.first, bytes.second)
            }
            val ipv4 = IpAddressCore.parseIpv4StrictOctets(text) ?: return null
            return Ipv4(ipv4)
        }
    }
}

object PublicAddressPolicy {
    fun isPublic(address: IpAddress): Boolean = when (address) {
        is IpAddress.Ipv4 -> isPublicIpv4(address.value)
        is IpAddress.Ipv6 -> isPublicIpv6(address.high, address.low)
    }

    private fun isPublicIpv4(value: Int): Boolean {
        val a = (value ushr 24) and 0xFF
        val b = (value ushr 16) and 0xFF
        val c = (value ushr 8) and 0xFF
        val d = value and 0xFF
        if (a == 0) return false // 0.0.0.0/8
        if (a == 10) return false // 10/8
        if (a == 127) return false // loopback
        if (a == 100 && b in 64..127) return false // CGNAT 100.64/10
        if (a == 169 && b == 254) return false // link-local
        if (a == 172 && b in 16..31) return false // 172.16/12
        if (a == 192 && b == 0 && c == 0) return false // IETF protocol assignments
        if (a == 192 && b == 0 && c == 2) return false // TEST-NET-1
        if (a == 192 && b == 88 && c == 99) return false // 6to4 relay anycast
        if (a == 192 && b == 168) return false // private
        if (a == 198 && (b == 18 || b == 19)) return false // benchmarking 198.18/15
        if (a == 198 && b == 51 && c == 100) return false // TEST-NET-2
        if (a == 203 && b == 0 && c == 113) return false // TEST-NET-3
        if (a in 224..255) return false // multicast + reserved + broadcast
        // 255.255.255.255 covered by a >= 224.
        return true
    }

    private fun isPublicIpv6(high: Long, low: Long): Boolean {
        // Special/embedded forms first (fail closed).
        if (high == 0L && low == 0L) return false // ::
        if (high == 0L && low == 1L) return false // ::1
        if (high == 0L && (low ushr 32) == 0x0000ffffL) return false // IPv4-mapped
        if (high == 0L && (low ushr 32) == 0L) return false // IPv4-compatible/unspecified
        if ((high ushr 32) == 0x0000ffffL && low == 0L) return false // IPv4-translated
        if (high == 0x0064ff9b00000000L && (low ushr 32) == 0L) return false // NAT64 64:ff9b/96
        if ((high ushr 48) == 0x2002L) return false // 6to4 embeds IPv4
        if ((high ushr 48) == 0x2001L && ((high ushr 32) and 0xFFFFL) <= 0x01FFL) {
            return false // 2001::/23 (Teredo, benchmarking, ORCHID)
        }
        if ((high ushr 32) == 0x20010db8L) return false // documentation 2001:db8::/32
        if ((high ushr 44) == 0x3fff0L) return false // 3fff::/20 documentation
        // Global unicast 2000::/3.
        if ((high ushr 61) != 0x1L) return false
        return true
    }
}

internal object IpAddressCore {
    fun parseIpv4StrictOctets(text: String): Int? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        var result = 0
        for (part in parts) {
            if (part.isEmpty() || part.length > 3) return null
            if (part.length > 1 && part[0] == '0') return null
            if (part.any { it !in '0'..'9' }) return null
            val octet = part.toIntOrNull() ?: return null
            if (octet !in 0..255) return null
            result = (result shl 8) or octet
        }
        return result
    }

    fun parseIpv6Literal(text: String): Pair<Long, Long>? {
        if (text.isEmpty() || text.contains('%')) return null
        if (text.contains(":::")) return null
        val doubleColon = text.indexOf("::")
        if (doubleColon >= 0 && text.indexOf("::", doubleColon + 2) >= 0) return null

        val leftTokens: List<String>
        val rightTokens: List<String>
        if (doubleColon >= 0) {
            val leftRaw = text.substring(0, doubleColon)
            val rightRaw = text.substring(doubleColon + 2)
            leftTokens = if (leftRaw.isEmpty()) emptyList() else leftRaw.split(':')
            rightTokens = if (rightRaw.isEmpty()) emptyList() else rightRaw.split(':')
            if (leftTokens.any { it.isEmpty() } || rightTokens.any { it.isEmpty() }) return null
        } else {
            leftTokens = text.split(':')
            rightTokens = emptyList()
            if (leftTokens.any { it.isEmpty() }) return null
        }

        val allTokens = leftTokens + rightTokens
        if (allTokens.isEmpty()) return if (doubleColon >= 0) Pair(0L, 0L) else null

        val groups = ArrayList<Int>(8)
        var sawEmbeddedIpv4 = false
        for ((index, token) in allTokens.withIndex()) {
            if (token.contains('.')) {
                if (index != allTokens.lastIndex || sawEmbeddedIpv4) return null
                val ipv4 = parseIpv4StrictOctets(token) ?: return null
                groups += (ipv4 ushr 16) and 0xFFFF
                groups += ipv4 and 0xFFFF
                sawEmbeddedIpv4 = true
            } else {
                if (token.length !in 1..4) return null
                if (token.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
                val value = token.toInt(16)
                if (value !in 0..0xFFFF) return null
                groups += value
            }
        }

        if (sawEmbeddedIpv4) {
            // Embedded IPv4 already contributed 2 groups; token count checks
            // below naturally account for that.
        }

        val finalGroups = IntArray(8)
        if (doubleColon >= 0) {
            val leftGroupCount = countIpv6Groups(leftTokens, containsEmbedded = leftTokens.lastOrNull()?.contains('.') == true)
            val rightGroupCount = countIpv6Groups(rightTokens, containsEmbedded = rightTokens.lastOrNull()?.contains('.') == true)
            if (leftGroupCount + rightGroupCount >= 8) return null
            var cursor = 0
            for (i in 0 until leftGroupCount) {
                finalGroups[cursor++] = groups[i]
            }
            cursor = 8 - rightGroupCount
            for (i in 0 until rightGroupCount) {
                finalGroups[cursor++] = groups[leftGroupCount + i]
            }
        } else {
            if (groups.size != 8) return null
            for (i in 0 until 8) finalGroups[i] = groups[i]
        }

        var high = 0L
        var low = 0L
        for (i in 0 until 4) high = (high shl 16) or finalGroups[i].toLong()
        for (i in 4 until 8) low = (low shl 16) or finalGroups[i].toLong()
        return Pair(high, low)
    }

    private fun countIpv6Groups(tokens: List<String>, containsEmbedded: Boolean): Int {
        if (tokens.isEmpty()) return 0
        var count = tokens.size
        if (containsEmbedded) count += 1
        return count
    }

    fun formatIpv6(high: Long, low: Long): String {
        val groups = IntArray(8)
        for (i in 0 until 4) {
            groups[i] = ((high ushr (48 - 16 * i)) and 0xFFFF).toInt()
        }
        for (i in 0 until 4) {
            groups[4 + i] = ((low ushr (48 - 16 * i)) and 0xFFFF).toInt()
        }
        var bestStart = -1
        var bestLength = 0
        var i = 0
        while (i < 8) {
            if (groups[i] == 0) {
                var j = i
                while (j < 8 && groups[j] == 0) j++
                val length = j - i
                if (length >= 2 && length > bestLength) {
                    bestStart = i
                    bestLength = length
                }
                i = j
            } else {
                i++
            }
        }
        val builder = StringBuilder()
        i = 0
        while (i < 8) {
            if (i == bestStart) {
                builder.append("::")
                i += bestLength
                continue
            }
            if (builder.isNotEmpty() && !builder.endsWith(":")) builder.append(':')
            builder.append(groups[i].toString(16))
            i++
        }
        return builder.toString().let { if (it.isEmpty()) "::" else it }
    }
}
