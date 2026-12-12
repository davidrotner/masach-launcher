package io.github.davidrotner.masach.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpapersTest {

    @Test
    fun defaultIndexIsTheApprovedScene() {
        assertEquals("mountains", Wallpapers.all[Wallpapers.DEFAULT_INDEX].id)
    }

    @Test
    fun clampKeepsSelectionInsideTheRail() {
        assertEquals(0, Wallpapers.clamp(-5))
        assertEquals(Wallpapers.all.lastIndex, Wallpapers.clamp(99))
        assertEquals(2, Wallpapers.clamp(2))
    }

    @Test
    fun everySceneIsComplete() {
        val ids = HashSet<String>()
        Wallpapers.all.forEach { wallpaper ->
            assertTrue(ids.add(wallpaper.id))
            assertTrue(wallpaper.title.isNotBlank())
            assertTrue(wallpaper.subtitle.isNotBlank())
            assertTrue(wallpaper.background.startsWith("wallpapers/"))
            assertTrue(wallpaper.thumb.startsWith("wallpapers/"))
        }
    }
}
