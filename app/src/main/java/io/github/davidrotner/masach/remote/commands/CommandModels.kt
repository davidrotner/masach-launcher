package io.github.davidrotner.masach.remote.commands

import java.security.MessageDigest
import java.time.Duration
import java.time.Instant

/**
 * Contract constants from contracts/v1/policies/constants.json and
 * docs/spec/SPEC.md C1-C2/M4-M6.
 */
object CommandContract {
    const val PROTOCOL_VERSION = "1.0"
    val CLICK_COMMAND_MAX_EXPIRY: Duration = Duration.ofMillis(2_000)
    val OPEN_LINK_COMMAND_MAX_EXPIRY: Duration = Duration.ofMillis(10_000)
    val UPDATE_COMMAND_MAX_EXPIRY: Duration = Duration.ofMillis(5_000)
    val DEDUPE_WINDOW: Duration = Duration.ofSeconds(600)
    val LOCAL_APPROVAL_WINDOW: Duration = Duration.ofSeconds(120)
    const val MAX_LINK_LENGTH = 4096
    const val MAX_FIELD_TEXT_CODE_POINTS = 32

    private val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")

    fun isOpaqueId(value: String): Boolean = value.length in 8..128 && OPAQUE_ID.matches(value)

    fun isPackageName(value: String): Boolean =
        value.length in 3..255 && PACKAGE_NAME.matches(value)

    /** Closed local nickname field text rule: <=32 Unicode code points, no C0/DEL, no unpaired surrogates. */
    fun isValidLocalFieldText(value: String): Boolean {
        if (value.codePointCount(0, value.length) > MAX_FIELD_TEXT_CODE_POINTS) return false
        var index = 0
        while (index < value.length) {
            val codePoint = value.codePointAt(index)
            if (codePoint <= 0x1F || codePoint == 0x7F) return false
            if (codePoint in 0xD800..0xDFFF) return false
            index += Character.charCount(codePoint)
        }
        return true
    }
}

internal object CommandDigest {
    private val HEX = "0123456789abcdef".toCharArray()

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for ((index, byte) in digest.withIndex()) {
            val value = byte.toInt() and 0xFF
            out[index * 2] = HEX[value ushr 4]
            out[index * 2 + 1] = HEX[value and 0x0F]
        }
        return String(out)
    }
}

enum class CommandAction(val wire: String) {
    NAV_LEFT("nav.left"),
    NAV_RIGHT("nav.right"),
    NAV_UP("nav.up"),
    NAV_DOWN("nav.down"),
    SELECT("select"),
    BACK("back"),
    OPEN_APP("openApp"),
    OPEN_LINK("openLink"),
    STOP_PLAYBACK("stopPlayback"),
    FIELD_TYPE("field.type");

    companion object {
        fun fromWire(value: String): CommandAction? = values().firstOrNull { it.wire == value }
    }
}

enum class NavigationDirection(val wire: String) {
    LEFT("nav.left"),
    RIGHT("nav.right"),
    UP("nav.up"),
    DOWN("nav.down");

    companion object {
        fun fromAction(action: CommandAction): NavigationDirection? = when (action) {
            CommandAction.NAV_LEFT -> LEFT
            CommandAction.NAV_RIGHT -> RIGHT
            CommandAction.NAV_UP -> UP
            CommandAction.NAV_DOWN -> DOWN
            else -> null
        }
    }
}

/** Update actions accepted from the network. Install approval is never a remote action. */
enum class UpdateAction(val wire: String) {
    CHECK("check"),
    SET_MODE("setMode"),
    REQUEST_DOWNLOAD("requestDownload");

    companion object {
        fun fromWire(value: String): UpdateAction? = values().firstOrNull { it.wire == value }
    }
}

enum class UpdateMode(val wire: String) {
    MANUAL("manual"),
    CHECK_NOTIFY("check_notify"),
    CHECK_AUTO_DOWNLOAD("check_auto_download");

    companion object {
        fun fromWire(value: String): UpdateMode? = values().firstOrNull { it.wire == value }
    }
}

