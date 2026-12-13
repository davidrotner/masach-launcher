package io.github.davidrotner.masach.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Decodes wallpapers from assets and keeps a tiny cache.
 *
 * Memory budget: a 1280x720 ARGB bitmap is ~3.5MB. We never hold more than the
 * current wallpaper, the one being cross-faded in, and one blurred copy per
 * wallpaper (a 320x180 bitmap, ~230KB). Thumbnails are 380x214 (~0.3MB each).
 */
class ImageStore(context: Context) {

    private val assets = context.assets

    private val full = object : LruCache<String, Bitmap>(1) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val blurred = object : LruCache<String, Bitmap>(2) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }
    private val thumbs = object : LruCache<String, Bitmap>(6) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    private val lock = Mutex()

    suspend fun full(path: String): Bitmap? = cached(full, path) { decode(path) }

    suspend fun thumb(path: String): Bitmap? = cached(thumbs, path) { decode(path) }

    /**
     * Cached-or-decode on the calling thread. 380x214 is a ~3ms decode; it is
     * only used for the very first paint, before the full wallpaper is ready.
     */
    fun thumbNow(path: String): Bitmap? =
        thumbs.get(path) ?: decode(path)?.also { thumbs.put(path, it) }

    suspend fun blurred(path: String): Bitmap? = cached(blurred, path) {
        val source = cached(full, path) { decode(path) } ?: return@cached null
        boxBlur(scaleDown(source, 4), passes = 2, radius = 2)
    }

    private suspend fun cached(
        cache: LruCache<String, Bitmap>,
        key: String,
        produce: suspend () -> Bitmap?,
    ): Bitmap? {
        cache.get(key)?.let { return it }
        val loaded = withContext(Dispatchers.IO) { produce() } ?: return null
        lock.withLock { cache.get(key)?.let { return it } }
        cache.put(key, loaded)
        return loaded
    }

    private fun decode(path: String): Bitmap? = runCatching {
        assets.open(path).use { BitmapFactory.decodeStream(it) }
    }.getOrNull()

    private fun scaleDown(source: Bitmap, factor: Int): Bitmap {
        val w = (source.width / factor).coerceAtLeast(1)
        val h = (source.height / factor).coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }

    /**
     * Separable box blur. Runs once per wallpaper on a 320x180 bitmap, so the
     * cost is a few milliseconds and it never touches the render loop.
     */
    private fun boxBlur(source: Bitmap, passes: Int, radius: Int): Bitmap {
        val w = source.width
        val h = source.height
        val src = IntArray(w * h)
        source.getPixels(src, 0, w, 0, 0, w, h)
        var a = src
        var b = IntArray(w * h)
        repeat(passes) {
            blurPass(a, b, w, h, radius, horizontal = true)
            blurPass(b, a, w, h, radius, horizontal = false)
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(a, 0, w, 0, 0, w, h)
        return out
    }

    private fun blurPass(
        src: IntArray,
        dst: IntArray,
        w: Int,
        h: Int,
        radius: Int,
        horizontal: Boolean,
    ) {
        val span = radius * 2 + 1
        val outer = if (horizontal) h else w
        val inner = if (horizontal) w else h
        for (o in 0 until outer) {
            var r = 0
            var g = 0
            var b = 0
            var count = 0
            for (i in -radius..radius) {
                val x = i.coerceIn(0, inner - 1)
                val c = if (horizontal) src[o * w + x] else src[x * w + o]
                r += (c shr 16) and 0xFF
                g += (c shr 8) and 0xFF
                b += c and 0xFF
                count++
            }
            for (i in 0 until inner) {
                val color = (0xFF shl 24) or ((r / count) shl 16) or ((g / count) shl 8) or (b / count)
                if (horizontal) dst[o * w + i] = color else dst[i * w + o] = color
                val addX = (i + radius + 1).coerceAtMost(inner - 1)
                val subX = (i - radius).coerceAtLeast(0)
                val add = if (horizontal) src[o * w + addX] else src[addX * w + o]
                val sub = if (horizontal) src[o * w + subX] else src[subX * w + o]
                r += ((add shr 16) and 0xFF) - ((sub shr 16) and 0xFF)
                g += ((add shr 8) and 0xFF) - ((sub shr 8) and 0xFF)
                b += (add and 0xFF) - (sub and 0xFF)
                count = span
            }
        }
    }
}
