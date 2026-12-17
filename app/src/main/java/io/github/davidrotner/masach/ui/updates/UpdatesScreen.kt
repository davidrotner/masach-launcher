package io.github.davidrotner.masach.ui.updates

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.github.davidrotner.masach.ui.HebrewFont
import io.github.davidrotner.masach.ui.LocalDesign
import io.github.davidrotner.masach.ui.Palette
import io.github.davidrotner.masach.ui.T
import io.github.davidrotner.masach.ui.dpadScrollTarget
import io.github.davidrotner.masach.ui.panelSurface
import kotlinx.coroutines.launch

private val UpdatesErrorText = Color(0xFFFFB4A9)
private val UpdatesWarningText = Color(0xFFFFD7A3)
private val UpdatesSuccessText = Color(0xFFBFE8C8)
private val UpdatesInsetSurface = Color(0xCC231F28)
private val UpdatesFocusedSurface = Color(0xFF4A3B34)
private val UpdatesSelectedSurface = Color(0xCC2E2528)
private val UpdatesPanelInk = Color(0xFA0C0A11)

/**
 * Self-contained Android TV Updates screen (SPEC R2a / QA14).
 *
 * Host binding is documented in `UpdatesBinding.kt`. The composable observes a
 * narrow [UpdatesEnginePort], consumes D-pad/OK/Back on its own focusable root,
 * and never performs network, download, install or permission side effects.
 * Pressing OK on "התקן עכשיו" only opens the local confirmation dialog; the
 * install command is emitted after explicit confirmation of the local-only
 * dialog and is handled by the injected adapter/engine with a foreground
 * Activity proof.
 */