enum class LinkMode(val wire: String) {
    AUTO("auto"),
    PLAYER("player"),
    BROWSER("browser");

    companion object {
        fun fromWire(value: String): LinkMode? = values().firstOrNull { it.wire == value }
    }
}

enum class LinkApprovalMode(val wire: String) {
    NONE("none"),
    TV_PHYSICAL_PER_ITEM("tv_physical_per_item");

    companion object {
        fun fromWire(value: String): LinkApprovalMode? = values().firstOrNull { it.wire == value }
    }
}

enum class CommandCancelReason(val wire: String) {
    LOCAL_APPROVAL_MODAL("local_approval_modal"),
    LOCAL_CONTROL_ENDED("local_control_ended"),
    CONTROL_PAUSED("control_paused"),
    FIELD_BLURRED("field_blurred"),
    CLIENT_DISCONNECTED("client_disconnected"),
    SERVER_SHUTDOWN("server_shutdown");

    companion object {
        fun fromWire(value: String): CommandCancelReason? = values().firstOrNull { it.wire == value }
    }
}

enum class Permission(val wire: String) {
    DEVICE_READ("device.read"),
    REMOTE_CONTROL("remote.control"),
    REMOTE_OPEN_APP("remote.open_app"),
    APPS_LIST_VISIBLE("apps.list_visible"),
    LINK_SHARE("link.share"),
    PROFILE_READ("profile.read"),
    PROFILE_WRITE("profile.write"),
    GRANT_READ("grant.read"),
    GRANT_REVOKE("grant.revoke"),
    UPDATE_READ("update.read"),
    UPDATE_REQUEST("update.request"),
    TRANSFER_CREATE("transfer.create"),
}

/** Role permission matrix copied from contracts/v1/policies/constants.json. */
enum class CommandRole(val wire: String, val permissions: Set<Permission>) {
    ROOM_OWNER(
        "room_owner",
        setOf(
            Permission.DEVICE_READ,
            Permission.REMOTE_CONTROL,
            Permission.REMOTE_OPEN_APP,
            Permission.LINK_SHARE,
            Permission.PROFILE_READ,
            Permission.PROFILE_WRITE,
            Permission.GRANT_READ,
            Permission.GRANT_REVOKE,
            Permission.UPDATE_READ,
            Permission.UPDATE_REQUEST,
            Permission.TRANSFER_CREATE,
        ),
    ),
    FAMILY_REMOTE(
        "family_remote",
        setOf(
            Permission.DEVICE_READ,
            Permission.REMOTE_CONTROL,
            Permission.REMOTE_OPEN_APP,
            Permission.APPS_LIST_VISIBLE,
        ),
    ),
    GUEST_SHARE(
        "guest_share",
        setOf(Permission.LINK_SHARE),
    );

    fun has(permission: Permission): Boolean = permission in permissions

    companion object {
        fun fromWire(value: String): CommandRole? = values().firstOrNull { it.wire == value }
    }
}

enum class CommandRejectionCode(val wire: String, val retryable: Boolean) {
    NOT_FOREGROUND("not_foreground", true),
    APPROVAL_MODAL_ACTIVE("approval_modal_active", true),
    EXPIRED("expired", false),
    STALE_INSTANCE("stale_instance", false),
    OUT_OF_ORDER("out_of_order", false),
    ACTION_NOT_SUPPORTED("action_not_supported", false),
    PACKAGE_NOT_AVAILABLE("package_not_available", false),
    LINK_INVALID("link_invalid", false),
    LINK_FORBIDDEN_TARGET("link_forbidden_target", false),
    APPROVAL_REJECTED("approval_rejected", false),
    APPROVAL_EXPIRED("approval_expired", false),
    HANDOFF_NOT_CONTROLLABLE("handoff_not_controllable", false),
    CONTROL_PAUSED("control_paused", true),
    DEVICE_BUSY("device_busy", true),
    INVALID_PARAMS("invalid_params", false),
    DUPLICATE_CONFLICT("duplicate_conflict", false),
    FIELD_NOT_ACTIVE("field_not_active", true),
    FIELD_NOT_SUPPORTED("field_not_supported", false),
}

