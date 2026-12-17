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
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUiState

/**
 * Local-only physical per-request approval window for one Home screenshot.
 * Only physical remote OK captures once; Back rejects. The default outcome on
 * timeout/focus/lifecycle/session/authorization change is rejection and no
 * image is sent to this UI layer.
 */
@Composable
internal fun ScreenshotApprovalOverlay(
    state: ScreenshotUiState.AwaitingApproval,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val body = "בקשת צילום מסך הבית. אישור פיזי חד-פעמי בשלט בלבד: OK לצלם את מסך הבית פעם אחת, Back לדחות. " +
        "לא ייכללו אפליקציות חיצוניות, חלונות מעבר או תוכן מוגן."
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
                    text = "אישור צילום מסך הבית",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(42f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(16f)))
                T(
                    text = "הצילום מוגבל לחלון מסך הבית של מסך בלבד. לא ייכללו אפליקציות חיצוניות, חלוניות, " +
                        "שדות סיסמה או תוכן מוגן.",
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(25f),
                        lineHeight = d.sp(32f),
                    ),
                )
                Spacer(Modifier.height(d.px(18f)))
                T(
                    text = "אישור פיזי חד-פעמי בלבד · OK לצילום אחד · Back לדחייה · ברירת מחדל: דחייה",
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
