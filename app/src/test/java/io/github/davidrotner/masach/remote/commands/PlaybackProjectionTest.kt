package io.github.davidrotner.masach.remote.commands

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackProjectionTest {
    @Test
    fun linkCommandOnlyRoutesToOpeningOrHandoffNeverPlaying() {
        val projection = PlaybackProjection()
        val opening = projection.onLinkRouted("req_synthetic_link_0001", LinkDisposition.BUILT_IN_PLAYER_OPENING)
        assertEquals(PlaybackStatus.OPENING_LINK, opening.status)
        assertEquals(PlaybackRoute.BUILT_IN_PLAYER, opening.route)
        assertEquals("req_synthetic_link_0001", opening.requestId)
        assertNull(opening.firstFrameAt)

        val service = projection.onLinkRouted("req_synthetic_link_0002", LinkDisposition.SERVICE_APP_HANDOFF)
        assertEquals(PlaybackStatus.HANDED_OFF_TO_APP, service.status)
        assertEquals(PlaybackRoute.SERVICE_APP, service.route)
        assertNull(service.firstFrameAt)

        val browser = projection.onLinkRouted("req_synthetic_link_0003", LinkDisposition.EXTERNAL_BROWSER_HANDOFF)
        assertEquals(PlaybackStatus.HANDED_OFF_TO_APP, browser.status)
        assertEquals(PlaybackRoute.EXTERNAL_BROWSER, browser.route)
        assertNull(browser.firstFrameAt)
    }

    @Test
    fun onlyMatchingBuiltInFirstFrameEventProducesPlaying() {
        val projection = PlaybackProjection()
        projection.onLinkRouted("req_synthetic_link_0001", LinkDisposition.BUILT_IN_PLAYER_OPENING)
        val firstFrame = T0.plusMillis(750)

        assertFalse(
            projection.onFirstFrameEvent("req_synthetic_link_0001", PlaybackRoute.SERVICE_APP, firstFrame),
        )
        assertFalse(
            projection.onFirstFrameEvent("req_synthetic_link_9999", PlaybackRoute.BUILT_IN_PLAYER, firstFrame),
        )
        assertEquals(PlaybackStatus.OPENING_LINK, projection.snapshot.status)
        assertNull(projection.snapshot.firstFrameAt)

        assertTrue(
            projection.onFirstFrameEvent("req_synthetic_link_0001", PlaybackRoute.BUILT_IN_PLAYER, firstFrame),
        )
        assertEquals(PlaybackStatus.PLAYING, projection.snapshot.status)
        assertEquals(PlaybackRoute.BUILT_IN_PLAYER, projection.snapshot.route)
        assertEquals("req_synthetic_link_0001", projection.snapshot.requestId)
        assertEquals(firstFrame, projection.snapshot.firstFrameAt)

        // Duplicate first-frame events keep the original timestamp.
        assertTrue(
            projection.onFirstFrameEvent(
                "req_synthetic_link_0001",
                PlaybackRoute.BUILT_IN_PLAYER,
                firstFrame.plusSeconds(1),
            ),
        )
        assertEquals(firstFrame, projection.snapshot.firstFrameAt)

        projection.onStopped()
        assertEquals(PlaybackStatus.ENDED, projection.snapshot.status)
        assertNull(projection.snapshot.firstFrameAt)
        assertFalse(
            projection.onFirstFrameEvent("req_synthetic_link_0001", PlaybackRoute.BUILT_IN_PLAYER, firstFrame),
        )
    }

    @Test
    fun externalRouteFirstFrameAndFailureNeverClaimPlaying() {
        val projection = PlaybackProjection()
        projection.onLinkRouted("req_synthetic_link_0002", LinkDisposition.EXTERNAL_BROWSER_HANDOFF)
        val firstFrame = T0.plusMillis(500)
        assertFalse(
            projection.onFirstFrameEvent("req_synthetic_link_0002", PlaybackRoute.BUILT_IN_PLAYER, firstFrame),
        )
        assertFalse(
            projection.onFirstFrameEvent("req_synthetic_link_0002", PlaybackRoute.EXTERNAL_BROWSER, firstFrame),
        )
        assertEquals(PlaybackStatus.HANDED_OFF_TO_APP, projection.snapshot.status)
        assertNull(projection.snapshot.firstFrameAt)

        projection.onLinkRouted("req_synthetic_link_0003", LinkDisposition.BUILT_IN_PLAYER_OPENING)
        projection.onFailed()
        assertEquals(PlaybackStatus.FAILED, projection.snapshot.status)
        assertNull(projection.snapshot.firstFrameAt)
    }

    @Test
    fun resultAndSnapshotConstructorsRejectContradictoryPlayingClaims() {
        assertThrows(IllegalArgumentException::class.java) {
            LinkOpenResult.Opened(LinkDisposition.BUILT_IN_PLAYER_OPENING, handedOff = true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LinkOpenResult.Opened(LinkDisposition.SERVICE_APP_HANDOFF, handedOff = false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CommandResultDetail(CommandOutcome.LINK_OPENED, LinkDisposition.BUILT_IN_PLAYER_OPENING, true)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CommandResultDetail(CommandOutcome.LINK_OPENED, LinkDisposition.EXTERNAL_BROWSER_HANDOFF, false)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CommandResultDetail(CommandOutcome.NAVIGATED, LinkDisposition.SERVICE_APP_HANDOFF, false)
        }
        // A non-link command result never carries playback state.
        assertEquals(
            CommandResultDetail(CommandOutcome.NAVIGATED, null, false),
            CommandResultDetail(CommandOutcome.NAVIGATED, null, false),
        )
    }

    @Test
    fun hostStateValidatesModalAndPausedCombinations() {
        val pausedExternal = HostState(
            foreground = ForegroundState.EXTERNAL_APP,
            remote = RemoteControlStatus.PAUSED,
            playback = PlaybackSnapshot.IDLE,
        )
        assertEquals(RemoteControlStatus.PAUSED, pausedExternal.remote)

        val modal = HostState(
            foreground = ForegroundState.APPROVAL_MODAL,
            remote = RemoteControlStatus.APPROVAL_MODAL,
            localApproval = LocalApprovalState.active(LocalApprovalKind.PAIRING),
        )
        assertTrue(modal.localApproval.active)

        assertThrows(IllegalArgumentException::class.java) {
            HostState(foreground = ForegroundState.APPROVAL_MODAL, remote = RemoteControlStatus.ACTIVE)
        }
        assertThrows(IllegalArgumentException::class.java) {
            HostState(foreground = ForegroundState.EXTERNAL_APP, remote = RemoteControlStatus.PAUSED).copy(
                remote = RemoteControlStatus.PAUSED,
                localApproval = LocalApprovalState.active(LocalApprovalKind.PAIRING),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalApprovalState(active = true, kind = null)
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalApprovalState(active = false, kind = LocalApprovalKind.PAIRING)
        }
    }
}