data class CommandRejection(val code: CommandRejectionCode) {
    val retryable: Boolean get() = code.retryable

    override fun toString(): String = "CommandRejection(code=${code.wire}, retryable=$retryable)"
}

enum class UpdateRejectionCode(val wire: String, val retryable: Boolean) {
    UPDATE_BUSY("update_busy", true),
    DOWNLOAD_NOT_NEEDED("download_not_needed", false),
    UPDATE_UNAVAILABLE("update_unavailable", true),
    MODE_INVALID("mode_invalid", false),
    NOT_SUPPORTED("not_supported", false),
    APPROVAL_MODAL_ACTIVE("approval_modal_active", true),
    CONTROL_PAUSED("control_paused", true),
    EXPIRED("expired", false),
    STALE_INSTANCE("stale_instance", false),
    OUT_OF_ORDER("out_of_order", false),
    CANCELLED("cancelled", false),
}

data class UpdateRejection(val code: UpdateRejectionCode) {
    val retryable: Boolean get() = code.retryable

    override fun toString(): String = "UpdateRejection(code=${code.wire}, retryable=$retryable)"
}

enum class LinkDisposition(val wire: String) {
    SERVICE_APP_HANDOFF("service_app_handoff"),
    BUILT_IN_PLAYER_OPENING("built_in_player_opening"),
    EXTERNAL_BROWSER_HANDOFF("external_browser_handoff"),
}

enum class CommandOutcome(val wire: String) {
    NAVIGATED("navigated"),
    SELECTED("selected"),
    BACK_PRESSED("back_pressed"),
    APP_LAUNCHED("app_launched"),
    LINK_OPENED("link_opened"),
    PLAYBACK_STOPPED("playback_stopped"),
    FIELD_TYPED("field_typed"),
}

data class CommandResultDetail(
    val outcome: CommandOutcome,
    val disposition: LinkDisposition?,
    val handedOff: Boolean,
) {
    init {
        if (outcome == CommandOutcome.LINK_OPENED) {
            require(disposition != null) { "link result requires disposition" }
            val expectedHandoff = disposition != LinkDisposition.BUILT_IN_PLAYER_OPENING
            require(handedOff == expectedHandoff) { "link handedOff must match disposition" }
        } else {
            require(disposition == null && !handedOff) { "non-link result cannot have disposition/handoff" }
        }
    }
}

enum class TerminalStatus(val wire: String) {
    APPLIED("applied"),
    REJECTED("rejected"),
    CANCELLED("cancelled"),
}

data class CommandTerminal(
    val requestId: String,
    val sequence: Int,
    val action: CommandAction,
    val status: TerminalStatus,
    val completedAt: Instant,
    val duplicate: Boolean = false,
    val result: CommandResultDetail? = null,
    val rejection: CommandRejection? = null,
) {
    init {
        when (status) {
            TerminalStatus.APPLIED -> require(result != null && rejection == null) { "applied requires result" }
            TerminalStatus.REJECTED -> require(result == null && rejection != null) { "rejected requires rejection" }
            TerminalStatus.CANCELLED -> require(result == null && rejection == null) { "cancelled has no result" }
        }
    }

    override fun toString(): String =
        "CommandTerminal(requestId=$requestId, sequence=$sequence, action=${action.wire}, " +
            "status=${status.wire}, duplicate=$duplicate, rejection=${rejection?.code?.wire})"
}

data class UpdateTerminal(
    val requestId: String,
    val sequence: Int,
    val action: UpdateAction,
    val status: TerminalStatus,
    val completedAt: Instant,
    val duplicate: Boolean = false,
    val rejection: UpdateRejection? = null,
) {
    init {
        when (status) {
            TerminalStatus.APPLIED, TerminalStatus.CANCELLED ->
                require(rejection == null) { "non-rejected update has no rejection" }
            TerminalStatus.REJECTED -> require(rejection != null) { "rejected update requires rejection" }
        }
    }

    override fun toString(): String =
        "UpdateTerminal(requestId=$requestId, sequence=$sequence, action=${action.wire}, " +
            "status=${status.wire}, duplicate=$duplicate, rejection=${rejection?.code?.wire})"
}

