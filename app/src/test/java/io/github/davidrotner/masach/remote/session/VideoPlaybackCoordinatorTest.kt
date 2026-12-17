package io.github.davidrotner.masach.remote.session

import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PlaybackRoute
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.socket.HelloAck
import io.github.davidrotner.masach.remote.socket.ProtocolVersionRange
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import io.github.davidrotner.masach.remote.socket.TvCatalogApp
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.updates.ContractChannel
import io.github.davidrotner.masach.remote.updates.RemoteUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateMode as EngineUpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackCoordinatorTest {
    private val now: Instant = Instant.parse("2026-12-16T12:00:00Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val deviceId = "dev_synthetic_living"
    private val roomId = "room_synthetic_living"
    private val instanceId = "instance_synthetic_0001"
    private val connectionId = "conn_synthetic_0001"
    private val transferId = "transfer_video_00000001"

    private class FakeTransport : RemoteSessionTransport {
        val states = ArrayList<TvDeviceState>()
        override fun sendState(state: TvDeviceState): SocketSendResult {
            states += state
            return SocketSendResult.Sent
        }

        override fun sendAppCatalog(catalogRevision: Int, visibleApps: List<TvCatalogApp>): SocketSendResult =
            SocketSendResult.Sent

        override fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult = SocketSendResult.Sent
        override fun acknowledgeUpdate(terminal: UpdateTerminal): SocketSendResult = SocketSendResult.Sent
        override fun sendUpdateState(json: String): SocketSendResult = SocketSendResult.Sent
        override fun acknowledgeProfile(result: ProfileResult): SocketSendResult = SocketSendResult.Sent
        override fun acknowledgeScreenshot(result: ScreenshotResultMessage): SocketSendResult = SocketSendResult.Sent
    }

    private class FakeHome : HomeControlPort {
        override fun navigate(direction: NavigationDirection) = Unit
        override fun select() = Unit
        override fun back() = Unit
        override fun openApp(packageId: String): Boolean = false
    }

    private class FakeLink : LinkControlPort {
        override fun open(request: LinkOpenRequest): LinkOpenResult =
            LinkOpenResult.Opened(io.github.davidrotner.masach.remote.commands.LinkDisposition.BUILT_IN_PLAYER_OPENING, false)
    }

    private class FakePlayer : PlayerControlPort {
        override fun stopPlayback(): StopPlaybackResult = StopPlaybackResult.Stopped
    }

    private class FakeApproval : LocalApprovalModalPort {
        override fun showGuestLinkApproval(
            prompt: io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt,
        ): Boolean = false

        override fun dismissApprovalModal(kind: io.github.davidrotner.masach.remote.commands.LocalApprovalKind) = Unit
    }

    private class FakeEngine : RemoteUpdateEngine {
        override val state = MutableStateFlow(
            UpdateState(
                initialized = true,
                installedVersionCode = 1L,
                installedVersionName = "1.0",
                installedIdentitySupported = true,
                mode = EngineUpdateMode.MANUAL,
                trustAnchorConfigured = true,
            ),
        )

        override fun checkNow(): UpdateCommandResult = UpdateCommandResult.Accepted("check")
        override fun downloadUpdate(): UpdateCommandResult = UpdateCommandResult.Accepted("download")
        override fun applyModeAndSchedule(mode: EngineUpdateMode): UpdateCommandResult =
            UpdateCommandResult.Accepted("mode")
    }

    private fun env(): Pair<RemoteSessionCoordinator, FakeTransport> {
        val transport = FakeTransport()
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
            home = FakeHome(),
            link = FakeLink(),
            player = FakePlayer(),
            localApproval = FakeApproval(),
            updateEngine = FakeEngine(),
            clock = clock,
            initialState = HostState(
                foreground = ForegroundState.HOME,
                remote = RemoteControlStatus.ACTIVE,
                localApproval = LocalApprovalState.inactive(),
                roomName = "סלון",
            ),
        )
        coordinator.onHelloAck(
            HelloAck(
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
                hubCapabilities = emptyMap(),
            ),
            now,
        )
        return coordinator to transport
    }

    @Test
    fun videoOpeningThenPlayingOnlyAfterMatchingFirstFrame() {
        val (coordinator, transport) = env()
        coordinator.onVideoPlaybackOpening(transferId, now)
        var snapshot = coordinator.playbackSnapshot
        assertEquals(PlaybackStatus.OPENING_LINK, snapshot.status)
        assertEquals(PlaybackRoute.BUILT_IN_PLAYER, snapshot.route)
        assertEquals(transferId, snapshot.requestId)
        assertNull(snapshot.firstFrameAt)
        assertEquals(PlaybackStatus.OPENING_LINK, transport.states.last().playback.status)
        assertEquals(ForegroundState.BUILTIN_PLAYER, transport.states.last().foreground)
        assertEquals(RemoteControlStatus.PAUSED, transport.states.last().remote.status)

        // Wrong request id cannot promote playback to playing.
        coordinator.onFirstFrame("transfer_other_00000001", now.plusMillis(100))
        assertEquals(PlaybackStatus.OPENING_LINK, coordinator.playbackSnapshot.status)
        assertNull(coordinator.playbackSnapshot.firstFrameAt)

        val firstFrameAt = now.plusMillis(750)
        coordinator.onFirstFrame(transferId, firstFrameAt)
        snapshot = coordinator.playbackSnapshot
        assertEquals(PlaybackStatus.PLAYING, snapshot.status)
        assertEquals(transferId, snapshot.requestId)
        assertEquals(firstFrameAt, snapshot.firstFrameAt)
        assertEquals(PlaybackStatus.PLAYING, transport.states.last().playback.status)
        assertEquals(firstFrameAt, transport.states.last().playback.firstFrameAt)

        coordinator.onPlaybackStopped()
        snapshot = coordinator.playbackSnapshot
        assertEquals(PlaybackStatus.ENDED, snapshot.status)
        assertEquals(transferId, snapshot.requestId)
        assertNull(snapshot.firstFrameAt)
        assertEquals(PlaybackStatus.ENDED, transport.states.last().playback.status)
        assertNull(transport.states.last().playback.firstFrameAt)
    }

    @Test
    fun videoFailureReportsSafeErrorCodeAndNeverTracesPlaying() {
        val (coordinator, transport) = env()
        coordinator.onVideoPlaybackOpening(transferId, now)
        coordinator.onPlaybackFailed("player_unsupported_format")
        var snapshot = coordinator.playbackSnapshot
        assertEquals(PlaybackStatus.FAILED, snapshot.status)
        assertEquals(transferId, snapshot.requestId)
        assertNull(snapshot.firstFrameAt)
        assertEquals("player_unsupported_format", transport.states.last().playback.errorCode)
        assertNull(transport.states.last().playback.firstFrameAt)

        coordinator.onVideoPlaybackOpening(transferId, now.plusSeconds(1))
        coordinator.onPlaybackFailed("raw-secret-error-code")
        assertEquals("device_busy", transport.states.last().playback.errorCode)
        assertEquals(PlaybackStatus.FAILED, coordinator.playbackSnapshot.status)
    }

    @Test
    fun invalidVideoRequestIdIsIgnoredAndStoppedProjectionStaysEnded() {
        val (coordinator, transport) = env()
        val statesBefore = transport.states.size
        coordinator.onVideoPlaybackOpening("bad id", now)
        assertEquals(PlaybackStatus.IDLE, coordinator.playbackSnapshot.status)
        assertEquals(statesBefore, transport.states.size)
        coordinator.onPlaybackStopped()
        assertEquals(PlaybackStatus.ENDED, coordinator.playbackSnapshot.status)
        assertNull(coordinator.playbackSnapshot.firstFrameAt)
        assertTrue(transport.states.isNotEmpty())
    }
}
