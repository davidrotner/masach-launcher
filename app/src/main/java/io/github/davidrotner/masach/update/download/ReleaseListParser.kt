package io.github.davidrotner.masach.update.download

internal data class StableSemVer(
    val major: Long,
    val minor: Long,
    val patch: Long,
) : Comparable<StableSemVer> {
    override fun compareTo(other: StableSemVer): Int {
        val majorCompare = major.compareTo(other.major)
        if (majorCompare != 0) return majorCompare
        val minorCompare = minor.compareTo(other.minor)
        if (minorCompare != 0) return minorCompare
        return patch.compareTo(other.patch)
    }
}

internal data class ReleaseCandidate(
    val tagName: String,
    val versionName: String,
    val version: StableSemVer,
    val releaseNotes: String?,
)

internal data class ReleaseFeed(
    val releaseCount: Int,
    val stableTvCandidates: List<ReleaseCandidate>,
)

internal val STABLE_SEMVER_REGEX =
    Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$")

private val STABLE_TV_TAG_REGEX =
    Regex("^tv-v((0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8}))$")

internal fun parseStableVersionName(versionName: String): StableSemVer? {
    val match = STABLE_SEMVER_REGEX.matchEntire(versionName) ?: return null
    return StableSemVer(
        major = match.groupValues[1].toLongOrNull() ?: return null,
        minor = match.groupValues[2].toLongOrNull() ?: return null,
        patch = match.groupValues[3].toLongOrNull() ?: return null,
    )
}

internal fun parseStableTvTag(tagName: String): String? {
    val match = STABLE_TV_TAG_REGEX.matchEntire(tagName) ?: return null
    return match.groupValues[1]
}

/**
 * Parser for the GitHub releases listing. It only extracts the fields needed
 * for stable-TV discovery and strictly rejects a malformed top-level feed or
 * malformed release records. Large/unknown fields are still parsed for JSON
 * validity and bounded by the response limit.
 */
internal object ReleaseListParser {
    private const val MAX_RELEASES = 100

    fun parse(bytes: ByteArray): ReleaseFeed? {
        if (bytes.isEmpty()) return null
        val text = bytes.toString(Charsets.UTF_8)
        val root = try {
            ReleaseJsonReader(text).parseDocument()
        } catch (_: ReleaseJsonException) {
            return null
        }
        if (root !is List<*>) return null
        if (root.size > MAX_RELEASES) return null
        val candidates = ArrayList<ReleaseCandidate>()
        for (element in root) {
            val release = element as? Map<*, *> ?: return null
            val tagName = release["tag_name"] as? String ?: return null
            val draft = release["draft"] as? Boolean ?: return null
            val prerelease = release["prerelease"] as? Boolean ?: return null
            val bodyValue = release["body"]
            if (bodyValue != null && bodyValue !is String) return null
            val body = bodyValue as? String
            if (draft || prerelease) continue
            val versionName = parseStableTvTag(tagName) ?: continue
            val version = parseStableVersionName(versionName) ?: continue
            candidates.add(
                ReleaseCandidate(
                    tagName = tagName,
                    versionName = versionName,
                    version = version,
                    releaseNotes = body,
                )
            )
        }
        return ReleaseFeed(
            releaseCount = root.size,
            stableTvCandidates = candidates,
        )
    }
}

private class ReleaseJsonException : Exception()

private class ReleaseJsonNumber(val raw: String)

private object ReleaseJsonNull

private class ReleaseJsonReader(private val text: String) {
    private var pos = 0

    fun parseDocument(): Any? {
        skipWhitespace()
        val value = parseValue(0)
        skipWhitespace()
        if (pos != text.length) fail()
        return if (value === ReleaseJsonNull) null else value
    }

    private fun parseValue(depth: Int): Any {
        if (depth > MAX_DEPTH) fail()
        if (pos >= text.length) fail()
        return when (text[pos]) {
            '{' -> parseObject(depth)
            '[' -> parseArray(depth)
            '"' -> parseString()
            't' -> {
                expectLiteral("true")
                true
            }
            'f' -> {
                expectLiteral("false")
                false
            }
            'n' -> {
                expectLiteral("null")
                ReleaseJsonNull
            }
            '-', in '0'..'9' -> parseNumber()
            else -> fail()
        }
    }

