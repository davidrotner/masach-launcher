package io.github.davidrotner.masach.ui.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesReducerTest {

    @Test
    fun releaseNotesPreserveModeFocusOnReturnInVerticalLayout() {
        val snapshot = syntheticAvailableSnapshot()
        val start = UpdatesLocalState(
            focusArea = UpdatesFocusArea.MODES,
            focusedMode = UpdatesMode.CHECK_NOTIFY,
        )
        val notes = updatesListNav(buildUpdatesUi(snapshot, start), start, UpdatesKey.Left)!!
        assertEquals(UpdatesFocusArea.NOTES, notes.focusArea)
        val notesUi = buildUpdatesUi(snapshot, notes)
        assertEquals(notes, updatesListNav(notesUi, notes, UpdatesKey.Left))
        assertNull(updatesListNav(notesUi, notes, UpdatesKey.Down))
        assertEquals(1, reduceUpdatesKey(snapshot, notes, UpdatesKey.Down).notesScrollSteps)
        assertEquals(start, updatesListNav(notesUi, notes, UpdatesKey.Right))
    }

    private fun focusAction(
        snapshot: UpdatesSnapshot,
        start: UpdatesLocalState = UpdatesLocalState(),
        id: UpdatesActionId,
    ): UpdatesLocalState {
        var local = start
        repeat(20) {
            val ui = buildUpdatesUi(snapshot, local)
            if (ui.focusArea == UpdatesFocusArea.ACTIONS && ui.focusedActionId == id) return local
            val outcome = reduceUpdatesKey(snapshot, local, UpdatesKey.Left)
            assertNull(outcome.command)
            assertNull(outcome.effect)
            local = outcome.local
        }
        error("Could not focus action $id in ${buildUpdatesUi(snapshot, local).actions.map { it.id }}")
    }

    @Test
    fun rtlFocusMovesBetweenActionsAndModesAndBackCloses() {
        val snapshot = syntheticAvailableSnapshot()
        val initial = UpdatesLocalState()
        val initialUi = buildUpdatesUi(snapshot, initial)
        assertEquals(UpdatesFocusArea.ACTIONS, initialUi.focusArea)
        assertEquals(UpdatesActionId.CHECK_NOW, initialUi.focusedActionId)

        val left = reduceUpdatesKey(snapshot, initial, UpdatesKey.Left)
        assertNull(left.command)
        assertNull(left.effect)
        assertEquals(UpdatesActionId.DOWNLOAD, left.local.focusedActionId)
        val right = reduceUpdatesKey(snapshot, left.local, UpdatesKey.Right)
        assertEquals(UpdatesActionId.CHECK_NOW, right.local.focusedActionId)

        // RTL edge clamps at the first action.
        val clamped = reduceUpdatesKey(snapshot, right.local, UpdatesKey.Right)
        assertEquals(UpdatesActionId.CHECK_NOW, clamped.local.focusedActionId)

        val up = reduceUpdatesKey(snapshot, left.local, UpdatesKey.Up)
        assertNull(up.command)
        assertEquals(UpdatesFocusArea.MODES, up.local.focusArea)
        val modesUi = buildUpdatesUi(snapshot, up.local)
        assertEquals(UpdatesMode.MANUAL, modesUi.focusedMode)
        assertTrue(modesUi.modes.first { it.mode == UpdatesMode.MANUAL }.focused)

        val nextMode = reduceUpdatesKey(snapshot, up.local, UpdatesKey.Left)
        assertEquals(UpdatesMode.CHECK_NOTIFY, nextMode.local.focusedMode)
        val selectMode = reduceUpdatesKey(snapshot, nextMode.local, UpdatesKey.Ok)
        assertEquals(UpdatesPortCommand.SetMode(UpdatesMode.CHECK_NOTIFY), selectMode.command)
        assertNull(selectMode.effect)

        val down = reduceUpdatesKey(snapshot, nextMode.local, UpdatesKey.Down)
        assertEquals(UpdatesFocusArea.ACTIONS, down.local.focusArea)
        // Previous action focus is preserved.
        assertEquals(UpdatesActionId.DOWNLOAD, buildUpdatesUi(snapshot, down.local).focusedActionId)

        val back = reduceUpdatesKey(snapshot, down.local, UpdatesKey.Back)
        assertEquals(UpdatesHostEffect.Close, back.effect)
        assertNull(back.command)
    }

    @Test
    fun disabledActionExplainsReasonWithoutEmittingCommand() {
        val snapshot = syntheticAvailableSnapshot(
            permissions = UpdatesPermissions(internetGranted = false),
        )
        val focus = focusAction(snapshot, id = UpdatesActionId.CHECK_NOW)
        val outcome = reduceUpdatesKey(snapshot, focus, UpdatesKey.Ok)
        assertNull(outcome.command)
        assertNull(outcome.effect)
        val message = outcome.local.message
        assertNotNull(message)
        assertEquals(UpdatesMessageKind.Error, message!!.kind)
        assertTrue(message.text.contains("INTERNET"))
    }

    @Test
    fun installRequiresExplicitLocalConfirmationAndCancelIsSafeDefault() {
        val snapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
        )
        val focusInstall = focusAction(snapshot, id = UpdatesActionId.INSTALL_NOW)
        val opened = reduceUpdatesKey(snapshot, focusInstall, UpdatesKey.Ok)
        assertNull(opened.command)
        assertNull(opened.effect)
        assertTrue(opened.local.installConfirmVisible)
        assertEquals(UpdatesDialogFocus.CANCEL, opened.local.installConfirmFocus)

        val modalUi = buildUpdatesUi(snapshot, opened.local)
        assertNotNull(modalUi.modal)
        assertEquals(UpdatesDialogFocus.CANCEL, modalUi.modal!!.focused)

        // OK on the safe default cancels without approval.
        val cancelled = reduceUpdatesKey(snapshot, opened.local, UpdatesKey.Ok)
        assertNull(cancelled.command)
        assertNull(cancelled.effect)
        assertFalse(cancelled.local.installConfirmVisible)

        // Back closes the dialog but not the screen.
        val reopened = reduceUpdatesKey(snapshot, focusInstall, UpdatesKey.Ok)
        val backFromModal = reduceUpdatesKey(snapshot, reopened.local, UpdatesKey.Back)
        assertFalse(backFromModal.local.installConfirmVisible)
        assertNull(backFromModal.command)
        assertNull(backFromModal.effect)

        // Right moves from cancel (index 1) to confirm (index 0) under RTL.
        val reopened2 = reduceUpdatesKey(snapshot, focusInstall, UpdatesKey.Ok)
        val toConfirm = reduceUpdatesKey(snapshot, reopened2.local, UpdatesKey.Right)
        assertEquals(UpdatesDialogFocus.CONFIRM, toConfirm.local.installConfirmFocus)
        val confirmed = reduceUpdatesKey(snapshot, toConfirm.local, UpdatesKey.Ok)
        assertEquals(UpdatesPortCommand.ApproveLocalInstall, confirmed.command)
        assertNull(confirmed.effect)
        assertFalse(confirmed.local.installConfirmVisible)

        val applied = applyUpdatesCommandOutcome(
            confirmed.local,
            UpdatesPortCommand.ApproveLocalInstall,
            UpdatesCommandOutcome.Accepted,
        )
        assertTrue(applied.message!!.text.contains("בשלט בלבד"))
    }

    @Test
    fun staleConfirmationClosesWhenTrustIsLostAndCannotApprove() {
        val snapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
        )
        val local = UpdatesLocalState(
            focusedActionId = UpdatesActionId.INSTALL_NOW,
            installConfirmVisible = true,
            installConfirmFocus = UpdatesDialogFocus.CONFIRM,
        )
        val untrusted = snapshot.copy(trustAnchorConfigured = false)
        assertNull(buildUpdatesUi(untrusted, local).modal)
        val outcome = reduceUpdatesKey(untrusted, local, UpdatesKey.Ok)
        assertFalse(outcome.command is UpdatesPortCommand.ApproveLocalInstall)
        assertFalse(outcome.local.installConfirmVisible)
        assertTrue(outcome.local.message != null || outcome.command == UpdatesPortCommand.CheckNow)
    }

    @Test
    fun permissionActionsEmitHostEffectsOnly() {
        val snapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
            permissions = UpdatesPermissions(
                installPackagesGranted = false,
                notificationsGranted = false,
            ),
            mode = UpdatesMode.CHECK_NOTIFY,
        )
        val installFocus = focusAction(snapshot, id = UpdatesActionId.OPEN_INSTALL_PERMISSION)
        val open = reduceUpdatesKey(snapshot, installFocus, UpdatesKey.Ok)
        assertNull(open.command)
        assertEquals(UpdatesHostEffect.OpenInstallPermissionSettings, open.effect)

        val notificationFocus = focusAction(snapshot, id = UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION)
        val request = reduceUpdatesKey(snapshot, notificationFocus, UpdatesKey.Ok)
        assertNull(request.command)
        assertEquals(UpdatesHostEffect.RequestNotificationPermission, request.effect)
    }

    @Test
    fun cancelRetryDeleteDeferEmitOnlyTheirTypedCommands() {
        val available = syntheticAvailableSnapshot()
        val downloadFocus = focusAction(available, id = UpdatesActionId.DOWNLOAD)
        assertEquals(
            UpdatesPortCommand.DownloadUpdate,
            reduceUpdatesKey(available, downloadFocus, UpdatesKey.Ok).command,
        )
        val deferFocus = focusAction(available, id = UpdatesActionId.DEFER)
        assertEquals(
            UpdatesPortCommand.DeferUpdate,
            reduceUpdatesKey(available, deferFocus, UpdatesKey.Ok).command,
        )

        val downloading = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.InProgress("1.2.0", 1000L, 2000L),
            activeOperation = UpdatesActiveOperation(UpdatesOperationKind.DOWNLOAD),
        )
        val cancelFocus = focusAction(downloading, id = UpdatesActionId.CANCEL)
        assertEquals(
            UpdatesPortCommand.CancelActiveOperation,
            reduceUpdatesKey(downloading, cancelFocus, UpdatesKey.Ok).command,
        )

        val failed = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Failed(
                versionName = "1.2.0",
                failure = UpdatesFailure.Offline(timeout = true),
            ),
            lastFailedOperation = UpdatesOperationKind.DOWNLOAD,
            lastFailure = UpdatesFailure.Offline(timeout = true),
        )
        val retryFocus = focusAction(failed, id = UpdatesActionId.RETRY)
        assertEquals(
            UpdatesPortCommand.RetryLastOperation,
            reduceUpdatesKey(failed, retryFocus, UpdatesKey.Ok).command,
        )
        val deleteFocus = focusAction(failed, id = UpdatesActionId.DELETE)
        assertEquals(
            UpdatesPortCommand.DeleteDownload,
            reduceUpdatesKey(failed, deleteFocus, UpdatesKey.Ok).command,
        )

        val checkFailed = syntheticSnapshot(
            checkStatus = UpdatesCheckStatus.FAILED,
            lastFailure = UpdatesFailure.Offline(timeout = false),
            lastFailedOperation = UpdatesOperationKind.CHECK,
        )
        val checkFocus = focusAction(checkFailed, id = UpdatesActionId.CHECK_NOW)
        assertEquals(
            UpdatesPortCommand.CheckNow,
            reduceUpdatesKey(checkFailed, checkFocus, UpdatesKey.Ok).command,
        )
        val retryCheckFocus = focusAction(checkFailed, id = UpdatesActionId.RETRY)
        assertEquals(
            UpdatesPortCommand.RetryLastOperation,
            reduceUpdatesKey(checkFailed, retryCheckFocus, UpdatesKey.Ok).command,
        )
    }

    @Test
    fun longReleaseNotesAreReachableAndScrollWithDPad() {
        val snapshot = syntheticAvailableSnapshot(
            update = syntheticAvailableUpdate(
                releaseNotes = (1..40).joinToString("\n") { "שורה $it" },
            ),
        )
        val actions = UpdatesLocalState()
        val upToModes = reduceUpdatesKey(snapshot, actions, UpdatesKey.Up)
        assertEquals(UpdatesFocusArea.MODES, upToModes.local.focusArea)
        val upToNotes = reduceUpdatesKey(snapshot, upToModes.local, UpdatesKey.Up)
        assertEquals(UpdatesFocusArea.NOTES, upToNotes.local.focusArea)
        assertEquals(0, upToNotes.notesScrollSteps)
        assertTrue(buildUpdatesUi(snapshot, upToNotes.local).hintText.contains("גלילה"))

        val down = reduceUpdatesKey(snapshot, upToNotes.local, UpdatesKey.Down)
        assertEquals(UpdatesFocusArea.NOTES, down.local.focusArea)
        assertEquals(1, down.notesScrollSteps)
        assertNull(down.command)
        val up = reduceUpdatesKey(snapshot, upToNotes.local, UpdatesKey.Up)
        assertEquals(-1, up.notesScrollSteps)
        val left = reduceUpdatesKey(snapshot, upToNotes.local, UpdatesKey.Left)
        assertEquals(UpdatesFocusArea.MODES, left.local.focusArea)
        val right = reduceUpdatesKey(snapshot, upToNotes.local, UpdatesKey.Right)
        assertEquals(UpdatesFocusArea.MODES, right.local.focusArea)
        val ok = reduceUpdatesKey(snapshot, upToNotes.local, UpdatesKey.Ok)
        assertNull(ok.command)
        assertEquals(UpdatesFocusArea.NOTES, ok.local.focusArea)

        // Without an available release (and thus no notes region), Up from modes keeps MODES -> ACTIONS.
        val noNotes = syntheticSnapshot(checkStatus = UpdatesCheckStatus.UP_TO_DATE)
        val modes = UpdatesLocalState(focusArea = UpdatesFocusArea.MODES)
        val fallback = reduceUpdatesKey(noNotes, modes, UpdatesKey.Up)
        assertEquals(UpdatesFocusArea.ACTIONS, fallback.local.focusArea)
    }

    @Test
    fun commandOutcomeMessagesAreTruthfulForSuccessAndRejection() {
        val local = UpdatesLocalState()
        val modeAccepted = applyUpdatesCommandOutcome(
            local,
            UpdatesPortCommand.SetMode(UpdatesMode.CHECK_NOTIFY),
            UpdatesCommandOutcome.Accepted,
        )
        assertEquals(UpdatesMessageKind.Info, modeAccepted.message!!.kind)
        assertTrue(modeAccepted.message!!.text.contains("המצב נשמר"))

        val modeScheduleFailed = applyUpdatesCommandOutcome(
            local,
            UpdatesPortCommand.SetMode(UpdatesMode.CHECK_NOTIFY),
            UpdatesCommandOutcome.Rejected(UpdatesRejection.SCHEDULING_FAILED),
        )
        assertEquals(UpdatesMessageKind.Error, modeScheduleFailed.message!!.kind)
        assertTrue(modeScheduleFailed.message!!.text.contains("תזמון"))

        val trustRejected = applyUpdatesCommandOutcome(
            local,
            UpdatesPortCommand.CheckNow,
            UpdatesCommandOutcome.Rejected(UpdatesRejection.TRUST_UNAVAILABLE),
        )
        assertTrue(trustRejected.message!!.text.contains("עוגן האמון"))

        val foregroundRejected = applyUpdatesCommandOutcome(
            local,
            UpdatesPortCommand.ApproveLocalInstall,
            UpdatesCommandOutcome.Rejected(UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL),
        )
        assertTrue(foregroundRejected.message!!.text.contains("שלט בלבד"))
        assertFalse(foregroundRejected.installConfirmVisible)
    }
}
