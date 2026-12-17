package io.github.davidrotner.masach.ui.backup

import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import io.github.davidrotner.masach.BuildConfig
import io.github.davidrotner.masach.backup.storage.BackupFileNaming
import io.github.davidrotner.masach.backup.storage.BackupPickerLaunchResult
import io.github.davidrotner.masach.backup.storage.BackupSafIntents
import io.github.davidrotner.masach.backup.storage.BackupSafPicker
import io.github.davidrotner.masach.backup.storage.BackupStorage
import io.github.davidrotner.masach.backup.profile.PersonalWallpaperBackupConfig
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.AndroidBoundedWallpaperDecoder
import io.github.davidrotner.masach.data.personalwallpaper.AndroidElapsedRealtimeClock
import io.github.davidrotner.masach.data.personalwallpaper.AndroidPersonalWallpaper
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLifecycleProvider
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.ui.LocalDesign
import io.github.davidrotner.masach.ui.Palette
import io.github.davidrotner.masach.ui.T
import io.github.davidrotner.masach.ui.panelSurface
import kotlinx.coroutines.launch

private val BackupErrorText = Color(0xFFFFB4A9)
private val BackupInfoSurface = Color(0xCC231F28)

/**
 * Full-screen TV backup/restore flow (SPEC P3 local export/restore).
 *
 * Integration contract:
 * - mount it as the active screen or outermost overlay; it requests focus on
 *   itself, consumes every D-pad/OK/Back/Menu key through `onPreviewKeyEvent`
 *   and never uses a Material text field, IME or saved state for passwords;
 * - `onClose` is called on Back from the menu, from success screens, or on the
 *   explicit close action. `onRestored` is called once only after a confirmed
 *   atomic profile replacement succeeded;
 * - if hosted inside an ancestor that itself installs `onPreviewKeyEvent`
 *   (for example HomeScreen's root), gate that ancestor's key handler while
 *   this screen is visible, because ancestor preview handlers run first;
 * - `storage` defaults to a real Android SAF-backed [BackupStorage].
 *   `installedPackages` defaults to PackageManager's installed packages and
 *   can be wired to the launcher's app catalog source. Returning `emptySet()`
 *   means a known empty catalog; returning `null` (or throwing) means the
 *   catalog is unavailable and preview must not report false missing apps.
 *   `sourceVersionName` and `sourceVersionCode` default to `BuildConfig`;
 * - personal wallpaper export is explicit opt-in only (off by default, toggle
 *   with Up/Down on the menu); restore previews are bounded/memory-only and
 *   require an explicit local physical OK confirmation. Without the supplied
 *   controller/backup integration a backup containing a personal wallpaper is
 *   rejected fail-closed and never silently stripped.
 *
 * Passwords are held only in fixed-capacity mutable buffers in the
 * controller, wiped on cancel/submit/close/dispose, never placed in state,
 * saved state, logs, toasts, semantics or accessibility descriptions.
 */
