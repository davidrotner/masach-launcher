package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.data.Wallpapers

private val RailEase = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)

/**
 * The wallpaper carousel. Selection and focus are driven by [selected] and
 * [focused]; the row never scrolls, because five cards always fit.
 */
@Composable
fun WallpaperRail(
    thumbs: List<ImageBitmap?>,
    selected: Int,
    focused: Boolean,
    applied: Int,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(d.px(24f)),
    ) {
        Wallpapers.all.forEachIndexed { index, wallpaper ->
            val active = index == selected
            val grow by animateFloatAsState(
                targetValue = if (active) 1.3f else 1f,
                animationSpec = tween(Motion.RAIL_GROW_MS, easing = RailEase),
                label = "grow",
            )
            SceneCard(
                bitmap = thumbs.getOrNull(index),
                active = active,
                focused = focused && active,
                applied = index == applied,
                modifier = Modifier
                    .weight(grow)
                    .height(d.px(174f)),
            )
        }
    }
}

@Composable
private fun SceneCard(
    bitmap: ImageBitmap?,
    active: Boolean,
    focused: Boolean,
    applied: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val shape = RoundedCornerShape(d.px(27f))
    val radiusPx = with(density) { d.px(27f).toPx() }

    val scale by animateFloatAsState(
        targetValue = if (active) 1.045f else 1f,
        animationSpec = tween(Motion.FOCUS_SCALE_MS, easing = RailEase),
        label = "sceneScale",
    )
    val lift by animateFloatAsState(
        targetValue = if (active) -3f else 0f,
        animationSpec = tween(Motion.FOCUS_SCALE_MS, easing = RailEase),
        label = "sceneLift",
    )

    Box(modifier) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationY = with(density) { d.px(lift).toPx() }
                    alpha = if (active) 1f else 0.83f
                }
        ) {
            if (bitmap != null) {
                Image(
                    bitmap = bitmap,
                    contentDescription = null,
                    modifier = Modifier
                        .fillMaxSize()
                        .shadow(
                            elevation = d.px(7f),
                            shape = shape,
                            clip = false,
                            ambientColor = Color(0x40000000),
                            spotColor = Color(0x40000000),
                        )
                        .clip(shape),
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.High,
                )
            } else {
                Box(Modifier.fillMaxSize().background(Color(0xFF1D1B20), shape))
            }

            val borderWidth = when {
                focused -> d.px(4f)
                active -> d.px(2f)
                else -> d.px(1f)
            }
            val borderColor = when {
                focused -> Palette.Focus
                active -> Color(0x65FFFFFF)
                else -> Color(0x30FFFFFF)
            }
            Box(
                Modifier
                    .matchParentSize()
                    .drawBehind {
                        if (focused) {
                            drawRoundRect(
                                color = Color(0x2EF4BD78),
                                topLeft = Offset(-4f, -4f),
                                size = Size(size.width + 8f, size.height + 8f),
                                cornerRadius = CornerRadius(radiusPx + 4f),
                                style = Stroke(8f),
                            )
                            drawRoundRect(
                                color = Color(0x14F4BD78),
                                topLeft = Offset(-8f, -8f),
                                size = Size(size.width + 16f, size.height + 16f),
                                cornerRadius = CornerRadius(radiusPx + 8f),
                                style = Stroke(16f),
                            )
                        }
                    }
                    .border(borderWidth, borderColor, shape)
            )
        }

        // Soft reflection: the bottom strip of the card, mirrored and faded.
        if (bitmap != null) {
            Image(
                bitmap = bitmap,
                contentDescription = null,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(d.px(52f))
                    .offset(y = d.px(179f))
                    .graphicsLayer {
                        compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                        alpha = 0.15f
                    }
                    .drawWithContent {
                        drawContent()
                        drawRect(
                            brush = Brush.verticalGradient(
                                0f to Color.White,
                                1f to Color.Transparent,
                            ),
                            blendMode = BlendMode.DstIn,
                        )
                    }
                    .graphicsLayer { scaleY = -1f },
                contentScale = ContentScale.Crop,
                alignment = Alignment.BottomCenter,
                filterQuality = FilterQuality.Low,
            )
        }

        if (applied) {
            Row(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = d.px(14f), bottom = d.px(12f))
                    .background(Color(0xB5221C20), RoundedCornerShape(d.px(20f)))
                    .padding(horizontal = d.px(12f), vertical = d.px(6f)),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(d.px(6f)),
            ) {
                SelectedCheck(d.px(16f))
                Text(
                    text = stringRes(R.string.cd_selected),
                    color = Color.White,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(19f),
                        fontWeight = FontWeight.Normal,
                    ),
                )
            }
        }
    }
}

@Composable
private fun SelectedCheck(size: androidx.compose.ui.unit.Dp) {
    androidx.compose.foundation.Canvas(Modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(w * 0.12f, h * 0.55f)
            lineTo(w * 0.38f, h * 0.80f)
            lineTo(w * 0.90f, h * 0.20f)
        }
        drawPath(
            path = path,
            color = Color.White,
            style = Stroke(
                width = h * 0.14f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round,
            ),
        )
    }
}

@Composable
fun PageDots(selected: Int, modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(d.px(10f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(Wallpapers.all.size) { index ->
            val active = index == selected
            val width by animateFloatAsState(
                targetValue = if (active) 38f else 12f,
                animationSpec = tween(250),
                label = "dotWidth",
            )
            Box(
                Modifier
                    .width(d.px(width))
                    .height(d.px(9f))
                    .background(
                        color = if (active) Color(0xFFFFF0D8) else Color(0x5CF2DED8),
                        shape = RoundedCornerShape(d.px(9f)),
                    )
            )
        }
    }
}
