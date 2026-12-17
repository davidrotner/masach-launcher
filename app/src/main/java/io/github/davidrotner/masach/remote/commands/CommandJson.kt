package io.github.davidrotner.masach.remote.commands

import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * Strict, dependency-free JSON parser for commands. It rejects duplicate keys,
 * trailing data, ambiguous numbers and excessive nesting; it is independent of
 * Android's stubbed org.json used in JVM unit tests.
 */
internal sealed interface CommandJsonValue {
    data class Obj(val values: Map<String, CommandJsonValue>) : CommandJsonValue
    data class Arr(val values: List<CommandJsonValue>) : CommandJsonValue
    data class Str(val value: String) : CommandJsonValue
    data class Num(val raw: String) : CommandJsonValue
    data class Bool(val value: Boolean) : CommandJsonValue
    data object Null : CommandJsonValue
}

internal object CommandJson {
    private const val MAX_DEPTH = 32
    private const val MAX_LENGTH = 1_048_576

    fun parse(text: String): CommandJsonValue {
        if (text.length > MAX_LENGTH) throw CommandParseException(CommandParseFailure.INVALID_JSON)
        val parser = Parser(text)
        parser.skipWhitespace()
        val value = parser.parseValue(0)
        parser.skipWhitespace()
        if (!parser.atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
        return value
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun atEnd(): Boolean = index >= text.length

        fun skipWhitespace() {
            while (index < text.length && text[index] in " \t\r\n") index++
        }

        fun parseValue(depth: Int): CommandJsonValue {
            if (depth > MAX_DEPTH) throw CommandParseException(CommandParseFailure.INVALID_JSON)
            if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
            return when (val c = text[index]) {
                '{' -> parseObject(depth + 1)
                '[' -> parseArray(depth + 1)
                '"' -> CommandJsonValue.Str(parseString())
                't' -> parseLiteral("true", CommandJsonValue.Bool(true))
                'f' -> parseLiteral("false", CommandJsonValue.Bool(false))
                'n' -> parseLiteral("null", CommandJsonValue.Null)
                else -> if (c == '-' || c in '0'..'9') parseNumber() else {
                    throw CommandParseException(CommandParseFailure.INVALID_JSON)
                }
            }
        }

        private fun parseLiteral(literal: String, value: CommandJsonValue): CommandJsonValue {
            if (!text.startsWith(literal, index)) throw CommandParseException(CommandParseFailure.INVALID_JSON)
            index += literal.length
            return value
        }

        private fun parseObject(depth: Int): CommandJsonValue.Obj {
            index++
            skipWhitespace()
            val map = LinkedHashMap<String, CommandJsonValue>()
            if (!atEnd() && text[index] == '}') {
                index++
                return CommandJsonValue.Obj(map)
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || text[index] != '"') throw CommandParseException(CommandParseFailure.INVALID_JSON)
                val key = parseString()
                skipWhitespace()
                if (atEnd() || text[index] != ':') throw CommandParseException(CommandParseFailure.INVALID_JSON)
                index++
                skipWhitespace()
                val value = parseValue(depth)
                if (map.put(key, value) != null) throw CommandParseException(CommandParseFailure.INVALID_JSON)
                skipWhitespace()
                if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
                when (text[index]) {
                    ',' -> index++
                    '}' -> {
                        index++
                        return CommandJsonValue.Obj(map)
                    }
                    else -> throw CommandParseException(CommandParseFailure.INVALID_JSON)
                }
            }
        }

        private fun parseArray(depth: Int): CommandJsonValue.Arr {
            index++
            skipWhitespace()
            val list = ArrayList<CommandJsonValue>()
            if (!atEnd() && text[index] == ']') {
                index++
                return CommandJsonValue.Arr(list)
            }
            while (true) {
                skipWhitespace()
                list.add(parseValue(depth))
                skipWhitespace()
                if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
                when (text[index]) {
                    ',' -> index++
                    ']' -> {
                        index++
                        return CommandJsonValue.Arr(list)
                    }
                    else -> throw CommandParseException(CommandParseFailure.INVALID_JSON)
                }
            }
        }

        private fun parseString(): String {
            index++
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
                val c = text[index++]
                if (c == '"') return out.toString()
                if (c < ' ') throw CommandParseException(CommandParseFailure.INVALID_JSON)
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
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
                        if (index + 4 > text.length) throw CommandParseException(CommandParseFailure.INVALID_JSON)
                        val cp = text.substring(index, index + 4).toIntOrNull(16)
                            ?: throw CommandParseException(CommandParseFailure.INVALID_JSON)
                        index += 4
                        out.append(cp.toChar())
                    }
                    else -> throw CommandParseException(CommandParseFailure.INVALID_JSON)
                }
            }
        }

        private fun parseNumber(): CommandJsonValue.Num {
            val start = index
            if (text[index] == '-') index++
            if (atEnd()) throw CommandParseException(CommandParseFailure.INVALID_JSON)
            if (text[index] == '0') {
                index++
            } else if (text[index] in '1'..'9') {
                while (!atEnd() && text[index] in '0'..'9') index++
            } else {
                throw CommandParseException(CommandParseFailure.INVALID_JSON)
            }
            if (!atEnd() && text[index] == '.') {
                index++
                if (atEnd() || text[index] !in '0'..'9') throw CommandParseException(CommandParseFailure.INVALID_JSON)
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            if (!atEnd() && (text[index] == 'e' || text[index] == 'E')) {
                index++
                if (!atEnd() && (text[index] == '+' || text[index] == '-')) index++
                if (atEnd() || text[index] !in '0'..'9') throw CommandParseException(CommandParseFailure.INVALID_JSON)
                while (!atEnd() && text[index] in '0'..'9') index++
            }
            return CommandJsonValue.Num(text.substring(start, index))
        }
    }
}