@Composable
fun BackupScreen(
    settings: Settings,
    onClose: () -> Unit,
    onRestored: (ProfileSnapshot) -> Unit = {},
    modifier: Modifier = Modifier,
    storage: BackupStorage? = null,
    installedPackages: (() -> Set<String>?)? = null,
    sourceVersionName: String = BuildConfig.VERSION_NAME,
    sourceVersionCode: Int = BuildConfig.VERSION_CODE,
    onLocalApprovalModalChanged: (Boolean) -> Unit = {},
    personalWallpaperConfig: PersonalWallpaperBackupConfig? = null,
) {
    val context = LocalContext.current
    val resolvedStorage = remember(context, storage) {
        storage ?: BackupStorage.forAndroid(context)
    }
    val packageManager = remember(context) { context.applicationContext.packageManager }
    val defaultInstalledPackages = remember(packageManager) {
        { installedPackageSet(packageManager) }
    }
    val latestOnClose = rememberUpdatedState(onClose)
    val latestOnRestored = rememberUpdatedState(onRestored)
    val latestInstalledPackages = rememberUpdatedState(installedPackages)
    val latestLocalApprovalChanged = rememberUpdatedState(onLocalApprovalModalChanged)
    val ownedLifecycle = remember { LocalBackupLifecycleProvider() }
    val ownedController = remember(context, settings, ownedLifecycle) {
        AndroidPersonalWallpaper.controller(
            context = context.applicationContext,
            profilePort = settings.personalWallpaperProfilePort(),
            lifecycle = ownedLifecycle,
        )
    }
    val fallbackPersonalConfig = remember(ownedController, ownedLifecycle) {
        PersonalWallpaperBackupConfig(
            controller = ownedController,
            owner = PersonalWallpaperOwnerContext(
                roomId = ownedLifecycle.state.roomId,
                lifecycleId = ownedLifecycle.state.lifecycleId,
                role = PersonalWallpaperRole.OWNER,
            ),
            decoder = AndroidBoundedWallpaperDecoder(),
            monotonicClock = AndroidElapsedRealtimeClock,
        )
    }
    val resolvedPersonalConfig = personalWallpaperConfig ?: fallbackPersonalConfig

    val controller = remember(
        settings,
        resolvedStorage,
        sourceVersionName,
        sourceVersionCode,
        resolvedPersonalConfig,
    ) {
        BackupFlowController(
            settings = settings,
            storage = StorageBackupFileGateway(resolvedStorage),
            installedPackages = {
                val supplied = latestInstalledPackages.value
                if (supplied != null) supplied.invoke() else defaultInstalledPackages()
            },
            sourceVersionName = sourceVersionName,
            sourceVersionCode = sourceVersionCode,
            onRestored = { latestOnRestored.value(it) },
            onClose = { latestOnClose.value() },
            personalWallpaperConfig = resolvedPersonalConfig,
        )
    }
    DisposableEffect(controller) {
        onDispose { controller.dispose() }
    }
    DisposableEffect(personalWallpaperConfig) {
        onDispose {
            if (personalWallpaperConfig == null) {
                ownedLifecycle.close()
                ownedController.onLifecycleChanged()
            }
        }
    }

    val state by controller.state.collectAsState()
    val scope = rememberCoroutineScope()
    val focusRequester = remember { FocusRequester() }
    val previewScroll = rememberScrollState()

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        controller.onPickerResult(
            BackupPurpose.Export,
            BackupSafPicker.parseResult(result.resultCode, result.data),
        )
    }
    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        controller.onPickerResult(
            BackupPurpose.Import,
            BackupSafPicker.parseResult(result.resultCode, result.data),
        )
    }

    fun dispatch(command: BackupCommand?) {
        when (command) {
            null -> Unit
            is BackupCommand.OpenPicker -> {
                val intent = when (command.purpose) {
                    BackupPurpose.Export ->
                        BackupSafIntents.createExportIntent(BackupFileNaming.suggestedName())
                    BackupPurpose.Import -> BackupSafIntents.createOpenIntent()
                }
                val launchResult = try {
                    when (command.purpose) {
                        BackupPurpose.Export ->
                            BackupSafPicker.launch(exportLauncher::launch, intent)
                        BackupPurpose.Import ->
                            BackupSafPicker.launch(importLauncher::launch, intent)
                    }
                } catch (_: Exception) {
                    BackupPickerLaunchResult.Unavailable
                }
                controller.onPickerLaunchResult(command.purpose, launchResult)
            }
            is BackupCommand.Export,
            is BackupCommand.PreviewImport,
            is BackupCommand.Apply -> scope.launch { controller.run(command) }
        }
    }

    LaunchedEffect(state is BackupUiState.AwaitingPicker) {
        if (state !is BackupUiState.AwaitingPicker) {
            runCatching { focusRequester.requestFocus() }
        }
    }
    LaunchedEffect(state is BackupUiState.Preview) {
        val previewVisible = state is BackupUiState.Preview
        latestLocalApprovalChanged.value(previewVisible)
        if (previewVisible) {
            previewScroll.scrollTo(0)
        }
    }
    DisposableEffect(Unit) {
        onDispose { latestLocalApprovalChanged.value(false) }
    }

    val d = LocalDesign.current
    val density = LocalDensity.current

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
                        val key = backupKey(event.key)
                        if (key != null) {
                            if (state is BackupUiState.Preview &&
                                (key == BackupKey.Up || key == BackupKey.Down)
                            ) {
                                val step = with(density) { d.px(150f).toPx().toInt() }
                                val delta = if (key == BackupKey.Up) -step else step
                                scope.launch {
                                    previewScroll.scrollTo(
                                        (previewScroll.value + delta).coerceIn(
                                            0,
                                            previewScroll.maxValue,
                                        )
                                    )
                                }
                            } else {
                                dispatch(controller.onKey(key))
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
                            text = "גיבוי ושחזור",
                            color = Palette.Text,
                            style = TextStyle(
                                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                                fontSize = d.sp(46f),
                                fontWeight = FontWeight.Medium,
                            ),
                        )
                        Spacer(Modifier.height(d.px(4f)))
                        T(
                            text = subtitleFor(state),
                            color = Palette.HintText.copy(alpha = 0.78f),
                            style = TextStyle(
                                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                                fontSize = d.sp(21f),
                            ),
                        )
                    }
                    Spacer(Modifier.width(d.px(18f)))
                    T(
                        text = hintFor(state),
                        color = Palette.HintText.copy(alpha = 0.68f),
                        style = TextStyle(
                            fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                            fontSize = d.sp(19f),
                        ),
                    )
                }
                Spacer(Modifier.height(d.px(16f)))
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    when (val current = state) {
                        is BackupUiState.Menu -> BackupMenu(current)
                        is BackupUiState.AwaitingPicker -> BackupCenteredMessage(
                            title = "בורר הקבצים פתוח…",
                            body = "אם הבורר לא נפתח, חזור עם BACK ובחר שוב.",
                        )
                        is BackupUiState.PasswordEntry -> BackupPassword(
                            state = current,
                            focused = true,
                        )
                        is BackupUiState.Busy -> BackupCenteredMessage(
                            title = busyTitle(current),
                            body = if (current.cancelling) {
                                "מבטל בבטחה. אין לשנות את התוכן המקומי בזמן הביטול."
                            } else {
                                "הפעולה רצה ברקע. הסיסמה נמחקת מהזיכרון לאחר השימוש. BACK לביטול."
                            },
                        )
                        is BackupUiState.Preview -> BackupPreview(
                            state = current,
                            scrollState = previewScroll,
                        )
                        BackupUiState.Applying -> BackupCenteredMessage(
                            title = "מחליף את הפרופיל המקומי בפעולה אטומית…",
                            body = "אין לסגור את המסך עד לסיום. כישלון משאיר את המצב הקודם.",
                        )
                        is BackupUiState.Restored -> BackupCenteredMessage(
                            title = "הפרופיל שוחזר בהצלחה",
                            body = "ההגדרות הוחלפו בפעולה אטומית. היסטוריית השימוש " +
                                "וההעדפות האחרות נשמרו. לא נוצר צימוד טלפון או הרשאה חדשה.\n" +
                                "OK או BACK לסגירה.",
                        )
                        is BackupUiState.Exported -> BackupCenteredMessage(
                            title = "הגיבוי נשמר",
                            body = "נכתבו ${current.bytesWritten} בתים מוצפנים בקובץ שבחרת. " +
                                "הסיסמה לא נשמרה במכשיר, בקובץ או בשרת.\n" +
                                "OK או BACK לסגירה.",
                        )
                    }
                }
            }
        }
    }
}

