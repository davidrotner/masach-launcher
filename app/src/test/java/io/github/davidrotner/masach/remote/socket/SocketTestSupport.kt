package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandResultDetail
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.CommandOutcome
import io.github.davidrotner.masach.remote.commands.CommandRejection
import io.github.davidrotner.masach.remote.commands.CommandRejectionCode
import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.commands.UpdateRejection
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.SyntheticPki
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import java.io.File
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Random
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

internal val SOCKET_T0: Instant = Instant.parse("2026-12-16T10:00:00Z")
internal const val SOCKET_DEVICE_ID = "dev_synthetic_living"
internal const val SOCKET_INSTANCE_ID = "instance_synthetic_0001"
internal const val SOCKET_CONNECTION_ID = "conn_synthetic_0001"
internal const val SOCKET_ROOM_ID = "room_synthetic_living"
internal const val SOCKET_APP_VERSION = "2.0.0"
internal const val SOCKET_APP_CODE = 3
internal const val SOCKET_APP_GIT = "abcdef0"

internal fun socketRepoFile(relative: String): File {
    val candidates = listOf(File(relative), File("../$relative"), File("app/$relative"))
    return candidates.firstOrNull { it.isFile }
        ?: error("Missing repository file: $relative")
}

internal fun socketFixture(relative: String): String =
    socketRepoFile("contracts/v1/examples/$relative").readText(Charsets.UTF_8)

internal fun socketFixtureJson(relative: String): JsonValue =
    PairingJson.parse(socketFixture(relative))

internal fun defaultTestConfig(
    stateRevision: Long = 17L,
): TvSocketConfig = TvSocketConfig(
    app = TvVersionInfo(SOCKET_APP_VERSION, SOCKET_APP_CODE, "stable", SOCKET_APP_GIT),
    capabilities = TvDeviceCapabilities(),
    initialStateRevision = stateRevision,
)

internal fun testIdentity(
    notBefore: Instant = SOCKET_T0.minus(Duration.ofDays(1)),
    notAfter: Instant = SOCKET_T0.plus(Duration.ofDays(30)),
    origin: String = "https://hub.example.com",
): TvClientIdentity {
    val pki = SyntheticPki.identity("socket-primary")
    return TvClientIdentity(
        serverOrigin = ServerOrigin.parse(origin),
        deviceId = SOCKET_DEVICE_ID,
        roomId = SOCKET_ROOM_ID,
        roomName = "סלון לדוגמה",
        keyAlias = pki.alias,
        publicKeyJwk = pki.key.publicKeyJwk(),
        certificateChainPem = pki.certificateChainPem,
        certificateFingerprintSha256 = pki.fingerprint,
        notBefore = notBefore,
        notAfter = notAfter,
        keyManager = dummyKeyManager(pki.alias, pki.leaf),
    )
}

internal fun dummyKeyManager(
    alias: String,
    certificate: X509Certificate? = null,
): X509ExtendedKeyManager {
    val expectedAlias = alias
    return object : X509ExtendedKeyManager() {
        override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? =
            arrayOf(expectedAlias)

        override fun chooseClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String = expectedAlias

        override fun chooseEngineClientAlias(
            keyTypes: Array<out String>?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String = expectedAlias

        override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null

        override fun chooseServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            socket: Socket?,
        ): String? = null

        override fun chooseEngineServerAlias(
            keyType: String?,
            issuers: Array<out Principal>?,
            engine: SSLEngine?,
        ): String? = null

        override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
            if (alias == expectedAlias && certificate != null) arrayOf(certificate) else null

        override fun getPrivateKey(alias: String?): PrivateKey? = null
    }
}

class SocketTestClock(var now: Instant = SOCKET_T0) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }

    fun advanceMillis(millis: Long) {
        now = now.plusMillis(millis)
    }
}

