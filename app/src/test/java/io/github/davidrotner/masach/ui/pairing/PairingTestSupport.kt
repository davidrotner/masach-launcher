package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.ui.GridFocus
import java.time.Instant
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

internal val TEST_NOW: Instant = Instant.parse("2026-12-16T12:00:00Z")

internal class MutableTestClock(var now: Instant = TEST_NOW)

internal fun pairingFailure(reason: PairingFailureReason): PairingException =
    PairingException(reason, httpStatus = 503, supportCode = "SUP-ABC123")

internal fun samplePaired(
    roomName: String = "סלון",
    host: String = "hub.example.com",
): PairingPairedInfo = PairingPairedInfo(
    deviceId = "dev_00000001",
    roomId = "room_00000001",
    roomName = roomName,
    serverBaseUrl = "https://$host",
    serverHost = host,
    certificateNotBefore = TEST_NOW.minusSeconds(3600),
    certificateNotAfter = TEST_NOW.plusSeconds(86_400),
    pairedAt = TEST_NOW.minusSeconds(600),
)

internal fun sampleSession(
    role: PairingRole = PairingRole.FAMILY_REMOTE,
    code: String = "48291736",
    verification: String = "603914",
    fixedUrl: String = "https://hub.example.com/pair",
    expiresAt: Instant = TEST_NOW.plusSeconds(120),
    receivedAt: Instant = TEST_NOW,
): PhoneSessionView = PhoneSessionView(
    pairingSessionId = "sess_00000001",
    roomId = "room_00000001",
    roomName = "סלון",
    role = role,
    code = code,
    verificationNumber = verification,
    fixedUrl = fixedUrl,
    expiresAt = expiresAt,
    receivedAt = receivedAt,
)

internal fun sampleClaim(
    session: PhoneSessionView,
    claimId: String = "claim_00000001",
    expiresAt: Instant = session.expiresAt,
): PhonePendingClaimInfo = PhonePendingClaimInfo(
    claimId = claimId,
    requestedRole = session.role,
    roomId = session.roomId,
    roomName = session.roomName,
    verificationNumber = session.verificationNumber,
    expiresAt = expiresAt,
)

internal fun statusFor(
    session: PhoneSessionView,
    status: String = "open",
    claims: List<PhonePendingClaimInfo> = emptyList(),
    expiresAt: Instant = session.expiresAt,
): PhoneSessionStatusInfo = PhoneSessionStatusInfo(
    pairingSessionId = session.pairingSessionId,
    status = status,
    expiresAt = expiresAt,
    claims = claims,
)

internal fun sampleApproval(
    session: PhoneSessionView,
    claimId: String = "claim_00000001",
    openedAt: Instant = TEST_NOW,
    deadline: Instant = TEST_NOW.plusSeconds(120),
): PhoneApprovalInfo = PhoneApprovalInfo(
    claimId = claimId,
    sessionId = session.pairingSessionId,
    roomName = session.roomName,
    role = session.role,
    verificationNumber = session.verificationNumber,
    openedAt = openedAt,
    deadline = deadline,
)

internal fun sampleGrant(
    grantId: String = "grant_00000001",
    role: PairingRole = PairingRole.FAMILY_REMOTE,
    roomName: String = "סלון",
    status: String = "active",
): PairingGrantView = PairingGrantView(
    grantId = grantId,
    deviceId = "dev_00000001",
    roomId = "room_00000001",
    roomName = roomName,
    role = role,
    permissions = listOf("device.read", "remote.control"),
    status = status,
    createdAt = TEST_NOW.minusSeconds(300),
    expiresAt = null,
    revokedAt = if (status == "revoked") TEST_NOW else null,
)

internal class FakeRepositoryGateway(
    var current: PairingPairedInfo? = null,
) : PairingRepositoryGateway {
    var loadError: Throwable? = null
    var unpairError: Throwable? = null
    var loadCalls = 0
    var unpairCalls = 0
    var lastCallThread: String? = null

    override fun loadCurrent(): PairingPairedInfo? {
        loadCalls++
        lastCallThread = Thread.currentThread().name
        loadError?.let { throw it }
        return current
    }

    override fun unpair() {
        unpairCalls++
        lastCallThread = Thread.currentThread().name
        unpairError?.let { throw it }
        current = null
    }
}

