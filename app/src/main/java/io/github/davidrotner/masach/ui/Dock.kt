package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.davidrotner.masach.data.AppsRepository
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.util.Glyph

private val DockEase = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)

/**
 * Frosted dock: a warm translucent gradient with a hairline border, eight app
 * slots. Not a real backdrop blur — on this hardware a live blur is the most
 * expensive thing on the screen and it is invisible over the scrim anyway.
 */
@Composable
fun AppDock(
    apps: List<AppEntry>,
    focusedIndex: Int,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radius = d.px(48f)
    val radiusPx = with(density) { radius.toPx() }
    val shape = RoundedCornerShape(radius)

    Box(
        modifier = modifier
            .shadow(elevation = d.px(15f), shape = shape, clip = false)
            .drawBehind {
                drawRoundRect(
                    brush = Brush.linearGradient(
                        0f to Color(0x31B7B1B4),
                        0.55f to Color(0x1AB2A3A5),
                        1f to Color(0x24CDC3C8),
                        start = Offset.Zero,
                        end = Offset(size.width, size.height),
                    ),
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = Color(0x40F6E5D4),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(d.stroke(1f)),
                )
            }
            .padding(horizontal = d.px(18f), vertical = d.px(12f))
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(d.px(6f)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            apps.forEachIndexed { index, app ->
                DockItem(
                    app = app,
                    focused = focused && index == focusedIndex,
                )
            }
            repeat((AppsRepository.DOCK_SLOTS - apps.size).coerceAtLeast(0)) {
                Spacer(Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun RowScope.DockItem(app: AppEntry, focused: Boolean) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radius = d.px(34f)
    val radiusPx = with(density) { radius.toPx() }
    val shape = RoundedCornerShape(radius)

    val scale by animateFloatAsState(
        targetValue = if (focused) 1.075f else 1f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = DockEase),
        label = "dockScale",
    )
    val lift by animateFloatAsState(
        targetValue = if (focused) -5f else 0f,
        animationSpec = tween(Motion.DOCK_FOCUS_MS, easing = DockEase),
        label = "dockLift",
    )

    Column(
        modifier = Modifier
            .weight(1f)
            .height(d.px(120f))
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationY = with(density) { d.px(lift).toPx() }
            }
            .drawBehind {
                if (focused) {
                    drawRoundRect(
                        color = Color(0x2EF3B77D),
                        topLeft = Offset(-3f, -3f),
                        size = Size(size.width + 6f, size.height + 6f),
                        cornerRadius = CornerRadius(radiusPx + 3f),
                        style = Stroke(6f),
                    )
                    drawRoundRect(
                        color = Color(0x14F3B77D),
                        topLeft = Offset(-6f, -6f),
                        size = Size(size.width + 12f, size.height + 12f),
                        cornerRadius = CornerRadius(radiusPx + 6f),
                        style = Stroke(12f),
                    )
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            0f to Color(0x40F7D9B3),
                            0.45f to Color(0x29C48F5D),
                            1f to Color(0x53F9D3A2),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                        ),
                        cornerRadius = CornerRadius(radiusPx),
                    )
                    drawRoundRect(
                        color = Color(0xFFFFF3DF),
                        cornerRadius = CornerRadius(radiusPx),
                        style = Stroke(d.stroke(3f)),
                    )
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Glyph(
            name = app.glyph,
            size = d.px(48f),
            color = if (focused) Color.White else Palette.Text,
        )
        Spacer(Modifier.height(d.px(11f)))
        Text(
            text = app.label,
            color = if (focused) Color.White else Palette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(25f),
                lineHeight = d.sp(28f),
                fontWeight = FontWeight.Normal,
            ),
        )
    }
}
