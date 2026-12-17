package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.PlaybackSnapshot
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus

/**
 * Observable Home-side availability for the later remote socket runtime.
 *
 * [Active] is the only phase in which remote commands may touch Home. The
 * phase is derived from the real Compose Home state: resumed lifecycle, root
 * focus, loaded non-empty allowed visible apps, and no local screen/modal or
 * transition. A generic local Home screen is [Modal] but not an approval
 * modal; only an actual local approval window (currently the pairing physical
 * approval modal) reports [LocalApprovalState] active and
 * `foreground=approval_modal`, `remote.status=approval_modal`.
 *
 * [RemoteHomeState.captureEligible] is separate from [RemoteHomeState.phase]:
 * an idle personalized Home stays [Active] for owner/family navigation and
 * openApp, while its private personal wallpaper (including while still
 * loading or transitioning) makes screenshots ineligible. Preview and other
 * local modals still block remote commands through the phase.
 */
enum class RemoteHomePhase { Active, Paused, Modal, Detached }

enum class RemoteHomeBlockReason {
    Detached,
    Lifecycle,
    FocusLost,
    Loading,
    LoadError,
    Empty,
    Reorder,
    WallpaperRail,
    Transition,
    ControlPanel,
    RemoteTest,
    AppPicker,
    Switcher,
    ProfileEditor,
    About,
    Credits,
    Updates,
    Backup,
    Pairing,
    PairingApprovalModal,
    ScreenshotApproval,
    TransferImage,
    TransferGuestApproval,
    VideoTransferGuestApproval,
    VideoTransferPlayer,
    PersonalWallpaperPreview,
}

/** The smallest remote-visible app description: exact visible package + label only. */
data class RemoteHomeApp(
    val packageId: String,
    val label: String,
) {
    override fun toString(): String =
        "RemoteHomeApp(packageId=<redacted>,labelLength=${label.length})"
}

