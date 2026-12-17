package io.github.davidrotner.masach.remote.session

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandOutcome
import io.github.davidrotner.masach.remote.commands.CommandParams
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.LocalFieldControlPort
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCaptureAttempt
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCaptureOutcome
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCapturePort
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRejectionCode
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultStatus
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUiState
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadJob
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadOutcome
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadPort
import io.github.davidrotner.masach.remote.socket.HelloAck
import io.github.davidrotner.masach.remote.socket.ProtocolVersionRange
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import io.github.davidrotner.masach.remote.socket.TvCatalogApp
import io.github.davidrotner.masach.remote.socket.TvDeviceCapabilities
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.socket.TvHomeScreenshotCapabilities
import io.github.davidrotner.masach.remote.socket.TvLocalFieldTypingCapabilities
import io.github.davidrotner.masach.remote.updates.ContractChannel
import io.github.davidrotner.masach.remote.updates.RemoteUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Local21CoordinatorTest {
    private val now: Instant = Instant.parse("2026-12-16T10:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val deviceId = "dev_synthetic_living"
    private val roomId = "room_synthetic_living"
    private val instanceId = "instance_synthetic_0001"
    private val connectionId = "conn_synthetic_0001"
    private val png: ByteArray = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9RYVFHYAAAAASUVORK5CYII=",
    )

    private fun capabilities(): TvDeviceCapabilities = TvDeviceCapabilities(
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
        localFieldTyping = TvLocalFieldTypingCapabilities(supported = true),
        homeScreenshot = TvHomeScreenshotCapabilities(supported = true),
    )

    private class FakeTransport : RemoteSessionTransport {
        val states = ArrayList<TvDeviceState>()
        val commandResults = ArrayList<CommandTerminal>()
        val updateResults = ArrayList<UpdateTerminal>()
        val screenshotResults = ArrayList<ScreenshotResultMessage>()
        val updateStates = ArrayList<String>()
        val catalogs = ArrayList<Pair<Int, List<TvCatalogApp>>>()
        var sendResult: SocketSendResult = SocketSendResult.Sent
        override fun sendState(state: TvDeviceState): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) states += state
            return sendResult
        }
        override fun sendAppCatalog(catalogRevision: Int, visibleApps: List<TvCatalogApp>): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) catalogs += catalogRevision to visibleApps
            return sendResult
        }
        override fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) commandResults += terminal
            return sendResult
        }
        override fun acknowledgeUpdate(terminal: UpdateTerminal): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) updateResults += terminal
            return sendResult
        }
        override fun sendUpdateState(json: String): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) updateStates += json
            return sendResult
        }
        override fun acknowledgeScreenshot(result: ScreenshotResultMessage): SocketSendResult {
            if (sendResult is SocketSendResult.Sent) screenshotResults += result
            return sendResult
        }
    }

    private class FakeUpdateEngine : RemoteUpdateEngine {
        override val state = MutableStateFlow(
            UpdateState(
                initialized = true,
                installedVersionCode = 2L,
                installedVersionName = "1.1.0",
                installedIdentitySupported = true,
                mode = UpdateMode.MANUAL,
                trustAnchorConfigured = true,
            ),
        )
        override fun checkNow(): UpdateCommandResult = UpdateCommandResult.Accepted("check")
        override fun downloadUpdate(): UpdateCommandResult = UpdateCommandResult.Accepted("download")
        override fun applyModeAndSchedule(mode: UpdateMode): UpdateCommandResult =
            UpdateCommandResult.Accepted("mode")
    }

    private class FakeHome : HomeControlPort {
        val calls = ArrayList<String>()
        override fun navigate(direction: NavigationDirection) { calls += "nav:${direction.wire}" }
        override fun select() { calls += "select" }
        override fun back() { calls += "back" }
        override fun openApp(packageId: String): Boolean {
            calls += "open:$packageId"
            return true
        }
    }

    private class FakeField : LocalFieldControlPort {
        val calls = ArrayList<Triple<LocalFieldToken, String, String>>()
        override fun applyText(fieldToken: LocalFieldToken, focusId: String, text: String): Boolean {
            calls += Triple(fieldToken, focusId, text)
            return true
        }
    }

    private class FakeCapture : ScreenshotCapturePort {
        data class Invocation(
            val attempt: ScreenshotCaptureAttempt,
            val shouldKeep: () -> Boolean,
            val onResult: (Long, ScreenshotCaptureOutcome) -> Unit,
        )
        val invocations = ArrayList<Invocation>()
        val cancelled = ArrayList<Long>()
        override fun capture(
            attempt: ScreenshotCaptureAttempt,
            shouldKeep: () -> Boolean,
            onResult: (Long, ScreenshotCaptureOutcome) -> Unit,
        ) {
            invocations += Invocation(attempt, shouldKeep, onResult)
        }
        override fun cancel(token: Long) { cancelled += token }
    }

    private class FakeUpload : ScreenshotUploadPort {
        data class Invocation(
            val job: ScreenshotUploadJob,
            val isCancelled: () -> Boolean,
            val onResult: (Long, ScreenshotUploadOutcome) -> Unit,
        )
        val invocations = ArrayList<Invocation>()
        val cancelled = ArrayList<Long>()
        override fun upload(
            job: ScreenshotUploadJob,
            isCancelled: () -> Boolean,
            onResult: (Long, ScreenshotUploadOutcome) -> Unit,
        ) {
            invocations += Invocation(job, isCancelled, onResult)
        }
        override fun cancel(token: Long) { cancelled += token }
    }

    private class Env(
        val coordinator: RemoteSessionCoordinator,
        val transport: FakeTransport,
        val home: FakeHome,
        val field: FakeField,
        val capture: FakeCapture,
        val upload: FakeUpload,
        val uiEvents: MutableList<ScreenshotUiState>,
    )

    private fun host(
        localField: LocalFieldFocus? = null,
        foreground: ForegroundState = ForegroundState.HOME,
        remote: RemoteControlStatus = RemoteControlStatus.ACTIVE,
        roomName: String = "סלון",
    ): HostState = HostState(
        foreground = foreground,
        remote = remote,
        localApproval = LocalApprovalState.inactive(),
        approvedPackages = setOf("com.example.synthetic.player"),
        roomName = roomName,
        localField = localField,
    )

    private fun env(
        caps: TvDeviceCapabilities = capabilities(),
        initialState: HostState = host(),
        screenshotCaptureSafe: () -> Boolean = { true },
        screenshotRequestSafe: () -> Boolean = screenshotCaptureSafe,
        screenshotCanShowUi: () -> Boolean = { true },
        sensitiveContentGeneration: () -> Long = { 0L },
    ): Env {
        val transport = FakeTransport()
        val home = FakeHome()
        val field = FakeField()
        val capture = FakeCapture()
        val upload = FakeUpload()
        val uiEvents = ArrayList<ScreenshotUiState>()
        val coordinator = RemoteSessionCoordinator(
            identity = RemoteSessionIdentity(
                deviceId = deviceId,
                roomId = roomId,
                roomName = "סלון",
                instanceId = instanceId,
                channel = ContractChannel.STABLE,
                gitRevision = "abcdef0123456789abcdef0123456789abcdef01",
            ),
            transport = transport,
            home = home,
            link = object : LinkControlPort {
                override fun open(request: LinkOpenRequest): LinkOpenResult =
                    LinkOpenResult.Rejected(io.github.davidrotner.masach.remote.commands.CommandRejectionCode.ACTION_NOT_SUPPORTED)
            },
            player = object : PlayerControlPort {
                override fun stopPlayback(): StopPlaybackResult = StopPlaybackResult.Stopped
            },
            localApproval = object : LocalApprovalModalPort {
                override fun showGuestLinkApproval(
                    prompt: io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt,
                ): Boolean = false
                override fun dismissApprovalModal(kind: LocalApprovalKind) = Unit
            },
            updateEngine = FakeUpdateEngine(),
            clock = clock,
            initialState = initialState,
            capabilities = caps,
            localField = field,
            screenshotCapture = capture,
            screenshotUpload = upload,
            screenshotCaptureSafe = screenshotCaptureSafe,
            screenshotRequestSafe = screenshotRequestSafe,
            screenshotCanShowUi = screenshotCanShowUi,
            sensitiveContentGeneration = sensitiveContentGeneration,
            onScreenshotUiState = { uiEvents += it },
        )
        return Env(coordinator, transport, home, field, capture, upload, uiEvents)
    }

    private fun helloAck(): HelloAck = HelloAck(
        connectionId = connectionId,
        deviceId = deviceId,
        instanceId = instanceId,
        negotiatedProtocol = "1.0",
        supportedProtocol = ProtocolVersionRange("1.0", "1.0"),
        serverTime = now,
        heartbeatIntervalMs = 15_000,
        heartbeatTimeoutMs = 45_000,
        commandExpiryMs = 2_000,
        openLinkExpiryMs = 10_000,
        updateCommandExpiryMs = 5_000,
        dedupeWindowMs = 600_000,
        hubCapabilities = mapOf("commandBroker" to true),
        hubLocalFieldTyping = true,
        hubHomeScreenshot = true,
    )

    private fun fieldCommand(
        sequence: Int,
        requestId: String,
        focusId: String,
        text: String,
        role: CommandRole = CommandRole.ROOM_OWNER,
    ) = ServerMessage.Command(
        connectionId = connectionId,
        targetInstanceId = instanceId,
        requestId = requestId,
        sequence = sequence,
        issuedAt = now,
        expiresAt = now.plusSeconds(2),
        role = role,
        grantId = if (role == CommandRole.ROOM_OWNER) "grant_synthetic_owner_001" else "grant_synthetic_family_0001",
        action = CommandAction.FIELD_TYPE,
        params = CommandParams.FieldType(LocalFieldToken.NICKNAME, focusId, text),
    )

    private fun screenshotRequest(requestId: String = "shot_synthetic_0001") = ScreenshotRequest(
        connectionId = connectionId,
        targetInstanceId = instanceId,
        requestId = requestId,
        issuedAt = now,
        expiresAt = now.plusSeconds(30),
        role = CommandRole.ROOM_OWNER,
        grantId = "grant_synthetic_owner_001",
        approvalMode = "physical_remote_per_capture",
        captureScope = "masach_home_window",
        format = "png",
        maxBytes = 4_194_304,
    )

    @Test
    fun actualGateFieldTypingIsOwnerFocusBoundAndStateIncludesLocalField() {
        val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val e = env(initialState = host(localField = focus))
        e.coordinator.onHelloAck(helloAck(), now)
        assertEquals(focus, e.transport.states.last().localField)
        val caps = e.transport.states.last().capabilities
        assertEquals(TvLocalFieldTypingCapabilities(supported = true), caps.localFieldTyping)
        assertEquals(TvHomeScreenshotCapabilities(supported = true), caps.homeScreenshot)
        assertTrue(CommandAction.FIELD_TYPE in caps.supportedActions)

        e.coordinator.handleCommand(fieldCommand(1, "req_synthetic_field_0001", focus.focusId, "דנה"), now.plusMillis(100))
        val applied = e.transport.commandResults.single()
        assertEquals(TerminalStatus.APPLIED, applied.status)
        assertEquals(CommandOutcome.FIELD_TYPED, applied.result?.outcome)
        assertEquals(listOf(Triple(LocalFieldToken.NICKNAME, focus.focusId, "דנה")), e.field.calls)
        assertFalse(applied.toString().contains("דנה"))

        // Family cannot type even with a matching focus.
        e.coordinator.handleCommand(
            fieldCommand(2, "req_synthetic_field_0002", focus.focusId, "x", role = CommandRole.FAMILY_REMOTE),
            now.plusMillis(150),
        )
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.FIELD_NOT_SUPPORTED,
            e.transport.commandResults.last().rejection?.code,
        )
        assertEquals(1, e.field.calls.size)

        // Blur updates published state with localField=null and rejects stale focus.
        e.coordinator.updateHostState(host(localField = null))
        assertNull(e.transport.states.last().localField)
        val stateCount = e.transport.states.size
        assertTrue(e.transport.states.last().capabilities.localFieldTyping.supported)
        e.coordinator.handleCommand(
            fieldCommand(3, "req_synthetic_field_0003", focus.focusId, "דנה"),
            now.plusMillis(250),
        )
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.FIELD_NOT_ACTIVE,
            e.transport.commandResults.last().rejection?.code,
        )
        assertEquals(1, e.field.calls.size)
        assertEquals(stateCount, e.transport.states.size)
        assertTrue(e.home.calls.isEmpty())
    }

    @Test
    fun screenshotRequestUsesPhysicalModalOnceAndFocusLossAfterApprovalBlocksUpload() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), now)
        e.coordinator.handleScreenshotRequest(screenshotRequest(), now)
        val modalState = e.transport.states.last()
        assertEquals(ForegroundState.APPROVAL_MODAL, modalState.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, modalState.remote.status)
        assertEquals(LocalApprovalKind.SCREENSHOT, modalState.localApproval.kind)
        assertTrue(modalState.localApproval.active)
        assertNull(modalState.localField)
        assertTrue(e.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)
        assertTrue(e.capture.invocations.isEmpty())
        assertTrue(e.upload.invocations.isEmpty())
        assertTrue(e.transport.screenshotResults.isEmpty())

        // Network commands cannot approve/capture while physical modal is open.
        e.coordinator.handleCommand(
            fieldCommand(1, "req_synthetic_field_0180", "fld_none_00000001", "x"),
            now.plusMillis(10),
        )
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.FIELD_NOT_ACTIVE,
            e.transport.commandResults.last().rejection?.code,
        )
        assertTrue(e.capture.invocations.isEmpty())

        // Physical OK starts one scoped capture; UI modal hides before capture.
        e.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(100))
        assertEquals(1, e.capture.invocations.size)
        val capture = e.capture.invocations.single()
        assertTrue(capture.shouldKeep())
        assertTrue(e.coordinator.currentScreenshotUiState() is ScreenshotUiState.Idle)
        // Still latched approval modal during capture/upload to block remote approval.
        assertEquals(ForegroundState.APPROVAL_MODAL, e.transport.states.last().foreground)

        // Focus/lifecycle loss after approval invalidates before capture result.
        e.coordinator.updateHostState(
            host(foreground = ForegroundState.UNKNOWN, remote = RemoteControlStatus.PAUSED),
        )
        assertTrue(e.capture.cancelled.isNotEmpty())
        assertFalse(capture.shouldKeep())
        val rejected = e.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.REJECTED, rejected.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, rejected.rejection?.code)
        assertEquals(ForegroundState.UNKNOWN, e.transport.states.last().foreground)
        assertFalse(e.transport.states.last().localApproval.active)

        // Late capture callback is discarded, zeroed and never uploaded.
        val latePng = png.copyOf()
        capture.onResult(capture.attempt.token, ScreenshotCaptureOutcome.Captured(latePng))
        assertTrue(latePng.all { it == 0.toByte() })
        assertTrue(e.upload.invocations.isEmpty())
        assertTrue(e.transport.screenshotResults.size == 1)
    }

    @Test
    fun screenshotUploadSuccessAndCancellationDuringUploadClearAndCompleteTruthfully() {
        // Success path: one capture, one upload, no extra rejection result, state back to Home.
        val ok = env()
        ok.coordinator.onHelloAck(helloAck(), now)
        ok.coordinator.handleScreenshotRequest(screenshotRequest(), now)
        ok.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(10))
        val capture = ok.capture.invocations.single()
        val pngForUpload = png.copyOf()
        capture.onResult(capture.attempt.token, ScreenshotCaptureOutcome.Captured(pngForUpload))
        assertTrue(pngForUpload.all { it == 0.toByte() })
        val upload = ok.upload.invocations.single()
        assertFalse(upload.isCancelled())
        val body = upload.job.body
        assertFalse(body.all { it == 0.toByte() })
        upload.onResult(upload.job.token, ScreenshotUploadOutcome.Sent)
        assertTrue(body.all { it == 0.toByte() })
        assertTrue(ok.transport.screenshotResults.isEmpty())
        assertTrue(ok.uiEvents.filterIsInstance<ScreenshotUiState.Feedback>().last().sent)
        assertEquals(ForegroundState.HOME, ok.transport.states.last().foreground)
        assertFalse(ok.transport.states.last().localApproval.active)

        // Room change during upload cancels and sends cancelled result; late success ignored.
        val cancel = env()
        cancel.coordinator.onHelloAck(helloAck(), now)
        cancel.coordinator.handleScreenshotRequest(screenshotRequest(), now)
        cancel.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(10))
        val cap2 = cancel.capture.invocations.single()
        cap2.onResult(cap2.attempt.token, ScreenshotCaptureOutcome.Captured(png.copyOf()))
        val up2 = cancel.upload.invocations.single()
        assertFalse(up2.isCancelled())
        cancel.coordinator.updateHostState(host(roomName = "חדר אחר"))
        assertTrue(up2.isCancelled())
        assertTrue(cancel.upload.cancelled.contains(up2.job.token))
        assertTrue(up2.job.body.all { it == 0.toByte() })
        val cancelled = cancel.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.rejection)
        val resultsBefore = cancel.transport.screenshotResults.size
        val statesBefore = cancel.transport.states.size
        up2.onResult(up2.job.token, ScreenshotUploadOutcome.Sent)
        assertEquals(resultsBefore, cancel.transport.screenshotResults.size)
        assertEquals(statesBefore, cancel.transport.states.size)
    }

    @Test
    fun legacyCapabilitiesFailClosedForScreenshotAndFieldTyping() {
        val legacy = env(caps = TvDeviceCapabilities())
        legacy.coordinator.onHelloAck(helloAck(), now)
        legacy.coordinator.handleScreenshotRequest(screenshotRequest(), now)
        val failed = legacy.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.FAILED, failed.status)
        assertEquals(ScreenshotRejectionCode.UNSUPPORTED, failed.rejection?.code)
        assertTrue(legacy.capture.invocations.isEmpty())
        assertTrue(legacy.upload.invocations.isEmpty())
        assertTrue(legacy.uiEvents.isEmpty())
        assertEquals(ForegroundState.HOME, legacy.transport.states.last().foreground)
        assertFalse(legacy.transport.states.last().capabilities.localFieldTyping.supported)
        assertNull(legacy.transport.states.last().localField)

        legacy.coordinator.handleCommand(
            fieldCommand(1, "req_synthetic_field_legacy", "fld_synthetic_0001", "x"),
            now.plusMillis(100),
        )
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.ACTION_NOT_SUPPORTED,
            legacy.transport.commandResults.single().rejection?.code,
        )
        assertTrue(legacy.field.calls.isEmpty())
    }

    @Test
    fun screenshotRequestBlursNicknameFocusAndOwnScreenshotModalNeverSelfCancels() {
        val oldFocus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val newFocus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0002")
        val e = env(initialState = host(localField = oldFocus))
        e.coordinator.onHelloAck(helloAck(), now)
        assertEquals(oldFocus, e.transport.states.last().localField)

        // Valid Home-only request while nickname focus is active blurs it and
        // opens the approval modal instead of rejecting not_foreground.
        e.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(100))
        assertTrue(e.transport.screenshotResults.isEmpty())
        assertTrue(e.capture.invocations.isEmpty())
        assertEquals(ScreenshotUiState.AwaitingApproval::class.java, e.coordinator.currentScreenshotUiState()::class.java)
        val modalState = e.transport.states.last()
        assertEquals(ForegroundState.APPROVAL_MODAL, modalState.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, modalState.remote.status)
        assertEquals(LocalApprovalKind.SCREENSHOT, modalState.localApproval.kind)
        assertTrue(modalState.localApproval.active)
        assertNull(modalState.localField)

        // Home truthfully publishes its own ScreenshotApproval modal; this must
        // not self-cancel the pending physical approval.
        e.coordinator.updateHostState(
            HostState(
                foreground = ForegroundState.APPROVAL_MODAL,
                remote = RemoteControlStatus.APPROVAL_MODAL,
                localApproval = LocalApprovalState.active(LocalApprovalKind.SCREENSHOT),
                approvedPackages = setOf("com.example.synthetic.player"),
                roomName = "סלון",
                localField = null,
            ),
        )
        assertTrue(e.transport.screenshotResults.isEmpty())
        assertTrue(e.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)

        // Physical OK still captures after the modal state was published;
        // Home hides its approval overlay and publishes clean Active Home.
        e.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(200))
        e.coordinator.updateHostState(host())
        assertEquals(1, e.capture.invocations.size)
        val capture = e.capture.invocations.single()
        assertTrue(capture.shouldKeep())
        val capturedPng = png.copyOf()
        capture.onResult(capture.attempt.token, ScreenshotCaptureOutcome.Captured(capturedPng))
        assertTrue(capturedPng.all { it == 0.toByte() })
        assertEquals(1, e.upload.invocations.size)
        val upload = e.upload.invocations.single()
        upload.onResult(upload.job.token, ScreenshotUploadOutcome.Sent)
        assertTrue(e.transport.screenshotResults.isEmpty())
        assertEquals(ForegroundState.HOME, e.transport.states.last().foreground)
        assertFalse(e.transport.states.last().localApproval.active)
        assertNull(e.transport.states.last().localField)

        // Old focusId cannot survive the modal; a fresh focusId is accepted.
        val oldCommand = fieldCommand(1, "req_synthetic_field_oldfocus", oldFocus.focusId, "x")
        e.coordinator.handleCommand(oldCommand, now.plusMillis(300))
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.FIELD_NOT_ACTIVE,
            e.transport.commandResults.last().rejection?.code,
        )
        assertTrue(e.field.calls.isEmpty())

        e.coordinator.onLocalApprovalModalOpened(LocalApprovalKind.SCREENSHOT, now.plusMillis(400))
        e.coordinator.onLocalApprovalModalClosed(LocalApprovalKind.SCREENSHOT, "dismissed", now.plusMillis(500))
        e.coordinator.updateHostState(host(localField = newFocus))
        e.coordinator.handleCommand(
            fieldCommand(2, "req_synthetic_field_newfocus", newFocus.focusId, "דנה"),
            now.plusMillis(600),
        )
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertEquals(listOf(Triple(LocalFieldToken.NICKNAME, newFocus.focusId, "דנה")), e.field.calls)
    }

    @Test
    fun privateContentInvalidatesBeforeApprovalCaptureAndUploadWithLateCallbacksZeroed() {
        // Pending approval is invalidated before any private transfer fetch/display.
        val approval = env()
        approval.coordinator.onHelloAck(helloAck(), now)
        approval.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        assertTrue(approval.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)
        approval.coordinator.onPrivateContentVisible(now.plusMillis(20))
        val rejectedApproval = approval.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.REJECTED, rejectedApproval.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, rejectedApproval.rejection?.code)
        assertFalse(approval.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)
        assertTrue(approval.coordinator.currentScreenshotUiState() is ScreenshotUiState.Feedback)
        assertEquals(ForegroundState.HOME, approval.transport.states.last().foreground)
        assertFalse(approval.transport.states.last().localApproval.active)
        approval.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(30))
        assertTrue(approval.capture.invocations.isEmpty())
        assertTrue(approval.upload.invocations.isEmpty())
        approval.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(40))
        assertEquals(ScreenshotRejectionCode.OUT_OF_ORDER, approval.transport.screenshotResults.last().rejection?.code)
        assertTrue(approval.capture.invocations.isEmpty())

        // Capture in flight: port is cancelled, late PixelCopy callback is
        // zeroed and no upload or duplicate result is produced.
        val captureEnv = env()
        captureEnv.coordinator.onHelloAck(helloAck(), now)
        captureEnv.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        captureEnv.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(20))
        val capture = captureEnv.capture.invocations.single()
        captureEnv.coordinator.onPrivateContentVisible(now.plusMillis(30))
        assertTrue(captureEnv.capture.cancelled.contains(capture.attempt.token))
        assertFalse(capture.shouldKeep())
        val captureResult = captureEnv.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.REJECTED, captureResult.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, captureResult.rejection?.code)
        val latePng = png.copyOf()
        capture.onResult(capture.attempt.token, ScreenshotCaptureOutcome.Captured(latePng))
        assertTrue(latePng.all { it == 0.toByte() })
        assertTrue(captureEnv.upload.invocations.isEmpty())
        assertEquals(1, captureEnv.transport.screenshotResults.size)
        assertFalse(captureEnv.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)

        // Upload in flight: body cleared, port cancelled, late Sent/Failed ignored.
        val uploadEnv = env()
        uploadEnv.coordinator.onHelloAck(helloAck(), now)
        uploadEnv.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        uploadEnv.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(20))
        val uploadCapture = uploadEnv.capture.invocations.single()
        uploadCapture.onResult(uploadCapture.attempt.token, ScreenshotCaptureOutcome.Captured(png.copyOf()))
        val upload = uploadEnv.upload.invocations.single()
        assertFalse(upload.isCancelled())
        uploadEnv.coordinator.onPrivateContentVisible(now.plusMillis(30))
        assertTrue(uploadEnv.upload.cancelled.contains(upload.job.token))
        assertTrue(upload.isCancelled())
        assertTrue(upload.job.body.all { it == 0.toByte() })
        val uploadResult = uploadEnv.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.REJECTED, uploadResult.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, uploadResult.rejection?.code)
        val stateCountBeforeLate = uploadEnv.transport.states.size
        upload.onResult(upload.job.token, ScreenshotUploadOutcome.Sent)
        upload.onResult(upload.job.token, ScreenshotUploadOutcome.Failed())
        assertEquals(1, uploadEnv.transport.screenshotResults.size)
        assertEquals(stateCountBeforeLate, uploadEnv.transport.states.size)
    }

    @Test
    fun sensitiveGenerationAndVisiblePrivateOverlayRecheckBlocksLateCallbacksAndNewRequests() {
        var generation = 0L
        val e = env(
            initialState = host(localField = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")),
            screenshotCaptureSafe = { true },
            screenshotRequestSafe = { true },
            sensitiveContentGeneration = { generation },
        )
        e.coordinator.onHelloAck(helloAck(), now)
        e.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        generation = 1L
        // Approval decision rechecks the epoch and never starts a capture.
        e.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(20))
        assertTrue(e.capture.invocations.isEmpty())
        val cancelled = e.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.rejection)
        assertFalse(e.coordinator.currentScreenshotUiState() is ScreenshotUiState.AwaitingApproval)

        // During capture, a bumped epoch makes the async port predicate false.
        generation = 2L
        val captureEnv = env(sensitiveContentGeneration = { generation })
        captureEnv.coordinator.onHelloAck(helloAck(), now)
        captureEnv.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        captureEnv.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(20))
        val capture = captureEnv.capture.invocations.single()
        assertTrue(capture.shouldKeep())
        generation = 3L
        assertFalse(capture.shouldKeep())
        captureEnv.coordinator.onScreenshotCaptureResult(
            capture.attempt.token,
            ScreenshotCaptureOutcome.Captured(png.copyOf()),
            now.plusMillis(30),
        )
        assertTrue(captureEnv.upload.invocations.isEmpty())

        // Private/sensitive content visible blocks even a fresh request fail-closed.
        val blocked = env(screenshotCaptureSafe = { false })
        blocked.coordinator.onHelloAck(helloAck(), now)
        blocked.coordinator.handleScreenshotRequest(screenshotRequest(), now.plusMillis(10))
        val blockedResult = blocked.transport.screenshotResults.single()
        assertEquals(ScreenshotResultStatus.REJECTED, blockedResult.status)
        assertEquals(ScreenshotRejectionCode.NOT_FOREGROUND, blockedResult.rejection?.code)
        assertTrue(blocked.capture.invocations.isEmpty())
        assertTrue(blocked.upload.invocations.isEmpty())
    }
}
