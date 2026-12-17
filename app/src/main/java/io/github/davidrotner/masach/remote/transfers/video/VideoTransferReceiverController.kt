package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * TV-side SPEC M2/M3 receiver controller for verified uploaded MP4 videos.
 *
 * - Validates receipt/room/device/certificate/deadline binding before any
 *   player or network work; guest items stay behind a physical-remote gate.
 * - Never downloads/buffers the full video: playback opens a Media3
 *   ProgressiveMediaSource over the private-hub range DataSource only after
 *   explicit `playPending`, and streams ranges on demand.
 * - Reports PLAYING only after the engine's real `onRenderedFirstFrame` and
 *   an accepted H.264/AAC/1080p30/SDR track policy. Tracks, dimensions, codec,
 *   DRM and canvas limits fail closed before playing.
 * - Stops/cancels/releases the player synchronously on physical stop,
 *   connection/pairing/authorization loss, lifecycle stop, expiry, certificate
 *   expiry, auth loss (401/403) or any player failure. Stale engine callbacks
 *   are ignored by generation.
 *
 * Engine lifecycle calls are serialized outside the state monitor so blocking
 * stop/release never holds the state lock; callers invoke playback methods on
 * the Android main thread (Media3 requirement) and `playPending` only after a
 * local physical gate/approval is satisfied.
 */