data class RemoteHomeState(
    val phase: RemoteHomePhase = RemoteHomePhase.Detached,
    val reason: RemoteHomeBlockReason? = RemoteHomeBlockReason.Detached,
    val apps: List<RemoteHomeApp> = emptyList(),
    val localApproval: LocalApprovalState = LocalApprovalState.inactive(),
    val roomName: String = "",
    /** Focused non-secret nickname field while the local profile editor is active. */
    val localField: LocalFieldFocus? = null,
    /**
     * True only when the visible Home surface contains no private personal
     * wallpaper (decoded or still resolving) and may be exposed to the D3
     * screenshot path once the runtime's own foreground checks pass. This is
     * independent of command availability.
     */
    val captureEligible: Boolean = false,
) {
    init {
        require(roomName.length <= 64 && roomName.none { it.code < 0x20 || it.code == 0x7F }) { "roomName" }
        require(localField == null || (phase == RemoteHomePhase.Active && !localApproval.active)) {
            "localField requires active Home without local approval"
        }
        require(!captureEligible || phase == RemoteHomePhase.Active ||
            (phase == RemoteHomePhase.Modal && reason == RemoteHomeBlockReason.ScreenshotApproval)) {
            "capture eligibility requires active Home or its screenshot approval modal"
        }
        when (phase) {
            RemoteHomePhase.Active -> {
                require(reason == null) { "active Home has no block reason" }
                require(!localApproval.active) { "active Home has no local approval modal" }
            }
            RemoteHomePhase.Paused -> {
                require(reason != null && reason != RemoteHomeBlockReason.Detached) { "paused reason" }
                require(!localApproval.active) { "paused Home has no local approval modal" }
            }
            RemoteHomePhase.Modal -> {
                require(reason != null && reason != RemoteHomeBlockReason.Detached) { "modal reason" }
                if (localApproval.active) {
                    when (reason) {
                        RemoteHomeBlockReason.PairingApprovalModal -> Unit
                        RemoteHomeBlockReason.TransferGuestApproval ->
                            require(localApproval.kind == LocalApprovalKind.TRANSFER_GUEST) {
                                "transfer guest approval requires transfer kind"
                            }
                        RemoteHomeBlockReason.ScreenshotApproval ->
                            require(localApproval.kind == LocalApprovalKind.SCREENSHOT) {
                                "screenshot approval requires screenshot kind"
                            }
                        RemoteHomeBlockReason.VideoTransferGuestApproval ->
                            require(localApproval.kind == LocalApprovalKind.TRANSFER_VIDEO_GUEST) {
                                "video transfer guest approval requires video transfer kind"
                            }
                        else -> throw IllegalArgumentException("local approval reason required")
                    }
                } else {
                    require(reason != RemoteHomeBlockReason.PairingApprovalModal &&
                        reason != RemoteHomeBlockReason.TransferGuestApproval &&
                        reason != RemoteHomeBlockReason.ScreenshotApproval &&
                        reason != RemoteHomeBlockReason.VideoTransferGuestApproval) {
                        "local approval reason requires active localApproval"
                    }
                }
            }
            RemoteHomePhase.Detached -> {
                require(reason == RemoteHomeBlockReason.Detached) { "detached reason" }
                require(apps.isEmpty()) { "detached Home exposes no apps" }
                require(!localApproval.active) { "detached Home has no local approval modal" }
            }
        }
    }

    val attached: Boolean get() = phase != RemoteHomePhase.Detached

    val acceptingCommands: Boolean get() = phase == RemoteHomePhase.Active

    val foreground: ForegroundState
        get() = when {
            phase == RemoteHomePhase.Active -> ForegroundState.HOME
            localApproval.active -> ForegroundState.APPROVAL_MODAL
            else -> ForegroundState.UNKNOWN
        }

    val remote: RemoteControlStatus
        get() = when {
            phase == RemoteHomePhase.Active -> RemoteControlStatus.ACTIVE
            localApproval.active -> RemoteControlStatus.APPROVAL_MODAL
            else -> RemoteControlStatus.PAUSED
        }

    val approvedPackages: Set<String>
        get() = apps.mapTo(LinkedHashSet()) { it.packageId }

    /**
     * Builds the exact [HostState] expected by `CommandGate`. Paused/generic
     * modal states never claim Home is active or that an approval modal is
     * open; a real pairing approval modal reports the approved local approval
     * kind so the gate can block and clear network commands.
     */
    fun toHostState(
        roomName: String = this.roomName,
        playback: PlaybackSnapshot = PlaybackSnapshot.IDLE,
    ): HostState = HostState(
        foreground = foreground,
        remote = remote,
        localApproval = localApproval,
        playback = playback,
        approvedPackages = approvedPackages,
        roomName = roomName,
        profileLocked = reason == RemoteHomeBlockReason.Reorder,
        localField = localField,
    )

    override fun toString(): String =
        "RemoteHomeState(phase=$phase, reason=$reason, apps=<${apps.size}>, " +
            "foreground=${foreground.wire}, remote=${remote.wire}, " +
            "localApproval=${if (localApproval.active) localApproval.kind?.wire else "inactive"}, " +
            "roomNameLength=${roomName.length}, localField=${localField?.token?.wire}, " +
            "captureEligible=$captureEligible)"

    companion object {
        fun detached(): RemoteHomeState = RemoteHomeState(
            phase = RemoteHomePhase.Detached,
            reason = RemoteHomeBlockReason.Detached,
        )
    }
}

internal enum class RemoteHomeLoadStatus { Loading, Loaded, Error }

internal enum class RemoteHomeModal {
    ControlPanel,
    RemoteTest,
    AppPicker,
    Switcher,
    ProfileEditor,
    About,
    Credits,
    Updates,
    Backup,
    Pairing,
    TransferImage,
    VideoTransfer,
    PersonalWallpaperPreview,
}

internal data class RemoteHomeUiInput(
    val lifecycleResumed: Boolean = true,
    val rootFocused: Boolean = true,
    val loadStatus: RemoteHomeLoadStatus = RemoteHomeLoadStatus.Loading,
    /** Current Home-visible entries only; hidden catalog entries are never passed here. */
    val visibleApps: List<AppEntry> = emptyList(),
    val modal: RemoteHomeModal? = null,
    val reordering: Boolean = false,
    val wallpaperRail: Boolean = false,
    val transition: Boolean = false,
    val pairingApprovalActive: Boolean = false,
    val pairingApprovalKind: LocalApprovalKind = LocalApprovalKind.PAIRING,
    val roomName: String? = null,
    /** Present only while the local nickname field has current focus. */
    val profileFieldFocus: LocalFieldFocus? = null,
    /** Guest image transfer physical-approval prompt is open (local modal). */
    val transferGuestApprovalActive: Boolean = false,
    /** Local-per-request Home screenshot physical approval modal is open. */
    val screenshotApprovalActive: Boolean = false,
    /** Received JPEG/PNG image is currently displayed fullscreen. */
    val transferImageActive: Boolean = false,
    /** Local physical video transfer guest prompt/modal is open. */
    val videoGuestApprovalActive: Boolean = false,
    /** Video transfer player/opening/ended fullscreen session is active. */
    val videoTransferActive: Boolean = false,
    /** Local M1 sanitized personal-wallpaper preview is visible. */
    val personalWallpaperPreviewActive: Boolean = false,
    /**
     * A decoded private personal wallpaper is the visible Home background, or
     * Home is still resolving whether its background is private. Blocks only
     * screenshot capture eligibility, never normal remote commands.
     */
    val privateWallpaperVisible: Boolean = false,
)

