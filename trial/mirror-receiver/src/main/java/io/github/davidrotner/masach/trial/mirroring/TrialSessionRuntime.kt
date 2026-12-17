package io.github.davidrotner.masach.trial.mirroring

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import io.github.davidrotner.masach.remote.mirroring.AndroidMirroringReceiver
import io.github.davidrotner.masach.remote.mirroring.MirroringDecisionResult
import io.github.davidrotner.masach.remote.mirroring.MirroringProbeRequestResult
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.mirroring.MirroringSessionStartResult
import io.github.davidrotner.masach.remote.mirroring.MirroringStopReason
import org.webrtc.SurfaceViewRenderer
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * One explicit TV receive session. It never retries, reconnects or restarts
 * itself; any stop retires the session and requires fresh approval/start.
 */
class TrialSessionRuntime(
    private val context: Context,
    private val container: FrameLayout,
    private val client: TrialHubClient,
    private val status: TrialSessionStatus,
    private val initialSignaling: TrialSignalingPayload,
    private val reportStop: (TrialStopAction) -> Unit,
    private val onState: (String) -> Unit,
    private val onStopped: (MirroringStopReason?) -> Unit,
    private val onAuthorizationRejected: () -> Unit = {},
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sessionExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mirror-trial-session").apply { isDaemon = true }
    }
    private val binding = MirroringReceiverBinding(
        sessionId = status.sessionId,
        ownerId = status.ownerId,
        roomId = status.roomId,
        tvDeviceId = status.tvDeviceId,
    )
    private val initialOffer = initialSignaling.offer
    private val pendingLocalCandidates = ArrayList<SignalingCandidate>()
    private var renderer: SurfaceViewRenderer? = null
    private var receiver: AndroidMirroringReceiver? = null
    private var engine: WebRtcMediaEngine? = null
    private var generation: Long = 0L
    private var started: Boolean = false
    private var stopped: Boolean = false
    private var answerPosted: Boolean = false
    private var tornDownNotified: Boolean = false

    fun start(): Boolean {
        checkMainThread()
        if (started) return false
        if (status.state != "active" ||
            !status.mediaAllowed ||
            status.stopRequired ||
            status.autoRestart ||
            initialOffer == null
        ) {
            return false
        }
        started = true
        val view = SurfaceViewRenderer(context)
        view.setBackgroundColor(Color.BLACK)
        view.visibility = View.VISIBLE
        val params = FrameLayout.LayoutParams(
            // AT_MOST lets SurfaceViewRenderer apply SCALE_ASPECT_FIT on rotation.
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            android.view.Gravity.CENTER,
        )
        container.addView(view, 0, params)
        renderer = view

        val holder = MirroringTrialMediaHolder(
            onTornDown = { handleTornDown() },
        )
        val createdReceiver = AndroidMirroringReceiver(
            surfaceView = view,
            media = holder,
            onProbeRequired = { requiredBinding -> handleProbeRequired(requiredBinding) },
            clock = { System.nanoTime() },
        )
        receiver = createdReceiver
        val startResult = createdReceiver.startSession(binding)
        if (startResult !is MirroringSessionStartResult.Started) {
            started = false
            removeRenderer()
            onStopped(null)
            return false
        }
        generation = startResult.generation
        val createdEngine = WebRtcMediaEngine(
            context = context,
            renderer = view,
            binding = binding,
            generation = generation,
            receiver = createdReceiver,
            callbacks = object : WebRtcMediaEngine.Callbacks {
                override fun onAnswerReady(sdp: String) = handleAnswerReady(sdp)
                override fun onLocalCandidate(candidate: SignalingCandidate) = handleLocalCandidate(candidate)
                override fun onMediaFailure() = handleMediaFailure()
            },
        )
        try {
            createdEngine.initialize()
        } catch (_: Throwable) {
            runCatching { createdEngine.tearDown() }
            handleStartupFailure()
            return false
        }
        engine = createdEngine
        runCatching { holder.attach(createdEngine) }.onFailure {
            createdEngine.tearDown()
            handleStartupFailure()
            return false
        }
        val applied = try {
            createdEngine.applyRemoteOffer(
                initialOffer,
                initialSignaling.iosCandidates,
            )
        } catch (_: Throwable) {
            false
        }
        if (!applied) {
            handleMediaFailure()
            return false
        }
        onState("מקלט פעיל — ממתין למדיה מאומתת")
        return true
    }

    fun turnDisplay(clockwise: Boolean) {
        if (!stopped) engine?.turnDisplay(clockwise)
    }

    fun stopLocal() {
        if (stopped) return
        reportStop(TrialStopAction.STOP)
        receiver?.stopLocal()
        finishIfStillRunning(MirroringStopReason.STOPPED_BY_TV)
    }

    fun stopLocked() {
        if (stopped) return
        reportStop(TrialStopAction.LOCK)
        receiver?.onDeviceLocked()
        finishIfStillRunning(MirroringStopReason.DEVICE_LOCKED)
    }

    fun stopLifecycle() {
        if (stopped) return
        reportStop(TrialStopAction.DISCONNECT)
        receiver?.onLifecycleStop()
        finishIfStillRunning(MirroringStopReason.LIFECYCLE_STOPPED)
    }

    fun stopAuthorizationRevoked() {
        if (stopped) return
        receiver?.onAuthorizationRevoked()
        finishIfStillRunning(MirroringStopReason.AUTHORIZATION_REVOKED)
    }

    private fun handleStartupFailure() {
        android.util.Log.w("TrialStage", "startup")
        if (stopped) return
        reportStop(TrialStopAction.MEDIA_DISCONNECT)
        receiver?.onMediaDisconnected()
        finishIfStillRunning(MirroringStopReason.MEDIA_DISCONNECTED)
    }

    private fun handleMediaFailure() {
        if (!stopped) android.util.Log.w("TrialStage", if (answerPosted) "after_answer" else "before_answer")
        if (stopped) return
        reportStop(TrialStopAction.MEDIA_DISCONNECT)
        receiver?.onMediaDisconnected()
        finishIfStillRunning(MirroringStopReason.MEDIA_DISCONNECTED)
    }

    private fun finishIfStillRunning(fallbackReason: MirroringStopReason) {
        if (stopped) return
        stopped = true
        shutdownExecutor()
        mainHandler.post {
            removeRenderer()
            onStopped(receiver?.snapshot()?.stopReason ?: fallbackReason)
        }
    }

    private fun handleTornDown() {
        if (tornDownNotified) return
        tornDownNotified = true
        stopped = true
        val reason = runCatching { receiver?.snapshot()?.stopReason }.getOrNull()
        shutdownExecutor()
        mainHandler.post {
            removeRenderer()
            onStopped(reason)
        }
    }

    private fun removeRenderer() {
        val view = renderer ?: return
        renderer = null
        if (view.parent === container) container.removeView(view)
    }

    private fun shutdownExecutor() {
        runCatching { sessionExecutor.shutdownNow() }
    }

    private fun handleProbeRequired(requiredBinding: MirroringReceiverBinding) {
        if (stopped || requiredBinding != binding) return
        val currentReceiver = receiver ?: return
        val probeId = newProbeId()
        val prepared = currentReceiver.prepareProbe(probeId)
        if (prepared !is MirroringProbeRequestResult.Prepared) {
            currentReceiver.onDisconnected()
            finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
            return
        }
        val sequence = prepared.request.sequence
        val expectedGeneration = generation
        sessionExecutor.execute {
            val response: ByteArray = try {
                client.postProbe(status.sessionId, binding, probeId, sequence)
            } catch (error: Throwable) {
                mainHandler.post {
                    if (stopped || generation != expectedGeneration) return@post
                    handleTransportFailure(error, currentReceiver)
                }
                return@execute
            }
            val signaling: TrialSignalingPayload? = try {
                client.getSignaling(status.sessionId)
            } catch (_: Throwable) {
                null
            }
            mainHandler.post {
                if (stopped || generation != expectedGeneration) return@post
                when (val result = WireDecisionMapper.decodeForBinding(response, binding)) {
                    is DecisionFrameResult.Decision -> {
                        if (result.decision.allowed && signaling == null) {
                            currentReceiver.onDisconnected()
                            finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
                            return@post
                        }
                        if (signaling != null && result.decision.allowed && !applySignaling(signaling)) {
                            handleMediaFailure()
                            return@post
                        }
                        when (val offerResult = currentReceiver.offerDecision(result.decision)) {
                            is MirroringDecisionResult.Accepted -> onState("מקלט פעיל ומאושר")
                            is MirroringDecisionResult.Stopped -> {
                                onState("האישור בוטל או פג — השידור נוקה")
                                finishIfStillRunning(offerResult.reason)
                            }
                            is MirroringDecisionResult.Rejected -> {
                                currentReceiver.onDisconnected()
                                finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
                            }
                        }
                    }
                    is DecisionFrameResult.ErrorFrame -> {
                        currentReceiver.onDisconnected()
                        finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
                    }
                    is DecisionFrameResult.Rejected -> {
                        currentReceiver.onDisconnected()
                        finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
                    }
                }
            }
        }
    }

    private fun handleAnswerReady(sdp: String) {
        if (stopped) return
        val expectedGeneration = generation
        sessionExecutor.execute {
            try {
                val response = client.postAnswer(status.sessionId, sdp)
                mainHandler.post {
                    if (stopped || generation != expectedGeneration) return@post
                    answerPosted = true
                    if (!applySignaling(response)) {
                        handleMediaFailure()
                        return@post
                    }
                    val queued = pendingLocalCandidates.toList()
                    pendingLocalCandidates.clear()
                    for (candidate in queued) enqueueLocalCandidate(candidate)
                    onState("נשלחה תשובת WebRTC — ממתין לחיבור ישיר")
                }
            } catch (error: Throwable) {
                mainHandler.post {
                    if (stopped || generation != expectedGeneration) return@post
                    if (isAuthRejection(error)) {
                        handleTransportFailure(error, receiver ?: return@post)
                    } else {
                        handleMediaFailure()
                    }
                }
            }
        }
    }

    private fun handleLocalCandidate(candidate: SignalingCandidate) {
        if (stopped) return
        if (!answerPosted) {
            if (pendingLocalCandidates.size >= MAX_TRIAL_CANDIDATES_PER_PARTY) {
                handleMediaFailure()
                return
            }
            pendingLocalCandidates.add(candidate)
            return
        }
        enqueueLocalCandidate(candidate)
    }

    private fun enqueueLocalCandidate(candidate: SignalingCandidate) {
        if (stopped) return
        val expectedGeneration = generation
        sessionExecutor.execute {
            try {
                val response = client.postCandidate(status.sessionId, candidate)
                mainHandler.post {
                    if (stopped || generation != expectedGeneration) return@post
                    if (!applySignaling(response)) handleMediaFailure()
                }
            } catch (error: Throwable) {
                mainHandler.post {
                    if (stopped || generation != expectedGeneration) return@post
                    if (isAuthRejection(error)) {
                        handleTransportFailure(error, receiver ?: return@post)
                    } else {
                        handleMediaFailure()
                    }
                }
            }
        }
    }

    private fun isAuthRejection(error: Throwable): Boolean =
        (error as? TrialTransportException)?.let { TrialBootstrapPolicy.isAuthRejection(it) } == true

    private fun handleTransportFailure(error: Throwable, currentReceiver: AndroidMirroringReceiver) {
        if (stopped) return
        if (isAuthRejection(error)) {
            currentReceiver.onAuthorizationRevoked()
            finishIfStillRunning(MirroringStopReason.AUTHORIZATION_REVOKED)
            onAuthorizationRejected()
        } else {
            currentReceiver.onDisconnected()
            finishIfStillRunning(MirroringStopReason.TV_DISCONNECTED)
        }
    }

    private fun applySignaling(signaling: TrialSignalingPayload): Boolean {
        if (stopped) return false
        if (signaling.offer != initialOffer) return false
        val currentEngine = engine ?: return false
        for (candidate in signaling.iosCandidates) {
            if (!currentEngine.addRemoteCandidate(candidate)) return false
        }
        return true
    }

    private fun newProbeId(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        val hex = "0123456789abcdef"
        val builder = StringBuilder("p-")
        for (byte in bytes) {
            val value = byte.toInt() and 0xff
            builder.append(hex[value ushr 4])
            builder.append(hex[value and 0x0f])
        }
        return builder.toString()
    }

    private fun checkMainThread() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw IllegalStateException("main thread required")
        }
    }
}