@Composable
internal fun UpdatesScreen(
    port: UpdatesEnginePort,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenInstallPermissionSettings: (() -> Unit)? = null,
    onRequestNotificationPermission: (() -> Unit)? = null,
    onForegroundLost: () -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val design = LocalDesign.current
    val density = LocalDensity.current
    var snapshot by remember(port) { mutableStateOf(port.currentSnapshot()) }
    var local by remember(port) { mutableStateOf(UpdatesLocalState()) }
    val gate = remember(port) { UpdatesInputGate() }
    val notesScroll = rememberScrollState()
    val notesStepPx = remember(design, density) {
        with(density) { design.px(150f).toPx().toInt() }.coerceAtLeast(1)
    }
    var resumeTick by remember(port) { mutableIntStateOf(0) }
    val latestOnClose = rememberUpdatedState(onClose)
    val latestOpenInstall = rememberUpdatedState(onOpenInstallPermissionSettings)
    val latestRequestNotifications = rememberUpdatedState(onRequestNotificationPermission)
    val latestForegroundLost = rememberUpdatedState(onForegroundLost)

    fun invalidateLocalApproval() {
        (port as? UpdatesLocalInstallConfirmation)?.invalidateLocalInstallConfirmation()
    }

    fun leaveForeground() {
        gate.suspend()
        local = local.copy(installConfirmVisible = false)
        invalidateLocalApproval()
        runCatching { latestForegroundLost.value() }
    }

    LaunchedEffect(port) {
        port.refresh()
        snapshot = port.currentSnapshot()
        port.snapshots.collect { snapshot = it }
    }

    DisposableEffect(lifecycle, port) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    port.refresh()
                    resumeTick++
                }
                Lifecycle.Event.ON_PAUSE,
                Lifecycle.Event.ON_STOP,
                -> leaveForeground()
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            observer.let { lifecycle.removeObserver(it) }
            leaveForeground()
        }
    }

    val ui = buildUpdatesUi(snapshot, local)
    val installConfirmationVisible = ui.modal != null
    LaunchedEffect(installConfirmationVisible) {
        UpdatesProcessRegistry.notifyLocalApprovalModal(installConfirmationVisible)
    }
    DisposableEffect(Unit) {
        onDispose { UpdatesProcessRegistry.notifyLocalApprovalModal(false) }
    }
    LaunchedEffect(ui.notesText, ui.snapshot.availableUpdate?.versionName) {
        notesScroll.scrollTo(0)
    }

    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(port, resumeTick) {
        gate.suspend()
        runCatching { focusRequester.requestFocus() }
        withFrameNanos { }
        gate.markReady()
    }

    val d = LocalDesign.current
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        Box(
            modifier
                .fillMaxSize()
                .background(UpdatesPanelInk)
                .focusRequester(focusRequester)
                .focusable()
                .onPreviewKeyEvent { event ->
                    val key = updatesKeyFor(event.key)
                    if (event.type == KeyEventType.KeyUp) {
                        gate.onKeyUp(key)
                        return@onPreviewKeyEvent true
                    }
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent true
                    val freshKey = gate.onKeyDown(
                        key = key,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        isLongPress = event.nativeKeyEvent.isLongPress,
                    ) ?: return@onPreviewKeyEvent true
                    val outcome = reduceUpdatesKey(snapshot, local, freshKey)
                    local = outcome.local
                    val command = outcome.command
                    if (command != null) {
                        val result = if (command == UpdatesPortCommand.ApproveLocalInstall) {
                            val target = snapshot.exactInstallTarget()
                            val confirmer = port as? UpdatesLocalInstallConfirmation
                            if (target == null || confirmer == null ||
                                !confirmer.armLocalInstallConfirmation(target)
                            ) {
                                UpdatesCommandOutcome.Rejected(
                                    UpdatesRejection.LOCAL_APPROVAL_REQUIRED,
                                )
                            } else {
                                try {
                                    port.dispatch(command)
                                } catch (_: RuntimeException) {
                                    confirmer.invalidateLocalInstallConfirmation()
                                    UpdatesCommandOutcome.Rejected(UpdatesRejection.UNKNOWN)
                                }
                            }
                        } else {
                            invalidateLocalApproval()
                            try {
                                port.dispatch(command)
                            } catch (_: RuntimeException) {
                                UpdatesCommandOutcome.Rejected(UpdatesRejection.UNKNOWN)
                            }
                        }
                        local = applyUpdatesCommandOutcome(local, command, result)
                    } else if (freshKey != UpdatesKey.Ok) {
                        invalidateLocalApproval()
                    }
                    if (outcome.notesScrollSteps != 0) {
                        val target = dpadScrollTarget(
                            current = notesScroll.value,
                            maxValue = notesScroll.maxValue,
                            stepPx = notesStepPx,
                            step = outcome.notesScrollSteps,
                        )
                        scope.launch { notesScroll.scrollTo(target) }
                    }
                    when (val effect = outcome.effect) {
                        UpdatesHostEffect.Close -> {
                            leaveForeground()
                            latestOnClose.value()
                        }
                        UpdatesHostEffect.OpenInstallPermissionSettings -> {
                            val callback = latestOpenInstall.value
                            val ok = if (callback != null) {
                                runCatching { callback() }.isSuccess
                            } else {
                                AndroidUpdatesHostEffects.openInstallPermissionSettings(context)
                            }
                            if (!ok) {
                                local = local.copy(
                                    message = UpdatesMessage.error(
                                        "לא ניתן לפתוח את הגדרות הרשאת ההתקנה.",
                                    ),
                                )
                            }
                        }
                        UpdatesHostEffect.RequestNotificationPermission -> {
                            val callback = latestRequestNotifications.value
                            val ok = if (callback != null) {
                                runCatching { callback() }.isSuccess
                            } else {
                                AndroidUpdatesHostEffects.requestNotificationPermission(context)
                            }
                            if (!ok) {
                                local = local.copy(
                                    message = UpdatesMessage.error(
                                        "לא ניתן לבקש הרשאת התראות במכשיר זה.",
                                    ),
                                )
                            }
                        }
                        null -> Unit
                    }
                    true
                }
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = d.px(84f), vertical = d.px(40f))
            ) {
                UpdatesHeader(ui)
                Spacer(Modifier.height(d.px(12f)))
                UpdatesStatusPanel(
                    ui = ui,
                    notesScroll = notesScroll,
                    notesFocused = local.focusArea == UpdatesFocusArea.NOTES &&
                        ui.notesText != null,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                )
                Spacer(Modifier.height(d.px(12f)))
                UpdatesModesPanel(
                    ui = ui,
                    modifier = Modifier.fillMaxWidth().height(d.px(124f)),
                )
                Spacer(Modifier.height(d.px(10f)))
                UpdatesActionsPanel(
                    ui = ui,
                    modifier = Modifier.fillMaxWidth().height(d.px(112f)),
                )
            }
            val modal = ui.modal
            if (modal != null) {
                UpdatesInstallConfirmOverlay(modal)
            }
        }
    }
}

