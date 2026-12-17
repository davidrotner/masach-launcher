package io.github.davidrotner.masach.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoRemoteKey

/** Closed physical-remote actions routed to the video receiver. */
internal enum class VideoPhysicalAction {
    PLAY_PAUSE,
    SEEK_BACK,
    SEEK_FORWARD,
    STOP,
}

internal fun isVideoOkKey(key: Key): Boolean =
    key == Key.DirectionCenter || key == Key.Enter || key == Key.NumPadEnter

internal fun isVideoBackKey(key: Key): Boolean =
    key == Key.Back || key == Key.Escape

/** Physical-only guest consent: only fresh OK/Back key-down maps to a decision. */
internal fun videoGuestPhysicalEvent(
    key: Key,
    type: KeyEventType,
    repeatCount: Int,
): PhysicalRemoteEvent? {
    if (type != KeyEventType.KeyDown || repeatCount != 0) return null
    return when {
        isVideoOkKey(key) -> PhysicalRemoteEvent.OK
        isVideoBackKey(key) -> PhysicalRemoteEvent.BACK
        else -> null
    }
}

/**
 * Fullscreen playback input: fresh OK toggles play/pause, Left/Right seek,
 * fresh Back stops; all other keys are swallowed by the video overlay.
 */
internal fun videoPlayerPhysicalAction(
    key: Key,
    type: KeyEventType,
    repeatCount: Int,
): VideoPhysicalAction? {
    if (type != KeyEventType.KeyDown) return null
    return when {
        isVideoOkKey(key) && repeatCount == 0 -> VideoPhysicalAction.PLAY_PAUSE
        key == Key.DirectionLeft -> VideoPhysicalAction.SEEK_BACK
        key == Key.DirectionRight -> VideoPhysicalAction.SEEK_FORWARD
        isVideoBackKey(key) && repeatCount == 0 -> VideoPhysicalAction.STOP
        else -> null
    }
}

internal fun VideoPhysicalAction.toRemoteKey(): VideoRemoteKey = when (this) {
    VideoPhysicalAction.PLAY_PAUSE -> VideoRemoteKey.PLAY_PAUSE
    VideoPhysicalAction.SEEK_BACK -> VideoRemoteKey.SEEK_BACK
    VideoPhysicalAction.SEEK_FORWARD -> VideoRemoteKey.SEEK_FORWARD
    VideoPhysicalAction.STOP -> VideoRemoteKey.STOP
}
