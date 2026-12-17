package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.model.AppEntry

private val SettingsEase = KitEase

internal enum class SettingsIcon {
    Apps, Wallpaper, Greeting, Phone, Updates, About,
    Eye, EyeOff, Check, Close, Download, Move, Keyboard, Doc, Remote, Wave, Plus, Globe, Trash, Back, Open,
}

/** The six settings, top to bottom. Order is the panel index. */
internal enum class SettingsEntry(val label: String, val icon: SettingsIcon) {
    Apps("מסך הבית", SettingsIcon.Apps),
    Wallpaper("רקע", SettingsIcon.Wallpaper),
    Greeting("ברכה", SettingsIcon.Greeting),
    Phone("טלפון", SettingsIcon.Phone),
    Updates("עדכונים", SettingsIcon.Updates),
    About("אודות", SettingsIcon.About),
}

internal enum class UpdatesTone { Ok, New, Neutral }

internal data class UpdatesBrief(val title: String, val detail: String, val tone: UpdatesTone)

/** Everything the panel shows; computed by Home so the panel has no logic. */
internal data class SettingsPreview(
    val apps: List<AppEntry>,
    val hiddenCount: Int,
    val wallpaperIndex: Int,
    val thumbs: List<ImageBitmap?>,
    val greeting: String,
    val nicknameSet: Boolean,
    val phoneStatus: String,
    val phoneConnected: Boolean,
    val updates: UpdatesBrief,
    val versionName: String,
)

/** Short state shown at the end of each list row. */
internal fun settingsEntryStatus(entry: SettingsEntry, p: SettingsPreview): String = when (entry) {
    SettingsEntry.Apps -> "${p.apps.size} אפליקציות"
    SettingsEntry.Wallpaper -> Wallpapers.all.getOrNull(p.wallpaperIndex)?.title.orEmpty()
    SettingsEntry.Greeting -> if (p.nicknameSet) "אישית" else "כללית"
    SettingsEntry.Phone -> p.phoneStatus
    SettingsEntry.Updates -> p.updates.title
    SettingsEntry.About -> p.versionName
}

@Composable
internal fun SettingsPanel(
    visible: Boolean,
    focusedIndex: Int,
    preview: SettingsPreview,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val appear by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = SettingsEase),
        label = "settings",
    )
    if (appear <= 0.001f) return
    val focused = SettingsEntry.entries[focusedIndex.coerceIn(0, SettingsEntry.entries.lastIndex)]

    Box(modifier.fillMaxSize().graphicsLayer { alpha = appear }) {
        ScreenFrame(
            title = "הגדרות",
            crumb = null,
            list = {
                SettingsEntry.entries.forEach { entry ->
                    ScreenRow(entry.icon, entry.label, entry == focused,
                        status = settingsEntryStatus(entry, preview),
                        dot = entry == SettingsEntry.Phone && preview.phoneConnected)
                }
            },
            stage = { SettingsStage(focused, preview) },
        )
    }
}

@Composable
private fun SettingsStage(entry: SettingsEntry, p: SettingsPreview) {
    val d = LocalDesign.current
    when (entry) {
        SettingsEntry.Apps -> {
            StageHeader(
                "מסך הבית",
                "${p.apps.size} אפליקציות",
                if (p.hiddenCount > 0) "${p.hiddenCount} מוסתרות · OK לבחירה" else "OK לבחירת אפליקציות",
            )
            val shown = p.apps.take(18)
            shown.chunked(6).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(d.px(18f))) {
                    row.forEach { app -> AppChip(app) }
                }
                Spacer(Modifier.height(d.px(18f)))
            }
        }
        SettingsEntry.Wallpaper -> {
            val wp = Wallpapers.all.getOrNull(p.wallpaperIndex)
            StageHeader("רקע", wp?.title.orEmpty(), "OK לבחירת רקע אחר")
            Row(horizontalArrangement = Arrangement.spacedBy(d.px(18f))) {
                p.thumbs.forEachIndexed { index, thumb ->
                    val on = index == p.wallpaperIndex
                    Box(
                        Modifier
                            .width(d.px(if (on) 300f else 150f))
                            .aspectRatio(16f / 9f)
                            .clip(RoundedCornerShape(d.px(16f)))
                            .background(Color(0x22FFFFFF))
                            .graphicsLayer { alpha = if (on) 1f else 0.6f }
                    ) {
                        if (thumb != null) {
                            Image(thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        }
                    }
                }
            }
        }
        SettingsEntry.Greeting -> StageHeader("ברכה", p.greeting, "OK לשינוי הכינוי")
        SettingsEntry.Phone -> StageHeader(
            "טלפון",
            p.phoneStatus,
            if (p.phoneConnected) "OK לניהול החיבור" else "OK לחיבור טלפון בסריקת קוד",
            mark = if (p.phoneConnected) MarkTone.Ok else null,
        )
        SettingsEntry.Updates -> StageHeader(
            "עדכונים",
            p.updates.title,
            p.updates.detail,
            mark = when (p.updates.tone) {
                UpdatesTone.Ok -> MarkTone.Ok
                UpdatesTone.New -> MarkTone.New
                UpdatesTone.Neutral -> null
            },
        )
        SettingsEntry.About -> StageHeader("אודות", "מסך ${p.versionName}", "OK לפרטים, בדיקת שלט ורישיונות")
    }
}

@Composable
private fun AppChip(app: AppEntry) {
    val d = LocalDesign.current
    val art = artwork(app, false)
    Box(
        Modifier
            .size(d.px(118f))
            .clip(RoundedCornerShape(d.px(24f)))
            .background(Color(0x1AFFFFFF)),
        contentAlignment = Alignment.Center,
    ) {
        if (art != null) {
            Image(art.image, null, Modifier.size(d.px(84f)))
        } else {
            T(text = app.glyph, color = Palette.Text, style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(40f)))
        }
    }
}

