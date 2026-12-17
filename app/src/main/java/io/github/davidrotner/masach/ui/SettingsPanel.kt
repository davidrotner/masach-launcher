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

private val SettingsEase = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)

/** Soft green for "all good" states (up to date, connected). */
private val OkGreen = Color(0xFF9FD6A8)

internal enum class SettingsIcon { Apps, Wallpaper, Greeting, Phone, Updates, About }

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
        // Darken the home behind, more on the list side so text stays crisp.
        Box(
            Modifier.fillMaxSize().background(
                // Opaque: the home behind must not show through the list.
                Brush.linearGradient(
                    0f to Color(0xFF1C181F),
                    0.6f to Color(0xFF141217),
                    1f to Color(0xFF0E0C10),
                )
            )
        )
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = d.px(120f))
                .padding(top = d.px(140f), bottom = d.px(100f)),
            horizontalArrangement = Arrangement.spacedBy(d.px(120f)),
        ) {
            // List (start side = right in RTL).
            Column(Modifier.width(d.px(640f))) {
                T(
                    text = "הגדרות",
                    color = Palette.Eyebrow,
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)),
                )
                Spacer(Modifier.height(d.px(36f)))
                SettingsEntry.entries.forEach { entry ->
                    SettingsRow(entry, settingsEntryStatus(entry, preview), entry == focused,
                        connected = entry == SettingsEntry.Phone && preview.phoneConnected)
                    Spacer(Modifier.height(d.px(10f)))
                }
            }
            // Live preview of the focused setting (end side = left).
            Column(Modifier.weight(1f)) { SettingsStage(focused, preview) }
        }
    }
}

