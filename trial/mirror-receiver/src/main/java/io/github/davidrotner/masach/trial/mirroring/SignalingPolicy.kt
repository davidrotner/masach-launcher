package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.mirroring.MirroringWireDecodeError
import io.github.davidrotner.masach.remote.mirroring.MirroringWireFormatException
import io.github.davidrotner.masach.remote.mirroring.MirroringWireJson
import io.github.davidrotner.masach.remote.mirroring.MirroringWireJsonValue
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

const val TRIAL_SIGNALING_PROTOCOL_VERSION: String = "3.0"
const val MAX_TRIAL_SDP_BYTES: Int = 32768
const val MAX_TRIAL_CANDIDATE_BYTES: Int = 1024
const val MAX_TRIAL_CANDIDATES_PER_PARTY: Int = 32
const val MAX_TRIAL_SIGNALING_JSON_BYTES: Int = 40960
const val MAX_TRIAL_CONTROL_JSON_BYTES: Int = 2048
const val MAX_TRIAL_CANDIDATE_REQUEST_BYTES: Int = 4096
const val MAX_TRIAL_SESSION_LIST_JSON_BYTES: Int = 131072
const val MAX_TRIAL_STATUS_JSON_BYTES: Int = 32768
const val MAX_TRIAL_SESSIONS: Int = 64
private const val MAX_SDP_LINE_BYTES: Int = 2048

class SignalingFormatException(
    val code: String,
) : RuntimeException("signaling_rejected:${code}")

data class SignalingCandidate(
    val candidate: String,
    val sdpMid: String?,
    val sdpMLineIndex: Int?,
) {
    override fun toString(): String = "SignalingCandidate(redacted)"
}

data class TrialSignalingPayload(
    val offer: String?,
    val answer: String?,
    val revision: Long,
    val iosCandidates: List<SignalingCandidate>,
    val tvCandidates: List<SignalingCandidate>,
) {
    override fun toString(): String = "TrialSignalingPayload(redacted)"
}

data class TrialSessionStatus(
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val tvDeviceId: String,
    val state: String,
    val tvPhysicalApproved: Boolean,
    val iosConsentGranted: Boolean,
    val canStart: Boolean,
    val mediaAllowed: Boolean,
    val stopRequired: Boolean,
    val clearFrame: Boolean,
    val stopCapture: Boolean,
    val stopReason: String?,
    val autoRestart: Boolean,
) {
    override fun toString(): String = "TrialSessionStatus(redacted)"
}

