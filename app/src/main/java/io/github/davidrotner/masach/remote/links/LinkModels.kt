package io.github.davidrotner.masach.remote.links

import java.security.MessageDigest

/**
 * Pure receiver-side link policy for Masach 2.0. This package intentionally has
 * no Android or networking dependencies: every network, package-manager and
 * player side effect is behind an interface supplied by a later integration
 * agent. Nothing here persists or logs a raw link.
 */
data class LinkPolicyConfig(
    val maxLinkLengthChars: Int = 4096,
    val maxRedirects: Int = 3,
    val classifyTimeoutTotalMs: Long = 2000L,
    val preflightMaxGetBytes: Int = 65536,
    val openLinkStartExpiryMs: Long = 10000L,
    /**
     * Not fixed by SPEC/contracts (open product decision). The receiver must
     * align this with its physical guest modal timeout; default is conservative.
     */
    val guestApprovalMaxAgeMs: Long = 10000L,
    val maxResolverAnswers: Int = 64
) {
    init {
        require(maxLinkLengthChars > 0)
        require(maxRedirects >= 0)
        require(classifyTimeoutTotalMs >= 0)
        require(preflightMaxGetBytes >= 0)
        require(openLinkStartExpiryMs >= 0)
        require(guestApprovalMaxAgeMs >= 0)
        require(maxResolverAnswers > 0)
    }
}

enum class LinkOpenMode(val wire: String) {
    AUTO("auto"),
    PLAYER("player"),
    BROWSER("browser");

    companion object {
        fun fromWire(value: String): LinkOpenMode? = entries.firstOrNull { it.wire == value }
    }
}

enum class LinkApprovalMode(val wire: String) {
    NONE("none"),
    TV_PHYSICAL_PER_ITEM("tv_physical_per_item");

    companion object {
        fun fromWire(value: String): LinkApprovalMode? = entries.firstOrNull { it.wire == value }
    }
}

enum class LinkRole(val wire: String) {
    ROOM_OWNER("room_owner"),
    FAMILY_REMOTE("family_remote"),
    GUEST_SHARE("guest_share");

    companion object {
        fun fromWire(value: String): LinkRole? = entries.firstOrNull { it.wire == value }
    }
}

enum class LinkDisposition(val wire: String) {
    SERVICE_APP_HANDOFF("service_app_handoff"),
    BUILT_IN_PLAYER_OPENING("built_in_player_opening"),
    EXTERNAL_BROWSER_HANDOFF("external_browser_handoff")
}

enum class LinkHandler(val wire: String) {
    SERVICE_APP("service_app"),
    BUILT_IN_PLAYER("built_in_player"),
    EXTERNAL_BROWSER("external_browser")
}

enum class ForegroundState(val wire: String) {
    HOME("home"),
    EXTERNAL_APP("external_app"),
    BUILTIN_PLAYER("builtin_player"),
    APPROVAL_MODAL("approval_modal"),
    SCREEN_OFF("screen_off"),
    UNKNOWN("unknown")
}

enum class RemoteControlStatus(val wire: String) {
    ACTIVE("active"),
    PAUSED("paused"),
    APPROVAL_MODAL("approval_modal"),
    ENDED("ended")
}

enum class LocalApprovalKind(val wire: String) {
    PAIRING("pairing"),
    GUEST_LINK("guest_link"),
    UPDATE_INSTALL("update_install"),
    SCREENSHOT("screenshot"),
    RESTORE("restore"),
    TRANSFER_GUEST("transfer_guest"),
    TRANSFER_VIDEO_GUEST("transfer_video_guest")
}

enum class LinkFailureCode(val wire: String) {
    INVALID_URL("invalid_url"),
    FORBIDDEN_TARGET("forbidden_target"),
    NO_BROWSER_AVAILABLE("no_browser_available"),
    PLAYER_UNSUPPORTED_FORMAT("player_unsupported_format"),
    SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL("signed_token_external_handoff_requires_approval"),
    PREFLIGHT_TIMEOUT("preflight_timeout"),
    NETWORK_UNAVAILABLE("network_unavailable"),
    NOT_FOREGROUND("not_foreground"),
    APPROVAL_MODAL_ACTIVE("approval_modal_active"),
    APPROVAL_REJECTED("approval_rejected"),
    APPROVAL_EXPIRED("approval_expired"),
    HANDOFF_NOT_CONTROLLABLE("handoff_not_controllable"),
    NO_MEDIA_EVIDENCE("no_media_evidence"),
    DEVICE_BUSY("device_busy")
}

