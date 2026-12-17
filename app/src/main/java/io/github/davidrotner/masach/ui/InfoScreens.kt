package io.github.davidrotner.masach.ui

import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val CREDIT_LINE = "עיצוב ופיתוח · David Rotner"
internal const val REPOSITORY_URL = "https://github.com/davidrotner/masach-launcher"
internal const val NOTICES_ASSET = "licenses/NOTO-FONTS-NOTICES.txt"
internal const val OFL_ASSET = "licenses/OFL-1.1.txt"
internal const val OLD_BUILD_WARNING = "גרסה ישנה, נדרש אימות"
internal const val UNIDENTIFIED_BUILD_MESSAGE = "הבנייה אינה מזוהה"
internal const val UNPAIRED_STATUS = "לא מחובר"
private val GIT_REVISION_REGEX = Regex("""^[0-9a-f]{7,40}$""")

internal data class AboutInfo(
    val versionName: String,
    val versionCode: Int,
    val channel: String,
    val gitRevision: String,
    val pairingStatus: String,
    val warning: String?,
)

internal fun aboutInfo(
    versionName: String,
    versionCode: Int,
    channel: String,
    gitRevision: String,
    pairingStatus: String = UNPAIRED_STATUS,
): AboutInfo {
    val name = versionName.trim().ifEmpty { "לא זמין" }
    val resolvedChannel = channel.trim().ifEmpty { "לא זמין" }
    val revision = gitRevision.trim()
    val revisionKnown = GIT_REVISION_REGEX.matches(revision)
    val notice = when {
        revisionKnown -> null
        versionCode == 1 -> OLD_BUILD_WARNING
        else -> UNIDENTIFIED_BUILD_MESSAGE
    }
    return AboutInfo(
        versionName = name,
        versionCode = versionCode,
        channel = resolvedChannel,
        gitRevision = revision.ifEmpty { "לא זמין" },
        pairingStatus = pairingStatus,
        warning = notice,
    )
}

internal val CREDITS_TABS = listOf("מאגר GitHub", "הודעות גופנים", "SIL OFL 1.1")

internal fun licenseAssetForTab(tab: Int): String? = when (tab) {
    1 -> NOTICES_ASSET
    2 -> OFL_ASSET
    else -> null
}

internal fun Modifier.panelSurface(d: Design, radius: Dp): Modifier = drawBehind {
    val radiusPx = radius.toPx()
    drawRoundRect(
        // Quiet glass over the blurred wallpaper backdrop.
        color = Color(0x14FFFFFF),
        cornerRadius = CornerRadius(radiusPx),
    )
    drawRoundRect(
        color = Color(0x1FF6E5D4),
        cornerRadius = CornerRadius(radiusPx),
        style = Stroke(d.stroke(1f)),
    )
}

internal enum class AboutEntry(val label: String) {
    RemoteTest("בדיקת שלט"),
    Motion("תנועת רקע"),
    Credits("רישיונות"),
}

internal fun moveAboutEntryFocus(current: AboutEntry, direction: NavDirection): AboutEntry {
    val next = moveGridIndex(
        index = current.ordinal,
        count = AboutEntry.entries.size,
        columns = AboutEntry.entries.size,
        direction = direction,
        rtl = true,
    )
    return AboutEntry.entries[next.coerceIn(0, AboutEntry.entries.lastIndex)]
}

internal fun aboutEntryLabel(entry: AboutEntry, motionEnabled: Boolean): String = when (entry) {
    AboutEntry.Motion -> if (motionEnabled) "תנועת רקע: פעילה" else "תנועת רקע: כבויה"
    else -> entry.label
}

@Composable
internal fun AboutOverlay(
    modifier: Modifier = Modifier,
    focusedEntry: AboutEntry = AboutEntry.RemoteTest,
    pairingStatus: String = UNPAIRED_STATUS,
    snapshot: io.github.davidrotner.masach.data.SystemMetrics.Snapshot? = null,
    motionEnabled: Boolean = false,
) {
    val d = LocalDesign.current
    val info = remember(pairingStatus) {
        aboutInfo(
            versionName = BuildConfig.VERSION_NAME,
            versionCode = BuildConfig.VERSION_CODE,
            channel = BuildConfig.RELEASE_CHANNEL,
            gitRevision = BuildConfig.GIT_REVISION,
            pairingStatus = pairingStatus,
        )
    }
    val storage = snapshot?.let {
        String.format(java.util.Locale.US, "%.1f GB", it.freeStorageGb)
    } ?: "—"
    val memory = snapshot?.let {
        String.format(java.util.Locale.US, "%.1f GB", (it.totalMemMb - it.usedMemMb).coerceAtLeast(0) / 1024f)
    } ?: "—"
    ScreenFrame(
        title = "אודות",
        crumb = "הגדרות",
        modifier = modifier,
        list = {
            ScreenRow(SettingsIcon.Remote, AboutEntry.RemoteTest.label, focusedEntry == AboutEntry.RemoteTest)
            ScreenRow(SettingsIcon.Move, AboutEntry.Motion.label, focusedEntry == AboutEntry.Motion,
                status = if (motionEnabled) "פעילה" else "כבויה")
            ScreenRow(SettingsIcon.Doc, AboutEntry.Credits.label, focusedEntry == AboutEntry.Credits)
        },
        stage = {
            StageHeader("אודות", "מסך ${info.versionName}", info.pairingStatus)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(d.px(24f))) {
                AboutTile("אחסון פנוי", storage, Modifier.weight(1f), ltr = true)
                AboutTile("זיכרון פנוי", memory, Modifier.weight(1f), ltr = true)
            }
            info.warning?.let { warning ->
                Spacer(Modifier.height(d.px(22f)))
                T(
                    text = warning,
                    color = Palette.HintText.copy(alpha = 0.7f),
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
                    modifier = Modifier.semantics { contentDescription = warning },
                )
            }
        },
    )
}

