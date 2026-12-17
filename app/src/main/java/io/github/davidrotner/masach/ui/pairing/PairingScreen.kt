package io.github.davidrotner.masach.ui.pairing

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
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
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.ui.HebrewFont
import io.github.davidrotner.masach.ui.LocalDesign
import io.github.davidrotner.masach.ui.Palette
import io.github.davidrotner.masach.ui.T
import io.github.davidrotner.masach.ui.panelSurface
import io.github.davidrotner.masach.ui.remotehome.RemoteHomePairingPendingListener
import io.github.davidrotner.masach.ui.remotehome.RemoteHomePairingPendingRuntime
import io.github.davidrotner.masach.ui.pairing.PairingUiState.ConsoleApproved
import io.github.davidrotner.masach.ui.pairing.PairingUiState.ConsoleCode
import io.github.davidrotner.masach.ui.pairing.PairingUiState.ConsoleHost
import io.github.davidrotner.masach.ui.pairing.PairingUiState.ConsolePending
import io.github.davidrotner.masach.ui.pairing.PairingUiState.ConsoleStarting
import io.github.davidrotner.masach.ui.pairing.PairingUiState.Grants
import io.github.davidrotner.masach.ui.pairing.PairingUiState.Overview
import io.github.davidrotner.masach.ui.pairing.PairingUiState.PhoneApproval
import io.github.davidrotner.masach.ui.pairing.PairingUiState.PhoneResult
import io.github.davidrotner.masach.ui.pairing.PairingUiState.PhoneRole
import io.github.davidrotner.masach.ui.pairing.PairingUiState.PhoneSession
import io.github.davidrotner.masach.ui.pairing.PairingUiState.PhoneStarting
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private val PairingErrorTextColor = Color(0xFFFFB4A9)
private val PairingSuccessTextColor = Color(0xFFB8E6C8)
private val PairingCardSurface = Color(0xCC231F28)
private val PairingFocusedSurface = Color(0xFF4A3B34)
private val PairingMutedSurface = Color(0xCC1A1720)

private val SESSION_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter
    .ofPattern("dd/MM/yyyy HH:mm", Locale.US)
    .withZone(ZoneOffset.UTC)

internal fun pairingKey(key: Key): PairingKey? = when (key) {
    Key.DirectionUp -> PairingKey.Up
    Key.DirectionDown -> PairingKey.Down
    Key.DirectionLeft -> PairingKey.Left
    Key.DirectionRight -> PairingKey.Right
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> PairingKey.Ok
    Key.Back, Key.Escape -> PairingKey.Back
    else -> null
}

internal fun spacedMatchingNumber(number: String): String =
    number.toList().joinToString(" ")

internal fun maskedConsoleCode(length: Int): String {
    val filled = length.coerceIn(0, CONSOLE_CODE_LENGTH)
    return buildString {
        repeat(filled) { append('●') }
        repeat(CONSOLE_CODE_LENGTH - filled) { append('·') }
    }
}

internal fun spacedPhoneCode(code: String): String =
    code.chunked(2).joinToString("  ")

/**
 * Standalone full-screen Compose TV pairing and management screen.
 *
 * Integration contract (see PairingHomeHooks.kt for the precise Home hooks):
 * - mount as the active screen/overlay; it requests focus on itself, consumes
 *   every D-pad/OK/Back key through `onPreviewKeyEvent` (single-fire on key
 *   repeat) and never uses Material text fields, IME or saved state;
 * - [onClose] is called on Back from the overview menu. The host must also
 *   gate any ancestor `onPreviewKeyEvent` handler while this screen is visible;
 * - [homeHooks] receives the synchronous physical approval open/close contract
 *   and local paired-status changes. Only local D-pad events reach the
 *   controller; there is no remote approval entry point;
 * - [gateways] defaults to the production real `remote.pairing` facilities via
 *   [createAndroidPairingGateways]; tests inject synthetic gateways;
 * - disposal cancels pending local claim work, closes/dismisses any active
 *   approval modal, clears code buffers and discards pending Keystore keys.
 *   Home settings/apps/order/nickname are never touched.
 */
