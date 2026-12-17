package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.MediaFormat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class GuardedPlayerPhase {
    IDLE,
    OPENING,
    PLAYING,
    ENDED,
    FAILED,
    STOPPED
}

/** Redacted player state for Home integration; never contains a URL or token. */
data class GuardedPlayerState(
    val phase: GuardedPlayerPhase = GuardedPlayerPhase.IDLE,
    val format: MediaFormat? = null,
    val failureCode: LinkFailureCode? = null,
    val firstFrameAtMs: Long? = null,
    val pausedForLifecycle: Boolean = false,
    val generation: Long = 0L
) {
    val playingReported: Boolean get() = firstFrameAtMs != null
}

internal data class EngineMediaItem(
    val canonicalUrl: String,
    val format: MediaFormat
) {
    override fun toString(): String = "EngineMediaItem(format=$format, redacted)"
}

internal interface MediaEngineListener {
    /** Only the engine's real first rendered video frame callback may call this. */
    fun onRenderedFirstFrame()

    fun onPlayerError(failureCode: LinkFailureCode)

    fun onEnded()
}

internal interface MediaPlayerEngine {
    fun setListener(listener: MediaEngineListener?)
    fun open(item: EngineMediaItem, playWhenReady: Boolean)
    fun play()
    fun pause()
    fun stop()
}

enum class GuardedPlayerLifecycleSignal {
    PAUSE,
    STOP
}

enum class GuardedPlayerLifecycleAction {
    PAUSE,
    STOP
}

fun guardedPlayerLifecycleAction(signal: GuardedPlayerLifecycleSignal): GuardedPlayerLifecycleAction =
    when (signal) {
        GuardedPlayerLifecycleSignal.PAUSE -> GuardedPlayerLifecycleAction.PAUSE
        GuardedPlayerLifecycleSignal.STOP -> GuardedPlayerLifecycleAction.STOP
    }

/**
 * Pure player controller shared by tests and the Android Media3 adapter.
 *
 * "Playing" is reported ONLY when the engine fires onRenderedFirstFrame for the
 * current open generation. Readiness / isPlaying / playWhenReady transitions
 * have no API here and can never report playing. Stopping is local, idempotent
 * and invalidates stale engine callbacks.
 */
class GuardedPlayerController internal constructor(
    private val engine: MediaPlayerEngine,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val _state = MutableStateFlow(GuardedPlayerState())
    val state: StateFlow<GuardedPlayerState> = _state.asStateFlow()

    private var generation = 0L

    fun open(destination: ApprovedPlayerDestination): GuardedPlayerOpenResult {
        if (!destination.rangeStreaming) {
            return GuardedPlayerOpenResult.Failure(
                LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
                "range streaming required"
            )
        }
        generation += 1L
        val currentGeneration = generation
        if (isActive(_state.value.phase)) {
            runCatching {
                engine.setListener(null)
                engine.stop()
            }
        }
        _state.value = GuardedPlayerState(
            phase = GuardedPlayerPhase.OPENING,
            format = destination.format,
            failureCode = null,
            firstFrameAtMs = null,
            pausedForLifecycle = false,
            generation = currentGeneration
        )
        val listener = SessionListener(currentGeneration)
        val item = EngineMediaItem(
            canonicalUrl = destination.plan.link.canonicalUrl(),
            format = destination.format
        )
        return try {
            engine.setListener(listener)
            engine.open(item, destination.playWhenReady)
            GuardedPlayerOpenResult.Opening(destination.format)
        } catch (_: Exception) {
            runCatching { engine.stop() }
            _state.value = _state.value.copy(
                phase = GuardedPlayerPhase.FAILED,
                failureCode = LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
                pausedForLifecycle = false
            )
            GuardedPlayerOpenResult.Failure(
                LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
                "player engine failed"
            )
        }
    }

    fun pause() {
        val current = _state.value
        if (current.phase != GuardedPlayerPhase.OPENING && current.phase != GuardedPlayerPhase.PLAYING) return
        if (current.pausedForLifecycle) return
        engine.pause()
        _state.value = current.copy(pausedForLifecycle = true)
    }

    fun play() {
        val current = _state.value
        if (current.phase != GuardedPlayerPhase.OPENING && current.phase != GuardedPlayerPhase.PLAYING) return
        if (!current.pausedForLifecycle) return
        engine.play()
        _state.value = current.copy(pausedForLifecycle = false)
    }

    fun stopBuiltInPlayer(): GuardedPlayerStopResult {
        val current = _state.value
        val wasBuiltInPlayer = current.phase != GuardedPlayerPhase.IDLE &&
            current.phase != GuardedPlayerPhase.STOPPED
        generation += 1L
        if (!wasBuiltInPlayer) {
            return GuardedPlayerStopResult.Stopped(wasBuiltInPlayer = false)
        }
        val stopFailure = try {
            engine.setListener(null)
            engine.stop()
            null
        } catch (_: Exception) {
            LinkFailureCode.NETWORK_UNAVAILABLE
        }
        _state.value = GuardedPlayerState(
            phase = GuardedPlayerPhase.STOPPED,
            format = current.format,
            failureCode = null,
            firstFrameAtMs = null,
            pausedForLifecycle = false,
            generation = generation
        )
        return if (stopFailure == null) {
            GuardedPlayerStopResult.Stopped(wasBuiltInPlayer = true)
        } else {
            GuardedPlayerStopResult.Failure(stopFailure)
        }
    }

    fun release() {
        stopBuiltInPlayer()
    }

    fun onLifecycleSignal(signal: GuardedPlayerLifecycleSignal): GuardedPlayerLifecycleAction {
        val action = guardedPlayerLifecycleAction(signal)
        when (action) {
            GuardedPlayerLifecycleAction.PAUSE -> pause()
            GuardedPlayerLifecycleAction.STOP -> stopBuiltInPlayer()
        }
        return action
    }

    private inner class SessionListener(private val sessionGeneration: Long) : MediaEngineListener {
        override fun onRenderedFirstFrame() {
            val current = _state.value
            if (current.generation != sessionGeneration) return
            if (current.phase != GuardedPlayerPhase.OPENING) return
            _state.value = current.copy(
                phase = GuardedPlayerPhase.PLAYING,
                failureCode = null,
                firstFrameAtMs = clockMs()
            )
        }

        override fun onPlayerError(failureCode: LinkFailureCode) {
            val current = _state.value
            if (current.generation != sessionGeneration) return
            if (current.phase != GuardedPlayerPhase.OPENING && current.phase != GuardedPlayerPhase.PLAYING) return
            _state.value = current.copy(
                phase = GuardedPlayerPhase.FAILED,
                failureCode = failureCode,
                pausedForLifecycle = false
            )
        }

        override fun onEnded() {
            val current = _state.value
            if (current.generation != sessionGeneration) return
            if (current.phase != GuardedPlayerPhase.OPENING && current.phase != GuardedPlayerPhase.PLAYING) return
            _state.value = current.copy(
                phase = GuardedPlayerPhase.ENDED,
                pausedForLifecycle = false
            )
        }
    }

    private fun isActive(phase: GuardedPlayerPhase): Boolean =
        phase == GuardedPlayerPhase.OPENING ||
            phase == GuardedPlayerPhase.PLAYING ||
            phase == GuardedPlayerPhase.ENDED ||
            phase == GuardedPlayerPhase.FAILED
}
