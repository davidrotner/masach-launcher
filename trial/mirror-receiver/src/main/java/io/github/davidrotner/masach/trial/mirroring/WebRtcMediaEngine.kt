package io.github.davidrotner.masach.trial.mirroring

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import io.github.davidrotner.masach.remote.mirroring.AndroidMirroringReceiver
import io.github.davidrotner.masach.remote.mirroring.MirroringMediaTeardown
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import org.webrtc.AudioTrack
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import java.util.concurrent.atomic.AtomicBoolean

/** Decoder-thread sink; every frame passes the receiver's main-thread authorization gate. */
private class GatedVideoSink(
    private val sessionId: String,
    private val generation: Long,
    private val receiver: AndroidMirroringReceiver,
    private val renderer: SurfaceViewRenderer,
) : VideoSink {
    private val gate = VideoFrameGate()
    val orientation = FrameOrientation()

    private val main = Handler(Looper.getMainLooper())
    private val queued = AtomicBoolean(false)

    override fun onFrame(frame: VideoFrame) {
        // Never block WebRTC on the UI thread: removeSink waits for callbacks.
        // Keep at most one retained frame, and authorize only at render time.
        if (!queued.compareAndSet(false, true)) return
        frame.retain()
        val accepted = main.post {
            try {
                gate.withPermission(
                    allow = { receiver.onMediaFrame(sessionId, generation) },
                    render = {
                        val buffer = frame.buffer
                        val rotation = orientation.resolve(buffer.width, buffer.height, frame.rotation)
                        // Borrow the retained buffer for this synchronous call. The
                        // renderer retains its own reference for asynchronous drawing.
                        renderer.onFrame(if (rotation == frame.rotation) frame
                            else VideoFrame(buffer, rotation, frame.timestampNs))
                    },
                )
            } finally {
                frame.release()
                queued.set(false)
            }
        }
        if (!accepted) {
            frame.release()
            queued.set(false)
        }
    }

    fun release() {
        gate.release()
    }
}

/**
 * Main-thread media teardown port passed into the shared receiver controller.
 * It owns one session's WebRTC engine and never creates a connection itself.
 */
class MirroringTrialMediaHolder(
    private val onTornDown: () -> Unit,
) : MirroringMediaTeardown {
    private var engine: WebRtcMediaEngine? = null
    private var notified = false

    fun attach(engine: WebRtcMediaEngine) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw IllegalStateException("main thread required")
        }
        check(this.engine == null) { "engine already attached" }
        this.engine = engine
    }

    override fun tearDown() {
        val current = engine
        current?.tearDown()
        if (!notified) {
            notified = true
            onTornDown()
        }
    }
}

/**
 * Actual recv-only WebRTC session:
 * - empty ICE server list, direct LAN host candidates only (validated/filtered);
 * - no local video/audio source, track or data channel is ever created;
 * - unified-plan answer only to the hub-validated phone offer;
 * - SurfaceViewRenderer receives frames only through GatedVideoSink;
 * - synchronous main-thread idempotent teardown clears/disposes every resource.
 */
