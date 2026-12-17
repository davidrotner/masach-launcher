package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection

internal sealed interface LocalProfileDecode {
    data class Valid(val profile: StoredProfile) : LocalProfileDecode
    data object Malformed : LocalProfileDecode
    data class UnsupportedSchema(val version: Long) : LocalProfileDecode
    data class UnknownFields(val fields: Set<String>) : LocalProfileDecode
}

/** Strict JSON codec for the local versioned profile document. */
internal object ProfileCodec {
    private val EXPECTED_KEYS = setOf(
        "schema",
        "wallpaperId",
        "motionEnabled",
        "selectionMode",
        "selectedPackages",
        "order",
        "nickname",
        "hiddenPackages",
        "roomName",
        "remoteWallpaperId",
        "remoteRevision",
        "remoteBaseline",
        "remoteAppliedReceipt",
        "personalWallpaperSelection",
        "recent",
    )
    private val SNAPSHOT_KEYS = setOf(
        "schema",
        "wallpaperId",
        "motionEnabled",
        "selectionMode",
        "selectedPackages",
        "order",
        "nickname",
        "hiddenPackages",
        "roomName",
        "remoteWallpaperId",
    )

    fun encodeLocal(profile: StoredProfile): String {
        val snapshot = profile.snapshot
        return buildString {
            append('{')
            appendSnapshotBody(snapshot)
            append(",\"recent\":").append(encodeArray(profile.recent))
            append(",\"remoteRevision\":").append(profile.remoteRevision)
            append(",\"remoteBaseline\":")
            val baseline = profile.remoteBaseline
            if (baseline == null) {
                append("null")
            } else {
                append('{')
                appendSnapshotBody(baseline)
                append('}')
            }
            append(",\"remoteAppliedReceipt\":")
            val receipt = profile.remoteAppliedReceipt
            if (receipt == null) {
                append("null")
            } else {
                append('{')
                append("\"requestId\":").append(encodeString(receipt.requestId))
                append(",\"operationFingerprint\":").append(encodeString(receipt.operationFingerprint))
                append(",\"revision\":").append(receipt.revision)
                append(",\"etag\":").append(encodeString(receipt.etag))
                append(",\"completedAt\":").append(encodeString(receipt.completedAt.toString()))
                append('}')
            }
            append(",\"personalWallpaperSelection\":")
            val selection = profile.personalWallpaperSelection
            if (selection == null) {
                append("null")
            } else {
                append('{')
                append("\"id\":").append(encodeString(selection.id))
                append(",\"sha256\":").append(encodeString(selection.sha256))
                append('}')
            }
            append('}')
        }
    }

    private fun StringBuilder.appendSnapshotBody(snapshot: ProfileSnapshot) {
        append("\"schema\":").append(snapshot.schemaVersion)
        append(",\"wallpaperId\":").append(encodeString(snapshot.wallpaperId))
        append(",\"motionEnabled\":").append(snapshot.motionEnabled)
        append(",\"selectionMode\":").append(encodeString(snapshot.selectionMode.wireValue))
        append(",\"selectedPackages\":").append(encodeArray(snapshot.selectedPackages.sorted()))
        append(",\"order\":").append(encodeArray(snapshot.order))
        append(",\"nickname\":").append(encodeString(snapshot.nickname))
        append(",\"hiddenPackages\":").append(encodeArray(snapshot.hiddenPackages.sorted()))
        append(",\"roomName\":").append(encodeString(snapshot.roomName))
        append(",\"remoteWallpaperId\":")
        val remoteWallpaper = snapshot.remoteWallpaperId
        if (remoteWallpaper == null) append("null") else append(encodeString(remoteWallpaper))
    }

    fun decodeLocal(raw: String): StoredProfile? =
        (decodeLocalDetailed(raw) as? LocalProfileDecode.Valid)?.profile