class ManualSocketScheduler(private val clock: SocketTestClock) : SocketScheduler {
    private data class Entry(
        val id: Long,
        val due: Instant,
        val task: () -> Unit,
        var cancelled: Boolean,
    )

    private val entries = ArrayList<Entry>()
    private var nextId = 0L

    val pendingCount: Int get() = entries.count { !it.cancelled }

    override fun schedule(delayMs: Long, task: () -> Unit): SocketTimer {
        val entry = Entry(
            id = nextId++,
            due = clock.now.plusMillis(delayMs.coerceAtLeast(0L)),
            task = task,
            cancelled = false,
        )
        entries.add(entry)
        return SocketTimer { entry.cancelled = true }
    }

    fun advanceBy(millis: Long) {
        advanceTo(clock.now.plusMillis(millis))
    }

    fun advanceBySeconds(seconds: Long) {
        advanceBy(seconds * 1_000L)
    }

    fun advanceTo(target: Instant) {
        while (true) {
            val next = entries
                .asSequence()
                .filter { !it.cancelled && !it.due.isAfter(target) }
                .minWithOrNull(compareBy<Entry> { it.due }.thenBy { it.id })
                ?: break
            entries.remove(next)
            if (next.cancelled) continue
            if (next.due.isAfter(clock.now)) clock.now = next.due
            next.task()
        }
        if (target.isAfter(clock.now)) clock.now = target
    }
}

class FakeSocketConnection : SocketConnection {
    val sent: MutableList<String> = ArrayList()
    val closed: MutableList<Pair<Int, String>> = ArrayList()
    var cancelCount: Int = 0
    var sendResult: Boolean = true
    var onSend: ((String) -> Unit)? = null

    override fun send(text: String): Boolean {
        if (!sendResult) return false
        sent.add(text)
        onSend?.invoke(text)
        return true
    }

    override fun close(code: Int, reason: String) {
        closed.add(code to reason)
    }

    override fun cancel() {
        cancelCount++
    }

    internal fun lastJson(): Map<String, JsonValue> = PairingJson.objectValue(sent.last())
}

class FakeSocketConnector : SocketConnector {
    data class Session(
        val index: Int,
        val endpoint: SocketEndpoint,
        val listener: SocketConnectionListener,
        val connection: FakeSocketConnection,
    )

    val sessions: MutableList<Session> = ArrayList()

    override fun connect(
        endpoint: SocketEndpoint,
        listener: SocketConnectionListener,
    ): SocketConnection {
        val connection = FakeSocketConnection()
        sessions.add(Session(sessions.size, endpoint, listener, connection))
        return connection
    }

    fun session(index: Int = sessions.lastIndex): Session = sessions[index]

    fun open(index: Int = sessions.lastIndex) {
        val s = session(index)
        s.listener.onOpen(s.connection)
    }

    fun text(text: String, index: Int = sessions.lastIndex) {
        val s = session(index)
        s.listener.onText(s.connection, text)
    }

    fun binary(size: Int = 4, index: Int = sessions.lastIndex) {
        val s = session(index)
        s.listener.onBinary(s.connection, size)
    }

    fun closing(code: Int, index: Int = sessions.lastIndex) {
        val s = session(index)
        s.listener.onClosing(s.connection, code, "server_close")
    }

    fun closed(code: Int, index: Int = sessions.lastIndex) {
        val s = session(index)
        s.listener.onClosed(s.connection, code, "server_close")
    }

    fun failure(
        failure: SocketTransportFailure = SocketTransportFailure(SocketTransportFailureKind.NETWORK_UNAVAILABLE),
        index: Int = sessions.lastIndex,
    ) {
        val s = session(index)
        s.listener.onFailure(s.connection, failure)
    }

    fun lastSent(index: Int = sessions.lastIndex): List<String> = session(index).connection.sent
}

