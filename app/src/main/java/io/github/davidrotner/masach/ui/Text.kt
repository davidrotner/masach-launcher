package io.github.davidrotner.masach.ui

import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow

/**
 * Text on top of [BasicText]. Material is deliberately not on the classpath:
 * this screen has two text weights and no ripples, and material3 alone pulled
 * a few hundred extra classes into cold start.
 */
@Composable
fun T(
    text: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    textAlign: TextAlign? = null,
) {
    var resolved = style
    if (color != Color.Unspecified) resolved = resolved.copy(color = color)
    if (textAlign != null) resolved = resolved.copy(textAlign = textAlign)
    BasicText(
        text = text,
        modifier = modifier,
        style = resolved,
        maxLines = maxLines,
        overflow = overflow,
    )
}
