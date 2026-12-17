package io.github.davidrotner.masach.remote.mirroring

import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import android.view.View
import java.util.concurrent.CountDownLatch

/** Android main-looper implementation of [MirroringMainThread]. */
class AndroidMirroringMainThread(
    private val handler: Handler = Handler(Looper.getMainLooper()),
) : MirroringMainThread {
    override fun isMainThread(): Boolean = Looper.myLooper() == Looper.getMainLooper()

    override fun runOnMainSync(action: () -> Unit) {
        if (isMainThread()) {
            action()
            return
        }
        val latch = CountDownLatch(1)
        var failure: Throwable? = null
        val posted = handler.post {
            try {
                action()
            } catch (error: Throwable) {
                failure = error
            } finally {
                latch.countDown()
            }
        }
        if (!posted) throw IllegalStateException("main looper unavailable")
        var interrupted = false
        while (true) {
            try {
                latch.await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        failure?.let { throw it }
    }
}

/**
 * Concrete video surface safety adapter. It must run on the main thread,
 * synchronously hides the SurfaceView and paints/clears its buffer best effort
 * so the last decoded frame cannot remain visible after a stop or cutoff.
 */
class AndroidMirroringSurface(
    private val surfaceView: SurfaceView,
) : MirroringVideoSurface {
    override fun maskAndClear() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw IllegalStateException("main thread required for surface mask")
        }
        surfaceView.visibility = View.INVISIBLE
        surfaceView.setBackgroundColor(Color.BLACK)
        clearBufferBestEffort()
    }

    private fun clearBufferBestEffort() {
        val holder = surfaceView.holder ?: return
        val surface = holder.surface ?: return
        if (!surface.isValid) return
        var canvas: Canvas? = null
        try {
            canvas = holder.lockCanvas(null)
            canvas?.drawColor(Color.BLACK)
        } catch (_: Throwable) {
            // Hiding the view is already the primary mask; a busy/absent surface
            // buffer must not skip media teardown.
        } finally {
            val locked = canvas
            if (locked != null) {
                try {
                    holder.unlockCanvasAndPost(locked)
                } catch (_: Throwable) {
                }
            }
        }
    }
}

/**
 * Concrete Android receiver safety adapter for a future mirroring trial.
 *
 * It owns no capture, decoder, network endpoint or permissions. The future
 * direct-media integration supplies [MirroringMediaTeardown] and the
 * authenticated endpoint supplies decisions and `onProbeRequired` polls. All
 * stop paths synchronously mask/clear [surfaceView] and tear down media on the
 * main thread before returning; stale scheduled ticks are ignored by generation
 * and stale frames/decisions by session generation.
 */
class AndroidMirroringReceiver(
    surfaceView: SurfaceView,
    media: MirroringMediaTeardown,
    onProbeRequired: (MirroringReceiverBinding) -> Unit,
    clock: () -> Long = { System.nanoTime() },
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainThread = AndroidMirroringMainThread(mainHandler)
    private val controller = MirroringReceiverController(
        surface = AndroidMirroringSurface(surfaceView),
        media = media,
        mainThread = mainThread,
        onProbeRequired = onProbeRequired,
        clock = clock,
    )
    private var scheduled: Runnable? = null

    fun startSession(binding: MirroringReceiverBinding): MirroringSessionStartResult = onMain {
        val result = controller.startSession(binding)
        scheduleNextOnMain()
        result
    }

    fun offerDecision(decision: MirroringReceiverDecision): MirroringDecisionResult = onMain {
        val result = controller.offerDecision(decision)
        scheduleNextOnMain()
        result
    }

    /**
     * Registers one outgoing probe before a future authenticated endpoint sends
     * it, so a delayed reply is capped at five seconds from probe send time.
     */
    fun prepareProbe(probeId: String): MirroringProbeRequestResult = onMain {
        controller.prepareProbe(probeId)
    }

    fun onMediaFrame(sessionId: String, generation: Long? = null): Boolean = onMain {
        val allowed = controller.onMediaFrame(sessionId, generation)
        if (controller.snapshot().stopped) scheduleNextOnMain()
        allowed
    }

    fun stopLocal(): MirroringStopResult = stop { controller.stopLocal() }

    fun onDeviceLocked(): MirroringStopResult = stop { controller.onDeviceLocked() }

    fun onPermissionRevoked(): MirroringStopResult = stop { controller.onPermissionRevoked() }

    fun onAuthorizationRevoked(): MirroringStopResult = stop { controller.onAuthorizationRevoked() }

    fun onDisconnected(): MirroringStopResult = stop { controller.onDisconnected() }

    fun onMediaDisconnected(): MirroringStopResult = stop { controller.onMediaDisconnected() }

    fun onLifecycleStop(): MirroringStopResult = stop { controller.onLifecycleStop() }

    fun snapshot(): MirroringReceiverSnapshot = controller.snapshot()

    fun tick(): MirroringTickResult = onMain {
        val result = controller.tick()
        scheduleNextOnMain()
        result
    }

    private fun stop(block: () -> MirroringStopResult): MirroringStopResult = onMain {
        val result = block()
        scheduleNextOnMain()
        result
    }

    private fun scheduleNextOnMain() {
        scheduled?.let { mainHandler.removeCallbacks(it) }
        scheduled = null
        val delayMillis = controller.nextWakeupDelayMillis() ?: return
        val generation = controller.currentGeneration
        val task = Runnable {
            if (controller.currentGeneration != generation) return@Runnable
            tick()
        }
        scheduled = task
        mainHandler.postDelayed(task, delayMillis.coerceAtLeast(0L))
    }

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