    fun decodeLocalDetailed(raw: String): LocalProfileDecode {
        val root = runCatching { JsonParser(raw).parse() }.getOrNull() as? Map<*, *>
            ?: return LocalProfileDecode.Malformed
        val schema = root["schema"] as? Long ?: return LocalProfileDecode.Malformed
        if (schema != ProfileSchema.CURRENT_VERSION.toLong()) {
            return LocalProfileDecode.UnsupportedSchema(schema)
        }
        val unknownFields = root.keys
            .mapNotNull { it as? String }
            .filterNot { it in EXPECTED_KEYS }
            .toSet()
        if (unknownFields.isNotEmpty()) {
            return LocalProfileDecode.UnknownFields(unknownFields)
        }
        val snapshot = snapshotFromMap(root) ?: return LocalProfileDecode.Malformed
        val recent = stringList(root["recent"]) ?: return LocalProfileDecode.Malformed
        val remoteRevision = if (root.containsKey("remoteRevision")) {
            val value = root["remoteRevision"] as? Long ?: return LocalProfileDecode.Malformed
            if (value < 0L) return LocalProfileDecode.Malformed
            value
        } else {
            0L
        }
        val remoteBaseline = if (!root.containsKey("remoteBaseline") || root["remoteBaseline"] == null) {
            null
        } else {
            val baselineMap = root["remoteBaseline"] as? Map<*, *> ?: return LocalProfileDecode.Malformed
            val unknownBaseline = baselineMap.keys
                .mapNotNull { it as? String }
                .filterNot { it in SNAPSHOT_KEYS }
                .toSet()
            if (unknownBaseline.isNotEmpty()) return LocalProfileDecode.Malformed
            val baseline = snapshotFromMap(baselineMap) ?: return LocalProfileDecode.Malformed
            if (ProfileValidator.validate(baseline).isNotEmpty()) return LocalProfileDecode.Malformed
            baseline
        }
        if (ProfileValidator.validate(snapshot).isNotEmpty()) return LocalProfileDecode.Malformed
        val remoteAppliedReceipt = if (
            !root.containsKey("remoteAppliedReceipt") || root["remoteAppliedReceipt"] == null
        ) {
            null
        } else {
            val receiptMap = root["remoteAppliedReceipt"] as? Map<*, *>
                ?: return LocalProfileDecode.Malformed
            val expectedReceiptKeys = setOf(
                "requestId", "operationFingerprint", "revision", "etag", "completedAt",
            )
            if (receiptMap.keys.mapNotNull { it as? String }.toSet() != expectedReceiptKeys ||
                receiptMap.size != expectedReceiptKeys.size
            ) {
                return LocalProfileDecode.Malformed
            }
            val requestId = receiptMap["requestId"] as? String ?: return LocalProfileDecode.Malformed
            val fingerprint = receiptMap["operationFingerprint"] as? String
                ?: return LocalProfileDecode.Malformed
            val revision = receiptMap["revision"] as? Long ?: return LocalProfileDecode.Malformed
            if (revision < 0L) return LocalProfileDecode.Malformed
            val etag = receiptMap["etag"] as? String ?: return LocalProfileDecode.Malformed
            if (etag != "\"masach-profile-v1:$revision:owner\"") return LocalProfileDecode.Malformed
            val completedAtRaw = receiptMap["completedAt"] as? String
                ?: return LocalProfileDecode.Malformed
            val completedAt = runCatching { java.time.Instant.parse(completedAtRaw) }.getOrNull()
                ?: return LocalProfileDecode.Malformed
            RemoteAppliedReceipt(requestId, fingerprint, revision, etag, completedAt)
        }
        val personalWallpaperSelection = if (
            !root.containsKey("personalWallpaperSelection") ||
            root["personalWallpaperSelection"] == null
        ) {
            null
        } else {
            val selectionMap = root["personalWallpaperSelection"] as? Map<*, *>
                ?: return LocalProfileDecode.Malformed
            val expectedSelectionKeys = setOf("id", "sha256")
            if (selectionMap.keys.mapNotNull { it as? String }.toSet() != expectedSelectionKeys ||
                selectionMap.size != expectedSelectionKeys.size
            ) {
                return LocalProfileDecode.Malformed
            }
            val id = selectionMap["id"] as? String ?: return LocalProfileDecode.Malformed
            val sha = selectionMap["sha256"] as? String ?: return LocalProfileDecode.Malformed
            try {
                PersonalWallpaperSelection(id = id, sha256 = sha)
            } catch (_: IllegalArgumentException) {
                return LocalProfileDecode.Malformed
            }
        }
        return LocalProfileDecode.Valid(
            StoredProfile(
                snapshot = snapshot,
                recent = recent,
                personalWallpaperSelection = personalWallpaperSelection,
                remoteRevision = remoteRevision,
                remoteBaseline = remoteBaseline,
                remoteAppliedReceipt = remoteAppliedReceipt,
            ),
        )
    }

    private fun snapshotFromMap(root: Map<*, *>): ProfileSnapshot? {
        val schema = (root["schema"] as? Long)?.toInt() ?: return null
        val wallpaperId = root["wallpaperId"] as? String ?: return null
        val motionEnabled = root["motionEnabled"] as? Boolean ?: return null
        val selectionMode = (root["selectionMode"] as? String)
            ?.let(SelectionMode::fromWire)
            ?: return null
        val selectedPackages = stringList(root["selectedPackages"])
            ?: return null
        val order = stringList(root["order"]) ?: return null
        val nickname = root["nickname"] as? String ?: return null
        val hiddenPackages = if (root.containsKey("hiddenPackages")) {
            (stringList(root["hiddenPackages"]) ?: return null).toSet()
        } else {
            emptySet()
        }
        val roomName = if (root.containsKey("roomName")) {
            root["roomName"] as? String ?: return null
        } else {
            ""
        }
        val remoteWallpaperId = if (root.containsKey("remoteWallpaperId")) {
            when (val value = root["remoteWallpaperId"]) {
                null -> null
                is String -> value
                else -> return null
            }
        } else {
            null
        }
        return ProfileSnapshot(
            schemaVersion = schema,
            wallpaperId = wallpaperId,
            motionEnabled = motionEnabled,
            selectionMode = selectionMode,
            selectedPackages = selectedPackages.toSet(),
            order = order,
            nickname = nickname,
            hiddenPackages = hiddenPackages,
            roomName = roomName,
            remoteWallpaperId = remoteWallpaperId,
        )
    }

