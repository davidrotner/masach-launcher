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
import io.github.davidrotner.masach.remote.transfers.TransferGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.TransferMediaType

private fun transferMediaLabel(type: TransferMediaType): String = when (type) {
    TransferMediaType.JPEG -> "JPEG"
    TransferMediaType.PNG -> "PNG"
}

/**
 * Local-only physical per-request approval window for one guest JPEG/PNG
 * upload attempt. Only physical remote OK/Back (handled by Home's preview key
 * handler) can resolve it; no network command reaches this approval UI.
 */
@Composable
internal fun TransferGuestApprovalOverlay(
    prompt: TransferGuestApprovalPrompt,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val media = transferMediaLabel(prompt.mediaType)
    val sizeMb = ((prompt.sizeBytes + 1_048_575L) / 1_048_576L).coerceAtLeast(1L)
    val body = "בקשת אורח להעלות תמונת $media בגודל עד $sizeMb מגה-בייט. " +
        "אישור פיזי בשלט בלבד: OK לאשר פעם אחת, Back לדחות."
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .fillMaxSize()
                .background(Color(0xF20C0A11))
                .semantics { contentDescription = body },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth(0.72f)
                    .panelSurface(d, d.px(30f))
                    .padding(horizontal = d.px(36f), vertical = d.px(30f)),
            ) {
                T(
                    text = "אישור העלאת תמונה מאורח",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(42f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(14f)))
                T(
                    text = "האורח מבקש להעביר תמונת $media (עד $sizeMb מגה-בייט) אל מסך הבית. " +
                        "אישור חד-פעמי בשלט הפיזי בלבד; לא נשמרת העתק קבוע על המסך.",
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(25f),
                        lineHeight = d.sp(32f),
                    ),
                )
                Spacer(Modifier.height(d.px(18f)))
                T(
                    text = "אישור פיזי בלבד · OK לאשר · Back לדחות · ברירת מחדל: דחייה",
                    color = Palette.Champagne,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(24f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
    }
}