private fun installedPackageSet(packageManager: PackageManager): Set<String>? =
    try {
        @Suppress("DEPRECATION")
        packageManager.getInstalledApplications(0)
            .mapNotNull { it.packageName }
            .toSet()
    } catch (_: Exception) {
        // Unknown, not a known-empty catalog: preview must not claim that
        // every package referenced by the backup is missing.
        null
    }

private fun backupKey(key: Key): BackupKey? = when (key) {
    Key.DirectionUp -> BackupKey.Up
    Key.DirectionDown -> BackupKey.Down
    Key.DirectionLeft -> BackupKey.Left
    Key.DirectionRight -> BackupKey.Right
    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> BackupKey.Ok
    Key.Back, Key.Escape -> BackupKey.Back
    else -> null
}

private fun subtitleFor(state: BackupUiState): String = when (state) {
    is BackupUiState.Menu ->
        "קובץ מוצפן מקומי · הסיסמה אינה נשמרת במכשיר או בשרת"
    is BackupUiState.PasswordEntry ->
        "הסיסמה נדרשת רק כעת ואינה נשמרת, נרשמת או נחשפת לקריאת מסך"
    is BackupUiState.Preview ->
        "בדיקה לפני שחזור · לא בוצע שינוי עד לאישור מפורש"
    is BackupUiState.Exported ->
        "הקובץ נשמר ביעד שבחרת · הסיסמה נמחקה מהזיכרון"
    is BackupUiState.Restored ->
        "הפרופיל המקומי הוחלף · ללא צימוד וללא שינוי היסטוריה"
    else -> "גיבוי ושחזור מקומיים במכשיר"
}

