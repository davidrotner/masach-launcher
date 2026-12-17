package io.github.davidrotner.masach.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.IntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.core.content.ContextCompat
import io.github.davidrotner.masach.BuildConfig
import io.github.davidrotner.masach.MasachApplication
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.backup.profile.PersonalWallpaperBackupConfig
import io.github.davidrotner.masach.backup.storage.BackupStorage
import io.github.davidrotner.masach.data.AppsRepository
import io.github.davidrotner.masach.data.ImageStore
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.SystemMetrics
import io.github.davidrotner.masach.data.Wallpapers
import io.github.davidrotner.masach.data.personalwallpaper.AndroidBoundedWallpaperDecoder
import io.github.davidrotner.masach.data.personalwallpaper.AndroidElapsedRealtimeClock
import io.github.davidrotner.masach.data.personalwallpaper.AndroidPersonalWallpaper
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult
import io.github.davidrotner.masach.data.personalwallpaper.PreviewBytesResult
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.linkdispatch.AndroidLinkPlayerOverlay
import io.github.davidrotner.masach.remote.media.GuardedFullscreenPlayer
import io.github.davidrotner.masach.ui.backup.BackupScreen
import io.github.davidrotner.masach.ui.pairing.PairingScreen
import io.github.davidrotner.masach.ui.remotehome.AndroidMainThreadRemoteHomeExecutor
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeActions
import io.github.davidrotner.masach.ui.remotehome.RemoteRuntimeStatus
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeLoadStatus
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeModal
import io.github.davidrotner.masach.ui.remotehome.RemoteHomePairingHooks
import io.github.davidrotner.masach.ui.remotehome.RemoteHomePhase
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeRegistrationSlot
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeRegistry
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeState
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeUiInput
import io.github.davidrotner.masach.ui.remotehome.RemoteHomeUnavailableException
import io.github.davidrotner.masach.ui.remotehome.RemoteProfileChange
import io.github.davidrotner.masach.ui.remotehome.remoteHomeAllowedApp
import io.github.davidrotner.masach.ui.remotehome.resolveRemoteHomeState
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUiState
import io.github.davidrotner.masach.remote.transfers.TransferFullscreenImage
import io.github.davidrotner.masach.remote.transfers.TransferGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.TransferReceiverController
import io.github.davidrotner.masach.remote.transfers.TransferReceiverState
import io.github.davidrotner.masach.remote.transfers.video.AndroidVideoTransferReceiver
import io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferFullscreenPlayer
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverState
import io.github.davidrotner.masach.ui.personalwallpaper.AndroidPersonalWallpaperDisplayDecoder
import io.github.davidrotner.masach.ui.personalwallpaper.AndroidPersonalWallpaperHomeImage
import io.github.davidrotner.masach.ui.personalwallpaper.AndroidPersonalWallpaperM1Pixels
import io.github.davidrotner.masach.ui.personalwallpaper.HomePersonalWallpaperLifecycle
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperBackground
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperFailureBanner
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperHomeIdentity
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperHomeLoader
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperHomeUiState
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperKeyInput
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperM1KeyOutcome
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperM1PreparingOverlay
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperM1PreviewOverlay
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperM1Source
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperM1UiState
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperOwnerActionHint
import io.github.davidrotner.masach.ui.personalwallpaper.PersonalWallpaperPreviewChoice
import io.github.davidrotner.masach.ui.personalwallpaper.confirmLocalPhysicalWallpaper
import io.github.davidrotner.masach.ui.personalwallpaper.handlePersonalWallpaperM1Key
import io.github.davidrotner.masach.ui.personalwallpaper.personalWallpaperFailureMessage
import io.github.davidrotner.masach.ui.personalwallpaper.personalWallpaperPhysicalKey
import io.github.davidrotner.masach.ui.personalwallpaper.releaseHomeImage
import io.github.davidrotner.masach.ui.personalwallpaper.replacePersonalWallpaperHomeState
import io.github.davidrotner.masach.ui.personalwallpaper.selectBundledWallpaper
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import io.github.davidrotner.masach.ui.updates.UpdatesProcessHostScreen
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class Zone { Rail, Dock }

internal enum class Overlay { None, About, Credits, Profile, Updates, Pairing }

// Settings list order (SettingsEntry): apps, wallpaper, greeting, phone, updates, about.
private const val WALLPAPER_CARD_INDEX = 1
private const val PROFILE_CARD_INDEX = 2
internal const val PAIRING_CARD_INDEX = 3
private const val UPDATES_CARD_INDEX = 4
private const val ABOUT_CARD_INDEX = 5
// Local file backup has no entry any more (owner decision 2026-12-17: TV boxes
// have no document picker). Kept so the unreachable flow still compiles.
internal const val BACKUP_CARD_INDEX = 0
internal const val LONG_PRESS_MS = 500L

internal enum class HomeInputMode { Home, Choosing, Switching, Overlay, Panel, RemoteTest, Backup, Updates }

internal fun homeShouldHandleInput(backupOpen: Boolean): Boolean = !backupOpen

internal fun homeShouldHandleInput(backupOpen: Boolean, updatesOpen: Boolean): Boolean =
    !backupOpen && !updatesOpen

internal fun homeShouldHandleInput(
    backupOpen: Boolean,
    updatesOpen: Boolean,
    pairingOpen: Boolean,
): Boolean = !backupOpen && !updatesOpen && !pairingOpen

internal data class BackupFocusReturn(
    val panelOpen: Boolean,
    val panelIndex: Int,
)

internal fun backupReturnFocus(previousPanelIndex: Int): BackupFocusReturn =
    BackupFocusReturn(
        panelOpen = true,
        panelIndex = previousPanelIndex.coerceIn(0, ControlCardCount - 1),
    )

internal fun launcherInstalledPackages(catalog: List<AppEntry>): Set<String> =
    catalog.mapTo(LinkedHashSet()) { it.packageName }

/**
 * Backup preview may trust the launcher catalog only after a complete load;
 * while loading or on error return null so preview fails closed instead of
 * reporting installed apps as missing.
 */
internal fun backupInstalledPackages(
    loadState: AppsLoadState,
    installedCatalogPackages: Set<String>,
): Set<String>? = if (loadState == AppsLoadState.Loaded) installedCatalogPackages else null

internal data class RestoredProfileHomeState(
    val wallpaperIndex: Int,
    val motionEnabled: Boolean,
    val nickname: String,
    val visibleSelection: Set<String>?,
    val hiddenPackages: Set<String>,
    val catalog: List<AppEntry>,
    val apps: List<AppEntry>,
    val dockIndex: Int,
)

/**
 * Maps an applied backup snapshot to Home's live UI state without writing
 * settings again. `recent` is intentionally absent: history stays untouched.
 */
internal fun restoredProfileHomeState(
    snapshot: ProfileSnapshot,
    baseCatalog: List<AppEntry>,
    currentCatalog: List<AppEntry>,
    currentPackage: String?,
): RestoredProfileHomeState {
    val wallpaperIndex = Wallpapers.all
        .indexOfFirst { it.id == snapshot.wallpaperId }
        .let { if (it >= 0) it else Wallpapers.DEFAULT_INDEX }
    val selection = when (snapshot.selectionMode) {
        SelectionMode.ALL -> null
        SelectionMode.SELECTED -> snapshot.selectedPackages.toSet()
    }
    val catalog = orderedApps(baseCatalog.ifEmpty { currentCatalog }, snapshot.order)
    val hiddenPackages = snapshot.hiddenPackages.toSet()
    val visible = homeApps(catalog, selection, hiddenPackages)
    return RestoredProfileHomeState(
        wallpaperIndex = wallpaperIndex,
        motionEnabled = snapshot.motionEnabled,
        nickname = snapshot.nickname,
        visibleSelection = selection,
        hiddenPackages = hiddenPackages,
        catalog = catalog,
        apps = visible,
        dockIndex = preservedFocusIndex(currentPackage, visible),
    )
}

internal fun homeControlCards(
    snapshot: SystemMetrics.Snapshot,
    motionEnabled: Boolean,
    appCount: Int,
    nickname: String,
): List<ControlCard> = listOf(
    ControlCard("מסך הבית", "בחירה", "אפליקציות", "עריכה"),
) + ControlCards.build(snapshot, motionEnabled, appCount) + listOf(
    ControlCard("רקע", "רקעים", "מסך הבית", "בחירה"),
    ControlCard(
        label = "כינוי לברכה",
        value = if (nickname.isEmpty()) "כללי" else "מוגדר",
        detail = "נשמר במכשיר בלבד",
        action = "עריכה",
    ),
    ControlCard(
        label = "אודות",
        value = "מסך",
        detail = "גרסה · רישיונות · קרדיט",
        action = "פתח",
    ),
    ControlCard(
        label = "גיבוי ושחזור",
        value = "מקומי",
        detail = "קובץ מוצפן · סיסמה",
        action = "פתח",
    ),
    ControlCard(
        label = "צימוד וחיבור",
        value = "מקומי",
        detail = "טלפון · הרשאות · ניתוק",
        action = "פתח",
    ),
)

internal data class OkPressTarget(
    val mode: HomeInputMode,
    val zone: Zone,
    val dockIndex: Int,
    val reordering: Boolean,
)

internal data class OkLongPressState(
    val serial: Long = 0L,
    val held: Boolean = false,
    val downAt: Long = 0L,
    val target: OkPressTarget? = null,
    val longFired: Boolean = false,
)

internal sealed interface OkDownDecision {
    data object None : OkDownDecision
    data object Schedule : OkDownDecision
    data object FireLongPress : OkDownDecision
}

internal data class OkTimerResult(
    val state: OkLongPressState,
    val fire: Boolean,
)

internal sealed interface OkUpDecision {
    data object Consume : OkUpDecision
    data class Activate(val target: OkPressTarget) : OkUpDecision
}

/**
 * Tracks one physical OK press. Replays while held never start a second press,
 * and native long-press flags fire at most once whether repeatCount is zero or not.
 */
internal fun OkLongPressState.onOkDown(
    now: Long,
    repeatCount: Int,
    isLongPress: Boolean,
    target: OkPressTarget,
): Pair<OkLongPressState, OkDownDecision> {
    val fresh = repeatCount == 0 && !held
    if (!held && !fresh) return this to OkDownDecision.None
    val starting = if (fresh) {
        copy(
            serial = serial + 1,
            held = true,
            downAt = now,
            target = target,
            longFired = false,
        )
    } else {
        this
    }
    if (isLongPress) {
        if (starting.longFired) return starting to OkDownDecision.None
        return starting.copy(longFired = true) to OkDownDecision.FireLongPress
    }
    return starting to if (fresh) OkDownDecision.Schedule else OkDownDecision.None
}

internal fun OkLongPressState.onOkTimer(
    serial: Long,
    currentTarget: OkPressTarget,
): OkTimerResult {
    if (!held || longFired || serial != this.serial) return OkTimerResult(this, fire = false)
    if (target != currentTarget || currentTarget.mode != HomeInputMode.Home) {
        return OkTimerResult(cancelPending(), fire = false)
    }
    return OkTimerResult(copy(longFired = true), fire = true)
}

