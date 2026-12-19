package io.github.davidrotner.masach.remote.session

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandParams
import io.github.davidrotner.masach.remote.commands.CommandResultDetail
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.LinkApprovalMode
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.LinkMode
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.commands.LinkPolicy
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val DEVICE = "dev_synthetic_living"
private const val ROOM = "room_synthetic_living"
private const val INSTANCE = "instance_synthetic_0001"
private const val CONNECTION = "conn_synthetic_0001"
private const val OWNER_GRANT = "grant_synthetic_owner_0001"
private const val FAMILY_GRANT = "grant_synthetic_family_0001"
private const val GUEST_GRANT = "grant_synthetic_guest_0001"
private val NOW: Instant = Instant.parse("2026-12-16T10:00:00Z")

private class FakeTransport : RemoteSessionTransport {
    val states = ArrayList<TvDeviceState>()
    val catalogs = ArrayList<Pair<Int, List<TvCatalogApp>>>()
    val commandResults = ArrayList<CommandTerminal>()
    val updateResults = ArrayList<UpdateTerminal>()
    val updateStates = ArrayList<String>()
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
}

private class FakeUpdateEngine : RemoteUpdateEngine {
    override val state = MutableStateFlow(
        UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            mode = EngineUpdateMode.MANUAL,
            trustAnchorConfigured = true,
        ),
    )
    val calls = ArrayList<String>()

    override fun checkNow(): UpdateCommandResult {
        calls += "check"
        return UpdateCommandResult.Accepted("check-1")
    }

    override fun downloadUpdate(): UpdateCommandResult {
        calls += "download"
        return UpdateCommandResult.Accepted("download-1")
    }

    override fun applyModeAndSchedule(mode: EngineUpdateMode): UpdateCommandResult {
        calls += "mode:$mode"
        return UpdateCommandResult.Accepted("mode-1")
    }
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

private class FakeLink : LinkControlPort {
    val requests = ArrayList<LinkOpenRequest>()
    var result: LinkOpenResult = LinkOpenResult.Opened(LinkDisposition.SERVICE_APP_HANDOFF, handedOff = true)
    override fun open(request: LinkOpenRequest): LinkOpenResult {
        requests += request
        return result
    }
}

private class FakePlayer : PlayerControlPort {
    var calls = 0
    override fun stopPlayback(): StopPlaybackResult {
        calls++
        return StopPlaybackResult.Stopped
    }
}

private class FakeApproval : LocalApprovalModalPort {
    val prompts = ArrayList<GuestLinkApprovalPrompt>()
    val dismissed = ArrayList<LocalApprovalKind>()
    var show = true
    override fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean {
        prompts += prompt
        return show
    }
    override fun dismissApprovalModal(kind: LocalApprovalKind) {
        dismissed += kind
    }
}

class RemoteSessionCoordinatorTest {
    private val clock = Clock.fixed(NOW, ZoneOffset.UTC)

    private class Env(
        val coordinator: RemoteSessionCoordinator,
        val transport: FakeTransport,
        val home: FakeHome,
        val link: FakeLink,
        val player: FakePlayer,
        val approval: FakeApproval,
        val engine: FakeUpdateEngine,
    )

    private fun env(
        appCatalog: Boolean = true,
        initialState: HostState = activeHost(),
        engine: FakeUpdateEngine = FakeUpdateEngine(),
    ): Env {
        val transport = FakeTransport()
        val home = FakeHome()
        val link = FakeLink()
        val player = FakePlayer()
        val approval = FakeApproval()
        val coordinator = RemoteSessionCoordinator(
            identity = RemoteSessionIdentity(
                deviceId = DEVICE,
                roomId = ROOM,
                roomName = "סלון",
                instanceId = INSTANCE,
                channel = ContractChannel.STABLE,
                gitRevision = "abcdef0123456789abcdef0123456789abcdef01",
            ),
            transport = transport,
            home = home,
            link = link,
            player = player,
            localApproval = approval,
            updateEngine = engine,
            clock = clock,
            initialState = initialState,
            initialCatalog = listOf(
                HomeCatalogEntry("com.example.synthetic.player", "נגן"),
            ),
        )
        return Env(coordinator, transport, home, link, player, approval, engine)
    }

