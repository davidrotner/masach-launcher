package io.github.davidrotner.masach.ui

import androidx.compose.runtime.Composable

/**
 * No Material theme on purpose. The screen is fully specified by its own
 * tokens, and every Material class we do not load is cold-start time we keep.
 */
@Composable
fun MasachTheme(content: @Composable () -> Unit) {
    content()
}
