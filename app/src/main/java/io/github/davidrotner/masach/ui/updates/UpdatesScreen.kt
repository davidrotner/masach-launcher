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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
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
import io.github.davidrotner.masach.ui.KitPill
import io.github.davidrotner.masach.ui.MarkTone
import io.github.davidrotner.masach.ui.PromptCard
import io.github.davidrotner.masach.ui.ScreenFrame
import io.github.davidrotner.masach.ui.ScreenRow
import io.github.davidrotner.masach.ui.SettingsIcon
import io.github.davidrotner.masach.ui.StatusMark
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
private val UpdatesBackdrop = Color(0xFF141217)
private val UpdatesOkGreen = Color(0xFF9FD6A8)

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
                    updatesListNav(buildUpdatesUi(snapshot, local), local, freshKey)?.let {
                        local = it
                        return@onPreviewKeyEvent true
                    }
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
            ScreenFrame(
                title = UPDATES_TITLE,
                crumb = "הגדרות",
                list = {
                    ui.actions.forEach { action ->
                        ScreenRow(
                            icon = updatesActionIcon(action.id),
                            label = action.label,
                            focused = ui.focusArea == UpdatesFocusArea.ACTIONS && ui.focusedActionId == action.id,
                            dim = !action.enabled,
                        )
                    }
                    if (ui.modes.isNotEmpty()) {
                        Spacer(Modifier.height(d.px(18f)))
                        T(
                            text = "בדיקה אוטומטית",
                            color = Palette.Eyebrow.copy(alpha = 0.7f),
                            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
                        )
                        Spacer(Modifier.height(d.px(12f)))
                        ui.modes.forEach { item ->
                            ScreenRow(
                                icon = if (item.selected) SettingsIcon.Check else null,
                                label = item.label,
                                leading = if (item.selected) null else ({
                                    Spacer(Modifier.width(d.px(42f)))
                                }),
                                focused = ui.focusArea == UpdatesFocusArea.MODES && item.focused,
                                status = if (item.selected) "נבחר" else null,
                            )
                        }
                    }
                },
                stage = {
                    UpdatesStatusPanel(
                        ui = ui,
                        notesScroll = notesScroll,
                        notesFocused = local.focusArea == UpdatesFocusArea.NOTES && ui.notesText != null,
                        modifier = Modifier.fillMaxWidth().weight(1f),
                    )
                },
            )
            val modal = ui.modal
            if (modal != null) {
                UpdatesInstallConfirmOverlay(modal)
            }
        }
    }
}

private fun updatesActionIcon(id: UpdatesActionId): SettingsIcon = when (id) {
    UpdatesActionId.CHECK_NOW, UpdatesActionId.RETRY -> SettingsIcon.Updates
    UpdatesActionId.DOWNLOAD, UpdatesActionId.INSTALL_NOW -> SettingsIcon.Download
    UpdatesActionId.CANCEL, UpdatesActionId.DEFER -> SettingsIcon.Close
    UpdatesActionId.DELETE -> SettingsIcon.Trash
    UpdatesActionId.OPEN_INSTALL_PERMISSION, UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION -> SettingsIcon.Open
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        T(
            text = UPDATES_TITLE,
            color = Palette.Text,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(56f), fontWeight = FontWeight.Light),
        )
        Spacer(Modifier.weight(1f))
        T(
            text = "הגדרות",
            color = Palette.HintText.copy(alpha = 0.6f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
        )
    }
}

