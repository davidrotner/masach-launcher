package io.github.davidrotner.masach.data

import android.content.Context

/** Two values are persisted: the chosen wallpaper. Nothing else, nothing remote. */
class Settings(context: Context) {

    private val prefs = context.getSharedPreferences("masach", Context.MODE_PRIVATE)

    var wallpaperIndex: Int
        get() = prefs.getInt(KEY_WALLPAPER, Wallpapers.DEFAULT_INDEX)
            .coerceIn(0, Wallpapers.all.lastIndex)
        set(value) {
            prefs.edit().putInt(KEY_WALLPAPER, value.coerceIn(0, Wallpapers.all.lastIndex)).apply()
        }

    private companion object {
        const val KEY_WALLPAPER = "wallpaper_index"
    }
}
