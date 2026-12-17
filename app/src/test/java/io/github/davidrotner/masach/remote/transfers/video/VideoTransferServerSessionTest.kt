package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSubmitResult
import io.github.davidrotner.masach.remote.transfers.TransferFailureCode
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTransferServerSessionTest {
    private class Harness(
        val binding: TransferReceiverBinding = videoBinding(),
        val clock: VideoTestClock = VideoTestClock(V_T0),
    ) {
        val engine = FakeVideoPlaybackEngine()
        val callbacks = RecordingVideoCallbacks()
        val controller = VideoTransferReceiverController(binding, engine, clock, callbacks)
        val approvalTransport = RecordingVideoApprovalTransport()
        val session = VideoTransferServerSession(
            binding = binding,
            controller = controller,
            approvalTransport = approvalTransport,
            clock = clock,
        )

        fun attach() = session.attachConnection(V_CONNECTION, V_INSTANCE)
    }

    private fun assertRejected(
        outcome: VideoServerFrameOutcome,
        expected: VideoTransferFailureCode,
    ) {
        assertTrue("expected Rejected($expected), got $outcome", outcome is VideoServerFrameOutcome.Rejected)
        assertEquals(expected, (outcome as VideoServerFrameOutcome.Rejected).failure)
    }

    @Test
    fun ownerReadyBindsSocketRoomDeviceAndOffersOnlyWithoutOpeningEngine() {
        val h = Harness()
        val receipt = videoReceipt()
        assertRejected(h.session.onSocketText(videoReadyFrame(receipt)), VideoTransferFailureCode.STALE_SESSION)
        h.attach()
        val outcome = h.session.onSocketText(videoReadyFrame(receipt))
        assertTrue(outcome is VideoServerFrameOutcome.Offered)
        val offer = (outcome as VideoServerFrameOutcome.Offered).outcome
        assertEquals(
            VideoOfferOutcome.ReadyToPlay(
                receipt.transferId,
                VideoTransferMediaType.MP4,
                receipt.sizeBytes,
                V_T0.plusSeconds(900),
            ),
            offer,
        )
        assertEquals(VideoTransferReceiverPhase.READY_TO_PLAY, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertTrue(h.engine.opened.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())
    }

    @Test
    fun readyRejectsWrongRoomDeviceConnectionInstanceAndImageWire() {
        val h = Harness()
        h.attach()
        val receipt = videoReceipt()
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt, roomId = "room_other_000001")),
            VideoTransferFailureCode.ROOM_MISMATCH,
        )
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt, deviceId = "dev_other_tv_000001")),
            VideoTransferFailureCode.TARGET_DEVICE_MISMATCH,
        )
        assertRejected(
            h.session.onSocketText(
                videoReadyFrame(videoReceipt(targetDeviceId = "dev_other_tv_000001"))
            ),
            VideoTransferFailureCode.TARGET_DEVICE_MISMATCH,
        )
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt, connectionId = "conn_other_00000001")),
            VideoTransferFailureCode.STALE_SESSION,
        )
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt, targetInstanceId = "inst_other_00000001")),
            VideoTransferFailureCode.STALE_SESSION,
        )
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt, mediaType = "image/png")),
            VideoTransferFailureCode.INVALID_WIRE,
        )
        assertRejected(h.session.onSocketText("{}"), VideoTransferFailureCode.INVALID_WIRE)
        assertEquals(VideoTransferReceiverPhase.IDLE, h.controller.state.value.phase)
        assertTrue(h.engine.opened.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())
        h.session.onConnectionLost()
        assertRejected(
            h.session.onSocketText(videoReadyFrame(receipt)),
            VideoTransferFailureCode.STALE_SESSION,
        )
    }

    @Test
    fun guestApprovalRequiredCreatesPromptAndOnlyPhysicalRemotePostsExactRequest() {
        val h = Harness()
        h.attach()
        val bytes = syntheticVideoBytes()
        val outcome = h.session.onSocketText(videoApprovalFrame(bytes = bytes))
        assertTrue(outcome is VideoServerFrameOutcome.GuestApprovalPrompted)
        val prompt = (outcome as VideoServerFrameOutcome.GuestApprovalPrompted).prompt
        assertEquals(V_APPROVAL, prompt.requestId)
        assertEquals(bytes.size.toLong(), prompt.sizeBytes)
        assertEquals(prompt, h.session.guestApproval.value)
        assertFalse(prompt.toString().contains(videoSha256Hex(bytes)))
        assertTrue(h.engine.opened.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())
        // Duplicate prompt frame is idempotent and bounded.
        val duplicate = h.session.onSocketText(videoApprovalFrame(bytes = bytes))
        assertTrue(duplicate is VideoServerFrameOutcome.GuestApprovalPrompted)

        // Network command never triggers mTLS approval I/O.
        val network = h.session.decideGuestApproval(
            V_APPROVAL,
            TransferApprovalDecision.APPROVE,
            TransferApprovalSource.NETWORK_COMMAND,
            V_T0,
        )
        assertEquals(
            VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL),
            network,
        )
        assertTrue(h.approvalTransport.requests.isEmpty())
        assertNotNull(h.session.guestApproval.value)

        val decided = h.session.decideGuestApproval(
            V_APPROVAL,
            TransferApprovalDecision.APPROVE,
            TransferApprovalSource.PHYSICAL_REMOTE,
            V_T0,
        )
        assertTrue(decided is VideoGuestApprovalOutcome.Submitted)
        decided as VideoGuestApprovalOutcome.Submitted
        assertEquals(V_APPROVAL, decided.requestId)
        assertEquals(TransferApprovalDecision.APPROVE, decided.decision)
        assertEquals(V_T0, decided.decidedAt)
        assertNull(h.session.guestApproval.value)
        assertTrue(h.engine.opened.isEmpty())
        val request = h.approvalTransport.requests.single()
        assertEquals(V_APPROVAL, request.requestId)
        assertEquals(
            "https://hub.example.test/v1/tv/transfers/approvals/$V_APPROVAL",
            request.endpoint.url,
        )
        assertFalse(request.endpoint.toString().contains("hub.example.test"))
        assertFalse(request.cancelSignal.isCancelled)

        // Matching ready for the approved exact digest is offered satisfied.
        val ready = h.session.onSocketText(
            videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share")
        )
        assertTrue(ready is VideoServerFrameOutcome.Offered)
        val offer = (ready as VideoServerFrameOutcome.Offered).outcome
        assertTrue(offer is VideoOfferOutcome.ReadyToPlay)
        assertEquals(VideoTransferReceiverPhase.READY_TO_PLAY, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.guestApprovalGranted)
        assertEquals(TransferRequesterRole.GUEST_SHARE, h.controller.state.value.requesterRole)
        assertTrue(h.engine.opened.isEmpty())
    }

    @Test
    fun guestReadyWithoutApprovalStaysBehindPhysicalGateAndRejectsPendingOrRejectedDigest() {
        val bytes = syntheticVideoBytes()
        run {
            val h = Harness()
            h.attach()
            val ready = h.session.onSocketText(
                videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share")
            )
            assertTrue(ready is VideoServerFrameOutcome.Offered)
            assertTrue(
                (ready as VideoServerFrameOutcome.Offered).outcome is VideoOfferOutcome.AwaitingGuestApproval,
            )
            assertEquals(
                VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_APPROVED),
                h.controller.playPending(V_T0),
            )
            assertTrue(h.engine.opened.isEmpty())
            // Only a local physical remote event can move past the gate.
            assertTrue(
                h.controller.approveGuest(
                    videoReceipt(bytes = bytes).transferId,
                    TransferApprovalSource.PHYSICAL_REMOTE,
                    V_T0,
                ) is VideoLocalApprovalOutcome.Approved,
            )
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame(bytes = bytes))
            assertRejected(
                h.session.onSocketText(
                    videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share")
                ),
                VideoTransferFailureCode.NOT_APPROVED,
            )
            assertEquals(VideoTransferReceiverPhase.IDLE, h.controller.state.value.phase)
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame(bytes = bytes))
            val rejected = h.session.decideGuestApproval(
                V_APPROVAL,
                TransferApprovalDecision.REJECT,
                TransferApprovalSource.PHYSICAL_REMOTE,
                V_T0,
            )
            assertTrue(rejected is VideoGuestApprovalOutcome.Submitted)
            assertEquals(
                VideoTransferFailureCode.GUEST_APPROVAL_REJECTED,
                (h.session.onSocketText(
                    videoReadyFrame(videoReceipt(bytes = bytes), role = "guest_share")
                ) as VideoServerFrameOutcome.Rejected).failure,
            )
        }
    }

    @Test
    fun approvalTransportFailureRetryExpiryAndStaleResultAfterDisconnect() {
        run {
            val h = Harness()
            h.attach()
            h.approvalTransport.handler = {
                TransferApprovalSubmitResult.Failed(TransferFailureCode.TRANSPORT_FAILURE)
            }
            h.session.onSocketText(videoApprovalFrame())
            val failed = h.session.decideGuestApproval(
                V_APPROVAL,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                V_T0,
            )
            assertEquals(
                VideoGuestApprovalOutcome.Failed(VideoTransferFailureCode.TRANSPORT_FAILURE),
                failed,
            )
            assertNotNull(h.session.guestApproval.value)
            h.approvalTransport.handler = ::approvalDecisionFor
            val retried = h.session.decideGuestApproval(
                V_APPROVAL,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                V_T0,
            )
            assertTrue(retried is VideoGuestApprovalOutcome.Submitted)
            assertNull(h.session.guestApproval.value)
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame())
            val expired = h.session.decideGuestApproval(
                V_APPROVAL,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                V_T0.plusSeconds(30),
            )
            assertTrue(expired is VideoGuestApprovalOutcome.Rejected)
            assertTrue(h.approvalTransport.requests.isEmpty())
            assertNull(h.session.guestApproval.value)
            assertFalse(h.session.tick(V_T0.plusSeconds(30)))
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame())
            lateinit var captured: io.github.davidrotner.masach.remote.transfers.TransferApprovalRequest
            h.approvalTransport.handler = { request ->
                captured = request
                h.session.onConnectionLost()
                TransferApprovalSubmitResult.Decided(
                    io.github.davidrotner.masach.remote.transfers.TransferApprovalDecisionResponse(
                        request.requestId,
                        request.decision,
                        V_T0,
                    )
                )
            }
            val stale = h.session.decideGuestApproval(
                V_APPROVAL,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                V_T0,
            )
            assertEquals(
                VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION),
                stale,
            )
            assertTrue(captured.cancelSignal.isCancelled)
            assertNull(h.session.guestApproval.value)
        }
    }

    @Test
    fun cleanupHooksStopPlaybackCancelApprovalSignalsAndExpirePrompts() {
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame())
            h.session.onConnectionLost()
            assertNull(h.session.guestApproval.value)
            assertRejected(
                h.session.onSocketText(videoReadyFrame()),
                VideoTransferFailureCode.STALE_SESSION,
            )
        }
        for ((reason, stop) in listOf(
            VideoTransferStopReason.PAIRING_REVOKED to { h: Harness -> h.session.onPairingRevoked() },
            VideoTransferStopReason.AUTHORIZATION_REVOKED to { h: Harness -> h.session.onAuthorizationRevoked() },
            VideoTransferStopReason.LIFECYCLE_STOP to { h: Harness -> h.session.onLifecycleStop() },
            VideoTransferStopReason.PHYSICAL_STOP to { h: Harness -> h.session.onPhysicalStop() },
        )) {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoReadyFrame())
            assertTrue(h.controller.playPending(V_T0) is VideoPlaybackStartOutcome.Opening)
            h.engine.emitTracks(validTracks())
            h.engine.emitFirstFrame()
            val plan = h.engine.opened.single().first
            assertTrue(stop(h))
            assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(reason, h.controller.state.value.stopReason)
            assertTrue(plan.cancelSignal.isCancelled)
            assertTrue(h.engine.stopCount >= 1)
            assertEquals(1, h.callbacks.stopped.size)
            assertEquals(reason, h.callbacks.stopped.single().second)
            assertFalse(h.controller.state.value.playing)
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoApprovalFrame())
            assertTrue(h.session.tick(V_T0.plusSeconds(30)))
            assertNull(h.session.guestApproval.value)
            assertTrue(h.approvalTransport.requests.isEmpty())
        }
        run {
            val h = Harness()
            h.attach()
            h.session.onSocketText(videoReadyFrame())
            h.controller.playPending(V_T0)
            h.session.onPairingRevoked()
            assertTrue(h.callbacks.stopped.any { it.second == VideoTransferStopReason.PAIRING_REVOKED })
        }
    }

    @Test
    fun repeatedOwnerReadyAfterStopRequiresFreshConnectionWhenConnectionDroppedOrOffersClean() {
        val h = Harness()
        h.attach()
        val first = videoReceipt(transferId = "transfer_video_00000001")
        val second = videoReceipt(transferId = "transfer_video_00000002")
        assertTrue(h.session.onSocketText(videoReadyFrame(first)) is VideoServerFrameOutcome.Offered)
        assertTrue(h.controller.playPending(V_T0) is VideoPlaybackStartOutcome.Opening)
        h.engine.emitTracks(validTracks())
        h.engine.emitFirstFrame()
        assertTrue(h.session.onPhysicalStop())
        // Re-offer after stop is a fresh generation and still needs real first frame.
        val again = h.session.onSocketText(videoReadyFrame(second))
        assertTrue(again is VideoServerFrameOutcome.Offered)
        assertTrue((again as VideoServerFrameOutcome.Offered).outcome is VideoOfferOutcome.ReadyToPlay)
        assertEquals(VideoTransferReceiverPhase.READY_TO_PLAY, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertEquals(1, h.callbacks.firstFrames.size)
    }

    @Test
    fun callbackFirstFrameAndEndedCarryTransferIdAndSafeValues() {
        val h = Harness()
        h.attach()
        val receipt = videoReceipt()
        h.session.onSocketText(videoReadyFrame(receipt))
        h.controller.playPending(V_T0)
        h.engine.emitTracks(validTracks())
        assertTrue(h.callbacks.firstFrames.isEmpty())
        h.clock.now = V_T0.plusSeconds(1)
        h.engine.emitFirstFrame()
        assertEquals(listOf(receipt.transferId), h.callbacks.firstFrames.map { it.transferId })
        assertEquals(V_T0.plusSeconds(1), h.callbacks.firstFrames.single().at)
        h.engine.emitEnded()
        assertEquals(listOf(receipt.transferId), h.callbacks.ended)
        assertFalse(h.controller.state.value.playing)
        assertTrue(h.callbacks.stopped.isEmpty())
    }
}
