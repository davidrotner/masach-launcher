package io.github.davidrotner.masach.ui.remotehome

import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.PlaybackSnapshot
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteHomeStateTest {
    private fun app(
        packageName: String,
        label: String = packageName,
        systemSettings: Boolean = false,
    ) = AppEntry(
        packageName = packageName,
        activityName = "$packageName.MainActivity",
        label = label,
        glyph = "generic",
        systemSettings = systemSettings,
    )

    private val visible = listOf(
        app("com.example.player", "נגן"),
        app("com.android.settings", "הגדרות"),
        app("com.example.reader", "קורא"),
    )

    private fun activeInput(
        apps: List<AppEntry> = visible,
        roomName: String? = "סלון",
    ) = RemoteHomeUiInput(
        lifecycleResumed = true,
        rootFocused = true,
        loadStatus = RemoteHomeLoadStatus.Loaded,
        visibleApps = apps,
        roomName = roomName,
    )

    @Test
    fun activeStateExposesOnlyVisibleAllowedIdsAndLabelsInOrder() {
        val state = resolveRemoteHomeState(activeInput())

        assertEquals(RemoteHomePhase.Active, state.phase)
        assertNull(state.reason)
        assertTrue(state.attached)
        assertTrue(state.acceptingCommands)
        assertEquals(ForegroundState.HOME, state.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, state.remote)
        assertFalse(state.localApproval.active)
        assertEquals(
            listOf(RemoteHomeApp("com.example.player", "נגן"), RemoteHomeApp("com.example.reader", "קורא")),
            state.apps,
        )
        assertEquals(setOf("com.example.player", "com.example.reader"), state.approvedPackages)
        assertEquals("סלון", state.roomName)
        assertFalse(state.toString().contains("com.example.player"))
        assertFalse(state.toString().contains("נגן"))

        val host = state.toHostState(playback = PlaybackSnapshot.IDLE)
        assertEquals(ForegroundState.HOME, host.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, host.remote)
        assertEquals(setOf("com.example.player", "com.example.reader"), host.approvedPackages)
        assertEquals("סלון", host.roomName)
    }

    @Test
    fun loadingErrorEmptyAndTransitionsPauseAndExposeNoStaleApps() {
        val loading = resolveRemoteHomeState(
            activeInput().copy(loadStatus = RemoteHomeLoadStatus.Loading),
        )
        assertEquals(RemoteHomePhase.Paused, loading.phase)
        assertEquals(RemoteHomeBlockReason.Loading, loading.reason)
        assertTrue(loading.apps.isEmpty())
        assertEquals(ForegroundState.UNKNOWN, loading.foreground)
        assertEquals(RemoteControlStatus.PAUSED, loading.remote)
        assertFalse(loading.acceptingCommands)
        loading.toHostState()

        val error = resolveRemoteHomeState(
            activeInput().copy(loadStatus = RemoteHomeLoadStatus.Error),
        )
        assertEquals(RemoteHomeBlockReason.LoadError, error.reason)
        assertTrue(error.apps.isEmpty())

        val emptySelection = resolveRemoteHomeState(activeInput(apps = emptyList()))
        assertEquals(RemoteHomePhase.Paused, emptySelection.phase)
        assertEquals(RemoteHomeBlockReason.Empty, emptySelection.reason)

        val onlySettings = resolveRemoteHomeState(
            activeInput(apps = listOf(app("com.example.settings", "הגדרות", systemSettings = true))),
        )
        assertEquals(RemoteHomePhase.Paused, onlySettings.phase)
        assertEquals(RemoteHomeBlockReason.Empty, onlySettings.reason)
        assertTrue(onlySettings.apps.isEmpty())

        assertEquals(
            RemoteHomeBlockReason.Lifecycle,
            resolveRemoteHomeState(activeInput().copy(lifecycleResumed = false)).reason,
        )
        assertEquals(
            RemoteHomeBlockReason.FocusLost,
            resolveRemoteHomeState(activeInput().copy(rootFocused = false)).reason,
        )
        assertEquals(
            RemoteHomeBlockReason.Reorder,
            resolveRemoteHomeState(activeInput().copy(reordering = true)).reason,
        )
        assertEquals(
            RemoteHomeBlockReason.WallpaperRail,
            resolveRemoteHomeState(activeInput().copy(wallpaperRail = true)).reason,
        )
        assertEquals(
            RemoteHomeBlockReason.Transition,
            resolveRemoteHomeState(activeInput().copy(transition = true)).reason,
        )
    }

    @Test
    fun everyHomeOverlayIsModalAndBlocksControl() {
        val expected = mapOf(
            RemoteHomeModal.ControlPanel to RemoteHomeBlockReason.ControlPanel,
            RemoteHomeModal.RemoteTest to RemoteHomeBlockReason.RemoteTest,
            RemoteHomeModal.AppPicker to RemoteHomeBlockReason.AppPicker,
            RemoteHomeModal.Switcher to RemoteHomeBlockReason.Switcher,
            RemoteHomeModal.ProfileEditor to RemoteHomeBlockReason.ProfileEditor,
            RemoteHomeModal.About to RemoteHomeBlockReason.About,
            RemoteHomeModal.Credits to RemoteHomeBlockReason.Credits,
            RemoteHomeModal.Updates to RemoteHomeBlockReason.Updates,
            RemoteHomeModal.Backup to RemoteHomeBlockReason.Backup,
            RemoteHomeModal.Pairing to RemoteHomeBlockReason.Pairing,
        )
        for ((modal, reason) in expected) {
            val state = resolveRemoteHomeState(activeInput().copy(modal = modal, rootFocused = false))
            assertEquals(RemoteHomePhase.Modal, state.phase)
            assertEquals(reason, state.reason)
            assertFalse(state.acceptingCommands)
            assertEquals(RemoteControlStatus.PAUSED, state.remote)
            assertEquals(ForegroundState.UNKNOWN, state.foreground)
            assertFalse(state.localApproval.active)
            state.toHostState()
        }
        // Lifecycle loss wins over a generic local screen, but never over an approval modal.
        val pausedOverlay = resolveRemoteHomeState(
            activeInput().copy(modal = RemoteHomeModal.Pairing, lifecycleResumed = false),
        )
        assertEquals(RemoteHomePhase.Paused, pausedOverlay.phase)
        assertEquals(RemoteHomeBlockReason.Lifecycle, pausedOverlay.reason)
    }

    @Test
    fun privateWallpaperKeepsIdleHomeCommandableButDisablesCaptureEligibility() {
        val bundled = resolveRemoteHomeState(activeInput())
        assertTrue(bundled.captureEligible)
        assertTrue(bundled.acceptingCommands)

        val privateHome = resolveRemoteHomeState(activeInput().copy(privateWallpaperVisible = true))
        assertEquals(RemoteHomePhase.Active, privateHome.phase)
        assertNull(privateHome.reason)
        assertTrue(privateHome.acceptingCommands)
        assertEquals(ForegroundState.HOME, privateHome.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, privateHome.remote)
        assertFalse(privateHome.captureEligible)
        assertEquals(bundled.apps, privateHome.apps)
        assertEquals(setOf("com.example.player", "com.example.reader"), privateHome.approvedPackages)

        val host = privateHome.toHostState()
        assertEquals(ForegroundState.HOME, host.foreground)
        assertEquals(RemoteControlStatus.ACTIVE, host.remote)
        assertEquals(setOf("com.example.player", "com.example.reader"), host.approvedPackages)
        assertFalse(privateHome.toString().contains("com.example.player"))
        assertFalse(privateHome.toString().contains("נגן"))
    }

    @Test
    fun privateWallpaperIsNeverCaptureEligibleDuringLoadingTransitionPreviewOrApproval() {
        val loadingPrivate = resolveRemoteHomeState(
            activeInput().copy(loadStatus = RemoteHomeLoadStatus.Loading, privateWallpaperVisible = true),
        )
        assertEquals(RemoteHomePhase.Paused, loadingPrivate.phase)
        assertEquals(RemoteHomeBlockReason.Loading, loadingPrivate.reason)
        assertFalse(loadingPrivate.captureEligible)

        val transitionPrivate = resolveRemoteHomeState(
            activeInput().copy(privateWallpaperVisible = true, transition = true),
        )
        assertEquals(RemoteHomePhase.Paused, transitionPrivate.phase)
        assertEquals(RemoteHomeBlockReason.Transition, transitionPrivate.reason)
        assertFalse(transitionPrivate.captureEligible)

        val preview = resolveRemoteHomeState(
            activeInput().copy(
                modal = RemoteHomeModal.PersonalWallpaperPreview,
                personalWallpaperPreviewActive = true,
                privateWallpaperVisible = true,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, preview.phase)
        assertEquals(RemoteHomeBlockReason.PersonalWallpaperPreview, preview.reason)
        assertFalse(preview.acceptingCommands)
        assertFalse(preview.captureEligible)

        val approvalBundled = resolveRemoteHomeState(activeInput().copy(screenshotApprovalActive = true))
        assertEquals(RemoteHomePhase.Modal, approvalBundled.phase)
        assertEquals(RemoteHomeBlockReason.ScreenshotApproval, approvalBundled.reason)
        assertTrue(approvalBundled.captureEligible)

        val approvalPrivate = resolveRemoteHomeState(
            activeInput().copy(screenshotApprovalActive = true, privateWallpaperVisible = true),
        )
        assertEquals(RemoteHomePhase.Modal, approvalPrivate.phase)
        assertEquals(RemoteHomeBlockReason.ScreenshotApproval, approvalPrivate.reason)
        assertFalse(approvalPrivate.captureEligible)
    }

    @Test
    fun runtimeScreenshotGatesFollowCaptureEligibilityNotCommandPhase() {
        val bundled = resolveRemoteHomeState(activeInput())
        val privateHome = resolveRemoteHomeState(activeInput().copy(privateWallpaperVisible = true))
        val preview = resolveRemoteHomeState(
            activeInput().copy(
                modal = RemoteHomeModal.PersonalWallpaperPreview,
                personalWallpaperPreviewActive = true,
            ),
        )
        val approvalBundled = resolveRemoteHomeState(activeInput().copy(screenshotApprovalActive = true))
        val approvalPrivate = resolveRemoteHomeState(
            activeInput().copy(screenshotApprovalActive = true, privateWallpaperVisible = true),
        )

        assertTrue(remoteHomeScreenshotRequestSafe(bundled, windowReady = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCanShowUi(bundled, activityAttached = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCaptureSafe(bundled, windowReady = true, sensitiveOverlay = false))

        assertFalse(remoteHomeScreenshotRequestSafe(privateHome, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCanShowUi(privateHome, activityAttached = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(privateHome, windowReady = true, sensitiveOverlay = false))

        assertFalse(remoteHomeScreenshotRequestSafe(preview, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCanShowUi(preview, activityAttached = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(preview, windowReady = true, sensitiveOverlay = false))

        assertFalse(remoteHomeScreenshotCaptureSafe(approvalPrivate, windowReady = true, sensitiveOverlay = false))
        assertTrue(remoteHomeScreenshotCaptureSafe(approvalBundled, windowReady = true, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(bundled, windowReady = false, sensitiveOverlay = false))
        assertFalse(remoteHomeScreenshotCaptureSafe(bundled, windowReady = true, sensitiveOverlay = true))
    }

    @Test
    fun pairingApprovalModalReportsGateRequiredApprovalState() {
        val state = resolveRemoteHomeState(
            activeInput().copy(
                modal = RemoteHomeModal.Pairing,
                pairingApprovalActive = true,
                lifecycleResumed = false,
            ),
        )
        assertEquals(RemoteHomePhase.Modal, state.phase)
        assertEquals(RemoteHomeBlockReason.PairingApprovalModal, state.reason)
        assertFalse(state.acceptingCommands)
        assertEquals(ForegroundState.APPROVAL_MODAL, state.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, state.remote)
        assertEquals(LocalApprovalKind.PAIRING, state.localApproval.kind)
        assertTrue(state.localApproval.active)
        assertEquals(setOf("com.example.player", "com.example.reader"), state.approvedPackages)

        val host = state.toHostState()
        assertEquals(ForegroundState.APPROVAL_MODAL, host.foreground)
        assertEquals(RemoteControlStatus.APPROVAL_MODAL, host.remote)
        assertEquals(LocalApprovalKind.PAIRING, host.localApproval.kind)
    }

    @Test
    fun detachedAndRoomNameSanitizationAreStrict() {
        val detached = RemoteHomeState.detached()
        assertEquals(RemoteHomePhase.Detached, detached.phase)
        assertEquals(RemoteHomeBlockReason.Detached, detached.reason)
        assertFalse(detached.attached)
        assertTrue(detached.apps.isEmpty())
        detached.toHostState()

        val sanitized = resolveRemoteHomeState(
            activeInput(roomName = "  סלון\u0000\n  "),
        )
        assertEquals("סלון", sanitized.roomName)
        assertEquals(64, resolveRemoteHomeState(activeInput(roomName = "א".repeat(80))).roomName.length)

        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Active,
                reason = RemoteHomeBlockReason.Lifecycle,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Detached,
                reason = RemoteHomeBlockReason.Detached,
                apps = listOf(RemoteHomeApp("com.example.player", "נגן")),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Modal,
                reason = RemoteHomeBlockReason.PairingApprovalModal,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            RemoteHomeState(
                phase = RemoteHomePhase.Paused,
                reason = RemoteHomeBlockReason.Lifecycle,
                captureEligible = true,
            )
        }
    }
}
