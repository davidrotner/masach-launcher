package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.transfers.TransferServerEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferServerEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTransferProtocolIntegrationTest {
    @Test
    fun videoAndImageTransferFramesRouteToTheirTypedMessages() {
        val videoReady = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-ready-video.json"),
        )
        assertTrue(videoReady is SocketServerMessage.VideoTransfer)
        val readyEvent = (videoReady as SocketServerMessage.VideoTransfer).event
        assertTrue(readyEvent is VideoTransferServerEvent.Ready)
        readyEvent as VideoTransferServerEvent.Ready
        assertEquals("conn_synthetic_0001", readyEvent.connectionId)
        assertEquals("instance_synthetic_0001", readyEvent.targetInstanceId)
        assertEquals("transfer_synthetic_video_0001", readyEvent.receipt.transferId)
        assertEquals("video/mp4", readyEvent.receipt.mediaType.wire)
        assertFalse(readyEvent.toString().contains("bbbb"))

        val videoApproval = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-approval-required-video.json"),
        )
        assertTrue(videoApproval is SocketServerMessage.VideoTransfer)
        val approval = (videoApproval as SocketServerMessage.VideoTransfer).event
        assertTrue(approval is VideoTransferServerEvent.ApprovalRequired)
        approval as VideoTransferServerEvent.ApprovalRequired
        assertEquals("trappr_synthetic_video_0001", approval.requestId)
        assertEquals("grant_synthetic_guest_001", approval.grantId)

        val imageReady = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-ready.json"),
        )
        assertTrue(imageReady is SocketServerMessage.Transfer)
        val imageEvent = (imageReady as SocketServerMessage.Transfer).event
        assertTrue(imageEvent is TransferServerEvent.Ready)
        assertEquals("transfer_synthetic_0001", (imageEvent as TransferServerEvent.Ready).receipt.transferId)

        val imageApproval = SocketWireParser.parseServerMessage(
            socketFixture("valid/ws-server-transfer-approval-required.json"),
        )
        assertTrue(imageApproval is SocketServerMessage.Transfer)
        assertTrue((imageApproval as SocketServerMessage.Transfer).event is TransferServerEvent.ApprovalRequired)
    }

    @Test
    fun malformedVideoFramesFailClosedAsInvalidField() {
        val tooBig = socketFixture(
            "invalid/ws-server-transfer-approval-required-video-too-big.json",
        )
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(tooBig)
            }.failure,
        )
        val wrongType = socketFixture("valid/ws-server-transfer-ready-video.json")
            .replace("2097152", "\"2097152\"")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(wrongType)
            }.failure,
        )
        val extraField = socketFixture("valid/ws-server-transfer-ready-video.json")
            .replace("\"requesterRole\": \"room_owner\",", "\"requesterRole\": \"room_owner\", \"extra\": true,")
        assertEquals(
            SocketParseFailure.INVALID_FIELD,
            assertThrows(SocketParseException::class.java) {
                SocketWireParser.parseServerMessage(extraField)
            }.failure,
        )
    }

    @Test
    fun mixedSocketMessagesDeliverVideoAndImageHooksOnlyWhenConnectedAndBound() {
        val (client, connector, hooks) = successfulClient()
        connector.text(socketFixture("valid/ws-server-transfer-ready-video.json"))
        assertEquals(1, hooks.videoTransferEvents.size)
        assertTrue(hooks.videoTransferEvents.single() is VideoTransferServerEvent.Ready)
        assertTrue(hooks.transferEvents.isEmpty())

        connector.text(socketFixture("valid/ws-server-transfer-approval-required-video.json"))
        assertEquals(2, hooks.videoTransferEvents.size)
        assertTrue(hooks.videoTransferEvents.last() is VideoTransferServerEvent.ApprovalRequired)

        connector.text(socketFixture("valid/ws-server-transfer-ready.json"))
        assertEquals(1, hooks.transferEvents.size)
        assertTrue(hooks.transferEvents.single() is TransferServerEvent.Ready)
        assertEquals(2, hooks.videoTransferEvents.size)
        client.stop()

        // Stale connection/instance video frame closes session without hook delivery.
        val (client2, connector2, hooks2) = successfulClient()
        connector2.text(
            socketFixture("valid/ws-server-transfer-ready-video.json")
                .replace("conn_synthetic_0001", "conn_synthetic_other"),
        )
        assertTrue(hooks2.videoTransferEvents.isEmpty())
        assertEquals(SocketErrorReason.STALE_SESSION, hooks2.errors.last().reason)
        assertFalse(client2.isConnected)

        val (client3, connector3, hooks3) = successfulClient()
        connector3.text(
            socketFixture("valid/ws-server-transfer-approval-required-video.json")
                .replace("instance_synthetic_0001", "instance_synthetic_other"),
        )
        assertTrue(hooks3.videoTransferEvents.isEmpty())
        assertEquals(SocketErrorReason.STALE_SESSION, hooks3.errors.last().reason)
        assertFalse(client3.isConnected)
        client3.stop()
    }

    @Test
    fun videoFramesAreRejectedWhileHelloIsPending() {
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
        client.start()
        connector.open()
        connector.text(socketFixture("valid/ws-server-transfer-ready-video.json"))
        assertTrue(hooks.videoTransferEvents.isEmpty())
        assertTrue(hooks.transferEvents.isEmpty())
        assertEquals(SocketErrorReason.INVALID_MESSAGE, hooks.errors.last().reason)
    }
}
