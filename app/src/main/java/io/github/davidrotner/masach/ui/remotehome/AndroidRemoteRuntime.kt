package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.remote.commands.*
import android.app.Activity
import android.content.Context
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.RemoteProfileApplyResult
import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.linkdispatch.AndroidLinkBrowserLauncherPort
import io.github.davidrotner.masach.remote.linkdispatch.AndroidLinkPlayerOverlay
import io.github.davidrotner.masach.remote.linkdispatch.AndroidLinkPlayerPort
import io.github.davidrotner.masach.remote.linkdispatch.AndroidLinkServiceLauncherPort
import io.github.davidrotner.masach.remote.linkdispatch.AndroidMainThreadRunner
import io.github.davidrotner.masach.remote.linkdispatch.LinkDispatcher
import io.github.davidrotner.masach.remote.linkdispatch.LinkPlaybackCallbacks
import io.github.davidrotner.masach.remote.linkdispatch.LinkRuntimeRouter
import io.github.davidrotner.masach.remote.linkdispatch.resolveApprovedBrowserPackage
import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.launch.AndroidInstalledApps
import io.github.davidrotner.masach.remote.media.AndroidHostResolver
import io.github.davidrotner.masach.remote.media.GuardedPreflightClient
import io.github.davidrotner.masach.remote.media.OkHttpGuardedLinkTransport
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.profile.DurableProfileReceipt
import io.github.davidrotner.masach.remote.profile.ProfileApplyOutcome
import io.github.davidrotner.masach.remote.profile.ProfileCommit
import io.github.davidrotner.masach.remote.profile.ProfileLocalState
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.profile.ProfileResultStatus
import io.github.davidrotner.masach.remote.profile.RemoteProfilePort
import io.github.davidrotner.masach.remote.screenshots.AndroidHomeCapturePort
import io.github.davidrotner.masach.remote.screenshots.AndroidScreenshotUploadPort
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUiState
import io.github.davidrotner.masach.remote.session.HomeCatalogEntry
import io.github.davidrotner.masach.remote.session.RemoteSessionCoordinator
import io.github.davidrotner.masach.remote.session.RemoteSessionIdentity
import io.github.davidrotner.masach.remote.screenshots.ScreenshotInvalidationReason
import io.github.davidrotner.masach.remote.session.RemoteSessionTransport
import io.github.davidrotner.masach.remote.socket.HelloAck
import io.github.davidrotner.masach.remote.socket.HeartbeatAck
import io.github.davidrotner.masach.remote.socket.PairingPendingEvent
import io.github.davidrotner.masach.remote.socket.ProtocolMismatchInfo
import io.github.davidrotner.masach.remote.socket.RevokedEvent
import io.github.davidrotner.masach.remote.socket.SocketContract
import io.github.davidrotner.masach.remote.socket.SocketError
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import io.github.davidrotner.masach.remote.socket.SocketServerError
import io.github.davidrotner.masach.remote.socket.TvCatalogApp
import io.github.davidrotner.masach.remote.socket.TvDeviceCapabilities
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.socket.TvHomeScreenshotCapabilities
import io.github.davidrotner.masach.remote.socket.TvLocalFieldTypingCapabilities
import io.github.davidrotner.masach.remote.socket.TvProfileCapabilities
import io.github.davidrotner.masach.remote.socket.TvSocketClient
import io.github.davidrotner.masach.remote.socket.TvSocketConfig
import io.github.davidrotner.masach.remote.socket.TvSocketHooks
import io.github.davidrotner.masach.remote.socket.TvSocketState
import io.github.davidrotner.masach.remote.socket.TvSocketStatus
import io.github.davidrotner.masach.remote.socket.TvTransferCapabilities
import io.github.davidrotner.masach.remote.transfers.AndroidNoBackupTransferTempStore
import io.github.davidrotner.masach.remote.transfers.AndroidTransferImageDecoder
import io.github.davidrotner.masach.remote.transfers.OkHttpTransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.OkHttpTransferContentTransport
import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.TransferOfferOutcome
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.TransferReceiverController
import io.github.davidrotner.masach.remote.transfers.TransferReceiverPhase
import io.github.davidrotner.masach.remote.transfers.TransferReceiverState
import io.github.davidrotner.masach.remote.transfers.TransferServerEvent
import io.github.davidrotner.masach.remote.transfers.TransferServerFrameOutcome
import io.github.davidrotner.masach.remote.transfers.TransferServerSession
import io.github.davidrotner.masach.remote.transfers.video.AndroidVideoTransferReceiver
import io.github.davidrotner.masach.remote.transfers.video.VideoGuestApprovalPrompt
import io.github.davidrotner.masach.remote.transfers.video.VideoRemoteKey
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferReceiverState
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.updates.AndroidOwnerPhoneUpdateEngine
import io.github.davidrotner.masach.remote.updates.ContractChannel
import io.github.davidrotner.masach.remote.updates.RemoteUpdateIdentity
import io.github.davidrotner.masach.ui.pairing.pairingVersionInfo
import io.github.davidrotner.masach.ui.pairing.sharedAndroidPairingRepository
import io.github.davidrotner.masach.ui.updates.UpdatesProcessRegistry
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import java.lang.ref.WeakReference
import java.time.Clock
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class RemoteRuntimeStatus(
    val paired: Boolean = false,
    val roomName: String = "",
    val socketState: TvSocketState = TvSocketState.IDLE,
    val available: Boolean = false,
    val lastSeen: Instant? = null,
    val lastError: SocketError? = null,
    val protocolMismatch: ProtocolMismatchInfo? = null,
    val revoked: RevokedEvent? = null,
)

/** One durable 2.1 remote profile application; Home refreshes immediately from it. */
data class RemoteProfileChange(
    val eventId: Long,
    val revision: Long,
    val snapshot: ProfileSnapshot,
) {
    override fun toString(): String =
        "RemoteProfileChange(eventId=$eventId, revision=$revision, orderCount=${snapshot.order.size})"
}

/**
 * Android process glue for the 2.0 TV session: shared pairing repository,
 * outbound mTLS WSS lifecycle, Home/update/link adapters, local-only approval
 * gating and truthful status reporting to Home/About. It owns no background
 * service or wake lock; the socket runs only while the Activity is started and
 * a local pairing exists.
 */
