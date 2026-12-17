package io.github.davidrotner.masach.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.util.HebrewDate

internal enum class KeyboardLayout { Hebrew, English }

internal enum class TvKeyAction { Insert, Space, Backspace, SwitchLanguage, Save, Clear, Cancel }

internal data class TvKey(
    val id: String,
    val label: String,
    val action: TvKeyAction = TvKeyAction.Insert,
    val insert: String = "",
)

internal const val KeyboardRows = 4
internal const val KeyboardColumns = 8

private val hebrewRows = listOf(
    listOf("א", "ב", "ג", "ד", "ה", "ו", "ז", "ח"),
    listOf("ט", "י", "כ", "ל", "מ", "נ", "ס", "ע"),
    listOf("פ", "צ", "ק", "ר", "ש", "ת", "ך", "ם"),
    listOf("ן", "ף", "ץ"),
).mapIndexed { row, letters ->
    val keys = letters.map { char -> TvKey("he-$row-$char", char, insert = char) }.toMutableList()
    if (row == KeyboardRows - 1) {
        keys += TvKey("space", "רווח", TvKeyAction.Space)
        keys += TvKey("backspace", "מחיקה", TvKeyAction.Backspace)
        keys += TvKey("switch-lang", "אנגלית", TvKeyAction.SwitchLanguage)
    }
    keys.toList()
}

private val englishRows = listOf(
    "abcdefgh",
    "ijklmnop",
    "qrstuvwx",
).mapIndexed { row, letters ->
    letters.map { char ->
        val label = char.uppercaseChar().toString()
        TvKey("en-$row-$char", label, insert = label)
    }
} + listOf(
    listOf('y', 'z').map { char ->
        val label = char.uppercaseChar().toString()
        TvKey("en-3-$char", label, insert = label)
    } + listOf(
        TvKey("space", "רווח", TvKeyAction.Space),
        TvKey("backspace", "מחיקה", TvKeyAction.Backspace),
        TvKey("switch-lang", "עברית", TvKeyAction.SwitchLanguage),
    )
)

internal val NICKNAME_ACTIONS = listOf(
    TvKey("save", "שמירה", TvKeyAction.Save),
    TvKey("clear", "ניקוי", TvKeyAction.Clear),
    TvKey("cancel", "ביטול", TvKeyAction.Cancel),
)

internal fun keyboardRows(layout: KeyboardLayout): List<List<TvKey>> =
    if (layout == KeyboardLayout.Hebrew) hebrewRows else englishRows

internal fun keyboardRowSizes(layout: KeyboardLayout): List<Int> =
    keyboardRows(layout).map { it.size } + NICKNAME_ACTIONS.size

internal fun profileKeyAt(focus: GridFocus, layout: KeyboardLayout): TvKey? {
    val rows = keyboardRows(layout)
    return when {
        focus.row in rows.indices -> rows[focus.row].getOrNull(focus.col)
        focus.row == KeyboardRows -> NICKNAME_ACTIONS.getOrNull(focus.col)
        else -> null
    }
}

/** Focus lands on the switch-lang key in [layout], never on the adjacent backspace key. */
internal fun switchLanguageFocus(layout: KeyboardLayout): GridFocus {
    keyboardRows(layout).forEachIndexed { row, keys ->
        val col = keys.indexOfFirst { it.action == TvKeyAction.SwitchLanguage }
        if (col >= 0) return GridFocus(row, col)
    }
    return GridFocus(0, 0)
}

internal sealed interface NicknameKeyResult {
    data class Edited(
        val draft: String,
        val focus: GridFocus,
        val layout: KeyboardLayout,
    ) : NicknameKeyResult

    data class Save(val nickname: String) : NicknameKeyResult

    data class Cancel(val draft: String) : NicknameKeyResult
}

/** Back or Cancel returns to the persisted nickname without committing the draft. */
internal fun cancelNicknameEdit(savedNickname: String): NicknameKeyResult.Cancel =
    NicknameKeyResult.Cancel(savedNickname)

internal fun applyNicknameKey(
    draft: String,
    focus: GridFocus,
    layout: KeyboardLayout,
    savedNickname: String,
    key: TvKey,
): NicknameKeyResult = when (key.action) {
    TvKeyAction.Insert -> NicknameKeyResult.Edited(
        appendNicknameChar(draft, key.insert),
        focus,
        layout,
    )
    TvKeyAction.Space -> NicknameKeyResult.Edited(
        appendNicknameChar(draft, " "),
        focus,
        layout,
    )
    TvKeyAction.Backspace -> NicknameKeyResult.Edited(
        backspaceNickname(draft),
        focus,
        layout,
    )
    TvKeyAction.SwitchLanguage -> {
        val next = if (layout == KeyboardLayout.Hebrew) KeyboardLayout.English else KeyboardLayout.Hebrew
        NicknameKeyResult.Edited(draft, switchLanguageFocus(next), next)
    }
    TvKeyAction.Save -> NicknameKeyResult.Save(HebrewDate.cleanNickname(draft))
    TvKeyAction.Clear -> NicknameKeyResult.Edited("", focus, layout)
    TvKeyAction.Cancel -> cancelNicknameEdit(savedNickname)
}

