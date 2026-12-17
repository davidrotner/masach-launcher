package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandContract
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.PlaybackRoute
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.profile.ProfileCommit as TvProfileCommit
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.screenshots.ScreenshotContract
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest
import io.github.davidrotner.masach.remote.transfers.TransferServerEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent
import java.time.Instant

/** Frozen v1 WSS constants from contracts/v1/policies/constants.json. */
object SocketContract {
    const val PROTOCOL_VERSION: String = "1.0"
    const val TV_PATH: String = "/v1/tv"
    const val MAX_TEXT_FRAME_BYTES: Int = 65_536
    const val HEARTBEAT_INTERVAL_MS: Long = 15_000L
    const val HEARTBEAT_TIMEOUT_MS: Long = 45_000L
    const val COMMAND_EXPIRY_MS: Long = 2_000L
    const val OPEN_LINK_EXPIRY_MS: Long = 10_000L
    const val UPDATE_COMMAND_EXPIRY_MS: Long = 5_000L
    const val DEDUPE_WINDOW_MS: Long = 600_000L
    const val RECONNECT_MAX_DELAY_MS: Long = 60_000L
    const val CLOSE_PROTOCOL_VERSION_MISMATCH: Int = 4400
    const val CLOSE_CERTIFICATE_OR_SESSION_INVALID: Int = 4401
    const val CLOSE_DEVICE_REVOKED: Int = 4403
    const val CLOSE_HEARTBEAT_TIMEOUT: Int = 4408
    const val MAX_OUTBOUND_QUEUE_FRAMES: Int = 64
    const val MAX_OUTBOUND_QUEUE_BYTES: Int = 262_144
    const val MAX_CATALOG_APPS: Int = 512
    const val MAX_CATALOG_LABEL_CODE_POINTS: Int = 128

    private val VERSION = Regex("^[0-9]+\\.[0-9]+$")
    private val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
    private val SUPPORT_CODE = Regex("^SUP-[A-Z0-9]{6}$")
    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    private val TIMESTAMP_LENGTH = 20..40

    internal fun parseVersionParts(version: String): Pair<Long, Long>? {
        if (!VERSION.matches(version)) return null
        val parts = version.split('.')
        val major = parts[0].toLongOrNull() ?: return null
        val minor = parts[1].toLongOrNull() ?: return null
        return major to minor
    }

    internal fun compareVersions(left: String, right: String): Int {
        val l = parseVersionParts(left) ?: throw IllegalArgumentException("invalid_version")
        val r = parseVersionParts(right) ?: throw IllegalArgumentException("invalid_version")
        return compareValuesBy(l, r, { it.first }, { it.second })
    }

    internal fun isOpaqueId(value: String): Boolean =
        value.length in 8..128 && OPAQUE_ID.matches(value)

    internal fun isPackageName(value: String): Boolean =
        value.length in 3..255 && PACKAGE_NAME.matches(value)

    internal fun isSupportCode(value: String?): Boolean =
        value != null && SUPPORT_CODE.matches(value)

    internal fun parseTimestamp(value: String): Instant? {
        if (value.length !in TIMESTAMP_LENGTH) return null
        return try {
            Instant.parse(value)
        } catch (_: Exception) {
            null
        }
    }

    internal fun isTimestamp(value: String): Boolean = parseTimestamp(value) != null

    internal fun isCatalogLabel(value: String): Boolean {
        if (value.isBlank()) return false
        if (value.codePointCount(0, value.length) !in 1..MAX_CATALOG_LABEL_CODE_POINTS) return false
        var index = 0
        while (index < value.length) {
            val cp = value.codePointAt(index)
            if (cp < 0x20 || cp == 0x7F) return false
            index += Character.charCount(cp)
        }
        return true
    }
}

/** One visible launchable app in the live app.catalog projection (label redacted from toString). */
data class TvCatalogApp(
    val packageId: String,
    val label: String,
) {
    init {
        require(CommandContract.isPackageName(packageId)) { "packageId" }
        require(SocketContract.isCatalogLabel(label)) { "label" }
    }

    override fun toString(): String =
        "TvCatalogApp(packageId=<redacted>,labelLength=${label.length})"
}

