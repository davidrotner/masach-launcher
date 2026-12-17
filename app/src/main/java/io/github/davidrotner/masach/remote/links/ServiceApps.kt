package io.github.davidrotner.masach.remote.links

sealed interface ServiceContent {
    data class YouTubeVideo(val videoId: String, val startSeconds: Long? = null) : ServiceContent {
        override fun toString(): String =
            "YouTubeVideo(videoIdLength=${videoId.length}, startSeconds=$startSeconds)"
    }
}

/** Fixed allowlisted service-app descriptor; never derived from URL input. */
class ServiceAppSpec internal constructor(
    val packageName: String,
    val serviceKey: String,
    internal val hosts: Set<String>,
    internal val alternativePackageNames: List<String> = emptyList(),
    internal val matcher: (ValidatedLink) -> ServiceContent?
) {
    /** Canonical package first, then fixed alternative official packages. */
    internal fun allowedPackageNames(): List<String> =
        listOf(packageName) + alternativePackageNames

    override fun toString(): String = "ServiceAppSpec(redacted)"
}

sealed interface ServiceAppMatchResult {
    data class Matched(val spec: ServiceAppSpec, val content: ServiceContent) : ServiceAppMatchResult
    data object NotMatched : ServiceAppMatchResult
}

object ServiceAppRegistry {
    val YOUTUBE: ServiceAppSpec = ServiceAppSpec(
        packageName = "com.google.android.youtube",
        serviceKey = "youtube",
        hosts = setOf(
            "youtube.com",
            "www.youtube.com",
            "m.youtube.com",
            "youtu.be",
            "youtube-nocookie.com",
            "www.youtube-nocookie.com"
        ),
        // Official YouTube for Android TV package observed in the app's own
        // SystemMetrics device mapping. Fixed allowlist alternative, not input.
        alternativePackageNames = listOf("com.google.android.youtube.tv")
    ) { link -> YouTubeLinkMatcher.match(link) }

    val defaultSpecs: List<ServiceAppSpec> = listOf(YOUTUBE)

    fun match(
        link: ValidatedLink,
        specs: List<ServiceAppSpec> = defaultSpecs
    ): ServiceAppMatchResult {
        if (link.canonicalHost.kind != HostKind.DNS_NAME) return ServiceAppMatchResult.NotMatched
        val host = link.canonicalHost.canonicalName
        for (spec in specs) {
            if (host !in spec.hosts) continue
            val content = spec.matcher(link) ?: return ServiceAppMatchResult.NotMatched
            return ServiceAppMatchResult.Matched(spec, content)
        }
        return ServiceAppMatchResult.NotMatched
    }
}

internal object YouTubeLinkMatcher {
    private const val ID_PATTERN = "^[A-Za-z0-9_-]{11}$"
    private val ID_REGEX = Regex(ID_PATTERN)
    private val PATH_KINDS = setOf("shorts", "embed", "live", "v")
    private val HMS_PATTERN = Regex("^(?:(\\d{1,6})h)?(?:(\\d{1,6})m)?(?:(\\d{1,6})s)?$")
    private const val MAX_START_SECONDS = Int.MAX_VALUE.toLong()

    fun match(link: ValidatedLink): ServiceContent? {
        val host = link.canonicalHost.canonicalName
        val pathAndQuery = link.pathAndQuery
        val path = pathAndQuery.substringBefore('?')
        val query = pathAndQuery.substringAfter('?', "")
        val params = parseQuery(query)
        val videoId: String
        val startParamNames: List<String>
        if (host == "youtu.be") {
            val segments = pathSegments(path) ?: return null
            if (segments.size != 1) return null
            videoId = percentDecode(segments[0]) ?: return null
            startParamNames = listOf("t")
        } else {
            val segments = pathSegments(path) ?: return null
            when {
                segments == listOf("watch") -> {
                    val values = params.filter { it.first == "v" }.map { it.second }
                    if (values.size != 1) return null
                    videoId = values[0]
                    startParamNames = listOf("t", "start")
                }
                segments.size == 2 && segments[0] in PATH_KINDS -> {
                    videoId = percentDecode(segments[1]) ?: return null
                    startParamNames = listOf("t", "start")
                }
                else -> return null
            }
        }
        if (!ID_REGEX.matches(videoId)) return null
        val start = parseStartSeconds(params, startParamNames)
        return ServiceContent.YouTubeVideo(videoId, start)
    }

    private fun pathSegments(path: String): List<String>? {
        if (!path.startsWith("/")) return null
        val trimmed = if (path.length > 1 && path.endsWith('/')) path.dropLast(1) else path
        if (trimmed == "/") return emptyList()
        val segments = trimmed.substring(1).split('/')
        if (segments.any { it.isEmpty() }) return null
        return segments
    }

    private fun parseQuery(query: String): List<Pair<String, String>> {
        if (query.isEmpty()) return emptyList()
        val result = ArrayList<Pair<String, String>>()
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val name = percentDecode(part.substringBefore('=')) ?: continue
            val value = percentDecode(part.substringAfter('=', "")) ?: continue
            result += name.lowercase() to value
        }
        return result
    }

    private fun parseStartSeconds(
        params: List<Pair<String, String>>,
        names: List<String>
    ): Long? {
        for (name in names) {
            val value = params.firstOrNull { it.first == name }?.second ?: continue
            val seconds = parseDuration(value) ?: continue
            return seconds
        }
        return null
    }

    private fun parseDuration(value: String): Long? {
        if (value.isEmpty()) return null
        if (value.all { it in '0'..'9' }) {
            val number = value.toLongOrNull() ?: return null
            return if (number in 0..MAX_START_SECONDS) number else null
        }
        val match = HMS_PATTERN.matchEntire(value) ?: return null
        val h = match.groupValues[1]
        val m = match.groupValues[2]
        val s = match.groupValues[3]
        if (h.isEmpty() && m.isEmpty() && s.isEmpty()) return null
        val hours = if (h.isEmpty()) 0L else h.toLongOrNull() ?: return null
        val minutes = if (m.isEmpty()) 0L else m.toLongOrNull() ?: return null
        val seconds = if (s.isEmpty()) 0L else s.toLongOrNull() ?: return null
        if (minutes >= 60 || seconds >= 60) return null
        val total = hours * 3600L + minutes * 60L + seconds
        return if (total in 0..MAX_START_SECONDS) total else null
    }

    private fun percentDecode(value: String): String? {
        val bytes = ArrayList<Byte>(value.length)
        var index = 0
        while (index < value.length) {
            val ch = value[index]
            if (ch == '%') {
                if (index + 2 >= value.length) return null
                val hi = value[index + 1].digitToIntOrNull(16) ?: return null
                val lo = value[index + 2].digitToIntOrNull(16) ?: return null
                bytes += ((hi shl 4) or lo).toByte()
                index += 3
            } else {
                if (ch.code > 0x7F) return null
                bytes += ch.code.toByte()
                index++
            }
        }
        val builder = StringBuilder(bytes.size)
        for (byte in bytes) {
            val unsigned = byte.toInt() and 0xFF
            if (unsigned < 0x20 || unsigned > 0x7E) return null
            builder.append(unsigned.toChar())
        }
        return builder.toString()
    }
}
