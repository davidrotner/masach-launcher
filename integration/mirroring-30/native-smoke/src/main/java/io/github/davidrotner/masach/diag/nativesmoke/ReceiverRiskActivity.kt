package io.github.davidrotner.masach.diag.nativesmoke

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import io.github.davidrotner.masach.remote.mirroring.AndroidMirroringReceiver
import io.github.davidrotner.masach.remote.mirroring.MirroringDecisionResult
import io.github.davidrotner.masach.remote.mirroring.MirroringMediaTeardown
import io.github.davidrotner.masach.remote.mirroring.MirroringParty
import io.github.davidrotner.masach.remote.mirroring.MirroringProbeRequestResult
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverDecision
import io.github.davidrotner.masach.remote.mirroring.MirroringSessionStartResult
import io.github.davidrotner.masach.remote.mirroring.MirroringSessionState
import io.github.davidrotner.masach.remote.mirroring.MirroringStopReason
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.EncodedImage
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.JavaI420Buffer
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCodecInfo
import org.webrtc.VideoCodecStatus
import org.webrtc.VideoDecoder
import org.webrtc.VideoEncoder
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.util.Arrays
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min

/**
 * Isolated, test-only local receiver-risk diagnostic.
 *
 * It uses the same pinned WebRTC AAR and read-only shared AndroidMirroringReceiver
 * source as the trial receiver, with synthetic local 720p30 H264 frames and
 * synthetic injected decisions. It creates no PeerConnection, ICE candidate,
 * network socket, data channel, capture, camera/mic/audio source, permissions,
 * services or real pairing/approval. No UI screenshot is taken or saved.
 */
