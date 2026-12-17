package io.github.davidrotner.masach.remote.media

import android.content.Context
import android.os.Looper
import androidx.media3.ui.PlayerView
import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.GuardedMediaPlayer
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import kotlinx.coroutines.flow.StateFlow

/**
 * Android implementation of remote.links.GuardedMediaPlayer for Home wiring.
 * Accepts only a typed ApprovedPlayerDestination; never an arbitrary Uri or
 * Intent. The state flow reports PLAYING only after Media3's first rendered
 * frame callback. All methods must be called from the main thread (open checks
 * and fails closed otherwise).
 */
class AndroidGuardedMediaPlayer(
    context: Context,
    resolver: HostResolver,
    config: LinkPolicyConfig = LinkPolicyConfig(),
    streamingTransport: GuardedStreamingLinkTransport = OkHttpGuardedStreamingTransport(),
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) : GuardedMediaPlayer {
    private val engine = AndroidExoPlayerEngine(
        context = context,
        resolver = resolver,
        streamingTransport = streamingTransport,
        config = config
    )
    private val controller = GuardedPlayerController(engine, clockMs)

    val state: StateFlow<GuardedPlayerState> = controller.state

    override fun open(destination: ApprovedPlayerDestination): GuardedPlayerOpenResult {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            return GuardedPlayerOpenResult.Failure(LinkFailureCode.DEVICE_BUSY, "main thread required")
        }
        return controller.open(destination)
    }

    override fun stopBuiltInPlayer(): GuardedPlayerStopResult = controller.stopBuiltInPlayer()

    fun pause() = controller.pause()

    fun play() = controller.play()

    fun onLifecycleSignal(signal: GuardedPlayerLifecycleSignal): GuardedPlayerLifecycleAction =
        controller.onLifecycleSignal(signal)

    fun release() = controller.release()

    fun attachPlayerView(view: PlayerView) = engine.attachView(view)

    fun detachPlayerView(view: PlayerView? = null) = engine.detachView(view)
}
