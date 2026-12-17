package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.ui.GridFocus
import java.net.URI
import java.time.Duration
import java.time.Instant

/**
 * Self-contained TV pairing and management UI package (SPEC T3/T4, contracts v1).
 *
 * The Compose screen only observes [PairingUiState] and sends physical D-pad
 * events through [PairingKey] to [PairingController]. All network, Keystore,
 * storage and physical approval logic is reached through the narrow injectable
 * adapters in PairingAdapters.kt; the production implementations delegate to
 * the completed `remote.pairing` facilities in PairingProductionAdapters.kt.
 *
 * Invariants:
 * - Console pairing codes are held only in a fixed-size private char buffer in
 *   the controller and in a zeroed command snapshot. They never appear in UI
 *   state, messages, logs or saved state.
 * - Phone session codes are displayed only while the session is active and
 *   their view redacts itself in `toString`; the poll secret never leaves the
 *   production adapter.
 * - There is no remote/network path that can approve a browser pairing claim.
 *   Only a local D-pad OK on the explicit approval choice (never the default
 *   focus) emits [PairingCommand.ApprovePhysical]; Back always rejects.
 */

internal enum class PairingKey { Up, Down, Left, Right, Ok, Back }

internal enum class PairingMessageKind { Info, Success, Error }

internal data class PairingMessage(
    val kind: PairingMessageKind,
    val text: String,
) {
    companion object {
        fun info(text: String): PairingMessage = PairingMessage(PairingMessageKind.Info, text)
        fun success(text: String): PairingMessage = PairingMessage(PairingMessageKind.Success, text)
        fun error(text: String): PairingMessage = PairingMessage(PairingMessageKind.Error, text)
    }
}

/** Fixed Hebrew, secret-free error text for pairing failures. */
internal object PairingErrorText {
    fun fromThrowable(error: Throwable, fallback: String): String = when (error) {
        is PairingException -> {
            val support = error.supportCode?.let { " קוד תמיכה: $it" } ?: ""
            error.reason.hebrewMessage + support
        }
        else -> fallback
    }

    fun of(reason: PairingFailureReason): String = reason.hebrewMessage

    fun unexpected(fallback: String = "הפעולה לא הושלמה. לא בוצע שינוי."): String = fallback
}

internal const val MAX_HUB_HOST_LENGTH = 253
internal const val CONSOLE_CODE_LENGTH = 8
internal const val PHONE_CODE_LENGTH = 8
internal const val MATCHING_NUMBER_LENGTH = 6

/**
 * Validates and normalizes an owner-controlled hub hostname. Accepts a bare
 * hostname or `https://host` (and optional explicit port) and delegates the
 * scheme, IP/localhost, userinfo, query/fragment and path checks to the real
 * [ServerOrigin] rules. Returns the normalized `https://host[:port]` origin.
 */
internal fun normalizeHubOrigin(rawInput: String): String {
    val trimmed = rawInput.trim()
    if (trimmed.isEmpty()) throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
    if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }) {
        throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
    }
    val candidate = if (trimmed.contains("://")) trimmed else "https://$trimmed"
    return ServerOrigin.parse(candidate).baseUrl
}

/** Hostname-only display form of a validated server origin. */
internal fun hubDisplayHost(originBaseUrl: String): String {
    val origin = ServerOrigin.parse(originBaseUrl)
    return if (origin.port == 443) origin.host else "${origin.host}:${origin.port}"
}

/** Fixed browser URL must be https://host/pair with no userinfo/query/fragment/secret. */
internal fun validateFixedPairUrl(value: String) {
    if (value.length !in 9..4096 ||
        value.any { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }
    ) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    val uri = try {
        URI(value)
    } catch (_: Exception) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    if (!uri.scheme.equals("https", ignoreCase = true)) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
    if (uri.rawPath != "/pair") throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val host = uri.host?.lowercase() ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    val portPart = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
    try {
        ServerOrigin.parse("https://$host$portPart")
    } catch (_: PairingException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    } catch (_: IllegalArgumentException) {
        throw PairingException(PairingFailureReason.INVALID_RESPONSE)
    }
}

