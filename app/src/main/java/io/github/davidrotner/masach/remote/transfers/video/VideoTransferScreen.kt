@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.davidrotner.masach.remote.transfers.video

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.ui.PlayerView

/**
 * Full-screen Media3 PlayerView hook for verified uploaded videos.
 *
 * - Renders only while the receiver has a player session (OPENING/PLAYING/
 *   PAUSED/ENDED) on a black canvas with Fit scaling and no controller chrome.
 * - ON_PAUSE pauses; ON_STOP/disposal stops the receiver and releases media;
 *   physical Back calls the receiver's stop hook.
 * - Never reports playing; Home/runtime must observe controller.state (or the
 *   first-frame callback) and only report PLAYING after `state.playing` /
 *   `firstFrameRendered` is true.
 *
 * Shared Home input should route physical remote keys while
 * `controller.state.value.active` or the guest approval prompt is visible:
 * OK -> controller.handleRemoteKey(VideoRemoteKey.PLAY_PAUSE), Left/Right ->
 * SEEK_BACK/SEEK_FORWARD, Back -> session.onPhysicalStop().
 */
@Composable
fun VideoTransferFullscreenPlayer(
    receiver: AndroidVideoTransferReceiver,
    modifier: Modifier = Modifier,
    onStopped: () -> Unit = {},
    handleBack: Boolean = true,
) {
    val state by receiver.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOnStopped by rememberUpdatedState(onStopped)

    DisposableEffect(lifecycle, receiver) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> receiver.controller.pause()
                Lifecycle.Event.ON_STOP -> {
                    receiver.controller.onLifecycleStop()
                    currentOnStopped()
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            receiver.controller.onLifecycleStop()
            receiver.attachPlayerView(null)
        }
    }

    if (handleBack) {
        BackHandler(enabled = state.playerVisible) {
            receiver.controller.stopPhysical()
            currentOnStopped()
        }
    }

    if (!state.playerVisible) return

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .semantics { contentDescription = "סרטון משותף" },
    ) {
        AndroidView(
            factory = { context ->
                PlayerView(context).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
                    receiver.attachPlayerView(this)
                }
            },
            update = { view -> receiver.attachPlayerView(view) },
            onRelease = { view -> receiver.attachPlayerView(null) },
            modifier = Modifier.fillMaxSize(),
        )
    }
}
