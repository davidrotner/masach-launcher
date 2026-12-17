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
                    text = "אישור העברת סרטון מאורח",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(42f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(14f)))
                T(
                    text = "האורח מבקש להעביר סרטון MP4$sizeText אל מסך הבית. " +
                        "הניגון מתחיל רק לאחר אישור פיזי חד-פעמי בשלט; לא נשמרת העתק קבוע על המסך.",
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
