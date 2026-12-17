package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/*
 * One visual language for every full screen and prompt (owner-approved
 * sketch, 2026-12-17): the current wallpaper, pre-blurred and darkened, fully
 * opaque; a list on the right; a live preview on the left.
 */

internal val KitEase = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)

/** Soft green for "all good" states (up to date, connected). */
internal val KitOk = Color(0xFF9FD6A8)

/** Soft red for failures. */
internal val KitError = Color(0xFFFFB4A9)

/** Pre-blurred 320x180 copy of the current wallpaper, provided by Home. */
internal val LocalScreenBackdrop = compositionLocalOf<ImageBitmap?> { null }

/** Opaque blurred-wallpaper backdrop. Nothing of the home shows through. */
@Composable
internal fun ScreenBackdrop(modifier: Modifier = Modifier) {
    val image = LocalScreenBackdrop.current
    Box(modifier.fillMaxSize().background(Color(0xFF141217))) {
        if (image != null) {
            Image(
                image, null,
                Modifier.fillMaxSize().graphicsLayer { alpha = 0.42f },
                contentScale = ContentScale.Crop,
            )
        }
        // Darker on the list side (right) so text stays crisp.
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    0f to Color(0x660E0C10),
                    0.45f to Color(0x8C0E0C10),
                    1f to Color(0xD10E0C10),
                )
            )
        )
    }
}

/** Fade wrapper shared by all screens. */
@Composable
internal fun ScreenAppear(visible: Boolean, content: @Composable BoxScope.() -> Unit) {
    val appear by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = KitEase),
        label = "screen",
    )
    if (appear <= 0.001f) return
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = appear }, content = content)
}

/** List on the right (start in RTL), stage on the left. */
@Composable
internal fun ScreenFrame(
    title: String,
    crumb: String?,
    modifier: Modifier = Modifier,
    list: @Composable ColumnScope.() -> Unit,
    stage: @Composable ColumnScope.() -> Unit,
) {
    val d = LocalDesign.current
    Box(modifier.fillMaxSize()) {
        ScreenBackdrop()
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = d.px(120f))
                .padding(top = d.px(140f), bottom = d.px(100f)),
            horizontalArrangement = Arrangement.spacedBy(d.px(120f)),
        ) {
            Column(Modifier.width(d.px(640f))) {
                Row(Modifier.fillMaxWidth()) {
                    T(text = title, color = Palette.Eyebrow,
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
                    Spacer(Modifier.weight(1f))
                    if (crumb != null) {
                        T(text = crumb, color = Palette.Eyebrow.copy(alpha = 0.55f),
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
                    }
                }
                Spacer(Modifier.height(d.px(36f)))
                list()
            }
            Column(Modifier.weight(1f), content = stage)
        }
    }
}

/** One list row: icon, label, optional status at the far end. */
@Composable
internal fun ScreenRow(
    icon: SettingsIcon?,
    label: String,
    focused: Boolean,
    status: String? = null,
    dim: Boolean = false,
    dot: Boolean = false,
    leading: (@Composable () -> Unit)? = null,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radiusPx = with(density) { d.px(34f).toPx() }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.03f else 1f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = KitEase),
        label = "row",
    )
    val fg = if (focused) Palette.ApplyFg else Palette.Text
    Row(
        Modifier
            .fillMaxWidth()
            .height(d.px(100f))
            .graphicsLayer {
                scaleX = scale; scaleY = scale
                alpha = if (dim && !focused) 0.5f else 1f
            }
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
                    drawRoundRect(color = Palette.Focus, cornerRadius = CornerRadius(radiusPx),
                        style = Stroke(d.stroke(4f)))
                }
            }
            .padding(horizontal = d.px(30f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(d.px(22f)))
        } else if (icon != null) {
            SettingsGlyph(icon, if (focused) Palette.ApplyFg else Palette.Champagne, Modifier.size(d.px(42f)))
            Spacer(Modifier.width(d.px(26f)))
        }
        T(
            text = label,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(34f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Light,
            ),
        )
        if (status != null) {
            Spacer(Modifier.width(d.px(16f)))
            if (dot) {
                Box(Modifier.size(d.px(13f)).clip(CircleShape).background(KitOk))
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
    Spacer(Modifier.height(d.px(10f)))
}

internal enum class MarkTone { Ok, New, Error }

/** Eyebrow, big title (optionally with a small mark), body. */
@Composable
internal fun StageHeader(eyebrow: String, title: String, body: String, mark: MarkTone? = null) {
    val d = LocalDesign.current
    T(text = eyebrow, color = Palette.Eyebrow, style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
    Spacer(Modifier.height(d.px(14f)))
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (mark != null) {
            StatusMark(mark)
            Spacer(Modifier.width(d.px(22f)))
        }
        if (title.isNotEmpty()) {
            T(
                text = title,
                color = Palette.Text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(66f), fontWeight = FontWeight.Medium),
            )
        }
    }
    if (body.isNotEmpty()) {
        Spacer(Modifier.height(d.px(10f)))
        T(text = body, color = Palette.HeroBody.copy(alpha = 0.85f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f)))
    }
    Spacer(Modifier.height(d.px(40f)))
}

