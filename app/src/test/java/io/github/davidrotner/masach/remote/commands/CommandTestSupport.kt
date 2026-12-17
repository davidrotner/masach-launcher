package io.github.davidrotner.masach.remote.commands

import java.io.File
import java.time.Instant

internal const val CONNECTION_ID = "conn_synthetic_0001"
internal const val INSTANCE_ID = "instance_synthetic_0001"
internal val T0: Instant = Instant.parse("2026-12-16T10:00:00Z")
internal val CLICK_DEADLINE: Instant = T0.plusSeconds(2)
internal val LINK_DEADLINE: Instant = T0.plusSeconds(10)
internal val UPDATE_DEADLINE: Instant = T0.plusSeconds(5)
internal const val APPROVED_PACKAGE = "com.example.synthetic.player"
internal const val OWNER_GRANT_ID = "grant_synthetic_owner_0001"
internal const val FAMILY_GRANT_ID = "grant_synthetic_family_0001"
internal const val GUEST_GRANT_ID = "grant_synthetic_guest_0001"
internal const val OTHER_GUEST_GRANT_ID = "grant_synthetic_guest_0002"

internal fun repoFile(relative: String): File {
    val candidates = listOf(File(relative), File("../$relative"), File("app/$relative"))
    return candidates.firstOrNull { it.isFile }
        ?: error("Missing repository file: $relative")
}

internal fun contractFixture(relative: String): String =
    repoFile("contracts/v1/examples/$relative").readText(Charsets.UTF_8)

internal fun contractPolicyCases(): String =
    repoFile("contracts/v1/fixtures/policy-cases.json").readText(Charsets.UTF_8)

internal fun contractConstants(): String =
    repoFile("contracts/v1/policies/constants.json").readText(Charsets.UTF_8)

internal fun defaultHost(
    approvedPackages: Set<String> = setOf(APPROVED_PACKAGE),
    roomName: String = "סלון לדוגמה",
): HostState = HostState(
    foreground = ForegroundState.HOME,
    remote = RemoteControlStatus.ACTIVE,
    localApproval = LocalApprovalState.inactive(),
    playback = PlaybackSnapshot.IDLE,
    approvedPackages = approvedPackages,
    roomName = roomName,
)

internal class RecordingHomePort : HomeControlPort {
    val calls = ArrayList<String>()
    var openAppResult: Boolean = true
    var throwOnCall: Boolean = false

    private fun record(value: String) {
        if (throwOnCall) throw IllegalStateException("port failure")
        calls.add(value)
    }

    override fun externalNavigation(action: CommandAction): Boolean {
        record("external:${action.wire}")
        return true
    }

    override fun navigate(direction: NavigationDirection) = record("nav:${direction.wire}")

    override fun select() = record("select")

    override fun back() = record("back")

    override fun openApp(packageId: String): Boolean {
        record("openApp:$packageId")
        return openAppResult
    }
}

internal class RecordingLinkPort : LinkControlPort {
    val requests = ArrayList<LinkOpenRequest>()
    var result: LinkOpenResult = LinkOpenResult.Opened(
        LinkDisposition.BUILT_IN_PLAYER_OPENING,
        handedOff = false,
    )
    var throwOnOpen: Boolean = false

    override fun open(request: LinkOpenRequest): LinkOpenResult {
        requests.add(request)
        if (throwOnOpen) throw IllegalStateException("link port failure")
        return result
    }
}

internal class RecordingPlayerPort : PlayerControlPort {
    var calls: Int = 0
    var result: StopPlaybackResult = StopPlaybackResult.Stopped
    var throwOnStop: Boolean = false

    override fun stopPlayback(): StopPlaybackResult {
        calls++
        if (throwOnStop) throw IllegalStateException("player port failure")
        return result
    }
}

internal class RecordingUpdatePort : UpdateCommandPort {
    val calls = ArrayList<String>()
    var checkResult: UpdatePortResult = UpdatePortResult.Accepted
    var setModeResult: UpdatePortResult = UpdatePortResult.Accepted
    var requestDownloadResult: UpdatePortResult = UpdatePortResult.Accepted
    var throwOnCall: Boolean = false

    private fun record(value: String): UpdatePortResult {
        calls.add(value)
        if (throwOnCall) throw IllegalStateException("update port failure")
        return when (value) {
            "check" -> checkResult
            "requestDownload" -> requestDownloadResult
            else -> setModeResult
        }
    }

    override fun check(): UpdatePortResult = record("check")

    override fun setMode(mode: UpdateMode): UpdatePortResult = record("setMode:${mode.wire}")

    override fun requestDownload(): UpdatePortResult = record("requestDownload")
}

internal class RecordingLocalApprovalPort : LocalApprovalModalPort {
    val prompts = ArrayList<GuestLinkApprovalPrompt>()
    val dismissed = ArrayList<LocalApprovalKind>()
    var showResult: Boolean = true

    override fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean {
        prompts.add(prompt)
        return showResult
    }

    override fun dismissApprovalModal(kind: LocalApprovalKind) {
        dismissed.add(kind)
    }
}

internal class TestPorts(
    val home: RecordingHomePort = RecordingHomePort(),
    val link: RecordingLinkPort = RecordingLinkPort(),
    val player: RecordingPlayerPort = RecordingPlayerPort(),
    val update: RecordingUpdatePort = RecordingUpdatePort(),
    val localApproval: RecordingLocalApprovalPort = RecordingLocalApprovalPort(),
) {
    fun toCommandPorts(): CommandPorts = CommandPorts(home, link, player, update, localApproval)
}