/**
 * A validated public HTTPS URL. The raw value is intentionally hidden from
 * toString/error strings and is only available to the narrow link port that
 * must dispatch it. It is never persisted or logged by the gate.
 */
class LinkUrl private constructor(private val raw: String) {
    val length: Int get() = raw.length
    val fingerprint: String = CommandDigest.sha256Hex(raw)

    /**
     * Hand the URL to the player/browser router. Callers must not log or
     * persist the returned value.
     */
    fun forDispatch(): String = raw

    override fun equals(other: Any?): Boolean = other is LinkUrl && raw == other.raw

    override fun hashCode(): Int = fingerprint.hashCode()

    override fun toString(): String = "LinkUrl(redacted,length=$length,fingerprint=${fingerprint.take(12)})"

    internal companion object {
        fun fromValidated(raw: String): LinkUrl = LinkUrl(raw)
    }
}

sealed interface LinkValidation {
    data class Valid(val url: LinkUrl) : LinkValidation {
        override fun toString(): String = "LinkValidation.Valid($url)"
    }

    data class Rejected(val failure: LinkValidationFailure) : LinkValidation
}

enum class LinkValidationFailure {
    INVALID,
    FORBIDDEN_TARGET,
}

enum class LocalFieldToken(val wire: String) {
    NICKNAME("nickname");

    companion object {
        fun fromWire(value: String): LocalFieldToken? = values().firstOrNull { it.wire == value }
        val ALL: Set<LocalFieldToken> = values().toSet()
    }
}

/** Non-secret focused Masach Home field identity advertised in DeviceState.localField. */
data class LocalFieldFocus(
    val token: LocalFieldToken,
    val focusId: String,
) {
    init {
        require(CommandContract.isOpaqueId(focusId)) { "focusId" }
    }

    override fun toString(): String = "LocalFieldFocus(token=${token.wire}, focusId=$focusId)"
}

sealed interface CommandParams {
    data object Empty : CommandParams

    data class OpenApp(val packageId: String) : CommandParams {
        override fun toString(): String = "OpenApp(packageId=<redacted>)"
    }

    data class OpenLink(
        val link: LinkUrl,
        val openMode: LinkMode,
        val approvalMode: LinkApprovalMode?,
    ) : CommandParams {
        override fun toString(): String =
            "OpenLink(link=$link, openMode=${openMode.wire}, approvalMode=${approvalMode?.wire})"
    }

    /**
     * Complete closed replacement of the currently focused non-secret Masach
     * Home field. It is not a key event and never targets another app/IME.
     */
    data class FieldType(
        val fieldToken: LocalFieldToken,
        val focusId: String,
        val text: String,
    ) : CommandParams {
        init {
            require(CommandContract.isOpaqueId(focusId)) { "focusId" }
            require(CommandContract.isValidLocalFieldText(text)) { "text" }
        }

        val textLength: Int get() = text.codePointCount(0, text.length)

        /** Only the field port should read this value; never log or persist it. */
        fun forDispatch(): String = text

        override fun toString(): String =
            "FieldType(fieldToken=${fieldToken.wire}, focusId=$focusId, text=<redacted length=$textLength>)"
    }
}

data class CommandRequestPayload(
    val requestId: String,
    val action: CommandAction,
    val params: CommandParams,
) {
    override fun toString(): String =
        "CommandRequestPayload(requestId=$requestId, action=${action.wire})"
}

data class UpdateCommandRequestPayload(
    val requestId: String,
    val action: UpdateAction,
    val mode: UpdateMode?,
) {
    override fun toString(): String =
        "UpdateCommandRequestPayload(requestId=$requestId, action=${action.wire})"
}

/**
 * Authenticated grant identity injected by the hub on the top-level command
 * envelope. It is never read from nested user-controlled `params`.
 */