object CommandWireParser {
    private val TS_LENGTH = 20..40

    fun parseServerMessage(text: String): ServerMessage {
        val root = objectValue(CommandJson.parse(text))
        return when (val type = root.requiredString("type")) {
            "command" -> parseCommand(root)
            "command.cancel" -> parseCancel(root)
            "update.command" -> parseUpdateCommand(root)
            else -> throw CommandParseException(CommandParseFailure.UNSUPPORTED_MESSAGE)
        }
    }

    /** Parses the closed HTTP `CommandRequest` body (no envelope/approvalMode). */
    fun parseCommandRequest(text: String): CommandRequestPayload {
        val root = objectValue(CommandJson.parse(text))
        requireExactKeys(root, setOf("protocolVersion", "requestId", "action", "params"))
        requireProtocol(root)
        val requestId = root.requiredOpaqueId("requestId")
        val action = parseAction(root.requiredString("action"))
        val params = parseCommandParams(action, root.requiredObject("params"), requireApprovalMode = false)
        return CommandRequestPayload(requestId, action, params)
    }

    /** Parses the closed owner-only HTTP `UpdateCommandRequest` body. */
    fun parseUpdateCommandRequest(text: String): UpdateCommandRequestPayload {
        val root = objectValue(CommandJson.parse(text))
        requireProtocol(root)
        val requestId = root.requiredOpaqueId("requestId")
        val action = UpdateAction.fromWire(root.requiredString("action"))
            ?: throw CommandParseException(CommandParseFailure.INVALID_ACTION)
        val mode = when (action) {
            UpdateAction.CHECK, UpdateAction.REQUEST_DOWNLOAD -> {
                requireExactKeys(root, setOf("protocolVersion", "requestId", "action"))
                null
            }
            UpdateAction.SET_MODE -> {
                requireExactKeys(root, setOf("protocolVersion", "requestId", "action", "mode"))
                UpdateMode.fromWire(root.requiredString("mode"))
                    ?: throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            }
        }
        return UpdateCommandRequestPayload(requestId, action, mode)
    }