    private fun activeHost(approved: Set<String> = setOf("com.example.synthetic.player", "com.example.synthetic.settings")) =
        HostState(
            foreground = ForegroundState.HOME,
            remote = RemoteControlStatus.ACTIVE,
            localApproval = LocalApprovalState.inactive(),
            approvedPackages = approved,
            roomName = "סלון",
        )

    private fun helloAck(
        connectionId: String = CONNECTION,
        appCatalog: Boolean = true,
    ) = HelloAck(
        connectionId = connectionId,
        deviceId = DEVICE,
        instanceId = INSTANCE,
        negotiatedProtocol = "1.0",
        supportedProtocol = ProtocolVersionRange("1.0", "1.0"),
        serverTime = NOW,
        heartbeatIntervalMs = 15_000,
        heartbeatTimeoutMs = 45_000,
        commandExpiryMs = 2_000,
        openLinkExpiryMs = 10_000,
        updateCommandExpiryMs = 5_000,
        dedupeWindowMs = 600_000,
        hubCapabilities = mapOf("commandBroker" to true),
        appCatalog = appCatalog,
    )

    private fun command(
        sequence: Int,
        requestId: String,
        action: CommandAction,
        params: CommandParams = CommandParams.Empty,
        role: CommandRole = CommandRole.ROOM_OWNER,
        grantId: String = OWNER_GRANT,
        issuedAt: Instant = NOW,
        expiresAt: Instant = NOW.plusSeconds(if (action == CommandAction.OPEN_LINK) 10 else 2),
        connectionId: String = CONNECTION,
    ) = ServerMessage.Command(
        connectionId = connectionId,
        targetInstanceId = INSTANCE,
        requestId = requestId,
        sequence = sequence,
        issuedAt = issuedAt,
        expiresAt = expiresAt,
        role = role,
        grantId = grantId,
        action = action,
        params = params,
    )

    private fun updateCommand(
        sequence: Int,
        requestId: String,
        role: CommandRole = CommandRole.ROOM_OWNER,
        grantId: String = OWNER_GRANT,
        action: UpdateAction = UpdateAction.CHECK,
        mode: UpdateMode? = null,
    ) = ServerMessage.UpdateCommand(
        connectionId = CONNECTION,
        targetInstanceId = INSTANCE,
        requestId = requestId,
        sequence = sequence,
        issuedAt = NOW,
        expiresAt = NOW.plusSeconds(5),
        role = role,
        grantId = grantId,
        action = action,
        mode = mode,
    )

