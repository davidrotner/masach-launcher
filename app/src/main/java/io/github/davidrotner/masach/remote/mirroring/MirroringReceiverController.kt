package io.github.davidrotner.masach.remote.mirroring

/** Main-thread surface port; implementations must hide/mask and clear synchronously. */
fun interface MirroringVideoSurface {
    fun maskAndClear()
}

/**
 * Main-thread media teardown port for a future direct media transport/decoder.
 * It must synchronously stop receiving/decoding, drop all frames and release
 * media resources. It must never start capture or reconnect/restart media.
 */
fun interface MirroringMediaTeardown {
    fun tearDown()
}

/** Minimal main-loop abstraction so the safety controller stays JVM-testable. */
interface MirroringMainThread {
    fun isMainThread(): Boolean

    /** Runs [action] synchronously on the main thread, blocking if called elsewhere. */
    fun runOnMainSync(action: () -> Unit)
}

/**
 * Receiver-side orchestration around [MirroringReceiverGuard], a video surface
 * mask/clear port and a media teardown port.
 *
 * All state changes and both teardown steps run on the main thread; an off-main
 * caller blocks until the main thread has synchronously masked/cleared the
 * surface and torn down media. The controller never starts capture, media,
 * endpoints or timers of its own. [onProbeRequired] is a non-blocking hint for
 * a future authenticated endpoint to perform the one-second freshness check.
 *
 * Recovery from any stop is an explicit [startSession] with a brand-new
 * session id; retired session ids are rejected and never auto-restarted.
 */