private fun updatesKeyFor(key: Key): UpdatesKey? = when (key) {
    Key.DirectionUp -> UpdatesKey.Up
    Key.DirectionDown -> UpdatesKey.Down
    Key.DirectionLeft -> UpdatesKey.Left
    Key.DirectionRight -> UpdatesKey.Right
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> UpdatesKey.Ok
    Key.Back, Key.Escape -> UpdatesKey.Back
    else -> null
}

@Composable
private fun UpdatesHeader(ui: UpdatesUi) {
    val d = LocalDesign.current
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            T(
                text = UPDATES_TITLE,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(46f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            T(
                text = "עדכוני GitHub רשמיים · TV יציב בלבד · ללא שרת או טלפון",
                color = Palette.HintText.copy(alpha = 0.78f),
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(20f)),
            )
        }
        T(
            text = ui.hintText,
            color = Palette.HintText.copy(alpha = 0.68f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(18f)),
        )
    }
}

@Composable
private fun UpdatesStatusPanel(
    ui: UpdatesUi,
    notesScroll: ScrollState,
    notesFocused: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val statusColor = when {
        ui.availability is UpdatesAvailability.Failed -> UpdatesErrorText
        ui.availability is UpdatesAvailability.RuntimeUnavailable ||
            ui.availability is UpdatesAvailability.TrustUnavailable ||
            ui.availability is UpdatesAvailability.UnsupportedDevice ||
            ui.availability is UpdatesAvailability.InstalledIdentityUnavailable ->
            UpdatesWarningText
        ui.availability is UpdatesAvailability.UpdateAvailable -> Palette.Champagne
        ui.availability is UpdatesAvailability.Current -> UpdatesSuccessText
        else -> Palette.Text
    }
    Column(
        modifier
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(26f), vertical = d.px(16f))
    ) {
        ui.message?.let { message ->
            UpdatesMessageBanner(message)
            Spacer(Modifier.height(d.px(8f)))
        }
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
        ) {
            Column(Modifier.weight(0.95f).fillMaxHeight()) {
                UpdatesInfoBlock(
                    label = "גרסה מותקנת",
                    value = ui.installedVersionText,
                )
                Spacer(Modifier.height(d.px(10f)))
                UpdatesInfoBlock(
                    label = "בדיקה מוצלחת אחרונה",
                    value = ui.lastSuccessfulCheckText,
                )
            }
            Column(
                Modifier
                    .weight(1.15f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
            ) {
                T(
                    text = ui.statusTitle,
                    color = statusColor,
                    modifier = Modifier.semantics { contentDescription = ui.statusTitle },
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(31f),
                        lineHeight = d.sp(38f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(6f)))
                T(
                    text = ui.statusBody,
                    color = Palette.HintText,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(21f),
                        lineHeight = d.sp(28f),
                    ),
                )
                if (ui.banners.isNotEmpty()) {
                    Spacer(Modifier.height(d.px(10f)))
                    ui.banners.forEach { banner ->
                        UpdatesBannerView(banner)
                        Spacer(Modifier.height(d.px(6f)))
                    }
                }
            }
            val hasSide = ui.updateVersionText != null ||
                ui.updateSizeText != null ||
                ui.notesText != null ||
                ui.progress != null
            if (hasSide) {
                Column(Modifier.weight(1.25f).fillMaxHeight()) {
                    ui.updateVersionText?.let { line ->
                        T(
                            text = line,
                            color = Palette.Champagne,
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(23f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                    }
                    ui.updateSizeText?.let { line ->
                        T(
                            text = line,
                            color = Palette.HintText,
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(19f)),
                        )
                    }
                    ui.progress?.let { progress ->
                        Spacer(Modifier.height(d.px(10f)))
                        UpdatesProgressView(progress)
                    }
                    if (ui.notesText != null) {
                        Spacer(Modifier.height(d.px(8f)))
                        T(
                            text = ui.notesTitle ?: "שינויים",
                            color = Palette.Champagne,
                            style = TextStyle(
                                fontFamily = HebrewFont,
                                fontSize = d.sp(21f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        Spacer(Modifier.height(d.px(4f)))
                        val notes = ui.notesText
                        val radius = d.px(16f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f)
                                .background(
                                    color = if (notesFocused) {
                                        UpdatesFocusedSurface.copy(alpha = 0.72f)
                                    } else {
                                        UpdatesInsetSurface
                                    },
                                    shape = RoundedCornerShape(radius),
                                )
                                .drawBehind {
                                    if (notesFocused) {
                                        drawRoundRect(
                                            color = Palette.Focus,
                                            cornerRadius = CornerRadius(radius.toPx()),
                                            style = Stroke(d.stroke(4f)),
                                        )
                                    }
                                }
                                .verticalScroll(notesScroll)
                                .padding(horizontal = d.px(16f), vertical = d.px(10f))
                                .semantics {
                                    contentDescription = "שינויים: $notes" +
                                        if (notesFocused) {
                                            ". בפוקוס. למעלה ולמטה לגלילה, שמאלה או ימינה לחזרה."
                                        } else {
                                            ""
                                        }
                                }
                        ) {
                            T(
                                text = notes,
                                color = Palette.HintText,
                                modifier = Modifier.fillMaxWidth(),
                                style = TextStyle(
                                    fontFamily = HebrewFont,
                                    fontSize = d.sp(19f),
                                    lineHeight = d.sp(26f),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UpdatesInfoBlock(label: String, value: String) {
    val d = LocalDesign.current
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                color = UpdatesInsetSurface,
                shape = RoundedCornerShape(d.px(16f)),
            )
            .padding(horizontal = d.px(16f), vertical = d.px(10f))
            .semantics(mergeDescendants = true) {
                contentDescription = "$label: $value"
            }
    ) {
        T(
            text = label,
            color = Palette.HintText.copy(alpha = 0.72f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(18f)),
        )
        Spacer(Modifier.height(d.px(3f)))
        T(
            text = value,
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(25f),
                lineHeight = d.sp(31f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
private fun UpdatesProgressView(progress: UpdatesProgress) {
    val d = LocalDesign.current
    Column(Modifier.fillMaxWidth()) {
        T(
            text = progress.text,
            color = Palette.Text,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(19f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.height(d.px(5f)))
        Box(
            Modifier
                .fillMaxWidth()
                .height(d.px(18f))
                .background(Color(0x441A171F), RoundedCornerShape(d.px(9f)))
        ) {
            if (progress.fraction > 0f) {
                Box(
                    Modifier
                        .fillMaxWidth(progress.fraction.coerceIn(0f, 1f))
                        .fillMaxHeight()
                        .background(Palette.Champagne, RoundedCornerShape(d.px(9f)))
                )
            }
        }
    }
}

@Composable
private fun UpdatesMessageBanner(message: UpdatesMessage) {
    val d = LocalDesign.current
    val error = message.kind == UpdatesMessageKind.Error
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                color = if (error) Color(0xCC3A2022) else Color(0xCC2A332C),
                shape = RoundedCornerShape(d.px(16f)),
            )
            .padding(horizontal = d.px(18f), vertical = d.px(9f))
            .semantics { contentDescription = message.text }
    ) {
        T(
            text = message.text,
            color = if (error) UpdatesErrorText else Palette.HintText,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(20f),
                lineHeight = d.sp(26f),
                fontWeight = if (error) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun UpdatesBannerView(banner: UpdatesBanner) {
    val d = LocalDesign.current
    val background = when (banner.tone) {
        UpdatesTone.Error -> Color(0xCC3A2022)
        UpdatesTone.Warning -> Color(0xCC3B3122)
        UpdatesTone.Success -> Color(0xCC243829)
        UpdatesTone.Info -> Color(0xCC231F28)
    }
    val foreground = when (banner.tone) {
        UpdatesTone.Error -> UpdatesErrorText
        UpdatesTone.Warning -> UpdatesWarningText
        UpdatesTone.Success -> UpdatesSuccessText
        UpdatesTone.Info -> Palette.HintText
    }
    val fullText = if (banner.actionLabel != null) {
        "${banner.text} · ${banner.actionLabel}"
    } else {
        banner.text
    }
    Box(
        Modifier
            .fillMaxWidth()
            .background(background, RoundedCornerShape(d.px(14f)))
            .padding(horizontal = d.px(16f), vertical = d.px(8f))
            .semantics { contentDescription = fullText }
    ) {
        T(
            text = fullText,
            color = foreground,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(19f),
                lineHeight = d.sp(25f),
                fontWeight = if (banner.tone == UpdatesTone.Error) {
                    FontWeight.Medium
                } else {
                    FontWeight.Normal
                },
            ),
        )
    }
}

@Composable
private fun UpdatesModesPanel(
    ui: UpdatesUi,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    Column(modifier) {
        T(
            text = "עדכונים אוטומטיים מ־GitHub · רק הפצות TV יציבות מהמאגר הרשמי",
            color = Palette.HintText.copy(alpha = 0.7f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(18f)),
        )
        Spacer(Modifier.height(d.px(5f)))
        Row(
            Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(d.px(12f)),
        ) {
            ui.modes.forEach { item ->
                UpdatesModeCard(
                    item = item,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun UpdatesModeCard(
    item: UpdatesModeItem,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(18f)
    val focused = item.focused
    val isSelected = item.selected
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused -> UpdatesFocusedSurface
                        isSelected -> UpdatesSelectedSurface
                        else -> UpdatesInsetSurface
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        isSelected -> Palette.Champagne.copy(alpha = 0.65f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(
                        when {
                            focused -> d.stroke(4f)
                            isSelected -> d.stroke(2f)
                            else -> d.stroke(1f)
                        }
                    ),
                )
            }
            .semantics {
                role = Role.Button
                selected = isSelected
                contentDescription = "${item.label}. ${item.description}" +
                    (if (isSelected) " נבחר." else "") +
                    (if (focused) " בפוקוס." else "")
            }
            .padding(horizontal = d.px(16f), vertical = d.px(8f)),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                T(
                    text = item.label,
                    color = if (focused || isSelected) Palette.Text else Palette.HintText,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(22f),
                        fontWeight = if (focused || isSelected) {
                            FontWeight.Medium
                        } else {
                            FontWeight.Normal
                        },
                    ),
                )
                if (isSelected) {
                    T(
                        text = "נבחר",
                        color = Palette.Champagne,
                        style = TextStyle(
                            fontFamily = HebrewFont,
                            fontSize = d.sp(16f),
                            fontWeight = FontWeight.Medium,
                        ),
                    )
                }
            }
            T(
                text = item.description,
                color = Palette.HintText.copy(alpha = 0.76f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(16f),
                    lineHeight = d.sp(20f),
                ),
            )
        }
    }
}

@Composable
private fun UpdatesActionsPanel(
    ui: UpdatesUi,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    if (ui.actions.isEmpty()) return
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(d.px(12f)),
    ) {
        ui.actions.forEach { action ->
            val focused = ui.focusArea == UpdatesFocusArea.ACTIONS &&
                ui.focusedActionId == action.id
            UpdatesActionCard(
                action = action,
                focused = focused,
                compact = ui.actions.size > 4,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun UpdatesActionCard(
    action: UpdatesAction,
    focused: Boolean,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(20f)
    val enabled = action.enabled
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused && enabled -> UpdatesFocusedSurface
                        !enabled -> Color(0x991B1822)
                        action.emphasized -> UpdatesSelectedSurface
                        else -> UpdatesInsetSurface
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused && enabled -> Palette.Focus
                        !enabled -> Color(0x22FFFFFF)
                        action.emphasized -> Palette.Champagne.copy(alpha = 0.55f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(
                        if (focused && enabled) d.stroke(4f) else d.stroke(1f)
                    ),
                )
            }
            .semantics {
                role = Role.Button
                selected = focused && enabled
                contentDescription = buildString {
                    append(action.label)
                    append(". ")
                    append(action.description)
                    if (!enabled) {
                        append(" לא זמין")
                        action.disabledReason?.let { append(": "); append(it) }
                    }
                    if (focused) append(" בפוקוס.")
                }
            }
            .padding(horizontal = d.px(14f), vertical = d.px(8f)),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            T(
                text = action.label,
                color = when {
                    !enabled -> Palette.HintText.copy(alpha = 0.42f)
                    focused -> Palette.Focus
                    action.emphasized -> Palette.Text
                    else -> Palette.HintText
                },
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(if (compact) 20f else 24f),
                    lineHeight = d.sp(if (compact) 24f else 28f),
                    fontWeight = if (focused || action.emphasized) {
                        FontWeight.Medium
                    } else {
                        FontWeight.Normal
                    },
                ),
            )
            if (!compact) {
                T(
                    text = action.description,
                    color = if (enabled) {
                        Palette.HintText.copy(alpha = 0.68f)
                    } else {
                        Palette.HintText.copy(alpha = 0.32f)
                    },
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = TextStyle(
                        fontFamily = HebrewFont,
                        fontSize = d.sp(15f),
                        lineHeight = d.sp(18f),
                    ),
                )
            }
        }
    }
}

@Composable
private fun UpdatesInstallConfirmOverlay(modal: UpdatesInstallConfirmation) {
    val d = LocalDesign.current
    Box(
        Modifier
            .fillMaxSize()
            .background(Color(0xE60C0A11)),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .fillMaxWidth(0.68f)
                .panelSurface(d, d.px(28f))
                .padding(horizontal = d.px(34f), vertical = d.px(26f))
                .semantics(mergeDescendants = true) {
                    contentDescription = "${modal.title}. ${modal.body} ${modal.versionLine}"
                }
        ) {
            T(
                text = modal.title,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(38f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(8f)))
            T(
                text = modal.versionLine,
                color = Palette.Champagne,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(23f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(10f)))
            T(
                text = modal.body,
                color = Palette.HintText,
                style = TextStyle(
                    fontFamily = HebrewFont,
                    fontSize = d.sp(24f),
                    lineHeight = d.sp(32f),
                ),
            )
            Spacer(Modifier.height(d.px(18f)))
            Row(
                Modifier.fillMaxWidth().height(d.px(96f)),
                horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
            ) {
                UpdatesDialogButton(
                    label = modal.confirmLabel,
                    focused = modal.focused == UpdatesDialogFocus.CONFIRM,
                    emphasized = true,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
                UpdatesDialogButton(
                    label = modal.cancelLabel,
                    focused = modal.focused == UpdatesDialogFocus.CANCEL,
                    emphasized = false,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
    }
}

@Composable
private fun UpdatesDialogButton(
    label: String,
    focused: Boolean,
    emphasized: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(20f)
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused -> UpdatesFocusedSurface
                        emphasized -> UpdatesSelectedSurface
                        else -> UpdatesInsetSurface
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        emphasized -> Palette.Champagne.copy(alpha = 0.6f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                role = Role.Button
                selected = focused
                contentDescription = label + if (focused) ", בפוקוס" else ""
            },
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = if (focused) Palette.Focus else Palette.Text,
            textAlign = TextAlign.Center,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(28f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}
