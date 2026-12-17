package io.github.davidrotner.masach.remote.profile

import io.github.davidrotner.masach.data.profile.ProfileValidator
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Duration
import java.time.Instant

/** Frozen 2.1 profile commit/result constants from contracts/v1 and PROFILE-2.1.md. */
object ProfileContract {
    const val SCHEMA_VERSION: Int = 1
    const val PROTOCOL_VERSION: String = "1.0"
    const val OWNER_VIEW: String = "owner"
    const val MAX_FIELDS: Int = 7
    const val MAX_ITEMS: Int = 512
    const val MAX_NICKNAME_CODE_POINTS: Int = 32
    const val MAX_ROOM_NAME_CODE_POINTS: Int = 64
    const val COMMIT_EXPIRY_MS: Long = 5_000L
    const val DEDUPE_WINDOW_MS: Long = 600_000L
    const val COMMIT_MESSAGE_TYPE: String = "profile.commit"
    const val RESULT_MESSAGE_TYPE: String = "profile.result"

    private val OWNER_ETAG = Regex("^\"masach-profile-v1:([0-9]+):owner\"$")

    fun ownerEtag(revision: Long): String {
        require(revision >= 0L) { "revision" }
        return "\"masach-profile-v1:$revision:$OWNER_VIEW\""
    }

    fun parseOwnerRevision(etag: String): Long? =
        OWNER_ETAG.matchEntire(etag)?.groupValues?.getOrNull(1)?.toLongOrNull()
}

/** One complete editable profile payload carried by profile.commit. */
data class ProfileEditableFields(
    val schemaVersion: Int = ProfileContract.SCHEMA_VERSION,
    val selectionMode: SelectionMode = SelectionMode.ALL,
    val order: List<String> = emptyList(),
    val hidden: List<String> = emptyList(),
    val wallpaperId: String = "mountains",
    val motionEnabled: Boolean = false,
    val nickname: String = "",
    val roomName: String = "",
) {
    override fun toString(): String =
        "ProfileEditableFields(schemaVersion=$schemaVersion, mode=${selectionMode.wireValue}, " +
            "orderCount=${order.size}, hiddenCount=${hidden.size}, motionEnabled=$motionEnabled, " +
            "nicknameLength=${nickname.codePointCount(0, nickname.length)}, " +
            "roomNameLength=${roomName.codePointCount(0, roomName.length)})"
}

enum class ProfileFieldIssue {
    UNSUPPORTED_SCHEMA,
    TOO_MANY_ORDER,
    DUPLICATE_ORDER,
    INVALID_ORDER_PACKAGE,
    TOO_MANY_HIDDEN,
    DUPLICATE_HIDDEN,
    INVALID_HIDDEN_PACKAGE,
    HIDDEN_NOT_IN_ORDER,
    INVALID_WALLPAPER_ID,
    INVALID_NICKNAME,
    INVALID_ROOM_NAME,
}

object ProfileWireValidation {
    fun validate(fields: ProfileEditableFields): ProfileFieldIssue? {
        if (fields.schemaVersion != ProfileContract.SCHEMA_VERSION) {
            return ProfileFieldIssue.UNSUPPORTED_SCHEMA
        }
        if (fields.order.size > ProfileContract.MAX_ITEMS) return ProfileFieldIssue.TOO_MANY_ORDER
        val seenOrder = HashSet<String>(fields.order.size)
        for (pkg in fields.order) {
            if (!seenOrder.add(pkg)) return ProfileFieldIssue.DUPLICATE_ORDER
            if (!ProfileValidator.isContractPackageId(pkg)) {
                return ProfileFieldIssue.INVALID_ORDER_PACKAGE
            }
        }
        if (fields.hidden.size > ProfileContract.MAX_ITEMS) return ProfileFieldIssue.TOO_MANY_HIDDEN
        val seenHidden = HashSet<String>(fields.hidden.size)
        for (pkg in fields.hidden) {
            if (!seenHidden.add(pkg)) return ProfileFieldIssue.DUPLICATE_HIDDEN
            if (!ProfileValidator.isContractPackageId(pkg)) {
                return ProfileFieldIssue.INVALID_HIDDEN_PACKAGE
            }
            if (pkg !in seenOrder) return ProfileFieldIssue.HIDDEN_NOT_IN_ORDER
        }
        if (!ProfileValidator.isContractWallpaperId(fields.wallpaperId)) {
            return ProfileFieldIssue.INVALID_WALLPAPER_ID
        }
        if (fields.nickname.codePointCount(0, fields.nickname.length) > ProfileContract.MAX_NICKNAME_CODE_POINTS ||
            fields.nickname.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            return ProfileFieldIssue.INVALID_NICKNAME
        }
        val roomCount = fields.roomName.codePointCount(0, fields.roomName.length)
        if (roomCount !in 1..ProfileContract.MAX_ROOM_NAME_CODE_POINTS ||
            fields.roomName.any { it.code < 0x20 || it.code == 0x7F }
        ) {
            return ProfileFieldIssue.INVALID_ROOM_NAME
        }
        return null
    }
}