private val KNOWN_SETTINGS_PACKAGES = setOf(
    "com.android.settings",
    "com.android.tv.settings",
    "com.google.android.tv.settings",
)

/**
 * The only filter for apps remote control may see or launch. Android Settings
 * and the launcher's protected system-settings tile are never remotely
 * reachable even when visible on Home.
 */
internal fun remoteHomeAllowedApp(app: AppEntry): Boolean =
    !app.systemSettings &&
        app.packageName.isNotBlank() &&
        app.packageName !in KNOWN_SETTINGS_PACKAGES

internal fun remoteHomeAllowedApps(visibleApps: List<AppEntry>): List<RemoteHomeApp> =
    visibleApps
        .asSequence()
        .filter(::remoteHomeAllowedApp)
        .distinctBy { it.packageName }
        .map { RemoteHomeApp(packageId = it.packageName, label = it.label) }
        .toList()

internal fun sanitizeRemoteHomeRoomName(value: String?): String {
    val trimmed = value?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    val cleaned = trimmed.filter { it.code >= 0x20 && it.code != 0x7F }
    return if (cleaned.length <= 64) cleaned else cleaned.take(64)
}

internal fun remoteHomeModalReason(modal: RemoteHomeModal): RemoteHomeBlockReason = when (modal) {
    RemoteHomeModal.ControlPanel -> RemoteHomeBlockReason.ControlPanel
    RemoteHomeModal.RemoteTest -> RemoteHomeBlockReason.RemoteTest
    RemoteHomeModal.AppPicker -> RemoteHomeBlockReason.AppPicker
    RemoteHomeModal.Switcher -> RemoteHomeBlockReason.Switcher
    RemoteHomeModal.ProfileEditor -> RemoteHomeBlockReason.ProfileEditor
    RemoteHomeModal.About -> RemoteHomeBlockReason.About
    RemoteHomeModal.Credits -> RemoteHomeBlockReason.Credits
    RemoteHomeModal.Updates -> RemoteHomeBlockReason.Updates
    RemoteHomeModal.Backup -> RemoteHomeBlockReason.Backup
    RemoteHomeModal.Pairing -> RemoteHomeBlockReason.Pairing
    RemoteHomeModal.TransferImage -> RemoteHomeBlockReason.TransferImage
    RemoteHomeModal.VideoTransfer -> RemoteHomeBlockReason.VideoTransferPlayer
    RemoteHomeModal.PersonalWallpaperPreview -> RemoteHomeBlockReason.PersonalWallpaperPreview
}

/**
 * Pure resolver keeping the observable remote state and the action guard on
 * the same rules. All Home transitions feed this single function.
 */
