package io.github.davidrotner.masach

import io.github.davidrotner.masach.ui.moveRow
import io.github.davidrotner.masach.util.HebrewDate
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.ui.homeApps
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import io.github.davidrotner.masach.ui.visibleStart
import io.github.davidrotner.masach.ui.tileFocused
import io.github.davidrotner.masach.ui.focusedApp
import io.github.davidrotner.masach.ui.dockStatus
import java.time.LocalDateTime
import org.junit.Assert.*
import org.junit.Test

class HomeTest {
    @Test fun reorder() {
        val apps = listOf("A", "B", "C")
        assertEquals(listOf("C", "A", "B"), io.github.davidrotner.masach.ui.moved(apps, 2, 0))
        assertEquals("A", apps.first())
    }
    @Test fun selectionSurvivesReorderingAndNewInstalls() {
        val catalog = listOf("B", "A", "C").map { AppEntry(it, it, it, "generic") }
        assertEquals(catalog, homeApps(catalog, null))
        assertEquals(listOf("B", "A"), homeApps(catalog, setOf("A", "B")).map { it.packageName })
        assertTrue(homeApps(catalog, setOf("removed")).isEmpty())
    }

    @Test fun android14UsesAppDetailsForStopping() {
        assertEquals(3, io.github.davidrotner.masach.ui.taskActions(28).size)
        assertEquals(listOf("פתיחה", "הגדרות עצירה"), io.github.davidrotner.masach.ui.taskActions(34))
    }

    // Derived-state invalidation only: this does not prove Compose recomposition
    // scopes, artwork decode counts or frame timing on a device.
    @Test fun focusInvalidatesOnlyChangedHighlightsWithinPage() {
        val apps = List(18) { AppEntry("p$it", "a$it", "App $it", "generic") }
        val focus = mutableIntStateOf(0)
        val start = visibleStart(focus)
        val focused = focusedApp(apps, focus)
        val status = dockStatus(apps, focus)
        val tiles = List(18) { tileFocused(focus, it) }
        val invalidated = mutableSetOf<Int>()
        val observer = SnapshotStateObserver { it() }
        val invalidate: (Int) -> Unit = { invalidated.add(it) }
        fun observeAll() {
            observer.observeReads(-1, invalidate) { start.value }
            observer.observeReads(-2, invalidate) { focused.value }
            observer.observeReads(-3, invalidate) { status.value }
            tiles.forEachIndexed { i, tile -> observer.observeReads(i, invalidate) { tile.value } }
        }
        observer.start()
        try {
            observeAll()

            focus.intValue = 1
            Snapshot.sendApplyNotifications()
            assertEquals(setOf(-2, -3, 0, 1), invalidated)

            invalidated.clear()
            observeAll()
            focus.intValue = 5
            Snapshot.sendApplyNotifications()
            assertEquals(setOf(-2, -3, 1, 5), invalidated)

            invalidated.clear()
            observeAll()
            focus.intValue = 12
            Snapshot.sendApplyNotifications()
            assertEquals(setOf(-1, -2, -3, 5, 12), invalidated)
            assertEquals(6, start.value)

            invalidated.clear()
            observeAll()
            focus.intValue = 13
            Snapshot.sendApplyNotifications()
            assertEquals(setOf(-2, -3, 12, 13), invalidated)
            assertEquals(6, start.value)
        } finally {
            observer.stop()
        }
    }

    @Test fun rows() {
        assertEquals(0, moveRow(0, 1, 0))
        assertEquals(4, moveRow(4, -1, 5))
        assertEquals(10, moveRow(4, 1, 20))
        assertEquals(19, moveRow(17, 1, 20))
        assertEquals(19, moveRow(19, 1, 20))
        assertEquals(13, moveRow(19, -1, 20))
    }

    @Test fun localTime() {
        assertTrue(HebrewDate.now(LocalDateTime.of(2026,12,15,8,0)).second.endsWith("15/12/2026"))
        assertEquals("לילה טוב", HebrewDate.greeting(4))
        assertEquals("בוקר טוב", HebrewDate.greeting(5))
        assertEquals("בוקר טוב", HebrewDate.greeting(11))
        assertEquals("צהריים טובים", HebrewDate.greeting(12))
        assertEquals("צהריים טובים", HebrewDate.greeting(16))
        assertEquals("ערב טוב", HebrewDate.greeting(17))
        assertEquals("ערב טוב", HebrewDate.greeting(21))
        assertEquals("לילה טוב", HebrewDate.greeting(22))
        assertEquals("לילה טוב", HebrewDate.greeting(23))
        assertEquals("בוקר טוב", HebrewDate.greeting(5, null))
        assertEquals("בוקר טוב", HebrewDate.greeting(5, "   "))
        assertEquals("בוקר טוב דנה", HebrewDate.greeting(5, "  דנה  "))
        assertEquals("בוקר טוב דנה", HebrewDate.greeting(5, "ד\nנה\u0000"))
        assertEquals("ערב טוב Noa", HebrewDate.greeting(18, " Noa "))
        val longName = "א".repeat(33)
        assertEquals("צהריים טובים " + "א".repeat(32), HebrewDate.greeting(13, longName))
        assertEquals(32, HebrewDate.cleanNickname(longName).codePointCount(0, HebrewDate.cleanNickname(longName).length))
    }

