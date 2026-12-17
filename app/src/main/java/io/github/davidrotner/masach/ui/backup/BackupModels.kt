package io.github.davidrotner.masach.ui.backup

import io.github.davidrotner.masach.backup.BackupFormat
import io.github.davidrotner.masach.backup.profile.ProfileImportPreview
import io.github.davidrotner.masach.data.profile.ProfileSnapshot

internal enum class BackupPurpose { Export, Import }

internal enum class BackupMessageKind { Info, Error }

internal data class BackupMessage(
    val kind: BackupMessageKind,
    val text: String,
) {
    companion object {
        fun info(text: String): BackupMessage = BackupMessage(BackupMessageKind.Info, text)
        fun error(text: String): BackupMessage = BackupMessage(BackupMessageKind.Error, text)
    }
}

internal enum class BackupKey { Up, Down, Left, Right, Ok, Back }

internal enum class BackupBusyKind { Export, PreviewImport }

internal sealed interface BackupUiState {
    data class Menu(
        val selectedAction: Int = 0,
        val message: BackupMessage? = null,
        /** Explicit opt-in; personal wallpaper export is always off by default. */
        val includePersonalWallpaper: Boolean = false,
    ) : BackupUiState

    data class AwaitingPicker(
        val purpose: BackupPurpose,
    ) : BackupUiState

    /**
     * Password entry never carries password material. The edit buffers live
     * only in the controller and are zeroed on cancel, submit, close or dispose.
     */
    data class PasswordEntry(
        val purpose: BackupPurpose,
        val focus: PasswordFocus = PasswordFocus.Field(0),
        val activeField: Int = 0,
        val page: PasswordKeyPage = PasswordKeyPage.Letters,
        val upper: Boolean = false,
        val passwordLength: Int = 0,
        val confirmationLength: Int = 0,
        val message: BackupMessage? = null,
        val includePersonalWallpaper: Boolean = false,
    ) : BackupUiState

    data class Busy(
        val kind: BackupBusyKind,
        val cancelling: Boolean = false,
    ) : BackupUiState

    data class Preview(
        val preview: ProfileImportPreview,
        /** 0 = approve/restore on the right, 1 = cancel on the left (safe default). */
        val decisionIndex: Int = 1,
        /**
         * False when the installed-package catalog was unavailable during
         * preview (for example Home was still loading apps). Missing-package
         * lists are then intentionally empty and must not be shown as
         * "all installed" or as "all missing".
         */
        val packageCatalogAvailable: Boolean = true,
    ) : BackupUiState

    data object Applying : BackupUiState

    data class Restored(
        val snapshot: ProfileSnapshot,
    ) : BackupUiState

    data class Exported(
        val bytesWritten: Int,
    ) : BackupUiState
}

internal sealed interface BackupCommand {
    data class OpenPicker(val purpose: BackupPurpose) : BackupCommand

    class Export(
        val password: CharArray,
        val includePersonalWallpaper: Boolean = false,
    ) : BackupCommand {
        override fun toString(): String =
            "Export(password=<redacted>, includePersonalWallpaper=$includePersonalWallpaper)"
    }

    class PreviewImport(val password: CharArray) : BackupCommand {
        override fun toString(): String = "PreviewImport(password=<redacted>)"
    }

    data class Apply(val preview: ProfileImportPreview) : BackupCommand
}

internal sealed interface PasswordFocus {
    data class Field(val index: Int) : PasswordFocus
    data class Key(val row: Int, val col: Int) : PasswordFocus
}

internal enum class PasswordKeyPage(val label: String) {
    Letters("אותיות"),
    Symbols("סמלים"),
    Hebrew("עברית");

    fun next(): PasswordKeyPage = entries[(ordinal + 1) % entries.size]
}

internal enum class PasswordAction(val label: String) {
    Backspace("מחיקה"),
    Clear("ניקוי"),
    SwitchField("שדה"),
    Shift("אות גדולה"),
    Page("מקלדת"),
    Submit("המשך"),
    Cancel("ביטול"),
}

