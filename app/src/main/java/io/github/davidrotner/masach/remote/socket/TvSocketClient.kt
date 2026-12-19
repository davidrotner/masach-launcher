package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.transfers.TransferServerEvent
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Random

/**
 * Outgoing TV-to-hub WSS(mTLS) client for protocol 1.0.
 *
 * Responsibilities kept independent of Home/Android wiring:
 * - one outbound connection to the exact paired origin `/v1/tv`;
 * - strict 64 KiB UTF-8 text-frame parsing and bounded outbound queue;
 * - hello negotiation, periodic heartbeat (15s) and timeout (45s);
 * - exponential reconnect with jitter capped at 60s and no wake lock;
 * - lifecycle stop/start, local unpair, server revocation and certificate
 *   expiry handling;
 * - typed callbacks for pairing.pending, closed commands, cancels, update
 *   commands, and result builders/acknowledgment methods matching the hub;
 * - redacted errors and status (never raw frames, URLs, secrets or messages).
 */
class TvSocketClient(
    private val identity: TvClientIdentity,
    private val config: TvSocketConfig,
    private val hooks: TvSocketHooks = object : TvSocketHooks {},
    private val connector: SocketConnector = OkHttpSocketConnector(identity, config),
    private val clock: Clock = Clock.systemUTC(),
    private val scheduler: SocketScheduler = DefaultSocketScheduler.shared,
    private val reconnectPolicy: ReconnectPolicy = ReconnectPolicy(),
    private val random: Random = SecureRandom(),
    instanceId: String = generateInstanceId(),
) {
    init {
        require(SocketContract.isOpaqueId(identity.deviceId)) { "deviceId" }
        require(SocketContract.isOpaqueId(instanceId)) { "instanceId" }
    }

    val instanceId: String = instanceId
    val endpoint: SocketEndpoint = pairedSocketEndpoint(identity.serverOrigin)

    private val lock = Any()
    private val queue = BoundedFrameQueue(config.maxQueueFrames, config.maxQueueBytes)

    private var state: TvSocketState = TvSocketState.IDLE
    private var available: Boolean = false
    private var isTerminal: Boolean = false
    private var running: Boolean = false
    private var connectionId: String? = null
    private var negotiatedProtocol: String? = null
    private var heartbeatIntervalMs: Long = SocketContract.HEARTBEAT_INTERVAL_MS
    private var heartbeatTimeoutMs: Long = SocketContract.HEARTBEAT_TIMEOUT_MS
    private var reconnectAttempt: Int = 0
    private var retryDelayMs: Long? = null
    private var nextRetryAt: Instant? = null
    private var lastSeenAt: Instant? = null
    private var lastHeartbeatAckAt: Instant? = null
    private var stateRevision: Long = config.initialStateRevision
    private var lastAppliedSequence: Int = 0
    private var acknowledgedStateRevision: Long = 0L
    private var helloAccepted: Boolean = false
    private var epoch: Long = 0L
    private var activeConnection: SocketConnection? = null
    private var reconnectTimer: SocketTimer? = null
    private var heartbeatTimer: SocketTimer? = null
    private var timeoutTimer: SocketTimer? = null
    private var expiryTimer: SocketTimer? = null
    private var draining: Boolean = false

    val status: TvSocketStatus
        get() = synchronized(lock) { statusLocked() }

    val currentStateRevision: Long
        get() = synchronized(lock) { stateRevision }

    val currentLastAppliedSequence: Int
        get() = synchronized(lock) { lastAppliedSequence }

    val isConnected: Boolean
        get() = synchronized(lock) { state == TvSocketState.CONNECTED && available && !isTerminal }

    /**
     * Starts the outbound connection loop (or resumes after [stop]). Returns
     * false when already running or in a terminal state (revoked/protocol
     * mismatch/certificate invalid).
     */
    fun start(): Boolean = synchronized(lock) {
        if (running || isTerminal) return false
        if (!ensureIdentityValidLocked(now())) return false
        running = true
        reconnectAttempt = 0
        retryDelayMs = null
        nextRetryAt = null
        queue.clear()
        connectLocked()
        true
    }

    /** Lifecycle stop (for Activity/process lifecycle). No wake lock, no reconnect. */
    fun stop() = synchronized(lock) {
        if (!running && activeConnection == null && state == TvSocketState.STOPPED && !isTerminal) return
        running = false
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        val connection = activeConnection
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        available = false
        retryDelayMs = null
        nextRetryAt = null
        if (connection != null) {
            closeAndCancel(connection, 1000, "client_stop")
        }
        if (!isTerminal) state = TvSocketState.STOPPED
        publishStatusLocked()
    }

    /** Local unpair/revocation terminal: blocks reconnection until a new pairing creates a new client. */
    fun handleLocalUnpair() = synchronized(lock) {
        if (isTerminal && state == TvSocketState.REVOKED) return
        val at = now()
        running = false
        isTerminal = true
        state = TvSocketState.REVOKED
        available = false
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        val connection = activeConnection
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        retryDelayMs = null
        nextRetryAt = null
        if (connection != null) closeAndCancel(connection, 1000, "local_unpair")
        publishStatusLocked()
        val event = RevokedEvent(RevocationReason.LOCAL_UNPAIR, at)
        safeHook { hooks.onRevoked(event) }
    }

    /** Updates the monotonic state revision used by the next hello/heartbeat. */
    fun setStateRevision(revision: Long): Boolean = synchronized(lock) {
        if (revision < 0 || revision < stateRevision) return false
        stateRevision = revision
        true
    }

    fun updateStateRevision(revision: Long): Boolean = setStateRevision(revision)

    /**
     * Sends a DeviceState frame. Revisions must be monotonic. Frames are only
     * accepted on a negotiated live connection; nothing is queued across loss.
     */
    fun sendState(state: TvDeviceState): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        if (state.stateRevision < stateRevision) return SocketSendResult.RejectedInvalid
        val text = try {
            SocketMessages.stateJson(identity.deviceId, instanceId, state)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        val result = sendConnectedFrameLocked(text)
        if (result is SocketSendResult.Sent) stateRevision = maxOf(stateRevision, state.stateRevision)
        result
    }

    /** Sends an update.state envelope around a strict JSON UpdateState object. */
    fun sendUpdateState(updateStateJson: String): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        val text = try {
            SocketMessages.updateStateJson(identity.deviceId, instanceId, updateStateJson)
        } catch (_: Exception) {
            return SocketSendResult.RejectedInvalid
        }
        sendConnectedFrameLocked(text)
    }

    /**
     * Sends the transient visible-app projection for the current live
     * connection. The caller owns monotonic per-connection catalogRevision.
     */
    fun sendAppCatalog(
        catalogRevision: Int,
        visibleApps: List<TvCatalogApp>,
    ): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        val text = try {
            SocketMessages.appCatalogJson(
                deviceId = identity.deviceId,
                instanceId = instanceId,
                catalogRevision = catalogRevision,
                reportedAt = now(),
                visibleApps = visibleApps,
            )
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        sendConnectedFrameLocked(text)
    }

    /** Sends one launcher icon (PNG data URI) for an app already in the live catalog. */
    fun sendAppIcon(packageId: String, icon: String): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        val text = try {
            SocketMessages.appIconJson(identity.deviceId, instanceId, packageId, icon)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        sendConnectedFrameLocked(text)
    }

    /** Acknowledges a command result exactly as the hub expects on command.result. */
    fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        if (!SocketContract.isOpaqueId(terminal.requestId) || terminal.sequence < 1) {
            return SocketSendResult.RejectedInvalid
        }
        val text = try {
            SocketMessages.commandResultJson(identity.deviceId, instanceId, terminal)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        val result = sendConnectedFrameLocked(text)
        if (result is SocketSendResult.Sent && terminal.status == TerminalStatus.APPLIED) {
            if (terminal.sequence > lastAppliedSequence) lastAppliedSequence = terminal.sequence
        }
        result
    }

    fun acknowledgeUpdate(terminal: UpdateTerminal): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        if (!SocketContract.isOpaqueId(terminal.requestId) || terminal.sequence < 1) {
            return SocketSendResult.RejectedInvalid
        }
        val text = try {
            SocketMessages.updateResultJson(identity.deviceId, instanceId, terminal)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        val result = sendConnectedFrameLocked(text)
        if (result is SocketSendResult.Sent && terminal.status == TerminalStatus.APPLIED) {
            if (terminal.sequence > lastAppliedSequence) lastAppliedSequence = terminal.sequence
        }
        result
    }

    /** Sends a typed 2.1 profile.result acknowledgement for the negotiated connection. */
    fun acknowledgeProfile(result: ProfileResult): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        if (!SocketContract.isOpaqueId(result.requestId)) return SocketSendResult.RejectedInvalid
        val text = try {
            SocketMessages.profileResultJson(identity.deviceId, instanceId, result)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        sendConnectedFrameLocked(text)
    }

    fun sendProfileResult(result: ProfileResult): SocketSendResult = acknowledgeProfile(result)

    /** Sends one typed 2.1 screenshot.result rejection/failure/cancelled frame; never image bytes. */
    fun acknowledgeScreenshotResult(result: ScreenshotResultMessage): SocketSendResult = synchronized(lock) {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        if (!SocketContract.isOpaqueId(result.requestId)) return SocketSendResult.RejectedInvalid
        val text = try {
            SocketMessages.screenshotResultJson(identity.deviceId, instanceId, result)
        } catch (_: RuntimeException) {
            return SocketSendResult.RejectedInvalid
        }
        sendConnectedFrameLocked(text)
    }

    fun sendScreenshotResult(result: ScreenshotResultMessage): SocketSendResult =
        acknowledgeScreenshotResult(result)

    fun acknowledge(terminal: CommandTerminal): SocketSendResult = acknowledgeCommand(terminal)

    fun acknowledge(terminal: UpdateTerminal): SocketSendResult = acknowledgeUpdate(terminal)

    // ------------------------------------------------------------------
    // Connection lifecycle
    // ------------------------------------------------------------------

    private fun connectLocked() {
        if (!running || isTerminal) return
        val now = now()
        if (!ensureIdentityValidLocked(now)) return
        cancelAllTimersLocked()
        queue.clear()
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        available = false
        retryDelayMs = null
        nextRetryAt = null
        lastHeartbeatAckAt = null
        state = TvSocketState.CONNECTING
        val myEpoch = ++epoch
        publishStatusLocked()
        val listener = object : SocketConnectionListener {
            override fun onOpen(connection: SocketConnection) =
                synchronized(lock) { handleOpenLocked(myEpoch, connection) }

            override fun onText(connection: SocketConnection, text: String) =
                synchronized(lock) { handleTextLocked(myEpoch, connection, text) }

            override fun onBinary(connection: SocketConnection, size: Int) =
                synchronized(lock) { handleBinaryLocked(myEpoch, connection) }

            override fun onClosing(connection: SocketConnection, code: Int, reason: String) =
                synchronized(lock) { handleClosingLocked(myEpoch, connection, code) }

            override fun onClosed(connection: SocketConnection, code: Int, reason: String) =
                synchronized(lock) { handleClosedLocked(myEpoch, connection, code) }

            override fun onFailure(connection: SocketConnection, failure: SocketTransportFailure) =
                synchronized(lock) { handleFailureLocked(myEpoch, connection, failure) }
        }
        try {
            val returned = connector.connect(endpoint, listener)
            if (epoch == myEpoch && activeConnection == null &&
                (state == TvSocketState.CONNECTING || state == TvSocketState.HELLO_PENDING)
            ) {
                activeConnection = returned
            } else if (epoch != myEpoch) {
                runCatching { returned.cancel() }
            }
        } catch (_: RuntimeException) {
            if (epoch == myEpoch && !isTerminal) {
                handleFailureLocked(myEpoch, null, SocketTransportFailure(SocketTransportFailureKind.OTHER))
            }
        }
    }

    private fun handleOpenLocked(gen: Long, connection: SocketConnection) {
        if (gen != epoch || !running || isTerminal) {
            runCatching { connection.cancel() }
            return
        }
        val current = activeConnection
        if (current != null && current !== connection) {
            runCatching { connection.cancel() }
            return
        }
        activeConnection = connection
        if (!ensureIdentityValidLocked(now())) {
            runCatching { connection.cancel() }
            return
        }
        state = TvSocketState.HELLO_PENDING
        available = false
        nextRetryAt = null
        retryDelayMs = null
        publishStatusLocked()
        val hello = try {
            SocketMessages.helloJson(
                deviceId = identity.deviceId,
                instanceId = instanceId,
                app = config.app,
                capabilities = config.capabilities,
                stateRevision = stateRevision,
                sentAt = now(),
            )
        } catch (_: RuntimeException) {
            failConnectionLocked(
                gen,
                connection,
                SocketError(SocketErrorReason.INVALID_OUTGOING, fatal = true),
                emitUnavailable = false,
                closeCode = 1002,
                closeReason = "invalid_hello",
            )
            return
        }
        if (hello.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            failConnectionLocked(
                gen,
                connection,
                SocketError(SocketErrorReason.INVALID_OUTGOING, fatal = true),
                emitUnavailable = false,
                closeCode = 1009,
                closeReason = "hello_too_large",
            )
            return
        }
        val sent = try {
            connection.send(hello)
        } catch (_: RuntimeException) {
            false
        }
        if (!sent) {
            failConnectionLocked(
                gen,
                connection,
                SocketError(SocketErrorReason.SEND_FAILED),
                emitUnavailable = false,
                closeCode = 1000,
                closeReason = "hello_send_failed",
            )
        }
    }

    private fun handleTextLocked(gen: Long, connection: SocketConnection, text: String) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal) return
        if (state != TvSocketState.HELLO_PENDING && state != TvSocketState.CONNECTED) return
        if (text.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            rejectIncomingLocked(connection, SocketParseFailure.MESSAGE_TOO_LARGE)
            return
        }
        val now = now()
        val message = try {
            SocketWireParser.parseServerMessage(text, now)
        } catch (error: SocketParseException) {
            rejectIncomingLocked(connection, error.failure)
            return
        }
        if (state == TvSocketState.HELLO_PENDING) {
            handleHelloPendingMessageLocked(gen, connection, message, now)
        } else {
            handleConnectedMessageLocked(gen, connection, message, now)
        }
    }

    private fun handleBinaryLocked(gen: Long, connection: SocketConnection) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal) return
        sendClientErrorBestEffort(connection, ClientErrorCode.DECODE_ERROR, fatal = true)
        failConnectionLocked(
            gen,
            connection,
            SocketError(SocketErrorReason.BINARY_FRAME, fatal = true),
            emitUnavailable = null,
            closeCode = 1003,
            closeReason = "binary_frame",
        )
    }

    private fun handleClosingLocked(gen: Long, connection: SocketConnection, code: Int) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal) return
        runCatching { connection.close(1000, "close_ack") }
        handleClosedLocked(gen, connection, code)
    }

    private fun handleClosedLocked(gen: Long, connection: SocketConnection, code: Int) {
        if (gen != epoch || connection !== activeConnection) return
        val now = now()
        when (code) {
            SocketContract.CLOSE_DEVICE_REVOKED -> {
                enterRevokedTerminalLocked(RevokedEvent(RevocationReason.UNKNOWN, now), connection)
            }
            SocketContract.CLOSE_PROTOCOL_VERSION_MISMATCH -> {
                enterProtocolMismatchTerminalLocked(ProtocolMismatchInfo(), connection)
            }
            SocketContract.CLOSE_HEARTBEAT_TIMEOUT -> {
                failConnectionLocked(
                    gen,
                    connection,
                    SocketError(SocketErrorReason.HEARTBEAT_TIMEOUT),
                    emitUnavailable = null,
                    closeCode = null,
                    closeReason = "",
                )
            }
            SocketContract.CLOSE_CERTIFICATE_OR_SESSION_INVALID -> {
                failConnectionLocked(
                    gen,
                    connection,
                    SocketError(SocketErrorReason.SESSION_INVALID, fatal = false),
                    emitUnavailable = null,
                    closeCode = null,
                    closeReason = "",
                )
            }
            else -> {
                failConnectionLocked(
                    gen,
                    connection,
                    SocketError(SocketErrorReason.CONNECTION_CLOSED),
                    emitUnavailable = null,
                    closeCode = null,
                    closeReason = "",
                )
            }
        }
    }

    private fun handleFailureLocked(
        gen: Long,
        connection: SocketConnection?,
        failure: SocketTransportFailure,
    ) {
        if (gen != epoch || !running || isTerminal) {
            if (connection != null) runCatching { connection.cancel() }
            return
        }
        val current = activeConnection
        if (connection != null && current != null && connection !== current) return
        if (current == null && state != TvSocketState.CONNECTING && state != TvSocketState.HELLO_PENDING) {
            return
        }
        failConnectionLocked(
            gen,
            connection,
            transportError(failure),
            emitUnavailable = null,
            closeCode = null,
            closeReason = "",
        )
    }

    private fun failConnectionLocked(
        gen: Long,
        connection: SocketConnection?,
        error: SocketError,
        emitUnavailable: Boolean?,
        closeCode: Int?,
        closeReason: String,
    ) {
        if (gen != epoch) return
        val current = activeConnection
        if (connection != null && current != null && connection !== current) return
        val target = current ?: connection
        val wasAvailableOrConnected =
            available || state == TvSocketState.CONNECTED || state == TvSocketState.HELLO_PENDING
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        available = false
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        if (target != null) {
            if (closeCode != null) closeAndCancel(target, closeCode, closeReason)
            else runCatching { target.cancel() }
        }
        emitErrorLocked(error)
        if (emitUnavailable != false && wasAvailableOrConnected) {
            safeHook { hooks.onUnavailable(lastSeenAt) }
        }
        if (!running || isTerminal) {
            if (!isTerminal) state = TvSocketState.STOPPED
            publishStatusLocked()
            return
        }
        scheduleReconnectLocked()
    }

    private fun scheduleReconnectLocked() {
        if (!running || isTerminal) return
        cancelAllTimersLocked()
        queue.clear()
        reconnectAttempt += 1
        val delay = reconnectPolicy.delayMs(reconnectAttempt, random)
        retryDelayMs = delay
        nextRetryAt = now().plusMillis(delay)
        state = TvSocketState.RECONNECT_WAIT
        available = false
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        publishStatusLocked()
        val scheduledEpoch = epoch
        reconnectTimer = scheduler.schedule(delay) {
            synchronized(lock) { onReconnectTimer(scheduledEpoch) }
        }
    }

    private fun onReconnectTimer(scheduledEpoch: Long) {
        if (!running || isTerminal || scheduledEpoch != epoch || state != TvSocketState.RECONNECT_WAIT) return
        reconnectTimer = null
        connectLocked()
    }

    // ------------------------------------------------------------------
    // Incoming message handling
    // ------------------------------------------------------------------

    private fun handleHelloPendingMessageLocked(
        gen: Long,
        connection: SocketConnection,
        message: SocketServerMessage,
        now: Instant,
    ) {
        when (message) {
            is SocketServerMessage.Ack -> {
                val ack = message.ack
                if (ack.deviceId != identity.deviceId || ack.instanceId != instanceId) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                if (!ensureIdentityValidLocked(now)) return
                connectionId = ack.connectionId
                negotiatedProtocol = ack.negotiatedProtocol
                heartbeatIntervalMs = ack.heartbeatIntervalMs
                heartbeatTimeoutMs = ack.heartbeatTimeoutMs
                acknowledgedStateRevision = 0L
                lastAppliedSequence = 0
                lastSeenAt = now
                lastHeartbeatAckAt = null
                helloAccepted = true
                state = TvSocketState.CONNECTED
                available = true
                reconnectAttempt = 0
                retryDelayMs = null
                nextRetryAt = null
                reconnectTimer?.cancel()
                reconnectTimer = null
                scheduleHeartbeatLocked(gen, connection)
                scheduleTimeoutLocked(gen, connection)
                scheduleExpiryLocked(gen, connection, now)
                publishStatusLocked()
                safeHook { hooks.onHelloAck(ack) }
            }
            is SocketServerMessage.Reject -> {
                enterProtocolMismatchTerminalLocked(message.info, connection)
            }
            is SocketServerMessage.VideoTransfer -> {
                rejectIncomingLocked(connection, SocketParseFailure.INVALID_FIELD)
            }
            is SocketServerMessage.ServerError -> {
                handleServerErrorLocked(gen, connection, message.error)
            }
            else -> rejectIncomingLocked(connection, SocketParseFailure.INVALID_FIELD)
        }
    }

    private fun handleConnectedMessageLocked(
        gen: Long,
        connection: SocketConnection,
        message: SocketServerMessage,
        now: Instant,
    ) {
        when (message) {
            is SocketServerMessage.Ack -> rejectIncomingLocked(connection, SocketParseFailure.INVALID_FIELD)
            is SocketServerMessage.Reject -> enterProtocolMismatchTerminalLocked(message.info, connection)
            is SocketServerMessage.Heartbeat -> {
                val ack = message.ack
                if (ack.deviceId != identity.deviceId) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                lastHeartbeatAckAt = now
                acknowledgedStateRevision = ack.acknowledgedStateRevision
                publishStatusLocked()
                safeHook { hooks.onHeartbeatAck(ack) }
            }
            is SocketServerMessage.Command -> {
                if (!matchesConnectionAndInstance(message.command.connectionId, message.command.targetInstanceId)) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onCommand(message.command) }
            }
            is SocketServerMessage.Cancel -> {
                if (message.cancel.connectionId != connectionId) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onCommandCancel(message.cancel) }
            }
            is SocketServerMessage.UpdateCommand -> {
                if (!matchesConnectionAndInstance(message.command.connectionId, message.command.targetInstanceId)) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onUpdateCommand(message.command) }
            }
            is SocketServerMessage.ProfileCommit -> {
                if (!matchesConnectionAndInstance(message.commit.connectionId, message.commit.targetInstanceId)) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onProfileCommit(message.commit) }
            }
            is SocketServerMessage.ScreenshotRequestMessage -> {
                if (!matchesConnectionAndInstance(
                        message.request.connectionId,
                        message.request.targetInstanceId,
                    )
                ) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onScreenshotRequest(message.request) }
            }
            is SocketServerMessage.Transfer -> {
                val event = message.event
                val eventConnection = when (event) {
                    is TransferServerEvent.Ready -> event.connectionId
                    is TransferServerEvent.ApprovalRequired -> event.connectionId
                }
                val eventInstance = when (event) {
                    is TransferServerEvent.Ready -> event.targetInstanceId
                    is TransferServerEvent.ApprovalRequired -> event.targetInstanceId
                }
                if (!matchesConnectionAndInstance(eventConnection, eventInstance)) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onTransferEvent(event) }
            }
            is SocketServerMessage.VideoTransfer -> {
                val event = message.event
                val eventConnection = when (event) {
                    is io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent.Ready ->
                        event.connectionId
                    is io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent.ApprovalRequired ->
                        event.connectionId
                }
                val eventInstance = when (event) {
                    is io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent.Ready ->
                        event.targetInstanceId
                    is io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent.ApprovalRequired ->
                        event.targetInstanceId
                }
                if (!matchesConnectionAndInstance(eventConnection, eventInstance)) {
                    rejectStaleSessionLocked(connection)
                    return
                }
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onVideoTransferEvent(event) }
            }
            is SocketServerMessage.PairingPending -> {
                touchActivityLocked(gen, connection, now)
                safeHook { hooks.onPairingPending(message.pending) }
            }
            is SocketServerMessage.Revoked -> {
                enterRevokedTerminalLocked(message.event, connection)
            }
            is SocketServerMessage.ServerError -> {
                touchActivityLocked(gen, connection, now)
                handleServerErrorLocked(gen, connection, message.error)
            }
        }
    }

    private fun handleServerErrorLocked(
        gen: Long,
        connection: SocketConnection,
        error: SocketServerError,
    ) {
        safeHook { hooks.onServerError(error) }
        val reason = when (error.code) {
            ServerErrorMessageCode.RATE_LIMITED -> SocketErrorReason.RATE_LIMITED
            ServerErrorMessageCode.STALE_INSTANCE -> SocketErrorReason.STALE_SESSION
            else -> SocketErrorReason.SERVER_ERROR
        }
        val socketError = SocketError(
            reason = reason,
            fatal = error.fatal,
            supportCode = error.supportCode,
            retryAfterMs = error.retryAfterMs,
        )
        if (error.fatal) {
            failConnectionLocked(
                gen,
                connection,
                socketError,
                emitUnavailable = null,
                closeCode = 1000,
                closeReason = "server_fatal_error",
            )
        } else {
            emitErrorLocked(socketError)
        }
    }

    private fun matchesConnectionAndInstance(connection: String, instance: String): Boolean =
        connectionId != null && connection == connectionId && instance == instanceId

    private fun rejectStaleSessionLocked(connection: SocketConnection) {
        sendClientErrorBestEffort(connection, ClientErrorCode.STALE_INSTANCE, fatal = true)
        failConnectionLocked(
            epoch,
            connection,
            SocketError(SocketErrorReason.STALE_SESSION, fatal = true),
            emitUnavailable = null,
            closeCode = 1002,
            closeReason = "stale_session",
        )
    }

    private fun rejectIncomingLocked(connection: SocketConnection, failure: SocketParseFailure) {
        val clientCode = when (failure) {
            SocketParseFailure.INVALID_JSON -> ClientErrorCode.DECODE_ERROR
            SocketParseFailure.UNSUPPORTED_MESSAGE -> ClientErrorCode.UNKNOWN_TYPE
            SocketParseFailure.MESSAGE_TOO_LARGE -> ClientErrorCode.DECODE_ERROR
            else -> ClientErrorCode.INVALID_MESSAGE
        }
        val reason = when (failure) {
            SocketParseFailure.MESSAGE_TOO_LARGE -> SocketErrorReason.MESSAGE_TOO_LARGE
            SocketParseFailure.UNSUPPORTED_MESSAGE -> SocketErrorReason.UNSUPPORTED_MESSAGE
            SocketParseFailure.UNSUPPORTED_PROTOCOL -> SocketErrorReason.UNSUPPORTED_PROTOCOL
            else -> SocketErrorReason.INVALID_MESSAGE
        }
        sendClientErrorBestEffort(connection, clientCode, fatal = true)
        failConnectionLocked(
            epoch,
            connection,
            SocketError(reason, fatal = true),
            emitUnavailable = null,
            closeCode = if (failure == SocketParseFailure.MESSAGE_TOO_LARGE) 1009 else 1002,
            closeReason = "invalid_message",
        )
    }

    private fun transportError(failure: SocketTransportFailure): SocketError = when (failure.kind) {
        SocketTransportFailureKind.TLS_VERIFICATION_FAILED ->
            SocketError(SocketErrorReason.TLS_VERIFICATION_FAILED, fatal = true)
        SocketTransportFailureKind.NETWORK_UNAVAILABLE ->
            SocketError(SocketErrorReason.NETWORK_UNAVAILABLE)
        SocketTransportFailureKind.HTTP_UPGRADE_REJECTED ->
            SocketError(SocketErrorReason.HTTP_UPGRADE_REJECTED, httpStatus = failure.httpStatus)
        SocketTransportFailureKind.ENDPOINT_REJECTED ->
            SocketError(SocketErrorReason.ENDPOINT_REJECTED, fatal = true)
        SocketTransportFailureKind.CLIENT_ERROR,
        SocketTransportFailureKind.OTHER,
        -> SocketError(SocketErrorReason.CONNECTION_CLOSED)
    }

    private fun sendClientErrorBestEffort(
        connection: SocketConnection,
        code: ClientErrorCode,
        fatal: Boolean,
    ) {
        val frame = try {
            SocketMessages.clientErrorJson(identity.deviceId, instanceId, code, fatal)
        } catch (_: RuntimeException) {
            return
        }
        if (frame.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) return
        runCatching { connection.send(frame) }
    }

    // ------------------------------------------------------------------
    // Timers, heartbeat, certificate expiry
    // ------------------------------------------------------------------

    private fun touchActivityLocked(gen: Long, connection: SocketConnection, now: Instant) {
        lastSeenAt = now
        if (state == TvSocketState.CONNECTED && gen == epoch && connection === activeConnection) {
            scheduleTimeoutLocked(gen, connection)
        }
    }

    private fun scheduleHeartbeatLocked(gen: Long, connection: SocketConnection) {
        heartbeatTimer?.cancel()
        heartbeatTimer = scheduler.schedule(heartbeatIntervalMs) {
            synchronized(lock) { onHeartbeatTimer(gen, connection) }
        }
    }

    private fun onHeartbeatTimer(gen: Long, connection: SocketConnection) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal ||
            state != TvSocketState.CONNECTED
        ) {
            return
        }
        heartbeatTimer = null
        val now = now()
        if (!ensureIdentityValidLocked(now)) return
        val last = lastSeenAt
        if (last != null) {
            val elapsed = Duration.between(last, now).toMillis().coerceAtLeast(0L)
            if (elapsed >= heartbeatTimeoutMs) {
                failConnectionLocked(
                    gen,
                    connection,
                    SocketError(SocketErrorReason.HEARTBEAT_TIMEOUT),
                    emitUnavailable = true,
                    closeCode = SocketContract.CLOSE_HEARTBEAT_TIMEOUT,
                    closeReason = "heartbeat_timeout",
                )
                return
            }
        }
        val frame = SocketMessages.heartbeatJson(
            deviceId = identity.deviceId,
            instanceId = instanceId,
            sentAt = now,
            stateRevision = stateRevision,
            lastAppliedSequence = lastAppliedSequence,
        )
        val result = sendConnectedFrameLocked(frame)
        if (result !is SocketSendResult.Sent) {
            if (result is SocketSendResult.QueueFull || result is SocketSendResult.RejectedInvalid) {
                failConnectionLocked(
                    gen,
                    connection,
                    SocketError(
                        if (result is SocketSendResult.QueueFull) SocketErrorReason.QUEUE_FULL
                        else SocketErrorReason.INVALID_OUTGOING,
                    ),
                    emitUnavailable = true,
                    closeCode = 1000,
                    closeReason = "heartbeat_failed",
                )
            }
            return
        }
        // Re-check: sendConnectedFrameLocked may have dispatched a reentrant close.
        if (gen == epoch && connection === activeConnection && state == TvSocketState.CONNECTED) {
            scheduleHeartbeatLocked(gen, connection)
        }
    }

    private fun scheduleTimeoutLocked(gen: Long, connection: SocketConnection) {
        timeoutTimer?.cancel()
        timeoutTimer = scheduler.schedule(heartbeatTimeoutMs) {
            synchronized(lock) { onTimeoutTimer(gen, connection) }
        }
    }

    private fun onTimeoutTimer(gen: Long, connection: SocketConnection) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal ||
            state != TvSocketState.CONNECTED
        ) {
            return
        }
        timeoutTimer = null
        if (!ensureIdentityValidLocked(now())) return
        val now = now()
        val last = lastSeenAt
        val elapsed = if (last == null) heartbeatTimeoutMs else {
            Duration.between(last, now).toMillis().coerceAtLeast(0L)
        }
        if (elapsed < heartbeatTimeoutMs) {
            val remaining = (heartbeatTimeoutMs - elapsed).coerceAtLeast(1L)
            timeoutTimer = scheduler.schedule(remaining) {
                synchronized(lock) { onTimeoutTimer(gen, connection) }
            }
            return
        }
        failConnectionLocked(
            gen,
            connection,
            SocketError(SocketErrorReason.HEARTBEAT_TIMEOUT),
            emitUnavailable = true,
            closeCode = SocketContract.CLOSE_HEARTBEAT_TIMEOUT,
            closeReason = "heartbeat_timeout",
        )
    }

    private fun scheduleExpiryLocked(gen: Long, connection: SocketConnection, now: Instant) {
        expiryTimer?.cancel()
        val delay = Duration.between(now, identity.notAfter).toMillis().coerceAtLeast(0L)
        expiryTimer = scheduler.schedule(delay) {
            synchronized(lock) { onExpiryTimer(gen, connection) }
        }
    }

    private fun onExpiryTimer(gen: Long, connection: SocketConnection) {
        if (gen != epoch || connection !== activeConnection || !running || isTerminal) return
        expiryTimer = null
        val now = now()
        if (!now.isBefore(identity.notAfter)) {
            enterCertificateTerminalLocked(now)
        } else if (state == TvSocketState.CONNECTED) {
            scheduleExpiryLocked(gen, connection, now)
        }
    }

    private fun ensureIdentityValidLocked(now: Instant): Boolean {
        if (now.isBefore(identity.notBefore) || !now.isBefore(identity.notAfter)) {
            enterCertificateTerminalLocked(now)
            return false
        }
        return true
    }

    private fun enterCertificateTerminalLocked(now: Instant) {
        if (isTerminal) return
        val expired = !now.isBefore(identity.notAfter)
        isTerminal = true
        running = false
        available = false
        state = if (expired) TvSocketState.CERTIFICATE_EXPIRED else TvSocketState.CERTIFICATE_NOT_YET_VALID
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        val connection = activeConnection
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        retryDelayMs = null
        nextRetryAt = null
        if (connection != null) closeAndCancel(connection, 1000, "certificate_invalid")
        publishStatusLocked()
        emitErrorLocked(
            SocketError(
                if (expired) SocketErrorReason.CERTIFICATE_EXPIRED
                else SocketErrorReason.CERTIFICATE_NOT_YET_VALID,
                fatal = true,
            )
        )
    }

    // ------------------------------------------------------------------
    // Terminal revocation / protocol mismatch
    // ------------------------------------------------------------------

    private fun enterRevokedTerminalLocked(event: RevokedEvent, connection: SocketConnection?) {
        if (isTerminal) return
        isTerminal = true
        running = false
        available = false
        state = TvSocketState.REVOKED
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        val target = activeConnection ?: connection
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        retryDelayMs = null
        nextRetryAt = null
        if (target != null) closeAndCancel(target, 1000, "revoked")
        publishStatusLocked()
        safeHook { hooks.onRevoked(event) }
    }

    private fun enterProtocolMismatchTerminalLocked(
        info: ProtocolMismatchInfo,
        connection: SocketConnection?,
    ) {
        if (isTerminal) return
        isTerminal = true
        running = false
        available = false
        state = TvSocketState.PROTOCOL_MISMATCH
        epoch++
        cancelAllTimersLocked()
        queue.clear()
        val target = activeConnection ?: connection
        activeConnection = null
        connectionId = null
        helloAccepted = false
        negotiatedProtocol = null
        retryDelayMs = null
        nextRetryAt = null
        if (target != null) closeAndCancel(target, 1000, "protocol_mismatch")
        publishStatusLocked()
        safeHook { hooks.onProtocolMismatch(info) }
    }

    // ------------------------------------------------------------------
    // Outbound helpers
    // ------------------------------------------------------------------

    private fun negotiatedLocked(): Boolean =
        state == TvSocketState.CONNECTED && helloAccepted && activeConnection != null

    private fun sendConnectedFrameLocked(text: String): SocketSendResult {
        if (!negotiatedLocked()) return SocketSendResult.NotConnected
        val connection = activeConnection ?: return SocketSendResult.NotConnected
        if (!ensureIdentityValidLocked(now())) {
            return SocketSendResult.TransportFailed(
                if (state == TvSocketState.CERTIFICATE_EXPIRED) SocketErrorReason.CERTIFICATE_EXPIRED
                else SocketErrorReason.CERTIFICATE_NOT_YET_VALID,
            )
        }
        if (text.toByteArray(Charsets.UTF_8).size > SocketContract.MAX_TEXT_FRAME_BYTES) {
            emitErrorLocked(SocketError(SocketErrorReason.INVALID_OUTGOING))
            return SocketSendResult.RejectedInvalid
        }
        if (!queue.offer(text)) {
            emitErrorLocked(SocketError(SocketErrorReason.QUEUE_FULL))
            return SocketSendResult.QueueFull
        }
        return drainQueueLocked(connection)
    }

    private fun drainQueueLocked(connection: SocketConnection): SocketSendResult {
        if (draining) return SocketSendResult.Sent
        draining = true
        try {
            while (true) {
                val next = queue.poll() ?: break
                if (state != TvSocketState.CONNECTED || connection !== activeConnection) {
                    queue.clear()
                    return SocketSendResult.TransportFailed(SocketErrorReason.CONNECTION_CLOSED)
                }
                val sent = try {
                    connection.send(next)
                } catch (_: RuntimeException) {
                    false
                }
                if (!sent) {
                    queue.clear()
                    failConnectionLocked(
                        epoch,
                        connection,
                        SocketError(SocketErrorReason.SEND_FAILED),
                        emitUnavailable = true,
                        closeCode = null,
                        closeReason = "",
                    )
                    return SocketSendResult.TransportFailed(SocketErrorReason.SEND_FAILED)
                }
            }
            return SocketSendResult.Sent
        } finally {
            draining = false
        }
    }

    // ------------------------------------------------------------------
    // Status/errors/timer helpers
    // ------------------------------------------------------------------

    private fun statusLocked(): TvSocketStatus = TvSocketStatus(
        state = state,
        available = available,
        connectionId = connectionId,
        negotiatedProtocol = negotiatedProtocol,
        heartbeatIntervalMs = heartbeatIntervalMs,
        heartbeatTimeoutMs = heartbeatTimeoutMs,
        reconnectAttempt = reconnectAttempt,
        retryDelayMs = retryDelayMs,
        nextRetryAt = nextRetryAt,
        lastSeen = lastSeenAt,
        lastHeartbeatAckAt = lastHeartbeatAckAt,
        terminal = isTerminal,
    )

    private fun publishStatusLocked() {
        val snapshot = statusLocked()
        safeHook { hooks.onStatus(snapshot) }
    }

    private fun emitErrorLocked(error: SocketError) {
        safeHook { hooks.onError(error) }
    }

    private fun cancelAllTimersLocked() {
        heartbeatTimer?.cancel()
        heartbeatTimer = null
        timeoutTimer?.cancel()
        timeoutTimer = null
        expiryTimer?.cancel()
        expiryTimer = null
        reconnectTimer?.cancel()
        reconnectTimer = null
    }

    private fun closeAndCancel(connection: SocketConnection, code: Int, reason: String) {
        runCatching { connection.close(code, reason) }
        runCatching { connection.cancel() }
    }

    private fun now(): Instant = Instant.now(clock)

    private inline fun safeHook(block: () -> Unit) {
        try {
            block()
        } catch (_: RuntimeException) {
            // Host hook failures must not corrupt socket state or timers.
        }
    }

    companion object {
        fun generateInstanceId(random: Random = SecureRandom()): String {
            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            return "instance_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        }
    }
}