internal data class PairingPairedInfo(
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val serverBaseUrl: String,
    val serverHost: String,
    val certificateNotBefore: Instant,
    val certificateNotAfter: Instant,
    val pairedAt: Instant,
) {
    val serverLabel: String get() = "https://$serverHost"

    override fun toString(): String =
        "PairingPairedInfo(roomName=$roomName, serverHost=$serverHost, notAfter=$certificateNotAfter)"
}

internal data class PairingConsoleClaimInfo(
    val claimId: String,
    val verificationNumber: String,
    val expiresAt: Instant,
) {
    override fun toString(): String =
        "PairingConsoleClaimInfo(verificationNumber=$verificationNumber, expiresAt=$expiresAt, claimId=<opaque>)"
}

internal sealed interface PairingConsolePoll {
    data class Pending(
        val verificationNumber: String,
        val expiresAt: Instant,
    ) : PairingConsolePoll

    data object Approved : PairingConsolePoll
    data object Rejected : PairingConsolePoll
    data object Expired : PairingConsolePoll
    data object Consumed : PairingConsolePoll
}

internal data class PhonePendingClaimInfo(
    val claimId: String,
    val requestedRole: PairingRole,
    val roomId: String,
    val roomName: String,
    val verificationNumber: String,
    val expiresAt: Instant,
) {
    override fun toString(): String =
        "PhonePendingClaimInfo(requestedRole=${requestedRole.wire}, expiresAt=$expiresAt, claimId=<opaque>)"
}

internal data class PhoneSessionStatusInfo(
    val pairingSessionId: String,
    val status: String,
    val expiresAt: Instant,
    val claims: List<PhonePendingClaimInfo>,
) {
    val isOpen: Boolean get() = status == "open"
}

/**
 * Active phone browser session view. The code is intentionally visible on the
 * TV while the session is open, but redacted from `toString`, never persisted
 * and never placed in logs or saved state. [fixedUrl] is always the fixed
 * `/pair` URL without any secret.
 */
internal data class PhoneSessionView(
    val pairingSessionId: String,
    val roomId: String,
    val roomName: String,
    val role: PairingRole,
    val code: String,
    val verificationNumber: String,
    val fixedUrl: String,
    val expiresAt: Instant,
    val receivedAt: Instant,
) {
    override fun toString(): String =
        "PhoneSessionView(role=${role.wire}, expiresAt=$expiresAt, code=<redacted>)"
}

internal data class PhoneApprovalInfo(
    val claimId: String,
    val sessionId: String,
    val roomName: String,
    val role: PairingRole,
    val verificationNumber: String,
    val openedAt: Instant,
    val deadline: Instant,
) {
    override fun toString(): String =
        "PhoneApprovalInfo(roomName=$roomName, role=${role.wire}, deadline=$deadline, claimId=<opaque>)"
}

internal data class PhoneDecisionInfo(
    val claimId: String,
    val approved: Boolean,
    val status: String,
    val decidedAt: Instant,
) {
    override fun toString(): String =
        "PhoneDecisionInfo(approved=$approved, status=$status, decidedAt=$decidedAt, claimId=<opaque>)"
}

internal sealed interface PhoneApprovalExpiry {
    data object StillActive : PhoneApprovalExpiry
    data object NoActive : PhoneApprovalExpiry
    data class Expired(val claimId: String) : PhoneApprovalExpiry
}

internal data class PairingGrantView(
    val grantId: String,
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val role: PairingRole,
    val permissions: List<String>,
    val status: String,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val revokedAt: Instant?,
) {
    val active: Boolean get() = status == "active"
}

internal data class PairingGrantRevocation(
    val grantId: String,
    val deviceId: String,
    val revokedAt: Instant,
)

// ---------------------------------------------------------------------------
// UI state
// ---------------------------------------------------------------------------

internal enum class OverviewAction {
    CONSOLE_PAIRING,
    PHONE_PAIRING,
    GRANTS_AND_UNPAIR,
}

internal fun overviewActions(paired: PairingPairedInfo?): List<OverviewAction> =
    if (paired == null) {
        listOf(OverviewAction.CONSOLE_PAIRING)
    } else {
        listOf(OverviewAction.PHONE_PAIRING, OverviewAction.GRANTS_AND_UNPAIR)
    }

internal val PAIRING_ROLES: List<PairingRole> = listOf(
    PairingRole.ROOM_OWNER,
    PairingRole.FAMILY_REMOTE,
    PairingRole.GUEST_SHARE,
)