internal fun passwordActions(purpose: BackupPurpose): List<PasswordAction> =
    if (purpose == BackupPurpose.Export) {
        listOf(
            PasswordAction.Backspace,
            PasswordAction.Clear,
            PasswordAction.SwitchField,
            PasswordAction.Shift,
            PasswordAction.Page,
            PasswordAction.Submit,
            PasswordAction.Cancel,
        )
    } else {
        listOf(
            PasswordAction.Backspace,
            PasswordAction.Clear,
            PasswordAction.Shift,
            PasswordAction.Page,
            PasswordAction.Submit,
            PasswordAction.Cancel,
        )
    }

internal fun passwordActionLabel(action: PasswordAction, purpose: BackupPurpose): String =
    when (action) {
        PasswordAction.Submit -> when (purpose) {
            BackupPurpose.Export -> "הצפן ושמור"
            BackupPurpose.Import -> "בדוק גיבוי"
        }
        else -> action.label
    }

/** Keyboard characters arranged visually left-to-right. */
internal fun passwordKeyRows(page: PasswordKeyPage, upper: Boolean): List<List<String>> =
    when (page) {
        PasswordKeyPage.Letters -> listOf(
            "abcdefghij",
            "klmnopqrst",
            "uvwxyz0123",
            "456789-_@.",
        ).map { row -> row.map { if (upper) it.uppercaseChar() else it }.map(Char::toString) }

        PasswordKeyPage.Symbols -> listOf(
            listOf("!", "@", "#", "$", "%", "^", "&", "*", "(", ")"),
            listOf("-", "_", "=", "+", "[", "]", "{", "}", ";", ":"),
            listOf("'", "\"", ",", ".", "/", "\\", "|", "`", "~", "?"),
        )

        PasswordKeyPage.Hebrew -> listOf(
            "אבגדהוזחטי".map(Char::toString),
            "כלמנסעפצקר".map(Char::toString),
            "שתךםןףץ".map(Char::toString),
        )
    }

internal fun passwordGridRowSizes(
    page: PasswordKeyPage,
    upper: Boolean,
    purpose: BackupPurpose,
): List<Int> = passwordKeyRows(page, upper).map { it.size } + passwordActions(purpose).size

/**
 * Fixed-capacity mutable char buffer for password entry. It never converts to
 * a String, overwrites removed positions with NUL, and redacts toString.
 */
internal class SecretChars(
    private val capacity: Int = BackupFormat.MAX_PASSWORD_UTF8_BYTES,
) {
    private val buffer = CharArray(capacity)

    var length: Int = 0
        private set

    var utf8Bytes: Int = 0
        private set

    fun append(ch: Char): Boolean {
        val addedBytes = utf8Size(ch)
        if (length >= capacity) return false
        if (utf8Bytes + addedBytes > BackupFormat.MAX_PASSWORD_UTF8_BYTES) return false
        buffer[length++] = ch
        utf8Bytes += addedBytes
        return true
    }

    fun backspace(): Boolean {
        if (length == 0) return false
        length--
        val removed = buffer[length]
        buffer[length] = '\u0000'
        utf8Bytes -= utf8Size(removed)
        return true
    }

    fun clear() {
        buffer.fill('\u0000')
        length = 0
        utf8Bytes = 0
    }

    fun copyChars(): CharArray = buffer.copyOf(length)

    fun matches(other: SecretChars): Boolean {
        if (length != other.length) return false
        for (index in 0 until length) {
            if (buffer[index] != other.buffer[index]) return false
        }
        return true
    }

    /** Test/verification helper; never logs the content. */
    internal fun rawForTest(): CharArray = buffer.copyOf()

    override fun toString(): String = "SecretChars(redacted)"

    private fun utf8Size(ch: Char): Int = when {
        ch.code <= 0x7F -> 1
        ch.code <= 0x7FF -> 2
        else -> 3
    }

    companion object {
        const val MAX_UTF8_BYTES = BackupFormat.MAX_PASSWORD_UTF8_BYTES
    }
}
