package io.github.davidrotner.masach.remote.mirroring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SECOND: Long = 1_000_000_000L

private class FakeClock(var nowNanos: Long = 0L) {
    fun advanceTo(nanos: Long) {
        nowNanos = nanos
    }

    fun advanceBy(nanos: Long) {
        nowNanos += nanos
    }
}

private class FakeMainThread(var main: Boolean = true) : MirroringMainThread {
    var runSyncCalls: Int = 0

    override fun isMainThread(): Boolean = main

    override fun runOnMainSync(action: () -> Unit) {
        runSyncCalls += 1
        val previous = main
        main = true
        try {
            action()
        } finally {
            main = previous
        }
    }
}

private class Events(private val main: FakeMainThread) {
    val names = ArrayList<String>()
    val onMain = ArrayList<Boolean>()

    fun record(name: String) {
        names += name
        onMain += main.isMainThread()
    }
}

private class FakeSurface(
    private val events: Events,
    var failure: Throwable? = null,
) : MirroringVideoSurface {
    var calls: Int = 0

    override fun maskAndClear() {
        calls += 1
        events.record("surface")
        failure?.let { throw it }
    }
}

private class FakeMedia(private val events: Events) : MirroringMediaTeardown {
    var calls: Int = 0

    override fun tearDown() {
        calls += 1
        events.record("media")
    }
}

private class Harness {
    val clock = FakeClock()
    val main = FakeMainThread()
    val events = Events(main)
    val surface = FakeSurface(events)
    val media = FakeMedia(events)
    val probes = ArrayList<MirroringReceiverBinding>()
    val controller = MirroringReceiverController(
        surface = surface,
        media = media,
        mainThread = main,
        onProbeRequired = { probes += it },
        clock = { clock.nowNanos },
    )
}

private fun binding(
    session: String = "session-a",
    owner: String = "owner-1",
    room: String = "room-1",
    tv: String = "tv-1",
) = MirroringReceiverBinding(
    sessionId = session,
    ownerId = owner,
    roomId = room,
    tvDeviceId = tv,
)

private fun decision(
    binding: MirroringReceiverBinding = binding(),
    sequence: Long = 1L,
    allowed: Boolean = true,
    state: MirroringSessionState = MirroringSessionState.ACTIVE,
    validForSeconds: Double = 5.0,
    reason: String = "active",
    party: MirroringParty = MirroringParty.TV,
    stopLocal: Boolean = false,
    autoRestart: Boolean = false,
) = MirroringReceiverDecision(
    sessionId = binding.sessionId,
    ownerId = binding.ownerId,
    roomId = binding.roomId,
    tvDeviceId = binding.tvDeviceId,
    party = party,
    state = state,
    allowed = allowed,
    sequence = sequence,
    validForSeconds = validForSeconds,
    reason = reason,
    stopLocal = stopLocal,
    autoRestart = autoRestart,
)

class MirroringReceiverTest {
    @Test
    fun freshDecisionUsesLocalMonotonicDeadlineAndClampsValidity() {
        val h = Harness()
        val b = binding()
        assertEquals(MirroringSessionStartResult.Started(1L), h.controller.startSession(b))
        assertFalse(h.controller.snapshot().mediaAllowedNow)
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        assertFalse(h.controller.snapshot().stopped)

        val result = h.controller.offerDecision(decision(b, validForSeconds = 60.0))
        assertEquals(
            MirroringDecisionResult.Accepted(
                sequence = 1L,
                deadlineMonoNanos = 5 * SECOND,
                nextProbeMonoNanos = SECOND,
            ),
            result,
        )
        assertTrue(h.controller.snapshot().mediaAllowedNow)
        assertTrue(h.controller.onMediaFrame(b.sessionId, generation = 1L))

        h.clock.advanceTo(5 * SECOND - 1L)
        assertTrue(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        assertTrue(h.events.names.isEmpty())

        h.clock.advanceTo(5 * SECOND)
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        val snapshot = h.controller.snapshot()
        assertTrue(snapshot.stopped)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, snapshot.stopReason)
        assertEquals(listOf("surface", "media"), h.events.names)
        assertEquals(listOf(true, true), h.events.onMain)

        assertTrue(b.toString().contains("redacted"))
        assertFalse(b.toString().contains(b.sessionId))
        assertTrue(decision(b).toString().contains("redacted"))
    }