class MirroringReceiverController(
    private val surface: MirroringVideoSurface,
    private val media: MirroringMediaTeardown,
    private val mainThread: MirroringMainThread,
    private val onProbeRequired: (MirroringReceiverBinding) -> Unit,
    private val clock: () -> Long = { System.nanoTime() },
) {
    private var generation: Long = 0L
    private var guard: MirroringReceiverGuard? = null
    private var binding: MirroringReceiverBinding? = null
    private var nextProbeDueMonoNanos: Long? = null
    private var tornDownGeneration: Long = 0L
    private val retiredSessionIds = HashSet<String>()

    val currentGeneration: Long
        get() = onMain { generation }

    fun startSession(binding: MirroringReceiverBinding): MirroringSessionStartResult = onMain {
        val existing = guard
        if (existing != null && !existing.stopped) {
            return@onMain MirroringSessionStartResult.Rejected(MirroringRejectionCode.SESSION_ACTIVE)
        }
        if (binding.sessionId in retiredSessionIds) {
            return@onMain MirroringSessionStartResult.Rejected(MirroringRejectionCode.SESSION_RETIRED)
        }
        generation += 1L
        val nextGuard = MirroringReceiverGuard(binding, clock)
        guard = nextGuard
        this.binding = binding
        nextProbeDueMonoNanos = nextGuard.initialProbeMonoNanos
        MirroringSessionStartResult.Started(generation)
    }

    /**
     * Registers one outgoing probe on the main thread before a future
     * authenticated transport sends it. The request is bound to this session
     * and uses the locally recorded send time for delayed-reply cutoff.
     */
    fun prepareProbe(
        probeId: String,
        nowMonoNanos: Long = clock(),
    ): MirroringProbeRequestResult = onMain {
        val current = guard
            ?: return@onMain MirroringProbeRequestResult.Rejected(
                MirroringRejectionCode.NO_ACTIVE_SESSION,
            )
        val currentBinding = binding
            ?: return@onMain MirroringProbeRequestResult.Rejected(
                MirroringRejectionCode.NO_ACTIVE_SESSION,
            )
        when (val result = current.beginProbe(probeId, nowMonoNanos)) {
            is MirroringProbeResult.Accepted -> MirroringProbeRequestResult.Prepared(
                MirroringProbeRequest(
                    probeId = probeId,
                    sessionId = currentBinding.sessionId,
                    ownerId = currentBinding.ownerId,
                    roomId = currentBinding.roomId,
                    party = MirroringParty.TV,
                    deviceId = currentBinding.tvDeviceId,
                    sequence = result.sequence,
                ),
            )
            is MirroringProbeResult.Rejected -> MirroringProbeRequestResult.Rejected(result.code)
        }
    }

    fun offerDecision(decision: MirroringReceiverDecision): MirroringDecisionResult = onMain {
        val current = guard
            ?: return@onMain MirroringDecisionResult.Rejected(MirroringRejectionCode.NO_ACTIVE_SESSION)
        when (val result = current.acceptDecision(decision)) {
            is MirroringDecisionResult.Accepted -> {
                nextProbeDueMonoNanos = result.nextProbeMonoNanos
                result
            }
            is MirroringDecisionResult.Stopped -> {
                performTeardownIfNeeded()
                result
            }
            is MirroringDecisionResult.Rejected -> result
        }
    }

    /**
     * Single main-thread tick enforcing cutoff and freshness cadence. The
     * Android adapter schedules it at [nextWakeupDelayMillis]; tests and
     * integrations may also call it with a fake monotonic clock.
     */
    fun tick(nowMonoNanos: Long = clock()): MirroringTickResult = onMain {
        val current = guard
            ?: return@onMain MirroringTickResult(false, false, null, null)
        if (current.stopped) {
            return@onMain MirroringTickResult(false, true, current.stopReason, null)
        }

        current.mediaAllowed(nowMonoNanos)
        if (current.stopped) {
            performTeardownIfNeeded()
            return@onMain MirroringTickResult(false, true, current.stopReason, null)
        }

        var probeRequested = false
        val due = nextProbeDueMonoNanos
        if (due != null && nowMonoNanos >= due) {
            nextProbeDueMonoNanos = saturatingAdd(nowMonoNanos, MIRRORING_FRESHNESS_INTERVAL_NANOS)
            probeRequested = true
            onProbeRequired(binding ?: return@onMain MirroringTickResult(false, true, current.stopReason, null))
            if (current.stopped) {
                performTeardownIfNeeded()
                return@onMain MirroringTickResult(
                    probeRequested,
                    true,
                    current.stopReason,
                    null,
                )
            }
        }
        MirroringTickResult(
            probeRequested = probeRequested,
            stopped = false,
            stopReason = null,
            nextWakeupMonoNanos = nextWakeupInternal(nowMonoNanos),
        )
    }

    /**
     * Decoder/video callback gate. Callbacks from a retired session or an old
     * generation are rejected without affecting the current session. A frame
     * for the current session never extends authorization; crossing the local
     * deadline stops and tears down synchronously before returning false.
     */
    fun onMediaFrame(sessionId: String, generation: Long? = null): Boolean = onMain {
        val current = guard ?: return@onMain false
        val currentBinding = binding ?: return@onMain false
        if (sessionId != currentBinding.sessionId) return@onMain false
        if (generation != null && generation != this.generation) return@onMain false
        val wasStopped = current.stopped
        val allowed = current.onMediaFrame(sessionId, clock())
        if (!allowed && !wasStopped && current.stopped) {
            performTeardownIfNeeded()
        }
        allowed
    }

    fun stopLocal(): MirroringStopResult = onMain { stopCurrent(MirroringStopReason.STOPPED_BY_TV) }

    fun onDeviceLocked(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.DEVICE_LOCKED) }

    fun onPermissionRevoked(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.PERMISSION_REVOKED) }

    fun onAuthorizationRevoked(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.AUTHORIZATION_REVOKED) }

    fun onDisconnected(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.TV_DISCONNECTED) }

    fun onMediaDisconnected(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.MEDIA_DISCONNECTED) }

    fun onLifecycleStop(): MirroringStopResult =
        onMain { stopCurrent(MirroringStopReason.LIFECYCLE_STOPPED) }

    fun nextWakeupMonoNanos(nowMonoNanos: Long = clock()): Long? = onMain {
        nextWakeupInternal(nowMonoNanos)
    }

    /** Delay until the next probe or cutoff, or null when no live session exists. */
    fun nextWakeupDelayMillis(nowMonoNanos: Long = clock()): Long? = onMain {
        val due = nextWakeupInternal(nowMonoNanos) ?: return@onMain null
        val remaining = positiveDifference(nowMonoNanos, due)
        if (remaining <= 0L) {
            0L
        } else {
            val wholeMillis = remaining / 1_000_000L
            if (remaining % 1_000_000L == 0L) wholeMillis else wholeMillis + 1L
        }
    }

    fun snapshot(): MirroringReceiverSnapshot = onMain {
        val current = guard
        val now = clock()
        val deadline = current?.authorizationDeadlineMonoNanos
        MirroringReceiverSnapshot(
            generation = generation,
            sessionBound = current != null,
            stopped = current?.stopped ?: false,
            stopReason = current?.stopReason,
            lastSequence = current?.lastSequence,
            authorizationDeadlineMonoNanos = deadline,
            nextProbeMonoNanos = current?.nextProbeMonoNanos,
            nextProbeDueMonoNanos = nextProbeDueMonoNanos,
            mediaAllowedNow = current != null &&
                !current.stopped &&
                deadline != null &&
                now < deadline,
            teardownPerformed = current != null &&
                current.stopped &&
                currentGenerationTornDown(),
        )
    }

    private fun stopCurrent(reason: MirroringStopReason): MirroringStopResult {
        val current = guard
        if (current == null) {
            return MirroringStopResult(
                hadSession = false,
                stopReason = null,
                teardownRan = false,
            )
        }
        current.stop(reason)
        val teardownRan = performTeardownIfNeeded()
        return MirroringStopResult(
            hadSession = true,
            stopReason = current.stopReason,
            teardownRan = teardownRan,
        )
    }

    private fun performTeardownIfNeeded(): Boolean {
        val current = guard ?: return false
        if (!current.stopped) return false
        nextProbeDueMonoNanos = null
        binding?.sessionId?.let { retiredSessionIds.add(it) }
        if (tornDownGeneration == generation) return false
        tornDownGeneration = generation

        // Both operations are synchronous on main. Mask/clear the surface first
        // so no frame remains visible even if media teardown throws. A surface
        // failure must not skip media teardown or resurrect the stopped session.
        try {
            surface.maskAndClear()
        } catch (_: Throwable) {
        } finally {
            try {
                media.tearDown()
            } catch (_: Throwable) {
            }
        }
        return true
    }

    private fun nextWakeupInternal(nowMonoNanos: Long): Long? {
        val current = guard ?: return null
        if (current.stopped) return null
        val probeDue = nextProbeDueMonoNanos
        if (probeDue == null) return current.cutoffDeadlineMonoNanos
        return minOf(probeDue, current.cutoffDeadlineMonoNanos)
    }

    private fun currentGenerationTornDown(): Boolean = tornDownGeneration == generation

    private fun <T> onMain(block: () -> T): T {
        if (mainThread.isMainThread()) return block()
        var outcome: Result<T>? = null
        mainThread.runOnMainSync {
            outcome = runCatching(block)
        }
        val completed = outcome ?: throw IllegalStateException("main thread did not execute action")
        return completed.getOrThrow()
    }
}

private fun positiveDifference(now: Long, due: Long): Long {
    if (due <= now) return 0L
    if (now < 0L && due > Long.MAX_VALUE + now) return Long.MAX_VALUE
    return due - now
}