@Composable
internal fun PairingScreen(
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    gateways: PairingGateways? = null,
    homeHooks: PairingHomeHooks = PairingHomeHooks.None,
) {
    val context = LocalContext.current
    val latestOnClose = rememberUpdatedState(onClose)
    val latestHomeHooks = rememberUpdatedState(homeHooks)
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val resolvedGateways = remember(context, gateways) {
        gateways ?: createAndroidPairingGateways(
            context = context.applicationContext,
            approvalHost = object : PairingApprovalHost {
                override fun onApprovalModalOpened(kind: String) {
                    // Called synchronously from presentForPhysicalApproval on
                    // the UI context before the modal can accept any key.
                    PairingHomeApprovalHost(latestHomeHooks.value).onApprovalModalOpened(kind)
                }

                override fun onApprovalModalClosed(kind: String, outcome: String) {
                    val deliver = {
                        PairingHomeApprovalHost(latestHomeHooks.value)
                            .onApprovalModalClosed(kind, outcome)
                    }
                    if (Looper.myLooper() == Looper.getMainLooper()) {
                        deliver()
                    } else {
                        mainHandler.post { deliver() }
                    }
                }
            },
        )
    }
    val tvInfo = remember { pairingVersionInfo() }
    val controller = remember(resolvedGateways, tvInfo) {
        PairingController(
            gateways = resolvedGateways,
            tvInfo = tvInfo,
            onPairedStatusChanged = { paired, roomName ->
                latestHomeHooks.value.onPairingStatusChanged(paired, roomName)
            },
            onClose = { latestOnClose.value() },
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }

    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    DisposableEffect(controller) {
        // The WSS pairing.pending frame is only an advisory hint; the
        // authoritative mTLS session poll still decides whether to present
        // the local physical approval modal.
        val handle = RemoteHomePairingPendingRuntime.registerListener(
            RemoteHomePairingPendingListener { pending ->
                val current = controller.state.value
                if (current is PhoneSession &&
                    current.session.pairingSessionId == pending.pairingSessionId
                ) {
                    scope.launch { controller.run(PairingCommand.PollPhoneSession) }
                }
            },
        )
        onDispose { handle.close() }
    }
    val focusRequester = remember { FocusRequester() }
    var uiNow by remember { mutableStateOf(Instant.now()) }

    LaunchedEffect(controller) {
        runCatching { focusRequester.requestFocus() }
        controller.run(PairingCommand.RefreshOverview)
    }
    LaunchedEffect(state) {
        uiNow = Instant.now()
    }
    LaunchedEffect(controller) {
        var tick = 0
        while (isActive) {
            delay(500L)
            controller.tick()
            val current = controller.state.value
            if (current is ConsolePending ||
                current is PhoneSession ||
                current is PhoneApproval
            ) {
                uiNow = Instant.now()
            }
            tick++
            if (tick % 3 == 0) {
                when (current) {
                    is ConsolePending -> controller.run(PairingCommand.PollConsoleClaim)
                    is PhoneSession -> controller.run(PairingCommand.PollPhoneSession)
                    else -> Unit
                }
            }
        }
    }

    val d = LocalDesign.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .fillMaxSize()
                .background(Color(0xFA0C0A11))
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown &&
                        event.nativeKeyEvent.repeatCount == 0
                    ) {
                        val key = pairingKey(event.key)
                        if (key != null) {
                            val command = controller.onKey(key)
                            if (command != null) {
                                scope.launch { controller.run(command) }
                            }
                        }
                    }
                    true
                }
        ) {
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
                    Column(Modifier.weight(1f)) {
                        T(
                            text = "צימוד וניהול חיבור",
                            color = Palette.Text,
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(46f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        Spacer(Modifier.height(d.px(4f)))
                        T(
                            text = screenSubtitle(state),
                            color = Palette.HintText.copy(alpha = 0.78f),
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(21f),
                            ),
                        )
                    }
                    Spacer(Modifier.width(d.px(18f)))
                    T(
                        text = screenHint(state),
                        color = Palette.HintText.copy(alpha = 0.68f),
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(19f),
                        ),
                    )
                }
                Spacer(Modifier.height(d.px(16f)))
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (val current = state) {
                        is Overview -> OverviewContent(current)
                        is ConsoleHost -> ConsoleHostContent(current)
                        is ConsoleCode -> ConsoleCodeContent(current)
                        is ConsoleStarting -> CenteredMessage(
                            title = "מתחברים לשרת הבית ומגישים את הקוד…",
                            body = "הקוד נשלח פעם אחת ואינו נשמר. אין לסגור את המסך עד לסיום. BACK לביטול.",
                        )
                        is ConsolePending -> ConsolePendingContent(current, uiNow)
                        is ConsoleApproved -> ConsoleApprovedContent(current)
                        is PhoneRole -> PhoneRoleContent(current)
                        is PhoneStarting -> CenteredMessage(
                            title = "יוצר קוד צימוד מאובטח לטלפון…",
                            body = "הקוד נשמר בזיכרון המסך בלבד ואינו נשמר במכשיר. BACK לביטול.",
                        )
                        is PhoneSession -> PhoneSessionContent(current, uiNow)
                        is PhoneApproval -> PhoneApprovalContent(current, uiNow)
                        is PhoneResult -> PhoneResultContent(current)
                        is Grants -> GrantsContent(current)
                    }
                }
            }
        }
    }
}

