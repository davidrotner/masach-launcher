package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.CommandGate
import io.github.davidrotner.masach.remote.commands.CommandPorts
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PlaybackSnapshot
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.commands.UpdateCommandPort
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.time.Instant

internal const val TEST_DEVICE_ID = "dev_synthetic_living"
internal const val TEST_ROOM_ID = "room_synthetic_living"
internal const val TEST_CONNECTION_ID = "conn_synthetic_0001"
internal const val TEST_INSTANCE_ID = "instance_synthetic_0001"
internal val TEST_T0: Instant = Instant.parse("2026-12-16T10:00:00Z")
internal val TEST_NOW: Instant = TEST_T0.plusSeconds(1)
internal val TEST_UPDATE_DEADLINE: Instant = TEST_T0.plusSeconds(5)

internal fun repoFile(relative: String): File {
    val candidates = listOf(File(relative), File("../$relative"), File("app/$relative"))
    return candidates.firstOrNull { it.isFile }
        ?: error("Missing repository file: $relative")
}

internal fun contractFixture(relative: String): String =
    repoFile("contracts/v1/examples/$relative").readText(Charsets.UTF_8)

internal fun minifyJson(text: String): String {
    val out = StringBuilder(text.length)
    var inString = false
    var escaped = false
    for (ch in text) {
        if (inString) {
            out.append(ch)
            if (escaped) {
                escaped = false
            } else if (ch == '\\') {
                escaped = true
            } else if (ch == '"') {
                inString = false
            }
        } else {
            when (ch) {
                ' ', '\t', '\r', '\n' -> Unit
                '"' -> {
                    inString = true
                    out.append(ch)
                }
                else -> out.append(ch)
            }
        }
    }
    return out.toString()
}

internal fun testIdentity(): RemoteUpdateIdentity = RemoteUpdateIdentity(
    deviceId = TEST_DEVICE_ID,
    roomId = TEST_ROOM_ID,
    channel = ContractChannel.STABLE,
    gitRevision = "abcdef0",
)

internal fun ownerSession(
    deviceId: String = TEST_DEVICE_ID,
    roomId: String = TEST_ROOM_ID,
    instanceId: String = TEST_INSTANCE_ID,
    connectionId: String = TEST_CONNECTION_ID,
    role: CommandRole = CommandRole.ROOM_OWNER,
    authenticated: Boolean = true,
    active: Boolean = true,
    expiresAt: Instant? = null,
): RemoteUpdateSession = RemoteUpdateSession(
    deviceId = deviceId,
    roomId = roomId,
    instanceId = instanceId,
    connectionId = connectionId,
    role = role,
    authenticated = authenticated,
    active = active,
    expiresAt = expiresAt,
)

internal fun defaultHost(): HostState = HostState(
    foreground = ForegroundState.HOME,
    remote = RemoteControlStatus.ACTIVE,
    localApproval = LocalApprovalState.inactive(),
    playback = PlaybackSnapshot.IDLE,
    approvedPackages = emptySet(),
    roomName = "סלון לדוגמה",
)

internal class RecordingRemoteUpdateEngine(
    initialState: UpdateState = UpdateState(
        initialized = true,
        installedVersionCode = 2L,
        installedVersionName = "1.1.0",
        installedIdentitySupported = true,
        mode = UpdateMode.MANUAL,
        trustAnchorConfigured = true,
    ),
) : RemoteUpdateEngine {
    override val state = MutableStateFlow(initialState)
    val calls = ArrayList<String>()
    val scheduledModes = ArrayList<UpdateMode>()

    var checkResult: UpdateCommandResult = UpdateCommandResult.Accepted("check-1")
    var downloadResult: UpdateCommandResult = UpdateCommandResult.Accepted("download-1")
    var setModeResult: UpdateCommandResult = UpdateCommandResult.Accepted("mode-1")

    override fun checkNow(): UpdateCommandResult {
        calls.add("check")
        return checkResult
    }

    override fun downloadUpdate(): UpdateCommandResult {
        calls.add("requestDownload")
        return downloadResult
    }

    override fun applyModeAndSchedule(mode: UpdateMode): UpdateCommandResult {
        calls.add("setMode:${mode.name}")
        scheduledModes.add(mode)
        return setModeResult
    }
}

