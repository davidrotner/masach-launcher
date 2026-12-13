package io.github.davidrotner.masach.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings as AndroidSettings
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
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.data.AppsRepository
import io.github.davidrotner.masach.data.ImageStore
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.SystemMetrics
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.model.AppEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class Zone { Rail, Dock }

private const val LONG_PRESS_MS = 500L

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
    val view = LocalView.current
    val d = LocalDesign.current
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val imageStore = remember { ImageStore(context) }
    val appsRepository = remember { AppsRepository(context) }
    val metrics = remember { SystemMetrics(context) }
    val settings = remember { Settings(context) }

    var saved by remember { mutableIntStateOf(settings.wallpaperIndex) }
    var selected by remember { mutableIntStateOf(saved) }
    var zone by remember { mutableStateOf(Zone.Rail) }
    var dockIndex by remember { mutableIntStateOf(0) }
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var thumbs by remember { mutableStateOf<List<ImageBitmap?>>(emptyList()) }
    var toast by remember { mutableStateOf<String?>(null) }
    var toastTick by remember { mutableIntStateOf(0) }

    var motion by remember { mutableStateOf(settings.motionEnabled) }
    var panelOpen by remember { mutableStateOf(false) }
    var panelIndex by remember { mutableIntStateOf(0) }
    var remoteTest by remember { mutableStateOf(false) }
    var lastKey by remember { mutableStateOf("") }
    var lastCode by remember { mutableIntStateOf(-1) }
    var lastScan by remember { mutableIntStateOf(-1) }
    var snapshot by remember {
        mutableStateOf(SystemMetrics.Snapshot(0, 0, 0f, 1f, null))
    }
    var lastLoad by remember { mutableLongStateOf(0L) }
    var okDownAt by remember { mutableLongStateOf(0L) }
    var okLongFired by remember { mutableStateOf(false) }
    var okLongJob by remember { mutableStateOf<Job?>(null) }

    fun showToast(message: String) {
        toast = message
        toastTick++
    }

    fun refreshApps(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastLoad < 800L) return
        lastLoad = now
        scope.launch {
            apps = withContext(Dispatchers.IO) { appsRepository.load() }
        }
    }

    fun applyWallpaper(index: Int) {
        saved = index
        settings.wallpaperIndex = index
        showToast(context.getString(R.string.toast_applied, Wallpapers.all[index].title))
    }

    fun launch(app: AppEntry) {
        if (!appsRepository.launch(app)) {
            showToast(context.getString(R.string.toast_app_missing, app.label))
        }
    }

    fun openStorageSettings() {
        val intent = Intent(AndroidSettings.ACTION_INTERNAL_STORAGE_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(AndroidSettings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(
                if (intent.resolveActivity(context.packageManager) != null) intent else fallback
            )
        }
    }

    fun activateCard(index: Int) {
        when (index) {
            0 -> scope.launch {
                val (before, after) = withContext(Dispatchers.IO) { metrics.releaseBackground() }
                snapshot = withContext(Dispatchers.IO) { metrics.snapshot() }
                val freed = (after - before).coerceAtLeast(0)
                showToast(if (freed > 0) "פינינו $freed MB" else "אין מה לפנות כרגע")
            }
            1 -> openStorageSettings()
            3 -> {
                motion = !motion
                settings.motionEnabled = motion
                showToast(if (motion) "תנועת רקע פעילה" else "מצב מהיר")
            }
            4 -> {
                remoteTest = true
                lastKey = ""
                lastCode = -1
                lastScan = -1
            }
            else -> Unit
        }
    }

    // Wallpapers first, then the thumbnails: the big decode owns the disk at startup.
    LaunchedEffect(Unit) {
        thumbs = Wallpapers.all.map { imageStore.thumb(it.thumb)?.asImageBitmap() }
    }
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { appsRepository.load() }
    }
    LaunchedEffect(Unit) {
        snapshot = withContext(Dispatchers.IO) { metrics.snapshot() }
    }

    LaunchedEffect(toastTick) {
        if (toast == null) return@LaunchedEffect
        delay(Motion.APPLY_TOAST_MS)
        toast = null
    }

    // Live numbers only while the panel is on screen.
    LaunchedEffect(panelOpen) {
        if (!panelOpen) return@LaunchedEffect
        while (true) {
            snapshot = withContext(Dispatchers.IO) { metrics.snapshot() }
            delay(2_000)
        }
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshApps()
                runCatching { focusRequester.requestFocus() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
        withFrameNanos { }
        (view.context as? Activity)?.reportFullyDrawn()
    }

    val maxIndex = Wallpapers.all.lastIndex

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyUp) {
                    val isOk = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                        event.key == Key.NumPadEnter
                    if (isOk && !remoteTest && !panelOpen) {
                        okLongJob?.cancel()
                        val held = android.os.SystemClock.elapsedRealtime() - okDownAt
                        if (!okLongFired && held < LONG_PRESS_MS) {
                            if (zone == Zone.Rail) applyWallpaper(selected)
                            else apps.getOrNull(dockIndex)?.let(::launch)
                        }
                        okLongFired = false
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false

                // 1. Remote inspector swallows everything except Back.
                if (remoteTest) {
                    if (event.key == Key.Back || event.key == Key.Escape) {
                        remoteTest = false
                    } else {
                        lastKey = android.view.KeyEvent.keyCodeToString(event.nativeKeyEvent.keyCode).removePrefix("KEYCODE_")
                        lastCode = event.nativeKeyEvent.keyCode
                        lastScan = event.nativeKeyEvent.scanCode
                    }
                    return@onPreviewKeyEvent true
                }

                // 2. Control centre.
                if (panelOpen) {
                    when (event.key) {
                        Key.DirectionLeft -> if (panelIndex < 4) panelIndex++
                        Key.DirectionRight -> if (panelIndex > 0) panelIndex--
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                            if (event.nativeKeyEvent.repeatCount == 0) activateCard(panelIndex)
                        Key.Back, Key.Escape, Key.Menu -> panelOpen = false
                        else -> Unit
                    }
                    return@onPreviewKeyEvent true
                }

                // 3. Home.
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
                        // Some remotes flag the hold instead of repeating; honour both.
                        if (event.nativeKeyEvent.isLongPress) {
                            okLongFired = true
                            panelIndex = 0
                            panelOpen = true
                            return@onPreviewKeyEvent true
                        }
                        if (event.nativeKeyEvent.repeatCount == 0) {
                            okDownAt = android.os.SystemClock.elapsedRealtime()
                            okLongFired = false
                            okLongJob?.cancel()
                            okLongJob = scope.launch {
                                delay(LONG_PRESS_MS)
                                if (!okLongFired) {
                                    okLongFired = true
                                    panelIndex = 0
                                    panelOpen = true
                                }
                            }
                        }
                        true
                    }

                    Key.Menu -> {
                        panelIndex = 0
                        panelOpen = true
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
            motion = motion,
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

        ControlCenter(
            visible = panelOpen && !remoteTest,
            cards = ControlCards.build(snapshot, motion, apps.size),
            focusedIndex = panelIndex,
        )

        RemoteTestOverlay(
            visible = remoteTest,
            lastKey = lastKey,
            lastCode = lastCode,
            lastScan = lastScan,
        )
    }
}
