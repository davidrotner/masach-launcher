package io.github.davidrotner.masach

import io.github.davidrotner.masach.ui.HomeInputMode
import io.github.davidrotner.masach.ui.OkDownDecision
import io.github.davidrotner.masach.ui.OkLongPressState
import io.github.davidrotner.masach.ui.OkPressTarget
import io.github.davidrotner.masach.ui.OkUpDecision
import io.github.davidrotner.masach.ui.Zone
import io.github.davidrotner.masach.ui.cancelPending
import io.github.davidrotner.masach.ui.onOkDown
import io.github.davidrotner.masach.ui.onOkTimer
import io.github.davidrotner.masach.ui.onOkUp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OkLongPressRegressionTest {
    private fun home(
        zone: Zone = Zone.Dock,
        dockIndex: Int = 2,
        reordering: Boolean = false,
    ) = OkPressTarget(HomeInputMode.Home, zone, dockIndex, reordering)

    @Test
    fun shortPressActivatesOnceAndStrayKeyUpIsConsumed() {
        val target = home()
        val (down, downDecision) = OkLongPressState().onOkDown(
            now = 1_000L,
            repeatCount = 0,
            isLongPress = false,
            target = target,
        )
        assertEquals(OkDownDecision.Schedule, downDecision)
        assertTrue(down.held)

        val (up, upDecision) = down.onOkUp(1_200L, target)
        assertEquals(OkUpDecision.Activate(target), upDecision)
        assertFalse(up.held)
        val staleTimer = up.onOkTimer(down.serial, target)
        assertFalse(staleTimer.fire)
        assertFalse(staleTimer.state.held)

        val (afterStrayUp, strayDecision) = up.onOkUp(1_250L, target)
        assertEquals(OkUpDecision.Consume, strayDecision)
        assertEquals(up, afterStrayUp)
    }

    @Test
    fun longPressTimerFiresOnceAndReleaseNeverDoubleActivates() {
        val target = home()
        val (down, downDecision) = OkLongPressState().onOkDown(
            now = 1_000L,
            repeatCount = 0,
            isLongPress = false,
            target = target,
        )
        assertEquals(OkDownDecision.Schedule, downDecision)

        val fired = down.onOkTimer(down.serial, target)
        assertTrue(fired.fire)
        assertTrue(fired.state.longFired)
        assertFalse(fired.state.onOkTimer(down.serial, target).fire)

        val (released, upDecision) = fired.state.onOkUp(1_600L, target)
        assertEquals(OkUpDecision.Consume, upDecision)
        assertFalse(released.held)
        assertFalse(released.longFired)
        assertEquals(OkUpDecision.Consume, released.onOkUp(1_650L, target).second)
    }

    @Test
    fun nativeLongPressWithZeroRepeatCountFiresExactlyOnce() {
        val target = home()
        val direct = OkLongPressState().onOkDown(
            now = 500L,
            repeatCount = 0,
            isLongPress = true,
            target = target,
        )
        assertEquals(OkDownDecision.FireLongPress, direct.second)
        assertTrue(direct.first.longFired)
        val duplicate = direct.first.onOkDown(
            now = 510L,
            repeatCount = 0,
            isLongPress = true,
            target = target,
        )
        assertEquals(OkDownDecision.None, duplicate.second)
        assertTrue(duplicate.first.longFired)
        assertEquals(OkUpDecision.Consume, direct.first.onOkUp(540L, target).second)

        val (initial, initialDecision) = OkLongPressState().onOkDown(
            now = 1_000L,
            repeatCount = 0,
            isLongPress = false,
            target = target,
        )
        assertEquals(OkDownDecision.Schedule, initialDecision)
        val nativeDuringHold = initial.onOkDown(
            now = 1_100L,
            repeatCount = 0,
            isLongPress = true,
            target = target,
        )
        assertEquals(OkDownDecision.FireLongPress, nativeDuringHold.second)
        assertTrue(nativeDuringHold.first.longFired)
        assertEquals(
            OkDownDecision.None,
            nativeDuringHold.first.onOkDown(1_110L, 0, true, target).second,
        )
        assertEquals(OkUpDecision.Consume, nativeDuringHold.first.onOkUp(1_150L, target).second)
    }

    @Test
    fun nativeLongPressRepeatsNeverRestartTimerOrFireTwice() {
        val target = home()
        val (initial, _) = OkLongPressState().onOkDown(1_000L, 0, false, target)
        val nativeRepeat = initial.onOkDown(1_500L, 4, true, target)
        assertEquals(OkDownDecision.FireLongPress, nativeRepeat.second)
        assertTrue(nativeRepeat.first.longFired)
        assertEquals(
            OkDownDecision.None,
            nativeRepeat.first.onOkDown(1_600L, 5, true, target).second,
        )
        assertEquals(
            OkDownDecision.None,
            nativeRepeat.first.onOkDown(1_700L, 6, false, target).second,
        )
        assertEquals(OkUpDecision.Consume, nativeRepeat.first.onOkUp(1_720L, target).second)

        val orphanRepeat = OkLongPressState().onOkDown(2_000L, 3, true, target)
        assertEquals(OkDownDecision.None, orphanRepeat.second)
        assertFalse(orphanRepeat.first.held)
    }

    @Test
    fun otherKeyCancelsPendingLongPressAndOrphansItsRelease() {
        val target = home()
        val (down, _) = OkLongPressState().onOkDown(1_000L, 0, false, target)
        val canceled = down.cancelPending()
        assertFalse(canceled.held)
        assertFalse(canceled.longFired)

        val timerOnCanceled = canceled.onOkTimer(down.serial, target)
        assertFalse(timerOnCanceled.fire)
        assertFalse(timerOnCanceled.state.held)
        val (afterOrphanRelease, orphanDecision) = canceled.onOkUp(1_300L, target)
        assertEquals(OkUpDecision.Consume, orphanDecision)

        val (fresh, freshDecision) = afterOrphanRelease.onOkDown(2_000L, 0, false, target)
        assertEquals(OkDownDecision.Schedule, freshDecision)
        assertEquals(OkUpDecision.Activate(target), fresh.onOkUp(2_100L, target).second)
    }

    @Test
    fun modeOverlayAndTargetChangesGuardTimerCallback() {
        val target = home()
        val (down, _) = OkLongPressState().onOkDown(1_000L, 0, false, target)
        val changedTargets = listOf(
            target.copy(mode = HomeInputMode.Choosing),
            target.copy(mode = HomeInputMode.Switching),
            target.copy(mode = HomeInputMode.Overlay),
            target.copy(mode = HomeInputMode.Panel),
            target.copy(mode = HomeInputMode.RemoteTest),
            target.copy(zone = Zone.Rail),
            target.copy(dockIndex = target.dockIndex + 1),
            target.copy(reordering = true),
        )
        changedTargets.forEach { changed ->
            val result = down.onOkTimer(down.serial, changed)
            assertFalse("must not fire for $changed", result.fire)
            assertFalse("must cancel for $changed", result.state.held)
            assertEquals(
                "orphan release after $changed",
                OkUpDecision.Consume,
                result.state.onOkUp(1_600L, changed).second,
            )
        }
    }

    @Test
    fun focusLossCancelsPendingPressAndNextPressAfterRegainWorks() {
        val target = home()
        val (down, _) = OkLongPressState().onOkDown(1_000L, 0, false, target)
        val lostFocus = down.cancelPending()
        assertFalse(lostFocus.onOkTimer(down.serial, target).fire)
        assertEquals(OkUpDecision.Consume, lostFocus.onOkUp(1_400L, target).second)
        assertEquals(
            OkDownDecision.None,
            lostFocus.onOkDown(1_500L, 3, true, target).second,
        )

        val (next, nextDecision) = lostFocus.onOkDown(2_000L, 0, false, target)
        assertEquals(OkDownDecision.Schedule, nextDecision)
        val fired = next.onOkTimer(next.serial, target)
        assertTrue(fired.fire)
        assertEquals(OkUpDecision.Consume, fired.state.onOkUp(2_600L, target).second)
    }

    @Test
    fun staleTimerWithOldSerialDoesNotCancelNewPress() {
        val target = home()
        val (first, _) = OkLongPressState().onOkDown(1_000L, 0, false, target)
        val canceled = first.cancelPending()
        val (second, secondDecision) = canceled.onOkDown(1_100L, 0, false, target)
        assertEquals(OkDownDecision.Schedule, secondDecision)

        val stale = second.onOkTimer(first.serial, target)
        assertFalse(stale.fire)
        assertTrue(stale.state.held)
        assertEquals(second, stale.state)

        val fresh = stale.state.onOkTimer(second.serial, target)
        assertTrue(fresh.fire)
        assertTrue(fresh.state.longFired)
    }

    @Test
    fun reorderLongPressStartsOnceAndNextShortPressActivatesSave() {
        val dock = home(zone = Zone.Dock, dockIndex = 0, reordering = false)
        val (down, downDecision) = OkLongPressState().onOkDown(1_000L, 0, false, dock)
        assertEquals(OkDownDecision.Schedule, downDecision)
        val fired = down.onOkTimer(down.serial, dock)
        assertTrue(fired.fire)

        val reordering = dock.copy(reordering = true)
        val (afterLongRelease, longReleaseDecision) = fired.state.onOkUp(1_600L, reordering)
        assertEquals(OkUpDecision.Consume, longReleaseDecision)
        assertFalse(afterLongRelease.held)

        val (shortDown, shortDownDecision) = afterLongRelease.onOkDown(2_000L, 0, false, reordering)
        assertEquals(OkDownDecision.Schedule, shortDownDecision)
        val (afterSaveRelease, saveDecision) = shortDown.onOkUp(2_100L, reordering)
        assertEquals(OkUpDecision.Activate(reordering), saveDecision)
        assertTrue(saveDecision is OkUpDecision.Activate && saveDecision.target.reordering)
        assertFalse(afterSaveRelease.held)
        assertEquals(OkUpDecision.Consume, afterSaveRelease.onOkUp(2_150L, reordering).second)
    }

    @Test
    fun railShortPressStillActivatesWhileLongPressReleaseIsConsumed() {
        val rail = home(zone = Zone.Rail, dockIndex = 0, reordering = false)
        val (shortDown, _) = OkLongPressState().onOkDown(1_000L, 0, false, rail)
        assertEquals(OkUpDecision.Activate(rail), shortDown.onOkUp(1_200L, rail).second)

        val (longDown, _) = OkLongPressState().onOkDown(2_000L, 0, false, rail)
        val fired = longDown.onOkTimer(longDown.serial, rail)
        assertTrue(fired.fire)
        assertEquals(OkUpDecision.Consume, fired.state.onOkUp(2_600L, rail).second)
    }
}