/** Protocol range carried by hello/hello.ack/hello.reject. */
data class ProtocolVersionRange(val min: String, val max: String) {
    init {
        val low = SocketContract.parseVersionParts(min)
            ?: throw IllegalArgumentException("invalid_min_version")
        val high = SocketContract.parseVersionParts(max)
            ?: throw IllegalArgumentException("invalid_max_version")
        if (compareParts(low, high) > 0) throw IllegalArgumentException("inverted_version_range")
    }

    fun supports(version: String): Boolean {
        val parts = SocketContract.parseVersionParts(version) ?: return false
        val low = SocketContract.parseVersionParts(min)!!
        val high = SocketContract.parseVersionParts(max)!!
        return compareParts(parts, low) >= 0 && compareParts(parts, high) <= 0
    }

    private fun compareParts(left: Pair<Long, Long>, right: Pair<Long, Long>): Int {
        val major = left.first.compareTo(right.first)
        return if (major != 0) major else left.second.compareTo(right.second)
    }

    override fun toString(): String = "ProtocolVersionRange($min..$max)"
}

data class TvLinkCapabilities(
    val serviceAppRouting: Boolean = true,
    val builtInPlayer: Boolean = true,
    val externalBrowser: Boolean = true,
    val headPreflight: Boolean = true,
    val rangePreflight: Boolean = true,
)

data class TvUpdateCapabilities(
    val supported: Boolean = true,
    val modes: Set<UpdateMode> = UpdateMode.values().toSet(),
    val tvOnlyInstallApproval: Boolean = true,
) {
    init {
        require(modes.isNotEmpty()) { "updates.modes must not be empty" }
        require(tvOnlyInstallApproval) { "tvOnlyInstallApproval is always true" }
    }
}

data class TvProfileCapabilities(
    val etag: Boolean = true,
    val revision: Boolean = true,
    /** Optional 2.1 capability; old 2.0 hello fixtures omit it when false. */
    val atomicCommit: Boolean = false,
)

/** Optional 2.1 local nickname typing capability, advertised only when implemented. */
data class TvLocalFieldTypingCapabilities(
    val supported: Boolean = false,
    val fieldTokens: Set<LocalFieldToken> = setOf(LocalFieldToken.NICKNAME),
    val maxTextLength: Int = CommandContract.MAX_FIELD_TEXT_CODE_POINTS,
) {
    init {
        require(fieldTokens.all { it == LocalFieldToken.NICKNAME }) { "fieldTokens must be closed to nickname" }
        require(fieldTokens.size <= 1) { "fieldTokens must be unique/closed" }
        require(maxTextLength in 1..CommandContract.MAX_FIELD_TEXT_CODE_POINTS) { "maxTextLength" }
        if (supported) require(fieldTokens == setOf(LocalFieldToken.NICKNAME)) {
            "supported localFieldTyping requires nickname token"
        }
    }
}

/** Optional 2.1 approved Home-window PNG screenshot capability. */
data class TvHomeScreenshotCapabilities(
    val supported: Boolean = false,
    val format: String = ScreenshotContract.FORMAT,
    val maxBytes: Int = ScreenshotContract.MAX_BYTES,
    val maxWidth: Int = ScreenshotContract.MAX_DIMENSION,
    val maxHeight: Int = ScreenshotContract.MAX_DIMENSION,
    val requiresPhysicalApprovalPerCapture: Boolean = true,
    val homeWindowOnly: Boolean = true,
) {
    init {
        require(format == ScreenshotContract.FORMAT) { "format" }
        require(maxBytes in 1..ScreenshotContract.MAX_BYTES) { "maxBytes" }
        require(maxWidth in 1..ScreenshotContract.MAX_DIMENSION) { "maxWidth" }
        require(maxHeight in 1..ScreenshotContract.MAX_DIMENSION) { "maxHeight" }
        require(requiresPhysicalApprovalPerCapture) { "per-capture physical approval required" }
        require(homeWindowOnly) { "home window only required" }
    }
}

/** Optional 2.2 image receiver capability, advertised only when actually wired. */
data class TvTransferCapabilities(
    val supported: Boolean = false,
    val images: Boolean = false,
    val video: Boolean = false,
) {
    init {
        require(!images || supported) { "images requires supported" }
        require(!video || supported) { "video requires supported" }
    }
}

