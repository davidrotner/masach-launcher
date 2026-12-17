package io.github.davidrotner.masach

import io.github.davidrotner.masach.ui.CREDITS_TABS
import io.github.davidrotner.masach.ui.CREDIT_LINE
import io.github.davidrotner.masach.ui.ControlCardCount
import io.github.davidrotner.masach.ui.ControlColumns
import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.KeyboardLayout
import io.github.davidrotner.masach.ui.KeyboardRows
import io.github.davidrotner.masach.ui.NICKNAME_ACTIONS
import io.github.davidrotner.masach.ui.NOTICES_ASSET
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.OFL_ASSET
import io.github.davidrotner.masach.ui.OLD_BUILD_WARNING
import io.github.davidrotner.masach.ui.REPOSITORY_URL
import io.github.davidrotner.masach.ui.TvKeyAction
import io.github.davidrotner.masach.ui.UNIDENTIFIED_BUILD_MESSAGE
import io.github.davidrotner.masach.ui.UNPAIRED_STATUS
import io.github.davidrotner.masach.ui.aboutInfo
import io.github.davidrotner.masach.ui.appendNicknameChar
import io.github.davidrotner.masach.ui.backspaceNickname
import io.github.davidrotner.masach.ui.greetingPreviews
import io.github.davidrotner.masach.ui.keyboardRows
import io.github.davidrotner.masach.ui.keyboardRowSizes
import io.github.davidrotner.masach.ui.licenseAssetForTab
import io.github.davidrotner.masach.ui.moveGridFocus
import io.github.davidrotner.masach.ui.moveGridIndex
import io.github.davidrotner.masach.ui.sanitizeNicknameDraft
import io.github.davidrotner.masach.util.HebrewDate
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AboutProfileTest {

    @Test fun aboutShowsCompleteVerifiedIdentity() {
        val info = aboutInfo("1.1.0", 2, "stable", "abcdef123456")
        assertEquals("1.1.0", info.versionName)
        assertEquals(2, info.versionCode)
        assertEquals("stable", info.channel)
        assertEquals("abcdef123456", info.gitRevision)
        assertEquals(UNPAIRED_STATUS, info.pairingStatus)
        assertNull(info.warning)
        assertTrue(info.pairingStatus.startsWith("לא מחובר"))
        assertTrue(info.pairingStatus.contains("אין צימוד פעיל"))
        assertFalse(info.pairingStatus.contains("מצומד"))
    }

    @Test fun currentBuildWithDirtyUnknownOrMalformedRevisionShowsNeutralMessage() {
        val invalidRevisions = listOf(
            "unknown",
            "",
            "   ",
            "unavailable",
            "none",
            "dirty",
            "a83a13",
            "xyz1234",
            "A83A131",
            "12345678901g",
            "a83a131" + "0".repeat(34),
        )
        for (revision in invalidRevisions) {
            val info = aboutInfo("1.1.0", 2, "debug", revision)
            assertNotNull(info.warning)
            assertEquals(UNIDENTIFIED_BUILD_MESSAGE, info.warning)
            assertNotEquals(OLD_BUILD_WARNING, info.warning)
        }
        assertNull(aboutInfo("1.1.0", 2, "stable", "abcdef123456").warning)
        assertNull(aboutInfo("1.1.0", 2, "stable", "a83a131").warning)
        assertNull(aboutInfo("1.1.0", 2, "stable", "a".repeat(40)).warning)
    }

    @Test fun legacyBuildWithUnidentifiedRevisionShowsRequiredOldWarning() {
        val invalidRevisions = listOf(
            "unknown",
            "",
            "   ",
            "unavailable",
            "none",
            "dirty",
            "a83a13",
            "xyz1234",
            "A83A131",
            "12345678901g",
        )
        for (revision in invalidRevisions) {
            assertEquals(OLD_BUILD_WARNING, aboutInfo("1.0.0", 1, "stable", revision).warning)
        }
        assertNull(aboutInfo("1.0.0", 1, "stable", "a83a131").warning)
    }

    @Test fun missingVersionFieldsAreReportedNotInvented() {
        val info = aboutInfo(" ", -1, "", "  ")
        assertEquals("לא זמין", info.versionName)
        assertEquals("לא זמין", info.channel)
        assertEquals("לא זמין", info.gitRevision)
        assertEquals(-1, info.versionCode)
        assertEquals(UNIDENTIFIED_BUILD_MESSAGE, info.warning)
    }

    @Test fun creditsPreserveExactCreditLineRepoAndPackagedAssets() {
        assertEquals("עיצוב ופיתוח · David Rotner", CREDIT_LINE)
        assertEquals("https://github.com/davidrotner/masach-launcher", REPOSITORY_URL)
        assertEquals(listOf("מאגר GitHub", "הודעות גופנים", "SIL OFL 1.1"), CREDITS_TABS)
        assertNull(licenseAssetForTab(0))
        assertEquals("licenses/NOTO-FONTS-NOTICES.txt", licenseAssetForTab(1))
        assertEquals("licenses/OFL-1.1.txt", licenseAssetForTab(2))
        assertNull(licenseAssetForTab(9))

        val notices = resolveAsset(NOTICES_ASSET)
        val ofl = resolveAsset(OFL_ASSET)
        assertEquals("licenses/NOTO-FONTS-NOTICES.txt", NOTICES_ASSET)
        assertEquals("licenses/OFL-1.1.txt", OFL_ASSET)
        assertTrue(notices.isFile && notices.length() > 0)
        assertTrue(ofl.isFile && ofl.length() > 0)
        assertTrue(notices.readText().contains("Noto Sans Hebrew"))
        assertTrue(ofl.readText().contains("SIL OPEN FONT LICENSE Version 1.1"))
    }


    @Test fun debugVariantDoesNotClaimHomeAndHasDistinctLabelWhileReleaseKeepsHome() {
        val mainManifest = resolveProjectFile("src/main/AndroidManifest.xml").readText()
        val releaseManifest = resolveProjectFile("src/release/AndroidManifest.xml").readText()
        val mainStrings = resolveProjectFile("src/main/res/values/strings.xml").readText()
        val debugStrings = resolveProjectFile("src/debug/res/values/strings.xml").readText()

        assertFalse(mainManifest.contains("android.intent.category.HOME"))
        assertFalse(mainManifest.contains("android.intent.category.DEFAULT"))
        assertTrue(mainManifest.contains("android.intent.category.LAUNCHER"))
        assertTrue(mainManifest.contains("android.intent.category.LEANBACK_LAUNCHER"))

        assertTrue(releaseManifest.contains("android.intent.category.HOME"))
        assertTrue(releaseManifest.contains("android.intent.category.DEFAULT"))
        assertTrue(releaseManifest.contains("android.intent.action.MAIN"))
        assertTrue(mainStrings.contains("""<string name="app_name">מסך</string>"""))
        assertTrue(debugStrings.contains("""<string name="app_name">מסך Debug</string>"""))
    }

    private fun resolveProjectFile(path: String): File {
        val candidates = listOf(File(path), File("app/$path"))
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    private fun resolveAsset(assetPath: String): File {
        val candidates = listOf(
            File("src/main/assets/$assetPath"),
            File("app/src/main/assets/$assetPath"),
        )
        return candidates.firstOrNull { it.isFile } ?: candidates.first()
    }

    @Test fun controlCentreGridFitsAllElevenCards() {
        assertEquals(11, ControlCardCount)
        assertEquals(5, ControlColumns)
        assertEquals(1, moveGridIndex(0, ControlCardCount, ControlColumns, NavDirection.Left))
        assertEquals(4, moveGridIndex(3, ControlCardCount, ControlColumns, NavDirection.Left))
        assertEquals(4, moveGridIndex(4, ControlCardCount, ControlColumns, NavDirection.Left))
        assertEquals(3, moveGridIndex(4, ControlCardCount, ControlColumns, NavDirection.Right))
        assertEquals(7, moveGridIndex(8, ControlCardCount, ControlColumns, NavDirection.Right))
        assertEquals(0, moveGridIndex(0, ControlCardCount, ControlColumns, NavDirection.Up))
        assertEquals(5, moveGridIndex(0, ControlCardCount, ControlColumns, NavDirection.Down))
        assertEquals(8, moveGridIndex(3, ControlCardCount, ControlColumns, NavDirection.Down))
        assertEquals(3, moveGridIndex(8, ControlCardCount, ControlColumns, NavDirection.Up))
        assertEquals(9, moveGridIndex(4, ControlCardCount, ControlColumns, NavDirection.Down))
        assertEquals(9, moveGridIndex(8, ControlCardCount, ControlColumns, NavDirection.Left))
        assertEquals(10, moveGridIndex(9, ControlCardCount, ControlColumns, NavDirection.Down))
        assertEquals(5, moveGridIndex(10, ControlCardCount, ControlColumns, NavDirection.Up))
        assertEquals(10, moveGridIndex(10, ControlCardCount, ControlColumns, NavDirection.Left))
        assertEquals(10, moveGridIndex(10, ControlCardCount, ControlColumns, NavDirection.Right))
    }

    @Test fun dPadDirectionsFollowPhysicalDirectionInRtlAndLtr() {
        assertEquals(1, moveGridIndex(0, 4, 4, NavDirection.Right, rtl = false))
        assertEquals(0, moveGridIndex(0, 4, 4, NavDirection.Left, rtl = false))
        assertEquals(1, moveGridIndex(0, 4, 4, NavDirection.Left, rtl = true))
    }

    @Test fun nicknameDraftBoundsInputAndBackspaceKeepsSurrogatePairs() {
        assertEquals("דנה", sanitizeNicknameDraft("ד\u0000נה\n"))
        val emoji = "\uD83D\uDE00"
        val capped = sanitizeNicknameDraft("א".repeat(31) + emoji + "בג")
        assertEquals("א".repeat(31) + emoji, capped)
        assertEquals(32, capped.codePointCount(0, capped.length))
        assertTrue(Character.isHighSurrogate(capped[capped.length - 2]))
        assertTrue(Character.isLowSurrogate(capped[capped.length - 1]))

        val appended = appendNicknameChar("א".repeat(31), emoji)
        assertEquals("א".repeat(31) + emoji, appended)
        assertEquals(appended, appendNicknameChar(appended, "ב"))
        assertEquals("א".repeat(31), backspaceNickname(appended))
        assertEquals("", backspaceNickname(""))
        assertEquals("א", backspaceNickname("א" + emoji))
        assertEquals(emoji, backspaceNickname(emoji + "א"))
    }

    @Test fun previewCoversAllFourPeriodsWithDeviceBoundaries() {
        val previews = greetingPreviews("  דנה\u0000 ")
        assertEquals(4, previews.size)
        assertEquals(listOf(5, 12, 17, 22), previews.map { it.hour })
        assertEquals(listOf("05:00–11:59", "12:00–16:59", "17:00–21:59", "22:00–04:59"), previews.map { it.hours })
        assertEquals(
            listOf("בוקר טוב דנה", "צהריים טובים דנה", "ערב טוב דנה", "לילה טוב דנה"),
            previews.map { it.greeting },
        )

        val generic = greetingPreviews(" \u0007 ")
        assertEquals(
            listOf("בוקר טוב", "צהריים טובים", "ערב טוב", "לילה טוב"),
            generic.map { it.greeting },
        )

        val longName = "א".repeat(40)
        val saved = HebrewDate.cleanNickname(longName)
        assertEquals("ערב טוב $saved", greetingPreviews(longName)[2].greeting)
        assertEquals(saved, greetingPreviews(longName)[2].greeting.removePrefix("ערב טוב "))
    }

    @Test fun tvKeyboardCoversHebrewAndEnglishWithExplicitActions() {
        val hebrew = keyboardRows(KeyboardLayout.Hebrew)
        val english = keyboardRows(KeyboardLayout.English)
        assertEquals(KeyboardRows, hebrew.size)
        assertEquals(KeyboardRows, english.size)

        val hebrewLetters = hebrew.flatten().filter { it.action == TvKeyAction.Insert }.map { it.insert }.toSet()
        assertEquals(27, hebrewLetters.size)
        assertEquals((HebrewDate.cleanNickname(hebrewLetters.joinToString("")).codePointCount(0, HebrewDate.cleanNickname(hebrewLetters.joinToString("")).length)), 27)
        assertTrue(hebrewLetters.containsAll(listOf("א", "ת", "ך", "ם", "ן", "ף", "ץ")))

        val englishLetters = english.flatten().filter { it.action == TvKeyAction.Insert }.map { it.insert }.toSet()
        assertEquals(26, englishLetters.size)
        assertTrue(englishLetters.containsAll(listOf("A", "Z")))

        assertTrue(hebrew.flatten().any { it.action == TvKeyAction.Space })
        assertTrue(hebrew.flatten().any { it.action == TvKeyAction.Backspace })
        val switchKey = hebrew.flatten().single { it.action == TvKeyAction.SwitchLanguage }
        assertEquals("אנגלית", switchKey.label)
        assertEquals("עברית", english.flatten().single { it.action == TvKeyAction.SwitchLanguage }.label)
        assertEquals(
            listOf("שמירה", "ניקוי", "ביטול"),
            NICKNAME_ACTIONS.map { it.label },
        )
        assertEquals(
            listOf(TvKeyAction.Save, TvKeyAction.Clear, TvKeyAction.Cancel),
            NICKNAME_ACTIONS.map { it.action },
        )
    }

    @Test fun keyboardFocusMovesBetweenKeysAndActionRow() {
        val sizes = keyboardRowSizes(KeyboardLayout.Hebrew)
        assertEquals(KeyboardRows + 1, sizes.size)
        assertEquals(3, sizes.last())

        val rtlStart = GridFocus(0, 0)
        assertEquals(GridFocus(0, 1), moveGridFocus(rtlStart, sizes, NavDirection.Left, rtl = true))
        assertEquals(GridFocus(0, 0), moveGridFocus(rtlStart, sizes, NavDirection.Right, rtl = true))
        assertEquals(GridFocus(0, 0), moveGridFocus(rtlStart, sizes, NavDirection.Up, rtl = true))
        assertEquals(GridFocus(1, 0), moveGridFocus(rtlStart, sizes, NavDirection.Down, rtl = true))

        val ltrStart = GridFocus(0, 0)
        assertEquals(GridFocus(0, 1), moveGridFocus(ltrStart, sizes, NavDirection.Right, rtl = false))
        assertEquals(GridFocus(0, 0), moveGridFocus(ltrStart, sizes, NavDirection.Left, rtl = false))

        val bottomKey = GridFocus(KeyboardRows - 1, 5)
        val actions = moveGridFocus(bottomKey, sizes, NavDirection.Down, rtl = true)
        assertEquals(GridFocus(KeyboardRows, 2), actions)
        assertEquals(GridFocus(KeyboardRows - 1, 2), moveGridFocus(actions, sizes, NavDirection.Up, rtl = true))
        assertEquals(GridFocus(KeyboardRows, 2), moveGridFocus(actions, sizes, NavDirection.Left, rtl = true))
        assertEquals(GridFocus(KeyboardRows, 1), moveGridFocus(actions, sizes, NavDirection.Right, rtl = true))
    }
}
