package io.github.davidrotner.masach.remote.mirroring

/**
 * SPEC S1/S2 mirroring trial receiver constants.
 *
 * The receiver must poll authorization every second and independently stop
 * after at most five seconds without a fresh allowed decision, using only its
 * own monotonic clock. Media frames never extend these limits.
 */
const val MIRRORING_FRESHNESS_INTERVAL_NANOS: Long = 1_000_000_000L
const val MIRRORING_AUTHORIZATION_TIMEOUT_NANOS: Long = 5_000_000_000L

internal const val NANOS_PER_SECOND: Double = 1_000_000_000.0
internal const val MAX_VALIDITY_SECONDS: Double =
    MIRRORING_AUTHORIZATION_TIMEOUT_NANOS / NANOS_PER_SECOND

enum class MirroringParty(val wireValue: String) {
    TV("tv"),
    IOS("ios");

    companion object {
        fun fromWire(value: String?): MirroringParty? =
            entries.firstOrNull { it.wireValue == value }
    }
}

enum class MirroringSessionState(val wireValue: String) {
    PENDING_APPROVAL("pending_approval"),
    READY("ready"),
    ACTIVE("active"),
    STOPPED("stopped");

    companion object {
        fun fromWire(value: String?): MirroringSessionState? =
            entries.firstOrNull { it.wireValue == value }
    }
}

enum class MirroringStopReason(val wireValue: String) {
    STOPPED_BY_TV("stopped_by_tv"),
    STOPPED_BY_IOS("stopped_by_ios"),
    DEVICE_LOCKED("device_locked"),
    PERMISSION_REVOKED("permission_revoked"),
    AUTHORIZATION_REVOKED("authorization_revoked"),
    TV_DISCONNECTED("tv_disconnected"),
    IOS_DISCONNECTED("ios_disconnected"),
    MEDIA_DISCONNECTED("media_disconnected"),
    AUTHORIZATION_TIMEOUT("authorization_timeout"),
    LIFECYCLE_STOPPED("lifecycle_stopped"),
    INVALID_VALIDITY("invalid_validity"),
    NOT_AUTHORIZED("not_authorized");

    companion object {
        /**
         * Maps hub decisions and local reasons onto the fixed stop-reason set.
         * Unknown or absent reasons fail closed as [NOT_AUTHORIZED].
         */
        fun fromWire(value: String?): MirroringStopReason =
            entries.firstOrNull { it.wireValue == value } ?: NOT_AUTHORIZED
    }
}

enum class MirroringRejectionCode {
    WRONG_SESSION,
    WRONG_OWNER,
    WRONG_ROOM,
    WRONG_DEVICE,
    WRONG_PARTY,
    AUTO_RESTART_FORBIDDEN,
    ALREADY_STOPPED,
    INVALID_SEQUENCE,
    STALE_SEQUENCE,
    INVALID_PROBE,
    STALE_PROBE,
    NO_ACTIVE_SESSION,
    SESSION_ACTIVE,
    SESSION_RETIRED,
}

internal val MIRRORING_ID_REGEX = Regex("^[A-Za-z0-9._:-]{1,64}$")

internal fun isValidMirroringId(value: String?): Boolean =
    value != null && MIRRORING_ID_REGEX.matches(value)

/**
 * Local authenticated session envelope for one TV receiver. Every decision,
 * frame callback and stop operation is checked against this binding; IDs are
 * opaque and never logged or included in toString().
 */
data class MirroringReceiverBinding(
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val tvDeviceId: String,
) {
    init {
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(ownerId.isNotBlank()) { "ownerId must not be blank" }
        require(roomId.isNotBlank()) { "roomId must not be blank" }
        require(tvDeviceId.isNotBlank()) { "tvDeviceId must not be blank" }
    }

    override fun toString(): String = "MirroringReceiverBinding(redacted)"
}

/**
 * Receiver-side view of a hub authorization decision, produced by a future
 * authenticated TV endpoint. `checkedAtMono` from the hub is intentionally
 * absent: the receiver only trusts its own monotonic receive time. The
 * `checkIntervalSeconds` value is ignored because the local cadence is fixed
 * at one second.
 */
data class MirroringReceiverDecision(
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val tvDeviceId: String,
    val party: MirroringParty,
    val state: MirroringSessionState,
    val allowed: Boolean,
    val sequence: Long,
    val validForSeconds: Double,
    val reason: String = "",
    val checkIntervalSeconds: Double = 1.0,
    val stopLocal: Boolean = false,
    val clearFrame: Boolean = false,
    val stopCapture: Boolean = false,
    val freshnessWasOverdue: Boolean = false,
    val autoRestart: Boolean = false,
    val probeId: String? = null,
) {
    override fun toString(): String = "MirroringReceiverDecision(redacted)"
}

/** Outgoing probe request built from one bound TV receiver session. */
data class MirroringProbeRequest(
    val probeId: String,
    val sessionId: String,
    val ownerId: String,
    val roomId: String,
    val party: MirroringParty,
    val deviceId: String,
    val sequence: Long,
) {
    override fun toString(): String = "MirroringProbeRequest(redacted)"
}

sealed interface MirroringProbeResult {
    data class Accepted(
        val sequence: Long,
        val sentAtMonoNanos: Long,
    ) : MirroringProbeResult

    data class Rejected(val code: MirroringRejectionCode) : MirroringProbeResult
}

sealed interface MirroringProbeRequestResult {
    data class Prepared(val request: MirroringProbeRequest) : MirroringProbeRequestResult

    data class Rejected(val code: MirroringRejectionCode) : MirroringProbeRequestResult
}

sealed interface MirroringDecisionResult {
    data class Accepted(
        val sequence: Long,
        val deadlineMonoNanos: Long,
        val nextProbeMonoNanos: Long,
    ) : MirroringDecisionResult

    data class Stopped(val reason: MirroringStopReason) : MirroringDecisionResult

    data class Rejected(val code: MirroringRejectionCode) : MirroringDecisionResult
}

sealed interface MirroringSessionStartResult {
    data class Started(val generation: Long) : MirroringSessionStartResult

    data class Rejected(val code: MirroringRejectionCode) : MirroringSessionStartResult
}

data class MirroringStopResult(
    val hadSession: Boolean,
    val stopReason: MirroringStopReason?,
    val teardownRan: Boolean,
)

data class MirroringTickResult(
    val probeRequested: Boolean,
    val stopped: Boolean,
    val stopReason: MirroringStopReason?,
    val nextWakeupMonoNanos: Long?,
)

/** Redacted receiver state for integration and tests; contains no IDs or frames. */
data class MirroringReceiverSnapshot(
    val generation: Long,
    val sessionBound: Boolean,
    val stopped: Boolean,
    val stopReason: MirroringStopReason?,
    val lastSequence: Long?,
    val authorizationDeadlineMonoNanos: Long?,
    val nextProbeMonoNanos: Long?,
    val nextProbeDueMonoNanos: Long?,
    val mediaAllowedNow: Boolean,
    val teardownPerformed: Boolean,
)