/** Capabilities advertised in hello and DeviceState; closed action set only. */
data class TvDeviceCapabilities(
    /**
     * Legacy 2.0 default keeps the exact old fixture action set; the Android
     * runtime opts into field.type only together with localFieldTyping.
     */
    val supportedActions: Set<CommandAction> = setOf(
        CommandAction.NAV_LEFT,
        CommandAction.NAV_RIGHT,
        CommandAction.NAV_UP,
        CommandAction.NAV_DOWN,
        CommandAction.SELECT,
        CommandAction.BACK,
        CommandAction.OPEN_APP,
        CommandAction.OPEN_LINK,
        CommandAction.STOP_PLAYBACK,
    ),
    val link: TvLinkCapabilities = TvLinkCapabilities(),
    val updates: TvUpdateCapabilities = TvUpdateCapabilities(),
    val profile: TvProfileCapabilities = TvProfileCapabilities(),
    val localFieldTyping: TvLocalFieldTypingCapabilities = TvLocalFieldTypingCapabilities(),
    val homeScreenshot: TvHomeScreenshotCapabilities = TvHomeScreenshotCapabilities(),
    val transfers: TvTransferCapabilities = TvTransferCapabilities(),
) {
    init {
        require(supportedActions.size in 8..CommandAction.values().size) {
            "supportedActions must contain at least 8 closed actions"
        }
        require(CommandAction.OPEN_LINK in supportedActions) { "openLink capability is required" }
        // Reject any non-closed action value before it can reach the hub.
        require(supportedActions.all { action -> CommandAction.values().any { it === action } }) {
            "supportedActions must be closed CommandAction values"
        }
        require((CommandAction.FIELD_TYPE in supportedActions) == localFieldTyping.supported) {
            "field.type must be advertised together with localFieldTyping"
        }
    }
}

/** Wire DeviceState reported by the TV over WSS. */
data class TvRemoteState(
    val status: RemoteControlStatus,
    val acceptingCommands: Boolean,
    val reason: String?,
) {
    init {
        when (status) {
            RemoteControlStatus.ACTIVE -> require(acceptingCommands && reason == null) {
                "active remote requires acceptingCommands and no reason"
            }
            RemoteControlStatus.PAUSED -> require(
                !acceptingCommands && reason == "home_not_foreground",
            ) { "paused remote requires home_not_foreground" }
            RemoteControlStatus.APPROVAL_MODAL -> require(
                !acceptingCommands && reason == "approval_modal_active",
            ) { "approval modal remote requires approval_modal_active" }
            RemoteControlStatus.ENDED -> require(
                !acceptingCommands && reason == "control_ended",
            ) { "ended remote requires control_ended" }
        }
    }
}

data class TvPlaybackState(
    val status: PlaybackStatus,
    val route: PlaybackRoute?,
    val requestId: String?,
    val errorCode: String?,
    val firstFrameAt: Instant?,
    val updatedAt: Instant,
) {
    init {
        if (requestId != null) require(SocketContract.isOpaqueId(requestId)) { "requestId" }
        if (errorCode != null) require(errorCode in LINK_FAILURE_CODES) { "errorCode" }
        when (status) {
            PlaybackStatus.PLAYING -> require(
                route == PlaybackRoute.BUILT_IN_PLAYER && firstFrameAt != null,
            ) { "playing requires built-in player first frame" }
            PlaybackStatus.HANDED_OFF_TO_APP -> require(
                (route == PlaybackRoute.SERVICE_APP || route == PlaybackRoute.EXTERNAL_BROWSER) &&
                    firstFrameAt == null,
            ) { "handoff requires external route without first frame" }
            PlaybackStatus.OPENING_LINK -> require(
                route == PlaybackRoute.BUILT_IN_PLAYER && firstFrameAt == null && errorCode == null,
            ) { "opening link requires built-in player without first frame/error" }
            PlaybackStatus.FAILED -> require(errorCode != null && firstFrameAt == null) {
                "failed playback requires errorCode"
            }
            PlaybackStatus.IDLE -> require(
                route == null && requestId == null && errorCode == null && firstFrameAt == null,
            ) { "idle playback has no route/request/error/frame" }
            PlaybackStatus.ENDED -> require(errorCode == null) { "ended playback has no errorCode" }
        }
    }

    companion object {
        val LINK_FAILURE_CODES: Set<String> = setOf(
            "invalid_url",
            "forbidden_target",
            "no_browser_available",
            "player_unsupported_format",
            "signed_token_external_handoff_requires_approval",
            "preflight_timeout",
            "network_unavailable",
            "not_foreground",
            "approval_modal_active",
            "approval_rejected",
            "approval_expired",
            "handoff_not_controllable",
            "no_media_evidence",
            "device_busy",
        )
    }
}