@Composable
private fun SettingsRow(entry: SettingsEntry, status: String, focused: Boolean, connected: Boolean) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radiusPx = with(density) { d.px(34f).toPx() }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.03f else 1f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = SettingsEase),
        label = "row",
    )
    val fg = if (focused) Palette.ApplyFg else Palette.Text
    Row(
        Modifier
            .fillMaxWidth()
            .height(d.px(104f))
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .drawBehind {
                if (focused) {
                    drawRoundRect(
                        color = Palette.Focus.copy(alpha = 0.28f),
                        topLeft = Offset(-6f, -6f),
                        size = Size(size.width + 12f, size.height + 12f),
                        cornerRadius = CornerRadius(radiusPx + 6f),
                        style = Stroke(12f),
                    )
                    drawRoundRect(color = Palette.ApplyBg, cornerRadius = CornerRadius(radiusPx))
                    drawRoundRect(
                        color = Palette.Focus,
                        cornerRadius = CornerRadius(radiusPx),
                        style = Stroke(d.stroke(4f)),
                    )
                }
            }
            .padding(horizontal = d.px(30f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SettingsGlyph(entry.icon, if (focused) Palette.ApplyFg else Palette.Champagne, Modifier.size(d.px(44f)))
        Spacer(Modifier.width(d.px(28f)))
        T(
            text = entry.label,
            color = fg,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(36f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Light,
            ),
        )
        Spacer(Modifier.weight(1f))
        if (connected) {
            Box(Modifier.size(d.px(13f)).clip(CircleShape).background(OkGreen))
            Spacer(Modifier.width(d.px(10f)))
        }
        T(
            text = status,
            color = fg.copy(alpha = 0.7f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(25f)),
        )
    }
}

@Composable
private fun StageHeader(eyebrow: String, title: String, body: String, badge: (@Composable () -> Unit)? = null) {
    val d = LocalDesign.current
    T(text = eyebrow, color = Palette.Eyebrow, style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
    Spacer(Modifier.height(d.px(14f)))
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (badge != null) {
            badge()
            Spacer(Modifier.width(d.px(22f)))
        }
        T(
            text = title,
            color = Palette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(70f), fontWeight = FontWeight.Medium),
        )
    }
    Spacer(Modifier.height(d.px(10f)))
    T(text = body, color = Palette.HeroBody.copy(alpha = 0.85f), style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(31f)))
    Spacer(Modifier.height(d.px(40f)))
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
            badge = if (p.phoneConnected) ({ StatusBadge(UpdatesTone.Ok) }) else null,
        )
        SettingsEntry.Updates -> StageHeader(
            "עדכונים",
            p.updates.title,
            p.updates.detail,
            badge = if (p.updates.tone != UpdatesTone.Neutral) ({ StatusBadge(p.updates.tone) }) else null,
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

/** Small round status mark next to a title: check when fine, arrow when an update waits. */
@Composable
private fun StatusBadge(tone: UpdatesTone) {
    val d = LocalDesign.current
    val color = if (tone == UpdatesTone.New) Palette.Champagne else OkGreen
    Canvas(Modifier.size(d.px(64f))) {
        drawCircle(color.copy(alpha = 0.14f))
        drawCircle(color.copy(alpha = 0.6f), style = Stroke(d.stroke(2f)))
        val s = size.width
        val stroke = Stroke(width = s * 0.06f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        if (tone == UpdatesTone.New) {
            path.moveTo(s * .5f, s * .28f); path.lineTo(s * .5f, s * .64f)
            path.moveTo(s * .36f, s * .5f); path.lineTo(s * .5f, s * .64f); path.lineTo(s * .64f, s * .5f)
            path.moveTo(s * .33f, s * .74f); path.lineTo(s * .67f, s * .74f)
        } else {
            path.moveTo(s * .32f, s * .52f); path.lineTo(s * .45f, s * .65f); path.lineTo(s * .69f, s * .38f)
        }
        drawPath(path, color, style = stroke)
    }
}

/** Thin line icons drawn in code (24-unit grid), no image assets. */
@Composable
internal fun SettingsGlyph(icon: SettingsIcon, color: Color, modifier: Modifier) {
    Canvas(modifier) { drawGlyph(icon, color) }
}

private fun DrawScope.drawGlyph(icon: SettingsIcon, color: Color) {
    val u = size.width / 24f
    val stroke = Stroke(width = 1.7f * u, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun rr(x: Float, y: Float, w: Float, h: Float, r: Float) = drawRoundRect(
        color, Offset(x * u, y * u), Size(w * u, h * u), CornerRadius(r * u), style = stroke,
    )
    fun line(vararg pts: Float) {
        val p = Path()
        p.moveTo(pts[0] * u, pts[1] * u)
        var i = 2
        while (i < pts.size) { p.lineTo(pts[i] * u, pts[i + 1] * u); i += 2 }
        drawPath(p, color, style = stroke)
    }
    when (icon) {
        SettingsIcon.Apps -> {
            rr(3f, 3f, 7.5f, 7.5f, 2f); rr(13.5f, 3f, 7.5f, 7.5f, 2f)
            rr(3f, 13.5f, 7.5f, 7.5f, 2f); rr(13.5f, 13.5f, 7.5f, 7.5f, 2f)
        }
        SettingsIcon.Wallpaper -> {
            rr(3f, 4f, 18f, 16f, 3f)
            line(3f, 16f, 8f, 11f, 12f, 15f, 15f, 12f, 21f, 18f)
            drawCircle(color, 1.6f * u, Offset(16f * u, 9f * u), style = stroke)
        }
        SettingsIcon.Greeting -> {
            line(4f, 18f, 20f, 18f)
            drawArc(color, 180f, 180f, false, Offset(7f * u, 13f * u), Size(10f * u, 10f * u), style = stroke)
            line(12f, 6f, 12f, 9f); line(5.2f, 9.6f, 7.2f, 11.2f); line(18.8f, 9.6f, 16.8f, 11.2f)
        }
        SettingsIcon.Phone -> {
            rr(7f, 2.5f, 10f, 19f, 2.6f)
            line(11f, 18.5f, 13f, 18.5f)
        }
        SettingsIcon.Updates -> {
            drawArc(color, -45f, 315f, false, Offset(4f * u, 4f * u), Size(16f * u, 16f * u), style = stroke)
            line(20f, 4f, 20f, 8.5f, 15.5f, 8.5f)
        }
        SettingsIcon.About -> {
            drawCircle(color, 9f * u, Offset(12f * u, 12f * u), style = stroke)
            line(12f, 11f, 12f, 16.5f)
            drawCircle(color, 0.9f * u, Offset(12f * u, 7.8f * u))
        }
    }
}
