package io.github.davidrotner.masach.util

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.unit.Dp
import androidx.core.graphics.PathParser

/**
 * The category glyphs from the approved reference, with `screen` replaced by a
 * neutral monitor fallback. They are drawn as stroked paths, so they stay sharp
 * at any size and cost one draw call each. No third-party logos, by design.
 */
object Glyphs {

    private val paths = HashMap<String, Path>()

    private val data: Map<String, List<String>> = mapOf(
        "film" to listOf(
            "M6 3h12a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2z",
            "M4 8h3m-3 8h3m10-8h3m-3 8h3M10 9l5 3-5 3z",
        ),
        "layers" to listOf(
            "m12 3 9 5-9 5-9-5 9-5Zm-9 9 9 5 9-5M3 16l9 5 9-5",
        ),
        "screen" to listOf(
            "M5 4h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
            "M12 16v4M8 20h8",
        ),
        "music" to listOf(
            "M9 18V6l10-2v12M9 9l10-2",
            "M9 18a3 2.4 0 1 1-6 0 3 2.4 0 1 1 6 0",
            "M19 16a3 2.4 0 1 1-6 0 3 2.4 0 1 1 6 0",
        ),
        "folder" to listOf(
            "M3 6a2 2 0 0 1 2-2h5l3 3h6a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2Z",
            "m10 11 5 3-5 3z",
        ),
        "tv" to listOf(
            "M6 4h12a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
            "M8 21h8m-4-4v4m-2-13 5 3-5 3z",
        ),
        "globe" to listOf(
            "M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0",
            "M17 12a5 9 0 0 1-10 0 5 9 0 0 1 10 0",
            "M3 12h18M5 7h14M5 17h14",
        ),
        "gear" to listOf(
            "M15 12a3 3 0 1 1-6 0 3 3 0 1 1 6 0",
            "m10 3-1 3-3 1-3 3 2 2-1 4 3 2 3-1 2 4 3-2 1-3 4-1v-4l-3-1-1-3-3 1-3-3z",
        ),
        "generic" to listOf(
            "M6 4h12a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z",
            "M13 12a1 1 0 1 1-2 0 1 1 0 1 1 2 0",
        ),
    )

    fun path(name: String): List<Path> {
        val key = if (data.containsKey(name)) name else "generic"
        return data.getValue(key).map { d ->
            paths.getOrPut(d) {
                PathParser.createPathFromPathData(d)?.asComposePath() ?: Path()
            }
        }
    }
}

@Composable
fun Glyph(
    name: String,
    size: Dp,
    color: Color,
    modifier: Modifier = Modifier,
    strokeWidth: Float = 1.55f,
) {
    val shapes = remember(name) { Glyphs.path(name) }
    Canvas(modifier.size(size)) {
        val scale = this.size.minDimension / 24f
        withTransform({ scale(scale, scale, pivot = Offset.Zero) }) {
            shapes.forEach { path ->
                drawPath(
                    path = path,
                    color = color,
                    style = Stroke(
                        width = strokeWidth,
                        cap = StrokeCap.Round,
                        join = StrokeJoin.Round,
                    ),
                )
            }
        }
    }
}
