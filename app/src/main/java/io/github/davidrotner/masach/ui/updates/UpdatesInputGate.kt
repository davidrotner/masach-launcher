package io.github.davidrotner.masach.ui.updates

/**
 * Pure input gate for the Updates screen.
 *
 * Keys are ignored until the screen has actually received focus and completed
 * a frame (so the OK press that opened the overlay cannot leak into the new
 * screen), repeats/long-press echoes are ignored, and an OK press must be
 * released before another OK action can fire (preventing a held/stale OK from
 * opening and immediately confirming the local install dialog). Suspend clears
 * readiness again while the Activity/lifecycle is in background.
 */
internal class UpdatesInputGate {
    private var ready = false
    private var okHeld = false

    val isReady: Boolean
        get() = ready

    fun markReady() {
        ready = true
        okHeld = false
    }

    fun suspend() {
        ready = false
        okHeld = false
    }

    /** Returns the accepted fresh key press, or null for stale/repeat/long events. */
    fun onKeyDown(
        key: UpdatesKey?,
        repeatCount: Int,
        isLongPress: Boolean,
    ): UpdatesKey? {
        if (!ready || key == null || repeatCount != 0 || isLongPress) return null
        if (key == UpdatesKey.Ok) {
            if (okHeld) return null
            okHeld = true
        }
        return key
    }

    fun onKeyUp(key: UpdatesKey?) {
        if (key == UpdatesKey.Ok) okHeld = false
    }
}
