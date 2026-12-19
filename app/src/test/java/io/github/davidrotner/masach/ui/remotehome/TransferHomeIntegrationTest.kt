package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalFieldFocus
import io.github.davidrotner.masach.remote.commands.LocalFieldToken
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferHomeIntegrationTest {
    private fun input() = RemoteHomeUiInput(
        lifecycleResumed = true,
        rootFocused = true,
        loadStatus = RemoteHomeLoadStatus.Loaded,
        visibleApps = listOf(
            AppEntry("com.example.synthetic.player", "com.example.synthetic.player.Main", "נגן", "generic")
        ),
        roomName = "סלון",
    )

    @Test
    fun transferGuestApprovalIsLocalPhysicalModalThatBlocksCommands() {
        val state = resolveRemoteHomeState(input().copy(transferGuestApprovalActive = true))
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.TransferGuestApproval, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.APPROVAL_MODAL, state.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, state.remote)
        assertTrue(state.localApproval.active)
        assertEquals(LocalApprovalKind.TRANSFER_GUEST, state.localApproval.kind)
        assertNull(state.localField)

        val host = state.toHostState()
        assertEquals(LocalApprovalKind.TRANSFER_GUEST, host.localApproval.kind)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, host.remote)
        assertEquals(ForegroundState.APPROVAL_MODAL, host.foreground)
    }

    @Test
    fun transferFullscreenImageIsModalAndCannotExposeLocalField() {
        val state = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.TransferImage,
                transferImageActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.TransferImage, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.UNKNOWN, state.foreground)
        assertEquals(RemoteControlStatus.PAUSED, state.remote)
        assertFalse(state.localApproval.active)
        assertNull(state.localField)
        state.toHostState()

        val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val blocked = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.ProfileEditor,
                profileFieldFocus = focus,
                transferImageActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, blocked.phase)
        assertNull(blocked.localField)
        val approvalBlocked = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.ProfileEditor,
                profileFieldFocus = focus,
                transferGuestApprovalActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, approvalBlocked.phase)
        assertEquals(RemoteHomeBlockReason.TransferGuestApproval, approvalBlocked.reason)
        assertNull(approvalBlocked.localField)
    }
    private fun projectFile(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.firstOrNull { it.isFile } ?: error("missing $relative")
    }

    @Test
    fun runtimeAndHomeWireTransferHooksWithPhysicalOnlyApprovalAndCleanup() {
        val runtime = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt"
        ).readText()
        assertTrue(runtime.contains("TvTransferCapabilities(supported = true, images = true, video = false)"))
        assertTrue(runtime.contains("TransferReceiverBinding.fromIdentity(identity)"))
        assertTrue(runtime.contains("OkHttpTransferContentTransport(identity, clock)"))
        assertTrue(runtime.contains("OkHttpTransferApprovalTransport(identity, clock)"))
        assertTrue(runtime.contains("AndroidNoBackupTransferTempStore(appContext)"))
        assertTrue(runtime.contains("AndroidTransferImageDecoder()"))
        assertTrue(runtime.contains("attachConnection(ack.connectionId, ack.instanceId)"))
        assertTrue(runtime.contains("TransferServerFrameOutcome.GuestApprovalPrompted"))
        assertTrue(runtime.contains("TransferOfferOutcome.ReadyToFetch"))
        assertTrue(runtime.contains("fetchPending(now)"))
        assertTrue(runtime.contains("TransferApprovalSource.PHYSICAL_REMOTE"))
        assertTrue(runtime.contains("onPhysicalRemoteTransferEvent(requestId: String, event: PhysicalRemoteEvent)"))
        assertTrue(runtime.contains("onLifecycleStop()"))
        assertTrue(runtime.contains("onConnectionLost()"))
        assertTrue(runtime.contains("onPairingRevoked()"))
        assertTrue(runtime.contains("onAuthorizationRevoked()"))
        assertTrue(runtime.contains("LocalApprovalKind.TRANSFER_GUEST"))
        assertTrue(runtime.contains("val transferState:"))
        assertTrue(runtime.contains("val transferGuestApproval:"))

        val home = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt"
        ).readText()
        assertTrue(home.contains("TransferFullscreenImage("))
        assertTrue(home.contains("TransferGuestApprovalOverlay(prompt = prompt)"))
        assertTrue(home.contains("notifyLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_GUEST)"))
        assertTrue(home.contains("notifyLocalApprovalModalClosed(LocalApprovalKind.TRANSFER_GUEST"))
        assertTrue(home.contains("onPhysicalRemoteTransferEvent("))
        assertTrue(home.contains("onPhysicalRemoteTransferStop()"))
        assertTrue(home.contains("RemoteHomeModal.TransferImage"))

        val gate = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/commands/DispatchPolicy.kt"
        ).readText()
        assertFalse(gate.contains("decideGuestApproval"))
        assertFalse(gate.contains("TransferApprovalSource"))
    }


    @Test
    fun screenshotApprovalIsOwnLocalApprovalModalAndBlursLocalField() {
        val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val state = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.ProfileEditor,
                profileFieldFocus = focus,
                screenshotApprovalActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.ScreenshotApproval, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.APPROVAL_MODAL, state.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, state.remote)
        assertTrue(state.localApproval.active)
        assertEquals(LocalApprovalKind.SCREENSHOT, state.localApproval.kind)
        assertNull(state.localField)
        val host = state.toHostState()
        assertEquals(LocalApprovalKind.SCREENSHOT, host.localApproval.kind)
        assertNull(host.localField)

        // Guest transfer prompt remains the topmost safety modal if both race.
        val guestWins = resolveRemoteHomeState(
            input().copy(
                profileFieldFocus = focus,
                screenshotApprovalActive = true,
                transferGuestApprovalActive = true,
            ),
        )
        assertEquals(RemoteHomeBlockReason.TransferGuestApproval, guestWins.reason)
        assertEquals(LocalApprovalKind.TRANSFER_GUEST, guestWins.localApproval.kind)
        assertNull(guestWins.localField)

        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Modal,
                reason = RemoteHomeBlockReason.ScreenshotApproval,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Modal,
                reason = RemoteHomeBlockReason.ScreenshotApproval,
                localApproval = io.github.davidrotner.masach.remote.commands.LocalApprovalState.active(
                    LocalApprovalKind.PAIRING,
                ),
            )
        }
    }

    @Test
    fun screenshotPrivacyRaceGuardsAreWiredInRuntimeCoordinatorHomeAndCapturePort() {
        val runtime = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt",
        ).readText()
        val hook = runtime
            .substringAfter("override fun onTransferEvent(event: TransferServerEvent)")
            .substringBefore("override fun onRevoked")
        val invalidateIndex = hook.indexOf("coordinator.onPrivateContentVisible(now)")
        val eventIndex = hook.indexOf("session.onServerEvent(event, now)")
        val fetchIndex = hook.indexOf("submitTransferFetch(session, now())")
        assertTrue(invalidateIndex >= 0 && eventIndex > invalidateIndex)
        assertTrue(fetchIndex > invalidateIndex)
        val videoHook = runtime
            .substringAfter("override fun onVideoTransferEvent(event: VideoTransferServerEvent)")
            .substringBefore("override fun onRevoked")
        val videoInvalidateIndex = videoHook.indexOf("coordinator.onPrivateContentVisible(now())")
        val videoDelegateIndex = videoHook.indexOf("delegate.onVideoTransferEvent(event)")
        assertTrue(videoInvalidateIndex >= 0 && videoDelegateIndex > videoInvalidateIndex)
        assertTrue(runtime.contains("markSensitiveContentVisible()"))
        assertTrue(runtime.contains("isPrivateVideoSensitive()"))
        assertTrue(runtime.contains("isSensitiveTransferState(state)"))
        assertTrue(runtime.contains("hasSensitiveLocalOverlay()"))
        assertTrue(runtime.contains("screenshotRequestSafe ="))
        assertTrue(runtime.contains("sensitiveContentGeneration = { sensitiveContentGeneration.get() }"))
        assertTrue(runtime.contains("remoteHomeScreenshotCaptureSafe("))
        assertTrue(runtime.contains("remoteHomeScreenshotCanShowUi("))
        assertTrue(runtime.contains("remoteHomeScreenshotRequestSafe("))
        assertFalse(runtime.contains("if (kind != LocalApprovalKind.SCREENSHOT) resetLocalFieldFocus()"))
        assertTrue(runtime.contains("if (previous is ScreenshotUiState.AwaitingApproval) resetLocalFieldFocus()"))

        val state = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/RemoteHomeState.kt",
        ).readText()
        assertTrue(state.contains("state.localField == null"))
        assertTrue(state.contains("state.reason == RemoteHomeBlockReason.ScreenshotApproval"))

        val coordinator = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/session/RemoteSessionCoordinator.kt",
        ).readText()
        assertTrue(coordinator.contains("fun onPrivateContentVisible"))
        assertTrue(coordinator.contains("ScreenshotInvalidationReason.PRIVATE_CONTENT"))
        assertTrue(coordinator.contains("allowLocalFieldForRequest = request.approvalMode != io.github.davidrotner.masach.remote.screenshots.ScreenshotContract.OWNER_MODE"))
        assertTrue(coordinator.contains("screenshots.boundSensitiveContentGeneration() =="))
        assertTrue(coordinator.contains("ownScreenshotModal"))
        assertFalse(coordinator.contains("if (kind != LocalApprovalKind.SCREENSHOT) {\n            baseHost"))

        val home = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt",
        ).readText()
        assertTrue(home.contains("val screenshotApprovalAwaiting = screenshotUi is ScreenshotUiState.AwaitingApproval"))
        assertTrue(home.contains("screenshotApprovalActive = screenshotApprovalAwaiting"))
        assertTrue(home.contains("LaunchedEffect(screenshotApprovalAwaiting)"))
        assertTrue(home.contains("if (!screenshotApprovalAwaiting) {\n                NicknameOverlay"))
        val focusEffect = home.substringAfter("val activeLocalField = if (")
            .substringBefore("return resolveRemoteHomeState(")
        assertTrue(focusEffect.contains("!screenshotApprovalAwaiting"))

        val port = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/screenshots/AndroidHomeCapturePort.kt",
        ).readText()
        assertTrue(port.contains("cancelledTokens"))
        assertTrue(port.contains("override fun cancel(token: Long)"))
        assertTrue(port.contains("outcome.png.fill(0)"))
        assertTrue(port.contains("ScreenshotCaptureFailure.NOT_FOREGROUND"))
    }
}