class RecordingSocketHooks : TvSocketHooks {
    val statuses: MutableList<TvSocketStatus> = ArrayList()
    val helloAcks: MutableList<HelloAck> = ArrayList()
    val heartbeatAcks: MutableList<HeartbeatAck> = ArrayList()
    val pairingPending: MutableList<PairingPendingEvent> = ArrayList()
    val commands: MutableList<ServerMessage.Command> = ArrayList()
    val cancels: MutableList<ServerMessage.Cancel> = ArrayList()
    val updateCommands: MutableList<ServerMessage.UpdateCommand> = ArrayList()
    val profileCommits: MutableList<io.github.davidrotner.masach.remote.profile.ProfileCommit> = ArrayList()
    val screenshotRequests: MutableList<io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest> = ArrayList()
    val transferEvents: MutableList<io.github.davidrotner.masach.remote.transfers.TransferServerEvent> = ArrayList()
    val videoTransferEvents: MutableList<io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent> = ArrayList()
    val revoked: MutableList<RevokedEvent> = ArrayList()
    val mismatches: MutableList<ProtocolMismatchInfo> = ArrayList()
    val unavailable: MutableList<Instant?> = ArrayList()
    val serverErrors: MutableList<SocketServerError> = ArrayList()
    val errors: MutableList<SocketError> = ArrayList()

    override fun onStatus(status: TvSocketStatus) {
        statuses.add(status)
    }

    override fun onHelloAck(ack: HelloAck) {
        helloAcks.add(ack)
    }

    override fun onHeartbeatAck(ack: HeartbeatAck) {
        heartbeatAcks.add(ack)
    }

    override fun onPairingPending(pending: PairingPendingEvent) {
        pairingPending.add(pending)
    }

    override fun onCommand(command: ServerMessage.Command) {
        commands.add(command)
    }

    override fun onCommandCancel(cancel: ServerMessage.Cancel) {
        cancels.add(cancel)
    }

    override fun onUpdateCommand(command: ServerMessage.UpdateCommand) {
        updateCommands.add(command)
    }

    override fun onProfileCommit(commit: io.github.davidrotner.masach.remote.profile.ProfileCommit) {
        profileCommits.add(commit)
    }

    override fun onScreenshotRequest(request: io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest) {
        screenshotRequests.add(request)
    }

    override fun onTransferEvent(event: io.github.davidrotner.masach.remote.transfers.TransferServerEvent) {
        transferEvents.add(event)
    }

    override fun onVideoTransferEvent(event: io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent) {
        videoTransferEvents.add(event)
    }

    override fun onRevoked(event: RevokedEvent) {
        revoked.add(event)
    }

    override fun onProtocolMismatch(info: ProtocolMismatchInfo) {
        mismatches.add(info)
    }

    override fun onUnavailable(lastSeen: Instant?) {
        unavailable.add(lastSeen)
    }

    override fun onServerError(error: SocketServerError) {
        serverErrors.add(error)
    }

    override fun onError(error: SocketError) {
        errors.add(error)
    }
}

internal fun serverCommandFixture(
    relative: String,
    connectionIdOverride: String? = null,
    instanceOverride: String? = null,
): String {
    var raw = socketFixture(relative)
    if (connectionIdOverride != null) {
        raw = raw.replace("\"conn_synthetic_0001\"", "\"$connectionIdOverride\"")
    }
    if (instanceOverride != null) {
        raw = raw.replace("\"instance_synthetic_0001\"", "\"$instanceOverride\"")
    }
    return raw
}

internal fun helloAckFixture(
    connectionId: String = SOCKET_CONNECTION_ID,
    deviceId: String = SOCKET_DEVICE_ID,
    instanceId: String = SOCKET_INSTANCE_ID,
): String = socketFixture("valid/ws-server-hello-ack.json")
    .replace(SOCKET_CONNECTION_ID, connectionId)
    .replace(SOCKET_DEVICE_ID, deviceId)
    .replace(SOCKET_INSTANCE_ID, instanceId)

