package io.github.davidrotner.masach.remote.mirroring

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

const val MIRRORING_WIRE_PROTOCOL_VERSION: String = "3.0"
const val MIRRORING_WIRE_MAX_FRAME_BYTES: Int = 2048
const val MIRRORING_WIRE_MAX_SEQUENCE: Long = 2_147_483_647L
const val MIRRORING_WIRE_MAX_VALID_FOR_MILLIS: Int = 5000
const val MIRRORING_WIRE_MAX_CHECK_INTERVAL_MILLIS: Int = 1000

enum class MirroringWireDecodeError {
    FRAME_TOO_LARGE,
    INVALID_UTF8,
    INVALID_JSON,
    DUPLICATE_KEY,
    INVALID_SCHEMA,
    INVALID_FIELD,
}

class MirroringWireFormatException(
    val code: MirroringWireDecodeError,
) : RuntimeException("mirroring wire rejected: ${code.name}")

internal sealed interface MirroringWireJsonValue {
    data class Obj(val values: LinkedHashMap<String, MirroringWireJsonValue>) : MirroringWireJsonValue
    data class Arr(val values: List<MirroringWireJsonValue>) : MirroringWireJsonValue
    data class Str(val value: String) : MirroringWireJsonValue
    data class Num(val raw: String) : MirroringWireJsonValue
    data class Bool(val value: Boolean) : MirroringWireJsonValue
    data object Null : MirroringWireJsonValue
}

internal object MirroringWireJson {
    fun parse(text: String, maxLength: Int = 1_048_576, maxDepth: Int = 32): MirroringWireJsonValue {
        if (text.length > maxLength) throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
        val parser = Parser(text, maxDepth)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
        return value
    }

