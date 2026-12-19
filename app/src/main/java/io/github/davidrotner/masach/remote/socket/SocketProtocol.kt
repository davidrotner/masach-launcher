package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandContract
import io.github.davidrotner.masach.remote.commands.CommandParseException
import io.github.davidrotner.masach.remote.commands.CommandParseFailure
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.CommandWireParser
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingJsonException
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.profile.ProfileCommit
import io.github.davidrotner.masach.remote.profile.ProfileContract
import io.github.davidrotner.masach.remote.profile.ProfileEditableFields
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.profile.ProfileResultStatus
import io.github.davidrotner.masach.remote.screenshots.ScreenshotContract
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRejection
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultStatus
import io.github.davidrotner.masach.remote.transfers.TransferFormatException
import io.github.davidrotner.masach.remote.transfers.TransferWire
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferFormatException
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferWire
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Duration
import java.time.Instant

enum class ClientErrorCode(val wire: String) {
    INVALID_MESSAGE("invalid_message"),
    UNKNOWN_TYPE("unknown_type"),
    STALE_INSTANCE("stale_instance"),
    OUT_OF_ORDER("out_of_order"),
    SEQUENCE_CONFLICT("sequence_conflict"),
    DECODE_ERROR("decode_error"),
}

/**
 * Strict, bounded parser for hub-to-TV WSS text frames.
 *
 * The existing [CommandWireParser] remains the single closed-command parser;
 * this layer adds the welcome/heartbeat/pairing/revocation/error envelopes and
 * maps every malformed input to a redacted [SocketParseException]. Raw JSON,
 * URLs, package names and server error text are never included in failures.
 */
object SocketWireParser {
    private val VERIFICATION_NUMBER = Regex("^[0-9]{6}$")
    private val INTEGER = Regex("^(0|[1-9][0-9]*)$")
    private val SERVER_ERROR_HEBREW = mapOf(
        ServerErrorMessageCode.INVALID_MESSAGE to "ההודעה שהתקבלה אינה תקינה בפרוטוקול.",
        ServerErrorMessageCode.UNKNOWN_TYPE to "סוג ההודעה אינו מוכר בפרוטוקול.",
        ServerErrorMessageCode.UNKNOWN_ACTION to "הפעולה אינה מותרת בפרוטוקול זה.",
        ServerErrorMessageCode.STALE_INSTANCE to "ההודעה שייכת להפעלה שאינה פעילה.",
        ServerErrorMessageCode.OUT_OF_ORDER to "ההודעה הגיעה מחוץ לסדר הפרוטוקול.",
        ServerErrorMessageCode.SEQUENCE_CONFLICT to "סדר הפקודות אינו תואם.",
        ServerErrorMessageCode.RATE_LIMITED to "השרת מגביל את קצב הבקשות.",
        ServerErrorMessageCode.INTERNAL_ERROR to "השרת נתקל בשגיאה פנימית.",
    )

    fun parseServerMessage(
        text: String,
        receivedAt: Instant = Instant.EPOCH,
    ): SocketServerMessage {
        if (text.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            throw SocketParseException(SocketParseFailure.MESSAGE_TOO_LARGE)
        }
        val root = objectRoot(text)
        val type = root.requiredString("type")
        requireProtocol(root)
        return when (type) {
            "hello.ack" -> SocketServerMessage.Ack(parseHelloAck(root))
            "hello.reject" -> SocketServerMessage.Reject(parseHelloReject(root))
            "heartbeat.ack" -> SocketServerMessage.Heartbeat(parseHeartbeatAck(root))
            "command", "command.cancel", "update.command" -> parseClosedCommand(text)
            "profile.commit" -> SocketServerMessage.ProfileCommit(parseProfileCommit(root))
            "screenshot.request" -> SocketServerMessage.ScreenshotRequestMessage(parseScreenshotRequest(root))
            "transfer.ready", "transfer.approval_required" -> {
                val videoEvent = try {
                    VideoTransferWire.parseServerEventIfVideo(text)
                } catch (_: VideoTransferFormatException) {
                    throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                }
                if (videoEvent != null) {
                    SocketServerMessage.VideoTransfer(videoEvent)
                } else {
                    val event = try {
                        TransferWire.parseServerEvent(text)
                    } catch (_: TransferFormatException) {
                        throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                    }
                    SocketServerMessage.Transfer(event)
                }
            }
            "pairing.pending" -> SocketServerMessage.PairingPending(parsePairingPending(root, receivedAt))
            "revoked" -> SocketServerMessage.Revoked(parseRevoked(root))
            "error" -> SocketServerMessage.ServerError(parseServerError(root))
            else -> throw SocketParseException(SocketParseFailure.UNSUPPORTED_MESSAGE)
        }
    }

