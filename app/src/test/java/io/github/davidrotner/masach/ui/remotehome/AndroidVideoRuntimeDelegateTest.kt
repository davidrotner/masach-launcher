package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.video.FakeVideoPlaybackEngine
import io.github.davidrotner.masach.remote.transfers.video.RecordingVideoApprovalTransport
import io.github.davidrotner.masach.remote.transfers.video.V_APPROVAL
import io.github.davidrotner.masach.remote.transfers.video.V_CONNECTION
import io.github.davidrotner.masach.remote.transfers.video.V_INSTANCE
import io.github.davidrotner.masach.remote.transfers.video.V_T0
import io.github.davidrotner.masach.remote.transfers.video.VideoPlaybackEngine
import io.github.davidrotner.masach.remote.transfers.video.VideoPlaybackListener
import io.github.davidrotner.masach.remote.transfers.video.VideoPlaybackPlan
import io.github.davidrotner.masach.remote.transfers.video.VideoRemoteKey
import io.github.davidrotner.masach.remote.transfers.video.VideoTestClock
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferFailureCode
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverController
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverPhase
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerSession
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferStopReason
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferWire
import io.github.davidrotner.masach.remote.transfers.video.approvalDecisionFor
import io.github.davidrotner.masach.remote.transfers.video.safeVideoPlaybackErrorCode
import io.github.davidrotner.masach.remote.transfers.video.syntheticVideoBytes
import io.github.davidrotner.masach.remote.transfers.video.validTracks
import io.github.davidrotner.masach.remote.transfers.video.videoApprovalFrame
import io.github.davidrotner.masach.remote.transfers.video.videoBinding
import io.github.davidrotner.masach.remote.transfers.video.videoReadyFrame
import io.github.davidrotner.masach.remote.transfers.video.videoReceipt
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidVideoRuntimeDelegateTest {
    private class QueueExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        var executed: Int = 0
            private set

        override fun execute(command: Runnable) {
            tasks.addLast(command)
        }

        fun drain() {
            while (tasks.isNotEmpty()) {
                executed++
                tasks.removeFirst().run()
            }
        }
    }

    private class RecordingHooks(var canAccept: Boolean = true) : VideoRuntimeHooks {
        val events = ArrayList<String>()
        val openings = ArrayList<String>()
        val firstFrames = ArrayList<Pair<String, Instant>>()
        val failures = ArrayList<String>()
        var ended = 0
        var stopped = 0
        var opened = 0
        val closedOutcomes = ArrayList<String>()

        override fun onPrivateContentVisible() {
            events += "private"
        }

        override fun canAcceptVideo(): Boolean = canAccept

        override fun openGuestModal() {
            opened++
            events += "guest_open"
        }

        override fun closeGuestModal(outcome: String) {
            closedOutcomes += outcome
            events += "guest_close:$outcome"
        }

        override fun reportOpening(transferId: String) {
            openings += transferId
            events += "opening:$transferId"
        }

        override fun reportFirstFrame(transferId: String, at: Instant) {
            firstFrames += transferId to at
            events += "first_frame:$transferId"
        }

        override fun reportEnded() {
            ended++
            events += "ended"
        }

        override fun reportStopped() {
            stopped++
            events += "stopped"
        }

        override fun reportFailed(errorCode: String) {
            failures += errorCode
            events += "failed:$errorCode"
        }
    }

    private class Harness(canAccept: Boolean = true) {
        val clock = VideoTestClock(V_T0)
        val binding = videoBinding()
        val serial = QueueExecutor()
        val worker = QueueExecutor()
        var inMain = false
        var mainRuns = 0
        val main = object : VideoMainThreadRunner {
            override fun <T> run(block: () -> T): T {
                mainRuns++
                inMain = true
                try {
                    return block()
                } finally {
                    inMain = false
                }
            }
        }
        val fakeEngine = FakeVideoPlaybackEngine()
        val openedOnMain = ArrayList<Boolean>()
        val engine = object : VideoPlaybackEngine {
            override fun setListener(listener: VideoPlaybackListener?) {
                fakeEngine.setListener(listener)
            }

            override fun open(plan: VideoPlaybackPlan, playWhenReady: Boolean) {
                openedOnMain += inMain
                fakeEngine.open(plan, playWhenReady)
            }

            override fun play() {
                fakeEngine.play()
            }

            override fun pause() {
                fakeEngine.pause()
            }

            override fun stop() {
                fakeEngine.stop()
            }

            override fun seekTo(positionMs: Long) {
                fakeEngine.seekTo(positionMs)
            }

            override fun currentPositionMs(): Long = fakeEngine.currentPositionMs()

            override fun durationMs(): Long = fakeEngine.durationMs()
        }
        val bridge = VideoRuntimePlaybackBridge(serial)
        val controller = VideoTransferReceiverController(binding, engine, clock, bridge.callbacks)
        var approvalOnMain: Boolean? = null
        val approvalTransport = RecordingVideoApprovalTransport { request ->
            approvalOnMain = inMain
            approvalDecisionFor(request)
        }
        val session = VideoTransferServerSession(binding, controller, approvalTransport, clock)
        val hooks = RecordingHooks(canAccept)
        var releaseCalls = 0
        val delegate = AndroidVideoRuntimeDelegate(
            binding = binding,
            controller = controller,
            session = session,
            bridge = bridge,
            serialExecutor = serial,
            workerExecutor = worker,
            mainThread = main,
            clock = clock,
            hooks = hooks,
            releaseReceiver = { releaseCalls++ },
        )

        fun attach() = delegate.onConnectionAttached(V_CONNECTION, V_INSTANCE)
        fun send(frame: String) {
            delegate.onVideoTransferEvent(VideoTransferWire.parseServerEvent(frame))
        }
        fun drainSerial() = serial.drain()
        fun drainWorker() = worker.drain()

        fun openOwner() {
            attach()
            send(videoReadyFrame())
            assertEquals(VideoTransferReceiverPhase.OPENING, controller.state.value.phase)
            fakeEngine.emitTracks(validTracks())
            fakeEngine.emitFirstFrame()
            drainSerial()
        }
    }

    private class FakeLinkPlayer : PlayerControlPort {
        var calls = 0
        var result: StopPlaybackResult = StopPlaybackResult.Stopped
        override fun stopPlayback(): StopPlaybackResult {
            calls++
            return result
        }
    }

    @Test
    fun ownerReadyInvalidatesBeforeOpeningThenReportsTruthfulFirstFrameAndStop() {
        val h = Harness()
        h.attach()
        h.send(videoReadyFrame())
        val privateIndex = h.hooks.events.indexOf("private")
        val openingIndex = h.hooks.events.indexOfFirst { it.startsWith("opening:") }
        assertTrue(privateIndex >= 0 && openingIndex > privateIndex)
        assertEquals(listOf("transfer_video_00000001"), h.hooks.openings)
        assertEquals(1, h.fakeEngine.opened.size)
        assertEquals(listOf(true), h.openedOnMain)
        assertTrue(h.fakeEngine.opened.single().second)
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertTrue(h.hooks.firstFrames.isEmpty())
        assertTrue(h.hooks.ended == 0 && h.hooks.stopped == 0)

        h.fakeEngine.emitTracks(validTracks())
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        h.fakeEngine.emitFirstFrame()
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.playing)
        assertEquals(
            listOf("transfer_video_00000001" to V_T0),
            h.hooks.firstFrames,
        )

        h.fakeEngine.emitEnded()
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.ENDED, h.controller.state.value.phase)
        assertEquals(1, h.hooks.ended)
        assertFalse(h.controller.state.value.playing)

        h.delegate.onPhysicalStop()
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
        assertTrue(h.hooks.stopped >= 1)
        assertTrue(h.fakeEngine.stopCount >= 1)
    }

    @Test
    fun otherPrivateOverlayFailsClosedBeforeOfferGuestOrDisplay() {
        val h = Harness(canAccept = false)
        h.attach()
        h.send(videoReadyFrame())
        assertTrue(h.controller.state.value.phase == VideoTransferReceiverPhase.IDLE)
        assertTrue(h.fakeEngine.opened.isEmpty())
        assertTrue(h.hooks.openings.isEmpty())
        assertTrue(h.hooks.events.all { it == "private" })

        h.send(videoApprovalFrame())
        assertNull(h.session.guestApproval.value)
        assertTrue(h.hooks.opened == 0)
        assertEquals(VideoTransferReceiverPhase.IDLE, h.controller.state.value.phase)
    }

    @Test
    fun guestApprovalRequiredIsPhysicalOnlyWorkerDecisionAndRejectedDigestFailsClosed() {
        val h = Harness()
        h.attach()
        h.send(videoApprovalFrame())
        assertEquals(V_APPROVAL, h.session.guestApproval.value?.requestId)
        assertEquals(1, h.hooks.opened)
        val privateIndex = h.hooks.events.indexOf("private")
        val guestIndex = h.hooks.events.indexOf("guest_open")
        assertTrue(privateIndex >= 0 && guestIndex > privateIndex)
        assertTrue(h.fakeEngine.opened.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())

        h.delegate.onPhysicalGuestEvent(PhysicalRemoteEvent.BACK)
        assertTrue(h.approvalTransport.requests.isEmpty())
        h.drainWorker()
        assertEquals(1, h.approvalTransport.requests.size)
        assertEquals(TransferApprovalDecision.REJECT, h.approvalTransport.requests.single().decision)
        assertEquals(false, h.approvalOnMain)
        assertFalse(h.approvalTransport.requests.single().cancelSignal.isCancelled)
        h.drainSerial()
        assertNull(h.session.guestApproval.value)
        assertTrue(h.hooks.closedOutcomes.contains("rejected"))

        // Matching ready after rejection fails closed and never opens playback.
        h.send(videoReadyFrame(videoReceipt(bytes = syntheticVideoBytes()), role = "guest_share"))
        assertEquals(VideoTransferReceiverPhase.IDLE, h.controller.state.value.phase)
        assertTrue(h.fakeEngine.opened.isEmpty())
    }

    @Test
    fun guestApprovalRequiredApproveThenMatchingReadyPlaysAfterFirstFrame() {
        val h = Harness()
        h.attach()
        h.send(videoApprovalFrame())
        h.delegate.onPhysicalGuestEvent(PhysicalRemoteEvent.OK)
        h.drainWorker()
        val request = h.approvalTransport.requests.single()
        assertEquals(TransferApprovalDecision.APPROVE, request.decision)
        assertEquals(false, h.approvalOnMain)
        h.drainSerial()
        assertNull(h.session.guestApproval.value)
        assertTrue(h.hooks.closedOutcomes.contains("approved"))
        assertTrue(h.fakeEngine.opened.isEmpty())

        h.send(videoReadyFrame(videoReceipt(bytes = syntheticVideoBytes()), role = "guest_share"))
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        assertEquals(1, h.fakeEngine.opened.size)
        assertTrue(h.openedOnMain.single())
        assertTrue(h.hooks.firstFrames.isEmpty())
        h.fakeEngine.emitTracks(validTracks())
        h.fakeEngine.emitFirstFrame()
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        assertEquals(1, h.hooks.firstFrames.size)
    }

    @Test
    fun unknownGuestReadyRequiresPhysicalLocalApproveOrBackBeforePlayback() {
        val h = Harness()
        h.attach()
        val bytes = syntheticVideoBytes()
        h.send(videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share"))
        assertEquals(VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.needsGuestApproval)
        assertEquals(1, h.hooks.opened)
        assertTrue(h.fakeEngine.opened.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())

        h.delegate.onPhysicalGuestEvent(PhysicalRemoteEvent.OK)
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        assertEquals(1, h.fakeEngine.opened.size)
        assertTrue(h.openedOnMain.single())
        assertTrue(h.hooks.closedOutcomes.contains("approved"))
        assertEquals(1, h.hooks.openings.size)
        assertTrue(h.hooks.firstFrames.isEmpty())

        val back = Harness()
        back.attach()
        back.send(videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share"))
        back.delegate.onPhysicalGuestEvent(PhysicalRemoteEvent.BACK)
        back.drainSerial()
        assertEquals(VideoTransferReceiverPhase.STOPPED, back.controller.state.value.phase)
        assertTrue(back.fakeEngine.opened.isEmpty())
        assertTrue(back.hooks.closedOutcomes.contains("guest_rejected"))
        assertTrue(back.hooks.stopped >= 1)
    }

    @Test
    fun noSimultaneousSecondVideoAndAllStopHooksCleanUp() {
        val h = Harness()
        h.openOwner()
        h.send(videoReadyFrame(videoReceipt(transferId = "transfer_video_00000002")))
        assertEquals(1, h.fakeEngine.opened.size)
        assertTrue(h.delegate.isActiveOrGuestPrompt())
        h.delegate.onPhysicalStop()
        h.drainSerial()
        assertFalse(h.delegate.isActiveOrGuestPrompt())

        for ((expectedReason, stopHook) in listOf(
            VideoTransferStopReason.CONNECTION_LOST to { d: AndroidVideoRuntimeDelegate -> d.onConnectionLost() },
            VideoTransferStopReason.PAIRING_REVOKED to { d: AndroidVideoRuntimeDelegate -> d.onPairingRevoked() },
            VideoTransferStopReason.AUTHORIZATION_REVOKED to { d: AndroidVideoRuntimeDelegate -> d.onAuthorizationRevoked() },
            VideoTransferStopReason.LIFECYCLE_STOP to { d: AndroidVideoRuntimeDelegate -> d.onLifecycleStop() },
        )) {
            val run = Harness()
            run.openOwner()
            val stopsBefore = run.fakeEngine.stopCount
            stopHook(run.delegate)
            run.drainSerial()
            assertEquals(VideoTransferReceiverPhase.STOPPED, run.controller.state.value.phase)
            assertEquals(expectedReason, run.controller.state.value.stopReason)
            assertTrue(run.fakeEngine.stopCount > stopsBefore)
            assertTrue(run.hooks.stopped >= 1)
            assertFalse(run.delegate.isActiveOrGuestPrompt())
        }
    }

    @Test
    fun lifecycleStopAlsoClearsGuestPromptLatch() {
        val h = Harness()
        h.attach()
        h.send(videoApprovalFrame())
        assertNotNull(h.session.guestApproval.value)
        assertEquals(1, h.hooks.opened)
        h.delegate.onConnectionLost()
        h.drainSerial()
        assertNull(h.session.guestApproval.value)
        assertTrue(h.hooks.closedOutcomes.contains("connection_lost"))
        assertTrue(h.hooks.stopped >= 1)
    }

    @Test
    fun tickExpiresPromptAndActivePlaybackOnMain() {
        val active = Harness()
        active.openOwner()
        active.clock.now = V_T0.plusSeconds(900)
        val mainBefore = active.mainRuns
        active.delegate.tick()
        active.drainSerial()
        assertEquals(VideoTransferReceiverPhase.STOPPED, active.controller.state.value.phase)
        assertEquals(VideoTransferStopReason.EXPIRED, active.controller.state.value.stopReason)
        assertTrue(active.mainRuns > mainBefore)
        assertTrue(active.hooks.stopped >= 1)

        val prompt = Harness()
        prompt.attach()
        prompt.send(videoApprovalFrame())
        assertNotNull(prompt.session.guestApproval.value)
        prompt.clock.now = V_T0.plusSeconds(30)
        prompt.delegate.tick()
        assertNull(prompt.session.guestApproval.value)
        assertTrue(prompt.hooks.closedOutcomes.contains("expired"))
    }

    @Test
    fun physicalPlayPauseSeekAndBackRouteOnlyThroughController() {
        val h = Harness()
        h.openOwner()
        h.fakeEngine.emitDuration(30_000)
        val runsBefore = h.mainRuns
        h.delegate.onPhysicalRemoteKey(VideoRemoteKey.PLAY_PAUSE)
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        h.delegate.onPhysicalRemoteKey(VideoRemoteKey.PLAY_PAUSE)
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        h.delegate.onPhysicalRemoteKey(VideoRemoteKey.SEEK_FORWARD)
        assertTrue(h.fakeEngine.seeks.isNotEmpty())
        val forward = h.fakeEngine.seeks.last()
        h.delegate.onPhysicalRemoteKey(VideoRemoteKey.SEEK_BACK)
        assertTrue(h.fakeEngine.seeks.last() < forward)
        assertTrue(h.mainRuns >= runsBefore + 4)
        h.delegate.onPhysicalStop()
        h.drainSerial()
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
    }

    @Test
    fun remoteStopPlaybackIsTruthfulForVideoPromptAndLinkFallbackAndFailsClosed() {
        val idle = Harness()
        val link = FakeLinkPlayer()
        val idlePort = VideoAwarePlayerControlPort(link) { idle.delegate.stopForRemoteCommand() }
        assertTrue(idlePort.stopPlayback() is StopPlaybackResult.Stopped)
        assertEquals(1, link.calls)

        val active = Harness()
        active.openOwner()
        val link2 = FakeLinkPlayer()
        val activePort = VideoAwarePlayerControlPort(link2) { active.delegate.stopForRemoteCommand() }
        assertTrue(activePort.stopPlayback() is StopPlaybackResult.Stopped)
        active.drainSerial()
        assertEquals(VideoTransferReceiverPhase.STOPPED, active.controller.state.value.phase)
        assertEquals(VideoTransferStopReason.PHYSICAL_STOP, active.controller.state.value.stopReason)
        assertEquals(0, link2.calls)

        val prompt = Harness()
        prompt.attach()
        prompt.send(videoApprovalFrame())
        val link3 = FakeLinkPlayer()
        val promptPort = VideoAwarePlayerControlPort(link3) { prompt.delegate.stopForRemoteCommand() }
        assertTrue(promptPort.stopPlayback() is StopPlaybackResult.Stopped)
        assertNull(prompt.session.guestApproval.value)
        assertTrue(prompt.hooks.closedOutcomes.contains("stopped"))
        assertTrue(prompt.hooks.stopped >= 1)
        assertEquals(0, link3.calls)

        val failed = Harness()
        failed.attach()
        failed.send(videoReadyFrame())
        failed.fakeEngine.emitError(VideoTransferFailureCode.UNSUPPORTED_CODEC)
        failed.drainSerial()
        assertEquals(VideoTransferReceiverPhase.FAILED, failed.controller.state.value.phase)
        assertFalse(failed.controller.state.value.active)
        val link4 = FakeLinkPlayer().apply { result = StopPlaybackResult.NotControllable }
        val failedPort = VideoAwarePlayerControlPort(link4) { failed.delegate.stopForRemoteCommand() }
        assertTrue(failedPort.stopPlayback() is StopPlaybackResult.NotControllable)
        assertEquals(1, link4.calls)
        assertEquals(
            listOf(safeVideoPlaybackErrorCode(VideoTransferFailureCode.UNSUPPORTED_CODEC)),
            failed.hooks.failures,
        )
    }

    @Test
    fun releaseStopsActivePlaybackReleasesReceiverOnceAndIgnoresLaterEvents() {
        val h = Harness()
        h.openOwner()
        h.delegate.release()
        h.drainSerial()
        assertEquals(1, h.releaseCalls)
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
        assertTrue(h.hooks.stopped >= 1)
        h.send(videoReadyFrame(videoReceipt(transferId = "transfer_video_00000002")))
        assertEquals(1, h.fakeEngine.opened.size)
        h.delegate.release()
        assertEquals(1, h.releaseCalls)
        assertFalse(h.delegate.isActiveOrGuestPrompt())
        val failedAfterClose = Harness()
        failedAfterClose.attach()
        failedAfterClose.delegate.release()
        assertTrue(failedAfterClose.fakeEngine.opened.isEmpty())
    }
}
