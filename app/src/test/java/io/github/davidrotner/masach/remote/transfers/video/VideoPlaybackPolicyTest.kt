package io.github.davidrotner.masach.remote.transfers.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPlaybackPolicyTest {
    private fun assertInvalid(
        summary: VideoTrackSummary,
        expected: VideoTransferFailureCode,
    ) {
        val result = VideoPlaybackPolicy.validateTracks(summary)
        assertTrue("expected Invalid($expected), got $result", result is VideoTrackValidation.Invalid)
        assertEquals(expected, (result as VideoTrackValidation.Invalid).failure)
    }

    private val h264 = VideoTrackInfo(
        kind = VideoTrackKind.VIDEO,
        mimeType = "video/avc",
        width = 1_920,
        height = 1_080,
        frameRate = 30f,
    )

    @Test
    fun acceptsH264Aac1080p30SdrAndVideoOnlyPortrait() {
        assertEquals(
            VideoTrackValidation.Valid,
            VideoPlaybackPolicy.validateTracks(validTracks()),
        )
        assertEquals(
            VideoTrackValidation.Valid,
            VideoPlaybackPolicy.validateTracks(validTracks(withAudio = false)),
        )
        assertEquals(
            VideoTrackValidation.Valid,
            VideoPlaybackPolicy.validateTracks(validTracks(width = 1_080, height = 1_920)),
        )
        assertEquals(
            VideoTrackValidation.Valid,
            VideoPlaybackPolicy.validateTracks(
                VideoTrackSummary(
                    listOf(h264.copy(width = 640, height = 480, frameRate = null)),
                )
            ),
        )
    }

    @Test
    fun rejectsUnsupportedCodecsTracksDrmHdrAndDimensions() {
        assertInvalid(validTracks().copyWithVideo(h264.copy(mimeType = "video/hevc")), VideoTransferFailureCode.UNSUPPORTED_CODEC)
        assertInvalid(validTracks().copyWithVideo(h264.copy(mimeType = null)), VideoTransferFailureCode.UNSUPPORTED_CODEC)
        assertInvalid(validTracks().copyWithVideo(h264.copy(decoderSupported = false)), VideoTransferFailureCode.UNSUPPORTED_CODEC)
        assertInvalid(
            VideoTrackSummary(
                listOf(
                    h264,
                    VideoTrackInfo(VideoTrackKind.AUDIO, mimeType = "audio/mpeg"),
                )
            ),
            VideoTransferFailureCode.UNSUPPORTED_CODEC,
        )
        assertInvalid(validTracks().copyWithExtraAudio(), VideoTransferFailureCode.UNSUPPORTED_TRACKS)
        assertInvalid(
            VideoTrackSummary(listOf(h264, VideoTrackInfo(VideoTrackKind.AUDIO, "audio/mp4a-latm"), VideoTrackInfo(VideoTrackKind.OTHER, "text/vtt"))),
            VideoTransferFailureCode.UNSUPPORTED_TRACKS,
        )
        assertInvalid(VideoTrackSummary(listOf(h264, h264.copy(width = 640, height = 480))), VideoTransferFailureCode.UNSUPPORTED_TRACKS)
        assertInvalid(VideoTrackSummary(emptyList()), VideoTransferFailureCode.UNSUPPORTED_TRACKS)
        assertInvalid(validTracks().copyWithVideo(h264.copy(drmProtected = true)), VideoTransferFailureCode.DRM_NOT_ALLOWED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(hdr = true)), VideoTransferFailureCode.HDR_NOT_ALLOWED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(width = 1_920, height = 1_200)), VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(width = 3_840, height = 2_160)), VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(frameRate = 31f)), VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(frameRate = Float.NaN)), VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        assertInvalid(validTracks().copyWithVideo(h264.copy(width = null)), VideoTransferFailureCode.INVALID_DIMENSIONS)
        assertInvalid(validTracks().copyWithVideo(h264.copy(height = 0)), VideoTransferFailureCode.INVALID_DIMENSIONS)
    }

    @Test
    fun videoSizeValidationIsOrientationAwareAndBounded() {
        assertEquals(VideoTrackValidation.Valid, VideoPlaybackPolicy.validateVideoSize(1_920, 1_080))
        assertEquals(VideoTrackValidation.Valid, VideoPlaybackPolicy.validateVideoSize(1_080, 1_920))
        assertEquals(
            VideoTrackValidation.Invalid(VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED),
            VideoPlaybackPolicy.validateVideoSize(1_920, 1_200),
        )
        assertEquals(
            VideoTrackValidation.Invalid(VideoTransferFailureCode.INVALID_DIMENSIONS),
            VideoPlaybackPolicy.validateVideoSize(0, 1_080),
        )
    }

    private fun VideoTrackSummary.copyWithVideo(video: VideoTrackInfo): VideoTrackSummary =
        VideoTrackSummary(tracks.map { if (it.kind == VideoTrackKind.VIDEO) video else it })

    private fun VideoTrackSummary.copyWithExtraAudio(): VideoTrackSummary =
        VideoTrackSummary(
            tracks + VideoTrackInfo(VideoTrackKind.AUDIO, "audio/mp4a-latm"),
        )
}
