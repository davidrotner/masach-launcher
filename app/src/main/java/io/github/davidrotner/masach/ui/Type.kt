package io.github.davidrotner.masach.ui

import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import io.github.davidrotner.masach.R

/** Noto Sans Hebrew for UI text, Noto Sans Light for the clock digits. Both are OFL. */
val HebrewFont = FontFamily(
    Font(R.font.noto_sans_hebrew_light, FontWeight.Light),
    Font(R.font.noto_sans_hebrew_regular, FontWeight.Normal),
    Font(R.font.noto_sans_hebrew_medium, FontWeight.Medium),
)

val ClockFont = FontFamily(
    Font(R.font.noto_sans_light, FontWeight.Light),
)