/** Bounds a draft without trimming interior/final spaces; cleanNickname runs on preview and save. */
internal fun sanitizeNicknameDraft(raw: String): String {
    val filtered = raw.filterNot { it.isISOControl() }
    if (filtered.codePointCount(0, filtered.length) <= 32) return filtered
    val end = filtered.offsetByCodePoints(0, 32)
    return filtered.substring(0, end)
}

internal fun appendNicknameChar(draft: String, text: String): String =
    sanitizeNicknameDraft(draft + text)

internal fun backspaceNickname(draft: String): String {
    if (draft.isEmpty()) return draft
    val end = draft.offsetByCodePoints(0, draft.codePointCount(0, draft.length) - 1)
    return draft.substring(0, end)
}

internal const val NICKNAME_PLACEHOLDER = "שם או כינוי"

internal fun nicknameFieldText(draft: String): String =
    if (draft.isEmpty()) NICKNAME_PLACEHOLDER else draft

internal fun nicknameFieldDescription(draft: String): String =
    if (draft.isEmpty()) "הכינוי ריק" else "הכינוי: $draft"

/** Logical end of the draft in UTF-16 offsets, matching Compose text layout indices. */
internal fun nicknameCaretOffset(draft: String): Int = draft.length

/**
 * Plain-text base direction from the first strong character. The editor inherits
 * the app's RTL layout, so neutral-only or empty input falls back to RTL.
 */
internal fun nicknameTextDirection(text: String): TextDirection {
    var index = 0
    while (index < text.length) {
        val codePoint = text.codePointAt(index)
        when (Character.getDirectionality(codePoint)) {
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return TextDirection.Ltr
            Character.DIRECTIONALITY_RIGHT_TO_LEFT,
            Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return TextDirection.Rtl
        }
        index += Character.charCount(codePoint)
    }
    return TextDirection.Rtl
}

internal data class GreetingPreview(
    val period: String,
    val hours: String,
    val hour: Int,
    val greeting: String,
)

private val previewSlots = listOf(
    Triple("בוקר", "05:00–11:59", 5),
    Triple("צהריים", "12:00–16:59", 12),
    Triple("ערב", "17:00–21:59", 17),
    Triple("לילה", "22:00–04:59", 22),
)

/** All four periods with the device-clock boundaries 05, 12, 17 and 22. */
internal fun greetingPreviews(nickname: String): List<GreetingPreview> =
    previewSlots.map { (period, hours, hour) ->
        GreetingPreview(period, hours, hour, HebrewDate.greeting(hour, nickname))
    }

