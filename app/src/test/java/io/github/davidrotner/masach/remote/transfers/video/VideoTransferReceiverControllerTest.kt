package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoTransferReceiverControllerTest {
    private class Harness(
        val binding: io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding = videoBinding(),
        val clock: VideoTestClock = VideoTestClock(V_T0),
    ) {
        val engine = FakeVideoPlaybackEngine()
        val callbacks = RecordingVideoCallbacks()
        val controller = VideoTransferReceiverController(binding, engine, clock, callbacks)

        fun offerOwner(
            receipt: VideoTransferReceipt = videoReceipt(),
            now: Instant = clock.now,
        ): VideoOfferOutcome = controller.offer(videoIncoming(receipt), now)

        fun openReadyOwner(
            receipt: VideoTransferReceipt = videoReceipt(),
        ) {
            assertTrue(offerOwner(receipt) is VideoOfferOutcome.ReadyToPlay)
            assertTrue(controller.playPending(clock.now) is VideoPlaybackStartOutcome.Opening)
            engine.emitTracks(validTracks())
        }
    }

    @Test
    fun offerOnlyPreparesAndPlayPendingOpensExactBoundEndpointWithoutFullDownload() {
        val h = Harness()
        val receipt = videoReceipt()
        val offered = h.offerOwner(receipt)
        assertEquals(
            VideoOfferOutcome.ReadyToPlay(
                receipt.transferId,
                VideoTransferMediaType.MP4,
                receipt.sizeBytes,
                V_T0.plusSeconds(900),
            ),
            offered,
        )
        assertEquals(VideoTransferReceiverPhase.READY_TO_PLAY, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertFalse(h.controller.state.value.firstFrameRendered)
        assertTrue(h.engine.opened.isEmpty())
        val guestHarness = Harness()
        guestHarness.controller.offer(
            videoIncoming(
                receipt,
                role = io.github.davidrotner.masach.remote.transfers.TransferRequesterRole.GUEST_SHARE,
            ),
            V_T0,
        )
        assertEquals(
            VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_APPROVED),
            guestHarness.controller.playPending(V_T0),
        )
        assertTrue(h.engine.opened.isEmpty())

        val started = h.controller.playPending(V_T0)
        assertEquals(VideoPlaybackStartOutcome.Opening(receipt.transferId), started)
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertFalse(h.callbacks.firstFrames.isNotEmpty())
        val (plan, playWhenReady, listener) = h.engine.opened.single()
        assertEquals(receipt.transferId, plan.transferId)
        assertEquals(receipt, plan.receipt)
        assertEquals(
            "https://hub.example.test/v1/transfers/${receipt.transferId}/content",
            plan.endpoint.url,
        )
        assertTrue(playWhenReady)
        assertNotNull(listener)
        assertFalse(plan.toString().contains("hub.example.test"))
        assertFalse(plan.toString().contains(receipt.sha256))
    }

    @Test
    fun firstFrameOnlyReportsPlayingAndCallbacksAreOncePerGeneration() {
        val h = Harness()
        h.openReadyOwner()
        val stateOpening = h.controller.state.value
        assertEquals(VideoTransferReceiverPhase.OPENING, stateOpening.phase)
        assertFalse(stateOpening.playing)
        assertFalse(stateOpening.firstFrameRendered)
        assertEquals(0, h.callbacks.firstFrames.size)
        // Kind-of flags must stay false until Media3's real first frame.
        h.engine.emitVideoSize(640, 480)
        h.engine.emitDuration(12_000)
        assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertEquals(640, h.controller.state.value.videoWidth)
        assertEquals(480, h.controller.state.value.videoHeight)
        assertEquals(12_000L, h.controller.state.value.durationMs)

        h.clock.now = V_T0.plusSeconds(2)
        h.engine.emitFirstFrame()
        val playing = h.controller.state.value
        assertEquals(VideoTransferReceiverPhase.PLAYING, playing.phase)
        assertTrue(playing.playing)
        assertTrue(playing.firstFrameRendered)
        assertEquals(1, h.callbacks.firstFrames.size)
        assertEquals(receiptId(), h.callbacks.firstFrames.single().transferId)
        assertEquals(h.clock.now, h.callbacks.firstFrames.single().at)

        // Duplicate/stale first-frame callbacks never re-emit or change truth.
        h.engine.emitFirstFrame()
        assertEquals(1, h.callbacks.firstFrames.size)
        assertTrue(h.controller.pause())
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        h.engine.emitFirstFrame()
        assertEquals(1, h.callbacks.firstFrames.size)
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        assertTrue(h.controller.play(h.clock.now))
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.playing)
        assertTrue(h.engine.playCount >= 1)

        h.engine.emitEnded()
        assertEquals(VideoTransferReceiverPhase.ENDED, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.playing)
        assertEquals(listOf(receiptId()), h.callbacks.ended)
        assertTrue(h.controller.stopPhysical())
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
        assertEquals(VideoTransferStopReason.PHYSICAL_STOP, h.controller.state.value.stopReason)
        assertEquals(listOf(receiptId() to VideoTransferStopReason.PHYSICAL_STOP), h.callbacks.stopped)
        assertTrue(h.engine.stopCount >= 1)
        // Stale callbacks after stop are ignored.
        h.engine.emitFirstFrame()
        h.engine.emitError(VideoTransferFailureCode.UNAUTHORIZED)
        h.engine.emitEnded()
        assertEquals(1, h.callbacks.firstFrames.size)
        assertEquals(1, h.callbacks.ended.size)
        assertTrue(h.callbacks.failed.isEmpty())
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
    }

    @Test
    fun pauseBeforeFirstFrameResumesAsOpeningUntilRealFirstFrame() {
        val h = Harness()
        assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
        assertTrue(h.controller.playPending(V_T0) is VideoPlaybackStartOutcome.Opening)
        h.engine.emitTracks(validTracks())
        assertTrue(h.controller.pause())
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        assertFalse(h.controller.state.value.firstFrameRendered)
        h.engine.emitFirstFrame()
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.firstFrameRendered)
        assertFalse(h.controller.state.value.playing)
        assertEquals(1, h.callbacks.firstFrames.size)
        assertTrue(h.controller.play(h.clock.now))
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.playing)
    }

    @Test
    fun rejectsInvalidBindingCertificateDeadlineAndBusyWithoutEngineWork() {
        val h = Harness()
        assertEquals(
            VideoOfferOutcome.Rejected(VideoTransferFailureCode.ROOM_MISMATCH),
            h.controller.offer(videoIncoming(videoReceipt(), roomId = "room_other_000001"), V_T0),
        )
        assertEquals(
            VideoOfferOutcome.Rejected(VideoTransferFailureCode.TARGET_DEVICE_MISMATCH),
            h.controller.offer(
                videoIncoming(videoReceipt(targetDeviceId = "dev_other_tv_000001")),
                V_T0,
            ),
        )
        val expiredCert = videoBinding(
            notBefore = V_T0.minusSeconds(7_200),
            notAfter = V_T0.minusSeconds(1),
        )
        val expiredCertController = VideoTransferReceiverController(expiredCert, FakeVideoPlaybackEngine(), h.clock)
        assertEquals(
            VideoOfferOutcome.Rejected(VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID),
            expiredCertController.offer(videoIncoming(videoReceipt()), V_T0),
        )
        val expiredReceipt = videoReceipt(
            readyAt = V_T0.minusSeconds(1_000),
            expiresAt = V_T0.minusSeconds(100),
        )
        assertEquals(
            VideoOfferOutcome.Rejected(VideoTransferFailureCode.TRANSFER_EXPIRED),
            h.controller.offer(videoIncoming(expiredReceipt), V_T0),
        )
        assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
        assertEquals(
            VideoOfferOutcome.Rejected(VideoTransferFailureCode.BUSY),
            h.offerOwner(),
        )
        assertTrue(h.engine.opened.isEmpty())
    }

    @Test
    fun guestRequiresPhysicalLocalApprovalAndRejectsNetworkCommand() {
        val h = Harness()
        val receipt = videoReceipt()
        val guest = videoIncoming(receipt, role = io.github.davidrotner.masach.remote.transfers.TransferRequesterRole.GUEST_SHARE)
        val offered = h.controller.offer(guest, V_T0)
        assertTrue(offered is VideoOfferOutcome.AwaitingGuestApproval)
        assertEquals(VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.needsGuestApproval)
        assertEquals(
            VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_APPROVED),
            h.controller.playPending(V_T0),
        )
        assertTrue(h.engine.opened.isEmpty())
        assertEquals(
            VideoLocalApprovalOutcome.Rejected(VideoTransferFailureCode.GUEST_APPROVAL_MISMATCH),
            h.controller.approveGuest("transfer_other_00000001", TransferApprovalSource.PHYSICAL_REMOTE, V_T0),
        )
        assertEquals(
            VideoLocalApprovalOutcome.Rejected(VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL),
            h.controller.approveGuest(receipt.transferId, TransferApprovalSource.NETWORK_COMMAND, V_T0),
        )
        assertEquals(
            VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_APPROVED),
            h.controller.playPending(V_T0),
        )
        assertTrue(h.engine.opened.isEmpty())

        assertEquals(
            VideoLocalApprovalOutcome.Approved(receipt.transferId),
            h.controller.approveGuest(receipt.transferId, TransferApprovalSource.PHYSICAL_REMOTE, V_T0),
        )
        assertEquals(VideoTransferReceiverPhase.READY_TO_PLAY, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.guestApprovalGranted)
        assertEquals(
            VideoLocalApprovalOutcome.Rejected(VideoTransferFailureCode.GUEST_APPROVAL_MISMATCH),
            h.controller.approveGuest(receipt.transferId, TransferApprovalSource.PHYSICAL_REMOTE, V_T0),
        )
        assertTrue(h.controller.playPending(V_T0) is VideoPlaybackStartOutcome.Opening)
        assertTrue(h.engine.opened.isNotEmpty())
    }

    @Test
    fun guestRejectionStopsWithoutEngineAndSupportsReset() {
        val h = Harness()
        val receipt = videoReceipt()
        h.controller.offer(
            videoIncoming(receipt, role = io.github.davidrotner.masach.remote.transfers.TransferRequesterRole.GUEST_SHARE),
            V_T0,
        )
        assertFalse(h.controller.rejectGuest("transfer_other_00000001"))
        assertTrue(h.controller.rejectGuest(receipt.transferId))
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
        assertEquals(VideoTransferStopReason.GUEST_REJECTED, h.controller.state.value.stopReason)
        assertTrue(h.engine.opened.isEmpty())
        assertTrue(h.controller.resetTerminal())
        assertEquals(VideoTransferReceiverPhase.IDLE, h.controller.state.value.phase)
    }

    @Test
    fun tracksPolicyAndFirstFrameFailClosedBeforeAnyFalsePlaying() {
        run {
            val h = Harness()
            assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
            h.controller.playPending(V_T0)
            // First frame before tracks policy acceptance is not trusting the player.
            h.engine.emitFirstFrame()
            assertEquals(VideoTransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(VideoTransferFailureCode.UNSUPPORTED_TRACKS, h.controller.state.value.failure)
            assertFalse(h.controller.state.value.playing)
            assertTrue(h.callbacks.firstFrames.isEmpty())
            assertEquals(
                listOf<Pair<String?, VideoTransferFailureCode>>(receiptId() to VideoTransferFailureCode.UNSUPPORTED_TRACKS),
                h.callbacks.failed,
            )
            assertTrue(h.engine.stopCount >= 1)
        }
        for ((tracks, failure) in listOf(
            VideoTrackSummary(
                listOf(
                    VideoTrackInfo(VideoTrackKind.VIDEO, "video/hevc", 1_920, 1_080, 30f),
                )
            ) to VideoTransferFailureCode.UNSUPPORTED_CODEC,
            validTracks(width = 1_920, height = 1_200) to VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED,
            validTracks(frameRate = 31f) to VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED,
            validTracks().copyWithVideoHdr() to VideoTransferFailureCode.HDR_NOT_ALLOWED,
            validTracks().copyWithVideoDrm() to VideoTransferFailureCode.DRM_NOT_ALLOWED,
        )) {
            val h = Harness()
            h.openReadyWithTracks(tracks)
            assertEquals(VideoTransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(failure, h.controller.state.value.failure)
            assertFalse(h.controller.state.value.playing)
            assertTrue(h.engine.stopCount >= 1)
            assertEquals(1, h.callbacks.failed.size)
        }
        run {
            val h = Harness()
            assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
            h.controller.playPending(V_T0)
            h.engine.emitTracks(validTracks())
            h.engine.emitVideoSize(1_920, 1_200)
            assertEquals(VideoTransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED, h.controller.state.value.failure)
            assertFalse(h.controller.state.value.playing)
            assertTrue(h.engine.stopCount >= 1)
        }
    }

    @Test
    fun playerAndAuthErrorsStopEngineAndCallbacksAndIgnoreStaleGenerations() {
        for ((code, expected) in listOf(
            VideoTransferFailureCode.UNAUTHORIZED to VideoTransferFailureCode.UNAUTHORIZED,
            VideoTransferFailureCode.FORBIDDEN to VideoTransferFailureCode.FORBIDDEN,
            VideoTransferFailureCode.TLS_VERIFICATION_FAILED to VideoTransferFailureCode.TLS_VERIFICATION_FAILED,
            VideoTransferFailureCode.TRANSPORT_FAILURE to VideoTransferFailureCode.TRANSPORT_FAILURE,
            VideoTransferFailureCode.UNSUPPORTED_CODEC to VideoTransferFailureCode.UNSUPPORTED_CODEC,
        )) {
            val h = Harness()
            h.openReadyOwner()
            h.engine.emitFirstFrame()
            assertTrue(h.controller.state.value.playing)
            val stopsBefore = h.engine.stopCount
            h.engine.emitError(code)
            assertEquals(VideoTransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(expected, h.controller.state.value.failure)
            assertFalse(h.controller.state.value.playing)
            assertTrue(h.engine.stopCount > stopsBefore)
            assertEquals(listOf<Pair<String?, VideoTransferFailureCode>>(receiptId() to expected), h.callbacks.failed)
        }
        run {
            val h = Harness()
            assertTrue(h.offerOwner(videoReceipt(transferId = "transfer_video_00000002")) is VideoOfferOutcome.ReadyToPlay)
            h.controller.playPending(V_T0)
            val firstListener = h.engine.attachedListener
            h.controller.stopPhysical()
            assertTrue(h.offerOwner(videoReceipt(transferId = "transfer_video_00000003")) is VideoOfferOutcome.ReadyToPlay)
            h.controller.playPending(V_T0)
            val stopsBefore = h.engine.stopCount
            // Simulate a stale error from the previous failed generation/listener.
            firstListener?.onPlayerError(VideoTransferFailureCode.UNAUTHORIZED)
            assertTrue(h.engine.stopCount == stopsBefore)
            assertEquals(VideoTransferReceiverPhase.OPENING, h.controller.state.value.phase)
            assertTrue(h.callbacks.failed.none { it.second == VideoTransferFailureCode.UNAUTHORIZED })
        }
        run {
            val h = Harness()
            assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
            h.engine.throwOnOpen = IllegalStateException("synthetic")
            assertEquals(
                VideoPlaybackStartOutcome.Failed(VideoTransferFailureCode.PLAYER_ERROR),
                h.controller.playPending(V_T0),
            )
            assertEquals(VideoTransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(VideoTransferFailureCode.PLAYER_ERROR, h.controller.state.value.failure)
            assertTrue(h.engine.stopCount >= 1)
        }
    }

    @Test
    fun stopHooksCancelSignalStopEngineAndCallbacksOnce() {
        for ((reason, stop) in listOf(
            VideoTransferStopReason.CONNECTION_LOST to { c: VideoTransferReceiverController -> c.onConnectionLost() },
            VideoTransferStopReason.PAIRING_REVOKED to { c: VideoTransferReceiverController -> c.onPairingRevoked() },
            VideoTransferStopReason.AUTHORIZATION_REVOKED to { c: VideoTransferReceiverController -> c.onAuthorizationRevoked() },
            VideoTransferStopReason.LIFECYCLE_STOP to { c: VideoTransferReceiverController -> c.onLifecycleStop() },
        )) {
            val h = Harness()
            h.openReadyOwner()
            val plan = h.engine.opened.single().first
            assertFalse(plan.cancelSignal.isCancelled)
            assertTrue(stop(h.controller))
            assertTrue(plan.cancelSignal.isCancelled)
            assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(reason, h.controller.state.value.stopReason)
            assertTrue(h.engine.stopCount >= 1)
            assertEquals(1, h.callbacks.stopped.size)
            assertEquals(reason, h.callbacks.stopped.single().second)
            assertFalse(stop(h.controller))
        }
    }

    @Test
    fun tickEnforcesDeadlineAndCertificateExpiryAndStopsActivePlayback() {
        run {
            val h = Harness()
            h.openReadyOwner()
            h.engine.emitFirstFrame()
            h.clock.now = V_T0.plusSeconds(900)
            assertTrue(h.controller.tick(h.clock.now))
            assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(VideoTransferStopReason.EXPIRED, h.controller.state.value.stopReason)
        }
        run {
            val h = Harness(
                binding = videoBinding(
                    notBefore = V_T0,
                    notAfter = V_T0.plusSeconds(60),
                ),
            )
            h.openReadyOwner()
            h.engine.emitFirstFrame()
            h.clock.now = V_T0.plusSeconds(60)
            assertTrue(h.controller.tick(h.clock.now))
            assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(VideoTransferStopReason.IDENTITY_EXPIRED, h.controller.state.value.stopReason)
        }
        run {
            val h = Harness()
            assertEquals(VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_READY), h.controller.playPending(V_T0))
            assertTrue(h.offerOwner() is VideoOfferOutcome.ReadyToPlay)
            h.clock.now = V_T0.plusSeconds(900)
            assertEquals(
                VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.TRANSFER_EXPIRED),
                h.controller.playPending(h.clock.now),
            )
            assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(VideoTransferStopReason.EXPIRED, h.controller.state.value.stopReason)
        }
    }

    @Test
    fun seekRepeatedForwardBackIsClampedAndRemoteKeysMapToController() {
        val h = Harness()
        h.openReadyOwner()
        h.engine.emitDuration(30_000)
        h.engine.emitFirstFrame()
        h.engine.positionMs = 5_000
        assertTrue(h.controller.seekBack())
        assertEquals(0L, h.engine.seeks.last())
        assertEquals(0L, h.controller.state.value.positionMs)
        h.engine.positionMs = 29_000
        assertTrue(h.controller.seekForward())
        assertEquals(30_000L, h.engine.seeks.last())
        assertEquals(30_000L, h.controller.state.value.positionMs)
        h.engine.positionMs = 15_000
        assertTrue(h.controller.seekBy(-2_000))
        assertEquals(13_000L, h.engine.seeks.last())
        assertEquals(13_000L, h.controller.state.value.positionMs)
        // Repeated seeks are allowed and each issues an engine seek.
        assertTrue(h.controller.seekBy(4_000))
        assertEquals(17_000L, h.engine.seeks.last())

        assertTrue(h.controller.handleRemoteKey(VideoRemoteKey.PLAY_PAUSE, V_T0))
        assertEquals(VideoTransferReceiverPhase.PAUSED, h.controller.state.value.phase)
        assertTrue(h.controller.handleRemoteKey(VideoRemoteKey.PLAY_PAUSE, V_T0))
        assertEquals(VideoTransferReceiverPhase.PLAYING, h.controller.state.value.phase)
        assertTrue(h.controller.handleRemoteKey(VideoRemoteKey.SEEK_FORWARD))
        assertTrue(h.controller.handleRemoteKey(VideoRemoteKey.STOP))
        assertEquals(VideoTransferReceiverPhase.STOPPED, h.controller.state.value.phase)
    }

    private fun Harness.openReadyWithTracks(tracks: VideoTrackSummary) {
        assertTrue(offerOwner() is VideoOfferOutcome.ReadyToPlay)
        assertTrue(controller.playPending(V_T0) is VideoPlaybackStartOutcome.Opening)
        engine.emitTracks(tracks)
    }

    private fun VideoTrackSummary.copyWithVideoHdr(): VideoTrackSummary =
        VideoTrackSummary(tracks.map { if (it.kind == VideoTrackKind.VIDEO) it.copy(hdr = true) else it })

    private fun VideoTrackSummary.copyWithVideoDrm(): VideoTrackSummary =
        VideoTrackSummary(tracks.map { if (it.kind == VideoTrackKind.VIDEO) it.copy(drmProtected = true) else it })

    private fun receiptId(): String = "transfer_video_00000001"
}