internal class FakeConsoleGateway : PairingConsoleGateway {
    var startError: Throwable? = null
    var startInfo: PairingConsoleClaimInfo = PairingConsoleClaimInfo(
        claimId = "claim_00000001",
        verificationNumber = "654321",
        expiresAt = TEST_NOW.plusSeconds(120),
    )
    var pollError: Throwable? = null
    val pollOutcomes = ArrayDeque<PairingConsolePoll>()
    var completeError: Throwable? = null
    var completeInfo: PairingPairedInfo = samplePaired()
    var lastStartBaseUrl: String? = null
    var lastStartCode: String? = null
    var lastStartInfo: TvVersionInfo? = null
    var pollCalls = 0
    var completeCalls = 0
    val cancelCalls = mutableListOf<String>()
    var cleanupCalls = 0
    var lastCallThread: String? = null

    override fun startClaim(
        serverBaseUrl: String,
        code: String,
        tvInfo: TvVersionInfo,
    ): PairingConsoleClaimInfo {
        lastCallThread = Thread.currentThread().name
        lastStartBaseUrl = serverBaseUrl
        lastStartCode = code
        lastStartInfo = tvInfo
        startError?.let { throw it }
        return startInfo
    }

    override fun pollClaim(claimId: String): PairingConsolePoll {
        lastCallThread = Thread.currentThread().name
        pollCalls++
        pollError?.let { throw it }
        if (pollOutcomes.isEmpty()) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
        return pollOutcomes.removeFirst()
    }

    override fun completeClaim(claimId: String): PairingPairedInfo {
        lastCallThread = Thread.currentThread().name
        completeCalls++
        completeError?.let { throw it }
        return completeInfo
    }

    override fun cancelClaim(claimId: String) {
        lastCallThread = Thread.currentThread().name
        cancelCalls += claimId
    }

    override fun cleanup() {
        cleanupCalls++
    }
}

internal class FakePhoneGateway : PairingPhoneGateway {
    var createError: Throwable? = null
    var sessionView: PhoneSessionView = sampleSession()
    var statusError: Throwable? = null
    var status: PhoneSessionStatusInfo = statusFor(sessionView)
    var presentError: Throwable? = null
    var approvalInfo: PhoneApprovalInfo = sampleApproval(sessionView)
    var decisionError: Throwable? = null
    var decisionInfo: PhoneDecisionInfo = PhoneDecisionInfo(
        claimId = "claim_00000001",
        approved = false,
        status = "rejected",
        decidedAt = TEST_NOW,
    )
    var expiry: PhoneApprovalExpiry = PhoneApprovalExpiry.StillActive
    var lastCreatedRole: PairingRole? = null
    var createCalls = 0
    var statusCalls = 0
    var presentCalls = 0
    var expireCalls = 0
    var dismissCalls = 0
    var cleanupCalls = 0
    val events = mutableListOf<PhysicalRemoteEvent>()
    val discardCalls = mutableListOf<String>()
    var lastCallThread: String? = null

    override fun createSession(role: PairingRole): PhoneSessionView {
        lastCallThread = Thread.currentThread().name
        createCalls++
        lastCreatedRole = role
        createError?.let { throw it }
        return sessionView
    }

    override fun getSessionStatus(sessionId: String): PhoneSessionStatusInfo {
        lastCallThread = Thread.currentThread().name
        statusCalls++
        statusError?.let { throw it }
        return status
    }

    override fun presentForPhysicalApproval(sessionId: String, claimId: String): PhoneApprovalInfo {
        presentCalls++
        presentError?.let { throw it }
        return approvalInfo
    }