@Composable
internal fun NicknameOverlay(
    draft: String,
    focus: GridFocus,
    layout: KeyboardLayout,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val rows = keyboardRows(layout)
    val rowDirection = if (layout == KeyboardLayout.English) LayoutDirection.Ltr else LayoutDirection.Rtl

    Box(modifier.fillMaxSize().background(Color(0xFA0C0A11))) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = d.px(104f), vertical = d.px(54f))
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    T(
                        text = "ברכה אישית",
                        color = Palette.Text,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(46f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    Spacer(Modifier.height(d.px(4f)))
                    T(
                        text = "אופציונלי · נשמר מקומית במכשיר בלבד · עד 32 תווים",
                        color = Palette.HintText.copy(alpha = 0.78f),
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(21f)),
                    )
                }
                T(
                    text = "BACK ביטול · OK בחירה",
                    color = Palette.HintText.copy(alpha = 0.65f),
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(19f)),
                )
            }
            Spacer(Modifier.height(d.px(18f)))

            Column(
                Modifier
                    .fillMaxWidth()
                    .panelSurface(d, d.px(24f))
                    .padding(horizontal = d.px(28f), vertical = d.px(14f))
            ) {
                T(
                    text = "הכינוי",
                    color = Palette.HintText.copy(alpha = 0.75f),
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(19f)),
                )
                NicknameDraftField(
                    draft = draft,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(42f),
                        lineHeight = d.sp(50f),
                        fontWeight = FontWeight.Medium,
                    ),
                    textColor = Palette.Text,
                    placeholderColor = Palette.HintText.copy(alpha = 0.48f),
                )
            }
            Spacer(Modifier.height(d.px(16f)))

            Row(
                Modifier.fillMaxWidth().weight(1f),
                horizontalArrangement = Arrangement.spacedBy(d.px(28f)),
            ) {
                Column(
                    Modifier
                        .weight(0.38f)
                        .fillMaxHeight()
                        .panelSurface(d, d.px(26f))
                        .padding(d.px(24f))
                ) {
                    T(
                        text = "תצוגה מקדימה",
                        color = Palette.Champagne,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(28f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    Spacer(Modifier.height(d.px(4f)))
                    T(
                        text = "ארבע התקופות · גבולות 05 · 12 · 17 · 22 לפי שעון המכשיר",
                        color = Palette.HintText.copy(alpha = 0.7f),
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(18f)),
                    )
                    Spacer(Modifier.height(d.px(14f)))
                    Column(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.SpaceEvenly,
                    ) {
                        greetingPreviews(draft).forEach { preview ->
                            Column(Modifier.fillMaxWidth()) {
                                T(
                                    text = "${preview.period} · ${preview.hours}",
                                    color = Palette.HintText.copy(alpha = 0.72f),
                                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(19f)),
                                )
                                T(
                                    text = preview.greeting,
                                    color = Palette.Text,
                                    maxLines = 2,
                                    style = TextStyle(
                                        fontFamily = HebrewFont,
                                        fontSize = d.sp(28f),
                                        lineHeight = d.sp(34f),
                                        fontWeight = FontWeight.Medium,
                                    ),
                                )
                            }
                        }
                    }
                }

                Column(Modifier.weight(0.62f).fillMaxHeight()) {
                    Column(
                        Modifier.fillMaxWidth().weight(1f),
                        verticalArrangement = Arrangement.spacedBy(d.px(10f)),
                    ) {
                        rows.forEachIndexed { rowIndex, keys ->
                            CompositionLocalProvider(LocalLayoutDirection provides rowDirection) {
                                Row(
                                    Modifier.fillMaxWidth().weight(1f),
                                    horizontalArrangement = Arrangement.spacedBy(d.px(10f)),
                                ) {
                                    keys.forEachIndexed { col, key ->
                                        ProfileKeyTile(
                                            label = key.label,
                                            focused = focus.row == rowIndex && focus.col == col,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    repeat(KeyboardColumns - keys.size) { Spacer(Modifier.weight(1f)) }
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(d.px(12f)))
                    Row(
                        Modifier.fillMaxWidth().height(d.px(80f)),
                        horizontalArrangement = Arrangement.spacedBy(d.px(12f)),
                    ) {
                        NICKNAME_ACTIONS.forEachIndexed { index, key ->
                            ProfileKeyTile(
                                label = key.label,
                                focused = focus.row == KeyboardRows && focus.col == index,
                                emphasized = key.action == TvKeyAction.Save,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NicknameDraftField(
    draft: String,
    style: TextStyle,
    textColor: Color,
    placeholderColor: Color,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val density = LocalDensity.current
    val caretStroke = with(density) { d.px(4f).toPx() }.coerceAtLeast(2f)
    val displayText = nicknameFieldText(draft)
    val hasDraft = draft.isNotEmpty()
    val caretX = remember(draft) { mutableFloatStateOf(0f) }
    val caretTop = remember(draft) { mutableFloatStateOf(0f) }
    val caretBottom = remember(draft) { mutableFloatStateOf(0f) }

    Box(modifier.clearAndSetSemantics { contentDescription = nicknameFieldDescription(draft) }) {
        BasicText(
            text = displayText,
            style = style.copy(
                color = if (hasDraft) textColor else placeholderColor,
                textDirection = nicknameTextDirection(displayText),
            ),
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout ->
                if (hasDraft) {
                    val width = layout.size.width.toFloat()
                    val height = layout.size.height.toFloat()
                    val cursor = layout.getCursorRect(nicknameCaretOffset(draft))
                    val x = cursor.left.coerceIn(0f, width)
                    val top = cursor.top.coerceIn(0f, height)
                    val bottom = cursor.bottom.coerceIn(0f, height)
                    if (caretX.floatValue != x) caretX.floatValue = x
                    if (caretTop.floatValue != top) caretTop.floatValue = top
                    if (caretBottom.floatValue != bottom) caretBottom.floatValue = bottom
                }
            },
        )
        if (hasDraft) {
            Canvas(Modifier.matchParentSize()) {
                if (caretBottom.floatValue > caretTop.floatValue) {
                    drawLine(
                        color = textColor,
                        start = Offset(caretX.floatValue, caretTop.floatValue),
                        end = Offset(caretX.floatValue, caretBottom.floatValue),
                        strokeWidth = caretStroke,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProfileKeyTile(
    label: String,
    focused: Boolean,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    val d = LocalDesign.current
    val radius = d.px(18f)
    Box(
        modifier
            .fillMaxHeight()
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused -> Color(0xFF4A3B34)
                        emphasized -> Color(0xCC2E2528)
                        else -> Color(0x991B1822)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        emphasized -> Palette.Champagne.copy(alpha = 0.5f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                contentDescription = label
                selected = focused
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = if (focused) Palette.Text else Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(29f),
                lineHeight = d.sp(34f),
                fontWeight = if (focused || emphasized) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}