private val TRIAL_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,64}$")
private val CANDIDATE_FOUNDATION_REGEX = Regex("^[A-Za-z0-9+/_.-]{1,32}$")
private val CANDIDATE_MID_REGEX = Regex("^[A-Za-z0-9._:-]{1,32}$")
private val MDNS_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
private val UINT_REGEX = Regex("^[0-9]{1,10}$")
private val TOKEN_REGEX = Regex("^[A-Za-z0-9._-]{1,64}$")
private val ALLOWED_STATES = setOf("pending_approval", "ready", "active", "stopped")
private val ALLOWED_STOP_REASONS = setOf(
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
private val ALLOWED_CANDIDATE_EXTENSIONS = setOf("generation", "ufrag", "network-cost", "network-id")
private val FINGERPRINT_VALUES_REGEX = Regex("^[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){31}$")

object SignalingPolicy {

    fun isValidId(value: String?): Boolean = value != null && TRIAL_ID_REGEX.matches(value)

    private fun fail(code: String): Nothing = throw SignalingFormatException(code)

    private fun strictUtf8(bytes: ByteArray, maxBytes: Int): String {
        if (bytes.size > maxBytes) fail("FRAME_TOO_LARGE")
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) {
            fail("INVALID_UTF8")
        }
    }

    private fun checkSurrogates(value: String): Int {
        var bytes = 0
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char.isHighSurrogate()) {
                if (index + 1 >= value.length || !value[index + 1].isLowSurrogate()) {
                    fail("INVALID_FIELD")
                }
                bytes += 4
                index += 2
                continue
            }
            if (char.isLowSurrogate()) fail("INVALID_FIELD")
            bytes += when {
                char.code < 0x80 -> 1
                char.code < 0x800 -> 2
                else -> 3
            }
            index += 1
        }
        return bytes
    }

    private fun text(value: Any?, maxBytes: Int): String {
        val string = value as? String ?: fail("INVALID_FIELD")
        if (checkSurrogates(string) > maxBytes) fail("FIELD_TOO_LARGE")
        return string
    }

    private fun requireKeys(obj: MirroringWireJsonValue.Obj, keys: List<String>) {
        if (obj.values.size != keys.size || obj.values.keys.toSet() != keys.toSet()) {
            fail("INVALID_SCHEMA")
        }
    }

    private fun reqStr(obj: MirroringWireJsonValue.Obj, key: String): String {
        val value = obj.values[key] as? MirroringWireJsonValue.Str ?: fail("INVALID_FIELD")
        checkSurrogates(value.value)
        return value.value
    }

    private fun reqBool(obj: MirroringWireJsonValue.Obj, key: String): Boolean {
        val value = obj.values[key] as? MirroringWireJsonValue.Bool ?: fail("INVALID_FIELD")
        return value.value
    }

    private fun reqInt(obj: MirroringWireJsonValue.Obj, key: String): Long {
        val value = obj.values[key] as? MirroringWireJsonValue.Num ?: fail("INVALID_FIELD")
        if (value.raw.contains('.') || value.raw.contains('e') || value.raw.contains('E')) {
            fail("INVALID_FIELD")
        }
        return value.raw.toLongOrNull() ?: fail("INVALID_FIELD")
    }

    private fun parseObject(bytes: ByteArray, maxBytes: Int): MirroringWireJsonValue.Obj {
        val text = strictUtf8(bytes, maxBytes)
        val parsed = try {
            MirroringWireJson.parse(text, maxLength = maxBytes, maxDepth = 32)
        } catch (error: MirroringWireFormatException) {
            fail(error.code.name)
        }
        return parsed as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA")
    }

    private fun parseIpv4(address: String): ByteArray? {
        val parts = address.split('.')
        if (parts.size != 4) return null
        val out = ByteArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            if (part.length > 1 && part[0] == '0') return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            out[index] = value.toByte()
        }
        return out
    }

    private fun parseIpv6Groups(input: String): ByteArray? {
        if (input.isEmpty() || input.length > 45) return null
        if (!input.all {
                it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.'
            }
        ) {
            return null
        }
        val dottedIndex = input.lastIndexOf(':')
        var normalized = input
        if (input.contains('.')) {
            if (dottedIndex < 0) return null
            val ipv4 = parseIpv4(input.substring(dottedIndex + 1)) ?: return null
            val high = ((ipv4[0].toInt() and 0xff) shl 8) or (ipv4[1].toInt() and 0xff)
            val low = ((ipv4[2].toInt() and 0xff) shl 8) or (ipv4[3].toInt() and 0xff)
            normalized = input.substring(0, dottedIndex + 1) +
                high.toString(16) + ":" + low.toString(16)
        }
        fun parseHextets(part: String): List<Int>? {
            if (part.isEmpty()) return emptyList()
            val segments = part.split(':')
            if (segments.any { it.isEmpty() }) return null
            val result = ArrayList<Int>(segments.size)
            for (segment in segments) {
                if (segment.length > 4 || !segment.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                    return null
                }
                result += segment.toInt(16)
            }
            return result
        }
        val doubleColon = normalized.indexOf("::")
        val hextets: List<Int>
        if (doubleColon < 0) {
            hextets = parseHextets(normalized) ?: return null
            if (hextets.size != 8) return null
        } else {
            if (normalized.indexOf("::", doubleColon + 2) >= 0) return null
            val left = parseHextets(normalized.substring(0, doubleColon)) ?: return null
            val right = parseHextets(normalized.substring(doubleColon + 2)) ?: return null
            if (left.size + right.size > 7) return null
            val zeros = 8 - left.size - right.size
            hextets = left + List(zeros) { 0 } + right
        }
        val out = ByteArray(16)
        for (index in 0 until 8) {
            val value = hextets[index]
            out[index * 2] = ((value shr 8) and 0xff).toByte()
            out[index * 2 + 1] = (value and 0xff).toByte()
        }
        return out
    }

    fun isLocalCandidateAddress(address: String): Boolean {
        if (address.isEmpty() || address.length > 255) return false
        val lower = address.lowercase()
        if (lower.endsWith(".local")) {
            val host = lower.removeSuffix(".local")
            if (host.isEmpty()) return false
            val labels = host.split('.')
            if (labels.size > 8) return false
            return labels.all { MDNS_LABEL_REGEX.matches(it) }
        }
        if (address.contains(':')) {
            val bytes = parseIpv6Groups(address) ?: return false
            val first = bytes[0].toInt() and 0xff
            return first == 0xfc || first == 0xfd
        }
        val ipv4 = parseIpv4(address) ?: return false
        val a = ipv4[0].toInt() and 0xff
        val b = ipv4[1].toInt() and 0xff
        return a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)
    }

    fun validateCandidateLine(input: String): String {
        val value = text(input, MAX_TRIAL_CANDIDATE_BYTES)
        if (value.isEmpty() || value != value.trim()) fail("INVALID_CANDIDATE")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) fail("INVALID_CANDIDATE")
        val line = if (value.startsWith("a=")) value.substring(2) else value
        if (!line.startsWith("candidate:")) fail("INVALID_CANDIDATE")
        val tokens = line.split(Regex(" +"))
        if (tokens.size < 8) fail("INVALID_CANDIDATE")
        if (!tokens[0].startsWith("candidate:")) fail("INVALID_CANDIDATE")
        val foundation = tokens[0].removePrefix("candidate:")
        if (!CANDIDATE_FOUNDATION_REGEX.matches(foundation)) fail("INVALID_CANDIDATE")
        if (tokens[1] != "1") fail("UNSUPPORTED_CANDIDATE")
        if (tokens[2] != "udp" && tokens[2] != "UDP") fail("UNSUPPORTED_CANDIDATE")
        if (!UINT_REGEX.matches(tokens[3])) fail("INVALID_CANDIDATE")
        val priority = tokens[3].toLongOrNull() ?: fail("INVALID_CANDIDATE")
        if (priority <= 0 || priority > 2_147_483_647L) fail("INVALID_CANDIDATE")
        if (!isLocalCandidateAddress(tokens[4])) fail("UNSUPPORTED_CANDIDATE")
        if (!UINT_REGEX.matches(tokens[5])) fail("INVALID_CANDIDATE")
        val port = tokens[5].toIntOrNull() ?: fail("INVALID_CANDIDATE")
        if (port !in 1..65535) fail("INVALID_CANDIDATE")
        if (tokens[6] != "typ" || tokens[7] != "host") fail("UNSUPPORTED_CANDIDATE")
        val rest = tokens.drop(8)
        if (rest.size % 2 != 0) fail("INVALID_CANDIDATE")
        var index = 0
        while (index < rest.size) {
            val key = rest[index]
            val extensionValue = rest[index + 1]
            if (key !in ALLOWED_CANDIDATE_EXTENSIONS) fail("UNSUPPORTED_CANDIDATE")
            if (key == "ufrag") {
                if (!TOKEN_REGEX.matches(extensionValue)) fail("INVALID_CANDIDATE")
            } else if (!UINT_REGEX.matches(extensionValue)) {
                fail("INVALID_CANDIDATE")
            }
            index += 2
        }
        return line
    }

    fun validateCandidate(input: SignalingCandidate): SignalingCandidate {
        val line = validateCandidateLine(input.candidate)
        val mid = input.sdpMid
        if (mid != null) {
            if (mid.isEmpty() || !CANDIDATE_MID_REGEX.matches(mid)) fail("INVALID_FIELD")
        }
        val mlineIndex = input.sdpMLineIndex
        if (mlineIndex != null && mlineIndex != 0) fail("UNSUPPORTED_CANDIDATE")
        if (mid == null && mlineIndex == null) fail("INVALID_CANDIDATE")
        return SignalingCandidate(line, mid, mlineIndex)
    }

    private fun parseCandidateObject(obj: MirroringWireJsonValue.Obj): SignalingCandidate {
        requireKeys(obj, listOf("candidate", "sdpMid", "sdpMLineIndex"))
        val candidateValue = obj.values["candidate"] as? MirroringWireJsonValue.Str
            ?: fail("INVALID_FIELD")
        val candidate = candidateValue.value
        val mid = when (val value = obj.values["sdpMid"]) {
            MirroringWireJsonValue.Null -> null
            is MirroringWireJsonValue.Str -> value.value
            else -> fail("INVALID_FIELD")
        }
        val index = when (val value = obj.values["sdpMLineIndex"]) {
            MirroringWireJsonValue.Null -> null
            is MirroringWireJsonValue.Num -> {
                if (value.raw.contains('.') || value.raw.contains('e') || value.raw.contains('E')) {
                    fail("INVALID_FIELD")
                }
                val parsed = value.raw.toLongOrNull() ?: fail("INVALID_FIELD")
                if (parsed != 0L) fail("UNSUPPORTED_CANDIDATE")
                0
            }
            else -> fail("INVALID_FIELD")
        }
        return validateCandidate(SignalingCandidate(candidate, mid, index))
    }

    fun validateSdp(sdp: Any?, kind: String): String {
        if (kind != "offer" && kind != "answer") fail("INVALID_FIELD")
        val value = text(sdp, MAX_TRIAL_SDP_BYTES)
        if (value.isEmpty()) fail("INVALID_SDP")
        if (value.any { (it.code < 0x20 && it != '\r' && it != '\n' && it != '\t') || it.code == 0x7f }) {
            fail("INVALID_SDP")
        }
        var normalized = value.replace("\r\n", "\n")
        if (normalized.contains('\r')) fail("INVALID_SDP")
        val lines = normalized.split('\n')
        if (lines.isEmpty() || lines[0] != "v=0") fail("INVALID_SDP")
        if (lines.any { checkSurrogates(it) > MAX_SDP_LINE_BYTES }) fail("INVALID_SDP")
        for (prefix in listOf("o=", "s=", "t=")) {
            if (lines.none { it.startsWith(prefix) }) fail("INVALID_SDP")
        }
        val mediaLines = lines.filter { it.startsWith("m=") }
        if (mediaLines.size != 1 || !mediaLines[0].startsWith("m=video ")) fail("FORBIDDEN_MEDIA")
        for (line in lines) {
            if (line.startsWith("m=") && line != mediaLines[0]) fail("FORBIDDEN_MEDIA")
            if (line.startsWith("a=candidate")) {
                if (!line.startsWith("a=candidate:")) fail("INVALID_CANDIDATE")
                validateCandidateLine(line.substring(2))
            }
        }
        val candidateCount = lines.count { it.startsWith("a=candidate:") }
        if (candidateCount > MAX_TRIAL_CANDIDATES_PER_PARTY) fail("CANDIDATE_LIMIT")
        if (lines.none { it.startsWith("a=ice-ufrag:") }) fail("INVALID_SDP")
        if (lines.none { it.startsWith("a=ice-pwd:") }) fail("INVALID_SDP")
        val fingerprintLines = lines.filter { it.lowercase().startsWith("a=fingerprint:sha-256 ") }
        if (fingerprintLines.isEmpty()) fail("INVALID_SDP")
        for (line in fingerprintLines) {
            // Hash algorithm token is ASCII case-insensitive (like hub/JS);
            // fingerprint bytes stay strict 32 colon-separated hex octets.
            val value = line.substring("a=fingerprint:sha-256 ".length)
            if (!FINGERPRINT_VALUES_REGEX.matches(value)) fail("INVALID_SDP")
        }
        if (lines.any { it.startsWith("a=crypto:") }) fail("UNSUPPORTED_CANDIDATE")
        return value
    }

    /**
     * Receiver answers are sent with trickle candidates only through the
     * validated candidate endpoint, so any candidate lines WebRTC put into the
     * local SDP are removed before strict validation/upload.
     */
    fun sanitizeLocalAnswer(sdp: String): String {
        val normalized = sdp.replace("\r\n", "\n")
        val kept = normalized.split('\n').filter { !it.startsWith("a=candidate:") && !it.startsWith("a=candidate") && it.isNotEmpty() }
        val cleaned = kept.joinToString("\r\n") + "\r\n"
        validateSdp(cleaned, kind = "answer")
        return cleaned
    }

    private fun jsonString(value: String): String {
        checkSurrogates(value)
        val out = StringBuilder(value.length + 2)
        out.append('"')
        for (char in value) {
            when (char) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                else -> if (char.code < 0x20) {
                    out.append("\\u")
                    out.append(char.code.toString(16).padStart(4, '0'))
                } else {
                    out.append(char)
                }
            }
        }
        out.append('"')
        return out.toString()
    }

    private fun encodeBounded(text: String, maxBytes: Int): ByteArray {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size > maxBytes) fail("FRAME_TOO_LARGE")
        return bytes
    }

    fun encodeAnswerRequest(sdp: String): ByteArray {
        val validated = validateSdp(sdp, kind = "answer")
        val body = "{\"protocolVersion\":\"$TRIAL_SIGNALING_PROTOCOL_VERSION\"," +
            "\"type\":\"answer\",\"sdp\":${jsonString(validated)}}"
        return encodeBounded(body, MAX_TRIAL_SIGNALING_JSON_BYTES)
    }

    fun encodeCandidateRequest(candidate: SignalingCandidate): ByteArray {
        val validated = validateCandidate(candidate)
        val mid = validated.sdpMid?.let { jsonString(it) } ?: "null"
        val index = validated.sdpMLineIndex?.toString() ?: "null"
        val body = "{\"protocolVersion\":\"$TRIAL_SIGNALING_PROTOCOL_VERSION\"," +
            "\"candidate\":{\"candidate\":${jsonString(validated.candidate)}," +
            "\"sdpMid\":$mid,\"sdpMLineIndex\":$index}}"
        return encodeBounded(body, MAX_TRIAL_CANDIDATE_REQUEST_BYTES)
    }

    fun encodeProtocolOnly(): ByteArray =
        encodeBounded("{\"protocolVersion\":\"$TRIAL_SIGNALING_PROTOCOL_VERSION\"}", MAX_TRIAL_CONTROL_JSON_BYTES)

    fun encodePhysicalApproval(): ByteArray {
        val body = "{\"protocolVersion\":\"$TRIAL_SIGNALING_PROTOCOL_VERSION\"," +
            "\"physicalRemoteConfirmed\":true," +
            "\"approvalChannel\":\"physical_remote_local_modal\"}"
        return encodeBounded(body, MAX_TRIAL_CONTROL_JSON_BYTES)
    }

    fun parseSignalingPayload(
        bytes: ByteArray,
        maxBytes: Int = MAX_TRIAL_SIGNALING_JSON_BYTES,
    ): TrialSignalingPayload {
        val obj = parseObject(bytes, maxBytes)
        requireKeys(obj, listOf("protocolVersion", "offer", "answer", "revision", "iceCandidates"))
        if (reqStr(obj, "protocolVersion") != TRIAL_SIGNALING_PROTOCOL_VERSION) fail("INVALID_FIELD")
        val offer = when (val value = obj.values["offer"]) {
            MirroringWireJsonValue.Null -> null
            is MirroringWireJsonValue.Str -> validateSdp(value.value, kind = "offer")
            else -> fail("INVALID_FIELD")
        }
        val answer = when (val value = obj.values["answer"]) {
            MirroringWireJsonValue.Null -> null
            is MirroringWireJsonValue.Str -> validateSdp(value.value, kind = "answer")
            else -> fail("INVALID_FIELD")
        }
        val revision = reqInt(obj, "revision")
        if (revision < 0 || revision > Int.MAX_VALUE.toLong()) fail("INVALID_FIELD")
        val iceObj = obj.values["iceCandidates"] as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA")
        requireKeys(iceObj, listOf("ios", "tv"))
        fun parseList(name: String): List<SignalingCandidate> {
            val array = iceObj.values[name] as? MirroringWireJsonValue.Arr ?: fail("INVALID_SCHEMA")
            if (array.values.size > MAX_TRIAL_CANDIDATES_PER_PARTY) fail("CANDIDATE_LIMIT")
            return array.values.map { entry ->
                parseCandidateObject(entry as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA"))
            }
        }
        return TrialSignalingPayload(
            offer = offer,
            answer = answer,
            revision = revision,
            iosCandidates = parseList("ios"),
            tvCandidates = parseList("tv"),
        )
    }

    private fun parseStatusObject(obj: MirroringWireJsonValue.Obj): TrialSessionStatus {
        requireKeys(
            obj,
            listOf(
                "protocolVersion",
                "sessionId",
                "state",
                "tvPhysicalApproved",
                "iosConsentGranted",
                "canStart",
                "mediaAllowed",
                "stopRequired",
                "clearFrame",
                "stopCapture",
                "autoRestart",
                "stopReason",
                "tvDeviceId",
                "constraints",
                "identity",
            ),
        )
        if (reqStr(obj, "protocolVersion") != TRIAL_SIGNALING_PROTOCOL_VERSION) fail("INVALID_FIELD")
        val sessionId = reqStr(obj, "sessionId")
        if (!isValidId(sessionId)) fail("INVALID_FIELD")
        val state = reqStr(obj, "state")
        if (state !in ALLOWED_STATES) fail("INVALID_FIELD")
        val tvPhysicalApproved = reqBool(obj, "tvPhysicalApproved")
        val iosConsentGranted = reqBool(obj, "iosConsentGranted")
        val canStart = reqBool(obj, "canStart")
        val mediaAllowed = reqBool(obj, "mediaAllowed")
        val stopRequired = reqBool(obj, "stopRequired")
        val clearFrame = reqBool(obj, "clearFrame")
        val stopCapture = reqBool(obj, "stopCapture")
        val autoRestart = reqBool(obj, "autoRestart")
        if (autoRestart) fail("AUTO_RESTART_FORBIDDEN")
        val stopReason = when (val value = obj.values["stopReason"]) {
            MirroringWireJsonValue.Null -> null
            is MirroringWireJsonValue.Str -> {
                if (value.value !in ALLOWED_STOP_REASONS) fail("INVALID_FIELD")
                value.value
            }
            else -> fail("INVALID_FIELD")
        }
        val tvDeviceId = reqStr(obj, "tvDeviceId")
        if (!isValidId(tvDeviceId)) fail("INVALID_FIELD")
        val constraints = obj.values["constraints"] as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA")
        requireKeys(
            constraints,
            listOf(
                "directEncryptedHomeLan",
                "recording",
                "microphone",
                "camera",
                "hubTransportsMedia",
                "autoRestart",
            ),
        )
        if (!reqBool(constraints, "directEncryptedHomeLan") ||
            reqBool(constraints, "recording") ||
            reqBool(constraints, "microphone") ||
            reqBool(constraints, "camera") ||
            reqBool(constraints, "hubTransportsMedia") ||
            reqBool(constraints, "autoRestart")
        ) {
            fail("CONSTRAINTS_VIOLATION")
        }
        val identity = obj.values["identity"] as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA")
        requireKeys(identity, listOf("sessionId", "ownerId", "roomId", "party", "deviceId"))
        val identitySession = reqStr(identity, "sessionId")
        val ownerId = reqStr(identity, "ownerId")
        val roomId = reqStr(identity, "roomId")
        val party = reqStr(identity, "party")
        val deviceId = reqStr(identity, "deviceId")
        if (!isValidId(identitySession) || !isValidId(ownerId) || !isValidId(roomId) || !isValidId(deviceId)) {
            fail("INVALID_FIELD")
        }
        if (party != "tv") fail("WRONG_PARTY")
        if (identitySession != sessionId || deviceId != tvDeviceId) fail("WRONG_SESSION")
        return TrialSessionStatus(
            sessionId = sessionId,
            ownerId = ownerId,
            roomId = roomId,
            tvDeviceId = tvDeviceId,
            state = state,
            tvPhysicalApproved = tvPhysicalApproved,
            iosConsentGranted = iosConsentGranted,
            canStart = canStart,
            mediaAllowed = mediaAllowed,
            stopRequired = stopRequired,
            clearFrame = clearFrame,
            stopCapture = stopCapture,
            stopReason = stopReason,
            autoRestart = autoRestart,
        )
    }

    fun parseStatusPayload(bytes: ByteArray): TrialSessionStatus =
        parseStatusObject(parseObject(bytes, MAX_TRIAL_STATUS_JSON_BYTES))

    fun parseSessionList(bytes: ByteArray): List<TrialSessionStatus> {
        val obj = parseObject(bytes, MAX_TRIAL_SESSION_LIST_JSON_BYTES)
        requireKeys(obj, listOf("protocolVersion", "sessions"))
        if (reqStr(obj, "protocolVersion") != TRIAL_SIGNALING_PROTOCOL_VERSION) fail("INVALID_FIELD")
        val sessions = obj.values["sessions"] as? MirroringWireJsonValue.Arr ?: fail("INVALID_SCHEMA")
        if (sessions.values.size > MAX_TRIAL_SESSIONS) fail("INVALID_FIELD")
        return sessions.values.map { parseStatusObject(it as? MirroringWireJsonValue.Obj ?: fail("INVALID_SCHEMA")) }
    }
}

internal fun signalingWireDecodeName(error: MirroringWireDecodeError): String = error.name