data class TvDeviceState(
    val stateRevision: Long,
    val reportedAt: Instant,
    val foreground: ForegroundState,
    val remote: TvRemoteState,
    val playback: TvPlaybackState,
    val localApproval: LocalApprovalState,
    val profileRevision: Long,
    val capabilities: TvDeviceCapabilities = TvDeviceCapabilities(),
    val profileLocked: Boolean = false,
    val localField: LocalFieldFocus? = null,
) {
    init {
        require(stateRevision >= 0) { "stateRevision" }
        require(profileRevision >= 0) { "profileRevision" }
        require(
            localField == null ||
                (foreground == ForegroundState.HOME &&
                    remote.status == RemoteControlStatus.ACTIVE &&
                    remote.acceptingCommands &&
                    !localApproval.active &&
                    !profileLocked),
        ) { "localField requires active Home without modal/lock" }
        if (localApproval.active) {
            require(localApproval.kind != null)
            require(foreground == ForegroundState.APPROVAL_MODAL) {
                "approval modal foreground required"
            }
            require(remote.status == RemoteControlStatus.APPROVAL_MODAL) {
                "approval modal remote state required"
            }
        } else {
            require(localApproval.kind == null) { "inactive approval has no kind" }
        }
        when (remote.status) {
            RemoteControlStatus.ACTIVE -> require(foreground == ForegroundState.HOME || foreground == ForegroundState.EXTERNAL_APP) {
                "active remote requires home or external app foreground"
            }
            RemoteControlStatus.PAUSED ->
                require(foreground != ForegroundState.HOME && foreground != ForegroundState.APPROVAL_MODAL) {
                    "paused remote requires non-home foreground"
                }
            RemoteControlStatus.APPROVAL_MODAL ->
                require(foreground == ForegroundState.APPROVAL_MODAL && localApproval.active) {
                    "approval modal requires active local approval"
                }
            RemoteControlStatus.ENDED -> Unit
        }
    }
}

/** Configuration supplied by the future Home/Application wiring (none wired here). */
data class TvSocketConfig(
    val app: TvVersionInfo,
    val capabilities: TvDeviceCapabilities = TvDeviceCapabilities(),
    val initialStateRevision: Long = 0L,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 15_000,
    val writeTimeoutMs: Int = 15_000,
    val maxQueueFrames: Int = SocketContract.MAX_OUTBOUND_QUEUE_FRAMES,
    val maxQueueBytes: Int = SocketContract.MAX_OUTBOUND_QUEUE_BYTES,
) {
    init {
        require(initialStateRevision >= 0) { "initialStateRevision" }
        require(connectTimeoutMs in 1..30_000) { "connectTimeoutMs" }
        require(readTimeoutMs in 1..30_000) { "readTimeoutMs" }
        require(writeTimeoutMs in 1..30_000) { "writeTimeoutMs" }
        require(maxQueueFrames in 1..1024) { "maxQueueFrames" }
        require(maxQueueBytes in 1..SocketContract.MAX_TEXT_FRAME_BYTES * 4) { "maxQueueBytes" }
    }
}

enum class TvSocketState {
    IDLE,
    CONNECTING,
    HELLO_PENDING,
    CONNECTED,
    RECONNECT_WAIT,
    STOPPED,
    PROTOCOL_MISMATCH,
    REVOKED,
    CERTIFICATE_EXPIRED,
    CERTIFICATE_NOT_YET_VALID,
}

