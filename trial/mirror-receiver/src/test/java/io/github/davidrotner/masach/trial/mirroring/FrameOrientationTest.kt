package io.github.davidrotner.masach.trial.mirroring

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameOrientationTest {
    @Test fun sidewaysPortraitAndReturn() {
        val state = FrameOrientation()
        assertEquals(0, state.resolve(1180, 2556, 0))
        state.turn(true)
        assertEquals(90, state.resolve(1180, 2556, 0))
        assertEquals(90, state.resolve(590, 1278, 0))
        state.turn(false)
        assertEquals(0, state.resolve(1180, 2556, 0))
    }

    @Test fun nativeRotationSupersedesCorrection() {
        val state = FrameOrientation()
        state.turn(false)
        assertEquals(270, state.resolve(1180, 2556, 0))
        assertEquals(90, state.resolve(1180, 2556, 90))
        state.turn(true)
        assertEquals(180, state.resolve(1180, 2556, 90))
        assertEquals(90, state.resolve(2556, 1180, 90))
    }

    @Test fun wrapAndFreshSession() {
        val state = FrameOrientation()
        repeat(4) { state.turn(false) }
        assertEquals(0, state.resolve(1180, 2556, 0))
        state.turn(true)
        assertEquals(0, FrameOrientation().resolve(1180, 2556, 0))
    }
}
