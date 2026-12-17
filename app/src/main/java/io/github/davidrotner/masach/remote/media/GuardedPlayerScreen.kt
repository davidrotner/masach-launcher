@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.davidrotner.masach.remote.media

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.ui.PlayerView

/**
 * Fullscreen built-in player hook for Home integration.
 *
 * It binds the controller's guarded Media3 player to a black full-screen
 * PlayerView with no controller UI, pauses on ON_PAUSE, stops/releases on
 * ON_STOP and on disposal, and optionally routes Back to local stop. It never
 * reports "playing": Home must observe AndroidGuardedMediaPlayer.state and only
 * send playing after phase == PLAYING (first rendered frame).
 */
@Composable
fun GuardedFullscreenPlayer(
    player: AndroidGuardedMediaPlayer,
    onPlayerStopped: () -> Unit,
    modifier: Modifier = Modifier,
    handleBack: Boolean = true
) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOnStopped by rememberUpdatedState(onPlayerStopped)
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> player.onLifecycleSignal(GuardedPlayerLifecycleSignal.PAUSE)
                Lifecycle.Event.ON_STOP -> {
                    player.onLifecycleSignal(GuardedPlayerLifecycleSignal.STOP)
                    currentOnStopped()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player.release()
        }
    }
    if (handleBack) {
        BackHandler {
            player.stopBuiltInPlayer()
            currentOnStopped()
        }
    }
    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    player.attachPlayerView(this)
                }
            },
            update = { view -> player.attachPlayerView(view) },
            onRelease = { view -> player.detachPlayerView(view) },
            modifier = Modifier.fillMaxSize()
        )
    }
}