    private fun parseObject(depth: Int): Map<String, Any?> {
        expect('{')
        skipWhitespace()
        val result = LinkedHashMap<String, Any?>()
        if (peek() == '}') {
            pos++
            return result
        }
        var count = 0
        while (true) {
            skipWhitespace()
            if (peek() != '"') fail()
            val key = parseString()
            if (result.containsKey(key)) fail()
            skipWhitespace()
            expect(':')
            skipWhitespace()
            val value = parseValue(depth + 1)
            result[key] = if (value === ReleaseJsonNull) null else value
            count++
            if (count > MAX_OBJECT_FIELDS) fail()
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                '}' -> {
                    pos++
                    return result
                }
                else -> fail()
            }
        }
    }

    private fun parseArray(depth: Int): List<Any?> {
        expect('[')
        skipWhitespace()
        val result = ArrayList<Any?>()
        if (peek() == ']') {
            pos++
            return result
        }
        var count = 0
        while (true) {
            skipWhitespace()
            val value = parseValue(depth + 1)
            result.add(if (value === ReleaseJsonNull) null else value)
            count++
            if (count > MAX_ARRAY_ITEMS) fail()
            skipWhitespace()
            when (peek()) {
                ',' -> pos++
                ']' -> {
                    pos++
                    return result
                }
                else -> fail()
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val builder = StringBuilder()
        while (pos < text.length) {
            val c = text[pos++]
            when {
                c == '"' -> return builder.toString()
                c == '\\' -> {
                    if (pos >= text.length) fail()
                    when (val escape = text[pos++]) {
                        '"' -> append(builder, '"')
                        '\\' -> append(builder, '\\')
                        '/' -> append(builder, '/')
                        'b' -> append(builder, '\b')
                        'f' -> append(builder, '\u000C')
                        'n' -> append(builder, '\n')
                        'r' -> append(builder, '\r')
                        't' -> append(builder, '\t')
                        'u' -> {
                            if (pos + 4 > text.length) fail()
                            var code = 0
                            for (i in 0 until 4) {
                                val digit = text[pos + i]
                                val value = when (digit) {
                                    in '0'..'9' -> digit - '0'
                                    in 'a'..'f' -> digit - 'a' + 10
                                    in 'A'..'F' -> digit - 'A' + 10
                                    else -> fail()
                                }
                                code = (code shl 4) or value
                            }
                            pos += 4
                            append(builder, code.toChar())
                        }
                        else -> fail()
                    }
                }
                c.code < 0x20 -> fail()
                else -> append(builder, c)
            }
        }
        fail()
    }

    private fun append(builder: StringBuilder, c: Char) {
        if (builder.length >= MAX_STRING_LENGTH) fail()
        builder.append(c)
    }

    private fun parseNumber(): ReleaseJsonNumber {
        val start = pos
        if (peek() == '-') pos++
        if (pos >= text.length) fail()
        when (val first = text[pos]) {
            '0' -> pos++
            in '1'..'9' -> {
                pos++
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            else -> fail()
        }
        if (pos < text.length && text[pos] == '.') {
            pos++
            if (pos >= text.length || text[pos] !in '0'..'9') fail()
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
            pos++
            if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
            if (pos >= text.length || text[pos] !in '0'..'9') fail()
            while (pos < text.length && text[pos] in '0'..'9') pos++
        }
        return ReleaseJsonNumber(text.substring(start, pos))
    }

    private fun expectLiteral(literal: String) {
        if (pos + literal.length > text.length || text.regionMatches(pos, literal, 0, literal.length).not()) {
            fail()
        }
        pos += literal.length
    }

    private fun expect(c: Char) {
        if (peek() != c) fail()
        pos++
    }

    private fun peek(): Char? = if (pos < text.length) text[pos] else null

    private fun skipWhitespace() {
        while (pos < text.length) {
            when (text[pos]) {
                ' ', '\t', '\n', '\r' -> pos++
                else -> return
            }
        }
    }

    private fun fail(): Nothing = throw ReleaseJsonException()

    private companion object {
        const val MAX_DEPTH = 16
        const val MAX_ARRAY_ITEMS = 256
        const val MAX_OBJECT_FIELDS = 128
        const val MAX_STRING_LENGTH = 128 * 1024
    }
}