    override fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent): PhoneDecisionInfo {
        lastCallThread = Thread.currentThread().name
        events += event
        decisionError?.let { throw it }
        return decisionInfo
    }

    override fun expireApprovalIfNeeded(): PhoneApprovalExpiry {
        expireCalls++
        return expiry
    }

    override fun dismissLocalApproval() {
        dismissCalls++
    }

    override fun discardSession(sessionId: String) {
        lastCallThread = Thread.currentThread().name
        discardCalls += sessionId
    }

    override fun cleanup() {
        cleanupCalls++
    }
}

internal class FakeGrantsGateway : PairingGrantsGateway {
    var listError: Throwable? = null
    var listResult: List<PairingGrantView> = listOf(sampleGrant())
    var revokeError: Throwable? = null
    var revokeResult: PairingGrantRevocation = PairingGrantRevocation(
        grantId = "grant_00000001",
        deviceId = "dev_00000001",
        revokedAt = TEST_NOW,
    )
    var listCalls = 0
    val revokeCalls = CopyOnWriteArrayList<String>()
    var lastCallThread: String? = null

    override fun listGrants(): List<PairingGrantView> {
        lastCallThread = Thread.currentThread().name
        listCalls++
        listError?.let { throw it }
        return listResult
    }

    override fun revokeGrant(grantId: String): PairingGrantRevocation {
        lastCallThread = Thread.currentThread().name
        revokeCalls += grantId
        revokeError?.let { throw it }
        return revokeResult
    }
}

internal class RecordingHomeHooks : PairingHomeHooks {
    val opened = mutableListOf<Pair<String, PairingRemoteApprovalState>>()
    val closed = mutableListOf<Pair<String, String>>()
    val statuses = mutableListOf<Pair<Boolean, String?>>()

    override fun onPairingApprovalModalOpened(kind: String, state: PairingRemoteApprovalState) {
        opened += kind to state
    }

    override fun onPairingApprovalModalClosed(kind: String, outcome: String) {
        closed += kind to outcome
    }

    override fun onPairingStatusChanged(paired: Boolean, roomName: String?) {
        statuses += paired to roomName
    }
}

internal data class ControllerHarness(
    val controller: PairingController,
    val repository: FakeRepositoryGateway,
    val console: FakeConsoleGateway,
    val phone: FakePhoneGateway,
    val grants: FakeGrantsGateway,
    val clock: MutableTestClock,
    val hooks: RecordingHomeHooks,
    val closed: MutableList<Unit>,
)

internal fun harness(
    paired: PairingPairedInfo? = null,
    session: PhoneSessionView = sampleSession(),
    ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.Unconfined,
): ControllerHarness {
    val repository = FakeRepositoryGateway(paired)
    val console = FakeConsoleGateway()
    val phone = FakePhoneGateway().apply {
        sessionView = session
        status = statusFor(session)
        approvalInfo = sampleApproval(session)
    }
    val grants = FakeGrantsGateway()
    val clock = MutableTestClock()
    val hooks = RecordingHomeHooks()
    val closed = mutableListOf<Unit>()
    val controller = PairingController(
        gateways = PairingGateways(repository, console, phone, grants),
        tvInfo = TvVersionInfo(
            versionName = "1.1.0",
            versionCode = 2,
            channel = "stable",
            gitRevision = "unknown",
        ),
        now = { clock.now },
        ioDispatcher = ioDispatcher,
        onPairedStatusChanged = { isPaired, roomName ->
            hooks.onPairingStatusChanged(isPaired, roomName)
        },
        onClose = { closed += Unit },
    )
    return ControllerHarness(controller, repository, console, phone, grants, clock, hooks, closed)
}

internal fun PairingController.runBlocking(command: PairingCommand) {
    kotlinx.coroutines.runBlocking { run(command) }
}

internal fun PairingController.tickBlocking() {
    kotlinx.coroutines.runBlocking { tick() }
}

internal fun PairingController.key(key: PairingKey): PairingCommand? = onKey(key)

internal fun PairingController.refresh() = runBlocking { run(PairingCommand.RefreshOverview) }