    @Test
    fun rejectsForeignSessionOwnerRoomDevicePartyAndAutoRestartWithoutChangingDeadline() {
        val h = Harness()
        val b = binding()
        h.controller.startSession(b)
        assertTrue(h.controller.offerDecision(decision(b, sequence = 1L)) is MirroringDecisionResult.Accepted)
        h.clock.advanceTo(2 * SECOND)

        val cases = listOf(
            decision(b, sequence = 2L).copy(sessionId = "session-foreign") to
                MirroringRejectionCode.WRONG_SESSION,
            decision(b, sequence = 2L).copy(ownerId = "owner-foreign") to
                MirroringRejectionCode.WRONG_OWNER,
            decision(b, sequence = 2L).copy(roomId = "room-foreign") to
                MirroringRejectionCode.WRONG_ROOM,
            decision(b, sequence = 2L).copy(tvDeviceId = "tv-foreign") to
                MirroringRejectionCode.WRONG_DEVICE,
            decision(b, sequence = 2L, party = MirroringParty.IOS) to
                MirroringRejectionCode.WRONG_PARTY,
            decision(b, sequence = 2L, autoRestart = true) to
                MirroringRejectionCode.AUTO_RESTART_FORBIDDEN,
        )
        for ((case, expectedCode) in cases) {
            assertEquals(
                MirroringDecisionResult.Rejected(expectedCode),
                h.controller.offerDecision(case),
            )
        }

        val snapshot = h.controller.snapshot()
        assertFalse(snapshot.stopped)
        assertEquals(1L, snapshot.lastSequence)
        assertEquals(5 * SECOND, snapshot.authorizationDeadlineMonoNanos)
        assertTrue(snapshot.mediaAllowedNow)
        assertEquals(0, h.surface.calls)
        assertEquals(0, h.media.calls)
    }