class VideoTransferReceiverController(
    val binding: TransferReceiverBinding,
    private val engine: VideoPlaybackEngine,
    private val clock: Clock = Clock.systemUTC(),
    private val callbacks: VideoTransferPlaybackCallbacks? = null,
) {
    private data class PendingPlayback(
        val item: VideoIncomingTransfer,
        val deadline: Instant,
        var approved: Boolean,
    )

    private class ActivePlayback(
        val generation: Long,
        val transferId: String,
        val cancelSignal: io.github.davidrotner.masach.remote.transfers.TransferCancelSignal,
    )

    private inner class SessionListener(
        private val generation: Long,
    ) : VideoPlaybackListener {
        override fun onTracksChanged(summary: VideoTrackSummary) =
            handleTracksChanged(generation, summary)

        override fun onVideoSizeChanged(width: Int, height: Int) =
            handleVideoSizeChanged(generation, width, height)

        override fun onDurationChanged(durationMs: Long) =
            handleDurationChanged(generation, durationMs)

        override fun onFirstFrameRendered() = handleFirstFrame(generation)

        override fun onPlaybackEnded() = handlePlaybackEnded(generation)

        override fun onPlayerError(failure: VideoTransferFailureCode) =
            handlePlayerError(generation, failure)
    }

    private val lock = Any()
    private val engineLock = Any()
    private val _state = MutableStateFlow(VideoTransferReceiverState())
    val state: StateFlow<VideoTransferReceiverState> = _state

    private var stateInternal = VideoTransferReceiverState()
    private var pending: PendingPlayback? = null
    private var activePlayback: ActivePlayback? = null
    private var generation: Long = 0L
    private var tracksValidated: Boolean = false
    private var firstFrameRendered: Boolean = false

    val currentState: VideoTransferReceiverState
        get() = synchronized(lock) { stateInternal }

    val nextExpiryAt: Instant?
        get() = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) stateInternal.expiresAt else null
        }

    /** Offers one bound video receipt. No engine/network work happens here. */
    fun offer(
        item: VideoIncomingTransfer,
        now: Instant = Instant.now(clock),
    ): VideoOfferOutcome {
        var staleSignal: io.github.davidrotner.masach.remote.transfers.TransferCancelSignal? = null
        var stopOldEngine = false
        val outcome = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) {
                return@synchronized VideoOfferOutcome.Rejected(VideoTransferFailureCode.BUSY)
            }
            if (item.roomId != binding.roomId) {
                return@synchronized VideoOfferOutcome.Rejected(VideoTransferFailureCode.ROOM_MISMATCH)
            }
            if (item.receipt.targetDeviceId != binding.deviceId) {
                return@synchronized VideoOfferOutcome.Rejected(
                    VideoTransferFailureCode.TARGET_DEVICE_MISMATCH,
                )
            }
            if (!binding.isCertificateValidAt(now)) {
                return@synchronized VideoOfferOutcome.Rejected(
                    VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
            }
            val deadline = item.effectiveDeadline(now)
            if (!now.isBefore(deadline)) {
                return@synchronized VideoOfferOutcome.Rejected(VideoTransferFailureCode.TRANSFER_EXPIRED)
            }
            staleSignal = activePlayback?.cancelSignal
            activePlayback = null
            stopOldEngine = stateInternal.phase != VideoTransferReceiverPhase.IDLE
            tracksValidated = false
            firstFrameRendered = false
            generation += 1L
            pending = PendingPlayback(
                item = item,
                deadline = deadline,
                approved = !item.requiresGuestApproval,
            )
            val phase = if (item.requiresGuestApproval) {
                VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL
            } else {
                VideoTransferReceiverPhase.READY_TO_PLAY
            }
            stateInternal = VideoTransferReceiverState(
                phase = phase,
                transferId = item.receipt.transferId,
                mediaType = item.receipt.mediaType,
                requesterRole = item.requesterRole,
                sizeBytes = item.receipt.sizeBytes,
                expiresAt = deadline,
                generation = generation,
                guestApprovalGranted = !item.requiresGuestApproval &&
                    item.requesterRole == io.github.davidrotner.masach.remote.transfers.TransferRequesterRole.GUEST_SHARE,
                firstFrameRendered = false,
            )
            publishLocked()
            if (item.requiresGuestApproval) {
                VideoOfferOutcome.AwaitingGuestApproval(
                    transferId = item.receipt.transferId,
                    mediaType = item.receipt.mediaType,
                    sizeBytes = item.receipt.sizeBytes,
                    expiresAt = deadline,
                )
            } else {
                VideoOfferOutcome.ReadyToPlay(
                    transferId = item.receipt.transferId,
                    mediaType = item.receipt.mediaType,
                    sizeBytes = item.receipt.sizeBytes,
                    expiresAt = deadline,
                )
            }
        }
        staleSignal?.cancel()
        if (stopOldEngine) stopEngineInternal()
        return outcome
    }

    /** Resolves the pending guest prompt. Network commands can never approve. */
    fun approveGuest(
        transferId: String,
        source: TransferApprovalSource,
        now: Instant = Instant.now(clock),
    ): VideoLocalApprovalOutcome {
        var stopReason: VideoTransferStopReason? = null
        val outcome = synchronized(lock) {
            val current = pending
            if (stateInternal.phase != VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL ||
                current == null ||
                stateInternal.transferId != transferId ||
                current.item.requesterRole != io.github.davidrotner.masach.remote.transfers.TransferRequesterRole.GUEST_SHARE
            ) {
                return@synchronized VideoLocalApprovalOutcome.Rejected(
                    VideoTransferFailureCode.GUEST_APPROVAL_MISMATCH,
                )
            }
            if (!now.isBefore(current.deadline)) {
                stopReason = VideoTransferStopReason.EXPIRED
                return@synchronized VideoLocalApprovalOutcome.Rejected(
                    VideoTransferFailureCode.TRANSFER_EXPIRED,
                )
            }
            if (!binding.isCertificateValidAt(now)) {
                stopReason = VideoTransferStopReason.IDENTITY_EXPIRED
                return@synchronized VideoLocalApprovalOutcome.Rejected(
                    VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
            }
            if (source != TransferApprovalSource.PHYSICAL_REMOTE) {
                return@synchronized VideoLocalApprovalOutcome.Rejected(
                    VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
                )
            }
            current.approved = true
            generation += 1L
            stateInternal = stateInternal.copy(
                phase = VideoTransferReceiverPhase.READY_TO_PLAY,
                guestApprovalGranted = true,
                generation = generation,
            )
            publishLocked()
            VideoLocalApprovalOutcome.Approved(transferId)
        }
        stopReason?.let { stopActive(it) }
        return outcome
    }

    /** Explicit local rejection of the pending guest prompt. */
    fun rejectGuest(transferId: String): Boolean {
        val matches = synchronized(lock) {
            stateInternal.phase == VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL &&
                stateInternal.transferId == transferId
        }
        if (!matches) return false
        return stopActive(VideoTransferStopReason.GUEST_REJECTED)
    }

    /**
     * Starts Media3 playback for the currently READY_TO_PLAY item. Must be
     * called on the Android main thread. Rejects unapproved/expired items and
     * performs no network/player work on rejection.
     */
    fun playPending(now: Instant = Instant.now(clock)): VideoPlaybackStartOutcome {
        var stopReason: VideoTransferStopReason? = null
        var stopOldEngine = false
        var plan: VideoPlaybackPlan? = null
        var activeGen = 0L
        var failedBeforeOpen: Pair<String?, VideoTransferFailureCode>? = null
        val immediate = synchronized(lock) {
            val current = pending
            when (stateInternal.phase) {
                VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL ->
                    return@synchronized VideoPlaybackStartOutcome.Rejected(
                        VideoTransferFailureCode.NOT_APPROVED,
                    )
                VideoTransferReceiverPhase.READY_TO_PLAY -> Unit
                else ->
                    return@synchronized VideoPlaybackStartOutcome.Rejected(
                        VideoTransferFailureCode.NOT_READY,
                    )
            }
            if (current == null) {
                return@synchronized VideoPlaybackStartOutcome.Rejected(
                    VideoTransferFailureCode.NOT_READY,
                )
            }
            if (!current.approved ||
                (current.item.requiresGuestApproval && !stateInternal.guestApprovalGranted)
            ) {
                return@synchronized VideoPlaybackStartOutcome.Rejected(
                    VideoTransferFailureCode.NOT_APPROVED,
                )
            }
            if (!now.isBefore(current.deadline)) {
                stopReason = VideoTransferStopReason.EXPIRED
                return@synchronized VideoPlaybackStartOutcome.Rejected(
                    VideoTransferFailureCode.TRANSFER_EXPIRED,
                )
            }
            if (!binding.isCertificateValidAt(now)) {
                stopReason = VideoTransferStopReason.IDENTITY_EXPIRED
                return@synchronized VideoPlaybackStartOutcome.Rejected(
                    VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
            }
            val endpoint = try {
                VideoTransferContentEndpoint.fromBinding(binding, current.item.receipt.transferId)
            } catch (_: Exception) {
                pending = null
                generation += 1L
                activePlayback = null
                tracksValidated = false
                firstFrameRendered = false
                stateInternal = stateInternal.copy(
                    phase = VideoTransferReceiverPhase.FAILED,
                    failure = VideoTransferFailureCode.ENDPOINT_REJECTED,
                    stopReason = null,
                    generation = generation,
                    guestApprovalGranted = false,
                    firstFrameRendered = false,
                )
                publishLocked()
                stopOldEngine = true
                failedBeforeOpen = stateInternal.transferId to VideoTransferFailureCode.ENDPOINT_REJECTED
                return@synchronized VideoPlaybackStartOutcome.Failed(
                    VideoTransferFailureCode.ENDPOINT_REJECTED,
                )
            }
            generation += 1L
            activeGen = generation
            val cancelSignal = io.github.davidrotner.masach.remote.transfers.TransferCancelSignal()
            activePlayback = ActivePlayback(activeGen, current.item.receipt.transferId, cancelSignal)
            tracksValidated = false
            firstFrameRendered = false
            val guestGranted = stateInternal.guestApprovalGranted
            val receipt = current.item.receipt
            pending = null
            stateInternal = VideoTransferReceiverState(
                phase = VideoTransferReceiverPhase.OPENING,
                transferId = receipt.transferId,
                mediaType = receipt.mediaType,
                requesterRole = current.item.requesterRole,
                sizeBytes = receipt.sizeBytes,
                expiresAt = current.deadline,
                failure = null,
                stopReason = null,
                generation = activeGen,
                guestApprovalGranted = guestGranted,
                firstFrameRendered = false,
                videoWidth = null,
                videoHeight = null,
                positionMs = 0L,
                durationMs = null,
            )
            publishLocked()
            plan = VideoPlaybackPlan(
                transferId = receipt.transferId,
                endpoint = endpoint,
                receipt = receipt,
                cancelSignal = cancelSignal,
            )
            VideoPlaybackStartOutcome.Opening(receipt.transferId)
        }
        if (stopReason != null) {
            stopActive(stopReason!!)
            return immediate
        }
        if (immediate !is VideoPlaybackStartOutcome.Opening) {
            if (stopOldEngine) stopEngineInternal()
            failedBeforeOpen?.let { (transferId, failure) ->
                runCatching { callbacks?.onFailed(transferId, failure) }
            }
            return immediate
        }
        val activePlan = plan ?: return VideoPlaybackStartOutcome.Failed(VideoTransferFailureCode.PLAYER_ERROR)
        val listener = SessionListener(activeGen)
        var openFailed = false
        synchronized(engineLock) {
            val allowed = synchronized(lock) {
                activePlayback?.generation == activeGen &&
                    stateInternal.generation == activeGen &&
                    (stateInternal.phase == VideoTransferReceiverPhase.OPENING ||
                        stateInternal.phase == VideoTransferReceiverPhase.PAUSED) &&
                    activePlayback?.cancelSignal?.isCancelled == false
            }
            if (!allowed) {
                return VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.CANCELLED)
            }
            try {
                engine.setListener(listener)
                val playWhenReady = synchronized(lock) {
                    stateInternal.phase == VideoTransferReceiverPhase.OPENING
                }
                engine.open(activePlan, playWhenReady)
            } catch (_: Throwable) {
                openFailed = true
            }
        }
        if (openFailed) {
            return finishFailure(activeGen, VideoTransferFailureCode.PLAYER_ERROR)
        }
        return immediate
    }

    /** Pause playback (or pause before the first frame arrives). */
    fun pause(): Boolean {
        val gen: Long
        synchronized(lock) {
            val active = activePlayback ?: return false
            if (stateInternal.generation != active.generation) return false
            if (stateInternal.phase != VideoTransferReceiverPhase.OPENING &&
                stateInternal.phase != VideoTransferReceiverPhase.PLAYING
            ) {
                return false
            }
            gen = active.generation
            stateInternal = stateInternal.copy(
                phase = VideoTransferReceiverPhase.PAUSED,
            )
            publishLocked()
        }
        synchronized(engineLock) {
            if (isEngineGenerationActive(gen)) {
                runCatching { engine.pause() }
            }
        }
        return true
    }

    /** Resume a paused session; still OPENING until a first frame exists. */
    fun play(now: Instant = Instant.now(clock)): Boolean {
        val gen: Long
        val stopReason: VideoTransferStopReason?
        synchronized(lock) {
            val active = activePlayback ?: return false
            if (stateInternal.generation != active.generation) return false
            if (stateInternal.phase != VideoTransferReceiverPhase.PAUSED) return false
            val deadline = stateInternal.expiresAt
            stopReason = when {
                deadline != null && !now.isBefore(deadline) -> VideoTransferStopReason.EXPIRED
                !binding.isCertificateValidAt(now) -> VideoTransferStopReason.IDENTITY_EXPIRED
                else -> null
            }
            if (stopReason != null) {
                gen = active.generation
            } else {
                gen = active.generation
                val nextPhase = if (firstFrameRendered) {
                    VideoTransferReceiverPhase.PLAYING
                } else {
                    VideoTransferReceiverPhase.OPENING
                }
                stateInternal = stateInternal.copy(
                    phase = nextPhase,
                    failure = null,
                    stopReason = null,
                )
                publishLocked()
            }
        }
        if (stopReason != null) {
            stopActive(stopReason)
            return false
        }
        synchronized(engineLock) {
            if (isEngineGenerationActive(gen)) {
                runCatching { engine.play() }
            }
        }
        return true
    }

    fun togglePlayPause(now: Instant = Instant.now(clock)): Boolean {
        return when (stateInternal.phase) {
            VideoTransferReceiverPhase.PAUSED -> play(now)
            VideoTransferReceiverPhase.OPENING,
            VideoTransferReceiverPhase.PLAYING,
            -> pause()
            else -> false
        }
    }

    /** Seek relative to the current reported position, bounded to duration. */
    fun seekBy(deltaMs: Long): Boolean {
        val reported = synchronized(engineLock) {
            runCatching { engine.currentPositionMs() }.getOrNull()
        }
        val gen: Long
        val target: Long
        synchronized(lock) {
            val active = activePlayback ?: return false
            if (stateInternal.generation != active.generation) return false
            if (!isEnginePhase(stateInternal.phase)) return false
            val base = reported?.takeIf { it >= 0L } ?: stateInternal.positionMs ?: 0L
            var candidate = base + deltaMs
            if (candidate < 0L) candidate = 0L
            val duration = stateInternal.durationMs
            if (duration != null && duration > 0L && candidate > duration) {
                candidate = duration
            }
            gen = active.generation
            target = candidate
            stateInternal = stateInternal.copy(positionMs = target)
            publishLocked()
        }
        synchronized(engineLock) {
            if (isEngineGenerationActive(gen)) {
                runCatching { engine.seekTo(target) }
            }
        }
        return true
    }

    fun seekBack(): Boolean = seekBy(-VideoTransferContract.SEEK_STEP_MS)
    fun seekForward(): Boolean = seekBy(VideoTransferContract.SEEK_STEP_MS)

    /** Physical-remote key mapping for shared Home input integration. */
    fun handleRemoteKey(
        key: VideoRemoteKey,
        now: Instant = Instant.now(clock),
    ): Boolean = when (key) {
        VideoRemoteKey.PLAY_PAUSE -> togglePlayPause(now)
        VideoRemoteKey.SEEK_BACK -> seekBack()
        VideoRemoteKey.SEEK_FORWARD -> seekForward()
        VideoRemoteKey.STOP -> stopPhysical()
    }

    fun stopPhysical(): Boolean = stopActive(VideoTransferStopReason.PHYSICAL_STOP)
    fun onConnectionLost(): Boolean = stopActive(VideoTransferStopReason.CONNECTION_LOST)
    fun onPairingRevoked(): Boolean = stopActive(VideoTransferStopReason.PAIRING_REVOKED)
    fun onAuthorizationRevoked(): Boolean = stopActive(VideoTransferStopReason.AUTHORIZATION_REVOKED)
    fun onLifecycleStop(): Boolean = stopActive(VideoTransferStopReason.LIFECYCLE_STOP)

    private fun stopActive(reason: VideoTransferStopReason): Boolean {
        var signal: io.github.davidrotner.masach.remote.transfers.TransferCancelSignal? = null
        var stoppedTransferId: String? = null
        val changed = synchronized(lock) {
            if (!isActivePhase(stateInternal.phase)) return@synchronized false
            signal = activePlayback?.cancelSignal
            activePlayback = null
            pending = null
            generation += 1L
            tracksValidated = false
            firstFrameRendered = false
            val previous = stateInternal
            stoppedTransferId = previous.transferId
            stateInternal = VideoTransferReceiverState(
                phase = VideoTransferReceiverPhase.STOPPED,
                transferId = previous.transferId,
                mediaType = previous.mediaType,
                requesterRole = previous.requesterRole,
                sizeBytes = previous.sizeBytes,
                expiresAt = previous.expiresAt,
                failure = null,
                stopReason = reason,
                generation = generation,
                guestApprovalGranted = false,
                firstFrameRendered = false,
            )
            publishLocked()
            true
        }
        if (!changed) return false
        signal?.cancel()
        stopEngineInternal()
        runCatching { callbacks?.onStopped(stoppedTransferId, reason) }
        return true
    }

    /** Local timer hook: enforces receipt deadline and certificate expiry. */
    fun tick(now: Instant = Instant.now(clock)): Boolean {
        val reason = synchronized(lock) {
            if (!isActivePhase(stateInternal.phase)) {
                null
            } else {
                val deadline = stateInternal.expiresAt
                when {
                    deadline != null && !now.isBefore(deadline) -> VideoTransferStopReason.EXPIRED
                    !binding.isCertificateValidAt(now) -> VideoTransferStopReason.IDENTITY_EXPIRED
                    else -> null
                }
            }
        } ?: return false
        return stopActive(reason)
    }

    /** Clear FAILED/STOPPED so the next explicit offer starts clean. */
    fun resetTerminal(): Boolean {
        val changed = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) return@synchronized false
            if (stateInternal.phase == VideoTransferReceiverPhase.IDLE) return@synchronized true
            stateInternal = VideoTransferReceiverState(generation = generation)
            publishLocked()
            true
        }
        return changed
    }

    private fun handleTracksChanged(gen: Long, summary: VideoTrackSummary) {
        // ExoPlayer may announce an empty Tracks timeline before actual track
        // discovery; that is not acceptance and cannot render playing. Wait
        // for non-empty tracks; a first frame before them still fails closed.
        if (summary.tracks.isEmpty()) return
        when (val validation = VideoPlaybackPolicy.validateTracks(summary)) {
            is VideoTrackValidation.Invalid -> {
                finishFailure(gen, validation.failure)
                return
            }
            VideoTrackValidation.Valid -> Unit
        }
        val video = summary.tracks.firstOrNull { it.kind == VideoTrackKind.VIDEO }
        synchronized(lock) {
            val active = activePlayback ?: return
            if (active.generation != gen ||
                stateInternal.generation != gen ||
                !isEnginePhase(stateInternal.phase)
            ) {
                return
            }
            tracksValidated = true
            val width = video?.width
            val height = video?.height
            if (width != null && height != null && width > 0 && height > 0) {
                stateInternal = stateInternal.copy(
                    videoWidth = width,
                    videoHeight = height,
                )
                publishLocked()
            }
        }
    }

    private fun handleVideoSizeChanged(gen: Long, width: Int, height: Int) {
        when (val validation = VideoPlaybackPolicy.validateVideoSize(width, height)) {
            is VideoTrackValidation.Invalid -> {
                finishFailure(gen, validation.failure)
                return
            }
            VideoTrackValidation.Valid -> Unit
        }
        synchronized(lock) {
            val active = activePlayback ?: return
            if (active.generation != gen ||
                stateInternal.generation != gen ||
                !isEnginePhase(stateInternal.phase)
            ) {
                return
            }
            if (stateInternal.videoWidth != width || stateInternal.videoHeight != height) {
                stateInternal = stateInternal.copy(
                    videoWidth = width,
                    videoHeight = height,
                )
                publishLocked()
            }
        }
    }

    private fun handleDurationChanged(gen: Long, durationMs: Long) {
        if (durationMs <= 0L) return
        synchronized(lock) {
            val active = activePlayback ?: return
            if (active.generation != gen ||
                stateInternal.generation != gen ||
                !isEnginePhase(stateInternal.phase)
            ) {
                return
            }
            if (stateInternal.durationMs != durationMs) {
                stateInternal = stateInternal.copy(durationMs = durationMs)
                publishLocked()
            }
        }
    }

    private fun handleFirstFrame(gen: Long) {
        var failure: VideoTransferFailureCode? = null
        var firstFrameNotify: Pair<String, Instant>? = null
        synchronized(lock) {
            val active = activePlayback ?: return
            if (active.generation != gen ||
                stateInternal.generation != gen ||
                !isEnginePhase(stateInternal.phase)
            ) {
                return
            }
            if (!tracksValidated) {
                failure = VideoTransferFailureCode.UNSUPPORTED_TRACKS
                return@synchronized
            }
            val alreadyRendered = firstFrameRendered
            firstFrameRendered = true
            val nextPhase = when (stateInternal.phase) {
                VideoTransferReceiverPhase.OPENING -> VideoTransferReceiverPhase.PLAYING
                VideoTransferReceiverPhase.PLAYING -> VideoTransferReceiverPhase.PLAYING
                VideoTransferReceiverPhase.PAUSED -> VideoTransferReceiverPhase.PAUSED
                else -> return@synchronized
            }
            stateInternal = stateInternal.copy(
                phase = nextPhase,
                firstFrameRendered = true,
            )
            publishLocked()
            if (!alreadyRendered) {
                firstFrameNotify = stateInternal.transferId?.let { it to Instant.now(clock) }
            }
        }
        failure?.let { finishFailure(gen, it) }
        firstFrameNotify?.let { (transferId, at) ->
            runCatching { callbacks?.onFirstFrame(transferId, at) }
        }
    }

    private fun handlePlaybackEnded(gen: Long) {
        var endedTransferId: String? = null
        synchronized(lock) {
            val active = activePlayback ?: return
            if (active.generation != gen ||
                stateInternal.generation != gen ||
                !isEnginePhase(stateInternal.phase)
            ) {
                return
            }
            endedTransferId = stateInternal.transferId
            stateInternal = stateInternal.copy(
                phase = VideoTransferReceiverPhase.ENDED,
                failure = null,
                stopReason = null,
            )
            publishLocked()
        }
        endedTransferId?.let { transferId ->
            runCatching { callbacks?.onEnded(transferId) }
        }
    }

    private fun handlePlayerError(gen: Long, failure: VideoTransferFailureCode) {
        finishFailure(gen, failure)
    }

    private fun finishFailure(
        gen: Long,
        code: VideoTransferFailureCode,
    ): VideoPlaybackStartOutcome {
        var signal: io.github.davidrotner.masach.remote.transfers.TransferCancelSignal? = null
        var failedTransferId: String? = null
        var didFail = false
        val outcome = synchronized(lock) {
            val active = activePlayback
            if (active == null ||
                active.generation != gen ||
                stateInternal.generation != gen ||
                !isActivePhase(stateInternal.phase)
            ) {
                return@synchronized VideoPlaybackStartOutcome.Failed(
                    VideoTransferFailureCode.CANCELLED,
                )
            }
            didFail = true
            signal = active.cancelSignal
            failedTransferId = stateInternal.transferId
            activePlayback = null
            pending = null
            generation += 1L
            tracksValidated = false
            firstFrameRendered = false
            stateInternal = stateInternal.copy(
                phase = VideoTransferReceiverPhase.FAILED,
                failure = code,
                stopReason = null,
                generation = generation,
                guestApprovalGranted = false,
                firstFrameRendered = false,
                videoWidth = null,
                videoHeight = null,
                positionMs = null,
                durationMs = null,
            )
            publishLocked()
            VideoPlaybackStartOutcome.Failed(code)
        }
        if (!didFail) return outcome
        signal?.cancel()
        stopEngineInternal()
        runCatching { callbacks?.onFailed(failedTransferId, code) }
        return outcome
    }

    private fun isEngineGenerationActive(gen: Long): Boolean = synchronized(lock) {
        activePlayback?.generation == gen &&
            stateInternal.generation == gen &&
            isEnginePhase(stateInternal.phase) &&
            activePlayback?.cancelSignal?.isCancelled == false
    }

    private fun stopEngineInternal() {
        synchronized(engineLock) {
            runCatching { engine.setListener(null) }
            runCatching { engine.stop() }
        }
    }

    private fun isEnginePhase(phase: VideoTransferReceiverPhase): Boolean = when (phase) {
        VideoTransferReceiverPhase.OPENING,
        VideoTransferReceiverPhase.PLAYING,
        VideoTransferReceiverPhase.PAUSED,
        -> true
        else -> false
    }

    private fun isActivePhase(phase: VideoTransferReceiverPhase): Boolean = when (phase) {
        VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL,
        VideoTransferReceiverPhase.READY_TO_PLAY,
        VideoTransferReceiverPhase.OPENING,
        VideoTransferReceiverPhase.PLAYING,
        VideoTransferReceiverPhase.PAUSED,
        VideoTransferReceiverPhase.ENDED,
        -> true
        VideoTransferReceiverPhase.IDLE,
        VideoTransferReceiverPhase.FAILED,
        VideoTransferReceiverPhase.STOPPED,
        -> false
    }

    private fun publishLocked() {
        _state.value = stateInternal
    }
}
