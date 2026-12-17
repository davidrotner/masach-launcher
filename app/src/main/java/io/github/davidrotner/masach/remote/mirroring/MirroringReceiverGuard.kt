package io.github.davidrotner.masach.remote.mirroring

import kotlin.math.min

/**
 * Pure receiver-side authorization guard for one TV mirroring session.
 *
 * It is bound to one session/owner/room/TV envelope, uses only the supplied
 * monotonic clock, accepts strictly increasing positive sequences, clamps any
 * server validity to five seconds from local receipt, and latches stopped.
 * A stopped guard cannot be restarted or accept another decision; recovery
 * requires a brand-new session with new physical TV approval and iOS consent.
 */
class MirroringReceiverGuard(
    val binding: MirroringReceiverBinding,
    private val clock: () -> Long = { System.nanoTime() },
) {
    private val startedAtMonoNanos: Long = clock()

    var stopped: Boolean = false
        private set

    var stopReason: MirroringStopReason? = null
        private set

    var lastSequence: Long? = null
        private set

    var authorizationDeadlineMonoNanos: Long? = null
        private set

    var nextProbeMonoNanos: Long? = null
        private set

    private var lastProbeSequence: Long = 0L
    private var pendingProbeId: String? = null
    private var pendingProbeSequence: Long = 0L
    private var pendingProbeSentAtMonoNanos: Long = 0L

    internal val initialProbeMonoNanos: Long
        get() = startedAtMonoNanos

    val nextProbeSequence: Long
        get() = maxOf(lastSequence ?: 0L, lastProbeSequence) + 1L

    /**
     * Registers a locally sent probe before its request is handed to the
     * authenticated transport. Decisions must match the latest pending probe
     * and derive their deadline from [nowMonoNanos], never a server clock.
     */
    fun beginProbe(
        probeId: String,
        nowMonoNanos: Long = clock(),
    ): MirroringProbeResult {
        if (stopped) return MirroringProbeResult.Rejected(MirroringRejectionCode.ALREADY_STOPPED)
        if (!isValidMirroringId(probeId)) {
            return MirroringProbeResult.Rejected(MirroringRejectionCode.INVALID_PROBE)
        }
        val sequence = nextProbeSequence
        lastProbeSequence = sequence
        pendingProbeId = probeId
        pendingProbeSequence = sequence
        pendingProbeSentAtMonoNanos = nowMonoNanos
        return MirroringProbeResult.Accepted(sequence, nowMonoNanos)
    }

    /**
     * Earliest time this receiver must stop without a fresh allowed decision.
     * Before the first allowed decision the five seconds run from session
     * bind time, so an unreachable hub cannot keep a session waiting forever.
     */
    val cutoffDeadlineMonoNanos: Long
        get() = authorizationDeadlineMonoNanos
            ?: saturatingAdd(startedAtMonoNanos, MIRRORING_AUTHORIZATION_TIMEOUT_NANOS)

    fun acceptDecision(decision: MirroringReceiverDecision): MirroringDecisionResult {
        if (decision.sessionId != binding.sessionId) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_SESSION)
        }
        if (decision.ownerId != binding.ownerId) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_OWNER)
        }
        if (decision.roomId != binding.roomId) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_ROOM)
        }
        if (decision.tvDeviceId != binding.tvDeviceId) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_DEVICE)
        }
        if (decision.party != MirroringParty.TV) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_PARTY)
        }
        if (decision.autoRestart) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.AUTO_RESTART_FORBIDDEN)
        }
        if (stopped) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.ALREADY_STOPPED)
        }
        if (decision.sequence <= 0L) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.INVALID_SEQUENCE)
        }
        val previousSequence = lastSequence
        if (previousSequence != null && decision.sequence <= previousSequence) {
            return MirroringDecisionResult.Rejected(MirroringRejectionCode.STALE_SEQUENCE)
        }
        val now = clock()
        val probeId = decision.probeId
        val baseTime: Long
        if (probeId != null) {
            val pendingId = pendingProbeId
            if (pendingId == null ||
                pendingId != probeId ||
                pendingProbeSequence != decision.sequence
            ) {
                return MirroringDecisionResult.Rejected(MirroringRejectionCode.STALE_PROBE)
            }
            pendingProbeId = null
            baseTime = pendingProbeSentAtMonoNanos
        } else {
            baseTime = now
        }

        if (!decision.allowed || decision.stopLocal || decision.state != MirroringSessionState.ACTIVE) {
            val reason = MirroringStopReason.fromWire(decision.reason)
            stop(reason)
            return MirroringDecisionResult.Stopped(stopReason ?: reason)
        }

        val validFor = decision.validForSeconds
        if (!validFor.isFinite() || validFor <= 0.0) {
            stop(MirroringStopReason.INVALID_VALIDITY)
            return MirroringDecisionResult.Stopped(MirroringStopReason.INVALID_VALIDITY)
        }
        val validNanos = (min(validFor, MAX_VALIDITY_SECONDS) * NANOS_PER_SECOND).toLong()
        if (validNanos <= 0L) {
            stop(MirroringStopReason.INVALID_VALIDITY)
            return MirroringDecisionResult.Stopped(MirroringStopReason.INVALID_VALIDITY)
        }

        val deadline = saturatingAdd(baseTime, validNanos)
        if (probeId != null && now >= deadline) {
            stop(MirroringStopReason.AUTHORIZATION_TIMEOUT)
            return MirroringDecisionResult.Stopped(MirroringStopReason.AUTHORIZATION_TIMEOUT)
        }
        val nextProbe = saturatingAdd(now, MIRRORING_FRESHNESS_INTERVAL_NANOS)
        lastSequence = decision.sequence
        authorizationDeadlineMonoNanos = deadline
        nextProbeMonoNanos = nextProbe
        return MirroringDecisionResult.Accepted(
            sequence = decision.sequence,
            deadlineMonoNanos = deadline,
            nextProbeMonoNanos = nextProbe,
        )
    }

    /**
     * Enforces the local cutoff. Before the first allowed decision this returns
     * false without stopping until the five-second initial deadline passes.
     * Never called from media callbacks in a way that extends authorization.
     */
    fun mediaAllowed(nowMonoNanos: Long = clock()): Boolean {
        if (stopped) return false
        val deadline = authorizationDeadlineMonoNanos
        if (deadline == null) {
            if (nowMonoNanos >= cutoffDeadlineMonoNanos) {
                stop(MirroringStopReason.AUTHORIZATION_TIMEOUT)
            }
            return false
        }
        if (nowMonoNanos >= deadline) {
            stop(MirroringStopReason.AUTHORIZATION_TIMEOUT)
            return false
        }
        return true
    }

    /**
     * Gate for decoder/video callbacks. A stale session id is ignored without
     * touching the current session. A matching frame never extends the
     * deadline; continuous frames stop at the same cutoff as an idle surface.
     */
    fun onMediaFrame(sessionId: String, nowMonoNanos: Long = clock()): Boolean {
        if (sessionId != binding.sessionId) return false
        return mediaAllowed(nowMonoNanos)
    }

    fun isProbeDue(nowMonoNanos: Long = clock()): Boolean {
        if (stopped) return false
        val due = nextProbeMonoNanos ?: return true
        return nowMonoNanos >= due
    }

    fun stop(reason: MirroringStopReason) {
        if (!stopped) {
            stopped = true
            stopReason = reason
            nextProbeMonoNanos = null
            pendingProbeId = null
        }
    }
}

internal fun saturatingAdd(a: Long, b: Long): Long {
    if (b <= 0L) return a
    return if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}