internal class AndroidRemoteRuntime(
    context: Context,
    updateCoordinator: UpdateCoordinator,
    private val clock: Clock = Clock.systemUTC(),
    private val serialExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "masach-remote").apply { isDaemon = true }
    },
    private val timerScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "masach-remote-timer").apply { isDaemon = true }
    },
    // Production stays images-only until real device MP4 QA; tests may inject
    // video=true explicitly without any production bypass.
    private val transferCapabilities: TvTransferCapabilities =
        TvTransferCapabilities(supported = true, images = true, video = false),
) {
    private val appContext = context.applicationContext
    private val repository = sharedAndroidPairingRepository(appContext, clock)
    private val updateEngine = AndroidOwnerPhoneUpdateEngine(appContext, updateCoordinator)
    private val versionInfo = pairingVersionInfo()
    private val updateScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _status = MutableStateFlow(RemoteRuntimeStatus())
    val status: StateFlow<RemoteRuntimeStatus> = _status.asStateFlow()

    private val _guestApproval = MutableStateFlow<GuestLinkApprovalPrompt?>(null)
    val guestApproval: StateFlow<GuestLinkApprovalPrompt?> = _guestApproval.asStateFlow()

    private val _profileChange = MutableStateFlow<RemoteProfileChange?>(null)
    val profileChange: StateFlow<RemoteProfileChange?> = _profileChange.asStateFlow()

    private val _screenshotUi = MutableStateFlow<ScreenshotUiState>(ScreenshotUiState.Idle)
    val screenshotUi: StateFlow<ScreenshotUiState> = _screenshotUi.asStateFlow()

    private val _transferState = MutableStateFlow(TransferReceiverState())
    val transferState: StateFlow<TransferReceiverState> = _transferState.asStateFlow()

    private val _transferGuestApproval = MutableStateFlow<TransferGuestApprovalPrompt?>(null)
    val transferGuestApproval: StateFlow<TransferGuestApprovalPrompt?> = _transferGuestApproval.asStateFlow()

    private val _transferController = MutableStateFlow<TransferReceiverController?>(null)
    val transferControllerFlow: StateFlow<TransferReceiverController?> = _transferController.asStateFlow()
    val transferController: TransferReceiverController? get() = currentTransferController

    private val _videoState = MutableStateFlow(VideoTransferReceiverState())
    val videoState: StateFlow<VideoTransferReceiverState> = _videoState.asStateFlow()

    private val _videoGuestApproval = MutableStateFlow<VideoGuestApprovalPrompt?>(null)
    val videoGuestApproval: StateFlow<VideoGuestApprovalPrompt?> = _videoGuestApproval.asStateFlow()

    private val _videoReceiver = MutableStateFlow<AndroidVideoTransferReceiver?>(null)
    val videoReceiver: StateFlow<AndroidVideoTransferReceiver?> = _videoReceiver.asStateFlow()

    private val _windowFocused = MutableStateFlow(false)
    val windowFocused: StateFlow<Boolean> = _windowFocused.asStateFlow()

    private val _localFieldResetEpoch = MutableStateFlow(0L)
    val localFieldResetEpoch: StateFlow<Long> = _localFieldResetEpoch.asStateFlow()

    private val profileEventSequence = AtomicLong(0L)
    private val sensitiveContentGeneration = AtomicLong(0L)
    private val transferExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "masach-transfer").apply { isDaemon = true }
    }
    private val videoExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "masach-video").apply { isDaemon = true }
    }
    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "masach-screenshot").apply { isDaemon = true }
    }
    private val screenshotCapturePort = AndroidHomeCapturePort(
        activityProvider = { activityRef?.get() },
        executor = screenshotExecutor,
    )
    private val screenshotUploadPort = AndroidScreenshotUploadPort(
        identityProvider = { runCatching { repository.createMtlsIdentity() }.getOrNull() },
        executor = screenshotExecutor,
        clock = clock,
    )
    private val runtimeCapabilities = TvDeviceCapabilities(
        supportedActions = setOf(
            CommandAction.NAV_LEFT,
            CommandAction.NAV_RIGHT,
            CommandAction.NAV_UP,
            CommandAction.NAV_DOWN,
            CommandAction.SELECT,
            CommandAction.BACK,
            CommandAction.OPEN_APP,
            CommandAction.OPEN_LINK,
            CommandAction.STOP_PLAYBACK,
            CommandAction.FIELD_TYPE,
        ),
        profile = TvProfileCapabilities(atomicCommit = true),
        localFieldTyping = TvLocalFieldTypingCapabilities(supported = true),
        homeScreenshot = TvHomeScreenshotCapabilities(supported = true, requiresPhysicalApprovalPerCapture = false),
        transfers = transferCapabilities,
    )
    private val settings = Settings(appContext)
    private val profilePort = object : RemoteProfilePort {
        override fun readLocalState(): ProfileLocalState {
            val state = settings.remoteProfileState()
            return ProfileLocalState(state.revision, state.snapshot, state.remoteBaseline)
        }

        override fun applyRemoteProfile(
            expectedRevision: Long,
            proposed: ProfileSnapshot,
        ): ProfileApplyOutcome = mapApplyResult(
            settings.applyRemoteProfile(expectedRevision, proposed),
        )

        override fun applyRemoteProfileWithReceipt(
            expectedRevision: Long,
            proposed: ProfileSnapshot,
            requestId: String,
            operationFingerprint: String,
            completedAt: Instant,
        ): ProfileApplyOutcome = mapApplyResult(
            settings.applyRemoteProfile(
                expectedRevision = expectedRevision,
                snapshot = proposed,
                requestId = requestId,
                operationFingerprint = operationFingerprint,
                completedAt = completedAt,
            ),
        )

        override fun readDurableAppliedReceipt(): DurableProfileReceipt? {
            val stored = settings.remoteAppliedReceipt() ?: return null
            val result = runCatching {
                ProfileResult(
                    requestId = stored.requestId,
                    status = ProfileResultStatus.APPLIED,
                    completedAt = stored.completedAt,
                    duplicate = false,
                    revision = stored.revision,
                    etag = stored.etag,
                    rejection = null,
                )
            }.getOrNull() ?: return null
            return DurableProfileReceipt(
                requestId = stored.requestId,
                operationFingerprint = stored.operationFingerprint,
                result = result,
            )
        }

        private fun mapApplyResult(result: RemoteProfileApplyResult): ProfileApplyOutcome = when (result) {
            is RemoteProfileApplyResult.Applied ->
                ProfileApplyOutcome.Applied(result.revision, result.snapshot)
            is RemoteProfileApplyResult.Stale ->
                ProfileApplyOutcome.Stale(result.currentRevision, result.currentSnapshot)
            is RemoteProfileApplyResult.Conflict ->
                ProfileApplyOutcome.Conflict(result.currentRevision, result.currentSnapshot)
            is RemoteProfileApplyResult.Rejected ->
                ProfileApplyOutcome.Rejected(result.errors.map { it.toString() })
            RemoteProfileApplyResult.StorageFailure -> ProfileApplyOutcome.StorageFailure
        }

        override fun onRemoteProfileApplied(revision: Long, snapshot: ProfileSnapshot) {
            if (snapshot.roomName.isNotBlank()) {
                updateStatus { it.copy(roomName = snapshot.roomName) }
            }
            _profileChange.value = RemoteProfileChange(
                eventId = profileEventSequence.incrementAndGet(),
                revision = revision,
                snapshot = snapshot,
            )
        }
    }

    @Volatile private var activityRef: WeakReference<Activity>? = null
    @Volatile private var latestHomeState: RemoteHomeState = RemoteHomeState.detached()
    @Volatile private var currentCoordinator: RemoteSessionCoordinator? = null
    @Volatile private var currentSocket: TvSocketClient? = null
    @Volatile private var currentTransferSession: TransferServerSession? = null
    @Volatile private var currentTransferController: TransferReceiverController? = null
    @Volatile private var currentVideoDelegate: AndroidVideoRuntimeDelegate? = null
    @Volatile private var transferTicksRunning: Boolean = false
    @Volatile private var transferTickFuture: ScheduledFuture<*>? = null
    @Volatile private var videoTicksRunning: Boolean = false
    @Volatile private var videoTickFuture: ScheduledFuture<*>? = null
    private var transferFlowJob: Job? = null
    private var videoFlowJob: Job? = null

    private val activeGeneration = AtomicLong(0L)
    private var updateJob: Job? = null
    @Volatile private var guestTickFuture: ScheduledFuture<*>? = null
    @Volatile private var screenshotTickFuture: ScheduledFuture<*>? = null

    private val mainThread = AndroidMainThreadRunner()
    private val resolver = AndroidHostResolver()
    private val installedApps = AndroidInstalledApps(appContext)
    private val mediaPort = AndroidLinkPlayerPort(
        context = appContext,
        resolver = resolver,
        mainThread = mainThread,
        clock = clock,
    )
    val playerOverlay: StateFlow<AndroidLinkPlayerOverlay?> = mediaPort.overlay

    private val browserPackageProvider: () -> String? = { resolveApprovedBrowserPackage(appContext) }
    private val linkPolicyConfig = LinkPolicyConfig()
    private val linkDispatcher = LinkDispatcher(
        router = LinkRuntimeRouter(
            resolver = resolver,
            installedApps = installedApps,
            browserConfigProvider = { ApprovedBrowserConfig(browserPackageProvider()) },
            config = linkPolicyConfig,
            preflight = GuardedPreflightClient(
                resolver,
                OkHttpGuardedLinkTransport(),
                linkPolicyConfig,
            ),
        ),
        serviceLauncher = AndroidLinkServiceLauncherPort(
            activityProvider = { activityRef?.get() },
            installedApps = installedApps,
            mainThread = mainThread,
        ),
        browserLauncher = AndroidLinkBrowserLauncherPort(
            activityProvider = { activityRef?.get() },
            installedApps = installedApps,
            browserPackageProvider = browserPackageProvider,
            mainThread = mainThread,
        ),
        mediaPlayer = mediaPort,
        clock = clock,
    )

    private fun isSensitiveTransferState(state: TransferReceiverState?): Boolean {
        if (state == null) return false
        if (state.image != null || state.displaying) return true
        return when (state.phase) {
            TransferReceiverPhase.AWAITING_GUEST_APPROVAL,
            TransferReceiverPhase.READY_TO_FETCH,
            TransferReceiverPhase.FETCHING,
            TransferReceiverPhase.DISPLAYING,
            -> true
            TransferReceiverPhase.IDLE,
            TransferReceiverPhase.FAILED,
            TransferReceiverPhase.STOPPED,
            -> false
        }
    }

    private fun isPrivateTransferSensitive(): Boolean {
        if (_transferGuestApproval.value != null) return true
        if (currentTransferSession?.guestApproval?.value != null) return true
        if (isSensitiveTransferState(_transferState.value)) return true
        return isSensitiveTransferState(currentTransferController?.currentState)
    }

    private fun isSensitiveVideoState(state: VideoTransferReceiverState?): Boolean =
        state != null && state.active

    private fun isPrivateVideoSensitive(): Boolean =
        _videoGuestApproval.value != null ||
            currentVideoDelegate?.guestApproval?.value != null ||
            isSensitiveVideoState(_videoState.value) ||
            isSensitiveVideoState(currentVideoDelegate?.state?.value)

    private fun hasVideoGuestPrompt(): Boolean =
        _videoGuestApproval.value != null ||
            currentVideoDelegate?.guestApproval?.value != null ||
            _videoState.value.needsGuestApproval ||
            currentVideoDelegate?.state?.value?.needsGuestApproval == true

    private fun hasSensitiveLocalOverlay(): Boolean =
        _guestApproval.value != null ||
            playerOverlay.value != null ||
            hasTransferGuestPrompt() ||
            isPrivateTransferSensitive() ||
            isPrivateVideoSensitive()

    /**
     * Fail closed while another private overlay/modal or link player is active.
     * Own video player/guest modal states are allowed so main-thread rechecks
     * after reportOpening/latch do not reject the current video itself.
     */
    private fun canAcceptVideoOverlay(): Boolean {
        val home = latestHomeState
        if (!home.attached) return false
        val screenshot = _screenshotUi.value
        val screenshotActive = screenshot is ScreenshotUiState.AwaitingApproval ||
            screenshot is ScreenshotUiState.Uploading
        when (home.phase) {
            RemoteHomePhase.Active -> Unit
            RemoteHomePhase.Modal -> {
                val allowedModal = when (home.reason) {
                    RemoteHomeBlockReason.VideoTransferPlayer,
                    RemoteHomeBlockReason.VideoTransferGuestApproval,
                    -> true
                    RemoteHomeBlockReason.ScreenshotApproval -> !screenshotActive
                    else -> false
                }
                if (!allowedModal) return false
                if (home.localApproval.active) {
                    val kind = home.localApproval.kind
                    val allowedKind = kind == LocalApprovalKind.TRANSFER_VIDEO_GUEST ||
                        (kind == LocalApprovalKind.SCREENSHOT && !screenshotActive)
                    if (!allowedKind) return false
                }
            }
            RemoteHomePhase.Paused, RemoteHomePhase.Detached -> return false
        }
        if (home.localField != null) return false
        if (home.localApproval.active) {
            val kind = home.localApproval.kind
            val allowedKind = kind == LocalApprovalKind.TRANSFER_VIDEO_GUEST ||
                (kind == LocalApprovalKind.SCREENSHOT && !screenshotActive)
            if (!allowedKind) return false
        }
        if (screenshotActive) return false
        if (_guestApproval.value != null) return false
        if (hasTransferGuestPrompt() || isPrivateTransferSensitive()) return false
        if (playerOverlay.value != null) return false
        val snapshot = currentCoordinator?.playbackSnapshot
        val ownVideo = snapshot?.requestId != null && snapshot.requestId == _videoState.value.transferId
        if (!ownVideo && snapshot != null &&
            (snapshot.status == PlaybackStatus.OPENING_LINK ||
                snapshot.status == PlaybackStatus.PLAYING ||
                snapshot.status == PlaybackStatus.HANDED_OFF_TO_APP)
        ) {
            return false
        }
        return true
    }

    private fun createVideoRuntimeHooks(coordinator: RemoteSessionCoordinator): VideoRuntimeHooks =
        object : VideoRuntimeHooks {
            override fun onPrivateContentVisible() {
                markSensitiveContentVisible()
                coordinator.onPrivateContentVisible(now())
            }

            override fun canAcceptVideo(): Boolean = canAcceptVideoOverlay()

            override fun openGuestModal() {
                markSensitiveContentVisible()
                coordinator.onPrivateContentVisible(now())
                coordinator.onLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_VIDEO_GUEST, now())
            }

            override fun closeGuestModal(outcome: String) {
                coordinator.onLocalApprovalModalClosed(
                    LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                    outcome,
                    now(),
                )
            }

            override fun reportOpening(transferId: String) {
                coordinator.onVideoPlaybackOpening(transferId, now())
            }

            override fun reportFirstFrame(transferId: String, at: Instant) {
                coordinator.onFirstFrame(transferId, at)
            }

            override fun reportEnded() {
                coordinator.onPlaybackStopped()
            }

            override fun reportStopped() {
                coordinator.onPlaybackStopped()
            }

            override fun reportFailed(errorCode: String) {
                coordinator.onPlaybackFailed(errorCode)
            }
        }

    private fun markSensitiveContentVisible() {
        sensitiveContentGeneration.incrementAndGet()
    }

    private fun notifyPrivateContentVisible() {
        markSensitiveContentVisible()
        serialExecutor.execute {
            currentCoordinator?.onPrivateContentVisible(now())
        }
    }

    private val localApprovalPort = object : LocalApprovalModalPort {
        override fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean {
            val home = latestHomeState
            if (!home.attached || !home.acceptingCommands) return false
            _guestApproval.value = prompt
            notifyPrivateContentVisible()
            scheduleGuestApprovalTicks()
            return true
        }

        override fun dismissApprovalModal(kind: LocalApprovalKind) {
            if (kind == LocalApprovalKind.GUEST_LINK) {
                _guestApproval.value = null
                cancelGuestApprovalTicks()
            }
        }
    }

    private val homeHandle = RemoteHomeRegistry.attachRuntime(
        object : RemoteHomeRuntimeListener {
            override fun onRemoteHomeState(state: RemoteHomeState) {
                val previous = latestHomeState
                latestHomeState = state
                // Home no longer controls command availability for private
                // wallpaper; invalidate/zero any bound capture or upload as
                // soon as capture eligibility drops (private/resolving/preview).
                if (previous.captureEligible && !state.captureEligible) {
                    markSensitiveContentVisible()
                }
                serialExecutor.execute { applyHomeState(state) }
            }

            override fun onLocalApprovalModalOpened(kind: LocalApprovalKind) {
                // Must latch/clear synchronously before the local modal accepts a key.
                if (kind != LocalApprovalKind.SCREENSHOT) markSensitiveContentVisible()
                resetLocalFieldFocus()
                currentCoordinator?.onLocalApprovalModalOpened(kind, now())
            }

            override fun onLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String) {
                currentCoordinator?.onLocalApprovalModalClosed(kind, outcome, now())
                resetLocalFieldFocus()
            }
        },
    )

    init {
        linkDispatcher.callbacks = object : LinkPlaybackCallbacks {
            override fun onLinkRouted(requestId: String, disposition: LinkDisposition) {
                serialExecutor.execute { currentCoordinator?.onLinkRouted(requestId, disposition) }
            }

            override fun onFirstFrame(requestId: String, at: Instant) {
                serialExecutor.execute { currentCoordinator?.onFirstFrame(requestId, at) }
            }

            override fun onPlaybackFailed(failureCode: String?) {
                serialExecutor.execute { currentCoordinator?.onPlaybackFailed(failureCode) }
            }

            override fun onPlaybackStopped() {
                serialExecutor.execute { currentCoordinator?.onPlaybackStopped() }
            }
        }
        UpdatesProcessRegistry.installLocalApprovalObserver { visible ->
            val coordinator = currentCoordinator ?: return@installLocalApprovalObserver
            if (visible) {
                markSensitiveContentVisible()
                coordinator.onLocalApprovalModalOpened(LocalApprovalKind.UPDATE_INSTALL, now())
            } else {
                coordinator.onLocalApprovalModalClosed(LocalApprovalKind.UPDATE_INSTALL, "dismissed", now())
            }
        }
        updateScope.launch {
            _guestApproval.collect { prompt ->
                if (prompt != null) notifyPrivateContentVisible()
            }
        }
        updateScope.launch {
            playerOverlay.collect { overlay ->
                if (overlay != null) notifyPrivateContentVisible()
            }
        }
    }

    @Volatile private var navigation: AppNavigationService? = null

    fun bindNavigation(service: AppNavigationService) {
        navigation = service
        refreshNavigation()
    }

    fun unbindNavigation(service: AppNavigationService) {
        if (navigation === service) navigation = null
        refreshNavigation()
    }

    fun refreshNavigation() {
        serialExecutor.execute {
            if (activityRef == null) {
                if (navigation?.available() == true) {
                    ensurePairedSession(true)
                    applyHomeState(latestHomeState)
                } else if (currentSocket != null && currentSocket?.status?.state != TvSocketState.STOPPED) {
                    stopCurrentForBackground()
                }
            }
        }
    }

    private fun navigationState(host: HostState): HostState {
        if (activityRef != null || host.localApproval.active) return host
        val available = navigation?.available() == true
        return host.copy(
            foreground = if (available) ForegroundState.EXTERNAL_APP else ForegroundState.UNKNOWN,
            remote = if (available) RemoteControlStatus.ACTIVE else RemoteControlStatus.PAUSED,
            localField = null, approvedPackages = emptySet(),
        )
    }

    fun onActivityStarted(activity: Activity) {
        activityRef = WeakReference(activity)
        serialExecutor.execute {
            ensurePairedSession(shouldRun = true)
            applyHomeState(latestHomeState)
        }
    }

    fun onActivityStopped(activity: Activity) {
        if (activityRef?.get() === activity) activityRef = null
        _windowFocused.value = false
        serialExecutor.execute { stopCurrentForBackground() }
    }

    fun onWindowFocusChanged(hasFocus: Boolean) {
        _windowFocused.value = hasFocus
        if (!hasFocus) {
            serialExecutor.execute {
                currentCoordinator?.invalidateScreenshot(
                    io.github.davidrotner.masach.remote.screenshots.ScreenshotInvalidationReason.FOCUS_LOST,
                    now(),
                )
            }
        }
    }

    fun onPairingStatusChanged(paired: Boolean, roomName: String?) {
        serialExecutor.execute {
            if (!paired) {
                discardCurrentSession()
                updateStatus {
                    it.copy(
                        paired = false,
                        roomName = "",
                        socketState = TvSocketState.IDLE,
                        available = false,
                        lastSeen = null,
                    )
                }
            } else {
                updateStatus { it.copy(paired = true, roomName = roomName.orEmpty()) }
                ensurePairedSession(shouldRun = activityRef != null)
            }
        }
    }

    fun onLocalApprovalModalOpened(kind: LocalApprovalKind) {
        if (kind != LocalApprovalKind.SCREENSHOT) markSensitiveContentVisible()
        resetLocalFieldFocus()
        currentCoordinator?.onLocalApprovalModalOpened(kind, now())
    }

    fun onLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String = "dismissed") {
        currentCoordinator?.onLocalApprovalModalClosed(kind, outcome, now())
        resetLocalFieldFocus()
    }

    private fun resetLocalFieldFocus() {
        _localFieldResetEpoch.value = _localFieldResetEpoch.value + 1L
    }

    private fun hasTransferGuestPrompt(): Boolean =
        _transferGuestApproval.value != null || currentTransferSession?.guestApproval?.value != null

    private fun closeTransferGuestApprovalLatch(outcome: String) {
        currentCoordinator?.onLocalApprovalModalClosed(LocalApprovalKind.TRANSFER_GUEST, outcome, now())
    }

    fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent) {
        serialExecutor.execute {
            currentCoordinator?.onPhysicalRemoteEvent(event, now())
        }
    }

    /**
     * Physical remote OK/Back while the local transfer guest-approval prompt is
     * visible. Only a PhysicalRemoteEvent can reach this path; network commands
     * never call decideGuestApproval.
     */
    fun onPhysicalRemoteTransferEvent(requestId: String, event: PhysicalRemoteEvent) {
        val session = currentTransferSession ?: return
        val decision = if (event === PhysicalRemoteEvent.OK) {
            TransferApprovalDecision.APPROVE
        } else {
            TransferApprovalDecision.REJECT
        }
        transferExecutor.execute {
            if (currentTransferSession === session) {
                session.decideGuestApproval(
                    requestId = requestId,
                    decision = decision,
                    source = TransferApprovalSource.PHYSICAL_REMOTE,
                    now = now(),
                )
            }
        }
    }

    /** Physical Back on the fullscreen image stops and cleans up the receiver. */
    fun onPhysicalRemoteTransferStop() {
        currentTransferSession?.onPhysicalStop()
    }

    /** Physical OK/Back while a video guest prompt/modal is visible. */
    fun onPhysicalRemoteVideoGuestEvent(event: PhysicalRemoteEvent) {
        currentVideoDelegate?.onPhysicalGuestEvent(event)
    }

    /** Physical player keys routed only to the video controller. */
    fun onPhysicalRemoteVideoKey(key: VideoRemoteKey) {
        currentVideoDelegate?.onPhysicalRemoteKey(key)
    }

    /** Physical Back on the fullscreen video stops and cleans up. */
    fun onPhysicalRemoteVideoStop() {
        currentVideoDelegate?.onPhysicalStop()
    }

    /** Explicit authorization/grant revocation hook; stops media and D3 capture. */
    fun onAuthorizationRevoked() {
        serialExecutor.execute {
            val hadPrompt = hasTransferGuestPrompt()
            val hadVideoPrompt = hasVideoGuestPrompt()
            currentTransferSession?.onAuthorizationRevoked()
            _transferGuestApproval.value = null
            if (hadPrompt) closeTransferGuestApprovalLatch("authorization_revoked")
            currentVideoDelegate?.onAuthorizationRevoked()
            _videoGuestApproval.value = null
            if (hadVideoPrompt) {
                currentCoordinator?.onLocalApprovalModalClosed(
                    LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                    "authorization_revoked",
                    now(),
                )
            }
            resetLocalFieldFocus()
            currentCoordinator?.invalidateScreenshot(
                ScreenshotInvalidationReason.AUTHORIZATION_CHANGED,
                now(),
            )
        }
    }

    fun stopLocalPlayback() {
        serialExecutor.execute { linkDispatcher.stopLocalPlayback() }
    }

    private fun applyHomeState(state: RemoteHomeState) {
        val coordinator = currentCoordinator
        if (coordinator == null) {
            // Keep the latest state for a session that starts later.
            return
        }
        val roomName = state.roomName.ifBlank { _status.value.roomName }
        coordinator.updateHostState(navigationState(state.toHostState(roomName = roomName, playback = coordinator.playbackSnapshot)))
        catalogEntries(state)?.let { coordinator.updateCatalog(it) }
    }

    private fun catalogEntries(state: RemoteHomeState): List<HomeCatalogEntry>? {
        if (state.phase == RemoteHomePhase.Detached) return null
        val valid = state.phase == RemoteHomePhase.Active ||
            state.reason == RemoteHomeBlockReason.Empty ||
            state.apps.isNotEmpty()
        if (!valid) return null
        return state.apps.map { HomeCatalogEntry(it.packageId, it.label) }
    }

    private fun ensurePairedSession(shouldRun: Boolean) {
        if (!shouldRun || (activityRef == null && navigation?.available() != true)) return
        val existing = currentSocket
        if (existing != null && currentCoordinator != null) {
            if (!existing.status.terminal && !existing.status.available) {
                existing.start()
            }
            scheduleTransferTicks()
            return
        }
        val identity = try {
            repository.createMtlsIdentity()
        } catch (_: PairingException) {
            updateStatus {
                it.copy(
                    paired = false,
                    roomName = "",
                    socketState = TvSocketState.IDLE,
                    available = false,
                )
            }
            return
        } catch (_: RuntimeException) {
            updateStatus { it.copy(paired = false, roomName = "", available = false) }
            return
        }
        discardCurrentSession(updateStatus = false)
        val generation = activeGeneration.incrementAndGet()
        val instanceId = TvSocketClient.generateInstanceId()
        val channel = ContractChannel.fromWire(versionInfo.channel) ?: ContractChannel.DEBUG
        val transport = SocketTransport()
        val coordinator = RemoteSessionCoordinator(
            identity = RemoteSessionIdentity(
                deviceId = identity.deviceId,
                roomId = identity.roomId,
                roomName = identity.roomName,
                instanceId = instanceId,
                channel = channel,
                gitRevision = versionInfo.gitRevision,
            ),
            transport = transport,
            home = object : HomeControlPort by homeHandle.port {
                override fun externalNavigation(action: CommandAction): Boolean =
                    activityRef == null && navigation?.send(action) == true
            },
            link = linkDispatcher,
            player = VideoAwarePlayerControlPort(linkDispatcher) {
                currentVideoDelegate?.stopForRemoteCommand()
                    ?: VideoRemoteStopResult.NotActive
            },
            localApproval = localApprovalPort,
            updateEngine = updateEngine,
            clock = clock,
            profileRevision = runCatching { settings.remoteProfileState().revision }.getOrDefault(0L),
            profilePort = profilePort,
            capabilities = runtimeCapabilities,
            localField = homeHandle.localFieldPort,
            screenshotCapture = screenshotCapturePort,
            screenshotUpload = screenshotUploadPort,
            screenshotCaptureSafe = {
                val activity = activityRef?.get()
                val windowReady = activity != null &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    activity.hasWindowFocus()
                remoteHomeScreenshotCaptureSafe(
                    state = latestHomeState,
                    windowReady = windowReady,
                    sensitiveOverlay = hasSensitiveLocalOverlay(),
                )
            },
            screenshotCanShowUi = {
                remoteHomeScreenshotCanShowUi(
                    state = latestHomeState,
                    activityAttached = activityRef != null,
                    sensitiveOverlay = hasSensitiveLocalOverlay(),
                )
            },
            screenshotRequestSafe = {
                val activity = activityRef?.get()
                val windowReady = activity != null &&
                    !activity.isFinishing &&
                    !activity.isDestroyed &&
                    activity.hasWindowFocus()
                remoteHomeScreenshotRequestSafe(
                    state = latestHomeState,
                    windowReady = windowReady,
                    sensitiveOverlay = hasSensitiveLocalOverlay(),
                )
            },
            screenshotProtectedContent = { screenshotCapturePort.isProtectedNow() },
            sensitiveContentGeneration = { sensitiveContentGeneration.get() },
            onScreenshotUiState = { state ->
                val previous = _screenshotUi.value
                _screenshotUi.value = state
                if (state is ScreenshotUiState.AwaitingApproval) {
                    resetLocalFieldFocus()
                    scheduleScreenshotTicks()
                } else {
                    if (previous is ScreenshotUiState.AwaitingApproval) resetLocalFieldFocus()
                    cancelScreenshotTicks()
                }
            },
        )
        val transferBinding = TransferReceiverBinding.fromIdentity(identity)
        val transferController = TransferReceiverController(
            binding = transferBinding,
            transport = OkHttpTransferContentTransport(identity, clock),
            tempStore = AndroidNoBackupTransferTempStore(appContext),
            decoder = AndroidTransferImageDecoder(),
            clock = clock,
        )
        val transferSession = TransferServerSession(
            binding = transferBinding,
            controller = transferController,
            approvalTransport = OkHttpTransferApprovalTransport(identity, clock),
            clock = clock,
        )
        currentTransferController = transferController
        currentTransferSession = transferSession
        _transferController.value = transferController
        _transferState.value = transferController.currentState
        _transferGuestApproval.value = null
        startTransferFlowCollectors(transferController, transferSession)
        val videoSession = if (transferCapabilities.video) {
            createAndroidVideoRuntimeSession(
                context = appContext,
                identity = identity,
                clock = clock,
                serialExecutor = serialExecutor,
                workerExecutor = videoExecutor,
                mainThread = androidVideoMainThreadRunner(mainThread),
                hooks = createVideoRuntimeHooks(coordinator),
            )
        } else {
            null
        }
        val videoDelegate = videoSession?.delegate
        currentVideoDelegate = videoDelegate
        _videoReceiver.value = videoSession?.receiver
        _videoState.value = videoDelegate?.state?.value ?: VideoTransferReceiverState()
        _videoGuestApproval.value = videoDelegate?.guestApproval?.value
        videoDelegate?.let { startVideoFlowCollectors(it) }
        val hooks = object : TvSocketHooks {
            override fun onStatus(status: TvSocketStatus) {
                if (activeGeneration.get() == generation) {
                    updateStatus {
                        it.copy(
                            socketState = status.state,
                            available = status.available,
                            lastSeen = status.lastSeen,
                            lastError = if (status.available) null else it.lastError,
                        )
                    }
                }
            }

            override fun onHelloAck(ack: HelloAck) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        currentTransferSession?.attachConnection(ack.connectionId, ack.instanceId)
                        currentVideoDelegate?.onConnectionAttached(ack.connectionId, ack.instanceId)
                        coordinator.onHelloAck(ack, now())
                    }
                }
            }

            override fun onHeartbeatAck(ack: HeartbeatAck) = Unit

            override fun onPairingPending(pending: PairingPendingEvent) {
                if (activeGeneration.get() == generation) {
                    RemoteHomePairingPendingRuntime.submitFromSocket(pending)
                }
            }

            override fun onCommand(command: ServerMessage.Command) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        coordinator.handleCommand(command, now())
                    }
                }
            }

            override fun onCommandCancel(cancel: ServerMessage.Cancel) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        coordinator.handleCancel(cancel, now())
                    }
                }
            }

            override fun onUpdateCommand(command: ServerMessage.UpdateCommand) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        coordinator.handleUpdateCommand(command, now())
                    }
                }
            }

            override fun onProfileCommit(commit: ProfileCommit) {
                if (activeGeneration.get() != generation) return
                if (activityRef == null) return
                serialExecutor.execute {
                    if (activeGeneration.get() == generation &&
                        currentCoordinator === coordinator &&
                        activityRef != null
                    ) {
                        coordinator.handleProfileCommit(commit, now())
                    }
                }
            }

            override fun onScreenshotRequest(request: ScreenshotRequest) {
                if (activeGeneration.get() != generation) return
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        coordinator.handleScreenshotRequest(request, now())
                    }
                }
            }

            override fun onTransferEvent(event: TransferServerEvent) {
                if (activeGeneration.get() != generation) return
                // Bump the capture/upload generation immediately on the socket
                // callback, before the serial/worker executors run, so any
                // asynchronous PixelCopy/upload callback rechecks and aborts.
                markSensitiveContentVisible()
                serialExecutor.execute {
                    if (activeGeneration.get() != generation || currentCoordinator !== coordinator) {
                        return@execute
                    }
                    val now = now()
                    // Privacy invariant: invalidate any pending approval,
                    // capture or upload BEFORE any owner/guest/video transfer
                    // can be offered, prompted, fetched or displayed.
                    coordinator.onPrivateContentVisible(now)
                    if (currentVideoDelegate?.isActiveOrGuestPrompt() == true) return@execute
                    val session = currentTransferSession ?: return@execute
                    when (val outcome = session.onServerEvent(event, now)) {
                        is TransferServerFrameOutcome.GuestApprovalPrompted -> {
                            // Latch the local transfer-approval modal before any
                            // physical key can accept it; only physical OK/Back
                            // later reaches decideGuestApproval.
                            coordinator.onPrivateContentVisible(now())
                            coordinator.onLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_GUEST, now())
                        }
                        is TransferServerFrameOutcome.Offered -> {
                            if (outcome.outcome is TransferOfferOutcome.ReadyToFetch) {
                                coordinator.onPrivateContentVisible(now())
                                submitTransferFetch(session, now())
                            }
                        }
                        is TransferServerFrameOutcome.Rejected -> Unit
                    }
                }
            }

            override fun onVideoTransferEvent(event: VideoTransferServerEvent) {
                if (activeGeneration.get() != generation) return
                markSensitiveContentVisible()
                serialExecutor.execute {
                    if (activeGeneration.get() != generation || currentCoordinator !== coordinator) {
                        return@execute
                    }
                    val delegate = currentVideoDelegate ?: return@execute
                    coordinator.onPrivateContentVisible(now())
                    delegate.onVideoTransferEvent(event)
                }
            }

            override fun onRevoked(event: RevokedEvent) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation) handleServerRevoked(event)
                }
            }

            override fun onProtocolMismatch(info: ProtocolMismatchInfo) {
                if (activeGeneration.get() == generation) {
                    updateStatus { it.copy(protocolMismatch = info) }
                }
            }

            override fun onUnavailable(lastSeen: Instant?) {
                serialExecutor.execute {
                    if (activeGeneration.get() == generation && currentCoordinator === coordinator) {
                        val hadTransferPrompt = hasTransferGuestPrompt()
                        val hadVideoPrompt = hasVideoGuestPrompt()
                        currentTransferSession?.onConnectionLost()
                        _transferGuestApproval.value = null
                        currentVideoDelegate?.onConnectionLost()
                        _videoGuestApproval.value = null
                        if (hadTransferPrompt) {
                            coordinator.onLocalApprovalModalClosed(
                                LocalApprovalKind.TRANSFER_GUEST,
                                "connection_lost",
                                now(),
                            )
                        }
                        if (hadVideoPrompt) {
                            coordinator.onLocalApprovalModalClosed(
                                LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                                "connection_lost",
                                now(),
                            )
                        }
                        coordinator.onConnectionClosed(now())
                    }
                }
                if (activeGeneration.get() == generation) {
                    updateStatus { it.copy(available = false, lastSeen = lastSeen) }
                }
            }

            override fun onServerError(error: SocketServerError) = Unit

            override fun onError(error: SocketError) {
                if (activeGeneration.get() == generation) {
                    updateStatus { it.copy(lastError = error) }
                }
            }
        }
        val socket = TvSocketClient(
            identity = identity,
            config = TvSocketConfig(
                app = versionInfo,
                capabilities = runtimeCapabilities,
                initialStateRevision = 0L,
            ),
            hooks = hooks,
            clock = clock,
            instanceId = instanceId,
        )
        transport.client = socket
        currentCoordinator = coordinator
        currentSocket = socket
        updateStatus {
            it.copy(
                paired = true,
                roomName = identity.roomName,
                socketState = TvSocketState.CONNECTING,
                available = false,
                protocolMismatch = null,
                revoked = null,
                lastError = null,
            )
        }
        val latest = latestHomeState
        coordinator.updateHostState(
            navigationState(latest.toHostState(roomName = identity.roomName, playback = coordinator.playbackSnapshot)),
        )
        catalogEntries(latest)?.let { coordinator.updateCatalog(it) }
        updateJob?.cancel()
        updateJob = updateScope.launch {
            updateEngine.state.collect {
                serialExecutor.execute {
                    if (currentCoordinator === coordinator) coordinator.publishUpdateState()
                }
            }
        }
        socket.start()
    }

    private fun stopCurrentForBackground() {
        val socket = currentSocket ?: return
        val coordinator = currentCoordinator
        val hadTransferPrompt = hasTransferGuestPrompt()
        val hadVideoPrompt = hasVideoGuestPrompt()
        currentTransferSession?.onLifecycleStop()
        cancelTransferTicks()
        currentTransferController?.let { _transferState.value = it.currentState }
        _transferGuestApproval.value = null
        currentVideoDelegate?.onLifecycleStop()
        cancelVideoTicks()
        currentVideoDelegate?.let { _videoState.value = it.state.value }
        _videoGuestApproval.value = null
        if (hadTransferPrompt) {
            coordinator?.onLocalApprovalModalClosed(
                LocalApprovalKind.TRANSFER_GUEST,
                "lifecycle_stop",
                now(),
            )
        }
        if (hadVideoPrompt) {
            coordinator?.onLocalApprovalModalClosed(
                LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                "lifecycle_stop",
                now(),
            )
        }
        if (navigation?.available() == true && activityRef == null &&
            _guestApproval.value == null && _screenshotUi.value == ScreenshotUiState.Idle
        ) {
            applyHomeState(latestHomeState)
            return
        }
        coordinator?.onConnectionClosed(now())
        runCatching { socket.stop() }
        _guestApproval.value = null
        _screenshotUi.value = ScreenshotUiState.Idle
        cancelGuestApprovalTicks()
        cancelScreenshotTicks()
        updateStatus { it.copy(socketState = TvSocketState.STOPPED, available = false) }
    }

    private fun handleServerRevoked(event: RevokedEvent) {
        runCatching { repository.handleServerRevocation() }
        discardCurrentSession(updateStatus = false)
        updateStatus {
            it.copy(
                paired = false,
                roomName = "",
                socketState = TvSocketState.REVOKED,
                available = false,
                revoked = event,
                lastSeen = event.revokedAt,
            )
        }
    }

    private fun discardCurrentSession(updateStatus: Boolean = true) {
        activeGeneration.incrementAndGet()
        val socket = currentSocket
        val coordinator = currentCoordinator
        currentSocket = null
        currentCoordinator = null
        updateJob?.cancel()
        updateJob = null
        _guestApproval.value = null
        _screenshotUi.value = ScreenshotUiState.Idle
        cancelGuestApprovalTicks()
        cancelScreenshotTicks()
        val transferSession = currentTransferSession
        val hadTransferPrompt = hasTransferGuestPrompt()
        currentTransferSession = null
        currentTransferController = null
        cancelTransferTicks()
        transferFlowJob?.cancel()
        transferFlowJob = null
        runCatching { transferSession?.onPairingRevoked() }
        _transferController.value = null
        _transferGuestApproval.value = null
        _transferState.value = TransferReceiverState()
        if (hadTransferPrompt) {
            coordinator?.onLocalApprovalModalClosed(
                LocalApprovalKind.TRANSFER_GUEST,
                "pairing_revoked",
                now(),
            )
        }
        val videoDelegate = currentVideoDelegate
        val hadVideoPrompt = hasVideoGuestPrompt()
        currentVideoDelegate = null
        cancelVideoTicks()
        videoFlowJob?.cancel()
        videoFlowJob = null
        runCatching { videoDelegate?.onPairingRevoked() }
        runCatching { videoDelegate?.release() }
        _videoReceiver.value = null
        _videoState.value = VideoTransferReceiverState()
        _videoGuestApproval.value = null
        if (hadVideoPrompt) {
            coordinator?.onLocalApprovalModalClosed(
                LocalApprovalKind.TRANSFER_VIDEO_GUEST,
                "pairing_revoked",
                now(),
            )
        }
        coordinator?.onConnectionClosed(now())
        runCatching { socket?.stop() }
        runCatching { linkDispatcher.release() }
        if (updateStatus) {
            this.updateStatus { it.copy(paired = false, roomName = "", socketState = TvSocketState.IDLE, available = false) }
        }
    }

    private fun startTransferFlowCollectors(
        controller: TransferReceiverController,
        session: TransferServerSession,
    ) {
        transferFlowJob?.cancel()
        transferFlowJob = updateScope.launch {
            launch {
                controller.state.collect { state ->
                    if (currentTransferController === controller) {
                        _transferState.value = state
                        if (isSensitiveTransferState(state)) {
                            markSensitiveContentVisible()
                            serialExecutor.execute {
                                if (currentTransferController === controller) {
                                    currentCoordinator?.onPrivateContentVisible(now())
                                }
                            }
                        }
                    }
                }
            }
            launch {
                session.guestApproval.collect { prompt ->
                    if (currentTransferSession === session) {
                        val previousId = _transferGuestApproval.value?.requestId
                        _transferGuestApproval.value = prompt
                        if (prompt != null && prompt.requestId != previousId) {
                            markSensitiveContentVisible()
                            serialExecutor.execute {
                                if (currentTransferSession === session) {
                                    currentCoordinator?.onPrivateContentVisible(now())
                                }
                            }
                        }
                    }
                }
            }
        }
        scheduleTransferTicks()
    }

    private fun startVideoFlowCollectors(delegate: AndroidVideoRuntimeDelegate) {
        videoFlowJob?.cancel()
        videoFlowJob = updateScope.launch {
            launch {
                delegate.state.collect { state ->
                    if (currentVideoDelegate === delegate) {
                        _videoState.value = state
                        if (isSensitiveVideoState(state)) {
                            markSensitiveContentVisible()
                            serialExecutor.execute {
                                if (currentVideoDelegate === delegate) {
                                    currentCoordinator?.onPrivateContentVisible(now())
                                }
                            }
                        }
                    }
                }
            }
            launch {
                delegate.guestApproval.collect { prompt ->
                    if (currentVideoDelegate === delegate) {
                        val previousId = _videoGuestApproval.value?.requestId
                        _videoGuestApproval.value = prompt
                        if (prompt != null && prompt.requestId != previousId) {
                            markSensitiveContentVisible()
                            serialExecutor.execute {
                                if (currentVideoDelegate === delegate) {
                                    currentCoordinator?.onPrivateContentVisible(now())
                                }
                            }
                        }
                    }
                }
            }
        }
        scheduleVideoTicks()
    }

    private fun submitTransferFetch(session: TransferServerSession, now: Instant) {
        transferExecutor.execute {
            if (currentTransferSession === session) {
                session.controller.fetchPending(now)
            }
        }
    }

    private fun scheduleTransferTicks() {
        cancelTransferTicks()
        val session = currentTransferSession ?: return
        transferTicksRunning = true
        transferTickFuture = timerScheduler.schedule(
            {
                transferExecutor.execute {
                    if (transferTicksRunning && currentTransferSession === session) {
                        session.tick(now())
                        scheduleTransferTickOnce(session)
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun scheduleTransferTickOnce(session: TransferServerSession) {
        if (!transferTicksRunning || currentTransferSession !== session) return
        transferTickFuture = timerScheduler.schedule(
            {
                transferExecutor.execute {
                    if (transferTicksRunning && currentTransferSession === session) {
                        session.tick(now())
                        scheduleTransferTickOnce(session)
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun cancelTransferTicks() {
        transferTicksRunning = false
        transferTickFuture?.cancel(false)
        transferTickFuture = null
    }

    private fun scheduleVideoTicks() {
        cancelVideoTicks()
        val delegate = currentVideoDelegate ?: return
        videoTicksRunning = true
        scheduleVideoTickOnce(delegate)
    }

    private fun scheduleVideoTickOnce(delegate: AndroidVideoRuntimeDelegate) {
        if (!videoTicksRunning || currentVideoDelegate !== delegate) return
        videoTickFuture = timerScheduler.schedule(
            {
                serialExecutor.execute {
                    if (videoTicksRunning && currentVideoDelegate === delegate) {
                        delegate.tick()
                        scheduleVideoTickOnce(delegate)
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun cancelVideoTicks() {
        videoTicksRunning = false
        videoTickFuture?.cancel(false)
        videoTickFuture = null
    }

    private fun scheduleGuestApprovalTicks() {
        cancelGuestApprovalTicks()
        guestTickFuture = timerScheduler.schedule(
            {
                serialExecutor.execute {
                    val coordinator = currentCoordinator ?: return@execute
                    coordinator.tick(now())
                    if (coordinator.pendingApprovalRequestId != null) {
                        scheduleGuestApprovalTickOnce()
                    } else {
                        cancelGuestApprovalTicks()
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun scheduleGuestApprovalTickOnce() {
        guestTickFuture = timerScheduler.schedule(
            {
                serialExecutor.execute {
                    val coordinator = currentCoordinator ?: return@execute
                    coordinator.tick(now())
                    if (coordinator.pendingApprovalRequestId != null) {
                        scheduleGuestApprovalTickOnce()
                    } else {
                        cancelGuestApprovalTicks()
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun cancelGuestApprovalTicks() {
        guestTickFuture?.cancel(false)
        guestTickFuture = null
    }

    private fun scheduleScreenshotTicks() {
        cancelScreenshotTicks()
        screenshotTickFuture = timerScheduler.schedule(
            {
                serialExecutor.execute {
                    val coordinator = currentCoordinator ?: return@execute
                    coordinator.onScreenshotTick(now())
                    if (coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval) {
                        scheduleScreenshotTickOnce()
                    } else {
                        cancelScreenshotTicks()
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun scheduleScreenshotTickOnce() {
        screenshotTickFuture = timerScheduler.schedule(
            {
                serialExecutor.execute {
                    val coordinator = currentCoordinator ?: return@execute
                    coordinator.onScreenshotTick(now())
                    if (coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval) {
                        scheduleScreenshotTickOnce()
                    } else {
                        cancelScreenshotTicks()
                    }
                }
            },
            1L,
            TimeUnit.SECONDS,
        )
    }

    private fun cancelScreenshotTicks() {
        screenshotTickFuture?.cancel(false)
        screenshotTickFuture = null
    }

    private fun updateStatus(transform: (RemoteRuntimeStatus) -> RemoteRuntimeStatus) {
        _status.update(transform)
    }

    private fun now(): Instant = Instant.now(clock)

    private val iconExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "masach-app-icons").apply { isDaemon = true }
    }
    private val iconCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Renders the app's banner or launcher icon to a small PNG data URI, cached per package. */
    private fun appIconDataUri(packageId: String): String? {
        iconCache[packageId]?.let { return it }
        return try {
            val pm = appContext.packageManager
            val drawable = pm.getApplicationIcon(packageId)
            val size = 96
            val bitmap = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
            val canvas = android.graphics.Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            val out = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            val uri = "data:image/png;base64," +
                android.util.Base64.encodeToString(out.toByteArray(), android.util.Base64.NO_WRAP)
            if (uri.length > io.github.davidrotner.masach.remote.socket.SocketMessages.MAX_ICON_DATA_URI) null else uri.also { iconCache[packageId] = it }
        } catch (_: Exception) {
            null
        }
    }

    private inner class SocketTransport : RemoteSessionTransport {
        @Volatile var client: TvSocketClient? = null

        override fun sendState(state: TvDeviceState): SocketSendResult =
            client?.sendState(state) ?: SocketSendResult.NotConnected

        override fun sendAppCatalog(catalogRevision: Int, visibleApps: List<TvCatalogApp>): SocketSendResult {
            val current = client ?: return SocketSendResult.NotConnected
            val result = current.sendAppCatalog(catalogRevision, visibleApps)
            if (result is SocketSendResult.Sent) {
                val packages = visibleApps.map { it.packageId }
                iconExecutor.execute {
                    for (packageId in packages) {
                        if (client !== current) return@execute
                        val icon = appIconDataUri(packageId) ?: continue
                        current.sendAppIcon(packageId, icon)
                    }
                }
            }
            return result
        }

        override fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult =
            client?.acknowledgeCommand(terminal) ?: SocketSendResult.NotConnected

        override fun acknowledgeUpdate(terminal: UpdateTerminal): SocketSendResult =
            client?.acknowledgeUpdate(terminal) ?: SocketSendResult.NotConnected

        override fun sendUpdateState(json: String): SocketSendResult =
            client?.sendUpdateState(json) ?: SocketSendResult.NotConnected

        override fun acknowledgeProfile(result: ProfileResult): SocketSendResult =
            client?.acknowledgeProfile(result) ?: SocketSendResult.NotConnected

        override fun acknowledgeScreenshot(result: io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage): SocketSendResult =
            client?.acknowledgeScreenshotResult(result) ?: SocketSendResult.NotConnected
    }
}