/** Redacted, UI-friendly socket status. Last seen is never inferred as sleep. */
data class TvSocketStatus(
    val state: TvSocketState,
    val available: Boolean,
    val connectionId: String? = null,
    val negotiatedProtocol: String? = null,
    val heartbeatIntervalMs: Long = SocketContract.HEARTBEAT_INTERVAL_MS,
    val heartbeatTimeoutMs: Long = SocketContract.HEARTBEAT_TIMEOUT_MS,
    val reconnectAttempt: Int = 0,
    val retryDelayMs: Long? = null,
    val nextRetryAt: Instant? = null,
    val lastSeen: Instant? = null,
    val lastHeartbeatAckAt: Instant? = null,
    val terminal: Boolean = false,
) {
    override fun toString(): String =
        "TvSocketStatus(state=$state, available=$available, attempt=$reconnectAttempt, " +
            "connectionId=$connectionId, lastSeen=$lastSeen, terminal=$terminal)"
}

enum class SocketErrorReason(val code: String, val hebrewMessage: String) {
    NETWORK_UNAVAILABLE("network_unavailable", "לא ניתן להגיע לשרת הבית."),
    TLS_VERIFICATION_FAILED("tls_verification_failed", "אימות השרת או התעודה נכשל. החיבור נעצר."),
    SESSION_INVALID("session_invalid", "הפעלה או זהות החיבור אינם תקפים."),
    HTTP_UPGRADE_REJECTED("http_upgrade_rejected", "השרת דחה את חיבור הערוך."),
    ENDPOINT_REJECTED("endpoint_rejected", "החיבור אינו לכתובת הצימוד המדויקת."),
    CERTIFICATE_EXPIRED("certificate_expired", "תעודת הטלוויזיה פגה. יש לחדש או לצמד מחדש."),
    CERTIFICATE_NOT_YET_VALID("certificate_not_yet_valid", "תעודת הטלוויזיה אינה בתוקף עדיין."),
    HEARTBEAT_TIMEOUT("heartbeat_timeout", "אין תשובה מהשרת. החיבור ייבדק מחדש."),
    MESSAGE_TOO_LARGE("message_too_large", "התקבלה הודעה גדולה מהמותר בפרוטוקול."),
    BINARY_FRAME("binary_frame", "התקבלה הודעה בינרית שאינה נתמכת."),
    INVALID_MESSAGE("invalid_message", "התקבלה הודעה שאינה תקינה בפרוטוקול."),
    UNSUPPORTED_MESSAGE("unsupported_message", "התקבלה הודעה שאינה מוכרת בפרוטוקול."),
    UNSUPPORTED_PROTOCOL("unsupported_protocol", "גרסת הפרוטוקול אינה תואמת."),
    STALE_SESSION("stale_session", "ההודעה שייכת לסשן שאינו פעיל."),
    SERVER_ERROR("server_error", "השרת דיווח על שגיאה."),
    RATE_LIMITED("rate_limited", "השרת מגביל את קצב הבקשות."),
    CONNECTION_CLOSED("connection_closed", "החיבור לשרת נסגר."),
    QUEUE_FULL("queue_full", "תור ההודעות מלא."),
    NOT_CONNECTED("not_connected", "אין חיבור פעיל לשרת הבית."),
    SEND_FAILED("send_failed", "שליחת ההודעה נכשלה."),
    INVALID_OUTGOING("invalid_outgoing", "ההודעה אינה עומדת בפרוטוקול."),
    PROTOCOL_VERSION_MISMATCH(
        "protocol_version_mismatch",
        "גרסת הפרוטוקול אינה תואמת. יש לעדכן את מסך ולצמד מחדש במידת הצורך.",
    ),
    DEVICE_REVOKED("device_revoked", "הטלוויזיה בוטלה בשרת. יש לצמד מחדש."),
}

/**
 * Redacted socket error. It never carries raw server text, links, package
 * names, keys, close reasons or exception messages.
 */