enum class CommandRejectionCode(val wire: String) {
    NOT_FOREGROUND("not_foreground"),
    APPROVAL_MODAL_ACTIVE("approval_modal_active"),
    EXPIRED("expired"),
    STALE_INSTANCE("stale_instance"),
    OUT_OF_ORDER("out_of_order"),
    ACTION_NOT_SUPPORTED("action_not_supported"),
    PACKAGE_NOT_AVAILABLE("package_not_available"),
    LINK_INVALID("link_invalid"),
    LINK_FORBIDDEN_TARGET("link_forbidden_target"),
    APPROVAL_REJECTED("approval_rejected"),
    APPROVAL_EXPIRED("approval_expired"),
    HANDOFF_NOT_CONTROLLABLE("handoff_not_controllable"),
    CONTROL_PAUSED("control_paused"),
    DEVICE_BUSY("device_busy"),
    INVALID_PARAMS("invalid_params"),
    DUPLICATE_CONFLICT("duplicate_conflict")
}

/** Typed receiver rejection reasons. They contain no URL, host or token data. */
enum class LinkRejectionReason {
    INVALID_URL,
    FORBIDDEN_TARGET,
    ROLE_NOT_ALLOWED,
    APPROVAL_MODE_MISMATCH,
    COMMAND_EXPIRED,
    COMMAND_NOT_YET_VALID,
    COMMAND_EXPIRY_INVALID,
    NOT_FOREGROUND,
    APPROVAL_MODAL_ACTIVE,
    GUEST_APPROVAL_REJECTED,
    GUEST_APPROVAL_EXPIRED,
    GUEST_APPROVAL_CONSUMED,
    GUEST_APPROVAL_BINDING_MISMATCH,
    GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
    GUEST_APPROVAL_FUTURE,
    RESOLVER_FAILED,
    RESOLVER_NO_ANSWERS,
    RESOLVER_FORBIDDEN_ADDRESS,
    RESOLVER_TOO_MANY_ANSWERS,
    PREFLIGHT_TIMEOUT,
    NO_MEDIA_EVIDENCE,
    PLAYER_UNSUPPORTED,
    NO_BROWSER_AVAILABLE,
    SIGNED_HANDOFF_REQUIRES_APPROVAL,
    CROSS_ORIGIN_AUTH_FORBIDDEN,
    REDIRECT_INVALID,
    REDIRECT_TOO_MANY,
    REDIRECT_FORBIDDEN_TARGET,
    UNSUPPORTED
}

data class LinkRejection(
    val reason: LinkRejectionReason,
    val failureCode: LinkFailureCode?,
    val commandRejectionCode: CommandRejectionCode?
) {
    override fun toString(): String =
        "LinkRejection(reason=$reason, failure=$failureCode, command=$commandRejectionCode)"
}

/** Opaque in-memory binding value; never persisted or logged in raw form. */
class LinkFingerprint private constructor(val hex: String) {
    override fun equals(other: Any?): Boolean = other is LinkFingerprint && other.hex == hex
    override fun hashCode(): Int = hex.hashCode()
    override fun toString(): String = "LinkFingerprint(redacted)"

    companion object {
        internal fun ofCanonicalUrl(canonicalUrl: String): LinkFingerprint {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(canonicalUrl.toByteArray(Charsets.UTF_8))
            val hex = buildString(digest.size * 2) {
                for (byte in digest) {
                    val value = byte.toInt() and 0xFF
                    append(HEX[value ushr 4])
                    append(HEX[value and 0x0F])
                }
            }
            return LinkFingerprint(hex)
        }

        private const val HEX = "0123456789abcdef"
    }
}

enum class LinkRouteOutcomeKind {
    ROUTED,
    REQUIRES_GUEST_APPROVAL,
    REJECTED
}

internal fun rejection(
    reason: LinkRejectionReason,
    failureCode: LinkFailureCode?,
    commandRejectionCode: CommandRejectionCode?
): LinkRejection = LinkRejection(reason, failureCode, commandRejectionCode)
