package io.github.davidrotner.masach.remote.pairing

import java.time.Duration
import java.time.Instant

enum class PairingRole(val wire: String, val hebrewLabel: String) {
    ROOM_OWNER("room_owner", "בעלים בבית"),
    FAMILY_REMOTE("family_remote", "שלט משפחתי"),
    GUEST_SHARE("guest_share", "שיתוף אורח");

    companion object {
        fun fromWire(value: String): PairingRole? = values().firstOrNull { it.wire == value }
    }
}

enum class PairingClaimKind(val wire: String, val challengePurpose: PairingPurpose, val pendingStatus: String) {
    TV("tv", PairingPurpose.TV_CLAIM, "pending_console_approval"),
    BROWSER("browser", PairingPurpose.BROWSER_CLAIM, "pending_physical_approval")
}

data class PairingRoom(val id: String, val name: String) {
    override fun toString(): String = "PairingRoom(id=$id)"
}

data class TvVersionInfo(
    val versionName: String,
    val versionCode: Int,
    val channel: String,
    val gitRevision: String? = null,
) {
    init {
        require(PairingPatterns.SEMVER.matches(versionName) && versionName.length <= 64) { "versionName" }
        require(versionCode in 1..2_100_000_000) { "versionCode" }
        require(channel in setOf("stable", "beta", "debug")) { "channel" }
        require(gitRevision == null || gitRevision == "unknown" || PairingPatterns.GIT_REVISION.matches(gitRevision)) {
            "gitRevision"
        }
    }

    internal fun toJsonValue(): JsonValue.Obj = JsonValue.Obj(
        linkedMapOf(
            "versionName" to JsonValue.Str(versionName),
            "versionCode" to JsonValue.Num(versionCode.toString(), versionCode.toDouble()),
            "channel" to JsonValue.Str(channel),
            "gitRevision" to when (gitRevision) {
                null -> JsonValue.Null
                else -> JsonValue.Str(gitRevision)
            },
        )
    )
}

class PairingChallenge internal constructor(
    val challengeId: String,
    val nonce: String,
    val purpose: PairingPurpose,
    val expiresAt: Instant,
    val receivedAt: Instant,
) {
    fun isExpired(now: Instant): Boolean = !expiresAt.isAfter(now)

    fun remaining(now: Instant): Duration = Duration.between(now, expiresAt).coerceAtLeast(Duration.ZERO)

    override fun toString(): String =
        "PairingChallenge(challengeId=$challengeId, purpose=${purpose.wire}, expiresAt=$expiresAt)"
}

/**
 * mTLS-bound TV certificate renewal challenge. It is distinct from enrollment
 * challenges and is only usable by the same device, room and authenticated
 * certificate for the new-key renewal proof.
 */
class TvRenewalChallenge internal constructor(
    val challengeId: String,
    val nonce: String,
    val purpose: PairingPurpose,
    val deviceId: String,
    val roomId: String,
    val authCertificateFingerprintSha256: String,
    val expiresAt: Instant,
    val receivedAt: Instant,
) {
    fun isExpired(now: Instant): Boolean = !expiresAt.isAfter(now)

    fun remaining(now: Instant): Duration = Duration.between(now, expiresAt).coerceAtLeast(Duration.ZERO)

    override fun toString(): String =
        "TvRenewalChallenge(challengeId=$challengeId, deviceId=$deviceId, roomId=$roomId, expiresAt=$expiresAt)"
}

/**
 * Pending claim returned by the server (202 or poll). Never contains an
 * enrollment/grant; [pollSecret] is only sent in request bodies.
 */
class TvClaimPending internal constructor(
    val claimId: String,
    val pollSecret: String,
    val kind: PairingClaimKind,
    val status: String,
    val verificationNumber: String,
    val expiresAt: Instant,
    val receivedAt: Instant,
) {
    fun isExpired(now: Instant): Boolean = !expiresAt.isAfter(now)

    fun remaining(now: Instant): Duration = Duration.between(now, expiresAt).coerceAtLeast(Duration.ZERO)

    override fun toString(): String =
        "TvClaimPending(claimId=$claimId, kind=${kind.wire}, status=$status, expiresAt=$expiresAt)"
}

sealed interface TvClaimPollResult {
    data class Pending(val pending: TvClaimPending) : TvClaimPollResult
    data class Approved(val enrollment: ValidatedTvEnrollment) : TvClaimPollResult
    data class Rejected(val reason: String) : TvClaimPollResult
    data class Expired(val at: Instant) : TvClaimPollResult
    data class Consumed(val claimId: String) : TvClaimPollResult
}

data class TvPairingSession(
    val pairingSessionId: String,
    val room: PairingRoom,
    val requestedRole: PairingRole,
    val code: String,
    val verificationNumber: String,
    val fixedUrl: String,
    val expiresAt: Instant,
    val maxAttempts: Int,
    internal val receivedAt: Instant,
) {
    fun isExpired(now: Instant): Boolean = !expiresAt.isAfter(now)
    fun remaining(now: Instant): Duration = Duration.between(now, expiresAt).coerceAtLeast(Duration.ZERO)

    override fun toString(): String =
        "TvPairingSession(id=$pairingSessionId, role=${requestedRole.wire}, expiresAt=$expiresAt)"
}

data class PendingBrowserClaim(
    val claimId: String,
    val requestedRole: PairingRole,
    val room: PairingRoom,
    val verificationNumber: String,
    val expiresAt: Instant,
) {
    override fun toString(): String =
        "PendingBrowserClaim(claimId=$claimId, role=${requestedRole.wire}, expiresAt=$expiresAt)"
}

data class TvPairingSessionStatus(
    val pairingSessionId: String,
    val status: String,
    val expiresAt: Instant,
    val claims: List<PendingBrowserClaim>,
) {
    val isOpen: Boolean get() = status == "open"
}

enum class TvClaimDecision(val wire: String) {
    APPROVE("approve"),
    REJECT("reject")
}

/**
 * Wire payload for a TV physical decision. Constructed only by
 * [TvPhysicalApprovalState] from an authentic physical remote event.
 */
data class TvPairingDecisionPayload(
    val claimId: String,
    val decision: TvClaimDecision,
    val verificationNumber: String,
) {
    internal fun toJson(): String = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str(PairingValidation.PROTOCOL_VERSION),
        "decision" to JsonValue.Str(decision.wire),
        "verificationNumber" to JsonValue.Str(verificationNumber),
        "physicalRemoteConfirmed" to JsonValue.Bool(true),
        "approvalChannel" to JsonValue.Str("physical_remote_local_modal"),
    )
}

data class PairingDecisionResult(
    val claimId: String,
    val status: String,
    val decidedAt: Instant,
    val grantId: String?,
)

internal object PairingConst {
    const val MAX_ATTEMPTS = 5
    const val CHALLENGE_TTL_SECONDS = 120L
    const val CODE_TTL_SECONDS = 120L
    const val FIXED_PAIR_PATH = "/pair"
}
