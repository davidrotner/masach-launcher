package io.github.davidrotner.masach.remote.transfers

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * Fullscreen Compose display hook for the TV-side 2.2 image receiver.
 *
 * It renders only while the receiver state has a decoded image, on a black
 * fullscreen canvas with Fit scaling and no filename/EXIF/controller chrome.
 * Back is treated as the physical stop hook; lifecycle ON_STOP and disposal
 * call the receiver's lifecycle cleanup so frames/resources never linger.
 * Home integration should render this once at the top level and suppress
 * normal Home input while [TransferReceiverState.displaying] or an approval
 * prompt is active.
 */
@Composable
fun TransferFullscreenImage(
    controller: TransferReceiverController,
    modifier: Modifier = Modifier,
    onStopped: () -> Unit = {},
) {
    val state by controller.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentOnStopped by rememberUpdatedState(onStopped)

    DisposableEffect(lifecycle, controller) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                controller.onLifecycleStop()
                currentOnStopped()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            controller.onLifecycleStop()
        }
    }

    BackHandler(enabled = state.displaying) {
        controller.stopPhysical()
        currentOnStopped()
    }

    if (!state.displaying) return
    val image = state.image as? AndroidDecodedTransferImage ?: return
    if (image.isRecycled) return

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .semantics { contentDescription = "תמונה משותפת" },
        contentAlignment = Alignment.Center,
    ) {
        Image(
            bitmap = image.bitmap.asImageBitmap(),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit,
        )
    }
}