/** Small round mark next to the status: check when current, arrow when an update waits. */
@Composable
private fun UpdatesStatusMark(newVersion: Boolean) {
    val d = LocalDesign.current
    val color = if (newVersion) Palette.Champagne else UpdatesOkGreen
    androidx.compose.foundation.Canvas(Modifier.size(d.px(64f))) {
        drawCircle(color.copy(alpha = 0.14f))
        drawCircle(color.copy(alpha = 0.6f), style = Stroke(d.stroke(2f)))
        val w = size.width
        val stroke = Stroke(width = w * 0.06f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val path = androidx.compose.ui.graphics.Path()
        if (newVersion) {
            path.moveTo(w * .5f, w * .28f); path.lineTo(w * .5f, w * .64f)
            path.moveTo(w * .36f, w * .5f); path.lineTo(w * .5f, w * .64f); path.lineTo(w * .64f, w * .5f)
            path.moveTo(w * .33f, w * .74f); path.lineTo(w * .67f, w * .74f)
        } else {
            path.moveTo(w * .32f, w * .52f); path.lineTo(w * .45f, w * .65f); path.lineTo(w * .69f, w * .38f)
        }
        drawPath(path, color, style = stroke)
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
    val current = ui.availability is UpdatesAvailability.Current
    val available = ui.availability is UpdatesAvailability.UpdateAvailable
    val statusColor = when {
        ui.availability is UpdatesAvailability.Failed -> UpdatesErrorText
        ui.availability is UpdatesAvailability.RuntimeUnavailable ||
            ui.availability is UpdatesAvailability.TrustUnavailable ||
            ui.availability is UpdatesAvailability.UnsupportedDevice ||
            ui.availability is UpdatesAvailability.InstalledIdentityUnavailable ->
            UpdatesWarningText
        else -> Palette.Text
    }
    Column(modifier) {
        ui.message?.let { message ->
            UpdatesMessageBanner(message)
            Spacer(Modifier.height(d.px(16f)))
        }
        T(text = UPDATES_TITLE, color = Palette.Eyebrow,
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f)))
        Spacer(Modifier.height(d.px(14f)))
        Row(verticalAlignment = Alignment.CenterVertically) {
            val mark = when {
                available -> MarkTone.New
                current -> MarkTone.Ok
                ui.availability is UpdatesAvailability.Failed -> MarkTone.Error
                else -> null
            }
            if (mark != null) {
                StatusMark(mark)
                Spacer(Modifier.width(d.px(22f)))
            }
            T(
                text = ui.statusTitle,
                color = statusColor,
                modifier = Modifier.semantics { contentDescription = ui.statusTitle },
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(66f), fontWeight = FontWeight.Medium),
            )
        }
        Spacer(Modifier.height(d.px(12f)))
        val line = buildString {
            append("גרסה ")
            append(ui.installedVersionText.substringBefore(" ("))
            append(" · נבדק ")
            append(ui.lastSuccessfulCheckText)
            ui.updateVersionText?.let { append(" · "); append(it) }
            ui.updateSizeText?.let { append(" · "); append(it) }
        }
        T(
            text = line,
            color = Palette.HeroBody.copy(alpha = 0.85f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(31f)),
        )
        if (!current && !available && ui.statusBody.isNotBlank()) {
            Spacer(Modifier.height(d.px(8f)))
            T(
                text = ui.statusBody,
                color = Palette.HintText.copy(alpha = 0.8f),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(26f), lineHeight = d.sp(34f)),
            )
        }
        ui.progress?.let { progress ->
            Spacer(Modifier.height(d.px(22f)))
            UpdatesProgressView(progress)
        }
        if (ui.banners.isNotEmpty()) {
            Spacer(Modifier.height(d.px(18f)))
            ui.banners.forEach { banner ->
                UpdatesBannerView(banner)
                Spacer(Modifier.height(d.px(8f)))
            }
        }
        if (ui.notesText != null) {
            Spacer(Modifier.height(d.px(18f)))
            val notes = ui.notesText
            val radius = d.px(20f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .background(
                        color = if (notesFocused) UpdatesFocusedSurface.copy(alpha = 0.72f) else UpdatesInsetSurface,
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
                    .padding(horizontal = d.px(24f), vertical = d.px(16f))
                    .semantics { contentDescription = "שינויים: $notes" }
            ) {
                T(
                    text = notes,
                    color = Palette.HintText,
                    modifier = Modifier.fillMaxWidth(),
                    style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f), lineHeight = d.sp(32f)),
                )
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
            text = "בדיקה אוטומטית",
            color = Palette.Eyebrow.copy(alpha = 0.8f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(24f)),
        )
        Spacer(Modifier.height(d.px(14f)))
        Row(horizontalArrangement = Arrangement.spacedBy(d.px(18f))) {
            ui.modes.forEach { item ->
                UpdatesPill(
                    label = item.label,
                    focused = item.focused,
                    selected = item.selected,
                    enabled = true,
                    description = "${item.label}. ${item.description}",
                )
            }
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
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(d.px(22f))) {
        ui.actions.forEach { action ->
            val focused = ui.focusArea == UpdatesFocusArea.ACTIONS && ui.focusedActionId == action.id
            UpdatesPill(
                label = action.label,
                focused = focused,
                selected = false,
                enabled = action.enabled,
                description = buildString {
                    append(action.label); append(". "); append(action.description)
                    if (!action.enabled) action.disabledReason?.let { append(" לא זמין: "); append(it) }
                },
                large = true,
            )
        }
    }
}

