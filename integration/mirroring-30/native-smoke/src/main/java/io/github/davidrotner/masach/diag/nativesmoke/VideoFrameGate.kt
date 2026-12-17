package io.github.davidrotner.masach.diag.nativesmoke

/**
 * Diagnostic source-equivalent copy of
 * trial/mirror-receiver/src/main/java/io/github/davidrotner/masach/trial/mirroring/VideoFrameGate.kt
 * (trial files are read-only here). Thread-safe frame gate shared by the
 * decoder-thread VideoSink and main-thread teardown. Authorization is checked
 * outside the render lock so a denied frame that triggers synchronous
 * main-thread teardown cannot deadlock.
 */
class VideoFrameGate {
    private val lock = Any()
    private var released: Boolean = false

    fun withPermission(
        allow: () -> Boolean,
        render: () -> Unit,
    ) {
        if (released) return
        if (!allow()) return
        synchronized(lock) {
            if (!released) render()
        }
    }

    fun release() {
        synchronized(lock) {
            released = true
        }
    }
}