data class CommandIdentity(
    val role: CommandRole,
    val grantId: String,
) {
    init {
        require(CommandContract.isOpaqueId(grantId)) { "grantId" }
    }

    override fun toString(): String = "CommandIdentity(role=${role.wire}, grantId=$grantId)"
}

sealed interface ServerMessage {
    sealed interface CommandMessage : ServerMessage {
        val connectionId: String
        val targetInstanceId: String
        val requestId: String
        val sequence: Int
        val issuedAt: Instant
        val expiresAt: Instant
        val role: CommandRole
        val grantId: String
    }

    data class Command(
        override val connectionId: String,
        override val targetInstanceId: String,
        override val requestId: String,
        override val sequence: Int,
        override val issuedAt: Instant,
        override val expiresAt: Instant,
        override val role: CommandRole,
        override val grantId: String,
        val action: CommandAction,
        val params: CommandParams,
    ) : CommandMessage {
        init {
            require(CommandContract.isOpaqueId(grantId)) { "grantId" }
        }

        override fun toString(): String =
            "ServerMessage.Command(requestId=$requestId, sequence=$sequence, action=${action.wire}, " +
                "role=${role.wire})"
    }

    data class Cancel(
        val connectionId: String,
        val requestId: String,
        val sequence: Int,
        val reason: CommandCancelReason,
        val sentAt: Instant,
    ) : ServerMessage {
        override fun toString(): String =
            "ServerMessage.Cancel(requestId=$requestId, sequence=$sequence, reason=${reason.wire})"
    }

    data class UpdateCommand(
        override val connectionId: String,
        override val targetInstanceId: String,
        override val requestId: String,
        override val sequence: Int,
        override val issuedAt: Instant,
        override val expiresAt: Instant,
        override val role: CommandRole,
        override val grantId: String,
        val action: UpdateAction,
        val mode: UpdateMode?,
    ) : CommandMessage {
        init {
            require(CommandContract.isOpaqueId(grantId)) { "grantId" }
        }

        override fun toString(): String =
            "ServerMessage.UpdateCommand(requestId=$requestId, sequence=$sequence, action=${action.wire}, " +
                "role=${role.wire})"
    }
}

/** Only physical remote key events may instantiate this type. */
class PhysicalRemoteEvent private constructor(internal val kind: Kind) {
    enum class Kind {
        OK,
        BACK,
    }

    override fun toString(): String = "PhysicalRemoteEvent(${kind.name})"

    companion object {
        val OK = PhysicalRemoteEvent(Kind.OK)
        val BACK = PhysicalRemoteEvent(Kind.BACK)
    }
}

enum class CommandParseFailure {
    INVALID_JSON,
    UNSUPPORTED_MESSAGE,
    UNSUPPORTED_PROTOCOL,
    INVALID_FIELD,
    INVALID_ACTION,
    INVALID_PARAMS,
    INVALID_LINK,
    FORBIDDEN_LINK_TARGET,
    EXPIRY_INVALID,
    EXPIRY_TOO_LONG,
}

class CommandParseException(val reason: CommandParseFailure) : Exception(reason.name) {
    override fun toString(): String = "CommandParseException(${reason.name})"
}

enum class ForegroundState(val wire: String) {
    HOME("home"),
    EXTERNAL_APP("external_app"),
    BUILTIN_PLAYER("builtin_player"),
    APPROVAL_MODAL("approval_modal"),
    SCREEN_OFF("screen_off"),
    UNKNOWN("unknown"),
}

enum class RemoteControlStatus(val wire: String) {
    ACTIVE("active"),
    PAUSED("paused"),
    APPROVAL_MODAL("approval_modal"),
    ENDED("ended"),
}

enum class LocalApprovalKind(val wire: String) {
    PAIRING("pairing"),
    GUEST_LINK("guest_link"),
    UPDATE_INSTALL("update_install"),
    SCREENSHOT("screenshot"),
    RESTORE("restore"),
    TRANSFER_GUEST("transfer_guest"),
    TRANSFER_VIDEO_GUEST("transfer_video_guest"),
}