internal fun testGate(
    ports: TestPorts = TestPorts(),
    @Suppress("UNUSED_PARAMETER") role: CommandRole = CommandRole.ROOM_OWNER,
    host: HostState = defaultHost(),
    config: CommandGateConfig = CommandGateConfig(),
    connectionId: String? = CONNECTION_ID,
    instanceId: String = INSTANCE_ID,
): CommandGate = CommandGate(
    config = config,
    ports = ports.toCommandPorts(),
    instanceId = instanceId,
    role = role,
    connectionId = connectionId,
    initialState = host,
)

internal fun navCommand(
    sequence: Int,
    requestId: String = "req_synthetic_cmd_00${sequence.toString().padStart(2, '0')}",
    action: CommandAction = CommandAction.NAV_LEFT,
    issuedAt: Instant = T0,
    expiresAt: Instant = CLICK_DEADLINE,
    connectionId: String = CONNECTION_ID,
    instanceId: String = INSTANCE_ID,
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
): ServerMessage.Command = ServerMessage.Command(
    connectionId = connectionId,
    targetInstanceId = instanceId,
    requestId = requestId,
    sequence = sequence,
    issuedAt = issuedAt,
    expiresAt = expiresAt,
    role = role,
    grantId = grantId,
    action = action,
    params = CommandParams.Empty,
)

internal fun openAppCommand(
    sequence: Int,
    requestId: String = "req_synthetic_app_00${sequence.toString().padStart(2, '0')}",
    packageId: String = APPROVED_PACKAGE,
    expiresAt: Instant = CLICK_DEADLINE,
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
): ServerMessage.Command = ServerMessage.Command(
    connectionId = CONNECTION_ID,
    targetInstanceId = INSTANCE_ID,
    requestId = requestId,
    sequence = sequence,
    issuedAt = T0,
    expiresAt = expiresAt,
    role = role,
    grantId = grantId,
    action = CommandAction.OPEN_APP,
    params = CommandParams.OpenApp(packageId),
)

internal fun openLinkCommand(
    sequence: Int,
    requestId: String = "req_synthetic_link_00${sequence.toString().padStart(2, '0')}",
    url: String = "https://media.example.com/videos/synthetic.mp4",
    mode: LinkMode = LinkMode.AUTO,
    approvalMode: LinkApprovalMode? = LinkApprovalMode.NONE,
    expiresAt: Instant = LINK_DEADLINE,
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
    connectionId: String = CONNECTION_ID,
): ServerMessage.Command {
    val validation = LinkPolicy.validate(url)
    require(validation is LinkValidation.Valid) { "test URL must be valid: $url" }
    return ServerMessage.Command(
        connectionId = connectionId,
        targetInstanceId = INSTANCE_ID,
        requestId = requestId,
        sequence = sequence,
        issuedAt = T0,
        expiresAt = expiresAt,
        role = role,
        grantId = grantId,
        action = CommandAction.OPEN_LINK,
        params = CommandParams.OpenLink(validation.url, mode, approvalMode),
    )
}

internal fun updateCheckCommand(
    sequence: Int,
    requestId: String = "req_synthetic_upd_00${sequence.toString().padStart(2, '0')}",
    expiresAt: Instant = UPDATE_DEADLINE,
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
): ServerMessage.UpdateCommand = ServerMessage.UpdateCommand(
    connectionId = CONNECTION_ID,
    targetInstanceId = INSTANCE_ID,
    requestId = requestId,
    sequence = sequence,
    issuedAt = T0,
    expiresAt = expiresAt,
    role = role,
    grantId = grantId,
    action = UpdateAction.CHECK,
    mode = null,
)

internal fun updateSetModeCommand(
    sequence: Int,
    mode: UpdateMode = UpdateMode.CHECK_AUTO_DOWNLOAD,
    requestId: String = "req_synthetic_upd_set_${sequence.toString().padStart(2, '0')}",
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
): ServerMessage.UpdateCommand = ServerMessage.UpdateCommand(
    connectionId = CONNECTION_ID,
    targetInstanceId = INSTANCE_ID,
    requestId = requestId,
    sequence = sequence,
    issuedAt = T0,
    expiresAt = UPDATE_DEADLINE,
    role = role,
    grantId = grantId,
    action = UpdateAction.SET_MODE,
    mode = mode,
)

internal fun updateDownloadCommand(
    sequence: Int,
    requestId: String = "req_synthetic_upd_dl_${sequence.toString().padStart(2, '0')}",
    role: CommandRole = CommandRole.ROOM_OWNER,
    grantId: String = OWNER_GRANT_ID,
): ServerMessage.UpdateCommand = ServerMessage.UpdateCommand(
    connectionId = CONNECTION_ID,
    targetInstanceId = INSTANCE_ID,
    requestId = requestId,
    sequence = sequence,
    issuedAt = T0,
    expiresAt = UPDATE_DEADLINE,
    role = role,
    grantId = grantId,
    action = UpdateAction.REQUEST_DOWNLOAD,
    mode = null,
)

internal fun cancelCommand(
    sequence: Int,
    requestId: String,
    reason: CommandCancelReason = CommandCancelReason.LOCAL_APPROVAL_MODAL,
    connectionId: String = CONNECTION_ID,
): ServerMessage.Cancel = ServerMessage.Cancel(
    connectionId = connectionId,
    requestId = requestId,
    sequence = sequence,
    reason = reason,
    sentAt = T0,
)
