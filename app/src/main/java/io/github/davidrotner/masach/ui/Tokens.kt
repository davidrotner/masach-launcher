package io.github.davidrotner.masach.ui

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Tokens taken 1:1 from the approved reference (docs/design/round2).
 * All numbers are in 1920x1080 pixels; [Design] converts them to dp/sp for the
 * current window, so the same values hold at 720p, 1080p and 4K.
 */
object Palette {
    val Base = Color(0xFF26242A)
    val Text = Color(0xFFFFF8F0)
    val Eyebrow = Color(0xFFE8DACB)
    val HeroBody = Color(0xFFF3E9DF)
    val Champagne = Color(0xFFE8BD90)
    val Focus = Color(0xFFFFF2DC)
    val ApplyBg = Color(0xFFF5E9D8)
    val ApplyFg = Color(0xFF2A251F)
    val HintText = Color(0xFFE3D9D1)
    val DockBorder = Color(0x40F6E5D4)
    val ToastBg = Color(0xEF292328)
    val ToastBorder = Color(0x33FFFFFF)
}

/**
 * The design canvas is 960x540 dp (that is 1920x1080 px on a 320dpi TV).
 * [scale] is 1.0 on the target panel and differs only on unusual densities.
 */
@Immutable
class Design(val scale: Float = 1f) {

    /** 1920x1080 design pixels -> dp. */
    fun px(value: Float): Dp = (value * 0.5f * scale).dp

    /** 1920x1080 design pixels -> scalable text size. */
    fun sp(value: Float): TextUnit = (value * 0.5f * scale).sp

    /** Raw pixel value for Canvas strokes, already scaled. */
    fun stroke(value: Float): Float = value * scale
}

val LocalDesign = staticCompositionLocalOf { Design() }

object Motion {
    const val BACKGROUND_FADE_MS = 520
    const val FOCUS_SCALE_MS = 260
    const val DOCK_FOCUS_MS = 220
    const val RAIL_GROW_MS = 300
    const val BLUR_FADE_MS = 320
    const val APPLY_TOAST_MS = 1800L
}
