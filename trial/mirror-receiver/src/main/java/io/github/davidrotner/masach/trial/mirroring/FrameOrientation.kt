package io.github.davidrotner.masach.trial.mirroring

/** Main-thread, one session. A native orientation change supersedes manual correction. */
internal class FrameOrientation {
    private var correction = 0
    private var sourceRotation: Int? = null
    private var portrait: Boolean? = null

    fun turn(clockwise: Boolean) {
        correction = (correction + if (clockwise) 90 else 270) % 360
    }

    fun resolve(width: Int, height: Int, rotation: Int): Int {
        val vertical = height > width
        if (sourceRotation != null && (sourceRotation != rotation || portrait != vertical)) {
            correction = 0
        }
        sourceRotation = rotation
        portrait = vertical
        return (rotation + correction) % 360
    }
}