    private fun parseCommand(root: Map<String, CommandJsonValue>): ServerMessage.Command {
        requireProtocol(root)
        val connectionId = root.requiredOpaqueId("connectionId")
        val targetInstanceId = root.requiredOpaqueId("targetInstanceId")
        val requestId = root.requiredOpaqueId("requestId")
        val sequence = root.requiredSequence("sequence")
        val issuedAt = root.requiredInstant("issuedAt")
        val expiresAt = root.requiredInstant("expiresAt")
        val role = root.requiredRole("role")
        val grantId = root.requiredOpaqueId("grantId")
        val action = parseAction(root.requiredString("action"))
        val params = parseCommandParams(action, root.requiredObject("params"), requireApprovalMode = true)
        requireBoundedExpiry(
            issuedAt,
            expiresAt,
            if (action == CommandAction.OPEN_LINK) {
                CommandContract.OPEN_LINK_COMMAND_MAX_EXPIRY
            } else {
                CommandContract.CLICK_COMMAND_MAX_EXPIRY
            },
        )
        return ServerMessage.Command(
            connectionId = connectionId,
            targetInstanceId = targetInstanceId,
            requestId = requestId,
            sequence = sequence,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            role = role,
            grantId = grantId,
            action = action,
            params = params,
        )
    }

    private fun parseCancel(root: Map<String, CommandJsonValue>): ServerMessage.Cancel {
        requireProtocol(root)
        val connectionId = root.requiredOpaqueId("connectionId")
        val requestId = root.requiredOpaqueId("requestId")
        val sequence = root.requiredSequence("sequence")
        val reason = CommandCancelReason.fromWire(root.requiredString("reason"))
            ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        val sentAt = root.requiredInstant("sentAt")
        return ServerMessage.Cancel(connectionId, requestId, sequence, reason, sentAt)
    }

    private fun parseUpdateCommand(root: Map<String, CommandJsonValue>): ServerMessage.UpdateCommand {
        requireProtocol(root)
        val connectionId = root.requiredOpaqueId("connectionId")
        val targetInstanceId = root.requiredOpaqueId("targetInstanceId")
        val requestId = root.requiredOpaqueId("requestId")
        val sequence = root.requiredSequence("sequence")
        val issuedAt = root.requiredInstant("issuedAt")
        val expiresAt = root.requiredInstant("expiresAt")
        val role = root.requiredRole("role")
        val grantId = root.requiredOpaqueId("grantId")
        val actionWire = root.requiredString("action")
        val action = UpdateAction.fromWire(actionWire)
            ?: throw CommandParseException(CommandParseFailure.INVALID_ACTION)
        val params = root.requiredObject("params")
        val mode: UpdateMode? = when (action) {
            UpdateAction.CHECK, UpdateAction.REQUEST_DOWNLOAD -> {
                requireExactKeys(params, emptySet())
                null
            }
            UpdateAction.SET_MODE -> {
                requireExactKeys(params, setOf("mode"))
                UpdateMode.fromWire(params.requiredString("mode"))
                    ?: throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            }
        }
        requireBoundedExpiry(issuedAt, expiresAt, CommandContract.UPDATE_COMMAND_MAX_EXPIRY)
        return ServerMessage.UpdateCommand(
            connectionId = connectionId,
            targetInstanceId = targetInstanceId,
            requestId = requestId,
            sequence = sequence,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            role = role,
            grantId = grantId,
            action = action,
            mode = mode,
        )
    }

    private fun parseCommandParams(
        action: CommandAction,
        params: Map<String, CommandJsonValue>,
        requireApprovalMode: Boolean,
    ): CommandParams = when (action) {
        CommandAction.NAV_LEFT,
        CommandAction.NAV_RIGHT,
        CommandAction.NAV_UP,
        CommandAction.NAV_DOWN,
        CommandAction.SELECT,
        CommandAction.BACK,
        CommandAction.STOP_PLAYBACK,
        -> {
            requireExactKeys(params, emptySet())
            CommandParams.Empty
        }
        CommandAction.OPEN_APP -> {
            requireExactKeys(params, setOf("packageId"))
            val packageId = params.requiredString("packageId")
            if (!CommandContract.isPackageName(packageId)) {
                throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            }
            CommandParams.OpenApp(packageId)
        }
        CommandAction.OPEN_LINK -> {
            val expected = if (requireApprovalMode) {
                setOf("url", "openMode", "approvalMode")
            } else {
                setOf("url", "openMode")
            }
            requireExactKeys(params, expected)
            val rawUrl = params.requiredString("url")
            val url = when (val result = LinkPolicy.validate(rawUrl)) {
                is LinkValidation.Valid -> result.url
                is LinkValidation.Rejected -> throw CommandParseException(
                    when (result.failure) {
                        LinkValidationFailure.INVALID -> CommandParseFailure.INVALID_LINK
                        LinkValidationFailure.FORBIDDEN_TARGET -> CommandParseFailure.FORBIDDEN_LINK_TARGET
                    },
                )
            }
            val mode = LinkMode.fromWire(params.requiredString("openMode"))
                ?: throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            val approval = if (requireApprovalMode) {
                LinkApprovalMode.fromWire(params.requiredString("approvalMode"))
                    ?: throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            } else {
                null
            }
            CommandParams.OpenLink(url, mode, approval)
        }
        CommandAction.FIELD_TYPE -> {
            requireExactKeys(params, setOf("fieldToken", "focusId", "text"))
            val token = LocalFieldToken.fromWire(params.requiredString("fieldToken"))
                ?: throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            val focusId = params.requiredString("focusId")
            if (!CommandContract.isOpaqueId(focusId)) {
                throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            }
            val text = params.requiredString("text")
            if (!CommandContract.isValidLocalFieldText(text)) {
                throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
            }
            CommandParams.FieldType(token, focusId, text)
        }
    }

