package io.github.davidrotner.masach.ui.personalwallpaper

import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.ui.Design
import io.github.davidrotner.masach.ui.HebrewFont
import io.github.davidrotner.masach.ui.LocalDesign
import io.github.davidrotner.masach.ui.Palette
import io.github.davidrotner.masach.ui.T

private fun Modifier.personalPanelSurface(d: Design, radius: Dp): Modifier = drawBehind {
    val radiusPx = radius.toPx()
    drawRoundRect(color = Color(0xE61C1922), cornerRadius = CornerRadius(radiusPx))
    drawRoundRect(
        color = Color(0x33F6E5D4),
        cornerRadius = CornerRadius(radiusPx),
        style = Stroke(d.stroke(1f)),
    )
}

internal fun personalWallpaperPhysicalKey(key: Key): PersonalWallpaperPhysicalKey = when (key) {
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> PersonalWallpaperPhysicalKey.OK
    Key.Back, Key.Escape -> PersonalWallpaperPhysicalKey.BACK
    Key.DirectionLeft -> PersonalWallpaperPhysicalKey.LEFT
    Key.DirectionRight -> PersonalWallpaperPhysicalKey.RIGHT
    else -> PersonalWallpaperPhysicalKey.OTHER
}

/**
 * Full-bleed Home background for a decoded private wallpaper. Callers apply
 * the same Dock tint/scrim layers used by the bundled static scene and stop
 * composing this node as soon as the state leaves Personal.
 */
@Composable
fun PersonalWallpaperBackground(
    image: AndroidPersonalWallpaperHomeImage?,
    modifier: Modifier = Modifier,
) {
    if (image == null || image.isRecycled) return
    Image(
        bitmap = image.bitmap.asImageBitmap(),
        contentDescription = null,
        modifier = modifier.fillMaxSize(),
        contentScale = ContentScale.Crop,
    )
}

/** Persistent truthful error notice for bundled fallback (no bytes/paths). */
@Composable
fun PersonalWallpaperFailureBanner(
    failure: PersonalWallpaperFailure,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val message = personalWallpaperFailureMessage(failure)
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .background(Palette.ToastBg, RoundedCornerShape(d.px(22f)))
                .padding(horizontal = d.px(26f), vertical = d.px(12f))
                .semantics { contentDescription = message },
        ) {
            T(
                text = message,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(23f),
                    lineHeight = d.sp(28f),
                    fontWeight = FontWeight.Normal,
                ),
            )
        }
    }
}

/** Owner-only hint shown over a verified displayed M1 image, never for guests. */
@Composable
fun PersonalWallpaperOwnerActionHint(
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val message = "שמירה כרקע אישי: OK לתצוגה מקדימה · Back לסגירה"
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .background(Palette.ToastBg, RoundedCornerShape(d.px(22f)))
                .padding(horizontal = d.px(26f), vertical = d.px(12f))
                .semantics { contentDescription = message },
        ) {
            T(
                text = message,
                color = Palette.Champagne,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(23f),
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
}

@Composable
fun PersonalWallpaperM1PreparingOverlay(
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val message = "מכין תצוגה מקדימה לרקע אישי… · Back לביטול"
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .fillMaxSize()
                .background(Color(0xF20C0A11))
                .semantics { contentDescription = message },
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .fillMaxWidth(0.62f)
                    .personalPanelSurface(d, d.px(26f))
                    .padding(horizontal = d.px(34f), vertical = d.px(28f)),
            ) {
                T(
                    text = "מכין תצוגה מקדימה",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(40f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(12f)))
                T(
                    text = "התמונה נבדקת, מנוקה ממטא-דאטה ונשמרת בזיכרון בלבד " +
                        "עד לאישור פיזי נפרד. Back מבטל.",
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(24f),
                        lineHeight = d.sp(31f),
                    ),
                )
            }
        }
    }
}

/**
 * Local preview for the M1 save-as-wallpaper action. Shows only the sanitized
 * preview bitmap (no original metadata). CANCEL is selected by default; Save
 * requires moving selection and a separate fresh physical OK press handled by
 * Home's physical key reducer.
 */
@Composable
fun PersonalWallpaperM1PreviewOverlay(
    state: PersonalWallpaperM1UiState.Previewing,
    previewImage: AndroidPersonalWallpaperHomeImage?,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val body = "תצוגה מקדימה של רקע אישי מהתמונה שאושרה. ברירת מחדל: ביטול. " +
        "חצים לבחירה, OK על שמירה כרקע יאשר פעם אחת, Back יבטל."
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
                    .fillMaxWidth(0.78f)
                    .personalPanelSurface(d, d.px(28f))
                    .padding(horizontal = d.px(32f), vertical = d.px(24f)),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                T(
                    text = "שמירה כרקע אישי",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(38f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(10f)))
                T(
                    text = "תצוגה מקדימה מקומית בלבד. התמונה המקורית נמחקה מהאחסון הזמני " +
                        "ולא נשמרת; רק תמונה מנוקה תישמר לאחר אישור.",
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(22f),
                        lineHeight = d.sp(28f),
                    ),
                )
                Spacer(Modifier.height(d.px(14f)))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(d.px(250f))
                        .clip(RoundedCornerShape(d.px(20f)))
                        .background(Color(0xFF101018)),
                    contentAlignment = Alignment.Center,
                ) {
                    val image = previewImage
                    if (image != null && !image.isRecycled) {
                        Image(
                            bitmap = image.bitmap.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
                Spacer(Modifier.height(d.px(14f)))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(d.px(18f), Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PreviewActionPill(
                        label = "ביטול (ברירת מחדל)",
                        selected = state.choice == PersonalWallpaperPreviewChoice.CANCEL,
                        width = d.px(270f),
                    )
                    PreviewActionPill(
                        label = if (state.saving) "שומר…" else "שמירה כרקע",
                        selected = state.choice == PersonalWallpaperPreviewChoice.SAVE,
                        width = d.px(270f),
                    )
                }
                Spacer(Modifier.height(d.px(10f)))
                T(
                    text = "אישור פיזי נפרד בשלט בלבד · Back לביטול · ברירת מחדל: ביטול",
                    color = Palette.Champagne,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(21f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
        }
    }
}

@Composable
private fun PreviewActionPill(
    label: String,
    selected: Boolean,
    width: Dp,
) {
    val d = LocalDesign.current
    Box(
        Modifier
            .width(width)
            .background(
                if (selected) Palette.Focus else Color(0xCC231F28),
                RoundedCornerShape(d.px(22f)),
            )
            .padding(horizontal = d.px(20f), vertical = d.px(14f)),
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = if (selected) Palette.ApplyFg else Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(24f),
                fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}