private fun hintFor(state: BackupUiState): String = when (state) {
    is BackupUiState.Menu -> "← → בחירה · ↑ ↓ רקע אישי · OK פתיחה · BACK סגירה"
    is BackupUiState.AwaitingPicker -> "ממתין לבורר הקבצים"
    is BackupUiState.PasswordEntry -> "← → ↑ ↓ ניווט · OK הקלדה · BACK ביטול"
    is BackupUiState.Busy -> if (state.cancelling) "מבטל…" else "BACK ביטול"
    is BackupUiState.Preview -> "↑ ↓ גלילה · ← → בחירה · OK הפעלה · BACK ביטול"
    BackupUiState.Applying -> "הפעולה בעיצומה"
    is BackupUiState.Restored, is BackupUiState.Exported -> "OK או BACK סגירה"
}

private fun busyTitle(state: BackupUiState.Busy): String = when {
    state.cancelling -> "מבטל את הפעולה…"
    state.kind == BackupBusyKind.Export -> "מצפין ושומר את הגיבוי…"
    else -> "קורא, מאמת ומפענח את הגיבוי…"
}

@Composable
private fun BackupMenu(state: BackupUiState.Menu) {
    val d = LocalDesign.current
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(30f), vertical = d.px(22f))
    ) {
        state.message?.let { message ->
            MessageBanner(message)
            Spacer(Modifier.height(d.px(12f)))
        }
        Row(
            Modifier.fillMaxWidth().weight(0.58f),
            horizontalArrangement = Arrangement.spacedBy(d.px(20f)),
        ) {
            MenuActionCard(
                eyebrow = "יצירה מקומית",
                title = "ייצוא גיבוי מוצפן",
                description = "בחירת יעד ב־CreateDocument, סיסמה ואימות, " +
                    "הצפנה מקומית ושמירה לקובץ.",
                action = "OK לבחירת יעד",
                focused = state.selectedAction == 0,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            MenuActionCard(
                eyebrow = "שחזור זהיר",
                title = "שחזור מגיבוי",
                description = "בחירת קובץ ב־OpenDocument, סיסמה, " +
                    "תצוגה מקדימה של שינויים ואפליקציות חסרות ואישור נפרד.",
                action = "OK לבחירת קובץ",
                focused = state.selectedAction == 1,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
        Spacer(Modifier.height(d.px(16f)))
        Row(
            Modifier.fillMaxWidth().weight(0.42f),
            horizontalArrangement = Arrangement.spacedBy(d.px(16f)),
        ) {
            InfoPanel(
                title = "נכלל בגיבוי",
                body = "רקע, תנועה, כינוי, בחירת אפליקציות וסדר. " +
                    "הכול נשמר בפורמט מתועד ומוצפן בקובץ המקומי.",
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            InfoPanel(
                title = "לא נכלל",
                body = "היסטוריית שימוש, צימודים, מפתחות, כתובות רשת, " +
                    "הרשאות מערכת או נתוני שרת. גיבוי Android מושבת.",
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            InfoPanel(
                title = "רקע אישי",
                body = if (state.includePersonalWallpaper) {
                    "מסומן: ייכלל רקע אישי פעיל שהומר ללא מטא-נתונים. " +
                        "↑ ↓ לביטול הסימון לפני הייצוא."
                } else {
                    "כבוי כברירת מחדל ואינו נכלל בייצוא. " +
                        "↑ ↓ לסימון מפורש של הכללת הרקע האישי."
                },
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun MenuActionCard(
    eyebrow: String,
    title: String,
    description: String,
    action: String,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(24f)
    Column(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) Color(0xFF4A3B34) else Color(0xCC231F28),
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = if (focused) Palette.Focus else Color(0x33FFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                role = Role.Button
                selected = focused
                contentDescription = "$title. $description. $action"
            }
            .padding(horizontal = d.px(28f), vertical = d.px(20f)),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            T(
                text = eyebrow,
                color = Palette.Champagne,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(20f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(6f)))
            T(
                text = title,
                color = Palette.Text,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(38f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(10f)))
            T(
                text = description,
                color = Palette.HintText,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(23f),
                    lineHeight = d.sp(31f),
                ),
            )
        }
        T(
            text = action,
            color = if (focused) Palette.Champagne else Palette.HintText.copy(alpha = 0.72f),
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(24f),
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}

@Composable
private fun InfoPanel(
    title: String,
    body: String,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    Column(
        modifier
            .background(BackupInfoSurface, androidx.compose.foundation.shape.RoundedCornerShape(d.px(20f)))
            .padding(horizontal = d.px(20f), vertical = d.px(14f))
    ) {
        T(
            text = title,
            color = Palette.Champagne,
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(25f),
                fontWeight = FontWeight.Medium,
            ),
        )
        Spacer(Modifier.height(d.px(4f)))
        T(
            text = body,
            color = Palette.HintText,
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(20f),
                lineHeight = d.sp(26f),
            ),
        )
    }
}

@Composable
private fun MessageBanner(message: BackupMessage) {
    val d = LocalDesign.current
    val isError = message.kind == BackupMessageKind.Error
    Box(
        Modifier
            .fillMaxWidth()
            .background(
                color = if (isError) Color(0xCC3A2022) else Color(0xCC2A332C),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(d.px(18f)),
            )
            .padding(horizontal = d.px(22f), vertical = d.px(12f))
            .semantics { contentDescription = message.text }
    ) {
        T(
            text = message.text,
            color = if (isError) BackupErrorText else Palette.HintText,
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(22f),
                lineHeight = d.sp(28f),
                fontWeight = if (isError) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun BackupPassword(
    state: BackupUiState.PasswordEntry,
    focused: Boolean,
) {
    val d = LocalDesign.current
    val hasConfirmation = state.purpose == BackupPurpose.Export
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(28f), vertical = d.px(18f))
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                T(
                    text = when (state.purpose) {
                        BackupPurpose.Export -> "סיסמה להצפנת הגיבוי"
                        BackupPurpose.Import -> "סיסמה לפענוח הגיבוי"
                    },
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(32f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                T(
                    text = if (hasConfirmation) {
                        "יש להקליד סיסמה ואז לאמת אותה. הסיסמה אינה נשמרת." +
                            if (state.includePersonalWallpaper) {
                                " הגיבוי יכלול את הרקע האישי המאושר בלבד."
                            } else {
                                " הרקע האישי אינו נכלל כברירת מחדל."
                            }
                    } else {
                        "הסיסמה משמשת רק לפענוח הקובץ שנבחר ואינה נשמרת."
                    },
                    color = Palette.HintText.copy(alpha = 0.72f),
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(19f),
                    ),
                )
            }
            Spacer(Modifier.width(d.px(18f)))
            T(
                text = "מקלדת: ${state.page.label}" +
                    if (state.page == PasswordKeyPage.Letters && state.upper) " · אות גדולה" else "",
                color = Palette.Champagne,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(20f),
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
        Spacer(Modifier.height(d.px(10f)))
        Row(
            Modifier.fillMaxWidth().height(d.px(88f)),
            horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
        ) {
            MaskedPasswordField(
                label = "סיסמה",
                length = state.passwordLength,
                focused = focused && state.focus == PasswordFocus.Field(0),
                active = state.activeField == 0,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            if (hasConfirmation) {
                MaskedPasswordField(
                    label = "אימות סיסמה",
                    length = state.confirmationLength,
                    focused = focused && state.focus == PasswordFocus.Field(1),
                    active = state.activeField == 1,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                )
            }
        }
        Spacer(Modifier.height(d.px(8f)))
        val message = state.message
        if (message != null) {
            T(
                text = message.text,
                color = if (message.kind == BackupMessageKind.Error) {
                    BackupErrorText
                } else {
                    Palette.HintText
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(d.px(42f))
                    .semantics { contentDescription = message.text },
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(21f),
                    lineHeight = d.sp(26f),
                    fontWeight = if (message.kind == BackupMessageKind.Error) {
                        FontWeight.Medium
                    } else {
                        FontWeight.Normal
                    },
                ),
            )
        } else {
            T(
                text = "הסיסמה מוסתרת ואינה נחשפת לקריאת מסך. " +
                    "חלופה: שלט עם מקלדת USB/Bluetooth עדיין מוקלדת דרך המקלדת שעל המסך.",
                color = Palette.HintText.copy(alpha = 0.68f),
                modifier = Modifier.fillMaxWidth().height(d.px(42f)),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(18f),
                    lineHeight = d.sp(23f),
                ),
            )
        }
        Spacer(Modifier.height(d.px(4f)))
        val keyRows = passwordKeyRows(state.page, state.upper)
        val actions = passwordActions(state.purpose)
        val keyboardFocus = state.focus as? PasswordFocus.Key

        Column(Modifier.fillMaxWidth().weight(1f)) {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                Column(
                    Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(d.px(8f)),
                ) {
                    keyRows.forEachIndexed { rowIndex, keys ->
                        Row(
                            Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(d.px(10f)),
                        ) {
                            repeat(10) { col ->
                                val label = keys.getOrNull(col)
                                if (label == null) {
                                    Spacer(Modifier.weight(1f))
                                } else {
                                    PasswordKeyTile(
                                        label = label,
                                        focused = keyboardFocus?.row == rowIndex &&
                                            keyboardFocus.col == col,
                                        modifier = Modifier.weight(1f).fillMaxHeight(),
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(d.px(10f)))
                Row(
                    Modifier.fillMaxWidth().height(d.px(92f)),
                    horizontalArrangement = Arrangement.spacedBy(d.px(10f)),
                ) {
                    actions.forEachIndexed { index, action ->
                        val label = passwordActionLabel(action, state.purpose)
                        PasswordActionTile(
                            label = label,
                            focused = keyboardFocus?.row == keyRows.size &&
                                keyboardFocus.col == index,
                            emphasized = action == PasswordAction.Submit,
                            modifier = Modifier.weight(1f).fillMaxHeight(),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MaskedPasswordField(
    label: String,
    length: Int,
    focused: Boolean,
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(18f)
    val description = when {
        focused -> "$label, מוסתר, בפוקוס"
        active -> "$label, מוסתר, שדה פעיל להקלדה"
        else -> "$label, מוסתר"
    }
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) Color(0xFF4A3B34) else Color(0xCC231F28),
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        active -> Palette.Champagne.copy(alpha = 0.6f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(
                        when {
                            focused -> d.stroke(4f)
                            active -> d.stroke(2f)
                            else -> d.stroke(1f)
                        }
                    ),
                )
            }
            .clearAndSetSemantics { contentDescription = description }
            .padding(horizontal = d.px(20f)),
        contentAlignment = Alignment.CenterStart,
    ) {
        Column(Modifier.fillMaxWidth()) {
            T(
                text = label,
                color = if (focused) Palette.Champagne else Palette.HintText.copy(alpha = 0.78f),
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(19f),
                    fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
                ),
            )
            Spacer(Modifier.height(d.px(4f)))
            val masked = if (length == 0) {
                "הקלד מהמקלדת שלמטה"
            } else {
                "•".repeat(minOf(length, 18)) + if (length > 18) "…" else ""
            }
            T(
                text = masked,
                color = if (length == 0) Palette.HintText.copy(alpha = 0.45f) else Palette.Text,
                maxLines = 1,
                overflow = TextOverflow.Clip,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(if (length == 0) 20f else 28f),
                    fontWeight = FontWeight.Medium,
                ),
            )
        }
    }
}

@Composable
private fun PasswordKeyTile(
    label: String,
    focused: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(16f)
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = if (focused) Color(0xFF4A3B34) else Color(0x991B1822),
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = if (focused) Palette.Focus else Color(0x33FFFFFF),
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                contentDescription = label
                selected = focused
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = if (focused) Palette.Text else Palette.HintText,
            textAlign = TextAlign.Center,
            maxLines = 1,
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(29f),
                fontWeight = if (focused) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun PasswordActionTile(
    label: String,
    focused: Boolean,
    emphasized: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(18f)
    Box(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused -> Color(0xFF4A3B34)
                        emphasized -> Color(0xCC2E2528)
                        else -> Color(0x991B1822)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        emphasized -> Palette.Champagne.copy(alpha = 0.5f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                contentDescription = label
                selected = focused
                role = Role.Button
            },
        contentAlignment = Alignment.Center,
    ) {
        T(
            text = label,
            color = if (focused) Palette.Text else Palette.HintText,
            textAlign = TextAlign.Center,
            maxLines = 2,
            style = TextStyle(
                fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                fontSize = d.sp(if (label.length > 7) 21f else 25f),
                lineHeight = d.sp(27f),
                fontWeight = if (focused || emphasized) FontWeight.Medium else FontWeight.Normal,
            ),
        )
    }
}

@Composable
private fun BackupPreview(
    state: BackupUiState.Preview,
    scrollState: androidx.compose.foundation.ScrollState,
) {
    val d = LocalDesign.current
    val preview = state.preview
    val diffLines = remember(preview) { BackupFailureText.previewDiffLines(preview) }
    val missingLines = remember(preview, state.packageCatalogAvailable) {
        BackupFailureText.previewMissingLines(preview, state.packageCatalogAvailable)
    }
    val hasMissing = state.packageCatalogAvailable && preview.missingPackages.isNotEmpty()
    Column(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(28f), vertical = d.px(16f))
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f)) {
                T(
                    text = "תצוגה מקדימה לפני שחזור",
                    color = Palette.Text,
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(31f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(4f)))
                T(
                    text = BackupFailureText.sourceVersionLine(preview) + " · " +
                        BackupFailureText.exportedAtLine(preview),
                    color = Palette.Champagne,
                    modifier = Modifier.semantics {
                        contentDescription = BackupFailureText.sourceVersionLine(preview) +
                            ", " + BackupFailureText.exportedAtLine(preview)
                    },
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(21f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
            }
            T(
                text = if (preview.includesPersonalWallpaper) {
                    "שחזור הרקע האישי ידרוש OK פיזי בשלט; BACK/ביטול לא שומרים"
                } else {
                    "השחזור אינו מצמד טלפון ואינו מוחק היסטוריה או העדפות אחרות"
                },
                color = Palette.HintText.copy(alpha = 0.7f),
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(18f),
                ),
            )
        }
        Spacer(Modifier.height(d.px(8f)))
        Box(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(
                    color = BackupInfoSurface,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(d.px(18f)),
                )
                .verticalScroll(scrollState)
                .padding(horizontal = d.px(22f), vertical = d.px(12f))
        ) {
            Column(Modifier.fillMaxWidth()) {
                T(
                    text = "שינויים בפרופיל",
                    color = Palette.Champagne,
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(24f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(4f)))
                diffLines.forEach { line ->
                    T(
                        text = "• $line",
                        color = Palette.Text,
                        modifier = Modifier.fillMaxWidth().padding(vertical = d.px(2f)),
                        style = TextStyle(
                            fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                            fontSize = d.sp(21f),
                            lineHeight = d.sp(27f),
                        ),
                    )
                }
                Spacer(Modifier.height(d.px(10f)))
                T(
                    text = "אפליקציות חסרות במכשיר היעד",
                    color = if (hasMissing) Palette.Champagne else Palette.HintText,
                    style = TextStyle(
                        fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                        fontSize = d.sp(24f),
                        fontWeight = FontWeight.Medium,
                    ),
                )
                Spacer(Modifier.height(d.px(4f)))
                missingLines.forEach { line ->
                    T(
                        text = "• $line",
                        color = if (hasMissing) Palette.Text else Palette.HintText,
                        modifier = Modifier.fillMaxWidth().padding(vertical = d.px(2f)),
                        style = TextStyle(
                            fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                            fontSize = d.sp(21f),
                            lineHeight = d.sp(27f),
                        ),
                    )
                }
            }
        }
        Spacer(Modifier.height(d.px(10f)))
        Row(
            Modifier.fillMaxWidth().height(d.px(88f)),
            horizontalArrangement = Arrangement.spacedBy(d.px(18f)),
        ) {
            PreviewDecisionButton(
                title = "אשר ושחזר",
                subtitle = "החלפת הפרופיל המקומי בפעולה אטומית",
                focused = state.decisionIndex == 0,
                emphasized = true,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            PreviewDecisionButton(
                title = "ביטול",
                subtitle = "השארת המצב הנוכחי ללא שינוי",
                focused = state.decisionIndex == 1,
                emphasized = false,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun PreviewDecisionButton(
    title: String,
    subtitle: String,
    focused: Boolean,
    emphasized: Boolean,
    modifier: Modifier = Modifier,
) {
    val d = LocalDesign.current
    val radius = d.px(20f)
    Row(
        modifier
            .drawBehind {
                val radiusPx = radius.toPx()
                drawRoundRect(
                    color = when {
                        focused -> Color(0xFF4A3B34)
                        emphasized -> Color(0xCC2E2528)
                        else -> Color(0x991B1822)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                )
                drawRoundRect(
                    color = when {
                        focused -> Palette.Focus
                        emphasized -> Palette.Champagne.copy(alpha = 0.5f)
                        else -> Color(0x33FFFFFF)
                    },
                    cornerRadius = CornerRadius(radiusPx),
                    style = Stroke(if (focused) d.stroke(4f) else d.stroke(1f)),
                )
            }
            .semantics {
                role = Role.Button
                selected = focused
                contentDescription = "$title. $subtitle"
            }
            .padding(horizontal = d.px(24f)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(Modifier.weight(1f)) {
            T(
                text = title,
                color = if (focused) Palette.Text else Palette.HintText,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(27f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            T(
                text = subtitle,
                color = Palette.HintText.copy(alpha = 0.72f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(17f),
                ),
            )
        }
    }
}

@Composable
private fun BackupCenteredMessage(
    title: String,
    body: String,
) {
    val d = LocalDesign.current
    Box(
        Modifier
            .fillMaxSize()
            .panelSurface(d, d.px(26f))
            .padding(horizontal = d.px(40f), vertical = d.px(34f))
            .semantics(mergeDescendants = true) {
                contentDescription = "$title. $body"
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            T(
                text = title,
                color = Palette.Text,
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(38f),
                    fontWeight = FontWeight.Medium,
                ),
            )
            Spacer(Modifier.height(d.px(14f)))
            T(
                text = body,
                color = Palette.HintText,
                textAlign = TextAlign.Center,
                style = TextStyle(
                    fontFamily = io.github.davidrotner.masach.ui.HebrewFont,
                    fontSize = d.sp(24f),
                    lineHeight = d.sp(34f),
                ),
            )
        }
    }
}


private class LocalBackupLifecycleProvider : PersonalWallpaperLifecycleProvider {
    val state: PersonalWallpaperLifecycle = PersonalWallpaperLifecycle(
        roomId = "local-backup",
        lifecycleId = "backup-" + java.util.UUID.randomUUID().toString(),
        active = true,
    )
    private var active = true

    override fun current(): PersonalWallpaperLifecycle? =
        if (active) state else null

    fun close() {
        active = false
    }
}
