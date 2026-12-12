package io.github.davidrotner.masach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.data.AppsRepository
import io.github.davidrotner.masach.data.ImageStore
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.model.AppEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Zone { Rail, Dock }

/**
 * Root composable. The design is authored on a 960x540 dp canvas (1920x1080 at
 * 320dpi) and scaled by the smallest axis, so the composition holds on 720p,
 * 1080p and 4K panels.
 */
@Composable
fun HomeScreen() {
    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.Base)) {
        val scale = minOf(maxWidth.value / 960f, maxHeight.value / 540f).coerceAtLeast(0.4f)
        val design = remember(scale) { Design(scale) }
        CompositionLocalProvider(
            LocalDesign provides design,
            LocalLayoutDirection provides LayoutDirection.Rtl,
        ) {
            HomeContent()
        }
    }
}

@Composable
private fun HomeContent() {
    val context = LocalContext.current
    val d = LocalDesign.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val imageStore = remember { ImageStore(context) }
    val appsRepository = remember { AppsRepository(context) }
    val settings = remember { Settings(context) }

    var saved by remember { mutableIntStateOf(settings.wallpaperIndex) }
    var selected by remember { mutableIntStateOf(saved) }
    var zone by remember { mutableStateOf(Zone.Rail) }
    var dockIndex by remember { mutableIntStateOf(0) }
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var thumbs by remember { mutableStateOf<List<ImageBitmap?>>(emptyList()) }
    var toast by remember { mutableStateOf<String?>(null) }
    var toastTick by remember { mutableIntStateOf(0) }

    fun showToast(message: String) {
        toast = message
        toastTick++
    }

    fun applyWallpaper(index: Int) {
        saved = index
        settings.wallpaperIndex = index
        showToast(context.getString(R.string.toast_applied, Wallpapers.all[index].title))
    }

    fun launch(app: AppEntry) {
        if (!appsRepository.launch(app.packageName)) {
            showToast(context.getString(R.string.toast_app_missing, app.label))
        }
    }

    LaunchedEffect(Unit) {
        thumbs = Wallpapers.all.map { imageStore.thumb(it.thumb)?.asImageBitmap() }
    }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { appsRepository.load() }
    }

    LaunchedEffect(toastTick) {
        if (toast == null) return@LaunchedEffect
        delay(Motion.APPLY_TOAST_MS)
        toast = null
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                scope.launch {
                    apps = withContext(Dispatchers.IO) { appsRepository.load() }
                }
                if (dockIndex > apps.lastIndex) dockIndex = apps.lastIndex.coerceAtLeast(0)
                runCatching { focusRequester.requestFocus() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    val maxIndex = Wallpapers.all.lastIndex

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.DirectionLeft -> {
                        if (zone == Zone.Rail) {
                            selected = (selected + 1).coerceAtMost(maxIndex)
                        } else if (apps.isNotEmpty()) {
                            dockIndex = (dockIndex + 1).coerceAtMost(apps.lastIndex)
                        }
                        true
                    }

                    Key.DirectionRight -> {
                        if (zone == Zone.Rail) {
                            selected = (selected - 1).coerceAtLeast(0)
                        } else if (apps.isNotEmpty()) {
                            dockIndex = (dockIndex - 1).coerceAtLeast(0)
                        }
                        true
                    }

                    Key.DirectionUp -> {
                        zone = Zone.Rail
                        true
                    }

                    Key.DirectionDown -> {
                        zone = Zone.Dock
                        true
                    }

                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        if (event.nativeKeyEvent.repeatCount == 0) {
                            if (zone == Zone.Rail) {
                                applyWallpaper(selected)
                            } else {
                                apps.getOrNull(dockIndex)?.let(::launch)
                            }
                        }
                        true
                    }

                    Key.Back, Key.Escape -> {
                        selected = saved
                        zone = Zone.Rail
                        true
                    }

                    else -> false
                }
            }
    ) {
        WallpaperStage(
            index = selected,
            dockFocused = zone == Zone.Dock,
            parallax = (selected - Wallpapers.DEFAULT_INDEX) * 5f,
        )
        Scrim()

        Brand(
            Modifier
                .align(Alignment.TopStart)
                .padding(start = d.px(100f), top = d.px(70f))
        )
        ClockBlock(
            Modifier
                .align(Alignment.TopEnd)
                .padding(end = d.px(94f), top = d.px(73f))
        )

        val wallpaper = Wallpapers.all[selected]
        Hero(
            title = wallpaper.title,
            subtitle = wallpaper.subtitle,
            isCurrent = selected == saved,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = d.px(100f), top = d.px(204f))
                .width(d.px(610f)),
        )

        WallpaperRail(
            thumbs = thumbs,
            selected = selected,
            focused = zone == Zone.Rail,
            applied = saved,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = d.px(503f))
                .padding(horizontal = d.px(104f))
                .height(d.px(215f)),
        )

        PageDots(
            selected = selected,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = d.px(763f)),
        )

        AppDock(
            apps = apps,
            focusedIndex = dockIndex,
            focused = zone == Zone.Dock,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .padding(top = d.px(820f))
                .padding(horizontal = d.px(104f))
                .height(d.px(145f)),
        )

        HintBar(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = d.px(106f), bottom = d.px(61f))
        )
        StatusLabel(
            Modifier
                .align(Alignment.BottomEnd)
                .padding(end = d.px(106f), bottom = d.px(61f))
        )

        toast?.let { message ->
            Toast(
                message = message,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = d.px(244f)),
            )
        }
    }
}
