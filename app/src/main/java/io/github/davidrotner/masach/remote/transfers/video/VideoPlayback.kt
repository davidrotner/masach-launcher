package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferCancelSignal
import java.time.Instant

/**
 * Immutable playback plan handed to the Media3 engine. It binds the exact
 * paired-hub endpoint, verified receipt and shared cancel signal for this
 * playback generation; the engine may only read this object's fixed range
 * source and never constructs a public/default URL data source.
 */
data class VideoPlaybackPlan(
    val transferId: String,
    val endpoint: VideoTransferContentEndpoint,
    val receipt: VideoTransferReceipt,
    val cancelSignal: TransferCancelSignal = TransferCancelSignal(),
) {
    init {
        require(VideoTransferContract.isOpaqueId(transferId)) { "transferId" }
        require(receipt.transferId == transferId) { "receipt_transfer_mismatch" }
        require(endpoint.transferId == transferId) { "endpoint_transfer_mismatch" }
        require(receipt.mediaType == VideoTransferMediaType.MP4) { "unsupported_media_type" }
    }

    override fun toString(): String =
        "VideoPlaybackPlan(transferId=$transferId,redacted)"
}

enum class VideoTrackKind {
    VIDEO,
    AUDIO,
    OTHER,
}

/**
 * Platform-neutral track summary mapped from Media3 Tracks for testable
 * fail-closed codec/limits enforcement before any first frame is reported.
 */
data class VideoTrackInfo(
    val kind: VideoTrackKind,
    val mimeType: String?,
    val width: Int? = null,
    val height: Int? = null,
    val frameRate: Float? = null,
    val hdr: Boolean = false,
    val drmProtected: Boolean = false,
    val decoderSupported: Boolean = true,
) {
    override fun toString(): String =
        "VideoTrackInfo(kind=$kind,mime=${mimeType ?: "none"},width=$width,height=$height," +
            "frameRate=$frameRate,hdr=$hdr,drm=$drmProtected,decoder=$decoderSupported)"
}

data class VideoTrackSummary(val tracks: List<VideoTrackInfo>)

sealed interface VideoTrackValidation {
    data object Valid : VideoTrackValidation
    data class Invalid(val failure: VideoTransferFailureCode) : VideoTrackValidation
}

/**
 * Receiver-side policy matching the hub's accepted video boundary:
 * one H.264/AVC video track (optionally one AAC audio track), orientation-aware
 * <=1920x1080, <=30 fps, SDR, no DRM and no extra/subtitle/data tracks.
 */
object VideoPlaybackPolicy {
    private const val H264_MIME = "video/avc"
    private const val AAC_MIME = "audio/mp4a-latm"
    private const val MAX_FPS_TOLERANCE = 0.01f

    fun validateTracks(summary: VideoTrackSummary): VideoTrackValidation {
        val videos = summary.tracks.filter { it.kind == VideoTrackKind.VIDEO }
        val audios = summary.tracks.filter { it.kind == VideoTrackKind.AUDIO }
        val others = summary.tracks.filter { it.kind == VideoTrackKind.OTHER }
        if (others.isNotEmpty()) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_TRACKS)
        }
        if (videos.size != 1 || audios.size > 1) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_TRACKS)
        }
        val video = videos.single()
        if (video.drmProtected || audios.any { it.drmProtected }) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.DRM_NOT_ALLOWED)
        }
        if (!video.decoderSupported || audios.any { !it.decoderSupported }) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CODEC)
        }
        if (video.mimeType != H264_MIME) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CODEC)
        }
        if (video.hdr) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.HDR_NOT_ALLOWED)
        }
        val width = video.width
        val height = video.height
        if (width == null || height == null || width < 1 || height < 1) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.INVALID_DIMENSIONS)
        }
        if (maxOf(width, height) > VideoTransferContract.VIDEO_MAX_LONG_SIDE ||
            minOf(width, height) > VideoTransferContract.VIDEO_MAX_SHORT_SIDE
        ) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        }
        val frameRate = video.frameRate
        if (frameRate != null) {
            if (!frameRate.isFinite() || frameRate <= 0f ||
                frameRate > VideoTransferContract.VIDEO_MAX_FPS.toFloat() + MAX_FPS_TOLERANCE
            ) {
                return VideoTrackValidation.Invalid(VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
            }
        }
        for (audio in audios) {
            if (audio.mimeType != AAC_MIME) {
                return VideoTrackValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CODEC)
            }
        }
        return VideoTrackValidation.Valid
    }

    fun validateVideoSize(width: Int, height: Int): VideoTrackValidation {
        if (width < 1 || height < 1) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.INVALID_DIMENSIONS)
        }
        if (maxOf(width, height) > VideoTransferContract.VIDEO_MAX_LONG_SIDE ||
            minOf(width, height) > VideoTransferContract.VIDEO_MAX_SHORT_SIDE
        ) {
            return VideoTrackValidation.Invalid(VideoTransferFailureCode.VIDEO_LIMITS_EXCEEDED)
        }
        return VideoTrackValidation.Valid
    }
}

/** Callbacks from the platform player; only first-frame marks PLAYING. */
interface VideoPlaybackListener {
    fun onTracksChanged(summary: VideoTrackSummary)
    fun onVideoSizeChanged(width: Int, height: Int)
    fun onDurationChanged(durationMs: Long)
    fun onFirstFrameRendered()
    fun onPlaybackEnded()
    fun onPlayerError(failure: VideoTransferFailureCode)
}

interface VideoPlaybackEngine {
    fun setListener(listener: VideoPlaybackListener?)
    fun open(plan: VideoPlaybackPlan, playWhenReady: Boolean)
    fun play()
    fun pause()
    fun stop()
    fun seekTo(positionMs: Long)
    fun currentPositionMs(): Long
    fun durationMs(): Long
}

/**
 * Exact Home/runtime hooks for video playback lifecycle. Callbacks are invoked
 * outside controller locks, only for the current generation, and carry no URL,
 * media bytes or digest. Shared runtime must report firstFrame to the
 * coordinator/socket playback state (only after this callback), and report
 * ended/failed/stopped so the hub can clean up target video temp bytes.
 */
interface VideoTransferPlaybackCallbacks {
    fun onFirstFrame(transferId: String, at: Instant) {}
    fun onEnded(transferId: String) {}
    fun onStopped(transferId: String?, reason: VideoTransferStopReason) {}
    fun onFailed(transferId: String?, failure: VideoTransferFailureCode) {}
}