data class LocalApprovalState(val active: Boolean, val kind: LocalApprovalKind?) {
    init {
        require(active == (kind != null)) { "local approval active/kind mismatch" }
    }

    companion object {
        fun inactive(): LocalApprovalState = LocalApprovalState(false, null)

        fun active(kind: LocalApprovalKind): LocalApprovalState = LocalApprovalState(true, kind)
    }
}

enum class PlaybackStatus(val wire: String) {
    IDLE("idle"),
    OPENING_LINK("opening_link"),
    PLAYING("playing"),
    HANDED_OFF_TO_APP("handed_off_to_app"),
    FAILED("failed"),
    ENDED("ended"),
}

enum class PlaybackRoute(val wire: String) {
    SERVICE_APP("service_app"),
    BUILT_IN_PLAYER("built_in_player"),
    EXTERNAL_BROWSER("external_browser"),
}

/**
 * Playback state as reported to the hub. Creation of PLAYING is restricted to
 * [PlaybackProjection] after a built-in player first-frame event; a link
 * command result or external app/browser handoff can never claim playing.
 */
class PlaybackSnapshot private constructor(
    val status: PlaybackStatus,
    val route: PlaybackRoute?,
    val requestId: String?,
    val firstFrameAt: Instant?,
) {
    init {
        when (status) {
            PlaybackStatus.IDLE -> require(route == null && requestId == null && firstFrameAt == null) {
                "idle playback has no route/request/frame"
            }
            PlaybackStatus.OPENING_LINK -> require(
                route == PlaybackRoute.BUILT_IN_PLAYER && requestId != null && firstFrameAt == null,
            ) { "opening playback is built-in player without first frame" }
            PlaybackStatus.PLAYING -> require(
                route == PlaybackRoute.BUILT_IN_PLAYER && requestId != null && firstFrameAt != null,
            ) { "playing requires built-in player first frame" }
            PlaybackStatus.HANDED_OFF_TO_APP -> require(
                (route == PlaybackRoute.SERVICE_APP || route == PlaybackRoute.EXTERNAL_BROWSER) &&
                    requestId != null && firstFrameAt == null,
            ) { "handed off playback is external without first frame" }
            PlaybackStatus.FAILED, PlaybackStatus.ENDED -> require(firstFrameAt == null) {
                "failed/ended playback has no first frame"
            }
        }
    }

    override fun equals(other: Any?): Boolean =
        other is PlaybackSnapshot &&
            status == other.status &&
            route == other.route &&
            requestId == other.requestId &&
            firstFrameAt == other.firstFrameAt

    override fun hashCode(): Int {
        var result = status.hashCode()
        result = 31 * result + (route?.hashCode() ?: 0)
        result = 31 * result + (requestId?.hashCode() ?: 0)
        result = 31 * result + (firstFrameAt?.hashCode() ?: 0)
        return result
    }

    override fun toString(): String =
        "PlaybackSnapshot(status=${status.wire}, route=${route?.wire}, requestId=$requestId, " +
            "firstFrameAt=$firstFrameAt)"

    companion object {
        val IDLE: PlaybackSnapshot = PlaybackSnapshot(PlaybackStatus.IDLE, null, null, null)

        internal fun openingLink(requestId: String): PlaybackSnapshot =
            PlaybackSnapshot(PlaybackStatus.OPENING_LINK, PlaybackRoute.BUILT_IN_PLAYER, requestId, null)

        internal fun handedOff(requestId: String, route: PlaybackRoute): PlaybackSnapshot {
            require(route != PlaybackRoute.BUILT_IN_PLAYER) { "built-in player is not a handoff" }
            return PlaybackSnapshot(PlaybackStatus.HANDED_OFF_TO_APP, route, requestId, null)
        }

        internal fun playingOnFirstFrame(requestId: String, firstFrameAt: Instant): PlaybackSnapshot =
            PlaybackSnapshot(PlaybackStatus.PLAYING, PlaybackRoute.BUILT_IN_PLAYER, requestId, firstFrameAt)

        internal fun failed(requestId: String?, route: PlaybackRoute?): PlaybackSnapshot =
            PlaybackSnapshot(PlaybackStatus.FAILED, route, requestId, null)

        internal fun ended(requestId: String?, route: PlaybackRoute?): PlaybackSnapshot =
            PlaybackSnapshot(PlaybackStatus.ENDED, route, requestId, null)
    }
}