private fun screenSubtitle(state: PairingUiState): String = when (state) {
    is Overview -> "צימוד טלוויזיה, חיבור טלפון, הרשאות וניתוק מקומי"
    is ConsoleHost, is ConsoleCode, is ConsoleStarting, is ConsolePending, is ConsoleApproved ->
        "צימוד לקונסולה המקומית · מפתח ב־Android Keystore · HTTPS מאומת"
    is PhoneRole, is PhoneStarting, is PhoneSession, is PhoneApproval, is PhoneResult ->
        "חיבור טלפון · כתובת קבועה /pair ללא סוד · אישור פיזי בשלט"
    is Grants -> "הרשאות הטלפון של החדר · ביטול וניתוק מקומי ללא שינוי במסך הבית"
}

private fun screenHint(state: PairingUiState): String = when (state) {
    is Overview -> "← → בחירה · OK פתיחה · BACK סגירה"
    is ConsoleHost -> "← → ↑ ↓ ניווט · OK הקלדה · BACK ביטול"
    is ConsoleCode -> "← → ↑ ↓ ניווט · OK הקלדת ספרה · BACK חזרה"
    is ConsoleStarting -> "BACK ביטול"
    is ConsolePending -> if (state.cancelling) "מבטל…" else "BACK ביטול"
    is ConsoleApproved -> "OK או BACK המשך"
    is PhoneRole -> "← → בחירת סוג גישה · OK יצירת קוד · BACK חזרה"
    is PhoneStarting -> "BACK ביטול"
    is PhoneSession -> if (state.cancelling) "מבטל…" else "BACK ביטול הקוד"
    is PhoneApproval -> if (state.submitting) "שולח החלטה…" else "← → בחירה · OK הפעלה · BACK דחייה"
    is PhoneResult -> "OK או BACK המשך"
    is Grants -> when {
        state.busy -> "מבצע…"
        state.confirm != null -> "← → בחירה · OK הפעלה · BACK ביטול"
        else -> "← → ↑ ↓ ניווט · OK בחירה · BACK חזרה"
    }
}

@Composable
private fun MessageBanner(message: PairingMessage, modifier: Modifier = Modifier) {
    val d = LocalDesign.current
    val prefix = when (message.kind) {
        PairingMessageKind.Info -> "מידע · "
        PairingMessageKind.Success -> "הושלם · "
        PairingMessageKind.Error -> "שגיאה · "
    }
    val color = when (message.kind) {
        PairingMessageKind.Error -> PairingErrorTextColor
        PairingMessageKind.Success -> PairingSuccessTextColor
        PairingMessageKind.Info -> Palette.HintText
    }
    val surface = when (message.kind) {
        PairingMessageKind.Error -> Color(0xCC2E1F24)
        PairingMessageKind.Success -> Color(0xCC1F2E26)
        PairingMessageKind.Info -> Color(0xCC231F28)
    }
    Box(
        modifier
            .fillMaxWidth()
            .background(surface, RoundedCornerShape(d.px(16f)))
            .padding(horizontal = d.px(20f), vertical = d.px(12f))
    ) {
        T(
            text = prefix + message.text,
            color = color,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(22f),
                lineHeight = d.sp(29f),
            ),
        )
    }
}

@Composable
private fun CenteredMessage(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
    error: Boolean = false,
) {
    val d = LocalDesign.current
    Column(
        modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(40f), vertical = d.px(34f)),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        T(
            text = title,
            color = if (error) PairingErrorTextColor else Palette.Text,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(40f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.height(d.px(16f)))
        T(
            text = body,
            color = Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(25f),
                lineHeight = d.sp(34f),
            ),
        )
    }
}

