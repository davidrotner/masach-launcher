package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GuardedPlayerControllerTest {
    private val resolver = MediaFakeResolver(
        mapOf(
            "media.example.com" to mediaPublicAnswers("93.184.216.34", "2606:4700:4700::1111")
        )
    )
    private val clock = MutableClock(5_000L)

    @Test
    fun playingIsReportedOnlyAfterFirstRenderedFrame() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine, clockMs = { clock.nowMs })
        val destination = mediaDestination(
            "https://media.example.com/video.mp4?token=synthetic-media-token",
            resolver
        )
        val opened = controller.open(destination)
        assertEquals(GuardedPlayerOpenResult.Opening(MediaFormat.MP4), opened)
        val opening = controller.state.value
        assertEquals(GuardedPlayerPhase.OPENING, opening.phase)
        assertEquals(MediaFormat.MP4, opening.format)
        assertNull(opening.firstFrameAtMs)
        assertFalse(opening.playingReported)
        assertEquals(1, engine.items.size)
        assertEquals(MediaFormat.MP4, engine.items.single().format)
        assertEquals(destination.plan.link.canonicalUrl(), engine.items.single().canonicalUrl)
        assertTrue(engine.lastPlayWhenReady)
        assertFalse(engine.items.single().toString().contains("synthetic-media-token"))
        assertFalse(opening.toString().contains("synthetic-media-token"))

        controller.pause()
        assertTrue(controller.state.value.pausedForLifecycle)
        assertFalse(controller.state.value.playingReported)
        assertEquals(GuardedPlayerPhase.OPENING, controller.state.value.phase)
        controller.play()
        assertFalse(controller.state.value.pausedForLifecycle)
        assertEquals(GuardedPlayerPhase.OPENING, controller.state.value.phase)

        clock.nowMs = 12_345L
        engine.emitFirstFrame()
        val playing = controller.state.value
        assertEquals(GuardedPlayerPhase.PLAYING, playing.phase)
        assertEquals(12_345L, playing.firstFrameAtMs)
        assertTrue(playing.playingReported)
        assertEquals(0, playing.generation.compareTo(1L))

        clock.nowMs = 99_999L
        engine.emitFirstFrame()
        assertEquals(12_345L, controller.state.value.firstFrameAtMs)

        engine.emitEnded()
        assertEquals(GuardedPlayerPhase.ENDED, controller.state.value.phase)
    }

    @Test
    fun errorsAndEndBeforeFirstFrameNeverReportPlaying() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine, clockMs = { clock.nowMs })
        val destination = mediaDestination("https://media.example.com/video.mp4", resolver)
        controller.open(destination)
        engine.emitError(LinkFailureCode.NETWORK_UNAVAILABLE)
        val failed = controller.state.value
        assertEquals(GuardedPlayerPhase.FAILED, failed.phase)
        assertEquals(LinkFailureCode.NETWORK_UNAVAILABLE, failed.failureCode)
        assertNull(failed.firstFrameAtMs)
        assertFalse(failed.playingReported)

        val engine2 = FakePlayerEngine()
        val controller2 = GuardedPlayerController(engine2, clockMs = { clock.nowMs })
        controller2.open(destination)
        engine2.emitEnded()
        val ended = controller2.state.value
        assertEquals(GuardedPlayerPhase.ENDED, ended.phase)
        assertNull(ended.firstFrameAtMs)
        assertFalse(ended.playingReported)
    }

    @Test
    fun stopIsLocalIdempotentAndIgnoresStaleCallbacks() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine, clockMs = { clock.nowMs })
        val destination = mediaDestination("https://media.example.com/video.mp4", resolver)
        assertEquals(GuardedPlayerStopResult.Stopped(false), controller.stopBuiltInPlayer())
        assertEquals(0, engine.stopCount)

        controller.open(destination)
        engine.emitFirstFrame()
        val staleListener = engine.activeListener
        val stopped = controller.stopBuiltInPlayer()
        assertEquals(GuardedPlayerStopResult.Stopped(true), stopped)
        assertEquals(1, engine.stopCount)
        assertEquals(GuardedPlayerPhase.STOPPED, controller.state.value.phase)
        assertFalse(controller.state.value.playingReported)
        assertNull(controller.state.value.firstFrameAtMs)

        staleListener?.onRenderedFirstFrame()
        staleListener?.onPlayerError(LinkFailureCode.NETWORK_UNAVAILABLE)
        staleListener?.onEnded()
        assertEquals(GuardedPlayerPhase.STOPPED, controller.state.value.phase)
        assertFalse(controller.state.value.playingReported)

        assertEquals(GuardedPlayerStopResult.Stopped(false), controller.stopBuiltInPlayer())
        assertEquals(1, engine.stopCount)

        val reopened = controller.open(destination)
        assertTrue(reopened is GuardedPlayerOpenResult.Opening)
        assertEquals(GuardedPlayerPhase.OPENING, controller.state.value.phase)
        assertEquals(2, engine.items.size)
        staleListener?.onRenderedFirstFrame()
        assertEquals(GuardedPlayerPhase.OPENING, controller.state.value.phase)
        engine.emitFirstFrame()
        assertEquals(GuardedPlayerPhase.PLAYING, controller.state.value.phase)
    }

    @Test
    fun lifecycleSignalsPauseThenStopWithoutReportingPlaying() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine, clockMs = { clock.nowMs })
        val destination = mediaDestination("https://media.example.com/video.mp4", resolver)
        assertEquals(
            GuardedPlayerLifecycleAction.PAUSE,
            guardedPlayerLifecycleAction(GuardedPlayerLifecycleSignal.PAUSE)
        )
        assertEquals(
            GuardedPlayerLifecycleAction.STOP,
            guardedPlayerLifecycleAction(GuardedPlayerLifecycleSignal.STOP)
        )

        controller.open(destination)
        assertEquals(
            GuardedPlayerLifecycleAction.PAUSE,
            controller.onLifecycleSignal(GuardedPlayerLifecycleSignal.PAUSE)
        )
        assertEquals(1, engine.pauseCount)
        assertTrue(controller.state.value.pausedForLifecycle)
        assertEquals(0, engine.stopCount)
        engine.emitFirstFrame()
        assertEquals(GuardedPlayerPhase.PLAYING, controller.state.value.phase)
        assertTrue(controller.state.value.pausedForLifecycle)
        assertFalse(controller.state.value.pausedForLifecycle.not())

        controller.play()
        assertEquals(1, engine.playCount)
        assertFalse(controller.state.value.pausedForLifecycle)

        assertEquals(
            GuardedPlayerLifecycleAction.STOP,
            controller.onLifecycleSignal(GuardedPlayerLifecycleSignal.STOP)
        )
        assertEquals(1, engine.stopCount)
        assertEquals(GuardedPlayerPhase.STOPPED, controller.state.value.phase)
        assertFalse(controller.state.value.playingReported)
    }

    @Test
    fun unsupportedRangeAndThrowingEngineFailClosed() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine, clockMs = { clock.nowMs })
        val destination = mediaDestination("https://media.example.com/video.mp4", resolver)
        val noRange = mediaDestinationWithRange(destination, rangeStreaming = false)
        val rejected = controller.open(noRange)
        assertTrue(rejected is GuardedPlayerOpenResult.Failure)
        assertEquals(
            LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
            (rejected as GuardedPlayerOpenResult.Failure).failureCode
        )
        assertTrue(engine.items.isEmpty())
        assertEquals(GuardedPlayerPhase.IDLE, controller.state.value.phase)

        val failingEngine = FakePlayerEngine()
        failingEngine.throwOnOpen = true
        val failingController = GuardedPlayerController(failingEngine)
        val failed = failingController.open(destination)
        assertTrue(failed is GuardedPlayerOpenResult.Failure)
        assertEquals(LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT, (failed as GuardedPlayerOpenResult.Failure).failureCode)
        assertEquals(GuardedPlayerPhase.FAILED, failingController.state.value.phase)
        assertEquals(LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT, failingController.state.value.failureCode)
        assertEquals(1, failingEngine.stopCount)
    }

    @Test
    fun hlsDestinationUsesHlsFormatAndRedactedLogging() {
        val engine = FakePlayerEngine()
        val controller = GuardedPlayerController(engine)
        val destination = mediaDestination(
            "https://media.example.com/live/master.m3u8?token=synthetic-hls-token",
            resolver,
            MediaFormat.HLS
        )
        val opened = controller.open(destination) as GuardedPlayerOpenResult.Opening
        assertEquals(MediaFormat.HLS, opened.format)
        assertEquals(MediaFormat.HLS, engine.items.single().format)
        assertFalse(controller.state.value.toString().contains("synthetic-hls-token"))
        assertFalse(engine.items.single().toString().contains("synthetic-hls-token"))
        assertFalse(destination.toString().contains("synthetic-hls-token"))
    }
}

private class FakePlayerEngine : MediaPlayerEngine {
    var activeListener: MediaEngineListener? = null
    val items = ArrayList<EngineMediaItem>()
    var lastPlayWhenReady: Boolean = false
    var playCount = 0
    var pauseCount = 0
    var stopCount = 0
    var throwOnOpen = false

    override fun setListener(listener: MediaEngineListener?) {
        this.activeListener = listener
    }

    override fun open(item: EngineMediaItem, playWhenReady: Boolean) {
        if (throwOnOpen) throw IllegalStateException("synthetic engine failure")
        items += item
        lastPlayWhenReady = playWhenReady
    }

    override fun play() {
        playCount += 1
    }

    override fun pause() {
        pauseCount += 1
    }

    override fun stop() {
        stopCount += 1
    }

    fun emitFirstFrame() {
        activeListener?.onRenderedFirstFrame()
    }

    fun emitError(code: LinkFailureCode) {
        activeListener?.onPlayerError(code)
    }

    fun emitEnded() {
        activeListener?.onEnded()
    }
}
