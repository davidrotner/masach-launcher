package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.socket.TvPlaybackState
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackReportingTest {
    @Test
    fun everyVideoFailureMapsToClosedSafeLinkFailureCode() {
        for (failure in VideoTransferFailureCode.values()) {
            val code = safeVideoPlaybackErrorCode(failure)
            assertTrue("$failure -> $code not allowed", code in TvPlaybackState.LINK_FAILURE_CODES)
        }
        assertTrue(safeVideoPlaybackErrorCode(null) in TvPlaybackState.LINK_FAILURE_CODES)
    }

    @Test
    fun specificFailureCategoriesStayTruthfulAndDataFree() {
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.UNSUPPORTED_CODEC) ==
                "player_unsupported_format",
        )
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.UNAUTHORIZED) == "forbidden_target",
        )
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.NOT_APPROVED) == "approval_rejected",
        )
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.TRANSFER_EXPIRED) == "approval_expired",
        )
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.TRANSPORT_FAILURE) == "network_unavailable",
        )
        assertTrue(
            safeVideoPlaybackErrorCode(VideoTransferFailureCode.PLAYER_ERROR) == "device_busy",
        )
    }

    @Test
    fun stopOutcomesAreClosedStrings() {
        val values = VideoTransferStopReason.values().map(::videoStoppedOutcome) + videoStoppedOutcome(null)
        assertTrue(values.all { it.matches(Regex("^[a-z_]+$")) })
        assertTrue(values.toSet().size == values.size)
    }
}
