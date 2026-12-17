package io.github.davidrotner.masach.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection

/**
 * Local-only physical per-request approval window for one guest MP4 upload
 * attempt or a guest `transfer.ready` item waiting behind the controller gate.
 * Only physical remote OK/Back (routed by Home) can resolve it; no network
 * command reaches this consent path. No hash, URL or media bytes are shown.
 */
@Composable
internal fun VideoTransferGuestApprovalOverlay(
    sizeBytes: Long?,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val sizeMb = sizeBytes?.let { ((it + 1_048_575L) / 1_048_576L).coerceAtLeast(1L) }
    val sizeText = if (sizeMb != null) " עד $sizeMb מגה-בייט" else ""
    val body = "בקשת אורח להעביר סרטון MP4$sizeText. " +
        "אישור פיזי בשלט בלבד: OK לאשר פעם אחת, Back לדחות."
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        ApprovalPrompt(
            eyebrow = "מהטלפון של אורח",
            title = "לנגן את הסרטון?",
            detail = if (sizeMb != null) "סרטון עד $sizeMb מגה-בייט" else "",
            accept = "ניגון",
            description = body,
            modifier = modifier,
        )
    }
}
