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

    /** Off by default: a static screen is the fastest screen on this box. */
    var motionEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOTION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MOTION, value).apply()
        }

    private companion object {
        const val KEY_WALLPAPER = "wallpaper_index"
        const val KEY_MOTION = "motion_enabled"
    }
}
