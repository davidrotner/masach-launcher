package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State as ComposeState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.davidrotner.masach.data.ImageStore
import io.github.davidrotner.masach.data.Wallpapers

/**
 * Full-bleed wallpaper with a 520ms cross-fade, a slow drift and a gentle
 * parallax.
 *
 * Every animated value is read inside [graphicsLayer], never in composition,
 * so a running drift or cross-fade only invalidates the draw phase. That is
 * what keeps a 30-second full-screen animation from recomposing the tree.
 *
 * At most three bitmaps exist: the current one, the incoming one during a fade,
 * and the 320x180 blurred copy used when the dock has focus.
 */
@Composable
fun WallpaperStage(
    index: Int,
    dockFocused: Boolean,
    parallax: Float,
    motion: Boolean,
) {
    val context = LocalContext.current
    val store = remember { ImageStore(context) }
    val density = LocalDensity.current
    val d = LocalDesign.current

    var front by remember { mutableStateOf<ImageBitmap?>(null) }
    var incoming by remember { mutableStateOf<ImageBitmap?>(null) }
    var fade by remember { mutableFloatStateOf(0f) }
    var loadedIndex by remember { mutableIntStateOf(-1) }

    LaunchedEffect(index) {
        if (loadedIndex == index) return@LaunchedEffect
        val bitmap = store.full(Wallpapers.all[index].background)?.asImageBitmap()
            ?: return@LaunchedEffect
        if (front == null) {
            front = bitmap
            loadedIndex = index
            return@LaunchedEffect
        }
        incoming = bitmap
        fade = 0f
        animate(0f, 1f, animationSpec = tween(Motion.BACKGROUND_FADE_MS)) { value, _ ->
            fade = value
        }
        front = bitmap
        incoming = null
        fade = 0f
        loadedIndex = index
    }

    // Blurred copy, decoded once per wallpaper, only when the dock needs it.
    var blurBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var blurIndex by remember { mutableIntStateOf(-1) }
    LaunchedEffect(index, dockFocused) {
        if (!dockFocused || blurIndex == index) return@LaunchedEffect
        val blurred = store.blurred(Wallpapers.all[index].background)?.asImageBitmap()
        if (blurred != null) {
            blurBitmap = blurred
            blurIndex = index
        }
    }
    val blurAlpha by animateFloatAsState(
        targetValue = if (dockFocused && blurBitmap != null) 1f else 0f,
        animationSpec = tween(Motion.BLUR_FADE_MS),
        label = "blur",
    )

    // Drift only while the launcher is actually on screen.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var resumed by remember { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE -> resumed = false
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val drift: ComposeState<Float> = if (resumed && motion) {
        val transition = rememberInfiniteTransition(label = "drift")
        transition.animateFloat(
            initialValue = 1f,
            targetValue = 1.035f,
            animationSpec = infiniteRepeatable(
                animation = tween(30_000, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "driftScale",
        )
    } else {
        remember { mutableStateOf(1f) }
    }

    val parallaxDp by animateFloatAsState(
        targetValue = parallax,
        animationSpec = tween(420, easing = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)),
        label = "parallax",
    )
    val parallaxPx = with(density) { d.px(parallaxDp).toPx() }

    // Instant first paint: the thumbnail is decoded synchronously only while
    // there is no full-size bitmap yet (a ~3ms decode for a 380x214 JPEG).
    val immediate = remember(index) {
        if (front == null) store.thumbNow(Wallpapers.all[index].thumb)?.asImageBitmap() else null
    }

    Box(Modifier.fillMaxSize().clipToBounds()) {
        if (front == null) {
            immediate?.let { bitmap ->
                WallpaperLayer(
                    bitmap = bitmap,
                    alpha = { 1f },
                    scale = { 1f },
                    translationX = { 0f },
                    filterQuality = FilterQuality.Low,
                )
            }
        }
        front?.let { bitmap ->
            WallpaperLayer(
                bitmap = bitmap,
                alpha = { 1f },
                scale = { drift.value },
                translationX = { parallaxPx },
            )
        }
        incoming?.let { bitmap ->
            WallpaperLayer(
                bitmap = bitmap,
                alpha = { fade },
                scale = { drift.value },
                translationX = { parallaxPx },
            )
        }
        blurBitmap?.let { bitmap ->
            if (blurAlpha > 0.001f || dockFocused) {
                WallpaperLayer(
                    bitmap = bitmap,
                    alpha = { blurAlpha },
                    scale = { 1f },
                    translationX = { parallaxPx * 0.6f },
                    filterQuality = FilterQuality.Low,
                )
            }
        }
    }
}

@Composable
private fun WallpaperLayer(
    bitmap: ImageBitmap,
    alpha: () -> Float,
    scale: () -> Float,
    translationX: () -> Float,
    filterQuality: FilterQuality = FilterQuality.High,
) {
    Image(
        bitmap = bitmap,
        contentDescription = null,
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                // Draw-phase reads only: no recomposition while animating.
                this.alpha = alpha()
                val s = 1.02f * scale()
                scaleX = s
                scaleY = s
                this.translationX = translationX()
            },
        contentScale = ContentScale.Crop,
        filterQuality = filterQuality,
    )
}