class WebRtcMediaEngine(
    private val context: Context,
    private val renderer: SurfaceViewRenderer,
    private val binding: MirroringReceiverBinding,
    private val generation: Long,
    private val receiver: AndroidMirroringReceiver,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onAnswerReady(sdp: String)
        fun onLocalCandidate(candidate: SignalingCandidate)
        fun onMediaFailure()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val tornDown = AtomicBoolean(false)
    private val failureSignaled = AtomicBoolean(false)
    private val remoteCandidateLock = Any()
    private val localCandidateLock = Any()
    private val seenRemoteCandidateKeys = HashSet<String>()
    private val seenLocalCandidateKeys = HashSet<String>()
    private val pendingRemoteCandidates = ArrayList<SignalingCandidate>()
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var remoteTrack: VideoTrack? = null
    private var gatedSink: GatedVideoSink? = null
    private var remoteDescriptionSet = false
    private var answerCreated = false

    fun initialize() {
        checkMainThread()
        val egl = EglBase.create()
        eglBase = egl
        renderer.setBackgroundColor(Color.TRANSPARENT)
        renderer.visibility = View.VISIBLE
        renderer.init(egl.eglBaseContext, null)
        renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
        renderer.setEnableHardwareScaler(false)
        renderer.setMirror(false)

        synchronized(WebRtcMediaEngine::class.java) {
            if (!initialized) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions
                        .builder(context.applicationContext)
                        .createInitializationOptions(),
                )
                initialized = true
            }
        }
        val createdFactory = PeerConnectionFactory.builder()
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
        factory = createdFactory

        val config = PeerConnection.RTCConfiguration(emptyList())
        config.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        config.bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
        config.rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
        config.continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        config.tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
        config.candidateNetworkPolicy = PeerConnection.CandidateNetworkPolicy.ALL
        config.iceTransportsType = PeerConnection.IceTransportsType.ALL
        config.iceCandidatePoolSize = 0
        config.iceServers = emptyList()

        val created = createdFactory.createPeerConnection(config, observer)
            ?: throw IllegalStateException("peer_connection_unavailable")
        peerConnection = created
        // Audio is not part of this trial: no playout, no recording, no local audio track.
        created.setAudioRecording(false)
        created.setAudioPlayout(false)
    }

    fun turnDisplay(clockwise: Boolean) {
        checkMainThread()
        gatedSink?.orientation?.turn(clockwise)
    }

    fun applyRemoteOffer(offerSdp: String, initialCandidates: List<SignalingCandidate>): Boolean {
        checkMainThread()
        if (tornDown.get()) return false
        val validated = try {
            SignalingPolicy.validateSdp(offerSdp, kind = "offer")
        } catch (_: Throwable) {
            return false
        }
        val pc = peerConnection ?: return false
        val description = SessionDescription(SessionDescription.Type.OFFER, validated)
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription?) = Unit
                override fun onSetSuccess() {
                    mainHandler.post {
                        if (tornDown.get() || failureSignaled.get()) return@post
                        synchronized(remoteCandidateLock) {
                            remoteDescriptionSet = true
                        }
                        for (candidate in initialCandidates) {
                            if (!addRemoteCandidate(candidate)) {
                                notifyMediaFailure("initial_ice")
                                return@post
                            }
                        }
                        createAnswerOnce()
                    }
                }

                override fun onCreateFailure(error: String?) {
                    notifyMediaFailure("offer_create")
                }

                override fun onSetFailure(error: String?) {
                    notifyMediaFailure("offer_apply")
                }
            },
            description,
        )
        return true
    }

    fun addRemoteCandidate(candidate: SignalingCandidate): Boolean {
        checkMainThread()
        if (tornDown.get()) return false
        val validated = try {
            SignalingPolicy.validateCandidate(candidate)
        } catch (_: Throwable) {
            return false
        }
        val key = candidateKey(validated)
        synchronized(remoteCandidateLock) {
            if (key in seenRemoteCandidateKeys) return true
            if (seenRemoteCandidateKeys.size >= MAX_TRIAL_CANDIDATES_PER_PARTY) return false
            seenRemoteCandidateKeys.add(key)
            if (!remoteDescriptionSet) {
                if (pendingRemoteCandidates.size >= MAX_TRIAL_CANDIDATES_PER_PARTY) return false
                pendingRemoteCandidates.add(validated)
                return true
            }
        }
        return addRemoteCandidateNow(validated)
    }

    private fun addRemoteCandidateNow(candidate: SignalingCandidate): Boolean {
        if (tornDown.get()) return false
        val pc = peerConnection ?: return false
        val ice = try {
            IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex ?: 0, candidate.candidate)
        } catch (_: Throwable) {
            return false
        }
        val added = try {
            pc.addIceCandidate(ice)
        } catch (_: Throwable) {
            false
        }
        if (!added) {
            notifyMediaFailure("remote_ice")
            return false
        }
        return true
    }

    private fun createAnswerOnce() {
        if (tornDown.get() || answerCreated) return
        answerCreated = true
        val pc = peerConnection ?: return
        pc.createAnswer(
            object : SdpObserver {
                override fun onCreateSuccess(description: SessionDescription?) {
                    mainHandler.post {
                        if (tornDown.get() || description == null) {
                            if (!tornDown.get() && description == null) notifyMediaFailure("answer_missing")
                            return@post
                        }
                        val sanitized = try {
                            SignalingPolicy.sanitizeLocalAnswer(description.description)
                        } catch (_: Throwable) {
                            notifyMediaFailure("answer_policy")
                            return@post
                        }
                        val currentPc = peerConnection ?: return@post
                        currentPc.setLocalDescription(
                            object : SdpObserver {
                                override fun onCreateSuccess(description: SessionDescription?) = Unit

                                override fun onSetSuccess() {
                                    mainHandler.post {
                                        if (!tornDown.get()) callbacks.onAnswerReady(sanitized)
                                    }
                                }

                                override fun onCreateFailure(error: String?) {
                                    notifyMediaFailure("local_create")
                                }

                                override fun onSetFailure(error: String?) {
                                    notifyMediaFailure("local_apply")
                                }
                            },
                            description,
                        )
                    }
                }

                override fun onSetSuccess() = Unit
                override fun onCreateFailure(error: String?) {
                    notifyMediaFailure("answer_create")
                }

                override fun onSetFailure(error: String?) {
                    notifyMediaFailure("answer_apply")
                }
            },
            MediaConstraints(),
        )
        // Drain candidates queued while the offer was still being applied.
        synchronized(remoteCandidateLock) {
            if (pendingRemoteCandidates.isNotEmpty()) {
                val queued = pendingRemoteCandidates.toList()
                pendingRemoteCandidates.clear()
                for (candidate in queued) {
                    if (!addRemoteCandidateNow(candidate)) return
                }
            }
        }
    }

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState) = Unit

        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.DISCONNECTED ||
                state == PeerConnection.IceConnectionState.FAILED ||
                state == PeerConnection.IceConnectionState.CLOSED
            ) {
                notifyMediaFailure("ice_" + state.name)
            }
        }

        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.DISCONNECTED ||
                state == PeerConnection.PeerConnectionState.FAILED ||
                state == PeerConnection.PeerConnectionState.CLOSED
            ) {
                notifyMediaFailure("peer_" + state.name)
            }
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) = Unit

        override fun onIceCandidate(candidate: IceCandidate?) {
            if (candidate == null || tornDown.get()) return
            val input = SignalingCandidate(
                candidate = candidate.sdp ?: return,
                sdpMid = candidate.sdpMid,
                sdpMLineIndex = candidate.sdpMLineIndex,
            )
            val validated = try {
                SignalingPolicy.validateCandidate(input)
            } catch (_: Throwable) {
                // Non-LAN/TCP/unsupported candidates are dropped fail-closed.
                return
            }
            val key = candidateKey(validated)
            synchronized(localCandidateLock) {
                if (key in seenLocalCandidateKeys) return
                if (seenLocalCandidateKeys.size >= MAX_TRIAL_CANDIDATES_PER_PARTY) {
                    notifyMediaFailure("candidate_limit")
                    return
                }
                seenLocalCandidateKeys.add(key)
            }
            mainHandler.post {
                if (!tornDown.get()) callbacks.onLocalCandidate(validated)
            }
        }

        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(channel: org.webrtc.DataChannel?) {
            notifyMediaFailure("data_channel")
        }

        override fun onRenegotiationNeeded() = Unit

        // Unified Plan delivers onTrack and the legacy onAddTrack for the
        // same receiver, potentially with distinct Java wrappers. Bind once.
        override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) = Unit

        override fun onRemoveTrack(receiver: RtpReceiver?) {
            notifyMediaFailure("track_removed")
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            handleRemoteTrack(transceiver?.receiver?.track())
        }
    }

    private fun handleRemoteTrack(track: MediaStreamTrack?) {
        if (track == null || tornDown.get()) return
        if (track is AudioTrack || track.kind() == MediaStreamTrack.AUDIO_TRACK_KIND) {
            notifyMediaFailure("audio")
            return
        }
        if (track !is VideoTrack) return
        mainHandler.post {
            if (tornDown.get() || failureSignaled.get()) return@post
            val existing = remoteTrack
            if (existing === track) return@post
            if (existing != null) {
                notifyMediaFailure("second_track")
                return@post
            }
            val sink = GatedVideoSink(
                sessionId = binding.sessionId,
                generation = generation,
                receiver = receiver,
                renderer = renderer,
            )
            remoteTrack = track
            gatedSink = sink
            try {
                track.addSink(sink)
            } catch (_: Throwable) {
                notifyMediaFailure("sink")
            }
        }
    }

    private fun notifyMediaFailure(stage: String) {
        if (!tornDown.get()) android.util.Log.w("TrialStage", stage)
        if (tornDown.get()) return
        if (!failureSignaled.compareAndSet(false, true)) return
        mainHandler.post {
            if (!tornDown.get()) callbacks.onMediaFailure()
        }
    }

    /** Idempotent synchronous main-thread teardown. Never connects or restarts anything. */
    fun tearDown() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw IllegalStateException("main thread required for media teardown")
        }
        if (!tornDown.compareAndSet(false, true)) return
        val sink = gatedSink
        gatedSink = null
        val track = remoteTrack
        remoteTrack = null
        if (sink != null) runCatching { sink.release() }
        if (track != null && sink != null) {
            runCatching { track.removeSink(sink) }
            runCatching { track.setShouldReceive(false) }
        }
        runCatching { renderer.pauseVideo() }
        runCatching { renderer.clearImage() }
        runCatching { renderer.release() }
        val pc = peerConnection
        peerConnection = null
        if (pc != null) {
            runCatching { pc.setAudioRecording(false) }
            runCatching { pc.setAudioPlayout(false) }
            runCatching { pc.close() }
            runCatching { pc.dispose() }
        }
        val createdFactory = factory
        factory = null
        if (createdFactory != null) runCatching { createdFactory.dispose() }
        val egl = eglBase
        eglBase = null
        if (egl != null) runCatching { egl.release() }
        synchronized(remoteCandidateLock) {
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()
            seenRemoteCandidateKeys.clear()
        }
        synchronized(localCandidateLock) {
            seenLocalCandidateKeys.clear()
        }
    }

    private fun candidateKey(candidate: SignalingCandidate): String =
        "${candidate.sdpMid}|${candidate.sdpMLineIndex}|${candidate.candidate}"

    companion object {
        @Volatile
        private var initialized: Boolean = false

        private fun checkMainThread() {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                throw IllegalStateException("main thread required")
            }
        }
    }
}