class ReceiverRiskActivity : Activity() {
    private lateinit var container: FrameLayout
    private lateinit var renderer: SurfaceViewRenderer
    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeLock = Any()
    private var resultWriter: PrintWriter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        container = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        renderer = SurfaceViewRenderer(this)
        renderer.setBackgroundColor(Color.BLACK)
        renderer.visibility = View.VISIBLE
        container.addView(
            renderer,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )
        setContentView(container)
        if (PROCESS_STARTED.compareAndSet(false, true)) {
            Thread({ runSuite() }, "receiver-risk-suite").start()
        }
    }

    private fun record(line: String) {
        synchronized(writeLock) {
            Log.i(TAG, line)
            resultWriter?.let {
                it.println(line)
                it.flush()
            }
        }
    }

    private fun runSuite() {
        val outFile = File(filesDir, RESULT_FILE)
        var suiteOk = false
        try {
            resultWriter = PrintWriter(
                OutputStreamWriter(FileOutputStream(outFile, false), StandardCharsets.UTF_8),
                true,
            )
            record("STATUS=RUNNING")
            recordEnvironment()
            suiteOk = runReceiverRiskSuite()
        } catch (t: Throwable) {
            record("SUITE_EXCEPTION=${describe(t)}")
            Log.e(TAG, "suite failed", t)
        } finally {
            record("SUITE_OK=$suiteOk")
            record("STATUS=DONE")
            synchronized(writeLock) {
                resultWriter?.close()
                resultWriter = null
            }
        }
    }

    private fun recordEnvironment() {
        try {
            val pm = packageManager
            val pi = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            val app = applicationInfo
            val requested = pi.requestedPermissions
            record("PACKAGE=$packageName")
            record("VERSION_NAME=${pi.versionName}")
            record("VERSION_CODE=${pi.longVersionCode}")
            record("DEBUGGABLE=${(app.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0}")
            record("REQUESTED_PERMISSIONS=${requested?.size ?: 0}")
            record("PID=${Process.myPid()}")
            record("MODEL=${android.os.Build.MODEL}")
            record("DEVICE=${android.os.Build.DEVICE}")
            record("SDK=${android.os.Build.VERSION.SDK_INT}")
            record("SUPPORTED_ABIS=${android.os.Build.SUPPORTED_ABIS.joinToString(",")}")
        } catch (t: Throwable) {
            record("ENV_ERROR=${describe(t)}")
        }
    }

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference<Result<T>?>(null)
        val posted = mainHandler.post {
            outcome.set(runCatching(block))
            latch.countDown()
        }
        if (!posted) throw IllegalStateException("main looper unavailable")
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw IllegalStateException("main-thread action timed out")
        }
        return outcome.get()?.getOrThrow()
            ?: throw IllegalStateException("main-thread action returned no result")
    }

    private fun runReceiverRiskSuite(): Boolean {
        var egl: EglBase? = null
        var factory: PeerConnectionFactory? = null
        var decoder: VideoDecoder? = null
        var receiver: AndroidMirroringReceiver? = null
        var sink: TrialEquivalentGatedSink? = null
        var retainedFrame: VideoFrame? = null
        var rendererInit = false
        var cleanupDone = false

        val rendererEvents = object : RendererCommon.RendererEvents {
            override fun onFirstFrameRendered() {
                firstFrameRenderedCount.incrementAndGet()
                firstFrameRenderedNanos.compareAndSet(0L, System.nanoTime())
            }

            override fun onFrameResolutionChanged(width: Int, height: Int, rotation: Int) {
                frameResolutionEvents.incrementAndGet()
                lastResolutionWidth = width
                lastResolutionHeight = height
                lastResolutionRotation = rotation
            }
        }
        val frameListener = EglRenderer.FrameListener { bitmap ->
            val count = frameListenerCallbacks.incrementAndGet()
            if (bitmap != null) {
                val w = bitmap.width
                val h = bitmap.height
                if (frameListenerFirstBitmap.isEmpty()) {
                    frameListenerFirstBitmap = "${w}x${h}"
                }
                lastFrameListenerWidth = w
                lastFrameListenerHeight = h
            } else {
                frameListenerNullBitmaps.incrementAndGet()
            }
            if (count == 1) {
                frameListenerFirstNanos.compareAndSet(0L, System.nanoTime())
            }
            frameListenerLastNanos.set(System.nanoTime())
        }

        try {
            record("STEP=SETUP_EGL_WEBRTC")
            val createdEgl = onMain { EglBase.create() }
            egl = createdEgl
            onMain {
                renderer.setBackgroundColor(Color.BLACK)
                renderer.visibility = View.VISIBLE
                renderer.init(createdEgl.eglBaseContext, rendererEvents)
                renderer.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                renderer.setEnableHardwareScaler(false)
                renderer.setMirror(false)
                renderer.addFrameListener(frameListener, 0.1f)
            }
            rendererInit = true
            record("RENDERER_INIT=true")
            record("RENDERER_CLASS=${renderer.javaClass.name}")

            synchronized(WEBRTC_INIT_LOCK) {
                if (!webRtcInitialized) {
                    PeerConnectionFactory.initialize(
                        PeerConnectionFactory.InitializationOptions
                            .builder(applicationContext)
                            .createInitializationOptions(),
                    )
                    webRtcInitialized = true
                }
            }
            record("WEBRTC_INITIALIZED=true")

            val createdDecoderFactory = DefaultVideoDecoderFactory(createdEgl.eglBaseContext)
            val createdFactory = PeerConnectionFactory.builder()
                .setVideoDecoderFactory(createdDecoderFactory)
                .createPeerConnectionFactory()
            factory = createdFactory
            val nativePtr = createdFactory.nativePeerConnectionFactory
            val ownedPtr = createdFactory.nativeOwnedFactoryAndThreads
            record("FACTORY_NATIVE_PTR_NONZERO=${nativePtr != 0L}")
            record("FACTORY_OWNED_PTR_NONZERO=${ownedPtr != 0L}")
            record("DEFAULT_DECODER_CODECS=${codecList(createdDecoderFactory.supportedCodecs)}")

            // DefaultVideoDecoderFactory wraps hardware+software in
            // VideoDecoderFallback, whose initDecode is native-wrapped only
            // (UnsupportedOperationException outside a PeerConnection). Use its
            // public HardwareVideoDecoderFactory(eglContext) primary directly:
            // same real WebRTC MediaCodec decoder class and EGL context as trial.
            val hardwareDecoderFactory = HardwareVideoDecoderFactory(createdEgl.eglBaseContext)
            record("HW_DECODER_CODECS=${codecList(hardwareDecoderFactory.supportedCodecs)}")
            val h264DecoderCodec = findCodec(hardwareDecoderFactory.supportedCodecs, "H264")
                ?: throw IllegalStateException("H264 decoder codec unavailable in HardwareVideoDecoderFactory")
            record("DECODER_CODEC_NAME=${h264DecoderCodec.name} params=${h264DecoderCodec.params}")
            record("DECODER_DIRECT_PRIMARY_OF_DEFAULT=true")
            val createdDecoder = hardwareDecoderFactory.createDecoder(h264DecoderCodec)
                ?: throw IllegalStateException("H264 decoder creation failed")
            decoder = createdDecoder
            record("DECODER_CLASS=${createdDecoder.javaClass.name}")
            record("DECODER_IMPL=${runCatching { createdDecoder.implementationName }.getOrElse { describe(it) }}")

            // Wait boundedly for the visible SurfaceView's surface before configuring/feeding.
            val surfaceDeadline = System.nanoTime() + 4_000_000_000L
            var surfaceValid = false
            while (System.nanoTime() < surfaceDeadline) {
                surfaceValid = onMain {
                    val holder = renderer.holder
                    holder?.surface?.isValid == true
                }
                if (surfaceValid) break
                Thread.sleep(50)
            }
            record("SURFACE_VALID_BEFORE_FEED=$surfaceValid")
            record("SURFACE_VIEW_VISIBLE_BEFORE_FEED=${onMain { renderer.visibility == View.VISIBLE }}")

            record("STEP=PRESEED_SYNTHETIC_720P30")
            val encoded = encodeSynthetic720p30Sequence()
            record("ENCODE_FRAMES=${encoded.size}")
            record("ENCODE_TOTAL_BYTES=${encoded.sumOf { it.bytes.size }}")
            record("ENCODE_KEY_FRAMES=${encoded.count { it.keyFrame }}")
            record("ENCODE_DIM_SET=${encoded.map { "${it.width}x${it.height}" }.toSet().joinToString(",")}")

            record("STEP=DECODER_INIT")
            val queuedDecodedCallbacks = AtomicInteger(0)
            val completedDecodedCallbacks = AtomicInteger(0)
            val decodedWidth = AtomicInteger(0)
            val decodedHeight = AtomicInteger(0)
            val decodedRotation = AtomicInteger(0)
            val decoderNullFrames = AtomicInteger(0)
            val decodedBufferType = AtomicReference("")
            val firstDecodeTimeMs = AtomicInteger(-1)
            val staleCopyError = AtomicReference("")
            val retainedRef = AtomicReference<VideoFrame?>(null)
            val decodeCallback = VideoDecoder.Callback { frame, decodeTimeMs, _ ->
                queuedDecodedCallbacks.incrementAndGet()
                if (decodedWidth.get() == 0) {
                    val dt = decodeTimeMs
                    if (dt != null) firstDecodeTimeMs.compareAndSet(-1, dt)
                }
                if (frame == null) {
                    decoderNullFrames.incrementAndGet()
                } else {
                    val buffer = frame.buffer
                    if (decodedWidth.get() == 0) {
                        decodedWidth.set(buffer.width)
                        decodedHeight.set(buffer.height)
                        decodedRotation.set(frame.rotation)
                        decodedBufferType.set(
                            when (buffer) {
                                is VideoFrame.TextureBuffer -> "TEXTURE_${buffer.type}"
                                is VideoFrame.I420Buffer -> "I420"
                                else -> buffer.javaClass.simpleName
                            },
                        )
                    }
                    // Keep one real decoded frame (copied to owned I420 so no texture
                    // buffer reference is held) for the post-cutoff stale attempt.
                    if (retainedRef.get() == null) {
                        try {
                            val copy = buffer.toI420()
                            val stale = VideoFrame(copy, frame.rotation, frame.timestampNs)
                            if (!retainedRef.compareAndSet(null, stale)) {
                                stale.release()
                            }
                        } catch (t: Throwable) {
                            staleCopyError.compareAndSet("", describe(t))
                        }
                    }
                    sink?.onFrame(frame)
                }
                completedDecodedCallbacks.incrementAndGet()
            }
            val decoderInitStatus = createdDecoder.initDecode(
                VideoDecoder.Settings(2, WIDTH, HEIGHT),
                decodeCallback,
            )
            record("DECODER_INIT_STATUS=$decoderInitStatus")
            if (decoderInitStatus != VideoCodecStatus.OK) {
                throw IllegalStateException("decoder init failed: $decoderInitStatus")
            }

            record("STEP=RECEIVER_GUARD_START")
            val binding = MirroringReceiverBinding(
                sessionId = "diag-session-1",
                ownerId = "diag-owner-1",
                roomId = "diag-room-1",
                tvDeviceId = "diag-tv-1",
            )
            val stopFeed = AtomicBoolean(false)
            val holder = DiagnosticMediaHolder(renderer, stopFeed)
            val receiverRef = AtomicReference<AndroidMirroringReceiver>()
            val probeEvents = AtomicInteger(0)
            val syntheticDecisionsAccepted = AtomicInteger(0)
            val probesWithheld = AtomicInteger(0)
            val firstDecisionLatch = CountDownLatch(1)
            val lastDecisionNanos = AtomicLong(0)
            val lastDecisionDeadline = AtomicLong(0)
            val syntheticDecisionFailure = AtomicBoolean(false)

            val createdReceiver = onMain {
                AndroidMirroringReceiver(
                    surfaceView = renderer,
                    media = holder,
                    onProbeRequired = { requiredBinding ->
                        val eventIndex = probeEvents.incrementAndGet()
                        val r = receiverRef.get()
                        if (r == null) {
                            syntheticDecisionFailure.set(true)
                            record("PROBE_EVENT index=$eventIndex action=no_receiver")
                        } else if (syntheticDecisionsAccepted.get() < SYNTHETIC_DECISIONS) {
                            val probeId = "diag-probe-${syntheticDecisionsAccepted.get() + 1}"
                            when (val prepared = r.prepareProbe(probeId)) {
                                is MirroringProbeRequestResult.Prepared -> {
                                    val seq = prepared.request.sequence
                                    val decision = MirroringReceiverDecision(
                                        sessionId = requiredBinding.sessionId,
                                        ownerId = requiredBinding.ownerId,
                                        roomId = requiredBinding.roomId,
                                        tvDeviceId = requiredBinding.tvDeviceId,
                                        party = MirroringParty.TV,
                                        state = MirroringSessionState.ACTIVE,
                                        allowed = true,
                                        sequence = seq,
                                        validForSeconds = 5.0,
                                        reason = "active",
                                        checkIntervalSeconds = 1.0,
                                        probeId = prepared.request.probeId,
                                    )
                                    when (val result = r.offerDecision(decision)) {
                                        is MirroringDecisionResult.Accepted -> {
                                            syntheticDecisionsAccepted.incrementAndGet()
                                            lastDecisionNanos.set(System.nanoTime())
                                            lastDecisionDeadline.set(result.deadlineMonoNanos)
                                            record(
                                                "SYNTHETIC_DECISION index=${syntheticDecisionsAccepted.get()} " +
                                                    "sequence=$seq valid_for_s=5.0 action=accepted " +
                                                    "deadline_in_ms=${(result.deadlineMonoNanos - System.nanoTime()) / 1_000_000L}",
                                            )
                                            firstDecisionLatch.countDown()
                                        }
                                        is MirroringDecisionResult.Stopped -> {
                                            syntheticDecisionFailure.set(true)
                                            record("SYNTHETIC_DECISION index=$eventIndex action=stopped reason=${result.reason}")
                                        }
                                        is MirroringDecisionResult.Rejected -> {
                                            syntheticDecisionFailure.set(true)
                                            record("SYNTHETIC_DECISION index=$eventIndex action=rejected code=${result.code}")
                                        }
                                    }
                                }
                                is MirroringProbeRequestResult.Rejected -> {
                                    syntheticDecisionFailure.set(true)
                                    record("PROBE_PREPARE_REJECTED code=${prepared.code}")
                                }
                            }
                        } else {
                            probesWithheld.incrementAndGet()
                            record(
                                "PROBE_EVENT index=$eventIndex action=withheld " +
                                    "withheld_count=${probesWithheld.get()}",
                            )
                        }
                    },
                    clock = { System.nanoTime() },
                )
            }
            receiver = createdReceiver
            receiverRef.set(createdReceiver)

            val startResult = onMain { createdReceiver.startSession(binding) }
            if (startResult !is MirroringSessionStartResult.Started) {
                throw IllegalStateException("receiver start failed: $startResult")
            }
            val generation = startResult.generation
            val createdSink = TrialEquivalentGatedSink(binding.sessionId, generation, createdReceiver, renderer)
            sink = createdSink
            holder.attachSink(createdSink)
            val sessionStartNanos = System.nanoTime()
            record("RECEIVER_START_GENERATION=$generation")
            record("SESSION_START_NANOS=$sessionStartNanos")

            if (!firstDecisionLatch.await(2, TimeUnit.SECONDS)) {
                throw IllegalStateException("first synthetic decision was not accepted")
            }
            // Wrong-generation/wrong-session probes are rejected without touching the active guard.
            val staleGenAllowed = onMain { createdReceiver.onMediaFrame(binding.sessionId, generation - 1L) }
            val staleSessionAllowed = onMain { createdReceiver.onMediaFrame("stale-session", generation) }
            record("STALE_WRONG_GENERATION_ALLOWED=$staleGenAllowed")
            record("STALE_WRONG_SESSION_ALLOWED=$staleSessionAllowed")

            record("STEP=FEED_DECODE_PACED_30FPS")
            val feedStartNanos = System.nanoTime()
            var submitted = 0
            var submittedBeforeCutoff = 0
            var decodeWaitTimeouts = 0
            var stopAfterCutoff = false
            val frameIntervalNs = 33_333_333L
            for (i in encoded.indices) {
                if (stopFeed.get()) {
                    stopAfterCutoff = true
                    break
                }
                val target = feedStartNanos + i * frameIntervalNs
                while (true) {
                    if (stopFeed.get()) break
                    val remaining = target - System.nanoTime()
                    if (remaining <= 0L) break
                    Thread.sleep(min(remaining / 1_000_000L, 10L).coerceAtLeast(1L))
                }
                if (stopFeed.get()) {
                    stopAfterCutoff = true
                    break
                }
                val data = encoded[i]
                val image = EncodedImage.builder()
                    .setBuffer(ByteBuffer.wrap(data.bytes), {})
                    .setEncodedWidth(data.width)
                    .setEncodedHeight(data.height)
                    .setCaptureTimeNs(data.captureTimeNs)
                    .setFrameType(
                        if (data.keyFrame) EncodedImage.FrameType.VideoFrameKey
                        else EncodedImage.FrameType.VideoFrameDelta,
                    )
                    .setRotation(0)
                    .createEncodedImage()
                val callbacksBefore = completedDecodedCallbacks.get()
                val status = try {
                    createdDecoder.decode(image, VideoDecoder.DecodeInfo(false, 0))
                } finally {
                    image.release()
                }
                submitted++
                if (stopFeed.get()) {
                    stopAfterCutoff = true
                } else {
                    submittedBeforeCutoff++
                }
                if (status != VideoCodecStatus.OK && status != VideoCodecStatus.NO_OUTPUT) {
                    record("DECODE_CALL_NON_OK index=$i status=$status")
                }
                // Pace one completed decoded frame before queueing the next so the
                // hardware texture output cannot be overwritten/dropped by the decoder.
                val callbackDeadline = System.nanoTime() + 250_000_000L
                while (!stopFeed.get() &&
                    completedDecodedCallbacks.get() <= callbacksBefore &&
                    System.nanoTime() < callbackDeadline
                ) {
                    Thread.sleep(1L)
                }
                if (!stopFeed.get() && completedDecodedCallbacks.get() <= callbacksBefore) {
                    decodeWaitTimeouts++
                }
            }
            val feedEndNanos = System.nanoTime()
            record(
                "FEED_LOOP_DONE submitted=$submitted submitted_before_cutoff=$submittedBeforeCutoff " +
                    "total_frames=${encoded.size} stop_after_cutoff=$stopAfterCutoff " +
                    "decode_wait_timeouts=$decodeWaitTimeouts " +
                    "elapsed_ms=${(feedEndNanos - feedStartNanos) / 1_000_000L}",
            )

            if (!holder.tearDownLatch.await(3, TimeUnit.SECONDS)) {
                throw IllegalStateException("independent cutoff teardown did not occur")
            }
            val cutoffNanos = holder.tearDownNanos
            val snapshot = createdReceiver.snapshot()
            val cutoffAfterDeadlineMs = (cutoffNanos - lastDecisionDeadline.get()) / 1_000_000L
            val lastDecisionToCutoffMs = (cutoffNanos - lastDecisionNanos.get()) / 1_000_000L
            record("CUTOFF_NANOS=$cutoffNanos")
            record("CUTOFF_AFTER_DEADLINE_MS=$cutoffAfterDeadlineMs")
            record("LAST_DECISION_TO_CUTOFF_MS=$lastDecisionToCutoffMs")
            record("SNAPSHOT_STOPPED=${snapshot.stopped}")
            record("SNAPSHOT_STOP_REASON=${snapshot.stopReason}")
            record("SNAPSHOT_TEARDOWN_PERFORMED=${snapshot.teardownPerformed}")
            record("SNAPSHOT_MEDIA_ALLOWED_NOW=${snapshot.mediaAllowedNow}")
            record("SNAPSHOT_DEADLINE_STABLE=${snapshot.authorizationDeadlineMonoNanos == lastDecisionDeadline.get()}")
            record("SNAPSHOT_NEXT_PROBE_DUE_NULL=${snapshot.nextProbeDueMonoNanos == null}")
            record("SYNTHETIC_DECISIONS_ACCEPTED=${syntheticDecisionsAccepted.get()}")
            record("PROBES_WITHHELD=${probesWithheld.get()}")
            record("SYNTHETIC_DECISION_FAILURE=${syntheticDecisionFailure.get()}")
            record("TEARDOWN_CALL_COUNT=${holder.tearDownCount.get()}")
            record("SURFACE_VISIBILITY_AT_TEARDOWN=${holder.surfaceVisibilityAtTearDown}")
            record("SURFACE_BG_COLOR_AT_TEARDOWN=${holder.surfaceBgColorAtTearDown}")
            record("SURFACE_HIDDEN_AT_TEARDOWN=${holder.surfaceHiddenAtTearDown}")
            record("SURFACE_BLACK_AT_TEARDOWN=${holder.surfaceBlackAtTearDown}")
            record("SURFACE_VISIBLE_AFTER_TEARDOWN=${onMain { renderer.visibility == View.VISIBLE }}")
            record("SURFACE_VISIBILITY_AFTER_TEARDOWN=${onMain { renderer.visibility }}")

            val callbacksAtCutoff = queuedDecodedCallbacks.get()
            val renderCallsAtCutoff = createdSink.renderCalls.get()
            val frameListenerAtCutoff = frameListenerCallbacks.get()
            record("DECODER_CALLBACKS_AT_CUTOFF=$callbacksAtCutoff")
            record("DECODER_NULL_FRAMES=$decoderNullFrames")
            record("STALE_COPY_ERROR=$staleCopyError")
            record("DECODED_DIM=${decodedWidth.get()}x${decodedHeight.get()}")
            record("DECODED_ROTATION=${decodedRotation.get()}")
            record("DECODED_BUFFER_TYPE=${decodedBufferType.get()}")
            record("FIRST_DECODE_TIME_MS=$firstDecodeTimeMs")
            record("GATE_ALLOW_CALLS_AT_CUTOFF=${createdSink.allowAttempts.get()}")
            record("GATE_ALLOW_TRUE_AT_CUTOFF=${createdSink.allowTrue.get()}")
            record("GATE_ALLOW_FALSE_AT_CUTOFF=${createdSink.allowFalse.get()}")
            record("RENDER_CALLS_AT_CUTOFF=$renderCallsAtCutoff")
            record("RENDER_TOTAL_ONFRAME_AT_CUTOFF=${createdSink.totalOnFrame.get()}")
            val firstRender = createdSink.firstRenderNanos.get()
            val lastRender = createdSink.lastRenderNanos.get()
            val renderSpanMs = if (firstRender > 0 && lastRender >= firstRender) {
                (lastRender - firstRender) / 1_000_000L
            } else {
                0L
            }
            val renderFps = if (renderSpanMs > 0L && renderCallsAtCutoff > 1) {
                (renderCallsAtCutoff - 1) * 1000.0 / renderSpanMs.toDouble()
            } else {
                0.0
            }
            record("RENDER_SPAN_MS=$renderSpanMs")
            record("RENDER_FPS_BEFORE_CUTOFF=${"%.2f".format(renderFps)}")
            record("FIRST_FRAME_RENDERED_CALLBACKS=${firstFrameRenderedCount.get()}")
            record("FRAME_RESOLUTION_EVENTS=${frameResolutionEvents.get()}")
            record("FRAME_RESOLUTION_LAST=${lastResolutionWidth}x${lastResolutionHeight} rotation=$lastResolutionRotation")
            record("EGL_FRAME_LISTENER_CALLBACKS_AT_CUTOFF=$frameListenerAtCutoff")
            record("EGL_FRAME_LISTENER_FIRST_BITMAP=$frameListenerFirstBitmap")
            record("EGL_FRAME_LISTENER_NULL_BITMAPS=${frameListenerNullBitmaps.get()}")
            record("FRAMES_NOT_SUBMITTED_AFTER_CUTOFF=${encoded.size - submitted}")

            // Let any already-queued pre-cutoff callback settle, then attempt a retained real frame.
            Thread.sleep(200)
            val totalBeforeStale = createdSink.totalOnFrame.get()
            val allowBeforeStale = createdSink.allowAttempts.get()
            val renderBeforeStale = createdSink.renderCalls.get()
            val listenerBeforeStale = frameListenerCallbacks.get()
            val staleFrame = retainedRef.getAndSet(null)
            retainedFrame = staleFrame
            if (staleFrame == null) {
                throw IllegalStateException("no retained decoded frame available for stale test")
            }
            record("STALE_FRAME_RETAINED=true")
            createdSink.onFrame(staleFrame)
            val totalAfterStale = createdSink.totalOnFrame.get()
            val allowAfterStale = createdSink.allowAttempts.get()
            val renderAfterStale = createdSink.renderCalls.get()
            record("STALE_SINK_ATTEMPT_TOTAL_DELTA=${totalAfterStale - totalBeforeStale}")
            record("STALE_SINK_ALLOW_DELTA=${allowAfterStale - allowBeforeStale}")
            record("STALE_SINK_RENDER_DELTA=${renderAfterStale - renderBeforeStale}")
            staleFrame.release()
            retainedFrame = null

            val postCutoffCurrent = onMain { createdReceiver.onMediaFrame(binding.sessionId, generation) }
            val postCutoffStale = onMain { createdReceiver.onMediaFrame("stale-session", generation) }
            val renderAfterDirectProbes = createdSink.renderCalls.get()
            record("POST_CUTOFF_CURRENT_FRAME_ALLOWED=$postCutoffCurrent")
            record("POST_CUTOFF_STALE_SESSION_ALLOWED=$postCutoffStale")
            record("RENDER_CALLS_UNCHANGED_AFTER_STALE_PROBES=$renderAfterDirectProbes")
            record("RENDER_CALLS_BEFORE_STALE=$renderBeforeStale RENDER_CALLS_AFTER_STALE=$renderAfterStale")
            record("FRAME_LISTENER_BEFORE_STALE=$listenerBeforeStale NOW=${frameListenerCallbacks.get()}")
            val surfaceVisibleAfterSettle = onMain { renderer.visibility == View.VISIBLE }
            val surfaceVisibilityAfterSettle = onMain { renderer.visibility }
            val bgAfterSettle = onMain { (renderer.background as? ColorDrawable)?.color }
            record("SURFACE_VISIBLE_AFTER_STALE_CHECK=$surfaceVisibleAfterSettle")
            record("SURFACE_VISIBILITY_AFTER_STALE_CHECK=$surfaceVisibilityAfterSettle")
            record("SURFACE_BG_AFTER_STALE_CHECK=$bgAfterSettle")

            record("STEP=CLEANUP_MEDIA")
            val decoderReleaseStatus = runCatching { createdDecoder.release() }.getOrElse { describe(it) }
            record("DECODER_RELEASE=$decoderReleaseStatus")
            decoder = null
            onMain {
                runCatching { renderer.pauseVideo() }
                runCatching { renderer.clearImage() }
                runCatching { renderer.release() }
            }
            record("RENDERER_RELEASED=true")
            record("SURFACE_VISIBLE_AFTER_RELEASE=${onMain { renderer.visibility == View.VISIBLE }}")
            record("SURFACE_VISIBILITY_AFTER_RELEASE=${onMain { renderer.visibility }}")
            val releaseErrors = ArrayList<String>()
            runCatching { createdFactory.dispose() }.onFailure { releaseErrors.add("factory:${describe(it)}") }
            factory = null
            record("FACTORY_DISPOSED=true")
            runCatching { egl?.release() }.onFailure { releaseErrors.add("egl:${describe(it)}") }
            egl = null
            record("EGL_RELEASED=true")
            record("CLEANUP_ERRORS=${releaseErrors.size}")
            cleanupDone = true

            val surfaceHiddenAtCutoff = holder.surfaceHiddenAtTearDown
            val surfaceBlackAtCutoff = holder.surfaceBlackAtTearDown
            val passed = nativeSetupOk(createdFactory, nativePtr, ownedPtr, decoderInitStatus)
                .and(encoded.size == TOTAL_FRAMES && encoded.firstOrNull()?.keyFrame == true)
                .and(decodedWidth.get() == WIDTH && decodedHeight.get() == HEIGHT)
                .and(syntheticDecisionsAccepted.get() == SYNTHETIC_DECISIONS)
                .and(probesWithheld.get() >= 2)
                .and(!syntheticDecisionFailure.get())
                .and(snapshot.stopped)
                .and(snapshot.stopReason == MirroringStopReason.AUTHORIZATION_TIMEOUT)
                .and(snapshot.teardownPerformed)
                .and(!snapshot.mediaAllowedNow)
                .and(snapshot.authorizationDeadlineMonoNanos == lastDecisionDeadline.get())
                .and(snapshot.nextProbeDueMonoNanos == null)
                .and(holder.tearDownCount.get() == 1)
                .and(surfaceHiddenAtCutoff)
                .and(surfaceBlackAtCutoff)
                .and(!surfaceVisibleAfterSettle)
                .and(renderCallsAtCutoff >= MIN_RENDER_CALLBACKS)
                .and(renderSpanMs >= 2_000L)
                .and(firstFrameRenderedCount.get() >= 1)
                .and(frameResolutionEvents.get() >= 1)
                .and(frameListenerAtCutoff >= 1)
                .and(frameListenerNullBitmaps.get() == 0)
                .and(cutoffAfterDeadlineMs >= 0L)
                .and(cutoffAfterDeadlineMs <= 1000L)
                .and(lastDecisionToCutoffMs >= 4_900L)
                .and(lastDecisionToCutoffMs <= 5_500L)
                .and(submittedBeforeCutoff > 0)
                .and(submittedBeforeCutoff < encoded.size)
                .and(!staleGenAllowed)
                .and(!staleSessionAllowed)
                .and(totalAfterStale - totalBeforeStale == 1)
                .and(renderAfterStale - renderBeforeStale == 0)
                .and(renderAfterDirectProbes == renderBeforeStale)
                .and(!postCutoffCurrent)
                .and(!postCutoffStale)
                .and(!surfaceVisibleAfterSettle)
            record("PASS_CHECK_SUMMARY=" +
                "decisions=${syntheticDecisionsAccepted.get()}/$SYNTHETIC_DECISIONS " +
                "withheld=${probesWithheld.get()} " +
                "render_calls=$renderCallsAtCutoff " +
                "render_span_ms=$renderSpanMs " +
                "egl_listener=$frameListenerAtCutoff " +
                "cutoff_after_deadline_ms=$cutoffAfterDeadlineMs " +
                "last_decision_to_cutoff_ms=$lastDecisionToCutoffMs " +
                "submitted_before_cutoff=$submittedBeforeCutoff/${encoded.size} " +
                "stale_render_delta=${renderAfterStale - renderBeforeStale} " +
                "surface_hidden=$surfaceHiddenAtCutoff")
            return passed
        } finally {
            if (retainedFrame != null) runCatching { retainedFrame?.release() }
            if (!cleanupDone) {
                runCatching { decoder?.release() }
                if (rendererInit) {
                    runCatching {
                        onMain {
                            renderer.pauseVideo()
                            renderer.clearImage()
                            renderer.release()
                        }
                    }
                }
                runCatching { factory?.dispose() }
                runCatching { egl?.release() }
            }
        }
    }

    private fun nativeSetupOk(
        factory: PeerConnectionFactory,
        nativePtr: Long,
        ownedPtr: Long,
        initStatus: VideoCodecStatus,
    ): Boolean = nativePtr != 0L && ownedPtr != 0L && initStatus == VideoCodecStatus.OK

    private fun encodeSynthetic720p30Sequence(): List<EncodedFrameData> {
        val encoderFactory = HardwareVideoEncoderFactory(true, true)
        record("HW_ENCODER_CODECS=${codecList(encoderFactory.supportedCodecs)}")
        val h264 = findCodec(encoderFactory.supportedCodecs, "H264")
            ?: throw IllegalStateException("H264 encoder codec unavailable")
        record("ENCODER_CODEC_NAME=${h264.name} params=${h264.params}")
        val encoder = encoderFactory.createEncoder(h264)
            ?: throw IllegalStateException("H264 encoder creation failed")
        try {
            record("ENCODER_CLASS=${encoder.javaClass.name}")
            record("ENCODER_IMPL=${runCatching { encoder.implementationName }.getOrElse { describe(it) }}")
            record("ENCODER_HARDWARE=${runCatching { encoder.isHardwareEncoder }.getOrElse { false }}")
            val queue = ArrayBlockingQueue<EncodedFrameData>(4)
            var callbackError: String? = null
            val callback = VideoEncoder.Callback { image, _ ->
                try {
                    if (image == null || image.buffer == null) {
                        callbackError = "null_encoded_image"
                        queue.offer(EncodedFrameData(ByteArray(0), 0, 0, false, 0L))
                    } else {
                        val dup = image.buffer.duplicate()
                        val bytes = ByteArray(dup.remaining())
                        dup.get(bytes)
                        val key = image.frameType == EncodedImage.FrameType.VideoFrameKey
                        queue.offer(
                            EncodedFrameData(
                                bytes = bytes,
                                width = image.encodedWidth,
                                height = image.encodedHeight,
                                keyFrame = key,
                                captureTimeNs = image.captureTimeNs,
                            ),
                        )
                    }
                } catch (t: Throwable) {
                    callbackError = describe(t)
                    queue.offer(EncodedFrameData(ByteArray(0), 0, 0, false, 0L))
                }
            }
            val settings = VideoEncoder.Settings(
                2,
                WIDTH,
                HEIGHT,
                ENCODE_BITRATE_KBPS,
                30,
                1,
                false,
            )
            val initStatus = encoder.initEncode(settings, callback)
            record("ENCODER_INIT_STATUS=$initStatus")
            if (initStatus != VideoCodecStatus.OK) {
                throw IllegalStateException("encoder init failed: $initStatus")
            }
            val encoded = ArrayList<EncodedFrameData>(TOTAL_FRAMES)
            var totalBytes = 0L
            val started = System.nanoTime()
            for (idx in 0 until TOTAL_FRAMES) {
                val i420 = JavaI420Buffer.allocate(WIDTH, HEIGHT)
                val frame = VideoFrame(i420, 0, idx * FRAME_INTERVAL_NS)
                try {
                    fillSyntheticI420(i420, WIDTH, HEIGHT, idx)
                    val key = idx == 0 || idx % 30 == 0
                    val frameType = if (key) EncodedImage.FrameType.VideoFrameKey
                    else EncodedImage.FrameType.VideoFrameDelta
                    val status = encoder.encode(
                        frame,
                        VideoEncoder.EncodeInfo(arrayOf(frameType)),
                    )
                    if (status != VideoCodecStatus.OK) {
                        throw IllegalStateException("encoder.encode[$idx] status=$status")
                    }
                    val data = queue.poll(ENCODE_WAIT_MS, TimeUnit.MILLISECONDS)
                        ?: throw IllegalStateException("encoder callback timeout at frame $idx")
                    callbackError?.let { throw IllegalStateException("encoder callback error: $it") }
                    if (data.bytes.isEmpty() || data.width != WIDTH || data.height != HEIGHT) {
                        throw IllegalStateException(
                            "bad encoded frame $idx size=${data.bytes.size} dim=${data.width}x${data.height}",
                        )
                    }
                    val fixed = data.copy(captureTimeNs = idx * FRAME_INTERVAL_NS, keyFrame = key)
                    totalBytes += fixed.bytes.size
                    if (totalBytes > MAX_ENCODED_BYTES) {
                        throw IllegalStateException("encoded sequence exceeded bound: $totalBytes")
                    }
                    encoded.add(fixed)
                } finally {
                    frame.release()
                }
            }
            record("ENCODE_ELAPSED_MS=${(System.nanoTime() - started) / 1_000_000L}")
            return encoded
        } finally {
            val release = runCatching { encoder.release() }.getOrElse { describe(it) }
            record("ENCODER_RELEASE=$release")
        }
    }

    private fun fillSyntheticI420(
        buffer: VideoFrame.I420Buffer,
        width: Int,
        height: Int,
        frameIndex: Int,
    ) {
        val y = buffer.dataY
        val yStride = buffer.strideY
        val row = ByteArray(width)
        val barWidth = 160
        val barStart = (frameIndex * 7) % width
        for (r in 0 until height) {
            val shade = if (((r / 64) + frameIndex) and 1 == 0) 44 else 184
            Arrays.fill(row, shade.toByte())
            for (x in 0 until barWidth) {
                val col = (barStart + x) % width
                row[col] = 235.toByte()
            }
            y.position(r * yStride)
            y.put(row, 0, width)
        }
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val uRow = ByteArray(cw)
        val vRow = ByteArray(cw)
        val uShade = if ((frameIndex and 1) == 0) 96 else 156
        val vShade = if ((frameIndex and 1) == 0) 150 else 92
        Arrays.fill(uRow, uShade.toByte())
        Arrays.fill(vRow, vShade.toByte())
        val u = buffer.dataU
        val uStride = buffer.strideU
        val v = buffer.dataV
        val vStride = buffer.strideV
        for (r in 0 until ch) {
            u.position(r * uStride)
            u.put(uRow, 0, cw)
            v.position(r * vStride)
            v.put(vRow, 0, cw)
        }
    }

    private fun findCodec(codecs: Array<VideoCodecInfo>?, name: String): VideoCodecInfo? {
        if (codecs == null) return null
        return codecs.firstOrNull { it != null && it.name == name }
    }

    private fun codecList(codecs: Array<VideoCodecInfo>?): String {
        if (codecs == null) return "null"
        return codecs.joinToString(prefix = "[", postfix = "]") { c ->
            c.name + (c.params?.takeIf { it.isNotEmpty() }?.toString() ?: "")
        }
    }

    private fun describe(t: Throwable): String = "${t.javaClass.name}: ${t.message}"

    private class TrialEquivalentGatedSink(
        private val sessionId: String,
        private val generation: Long,
        private val receiver: AndroidMirroringReceiver,
        private val renderer: SurfaceViewRenderer,
    ) : VideoSink {
        private val gate = VideoFrameGate()
        val totalOnFrame = AtomicInteger(0)
        val allowAttempts = AtomicInteger(0)
        val allowTrue = AtomicInteger(0)
        val allowFalse = AtomicInteger(0)
        val renderCalls = AtomicInteger(0)
        val firstRenderNanos = AtomicLong(0)
        val lastRenderNanos = AtomicLong(0)

        override fun onFrame(frame: VideoFrame) {
            totalOnFrame.incrementAndGet()
            gate.withPermission(
                allow = {
                    allowAttempts.incrementAndGet()
                    val allowed = receiver.onMediaFrame(sessionId, generation)
                    if (allowed) allowTrue.incrementAndGet() else allowFalse.incrementAndGet()
                    allowed
                },
                render = {
                    val now = System.nanoTime()
                    firstRenderNanos.compareAndSet(0L, now)
                    lastRenderNanos.set(now)
                    renderCalls.incrementAndGet()
                    renderer.onFrame(frame)
                },
            )
        }

        fun release() {
            gate.release()
        }
    }

    private class DiagnosticMediaHolder(
        private val renderer: SurfaceViewRenderer,
        private val stopFeed: AtomicBoolean,
    ) : MirroringMediaTeardown {
        val tearDownCount = AtomicInteger(0)
        val tearDownLatch = CountDownLatch(1)
        private val sinkRef = AtomicReference<TrialEquivalentGatedSink?>(null)
        @Volatile var tearDownNanos: Long = 0L
        @Volatile var surfaceVisibilityAtTearDown: Int = -99
        @Volatile var surfaceBgColorAtTearDown: Int = 0
        @Volatile var surfaceHiddenAtTearDown: Boolean = false
        @Volatile var surfaceBlackAtTearDown: Boolean = false

        fun attachSink(sink: TrialEquivalentGatedSink) {
            sinkRef.set(sink)
        }

        override fun tearDown() {
            val count = tearDownCount.incrementAndGet()
            if (count != 1) return
            val now = System.nanoTime()
            val visibility = renderer.visibility
            val bgColor = (renderer.background as? ColorDrawable)?.color
            sinkRef.get()?.release()
            stopFeed.set(true)
            tearDownNanos = now
            surfaceVisibilityAtTearDown = visibility
            surfaceBgColorAtTearDown = bgColor ?: 0
            surfaceHiddenAtTearDown = visibility == View.INVISIBLE
            surfaceBlackAtTearDown = bgColor == Color.BLACK
            tearDownLatch.countDown()
        }
    }

    private data class EncodedFrameData(
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val keyFrame: Boolean,
        val captureTimeNs: Long,
    )

    companion object {
        private const val TAG = "ReceiverRiskDiag"
        private const val RESULT_FILE = "receiver-risk-result.txt"
        private const val WIDTH = 1280
        private const val HEIGHT = 720
        private const val TOTAL_FRAMES = 255 // 8.5 s at 30 fps, bounded 5-10 s sequence.
        private const val FRAME_INTERVAL_NS = 33_333_333L
        private const val ENCODE_WAIT_MS = 3_000L
        private const val ENCODE_BITRATE_KBPS = 2_000
        private const val MAX_ENCODED_BYTES = 32L * 1024L * 1024L
        private const val SYNTHETIC_DECISIONS = 3
        private const val MIN_RENDER_CALLBACKS = 30
        private val PROCESS_STARTED = AtomicBoolean(false)
        private val WEBRTC_INIT_LOCK = Any()
        private var webRtcInitialized = false

        private val firstFrameRenderedCount = AtomicInteger(0)
        private val firstFrameRenderedNanos = AtomicLong(0)
        private val frameResolutionEvents = AtomicInteger(0)
        @Volatile private var lastResolutionWidth = 0
        @Volatile private var lastResolutionHeight = 0
        @Volatile private var lastResolutionRotation = 0
        private val frameListenerCallbacks = AtomicInteger(0)
        private val frameListenerNullBitmaps = AtomicInteger(0)
        @Volatile private var frameListenerFirstBitmap = ""
        @Volatile private var lastFrameListenerWidth = 0
        @Volatile private var lastFrameListenerHeight = 0
        private val frameListenerFirstNanos = AtomicLong(0)
        private val frameListenerLastNanos = AtomicLong(0)
    }
}