    private class Parser(
        private val text: String,
        private val maxDepth: Int,
    ) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\r\n") index++
        }

        fun parseValue(depth: Int): MirroringWireJsonValue {
            if (depth > maxDepth || atEnd()) {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            return when (val c = text[index]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> MirroringWireJsonValue.Str(parseString())
                't' -> parseLiteral("true", MirroringWireJsonValue.Bool(true))
                'f' -> parseLiteral("false", MirroringWireJsonValue.Bool(false))
                'n' -> parseLiteral("null", MirroringWireJsonValue.Null)
                else -> if (c == '-' || c in '0'..'9') {
                    parseNumber()
                } else {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
            }
        }

        private fun parseLiteral(
            literal: String,
            value: MirroringWireJsonValue,
        ): MirroringWireJsonValue {
            if (!text.startsWith(literal, index)) {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            index += literal.length
            return value
        }

        private fun parseObject(depth: Int): MirroringWireJsonValue.Obj {
            if (depth > maxDepth) {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            index++
            skipWhitespace()
            val map = LinkedHashMap<String, MirroringWireJsonValue>()
            if (!atEnd() && text[index] == '}') {
                index++
                return MirroringWireJsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[index] != '"') {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                val key = parseString()
                skipWhitespace()
                if (atEnd() || text[index] != ':') {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                index++
                skipWhitespace()
                val value = parseValue(depth)
                if (map.containsKey(key)) {
                    throw MirroringWireFormatException(MirroringWireDecodeError.DUPLICATE_KEY)
                }
                map[key] = value
                skipWhitespace()
                if (atEnd()) {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return MirroringWireJsonValue.Obj(map)
                    }
                    else -> throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
            }
        }

        private fun parseArray(depth: Int): MirroringWireJsonValue.Arr {
            if (depth > maxDepth) {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            index++
            skipWhitespace()
            val list = ArrayList<MirroringWireJsonValue>()
            if (!atEnd() && text[index] == ']') {
                index++
                return MirroringWireJsonValue.Arr(list)
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue(depth))
                skipWhitespace()
                if (atEnd()) {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return MirroringWireJsonValue.Arr(list)
                    }
                    else -> throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
            }
        }

        private fun parseString(): String {
            index++
            val out = StringBuilder()
            while (true) {
                if (atEnd()) {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                val c = text[index++]
                if (c == '"') return out.toString()
                if (c < ' ') {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                if (atEnd()) {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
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
                        if (index + 4 > text.length) {
                            throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                        }
                        val code = text.substring(index, index + 4).toIntOrNull(16)
                            ?: throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                        index += 4
                        out.append(code.toChar())
                    }
                    else -> throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
            }
        }

        private fun parseNumber(): MirroringWireJsonValue.Num {
            val start = index
            if (text[index] == '-') index++
            if (atEnd()) {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            if (text[index] == '0') {
                index++
            } else if (text[index] in '1'..'9') {
                while (!atEnd() && text[index] in '0'..'9') index++
            } else {
                throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
            }
            if (!atEnd() && text[index] == '.') {
                index++
                if (atEnd() || text[index] !in '0'..'9') {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            if (!atEnd() && (text[index] == 'e' || text[index] == 'E')) {
                index++
                if (!atEnd() && (text[index] == '+' || text[index] == '-')) index++
                if (atEnd() || text[index] !in '0'..'9') {
                    throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_JSON)
                }
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            return MirroringWireJsonValue.Num(text.substring(start, index))
        }
    }
}

data class MirroringWireProbe(
    val probeId: String,
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val party: MirroringParty,
    val deviceId: String,
    val sequence: Long,
) {
    override fun toString(): String = "MirroringWireProbe(redacted)"
}

data class MirroringWireDecision(
    val probeId: String,
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val party: MirroringParty,
    val deviceId: String,
    val state: MirroringSessionState,
    val allowed: Boolean,
    val reason: String,
    val sequence: Long,
    val validForMillis: Int,
    val checkIntervalMillis: Int,
    val freshnessWasOverdue: Boolean,
    val stopLocal: Boolean,
    val clearFrame: Boolean,
    val stopCapture: Boolean,
    val autoRestart: Boolean,
) {
    override fun toString(): String = "MirroringWireDecision(redacted)"
}

data class MirroringWireError(
    val probeId: String,
    val code: String = "denied",
) {
    override fun toString(): String = "MirroringWireError(redacted)"
}

private val WIRE_PARTY_VALUES = setOf("tv", "ios")
private val WIRE_STATE_VALUES = setOf("pending_approval", "ready", "active", "stopped")
private val WIRE_REASON_VALUES = setOf(
    "active",
    "not_started",
    "stopped_by_tv",
    "stopped_by_ios",
    "device_locked",
    "permission_revoked",
    "authorization_revoked",
    "tv_disconnected",
    "ios_disconnected",
    "media_disconnected",
    "authorization_timeout",
)
private val WIRE_ERROR_CODES = setOf("denied")

private val PROBE_WIRE_KEYS = listOf(
    "protocolVersion",
    "type",
    "probeId",
    "sessionId",
    "ownerId",
    "roomId",
    "party",
    "deviceId",
    "sequence",
)
private val DECISION_WIRE_KEYS = listOf(
    "protocolVersion",
    "type",
    "probeId",
    "sessionId",
    "ownerId",
    "roomId",
    "party",
    "deviceId",
    "state",
    "allowed",
    "reason",
    "sequence",
    "validForMillis",
    "checkIntervalMillis",
    "freshnessWasOverdue",
    "stopLocal",
    "clearFrame",
    "stopCapture",
    "autoRestart",
)
private val ERROR_WIRE_KEYS = listOf("protocolVersion", "type", "probeId", "code")

private fun fail(code: MirroringWireDecodeError): Nothing =
    throw MirroringWireFormatException(code)

private fun parseFrameMap(frame: ByteArray): MirroringWireJsonValue.Obj {
    if (frame.size > MIRRORING_WIRE_MAX_FRAME_BYTES) fail(MirroringWireDecodeError.FRAME_TOO_LARGE)
    val text = strictUtf8(frame)
    val parsed = MirroringWireJson.parse(text, maxLength = MIRRORING_WIRE_MAX_FRAME_BYTES)
    return parsed as? MirroringWireJsonValue.Obj ?: fail(MirroringWireDecodeError.INVALID_SCHEMA)
}

private fun strictUtf8(bytes: ByteArray): String {
    val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return try {
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        throw MirroringWireFormatException(MirroringWireDecodeError.INVALID_UTF8)
    }
}

private fun requireKeys(
    obj: MirroringWireJsonValue.Obj,
    keys: List<String>,
) {
    if (obj.values.size != keys.size || obj.values.keys.toSet() != keys.toSet()) {
        fail(MirroringWireDecodeError.INVALID_SCHEMA)
    }
}

private fun reqStr(obj: MirroringWireJsonValue.Obj, key: String): String {
    val value = obj.values[key] as? MirroringWireJsonValue.Str
        ?: fail(MirroringWireDecodeError.INVALID_SCHEMA)
    return value.value
}

private fun reqBool(obj: MirroringWireJsonValue.Obj, key: String): Boolean {
    val value = obj.values[key] as? MirroringWireJsonValue.Bool
        ?: fail(MirroringWireDecodeError.INVALID_SCHEMA)
    return value.value
}

private fun reqInt(obj: MirroringWireJsonValue.Obj, key: String): Long {
    val value = obj.values[key] as? MirroringWireJsonValue.Num
        ?: fail(MirroringWireDecodeError.INVALID_SCHEMA)
    val raw = value.raw
    if (raw.contains('.') || raw.contains('e') || raw.contains('E')) {
        fail(MirroringWireDecodeError.INVALID_SCHEMA)
    }
    return raw.toLongOrNull() ?: fail(MirroringWireDecodeError.INVALID_FIELD)
}

private fun reqId(obj: MirroringWireJsonValue.Obj, key: String): String {
    val value = reqStr(obj, key)
    if (!isValidMirroringId(value)) fail(MirroringWireDecodeError.INVALID_FIELD)
    return value
}

private fun validateHeader(obj: MirroringWireJsonValue.Obj, expectedType: String) {
    if (reqStr(obj, "protocolVersion") != MIRRORING_WIRE_PROTOCOL_VERSION) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
    if (reqStr(obj, "type") != expectedType) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
}

private fun validateProbeMap(obj: MirroringWireJsonValue.Obj): MirroringWireProbe {
    requireKeys(obj, PROBE_WIRE_KEYS)
    validateHeader(obj, "mirroring.probe")
    val probeId = reqId(obj, "probeId")
    val sessionId = reqId(obj, "sessionId")
    val ownerId = reqId(obj, "ownerId")
    val roomId = reqId(obj, "roomId")
    val partyWire = reqStr(obj, "party")
    if (partyWire !in WIRE_PARTY_VALUES) fail(MirroringWireDecodeError.INVALID_FIELD)
    val party = MirroringParty.fromWire(partyWire) ?: fail(MirroringWireDecodeError.INVALID_FIELD)
    val deviceId = reqId(obj, "deviceId")
    val sequence = reqInt(obj, "sequence")
    if (sequence !in 1L..MIRRORING_WIRE_MAX_SEQUENCE) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
    return MirroringWireProbe(
        probeId = probeId,
        sessionId = sessionId,
        ownerId = ownerId,
        roomId = roomId,
        party = party,
        deviceId = deviceId,
        sequence = sequence,
    )
}

private fun validateDecisionMap(obj: MirroringWireJsonValue.Obj): MirroringWireDecision {
    requireKeys(obj, DECISION_WIRE_KEYS)
    validateHeader(obj, "mirroring.decision")
    val probeId = reqId(obj, "probeId")
    val sessionId = reqId(obj, "sessionId")
    val ownerId = reqId(obj, "ownerId")
    val roomId = reqId(obj, "roomId")
    val partyWire = reqStr(obj, "party")
    if (partyWire !in WIRE_PARTY_VALUES) fail(MirroringWireDecodeError.INVALID_FIELD)
    val party = MirroringParty.fromWire(partyWire) ?: fail(MirroringWireDecodeError.INVALID_FIELD)
    val deviceId = reqId(obj, "deviceId")
    val stateWire = reqStr(obj, "state")
    if (stateWire !in WIRE_STATE_VALUES) fail(MirroringWireDecodeError.INVALID_FIELD)
    val state = MirroringSessionState.fromWire(stateWire)
        ?: fail(MirroringWireDecodeError.INVALID_FIELD)
    val allowed = reqBool(obj, "allowed")
    val reason = reqStr(obj, "reason")
    if (reason !in WIRE_REASON_VALUES) fail(MirroringWireDecodeError.INVALID_FIELD)
    val sequence = reqInt(obj, "sequence")
    if (sequence !in 1L..MIRRORING_WIRE_MAX_SEQUENCE) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
    val validForMillis = reqInt(obj, "validForMillis")
    if (validForMillis !in 0L..MIRRORING_WIRE_MAX_VALID_FOR_MILLIS.toLong()) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
    val checkIntervalMillis = reqInt(obj, "checkIntervalMillis")
    if (checkIntervalMillis !in 1L..MIRRORING_WIRE_MAX_CHECK_INTERVAL_MILLIS.toLong()) {
        fail(MirroringWireDecodeError.INVALID_FIELD)
    }
    val freshnessWasOverdue = reqBool(obj, "freshnessWasOverdue")
    val stopLocal = reqBool(obj, "stopLocal")
    val clearFrame = reqBool(obj, "clearFrame")
    val stopCapture = reqBool(obj, "stopCapture")
    val autoRestart = reqBool(obj, "autoRestart")
    if (autoRestart) fail(MirroringWireDecodeError.INVALID_FIELD)
    if (allowed) {
        if (state != MirroringSessionState.ACTIVE ||
            reason != "active" ||
            stopLocal ||
            clearFrame ||
            stopCapture ||
            validForMillis < 1L
        ) {
            fail(MirroringWireDecodeError.INVALID_FIELD)
        }
    } else {
        if (state == MirroringSessionState.ACTIVE ||
            reason == "active" ||
            !(stopLocal && clearFrame && stopCapture) ||
            validForMillis != 0L
        ) {
            fail(MirroringWireDecodeError.INVALID_FIELD)
        }
    }
    return MirroringWireDecision(
        probeId = probeId,
        sessionId = sessionId,
        ownerId = ownerId,
        roomId = roomId,
        party = party,
        deviceId = deviceId,
        state = state,
        allowed = allowed,
        reason = reason,
        sequence = sequence,
        validForMillis = validForMillis.toInt(),
        checkIntervalMillis = checkIntervalMillis.toInt(),
        freshnessWasOverdue = freshnessWasOverdue,
        stopLocal = stopLocal,
        clearFrame = clearFrame,
        stopCapture = stopCapture,
        autoRestart = autoRestart,
    )
}

private fun validateErrorMap(obj: MirroringWireJsonValue.Obj): MirroringWireError {
    requireKeys(obj, ERROR_WIRE_KEYS)
    validateHeader(obj, "mirroring.error")
    val probeId = reqId(obj, "probeId")
    val code = reqStr(obj, "code")
    if (code !in WIRE_ERROR_CODES) fail(MirroringWireDecodeError.INVALID_FIELD)
    return MirroringWireError(probeId = probeId, code = code)
}

private fun jsonString(value: String): String {
    val out = StringBuilder(value.length + 2)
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
            else -> {
                if (c < ' ') {
                    out.append("\\u")
                    out.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(c)
                }
            }
        }
    }
    out.append('"')
    return out.toString()
}

private fun serializeJson(value: MirroringWireJsonValue): String = when (value) {
    is MirroringWireJsonValue.Obj -> {
        val builder = StringBuilder("{")
        var first = true
        for ((key, child) in value.values) {
            if (!first) builder.append(',')
            first = false
            builder.append(jsonString(key))
            builder.append(':')
            builder.append(serializeJson(child))
        }
        builder.append('}').toString()
    }
    is MirroringWireJsonValue.Arr ->
        value.values.joinToString(prefix = "[", postfix = "]", separator = ",") { serializeJson(it) }
    is MirroringWireJsonValue.Str -> jsonString(value.value)
    is MirroringWireJsonValue.Num -> value.raw
    is MirroringWireJsonValue.Bool -> if (value.value) "true" else "false"
    MirroringWireJsonValue.Null -> "null"
}

private fun serializeFrame(value: MirroringWireJsonValue.Obj): ByteArray {
    val bytes = serializeJson(value).toByteArray(StandardCharsets.UTF_8)
    if (bytes.size > MIRRORING_WIRE_MAX_FRAME_BYTES) {
        throw MirroringWireFormatException(MirroringWireDecodeError.FRAME_TOO_LARGE)
    }
    return bytes
}

private fun strValue(value: String): MirroringWireJsonValue = MirroringWireJsonValue.Str(value)
private fun boolValue(value: Boolean): MirroringWireJsonValue = MirroringWireJsonValue.Bool(value)
private fun intValue(value: Long): MirroringWireJsonValue = MirroringWireJsonValue.Num(value.toString())

object MirroringWire {
    fun encodeProbe(probe: MirroringWireProbe): ByteArray {
        val obj = LinkedHashMap<String, MirroringWireJsonValue>()
        obj["protocolVersion"] = strValue(MIRRORING_WIRE_PROTOCOL_VERSION)
        obj["type"] = strValue("mirroring.probe")
        obj["probeId"] = strValue(probe.probeId)
        obj["sessionId"] = strValue(probe.sessionId)
        obj["ownerId"] = strValue(probe.ownerId)
        obj["roomId"] = strValue(probe.roomId)
        obj["party"] = strValue(probe.party.wireValue)
        obj["deviceId"] = strValue(probe.deviceId)
        obj["sequence"] = intValue(probe.sequence)
        val map = MirroringWireJsonValue.Obj(obj)
        validateProbeMap(map)
        return serializeFrame(map)
    }

    fun decodeProbe(frame: ByteArray): MirroringWireProbe = validateProbeMap(parseFrameMap(frame))

    fun encodeDecision(decision: MirroringWireDecision): ByteArray {
        val obj = LinkedHashMap<String, MirroringWireJsonValue>()
        obj["protocolVersion"] = strValue(MIRRORING_WIRE_PROTOCOL_VERSION)
        obj["type"] = strValue("mirroring.decision")
        obj["probeId"] = strValue(decision.probeId)
        obj["sessionId"] = strValue(decision.sessionId)
        obj["ownerId"] = strValue(decision.ownerId)
        obj["roomId"] = strValue(decision.roomId)
        obj["party"] = strValue(decision.party.wireValue)
        obj["deviceId"] = strValue(decision.deviceId)
        obj["state"] = strValue(decision.state.wireValue)
        obj["allowed"] = boolValue(decision.allowed)
        obj["reason"] = strValue(decision.reason)
        obj["sequence"] = intValue(decision.sequence)
        obj["validForMillis"] = intValue(decision.validForMillis.toLong())
        obj["checkIntervalMillis"] = intValue(decision.checkIntervalMillis.toLong())
        obj["freshnessWasOverdue"] = boolValue(decision.freshnessWasOverdue)
        obj["stopLocal"] = boolValue(decision.stopLocal)
        obj["clearFrame"] = boolValue(decision.clearFrame)
        obj["stopCapture"] = boolValue(decision.stopCapture)
        obj["autoRestart"] = boolValue(decision.autoRestart)
        val map = MirroringWireJsonValue.Obj(obj)
        validateDecisionMap(map)
        return serializeFrame(map)
    }

    fun decodeDecision(frame: ByteArray): MirroringWireDecision = validateDecisionMap(parseFrameMap(frame))

    fun encodeError(error: MirroringWireError): ByteArray {
        val obj = LinkedHashMap<String, MirroringWireJsonValue>()
        obj["protocolVersion"] = strValue(MIRRORING_WIRE_PROTOCOL_VERSION)
        obj["type"] = strValue("mirroring.error")
        obj["probeId"] = strValue(error.probeId)
        obj["code"] = strValue(error.code)
        val map = MirroringWireJsonValue.Obj(obj)
        validateErrorMap(map)
        return serializeFrame(map)
    }

    fun decodeError(frame: ByteArray): MirroringWireError = validateErrorMap(parseFrameMap(frame))
}

class MirroringAuthenticatedReceiverBoundary(
    val binding: MirroringReceiverBinding,
) {
    init {
        require(isValidMirroringId(binding.sessionId)) { "invalid authenticated session binding" }
        require(isValidMirroringId(binding.ownerId)) { "invalid authenticated owner binding" }
        require(isValidMirroringId(binding.roomId)) { "invalid authenticated room binding" }
        require(isValidMirroringId(binding.tvDeviceId)) { "invalid authenticated device binding" }
    }

    override fun toString(): String = "MirroringAuthenticatedReceiverBoundary(redacted)"
}

enum class MirroringWireOfferRejection {
    FRAME_TOO_LARGE,
    INVALID_UTF8,
    INVALID_JSON,
    DUPLICATE_KEY,
    INVALID_SCHEMA,
    INVALID_FIELD,
    WRONG_SESSION,
    WRONG_OWNER,
    WRONG_ROOM,
    WRONG_DEVICE,
    WRONG_PARTY,
}

sealed interface MirroringWireProbeFrameResult {
    data class Encoded(
        val request: MirroringProbeRequest,
        val frame: ByteArray,
    ) : MirroringWireProbeFrameResult

    data class Rejected(val code: MirroringRejectionCode) : MirroringWireProbeFrameResult
}

sealed interface MirroringWireOfferResult {
    data class Offered(val result: MirroringDecisionResult) : MirroringWireOfferResult

    data class Rejected(val code: MirroringWireOfferRejection) : MirroringWireOfferResult
}

/**
 * Android receiver wire adapter. It requires an explicit authenticated
 * boundary, produces strict bounded probe frames and accepts decision frames
 * only through the real receiver controller/guard. It never carries media and
 * never opens an endpoint or network connection.
 */
class MirroringWireReceiverAdapter(
    val boundary: MirroringAuthenticatedReceiverBoundary,
    private val controller: MirroringReceiverController,
) {
    fun startSession(): MirroringSessionStartResult =
        controller.startSession(boundary.binding)

    fun prepareProbe(probeId: String): MirroringWireProbeFrameResult {
        return when (val prepared = controller.prepareProbe(probeId)) {
            is MirroringProbeRequestResult.Prepared -> {
                val request = prepared.request
                if (request.sessionId != boundary.binding.sessionId ||
                    request.ownerId != boundary.binding.ownerId ||
                    request.roomId != boundary.binding.roomId ||
                    request.party != MirroringParty.TV ||
                    request.deviceId != boundary.binding.tvDeviceId
                ) {
                    return MirroringWireProbeFrameResult.Rejected(
                        MirroringRejectionCode.WRONG_SESSION,
                    )
                }
                val frame = try {
                    MirroringWire.encodeProbe(
                        MirroringWireProbe(
                            probeId = request.probeId,
                            sessionId = request.sessionId,
                            ownerId = request.ownerId,
                            roomId = request.roomId,
                            party = request.party,
                            deviceId = request.deviceId,
                            sequence = request.sequence,
                        ),
                    )
                } catch (_: MirroringWireFormatException) {
                    return MirroringWireProbeFrameResult.Rejected(
                        MirroringRejectionCode.INVALID_PROBE,
                    )
                }
                MirroringWireProbeFrameResult.Encoded(request, frame)
            }
            is MirroringProbeRequestResult.Rejected -> MirroringWireProbeFrameResult.Rejected(
                prepared.code,
            )
        }
    }

    fun offerDecisionFrame(frame: ByteArray): MirroringWireOfferResult {
        val decoded = try {
            MirroringWire.decodeDecision(frame)
        } catch (error: MirroringWireFormatException) {
            return MirroringWireOfferResult.Rejected(
                MirroringWireOfferRejection.valueOf(error.code.name),
            )
        }
        val binding = boundary.binding
        if (decoded.sessionId != binding.sessionId) {
            return MirroringWireOfferResult.Rejected(MirroringWireOfferRejection.WRONG_SESSION)
        }
        if (decoded.ownerId != binding.ownerId) {
            return MirroringWireOfferResult.Rejected(MirroringWireOfferRejection.WRONG_OWNER)
        }
        if (decoded.roomId != binding.roomId) {
            return MirroringWireOfferResult.Rejected(MirroringWireOfferRejection.WRONG_ROOM)
        }
        if (decoded.deviceId != binding.tvDeviceId) {
            return MirroringWireOfferResult.Rejected(MirroringWireOfferRejection.WRONG_DEVICE)
        }
        if (decoded.party != MirroringParty.TV) {
            return MirroringWireOfferResult.Rejected(MirroringWireOfferRejection.WRONG_PARTY)
        }
        val decision = MirroringReceiverDecision(
            sessionId = decoded.sessionId,
            ownerId = decoded.ownerId,
            roomId = decoded.roomId,
            tvDeviceId = decoded.deviceId,
            party = decoded.party,
            state = decoded.state,
            allowed = decoded.allowed,
            sequence = decoded.sequence,
            validForSeconds = decoded.validForMillis / 1000.0,
            reason = decoded.reason,
            checkIntervalSeconds = decoded.checkIntervalMillis / 1000.0,
            stopLocal = decoded.stopLocal,
            clearFrame = decoded.clearFrame,
            stopCapture = decoded.stopCapture,
            freshnessWasOverdue = decoded.freshnessWasOverdue,
            autoRestart = decoded.autoRestart,
            probeId = decoded.probeId,
        )
        return MirroringWireOfferResult.Offered(controller.offerDecision(decision))
    }
}
