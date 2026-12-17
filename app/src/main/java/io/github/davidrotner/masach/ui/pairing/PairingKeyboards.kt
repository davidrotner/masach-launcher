package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.ui.GridFocus
import io.github.davidrotner.masach.ui.NavDirection
import io.github.davidrotner.masach.ui.moveGridFocus

/**
 * TV-only custom keyboards. No IME, text field or saved state is used: focus
 * and actions are pure D-pad state and all rows are laid out in RTL order so
 * physical Left/Right always moves toward the visually matching key.
 */

internal enum class HostAction(val label: String) {
    Backspace("מחיקה"),
    Clear("ניקוי"),
    Submit("המשך"),
    Cancel("ביטול"),
}

internal val HOST_ACTIONS: List<HostAction> = listOf(
    HostAction.Backspace,
    HostAction.Clear,
    HostAction.Submit,
    HostAction.Cancel,
)

internal fun hostnameKeyRows(): List<List<String>> = listOf(
    "abcdefgh",
    "ijklmnop",
    "qrstuvwx",
    "yz012345",
    "6789-.:",
).map { row -> row.map(Char::toString) }

internal fun hostnameRowSizes(): List<Int> =
    hostnameKeyRows().map { it.size } + HOST_ACTIONS.size

internal fun hostKeyAt(focus: GridFocus): HostKey? {
    val rows = hostnameKeyRows()
    return when {
        focus.row in rows.indices -> rows[focus.row].getOrNull(focus.col)?.let(HostKey::Char)
        focus.row == rows.size -> HOST_ACTIONS.getOrNull(focus.col)?.let(HostKey::Action)
        else -> null
    }
}

internal sealed interface HostKey {
    data class Char(val value: String) : HostKey
    data class Action(val action: HostAction) : HostKey
}

internal enum class CodeAction(val label: String) {
    Backspace("מחיקה"),
    Clear("ניקוי"),
    Submit("אישור"),
    Cancel("ביטול"),
}

internal val CODE_ACTIONS: List<CodeAction> = listOf(
    CodeAction.Backspace,
    CodeAction.Clear,
    CodeAction.Submit,
    CodeAction.Cancel,
)

internal fun codeKeyRows(): List<List<String>> = listOf(
    "123",
    "456",
    "789",
    "0",
).map { row -> row.map(Char::toString) }

internal fun codeRowSizes(): List<Int> =
    codeKeyRows().map { it.size } + CODE_ACTIONS.size

internal fun codeKeyAt(focus: GridFocus): CodeKey? {
    val rows = codeKeyRows()
    return when {
        focus.row in rows.indices -> rows[focus.row].getOrNull(focus.col)?.let(CodeKey::Digit)
        focus.row == rows.size -> CODE_ACTIONS.getOrNull(focus.col)?.let(CodeKey::Action)
        else -> null
    }
}

internal sealed interface CodeKey {
    data class Digit(val value: String) : CodeKey
    data class Action(val action: CodeAction) : CodeKey
}

internal fun moveHostFocus(focus: GridFocus, key: PairingKey): GridFocus =
    moveFocus(focus, hostnameRowSizes(), key)

internal fun moveCodeFocus(focus: GridFocus, key: PairingKey): GridFocus =
    moveFocus(focus, codeRowSizes(), key)

internal fun moveFocus(
    focus: GridFocus,
    rowSizes: List<Int>,
    key: PairingKey,
): GridFocus {
    val direction = when (key) {
        PairingKey.Up -> NavDirection.Up
        PairingKey.Down -> NavDirection.Down
        PairingKey.Left -> NavDirection.Left
        PairingKey.Right -> NavDirection.Right
        PairingKey.Ok, PairingKey.Back -> return focus
    }
    return moveGridFocus(
        focus = focus,
        rowSizes = rowSizes,
        direction = direction,
        rtl = true,
    )
}

/**
 * Fixed-capacity console-code buffer. Never converts to String in state, wipes
 * removed positions with NUL and redacts `toString`.
 */
internal class PairingCodeBuffer(
    private val capacity: Int = CONSOLE_CODE_LENGTH,
) {
    private val buffer = CharArray(capacity)

    var length: Int = 0
        private set

    fun appendDigit(ch: Char): Boolean {
        if (ch !in '0'..'9') return false
        if (length >= capacity) return false
        buffer[length++] = ch
        return true
    }

    fun backspace(): Boolean {
        if (length == 0) return false
        length--
        buffer[length] = '\u0000'
        return true
    }

    fun clear() {
        buffer.fill('\u0000')
        length = 0
    }

    fun copyChars(): CharArray = buffer.copyOf(length)

    /** Test/verification helper; never logs the content. */
    internal fun rawForTest(): CharArray = buffer.copyOf()

    override fun toString(): String = "PairingCodeBuffer(length=$length, code=<redacted>)"
}
