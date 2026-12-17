package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandOutcome
import io.github.davidrotner.masach.remote.commands.CommandResultDetail
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import java.net.Proxy
import java.time.Clock
import java.time.Instant
import java.util.Random
import java.util.concurrent.atomic.AtomicReference
import okhttp3.CookieJar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OkHttpSocketConnectorTest {
    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }

    private class CapturingListener : SocketConnectionListener {
        val opened = AtomicReference<SocketConnection?>()
        val failures = java.util.concurrent.CopyOnWriteArrayList<SocketTransportFailure>()
        val messages = java.util.concurrent.CopyOnWriteArrayList<String>()

        override fun onOpen(connection: SocketConnection) {
            opened.set(connection)
        }

        override fun onText(connection: SocketConnection, text: String) {
            messages.add(text)
        }

        override fun onBinary(connection: SocketConnection, size: Int) = Unit

        override fun onClosing(connection: SocketConnection, code: Int, reason: String) = Unit

        override fun onClosed(connection: SocketConnection, code: Int, reason: String) = Unit

        override fun onFailure(connection: SocketConnection, failure: SocketTransportFailure) {
            failures.add(failure)
        }
    }

    @Test
    fun productionClientDisablesRedirectsProxyRetryCacheCookiesAndPing() {
        val identity = testIdentity(origin = "https://hub.example.com:8443")
        val connector = OkHttpSocketConnector(identity)
        assertEquals("wss://hub.example.com:8443/v1/tv", connector.expectedEndpointForTest().url)
        val http = connector.httpClientForTest()
        assertFalse(http.followRedirects)
        assertFalse(http.followSslRedirects)
        assertFalse(http.retryOnConnectionFailure)
        assertSame(Proxy.NO_PROXY, http.proxy)
        assertNull(http.cache)
        assertSame(CookieJar.NO_COOKIES, http.cookieJar)
        assertEquals(0, http.pingIntervalMillis)
        assertTrue(http.connectTimeoutMillis <= 30_000)
        assertTrue(http.readTimeoutMillis <= 30_000)
        assertTrue(http.writeTimeoutMillis <= 30_000)
        assertFalse(http.hostnameVerifier.javaClass.name.contains("TrustAll"))
    }

    @Test
    fun connectorRejectsAnyOtherEndpointBeforeNetwork() {
        val identity = testIdentity()
        val connector = OkHttpSocketConnector(identity)
        val listener = CapturingListener()
        val handle = connector.connect(
            SocketEndpoint(
                url = "wss://evil.example.com/v1/tv",
                host = "evil.example.com",
                port = 443,
                path = "/v1/tv",
            ),
            listener,
        )
        assertEquals(1, listener.failures.size)
        assertEquals(SocketTransportFailureKind.ENDPOINT_REJECTED, listener.failures.single().kind)
        assertFalse(handle.send("hello"))
        handle.close(1000, "test")
        handle.cancel()
    }

    @Test
    fun loopbackMtlsClientNegotiatesExecutesAcknowledgesAndHandlesRevocation() {
        val pki = LoopbackPki("hub.example.com")
        val server = LoopbackWsServer(pki)
        server.start()
        val identity = pki.clientIdentity(server.port)
        val connector = OkHttpSocketConnector(
            identity = identity,
            trustManager = pki.clientTrustManager(),
            dns = loopbackDns("hub.example.com"),
            timeouts = SocketTimeouts(connectTimeoutMs = 5_000, readTimeoutMs = 5_000, writeTimeoutMs = 5_000),
        )
        val hooks = RecordingSocketHooks()
        val client = TvSocketClient(
            identity = identity,
            config = defaultTestConfig(stateRevision = 17),
            hooks = hooks,
            connector = connector,
            clock = Clock.systemUTC(),
            scheduler = DefaultSocketScheduler.shared,
            reconnectPolicy = ReconnectPolicy(),
            random = Random(9L),
            instanceId = SOCKET_INSTANCE_ID,
        )
        try {
            assertTrue(client.start())
            assertTrue(server.awaitOpened())
            assertTrue(server.clientCertificateSeen)
            assertEquals("/v1/tv", server.requestPath)
            assertEquals("hub.example.com:${server.port}", server.hostHeader)

            val helloText = server.nextFrame() ?: error("missing hello")
            val hello = PairingJson.objectValue(helloText)
            assertEquals("hello", jsonString(hello, "type"))
            assertEquals("1.0", jsonString(hello, "protocolVersion"))
            assertEquals(SOCKET_DEVICE_ID, jsonString(hello, "deviceId"))
            assertEquals(SOCKET_INSTANCE_ID, jsonString(hello, "instanceId"))
            assertEquals(SOCKET_APP_VERSION, (hello["app"] as JsonValue.Obj).values["versionName"]?.let { (it as JsonValue.Str).value })

            server.sendText(helloAckFixture())
            assertTrue(waitUntil { hooks.helloAcks.isNotEmpty() })
            assertTrue(client.isConnected)
            assertEquals(TvSocketState.CONNECTED, client.status.state)
            assertEquals(SOCKET_CONNECTION_ID, client.status.connectionId)

            val state = TvDeviceState(
                stateRevision = 18,
                reportedAt = Instant.now(),
                foreground = ForegroundState.HOME,
                remote = TvRemoteState(RemoteControlStatus.ACTIVE, true, null),
                playback = TvPlaybackState(PlaybackStatus.IDLE, null, null, null, null, Instant.now()),
                localApproval = LocalApprovalState.inactive(),
                profileRevision = 18,
                capabilities = TvDeviceCapabilities(),
            )
            assertEquals(SocketSendResult.Sent, client.sendState(state))
            val stateText = server.nextFrame() ?: error("missing state frame")
            val stateRoot = PairingJson.objectValue(stateText)
            assertEquals("state", jsonString(stateRoot, "type"))
            assertEquals(SOCKET_DEVICE_ID, jsonString(stateRoot, "deviceId"))
            assertEquals(18, jsonInt((stateRoot["state"] as JsonValue.Obj).values, "stateRevision"))

            server.sendText(socketFixture("valid/ws-server-command-nav.json"))
            assertTrue(waitUntil { hooks.commands.isNotEmpty() })
            assertEquals(CommandAction.NAV_LEFT, hooks.commands.single().action)

            val terminal = CommandTerminal(
                requestId = "req_synthetic_cmd_0001",
                sequence = 1,
                action = CommandAction.NAV_LEFT,
                status = TerminalStatus.APPLIED,
                completedAt = Instant.now(),
                result = CommandResultDetail(CommandOutcome.NAVIGATED, null, false),
            )
            assertEquals(SocketSendResult.Sent, client.acknowledgeCommand(terminal))
            val resultText = server.nextFrame() ?: error("missing command.result frame")
            val resultRoot = PairingJson.objectValue(resultText)
            assertEquals("command.result", jsonString(resultRoot, "type"))
            assertEquals("req_synthetic_cmd_0001", jsonString(resultRoot, "requestId"))
            assertEquals(1, jsonInt(resultRoot, "sequence"))
            assertEquals("applied", jsonString(resultRoot, "status"))
            assertFalse(jsonBool(resultRoot, "duplicate"))
            val result = (resultRoot["result"] as JsonValue.Obj).values
            assertEquals("navigated", jsonString(result, "outcome"))
            assertTrue(result["disposition"] is JsonValue.Null)
            assertFalse(jsonBool(result, "handedOff"))
            assertTrue(resultRoot["rejection"] is JsonValue.Null)
            assertEquals(1, client.currentLastAppliedSequence)

            server.sendText(socketFixture("valid/ws-server-revoked.json"))
            assertTrue(waitUntil { hooks.revoked.isNotEmpty() })
            assertEquals(TvSocketState.REVOKED, client.status.state)
            assertTrue(client.status.terminal)
            assertEquals(RevocationReason.OWNER_REVOKED, hooks.revoked.single().reason)
        } finally {
            client.stop()
            server.close()
        }
    }

    @Test
    fun loopbackWrongHostnameFailsVerifiedHostnameCheck() {
        val pki = LoopbackPki("other.example.com")
        val server = LoopbackWsServer(pki)
        server.start()
        val identity = pki.clientIdentity(server.port, originHost = "hub.example.com")
        val connector = OkHttpSocketConnector(
            identity = identity,
            trustManager = pki.clientTrustManager(),
            dns = loopbackDns("hub.example.com"),
            timeouts = SocketTimeouts(connectTimeoutMs = 5_000, readTimeoutMs = 5_000, writeTimeoutMs = 5_000),
        )
        val hooks = RecordingSocketHooks()
        val client = TvSocketClient(
            identity = identity,
            config = defaultTestConfig(),
            hooks = hooks,
            connector = connector,
            clock = Clock.systemUTC(),
            scheduler = DefaultSocketScheduler.shared,
            instanceId = SOCKET_INSTANCE_ID,
        )
        try {
            client.start()
            assertTrue(waitUntil { hooks.errors.any { it.reason == SocketErrorReason.TLS_VERIFICATION_FAILED } })
            assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
            assertFalse(client.isConnected)
            assertFalse(server.awaitRequestSeen(300))
        } finally {
            client.stop()
            server.close()
        }
    }

    @Test
    fun loopbackPlatformTrustRejectsEphemeralCa() {
        val pki = LoopbackPki("hub.example.com")
        val server = LoopbackWsServer(pki)
        server.start()
        val identity = pki.clientIdentity(server.port)
        val connector = OkHttpSocketConnector(
            identity = identity,
            trustManager = OkHttpSocketConnector.platformTrustManager(),
            dns = loopbackDns("hub.example.com"),
            timeouts = SocketTimeouts(connectTimeoutMs = 5_000, readTimeoutMs = 5_000, writeTimeoutMs = 5_000),
        )
        val hooks = RecordingSocketHooks()
        val client = TvSocketClient(
            identity = identity,
            config = defaultTestConfig(),
            hooks = hooks,
            connector = connector,
            clock = Clock.systemUTC(),
            scheduler = DefaultSocketScheduler.shared,
            instanceId = SOCKET_INSTANCE_ID,
        )
        try {
            client.start()
            assertTrue(waitUntil { hooks.errors.any { it.reason == SocketErrorReason.TLS_VERIFICATION_FAILED } })
            assertFalse(client.isConnected)
            assertEquals(TvSocketState.RECONNECT_WAIT, client.status.state)
        } finally {
            client.stop()
            server.close()
        }
    }

    @Test
    fun loopbackRedirectIsNotFollowed() {
        val pki = LoopbackPki("hub.example.com")
        val server = LoopbackWsServer(pki, rejectStatus = 302)
        server.start()
        val identity = pki.clientIdentity(server.port)
        val connector = OkHttpSocketConnector(
            identity = identity,
            trustManager = pki.clientTrustManager(),
            dns = loopbackDns("hub.example.com"),
            timeouts = SocketTimeouts(connectTimeoutMs = 5_000, readTimeoutMs = 5_000, writeTimeoutMs = 5_000),
        )
        val hooks = RecordingSocketHooks()
        val client = TvSocketClient(
            identity = identity,
            config = defaultTestConfig(),
            hooks = hooks,
            connector = connector,
            clock = Clock.systemUTC(),
            scheduler = DefaultSocketScheduler.shared,
            instanceId = SOCKET_INSTANCE_ID,
        )
        try {
            client.start()
            assertTrue(
                "errors=${hooks.errors}",
                waitUntil {
                    hooks.errors.any { it.reason == SocketErrorReason.HTTP_UPGRADE_REJECTED && it.httpStatus == 302 }
                },
            )
            Thread.sleep(150)
            assertEquals(1, server.acceptedCount)
            assertEquals("/v1/tv", server.requestPath)
            assertFalse(client.isConnected)
        } finally {
            client.stop()
            server.close()
        }
    }
}
