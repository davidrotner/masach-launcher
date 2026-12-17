package io.github.davidrotner.masach.remote.pairing

/**
 * Strict, dependency-free JSON codec used by the pairing layer.
 *
 * Android unit tests run against stubbed org.json classes, and the pairing
 * layer must never accept ambiguous JSON (duplicate keys, trailing garbage,
 * NaN, unbounded nesting). The codec is therefore intentionally small and
 * strict.
 */
internal sealed interface JsonValue {
    data class Obj(val values: Map<String, JsonValue>) : JsonValue
    data class Arr(val values: List<JsonValue>) : JsonValue
    data class Str(val value: String) : JsonValue
    data class Num(val raw: String, val value: Double) : JsonValue
    data class Bool(val value: Boolean) : JsonValue
    data object Null : JsonValue
}

internal class PairingJsonException(message: String) : Exception(message)

internal object PairingJson {
    private const val MAX_DEPTH = 32
    private const val MAX_LENGTH = 1_048_576

    fun parse(text: String): JsonValue {
        if (text.length > MAX_LENGTH) throw PairingJsonException("json_too_large")
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw PairingJsonException("trailing_json")
        return value
    }

    fun objectValue(text: String): Map<String, JsonValue> {
        val value = parse(text)
        return (value as? JsonValue.Obj)?.values ?: throw PairingJsonException("not_object")
    }

    fun stringify(value: JsonValue): String = buildString { write(value, this) }

    fun stringifyObject(vararg fields: Pair<String, JsonValue>): String =
        stringify(JsonValue.Obj(linkedMapOf(*fields)))

    fun quote(value: String): String = buildString { appendQuoted(value, this) }

    private fun write(value: JsonValue, out: StringBuilder) {
        when (value) {
            is JsonValue.Obj -> {
                out.append('{')
                var first = true
                for ((key, child) in value.values) {
                    if (!first) out.append(',')
                    first = false
                    appendQuoted(key, out)
                    out.append(':')
                    write(child, out)
                }
                out.append('}')
            }
            is JsonValue.Arr -> {
                out.append('[')
                value.values.forEachIndexed { index, child ->
                    if (index > 0) out.append(',')
                    write(child, out)
                }
                out.append(']')
            }
            is JsonValue.Str -> appendQuoted(value.value, out)
            is JsonValue.Num -> out.append(value.raw)
            is JsonValue.Bool -> out.append(if (value.value) "true" else "false")
            JsonValue.Null -> out.append("null")
        }
    }

