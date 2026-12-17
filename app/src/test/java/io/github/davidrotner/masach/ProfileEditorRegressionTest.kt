package io.github.davidrotner.masach

import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.KeyboardLayout
import io.github.davidrotner.masach.ui.KeyboardRows
import androidx.compose.ui.text.style.TextDirection
import io.github.davidrotner.masach.ui.NICKNAME_ACTIONS
import io.github.davidrotner.masach.ui.NICKNAME_PLACEHOLDER
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.NicknameKeyResult
import io.github.davidrotner.masach.ui.TvKey
import io.github.davidrotner.masach.ui.TvKeyAction
import io.github.davidrotner.masach.ui.applyNicknameKey
import io.github.davidrotner.masach.ui.cancelNicknameEdit
import io.github.davidrotner.masach.ui.keyboardRowSizes
import io.github.davidrotner.masach.ui.moveGridFocus
import io.github.davidrotner.masach.ui.nicknameCaretOffset
import io.github.davidrotner.masach.ui.nicknameFieldDescription
import io.github.davidrotner.masach.ui.nicknameFieldText
import io.github.davidrotner.masach.ui.nicknameTextDirection
import io.github.davidrotner.masach.ui.profileKeyAt
import io.github.davidrotner.masach.ui.sanitizeNicknameDraft
import io.github.davidrotner.masach.ui.switchLanguageFocus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileEditorRegressionTest {
    private val saved = "דנה"

    private fun action(action: TvKeyAction): TvKey =
        NICKNAME_ACTIONS.single { it.action == action }

    @Test
    fun clearEmptiesDraftOnlyAndStaysInEditor() {
        var persisted = saved
        val focus = GridFocus(KeyboardRows, 1)
        val result = applyNicknameKey(
            draft = saved,
            focus = focus,
            layout = KeyboardLayout.English,
            savedNickname = persisted,
            key = action(TvKeyAction.Clear),
        )
        assertTrue(result is NicknameKeyResult.Edited)
        val edited = result as NicknameKeyResult.Edited
        assertEquals("", edited.draft)
        assertEquals(focus, edited.focus)
        assertEquals(KeyboardLayout.English, edited.layout)
        assertEquals(saved, persisted)
    }

    @Test
    fun backAndCancelPreservePersistedNicknameWithoutCommittingDraft() {
        val draft = "טיוטה"
        val focus = GridFocus(KeyboardRows, 2)
        val back = cancelNicknameEdit(saved)
        assertEquals(saved, back.draft)
        assertNotEquals(draft, back.draft)

        val cancelKey = applyNicknameKey(
            draft = draft,
            focus = focus,
            layout = KeyboardLayout.Hebrew,
            savedNickname = saved,
            key = action(TvKeyAction.Cancel),
        )
        assertEquals(back, cancelKey)
        assertTrue(cancelKey is NicknameKeyResult.Cancel)
        assertTrue(cancelKey !is NicknameKeyResult.Save)
    }

    @Test
    fun explicitSaveCommitsEmptyDraftAndCleansNonEmptyDraft() {
        val focus = GridFocus(KeyboardRows, 0)
        assertEquals(
            NicknameKeyResult.Save(""),
            applyNicknameKey("", focus, KeyboardLayout.Hebrew, saved, action(TvKeyAction.Save)),
        )
        assertEquals(
            NicknameKeyResult.Save(""),
            applyNicknameKey(" \t\n\u0000 ", focus, KeyboardLayout.English, saved, action(TvKeyAction.Save)),
        )
        val cleared = applyNicknameKey(
            draft = saved,
            focus = focus,
            layout = KeyboardLayout.Hebrew,
            savedNickname = saved,
            key = action(TvKeyAction.Clear),
        ) as NicknameKeyResult.Edited
        assertEquals(
            NicknameKeyResult.Save(""),
            applyNicknameKey(cleared.draft, focus, cleared.layout, saved, action(TvKeyAction.Save)),
        )
        assertEquals(
            NicknameKeyResult.Save("נועה"),
            applyNicknameKey("  נועה  ", focus, KeyboardLayout.Hebrew, saved, action(TvKeyAction.Save)),
        )
    }

    @Test
    fun switchLanguageKeepsFocusOnSwitchKeyBothWaysAndNeverBackspace() {
        val hebrewFocus = switchLanguageFocus(KeyboardLayout.Hebrew)
        val englishFocus = switchLanguageFocus(KeyboardLayout.English)
        assertEquals(GridFocus(KeyboardRows - 1, 5), hebrewFocus)
        assertEquals(GridFocus(KeyboardRows - 1, 4), englishFocus)
        assertEquals(TvKeyAction.Backspace, profileKeyAt(GridFocus(KeyboardRows - 1, 4), KeyboardLayout.Hebrew)?.action)
        assertEquals(TvKeyAction.Backspace, profileKeyAt(GridFocus(KeyboardRows - 1, 3), KeyboardLayout.English)?.action)

        val hebrewSwitch = profileKeyAt(hebrewFocus, KeyboardLayout.Hebrew)!!
        val englishSwitch = profileKeyAt(englishFocus, KeyboardLayout.English)!!
        assertSame(TvKeyAction.SwitchLanguage, hebrewSwitch.action)
        assertSame(TvKeyAction.SwitchLanguage, englishSwitch.action)
        assertEquals("אנגלית", hebrewSwitch.label)
        assertEquals("עברית", englishSwitch.label)

        val draft = "אב"
        val toEnglish = applyNicknameKey(
            draft = draft,
            focus = hebrewFocus,
            layout = KeyboardLayout.Hebrew,
            savedNickname = saved,
            key = hebrewSwitch,
        ) as NicknameKeyResult.Edited
        assertEquals(KeyboardLayout.English, toEnglish.layout)
        assertEquals(englishFocus, toEnglish.focus)
        assertEquals(draft, toEnglish.draft)
        val englishFocusedKey = profileKeyAt(toEnglish.focus, toEnglish.layout)!!
        assertEquals(TvKeyAction.SwitchLanguage, englishFocusedKey.action)
        assertNotEquals(TvKeyAction.Backspace, englishFocusedKey.action)

        val backToHebrew = applyNicknameKey(
            draft = toEnglish.draft,
            focus = toEnglish.focus,
            layout = toEnglish.layout,
            savedNickname = saved,
            key = englishFocusedKey,
        ) as NicknameKeyResult.Edited
        assertEquals(KeyboardLayout.Hebrew, backToHebrew.layout)
        assertEquals(hebrewFocus, backToHebrew.focus)
        assertEquals(draft, backToHebrew.draft)
        assertEquals(TvKeyAction.SwitchLanguage, profileKeyAt(backToHebrew.focus, backToHebrew.layout)?.action)
    }

    @Test
    fun rtlKeyboardAndActionRowDirectionsRemainUnchanged() {
        assertEquals(listOf(8, 8, 8, 6, 3), keyboardRowSizes(KeyboardLayout.Hebrew))
        assertEquals(listOf(8, 8, 8, 5, 3), keyboardRowSizes(KeyboardLayout.English))
        val hebrewSizes = keyboardRowSizes(KeyboardLayout.Hebrew)
        val englishSizes = keyboardRowSizes(KeyboardLayout.English)
        assertEquals(
            GridFocus(0, 1),
            moveGridFocus(GridFocus(0, 0), hebrewSizes, NavDirection.Left, rtl = true),
        )
        assertEquals(
            GridFocus(0, 1),
            moveGridFocus(GridFocus(0, 0), englishSizes, NavDirection.Right, rtl = false),
        )
        assertEquals(
            GridFocus(KeyboardRows, 1),
            moveGridFocus(GridFocus(KeyboardRows, 0), hebrewSizes, NavDirection.Left, rtl = true),
        )
        assertEquals(
            GridFocus(KeyboardRows - 1, 1),
            moveGridFocus(GridFocus(KeyboardRows, 1), hebrewSizes, NavDirection.Up, rtl = true),
        )
    }

    @Test
    fun nicknameFieldTextAndDescriptionNeverContainCaretMarker() {
        val emoji = "\uD83D\uDE00"
        val long = sanitizeNicknameDraft("א".repeat(31) + emoji + "בג")
        val drafts = listOf("", "ARI", "דנה", "אבTV", "TVאב", "  ", emoji, long)
        for (draft in drafts) {
            val text = nicknameFieldText(draft)
            val description = nicknameFieldDescription(draft)
            if (draft.isEmpty()) {
                assertEquals(NICKNAME_PLACEHOLDER, text)
                assertEquals("הכינוי ריק", description)
            } else {
                assertEquals(draft, text)
                assertEquals("הכינוי: $draft", description)
            }
            assertFalse(text.contains("▏"))
            assertFalse(description.contains("▏"))
        }
    }

    @Test
    fun nicknameCaretUsesLogicalEndIncludingEmptyAndLongValues() {
        val emoji = "\uD83D\uDE00"
        val long = sanitizeNicknameDraft("א".repeat(31) + emoji + "בג")
        assertEquals(32, long.codePointCount(0, long.length))
        for (draft in listOf("", "ARI", "דנה", "אבTV", "TVאב", emoji + "א", long)) {
            assertEquals(draft.length, nicknameCaretOffset(draft))
        }
        assertEquals(0, nicknameCaretOffset(""))
        assertEquals(3, nicknameCaretOffset("ARI"))
        assertEquals(3, nicknameCaretOffset("דנה"))
        assertEquals(long.length, nicknameCaretOffset(long))
        assertEquals(2, nicknameCaretOffset(emoji))
    }

    @Test
    fun nicknameTextDirectionFollowsFirstStrongCharacter() {
        assertEquals(TextDirection.Ltr, nicknameTextDirection("ARI"))
        assertEquals(TextDirection.Ltr, nicknameTextDirection("  Hello"))
        assertEquals(TextDirection.Rtl, nicknameTextDirection("דנה"))
        assertEquals(TextDirection.Rtl, nicknameTextDirection("אבTV"))
        assertEquals(TextDirection.Ltr, nicknameTextDirection("TVאב"))
        assertEquals(TextDirection.Rtl, nicknameTextDirection("123"))
        assertEquals(TextDirection.Rtl, nicknameTextDirection(""))
        assertEquals(TextDirection.Rtl, nicknameTextDirection(NICKNAME_PLACEHOLDER))
        assertEquals(TextDirection.Rtl, nicknameTextDirection("\uD83D\uDE00ד"))
        assertEquals(TextDirection.Ltr, nicknameTextDirection("\uD83D\uDE00A"))
    }

    @Test
    fun nicknameEditorDrawsCaretFromLayoutWithoutInlineMarker() {
        val source = listOf(
            File("src/main/java/io/github/davidrotner/masach/ui/ProfileKeyboard.kt"),
            File("app/src/main/java/io/github/davidrotner/masach/ui/ProfileKeyboard.kt"),
        ).firstOrNull { it.isFile }?.readText()
        assertTrue(source != null)
        assertFalse(source!!.contains("▏"))
        assertTrue(source.contains("getCursorRect"))
        assertTrue(source.contains("nicknameCaretOffset(draft)"))
    }
}
