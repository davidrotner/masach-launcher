package io.github.davidrotner.masach.model

import androidx.compose.runtime.Immutable

/**
 * A wallpaper in the carousel. [background] and [thumb] are asset paths.
 * Order matters: index 2 is the one the approved reference ships with.
 */
@Immutable
data class Wallpaper(
    val id: String,
    val title: String,
    val subtitle: String,
    val background: String,
    val thumb: String,
)

/**
 * One launchable app in the dock.
 * [glyph] is a key into [io.github.davidrotner.masach.util.Glyphs], never a service logo.
 */
@Immutable
data class AppEntry(
    val packageName: String,
    val activityName: String,
    val label: String,
    val glyph: String,
    val systemSettings: Boolean = false,
)
