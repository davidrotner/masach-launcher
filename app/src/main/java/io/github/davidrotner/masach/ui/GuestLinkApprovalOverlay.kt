package io.github.davidrotner.masach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalLayoutDirection
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.LinkMode

private fun promptRoleText(prompt: GuestLinkApprovalPrompt): String = when (prompt.requesterRole.wire) {
    "guest_share" -> "שיתוף אורח"
    "family_remote" -> "שלט משפחתי"
    "room_owner" -> "בעלים בבית"
    else -> "גישה מרוחקת"
}

private fun promptModeText(mode: LinkMode): String = when (mode) {
    LinkMode.AUTO -> "ניתוב אוטומטי"
    LinkMode.PLAYER -> "נגן המסך"
    LinkMode.BROWSER -> "דפדפן מאושר"
}

/**
 * Local-only physical approval window for a guest's single openLink item.
 * Only the local physical remote OK/Back events (handled by Home's preview key
 * handler) resolve it; network commands never reach this approval path.
 */
@Composable
internal fun GuestLinkApprovalOverlay(
    prompt: GuestLinkApprovalPrompt,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val room = prompt.roomName.ifBlank { "החדר" }
    val role = promptRoleText(prompt)
    val access = promptModeText(prompt.openMode)
    val body = "בקשת פתיחת קישור מחדר $room · $role · $access. " +
        "אישור פיזי בשלט בלבד: OK לאשר, Back לדחות."
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        ApprovalPrompt(
            eyebrow = "מהטלפון · $room",
            title = "לפתוח את הקישור?",
            detail = role,
            accept = "פתיחה",
            description = body,
            modifier = modifier,
        )
    }
}
