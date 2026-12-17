package io.github.davidrotner.masach.ui

import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.data.ImageStore
import io.github.davidrotner.masach.data.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun appTint(tint: Color) = Brush.linearGradient(listOf(
    tint.copy(alpha = .66f), Color(0x77151723), tint.copy(alpha = .45f)
))

// One opaque texture per recent tint. Keep the previous texture visible while
// preparing a cache miss, and cancel stale work when focus changes.
@Composable
internal fun StaticHome(store: ImageStore, index: Int, tint: Color) {
    val path = Wallpapers.all[index].background
    val cache = remember(path) { LruCache<Color, ImageBitmap>(4) }
    var previous by remember { mutableStateOf<ImageBitmap?>(null) }
    val cached = cache.get(tint)
    LaunchedEffect(path, tint) {
        val next = cached ?: run {
            val source = store.blurred(path)?.asImageBitmap() ?: return@LaunchedEffect
            withContext(Dispatchers.Default) { composeHome(source, tint) }
                .also { cache.put(tint, it) }
        }
        previous = next
    }
    (cached ?: previous)?.let {
        Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

private fun composeHome(source: ImageBitmap, tint: Color): ImageBitmap {
    val output = ImageBitmap(source.width, source.height, hasAlpha = false)
    val size = Size(source.width.toFloat(), source.height.toFloat())
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(output), size) {
        drawImage(source)
        drawRect(appTint(tint))
        scrimBrushes(size.width, size.height).forEach { drawRect(it) }
    }
    output.prepareToDraw()
    return output
}