    private fun parseClosedCommand(text: String): SocketServerMessage {
        return try {
            when (val message = CommandWireParser.parseServerMessage(text)) {
                is ServerMessage.Command -> SocketServerMessage.Command(message)
                is ServerMessage.Cancel -> SocketServerMessage.Cancel(message)
                is ServerMessage.UpdateCommand -> SocketServerMessage.UpdateCommand(message)
            }
        } catch (error: CommandParseException) {
            throw SocketParseException(mapFailure(error.reason))
        }
    }

    private fun mapFailure(failure: CommandParseFailure): SocketParseFailure = when (failure) {
        CommandParseFailure.INVALID_JSON -> SocketParseFailure.INVALID_JSON
        CommandParseFailure.UNSUPPORTED_MESSAGE -> SocketParseFailure.UNSUPPORTED_MESSAGE
        CommandParseFailure.UNSUPPORTED_PROTOCOL -> SocketParseFailure.UNSUPPORTED_PROTOCOL
        CommandParseFailure.INVALID_FIELD -> SocketParseFailure.INVALID_FIELD
        CommandParseFailure.INVALID_ACTION -> SocketParseFailure.INVALID_ACTION
        CommandParseFailure.INVALID_PARAMS -> SocketParseFailure.INVALID_PARAMS
        CommandParseFailure.INVALID_LINK -> SocketParseFailure.INVALID_LINK
        CommandParseFailure.FORBIDDEN_LINK_TARGET -> SocketParseFailure.FORBIDDEN_LINK_TARGET
        CommandParseFailure.EXPIRY_INVALID -> SocketParseFailure.EXPIRY_INVALID
        CommandParseFailure.EXPIRY_TOO_LONG -> SocketParseFailure.EXPIRY_TOO_LONG
    }