internal fun OkLongPressState.onOkUp(
    now: Long,
    currentTarget: OkPressTarget,
    shortPressMs: Long = LONG_PRESS_MS,
): Pair<OkLongPressState, OkUpDecision> {
    if (!held) return this to OkUpDecision.Consume
    val armed = target
    val duration = now - downAt
    val activate = !longFired &&
        armed != null &&
        armed == currentTarget &&
        currentTarget.mode == HomeInputMode.Home &&
        duration >= 0L &&
        duration < shortPressMs
    val reset = copy(
        serial = serial + 1,
        held = false,
        downAt = 0L,
        target = null,
        longFired = false,
    )
    return reset to if (activate) OkUpDecision.Activate(armed!!) else OkUpDecision.Consume
}

internal fun OkLongPressState.cancelPending(): OkLongPressState =
    if (!held && !longFired) {
        this
    } else {
        copy(
            serial = serial + 1,
            held = false,
            downAt = 0L,
            target = null,
            longFired = false,
        )
    }

/**
 * Root composable. The design is authored on a 960x540 dp canvas (1920x1080 at
 * 320dpi) and scaled by the smallest axis, so the composition holds on 720p,
 * 1080p and 4K panels.
 */
private val localFieldIdRandom = SecureRandom()

internal fun newLocalFieldFocusId(): String {
    val bytes = ByteArray(16)
    localFieldIdRandom.nextBytes(bytes)
    return "fld_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

@Composable
fun HomeScreen() {
    BoxWithConstraints(Modifier.fillMaxSize().background(Palette.Base)) {
        val scale = minOf(maxWidth.value / 960f, maxHeight.value / 540f).coerceAtLeast(0.4f)
        val design = remember(scale) { Design(scale) }
        CompositionLocalProvider(
            LocalDesign provides design,
            LocalLayoutDirection provides LayoutDirection.Rtl,
        ) {
            HomeContent()
        }
    }
}

@Composable
private fun HomeContent() {
    val context = LocalContext.current
    val remoteRuntime = remember(context) {
        (context.applicationContext as? MasachApplication)?.remoteRuntime
    }
    val fallbackRuntimeStatus = remember { MutableStateFlow(RemoteRuntimeStatus()) }
    val fallbackGuestApproval = remember { MutableStateFlow<GuestLinkApprovalPrompt?>(null) }
    val fallbackPlayerOverlay = remember { MutableStateFlow<AndroidLinkPlayerOverlay?>(null) }
    val fallbackProfileChange = remember { MutableStateFlow<RemoteProfileChange?>(null) }
    val fallbackScreenshotUi = remember { MutableStateFlow<ScreenshotUiState>(ScreenshotUiState.Idle) }
    val fallbackWindowFocused = remember { MutableStateFlow(true) }
    val fallbackLocalFieldResetEpoch = remember { MutableStateFlow(0L) }
    val fallbackTransferState = remember { MutableStateFlow(TransferReceiverState()) }
    val fallbackTransferGuestApproval = remember { MutableStateFlow<TransferGuestApprovalPrompt?>(null) }
    val fallbackTransferController = remember { MutableStateFlow<TransferReceiverController?>(null) }
    val fallbackVideoState = remember { MutableStateFlow(VideoTransferReceiverState()) }
    val fallbackVideoGuestApproval = remember { MutableStateFlow<VideoGuestApprovalPrompt?>(null) }
    val fallbackVideoReceiver = remember { MutableStateFlow<AndroidVideoTransferReceiver?>(null) }
    val runtimeStatus by remember(remoteRuntime) {
        remoteRuntime?.status ?: fallbackRuntimeStatus
    }.collectAsState()
    val guestApproval by remember(remoteRuntime) {
        remoteRuntime?.guestApproval ?: fallbackGuestApproval
    }.collectAsState()
    val playerOverlay by remember(remoteRuntime) {
        remoteRuntime?.playerOverlay ?: fallbackPlayerOverlay
    }.collectAsState()
    val profileChange by remember(remoteRuntime) {
        remoteRuntime?.profileChange ?: fallbackProfileChange
    }.collectAsState()
    val screenshotUi by remember(remoteRuntime) {
        remoteRuntime?.screenshotUi ?: fallbackScreenshotUi
    }.collectAsState()
    val windowFocused by remember(remoteRuntime) {
        remoteRuntime?.windowFocused ?: fallbackWindowFocused
    }.collectAsState()
    val localFieldResetEpoch by remember(remoteRuntime) {
        remoteRuntime?.localFieldResetEpoch ?: fallbackLocalFieldResetEpoch
    }.collectAsState()
    val transferState by remember(remoteRuntime) {
        remoteRuntime?.transferState ?: fallbackTransferState
    }.collectAsState()
    val transferGuestApproval by remember(remoteRuntime) {
        remoteRuntime?.transferGuestApproval ?: fallbackTransferGuestApproval
    }.collectAsState()
    val transferController by remember(remoteRuntime) {
        remoteRuntime?.transferControllerFlow ?: fallbackTransferController
    }.collectAsState()
    val videoState by remember(remoteRuntime) {
        remoteRuntime?.videoState ?: fallbackVideoState
    }.collectAsState()
    val videoGuestApproval by remember(remoteRuntime) {
        remoteRuntime?.videoGuestApproval ?: fallbackVideoGuestApproval
    }.collectAsState()
    val videoReceiver by remember(remoteRuntime) {
        remoteRuntime?.videoReceiver ?: fallbackVideoReceiver
    }.collectAsState()
    val screenshotApprovalAwaiting = screenshotUi is ScreenshotUiState.AwaitingApproval
    val videoGuestPromptActive = videoGuestApproval != null || videoState.needsGuestApproval
    val view = LocalView.current
    val d = LocalDesign.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focusRequester = remember { FocusRequester() }
    val imageStore = remember { ImageStore(context) }
    var screenBackdrop by remember { mutableStateOf<androidx.compose.ui.graphics.ImageBitmap?>(null) }
    val appsRepository = remember { AppsRepository(context) }
    val metrics = remember { SystemMetrics(context) }
    val settings = remember { Settings(context) }
    val backupStorage = remember(context) { BackupStorage.forAndroid(context) }
    val remoteRegistrationSlot = remember { RemoteHomeRegistrationSlot() }
    var homeResumed by remember {
        mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    var rootFocused by remember { mutableStateOf(false) }

    // One shared personal-wallpaper controller for Home rendering, M1 save and
    // the BackupScreen restore/export config. All heavy/decode work runs off-main.
    val personalLifecycle = remember { HomePersonalWallpaperLifecycle() }
    val personalController = remember(context, settings) {
        AndroidPersonalWallpaper.controller(
            context = context.applicationContext,
            profilePort = settings.personalWallpaperProfilePort(),
            lifecycle = personalLifecycle,
        )
    }
    val personalHomeLoader = remember(personalController) {
        PersonalWallpaperHomeLoader(personalController, AndroidPersonalWallpaperDisplayDecoder)
    }
    val personalRecoveryStarted = remember { AtomicBoolean(false) }
    var personalHomeWallpaper by remember {
        mutableStateOf<PersonalWallpaperHomeUiState>(PersonalWallpaperHomeUiState.Loading)
    }
    var personalReloadTick by remember { mutableIntStateOf(0) }
    var personalLifecycleVersion by remember { mutableIntStateOf(0) }
    var personalM1State by remember {
        mutableStateOf<PersonalWallpaperM1UiState>(PersonalWallpaperM1UiState.Idle)
    }
    var personalPreviewImage by remember {
        mutableStateOf<AndroidPersonalWallpaperHomeImage?>(null)
    }
    var personalM1Job by remember { mutableStateOf<Job?>(null) }
    var personalM1Session by remember { mutableLongStateOf(0L) }
    var personalM1OpeningHeld by remember { mutableStateOf(false) }
    val personalBackupConfig = remember(personalController, personalLifecycleVersion) {
        personalLifecycle.ownerContext()?.let { owner ->
            PersonalWallpaperBackupConfig(
                controller = personalController,
                owner = owner,
                decoder = AndroidBoundedWallpaperDecoder(),
                monotonicClock = AndroidElapsedRealtimeClock,
            )
        }
    }

    var saved by remember { mutableIntStateOf(settings.wallpaperIndex) }
    var selected by remember { mutableIntStateOf(saved) }
    var zone by remember { mutableStateOf(Zone.Dock) }
    val focusIndex = remember { mutableIntStateOf(0) }
    var dockIndex by focusIndex
    var apps by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var catalog by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var baseCatalog by remember { mutableStateOf<List<AppEntry>>(emptyList()) }
    var choosing by remember { mutableStateOf(false) }
    var visibleSelection by remember { mutableStateOf(settings.visiblePackages) }
    var hiddenPackages by remember { mutableStateOf(settings.hiddenPackages) }
    var pickerState by remember { mutableStateOf(initialPickerState(null)) }
    var pickerFocus by remember { mutableStateOf(PickerFocus()) }
    var pickerFromPanel by remember { mutableStateOf(false) }
    var loadState by remember { mutableStateOf(AppsLoadState.Loading) }
    var thumbs by remember { mutableStateOf<List<ImageBitmap?>>(emptyList()) }
    var toast by remember { mutableStateOf<String?>(null) }
    var toastTick by remember { mutableIntStateOf(0) }

    var motion by remember { mutableStateOf(settings.motionEnabled) }
    var panelOpen by remember { mutableStateOf(false) }
    var panelIndex by remember { mutableIntStateOf(0) }
    var backupOpen by remember { mutableStateOf(false) }
    var backupReturnPanelIndex by remember { mutableIntStateOf(BACKUP_CARD_INDEX) }
    var pairingReturnPanelIndex by remember { mutableIntStateOf(PAIRING_CARD_INDEX) }
    var pairingApprovalActive by remember { mutableStateOf(false) }
    var pairingRoomName by remember { mutableStateOf("") }
    var remoteTest by remember { mutableStateOf(false) }
    var lastKey by remember { mutableStateOf("") }
    var lastCode by remember { mutableIntStateOf(-1) }
    var lastScan by remember { mutableIntStateOf(-1) }
    var snapshot by remember {
        mutableStateOf(SystemMetrics.Snapshot(0, 0, 0f, 1f, null))
    }
    var lastLoad by remember { mutableLongStateOf(0L) }
    var okPress by remember { mutableStateOf(OkLongPressState()) }
    var okLongJob by remember { mutableStateOf<Job?>(null) }

    var original by remember { mutableStateOf<List<AppEntry>?>(null) }
    var switching by remember { mutableStateOf(false) }
    var switchIndex by remember { mutableIntStateOf(0) }
    val actions = remember { taskActions(android.os.Build.VERSION.SDK_INT) }
    var taskAction by remember { mutableIntStateOf(0) }
    var running by remember { mutableStateOf(emptySet<String>()) }
    var recent by remember { mutableStateOf(settings.recent) }
    var backJob by remember { mutableStateOf<Job?>(null) }
    var backHeld by remember { mutableStateOf(false) }
    var resumeTick by remember { mutableIntStateOf(0) }

    var nickname by remember { mutableStateOf(settings.nickname) }
    var overlay by remember { mutableStateOf(Overlay.None) }
    var aboutEntry by remember { mutableStateOf(AboutEntry.RemoteTest) }
    var remoteTestFromAbout by remember { mutableStateOf(false) }
    var creditsTab by remember { mutableIntStateOf(0) }
    val creditsScroll = rememberScrollState()
    val density = LocalDensity.current
    val creditsScrollStep = with(density) { d.px(120f).toPx() }.toInt().coerceAtLeast(1)
    var profileDraft by remember { mutableStateOf("") }
    var profileFocus by remember { mutableStateOf(GridFocus(0, 0)) }
    var profileLayout by remember { mutableStateOf(KeyboardLayout.Hebrew) }
    var profileFocusId by remember { mutableStateOf<String?>(null) }
    var profileFocusBinding by remember { mutableStateOf<String?>(null) }

    fun buildRemoteHomeState(): RemoteHomeState {
        val personalPreviewActive = personalM1State is PersonalWallpaperM1UiState.Previewing ||
            personalM1State is PersonalWallpaperM1UiState.Preparing
        val privateWallpaperVisible = personalHomeWallpaper is PersonalWallpaperHomeUiState.Personal ||
            personalHomeWallpaper is PersonalWallpaperHomeUiState.Loading
        val modal = when {
            personalPreviewActive -> RemoteHomeModal.PersonalWallpaperPreview
            videoGuestPromptActive || videoState.active -> RemoteHomeModal.VideoTransfer
            transferState.displaying -> RemoteHomeModal.TransferImage
            choosing -> RemoteHomeModal.AppPicker
            switching -> RemoteHomeModal.Switcher
            overlay == Overlay.Profile -> RemoteHomeModal.ProfileEditor
            overlay == Overlay.About -> RemoteHomeModal.About
            overlay == Overlay.Credits -> RemoteHomeModal.Credits
            overlay == Overlay.Updates -> RemoteHomeModal.Updates
            overlay == Overlay.Pairing -> RemoteHomeModal.Pairing
            backupOpen -> RemoteHomeModal.Backup
            panelOpen -> RemoteHomeModal.ControlPanel
            remoteTest -> RemoteHomeModal.RemoteTest
            else -> null
        }
        val loadStatus = when (loadState) {
            AppsLoadState.Loading -> RemoteHomeLoadStatus.Loading
            AppsLoadState.Loaded -> RemoteHomeLoadStatus.Loaded
            AppsLoadState.Error -> RemoteHomeLoadStatus.Error
        }
        val activeLocalField = if (
            overlay == Overlay.Profile &&
            profileFocusId != null &&
            homeResumed &&
            rootFocused &&
            windowFocused &&
            !pairingApprovalActive &&
            guestApproval == null &&
            playerOverlay == null &&
            transferGuestApproval == null &&
            !transferState.displaying &&
            !screenshotApprovalAwaiting &&
            videoGuestApproval == null &&
            !videoState.active &&
            !personalPreviewActive &&
            runtimeStatus.paired &&
            runtimeStatus.available
        ) {
            LocalFieldFocus(LocalFieldToken.NICKNAME, profileFocusId!!)
        } else {
            null
        }
        return resolveRemoteHomeState(
            RemoteHomeUiInput(
                lifecycleResumed = homeResumed,
                rootFocused = rootFocused,
                loadStatus = loadStatus,
                visibleApps = apps,
                modal = modal,
                reordering = original != null,
                wallpaperRail = zone == Zone.Rail,
                transition = backJob != null || okPress.held,
                pairingApprovalActive = pairingApprovalActive,
                pairingApprovalKind = LocalApprovalKind.PAIRING,
                roomName = pairingRoomName,
                profileFieldFocus = activeLocalField,
                transferGuestApprovalActive = transferGuestApproval != null,
                screenshotApprovalActive = screenshotApprovalAwaiting,
                transferImageActive = transferState.displaying,
                videoGuestApprovalActive = videoGuestPromptActive,
                videoTransferActive = videoState.active,
                personalWallpaperPreviewActive = personalPreviewActive,
                privateWallpaperVisible = privateWallpaperVisible,
            )
        )
    }

    fun ensureRemoteHomeActive() {
        if (buildRemoteHomeState().phase != RemoteHomePhase.Active) {
            throw RemoteHomeUnavailableException()
        }
    }

    LaunchedEffect(switching, resumeTick) {
        if (!switching) return@LaunchedEffect
        val manager = context.getSystemService(android.app.ActivityManager::class.java)
        running = withContext(Dispatchers.IO) {
            manager.runningAppProcesses.orEmpty().flatMap { it.pkgList.orEmpty().toList() }.toSet()
        }
        val systemRecent = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val since = now - 24L * 60 * 60 * 1000
            runCatching {
                context.getSystemService(android.app.usage.UsageStatsManager::class.java)
                    .queryAndAggregateUsageStats(since, now).values
                    .filter { it.lastTimeUsed >= since }
                    .sortedByDescending { it.lastTimeUsed }
                    .map { it.packageName }
            }.getOrDefault(emptyList())
        }
        if (systemRecent.isNotEmpty()) {
            recent = (systemRecent + settings.recent).distinct()
        }
    }
    val tasks = remember(catalog, running, recent) {
        catalog.filter { it.packageName in running || it.packageName in recent }
            .sortedBy { if (it.packageName in running) -1 else recent.indexOf(it.packageName) }
    }

    fun move(target: Int) {
        if (original != null && target != dockIndex) apps = moved(apps, dockIndex, target)
        dockIndex = target
    }

    fun currentOkTarget(): OkPressTarget = OkPressTarget(
        mode = when {
            backupOpen -> HomeInputMode.Backup
            overlay == Overlay.Updates -> HomeInputMode.Updates
            choosing -> HomeInputMode.Choosing
            switching -> HomeInputMode.Switching
            overlay != Overlay.None -> HomeInputMode.Overlay
            panelOpen -> HomeInputMode.Panel
            remoteTest -> HomeInputMode.RemoteTest
            else -> HomeInputMode.Home
        },
        zone = zone,
        dockIndex = dockIndex,
        reordering = original != null,
    )

    fun cancelOkLongPress() {
        okLongJob?.cancel()
        okLongJob = null
        okPress = okPress.cancelPending()
    }

    fun currentHomeBody(): HomeBody = homeBodyState(loadState, apps, visibleSelection)

    fun openSwitcher() {
        if (original != null || zone != Zone.Dock) return
        backHeld = true
        switchIndex = 0
        taskAction = 0
        switching = true
    }

    fun holdOk() {
        if (canStartReorder(zone, apps.size, original != null)) original = apps
    }

    fun showToast(message: String) {
        toast = message
        toastTick++
    }

    fun clearPersonalM1Ui(cancelPreview: Boolean = true, cancelJob: Boolean = true) {
        val current = personalM1State
        val saving = current is PersonalWallpaperM1UiState.Previewing && current.saving
        if (cancelJob && !saving) {
            personalM1Job?.cancel()
            personalM1Job = null
        }
        if (cancelPreview && !saving && current is PersonalWallpaperM1UiState.Previewing) {
            runCatching { personalController.cancelPreview(current.preview, current.owner) }
        } else if (cancelPreview && !saving && current is PersonalWallpaperM1UiState.Preparing) {
            // The preparation worker may already have staged an in-memory preview.
            personalController.onLifecycleChanged()
        }
        personalM1OpeningHeld = false
        personalPreviewImage?.let { image -> runCatching { image.recycle() } }
        personalPreviewImage = null
        personalM1State = PersonalWallpaperM1UiState.Idle
    }

    fun syncPersonalLifecycle() {
        val roomId = PersonalWallpaperHomeIdentity.roomId(runtimeStatus.paired, runtimeStatus.roomName)
        personalLifecycle.transition(roomId, active = homeResumed)
        personalController.onLifecycleChanged()
        clearPersonalM1Ui(cancelPreview = false)
        personalLifecycleVersion++
    }

    fun startPersonalWallpaperPreview(source: PersonalWallpaperM1Source) {
        val owner = personalLifecycle.activeOwnerContext() ?: run {
            showToast(personalWallpaperFailureMessage(PersonalWallpaperFailure.LIFECYCLE_CHANGED))
            return
        }
        clearPersonalM1Ui(cancelPreview = true)
        val session = ++personalM1Session
        personalM1State = PersonalWallpaperM1UiState.Preparing(source)
        personalM1Job = scope.launch {
            var preview: WallpaperPreview? = null
            var decoded: AndroidPersonalWallpaperHomeImage? = null
            var failure: PersonalWallpaperFailure? = null
            try {
                val ready = withContext(Dispatchers.IO) {
                    val currentTransfer = remoteRuntime?.transferState?.value ?: transferState
                    val pixels = AndroidPersonalWallpaperM1Pixels.fromState(currentTransfer)
                    if (pixels == null) {
                        failure = PersonalWallpaperFailure.INVALID_PIXELS
                        return@withContext false
                    }
                    when (val prepared = personalController.preparePreview(
                        owner = owner,
                        imageId = source.transferId,
                        pixels = pixels,
                        orientation = PersonalWallpaperOrientation.NORMAL,
                    )) {
                        is PersonalWallpaperPreviewResult.Rejected -> {
                            failure = prepared.failure
                            false
                        }
                        is PersonalWallpaperPreviewResult.Ready -> {
                            val staged = prepared.preview
                            preview = staged
                            when (val bytesResult = personalController.readPreviewBytes(staged, owner)) {
                                is PreviewBytesResult.Rejected -> {
                                    failure = bytesResult.failure
                                    runCatching { personalController.cancelPreview(staged, owner) }
                                    preview = null
                                    false
                                }
                                is PreviewBytesResult.Ready -> {
                                    val bytes = bytesResult.bytes
                                    val image = try {
                                        AndroidPersonalWallpaperDisplayDecoder.decodeSanitized(
                                            encoded = bytes,
                                            format = staged.format,
                                            expectedWidth = staged.width,
                                            expectedHeight = staged.height,
                                        )
                                    } finally {
                                        bytes.fill(0)
                                    }
                                    if (image == null) {
                                        failure = PersonalWallpaperFailure.DECODE_FAILED
                                        runCatching { personalController.cancelPreview(staged, owner) }
                                        preview = null
                                        false
                                    } else {
                                        decoded = image
                                        true
                                    }
                                }
                            }
                        }
                    }
                }
                val current = personalM1State
                val latestState = remoteRuntime?.transferState?.value ?: transferState
                val image = decoded
                val staged = preview
                if (!ready || staged == null || image == null ||
                    !source.matches(latestState) ||
                    personalLifecycle.activeOwnerContext() != owner ||
                    current !is PersonalWallpaperM1UiState.Preparing ||
                    current.source != source
                ) {
                    if (staged != null) runCatching { personalController.cancelPreview(staged, owner) }
                    runCatching { image?.recycle() }
                    decoded = null
                    if (current is PersonalWallpaperM1UiState.Preparing && current.source == source) {
                        personalM1Job = null
                        personalM1State = PersonalWallpaperM1UiState.Idle
                        showToast(
                            personalWallpaperFailureMessage(
                                failure ?: PersonalWallpaperFailure.LIFECYCLE_CHANGED,
                            ),
                        )
                    }
                    return@launch
                }
                personalPreviewImage?.let { old -> runCatching { old.recycle() } }
                personalPreviewImage = image
                personalM1Job = null
                personalM1State = PersonalWallpaperM1UiState.Previewing(
                    sessionId = session,
                    source = source,
                    preview = staged,
                    owner = owner,
                    choice = PersonalWallpaperPreviewChoice.CANCEL,
                    awaitingRelease = personalM1OpeningHeld,
                    saving = false,
                )
            } catch (cancelled: CancellationException) {
                runCatching { preview?.let { personalController.cancelPreview(it, owner) } }
                runCatching { decoded?.recycle() }
                throw cancelled
            } catch (_: Exception) {
                val staged = preview
                if (staged != null) runCatching { personalController.cancelPreview(staged, owner) }
                runCatching { decoded?.recycle() }
                val current = personalM1State
                if (current is PersonalWallpaperM1UiState.Preparing && current.source == source) {
                    personalM1Job = null
                    personalM1State = PersonalWallpaperM1UiState.Idle
                    showToast(
                        personalWallpaperFailureMessage(
                            failure ?: PersonalWallpaperFailure.ENCODE_FAILED,
                        ),
                    )
                }
            }
        }
    }

    fun confirmPersonalWallpaperPreview(modal: PersonalWallpaperM1UiState.Previewing) {
        if (modal.saving) return
        val latestTransfer = remoteRuntime?.transferState?.value ?: transferState
        if (!modal.source.matches(latestTransfer) ||
            personalLifecycle.activeOwnerContext() != modal.owner
        ) {
            clearPersonalM1Ui(cancelPreview = true)
            showToast(personalWallpaperFailureMessage(PersonalWallpaperFailure.LIFECYCLE_CHANGED))
            return
        }
        personalM1State = modal.copy(saving = true)
        val confirmed = confirmLocalPhysicalWallpaper(
            controller = personalController,
            preview = modal.preview,
            owner = modal.owner,
            confirmationId = "ok-${UUID.randomUUID()}",
            occurredAtMonotonicMs = AndroidElapsedRealtimeClock.nowMs(),
        )
        when (confirmed) {
            is PersonalWallpaperConfirmationResult.Rejected -> {
                val stillCurrent = (personalM1State as? PersonalWallpaperM1UiState.Previewing)
                    ?.sessionId == modal.sessionId
                if (stillCurrent) {
                    clearPersonalM1Ui(cancelPreview = true)
                    showToast(personalWallpaperFailureMessage(confirmed.failure))
                    personalReloadTick++
                }
            }
            is PersonalWallpaperConfirmationResult.Confirmed -> {
                val confirmedWallpaper = confirmed.confirmed
                personalM1Job?.cancel()
                personalM1Job = scope.launch {
                    val result = try {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                personalController.saveConfirmed(modal.owner, confirmedWallpaper)
                            }.getOrElse {
                                PersonalWallpaperSaveResult.Rejected(
                                    PersonalWallpaperFailure.STORAGE_FAILED,
                                )
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    }
                    val stillCurrent = (personalM1State as? PersonalWallpaperM1UiState.Previewing)
                        ?.sessionId == modal.sessionId
                    if (personalM1State is PersonalWallpaperM1UiState.Previewing) {
                        clearPersonalM1Ui(cancelPreview = false, cancelJob = false)
                    }
                    if (stillCurrent) {
                        when (result) {
                            is PersonalWallpaperSaveResult.Saved ->
                                showToast("הרקע האישי נשמר")
                            is PersonalWallpaperSaveResult.Rejected ->
                                showToast(personalWallpaperFailureMessage(result.failure))
                        }
                    }
                    personalM1Job = null
                    personalReloadTick++
                }
            }
        }
    }

    LaunchedEffect(screenshotUi) {
        val state = screenshotUi
        if (state is ScreenshotUiState.Feedback) {
            showToast(if (state.sent) "הצילום נשלח" else "הצילום נדחה")
        }
    }

    fun openProfile() {
        profileDraft = nickname
        profileFocus = GridFocus(0, 0)
        profileLayout = KeyboardLayout.Hebrew
        profileFocusId = null
        profileFocusBinding = null
        panelOpen = false
        overlay = Overlay.Profile
    }

    fun cancelProfile(draft: String) {
        profileDraft = draft
        profileFocusId = null
        profileFocusBinding = null
        overlay = Overlay.None
        panelOpen = true
        panelIndex = PROFILE_CARD_INDEX
    }

    fun saveProfile(cleaned: String) {
        nickname = cleaned
        settings.nickname = cleaned
        profileDraft = cleaned
        profileFocusId = null
        profileFocusBinding = null
        overlay = Overlay.None
        panelOpen = false
        showToast(if (cleaned.isEmpty()) "הברכה נשארה כללית" else "הכינוי נשמר")
    }

    fun pressProfileKey() {
        val key = profileKeyAt(profileFocus, profileLayout) ?: return
        when (val result = applyNicknameKey(profileDraft, profileFocus, profileLayout, nickname, key)) {
            is NicknameKeyResult.Edited -> {
                profileDraft = result.draft
                profileFocus = result.focus
                profileLayout = result.layout
            }
            is NicknameKeyResult.Save -> saveProfile(result.nickname)
            is NicknameKeyResult.Cancel -> cancelProfile(result.draft)
        }
    }

    fun openCredits() {
        creditsTab = 0
        aboutEntry = AboutEntry.Credits
        overlay = Overlay.Credits
    }

    fun openUpdates() {
        cancelOkLongPress()
        backJob?.cancel()
        backJob = null
        backHeld = true
        panelOpen = false
        overlay = Overlay.Updates
    }

    fun closeUpdates() {
        if (overlay != Overlay.Updates) return
        cancelOkLongPress()
        backJob?.cancel()
        backJob = null
        backHeld = true
        overlay = Overlay.None
        panelOpen = true
        panelIndex = UPDATES_CARD_INDEX
        scope.launch {
            withFrameNanos { }
            if (overlay == Overlay.None) {
                runCatching { focusRequester.requestFocus() }
            }
        }
    }

    fun openRepository() {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(REPOSITORY_URL))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { showToast("לא נמצא דפדפן לפתיחת המאגר") }
    }

    fun refreshApps(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - lastLoad < 800L) return
        lastLoad = now
        if (loadState == AppsLoadState.Error) loadState = AppsLoadState.Loading
        scope.launch {
            val order = settings.order
            val hiddenNow = settings.hiddenPackages
            val result = runCatching {
                withContext(Dispatchers.IO) { appsRepository.load() }
            }
            if (original != null) return@launch
            result.onSuccess { loaded ->
                baseCatalog = loaded
                if (backupOpen) return@launch
                val updated = orderedApps(loaded, order)
                val current = apps.getOrNull(dockIndex)?.packageName
                val wasEmptySelection = loadState == AppsLoadState.Loaded &&
                    apps.isEmpty() && visibleSelection != null
                val selectionNow = settings.visiblePackages
                visibleSelection = selectionNow
                hiddenPackages = hiddenNow
                catalog = updated
                val visible = homeApps(updated, selectionNow, hiddenNow)
                apps = visible
                dockIndex = when {
                    visible.isNotEmpty() -> preservedFocusIndex(current, visible)
                    wasEmptySelection -> dockIndex.coerceIn(0, EMPTY_HOME_ACTIONS.lastIndex)
                    else -> 0
                }
                loadState = AppsLoadState.Loaded
            }.onFailure {
                if (backupOpen) return@launch
                if (catalog.isEmpty() && apps.isEmpty()) {
                    loadState = AppsLoadState.Error
                } else {
                    showToast("רענון האפליקציות נכשל")
                }
            }
        }
    }

    fun openBackup() {
        cancelOkLongPress()
        backJob?.cancel()
        backJob = null
        backHeld = true
        if (personalLifecycle.current()?.active != true) syncPersonalLifecycle()
        backupReturnPanelIndex = panelIndex
        panelOpen = false
        backupOpen = true
    }

    fun openPairing() {
        cancelOkLongPress()
        backJob?.cancel()
        backJob = null
        backHeld = true
        pairingReturnPanelIndex = panelIndex
        pairingApprovalActive = false
        panelOpen = false
        overlay = Overlay.Pairing
        remoteRegistrationSlot.update(buildRemoteHomeState())
    }

    fun closePairing() {
        if (overlay != Overlay.Pairing) return
        if (pairingApprovalActive) {
            pairingApprovalActive = false
            remoteRegistrationSlot.update(buildRemoteHomeState())
            remoteRegistrationSlot.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, "dismissed")
        }
        cancelOkLongPress()
        backJob?.cancel()
        backJob = null
        backHeld = true
        overlay = Overlay.None
        panelOpen = true
        panelIndex = pairingReturnPanelIndex.coerceIn(0, ControlCardCount - 1)
        remoteRegistrationSlot.update(buildRemoteHomeState())
        scope.launch {
            withFrameNanos { }
            if (overlay == Overlay.None && panelOpen) {
                runCatching { focusRequester.requestFocus() }
            }
        }
    }

    fun closeBackup() {
        if (!backupOpen) return
        val target = backupReturnFocus(backupReturnPanelIndex)
        backupOpen = false
        panelOpen = target.panelOpen
        panelIndex = target.panelIndex
        if (loadState != AppsLoadState.Loaded) refreshApps(force = true)
        scope.launch {
            withFrameNanos { }
            if (!backupOpen) runCatching { focusRequester.requestFocus() }
        }
    }

    fun applyRestoredProfile(snapshot: ProfileSnapshot) {
        val currentPackage = apps.getOrNull(dockIndex)?.packageName
        val restored = restoredProfileHomeState(snapshot, baseCatalog, catalog, currentPackage)
        // Settings.importProfile already replaced the profile atomically.
        // Refresh only live UI state here; never write settings again.
        saved = restored.wallpaperIndex
        selected = restored.wallpaperIndex
        motion = restored.motionEnabled
        nickname = restored.nickname
        profileDraft = restored.nickname
        visibleSelection = restored.visibleSelection
        hiddenPackages = restored.hiddenPackages
        catalog = restored.catalog
        apps = restored.apps
        dockIndex = restored.dockIndex
        pickerState = initialPickerState(restored.visibleSelection)
        personalReloadTick++
    }

    fun openPicker(fromPanel: Boolean) {
        if (loadState != AppsLoadState.Loaded) {
            if (loadState == AppsLoadState.Error) refreshApps(force = true)
            return
        }
        pickerFromPanel = fromPanel
        pickerState = initialPickerState(settings.visiblePackages)
        pickerFocus = PickerFocus()
        panelOpen = false
        choosing = true
    }

    fun cancelPicker() {
        choosing = false
        pickerFocus = PickerFocus()
        if (pickerFromPanel) {
            panelIndex = 0
            panelOpen = true
        }
        pickerFromPanel = false
    }

    fun savePicker() {
        val chosen = pickerSelectionResult(pickerState)
        val current = apps.getOrNull(dockIndex)?.packageName
        settings.visiblePackages = chosen
        visibleSelection = chosen
        hiddenPackages = settings.hiddenPackages
        val visible = homeApps(catalog, chosen, hiddenPackages)
        apps = visible
        dockIndex = preservedFocusIndex(current, visible)
        choosing = false
        pickerFromPanel = false
        panelOpen = false
        pickerState = initialPickerState(chosen)
        showToast(
            when {
                chosen == null -> "כל האפליקציות יוצגו במסך הבית"
                visible.isEmpty() -> "הבחירה נשמרה · לא נבחרו אפליקציות"
                else -> "הבחירה נשמרה"
            }
        )
    }

    fun activatePickerFocus() {
        when (pickerFocus.header) {
            PickerHeader.Save -> savePicker()
            PickerHeader.Mode -> pickerState = togglePickerMode(pickerState, catalog)
            null -> catalog.getOrNull(pickerFocus.appIndex)?.let { app ->
                pickerState = togglePickerApp(pickerState, catalog, app.packageName)
            }
        }
    }

    fun openSystemSettings() {
        val intent = Intent(AndroidSettings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { showToast("לא ניתן לפתוח את ההגדרות") }
    }

    fun activateEmptyAction(index: Int) {
        when (EMPTY_HOME_ACTIONS.getOrNull(index)) {
            EmptyHomeAction.PickApps -> openPicker(fromPanel = false)
            EmptyHomeAction.Settings -> openSystemSettings()
            null -> Unit
        }
    }

    fun saveReorder() {
        val newOrder = mergedOrderAfterReorder(settings.order, apps, catalog)
        settings.order = newOrder
        catalog = orderedApps(catalog, newOrder)
        hiddenPackages = settings.hiddenPackages
        apps = homeApps(catalog, visibleSelection, hiddenPackages)
        original = null
        showToast("הסדר נשמר")
    }

    fun applyWallpaper(index: Int) {
        val wallpaper = Wallpapers.all.getOrNull(index) ?: return
        if (!selectBundledWallpaper(settings, wallpaper.id, personalController)) {
            showToast("לא ניתן לעדכן את הרקע — הפרופיל לא נשמר")
            return
        }
        saved = index
        selected = index
        personalReloadTick++
        showToast(context.getString(R.string.toast_applied, wallpaper.title))
    }

    fun launch(app: AppEntry): Boolean {
        return if (appsRepository.launch(app)) {
            recent = listOf(app.packageName) + (recent - app.packageName)
            settings.recent = recent
            switching = false
            true
        } else {
            showToast(context.getString(R.string.toast_app_missing, app.label))
            false
        }
    }

    fun openStorageSettings() {
        val intent = Intent(AndroidSettings.ACTION_INTERNAL_STORAGE_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val fallback = Intent(AndroidSettings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching {
            context.startActivity(
                if (intent.resolveActivity(context.packageManager) != null) intent else fallback
            )
        }
    }

    fun activateCard(index: Int) {
        when (index) {
            0 -> openPicker(fromPanel = true)
            WALLPAPER_CARD_INDEX -> {
                panelOpen = false
                selected = saved
                zone = Zone.Rail
            }
            PROFILE_CARD_INDEX -> openProfile()
            PAIRING_CARD_INDEX -> openPairing()
            UPDATES_CARD_INDEX -> openUpdates()
            ABOUT_CARD_INDEX -> {
                panelOpen = false
                aboutEntry = AboutEntry.RemoteTest
                overlay = Overlay.About
            }
            else -> Unit
        }
    }

    fun toggleMotion() {
        motion = !motion
        settings.motionEnabled = motion
        showToast(if (motion) "תנועת רקע פעילה" else "תנועת רקע כבויה")
    }

    val remoteHomeActions = object : RemoteHomeActions {
        override fun moveLeft() {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            if (zone == Zone.Dock && body is HomeBody.Apps && apps.isNotEmpty()) {
                // Physical left is index + 1 in the RTL Home, exactly like the physical key.
                move((dockIndex + 1).coerceAtMost(apps.lastIndex))
            }
        }

        override fun moveRight() {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            if (zone == Zone.Dock && body is HomeBody.Apps && apps.isNotEmpty()) {
                move((dockIndex - 1).coerceAtLeast(0))
            }
        }

        override fun moveUp() {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            // Top row deliberately does nothing: remote up never opens Control Center.
            if (zone == Zone.Dock && body is HomeBody.Apps && dockIndex >= Columns && apps.isNotEmpty()) {
                move(moveRow(dockIndex, -1, apps.size))
            }
        }

        override fun moveDown() {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            if (zone == Zone.Dock && body is HomeBody.Apps && apps.isNotEmpty()) {
                move(moveRow(dockIndex, 1, apps.size))
            }
        }

        override fun select() {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            if (zone == Zone.Dock && body is HomeBody.Apps) {
                val app = apps.getOrNull(dockIndex) ?: return
                if (!remoteHomeAllowedApp(app)) return
                launch(app)
            }
        }

        override fun back() {
            ensureRemoteHomeActive()
            // Short Back in the normal dock, with no long-press timer or switcher.
            if (zone == Zone.Dock && original == null) dockIndex = 0
        }

        override fun openVisibleApp(packageId: String): Boolean {
            ensureRemoteHomeActive()
            val body = currentHomeBody()
            if (zone != Zone.Dock || body !is HomeBody.Apps) return false
            val app = apps.firstOrNull { it.packageName == packageId } ?: return false
            if (!remoteHomeAllowedApp(app)) return false
            return launch(app)
        }

        override fun applyNicknameDraft(focusId: String, text: String): Boolean {
            if (overlay != Overlay.Profile || profileFocusId != focusId) return false
            if (!homeResumed || !rootFocused || !windowFocused || pairingApprovalActive ||
                guestApproval != null || playerOverlay != null ||
                transferGuestApproval != null || transferState.displaying ||
                screenshotApprovalAwaiting || videoGuestApproval != null || videoState.active
            ) {
                return false
            }
            if (buildRemoteHomeState().localField?.focusId != focusId) return false
            val sanitized = sanitizeNicknameDraft(text)
            if (buildRemoteHomeState().localField?.focusId != focusId) return false
            profileDraft = sanitized
            return true
        }
    }

    val pairingHomeHooks = RemoteHomePairingHooks(
        onApprovalOpened = {
            if (overlay == Overlay.Pairing) {
                // Synchronously block/clear before the pairing modal can accept a physical key.
                remoteRegistrationSlot.notifyLocalApprovalModalOpened(LocalApprovalKind.PAIRING)
                pairingApprovalActive = true
                remoteRegistrationSlot.update(buildRemoteHomeState())
            }
        },
        onApprovalClosed = { outcome ->
            if (pairingApprovalActive) {
                pairingApprovalActive = false
                remoteRegistrationSlot.update(buildRemoteHomeState())
                remoteRegistrationSlot.notifyLocalApprovalModalClosed(LocalApprovalKind.PAIRING, outcome)
            }
        },
        onStatusChanged = { paired, roomName ->
            remoteRuntime?.onPairingStatusChanged(paired, roomName)
            val next = if (paired) roomName.orEmpty() else ""
            if (next != pairingRoomName) {
                pairingRoomName = next
                remoteRegistrationSlot.update(buildRemoteHomeState())
            }
        },
    )

    DisposableEffect(Unit) {
        val registration = RemoteHomeRegistry.register(
            actions = remoteHomeActions,
            executor = AndroidMainThreadRemoteHomeExecutor(),
            initialState = buildRemoteHomeState(),
        )
        remoteRegistrationSlot.attach(registration)
        onDispose {
            remoteRegistrationSlot.detach(registration)
            registration.close()
        }
    }

    SideEffect {
        remoteRegistrationSlot.update(buildRemoteHomeState())
    }

    LaunchedEffect(runtimeStatus.paired, runtimeStatus.roomName) {
        val next = if (runtimeStatus.paired) runtimeStatus.roomName else ""
        if (next != pairingRoomName) {
            pairingRoomName = next
            remoteRegistrationSlot.update(buildRemoteHomeState())
        }
    }

    LaunchedEffect(profileChange?.eventId) {
        val change = profileChange ?: return@LaunchedEffect
        applyRestoredProfile(change.snapshot)
        if (change.snapshot.roomName.isNotBlank() && pairingRoomName != change.snapshot.roomName) {
            pairingRoomName = change.snapshot.roomName
            remoteRegistrationSlot.update(buildRemoteHomeState())
        }
    }

    LaunchedEffect(
        overlay,
        homeResumed,
        rootFocused,
        windowFocused,
        localFieldResetEpoch,
        pairingApprovalActive,
        guestApproval,
        playerOverlay,
        transferGuestApproval,
        transferState.displaying,
        screenshotApprovalAwaiting,
        videoGuestApproval,
        videoState.active,
        runtimeStatus.paired,
        runtimeStatus.available,
        runtimeStatus.socketState,
        runtimeStatus.roomName,
    ) {
        val canFocus = overlay == Overlay.Profile &&
            homeResumed &&
            rootFocused &&
            windowFocused &&
            !pairingApprovalActive &&
            guestApproval == null &&
            playerOverlay == null &&
            transferGuestApproval == null &&
            !transferState.displaying &&
            !screenshotApprovalAwaiting &&
            videoGuestApproval == null &&
            !videoState.active &&
            runtimeStatus.paired &&
            runtimeStatus.available
        if (canFocus) {
            val binding = listOf(
                runtimeStatus.roomName,
                runtimeStatus.socketState.name,
                runtimeStatus.available.toString(),
                localFieldResetEpoch.toString(),
            ).joinToString("|")
            if (profileFocusBinding != binding || profileFocusId == null) {
                profileFocusBinding = binding
                profileFocusId = newLocalFieldFocusId()
            }
        } else {
            profileFocusBinding = null
            profileFocusId = null
        }
    }

    // A screenshot approval must never include the private nickname editor:
    // dismiss/blur it before the modal can show and require a fresh focusId
    // when the editor is opened again after the modal closes.
    LaunchedEffect(screenshotApprovalAwaiting) {
        if (screenshotApprovalAwaiting) {
            profileFocusBinding = null
            profileFocusId = null
            if (overlay == Overlay.Profile) {
                overlay = Overlay.None
                panelOpen = false
                profileDraft = nickname
            }
        }
    }

    var transferGuestPromptTracked by remember { mutableStateOf(false) }
    val currentTransferGuestPrompt = transferGuestApproval
    LaunchedEffect(currentTransferGuestPrompt?.requestId) {
        if (currentTransferGuestPrompt != null) {
            transferGuestPromptTracked = true
            remoteRegistrationSlot.notifyLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_GUEST)
        } else if (transferGuestPromptTracked) {
            transferGuestPromptTracked = false
            remoteRegistrationSlot.notifyLocalApprovalModalClosed(LocalApprovalKind.TRANSFER_GUEST, "dismissed")
        }
    }

    var videoGuestPromptTracked by remember { mutableStateOf(false) }
    val currentVideoGuestPrompt = videoGuestApproval
    val videoGuestPromptKey = currentVideoGuestPrompt?.requestId
        ?: videoState.takeIf { it.needsGuestApproval }?.transferId
    LaunchedEffect(videoGuestPromptKey) {
        if (videoGuestPromptKey != null) {
            videoGuestPromptTracked = true
            remoteRegistrationSlot.notifyLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_VIDEO_GUEST)
        } else if (videoGuestPromptTracked) {
            videoGuestPromptTracked = false
            remoteRegistrationSlot.notifyLocalApprovalModalClosed(
                LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                "dismissed",
            )
        }
    }

    DisposableEffect(context) {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addDataScheme("package")
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(receiverContext: Context?, intent: Intent?) {
                refreshApps(force = true)
            }
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(
                context,
                receiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            true
        }.getOrDefault(false)
        onDispose {
            if (registered) runCatching { context.unregisterReceiver(receiver) }
        }
    }

    LaunchedEffect(choosing, switching, overlay, panelOpen, remoteTest, backupOpen) {
        cancelOkLongPress()
    }
    LaunchedEffect(backupOpen) {
        if (backupOpen) {
            backJob?.cancel()
            backJob = null
            backHeld = true
            cancelOkLongPress()
        }
    }
    LaunchedEffect(zone) {
        if (zone == Zone.Rail && thumbs.isEmpty()) {
            thumbs = Wallpapers.all.map { imageStore.thumb(it.thumb)?.asImageBitmap() }
        }
    }
    LaunchedEffect(Unit) {
        snapshot = withContext(Dispatchers.IO) { metrics.snapshot() }
    }

    LaunchedEffect(toastTick) {
        if (toast == null) return@LaunchedEffect
        delay(Motion.APPLY_TOAST_MS)
        toast = null
    }

    // Live numbers only while the panel is on screen.
    LaunchedEffect(panelOpen) {
        if (!panelOpen) return@LaunchedEffect
        while (true) {
            snapshot = withContext(Dispatchers.IO) { metrics.snapshot() }
            delay(2_000)
        }
    }

    val personalRoomIdentityKey = PersonalWallpaperHomeIdentity.roomId(
        runtimeStatus.paired,
        runtimeStatus.roomName,
    )
    val personalTransferLifecycleKey = listOf(
        transferState.phase.name,
        transferState.transferId.orEmpty(),
        transferState.generation.toString(),
        transferState.requesterRole?.name.orEmpty(),
        transferState.displaying.toString(),
    ).joinToString("|")
    LaunchedEffect(personalRoomIdentityKey, runtimeStatus.paired, personalTransferLifecycleKey) {
        syncPersonalLifecycle()
    }

    LaunchedEffect(personalReloadTick) {
        var pending: PersonalWallpaperHomeUiState? = null
        try {
            val loaded = withContext(Dispatchers.IO) {
                if (personalRecoveryStarted.compareAndSet(false, true)) {
                    runCatching { personalController.recover() }
                }
                val bundledId = runCatching { settings.wallpaperId }
                    .getOrElse { Wallpapers.all[Wallpapers.DEFAULT_INDEX].id }
                personalHomeLoader.load(bundledId).also { pending = it }
            }
            pending = null
            personalHomeWallpaper = replacePersonalWallpaperHomeState(
                personalHomeWallpaper,
                loaded,
            )
        } catch (cancelled: CancellationException) {
            pending?.releaseHomeImage()
            throw cancelled
        } catch (_: Exception) {
            val bundledId = runCatching { settings.wallpaperId }
                .getOrElse { Wallpapers.all[Wallpapers.DEFAULT_INDEX].id }
            personalHomeWallpaper = replacePersonalWallpaperHomeState(
                personalHomeWallpaper,
                PersonalWallpaperHomeUiState.BundledFallback(
                    bundledId,
                    PersonalWallpaperFailure.STORAGE_FAILED,
                ),
            )
        }
    }

    DisposableEffect(personalController) {
        onDispose {
            val currentM1 = personalM1State
            if (!(currentM1 is PersonalWallpaperM1UiState.Previewing && currentM1.saving)) {
                personalM1Job?.cancel()
            }
            personalM1Job = null
            if (currentM1 is PersonalWallpaperM1UiState.Previewing && !currentM1.saving) {
                runCatching { personalController.cancelPreview(currentM1.preview, currentM1.owner) }
            }
            personalPreviewImage?.let { image -> runCatching { image.recycle() } }
            personalPreviewImage = null
            personalHomeWallpaper.releaseHomeImage()
            personalController.onLifecycleChanged()
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                homeResumed = true
                syncPersonalLifecycle()
                resumeTick++
                remoteRegistrationSlot.update(buildRemoteHomeState())
                if (homeShouldHandleInput(backupOpen)) {
                    if (overlay != Overlay.Updates) {
                        if (overlay != Overlay.Pairing) {
                            refreshApps()
                            runCatching { focusRequester.requestFocus() }
                        }
                    }
                }
            } else if (event == Lifecycle.Event.ON_PAUSE || event == Lifecycle.Event.ON_STOP) {
                homeResumed = false
                syncPersonalLifecycle()
                profileFocusBinding = null
                profileFocusId = null
                backJob?.cancel()
                backHeld = true
                cancelOkLongPress()
                remoteRegistrationSlot.update(buildRemoteHomeState())
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
        refreshApps(force = true)
        withFrameNanos { }
        (view.context as? Activity)?.reportFullyDrawn()
    }

    val maxIndex = Wallpapers.all.lastIndex
    val shortPairingStatus = when {
        !runtimeStatus.paired -> "לא מחובר"
        runtimeStatus.available -> runtimeStatus.roomName.ifBlank { pairingRoomName }
            .let { if (it.isBlank()) "מחובר" else "$it · מחובר" }
        else -> "אין חיבור כרגע"
    }
    val updatesPort = remember(context) {
        runCatching {
            io.github.davidrotner.masach.ui.updates.UpdatesProcessRegistry
                .bind(context, context as? Activity).port
        }.getOrNull()
    }
    var updatesBriefState by remember { mutableStateOf(io.github.davidrotner.masach.ui.updates.updatesBrief(null)) }
    LaunchedEffect(panelOpen, overlay) {
        if (panelOpen) {
            updatesBriefState = io.github.davidrotner.masach.ui.updates.updatesBrief(
                runCatching { updatesPort?.currentSnapshot() }.getOrNull()
            )
            if (thumbs.isEmpty()) {
                thumbs = withContext(Dispatchers.IO) {
                    Wallpapers.all.map { imageStore.thumb(it.thumb)?.asImageBitmap() }
                }
            }
        }
    }
    val installedCatalogPackages = remember(catalog) { launcherInstalledPackages(catalog) }
    val controlCards = remember(snapshot, motion, apps.size, nickname) {
        homeControlCards(snapshot, motion, apps.size, nickname)
    }

    Box(
        Modifier
            .fillMaxSize()
            .focusRequester(focusRequester)
            .onFocusChanged { focusState ->
                val changed = rootFocused != focusState.isFocused
                rootFocused = focusState.isFocused
                if (!focusState.isFocused) {
                    cancelOkLongPress()
                    profileFocusBinding = null
                    profileFocusId = null
                }
                if (changed) remoteRegistrationSlot.update(buildRemoteHomeState())
            }
            .focusable()
            .onPreviewKeyEvent { event ->
                if (videoGuestPromptActive) {
                    videoGuestPhysicalEvent(
                        event.key,
                        event.type,
                        event.nativeKeyEvent.repeatCount,
                    )?.let { physical ->
                        remoteRuntime?.onPhysicalRemoteVideoGuestEvent(physical)
                    }
                    return@onPreviewKeyEvent true
                }
                if (videoState.active) {
                    val action = videoPlayerPhysicalAction(
                        event.key,
                        event.type,
                        event.nativeKeyEvent.repeatCount,
                    )
                    if (action == VideoPhysicalAction.STOP) {
                        remoteRuntime?.onPhysicalRemoteVideoStop()
                    } else if (action != null) {
                        remoteRuntime?.onPhysicalRemoteVideoKey(action.toRemoteKey())
                    }
                    return@onPreviewKeyEvent true
                }
                val m1State = personalM1State
                if (m1State is PersonalWallpaperM1UiState.Previewing) {
                    val latestTransfer = remoteRuntime?.transferState?.value ?: transferState
                    if (!m1State.source.matches(latestTransfer) ||
                        personalLifecycle.activeOwnerContext() != m1State.owner
                    ) {
                        clearPersonalM1Ui(cancelPreview = true)
                        showToast(
                            personalWallpaperFailureMessage(
                                PersonalWallpaperFailure.LIFECYCLE_CHANGED,
                            ),
                        )
                        return@onPreviewKeyEvent true
                    }
                    if (event.type == KeyEventType.KeyUp) personalM1OpeningHeld = false
                    val input = PersonalWallpaperKeyInput(
                        key = personalWallpaperPhysicalKey(event.key),
                        isDown = event.type == KeyEventType.KeyDown,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        isLongPress = event.nativeKeyEvent.isLongPress,
                    )
                    when (val outcome = handlePersonalWallpaperM1Key(m1State, input)) {
                        is PersonalWallpaperM1KeyOutcome.Updated -> {
                            personalM1State = outcome.state
                        }
                        PersonalWallpaperM1KeyOutcome.CancelPreview -> {
                            clearPersonalM1Ui(cancelPreview = true)
                        }
                        PersonalWallpaperM1KeyOutcome.ConfirmSave -> {
                            confirmPersonalWallpaperPreview(m1State)
                        }
                        PersonalWallpaperM1KeyOutcome.CancelPreparing,
                        PersonalWallpaperM1KeyOutcome.Consumed,
                        -> Unit
                    }
                    return@onPreviewKeyEvent true
                }
                if (m1State is PersonalWallpaperM1UiState.Preparing) {
                    if (event.type == KeyEventType.KeyUp) personalM1OpeningHeld = false
                    val input = PersonalWallpaperKeyInput(
                        key = personalWallpaperPhysicalKey(event.key),
                        isDown = event.type == KeyEventType.KeyDown,
                        repeatCount = event.nativeKeyEvent.repeatCount,
                        isLongPress = event.nativeKeyEvent.isLongPress,
                    )
                    if (handlePersonalWallpaperM1Key(m1State, input) ==
                        PersonalWallpaperM1KeyOutcome.CancelPreparing
                    ) {
                        clearPersonalM1Ui(cancelPreview = true)
                    }
                    return@onPreviewKeyEvent true
                }
                if (transferState.displaying) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        when {
                            event.key == Key.Back || event.key == Key.Escape -> {
                                if (!event.nativeKeyEvent.isLongPress) {
                                    remoteRuntime?.onPhysicalRemoteTransferStop()
                                }
                            }
                            event.key == Key.DirectionCenter || event.key == Key.Enter ||
                                event.key == Key.NumPadEnter -> {
                                if (!event.nativeKeyEvent.isLongPress) {
                                    val source = PersonalWallpaperM1Source.fromState(transferState)
                                    if (source != null && personalM1State is PersonalWallpaperM1UiState.Idle) {
                                        personalM1OpeningHeld = true
                                        startPersonalWallpaperPreview(source)
                                    }
                                }
                            }
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                val pendingTransferGuest = transferGuestApproval
                if (pendingTransferGuest != null) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        when (event.key) {
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                                remoteRuntime?.onPhysicalRemoteTransferEvent(
                                    pendingTransferGuest.requestId,
                                    PhysicalRemoteEvent.OK,
                                )
                            Key.Back, Key.Escape ->
                                remoteRuntime?.onPhysicalRemoteTransferEvent(
                                    pendingTransferGuest.requestId,
                                    PhysicalRemoteEvent.BACK,
                                )
                            else -> Unit
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (screenshotUi is ScreenshotUiState.AwaitingApproval) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        when (event.key) {
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                                remoteRuntime?.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
                            Key.Back, Key.Escape ->
                                remoteRuntime?.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK)
                            else -> Unit
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (guestApproval != null) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        when (event.key) {
                            Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                                remoteRuntime?.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
                            Key.Back, Key.Escape ->
                                remoteRuntime?.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK)
                            else -> Unit
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (playerOverlay != null) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0 &&
                        (event.key == Key.Back || event.key == Key.Escape)
                    ) {
                        remoteRuntime?.stopLocalPlayback()
                    }
                    return@onPreviewKeyEvent true
                }
                if (!homeShouldHandleInput(backupOpen)) return@onPreviewKeyEvent false
                if (overlay == Overlay.Updates) return@onPreviewKeyEvent false
                if (overlay == Overlay.Pairing) return@onPreviewKeyEvent false
                val isOkKey = event.key == Key.DirectionCenter || event.key == Key.Enter ||
                    event.key == Key.NumPadEnter
                val homeMode = !choosing && !switching && overlay == Overlay.None &&
                    !panelOpen && !remoteTest && !backupOpen
                if (!isOkKey || (event.type == KeyEventType.KeyDown && !homeMode)) {
                    cancelOkLongPress()
                }
                val back = event.key == Key.Back || event.key == Key.Escape
                if (choosing) {
                    if (event.type == KeyEventType.KeyDown) {
                        when (event.key) {
                            Key.DirectionLeft -> pickerFocus = movePickerFocus(pickerFocus, catalog.size, NavDirection.Left)
                            Key.DirectionRight -> pickerFocus = movePickerFocus(pickerFocus, catalog.size, NavDirection.Right)
                            Key.DirectionUp -> pickerFocus = movePickerFocus(pickerFocus, catalog.size, NavDirection.Up)
                            Key.DirectionDown -> pickerFocus = movePickerFocus(pickerFocus, catalog.size, NavDirection.Down)
                            Key.Back, Key.Escape -> if (event.nativeKeyEvent.repeatCount == 0) {
                                backJob = null
                                cancelPicker()
                            }
                            Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> if (event.nativeKeyEvent.repeatCount == 0) {
                                activatePickerFocus()
                            }
                            else -> return@onPreviewKeyEvent false
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (switching) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        val pos = switchIndex.coerceIn(0, tasks.lastIndex.coerceAtLeast(0))
                        when (event.key) {
                            Key.Back, Key.Escape -> {
                                backJob = null
                                switching = false
                            }
                            Key.DirectionUp -> switchIndex = (pos - 1).coerceAtLeast(0)
                            Key.DirectionDown -> if (pos < tasks.lastIndex) switchIndex = pos + 1
                            Key.DirectionLeft -> taskAction = (taskAction + 1).coerceAtMost(actions.lastIndex)
                            Key.DirectionRight -> taskAction = (taskAction - 1).coerceAtLeast(0)
                            Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> tasks.getOrNull(pos)?.let { app ->
                                if (taskAction == 0) launch(app)
                                else if (taskAction < actions.lastIndex) {
                                    if (app.systemSettings) showToast("הגדרות המערכת מוגנות")
                                    else runCatching {
                                        context.getSystemService(android.app.ActivityManager::class.java)
                                            .killBackgroundProcesses(app.packageName)
                                    }.onSuccess {
                                        recent = recent - app.packageName
                                        settings.recent = settings.recent - app.packageName
                                        running = running - app.packageName
                                        taskAction = 0
                                        showToast("נשלחה בקשת סגירה ל־${app.label}")
                                    }.onFailure { showToast("הסגירה לא התאפשרה. אפשר לעבור להגדרות") }
                                }
                                else runCatching {
                                    context.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        android.net.Uri.parse("package:" + app.packageName)))
                                }.onFailure { showToast("לא ניתן לפתוח את הגדרות האפליקציה") }
                            }
                            else -> return@onPreviewKeyEvent false
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (overlay != Overlay.None) {
                    if (event.type == KeyEventType.KeyDown) {
                        val first = event.nativeKeyEvent.repeatCount == 0
                        when (overlay) {
                            Overlay.Profile -> when (event.key) {
                                Key.DirectionLeft -> {
                                    val rtl = if (profileFocus.row == KeyboardRows) true
                                    else profileLayout == KeyboardLayout.Hebrew
                                    profileFocus = moveGridFocus(
                                        profileFocus,
                                        keyboardRowSizes(profileLayout),
                                        NavDirection.Left,
                                        rtl,
                                    )
                                }
                                Key.DirectionRight -> {
                                    val rtl = if (profileFocus.row == KeyboardRows) true
                                    else profileLayout == KeyboardLayout.Hebrew
                                    profileFocus = moveGridFocus(
                                        profileFocus,
                                        keyboardRowSizes(profileLayout),
                                        NavDirection.Right,
                                        rtl,
                                    )
                                }
                                Key.DirectionUp -> profileFocus = moveGridFocus(
                                    profileFocus,
                                    keyboardRowSizes(profileLayout),
                                    NavDirection.Up,
                                    rtl = true,
                                )
                                Key.DirectionDown -> profileFocus = moveGridFocus(
                                    profileFocus,
                                    keyboardRowSizes(profileLayout),
                                    NavDirection.Down,
                                    rtl = true,
                                )
                                Key.Enter, Key.NumPadEnter, Key.DirectionCenter ->
                                    if (first) pressProfileKey()
                                Key.Back, Key.Escape -> if (first) cancelProfile(cancelNicknameEdit(nickname).draft)
                                else -> Unit
                            }
                            Overlay.About -> when (event.key) {
                                Key.DirectionUp -> if (first) {
                                    aboutEntry = AboutEntry.entries[(aboutEntry.ordinal - 1).coerceAtLeast(0)]
                                }
                                Key.DirectionDown -> if (first) {
                                    aboutEntry = AboutEntry.entries[(aboutEntry.ordinal + 1).coerceAtMost(AboutEntry.entries.lastIndex)]
                                }
                                Key.DirectionLeft -> if (first) {
                                    aboutEntry = moveAboutEntryFocus(aboutEntry, NavDirection.Left)
                                }
                                Key.DirectionRight -> if (first) {
                                    aboutEntry = moveAboutEntryFocus(aboutEntry, NavDirection.Right)
                                }
                                Key.Enter, Key.NumPadEnter, Key.DirectionCenter -> if (first) {
                                    when (aboutEntry) {
                                        AboutEntry.Credits -> openCredits()
                                        AboutEntry.Motion -> toggleMotion()
                                        AboutEntry.RemoteTest -> {
                                            overlay = Overlay.None
                                            remoteTestFromAbout = true
                                            remoteTest = true
                                            lastKey = ""
                                            lastCode = -1
                                            lastScan = -1
                                        }
                                    }
                                }
                                Key.Back, Key.Escape -> if (first) {
                                    overlay = Overlay.None
                                    panelOpen = true
                                    panelIndex = ABOUT_CARD_INDEX
                                    scope.launch {
                                        withFrameNanos { }
                                        if (overlay == Overlay.None && panelOpen) {
                                            runCatching { focusRequester.requestFocus() }
                                        }
                                    }
                                }
                                else -> Unit
                            }
                            Overlay.Credits -> when (event.key) {
                                Key.DirectionLeft -> if (first && creditsTab < CREDITS_TABS.lastIndex) {
                                    creditsTab++
                                }
                                Key.DirectionRight -> if (first && creditsTab > 0) {
                                    creditsTab--
                                }
                                Key.DirectionUp -> scope.launch {
                                    creditsScroll.scrollTo((creditsScroll.value - creditsScrollStep).coerceAtLeast(0))
                                }
                                Key.DirectionDown -> scope.launch {
                                    creditsScroll.scrollTo(
                                        (creditsScroll.value + creditsScrollStep).coerceAtMost(creditsScroll.maxValue)
                                    )
                                }
                                Key.Enter, Key.NumPadEnter, Key.DirectionCenter ->
                                    if (first && creditsTab == 0) openRepository()
                                Key.Back, Key.Escape -> if (first) {
                                    creditsTab = 0
                                    aboutEntry = AboutEntry.Credits
                                    overlay = Overlay.About
                                }
                                else -> Unit
                            }
                            Overlay.Updates -> Unit
                            Overlay.Pairing -> Unit
                            Overlay.None -> Unit
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (back && !panelOpen && !remoteTest) {
                    if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.repeatCount == 0) {
                        backHeld = false
                        backJob?.cancel()
                        backJob = scope.launch {
                            delay(LONG_PRESS_MS)
                            openSwitcher()
                        }
                    } else if (event.type == KeyEventType.KeyDown && event.nativeKeyEvent.isLongPress) {
                        backJob?.cancel()
                        openSwitcher()
                    } else if (event.type == KeyEventType.KeyUp && backJob != null) {
                        backJob?.cancel()
                        backJob = null
                        if (!backHeld) {
                            val before = original
                            if (before != null) {
                                dockIndex = reorderCancelFocus(before, apps, dockIndex)
                                apps = before
                                original = null
                            } else if (zone == Zone.Rail) {
                                selected = saved
                                zone = Zone.Dock
                            } else dockIndex = 0
                        }
                    }
                    return@onPreviewKeyEvent true
                }
                if (event.type == KeyEventType.KeyUp) {
                    if (isOkKey) {
                        val (next, decision) = okPress.onOkUp(
                            now = android.os.SystemClock.elapsedRealtime(),
                            currentTarget = currentOkTarget(),
                        )
                        okLongJob?.cancel()
                        okLongJob = null
                        okPress = next
                        if (decision is OkUpDecision.Activate) {
                            val target = decision.target
                            if (target.reordering) {
                                saveReorder()
                            } else if (target.zone == Zone.Rail) {
                                applyWallpaper(selected)
                                zone = Zone.Dock
                            } else {
                                when (val body = currentHomeBody()) {
                                    is HomeBody.EmptySelection -> activateEmptyAction(target.dockIndex)
                                    HomeBody.Error -> refreshApps(force = true)
                                    is HomeBody.Apps -> apps.getOrNull(target.dockIndex)?.let(::launch)
                                    HomeBody.Loading, HomeBody.EmptyAll -> Unit
                                }
                            }
                        }
                        return@onPreviewKeyEvent true
                    }
                    return@onPreviewKeyEvent false
                }
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false

                // 1. Remote inspector swallows everything except Back.
                if (remoteTest) {
                    if (event.key == Key.Back || event.key == Key.Escape) {
                        remoteTest = false
                        if (remoteTestFromAbout) {
                            remoteTestFromAbout = false
                            aboutEntry = AboutEntry.RemoteTest
                            overlay = Overlay.About
                        }
                    } else {
                        lastKey = android.view.KeyEvent.keyCodeToString(event.nativeKeyEvent.keyCode).removePrefix("KEYCODE_")
                        lastCode = event.nativeKeyEvent.keyCode
                        lastScan = event.nativeKeyEvent.scanCode
                    }
                    return@onPreviewKeyEvent true
                }

                // 2. Control centre.
                if (panelOpen) {
                    when (event.key) {
                        Key.DirectionLeft -> panelIndex = moveGridIndex(
                            panelIndex, ControlCardCount, ControlColumns, NavDirection.Left
                        )
                        Key.DirectionRight -> panelIndex = moveGridIndex(
                            panelIndex, ControlCardCount, ControlColumns, NavDirection.Right
                        )
                        Key.DirectionUp -> panelIndex = moveGridIndex(
                            panelIndex, ControlCardCount, ControlColumns, NavDirection.Up
                        )
                        Key.DirectionDown -> panelIndex = moveGridIndex(
                            panelIndex, ControlCardCount, ControlColumns, NavDirection.Down
                        )
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter ->
                            if (event.nativeKeyEvent.repeatCount == 0) {
                                activateCard(panelIndex)
                            }
                        Key.Back, Key.Escape, Key.Menu ->
                            if (event.nativeKeyEvent.repeatCount == 0) panelOpen = false
                        else -> Unit
                    }
                    return@onPreviewKeyEvent true
                }

                // 3. Home.
                val body = currentHomeBody()
                when (event.key) {
                    Key.DirectionLeft -> {
                        when {
                            zone == Zone.Rail -> selected = (selected + 1).coerceAtMost(maxIndex)
                            body is HomeBody.EmptySelection -> {
                                dockIndex = moveEmptyActionFocus(
                                    dockIndex, body.actions.size, NavDirection.Left
                                )
                            }
                            apps.isNotEmpty() -> move((dockIndex + 1).coerceAtMost(apps.lastIndex))
                        }
                        true
                    }

                    Key.DirectionRight -> {
                        when {
                            zone == Zone.Rail -> selected = (selected - 1).coerceAtLeast(0)
                            body is HomeBody.EmptySelection -> {
                                dockIndex = moveEmptyActionFocus(
                                    dockIndex, body.actions.size, NavDirection.Right
                                )
                            }
                            apps.isNotEmpty() -> move((dockIndex - 1).coerceAtLeast(0))
                        }
                        true
                    }

                    Key.DirectionUp -> {
                        if (zone == Zone.Dock && dockIndex < Columns && original == null) {
                            panelOpen = true
                            panelIndex = 0
                        } else if (zone == Zone.Dock && body is HomeBody.Apps) {
                            move(moveRow(dockIndex, -1, apps.size))
                        }
                        true
                    }

                    Key.DirectionDown -> {
                        if (zone == Zone.Dock && body is HomeBody.Apps) {
                            move(moveRow(dockIndex, 1, apps.size))
                        }
                        true
                    }

                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        // Some remotes flag the hold instead of repeating; honour both once.
                        val (next, decision) = okPress.onOkDown(
                            now = android.os.SystemClock.elapsedRealtime(),
                            repeatCount = event.nativeKeyEvent.repeatCount,
                            isLongPress = event.nativeKeyEvent.isLongPress,
                            target = currentOkTarget(),
                        )
                        okPress = next
                        when (decision) {
                            OkDownDecision.Schedule -> {
                                okLongJob?.cancel()
                                val serial = next.serial
                                okLongJob = scope.launch {
                                    delay(LONG_PRESS_MS)
                                    val result = okPress.onOkTimer(serial, currentOkTarget())
                                    okPress = result.state
                                    okLongJob = null
                                    if (result.fire) holdOk()
                                }
                            }
                            OkDownDecision.FireLongPress -> {
                                okLongJob?.cancel()
                                okLongJob = null
                                holdOk()
                            }
                            OkDownDecision.None -> Unit
                        }
                        true
                    }

                    Key.Menu -> {
                        if (original != null) return@onPreviewKeyEvent true
                        panelIndex = 0
                        panelOpen = true
                        true
                    }

                    else -> false
                }
            }
    ) {
        AppScene(
            body = currentHomeBody(),
            focus = focusIndex,
            imageStore = imageStore,
            selected = selected,
            motion = motion,
            zone = zone,
            personalWallpaper = personalHomeWallpaper,
        )

        Brand(
            nickname = nickname,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = d.px(100f), top = d.px(70f))
        )
        ClockBlock(
            Modifier
                .align(Alignment.TopEnd)
                .padding(end = d.px(94f), top = d.px(73f))
        )

        if (zone == Zone.Rail) {
            val wallpaper = Wallpapers.all[selected]
            Hero(
                title = wallpaper.title,
                subtitle = wallpaper.subtitle,
                isCurrent = selected == saved,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(start = d.px(100f), top = d.px(204f))
                    .width(d.px(610f)),
            )

            WallpaperRail(
                thumbs = thumbs,
                selected = selected,
                focused = zone == Zone.Rail,
                applied = saved,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
                    .padding(top = d.px(503f))
                    .padding(horizontal = d.px(104f))
                    .height(d.px(215f)),
            )

            PageDots(
                selected = selected,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = d.px(763f)),
            )

        }

        HintBar(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = d.px(106f), bottom = d.px(61f))
        )
        if (original != null) {
            Toast("סידור  ·  חצים להזזה  ·  OK לשמירה  ·  חזרה לביטול",
                Modifier.align(Alignment.TopCenter).padding(top = d.px(158f)))
        }
        val personalFallbackFailure =
            (personalHomeWallpaper as? PersonalWallpaperHomeUiState.BundledFallback)?.failure
        if (personalFallbackFailure != null) {
            PersonalWallpaperFailureBanner(
                failure = personalFallbackFailure,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = d.px(158f)),
            )
        }
        LaunchedEffect(saved) {
            screenBackdrop = imageStore.blurred(Wallpapers.all[saved].background)?.asImageBitmap()
        }
        CompositionLocalProvider(LocalScreenBackdrop provides screenBackdrop) {
        if (switching) TaskScreen(tasks, running, switchIndex, taskAction)
        if (choosing) AppPicker(catalog, pickerState, pickerFocus)

        SettingsPanel(
            visible = panelOpen && !remoteTest && !backupOpen && overlay == Overlay.None,
            focusedIndex = panelIndex,
            preview = SettingsPreview(
                apps = apps,
                hiddenCount = (catalog.size - apps.size).coerceAtLeast(0),
                wallpaperIndex = saved,
                thumbs = thumbs,
                greeting = io.github.davidrotner.masach.util.HebrewDate.greeting(
                    java.time.LocalTime.now().hour,
                    nickname.ifBlank { null },
                ),
                nicknameSet = nickname.isNotBlank(),
                phoneStatus = shortPairingStatus,
                phoneConnected = runtimeStatus.paired && runtimeStatus.available,
                updates = updatesBriefState,
                versionName = BuildConfig.VERSION_NAME,
            ),
        )

        RemoteTestOverlay(
            visible = remoteTest && !backupOpen && overlay == Overlay.None,
            lastKey = lastKey,
            lastCode = lastCode,
            lastScan = lastScan,
        )

        when (overlay) {
            Overlay.About -> AboutOverlay(
                focusedEntry = aboutEntry,
                snapshot = snapshot,
                motionEnabled = motion,
                pairingStatus = shortPairingStatus,
            )
            Overlay.Credits -> CreditsOverlay(creditsTab, creditsScroll)
            Overlay.Profile -> if (!screenshotApprovalAwaiting) {
                NicknameOverlay(profileDraft, profileFocus, profileLayout)
            }
            Overlay.Updates -> UpdatesProcessHostScreen(onClose = { closeUpdates() })
            Overlay.Pairing -> PairingScreen(
                onClose = { closePairing() },
                homeHooks = pairingHomeHooks,
            )
            Overlay.None -> Unit
        }

        toast?.let { message ->
            Toast(
                message = message,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = d.px(244f)),
            )
        }

        if (backupOpen) {
            BackupScreen(
                settings = settings,
                onClose = { closeBackup() },
                onRestored = { snapshot -> applyRestoredProfile(snapshot) },
                storage = backupStorage,
                installedPackages = {
                    backupInstalledPackages(loadState, installedCatalogPackages)
                },
                sourceVersionName = BuildConfig.VERSION_NAME,
                sourceVersionCode = BuildConfig.VERSION_CODE,
                onLocalApprovalModalChanged = { visible ->
                    if (visible) {
                        remoteRuntime?.onLocalApprovalModalOpened(LocalApprovalKind.RESTORE)
                    } else {
                        remoteRuntime?.onLocalApprovalModalClosed(LocalApprovalKind.RESTORE, "dismissed")
                    }
                },
                personalWallpaperConfig = personalBackupConfig,
            )
        }

        (screenshotUi as? ScreenshotUiState.AwaitingApproval)?.let { state ->
            ScreenshotApprovalOverlay(state = state)
        }

        guestApproval?.let { prompt ->
            GuestLinkApprovalOverlay(prompt = prompt)
        }

        transferGuestApproval?.let { prompt ->
            TransferGuestApprovalOverlay(prompt = prompt)
        }

        if (videoGuestPromptActive) {
            VideoTransferGuestApprovalOverlay(
                sizeBytes = videoGuestApproval?.sizeBytes ?: videoState.sizeBytes,
            )
        }

        playerOverlay?.let { overlayPlayer ->
            GuardedFullscreenPlayer(
                player = overlayPlayer.player,
                onPlayerStopped = {},
                modifier = Modifier.fillMaxSize(),
                handleBack = false,
            )
        }

        transferController?.let { controller ->
            TransferFullscreenImage(
                controller = controller,
                onStopped = {},
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (transferState.displaying && personalM1State is PersonalWallpaperM1UiState.Idle &&
            PersonalWallpaperM1Source.fromState(transferState) != null
        ) {
            PersonalWallpaperOwnerActionHint(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = d.px(244f)),
            )
        }
        when (val m1 = personalM1State) {
            is PersonalWallpaperM1UiState.Preparing -> PersonalWallpaperM1PreparingOverlay(
                modifier = Modifier.fillMaxSize(),
            )
            is PersonalWallpaperM1UiState.Previewing -> PersonalWallpaperM1PreviewOverlay(
                state = m1,
                previewImage = personalPreviewImage,
                modifier = Modifier.fillMaxSize(),
            )
            PersonalWallpaperM1UiState.Idle -> Unit
        }

        videoReceiver?.let { receiver ->
            VideoTransferFullscreenPlayer(
                receiver = receiver,
                onStopped = {},
                modifier = Modifier.fillMaxSize(),
            )
        }
         }
    }
}