internal fun commandTerminalApplied(
    requestId: String = "req_synthetic_link_0001",
    sequence: Int = 4,
    completedAt: Instant = SOCKET_T0.plusSeconds(2),
    duplicate: Boolean = false,
): CommandTerminal = CommandTerminal(
    requestId = requestId,
    sequence = sequence,
    action = CommandAction.OPEN_LINK,
    status = TerminalStatus.APPLIED,
    completedAt = completedAt,
    duplicate = duplicate,
    result = CommandResultDetail(
        outcome = CommandOutcome.LINK_OPENED,
        disposition = LinkDisposition.SERVICE_APP_HANDOFF,
        handedOff = true,
    ),
)

internal fun commandTerminalRejected(
    requestId: String = "req_synthetic_cmd_0002",
    sequence: Int = 5,
    completedAt: Instant = SOCKET_T0.plusSeconds(2),
    duplicate: Boolean = false,
): CommandTerminal = CommandTerminal(
    requestId = requestId,
    sequence = sequence,
    action = CommandAction.NAV_LEFT,
    status = TerminalStatus.REJECTED,
    completedAt = completedAt,
    duplicate = duplicate,
    rejection = CommandRejection(CommandRejectionCode.APPROVAL_MODAL_ACTIVE),
)

internal fun updateTerminalApplied(
    requestId: String = "req_synthetic_upd_0001",
    sequence: Int = 7,
    completedAt: Instant = SOCKET_T0.plusSeconds(2),
    duplicate: Boolean = false,
): UpdateTerminal = UpdateTerminal(
    requestId = requestId,
    sequence = sequence,
    action = UpdateAction.CHECK,
    status = TerminalStatus.APPLIED,
    completedAt = completedAt,
    duplicate = duplicate,
)

internal fun updateTerminalRejected(
    requestId: String = "req_synthetic_upd_0003",
    sequence: Int = 8,
    completedAt: Instant = SOCKET_T0.plusSeconds(2),
    duplicate: Boolean = false,
): UpdateTerminal = UpdateTerminal(
    requestId = requestId,
    sequence = sequence,
    action = UpdateAction.REQUEST_DOWNLOAD,
    status = TerminalStatus.REJECTED,
    completedAt = completedAt,
    duplicate = duplicate,
    rejection = UpdateRejection(UpdateRejectionCode.UPDATE_BUSY),
)

internal fun successfulClient(
    hooks: RecordingSocketHooks = RecordingSocketHooks(),
    clock: SocketTestClock = SocketTestClock(),
    scheduler: ManualSocketScheduler = ManualSocketScheduler(clock),
    connector: FakeSocketConnector = FakeSocketConnector(),
    identity: TvClientIdentity = testIdentity(),
    config: TvSocketConfig = defaultTestConfig(),
    random: Random = Random(1234L),
): Triple<TvSocketClient, FakeSocketConnector, RecordingSocketHooks> {
    val client = TvSocketClient(
        identity = identity,
        config = config,
        hooks = hooks,
        connector = connector,
        clock = clock,
        scheduler = scheduler,
        reconnectPolicy = ReconnectPolicy(),
        random = random,
        instanceId = SOCKET_INSTANCE_ID,
    )
    client.start()
    connector.open()
    connector.text(helloAckFixture())
    return Triple(client, connector, hooks)
}

internal fun fixtureJsonObject(text: String): Map<String, JsonValue> = PairingJson.objectValue(text)

internal fun jsonString(root: Map<String, JsonValue>, name: String): String =
    (root[name] as? JsonValue.Str)?.value ?: error("missing string $name")

internal fun jsonInt(root: Map<String, JsonValue>, name: String): Int =
    (root[name] as? JsonValue.Num)?.value?.toInt() ?: error("missing int $name")

internal fun jsonBool(root: Map<String, JsonValue>, name: String): Boolean =
    (root[name] as? JsonValue.Bool)?.value ?: error("missing bool $name")