    @Test fun hourBoundariesPreservedForGreeting() {
        assertEquals("לילה טוב", HebrewDate.greeting(0))
        assertEquals("לילה טוב דנה", HebrewDate.greeting(0, "דנה"))
        assertEquals("לילה טוב דנה", HebrewDate.greeting(4, "דנה"))
        assertEquals("בוקר טוב דנה", HebrewDate.greeting(5, "דנה"))
        assertEquals("בוקר טוב דנה", HebrewDate.greeting(11, "דנה"))
        assertEquals("צהריים טובים דנה", HebrewDate.greeting(12, "דנה"))
        assertEquals("צהריים טובים דנה", HebrewDate.greeting(16, "דנה"))
        assertEquals("ערב טוב דנה", HebrewDate.greeting(17, "דנה"))
        assertEquals("ערב טוב דנה", HebrewDate.greeting(21, "דנה"))
        assertEquals("לילה טוב דנה", HebrewDate.greeting(22, "דנה"))
        assertEquals("לילה טוב דנה", HebrewDate.greeting(23, "דנה"))
    }

    @Test fun nicknameNormalizationIsSharedAndIdempotent() {
        assertEquals("", HebrewDate.cleanNickname(null))
        assertEquals("", HebrewDate.cleanNickname(""))
        assertEquals("", HebrewDate.cleanNickname(" \t\n\r\u0000\u007f "))
        assertEquals("בוקר טוב", HebrewDate.greeting(5, " \u0000 "))
        assertEquals("דנה", HebrewDate.cleanNickname("  ד\u0000נ\u0007ה\n\u009f  "))
        assertEquals("Noa", HebrewDate.cleanNickname(" Noa\u0000 "))
        val raw = "  ד\u0000נה\u0000 "
        val normalized = HebrewDate.cleanNickname(raw)
        assertEquals("דנה", normalized)
        assertEquals("ערב טוב דנה", HebrewDate.greeting(17, raw))
        assertEquals(normalized, HebrewDate.cleanNickname(normalized))
        assertEquals(normalized, HebrewDate.greeting(17, raw).removePrefix("ערב טוב "))
    }

    @Test fun nicknameUnicodeAndOverlongValuesDoNotSplitSurrogatePairs() {
        val emoji = "\uD83D\uDE00"
        val mixed = "א".repeat(31) + emoji + "בג"
        val capped = HebrewDate.cleanNickname(mixed)
        assertEquals("א".repeat(31) + emoji, capped)
        assertEquals(32, capped.codePointCount(0, capped.length))
        assertEquals(33, capped.length)
        assertTrue(Character.isHighSurrogate(capped[capped.length - 2]))
        assertTrue(Character.isLowSurrogate(capped[capped.length - 1]))
        var index = 0
        while (index < capped.length) {
            val current = capped[index]
            if (Character.isHighSurrogate(current)) {
                assertTrue(index + 1 < capped.length && Character.isLowSurrogate(capped[index + 1]))
                index += 2
            } else {
                assertFalse(Character.isLowSurrogate(current))
                index++
            }
        }

        val allEmoji = emoji.repeat(40)
        val cappedEmoji = HebrewDate.cleanNickname(allEmoji)
        assertEquals(emoji.repeat(32), cappedEmoji)
        assertEquals(64, cappedEmoji.length)
        assertEquals(32, cappedEmoji.codePointCount(0, cappedEmoji.length))

        val hebrewLong = "א".repeat(40)
        assertEquals("א".repeat(32), HebrewDate.cleanNickname(hebrewLong))
        assertEquals("צהריים טובים " + "א".repeat(32), HebrewDate.greeting(13, hebrewLong))

        val spacedCap = "א".repeat(31) + " " + "ב"
        assertEquals("א".repeat(31), HebrewDate.cleanNickname(spacedCap))

        val mixedWithControls = "  " + "א".repeat(30) + "\u0000" + emoji.repeat(4) + "\n "
        val stored = HebrewDate.cleanNickname(mixedWithControls)
        assertEquals("א".repeat(30) + emoji.repeat(2), stored)
        assertEquals("ערב טוב $stored", HebrewDate.greeting(18, mixedWithControls))
        assertEquals(stored, HebrewDate.cleanNickname(stored))
    }
}