/** Hub -> TV typed 2.1 profile.commit message. */
data class ProfileCommit(
    val connectionId: String,
    val targetInstanceId: String,
    val requestId: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val expectedRevision: Long,
    val expectedEtag: String,
    val profile: ProfileEditableFields,
) {
    init {
        require(expiresAt.isAfter(issuedAt)) { "expiresAt" }
        require(Duration.between(issuedAt, expiresAt).toMillis() <= ProfileContract.COMMIT_EXPIRY_MS) {
            "expiry too long"
        }
        require(expectedRevision >= 0L) { "expectedRevision" }
    }

    override fun toString(): String =
        "ProfileCommit(requestId=$requestId, expectedRevision=$expectedRevision, " +
            "profile=$profile)"
}

enum class ProfileResultStatus(val wire: String) {
    APPLIED("applied"),
    REJECTED("rejected");
}

enum class ProfileRejectionCode(val wire: String, val retryable: Boolean) {
    REVISION_MISMATCH("revision_mismatch", true),
    PROFILE_LOCKED("profile_locked", true),
    INVALID_PROFILE("invalid_profile", false),
    APPROVAL_MODAL_ACTIVE("approval_modal_active", true),
    EXPIRED("expired", true),
    STALE_INSTANCE("stale_instance", false),
    OUT_OF_ORDER("out_of_order", false),
    DUPLICATE_CONFLICT("duplicate_conflict", false);

    companion object {
        fun fromWire(value: String): ProfileRejectionCode? =
            entries.firstOrNull { it.wire == value }
    }
}

data class ProfileRejection(
    val code: ProfileRejectionCode,
    val retryable: Boolean = code.retryable,
)

/** TV -> hub typed 2.1 profile.result payload (device/instance are added by the socket builder). */
data class ProfileResult(
    val requestId: String,
    val status: ProfileResultStatus,
    val completedAt: Instant,
    val duplicate: Boolean = false,
    val revision: Long,
    val etag: String,
    val rejection: ProfileRejection? = null,
) {
    init {
        require(revision >= 0L) { "revision" }
        require(etag == ProfileContract.ownerEtag(revision)) { "etag" }
        when (status) {
            ProfileResultStatus.APPLIED -> require(rejection == null) { "applied has no rejection" }
            ProfileResultStatus.REJECTED -> require(rejection != null) { "rejected requires rejection" }
        }
    }

    override fun toString(): String =
        "ProfileResult(requestId=$requestId, status=${status.wire}, revision=$revision, " +
            "duplicate=$duplicate, rejection=${rejection?.code?.wire}, retryable=${rejection?.retryable})"
}

/** Local snapshot + durable remote revision exposed by the ProfileStore boundary. */
data class ProfileLocalState(
    val revision: Long,
    val snapshot: io.github.davidrotner.masach.data.profile.ProfileSnapshot,
    val remoteBaseline: io.github.davidrotner.masach.data.profile.ProfileSnapshot?,
)

sealed interface ProfileApplyOutcome {
    data class Applied(
        val revision: Long,
        val snapshot: io.github.davidrotner.masach.data.profile.ProfileSnapshot,
    ) : ProfileApplyOutcome

    data class Stale(
        val currentRevision: Long,
        val currentSnapshot: io.github.davidrotner.masach.data.profile.ProfileSnapshot? = null,
    ) : ProfileApplyOutcome

    data class Conflict(
        val currentRevision: Long,
        val currentSnapshot: io.github.davidrotner.masach.data.profile.ProfileSnapshot? = null,
    ) : ProfileApplyOutcome

    data class Rejected(val errors: List<String>) : ProfileApplyOutcome

    data object StorageFailure : ProfileApplyOutcome
}

/** Durable applied-operation receipt persisted atomically by ProfileStore. */
data class DurableProfileReceipt(
    val requestId: String,
    val operationFingerprint: String,
    val result: ProfileResult,
) {
    override fun toString(): String =
        "DurableProfileReceipt(requestId=$requestId, revision=${result.revision})"
}

/** Pure boundary implemented by the Android runtime over Settings/ProfileStore. */
interface RemoteProfilePort {
    fun readLocalState(): ProfileLocalState

    /**
     * Atomically rechecks expectedRevision/local baseline, validates and
     * persists [proposed] with the next revision. Must not return Applied
     * before durable commit succeeds; history and private keys stay intact.
     */
    fun applyRemoteProfile(expectedRevision: Long, proposed: io.github.davidrotner.masach.data.profile.ProfileSnapshot): ProfileApplyOutcome

    /**
     * Optional receipt-aware overload: production persists the applied
     * operation fingerprint/revision/etag atomically with the profile write so
     * reconnect replay can be answered without reapplying. Default delegates
     * to [applyRemoteProfile] for lightweight test ports.
     */
    fun applyRemoteProfileWithReceipt(
        expectedRevision: Long,
        proposed: io.github.davidrotner.masach.data.profile.ProfileSnapshot,
        requestId: String,
        operationFingerprint: String,
        completedAt: Instant,
    ): ProfileApplyOutcome = applyRemoteProfile(expectedRevision, proposed)

    /** Last durable applied receipt, if any (survives process death). */
    fun readDurableAppliedReceipt(): DurableProfileReceipt? = null

    /** Home refresh notification after confirmed persistence. */
    fun onRemoteProfileApplied(revision: Long, snapshot: io.github.davidrotner.masach.data.profile.ProfileSnapshot) {}
}
