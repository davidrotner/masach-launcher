package io.github.davidrotner.masach.trial.mirroring

/**
 * Thread-safe frame gate shared by the decoder-thread VideoSink and the
 * main-thread teardown. Authorization is checked outside the render lock so a
 * denied frame that triggers synchronous main-thread teardown cannot deadlock.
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