    private fun parseHelloAck(root: Map<String, JsonValue>): HelloAck {
        val supported = parseVersionRange(root.requiredObject("supportedProtocol"))
        val negotiated = root.requiredString("negotiatedProtocol")
        if (negotiated != SocketContract.PROTOCOL_VERSION || !supported.supports(negotiated)) {
            throw SocketParseException(SocketParseFailure.UNSUPPORTED_PROTOCOL)
        }
        val connectionId = root.requiredOpaqueId("connectionId")
        val deviceId = root.requiredOpaqueId("deviceId")
        val instanceId = root.requiredOpaqueId("instanceId")
        val serverTime = root.requiredInstant("serverTime")
        val heartbeatInterval = root.requiredConstLong("heartbeatIntervalMs", SocketContract.HEARTBEAT_INTERVAL_MS)
        val heartbeatTimeout = root.requiredConstLong("heartbeatTimeoutMs", SocketContract.HEARTBEAT_TIMEOUT_MS)
        val commandExpiry = root.requiredConstLong("commandExpiryMs", SocketContract.COMMAND_EXPIRY_MS)
        val openLinkExpiry = root.requiredConstLong("openLinkExpiryMs", SocketContract.OPEN_LINK_EXPIRY_MS)
        val updateExpiry = root.requiredConstLong("updateCommandExpiryMs", SocketContract.UPDATE_COMMAND_EXPIRY_MS)
        val dedupeWindow = root.requiredConstLong("dedupeWindowMs", SocketContract.DEDUPE_WINDOW_MS)
        val capsObject = root.requiredObject("hubCapabilities")
        val caps = LinkedHashMap<String, Boolean>()
        for (name in HUB_CAPABILITIES) {
            val value = capsObject[name] as? JsonValue.Bool
                ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
            if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
            caps[name] = true
        }
        // Optional for v1 compatibility with older hubs; present values must be true.
        val appCatalog = when (val value = capsObject["appCatalog"]) {
            null -> false
            is JsonValue.Bool -> {
                if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                caps["appCatalog"] = true
                true
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val profileAtomicCommit = when (val value = capsObject["profileAtomicCommit"]) {
            null -> false
            is JsonValue.Bool -> {
                if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                caps["profileAtomicCommit"] = true
                true
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val hubLocalFieldTyping = when (val value = capsObject["localFieldTyping"]) {
            null -> false
            is JsonValue.Bool -> {
                if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                caps["localFieldTyping"] = true
                true
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val hubHomeScreenshot = when (val value = capsObject["homeScreenshot"]) {
            null -> false
            is JsonValue.Bool -> {
                if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                caps["homeScreenshot"] = true
                true
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val hubTransfers = when (val value = capsObject["transfers"]) {
            null -> false
            is JsonValue.Bool -> {
                if (!value.value) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                caps["transfers"] = true
                true
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return HelloAck(
            connectionId = connectionId,
            deviceId = deviceId,
            instanceId = instanceId,
            negotiatedProtocol = negotiated,
            supportedProtocol = supported,
            serverTime = serverTime,
            heartbeatIntervalMs = heartbeatInterval,
            heartbeatTimeoutMs = heartbeatTimeout,
            commandExpiryMs = commandExpiry,
            openLinkExpiryMs = openLinkExpiry,
            updateCommandExpiryMs = updateExpiry,
            dedupeWindowMs = dedupeWindow,
            hubCapabilities = caps,
            appCatalog = appCatalog,
            profileAtomicCommit = profileAtomicCommit,
            hubLocalFieldTyping = hubLocalFieldTyping,
            hubHomeScreenshot = hubHomeScreenshot,
            hubTransfers = hubTransfers,
        )
    }

    private fun parseScreenshotRequest(root: Map<String, JsonValue>): ScreenshotRequest {
        val connectionId = root.requiredOpaqueId("connectionId")
        val targetInstanceId = root.requiredOpaqueId("targetInstanceId")
        val requestId = root.requiredOpaqueId("requestId")
        val issuedAt = root.requiredInstant("issuedAt")
        val expiresAt = root.requiredInstant("expiresAt")
        if (!expiresAt.isAfter(issuedAt)) throw SocketParseException(SocketParseFailure.EXPIRY_INVALID)
        val lifetime = try {
            Duration.between(issuedAt, expiresAt)
        } catch (_: ArithmeticException) {
            throw SocketParseException(SocketParseFailure.EXPIRY_INVALID)
        }
        if (lifetime.toMillis() > ScreenshotContract.APPROVAL_TIMEOUT_MS) {
            throw SocketParseException(SocketParseFailure.EXPIRY_TOO_LONG)
        }
        val role = CommandRole.fromWire(root.requiredString("role"))
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (role != CommandRole.ROOM_OWNER) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val grantId = root.requiredOpaqueId("grantId")
        val approvalMode = root.requiredString("approvalMode")
        if (approvalMode != ScreenshotContract.APPROVAL_MODE && approvalMode != ScreenshotContract.OWNER_MODE) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val captureScope = root.requiredString("captureScope")
        if (captureScope != ScreenshotContract.CAPTURE_SCOPE) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val format = root.requiredString("format")
        if (format != ScreenshotContract.FORMAT) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val maxBytesLong = root.requiredNonNegativeLong("maxBytes")
        if (maxBytesLong !in 1L..ScreenshotContract.MAX_BYTES.toLong()) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return try {
            ScreenshotRequest(
                connectionId = connectionId,
                targetInstanceId = targetInstanceId,
                requestId = requestId,
                issuedAt = issuedAt,
                expiresAt = expiresAt,
                role = role,
                grantId = grantId,
                approvalMode = approvalMode,
                captureScope = captureScope,
                format = format,
                maxBytes = maxBytesLong.toInt(),
            )
        } catch (_: IllegalArgumentException) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
    }

    private fun parseProfileCommit(root: Map<String, JsonValue>): ProfileCommit {
        val connectionId = root.requiredOpaqueId("connectionId")
        val targetInstanceId = root.requiredOpaqueId("targetInstanceId")
        val requestId = root.requiredOpaqueId("requestId")
        val issuedAt = root.requiredInstant("issuedAt")
        val expiresAt = root.requiredInstant("expiresAt")
        if (!expiresAt.isAfter(issuedAt)) {
            throw SocketParseException(SocketParseFailure.EXPIRY_INVALID)
        }
        val lifetime = try {
            Duration.between(issuedAt, expiresAt)
        } catch (_: ArithmeticException) {
            throw SocketParseException(SocketParseFailure.EXPIRY_INVALID)
        }
        if (lifetime.toMillis() > ProfileContract.COMMIT_EXPIRY_MS) {
            throw SocketParseException(SocketParseFailure.EXPIRY_TOO_LONG)
        }
        val expectedRevision = root.requiredNonNegativeLong("expectedRevision")
        val expectedEtag = root.requiredString("expectedEtag")
        if (expectedEtag != ProfileContract.ownerEtag(expectedRevision)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val profile = root.requiredObject("profile")
        val expectedKeys = setOf(
            "schemaVersion", "selectionMode", "order", "hidden",
            "wallpaperId", "motionEnabled", "nickname", "roomName",
        )
        if (profile.keys != expectedKeys) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val schemaVersion = profile.requiredNonNegativeLong("schemaVersion")
        if (schemaVersion > Int.MAX_VALUE) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val selectionMode = SelectionMode.fromWire(profile.requiredString("selectionMode"))
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val order = profile.requiredStringArray("order")
        val hidden = profile.requiredStringArray("hidden")
        val wallpaperId = profile.requiredString("wallpaperId")
        val motionEnabled = profile.requiredBoolean("motionEnabled")
        val nickname = profile.requiredString("nickname")
        val roomName = profile.requiredString("roomName")
        return ProfileCommit(
            connectionId = connectionId,
            targetInstanceId = targetInstanceId,
            requestId = requestId,
            issuedAt = issuedAt,
            expiresAt = expiresAt,
            expectedRevision = expectedRevision,
            expectedEtag = expectedEtag,
            profile = ProfileEditableFields(
                schemaVersion = schemaVersion.toInt(),
                selectionMode = selectionMode,
                order = order,
                hidden = hidden,
                wallpaperId = wallpaperId,
                motionEnabled = motionEnabled,
                nickname = nickname,
                roomName = roomName,
            ),
        )
    }

    private fun parseHelloReject(root: Map<String, JsonValue>): ProtocolMismatchInfo {
        val code = root.requiredString("code")
        if (code != "protocol_version_mismatch") throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val supported = parseVersionRange(root.requiredObject("supportedProtocol"))
        val message = root.requiredString("message")
        if (message.isEmpty() || message.length > 240 ||
            message.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val supportCode = root.requiredString("supportCode")
        if (!SocketContract.isSupportCode(supportCode)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return ProtocolMismatchInfo(
            code = code,
            supportedProtocol = supported,
            supportCode = supportCode,
        )
    }

    private fun parseHeartbeatAck(root: Map<String, JsonValue>): HeartbeatAck {
        val deviceId = root.requiredOpaqueId("deviceId")
        val serverTime = root.requiredInstant("serverTime")
        val revision = root.requiredNonNegativeLong("acknowledgedStateRevision")
        return HeartbeatAck(deviceId, serverTime, revision)
    }

    private fun parsePairingPending(
        root: Map<String, JsonValue>,
        receivedAt: Instant,
    ): PairingPendingEvent {
        val sessionId = root.requiredOpaqueId("pairingSessionId")
        val claim = root.requiredObject("claim")
        val claimId = claim.requiredOpaqueId("claimId")
        val roleWire = claim.requiredString("requestedRole")
        val role = PairingRole.fromWire(roleWire)
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val room = claim.requiredObject("room")
        val roomId = room.requiredOpaqueId("id")
        val roomName = room.requiredString("name")
        if (roomName.length !in 1..64 || roomName.any { it.code < 0x20 || it.code == 0x7F }) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val verification = claim.requiredString("verificationNumber")
        if (!VERIFICATION_NUMBER.matches(verification)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val status = claim.requiredString("status")
        if (status != "pending_physical_approval") {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val expiresAt = claim.requiredInstant("expiresAt")
        return PairingPendingEvent(
            pairingSessionId = sessionId,
            claimId = claimId,
            requestedRole = role,
            roomId = roomId,
            roomName = roomName,
            verificationNumber = verification,
            status = status,
            expiresAt = expiresAt,
            receivedAt = receivedAt,
        )
    }

    private fun parseRevoked(root: Map<String, JsonValue>): RevokedEvent {
        val scope = root.requiredString("scope")
        if (scope != "device") throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val reason = root.requiredString("reason")
        if (reason !in setOf("owner_revoked", "console_revoked", "server_reset")) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val revokedAt = root.requiredInstant("revokedAt")
        return RevokedEvent(RevocationReason.fromWire(reason), revokedAt, scope)
    }

    private fun parseServerError(root: Map<String, JsonValue>): SocketServerError {
        val code = ServerErrorMessageCode.fromWire(root.requiredString("code"))
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val message = root.requiredString("message")
        if (message.isEmpty() || message.length > 240 ||
            message.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val supportCode = root.requiredString("supportCode")
        if (!SocketContract.isSupportCode(supportCode)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val fatal = root.requiredBoolean("fatal")
        val retryValue = root["retryAfterMs"]
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val retryAfterMs = when (retryValue) {
            JsonValue.Null -> null
            is JsonValue.Num -> {
                if (!INTEGER.matches(retryValue.raw)) {
                    throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                }
                val value = retryValue.raw.toLongOrNull()
                    ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                if (value !in 0..60_000) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
                value.toInt()
            }
            else -> throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return SocketServerError(
            code = code,
            fatal = fatal,
            retryAfterMs = retryAfterMs,
            supportCode = supportCode,
            hebrewMessage = SERVER_ERROR_HEBREW[code]!!,
        )
    }

    private fun objectRoot(text: String): Map<String, JsonValue> {
        val value = try {
            PairingJson.parse(text)
        } catch (_: PairingJsonException) {
            throw SocketParseException(SocketParseFailure.INVALID_JSON)
        } catch (_: RuntimeException) {
            throw SocketParseException(SocketParseFailure.INVALID_JSON)
        }
        return (value as? JsonValue.Obj)?.values
            ?: throw SocketParseException(SocketParseFailure.INVALID_JSON)
    }

    private fun requireProtocol(root: Map<String, JsonValue>) {
        val version = root.requiredString("protocolVersion")
        if (version != SocketContract.PROTOCOL_VERSION) {
            throw SocketParseException(SocketParseFailure.UNSUPPORTED_PROTOCOL)
        }
    }

    private fun parseVersionRange(obj: Map<String, JsonValue>): ProtocolVersionRange {
        val min = obj.requiredString("min")
        val max = obj.requiredString("max")
        return try {
            ProtocolVersionRange(min, max)
        } catch (_: IllegalArgumentException) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
    }

    private fun Map<String, JsonValue>.requiredString(name: String): String =
        (this[name] as? JsonValue.Str)?.value
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)

    private fun Map<String, JsonValue>.requiredObject(name: String): Map<String, JsonValue> =
        (this[name] as? JsonValue.Obj)?.values
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)

    private fun Map<String, JsonValue>.requiredStringArray(name: String): List<String> {
        val values = (this[name] as? JsonValue.Arr)?.values
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (values.size > ProfileContract.MAX_ITEMS) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return values.map { item ->
            (item as? JsonValue.Str)?.value
                ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
    }

    private fun Map<String, JsonValue>.requiredBoolean(name: String): Boolean =
        (this[name] as? JsonValue.Bool)?.value
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)

    private fun Map<String, JsonValue>.requiredOpaqueId(name: String): String {
        val value = requiredString(name)
        if (!SocketContract.isOpaqueId(value)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return value
    }

    private fun Map<String, JsonValue>.requiredInstant(name: String): Instant =
        SocketContract.parseTimestamp(requiredString(name))
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)

    private fun Map<String, JsonValue>.requiredNonNegativeLong(name: String): Long {
        val number = this[name] as? JsonValue.Num
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (!INTEGER.matches(number.raw)) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val value = number.raw.toLongOrNull()
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (value < 0) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        return value
    }

    private fun Map<String, JsonValue>.requiredConstLong(name: String, expected: Long): Long {
        val value = requiredNonNegativeLong(name)
        if (value != expected) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        return value
    }

    private val HUB_CAPABILITIES = listOf(
        "commandBroker",
        "openLinkRelay",
        "profileEtags",
        "updateCommands",
        "grantRevocation",
    )
}

/** Builders for every client-to-hub WSS text frame; output is strict compact UTF-8 JSON. */
object SocketMessages {
    fun helloJson(
        deviceId: String,
        instanceId: String,
        app: TvVersionInfo,
        capabilities: TvDeviceCapabilities,
        stateRevision: Long,
        sentAt: Instant,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        require(stateRevision >= 0) { "stateRevision" }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("hello"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "supportedProtocol" to versionRangeJson(),
            "instanceId" to JsonValue.Str(instanceId),
            "deviceId" to JsonValue.Str(deviceId),
            "app" to appJson(app),
            "capabilities" to capabilitiesJson(capabilities),
            "stateRevision" to numberJson(stateRevision),
            "sentAt" to JsonValue.Str(sentAt.toString()),
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun stateJson(
        deviceId: String,
        instanceId: String,
        state: TvDeviceState,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("state"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "state" to stateJsonValue(state),
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun heartbeatJson(
        deviceId: String,
        instanceId: String,
        sentAt: Instant,
        stateRevision: Long,
        lastAppliedSequence: Int,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        require(stateRevision >= 0) { "stateRevision" }
        require(lastAppliedSequence >= 0) { "lastAppliedSequence" }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("heartbeat"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "sentAt" to JsonValue.Str(sentAt.toString()),
            "stateRevision" to numberJson(stateRevision),
            "lastAppliedSequence" to numberJson(lastAppliedSequence.toLong()),
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun commandResultJson(
        deviceId: String,
        instanceId: String,
        terminal: CommandTerminal,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        val resultValue: JsonValue = when (terminal.status) {
            TerminalStatus.APPLIED -> {
                val detail = terminal.result
                    ?: throw IllegalArgumentException("applied_result_required")
                val map = linkedMapOf<String, JsonValue>(
                    "outcome" to JsonValue.Str(detail.outcome.wire),
                    "disposition" to if (detail.disposition != null) {
                        JsonValue.Str(detail.disposition.wire)
                    } else {
                        JsonValue.Null
                    },
                    "handedOff" to JsonValue.Bool(detail.handedOff),
                )
                JsonValue.Obj(map)
            }
            else -> JsonValue.Null
        }
        val rejectionValue: JsonValue = when (terminal.status) {
            TerminalStatus.REJECTED -> {
                val rejection = terminal.rejection
                    ?: throw IllegalArgumentException("rejected_rejection_required")
                JsonValue.Obj(
                    linkedMapOf(
                        "code" to JsonValue.Str(rejection.code.wire),
                        "retryable" to JsonValue.Bool(rejection.retryable),
                    )
                )
            }
            else -> JsonValue.Null
        }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("command.result"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "requestId" to JsonValue.Str(terminal.requestId),
            "sequence" to numberJson(terminal.sequence.toLong()),
            "status" to JsonValue.Str(terminal.status.wire),
            "completedAt" to JsonValue.Str(terminal.completedAt.toString()),
            "duplicate" to JsonValue.Bool(terminal.duplicate),
            "result" to resultValue,
            "rejection" to rejectionValue,
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun updateResultJson(
        deviceId: String,
        instanceId: String,
        terminal: UpdateTerminal,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        val rejectionValue: JsonValue = if (terminal.status == TerminalStatus.REJECTED) {
            val rejection = terminal.rejection
                ?: throw IllegalArgumentException("rejected_rejection_required")
            JsonValue.Obj(
                linkedMapOf(
                    "code" to JsonValue.Str(rejection.code.wire),
                    "retryable" to JsonValue.Bool(rejection.retryable),
                )
            )
        } else {
            JsonValue.Null
        }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("update.result"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "requestId" to JsonValue.Str(terminal.requestId),
            "sequence" to numberJson(terminal.sequence.toLong()),
            "action" to JsonValue.Str(terminal.action.wire),
            "status" to JsonValue.Str(terminal.status.wire),
            "completedAt" to JsonValue.Str(terminal.completedAt.toString()),
            "duplicate" to JsonValue.Bool(terminal.duplicate),
            "rejection" to rejectionValue,
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun profileResultJson(
        deviceId: String,
        instanceId: String,
        result: ProfileResult,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        require(SocketContract.isOpaqueId(result.requestId)) { "requestId" }
        val rejectionValue: JsonValue = if (result.status == ProfileResultStatus.REJECTED) {
            val rejection = result.rejection
                ?: throw IllegalArgumentException("rejected requires rejection")
            JsonValue.Obj(
                linkedMapOf(
                    "code" to JsonValue.Str(rejection.code.wire),
                    "retryable" to JsonValue.Bool(rejection.retryable),
                )
            )
        } else {
            JsonValue.Null
        }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str(ProfileContract.RESULT_MESSAGE_TYPE),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "requestId" to JsonValue.Str(result.requestId),
            "status" to JsonValue.Str(result.status.wire),
            "completedAt" to JsonValue.Str(result.completedAt.toString()),
            "duplicate" to JsonValue.Bool(result.duplicate),
            "revision" to numberJson(result.revision),
            "etag" to JsonValue.Str(result.etag),
            "rejection" to rejectionValue,
        )
        val text = PairingJson.stringify(JsonValue.Obj(root))
        if (text.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            throw SocketParseException(SocketParseFailure.MESSAGE_TOO_LARGE)
        }
        return text
    }

    fun appCatalogJson(
        deviceId: String,
        instanceId: String,
        catalogRevision: Int,
        reportedAt: Instant,
        visibleApps: List<TvCatalogApp>,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        if (catalogRevision < 0) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (!SocketContract.isTimestamp(reportedAt.toString())) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        if (visibleApps.size > SocketContract.MAX_CATALOG_APPS) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val seen = HashSet<String>(visibleApps.size)
        for (app in visibleApps) {
            if (!CommandContract.isPackageName(app.packageId) ||
                !SocketContract.isCatalogLabel(app.label) ||
                !seen.add(app.packageId)
            ) {
                throw SocketParseException(SocketParseFailure.INVALID_FIELD)
            }
        }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("app.catalog"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "catalogRevision" to JsonValue.Num(catalogRevision.toString(), catalogRevision.toDouble()),
            "reportedAt" to JsonValue.Str(reportedAt.toString()),
            "visibleApps" to JsonValue.Arr(
                visibleApps.map { app ->
                    JsonValue.Obj(
                        linkedMapOf(
                            "packageId" to JsonValue.Str(app.packageId),
                            "label" to JsonValue.Str(app.label),
                        )
                    )
                }
            ),
        )
        val text = PairingJson.stringify(JsonValue.Obj(root))
        if (text.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            throw SocketParseException(SocketParseFailure.MESSAGE_TOO_LARGE)
        }
        return text
    }

    private val ICON_DATA_URI = Regex("^data:image/png;base64,[A-Za-z0-9+/]+={0,2}$")
    const val MAX_ICON_DATA_URI = 24576

    fun appIconJson(deviceId: String, instanceId: String, packageId: String, icon: String): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        if (!CommandContract.isPackageName(packageId) || icon.length > MAX_ICON_DATA_URI ||
            !ICON_DATA_URI.matches(icon)
        ) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        return PairingJson.stringify(JsonValue.Obj(linkedMapOf(
            "type" to JsonValue.Str("app.icon"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "packageId" to JsonValue.Str(packageId),
            "icon" to JsonValue.Str(icon),
        )))
    }

    fun screenshotResultJson(
        deviceId: String,
        instanceId: String,
        result: ScreenshotResultMessage,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        if (result.deviceId != deviceId || result.instanceId != instanceId) {
            throw IllegalArgumentException("result_identity_mismatch")
        }
        val rejectionValue: JsonValue = when (val rejection = result.rejection) {
            null -> JsonValue.Null
            else -> JsonValue.Obj(
                linkedMapOf(
                    "code" to JsonValue.Str(rejection.code.wire),
                    "retryable" to JsonValue.Bool(rejection.retryable),
                )
            )
        }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("screenshot.result"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "requestId" to JsonValue.Str(result.requestId),
            "status" to JsonValue.Str(result.status.wire),
            "completedAt" to JsonValue.Str(result.completedAt.toString()),
            "duplicate" to JsonValue.Bool(result.duplicate),
            "rejection" to rejectionValue,
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun screenshotResultJson(result: ScreenshotResultMessage): String =
        screenshotResultJson(result.deviceId, result.instanceId, result)

    fun updateStateJson(
        deviceId: String,
        instanceId: String,
        updateStateJson: String,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        val value = try {
            PairingJson.parse(updateStateJson)
        } catch (_: PairingJsonException) {
            throw SocketParseException(SocketParseFailure.INVALID_JSON)
        }
        val obj = (value as? JsonValue.Obj)?.values
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        validateUpdateStateShape(obj)
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("update.state"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "updateState" to JsonValue.Obj(obj),
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    fun clientErrorJson(
        deviceId: String,
        instanceId: String,
        code: ClientErrorCode,
        fatal: Boolean,
    ): String {
        require(SocketContract.isOpaqueId(deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
        val root = linkedMapOf<String, JsonValue>(
            "type" to JsonValue.Str("error"),
            "protocolVersion" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "deviceId" to JsonValue.Str(deviceId),
            "instanceId" to JsonValue.Str(instanceId),
            "code" to JsonValue.Str(code.wire),
            "fatal" to JsonValue.Bool(fatal),
        )
        return PairingJson.stringify(JsonValue.Obj(root))
    }

    private fun validateUpdateStateShape(obj: Map<String, JsonValue>) {
        val required = listOf(
            "schemaVersion",
            "revision",
            "updatedAt",
            "installPolicy",
            "installed",
            "autoUpdate",
            "lastCheck",
            "availableUpdate",
            "download",
            "install",
            "verification",
        )
        if (!obj.keys.containsAll(required)) throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val schemaVersion = obj["schemaVersion"] as? JsonValue.Num
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (schemaVersion.raw != "1") throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        val revision = obj["revision"] as? JsonValue.Num
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (!Regex("^(0|[1-9][0-9]*)$").matches(revision.raw)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val updatedAt = (obj["updatedAt"] as? JsonValue.Str)?.value
            ?: throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        if (!SocketContract.isTimestamp(updatedAt)) {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
        val policy = (obj["installPolicy"] as? JsonValue.Str)?.value
        if (policy != "tv_physical_remote_only") {
            throw SocketParseException(SocketParseFailure.INVALID_FIELD)
        }
    }

    private fun versionRangeJson(): JsonValue = JsonValue.Obj(
        linkedMapOf(
            "min" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
            "max" to JsonValue.Str(SocketContract.PROTOCOL_VERSION),
        )
    )

    private fun appJson(app: TvVersionInfo): JsonValue = JsonValue.Obj(
        linkedMapOf(
            "versionName" to JsonValue.Str(app.versionName),
            "versionCode" to numberJson(app.versionCode.toLong()),
            "channel" to JsonValue.Str(app.channel),
            "gitRevision" to (app.gitRevision?.let { JsonValue.Str(it) } ?: JsonValue.Null),
        )
    )

    private fun capabilitiesJson(capabilities: TvDeviceCapabilities): JsonValue = JsonValue.Obj(
        linkedMapOf(
            "supportedActions" to JsonValue.Arr(
                io.github.davidrotner.masach.remote.commands.CommandAction.values()
                    .filter { it in capabilities.supportedActions }
                    .map { JsonValue.Str(it.wire) }
            ),
            "link" to JsonValue.Obj(
                linkedMapOf(
                    "serviceAppRouting" to JsonValue.Bool(capabilities.link.serviceAppRouting),
                    "builtInPlayer" to JsonValue.Bool(capabilities.link.builtInPlayer),
                    "externalBrowser" to JsonValue.Bool(capabilities.link.externalBrowser),
                    "headPreflight" to JsonValue.Bool(capabilities.link.headPreflight),
                    "rangePreflight" to JsonValue.Bool(capabilities.link.rangePreflight),
                )
            ),
            "updates" to JsonValue.Obj(
                linkedMapOf(
                    "supported" to JsonValue.Bool(capabilities.updates.supported),
                    "modes" to JsonValue.Arr(
                        UpdateMode.values()
                            .filter { it in capabilities.updates.modes }
                            .map { JsonValue.Str(it.wire) }
                    ),
                    "tvOnlyInstallApproval" to JsonValue.Bool(true),
                )
            ),
            "profile" to JsonValue.Obj(
                linkedMapOf<String, JsonValue>(
                    "etag" to JsonValue.Bool(capabilities.profile.etag),
                    "revision" to JsonValue.Bool(capabilities.profile.revision),
                ).apply {
                    if (capabilities.profile.atomicCommit) {
                        put("atomicCommit", JsonValue.Bool(true))
                    }
                }
            ),
        ).apply {
            if (capabilities.localFieldTyping.supported) {
                put(
                    "localFieldTyping",
                    JsonValue.Obj(
                        linkedMapOf(
                            "supported" to JsonValue.Bool(true),
                            "fieldTokens" to JsonValue.Arr(
                                LocalFieldToken.values()
                                    .filter { it in capabilities.localFieldTyping.fieldTokens }
                                    .map { JsonValue.Str(it.wire) }
                            ),
                            "maxTextLength" to numberJson(capabilities.localFieldTyping.maxTextLength.toLong()),
                        )
                    ),
                )
            }
            if (capabilities.homeScreenshot.supported) {
                val shot = capabilities.homeScreenshot
                put(
                    "homeScreenshot",
                    JsonValue.Obj(
                        linkedMapOf(
                            "supported" to JsonValue.Bool(true),
                            "format" to JsonValue.Str(shot.format),
                            "maxBytes" to numberJson(shot.maxBytes.toLong()),
                            "maxWidth" to numberJson(shot.maxWidth.toLong()),
                            "maxHeight" to numberJson(shot.maxHeight.toLong()),
                            "requiresPhysicalApprovalPerCapture" to JsonValue.Bool(shot.requiresPhysicalApprovalPerCapture),
                            "homeWindowOnly" to JsonValue.Bool(true),
                        )
                    ),
                )
            }
            if (capabilities.transfers.supported || capabilities.transfers.images || capabilities.transfers.video) {
                val transfers = capabilities.transfers
                put(
                    "transfers",
                    JsonValue.Obj(
                        linkedMapOf(
                            "supported" to JsonValue.Bool(transfers.supported),
                            "images" to JsonValue.Bool(transfers.images),
                            "video" to JsonValue.Bool(transfers.video),
                        )
                    ),
                )
            }
        }
    )

    private fun stateJsonValue(state: TvDeviceState): JsonValue = JsonValue.Obj(
        linkedMapOf(
            "stateRevision" to numberJson(state.stateRevision),
            "reportedAt" to JsonValue.Str(state.reportedAt.toString()),
            "foreground" to JsonValue.Str(state.foreground.wire),
            "remote" to JsonValue.Obj(
                linkedMapOf(
                    "status" to JsonValue.Str(state.remote.status.wire),
                    "acceptingCommands" to JsonValue.Bool(state.remote.acceptingCommands),
                    "reason" to (state.remote.reason?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                )
            ),
            "playback" to JsonValue.Obj(
                linkedMapOf(
                    "status" to JsonValue.Str(state.playback.status.wire),
                    "route" to (state.playback.route?.let { JsonValue.Str(it.wire) } ?: JsonValue.Null),
                    "requestId" to (state.playback.requestId?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    "errorCode" to (state.playback.errorCode?.let { JsonValue.Str(it) } ?: JsonValue.Null),
                    "firstFrameAt" to (state.playback.firstFrameAt?.let { JsonValue.Str(it.toString()) } ?: JsonValue.Null),
                    "updatedAt" to JsonValue.Str(state.playback.updatedAt.toString()),
                )
            ),
            "localApproval" to JsonValue.Obj(
                linkedMapOf(
                    "active" to JsonValue.Bool(state.localApproval.active),
                    "kind" to (state.localApproval.kind?.let { JsonValue.Str(it.wire) } ?: JsonValue.Null),
                )
            ),
            "profileRevision" to numberJson(state.profileRevision),
            "capabilities" to capabilitiesJson(state.capabilities),
        ).apply {
            if (state.profileLocked) put("profileLocked", JsonValue.Bool(true))
            val field = state.localField
            if (field != null) {
                put(
                    "localField",
                    JsonValue.Obj(
                        linkedMapOf(
                            "token" to JsonValue.Str(field.token.wire),
                            "focusId" to JsonValue.Str(field.focusId),
                        )
                    ),
                )
            } else if (state.capabilities.localFieldTyping.supported) {
                put("localField", JsonValue.Null)
            }
        }
    )

    private fun numberJson(value: Long): JsonValue =
        JsonValue.Num(value.toString(), value.toDouble())
}