    private fun stringList(value: Any?): List<String>? {
        val list = value as? List<*> ?: return null
        return list.map { item -> item as? String ?: return null }
    }

    private fun encodeArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ",") { encodeString(it) }

    private fun encodeString(value: String): String = buildString {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u")
                    append(HEX[(ch.code shr 12) and 0xF])
                    append(HEX[(ch.code shr 8) and 0xF])
                    append(HEX[(ch.code shr 4) and 0xF])
                    append(HEX[ch.code and 0xF])
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private const val HEX = "0123456789abcdef"
}

private class JsonParser(private val text: String) {
    private var index = 0

    fun parse(): Any? {
        val value = parseValue()
        skipWhitespace()
        if (index != text.length) fail()
        return value
    }

    private fun parseValue(): Any? {
        skipWhitespace()
        if (index >= text.length) fail()
        return when (val ch = text[index]) {
            '{' -> parseObject()
            '[' -> parseArray()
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
                null
            }
            '-', in '0'..'9' -> parseInteger()
            else -> fail()
        }
    }

    private fun parseObject(): Map<String, Any?> {
        expect('{')
        val result = LinkedHashMap<String, Any?>()
        skipWhitespace()
        if (peek('}')) {
            index++
            return result
        }
        while (true) {
            skipWhitespace()
            if (index >= text.length || text[index] != '"') fail()
            val key = parseString()
            skipWhitespace()
            expect(':')
            val value = parseValue()
            if (result.containsKey(key)) fail()
            result[key] = value
            skipWhitespace()
            when {
                peek(',') -> index++
                peek('}') -> {
                    index++
                    return result
                }
                else -> fail()
            }
        }
    }

    private fun parseArray(): List<Any?> {
        expect('[')
        val result = ArrayList<Any?>()
        skipWhitespace()
        if (peek(']')) {
            index++
            return result
        }
        while (true) {
            result.add(parseValue())
            skipWhitespace()
            when {
                peek(',') -> index++
                peek(']') -> {
                    index++
                    return result
                }
                else -> fail()
            }
        }
    }

    private fun parseString(): String {
        expect('"')
        val builder = StringBuilder()
        while (true) {
            if (index >= text.length) fail()
            val ch = text[index++]
            when {
                ch == '"' -> return builder.toString()
                ch == '\\' -> {
                    if (index >= text.length) fail()
                    when (val escaped = text[index++]) {
                        '"' -> builder.append('"')
                        '\\' -> builder.append('\\')
                        '/' -> builder.append('/')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'u' -> {
                            if (index + 4 > text.length) fail()
                            var code = 0
                            repeat(4) {
                                val digit = hexValue(text[index++])
                                if (digit < 0) fail()
                                code = code * 16 + digit
                            }
                            builder.append(code.toChar())
                        }
                        else -> fail()
                    }
                }
                ch.code < 0x20 -> fail()
                else -> builder.append(ch)
            }
        }
    }

    private fun hexValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'f' -> ch - 'a' + 10
        in 'A'..'F' -> ch - 'A' + 10
        else -> -1
    }

    private fun parseInteger(): Long {
        val start = index
        if (peek('-')) index++
        if (index >= text.length || text[index] !in '0'..'9') fail()
        if (text[index] == '0') {
            index++
        } else {
            while (index < text.length && text[index] in '0'..'9') index++
        }
        if (index < text.length && (text[index] == '.' || text[index] == 'e' || text[index] == 'E')) fail()
        return text.substring(start, index).toLongOrNull() ?: fail()
    }

    private fun expectLiteral(literal: String) {
        if (index + literal.length > text.length ||
            text.substring(index, index + literal.length) != literal
        ) {
            fail()
        }
        index += literal.length
    }

    private fun expect(ch: Char) {
        if (index >= text.length || text[index] != ch) fail()
        index++
    }

    private fun peek(ch: Char): Boolean = index < text.length && text[index] == ch

    private fun skipWhitespace() {
        while (index < text.length && text[index] in " \t\r\n") index++
    }

    private fun fail(): Nothing = throw IllegalArgumentException("Malformed profile JSON at $index")
}
