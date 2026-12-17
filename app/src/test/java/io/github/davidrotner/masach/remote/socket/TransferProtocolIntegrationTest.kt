package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import io.github.davidrotner.masach.remote.transfers.TransferMediaType
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import io.github.davidrotner.masach.remote.transfers.TransferServerEvent
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferProtocolIntegrationTest {
    @Test
    fun transfersCapabilityFixtureAndOptionalHubAnnouncementParseExactly() {
        val app = TvVersionInfo("2.0.0", 3, "stable", "abcdef0")
        val caps = TvDeviceCapabilities(
            transfers = TvTransferCapabilities(supported = true, images = true, video = false),
        )
        val hello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            app,
            caps,
            17,
            SOCKET_T0,
        )
        assertEquals(
            PairingJson.parse(socketFixture("valid/ws-client-hello-transfers-2.2.json")),
            PairingJson.parse(hello),
        )
        val legacyHello = SocketMessages.helloJson(
            SOCKET_DEVICE_ID,
            SOCKET_INSTANCE_ID,
            app,
            TvDeviceCapabilities(),
            17,
            SOCKET_T0,
        )
        assertFalse(legacyHello.contains("\"transfers\""))
        assertFalse(legacyHello.contains("localFieldTyping"))

        val state = TvDeviceState(
            stateRevision = 17,
            reportedAt = SOCKET_T0,
            foreground = io.github.davidrotner.masach.remote.commands.ForegroundState.HOME,
            remote = TvRemoteState(
                io.github.davidrotner.masach.remote.commands.RemoteControlStatus.ACTIVE,
                true,
                null,
            ),
            playback = TvPlaybackState(
                io.github.davidrotner.masach.remote.commands.PlaybackStatus.IDLE,
                null,
                null,
                null,
                null,
                SOCKET_T0,
            ),
            localApproval = io.github.davidrotner.masach.remote.commands.LocalApprovalState.inactive(),
            profileRevision = 17,
            capabilities = caps,
        )
        val stateJson = SocketMessages.stateJson(SOCKET_DEVICE_ID, SOCKET_INSTANCE_ID, state)
        val stateRoot = PairingJson.objectValue(stateJson)["state"] as JsonValue.Obj
        val capsObj = stateRoot.values["capabilities"] as JsonValue.Obj
        val transfers = capsObj.values["transfers"] as JsonValue.Obj
        assertEquals(true, (transfers.values["supported"] as JsonValue.Bool).value)
        assertEquals(true, (transfers.values["images"] as JsonValue.Bool).value)
        assertEquals(false, (transfers.values["video"] as JsonValue.Bool).value)
        assertFalse(stateJson.contains("localFieldTyping"))

        val ackRaw = socketFixture("valid/ws-server-hello-ack.json").replace(
            "\"grantRevocation\": true",
            "\"grantRevocation\": true,\n    \"transfers\": true",
        )
        val ack = SocketWireParser.parseServerMessage(ackRaw) as SocketServerMessage.Ack
        assertTrue(ack.ack.hubTransfers)
    }

    @Test
    fun transferReadyAndApprovalRequiredFixturesParseStrictlyAndRedacted() {
        val ready = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-ready.json"),
        ) as SocketServerMessage.Transfer
        val readyEvent = ready.event as TransferServerEvent.Ready
        assertEquals("conn_synthetic_0001", readyEvent.connectionId)
        assertEquals("instance_synthetic_0001", readyEvent.targetInstanceId)
        assertEquals("dev_synthetic_living", readyEvent.deviceId)
        assertEquals("room_synthetic_0001", readyEvent.roomId)
        assertEquals(TransferRequesterRole.ROOM_OWNER, readyEvent.requesterRole)
        assertEquals("transfer_synthetic_0001", readyEvent.receipt.transferId)
        assertEquals(TransferMediaType.JPEG, readyEvent.receipt.mediaType)
        assertEquals(1_048_576L, readyEvent.receipt.sizeBytes)
        assertFalse(readyEvent.toString().contains("a".repeat(64)))

        val approval = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-approval-required.json"),
        ) as SocketServerMessage.Transfer
        val approvalEvent = approval.event as TransferServerEvent.ApprovalRequired
        assertEquals("trappr_synthetic_0001", approvalEvent.requestId)
        assertEquals("grant_synthetic_guest_001", approvalEvent.grantId)
        assertEquals(TransferMediaType.PNG, approvalEvent.mediaType)
        assertEquals(1_048_576L, approvalEvent.sizeBytes)
        assertFalse(approvalEvent.toString().contains("a".repeat(64)))

        val invalidMedia = socketFixture("valid/ws-server-transfer-ready.json")
            .replace("image/jpeg", "image/gif")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(invalidMedia)
            }.failure,
        )
        val extraField = socketFixture("valid/ws-server-transfer-ready.json")
            .replace("\"requesterRole\": \"room_owner\",", "\"requesterRole\": \"room_owner\", \"extra\": true,")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(extraField)
            }.failure,
        )
        val wrongRole = socketFixture("valid/ws-server-transfer-approval-required.json")
            .replace("guest_share", "room_owner")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(wrongRole)
            }.failure,
        )
    }

    @Test
    fun socketHooksReceiveOnlyConnectedMatchingTransferEvents() {
        val (client, connector, hooks) = successfulClient()
        connector.text(socketFixture("valid/ws-server-transfer-ready.json"))
        assertEquals(1, hooks.transferEvents.size)
        assertTrue(hooks.transferEvents.single() is TransferServerEvent.Ready)

        // Stale connection/instance transfer frame closes session without hook delivery.
        val (client2, connector2, hooks2) = successfulClient()
        val stale = socketFixture("valid/ws-server-transfer-ready.json")
            .replace("conn_synthetic_0001", "conn_synthetic_other")
        connector2.text(stale)
        assertTrue(hooks2.transferEvents.isEmpty())
        assertEquals(SocketErrorReason.STALE_SESSION, hooks2.errors.last().reason)
        assertFalse(client2.isConnected)

        // Transfer event before hello.ack is rejected (HELLO_PENDING).
        val clock = SocketTestClock()
        val scheduler = ManualSocketScheduler(clock)
        val earlyHooks = RecordingSocketHooks()
        val earlyConnector = FakeSocketConnector()
        val early = TvSocketClient(
            identity = testIdentity(),
            config = defaultTestConfig(),
            hooks = earlyHooks,
            connector = earlyConnector,
            clock = clock,
            scheduler = scheduler,
            instanceId = SOCKET_INSTANCE_ID,
        )
        early.start()
        earlyConnector.open()
        earlyConnector.text(socketFixture("valid/ws-server-transfer-ready.json"))
        assertTrue(earlyHooks.transferEvents.isEmpty())
        assertEquals(SocketErrorReason.INVALID_MESSAGE, earlyHooks.errors.last().reason)
        client.stop()
    }
}
