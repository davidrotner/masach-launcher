package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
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

class VideoTransferHomeIntegrationTest {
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
    fun videoGuestPromptIsDistinctLocalPhysicalModalBlockingCommands() {
        val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val state = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.ProfileEditor,
                profileFieldFocus = focus,
                videoGuestApprovalActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.VideoTransferGuestApproval, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.APPROVAL_MODAL, state.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, state.remote)
        assertTrue(state.localApproval.active)
        assertEquals(LocalApprovalKind.TRANSFER_VIDEO_GUEST, state.localApproval.kind)
        assertNull(state.localField)
        val host = state.toHostState()
        assertEquals(LocalApprovalKind.TRANSFER_VIDEO_GUEST, host.localApproval.kind)
        assertEquals(ForegroundState.APPROVAL_MODAL, host.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, host.remote)

        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Modal,
                reason = RemoteHomeBlockReason.VideoTransferGuestApproval,
                localApproval = LocalApprovalState.active(LocalApprovalKind.PAIRING),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Modal,
                reason = RemoteHomeBlockReason.VideoTransferGuestApproval,
            )
        }
    }

    @Test
    fun videoPlayerIsModalPausingRemoteControlAndBlocksLocalField() {
        val focus = LocalFieldFocus(LocalFieldToken.NICKNAME, "fld_synthetic_0001")
        val state = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.VideoTransfer,
                profileFieldFocus = focus,
                videoTransferActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.VideoTransferPlayer, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.UNKNOWN, state.foreground)
        assertEquals(RemoteControlStatus.PAUSED, state.remote)
        assertFalse(state.localApproval.active)
        assertNull(state.localField)
        state.toHostState()

        val modal = resolveRemoteHomeState(
            input().copy(
                modal = RemoteHomeModal.VideoTransfer,
                videoTransferActive = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, modal.phase)
        assertEquals(RemoteHomeBlockReason.VideoTransferPlayer, modal.reason)
        assertNull(modal.localField)
    }

    private fun projectFile(relative: String): File {
        val candidates = listOf(File(relative), File("app/$relative"))
        return candidates.firstOrNull { it.isFile } ?: error("missing $relative")
    }

    @Test
    fun productionCapabilityIsFalseAndVideoRuntimeWiringIsInjectedOnly() {
        val runtime = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidRemoteRuntime.kt",
        ).readText()
        assertTrue(
            runtime.contains(
                "private val transferCapabilities: TvTransferCapabilities =\n" +
                    "        TvTransferCapabilities(supported = true, images = true, video = false)",
            ),
        )
        assertTrue(runtime.contains("transfers = transferCapabilities"))
        assertFalse(runtime.contains("TvTransferCapabilities(supported = true, images = true, video = true)"))
        assertTrue(runtime.contains("if (transferCapabilities.video) {"))
        assertTrue(runtime.contains("createAndroidVideoRuntimeSession("))
        assertTrue(runtime.contains("val videoState: StateFlow<VideoTransferReceiverState>"))
        assertTrue(runtime.contains("val videoGuestApproval: StateFlow<VideoGuestApprovalPrompt?>"))
        assertTrue(runtime.contains("val videoReceiver: StateFlow<AndroidVideoTransferReceiver?>"))
        assertTrue(runtime.contains("startVideoFlowCollectors("))
        assertTrue(runtime.contains("scheduleVideoTicks()"))
        assertTrue(runtime.contains("cancelVideoTicks()"))
        assertTrue(runtime.contains("onPhysicalRemoteVideoGuestEvent(event: PhysicalRemoteEvent)"))
        assertTrue(runtime.contains("onPhysicalRemoteVideoKey(key: VideoRemoteKey)"))
        assertTrue(runtime.contains("onPhysicalRemoteVideoStop()"))
        assertTrue(runtime.contains("VideoAwarePlayerControlPort(linkDispatcher)"))
        assertTrue(runtime.contains("currentVideoDelegate?.onConnectionLost()"))
        assertTrue(runtime.contains("videoDelegate?.onPairingRevoked()"))
        assertTrue(runtime.contains("currentVideoDelegate?.onAuthorizationRevoked()"))
        assertTrue(runtime.contains("currentVideoDelegate?.onLifecycleStop()"))
        assertTrue(runtime.contains("videoDelegate?.release()"))
        assertTrue(runtime.contains("isPrivateVideoSensitive()"))
        assertTrue(runtime.contains("canAcceptVideoOverlay()"))
        assertTrue(runtime.contains("currentVideoDelegate?.isActiveOrGuestPrompt() == true"))
        assertTrue(runtime.contains("markSensitiveContentVisible()"))

        val videoHook = runtime
            .substringAfter("override fun onVideoTransferEvent(event: VideoTransferServerEvent)")
            .substringBefore("override fun onRevoked")
        val invalidateIndex = videoHook.indexOf("coordinator.onPrivateContentVisible(now())")
        val delegateIndex = videoHook.indexOf("delegate.onVideoTransferEvent(event)")
        assertTrue(invalidateIndex >= 0 && delegateIndex > invalidateIndex)
        assertTrue(runtime.contains("RemoteHomeBlockReason.VideoTransferPlayer"))
        assertTrue(runtime.contains("LocalApprovalKind.TRANSFER_VIDEO_GUEST"))

        val coordinator = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/session/RemoteSessionCoordinator.kt",
        ).readText()
        assertTrue(coordinator.contains("fun onVideoPlaybackOpening(requestId: String"))
        assertTrue(coordinator.contains("playback.onBuiltInPlayerOpening(requestId)"))
        assertTrue(coordinator.contains("VideoTransferContract.isOpaqueId(requestId)"))

        val home = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/HomeScreen.kt",
        ).readText()
        assertTrue(home.contains("VideoTransferFullscreenPlayer("))
        assertTrue(home.contains("VideoTransferGuestApprovalOverlay("))
        assertTrue(home.contains("RemoteHomeModal.VideoTransfer"))
        assertTrue(home.contains("videoGuestApprovalActive = videoGuestPromptActive"))
        assertTrue(home.contains("videoTransferActive = videoState.active"))
        assertTrue(home.contains("notifyLocalApprovalModalOpened(LocalApprovalKind.TRANSFER_VIDEO_GUEST)"))
        assertTrue(home.contains("LocalApprovalKind.TRANSFER_VIDEO_GUEST"))
        assertTrue(home.contains("onPhysicalRemoteVideoGuestEvent("))
        assertTrue(home.contains("onPhysicalRemoteVideoKey("))
        assertTrue(home.contains("onPhysicalRemoteVideoStop()"))
        assertTrue(home.contains("videoGuestPhysicalEvent("))
        assertTrue(home.contains("videoPlayerPhysicalAction("))

        val gate = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/commands/DispatchPolicy.kt",
        ).readText()
        assertFalse(gate.contains("decideGuestApproval"))
        assertFalse(gate.contains("approveGuest"))
        assertFalse(gate.contains("onPhysicalRemoteVideoGuestEvent"))
        val commandGate = projectFile(
            "src/main/java/io/github/davidrotner/masach/remote/commands/CommandGate.kt",
        ).readText()
        assertFalse(commandGate.contains("decideGuestApproval"))
        assertFalse(commandGate.contains("onPhysicalRemoteVideoGuestEvent"))
    }

    @Test
    fun delegateSourceKeepsThreadingPrivacyAndPhysicalOnlyConsent() {
        val delegate = projectFile(
            "src/main/java/io/github/davidrotner/masach/ui/remotehome/AndroidVideoRuntimeDelegate.kt",
        ).readText()
        assertFalse(delegate.contains("TransferApprovalSource.NETWORK_COMMAND"))
        assertTrue(delegate.contains("TransferApprovalSource.PHYSICAL_REMOTE"))
        assertTrue(delegate.contains("workerExecutor.execute"))
        assertTrue(delegate.contains("mainThread.run"))
        assertTrue(delegate.contains("VideoOfferOutcome.ReadyToPlay"))
        assertTrue(delegate.contains("VideoOfferOutcome.AwaitingGuestApproval"))
        assertTrue(delegate.contains("VideoPlaybackStartOutcome.Opening"))
        assertTrue(delegate.contains("safeVideoPlaybackErrorCode"))
        assertTrue(delegate.contains("stopForRemoteCommand"))
        assertTrue(delegate.contains("VideoRemoteStopResult.NotActive"))
        val eventHandler = delegate
            .substringAfter("fun onVideoTransferEvent(event: VideoTransferServerEvent)")
            .substringBefore("private fun beginPendingPlaybackOnSerial")
        val invalidate = eventHandler.indexOf("hooks.onPrivateContentVisible()")
        val gate = eventHandler.indexOf("hooks.canAcceptVideo()")
        val offer = eventHandler.indexOf("session.onServerEvent(event, now())")
        assertTrue(invalidate >= 0 && gate > invalidate && offer > gate)
    }
}