private val NAV_DIRECTIONS = listOf(
    PairingKey.Up,
    PairingKey.Down,
    PairingKey.Left,
    PairingKey.Right,
)

private fun findPath(
    start: GridFocus,
    isGoal: (GridFocus) -> Boolean,
    move: (GridFocus, PairingKey) -> GridFocus,
): List<PairingKey>? {
    if (isGoal(start)) return emptyList()
    val visited = HashSet<GridFocus>()
    visited += start
    val queue = ArrayDeque<Pair<GridFocus, List<PairingKey>>>()
    queue += start to emptyList()
    while (queue.isNotEmpty()) {
        val (focus, path) = queue.removeFirst()
        for (direction in NAV_DIRECTIONS) {
            val next = move(focus, direction)
            if (next == focus || !visited.add(next)) continue
            val nextPath = path + direction
            if (isGoal(next)) return nextPath
            queue += next to nextPath
        }
    }
    return null
}

internal fun typeHostname(controller: PairingController, text: String) {
    for (char in text) {
        val state = controller.state.value as PairingUiState.ConsoleHost
        val path = findPath(
            start = state.focus,
            isGoal = { hostKeyAt(it) == HostKey.Char(char.toString()) },
            move = ::moveHostFocus,
        ) ?: error("no host key for $char")
        path.forEach { controller.key(it) }
        check(controller.key(PairingKey.Ok) == null)
    }
}

internal fun hostAction(controller: PairingController, action: HostAction) {
    val state = controller.state.value as PairingUiState.ConsoleHost
    val path = findPath(
        start = state.focus,
        isGoal = { hostKeyAt(it) == HostKey.Action(action) },
        move = ::moveHostFocus,
    ) ?: error("no host action $action")
    path.forEach { controller.key(it) }
    if (action != HostAction.Submit && action != HostAction.Cancel) {
        check(controller.key(PairingKey.Ok) == null)
    }
}

internal fun submitHostname(controller: PairingController, hostname: String) {
    hostAction(controller, HostAction.Clear)
    typeHostname(controller, hostname)
    hostAction(controller, HostAction.Submit)
    check(controller.key(PairingKey.Ok) == null)
}

internal fun typeCode(controller: PairingController, digits: String) {
    for (char in digits) {
        val state = controller.state.value as PairingUiState.ConsoleCode
        val path = findPath(
            start = state.focus,
            isGoal = { codeKeyAt(it) == CodeKey.Digit(char.toString()) },
            move = ::moveCodeFocus,
        ) ?: error("no code key for $char")
        path.forEach { controller.key(it) }
        check(controller.key(PairingKey.Ok) == null)
    }
}

internal fun codeActionFocus(controller: PairingController, action: CodeAction) {
    val state = controller.state.value as PairingUiState.ConsoleCode
    val path = findPath(
        start = state.focus,
        isGoal = { codeKeyAt(it) == CodeKey.Action(action) },
        move = ::moveCodeFocus,
    ) ?: error("no code action $action")
    path.forEach { controller.key(it) }
}

internal fun startConsoleClaim(
    controller: PairingController,
    host: String,
    code: String,
): PairingCommand.ClaimConsole {
    submitHostname(controller, host)
    check(controller.state.value is PairingUiState.ConsoleCode)
    typeCode(controller, code)
    codeActionFocus(controller, CodeAction.Submit)
    val command = controller.key(PairingKey.Ok)
    check(command is PairingCommand.ClaimConsole)
    return command
}

internal fun openGrants(controller: PairingController): PairingCommand {
    val fromOverview = controller.state.value
    if (fromOverview is PairingUiState.Overview) {
        val actionIndex = overviewActions(fromOverview.paired).indexOf(OverviewAction.GRANTS_AND_UNPAIR)
        if (fromOverview.focusAction < actionIndex) {
            controller.key(PairingKey.Left)
        } else if (fromOverview.focusAction > actionIndex) {
            controller.key(PairingKey.Right)
        }
        val command = controller.key(PairingKey.Ok)
        check(command is PairingCommand.LoadGrants)
        return command
    }
    error("not in overview")
}