internal class NoopHomePort : HomeControlPort {
    val calls = ArrayList<String>()
    override fun navigate(direction: NavigationDirection) { calls.add("nav:${direction.wire}") }
    override fun select() { calls.add("select") }
    override fun back() { calls.add("back") }
    override fun openApp(packageId: String): Boolean {
        calls.add("openApp")
        return false
    }
}

internal class NoopLinkPort : LinkControlPort {
    override fun open(request: LinkOpenRequest): LinkOpenResult =
        LinkOpenResult.Rejected(io.github.davidrotner.masach.remote.commands.CommandRejectionCode.LINK_INVALID)
}

internal class NoopPlayerPort : PlayerControlPort {
    override fun stopPlayback(): StopPlaybackResult = StopPlaybackResult.Stopped
}

internal class NoopLocalApprovalPort : LocalApprovalModalPort {
    override fun showGuestLinkApproval(
        prompt: io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt,
    ): Boolean = false

    override fun dismissApprovalModal(kind: LocalApprovalKind) = Unit
}

internal fun testGate(
    engine: RemoteUpdateEngine,
    host: HostState = defaultHost(),
    role: CommandRole = CommandRole.ROOM_OWNER,
    connectionId: String? = TEST_CONNECTION_ID,
    instanceId: String = TEST_INSTANCE_ID,
): CommandGate {
    val updatePort: UpdateCommandPort = OwnerPhoneUpdateCommandPort(engine)
    val ports = CommandPorts(
        home = NoopHomePort(),
        link = NoopLinkPort(),
        player = NoopPlayerPort(),
        update = updatePort,
        localApproval = NoopLocalApprovalPort(),
    )
    return CommandGate(
        ports = ports,
        instanceId = instanceId,
        role = role,
        connectionId = connectionId,
        initialState = host,
    )
}

internal fun fixtureUpdateCommand(
    fixtureName: String,
    sequence: Int,
    requestId: String? = null,
): String {
    var text = contractFixture("valid/$fixtureName")
    text = text.replace(Regex("\"sequence\"\\s*:\\s*[0-9]+"), "\"sequence\": $sequence")
    if (requestId != null) {
        text = text.replace(Regex("\"requestId\"\\s*:\\s*\"[^\"]+\""), "\"requestId\": \"$requestId\"")
    }
    return text
}

internal fun requestDownloadCommandJson(
    sequence: Int,
    requestId: String = "req_synthetic_upd_0003",
    connectionId: String = TEST_CONNECTION_ID,
    instanceId: String = TEST_INSTANCE_ID,
    issuedAt: Instant = TEST_T0,
    expiresAt: Instant = TEST_UPDATE_DEADLINE,
): String =
    """{"type":"update.command","protocolVersion":"1.0","connectionId":"$connectionId",""" +
        """"targetInstanceId":"$instanceId","requestId":"$requestId","sequence":$sequence,""" +
        """"issuedAt":"$issuedAt","expiresAt":"$expiresAt","role":"room_owner",""" +
        """"grantId":"grant_synthetic_owner_001","action":"requestDownload","params":{}}"""

internal fun syntheticAvailableUpdate(
    versionName: String = "1.2.0",
    versionCode: Int = 3,
    sizeBytes: Long = 12_582_912L,
    notes: String? = "SECRET_RELEASE_NOTES /data/user/0/private https://example.invalid/secret",
) = io.github.davidrotner.masach.update.engine.AvailableUpdate(
    versionCode = versionCode,
    versionName = versionName,
    sizeBytes = sizeBytes,
    minApi = 28,
    sha256 = "a".repeat(64),
    expiresAt = "2099-01-15T00:00:00Z",
    releaseNotes = notes,
)

internal fun failedCheckState(error: UpdateEngineError): UpdateState = UpdateState(
    initialized = true,
    installedVersionCode = 2L,
    installedVersionName = "1.1.0",
    installedIdentitySupported = true,
    mode = UpdateMode.MANUAL,
    trustAnchorConfigured = true,
    checkStatus = io.github.davidrotner.masach.update.engine.UpdateCheckStatus.FAILED,
    lastError = error,
    lastFailedOperation = io.github.davidrotner.masach.update.engine.UpdateOperationKind.CHECK,
)
