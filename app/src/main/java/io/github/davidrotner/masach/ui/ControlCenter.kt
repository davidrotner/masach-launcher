package io.github.davidrotner.masach.ui

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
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
import io.github.davidrotner.masach.data.SystemMetrics

private val PanelEase = CubicBezierEasing(0.2f, 0.75f, 0.2f, 1f)

internal const val ControlColumns = 5
internal const val ControlCardCount = 11

data class ControlCard(
    val label: String,
    val value: String,
    val detail: String,
    val action: String?,
)

/**
 * MENU panel. Same glass as the dock, one action per card. Everything on it is
 * either read-only or our own state; see SystemMetrics for what is deliberately
 * not attempted. The grid wraps the appended pairing card into a third row
 * without moving the original ten card indexes.
 */
@Composable
fun ControlCenter(
    visible: Boolean,
    cards: List<ControlCard>,
    focusedIndex: Int,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radius = d.px(48f)
    val radiusPx = with(density) { radius.toPx() }
    val shape = RoundedCornerShape(radius)

    val appear by animateFloatAsState(
        targetValue = if (visible) 1f else 0f,
        animationSpec = tween(220, easing = PanelEase),
        label = "panel",
    )
    if (appear <= 0.001f) return

    Box(
        modifier
            .fillMaxSize()
            .graphicsLayer { alpha = appear }
    ) {
        // dim the home behind the panel
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xE0100E14))
        )

        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = d.px(115f))
                .fillMaxWidth()
                .height(d.px(700f))
                .padding(horizontal = d.px(104f))
                .graphicsLayer { translationY = (1f - appear) * with(density) { d.px(40f).toPx() } }
                .shadow(elevation = d.px(24f), shape = shape, clip = false)
                .drawBehind {
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            0f to Color(0xF21C1922),
                            0.55f to Color(0xF2201D27),
                            1f to Color(0xF226222C),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                        ),
                        cornerRadius = CornerRadius(radiusPx),
                    )
                    drawRoundRect(
                        color = Color(0x4DF6E5D4),
                        cornerRadius = CornerRadius(radiusPx),
                        style = Stroke(d.stroke(1f)),
                    )
                }
                .padding(horizontal = d.px(40f), vertical = d.px(34f))
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    T(
                        text = "מרכז שליטה",
                        color = Palette.Text,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(38f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    T(
                        text = "BACK לסגירה · OK להפעלה",
                        color = Palette.HintText.copy(alpha = 0.7f),
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(18f),
                        ),
                    )
                }
                Spacer(Modifier.height(d.px(34f)))
                Column(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(d.px(20f)),
                ) {
                    cards.chunked(ControlColumns).forEachIndexed { rowIndex, rowCards ->
                        Row(
                            Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(d.px(20f)),
                        ) {
                            rowCards.forEachIndexed { columnIndex, card ->
                                val index = rowIndex * ControlColumns + columnIndex
                                ControlTile(
                                    card = card,
                                    focused = index == focusedIndex,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                            repeat(ControlColumns - rowCards.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ControlTile(card: ControlCard, focused: Boolean, modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val radius = d.px(28f)
    val radiusPx = with(density) { radius.toPx() }
    val shape = RoundedCornerShape(radius)

    val scale by animateFloatAsState(
        targetValue = if (focused) 1.03f else 1f,
        animationSpec = tween(200, easing = PanelEase),
        label = "tile",
    )

    Column(
        modifier = modifier
            .fillMaxHeight()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .drawBehind {
                if (focused) {
                    drawRoundRect(
                        color = Color(0x2EF3B77D),
                        topLeft = Offset(-3f, -3f),
                        size = Size(size.width + 6f, size.height + 6f),
                        cornerRadius = CornerRadius(radiusPx + 3f),
                        style = Stroke(6f),
                    )
                }
                drawRoundRect(color = Color(0x660C1320), cornerRadius = CornerRadius(radiusPx))
                drawRoundRect(
                    color = if (focused) Color(0xFFFFF3DF) else Color(0x1FFFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(3f) else d.stroke(1f)),
                )
            }
            .padding(horizontal = d.px(22f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        T(
            text = card.label,
            color = Palette.HintText.copy(alpha = 0.8f),
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
            ),
        )
        Column(
            Modifier.weight(1f),
            verticalArrangement = Arrangement.Center,
        ) {
            T(
                text = card.value,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = ClockFont,
                    fontSize = d.sp(72f),
                    lineHeight = d.sp(70f),
                    fontWeight = FontWeight.Light,
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(Modifier.height(d.px(6f)))
            T(
                text = card.detail,
                color = Palette.HintText.copy(alpha = 0.62f),
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(20f),
                ),
            )
        }
        T(
            text = card.action.orEmpty(),
            color = if (focused) Palette.Champagne else Palette.HintText.copy(alpha = 0.32f),
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

/** Full-screen key inspector: every remote button, with its raw code. */
@Composable
fun RemoteTestOverlay(
    visible: Boolean,
    lastKey: String,
    lastCode: Int,
    lastScan: Int,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    val d = LocalDesign.current
    Box(
        modifier
            .fillMaxSize()
            .background(Color(0xFC0A0910))
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = d.px(104f), vertical = d.px(70f)),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            T(
                text = "בדיקת שלט",
                color = Palette.HintText.copy(alpha = 0.7f),
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
            )
            Spacer(Modifier.height(d.px(18f)))
            T(
                text = lastKey.ifBlank { "לחץ על מקש" },
                color = Palette.Text,
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(72f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(16f)))
            T(
                text = if (lastCode >= 0) "keyCode $lastCode · scanCode $lastScan" else "",
                color = Palette.Champagne,
                style = TextStyle(
                    fontFamily = ClockFont,
                    fontSize = d.sp(30f),
                    fontFeatureSettings = "tnum",
                ),
            )
            Spacer(Modifier.height(d.px(40f)))
            T(
                text = "BACK לסגירה",
                color = Palette.HintText.copy(alpha = 0.5f),
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(20f)),
            )
        }
    }
}

/** Formats the values the panel shows. Kept here so the UI has no logic. */
object ControlCards {

    fun build(
        snapshot: SystemMetrics.Snapshot,
        motionEnabled: Boolean,
        appCount: Int,
    ): List<ControlCard> = listOf(
        ControlCard(
            label = "זיכרון",
            value = "${snapshot.usedMemMb}",
            detail = "מתוך ${snapshot.totalMemMb} MB",
            action = if (android.os.Build.VERSION.SDK_INT >= 34) "ניהול יישומים" else "שחרר עומס",
        ),
        ControlCard(
            label = "אחסון",
            value = String.format(java.util.Locale.US, "%.1f", snapshot.freeStorageGb),
            detail = "מתוך ${snapshot.totalStorageGb.toInt()} GB פנויים",
            action = "הגדרות אחסון",
        ),
        ControlCard(
            label = "טמפרטורה",
            value = snapshot.temperatureC?.let { "${it.toInt()}°" } ?: "—",
            detail = if (snapshot.temperatureC == null) "לא זמין בקושחה הזו" else "מעלות צלזיוס",
            action = null,
        ),
        ControlCard(
            label = "תנועת רקע",
            value = if (motionEnabled) "פעיל" else "כבוי",
            detail = if (motionEnabled) "תנועה איטית ומלאה" else "מצב מהיר",
            action = if (motionEnabled) "כבה" else "הפעל",
        ),
        ControlCard(
            label = "בדיקת שלט",
            value = "$appCount",
            detail = "אפליקציות",
            action = "פתח בדיקה",
        ),
    )
}
