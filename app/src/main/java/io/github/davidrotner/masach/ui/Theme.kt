package io.github.davidrotner.masach.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
fun MasachTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Palette.Champagne,
            background = Palette.Base,
            surface = Palette.Base,
            onBackground = Palette.Text,
            onSurface = Palette.Text,
        ),
        content = content,
    )
}

/** Kept here so the Compose tooling previews have a colour to fall back to. */
val Transparent = Color(0x00000000)
