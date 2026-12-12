package io.github.davidrotner.masach.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.util.HebrewDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

@Composable
fun stringRes(@StringRes id: Int): String = LocalContext.current.getString(id)

/**
 * Clock + Hebrew date, refreshed at most once a minute. The pair only changes
 * state when the rendered strings differ, so a tick does not recompose anything.
 */
@Composable
fun rememberNow(): Pair<String, String> {
    var value by remember { mutableStateOf(HebrewDate.time() to HebrewDate.date()) }
    LaunchedEffect(Unit) {
        while (isActive) {
            val next = HebrewDate.time() to HebrewDate.date()
            if (next != value) value = next
            delay(10_000)
        }
    }
    return value
}

/**
 * Bottom scrim: a bottom fade, a heavy wash from the physical right (RTL start)
 * and a soft top-left corner. One draw pass, no blur.
 */
@Composable
fun Scrim() {
    Box(
        Modifier
            .fillMaxSize()
            .drawWithCache {
                val bottom = Brush.verticalGradient(
                    0f to Color(0xFF141219),
                    0.13f to Color(0xF0171419),
                    0.30f to Color(0xB819171C),
                    0.63f to Color(0x00191719),
                    1f to Color(0x00191719),
                    startY = size.height,
                    endY = 0f,
                )
                val side = Brush.horizontalGradient(
                    0f to Color(0xCF13131A),
                    0.27f to Color(0x5C141318),
                    0.55f to Color(0x00141318),
                    1f to Color(0x00141318),
                    startX = size.width,
                    endX = 0f,
                )
                val corner = Brush.linearGradient(
                    0f to Color(0x94141319),
                    0.35f to Color(0x00141319),
                    start = Offset.Zero,
                    end = Offset(size.width, size.height),
                )
                onDrawBehind {
                    drawRect(bottom)
                    drawRect(side)
                    drawRect(corner)
                }
            }
    )
}

@Composable
fun ClockBlock(modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val now = rememberNow()
    val clockShadow = Shadow(
        color = Color(0x50171419),
        offset = Offset(0f, with(density) { d.px(2f).toPx() }),
        blurRadius = with(density) { d.px(16f).toPx() },
    )
    Column(modifier, horizontalAlignment = Alignment.End) {
        Text(
            text = now.first,
            color = Palette.Text,
            maxLines = 1,
            style = TextStyle(
                fontFamily = ClockFont,
                fontSize = d.sp(104f),
                lineHeight = d.sp(102f),
                fontWeight = FontWeight.Light,
                letterSpacing = d.sp(-5f),
                fontFeatureSettings = "tnum",
                shadow = clockShadow,
            ),
            textAlign = TextAlign.End,
        )
        Spacer(Modifier.height(d.px(17f)))
        Text(
            text = now.second,
            color = Palette.Text,
            maxLines = 1,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(27f),
                lineHeight = d.sp(34f),
                fontWeight = FontWeight.Normal,
                shadow = clockShadow,
            ),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
fun Brand(modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    Column(modifier) {
        Text(
            text = "מסך",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(46f),
                lineHeight = d.sp(52f),
                fontWeight = FontWeight.Light,
                letterSpacing = d.sp(-1f),
            ),
        )
        Spacer(Modifier.height(d.px(12f)))
        Box(
            Modifier
                .width(d.px(43f))
                .height(d.px(3f))
                .background(Palette.Champagne, RoundedCornerShape(d.px(2.5f)))
        )
    }
}

@Composable
fun Hero(
    title: String,
    subtitle: String,
    isCurrent: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val heroShadow = Shadow(
        color = Color(0x80171419),
        offset = Offset(0f, with(density) { d.px(2f).toPx() }),
        blurRadius = with(density) { d.px(24f).toPx() },
    )
    Column(modifier) {
        Text(
            text = stringRes(R.string.hero_eyebrow),
            color = Palette.Eyebrow,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(26f),
                lineHeight = d.sp(34f),
                fontWeight = FontWeight.Normal,
            ),
        )
        Spacer(Modifier.height(d.px(13f)))
        Text(
            text = title,
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(70f),
                lineHeight = d.sp(80f),
                fontWeight = FontWeight.Medium,
                letterSpacing = d.sp(-1.2f),
                shadow = heroShadow,
            ),
            textAlign = TextAlign.Start,
        )
        Spacer(Modifier.height(d.px(13f)))
        Text(
            text = subtitle,
            color = Palette.HeroBody,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(31f),
                lineHeight = d.sp(46f),
                fontWeight = FontWeight.Normal,
                shadow = heroShadow,
            ),
            textAlign = TextAlign.Start,
        )
        Spacer(Modifier.height(d.px(26f)))
        ApplyPill(
            label = stringRes(if (isCurrent) R.string.wallpaper_current else R.string.wallpaper_choose),
        )
    }
}

@Composable
private fun ApplyPill(label: String) {
    val d = LocalDesign.current
    val shape = RoundedCornerShape(d.px(40f))
    Row(
        modifier = Modifier
            .shadow(elevation = d.px(6f), shape = shape, clip = false)
            .background(Palette.ApplyBg, shape)
            .padding(horizontal = d.px(30f), vertical = d.px(15f)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.px(15f)),
    ) {
        CheckGlyph(d.px(24f))
        Text(
            text = label,
            color = Palette.ApplyFg,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(25f),
                lineHeight = d.sp(28f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
fun HintBar(modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    val items = listOf(
        "◀ ▶" to stringRes(R.string.hint_nav),
        "OK" to stringRes(R.string.hint_ok),
        "↩" to stringRes(R.string.hint_back),
    )
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.px(22f)),
    ) {
        items.forEachIndexed { index, item ->
            if (index > 0) {
                Box(
                    Modifier
                        .width(d.px(1f))
                        .height(d.px(20f))
                        .background(Color(0x44FFFFFF))
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(d.px(7f))) {
                Text(
                    text = item.first,
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(20f),
                        fontWeight = FontWeight.Normal,
                    ),
                )
                Text(
                    text = item.second,
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(20f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

@Composable
fun StatusLabel(modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    Text(
        text = stringRes(R.string.status_home),
        color = Palette.HintText.copy(alpha = 0.8f),
        modifier = modifier,
        style = TextStyle(
            fontFamily = HebrewFont,
            fontSize = d.sp(20f),
            fontWeight = FontWeight.Normal,
        ),
    )
}

@Composable
fun Toast(message: String, modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    val shape = RoundedCornerShape(d.px(28f))
    Box(
        modifier
            .background(Palette.ToastBg, shape)
            .drawWithCache {
                onDrawBehind {
                    drawRoundRect(
                        color = Palette.ToastBorder,
                        style = Stroke(d.stroke(1f)),
                        cornerRadius = CornerRadius(d.px(28f).toPx()),
                    )
                }
            }
            .padding(horizontal = d.px(30f), vertical = d.px(16f))
    ) {
        Text(
            text = message,
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(25f),
                lineHeight = d.sp(30f),
                fontWeight = FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun CheckGlyph(size: Dp) {
    Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = Path().apply {
            moveTo(w * 0.16f, h * 0.53f)
            lineTo(w * 0.40f, h * 0.78f)
            lineTo(w * 0.86f, h * 0.24f)
        }
        drawPath(
            path = path,
            color = Palette.ApplyFg,
            style = Stroke(
                width = h * 0.1f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}