    @Test
    fun rejectsInvalidAndReplayedSequencesWithoutExtendingDeadline() {
        val h = Harness()
        val b = binding()
        h.controller.startSession(b)
        assertTrue(h.controller.offerDecision(decision(b, sequence = 1L)) is MirroringDecisionResult.Accepted)

        h.clock.advanceTo(2 * SECOND)
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.STALE_SEQUENCE),
            h.controller.offerDecision(decision(b, sequence = 1L)),
        )
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.INVALID_SEQUENCE),
            h.controller.offerDecision(decision(b, sequence = 0L)),
        )
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.INVALID_SEQUENCE),
            h.controller.offerDecision(decision(b, sequence = -3L)),
        )
        assertEquals(5 * SECOND, h.controller.snapshot().authorizationDeadlineMonoNanos)
        assertFalse(h.controller.snapshot().stopped)

        val refreshed = h.controller.offerDecision(decision(b, sequence = 2L))
        assertEquals(
            MirroringDecisionResult.Accepted(
                sequence = 2L,
                deadlineMonoNanos = 7 * SECOND,
                nextProbeMonoNanos = 3 * SECOND,
            ),
            refreshed,
        )
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.STALE_SEQUENCE),
            h.controller.offerDecision(decision(b, sequence = 2L)),
        )
        assertFalse(h.controller.snapshot().stopped)

        h.clock.advanceTo(7 * SECOND)
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        assertTrue(h.controller.snapshot().stopped)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, h.controller.snapshot().stopReason)
    }

    @Test
    fun continuousFramesAndHubLossStopIndependentlyAtFiveSeconds() {
        val h = Harness()
        val b = binding()
        assertEquals(MirroringSessionStartResult.Started(1L), h.controller.startSession(b))
        assertTrue(h.controller.offerDecision(decision(b, sequence = 1L)) is MirroringDecisionResult.Accepted)

        for (tenths in 1..49) {
            val nanos = tenths * 100_000_000L
            h.clock.advanceTo(nanos)
            if (nanos % SECOND == 0L) {
                val tick = h.controller.tick()
                assertTrue(tick.probeRequested)
                assertFalse(tick.stopped)
            }
            assertTrue(
                "frame at $tenths tenths must remain allowed",
                h.controller.onMediaFrame(b.sessionId, generation = 1L),
            )
        }
        // Hub stays silent: probes happen every second but never renew auth.
        assertEquals(4, h.probes.size)
        assertTrue(h.probes.all { it == b })

        h.clock.advanceTo(5 * SECOND)
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        val snapshot = h.controller.snapshot()
        assertTrue(snapshot.stopped)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, snapshot.stopReason)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
        assertEquals(listOf("surface", "media"), h.events.names)

        // Repeated frames/ticks after the cutoff never retrigger media or probes.
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        val after = h.controller.tick()
        assertTrue(after.stopped)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
        assertEquals(4, h.probes.size)
    }

    @Test
    fun initialSessionWithoutDecisionTimesOutAtFiveSeconds() {
        val h = Harness()
        val b = binding()
        h.controller.startSession(b)
        assertEquals(
            MirroringTickResult(
                probeRequested = true,
                stopped = false,
                stopReason = null,
                nextWakeupMonoNanos = SECOND,
            ),
            h.controller.tick(),
        )
        h.clock.advanceTo(4 * SECOND)
        assertFalse(h.controller.onMediaFrame(b.sessionId, generation = 1L))
        assertFalse(h.controller.snapshot().stopped)
        assertEquals(0, h.surface.calls)
        assertEquals(0, h.media.calls)

        h.clock.advanceTo(5 * SECOND)
        val stopped = h.controller.tick()
        assertTrue(stopped.stopped)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, stopped.stopReason)
        assertNull(stopped.nextWakeupMonoNanos)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
    }

    @Test
    fun probesUseOneSecondCadenceAndFreshDecisionExtendsFromLocalReceipt() {
        val h = Harness()
        val b = binding()
        h.controller.startSession(b)
        assertTrue(h.controller.tick().probeRequested)

        h.clock.advanceTo(500_000_000L)
        val accepted = h.controller.offerDecision(decision(b, sequence = 1L))
        assertEquals(
            MirroringDecisionResult.Accepted(
                sequence = 1L,
                deadlineMonoNanos = 5_500_000_000L,
                nextProbeMonoNanos = 1_500_000_000L,
            ),
            accepted,
        )
        assertEquals(1_500_000_000L, h.controller.nextWakeupMonoNanos())
        assertEquals(1_000L, h.controller.nextWakeupDelayMillis())

        h.clock.advanceTo(1_000_000_000L)
        assertFalse(h.controller.tick().probeRequested)
        h.clock.advanceTo(1_500_000_000L)
        assertTrue(h.controller.tick().probeRequested)
        h.clock.advanceTo(2_500_000_000L)
        assertTrue(h.controller.tick().probeRequested)

        h.clock.advanceTo(3 * SECOND)
        assertTrue(h.controller.offerDecision(decision(b, sequence = 2L)) is MirroringDecisionResult.Accepted)
        assertEquals(8 * SECOND, h.controller.snapshot().authorizationDeadlineMonoNanos)
        h.clock.advanceTo(4 * SECOND)
        val tick = h.controller.tick()
        assertTrue(tick.probeRequested)
        assertEquals(4, h.probes.size)
    }

    @Test
    fun deniedDecisionStopsLatchesAndRequiresBrandNewSession() {
        val h = Harness()
        val b = binding()
        h.controller.startSession(b)
        val denied = decision(b, sequence = 1L, allowed = false, reason = "permission_revoked")
        assertEquals(
            MirroringDecisionResult.Stopped(MirroringStopReason.PERMISSION_REVOKED),
            h.controller.offerDecision(denied),
        )
        val snapshot = h.controller.snapshot()
        assertTrue(snapshot.stopped)
        assertEquals(MirroringStopReason.PERMISSION_REVOKED, snapshot.stopReason)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)

        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.ALREADY_STOPPED),
            h.controller.offerDecision(decision(b, sequence = 2L)),
        )
        assertEquals(
            MirroringSessionStartResult.Rejected(MirroringRejectionCode.SESSION_RETIRED),
            h.controller.startSession(b),
        )

        val newBinding = binding(session = "session-b")
        assertEquals(MirroringSessionStartResult.Started(2L), h.controller.startSession(newBinding))
        assertFalse(h.controller.snapshot().mediaAllowedNow)
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_SESSION),
            h.controller.offerDecision(decision(b, sequence = 2L)),
        )
        assertTrue(
            h.controller.offerDecision(decision(newBinding, sequence = 1L)) is
                MirroringDecisionResult.Accepted
        )
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
    }

    @Test
    fun localStopLockRevokeDisconnectAndLifecycleLatchesFirstReason() {
        val cases = listOf<Pair<(MirroringReceiverController) -> MirroringStopResult, MirroringStopReason>>(
            { c: MirroringReceiverController -> c.stopLocal() } to MirroringStopReason.STOPPED_BY_TV,
            { c: MirroringReceiverController -> c.onDeviceLocked() } to MirroringStopReason.DEVICE_LOCKED,
            { c: MirroringReceiverController -> c.onPermissionRevoked() } to
                MirroringStopReason.PERMISSION_REVOKED,
            { c: MirroringReceiverController -> c.onAuthorizationRevoked() } to
                MirroringStopReason.AUTHORIZATION_REVOKED,
            { c: MirroringReceiverController -> c.onDisconnected() } to
                MirroringStopReason.TV_DISCONNECTED,
            { c: MirroringReceiverController -> c.onMediaDisconnected() } to
                MirroringStopReason.MEDIA_DISCONNECTED,
            { c: MirroringReceiverController -> c.onLifecycleStop() } to
                MirroringStopReason.LIFECYCLE_STOPPED,
        )
        for ((stop, expectedReason) in cases) {
            val h = Harness()
            val b = binding()
            h.controller.startSession(b)
            assertTrue(h.controller.offerDecision(decision(b)) is MirroringDecisionResult.Accepted)
            assertEquals(
                MirroringStopResult(true, expectedReason, true),
                stop(h.controller),
            )
            assertEquals(expectedReason, h.controller.snapshot().stopReason)
            assertEquals(listOf("surface", "media"), h.events.names)

            assertEquals(
                MirroringStopResult(true, expectedReason, false),
                h.controller.stopLocal(),
            )
            assertEquals(1, h.surface.calls)
            assertEquals(1, h.media.calls)
            assertEquals(
                MirroringDecisionResult.Rejected(MirroringRejectionCode.ALREADY_STOPPED),
                h.controller.offerDecision(decision(b, sequence = 2L)),
            )
        }

        val idle = Harness()
        assertEquals(
            MirroringStopResult(false, null, false),
            idle.controller.stopLocal(),
        )
        assertEquals(0, idle.surface.calls)
        assertEquals(0, idle.media.calls)
    }

    @Test
    fun staleSessionCallbacksAndFramesDoNotAffectNewSession() {
        val h = Harness()
        val sessionA = binding(session = "session-a")
        h.controller.startSession(sessionA)
        assertTrue(h.controller.offerDecision(decision(sessionA)) is MirroringDecisionResult.Accepted)
        h.clock.advanceTo(SECOND)
        assertTrue(h.controller.stopLocal().teardownRan)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)

        val sessionB = binding(session = "session-b")
        assertEquals(MirroringSessionStartResult.Started(2L), h.controller.startSession(sessionB))
        assertTrue(h.controller.offerDecision(decision(sessionB)) is MirroringDecisionResult.Accepted)
        val bDeadline = 6 * SECOND
        assertEquals(bDeadline, h.controller.snapshot().authorizationDeadlineMonoNanos)

        h.clock.advanceTo(2 * SECOND)
        assertEquals(
            MirroringDecisionResult.Rejected(MirroringRejectionCode.WRONG_SESSION),
            h.controller.offerDecision(decision(sessionA, sequence = 2L)),
        )
        assertFalse(h.controller.onMediaFrame(sessionA.sessionId, generation = 1L))
        assertFalse(h.controller.onMediaFrame(sessionB.sessionId, generation = 1L))
        assertFalse(h.controller.snapshot().stopped)
        assertEquals(bDeadline, h.controller.snapshot().authorizationDeadlineMonoNanos)
        assertEquals(1L, h.controller.snapshot().lastSequence)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
        assertTrue(h.controller.onMediaFrame(sessionB.sessionId, generation = 2L))

        h.clock.advanceTo(bDeadline)
        assertFalse(h.controller.onMediaFrame(sessionB.sessionId, generation = 2L))
        assertTrue(h.controller.snapshot().stopped)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, h.controller.snapshot().stopReason)
        assertEquals(2, h.surface.calls)
        assertEquals(2, h.media.calls)
        assertEquals(
            MirroringSessionStartResult.Rejected(MirroringRejectionCode.SESSION_RETIRED),
            h.controller.startSession(sessionA),
        )
    }

    @Test
    fun invalidValidityFailsClosed() {
        val invalid = listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY, 1.0e-12)
        for (validity in invalid) {
            val h = Harness()
            val b = binding()
            h.controller.startSession(b)
            assertEquals(
                MirroringDecisionResult.Stopped(MirroringStopReason.INVALID_VALIDITY),
                h.controller.offerDecision(decision(b, validForSeconds = validity)),
            )
            assertTrue(h.controller.snapshot().stopped)
            assertEquals(1, h.surface.calls)
            assertEquals(1, h.media.calls)
        }
    }

    @Test
    fun teardownIsSynchronousOnMainEvenOffMainAndMediaRunsIfMaskThrows() {
        val h = Harness()
        val b = binding()
        h.main.main = false
        h.controller.startSession(b)
        assertTrue(h.controller.offerDecision(decision(b)) is MirroringDecisionResult.Accepted)
        h.surface.failure = IllegalStateException("synthetic surface failure")
        val beforeSyncCalls = h.main.runSyncCalls

        val result = h.controller.stopLocal()

        assertTrue(h.main.runSyncCalls > beforeSyncCalls)
        assertEquals(MirroringStopResult(true, MirroringStopReason.STOPPED_BY_TV, true), result)
        assertEquals(1, h.surface.calls)
        assertEquals(1, h.media.calls)
        assertEquals(listOf(true, true), h.events.onMain)
        assertEquals(listOf("surface", "media"), h.events.names)
        assertTrue(h.controller.snapshot().stopped)
    }
}