internal fun roleLabel(role: PairingRole): String = when (role) {
    PairingRole.ROOM_OWNER -> "בעלים בבית"
    PairingRole.FAMILY_REMOTE -> "שלט משפחתי"
    PairingRole.GUEST_SHARE -> "שיתוף אורח"
}

internal fun roleDescription(role: PairingRole): String = when (role) {
    PairingRole.ROOM_OWNER ->
        "שליטה, עריכה, שיתוף וניהול צימודים בחדר. צילום, התקנה ושחזור ידרשו אישור מקומי נוסף."
    PairingRole.FAMILY_REMOTE ->
        "ניווט והפעלת אפליקציות זמינות בחדר אחד בלבד. ללא גישה לגיבוי, צימודים, צילום או שינוי רשימה."
    PairingRole.GUEST_SHARE ->
        "שיתוף פריט יחיד בטלוויזיה נתונה עד סיום או ביטול, באישור קבלה פיזי בשלט. ללא רשימת יישומים."
}

internal enum class PhoneExpiryStage { Code, Approval }

internal sealed interface PhoneOutcome {
    data class Approved(val roomName: String, val role: PairingRole) : PhoneOutcome
    data class Rejected(val roomName: String, val role: PairingRole) : PhoneOutcome
    data class Cancelled(val role: PairingRole) : PhoneOutcome
    data class Expired(val stage: PhoneExpiryStage, val role: PairingRole? = null) : PhoneOutcome
    data class Closed(val status: String, val role: PairingRole) : PhoneOutcome
    data class Failed(val text: String) : PhoneOutcome
}

internal enum class GrantsArea { Grants, Actions }

internal data class GrantsFocus(
    val area: GrantsArea = GrantsArea.Actions,
    val index: Int = 0,
)

internal sealed interface GrantsConfirmKind {
    data class Revoke(
        val grantId: String,
        val role: PairingRole,
        val roomName: String,
    ) : GrantsConfirmKind

    data object Unpair : GrantsConfirmKind
}

internal data class GrantsConfirm(
    val kind: GrantsConfirmKind,
    /** 0 = confirm (right), 1 = cancel (left). Default is safe cancel. */
    val focus: Int = 1,
)

internal enum class GrantAction(val label: String) {
    Refresh("רענון רשימה"),
    Unpair("נתק צימוד מקומית"),
    Back("חזרה"),
}

internal val GRANT_ACTIONS: List<GrantAction> = listOf(
    GrantAction.Refresh,
    GrantAction.Unpair,
    GrantAction.Back,
)