@Composable
private fun ActionCard(
    title: String,
    description: String,
    actionLabel: String,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(22f)
    Column(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) PairingFocusedSurface else PairingCardSurface,
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = if (focused) Palette.Focus else Color(0x33FFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = focused
                contentDescription = "$title. $description. $actionLabel"
            }
            .padding(horizontal = d.px(24f), vertical = d.px(18f)),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            T(
                text = title,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(32f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(8f)))
            T(
                text = description,
                color = Palette.HintText,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(21f),
                    lineHeight = d.sp(28f),
                ),
            )
        }
        Spacer(Modifier.height(d.px(10f)))
        T(
            text = actionLabel,
            color = if (focused) Palette.Champagne else Palette.HintText.copy(alpha = 0.72f),
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
private fun KeyCap(
    label: String,
    focused: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val d = LocalDesign.current
    val radius = d.px(14f)
    Box(
        modifier
            .height(d.px(if (compact) 56f else 62f))
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) PairingFocusedSurface else PairingCardSurface,
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = if (focused) Palette.Focus else Color(0x33FFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = focused
                contentDescription = label
            },
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = Palette.Text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(if (label.length > 5) 20f else 25f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun KeyboardRow(
    labels: List<String>,
    focusedCol: Int,
    focusedRow: Boolean,
    maxCols: Int,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
) {
    val d = LocalDesign.current
    Row(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(d.px(8f)),
    ) {
        labels.forEachIndexed { col, label ->
            KeyCap(
                label = label,
                focused = focusedRow && col == focusedCol,
                compact = compact,
                modifier = Modifier.weight(1f),
            )
        }
        repeat((maxCols - labels.size).coerceAtLeast(0)) {
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun OverviewContent(state: Overview) {
    val d = LocalDesign.current
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(22f)),
        verticalArrangement = Arrangement.spacedBy(d.px(14f)),
    ) {
        state.message?.let { MessageBanner(it) }
        if (state.loading) {
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                CenteredMessage(
                    title = "בודקים אם הטלוויזיה מצומדת…",
                    body = "הבדיקה המקומית אינה פונה לרשת ואינה משנה את מסך הבית.",
                    modifier = Modifier.fillMaxSize(),
                )
            }
            return@Column
        }
        val paired = state.paired
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(PairingMutedSurface, RoundedCornerShape(d.px(20f)))
                .padding(horizontal = d.px(26f), vertical = d.px(20f))
        ) {
            if (paired != null) {
                Column {
                    T(
                        text = "הטלוויזיה צמודה לחדר ${paired.roomName}",
                        color = Palette.Text,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(34f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    Spacer(Modifier.height(d.px(10f)))
                    T(
                        text = "שרת הבית: ${paired.serverLabel}",
                        color = Palette.HintText,
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
                    )
                    Spacer(Modifier.height(d.px(6f)))
                    T(
                        text = "תוקף תעודת הטלוויזיה עד: ${SESSION_DATE_FORMAT.format(paired.certificateNotAfter)} UTC",
                        color = Palette.HintText,
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(22f)),
                    )
                    Spacer(Modifier.height(d.px(10f)))
                    T(
                        text = "חיבור טלפון דורש אישור פיזי בשלט לכל בקשת גישה. ביטול הרשאה או ניתוק מקומי אינם משנים את מסך הבית, האפליקציות או ההגדרות.",
                        color = Palette.HintText.copy(alpha = 0.86f),
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(21f),
                            lineHeight = d.sp(28f),
                        ),
                    )
                }
            } else {
                Column {
                    T(
                        text = "הטלוויזיה אינה מצומדת כרגע",
                        color = Palette.Text,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(34f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                    Spacer(Modifier.height(d.px(10f)))
                    T(
                        text = "מסך הבית ממשיך לעבוד כרגיל ללא שרת, טלפון או שלט רשת. כדי לחבר את הטלוויזיה, פתחו הזמנה לחדר בקונסולה המקומית של שרת הבית והקלידו כאן את שם השרת והקוד בן 8 הספרות.",
                        color = Palette.HintText,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(23f),
                            lineHeight = d.sp(31f),
                        ),
                    )
                }
            }
        }
        val actions = overviewActions(paired)
        Row(
            Modifier.fillMaxWidth().weight(0.62f),
            horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
        ) {
            actions.forEachIndexed { index, action ->
                val focused = state.focusAction.coerceIn(0, actions.lastIndex) == index
                val (title, description, actionLabel) = when (action) {
                    OverviewAction.CONSOLE_PAIRING -> Triple(
                        "צימוד לקונסולה",
                        "הזנת שם שרת מאומת וקוד בן 8 ספרות. המנהל משווה מספר התאמה ומאשר בקונסולה המקומית; השרת מקצה מזהה ומפתח לקוח.",
                        "OK להמשך",
                    )
                    OverviewAction.PHONE_PAIRING -> Triple(
                        "חיבור טלפון",
                        "יצירת כתובת קבועה /pair ללא סוד וקוד זמני נפרד לתפקיד נבחר. כל כניסה מטלפון דורשת אישור פיזי מפורש בשלט.",
                        "OK לבחירת סוג גישה",
                    )
                    OverviewAction.GRANTS_AND_UNPAIR -> Triple(
                        "הרשאות וניתוק",
                        "צפייה בהרשאות הטלפון של החדר, ביטול הרשאה מיידי וניתוק הצימוד המקומי של הטלוויזיה. מסך הבית נשמר.",
                        "OK לניהול",
                    )
                }
                ActionCard(
                    title = title,
                    description = description,
                    actionLabel = actionLabel,
                    focused = focused,
                    modifier = Modifier.weight(1f).fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun ConsoleHostContent(state: ConsoleHost) {
    val d = LocalDesign.current
    val rows = hostnameKeyRows()
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.spacedBy(d.px(10f)),
    ) {
        T(
            text = "שלב 1 · שם שרת הבית",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(32f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "הזינו שם דומיין מאומת שבבעלות הבית (לדוגמה hub.example.com). מותר HTTPS בלבד; לא כתובת IP, localhost, נתיב או סוד.",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(20f),
                lineHeight = d.sp(26f),
            ),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .background(PairingMutedSurface, RoundedCornerShape(d.px(14f)))
                .padding(horizontal = d.px(18f), vertical = d.px(10f))
        ) {
            T(
                text = "https://" + state.draft.ifEmpty { "שם שרת" },
                color = if (state.draft.isEmpty()) Palette.HintText.copy(alpha = 0.55f) else Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(26f),
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
        state.message?.let { MessageBanner(it) }
        Column(
            Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(d.px(6f)),
        ) {
            rows.forEachIndexed { row, labels ->
                KeyboardRow(
                    labels = labels,
                    focusedCol = state.focus.col,
                    focusedRow = state.focus.row == row,
                    maxCols = rows.maxOf { it.size },
                )
            }
            KeyboardRow(
                labels = HOST_ACTIONS.map { it.label },
                focusedCol = state.focus.col,
                focusedRow = state.focus.row == rows.size,
                maxCols = HOST_ACTIONS.size,
            )
        }
    }
}

@Composable
private fun ConsoleCodeContent(state: ConsoleCode) {
    val d = LocalDesign.current
    val rows = codeKeyRows()
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.spacedBy(d.px(10f)),
    ) {
        T(
            text = "שלב 2 · קוד זמני בן 8 ספרות",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(32f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "שרת: ${state.hostInput} · הקלידו את הקוד שהוצג בקונסולה המקומית. הקוד אינו נשמר במכשיר ואינו מוצג במלואו.",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(20f),
                lineHeight = d.sp(26f),
            ),
        )
        Box(
            Modifier
                .fillMaxWidth()
                .background(PairingMutedSurface, RoundedCornerShape(d.px(14f)))
                .padding(horizontal = d.px(18f), vertical = d.px(10f)),
            contentAlignment = Alignment.Center,
        ) {
            T(
                text = maskedConsoleCode(state.codeLength),
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(32f),
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
        state.message?.let { MessageBanner(it) }
        Column(
            Modifier.fillMaxWidth().weight(1f),
            verticalArrangement = Arrangement.spacedBy(d.px(8f)),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            rows.forEachIndexed { row, labels ->
                KeyboardRow(
                    labels = labels,
                    focusedCol = state.focus.col,
                    focusedRow = state.focus.row == row,
                    maxCols = rows.maxOf { it.size },
                    modifier = Modifier.fillMaxWidth(0.66f),
                    compact = true,
                )
            }
            KeyboardRow(
                labels = CODE_ACTIONS.map { it.label },
                focusedCol = state.focus.col,
                focusedRow = state.focus.row == rows.size,
                maxCols = CODE_ACTIONS.size,
                compact = true,
            )
        }
    }
}

@Composable
private fun ConsolePendingContent(state: ConsolePending, now: Instant) {
    val d = LocalDesign.current
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(40f), vertical = d.px(30f)),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        state.message?.let { MessageBanner(it) }
        T(
            text = "ממתינים לאישור בקונסולה המקומית",
            color = Palette.Text,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(38f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.height(d.px(12f)))
        T(
            text = "שרת: ${state.hostInput}",
            color = Palette.HintText,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
        )
        Spacer(Modifier.height(d.px(18f)))
        T(
            text = "מספר התאמה להשוואה מול הקונסולה",
            color = Palette.Champagne,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(21f)),
        )
        T(
            text = spacedMatchingNumber(state.verificationNumber),
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(64f),
                fontWeight = FontWeight.Medium,
                textDirection = TextDirection.Ltr,
            ),
        )
        Spacer(Modifier.height(d.px(12f)))
        T(
            text = "פתחו את הקונסולה המקומית של השרת ואשרו את בקשת הצימוד לאחר השוואת המספר. הבקשה בתוקף עוד ${formatCountdown(state.expiresAt, now)}; קוד שפג אינו מאשר גישה.",
            color = Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(23f),
                lineHeight = d.sp(31f),
            ),
        )
        Spacer(Modifier.height(d.px(16f)))
        T(
            text = if (state.cancelling) "מבטל ודוחס את המפתח המקורי…" else "BACK ביטול והסרת מפתח הצימוד המקומי",
            color = Palette.HintText.copy(alpha = 0.78f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(20f)),
        )
    }
}

@Composable
private fun ConsoleApprovedContent(state: ConsoleApproved) {
    CenteredMessage(
        title = "הצימוד הושלם",
        body = "הטלוויזיה צומדת לחדר ${state.paired.roomName} בשרת ${state.paired.serverLabel}. " +
            "השרת צורך את ההזמנה פעם אחת והמפתח הפרטי נשאר ב־Android Keystore. " +
            "מסך הבית נשמר ללא שינוי.\nOK או BACK להמשך.",
    )
}

@Composable
private fun PhoneRoleContent(state: PhoneRole) {
    val d = LocalDesign.current
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.spacedBy(d.px(12f)),
    ) {
        state.message?.let { MessageBanner(it) }
        T(
            text = "חיבור טלפון · בחירת סוג גישה",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(32f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "התפקיד יוצג בטלוויזיה ובחלון האישור הפיזי. ברירת המחדל היא שלט משפחתי בעל ההרשאה המצומצמת. כל בקשת כניסה תדרוש אישור מפורש בשלט; חדר שני ידרוש אישור משלו.",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
                lineHeight = d.sp(28f),
            ),
        )
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(16f)),
        ) {
            PAIRING_ROLES.forEach { role ->
                ActionCard(
                    title = roleLabel(role),
                    description = roleDescription(role),
                    actionLabel = if (state.selectedRole == role) "נבחר · OK ליצירת קוד" else "OK לבחירה ויצירת קוד",
                    focused = state.selectedRole == role,
                    modifier = Modifier.weight(1f).fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun PhoneSessionContent(state: PhoneSession, now: Instant) {
    val d = LocalDesign.current
    val session = state.session
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(32f), vertical = d.px(22f)),
        verticalArrangement = Arrangement.spacedBy(d.px(10f)),
    ) {
        state.message?.let { MessageBanner(it) }
        T(
            text = "חיבור טלפון · חדר ${session.roomName} · ${roleLabel(session.role)}",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(30f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
        ) {
            Column(
                Modifier
                    .weight(1.15f)
                    .fillMaxSize()
                    .background(PairingMutedSurface, RoundedCornerShape(d.px(18f)))
                    .padding(horizontal = d.px(22f), vertical = d.px(18f)),
                verticalArrangement = Arrangement.Center,
            ) {
                T(
                    text = "כתובת קבועה לטלפון (ללא סוד)",
                    color = Palette.Champagne,
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(21f)),
                )
                Spacer(Modifier.height(d.px(8f)))
                T(
                    text = session.fixedUrl,
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(28f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(10f)))
                T(
                    text = "אפשר לסרוק QR או להקליד את אותה כתובת בטלפון. הכתובת קבועה ואינה מכילה קוד, טוקן או סוד.",
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(20f),
                        lineHeight = d.sp(27f),
                    ),
                )
            }
            Column(
                Modifier
                    .weight(0.85f)
                    .fillMaxSize()
                    .background(PairingMutedSurface, RoundedCornerShape(d.px(18f)))
                    .padding(horizontal = d.px(22f), vertical = d.px(18f)),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                T(
                    text = "קוד זמני נפרד (להקלדה בטלפון)",
                    color = Palette.Champagne,
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(21f)),
                )
                Spacer(Modifier.height(d.px(6f)))
                T(
                    text = spacedPhoneCode(session.code),
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(52f),
                        fontWeight = FontWeight.Medium,
                        textDirection = TextDirection.Ltr,
                    ),
                )
                Spacer(Modifier.height(d.px(10f)))
                T(
                    text = "מספר התאמה להשוואה בשני המסכים",
                    color = Palette.HintText,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(21f),
                        lineHeight = d.sp(27f),
                    ),
                )
                T(
                    text = spacedMatchingNumber(session.verificationNumber),
                    color = Palette.Text,
                    textAlign = TextAlign.Center,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(28f),
                        fontWeight = FontWeight.Medium,
                        textDirection = TextDirection.Ltr,
                    ),
                )
            }
        }
        T(
            text = "הקוד בתוקף עוד ${formatCountdown(session.expiresAt, now)}. לאחר הקלדת הפרטים בטלפון תופיע בקשת צימוד עם החדר, סוג הגישה ומספר ההתאמה; רק אישור פיזי מפורש בשלט יאשר אותה, וברירת המחדל היא דחייה.",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
                lineHeight = d.sp(28f),
            ),
        )
        T(
            text = if (state.cancelling) "מבטל את הקוד המקומי…" else "BACK לביטול הקוד המקומי (לא נוצרת הרשאה)",
            color = Palette.HintText.copy(alpha = 0.78f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(20f)),
        )
    }
}