    private fun appendQuoted(value: String, out: StringBuilder) {
        out.append('"')
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (c < ' ') {
                    out.append("\\u")
                    out.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(c)
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\r\n") index++
        }

        fun parseValue(depth: Int): JsonValue {
            if (depth > MAX_DEPTH) throw PairingJsonException("depth")
            if (atEnd()) throw PairingJsonException("unexpected_end")
            return when (val c = text[index]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> JsonValue.Str(parseString())
                't' -> parseLiteral("true", JsonValue.Bool(true))
                'f' -> parseLiteral("false", JsonValue.Bool(false))
                'n' -> parseLiteral("null", JsonValue.Null)
                else -> if (c == '-' || c in '0'..'9') parseNumber() else {
                    throw PairingJsonException("unexpected_token")
                }
            }
        }

        private fun parseLiteral(literal: String, value: JsonValue): JsonValue {
            if (!text.startsWith(literal, index)) throw PairingJsonException("bad_literal")
            index += literal.length
            return value
        }

        private fun parseObject(depth: Int): JsonValue.Obj {
            index++ // {
            skipWhitespace()
            val map = LinkedHashMap<String, JsonValue>()
            if (!atEnd() && text[index] == '}') {
                index++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[index] != '"') throw PairingJsonException("bad_key")
                val key = parseString()
                skipWhitespace()
                if (atEnd() || text[index] != ':') throw PairingJsonException("missing_colon")
                index++
                skipWhitespace()
                val value = parseValue(depth)
                if (map.put(key, value) != null) throw PairingJsonException("duplicate_key")
                skipWhitespace()
                if (atEnd()) throw PairingJsonException("unexpected_end")
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return JsonValue.Obj(map)
                    }
                    else -> throw PairingJsonException("bad_object")
                }
            }
        }

        private fun parseArray(depth: Int): JsonValue.Arr {
            index++ // [
            skipWhitespace()
            val list = ArrayList<JsonValue>()
            if (!atEnd() && text[index] == ']') {
                index++
                return JsonValue.Arr(list)
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue(depth))
                skipWhitespace()
                if (atEnd()) throw PairingJsonException("unexpected_end")
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return JsonValue.Arr(list)
                    }
                    else -> throw PairingJsonException("bad_array")
                }
            }
        }

        private fun parseString(): String {
            index++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw PairingJsonException("unterminated_string")
                val c = text[index++]
                if (c == '"') return out.toString()
                if (c < ' ') throw PairingJsonException("control_char")
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                if (atEnd()) throw PairingJsonException("unterminated_escape")
                when (val escaped = text[index++]) {
                    '"' -> out.append('"')
                    '\\' -> out.append('\\')
                    '/' -> out.append('/')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'u' -> {
                        if (index + 4 > text.length) throw PairingJsonException("bad_unicode")
                        val cp = text.substring(index, index + 4).toIntOrNull(16)
                            ?: throw PairingJsonException("bad_unicode")
                        index += 4
                        out.append(cp.toChar())
                    }
                    else -> throw PairingJsonException("bad_escape")
                }
            }
        }

        private fun parseNumber(): JsonValue.Num {
            val start = index
            if (text[index] == '-') index++
            if (atEnd()) throw PairingJsonException("bad_number")
            if (text[index] == '0') {
                index++
            } else if (text[index] in '1'..'9') {
                while (!atEnd() && text[index] in '0'..'9') index++
            } else {
                throw PairingJsonException("bad_number")
            }
            if (!atEnd() && text[index] == '.') {
                index++
                if (atEnd() || text[index] !in '0'..'9') throw PairingJsonException("bad_number")
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            if (!atEnd() && (text[index] == 'e' || text[index] == 'E')) {
                index++
                if (!atEnd() && (text[index] == '+' || text[index] == '-')) index++
                if (atEnd() || text[index] !in '0'..'9') throw PairingJsonException("bad_number")
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            val raw = text.substring(start, index)
            val value = raw.toDoubleOrNull() ?: throw PairingJsonException("bad_number")
            if (value.isNaN() || value.isInfinite()) throw PairingJsonException("bad_number")
            return JsonValue.Num(raw, value)
        }
    }
}

internal fun Map<String, JsonValue>.requiredString(name: String): String =
    (this[name] as? JsonValue.Str)?.value ?: throw PairingJsonException("missing_$name")

internal fun Map<String, JsonValue>.optionalStringOrNull(name: String): String? = when (val v = this[name]) {
    null -> null
    JsonValue.Null -> null
    is JsonValue.Str -> v.value
    else -> throw PairingJsonException("bad_$name")
}

internal fun Map<String, JsonValue>.requiredObject(name: String): Map<String, JsonValue> =
    (this[name] as? JsonValue.Obj)?.values ?: throw PairingJsonException("missing_$name")

internal fun Map<String, JsonValue>.requiredArray(name: String): List<JsonValue> =
    (this[name] as? JsonValue.Arr)?.values ?: throw PairingJsonException("missing_$name")

internal fun Map<String, JsonValue>.optionalInt(name: String): Int? = when (val v = this[name]) {
    null -> null
    is JsonValue.Num -> {
        val d = v.value
        if (d != Math.rint(d) || d < Int.MIN_VALUE || d > Int.MAX_VALUE) {
            throw PairingJsonException("bad_$name")
        }
        d.toInt()
    }
    else -> throw PairingJsonException("bad_$name")
}