    private fun parseAction(value: String): CommandAction =
        CommandAction.fromWire(value) ?: throw CommandParseException(CommandParseFailure.INVALID_ACTION)

    private fun requireProtocol(root: Map<String, CommandJsonValue>) {
        val version = root.requiredString("protocolVersion")
        if (version != CommandContract.PROTOCOL_VERSION) {
            throw CommandParseException(CommandParseFailure.UNSUPPORTED_PROTOCOL)
        }
    }

    private fun requireBoundedExpiry(issuedAt: Instant, expiresAt: Instant, max: Duration) {
        if (!expiresAt.isAfter(issuedAt)) throw CommandParseException(CommandParseFailure.EXPIRY_INVALID)
        val lifetime = try {
            Duration.between(issuedAt, expiresAt)
        } catch (_: ArithmeticException) {
            throw CommandParseException(CommandParseFailure.EXPIRY_INVALID)
        }
        if (lifetime > max) throw CommandParseException(CommandParseFailure.EXPIRY_TOO_LONG)
    }

    private fun requireExactKeys(map: Map<String, CommandJsonValue>, expected: Set<String>) {
        if (map.keys != expected) throw CommandParseException(CommandParseFailure.INVALID_PARAMS)
    }

    private fun objectValue(value: CommandJsonValue): Map<String, CommandJsonValue> =
        (value as? CommandJsonValue.Obj)?.values
            ?: throw CommandParseException(CommandParseFailure.INVALID_JSON)

    private fun Map<String, CommandJsonValue>.requiredString(name: String): String =
        (this[name] as? CommandJsonValue.Str)?.value
            ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)

    private fun Map<String, CommandJsonValue>.requiredObject(name: String): Map<String, CommandJsonValue> =
        (this[name] as? CommandJsonValue.Obj)?.values
            ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)

    private fun Map<String, CommandJsonValue>.requiredOpaqueId(name: String): String {
        val value = requiredString(name)
        if (!CommandContract.isOpaqueId(value)) throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        return value
    }

    private fun Map<String, CommandJsonValue>.requiredRole(name: String): CommandRole {
        val wire = requiredString(name)
        return CommandRole.fromWire(wire) ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)
    }

    private fun Map<String, CommandJsonValue>.requiredSequence(name: String): Int {
        val number = this[name] as? CommandJsonValue.Num
            ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        val raw = number.raw
        if (!Regex("^(0|[1-9][0-9]*)$").matches(raw)) {
            throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        }
        val value = raw.toLongOrNull() ?: throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        if (value !in 1..Int.MAX_VALUE) throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        return value.toInt()
    }

    private fun Map<String, CommandJsonValue>.requiredInstant(name: String): Instant {
        val raw = requiredString(name)
        if (raw.length !in TS_LENGTH) throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        return try {
            Instant.parse(raw)
        } catch (_: DateTimeParseException) {
            throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        } catch (_: ArithmeticException) {
            throw CommandParseException(CommandParseFailure.INVALID_FIELD)
        }
    }
}
