package io.github.davidrotner.masach.remote.screenshots

import android.app.Activity
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import android.view.PixelCopy
import android.view.WindowManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import kotlin.math.floor

/** Defense-in-depth checks for the only allowed capture source: Masach's own Home window. */
internal object AndroidHomeCaptureGuard {
    fun isProtectedWindow(activity: Activity?): Boolean {
        val current = activity ?: return true
        return try {
            (current.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
        } catch (_: RuntimeException) {
            true
        }
    }

    fun rejection(activity: Activity?): ScreenshotCaptureFailure? {
        val current = activity ?: return ScreenshotCaptureFailure.NOT_FOREGROUND
        if (current.isFinishing || current.isDestroyed) return ScreenshotCaptureFailure.NOT_FOREGROUND
        val owner = current as? LifecycleOwner ?: return ScreenshotCaptureFailure.NOT_FOREGROUND
        if (!owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            return ScreenshotCaptureFailure.NOT_FOREGROUND
        }
        if (!current.hasWindowFocus()) return ScreenshotCaptureFailure.NOT_FOREGROUND
        if (isProtectedWindow(current)) return ScreenshotCaptureFailure.PROTECTED_CONTENT
        val window = current.window
        val decor = window.decorView
        if (!decor.isShown || decor.visibility != android.view.View.VISIBLE ||
            decor.windowVisibility != android.view.View.VISIBLE
        ) {
            return ScreenshotCaptureFailure.NOT_FOREGROUND
        }
        val width = decor.width
        val height = decor.height
        if (width <= 0 || height <= 0 || width > MAX_SOURCE_DIMENSION || height > MAX_SOURCE_DIMENSION ||
            width.toLong() * height.toLong() > MAX_SOURCE_PIXELS
        ) {
            return ScreenshotCaptureFailure.CAPTURE_FAILED
        }
        return null
    }

    private const val MAX_SOURCE_DIMENSION = 8_192
    private const val MAX_SOURCE_PIXELS = 34_000_000L
}

/**
 * Captures only the Masach Activity's own rendered window via PixelCopy scoped
 * to that window surface. It never uses MediaProjection, accessibility, a
 * system screenshot service or another app/window. The screenshot approval
 * overlay is already hidden before this port is invoked; overlays/external
 * apps/protected windows are rejected by runtime context and this guard.
 */
internal class AndroidHomeCapturePort(
    private val activityProvider: () -> Activity?,
    private val executor: Executor,
    private val maxEncodeAttempts: Int = 10,
) : ScreenshotCapturePort {
    private val handler = Handler(Looper.getMainLooper())
    private val cancelledTokens = ConcurrentHashMap.newKeySet<Long>()

    fun isProtectedNow(): Boolean = AndroidHomeCaptureGuard.isProtectedWindow(activityProvider())

    override fun cancel(token: Long) {
        cancelledTokens.add(token)
    }

    override fun capture(
        attempt: ScreenshotCaptureAttempt,
        shouldKeep: () -> Boolean,
        onResult: (Long, ScreenshotCaptureOutcome) -> Unit,
    ) {
        val token = attempt.token
        val keep: () -> Boolean = { !cancelledTokens.contains(token) && shouldKeep() }
        val deliver: (Long, ScreenshotCaptureOutcome) -> Unit = { resultToken, outcome ->
            val wasCancelled = cancelledTokens.remove(token)
            val finalOutcome = if (wasCancelled) {
                if (outcome is ScreenshotCaptureOutcome.Captured) outcome.png.fill(0)
                ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND)
            } else {
                outcome
            }
            onResult(resultToken, finalOutcome)
        }
        if (!keep()) {
            deliver(token, ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND))
            return
        }
        val posted = handler.post {
            val activity = activityProvider()
            val rejection = AndroidHomeCaptureGuard.rejection(activity)
            if (rejection != null) {
                deliver(token, ScreenshotCaptureOutcome.Failed(rejection))
                return@post
            }
            if (!keep()) {
                deliver(token, ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND))
                return@post
            }
            // The approval overlay was hidden synchronously in runtime state;
            // wait for two rendered frames so the window surface contains only
            // Home content before PixelCopy reads it.
            waitForFrames(2) {
                val currentActivity = activityProvider()
                val frameRejection = AndroidHomeCaptureGuard.rejection(currentActivity)
                if (frameRejection != null) {
                    deliver(token, ScreenshotCaptureOutcome.Failed(frameRejection))
                    return@waitForFrames
                }
                if (!keep()) {
                    deliver(
                        token,
                        ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND),
                    )
                    return@waitForFrames
                }
                val window = currentActivity!!.window
                val decor = window.decorView
                val width = decor.width
                val height = decor.height
                val bitmap = try {
                    Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                } catch (_: Throwable) {
                    deliver(token, ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED))
                    return@waitForFrames
                }
                try {
                    PixelCopy.request(
                        window,
                        bitmap,
                        { result ->
                            if (result != PixelCopy.SUCCESS) {
                                clearBitmap(bitmap)
                                deliver(
                                    token,
                                    ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED),
                                )
                                return@request
                            }
                            if (!keep()) {
                                clearBitmap(bitmap)
                                deliver(
                                    token,
                                    ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND),
                                )
                                return@request
                            }
                            val activityNow = activityProvider()
                            val lateRejection = AndroidHomeCaptureGuard.rejection(activityNow)
                            if (lateRejection != null) {
                                clearBitmap(bitmap)
                                deliver(token, ScreenshotCaptureOutcome.Failed(lateRejection))
                                return@request
                            }
                            try {
                                executor.execute {
                                    encodeAndDeliver(attempt, bitmap, keep, deliver)
                                }
                            } catch (_: RuntimeException) {
                                clearBitmap(bitmap)
                                deliver(
                                    token,
                                    ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED),
                                )
                            }
                        },
                        handler,
                    )
                } catch (_: Throwable) {
                    clearBitmap(bitmap)
                    deliver(
                        token,
                        ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED),
                    )
                }
            }
        }
        if (!posted) {
            deliver(token, ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED))
        }
    }

    private fun waitForFrames(remaining: Int, block: () -> Unit) {
        if (remaining <= 0) {
            block()
            return
        }
        Choreographer.getInstance().postFrameCallback { waitForFrames(remaining - 1, block) }
    }

    private fun encodeAndDeliver(
        attempt: ScreenshotCaptureAttempt,
        source: Bitmap,
        shouldKeep: () -> Boolean,
        onResult: (Long, ScreenshotCaptureOutcome) -> Unit,
    ) {
        var current = source
        var result: ScreenshotCaptureOutcome? = null
        try {
            current = scaleToFit(current, attempt.maxWidth, attempt.maxHeight)
            if (current !== source) clearBitmap(source)
            var iterations = 0
            while (iterations < maxEncodeAttempts) {
                iterations++
                if (!shouldKeep()) {
                    result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND)
                    break
                }
                val out = ClearableByteArrayOutputStream()
                var bytes: ByteArray? = null
                try {
                    val compressed = current.compress(Bitmap.CompressFormat.PNG, 100, out)
                    if (!compressed) {
                        result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
                        break
                    }
                    bytes = out.toByteArray()
                    val meta = PngInspector.inspect(bytes, attempt.maxBytes, attempt.maxWidth, attempt.maxHeight)
                    if (meta != null) {
                        if (!shouldKeep()) {
                            bytes.fill(0)
                            result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.NOT_FOREGROUND)
                            break
                        }
                        val activity = activityProvider()
                        val late = AndroidHomeCaptureGuard.rejection(activity)
                        if (late != null) {
                            bytes.fill(0)
                            result = ScreenshotCaptureOutcome.Failed(late)
                            break
                        }
                        result = ScreenshotCaptureOutcome.Captured(bytes)
                        bytes = null
                        break
                    }
                    bytes.fill(0)
                } finally {
                    out.clearSecrets()
                }
                if (current.width <= 1 && current.height <= 1) {
                    result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
                    break
                }
                val nextWidth = maxOf(1, (current.width * 3) / 4)
                val nextHeight = maxOf(1, (current.height * 3) / 4)
                val next = scaleToFit(current, nextWidth, nextHeight)
                if (next === current) {
                    result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
                    break
                }
                clearBitmap(current)
                current = next
            }
            if (result == null) {
                result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
            }
        } catch (_: Throwable) {
            result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
        } finally {
            clearBitmap(current)
            if (result == null) {
                result = ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED)
            }
        }
        onResult(attempt.token, result)
    }

    private fun scaleToFit(source: Bitmap, maxWidth: Int, maxHeight: Int): Bitmap {
        if (source.width <= maxWidth && source.height <= maxHeight) return source
        val scale = minOf(
            maxWidth.toFloat() / source.width.toFloat(),
            maxHeight.toFloat() / source.height.toFloat(),
        )
        val width = maxOf(1, floor(source.width * scale).toInt()).coerceAtMost(maxWidth)
        val height = maxOf(1, floor(source.height * scale).toInt()).coerceAtMost(maxHeight)
        return try {
            Bitmap.createScaledBitmap(source, width, height, true)
        } catch (_: Throwable) {
            source
        }
    }

    private fun clearBitmap(bitmap: Bitmap) {
        runCatching { bitmap.eraseColor(0) }
        runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
    }

    private class ClearableByteArrayOutputStream : ByteArrayOutputStream() {
        fun clearSecrets() {
            runCatching { buf.fill(0) }
            runCatching { reset() }
        }
    }
}