data class SocketError(
    val reason: SocketErrorReason,
    val fatal: Boolean = false,
    val supportCode: String? = null,
    val retryAfterMs: Int? = null,
    val httpStatus: Int? = null,
) {
    init {
        require(supportCode == null || SocketContract.isSupportCode(supportCode)) { "supportCode" }
        require(retryAfterMs == null || retryAfterMs in 0..60_000) { "retryAfterMs" }
    }

    val hebrewMessage: String get() = reason.hebrewMessage

    override fun toString(): String = buildString {
        append("SocketError(reason=").append(reason.code).append(", fatal=").append(fatal)
        if (supportCode != null) append(", supportCode=").append(supportCode)
        if (retryAfterMs != null) append(", retryAfterMs=").append(retryAfterMs)
        if (httpStatus != null) append(", httpStatus=").append(httpStatus)
        append(')')
    }
}

enum class SocketParseFailure {
    MESSAGE_TOO_LARGE,
    INVALID_JSON,
    UNSUPPORTED_PROTOCOL,
    UNSUPPORTED_MESSAGE,
    INVALID_FIELD,
    INVALID_ACTION,
    INVALID_PARAMS,
    INVALID_LINK,
    FORBIDDEN_LINK_TARGET,
    EXPIRY_INVALID,
    EXPIRY_TOO_LONG,
}

class SocketParseException(val failure: SocketParseFailure) : Exception(failure.name) {
    override fun toString(): String = "SocketParseException(${failure.name})"
}

sealed interface SocketSendResult {
    data object Sent : SocketSendResult
    data object NotConnected : SocketSendResult
    data object QueueFull : SocketSendResult
    data object RejectedInvalid : SocketSendResult
    data class TransportFailed(val reason: SocketErrorReason) : SocketSendResult

    val accepted: Boolean get() = this === Sent
}

enum class RevocationReason(val wire: String?) {
    OWNER_REVOKED("owner_revoked"),
    CONSOLE_REVOKED("console_revoked"),
    SERVER_RESET("server_reset"),
    LOCAL_UNPAIR("local_unpair"),
    UNKNOWN(null);

    companion object {
        fun fromWire(value: String?): RevocationReason =
            values().firstOrNull { it.wire != null && it.wire == value } ?: UNKNOWN
    }
}

data class RevokedEvent(
    val reason: RevocationReason,
    val revokedAt: Instant?,
    val scope: String = "device",
) {
    override fun toString(): String =
        "RevokedEvent(reason=${reason.wire ?: "unknown"}, revokedAt=$revokedAt)"
}

data class ProtocolMismatchInfo(
    val code: String = "protocol_version_mismatch",
    val supportedProtocol: ProtocolVersionRange? = null,
    val supportCode: String? = null,
    val hebrewMessage: String = SocketErrorReason.PROTOCOL_VERSION_MISMATCH.hebrewMessage,
) {
    override fun toString(): String =
        "ProtocolMismatchInfo(code=$code, supported=$supportedProtocol, supportCode=$supportCode)"
}

data class HelloAck(
    val connectionId: String,
    val deviceId: String,
    val instanceId: String,
    val negotiatedProtocol: String,
    val supportedProtocol: ProtocolVersionRange,
    val serverTime: Instant,
    val heartbeatIntervalMs: Long,
    val heartbeatTimeoutMs: Long,
    val commandExpiryMs: Long,
    val openLinkExpiryMs: Long,
    val updateCommandExpiryMs: Long,
    val dedupeWindowMs: Long,
    val hubCapabilities: Map<String, Boolean>,
    val appCatalog: Boolean = false,
    val profileAtomicCommit: Boolean = false,
    val hubLocalFieldTyping: Boolean = false,
    val hubHomeScreenshot: Boolean = false,
    val hubTransfers: Boolean = false,
) {
    override fun toString(): String =
        "HelloAck(connectionId=$connectionId, protocol=$negotiatedProtocol, appCatalog=$appCatalog)"
}

data class HeartbeatAck(
    val deviceId: String,
    val serverTime: Instant,
    val acknowledgedStateRevision: Long,
) {
    override fun toString(): String =
        "HeartbeatAck(deviceId=$deviceId, stateRevision=$acknowledgedStateRevision)"
}

/** Typed pairing.pending event; verification number is intentionally hidden from toString. */
data class PairingPendingEvent(
    val pairingSessionId: String,
    val claimId: String,
    val requestedRole: PairingRole,
    val roomId: String,
    val roomName: String,
    val verificationNumber: String,
    val status: String,
    val expiresAt: Instant,
    val receivedAt: Instant,
) {
    override fun toString(): String =
        "PairingPendingEvent(session=$pairingSessionId, claim=$claimId, " +
            "role=${requestedRole.wire}, room=$roomId, expiresAt=$expiresAt)"
}

