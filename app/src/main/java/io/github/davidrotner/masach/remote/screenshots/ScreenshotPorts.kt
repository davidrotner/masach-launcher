package io.github.davidrotner.masach.remote.screenshots

/**
 * Scoped Android Home-window capture port. Implementations must use only the
 * Masach Activity window/view (no MediaProjection, accessibility, system
 * screenshot service or external app/window) and clear all pixel/encoded
 * buffers that are not handed back to the controller.
 */
interface ScreenshotCapturePort {
    fun capture(
        attempt: ScreenshotCaptureAttempt,
        shouldKeep: () -> Boolean,
        onResult: (Long, ScreenshotCaptureOutcome) -> Unit,
    )

    fun cancel(token: Long) {}
}

/**
 * One-shot paired-mTLS upload port. It must send exactly one POST to the fixed
 * `/v1/tv/screenshots/{requestId}` path using the paired identity, with no
 * redirect/retry/cache/disk/logging/storage permission, aborting promptly when
 * [isCancelled] becomes true.
 */
interface ScreenshotUploadPort {
    fun upload(
        job: ScreenshotUploadJob,
        isCancelled: () -> Boolean,
        onResult: (Long, ScreenshotUploadOutcome) -> Unit,
    )

    fun cancel(token: Long) {}
}
