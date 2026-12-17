package io.github.davidrotner.masach.ui

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.transfers.video.VideoRemoteKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VideoTransferInputTest {
    @Test
    fun guestConsentMapsOnlyFreshPhysicalOkAndBack() {
        assertEquals(
            PhysicalRemoteEvent.OK,
            videoGuestPhysicalEvent(Key.DirectionCenter, KeyEventType.KeyDown, 0),
        )
        assertEquals(
            PhysicalRemoteEvent.OK,
            videoGuestPhysicalEvent(Key.Enter, KeyEventType.KeyDown, 0),
        )
        assertEquals(
            PhysicalRemoteEvent.BACK,
            videoGuestPhysicalEvent(Key.Back, KeyEventType.KeyDown, 0),
        )
        assertEquals(
            PhysicalRemoteEvent.BACK,
            videoGuestPhysicalEvent(Key.Escape, KeyEventType.KeyDown, 0),
        )
        assertNull(videoGuestPhysicalEvent(Key.DirectionCenter, KeyEventType.KeyDown, 1))
        assertNull(videoGuestPhysicalEvent(Key.DirectionCenter, KeyEventType.KeyUp, 0))
        assertNull(videoGuestPhysicalEvent(Key.DirectionLeft, KeyEventType.KeyDown, 0))
        assertNull(videoGuestPhysicalEvent(Key.Menu, KeyEventType.KeyDown, 0))
    }

    @Test
    fun fullscreenPlayerMapsPhysicalPlayPauseSeekAndBack() {
        assertEquals(
            VideoPhysicalAction.PLAY_PAUSE,
            videoPlayerPhysicalAction(Key.DirectionCenter, KeyEventType.KeyDown, 0),
        )
        assertEquals(
            VideoPhysicalAction.PLAY_PAUSE,
            videoPlayerPhysicalAction(Key.Enter, KeyEventType.KeyDown, 0),
        )
        assertNull(videoPlayerPhysicalAction(Key.DirectionCenter, KeyEventType.KeyDown, 1))
        assertEquals(
            VideoPhysicalAction.SEEK_BACK,
            videoPlayerPhysicalAction(Key.DirectionLeft, KeyEventType.KeyDown, 0),
        )
        assertEquals(
            VideoPhysicalAction.SEEK_FORWARD,
            videoPlayerPhysicalAction(Key.DirectionRight, KeyEventType.KeyDown, 3),
        )
        assertEquals(
            VideoPhysicalAction.STOP,
            videoPlayerPhysicalAction(Key.Back, KeyEventType.KeyDown, 0),
        )
        assertNull(videoPlayerPhysicalAction(Key.Back, KeyEventType.KeyDown, 1))
        assertNull(videoPlayerPhysicalAction(Key.Back, KeyEventType.KeyUp, 0))
        assertNull(videoPlayerPhysicalAction(Key.DirectionUp, KeyEventType.KeyDown, 0))
        assertEquals(VideoRemoteKey.PLAY_PAUSE, VideoPhysicalAction.PLAY_PAUSE.toRemoteKey())
        assertEquals(VideoRemoteKey.SEEK_BACK, VideoPhysicalAction.SEEK_BACK.toRemoteKey())
        assertEquals(VideoRemoteKey.SEEK_FORWARD, VideoPhysicalAction.SEEK_FORWARD.toRemoteKey())
        assertEquals(VideoRemoteKey.STOP, VideoPhysicalAction.STOP.toRemoteKey())
    }
}
