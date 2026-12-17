@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.davidrotner.masach.remote.transfers.video

import android.content.Context
import android.graphics.Color
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManager
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import java.io.IOException
import java.time.Clock
import kotlinx.coroutines.flow.StateFlow

/**
 * Media3 DataSource over the authenticated private-hub MP4 range transport.
 * It never uses DefaultHttpDataSource/DefaultDataSource or public URL policy:
 * the only permitted request is the exact bound endpoint/size range from the
 * playback plan, streamed directly without buffering the whole file.
 */
internal class VideoHubRangeDataSource(
    private val plan: VideoPlaybackPlan,
    private val transport: VideoRangeTransport,
    private val clock: Clock,
) : BaseDataSource(false) {
    private var uri: Uri? = null
    private var opened: VideoOpenedRange? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()
    private var started = false

    override fun open(dataSpec: DataSpec): Long {
        close()
        transferInitializing(dataSpec)
        val expected = plan.endpoint
        if (dataSpec.uri.toString() != expected.url ||
            expected.transferId != plan.receipt.transferId
        ) {
            throw VideoTransferDataException(VideoTransferFailureCode.ENDPOINT_REJECTED)
        }
        val calculation = VideoRangeCalculator.calculate(
            sizeBytes = plan.receipt.sizeBytes,
            position = dataSpec.position,
            length = dataSpec.length,
        )
        val valid = when (calculation) {
            is VideoRangeCalculation.Invalid -> throw VideoTransferDataException(calculation.failure)
            is VideoRangeCalculation.Valid -> calculation
        }
        val request = VideoRangeRequest(
            transferId = plan.receipt.transferId,
            endpoint = expected,
            totalBytes = plan.receipt.sizeBytes,
            start = valid.start,
            endInclusive = valid.endInclusive,
            cancelSignal = plan.cancelSignal,
        )
        val range = try {
            VideoRangeStreamOpener(transport).open(request)
        } catch (error: VideoTransferDataException) {
            throw error
        } catch (_: Throwable) {
            throw VideoTransferDataException(VideoTransferFailureCode.TRANSPORT_FAILURE)
        }
        opened = range
        uri = dataSpec.uri
        responseHeaders = range.headers
        started = true
        transferStarted(dataSpec)
        return range.contentLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        val range = opened ?: return C.RESULT_END_OF_INPUT
        val count = try {
            range.read(buffer, offset, length)
        } catch (error: VideoTransferDataException) {
            throw error
        } catch (_: IOException) {
            if (plan.cancelSignal.isCancelled) {
                throw VideoTransferDataException(VideoTransferFailureCode.CANCELLED)
            }
            throw VideoTransferDataException(VideoTransferFailureCode.TRANSPORT_FAILURE)
        }
        if (count > 0) bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    @Suppress("UnstableApiUsage")
    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun close() {
        val range = opened
        opened = null
        uri = null
        responseHeaders = emptyMap()
        if (range != null) {
            try {
                range.close()
            } finally {
                if (started) {
                    started = false
                    transferEnded()
                }
            }
        } else if (started) {
            started = false
            transferEnded()
        }
    }

    class Factory(
        private val plan: VideoPlaybackPlan,
        private val transport: VideoRangeTransport,
        private val clock: Clock,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            VideoHubRangeDataSource(plan, transport, clock)
    }
}

/**
 * Media3 ExoPlayer engine for verified uploaded MP4 videos. It accepts only a
 * [VideoPlaybackPlan] (never an arbitrary URL), creates a
 * ProgressiveMediaSource backed exclusively by [VideoHubRangeDataSource],
 * rejects DRM, maps tracks/sizes to the receiver policy and reports only real
 * rendered-first-frame/duration/ended/error callbacks.
 */
internal class AndroidMedia3VideoEngine(
    context: Context,
    identity: TvClientIdentity,
    private val binding: TransferReceiverBinding,
    private val clock: Clock,
    private val transport: VideoRangeTransport = OkHttpVideoRangeTransport(identity, clock),
) : VideoPlaybackEngine {
    private val appContext = context.applicationContext
    private var listener: VideoPlaybackListener? = null
    private var playerView: PlayerView? = null
    private var exoPlayer: ExoPlayer? = null

    override fun setListener(listener: VideoPlaybackListener?) {
        this.listener = listener
    }

    override fun open(plan: VideoPlaybackPlan, playWhenReady: Boolean) {
        stop()
        val expectedEndpoint = try {
            VideoTransferContentEndpoint.fromBinding(binding, plan.receipt.transferId)
        } catch (_: Exception) {
            null
        }
        if (plan.endpoint.transferId != plan.receipt.transferId ||
            plan.receipt.mediaType != VideoTransferMediaType.MP4 ||
            expectedEndpoint == null ||
            !plan.endpoint.sameTarget(expectedEndpoint)
        ) {
            throw VideoTransferDataException(VideoTransferFailureCode.ENDPOINT_REJECTED)
        }
        val mediaItem = MediaItem.Builder()
            .setUri(plan.endpoint.url)
            .setMimeType(MimeTypes.VIDEO_MP4)
            .build()
        val sourceFactory = ProgressiveMediaSource.Factory(
            VideoHubRangeDataSource.Factory(plan, transport, clock),
        ).setDrmSessionManagerProvider(UnsupportedVideoDrmProvider)
        val mediaSource = sourceFactory.createMediaSource(mediaItem)
        val player = ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(UnsupportedVideoMediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true,
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer = player
        playerView?.player = player
        player.addListener(object : Player.Listener {
            override fun onTracksChanged(tracks: Tracks) {
                if (exoPlayer !== player) return
                listener?.onTracksChanged(mapVideoTracks(tracks))
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (exoPlayer !== player) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    listener?.onVideoSizeChanged(videoSize.width, videoSize.height)
                }
            }

            override fun onRenderedFirstFrame() {
                if (exoPlayer !== player) return
                listener?.onFirstFrameRendered()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (exoPlayer !== player) return
                if (playbackState == Player.STATE_READY) {
                    val duration = player.duration
                    if (duration > 0) listener?.onDurationChanged(duration)
                } else if (playbackState == Player.STATE_ENDED) {
                    listener?.onPlaybackEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (exoPlayer !== player) return
                listener?.onPlayerError(mapVideoPlaybackError(error))
            }
        })
        player.setMediaSource(mediaSource)
        player.playWhenReady = playWhenReady
        player.prepare()
    }

    override fun play() {
        exoPlayer?.play()
    }

    override fun pause() {
        exoPlayer?.pause()
    }

    override fun stop() {
        val current = exoPlayer
        exoPlayer = null
        playerView?.player = null
        if (current != null) {
            runCatching { current.stop() }
            runCatching { current.release() }
        }
    }

    override fun seekTo(positionMs: Long) {
        runCatching { exoPlayer?.seekTo(positionMs.coerceAtLeast(0L)) }
    }

    override fun currentPositionMs(): Long = exoPlayer?.currentPosition ?: -1L

    override fun durationMs(): Long {
        val duration = exoPlayer?.duration ?: return -1L
        return if (duration == C.TIME_UNSET || duration < 0L) -1L else duration
    }

    fun attachView(view: PlayerView) {
        playerView = view
        view.useController = false
        view.setShutterBackgroundColor(Color.BLACK)
        view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        view.player = exoPlayer
    }

    fun detachView(view: PlayerView? = null) {
        if (view != null) view.player = null
        if (view == null || playerView === view) playerView = null
    }
}

private fun mapVideoTracks(tracks: Tracks): VideoTrackSummary {
    val mapped = ArrayList<VideoTrackInfo>()
    for (group in tracks.groups) {
        val kind = when (group.type) {
            C.TRACK_TYPE_VIDEO -> VideoTrackKind.VIDEO
            C.TRACK_TYPE_AUDIO -> VideoTrackKind.AUDIO
            else -> VideoTrackKind.OTHER
        }
        val supported = group.isSupported()
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            mapped += mapVideoFormat(kind, format, supported)
        }
    }
    return VideoTrackSummary(mapped)
}

private fun mapVideoFormat(
    kind: VideoTrackKind,
    format: Format,
    decoderSupported: Boolean,
): VideoTrackInfo {
    val isVideo = kind == VideoTrackKind.VIDEO
    return VideoTrackInfo(
        kind = kind,
        mimeType = format.sampleMimeType,
        width = if (isVideo && format.width > 0) format.width else null,
        height = if (isVideo && format.height > 0) format.height else null,
        frameRate = if (isVideo && format.frameRate > 0f) format.frameRate else null,
        hdr = isVideo && isHdrFormat(format),
        drmProtected = format.drmInitData != null || format.cryptoType != C.CRYPTO_TYPE_NONE,
        decoderSupported = decoderSupported,
    )
}

private fun isHdrFormat(format: Format): Boolean {
    val colorInfo = format.colorInfo ?: return false
    return ColorInfo.isTransferHdr(colorInfo) ||
        colorInfo.hdrStaticInfo != null ||
        colorInfo.colorSpace == C.COLOR_SPACE_BT2020
}

private fun mapVideoPlaybackError(error: PlaybackException): VideoTransferFailureCode {
    var cause: Throwable? = error
    val seen = HashSet<Throwable>()
    while (cause != null && seen.add(cause)) {
        if (cause is VideoTransferDataException) return cause.failure
        cause = cause.cause
    }
    return when (error.errorCode) {
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_AUTHENTICATION_EXPIRED,
        -> VideoTransferFailureCode.FORBIDDEN
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> VideoTransferFailureCode.NOT_FOUND
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> VideoTransferFailureCode.HTTP_ERROR
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        -> VideoTransferFailureCode.TRANSPORT_FAILURE
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
        -> VideoTransferFailureCode.UNSUPPORTED_CODEC
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
        -> VideoTransferFailureCode.UNSUPPORTED_MEDIA_TYPE
        PlaybackException.ERROR_CODE_DRM_UNSPECIFIED,
        PlaybackException.ERROR_CODE_DRM_SCHEME_UNSUPPORTED,
        PlaybackException.ERROR_CODE_DRM_PROVISIONING_FAILED,
        PlaybackException.ERROR_CODE_DRM_CONTENT_ERROR,
        PlaybackException.ERROR_CODE_DRM_LICENSE_ACQUISITION_FAILED,
        PlaybackException.ERROR_CODE_DRM_DISALLOWED_OPERATION,
        PlaybackException.ERROR_CODE_DRM_SYSTEM_ERROR,
        PlaybackException.ERROR_CODE_DRM_DEVICE_REVOKED,
        PlaybackException.ERROR_CODE_DRM_LICENSE_EXPIRED,
        -> VideoTransferFailureCode.DRM_NOT_ALLOWED
        else -> VideoTransferFailureCode.PLAYER_ERROR
    }
}

private object UnsupportedVideoDrmProvider : DrmSessionManagerProvider {
    override fun get(mediaItem: MediaItem): DrmSessionManager = DrmSessionManager.DRM_UNSUPPORTED
}

private object UnsupportedVideoMediaSourceFactory : MediaSource.Factory {
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = this

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = this

    override fun getSupportedTypes(): IntArray = IntArray(0)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        throw UnsupportedOperationException("video receiver requires an explicit private-hub source")
}

/**
 * Public Android facade for the private-hub video receiver. It derives the
 * immutable binding from the verified mTLS identity, owns the Media3 engine and
 * exposes the receiver controller/state plus first-frame/stop callbacks for
 * shared Home/runtime integration.
 */
class AndroidVideoTransferReceiver(
    context: Context,
    identity: TvClientIdentity,
    clock: Clock = Clock.systemUTC(),
    callbacks: VideoTransferPlaybackCallbacks? = null,
) {
    val binding: TransferReceiverBinding = TransferReceiverBinding.fromIdentity(identity)
    private val engine = AndroidMedia3VideoEngine(context, identity, binding, clock)
    val controller: VideoTransferReceiverController = VideoTransferReceiverController(
        binding = binding,
        engine = engine,
        clock = clock,
        callbacks = callbacks,
    )
    val state: StateFlow<VideoTransferReceiverState> = controller.state

    fun attachPlayerView(view: PlayerView?) {
        if (view == null) {
            engine.detachView(null)
        } else {
            engine.attachView(view)
        }
    }

    /** Detach surface and stop/release the player (lifecycle/dispose). */
    fun release() {
        controller.onLifecycleStop()
        engine.detachView(null)
    }
}