@Composable
private fun AboutTile(label: String, value: String, modifier: Modifier, ltr: Boolean = false) {
    val d = LocalDesign.current
    Column(
        modifier
            .background(Color(0x0BFFFFFF), RoundedCornerShape(d.px(24f)))
            .padding(horizontal = d.px(28f), vertical = d.px(22f))
    ) {
        T(text = label, color = Palette.Eyebrow.copy(alpha = 0.8f), style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)))
        Spacer(Modifier.height(d.px(6f)))
        val text = if (ltr) "\u2066$value\u2069" else value
        T(
            text = text,
            color = Palette.Text,
            maxLines = 1,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(34f), fontWeight = FontWeight.Light),
        )
    }
}

@Composable
private fun AboutPill(label: String, focused: Boolean) {
    val d = LocalDesign.current
    val shape = RoundedCornerShape(percent = 50)
    Box(
        Modifier
            .then(
                if (focused) {
                    Modifier
                        .background(Palette.ApplyBg, shape)
                        .drawBehind {
                            drawRoundRect(
                                color = Palette.Focus,
                                cornerRadius = CornerRadius(size.height / 2f),
                                style = Stroke(d.stroke(4f)),
                            )
                        }
                } else {
                    Modifier.background(Color(0x0FFFFFFF), shape)
                }
            )
            .semantics {
                contentDescription = label
                role = Role.Button
                selected = focused
            }
            .padding(horizontal = d.px(50f), vertical = d.px(22f)),
    ) {
        T(
            text = label,
            color = if (focused) Palette.ApplyFg else Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(29f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    Row(
        modifier
            .fillMaxWidth()
            .padding(vertical = d.px(12f))
            .semantics(mergeDescendants = true) {
                contentDescription = "$label: $value"
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        T(
            text = label,
            color = Palette.HintText.copy(alpha = 0.72f),
            modifier = Modifier.width(d.px(250f)),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
        )
        T(
            text = value,
            color = Palette.Text,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(30f),
                lineHeight = d.sp(38f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
internal fun CreditsOverlay(
    selectedTab: Int,
    scrollState: ScrollState,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val context = LocalContext.current
    val tab = selectedTab.coerceIn(0, CREDITS_TABS.lastIndex)
    val asset = licenseAssetForTab(tab)
    var document by remember(asset) { mutableStateOf<String?>(null) }
    var failed by remember(asset) { mutableStateOf(false) }

    LaunchedEffect(asset) {
        scrollState.scrollTo(0)
        if (asset == null) return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching {
                context.assets.open(asset).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
        }
        result.onSuccess { document = it }.onFailure { failed = true }
    }

    ScreenFrame(
        title = "רישיונות",
        crumb = "אודות",
        modifier = modifier,
        list = {
            CREDITS_TABS.forEachIndexed { index, label ->
                ScreenRow(if (index == 0) SettingsIcon.Open else SettingsIcon.Doc, label, index == tab)
            }
            Spacer(Modifier.height(d.px(20f)))
            T(
                text = CREDIT_LINE,
                color = Palette.HintText.copy(alpha = 0.7f),
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
                modifier = Modifier.semantics { contentDescription = CREDIT_LINE },
            )
        },
        stage = {
            StageHeader(
                "רישיונות",
                CREDITS_TABS[tab],
                if (asset == null) "OK לפתיחה" else "ימינה ושמאלה להחלפה · למעלה ולמטה לגלילה",
            )
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(d.px(26f)))
                    .background(Color(0x0DFFFFFF))
            ) {
                when {
                    asset == null -> Column(
                        Modifier.fillMaxSize().padding(d.px(34f)),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        T(
                            text = "מאגר הפרויקט",
                            color = Palette.Champagne,
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(32f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        Spacer(Modifier.height(d.px(14f)))
                        T(
                            text = REPOSITORY_URL,
                            color = Palette.Text,
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(34f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        Spacer(Modifier.height(d.px(18f)))
                        T(
                            text = "OK לפתיחת המאגר ב־GitHub",
                            color = Palette.HintText,
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(25f)),
                        )
                        Spacer(Modifier.height(d.px(8f)))
                        T(
                            text = "הקרדיט והרישיונות זמינים בשלט גם ללא חיבור לרשת.",
                            color = Palette.HintText.copy(alpha = 0.72f),
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(21f)),
                        )
                    }
                    failed -> Column(
                        Modifier.fillMaxSize().padding(d.px(34f)),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        T(
                            text = "לא ניתן לקרוא את הקובץ המצורף ($asset)",
                            color = Palette.Text,
                            textAlign = TextAlign.Center,
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)),
                        )
                    }
                    document == null -> Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        T(
                            text = "טוען את הקובץ המצורף…",
                            color = Palette.HintText,
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(25f)),
                        )
                    }
                    else -> {
                        val content = document.orEmpty()
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .verticalScroll(scrollState)
                                    .padding(d.px(28f))
                            ) {
                                T(
                                    text = content,
                                    color = Palette.Text,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Start,
                                    style = TextStyle(
                                        fontFamily = HebrewFont,
                                        fontSize = d.sp(24f),
                                        lineHeight = d.sp(35f),
                                        fontWeight = FontWeight.Normal,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        },
    )
}