/** Small round mark: check, arrow down, or cross. */
@Composable
internal fun StatusMark(tone: MarkTone) {
    val d = LocalDesign.current
    val color = when (tone) {
        MarkTone.Ok -> KitOk
        MarkTone.New -> Palette.Champagne
        MarkTone.Error -> KitError
    }
    Canvas(Modifier.size(d.px(62f))) {
        drawCircle(color.copy(alpha = 0.14f))
        drawCircle(color.copy(alpha = 0.6f), style = Stroke(d.stroke(2f)))
        val s = size.width
        val stroke = Stroke(width = s * 0.06f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val path = Path()
        when (tone) {
            MarkTone.New -> {
                path.moveTo(s * .5f, s * .28f); path.lineTo(s * .5f, s * .64f)
                path.moveTo(s * .36f, s * .5f); path.lineTo(s * .5f, s * .64f); path.lineTo(s * .64f, s * .5f)
                path.moveTo(s * .33f, s * .74f); path.lineTo(s * .67f, s * .74f)
            }
            MarkTone.Ok -> {
                path.moveTo(s * .32f, s * .52f); path.lineTo(s * .45f, s * .65f); path.lineTo(s * .69f, s * .38f)
            }
            MarkTone.Error -> {
                path.moveTo(s * .36f, s * .36f); path.lineTo(s * .64f, s * .64f)
                path.moveTo(s * .64f, s * .36f); path.lineTo(s * .36f, s * .64f)
            }
        }
        drawPath(path, color, style = stroke)
    }
}

/** Pill button used in prompts and inline actions. */
@Composable
internal fun KitPill(label: String, focused: Boolean) {
    val d = LocalDesign.current
    Box(
        Modifier
            .clip(RoundedCornerShape(50))
            .background(if (focused) Palette.ApplyBg else Color(0x12FFFFFF))
            .drawBehind {
                if (focused) drawRoundRect(Palette.Focus, cornerRadius = CornerRadius(size.height / 2),
                    style = Stroke(d.stroke(4f)))
            }
            .padding(horizontal = d.px(56f), vertical = d.px(22f)),
    ) {
        T(
            text = label,
            color = if (focused) Palette.ApplyFg else Palette.HintText,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal),
        )
    }
}

