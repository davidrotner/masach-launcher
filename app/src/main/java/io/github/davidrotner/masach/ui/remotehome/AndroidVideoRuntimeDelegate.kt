package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.video.VideoLocalApprovalOutcome
import io.github.davidrotner.masach.remote.transfers.video.VideoOfferOutcome
import io.github.davidrotner.masach.remote.transfers.video.VideoPlaybackStartOutcome
import io.github.davidrotner.masach.remote.transfers.video.VideoRemoteKey
import io.github.davidrotner.masach.remote.transfers.video.VideoServerFrameOutcome
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferFailureCode
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferPlaybackCallbacks
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverController
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverState
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerSession
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferStopReason
import io.github.davidrotner.masach.remote.transfers.video.safeVideoPlaybackErrorCode
import io.github.davidrotner.masach.remote.transfers.video.videoStoppedOutcome
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.StateFlow

/** Explicit main-thread hop required by Media3; synchronous in JVM tests. */
internal interface VideoMainThreadRunner {
    fun <T> run(block: () -> T): T
}

/** Shared-runtime hooks consumed by the typed video delegate. */
internal interface VideoRuntimeHooks {
    /** Invalidate any screenshot approval/capture/upload and bump sensitive epoch. */
    fun onPrivateContentVisible()

    /** Fail closed while another private overlay/modal or external player is active. */
    fun canAcceptVideo(): Boolean

    fun openGuestModal()
    fun closeGuestModal(outcome: String)
    fun reportOpening(transferId: String)
    fun reportFirstFrame(transferId: String, at: Instant)
    fun reportEnded()
    fun reportStopped()
    fun reportFailed(errorCode: String)
}

internal sealed interface VideoRemoteStopResult {
    /** No video playback/guest prompt is active; link player owns stopPlayback. */
    data object NotActive : VideoRemoteStopResult

    data object Stopped : VideoRemoteStopResult
    data object Failed : VideoRemoteStopResult
}

/**
 * Bridges Media3/controller callbacks onto the shared serial executor. Callbacks
 * never run on the controller lock and never carry URL, digest or media bytes.
 */
internal class VideoRuntimePlaybackBridge(
    private val serialExecutor: Executor,
) {
    @Volatile
    private var delegate: AndroidVideoRuntimeDelegate? = null

    fun attach(target: AndroidVideoRuntimeDelegate) {
        delegate = target
    }

    fun detach(target: AndroidVideoRuntimeDelegate? = null) {
        if (target == null || delegate === target) delegate = null
    }

    val callbacks = object : VideoTransferPlaybackCallbacks {
        override fun onFirstFrame(transferId: String, at: Instant) {
            val target = delegate ?: return
            serialExecutor.execute { target.onEngineFirstFrame(transferId, at) }
        }

        override fun onEnded(transferId: String) {
            val target = delegate ?: return
            serialExecutor.execute { target.onEngineEnded(transferId) }
        }

        override fun onStopped(transferId: String?, reason: VideoTransferStopReason) {
            val target = delegate ?: return
            serialExecutor.execute { target.onEngineStopped(transferId, reason) }
        }

        override fun onFailed(transferId: String?, failure: VideoTransferFailureCode) {
            val target = delegate ?: return
            serialExecutor.execute { target.onEngineFailed(transferId, failure) }
        }
    }
}

/**
 * Typed runtime video delegate owning socket event gating, screenshot/privacy
 * ordering, physical-only guest consent, main-thread Media3 hops, playback
 * projection callbacks and truthful cleanup. Socket/lifecycle methods must be
 * invoked from the shared serial executor; physical remote key/guest methods
 * may be invoked on the Android main thread and blocking approval runs only on
 * the worker executor.
 */