// Keep focus reads out of HomeContent and AppScene; each changing piece reads
// only what it paints, in its own small scope.
@Composable
private fun BoxScope.AppScene(
    body: HomeBody,
    focus: IntState,
    imageStore: ImageStore,
    selected: Int,
    motion: Boolean,
    zone: Zone,
    personalWallpaper: PersonalWallpaperHomeUiState,
) {
    val d = LocalDesign.current
    val preview = remember { mutableStateOf<Artwork?>(null) }
    val apps = (body as? HomeBody.Apps)?.apps.orEmpty()
    if (zone == Zone.Dock) DockArtworkLoader(apps, focus, preview)
    val personalImage =
        (personalWallpaper as? PersonalWallpaperHomeUiState.Personal)?.image
            as? AndroidPersonalWallpaperHomeImage
    if (zone == Zone.Dock && personalImage != null && !personalImage.isRecycled) {
        PersonalWallpaperBackground(
            image = personalImage,
            modifier = Modifier.fillMaxSize(),
        )
        DockTint(preview)
        Scrim()
    } else if (zone == Zone.Dock && !motion) {
        StaticDockBackground(imageStore, selected, preview)
    } else {
        WallpaperStage(
            index = selected,
            dockFocused = zone == Zone.Dock,
            parallax = (selected - Wallpapers.DEFAULT_INDEX) * 5f,
            motion = motion,
        )
        if (zone == Zone.Dock) DockTint(preview)
        Scrim()
    }
    if (zone == Zone.Dock) AppGrid(body, focus, preview)
    val statusModifier = Modifier
        .align(Alignment.BottomEnd)
        .padding(end = d.px(106f), bottom = d.px(61f))
    if (zone == Zone.Rail) StatusLabel("בחירת רקע", statusModifier)
    else DockStatus(body, focus, statusModifier)
}

// The sole banner loader: preview, tint and header share one decode/cache entry.
@Composable
private fun DockArtworkLoader(
    apps: List<AppEntry>,
    focus: IntState,
    preview: MutableState<Artwork?>,
) {
    val current by remember(apps, focus) { focusedApp(apps, focus) }
    preview.value = current?.let { artwork(it, true) }
}

@Composable
private fun StaticDockBackground(
    imageStore: ImageStore,
    selected: Int,
    preview: State<Artwork?>,
) {
    StaticHome(imageStore, selected, preview.value?.tint ?: Palette.Champagne)
}

@Composable
private fun DockTint(preview: State<Artwork?>) {
    Box(Modifier.fillMaxSize().background(appTint(preview.value?.tint ?: Palette.Champagne)))
}

@Composable
private fun DockStatus(body: HomeBody, focus: IntState, modifier: Modifier = Modifier) {
    val label by remember(body, focus) {
        derivedStateOf(structuralEqualityPolicy()) { homeStatusLabel(body, focus.intValue) }
    }
    StatusLabel(label, modifier)
}
