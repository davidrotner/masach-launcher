package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import java.time.Duration
import java.time.Instant
import java.util.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TvSocketClientTest {
    private fun connected(
        clock: SocketTestClock = SocketTestClock(),
        scheduler: ManualSocketScheduler = ManualSocketScheduler(clock),
        identity: io.github.davidrotner.masach.remote.pairing.TvClientIdentity = testIdentity(),
        config: TvSocketConfig = defaultTestConfig(),
        random: Random = Random(1234L),
    ): Triple<TvSocketClient, Pair<FakeSocketConnector, RecordingSocketHooks>, Pair<SocketTestClock, ManualSocketScheduler>> {
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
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
        assertTrue(client.start())
        connector.open()
        connector.text(helloAckFixture())
        return Triple(client, connector to hooks, clock to scheduler)
    }

    @Test
    fun helloNegotiationUsesExactEndpointAndPublishesConnectedStatus() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
        val client = TvSocketClient(
            identity = testIdentity(),
            config = defaultTestConfig(),
            hooks = hooks,
            connector = connector,
            clock = clock,
            scheduler = scheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(client.start())
        assertEquals(1, connector.sessions.size)
        assertEquals("wss://hub.example.com/v1/tv", connector.session().endpoint.url)
        assertEquals("wss://hub.example.com/v1/tv", client.endpoint.url)
        assertEquals(TvSocketState.CONNECTING, client.status.state)
        connector.open()
        assertEquals(TvSocketState.HELLO_PENDING, client.status.state)
        val hello = connector.session().connection.lastJson()
        assertEquals("hello", jsonString(hello, "type"))
        assertEquals("1.0", jsonString(hello, "protocolVersion"))
        assertEquals(SOCKET_DEVICE_ID, jsonString(hello, "deviceId"))
        assertEquals(SOCKET_INSTANCE_ID, jsonString(hello, "instanceId"))
        assertEquals(17, jsonInt(hello, "stateRevision"))
        assertEquals(SOCKET_T0.toString(), jsonString(hello, "sentAt"))
        assertEquals(
            socketFixtureJson("valid/ws-client-hello.json"),
            PairingJson.parse(connector.session().connection.sent.first()),
        )

        connector.text(helloAckFixture())
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertTrue(client.status.available)
        assertEquals(SOCKET_CONNECTION_ID, client.status.connectionId)
        assertEquals("1.0", client.status.negotiatedProtocol)
        assertEquals(15_000L, client.status.heartbeatIntervalMs)
        assertEquals(45_000L, client.status.heartbeatTimeoutMs)
        assertFalse(client.status.terminal)
        assertEquals(1, hooks.helloAcks.size)
        assertEquals(SOCKET_CONNECTION_ID, hooks.helloAcks.single().connectionId)
        assertTrue(scheduler.pendingCount >= 2)

        connector.text(socketFixture("valid/ws-server-heartbeat-ack.json"))
        assertEquals(1, hooks.heartbeatAcks.size)
        assertEquals(17L, hooks.heartbeatAcks.single().acknowledgedStateRevision)
        assertEquals(SOCKET_T0, client.status.lastHeartbeatAckAt)
        assertEquals(SOCKET_T0, client.status.lastSeen)
    }

    @Test
    fun sendAppCatalogUsesNegotiatedConnectionAndRefusesWhenDisconnected() {
        val (client, pair, _) = connected()
        val connector = pair.first
        val apps = listOf(
            TvCatalogApp("com.example.synthetic.player", "נגן"),
            TvCatalogApp("com.example.synthetic.settings", "הגדרות"),
        )
        assertEquals(SocketSendResult.Sent, client.sendAppCatalog(3, apps))
        val sent = connector.session().connection.lastJson()
        assertEquals("app.catalog", jsonString(sent, "type"))
        assertEquals(SOCKET_DEVICE_ID, jsonString(sent, "deviceId"))
        assertEquals(SOCKET_INSTANCE_ID, jsonString(sent, "instanceId"))
        assertEquals(3, jsonInt(sent, "catalogRevision"))
        assertEquals(SOCKET_T0.toString(), jsonString(sent, "reportedAt"))
        assertTrue(client.sendAppCatalog(4, emptyList()) is SocketSendResult.Sent)
        client.stop()
        assertEquals(SocketSendResult.NotConnected, client.sendAppCatalog(5, apps))
    }

    @Test
    fun helloRejectAndClose4400DisableCommunicationTerminally() {
        val (client, pair, pair2) = connected()
        val connector = pair.first
        val hooks = pair.second
        val clockAndScheduler = pair2.second
        // Rejected hello is tested on a fresh connection so the first stays valid.
        client.stop()

        val rejectHooks = RecordingSocketHooks()
        val rejectConnector = FakeSocketConnector()
        val rejectClock = SocketTestClock()
        val rejectScheduler = ManualSocketScheduler(rejectClock)
        val rejected = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            rejectHooks,
            rejectConnector,
            rejectClock,
            rejectScheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(rejected.start())
        rejectConnector.open()
        rejectConnector.text(socketFixture("valid/ws-server-hello-reject.json"))
        assertEquals(TvSocketState.PROTOCOL_MISMATCH, rejected.status.state)
        assertTrue(rejected.status.terminal)
        assertFalse(rejected.status.available)
        assertEquals(1, rejectHooks.mismatches.size)
        assertEquals("SUP-VER001", rejectHooks.mismatches.single().supportCode)
        assertTrue(rejectHooks.mismatches.single().hebrewMessage.contains("גרסת הפרוטוקול"))
        val sessionsAfterReject = rejectConnector.sessions.size
        rejectScheduler.advanceBySeconds(120)
        assertEquals(sessionsAfterReject, rejectConnector.sessions.size)
        assertFalse(rejected.start())
        assertTrue(rejectConnector.session().connection.closed.isNotEmpty())

        val closeHooks = RecordingSocketHooks()
        val closeConnector = FakeSocketConnector()
        val closeClient = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            closeHooks,
            closeConnector,
            SocketTestClock(),
            ManualSocketScheduler(SocketTestClock()),
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(closeClient.start())
        closeConnector.open()
        closeConnector.closed(4400)
        assertEquals(TvSocketState.PROTOCOL_MISMATCH, closeClient.status.state)
        assertTrue(closeClient.status.terminal)
        assertEquals(1, closeHooks.mismatches.size)
        assertFalse(closeClient.start())
        assertEquals(1, closeConnector.sessions.size)
        // Unused values from the first helper keep the test deterministic.
        assertNotNull(clockAndScheduler)
        assertNotNull(connector)
        assertNotNull(hooks)
    }

    @Test
    fun heartbeatRunsEvery15SecondsAndTimeoutMarksUnavailableAfter45Seconds() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second
        val connection = connector.session().connection
        val helloCount = connection.sent.size
        assertEquals(1, helloCount)

        scheduler.advanceBySeconds(15)
        assertEquals(2, connection.sent.size)
        val hb1 = connection.lastJson()
        assertEquals("heartbeat", jsonString(hb1, "type"))
        assertEquals(SOCKET_DEVICE_ID, jsonString(hb1, "deviceId"))
        assertEquals(SOCKET_INSTANCE_ID, jsonString(hb1, "instanceId"))
        assertEquals(17, jsonInt(hb1, "stateRevision"))
        assertEquals(0, jsonInt(hb1, "lastAppliedSequence"))
        assertEquals(SOCKET_T0.plusSeconds(15).toString(), jsonString(hb1, "sentAt"))

        scheduler.advanceBySeconds(15)
        assertEquals(3, connection.sent.size)
        scheduler.advanceBySeconds(15)
        // At 45s without a server answer the connection is unavailable.
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        assertFalse(client.status.available)
        assertNull(client.status.connectionId)
        assertEquals(SOCKET_T0, client.status.lastSeen)
        assertEquals(1, hooks.unavailable.size)
        assertEquals(SOCKET_T0, hooks.unavailable.single())
        assertEquals(SocketErrorReason.HEARTBEAT_TIMEOUT, hooks.errors.last().reason)
        assertTrue(connection.closed.any { it.first == 4408 })
        assertTrue(connection.cancelCount > 0)
        assertEquals(1, client.status.reconnectAttempt)
        assertTrue(client.status.retryDelayMs in 800L..1_200L)
        assertNotNull(client.status.nextRetryAt)
        assertTrue(scheduler.pendingCount >= 1)

        val retryDelay = client.status.retryDelayMs!!
        scheduler.advanceBy(retryDelay)
        assertEquals(2, connector.sessions.size)
        connector.open(1)
        connector.text(helloAckFixture(), 1)
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertTrue(client.status.available)
        assertEquals(0, client.status.reconnectAttempt)
        assertNull(client.status.retryDelayMs)
    }

    @Test
    fun serverActivityResetsHeartbeatTimeoutWindow() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val connection = connector.session().connection
        scheduler.advanceBySeconds(30)
        connector.text(socketFixture("valid/ws-server-heartbeat-ack.json"))
        val ackAt = SOCKET_T0.plusSeconds(30)
        assertEquals(ackAt, client.status.lastSeen)
        assertEquals(TvSocketState.CONNECTED, client.status.state)

        scheduler.advanceBySeconds(15) // 45s since connect, 15s since ack
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertTrue(client.status.available)
        assertTrue(connection.sent.any {
            val root = PairingJson.objectValue(it)
            (root["type"] as? JsonValue.Str)?.value == "heartbeat" &&
                (root["sentAt"] as? JsonValue.Str)?.value == SOCKET_T0.plusSeconds(45).toString()
        })

        scheduler.advanceBySeconds(30) // exactly 45s after the last ack
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        assertFalse(client.status.available)
        assertEquals(ackAt, client.status.lastSeen)
    }

    @Test
    fun reconnectBackoffUsesJitterCapsAt60SecondsAndResetsAfterHelloAck() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
        val client = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            hooks,
            connector,
            clock,
            scheduler,
            ReconnectPolicy(),
            Random(77L),
            SOCKET_INSTANCE_ID,
        )
        assertTrue(client.start())
        val delays = ArrayList<Long>()
        for (attempt in 1..10) {
            connector.failure(SocketTransportFailure(SocketTransportFailureKind.NETWORK_UNAVAILABLE))
            assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
            assertEquals(attempt, client.status.reconnectAttempt)
            assertFalse(client.status.available)
            val delay = client.status.retryDelayMs!!
            assertTrue(delay in 0L..60_000L)
            delays.add(delay)
            val expectedNext = clock.now.plusMillis(delay)
            assertEquals(expectedNext, client.status.nextRetryAt)
            val sessionsBefore = connector.sessions.size
            scheduler.advanceBy(delay)
            assertEquals(sessionsBefore + 1, connector.sessions.size)
            assertEquals(TvSocketState.CONNECTING, client.status.state)
        }
        assertEquals(10, delays.size)
        assertTrue(delays.drop(6).all { it <= 60_000L })
        assertTrue(delays.last() in 48_000L..60_000L)
        assertTrue(hooks.errors.all { it.reason == SocketErrorReason.NETWORK_UNAVAILABLE })
        assertTrue(hooks.errors.all { !it.toString().contains("https://") })

        // The last reconnecting session succeeds and resets the backoff.
        connector.open()
        connector.text(helloAckFixture())
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertEquals(0, client.status.reconnectAttempt)
        connector.closed(1000)
        assertEquals(1, client.status.reconnectAttempt)
        assertTrue(client.status.retryDelayMs!! in 800L..1_200L)
    }

    @Test
    fun typedHooksDeliverCommandsCancelUpdateAndPairingPending() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second

        connector.text(socketFixture("valid/ws-server-command-nav.json"))
        assertEquals(1, hooks.commands.size)
        assertEquals(CommandAction.NAV_LEFT, hooks.commands.single().action)
        assertEquals(SOCKET_CONNECTION_ID, hooks.commands.single().connectionId)

        connector.text(socketFixture("valid/ws-server-command-openapp.json"))
        assertEquals(CommandAction.OPEN_APP, hooks.commands.last().action)

        connector.text(socketFixture("valid/ws-server-command-cancel.json"))
        assertEquals(1, hooks.cancels.size)
        assertEquals("req_synthetic_cmd_0003", hooks.cancels.single().requestId)

        connector.text(socketFixture("valid/ws-server-update-command-setmode.json"))
        assertEquals(1, hooks.updateCommands.size)
        assertEquals(UpdateAction.SET_MODE, hooks.updateCommands.single().action)

        connector.text(socketFixture("valid/ws-server-pairing-pending.json"))
        assertEquals(1, hooks.pairingPending.size)
        assertEquals("pairing_synthetic_0001", hooks.pairingPending.single().pairingSessionId)
        assertEquals(SOCKET_T0, hooks.pairingPending.single().receivedAt)
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertEquals(SOCKET_T0, client.status.lastSeen)

        // A command addressed to another connection/instance is rejected without dispatch.
        val stale = serverCommandFixture(
            "valid/ws-server-command-nav.json",
            connectionIdOverride = "conn_other_0001",
        )
        connector.text(stale)
        assertEquals(2, hooks.commands.size)
        assertEquals(SocketErrorReason.STALE_SESSION, hooks.errors.last().reason)
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        val clientError = connector.session().connection.lastJson()
        assertEquals("error", jsonString(clientError, "type"))
        assertEquals("stale_instance", jsonString(clientError, "code"))
        assertTrue(jsonBool(clientError, "fatal"))
    }

    @Test
    fun acknowledgmentsStateAndUpdateStateMatchHubContract() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val connection = connector.session().connection

        assertEquals(SocketSendResult.Sent, client.acknowledgeCommand(commandTerminalApplied()))
        assertEquals(
            socketFixtureJson("valid/ws-client-command-result-applied.json"),
            PairingJson.parse(connection.sent.last()),
        )
        assertEquals(4, client.currentLastAppliedSequence)

        assertEquals(SocketSendResult.Sent, client.acknowledgeCommand(commandTerminalRejected()))
        assertEquals(
            socketFixtureJson("valid/ws-client-command-result-rejected.json"),
            PairingJson.parse(connection.sent.last()),
        )
        assertEquals(4, client.currentLastAppliedSequence)

        val duplicateOld = commandTerminalApplied(sequence = 3, duplicate = true)
        assertEquals(SocketSendResult.Sent, client.acknowledgeCommand(duplicateOld))
        assertEquals(4, client.currentLastAppliedSequence)

        val updateApplied = updateTerminalApplied()
        assertEquals(SocketSendResult.Sent, client.acknowledgeUpdate(updateApplied))
        assertEquals(
            socketFixtureJson("valid/ws-client-update-result-applied.json"),
            PairingJson.parse(connection.sent.last()),
        )
        assertEquals(7, client.currentLastAppliedSequence)

        val updateRejected = updateTerminalRejected()
        assertEquals(SocketSendResult.Sent, client.acknowledgeUpdate(updateRejected))
        assertEquals(
            socketFixtureJson("valid/ws-client-update-result-rejected.json"),
            PairingJson.parse(connection.sent.last()),
        )
        assertEquals(7, client.currentLastAppliedSequence)

        scheduler.advanceBySeconds(15)
        val heartbeat = connection.lastJson()
        assertEquals("heartbeat", jsonString(heartbeat, "type"))
        assertEquals(7, jsonInt(heartbeat, "lastAppliedSequence"))

        val state = TvDeviceState(
            stateRevision = 18,
            reportedAt = SOCKET_T0.plusSeconds(15),
            foreground = ForegroundState.HOME,
            remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
            playback = TvPlaybackState(PlaybackStatus.IDLE, null, null, null, null, SOCKET_T0),
            localApproval = LocalApprovalState.inactive(),
            profileRevision = 18,
            capabilities = TvDeviceCapabilities(),
        )
        assertEquals(SocketSendResult.Sent, client.sendState(state))
        assertEquals(18, client.currentStateRevision)
        val sentState = connection.lastJson()
        assertEquals("state", jsonString(sentState, "type"))
        assertEquals(18, jsonInt((sentState["state"] as JsonValue.Obj).values, "stateRevision"))
        assertEquals(SocketSendResult.RejectedInvalid, client.sendState(state.copy(stateRevision = 17)))

        val updateStateFixture = socketFixtureJson("valid/ws-client-update-state.json") as JsonValue.Obj
        val updateStateText = PairingJson.stringify(updateStateFixture.values["updateState"] as JsonValue.Obj)
        assertEquals(SocketSendResult.Sent, client.sendUpdateState(updateStateText))
        assertEquals(
            socketFixtureJson("valid/ws-client-update-state.json"),
            PairingJson.parse(connection.sent.last()),
        )
        assertEquals(SocketSendResult.RejectedInvalid, client.sendUpdateState("{not json"))

        // Monotonic state revision can be set before the next hello.
        assertTrue(client.setStateRevision(20))
        assertFalse(client.setStateRevision(19))
        assertFalse(client.setStateRevision(-1))
    }

    @Test
    fun sendAndAcknowledgeRequireNegotiatedConnection() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
        val client = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            hooks,
            connector,
            clock,
            scheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        val state = TvDeviceState(
            18,
            SOCKET_T0,
            ForegroundState.HOME,
            TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
            TvPlaybackState(PlaybackStatus.IDLE, null, null, null, null, SOCKET_T0),
            LocalApprovalState.inactive(),
            18,
        )
        assertEquals(SocketSendResult.NotConnected, client.sendState(state))
        assertEquals(SocketSendResult.NotConnected, client.acknowledgeCommand(commandTerminalApplied()))
        assertEquals(SocketSendResult.NotConnected, client.acknowledgeUpdate(updateTerminalApplied()))
        assertEquals(0, connector.sessions.size)

        assertTrue(client.start())
        connector.open()
        assertEquals(SocketSendResult.NotConnected, client.sendState(state))
        connector.text(helloAckFixture())
        assertEquals(SocketSendResult.Sent, client.sendState(state))
    }

    @Test
    fun revokedAndCertificateExpiryAreTerminalAndDoNotReconnect() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second
        connector.text(socketFixture("valid/ws-server-revoked.json"))
        assertEquals(TvSocketState.REVOKED, client.status.state)
        assertTrue(client.status.terminal)
        assertFalse(client.status.available)
        assertEquals(1, hooks.revoked.size)
        assertEquals(RevocationReason.OWNER_REVOKED, hooks.revoked.single().reason)
        assertEquals(Instant.parse("2026-12-16T10:00:02Z"), hooks.revoked.single().revokedAt)
        assertTrue(connector.session().connection.closed.isNotEmpty())
        val sessionsAfter = connector.sessions.size
        scheduler.advanceBySeconds(120)
        assertEquals(sessionsAfter, connector.sessions.size)
        assertFalse(client.start())

        val closeHooks = RecordingSocketHooks()
        val closeConnector = FakeSocketConnector()
        val closeClient = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            closeHooks,
            closeConnector,
            SocketTestClock(),
            ManualSocketScheduler(SocketTestClock()),
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(closeClient.start())
        closeConnector.open()
        closeConnector.text(helloAckFixture())
        closeConnector.closed(4403)
        assertEquals(TvSocketState.REVOKED, closeClient.status.state)
        assertEquals(RevocationReason.UNKNOWN, closeHooks.revoked.single().reason)
        assertFalse(closeClient.start())

        val expiredHooks = RecordingSocketHooks()
        val expiredConnector = FakeSocketConnector()
        val expiredClock = SocketTestClock()
        val expiredScheduler = ManualSocketScheduler(expiredClock)
        val expiredClient = TvSocketClient(
            testIdentity(notAfter = SOCKET_T0.minusSeconds(1)),
            defaultTestConfig(),
            expiredHooks,
            expiredConnector,
            expiredClock,
            expiredScheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertFalse(expiredClient.start())
        assertEquals(0, expiredConnector.sessions.size)
        assertEquals(TvSocketState.CERTIFICATE_EXPIRED, expiredClient.status.state)
        assertTrue(expiredClient.status.terminal)
        assertEquals(SocketErrorReason.CERTIFICATE_EXPIRED, expiredHooks.errors.single().reason)
        assertTrue(expiredHooks.errors.single().fatal)

        val liveClock = SocketTestClock()
        val liveScheduler = ManualSocketScheduler(liveClock)
        val (liveClient, livePair, _) = connected(
            liveClock,
            liveScheduler,
            identity = testIdentity(notAfter = SOCKET_T0.plusSeconds(10)),
        )
        val liveConnector = livePair.first
        val liveHooks = livePair.second
        liveScheduler.advanceBySeconds(10)
        assertEquals(TvSocketState.CERTIFICATE_EXPIRED, liveClient.status.state)
        assertTrue(liveClient.status.terminal)
        assertEquals(SocketErrorReason.CERTIFICATE_EXPIRED, liveHooks.errors.last().reason)
        assertTrue(liveConnector.session().connection.closed.isNotEmpty())
        val liveSessions = liveConnector.sessions.size
        liveScheduler.advanceBySeconds(120)
        assertEquals(liveSessions, liveConnector.sessions.size)
    }

    @Test
    fun lifecycleStopIgnoresLateCallbacksAndCanRestart() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second
        val firstConnection = connector.session().connection
        client.stop()
        assertEquals(TvSocketState.STOPPED, client.status.state)
        assertFalse(client.status.available)
        assertTrue(firstConnection.closed.any { it.first == 1000 })
        assertTrue(firstConnection.cancelCount > 0)
        val statusCountAfterStop = hooks.statuses.size
        connector.text(socketFixture("valid/ws-server-command-nav.json"))
        connector.closed(1000)
        scheduler.advanceBySeconds(120)
        assertEquals(1, connector.sessions.size)
        assertEquals(statusCountAfterStop, hooks.statuses.size)
        assertTrue(hooks.commands.isEmpty())

        assertTrue(client.start())
        assertEquals(2, connector.sessions.size)
        connector.open(1)
        connector.text(helloAckFixture(), 1)
        assertEquals(TvSocketState.CONNECTED, client.status.state)
        assertEquals(2, hooks.helloAcks.size)

        client.handleLocalUnpair()
        assertEquals(TvSocketState.REVOKED, client.status.state)
        assertTrue(client.status.terminal)
        assertEquals(RevocationReason.LOCAL_UNPAIR, hooks.revoked.last().reason)
        assertFalse(client.start())
    }

    @Test
    fun strictInboundRejectionClosesRedactedAndReconnects() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second
        val connection = connector.session().connection
        connector.text("{")
        assertEquals(SocketErrorReason.INVALID_MESSAGE, hooks.errors.last().reason)
        assertTrue(hooks.errors.last().fatal)
        assertFalse(hooks.errors.last().toString().contains("{"))
        assertTrue(connection.closed.any { it.first == 1002 })
        val clientError = connection.lastJson()
        assertEquals("error", jsonString(clientError, "type"))
        assertEquals("decode_error", jsonString(clientError, "code"))
        assertTrue(jsonBool(clientError, "fatal"))
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)

        // Exercise oversized and binary rejection on fresh connections.
        clock.now = SOCKET_T0
        scheduler.advanceBy(client.status.retryDelayMs!!)
        connector.open(1)
        connector.text(helloAckFixture(), 1)
        val oversized = "\"" + "a".repeat(SocketContract.MAX_TEXT_FRAME_BYTES) + "\""
        connector.text(oversized, 1)
        assertEquals(SocketErrorReason.MESSAGE_TOO_LARGE, hooks.errors.last().reason)
        assertTrue(connector.session(1).connection.closed.any { it.first == 1009 })

        scheduler.advanceBy(client.status.retryDelayMs!!)
        connector.open(2)
        connector.text(helloAckFixture(), 2)
        connector.binary(4, 2)
        assertEquals(SocketErrorReason.BINARY_FRAME, hooks.errors.last().reason)
        assertTrue(connector.session(2).connection.closed.any { it.first == 1003 })

        scheduler.advanceBy(client.status.retryDelayMs!!)
        connector.open(3)
        connector.text(helloAckFixture(), 3)
        val unknown = socketFixture("valid/ws-server-heartbeat-ack.json").replace("heartbeat.ack", "future.event")
        connector.text(unknown, 3)
        assertEquals(SocketErrorReason.UNSUPPORTED_MESSAGE, hooks.errors.last().reason)
        assertEquals("unknown_type", jsonString(connector.session(3).connection.lastJson(), "code"))
    }

    @Test
    fun serverErrorsAreTypedRedactedAndFatalErrorsReconnect() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val (client, pair, _) = connected(clock, scheduler)
        val connector = pair.first
        val hooks = pair.second
        connector.text(socketFixture("valid/ws-server-error.json"))
        assertEquals(1, hooks.serverErrors.size)
        assertEquals(ServerErrorMessageCode.UNKNOWN_ACTION, hooks.serverErrors.single().code)
        assertEquals("SUP-ACT001", hooks.serverErrors.single().supportCode)
        val error = hooks.errors.last()
        assertEquals(SocketErrorReason.SERVER_ERROR, error.reason)
        assertEquals("SUP-ACT001", error.supportCode)
        assertFalse(error.fatal)
        assertFalse(error.toString().contains("הפעולה"))
        assertEquals(TvSocketState.CONNECTED, client.status.state)

        val fatalError = socketFixture("valid/ws-server-error.json")
            .replace("\"fatal\": false", "\"fatal\": true")
            .replace("\"retryAfterMs\": null", "\"retryAfterMs\": 1200")
        connector.text(fatalError)
        val fatal = hooks.errors.last()
        assertTrue(fatal.fatal)
        assertEquals(1200, fatal.retryAfterMs)
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        assertTrue(connector.session().connection.closed.any { it.first == 1000 })
    }

    @Test
    fun outboundQueueIsBoundedUnderReentrantSends() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val config = defaultTestConfig().copy(maxQueueFrames = 4)
        val (client, pair, _) = connected(clock, scheduler, config = config)
        val connection = pair.first.session().connection
        val results = ArrayList<SocketSendResult>()
        var triggered = false
        connection.onSend = {
            if (!triggered) {
                triggered = true
                for (revision in 19L..28L) {
                    results.add(
                        client.sendState(
                            TvDeviceState(
                                stateRevision = revision,
                                reportedAt = SOCKET_T0,
                                foreground = ForegroundState.HOME,
                                remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
                                playback = TvPlaybackState(PlaybackStatus.IDLE, null, null, null, null, SOCKET_T0),
                                localApproval = LocalApprovalState.inactive(),
                                profileRevision = revision,
                            )
                        )
                    )
                }
            }
        }
        val initial = TvDeviceState(
            stateRevision = 18,
            reportedAt = SOCKET_T0,
            foreground = ForegroundState.HOME,
            remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
            playback = TvPlaybackState(PlaybackStatus.IDLE, null, null, null, null, SOCKET_T0),
            localApproval = LocalApprovalState.inactive(),
            profileRevision = 18,
        )
        assertEquals(SocketSendResult.Sent, client.sendState(initial))
        assertEquals(4, results.count { it is SocketSendResult.Sent })
        assertEquals(6, results.count { it is SocketSendResult.QueueFull })
        assertEquals(6, connection.sent.size) // hello + initial + 4 queued frames
        assertTrue(pair.second.errors.count { it.reason == SocketErrorReason.QUEUE_FULL } == 6)
    }

    @Test
    fun transportFailureIsRedactedAndRetried() {
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val hooks = RecordingSocketHooks()
        val connector = FakeSocketConnector()
        val client = TvSocketClient(
            testIdentity(),
            defaultTestConfig(),
            hooks,
            connector,
            clock,
            scheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        assertTrue(client.start())
        connector.failure(
            SocketTransportFailure(SocketTransportFailureKind.TLS_VERIFICATION_FAILED),
        )
        assertEquals(SocketErrorReason.TLS_VERIFICATION_FAILED, hooks.errors.single().reason)
        assertTrue(hooks.errors.single().fatal)
        assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        assertFalse(client.status.available)
        assertEquals(1, client.status.reconnectAttempt)
        assertTrue(client.status.retryDelayMs in 0L..60_000L)
        assertFalse(hooks.errors.single().toString().contains("hub.example.com"))

        scheduler.advanceBy(client.status.retryDelayMs!!)
        assertEquals(2, connector.sessions.size)
        assertEquals(
            "wss://hub.example.com/v1/tv",
            connector.session().endpoint.url,
        )
    }
}