internal class AndroidVideoRuntimeDelegate(
    val binding: TransferReceiverBinding,
    val controller: VideoTransferReceiverController,
    val session: VideoTransferServerSession,
    private val bridge: VideoRuntimePlaybackBridge,
    private val serialExecutor: Executor,
    private val workerExecutor: Executor,
    private val mainThread: VideoMainThreadRunner,
    private val clock: Clock,
    private val hooks: VideoRuntimeHooks,
    private val releaseReceiver: () -> Unit = {},
) {
    private var guestModalLatched: Boolean = false
    @Volatile
    private var released: Boolean = false

    val state: StateFlow<VideoTransferReceiverState> = controller.state
    val guestApproval: StateFlow<VideoGuestApprovalPrompt?> = session.guestApproval

    init {
        bridge.attach(this)
    }

    private fun now(): Instant = Instant.now(clock)

    private fun isActiveOrPrompt(): Boolean =
        controller.currentState.active || session.guestApproval.value != null

    fun isActiveOrGuestPrompt(): Boolean = !released && isActiveOrPrompt()

    fun needsTick(): Boolean =
        !released && (
            controller.currentState.active ||
                session.guestApproval.value != null ||
                controller.nextExpiryAt != null
            )

    /** Called on the serial executor after socket hello.ack. */
    fun onConnectionAttached(connectionId: String, instanceId: String) {
        if (released) return
        val hadPrompt = guestModalLatched || session.guestApproval.value != null
        session.attachConnection(connectionId, instanceId)
        if (hadPrompt) closeGuestModalLocked("connection_replaced")
    }

    /** Called on the serial executor for one parsed hub -> TV video frame. */
    fun onVideoTransferEvent(event: VideoTransferServerEvent) {
        if (released) return
        // Privacy invariant: invalidate screenshot approval/capture before any
        // video offer, guest prompt or playback can start.
        hooks.onPrivateContentVisible()
        if (!hooks.canAcceptVideo()) return
        if (isActiveOrPrompt()) return
        when (val outcome = session.onServerEvent(event, now())) {
            is VideoServerFrameOutcome.Offered -> when (val offer = outcome.outcome) {
                is VideoOfferOutcome.ReadyToPlay -> beginPendingPlaybackOnSerial(offer.transferId)
                is VideoOfferOutcome.AwaitingGuestApproval -> openGuestModalLocked()
                is VideoOfferOutcome.Rejected -> Unit
            }
            is VideoServerFrameOutcome.GuestApprovalPrompted -> openGuestModalLocked()
            is VideoServerFrameOutcome.Rejected -> Unit
        }
    }

    private fun beginPendingPlaybackOnSerial(transferId: String) {
        if (released) return
        val current = controller.currentState
        if (current.phase == io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverPhase.READY_TO_PLAY &&
            current.transferId == transferId
        ) {
            closeGuestModalLocked("approved")
            hooks.onPrivateContentVisible()
            if (!hooks.canAcceptVideo()) {
                mainThread.run { if (!released) controller.stopPhysical() }
                hooks.reportStopped()
                return
            }
            hooks.reportOpening(transferId)
            val result = mainThread.run {
                if (released) {
                    StartResult.Rejected
                } else if (!hooks.canAcceptVideo()) {
                    controller.stopPhysical()
                    StartResult.Rejected
                } else {
                    when (val started = controller.playPending(now())) {
                        is VideoPlaybackStartOutcome.Opening -> StartResult.Opening
                        is VideoPlaybackStartOutcome.Failed -> StartResult.Failed
                        is VideoPlaybackStartOutcome.Rejected -> {
                            if (controller.currentState.active) controller.stopPhysical()
                            StartResult.Rejected
                        }
                    }
                }
            }
            when (result) {
                StartResult.Opening -> Unit
                // Controller failure/stop callbacks are reported from the bridge.
                StartResult.Failed -> Unit
                StartResult.Rejected -> {
                    if (controller.currentState.active) {
                        mainThread.run { if (!released) controller.stopPhysical() }
                    }
                    hooks.reportStopped()
                }
            }
        } else {
            // A ready offer may have been superseded between serial hops.
            hooks.reportStopped()
        }
    }

    private enum class StartResult { Opening, Failed, Rejected }

    /** Called on the serial executor once per second while video work exists. */
    fun tick() {
        if (!needsTick()) return
        val promptBefore = session.guestApproval.value?.requestId
        val hadGuestPrompt = promptBefore != null || controller.currentState.needsGuestApproval
        mainThread.run {
            if (!released) session.tick(now())
        }
        if (session.guestApproval.value == null &&
            promptBefore != null &&
            guestModalLatched
        ) {
            closeGuestModalLocked("expired")
        } else if (!controller.currentState.needsGuestApproval &&
            guestModalLatched &&
            session.guestApproval.value == null
        ) {
            closeGuestModalLocked(if (hadGuestPrompt) "expired" else "dismissed")
        }
    }

    /** Called on the serial executor when the socket/session is lost. */
    fun onConnectionLost() {
        stopOnSerial("connection_lost") {
            mainThread.run { if (!released) session.onConnectionLost() else false }
        }
    }

    fun onPairingRevoked() {
        stopOnSerial("pairing_revoked") {
            mainThread.run { if (!released) session.onPairingRevoked() else false }
        }
    }

    fun onAuthorizationRevoked() {
        stopOnSerial("authorization_revoked") {
            mainThread.run { if (!released) session.onAuthorizationRevoked() else false }
        }
    }

    fun onLifecycleStop() {
        stopOnSerial("lifecycle_stop") {
            mainThread.run { if (!released) session.onLifecycleStop() else false }
        }
    }

    private fun stopOnSerial(outcome: String, stop: () -> Boolean) {
        if (released) return
        val hadActive = controller.currentState.active
        val hadPrompt = session.guestApproval.value != null || controller.currentState.needsGuestApproval
        mainThread.run { stop() }
        closeGuestModalLocked(outcome)
        if (hadActive || hadPrompt) {
            hooks.reportStopped()
        }
    }

    /** Physical remote OK/Back while a video guest prompt/modal is visible. */
    fun onPhysicalGuestEvent(event: PhysicalRemoteEvent) {
        if (released) return
        val prompt = session.guestApproval.value
        if (prompt != null) {
            val decision = if (event === PhysicalRemoteEvent.OK) {
                TransferApprovalDecision.APPROVE
            } else {
                TransferApprovalDecision.REJECT
            }
            val requestId = prompt.requestId
            workerExecutor.execute {
                if (released) return@execute
                val outcome = session.decideGuestApproval(
                    requestId = requestId,
                    decision = decision,
                    source = TransferApprovalSource.PHYSICAL_REMOTE,
                    now = now(),
                )
                serialExecutor.execute {
                    if (released) return@execute
                    val remainingPrompt = session.guestApproval.value
                    if (remainingPrompt == null && guestModalLatched) {
                        closeGuestModalLocked(
                            when (outcome) {
                                is io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalOutcome.Submitted ->
                                    if (decision == TransferApprovalDecision.APPROVE) "approved" else "rejected"
                                is io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalOutcome.Rejected ->
                                    "rejected"
                                is io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalOutcome.Failed ->
                                    "failed"
                            },
                        )
                    }
                }
            }
            return
        }
        val state = controller.currentState
        if (!state.needsGuestApproval) return
        val transferId = state.transferId ?: return
        if (event === PhysicalRemoteEvent.OK) {
            mainThread.run {
                if (released) return@run
                val approved = controller.approveGuest(
                    transferId = transferId,
                    source = TransferApprovalSource.PHYSICAL_REMOTE,
                    now = now(),
                )
                if (approved is VideoLocalApprovalOutcome.Approved) {
                    serialExecutor.execute {
                        if (!released) beginPendingPlaybackOnSerial(transferId)
                    }
                }
            }
        } else {
            mainThread.run {
                if (!released) controller.rejectGuest(transferId)
            }
        }
    }

    /** Physical OK/Left/Right while the fullscreen video player is active. */
    fun onPhysicalRemoteKey(key: VideoRemoteKey) {
        mainThread.run {
            if (released) return@run
            if (!controller.currentState.active) return@run
            if (key == VideoRemoteKey.STOP) {
                session.onPhysicalStop()
            } else {
                controller.handleRemoteKey(key, now())
            }
        }
    }

    /** Physical Back on the fullscreen video stops and cleans up. */
    fun onPhysicalStop() {
        mainThread.run {
            if (!released) session.onPhysicalStop()
        }
    }

    /**
     * Remote `stopPlayback` command seam. Only claims the command when a video
     * session or video guest prompt is actually active; otherwise returns
     * [VideoRemoteStopResult.NotActive] so the link player keeps ownership.
     */
    fun stopForRemoteCommand(): VideoRemoteStopResult {
        if (released) return VideoRemoteStopResult.NotActive
        val stateActive = controller.currentState.active
        val promptActive = session.guestApproval.value != null || controller.currentState.needsGuestApproval
        if (!stateActive && !promptActive) return VideoRemoteStopResult.NotActive
        mainThread.run {
            if (released) return@run
            if (stateActive) {
                session.onPhysicalStop()
            }
            if (session.guestApproval.value != null || controller.currentState.needsGuestApproval) {
                // Clears local pending approval without touching the connection.
                session.onLifecycleStop()
            }
        }
        if (controller.currentState.active) return VideoRemoteStopResult.Failed
        closeGuestModalLocked("stopped")
        hooks.reportStopped()
        return VideoRemoteStopResult.Stopped
    }

    private fun openGuestModalLocked() {
        if (guestModalLatched) return
        guestModalLatched = true
        hooks.openGuestModal()
    }

    private fun closeGuestModalLocked(outcome: String) {
        if (!guestModalLatched) return
        guestModalLatched = false
        hooks.closeGuestModal(outcome)
    }

    // Engine callbacks invoked via the bridge on the serial executor.
    internal fun onEngineFirstFrame(transferId: String, at: Instant) {
        if (released) return
        hooks.reportFirstFrame(transferId, at)
    }

    internal fun onEngineEnded(transferId: String) {
        if (released) return
        hooks.reportEnded()
    }

    internal fun onEngineStopped(transferId: String?, reason: VideoTransferStopReason) {
        if (released) return
        closeGuestModalLocked(videoStoppedOutcome(reason))
        hooks.reportStopped()
    }

    internal fun onEngineFailed(transferId: String?, failure: VideoTransferFailureCode) {
        if (released) return
        closeGuestModalLocked("failed")
        hooks.reportFailed(safeVideoPlaybackErrorCode(failure))
    }

    /** Called on the serial executor when the runtime discards/tears down the session. */
    fun release() {
        if (released) return
        val hadActive = controller.currentState.active
        val hadPrompt = session.guestApproval.value != null || guestModalLatched
        if (hadActive || hadPrompt) {
            mainThread.run {
                if (!released) session.onLifecycleStop()
            }
            closeGuestModalLocked("disposed")
            hooks.reportStopped()
        }
        released = true
        bridge.detach(this)
        mainThread.run { runCatching { releaseReceiver() } }
    }
}

/**
 * `PlayerControlPort` that gives an active video session/prompt priority over
 * the link player and otherwise preserves the existing link stop result.
 */
internal class VideoAwarePlayerControlPort(
    private val linkPlayer: PlayerControlPort,
    private val stopVideo: () -> VideoRemoteStopResult,
) : PlayerControlPort {
    override fun stopPlayback(): StopPlaybackResult =
        when (stopVideo()) {
            VideoRemoteStopResult.NotActive -> linkPlayer.stopPlayback()
            VideoRemoteStopResult.Stopped -> StopPlaybackResult.Stopped
            VideoRemoteStopResult.Failed -> StopPlaybackResult.NotControllable
        }
}