@Composable
private fun PhoneApprovalContent(state: PhoneApproval, now: Instant) {
    val d = LocalDesign.current
    val approval = state.approval
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(44f), vertical = d.px(30f)),
        verticalArrangement = Arrangement.spacedBy(d.px(12f)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        T(
            text = "אישור פיזי נדרש · בקשת צימוד מטלפון",
            color = Palette.Champagne,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(26f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "חדר ${approval.roomName}",
            color = Palette.Text,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(42f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "סוג הגישה: ${roleLabel(approval.role)}",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(30f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = roleDescription(approval.role),
            color = Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(22f),
                lineHeight = d.sp(29f),
            ),
        )
        T(
            text = "מספר התאמה",
            color = Palette.Champagne,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(23f),
            ),
        )
        T(
            text = spacedMatchingNumber(approval.verificationNumber),
            color = Palette.Champagne,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(30f),
                fontWeight = FontWeight.Medium,
                textDirection = TextDirection.Ltr,
            ),
        )
        T(
            text = "חלון האישור בתוקף עוד ${formatCountdown(approval.deadline, now)}. רק OK מפורש על ״אשר גישה״ יאשר; ברירת המחדל היא דחייה, ו-BACK דוחה תמיד. אין אישור מהטלפון או מהשרת.",
            color = Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(21f),
                lineHeight = d.sp(28f),
            ),
        )
        Spacer(Modifier.height(d.px(4f)))
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(22f)),
        ) {
            val options = listOf(
                Triple("אשר גישה", "אישור מפורש בשלט הפיזי. תיווצר הרשאה לתפקיד ${roleLabel(approval.role)} בחדר ${approval.roomName}.", "OK לאישור"),
                Triple("דחה", "ברירת המחדל הבטוחה. לא נוצרת הרשאה והטלפון לא יקבל גישה.", "OK לדחייה"),
            )
            options.forEachIndexed { index, (title, description, actionLabel) ->
                ActionCard(
                    title = title,
                    description = description,
                    actionLabel = actionLabel,
                    focused = state.focusedDecision == index,
                    modifier = Modifier.weight(1f).fillMaxSize(),
                )
            }
        }
        T(
            text = if (state.submitting) "שולח החלטה מאומתת מהשלט הפיזי…" else "הכול מוקפא בזמן החלון; BACK דוחה ואינו מאשר.",
            color = Palette.HintText.copy(alpha = 0.78f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(20f)),
        )
    }
}