    @Test
    fun helloAckPublishesTruthfulStateCatalogAndUpdateStateWithPerConnectionRevision() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), NOW)
        assertEquals(1, e.transport.states.size)
        val state = e.transport.states.single()
        assertEquals(ForegroundState.HOME, state.foreground)
        assertTrue(state.remote.acceptingCommands)
        assertEquals(1, e.transport.catalogs.size)
        assertEquals(1, e.transport.catalogs.single().first)
        assertEquals(listOf("com.example.synthetic.player"), e.transport.catalogs.single().second.map { it.packageId })
        assertEquals(1, e.transport.updateStates.size)
        assertTrue(e.transport.updateStates.single().contains("\"type\":\"update.state\""))

        val entries = listOf(
            HomeCatalogEntry("com.example.synthetic.settings", " הג\u0000דרות "),
            HomeCatalogEntry("com.example.synthetic.settings", "dup"),
            HomeCatalogEntry("com.example.synthetic.player", "\u007f".repeat(4)),
            HomeCatalogEntry("com.example.synthetic.long", "א".repeat(200)),
            HomeCatalogEntry("bad package", "x"),
        )
        e.coordinator.updateCatalog(entries)
        assertEquals(2, e.transport.catalogs.size)
        assertEquals(2, e.transport.catalogs.last().first)
        val sanitized = e.transport.catalogs.last().second
        assertEquals(
            listOf(
                "com.example.synthetic.settings",
                "com.example.synthetic.player",
                "com.example.synthetic.long",
            ),
            sanitized.map { it.packageId },
        )
        assertEquals("הגדרות", sanitized[0].label)
        assertEquals("com.example.synthetic.player", sanitized[1].label)
        assertEquals(128, sanitized[2].label.codePointCount(0, sanitized[2].label.length))
        e.coordinator.updateCatalog(entries)
        assertEquals(2, e.transport.catalogs.size)
        assertFalse(sanitized.toString().contains("synthetic.player"))

        // Reconnect resets catalog revision and re-sends state/catalog.
        e.coordinator.onConnectionClosed(NOW.plusSeconds(1))
        e.coordinator.onHelloAck(helloAck(connectionId = "conn_synthetic_0002"), NOW.plusSeconds(2))
        assertEquals(3, e.transport.catalogs.size)
        assertEquals(1, e.transport.catalogs.last().first)

        // Older hub without appCatalog capability: no catalog frames ever sent.
        val legacy = env(appCatalog = false)
        legacy.coordinator.onHelloAck(helloAck(appCatalog = false), NOW)
        legacy.coordinator.updateCatalog(listOf(HomeCatalogEntry("com.example.a", "A")))
        assertTrue(legacy.transport.catalogs.isEmpty())
        assertEquals(1, legacy.transport.states.size)
    }

    @Test
    fun remoteCommandsUseHubTimeDespiteTvWallClockSkew() {
        val e = env()
        val local = NOW.plusSeconds(3)
        e.coordinator.onHelloAck(helloAck(), local)
        e.coordinator.handleCommand(command(1, "req_synthetic_skew_0001", CommandAction.NAV_LEFT), local)
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        e.coordinator.handleCommand(command(2, "req_synthetic_skew_0002", CommandAction.NAV_RIGHT,
            issuedAt = NOW.minusSeconds(3), expiresAt = NOW.minusSeconds(1)), NOW.minusSeconds(4))
        assertEquals("expired", e.transport.commandResults.last().rejection?.code?.wire)
        assertEquals(listOf("nav:nav.left"), e.home.calls)
    }

    @Test
    fun mixedRoleCommandsShareSequenceDedupeAndRouteUpdateCommandsThroughOwnerBridge() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), NOW)

        e.coordinator.handleCommand(command(1, "req_synthetic_mixed_0001", CommandAction.NAV_LEFT), NOW)
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertEquals(listOf("nav:nav.left"), e.home.calls)

        e.coordinator.handleCommand(
            command(
                2,
                "req_synthetic_mixed_0002",
                CommandAction.OPEN_APP,
                CommandParams.OpenApp("com.example.synthetic.settings"),
                role = CommandRole.FAMILY_REMOTE,
                grantId = FAMILY_GRANT,
            ),
            NOW,
        )
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertEquals("open:com.example.synthetic.settings", e.home.calls.last())

        val link = LinkPolicy.validate("https://media.example.com/videos/synthetic.mp4")
        assertTrue(link is io.github.davidrotner.masach.remote.commands.LinkValidation.Valid)
        val linkUrl = (link as io.github.davidrotner.masach.remote.commands.LinkValidation.Valid).url
        e.coordinator.handleCommand(
            command(
                3,
                "req_synthetic_mixed_0003",
                CommandAction.OPEN_LINK,
                CommandParams.OpenLink(linkUrl, LinkMode.AUTO, LinkApprovalMode.TV_PHYSICAL_PER_ITEM),
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT,
            ),
            NOW,
        )
        assertEquals(1, e.approval.prompts.size)
        assertTrue(e.transport.commandResults.size == 2)
        val modalState = e.transport.states.last()
        assertEquals(ForegroundState.APPROVAL_MODAL, modalState.foreground)
        assertTrue(modalState.localApproval.active)
        assertEquals(LocalApprovalKind.GUEST_LINK, modalState.localApproval.kind)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, modalState.remote.status)

        val approved = e.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, NOW.plusMillis(10))
        assertTrue(approved is io.github.davidrotner.masach.remote.commands.GateDecision.Command)
        assertEquals(1, e.link.requests.size)
        val req = e.link.requests.single()
        assertEquals(CommandRole.GUEST_SHARE, req.role)
        assertEquals(GUEST_GRANT, req.grantId)
        assertEquals(LinkApprovalMode.TV_PHYSICAL_PER_ITEM, req.approvalMode)
        assertEquals(NOW.plusMillis(10), req.guestPhysicalApprovedAt)
        assertEquals(
            setOf("com.example.synthetic.player", "com.example.synthetic.settings"),
            req.hostState.approvedPackages,
        )
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertEquals(LinkDisposition.SERVICE_APP_HANDOFF, e.transport.commandResults.last().result?.disposition)

        // Duplicate requestId from same role/grant returns cached result without re-execution.
        e.coordinator.handleCommand(command(4, "req_synthetic_mixed_0001", CommandAction.NAV_LEFT), NOW)
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertTrue(e.transport.commandResults.last().duplicate)
        assertEquals(2, e.home.calls.size)

        // Shared sequence: update command next expects sequence 4 after guest approval consumed 3.
        e.coordinator.handleUpdateCommand(updateCommand(4, "req_synthetic_upd_0001"), NOW)
        assertEquals(1, e.transport.updateResults.size)
        assertEquals(TerminalStatus.APPLIED, e.transport.updateResults.single().status)
        assertEquals(listOf("check"), e.engine.calls)
        assertTrue(e.transport.updateStates.isNotEmpty())

        // Non-owner update guard rejects before gate/engine/sequence mutation.
        e.coordinator.handleUpdateCommand(
            updateCommand(5, "req_synthetic_upd_0002", role = CommandRole.FAMILY_REMOTE, grantId = FAMILY_GRANT),
            NOW,
        )
        assertEquals(1, e.transport.updateResults.size)
        assertEquals(1, e.engine.calls.size)
        e.coordinator.handleCommand(command(5, "req_synthetic_mixed_0005", CommandAction.NAV_RIGHT), NOW)
        assertEquals(TerminalStatus.APPLIED, e.transport.commandResults.last().status)
        assertEquals("nav:nav.right", e.home.calls.last())
    }

    @Test
    fun localApprovalsClearQueueBlockNetworkAndGuestApprovalExpires() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), NOW)
        val link = (LinkPolicy.validate("https://media.example.com/videos/synthetic.mp4") as
            io.github.davidrotner.masach.remote.commands.LinkValidation.Valid).url
        e.coordinator.handleCommand(
            command(
                1,
                "req_synthetic_guest_0001",
                CommandAction.OPEN_LINK,
                CommandParams.OpenLink(link, LinkMode.AUTO, LinkApprovalMode.TV_PHYSICAL_PER_ITEM),
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT,
            ),
            NOW,
        )
        assertNotNull(e.coordinator.pendingApprovalRequestId)
        e.coordinator.onLocalApprovalModalOpened(LocalApprovalKind.PAIRING, NOW.plusMillis(1))
        assertNull(e.coordinator.pendingApprovalRequestId)
        assertTrue(e.approval.dismissed.contains(LocalApprovalKind.GUEST_LINK))
        val cleared = e.transport.commandResults.last()
        assertEquals(TerminalStatus.CANCELLED, cleared.status)
        assertEquals(ForegroundState.APPROVAL_MODAL, e.transport.states.last().foreground)
        assertEquals(LocalApprovalKind.PAIRING, e.transport.states.last().localApproval.kind)

        e.coordinator.handleCommand(command(2, "req_synthetic_modal_0001", CommandAction.NAV_LEFT), NOW.plusMillis(2))
        val blocked = e.transport.commandResults.last()
        assertEquals(TerminalStatus.REJECTED, blocked.status)
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.APPROVAL_MODAL_ACTIVE,
            blocked.rejection?.code,
        )
        assertTrue(e.home.calls.isEmpty())

        e.coordinator.onLocalApprovalModalClosed(LocalApprovalKind.PAIRING, "dismissed", NOW.plusMillis(3))
        // A fresh guest link expires through tick without dispatching.
        e.coordinator.handleCommand(
            command(
                3,
                "req_synthetic_guest_0002",
                CommandAction.OPEN_LINK,
                CommandParams.OpenLink(link, LinkMode.AUTO, LinkApprovalMode.TV_PHYSICAL_PER_ITEM),
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT,
            ),
            NOW.plusMillis(4),
        )
        assertNotNull(e.coordinator.pendingApprovalRequestId)
        e.coordinator.tick(NOW.plusSeconds(121))
        assertEquals(TerminalStatus.REJECTED, e.transport.commandResults.last().status)
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.APPROVAL_EXPIRED,
            e.transport.commandResults.last().rejection?.code,
        )
        assertTrue(e.link.requests.isEmpty())
        assertEquals(2, e.approval.prompts.size)
    }

    @Test
    fun playbackReportsPlayingOnlyFromMatchingBuiltInFirstFrame() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), NOW)
        e.coordinator.onLinkRouted("req_synthetic_link_0001", LinkDisposition.BUILT_IN_PLAYER_OPENING)
        val opening = e.transport.states.last().playback
        assertEquals(PlaybackStatus.OPENING_LINK, opening.status)
        assertNull(opening.firstFrameAt)

        e.coordinator.onFirstFrame("req_synthetic_link_9999", NOW.plusMillis(100))
        assertEquals(PlaybackStatus.OPENING_LINK, e.coordinator.playbackSnapshot.status)
        e.coordinator.onFirstFrame("req_synthetic_link_0001", NOW.plusMillis(300))
        val playing = e.transport.states.last().playback
        assertEquals(PlaybackStatus.PLAYING, playing.status)
        assertEquals(NOW.plusMillis(300), playing.firstFrameAt)
        assertEquals(
            io.github.davidrotner.masach.remote.commands.PlaybackRoute.BUILT_IN_PLAYER,
            playing.route,
        )
        val count = e.transport.states.size
        e.coordinator.onFirstFrame("req_synthetic_link_0001", NOW.plusMillis(500))
        assertEquals(count, e.transport.states.size)

        e.coordinator.onPlaybackStopped()
        assertEquals(PlaybackStatus.ENDED, e.transport.states.last().playback.status)
        e.coordinator.onLinkRouted("req_synthetic_link_0002", LinkDisposition.EXTERNAL_BROWSER_HANDOFF)
        val handoff = e.transport.states.last().playback
        assertEquals(PlaybackStatus.HANDED_OFF_TO_APP, handoff.status)
        assertNull(handoff.firstFrameAt)
        e.coordinator.onFirstFrame("req_synthetic_link_0002", NOW.plusMillis(600))
        assertEquals(PlaybackStatus.HANDED_OFF_TO_APP, e.transport.states.last().playback.status)

        e.coordinator.onLinkRouted("req_synthetic_link_0003", LinkDisposition.BUILT_IN_PLAYER_OPENING)
        e.coordinator.onPlaybackFailed("network_unavailable")
        val failed = e.transport.states.last().playback
        assertEquals(PlaybackStatus.FAILED, failed.status)
        assertEquals("network_unavailable", failed.errorCode)
        assertNull(failed.firstFrameAt)
    }

    @Test
    fun pausedForegroundRejectsNavigationAndUpdateCommandsTruthfully() {
        val e = env()
        e.coordinator.onHelloAck(helloAck(), NOW)
        e.coordinator.updateHostState(
            HostState(
                foreground = ForegroundState.EXTERNAL_APP,
                remote = RemoteControlStatus.PAUSED,
                localApproval = LocalApprovalState.inactive(),
                approvedPackages = setOf("com.example.synthetic.player"),
                roomName = "סלון",
            ),
        )
        val device = e.transport.states.last()
        assertEquals(ForegroundState.EXTERNAL_APP, device.foreground)
        assertEquals(RemoteControlStatus.PAUSED, device.remote.status)
        assertFalse(device.remote.acceptingCommands)

        e.coordinator.handleCommand(command(1, "req_synthetic_paused_0001", CommandAction.NAV_LEFT), NOW)
        assertEquals(
            io.github.davidrotner.masach.remote.commands.CommandRejectionCode.NOT_FOREGROUND,
            e.transport.commandResults.last().rejection?.code,
        )
        e.coordinator.handleUpdateCommand(updateCommand(2, "req_synthetic_paused_0002"), NOW)
        val rejected = e.transport.updateResults.last()
        assertEquals(TerminalStatus.REJECTED, rejected.status)
        assertEquals(
            io.github.davidrotner.masach.remote.commands.UpdateRejectionCode.CONTROL_PAUSED,
            rejected.rejection?.code,
        )
        assertTrue(e.home.calls.isEmpty())
        assertTrue(e.engine.calls.isEmpty())
    }
}