/** Pill button: champagne fill when focused, hairline when selected, quiet otherwise. */
@Composable
private fun UpdatesPill(
    label: String,
    focused: Boolean,
    selected: Boolean,
    enabled: Boolean,
    description: String,
    large: Boolean = false,
) {
    val d = LocalDesign.current
    val shape = RoundedCornerShape(percent = 50)
    Box(
        Modifier
            .then(
                when {
                    focused && enabled -> Modifier
                        .background(Palette.ApplyBg, shape)
                        .drawBehind {
                            drawRoundRect(
                                color = Palette.Focus,
                                cornerRadius = CornerRadius(size.height / 2f),
                                style = Stroke(d.stroke(4f)),
                            )
                        }
                    selected -> Modifier
                        .background(Color(0x1FE8BD90), shape)
                        .drawBehind {
                            drawRoundRect(
                                color = Palette.Champagne.copy(alpha = 0.7f),
                                cornerRadius = CornerRadius(size.height / 2f),
                                style = Stroke(d.stroke(2f)),
                            )
                        }
                    else -> Modifier.background(Color(0x0FFFFFFF), shape)
                }
            )
            .semantics {
                role = Role.Button
                this.selected = focused || selected
                contentDescription = description
            }
            .padding(horizontal = d.px(if (large) 60f else 44f), vertical = d.px(if (large) 24f else 18f)),
    ) {
        T(
            text = label,
            color = when {
                !enabled -> Palette.HintText.copy(alpha = 0.4f)
                focused -> Palette.ApplyFg
                selected -> Palette.Champagne
                else -> Palette.HintText
            },
            maxLines = 1,
            style = TextStyle(
                fontFamily = HebrewFont,
                fontSize = d.sp(if (large) 31f else 27f),
                fontWeight = if (focused || selected) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun UpdatesInstallConfirmOverlay(modal: UpdatesInstallConfirmation) {
    val d = LocalDesign.current
    PromptCard(
        eyebrow = modal.versionLine,
        title = modal.title,
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = "${modal.title}. ${modal.body} ${modal.versionLine}"
        },
    ) {
        T(
            text = modal.body,
            color = Palette.HeroBody.copy(alpha = 0.85f),
            style = TextStyle(fontFamily = HebrewFont, fontSize = d.sp(30f), lineHeight = d.sp(40f)),
        )
        Spacer(Modifier.height(d.px(36f)))
        Row(horizontalArrangement = Arrangement.spacedBy(d.px(22f))) {
            KitPill(modal.confirmLabel, modal.focused == UpdatesDialogFocus.CONFIRM)
            KitPill(modal.cancelLabel, modal.focused == UpdatesDialogFocus.CANCEL)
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
