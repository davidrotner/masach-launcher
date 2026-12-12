package io.github.davidrotner.masach.data

import io.github.davidrotner.masach.model.Wallpaper

/**
 * The five approved scenes, in display order (right to left).
 * Index 2 (mountains) is the default, matching the reference render.
 */
object Wallpapers {

    const val DEFAULT_INDEX = 2

    val all: List<Wallpaper> = listOf(
        Wallpaper(
            id = "horizon",
            title = "מעל האופק",
            subtitle = "אורות הלילה וקו האופק הכחול",
            background = "wallpapers/w1_horizon.jpg",
            thumb = "wallpapers/w1_horizon_thumb.jpg",
        ),
        Wallpaper(
            id = "leaf",
            title = "טיפות של שקט",
            subtitle = "ירוק עמוק, מרקם טבעי ואור רך",
            background = "wallpapers/w2_leaf.jpg",
            thumb = "wallpapers/w2_leaf_thumb.jpg",
        ),
        Wallpaper(
            id = "mountains",
            title = "מסע אל ההרים",
            subtitle = "פסגות מושלגות ואור ראשון מעל העננים",
            background = "wallpapers/w3_mountains.jpg",
            thumb = "wallpapers/w3_mountains_thumb.jpg",
        ),
        Wallpaper(
            id = "city",
            title = "עיר בשעת זהב",
            subtitle = "אור אחרון בין סמטאות וגגות",
            background = "wallpapers/w4_city.jpg",
            thumb = "wallpapers/w4_city_thumb.jpg",
        ),
        Wallpaper(
            id = "jellyfish",
            title = "אורות במעמקים",
            subtitle = "תנועה שקטה בגוונים של סגול וכחול",
            background = "wallpapers/w5_jellyfish.jpg",
            thumb = "wallpapers/w5_jellyfish_thumb.jpg",
        ),
    )

    fun clamp(index: Int): Int = index.coerceIn(0, all.lastIndex)
}
