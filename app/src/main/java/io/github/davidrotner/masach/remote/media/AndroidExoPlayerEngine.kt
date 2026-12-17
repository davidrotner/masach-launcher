@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.davidrotner.masach.remote.media

import android.content.Context
import android.graphics.Color
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.MediaFormat

/**
 * Media3 1.4.1 engine with explicit guarded MediaSources only.
 *
 * - MP4 uses ProgressiveMediaSource.Factory(GuardedDataSourceFactory).
 * - HLS uses HlsMediaSource.Factory(GuardedHlsDataSourceFactory), so playlists,
 *   segments, AES keys and subtitles all flow through GuardedStreamOpener.
 * - The ExoPlayer default MediaSourceFactory is replaced with a fail-closed
 *   factory; no DefaultHttpDataSource / DefaultDataSource fallback exists.
 * - Only Player.Listener.onRenderedFirstFrame is forwarded as first frame.
 */
internal class AndroidExoPlayerEngine(
    context: Context,
    private val resolver: HostResolver,
    private val streamingTransport: GuardedStreamingLinkTransport,
    private val config: LinkPolicyConfig
) : MediaPlayerEngine {
    private val appContext = context.applicationContext
    private var listener: MediaEngineListener? = null
    private var playerView: PlayerView? = null
    private var exoPlayer: ExoPlayer? = null

    override fun setListener(listener: MediaEngineListener?) {
        this.listener = listener
    }

    override fun open(item: EngineMediaItem, playWhenReady: Boolean) {
        stop()
        val opener = GuardedStreamOpener(resolver, streamingTransport, config)
        val mediaSource = when (item.format) {
            MediaFormat.MP4 -> {
                val mediaItem = MediaItem.Builder()
                    .setUri(item.canonicalUrl)
                    .setMimeType(MimeTypes.VIDEO_MP4)
                    .build()
                val factory = ProgressiveMediaSource.Factory(GuardedDataSourceFactory(opener))
                factory.setDrmSessionManagerProvider(UnsupportedDrmSessionManagerProvider)
                factory.createMediaSource(mediaItem)
            }
            MediaFormat.HLS -> {
                val mediaItem = MediaItem.Builder()
                    .setUri(item.canonicalUrl)
                    .setMimeType(MimeTypes.APPLICATION_M3U8)
                    .build()
                val factory = HlsMediaSource.Factory(GuardedHlsDataSourceFactory(opener))
                factory.setDrmSessionManagerProvider(UnsupportedDrmSessionManagerProvider)
                factory.createMediaSource(mediaItem)
            }
        }
        val player = ExoPlayer.Builder(appContext)
            .setMediaSourceFactory(UnsupportedMediaSourceFactory)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        exoPlayer = player
        playerView?.player = player
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                listener?.onRenderedFirstFrame()
            }

            override fun onPlayerError(error: PlaybackException) {
                listener?.onPlayerError(mapPlaybackFailure(error))
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) listener?.onEnded()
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

    fun attachView(view: PlayerView) {
        playerView = view
        view.useController = false
        view.setShutterBackgroundColor(Color.BLACK)
        view.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        view.player = exoPlayer
    }

    fun detachView(view: PlayerView?) {
        if (view != null) view.player = null
        if (view == null || playerView === view) playerView = null
    }
}

/** Protected/DRM paths fail closed; only clear public MP4/HLS is allowed. */
private object UnsupportedDrmSessionManagerProvider : DrmSessionManagerProvider {
    override fun get(mediaItem: MediaItem): androidx.media3.exoplayer.drm.DrmSessionManager =
        androidx.media3.exoplayer.drm.DrmSessionManager.DRM_UNSUPPORTED
}

private object UnsupportedMediaSourceFactory : MediaSource.Factory {
    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = this

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = this

    override fun getSupportedTypes(): IntArray = IntArray(0)

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        throw UnsupportedOperationException("guarded player requires an explicit source")
}

private fun mapPlaybackFailure(error: PlaybackException): LinkFailureCode = when (error.errorCode) {
    PlaybackException.ERROR_CODE_NOT_SUPPORTED,
    PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FAILED,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
    PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED -> LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_TIMEOUT -> LinkFailureCode.PREFLIGHT_TIMEOUT
    else -> LinkFailureCode.NETWORK_UNAVAILABLE
}