internal fun resolveRemoteHomeState(input: RemoteHomeUiInput): RemoteHomeState {
    val apps = if (input.loadStatus == RemoteHomeLoadStatus.Loaded) {
        remoteHomeAllowedApps(input.visibleApps)
    } else {
        emptyList()
    }
    val roomName = sanitizeRemoteHomeRoomName(input.roomName)

    if (input.pairingApprovalActive) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Modal,
            reason = RemoteHomeBlockReason.PairingApprovalModal,
            apps = apps,
            localApproval = LocalApprovalState.active(input.pairingApprovalKind),
            roomName = roomName,
        )
    }

    if (input.transferGuestApprovalActive) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Modal,
            reason = RemoteHomeBlockReason.TransferGuestApproval,
            apps = apps,
            localApproval = LocalApprovalState.active(LocalApprovalKind.TRANSFER_GUEST),
            roomName = roomName,
        )
    }

    if (input.videoGuestApprovalActive) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Modal,
            reason = RemoteHomeBlockReason.VideoTransferGuestApproval,
            apps = apps,
            localApproval = LocalApprovalState.active(LocalApprovalKind.TRANSFER_VIDEO_GUEST),
            roomName = roomName,
        )
    }

    if (input.screenshotApprovalActive) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Modal,
            reason = RemoteHomeBlockReason.ScreenshotApproval,
            apps = apps,
            localApproval = LocalApprovalState.active(LocalApprovalKind.SCREENSHOT),
            roomName = roomName,
            captureEligible = !input.privateWallpaperVisible,
        )
    }

    if (input.personalWallpaperPreviewActive) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Modal,
            reason = RemoteHomeBlockReason.PersonalWallpaperPreview,
            apps = apps,
            localApproval = LocalApprovalState.inactive(),
            roomName = roomName,
        )
    }

    if (input.profileFieldFocus != null &&
        input.lifecycleResumed &&
        input.rootFocused &&
        input.modal == RemoteHomeModal.ProfileEditor &&
        !input.pairingApprovalActive &&
        !input.transferGuestApprovalActive &&
        !input.videoGuestApprovalActive &&
        !input.videoTransferActive &&
        !input.screenshotApprovalActive &&
        !input.transferImageActive &&
        !input.personalWallpaperPreviewActive &&
        !input.reordering &&
        !input.transition &&
        !input.wallpaperRail
    ) {
        return RemoteHomeState(
            phase = RemoteHomePhase.Active,
            reason = null,
            apps = apps,
            localApproval = LocalApprovalState.inactive(),
            roomName = roomName,
            localField = input.profileFieldFocus,
            captureEligible = !input.privateWallpaperVisible,
        )
    }

    val modalReason = input.modal?.let(::remoteHomeModalReason)
    val phase: RemoteHomePhase
    val reason: RemoteHomeBlockReason?
    when {
        !input.lifecycleResumed -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.Lifecycle
        }
        modalReason != null -> {
            phase = RemoteHomePhase.Modal
            reason = modalReason
        }
        !input.rootFocused -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.FocusLost
        }
        input.reordering -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.Reorder
        }
        input.wallpaperRail -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.WallpaperRail
        }
        input.transition -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.Transition
        }
        input.loadStatus == RemoteHomeLoadStatus.Loading -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.Loading
        }
        input.loadStatus == RemoteHomeLoadStatus.Error -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.LoadError
        }
        apps.isEmpty() -> {
            phase = RemoteHomePhase.Paused
            reason = RemoteHomeBlockReason.Empty
        }
        else -> {
            phase = RemoteHomePhase.Active
            reason = null
        }
    }
    return RemoteHomeState(
        phase = phase,
        reason = reason,
        apps = apps,
        localApproval = LocalApprovalState.inactive(),
        roomName = roomName,
        captureEligible = phase == RemoteHomePhase.Active && !input.privateWallpaperVisible,
    )
}

/** Runtime screenshot request gate: private wallpaper/loading/transition never allows a new capture. */
internal fun remoteHomeScreenshotRequestSafe(
    state: RemoteHomeState,
    windowReady: Boolean,
    sensitiveOverlay: Boolean,
): Boolean = windowReady &&
    state.attached &&
    state.phase == RemoteHomePhase.Active &&
    state.captureEligible &&
    !state.localApproval.active &&
    !sensitiveOverlay

/** Runtime approval-UI gate; keeps private wallpaper from ever prompting a capture. */
internal fun remoteHomeScreenshotCanShowUi(
    state: RemoteHomeState,
    activityAttached: Boolean,
    sensitiveOverlay: Boolean,
): Boolean = activityAttached &&
    state.attached &&
    state.phase == RemoteHomePhase.Active &&
    state.captureEligible &&
    !state.localApproval.active &&
    !sensitiveOverlay

/**
 * Runtime capture gate: clean active bundled Home or its own screenshot
 * approval modal, and never while private wallpaper is visible or resolvable.
 */
internal fun remoteHomeScreenshotCaptureSafe(
    state: RemoteHomeState,
    windowReady: Boolean,
    sensitiveOverlay: Boolean,
): Boolean {
    val cleanHome = state.phase == RemoteHomePhase.Active &&
        state.localField == null &&
        !state.localApproval.active &&
        state.captureEligible
    val ownScreenshotModal = state.phase == RemoteHomePhase.Modal &&
        state.reason == RemoteHomeBlockReason.ScreenshotApproval &&
        state.localApproval.active &&
        state.localApproval.kind == LocalApprovalKind.SCREENSHOT &&
        state.localField == null &&
        state.captureEligible
    return windowReady &&
        state.attached &&
        (cleanHome || ownScreenshotModal) &&
        !sensitiveOverlay
}