/**
 * Pure playback state machine for later Home/player integration. A command
 * result can route a link to the built-in player ("opening"), but only an
 * explicit first-frame event from that same built-in player request turns it
 * into PLAYING. Service app and external browser routing always becomes
 * HANDED_OFF_TO_APP with firstFrameAt=null.
 */
class PlaybackProjection(initial: PlaybackSnapshot = PlaybackSnapshot.IDLE) {
    var snapshot: PlaybackSnapshot = initial
        private set

    fun onLinkRouted(requestId: String, disposition: LinkDisposition): PlaybackSnapshot {
        snapshot = when (disposition) {
            LinkDisposition.BUILT_IN_PLAYER_OPENING -> PlaybackSnapshot.openingLink(requestId)
            LinkDisposition.SERVICE_APP_HANDOFF -> PlaybackSnapshot.handedOff(requestId, PlaybackRoute.SERVICE_APP)
            LinkDisposition.EXTERNAL_BROWSER_HANDOFF ->
                PlaybackSnapshot.handedOff(requestId, PlaybackRoute.EXTERNAL_BROWSER)
        }
        return snapshot
    }

    /** Built-in player opening for a verified video transfer request. */
    fun onBuiltInPlayerOpening(requestId: String): PlaybackSnapshot {
        snapshot = PlaybackSnapshot.openingLink(requestId)
        return snapshot
    }

    /**
     * Returns true only when this event is the first frame of the active
     * built-in player request. Any route/request mismatch is ignored.
     */
    fun onFirstFrameEvent(requestId: String, route: PlaybackRoute, at: Instant): Boolean {
        val current = snapshot
        if (route != PlaybackRoute.BUILT_IN_PLAYER || current.route != PlaybackRoute.BUILT_IN_PLAYER) {
            return false
        }
        if (current.requestId != requestId) return false
        if (current.status == PlaybackStatus.PLAYING) return true
        if (current.status != PlaybackStatus.OPENING_LINK) return false
        snapshot = PlaybackSnapshot.playingOnFirstFrame(requestId, at)
        return true
    }

    fun onStopped() {
        snapshot = PlaybackSnapshot.ended(snapshot.requestId, snapshot.route)
    }

    fun onFailed() {
        snapshot = PlaybackSnapshot.failed(snapshot.requestId, snapshot.route)
    }
}

/**
 * Complete host snapshot supplied by Home/Android integration. Inconsistent
 * combinations (paused-but-accepting, modal-without-local-approval, active
 * outside home) are rejected at construction instead of being reported.
 */
data class HostState(
    val foreground: ForegroundState = ForegroundState.HOME,
    val remote: RemoteControlStatus = RemoteControlStatus.ACTIVE,
    val localApproval: LocalApprovalState = LocalApprovalState.inactive(),
    val playback: PlaybackSnapshot = PlaybackSnapshot.IDLE,
    val approvedPackages: Set<String> = emptySet(),
    val roomName: String = "",
    /** Local physical reorder in progress: 2.1 remote profile writes are rejected. */
    val profileLocked: Boolean = false,
    /** Focused non-secret Home field; valid only while Home is active without a modal. */
    val localField: LocalFieldFocus? = null,
) {
    init {
        require(roomName.length <= 64 && roomName.none { it.code < 0x20 || it.code == 0x7F }) { "roomName" }
        require(
            localField == null ||
                (foreground == ForegroundState.HOME && remote == RemoteControlStatus.ACTIVE && !localApproval.active),
        ) { "localField requires active Home without local approval" }
        when (remote) {
            RemoteControlStatus.ACTIVE -> require(
                foreground in setOf(ForegroundState.HOME, ForegroundState.EXTERNAL_APP) && !localApproval.active,
            ) { "active remote control requires home or external app foreground and no approval modal" }
            RemoteControlStatus.PAUSED -> require(!localApproval.active) {
                "paused remote control cannot have approval modal"
            }
            RemoteControlStatus.APPROVAL_MODAL -> require(
                foreground == ForegroundState.APPROVAL_MODAL && localApproval.active,
            ) { "approval modal state requires modal foreground and local approval" }
            RemoteControlStatus.ENDED -> require(!localApproval.active) {
                "ended remote control cannot have approval modal"
            }
        }
        require(!localApproval.active || remote == RemoteControlStatus.APPROVAL_MODAL) {
            "local approval must be represented as approval_modal"
        }
    }
}

