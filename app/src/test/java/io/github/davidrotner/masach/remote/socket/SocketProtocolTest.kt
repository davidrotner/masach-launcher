package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandOutcome
import io.github.davidrotner.masach.remote.commands.CommandParams
import io.github.davidrotner.masach.remote.commands.CommandResultDetail
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LinkApprovalMode
import io.github.davidrotner.masach.remote.commands.LinkMode
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateMode
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SocketProtocolTest {
    private fun assertSameJson(expectedFixture: String, actual: String) {
        assertEquals(
            PairingJson.parse(socketFixture(expectedFixture)),
            PairingJson.parse(actual),
        )
    }

    private fun expectParse(failure: SocketParseFailure, text: String) {
        val error = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(text)
        }
        assertEquals(failure, error.failure)
        assertFalse(error.toString().contains("https://"))
        assertFalse(error.toString().contains("com.example"))
    }

    @Test
    fun helloAndNegotiationFixturesParseStrictly() {
        val ack = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-hello-ack.json"),
        ) as SocketServerMessage.Ack
        assertEquals(SOCKET_CONNECTION_ID, ack.ack.connectionId)
        assertEquals(SOCKET_DEVICE_ID, ack.ack.deviceId)
        assertEquals(SOCKET_INSTANCE_ID, ack.ack.instanceId)
        assertEquals("1.0", ack.ack.negotiatedProtocol)
        assertEquals(SocketContract.HEARTBEAT_INTERVAL_MS, ack.ack.heartbeatIntervalMs)
        assertEquals(SocketContract.HEARTBEAT_TIMEOUT_MS, ack.ack.heartbeatTimeoutMs)
        assertEquals(SocketContract.COMMAND_EXPIRY_MS, ack.ack.commandExpiryMs)
        assertEquals(SocketContract.OPEN_LINK_EXPIRY_MS, ack.ack.openLinkExpiryMs)
        assertEquals(SocketContract.UPDATE_COMMAND_EXPIRY_MS, ack.ack.updateCommandExpiryMs)
        assertEquals(SocketContract.DEDUPE_WINDOW_MS, ack.ack.dedupeWindowMs)
        assertTrue(ack.ack.hubCapabilities.values.all { it })

        val reject = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-hello-reject.json"),
        ) as SocketServerMessage.Reject
        assertEquals("protocol_version_mismatch", reject.info.code)
        assertEquals("SUP-VER001", reject.info.supportCode)
        assertEquals("1.0", reject.info.supportedProtocol?.min)
        assertEquals("1.0", reject.info.supportedProtocol?.max)

        val heartbeat = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-heartbeat-ack.json"),
        ) as SocketServerMessage.Heartbeat
        assertEquals(SOCKET_DEVICE_ID, heartbeat.ack.deviceId)
        assertEquals(17L, heartbeat.ack.acknowledgedStateRevision)
    }

    @Test
    fun closedCommandCancelAndUpdateFixturesParseIntoExistingTypedModels() {
        val nav = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-nav.json"),
        ) as SocketServerMessage.Command
        assertEquals(CommandAction.NAV_LEFT, nav.command.action)
        assertEquals(CommandParams.Empty, nav.command.params)
        assertEquals(1, nav.command.sequence)

        val openApp = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-openapp.json"),
        ) as SocketServerMessage.Command
        assertEquals(
            CommandParams.OpenApp("com.example.synthetic.player"),
            openApp.command.params,
        )

        val ownerLink = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-openlink-owner.json"),
        ) as SocketServerMessage.Command
        val ownerParams = ownerLink.command.params as CommandParams.OpenLink
        assertEquals(LinkMode.AUTO, ownerParams.openMode)
        assertEquals(LinkApprovalMode.NONE, ownerParams.approvalMode)
        assertEquals(
            "https://media.example.com/videos/synthetic.mp4",
            ownerParams.link.forDispatch(),
        )

        val guestLink = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-openlink-guest.json"),
        ) as SocketServerMessage.Command
        assertEquals(
            LinkApprovalMode.TV_PHYSICAL_PER_ITEM,
            (guestLink.command.params as CommandParams.OpenLink).approvalMode,
        )

        val stop = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-stop.json"),
        ) as SocketServerMessage.Command
        assertEquals(CommandAction.STOP_PLAYBACK, stop.command.action)

        val cancel = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-command-cancel.json"),
        ) as SocketServerMessage.Cancel
        assertEquals("req_synthetic_cmd_0003", cancel.cancel.requestId)
        assertEquals(SOCKET_CONNECTION_ID, cancel.cancel.connectionId)

        val check = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-update-command-check.json"),
        ) as SocketServerMessage.UpdateCommand
        assertEquals(UpdateAction.CHECK, check.command.action)
        assertNull(check.command.mode)

        val setMode = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-update-command-setmode.json"),
        ) as SocketServerMessage.UpdateCommand
        assertEquals(UpdateAction.SET_MODE, setMode.command.action)
        assertEquals(UpdateMode.CHECK_AUTO_DOWNLOAD, setMode.command.mode)
    }

    @Test
    fun pairingRevokedAndServerErrorFixturesParseRedacted() {
        val pending = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-pairing-pending.json"),
            SOCKET_T0,
        ) as SocketServerMessage.PairingPending
        val event = pending.pending
        assertEquals("pairing_synthetic_0001", event.pairingSessionId)
        assertEquals("claim_synthetic_browser_0001", event.claimId)
        assertEquals(PairingRole.FAMILY_REMOTE, event.requestedRole)
        assertEquals("room_synthetic_living", event.roomId)
        assertEquals("סלון לדוגמה", event.roomName)
        assertEquals("307914", event.verificationNumber)
        assertEquals("pending_physical_approval", event.status)
        assertEquals(SOCKET_T0, event.receivedAt)
        assertFalse(event.toString().contains("307914"))
        assertFalse(event.toString().contains("סלון"))

        val revoked = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-revoked.json"),
        ) as SocketServerMessage.Revoked
        assertEquals(RevocationReason.OWNER_REVOKED, revoked.event.reason)
        assertEquals("device", revoked.event.scope)

        val error = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-error.json"),
        ) as SocketServerMessage.ServerError
        assertEquals(ServerErrorMessageCode.UNKNOWN_ACTION, error.error.code)
        assertEquals("SUP-ACT001", error.error.supportCode)
        assertFalse(error.error.fatal)
        assertNull(error.error.retryAfterMs)
        assertFalse(error.error.toString().contains("הפעולה"))
    }

    @Test
    fun outgoingEnvelopesMatchContractFixtures() {
        val app = TvVersionInfo(SOCKET_APP_VERSION, SOCKET_APP_CODE, "stable", SOCKET_APP_GIT)
        val hello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            app,
            TvDeviceCapabilities(),
            17,
            SOCKET_T0,
        )
        assertSameJson("valid/ws-client-hello.json", hello)

        val state = TvDeviceState(
            stateRevision = 17,
            reportedAt = SOCKET_T0,
            foreground = ForegroundState.HOME,
            remote = TvRemoteState(io.github.davidrotner.masach.remote.commands.RemoteControlStatus.ACTIVE, true, null),
            playback = TvPlaybackState(
                PlaybackStatus.IDLE,
                null,
                null,
                null,
                null,
                SOCKET_T0,
            ),
            localApproval = LocalApprovalState.inactive(),
            profileRevision = 17,
            capabilities = TvDeviceCapabilities(),
        )
        assertSameJson(
            "valid/ws-client-state-home.json",
            SocketMessages.stateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, state),
        )

        assertSameJson(
            "valid/ws-client-heartbeat.json",
            SocketMessages.heartbeatJson(
                SOCKET_DEVICE_ID,
                SOCKET_INSTANCE_ID,
                SOCKET_T0.plusSeconds(2),
                17,
                3,
            ),
        )

        val applied = commandTerminalApplied()
        assertSameJson(
            "valid/ws-client-command-result-applied.json",
            SocketMessages.commandResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, applied),
        )

        val rejected = commandTerminalRejected()
        assertSameJson(
            "valid/ws-client-command-result-rejected.json",
            SocketMessages.commandResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, rejected),
        )

        val cancelled = CommandTerminal(
            requestId = "req_synthetic_cmd_0003",
            sequence = 6,
            action = CommandAction.NAV_LEFT,
            status = TerminalStatus.CANCELLED,
            completedAt = SOCKET_T0.plusSeconds(2),
        )
        assertSameJson(
            "valid/ws-client-command-result-cancelled.json",
            SocketMessages.commandResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, cancelled),
        )

        assertSameJson(
            "valid/ws-client-update-result-applied.json",
            SocketMessages.updateResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, updateTerminalApplied()),
        )
        assertSameJson(
            "valid/ws-client-update-result-rejected.json",
            SocketMessages.updateResultJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, updateTerminalRejected()),
        )

        val fixture = socketFixtureJson("valid/ws-client-update-state.json") as JsonValue.Obj
        val updateState = fixture.values["updateState"] as JsonValue.Obj
        val updateStateText = PairingJson.stringify(updateState)
        assertSameJson(
            "valid/ws-client-update-state.json",
            SocketMessages.updateStateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, updateStateText),
        )

        val catalogApps = listOf(
            TvCatalogApp("com.example.synthetic.settings", "הגדרות"),
            TvCatalogApp("com.example.synthetic.player", "נגן"),
        )
        assertSameJson(
            "valid/ws-client-app-catalog.json",
            SocketMessages.appCatalogJson(
                SOCKET_DEVICE_ID,
                SOCKET_INSTANCE_ID,
                3,
                SOCKET_T0,
                catalogApps,
            ),
        )

        assertSameJson(
            "valid/ws-client-error.json",
            SocketMessages.clientErrorJson(
                SOCKET_DEVICE_ID,
                SOCKET_INSTANCE_ID,
                ClientErrorCode.UNKNOWN_TYPE,
                fatal = false,
            ),
        )
    }

    @Test
    fun everyInvalidCommandFixtureIsRejectedByStrictParser() {
        val expected = mapOf(
            "ws-server-command-shell.json" to SocketParseFailure.INVALID_ACTION,
            "ws-server-command-click-too-long-expiry.json" to SocketParseFailure.EXPIRY_TOO_LONG,
            "ws-server-command-openlink-too-long-expiry.json" to SocketParseFailure.EXPIRY_TOO_LONG,
            "ws-server-command-openlink-missing-approval.json" to SocketParseFailure.INVALID_PARAMS,
            "ws-server-command-openlink-private-url.json" to SocketParseFailure.FORBIDDEN_LINK_TARGET,
            "ws-server-command-sequence-zero.json" to SocketParseFailure.INVALID_FIELD,
            "ws-server-command-nav-with-params.json" to SocketParseFailure.INVALID_PARAMS,
        )
        for ((name, failure) in expected) {
            expectParse(failure, socketFixture("invalid/$name"))
        }
        val privateUrlError = assertThrows(SocketParseException::class.java) {
            SocketWireParser.parseServerMessage(
                socketFixture("invalid/ws-server-command-openlink-private-url.json"),
            )
        }
        assertFalse(privateUrlError.toString().contains("10.0.0.5"))
        assertFalse(privateUrlError.toString().contains("video.mp4"))
    }

    @Test
    fun malformedEnvelopesAreRejectedStrictly() {
        val validAck = socketFixture("valid/ws-server-hello-ack.json")
        expectParse(
            SocketParseFailure.INVALID_JSON,
            validAck.replace(
                "\"type\": \"hello.ack\",",
                "\"type\": \"hello.ack\",\"type\": \"hello.ack\",",
            ),
        )
        expectParse(SocketParseFailure.INVALID_JSON, "$validAck trailing")
        expectParse(SocketParseFailure.UNSUPPORTED_PROTOCOL, validAck.replace("\"1.0\"", "\"2.0\""))
        expectParse(SocketParseFailure.UNSUPPORTED_MESSAGE, validAck.replace("hello.ack", "future.message"))
        expectParse(SocketParseFailure.INVALID_FIELD, validAck.replace("15000", "16000"))
        expectParse(SocketParseFailure.INVALID_FIELD, validAck.replace("\"profileEtags\": true", "\"profileEtags\": false"))
        expectParse(SocketParseFailure.UNSUPPORTED_PROTOCOL, validAck.replace("\"negotiatedProtocol\": \"1.0\"", "\"negotiatedProtocol\": \"2.0\""))

        val reject = socketFixture("valid/ws-server-hello-reject.json")
        expectParse(SocketParseFailure.INVALID_FIELD, reject.replace("SUP-VER001", "BAD"))
        expectParse(SocketParseFailure.INVALID_FIELD, reject.replace("protocol_version_mismatch", "other"))

        val pending = socketFixture("valid/ws-server-pairing-pending.json")
        expectParse(
            SocketParseFailure.INVALID_FIELD,
            pending.replace("pending_physical_approval", "pending_console_approval"),
        )
        expectParse(SocketParseFailure.INVALID_FIELD, pending.replace("307914", "30791"))
        expectParse(SocketParseFailure.INVALID_FIELD, pending.replace("family_remote", "owner"))

        val revoked = socketFixture("valid/ws-server-revoked.json")
        expectParse(SocketParseFailure.INVALID_FIELD, revoked.replace("owner_revoked", "other"))
        expectParse(SocketParseFailure.INVALID_FIELD, revoked.replace("\"device\"", "\"room\""))

        val error = socketFixture("valid/ws-server-error.json")
        expectParse(SocketParseFailure.INVALID_FIELD, error.replace("SUP-ACT001", "SUP-1"))
        expectParse(SocketParseFailure.INVALID_FIELD, error.replace("\"fatal\": false", "\"fatal\": \"no\""))
        expectParse(SocketParseFailure.INVALID_FIELD, error.replace("null", "60001"))

        expectParse(SocketParseFailure.INVALID_JSON, "[]")
        expectParse(SocketParseFailure.INVALID_JSON, "{")
        expectParse(SocketParseFailure.MESSAGE_TOO_LARGE, "{" + " ".repeat(65_536) + "}")
    }

    @Test
    fun exactPairedEndpointAndOriginValidation() {
        val default = pairedSocketEndpoint(ServerOrigin.parse("https://hub.example.com"))
        assertEquals("wss://hub.example.com/v1/tv", default.url)
        assertEquals("hub.example.com", default.host)
        assertEquals(443, default.port)
        assertEquals("/v1/tv", default.path)
        assertFalse(default.toString().contains("wss://"))

        val custom = pairedSocketEndpoint(ServerOrigin.parse("https://hub.example.com:8443"))
        assertEquals("wss://hub.example.com:8443/v1/tv", custom.url)
        assertEquals(8443, custom.port)

        assertThrows(Exception::class.java) { ServerOrigin.parse("http://hub.example.com") }
        assertThrows(Exception::class.java) { ServerOrigin.parse("https://127.0.0.1") }
        assertThrows(Exception::class.java) { ServerOrigin.parse("https://localhost") }
    }

    @Test
    fun appCatalogMessageStrictlyValidatesRevisionEntriesAndLimits() {
        assertTrue(
            SocketWireParser.parseServerMessage(socketFixture("valid/ws-server-hello-ack.json"))
                .let { it is SocketServerMessage.Ack && it.ack.appCatalog },
        )
        val legacyAck = socketFixture("valid/ws-server-hello-ack.json")
            .replace(",\n    \"appCatalog\": true", "")
        val legacy = SocketWireParser.parseServerMessage(legacyAck) as SocketServerMessage.Ack
        assertFalse(legacy.ack.appCatalog)

        val valid = listOf(TvCatalogApp("com.example.app", "אפליקציה"))
        val json = SocketMessages.appCatalogJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            0,
            SOCKET_T0,
            valid,
        )
        assertTrue(json.contains("\"type\":\"app.catalog\""))
        assertTrue(json.contains("\"catalogRevision\":0"))
        assertThrows(SocketParseException::class.java) {
            SocketMessages.appCatalogJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, -1, SOCKET_T0, valid)
        }
        assertThrows(SocketParseException::class.java) {
            SocketMessages.appCatalogJson(
                SOCKET_DEVICE_ID,
                SOCKET_INSTANCE_ID,
                1,
                SOCKET_T0,
                listOf(
                    TvCatalogApp("com.example.app", "א"),
                    TvCatalogApp("com.example.app", "ב"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvCatalogApp("com.example.app", "א".repeat(129))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvCatalogApp("com.example.app", "\n")
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvCatalogApp("com.example.app", "   ")
        }
        val tooMany = (1..513).map { TvCatalogApp("com.example.app$it", "App") }
        assertThrows(SocketParseException::class.java) {
            SocketMessages.appCatalogJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, 1, SOCKET_T0, tooMany)
        }
    }

    @Test
    fun outgoingUpdateStateRequiresClosedShapeAndStrictJson() {
        val fixture = socketFixtureJson("valid/ws-client-update-state.json") as JsonValue.Obj
        val updateState = PairingJson.stringify(fixture.values["updateState"] as JsonValue.Obj)
        assertThrows(SocketParseException::class.java) {
            SocketMessages.updateStateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, "{not json")
        }
        assertThrows(SocketParseException::class.java) {
            SocketMessages.updateStateJson(
                SOCKET_DEVICE_ID,
                SOCKET_INSTANCE_ID,
                updateState.replace("tv_physical_remote_only", "remote_install"),
            )
        }
        val broken = updateState.replace("\"schemaVersion\":1", "\"schemaVersion\":2")
        assertThrows(SocketParseException::class.java) {
            SocketMessages.updateStateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, broken)
        }
    }
}