@Composable
private fun PhoneResultContent(state: PhoneResult) {
    val (title, body) = phoneOutcomeText(state.outcome)
    val error = state.outcome is PhoneOutcome.Failed || state.outcome is PhoneOutcome.Expired
    CenteredMessage(
        title = title,
        body = "$body\nOK או BACK לחזרה.",
        error = error,
    )
}

@Composable
private fun GrantsContent(state: Grants) {
    val confirm = state.confirm
    if (confirm != null) {
        GrantsConfirmContent(state, confirm)
        return
    }
    val d = LocalDesign.current
    val listState = rememberLazyListState()
    val active = state.activeGrants
    LaunchedEffect(state.focus.area, state.focus.index, active.size) {
        if (state.focus.area == GrantsArea.Grants && active.isNotEmpty()) {
            val target = state.focus.index.coerceIn(0, active.lastIndex)
            runCatching { listState.animateScrollToItem(target) }
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.spacedBy(d.px(10f)),
    ) {
        state.message?.let { MessageBanner(it) }
        T(
            text = "הרשאות הטלפון · חדר ${state.paired.roomName}",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(30f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = "שרת: ${state.paired.serverLabel} · ביטול הרשאה מסתיים בשרת ופוסל גישה חדשה. ניתוק מקומי מוחק את מפתח הצימוד ופרטי הצימוד מהטלוויזיה; מסך הבית נשמר.",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(20f),
                lineHeight = d.sp(27f),
            ),
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            when {
                state.loading -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    T(
                        text = "טוען הרשאות מהשרת…",
                        color = Palette.HintText,
                        style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)),
                    )
                }
                active.isEmpty() -> Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    T(
                        text = "אין הרשאות טלפון פעילות בחדר הזה. אפשר ליצור קוד בחיבור טלפון או לנתק את הצימוד המקומי.",
                        color = Palette.HintText,
                        textAlign = TextAlign.Center,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(24f),
                            lineHeight = d.sp(32f),
                        ),
                    )
                }
                else -> LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(d.px(10f)),
                ) {
                    itemsIndexed(active, key = { _, grant -> grant.grantId }) { index, grant ->
                        GrantRow(
                            grant = grant,
                            focused = state.focus.area == GrantsArea.Grants &&
                                state.focus.index.coerceIn(0, active.lastIndex) == index,
                        )
                    }
                }
            }
        }
        val activeCount = state.busy
        T(
            text = if (activeCount) "מבצע פעולה מול הצימוד המקומי או השרת…" else
                "OK על הרשאה לביטול · OK על פעולה למעבר",
            color = Palette.HintText.copy(alpha = 0.72f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(19f)),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(d.px(14f)),
        ) {
            val focusedAction = state.focus.area == GrantsArea.Actions && !state.busy
            val actionIndex = state.focus.index.coerceIn(0, GRANT_ACTIONS.lastIndex)
            GRANT_ACTIONS.forEachIndexed { index, action ->
                val isFocused = focusedAction && actionIndex == index
                Box(
                    Modifier
                        .weight(1f)
                        .height(d.px(62f))
                        .drawBehind {
                            val radiusPx = d.px(16f).toPx()
                            drawRoundRect(
                                color = if (isFocused) PairingFocusedSurface else PairingCardSurface,
                                cornerRadius = CornerRadius(radiusPx),
                            )
                            drawRoundRect(
                                color = if (isFocused) Palette.Focus else Color(0x33FFFFFF),
                                cornerRadius = CornerRadius(radiusPx),
                                style = Stroke(if (isFocused) d.stroke(4f) else d.stroke(1f)),
                            )
                        }
                        .semantics(mergeDescendants = true) {
                            role = Role.Button
                            selected = isFocused
                            contentDescription = action.label
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    T(
                        text = action.label,
                        color = Palette.Text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(22f),
                            fontWeight = if (isFocused) FontWeight.Medium else FontWeight.Normal,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun GrantRow(grant: PairingGrantView, focused: Boolean) {
    val d = LocalDesign.current
    val radius = d.px(16f)
    Column(
        Modifier
            .fillMaxWidth()
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) PairingFocusedSurface else PairingMutedSurface,
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = if (focused) Palette.Focus else Color(0x33FFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = focused
                contentDescription =
                    "הרשאה פעילה ${roleLabel(grant.role)} בחדר ${grant.roomName}. OK לביטול"
            }
            .padding(horizontal = d.px(20f), vertical = d.px(12f))
    ) {
        T(
            text = "${roleLabel(grant.role)} · חדר ${grant.roomName}",
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(24f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.height(d.px(4f)))
        T(
            text = "נוצרה: ${SESSION_DATE_FORMAT.format(grant.createdAt)} UTC" +
                (grant.expiresAt?.let { " · בתוקף עד: ${SESSION_DATE_FORMAT.format(it)} UTC" } ?: "") +
                " · הרשאות: ${grant.permissions.joinToString(", ")}",
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(18f),
                lineHeight = d.sp(24f),
            ),
        )
        Spacer(Modifier.height(d.px(4f)))
        T(
            text = if (focused) "OK לביטול ההרשאה" else "",
            color = Palette.Champagne,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(18f)),
        )
    }
}

@Composable
private fun GrantsConfirmContent(state: Grants, confirm: GrantsConfirm) {
    val d = LocalDesign.current
    val kind = confirm.kind
    val title = when (kind) {
        is GrantsConfirmKind.Revoke -> "לבטל את ההרשאה הזו?"
        GrantsConfirmKind.Unpair -> "לנתק את הצימוד המקומי מהטלוויזיה?"
    }
    val body = when (kind) {
        is GrantsConfirmKind.Revoke ->
            "תפקיד ${roleLabel(kind.role)} בחדר ${kind.roomName}. הביטול יסיים הפעלות ושידור, ימחק קבצים זמניים ויעצור פקודות חדשות מהטלפון. הפעולה אינה משנה את מסך הבית."
        GrantsConfirmKind.Unpair ->
            "ימחק את מפתח הצימוד ופרטי הצימוד מהטלוויזיה. כל חיבור עתידי יידרש צימוד מחדש עם מזהה חדש. מסך הבית, האפליקציות, הסדר וההגדרות נשמרים ללא שינוי."
    }
    val confirmLabel = when (kind) {
        is GrantsConfirmKind.Revoke -> "בטל הרשאה"
        GrantsConfirmKind.Unpair -> "נתק והסר צימוד"
    }
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(38f), vertical = d.px(30f)),
        verticalArrangement = Arrangement.spacedBy(d.px(14f)),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        state.message?.let { MessageBanner(it) }
        T(
            text = title,
            color = Palette.Text,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(36f),
                fontWeight = FontWeight.Medium,
            ),
        )
        T(
            text = body,
            color = Palette.HintText,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(23f),
                lineHeight = d.sp(31f),
            ),
        )
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(20f)),
        ) {
            ActionCard(
                title = confirmLabel,
                description = "הפעולה תבוצע רק לאחר OK מפורש על הכרטיס הזה.",
                actionLabel = "OK הפעלה",
                focused = confirm.focus == 0,
                modifier = Modifier.weight(1f).fillMaxSize(),
            )
            ActionCard(
                title = "חזרה",
                description = "ברירת המחדל הבטוחה: לא מתבצע שום שינוי.",
                actionLabel = "OK ביטול",
                focused = confirm.focus == 1,
                modifier = Modifier.weight(1f).fillMaxSize(),
            )
        }
    }
}