/** Rejection/result outcome of the pure dispatch policy before invoking a port. */
sealed interface PolicyDecision {
    data object Allow : PolicyDecision
    data class Reject(val rejection: CommandRejection) : PolicyDecision
}

sealed interface UpdatePolicyDecision {
    data object Allow : UpdatePolicyDecision
    data class Reject(val rejection: UpdateRejection) : UpdatePolicyDecision
}

data class LocalFieldTypingPolicy(
    /** True only when the TV advertised field.type in supportedActions. */
    val actionSupported: Boolean = false,
    /** True only when the TV advertised localFieldTyping.supported=true. */
    val supported: Boolean = false,
    val fieldTokens: Set<LocalFieldToken> = setOf(LocalFieldToken.NICKNAME),
    val maxTextLength: Int = CommandContract.MAX_FIELD_TEXT_CODE_POINTS,
) {
    init {
        require(fieldTokens.all { it == LocalFieldToken.NICKNAME }) { "fieldTokens must be closed to nickname" }
        require(fieldTokens.size <= 1) { "fieldTokens must be closed" }
        require(!supported || actionSupported) { "supported typing requires advertised action" }
        require(!supported || fieldTokens.isNotEmpty()) { "supported typing requires a field token" }
        require(maxTextLength in 1..CommandContract.MAX_FIELD_TEXT_CODE_POINTS) { "maxTextLength" }
    }

    val enabled: Boolean get() = actionSupported && supported && fieldTokens.contains(LocalFieldToken.NICKNAME)

    override fun toString(): String =
        "LocalFieldTypingPolicy(actionSupported=$actionSupported, supported=$supported, " +
            "tokens=$fieldTokens, maxTextLength=$maxTextLength)"

    companion object {
        val DISABLED: LocalFieldTypingPolicy = LocalFieldTypingPolicy()
    }
}

data class CommandGateConfig(
    val dedupeWindow: Duration = CommandContract.DEDUPE_WINDOW,
    val maxDedupeEntries: Int = 512,
    val localApprovalWindow: Duration = CommandContract.LOCAL_APPROVAL_WINDOW,
    val localFieldTyping: LocalFieldTypingPolicy = LocalFieldTypingPolicy.DISABLED,
) {
    init {
        require(!dedupeWindow.isZero && !dedupeWindow.isNegative && dedupeWindow <= CommandContract.DEDUPE_WINDOW) {
            "dedupeWindow must be within 10 minutes"
        }
        require(maxDedupeEntries in 1..4096) { "maxDedupeEntries" }
        require(
            !localApprovalWindow.isZero && !localApprovalWindow.isNegative &&
                localApprovalWindow <= CommandContract.LOCAL_APPROVAL_WINDOW,
        ) { "localApprovalWindow must be within 120 seconds" }
    }
}

sealed interface GateDecision {
    data class Command(val terminal: CommandTerminal) : GateDecision
    data class Update(val terminal: UpdateTerminal) : GateDecision
    data class AwaitingApproval(
        val requestId: String,
        val sequence: Int,
        val action: CommandAction,
        val duplicate: Boolean = false,
    ) : GateDecision
    data class DuplicateConflict(val requestId: String) : GateDecision
    data class RejectedUnparseable(val reason: CommandParseFailure) : GateDecision
    data object Ignored : GateDecision
}

data class ModalOpenResult(
    val opened: Boolean,
    val cleared: List<CommandTerminal>,
)