internal sealed interface PairingUiState {
    data class Overview(
        val paired: PairingPairedInfo? = null,
        val loading: Boolean = false,
        val focusAction: Int = 0,
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class ConsoleHost(
        val draft: String = "",
        val focus: GridFocus = GridFocus(0, 0),
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class ConsoleCode(
        val hostInput: String,
        val serverBaseUrl: String,
        val focus: GridFocus = GridFocus(0, 0),
        val codeLength: Int = 0,
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class ConsoleStarting(
        val hostInput: String,
        val serverBaseUrl: String,
    ) : PairingUiState

    data class ConsolePending(
        val hostInput: String,
        val serverBaseUrl: String,
        val verificationNumber: String,
        val expiresAt: Instant,
        val cancelling: Boolean = false,
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class ConsoleApproved(
        val paired: PairingPairedInfo,
    ) : PairingUiState

    data class PhoneRole(
        val selectedRole: PairingRole = PairingRole.FAMILY_REMOTE,
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class PhoneStarting(
        val role: PairingRole,
    ) : PairingUiState

    data class PhoneSession(
        val session: PhoneSessionView,
        val cancelling: Boolean = false,
        val message: PairingMessage? = null,
    ) : PairingUiState

    data class PhoneApproval(
        val approval: PhoneApprovalInfo,
        /** 0 = approve (right), 1 = reject (left). Default is safe reject. */
        val focusedDecision: Int = 1,
        val submitting: Boolean = false,
    ) : PairingUiState

    data class PhoneResult(
        val outcome: PhoneOutcome,
    ) : PairingUiState

    data class Grants(
        val paired: PairingPairedInfo,
        val grants: List<PairingGrantView> = emptyList(),
        val loading: Boolean = true,
        val focus: GrantsFocus = GrantsFocus(),
        val confirm: GrantsConfirm? = null,
        val busy: Boolean = false,
        val message: PairingMessage? = null,
    ) : PairingUiState {
        val activeGrants: List<PairingGrantView> get() = grants.filter { it.active }
    }
}

// ---------------------------------------------------------------------------
// Commands returned by the local key handler
// ---------------------------------------------------------------------------

internal sealed interface PairingCommand {
    data object RefreshOverview : PairingCommand

    /**
     * Snapshot of the 8-digit console code. [toString] is redacted and the
     * array is zeroed by the controller in `finally` after the attempt.
     */
    class ClaimConsole(
        val hostInput: String,
        val serverBaseUrl: String,
        val code: CharArray,
        val operationId: Long,
    ) : PairingCommand {
        override fun toString(): String =
            "ClaimConsole(serverBaseUrl=$serverBaseUrl, code=<redacted>, operationId=$operationId)"
    }

    data object PollConsoleClaim : PairingCommand
    data object CancelConsoleClaim : PairingCommand

    data class CreatePhoneSession(
        val role: PairingRole,
        val operationId: Long,
    ) : PairingCommand

    data object PollPhoneSession : PairingCommand
    data object CancelPhoneSession : PairingCommand
    data object ApprovePhysical : PairingCommand
    data object RejectPhysical : PairingCommand

    data object LoadGrants : PairingCommand
    data class RevokeGrant(val grantId: String) : PairingCommand
    data object Unpair : PairingCommand
}

// ---------------------------------------------------------------------------
// Pure display / timing helpers
// ---------------------------------------------------------------------------

internal fun remainingSeconds(deadline: Instant, now: Instant): Long {
    val remaining: Duration = Duration.between(now, deadline)
    if (remaining.isNegative || remaining.isZero) return 0L
    return remaining.seconds + if (remaining.nano > 0) 1L else 0L
}

internal fun formatCountdown(deadline: Instant, now: Instant): String {
    val seconds = remainingSeconds(deadline, now)
    val minutes = seconds / 60
    val secs = seconds % 60
    return "%d:%02d".format(minutes, secs)
}

internal fun isExpired(deadline: Instant, now: Instant): Boolean = !deadline.isAfter(now)

internal fun phoneOutcomeText(outcome: PhoneOutcome): Pair<String, String> = when (outcome) {
    is PhoneOutcome.Approved -> "הטלפון צומד לחדר ${outcome.roomName}" to
        "הגישה נוצרה בתפקיד ${roleLabel(outcome.role)}. ההרשאה נשמרת בשרת וניתנת לביטול מהטלוויזיה."
    is PhoneOutcome.Rejected -> "בקשת הצימוד נדחתה" to
        "לא ניתנה הרשאה חדשה. הטלפון לא קיבל גישה לחדר ${outcome.roomName}."
    is PhoneOutcome.Cancelled -> "קוד הצימוד בוטל מקומית" to
        "הקוד הוסר מהמכשיר ולא ישמש יותר במכשיר זה. לא ניתנה הרשאה חדשה."
    is PhoneOutcome.Expired -> when (outcome.stage) {
        PhoneExpiryStage.Code -> "פג תוקף קוד הצימוד" to
            "יש ליצור קוד צימוד חדש כדי לחבר טלפון."
        PhoneExpiryStage.Approval -> "חלון האישור הפיזי פג" to
            "לא ניתנה הרשאה. יש ליצור קוד צימוד חדש ולאשר שוב בשלט."
    }
    is PhoneOutcome.Closed -> when (outcome.status) {
        "expired" -> "פג תוקף קוד הצימוד" to
            "יש ליצור קוד צימוד חדש כדי לחבר טלפון."
        "consumed" -> "קוד הצימוד כבר אינו פעיל" to
            "יש ליצור קוד צימוד חדש. לא מנסים להשלים צימוד נוסף על אותו קוד."
        "cancelled" -> "סשן הצימוד בוטל" to
            "יש ליצור קוד צימוד חדש כדי לחבר טלפון."
        else -> "קוד הצימוד אינו פעיל יותר" to
            "יש ליצור קוד צימוד חדש. לא נוצרה הרשאה חדשה."
    }
    is PhoneOutcome.Failed -> "הצימוד לא הושלם" to outcome.text
}