/** Small centred card over the blurred backdrop, for yes/no prompts. */
@Composable
internal fun PromptCard(
    eyebrow: String,
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    val d = LocalDesign.current
    Box(modifier.fillMaxSize()) {
        ScreenBackdrop()
        Column(
            Modifier
                .align(Alignment.Center)
                .width(d.px(1100f))
                .clip(RoundedCornerShape(d.px(48f)))
                .background(Brush.linearGradient(listOf(Color(0xF7342D32), Color(0xFA1C191F))))
                .drawBehind {
                    drawRoundRect(Palette.DockBorder, cornerRadius = CornerRadius(d.px(48f).toPx()),
                        style = Stroke(1f))
                }
                .padding(horizontal = d.px(66f), vertical = d.px(56f)),
        ) {
            T(text = eyebrow, color = Palette.Eyebrow, style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
            Spacer(Modifier.height(d.px(10f)))
            T(text = title, color = Palette.Text,
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(58f), fontWeight = FontWeight.Medium))
            Spacer(Modifier.height(d.px(20f)))
            content()
        }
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
    fun circle(cx: Float, cy: Float, r: Float) = drawCircle(color, r * u, Offset(cx * u, cy * u), style = stroke)
    when (icon) {
        SettingsIcon.Apps -> {
            rr(3f, 3f, 7.5f, 7.5f, 2f); rr(13.5f, 3f, 7.5f, 7.5f, 2f)
            rr(3f, 13.5f, 7.5f, 7.5f, 2f); rr(13.5f, 13.5f, 7.5f, 7.5f, 2f)
        }
        SettingsIcon.Wallpaper -> {
            rr(3f, 4f, 18f, 16f, 3f)
            line(3f, 16f, 8f, 11f, 12f, 15f, 15f, 12f, 21f, 18f)
            circle(16f, 9f, 1.6f)
        }
        SettingsIcon.Greeting -> {
            line(4f, 18f, 20f, 18f)
            drawArc(color, 180f, 180f, false, Offset(7f * u, 13f * u), Size(10f * u, 10f * u), style = stroke)
            line(12f, 6f, 12f, 9f); line(5.2f, 9.6f, 7.2f, 11.2f); line(18.8f, 9.6f, 16.8f, 11.2f)
        }
        SettingsIcon.Phone -> { rr(7f, 2.5f, 10f, 19f, 2.6f); line(11f, 18.5f, 13f, 18.5f) }
        SettingsIcon.Updates -> {
            drawArc(color, -45f, 315f, false, Offset(4f * u, 4f * u), Size(16f * u, 16f * u), style = stroke)
            line(20f, 4f, 20f, 8.5f, 15.5f, 8.5f)
        }
        SettingsIcon.About -> {
            circle(12f, 12f, 9f); line(12f, 11f, 12f, 16.5f)
            drawCircle(color, 0.9f * u, Offset(12f * u, 7.8f * u))
        }
        SettingsIcon.Eye -> {
            val p = Path().apply {
                moveTo(2.5f * u, 12f * u)
                quadraticBezierTo(12f * u, 1f * u, 21.5f * u, 12f * u)
                quadraticBezierTo(12f * u, 23f * u, 2.5f * u, 12f * u)
            }
            drawPath(p, color, style = stroke); circle(12f, 12f, 3f)
        }
        SettingsIcon.EyeOff -> {
            val p = Path().apply {
                moveTo(2.5f * u, 12f * u)
                quadraticBezierTo(12f * u, 1f * u, 21.5f * u, 12f * u)
                quadraticBezierTo(12f * u, 23f * u, 2.5f * u, 12f * u)
            }
            drawPath(p, color, style = stroke); line(4f, 20f, 20f, 4f)
        }
        SettingsIcon.Check -> line(5f, 12.5f, 9.5f, 17f, 19f, 7.5f)
        SettingsIcon.Close -> { line(6f, 6f, 18f, 18f); line(18f, 6f, 6f, 18f) }
        SettingsIcon.Download -> { line(12f, 4f, 12f, 15f); line(7f, 10.5f, 12f, 15.5f, 17f, 10.5f); line(5f, 20f, 19f, 20f) }
        SettingsIcon.Move -> { line(4f, 12f, 20f, 12f); line(8f, 8f, 4f, 12f, 8f, 16f); line(16f, 8f, 20f, 12f, 16f, 16f) }
        SettingsIcon.Keyboard -> {
            rr(3f, 6f, 18f, 12f, 3f); line(8f, 14f, 16f, 14f)
            drawCircle(color, 0.9f * u, Offset(7f * u, 10f * u))
            drawCircle(color, 0.9f * u, Offset(12f * u, 10f * u))
            drawCircle(color, 0.9f * u, Offset(17f * u, 10f * u))
        }
        SettingsIcon.Doc -> { line(6f, 3f, 14f, 3f, 18f, 7f, 18f, 21f, 6f, 21f, 6f, 3f); line(14f, 3f, 14f, 7f, 18f, 7f); line(9f, 12f, 15f, 12f); line(9f, 16f, 15f, 16f) }
        SettingsIcon.Remote -> { rr(7f, 2.5f, 10f, 19f, 5f); circle(12f, 8f, 2.2f) }
        SettingsIcon.Wave -> {
            drawArc(color, 200f, 140f, false, Offset(3f * u, 6f * u), Size(18f * u, 14f * u), style = stroke)
            drawArc(color, 205f, 130f, false, Offset(6.5f * u, 10f * u), Size(11f * u, 9f * u), style = stroke)
            drawCircle(color, 1f * u, Offset(12f * u, 17f * u))
        }
        SettingsIcon.Plus -> { line(12f, 5f, 12f, 19f); line(5f, 12f, 19f, 12f) }
        SettingsIcon.Globe -> { circle(12f, 12f, 9f); line(3f, 12f, 21f, 12f); drawOval(color, Offset(8f * u, 3f * u), Size(8f * u, 18f * u), style = stroke) }
        SettingsIcon.Trash -> { line(4f, 7f, 20f, 7f); line(9f, 7f, 9f, 4f, 15f, 4f, 15f, 7f); line(6f, 7f, 7f, 20f, 17f, 20f, 18f, 7f) }
        SettingsIcon.Back -> line(9f, 6f, 15f, 12f, 9f, 18f)
        SettingsIcon.Open -> { rr(4f, 4f, 16f, 16f, 3f); line(10f, 9f, 15f, 9f, 15f, 14f); line(15f, 9f, 9f, 15f) }
    }
}

/**
 * Physical-remote approval (OK accepts once, Back declines). Only the remote
 * resolves it; the two pills just show which key does what.
 */
@Composable
internal fun ApprovalPrompt(
    eyebrow: String,
    title: String,
    detail: String,
    accept: String,
    description: String,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    PromptCard(
        eyebrow = eyebrow,
        title = title,
        modifier = modifier.androidxSemanticsDescription(description),
    ) {
        if (detail.isNotEmpty()) {
            T(
                text = detail,
                color = Palette.HeroBody.copy(alpha = 0.85f),
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f), lineHeight = d.sp(40f)),
            )
        }
        Spacer(Modifier.height(d.px(36f)))
        Row(horizontalArrangement = Arrangement.spacedBy(d.px(22f))) {
            KitPill("OK · $accept", focused = true)
            KitPill("חזרה · לא עכשיו", focused = false)
        }
    }
}

private fun Modifier.androidxSemanticsDescription(text: String): Modifier =
    this.then(Modifier.semantics { contentDescription = text })