enum class ServerErrorMessageCode(val wire: String) {
    INVALID_MESSAGE("invalid_message"),
    UNKNOWN_TYPE("unknown_type"),
    UNKNOWN_ACTION("unknown_action"),
    STALE_INSTANCE("stale_instance"),
    OUT_OF_ORDER("out_of_order"),
    SEQUENCE_CONFLICT("sequence_conflict"),
    RATE_LIMITED("rate_limited"),
    INTERNAL_ERROR("internal_error");

    companion object {
        fun fromWire(value: String): ServerErrorMessageCode? = values().firstOrNull { it.wire == value }
    }
}

/** Typed redacted server error; raw server message text is validated then discarded. */
data class SocketServerError(
    val code: ServerErrorMessageCode,
    val fatal: Boolean,
    val retryAfterMs: Int?,
    val supportCode: String?,
    val hebrewMessage: String,
) {
    override fun toString(): String =
        "SocketServerError(code=${code.wire}, fatal=$fatal, supportCode=$supportCode, retryAfterMs=$retryAfterMs)"
}

sealed interface SocketServerMessage {
    data class Ack(val ack: HelloAck) : SocketServerMessage
    data class Reject(val info: ProtocolMismatchInfo) : SocketServerMessage
    data class Heartbeat(val ack: HeartbeatAck) : SocketServerMessage
    data class Command(val command: io.github.davidrotner.masach.remote.commands.ServerMessage.Command) :
        SocketServerMessage
    data class Cancel(val cancel: io.github.davidrotner.masach.remote.commands.ServerMessage.Cancel) :
        SocketServerMessage
    data class UpdateCommand(
        val command: io.github.davidrotner.masach.remote.commands.ServerMessage.UpdateCommand,
    ) : SocketServerMessage
    data class ProfileCommit(val commit: TvProfileCommit) : SocketServerMessage
    data class ScreenshotRequestMessage(val request: ScreenshotRequest) : SocketServerMessage
    data class Transfer(val event: TransferServerEvent) : SocketServerMessage
    data class VideoTransfer(val event: VideoTransferServerEvent) : SocketServerMessage
    data class PairingPending(val pending: PairingPendingEvent) : SocketServerMessage
    data class Revoked(val event: RevokedEvent) : SocketServerMessage
    data class ServerError(val error: SocketServerError) : SocketServerMessage
}

/**
 * Narrow typed hooks consumed by the future Home/pairing/update wiring.
 * Callbacks are invoked synchronously on the client lock; implementations must
 * hand off long work to their own executor. No hook can approve a local modal.
 */
interface TvSocketHooks {
    fun onStatus(status: TvSocketStatus) {}
    fun onHelloAck(ack: HelloAck) {}
    fun onHeartbeatAck(ack: HeartbeatAck) {}
    fun onPairingPending(pending: PairingPendingEvent) {}
    fun onCommand(command: io.github.davidrotner.masach.remote.commands.ServerMessage.Command) {}
    fun onCommandCancel(cancel: io.github.davidrotner.masach.remote.commands.ServerMessage.Cancel) {}
    fun onUpdateCommand(command: io.github.davidrotner.masach.remote.commands.ServerMessage.UpdateCommand) {}
    fun onProfileCommit(commit: TvProfileCommit) {}
    fun onScreenshotRequest(request: ScreenshotRequest) {}
    fun onTransferEvent(event: TransferServerEvent) {}
    fun onVideoTransferEvent(event: VideoTransferServerEvent) {}
    fun onRevoked(event: RevokedEvent) {}
    fun onProtocolMismatch(info: ProtocolMismatchInfo) {}
    fun onUnavailable(lastSeen: Instant?) {}
    fun onServerError(error: SocketServerError) {}
    fun onError(error: SocketError) {}
}

/** Local validation helper for opaque IDs used by command/models. */
internal fun requireOpaqueId(value: String, name: String): String {
    require(CommandContract.isOpaqueId(value) && SocketContract.isOpaqueId(value)) { name }
    return value
}
