package io.github.davidrotner.masach.ui.updates

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdatesPresentationTest {
    @Test
    fun missingTrustShowsUnavailableAndHidesAllUntrustedUpdateData() {
        val leak = syntheticAvailableUpdate(
            versionName = "9.9.9",
            versionCode = 99L,
            sizeBytes = 42_000_000L,
            releaseNotes = "סוד לא אמין",
        )
        val snapshot = syntheticSnapshot(
            trustAnchorConfigured = false,
            checkStatus = UpdatesCheckStatus.UPDATE_AVAILABLE,
            availableUpdate = leak,
            downloadState = UpdatesDownloadState.Completed(
                versionName = "9.9.9",
                sizeBytes = 42_000_000L,
            ),
            installState = UpdatesInstallState.AwaitingSystemConfirmation(
                versionName = "9.9.9",
                versionCode = 99L,
                userActionPending = true,
            ),
            permissions = UpdatesPermissions(),
        )
        val ui = buildUpdatesUi(snapshot, UpdatesLocalState())

        assertEquals(UpdatesAvailability.TrustUnavailable, ui.availability)
        assertEquals(UPDATES_TRUST_UNAVAILABLE_TITLE, ui.statusTitle)
        assertTrue(ui.statusBody.contains("לאמת עדכונים"))
        assertEquals("1.1.0 (קוד 2)", ui.installedVersionText)
        assertNull(ui.updateVersionText)
        assertNull(ui.updateSizeText)
        assertNull(ui.notesTitle)
        assertNull(ui.notesText)
        assertNull(ui.progress)
        assertNull(ui.action(UpdatesActionId.DOWNLOAD))
        assertNull(ui.action(UpdatesActionId.INSTALL_NOW))
        assertNull(ui.action(UpdatesActionId.DELETE))
        assertNull(ui.action(UpdatesActionId.DEFER))
        assertNotNull(ui.action(UpdatesActionId.CHECK_NOW))
        assertTrue(ui.action(UpdatesActionId.CHECK_NOW)!!.enabled)

        val allText = ui.allDisplayText()
        assertFalse(allText.contains("9.9.9"))
        assertFalse(allText.contains("סוד לא אמין"))
        assertFalse(allText.contains(UPDATES_CURRENT_TITLE))
        assertTrue(ui.banners.isEmpty())
    }

    @Test
    fun currentAvailableAndFailureAreDistinctTrustedStates() {
        val current = buildUpdatesUi(
            syntheticSnapshot(checkStatus = UpdatesCheckStatus.UP_TO_DATE),
            UpdatesLocalState(),
        )
        assertEquals(UPDATES_CURRENT_TITLE, current.statusTitle)
        assertTrue(current.availability is UpdatesAvailability.Current)
        assertEquals("1.1.0 (קוד 2)", current.installedVersionText)
        assertEquals(formatLastSuccessfulCheck(1_797_424_496L), current.lastSuccessfulCheckText)
        assertTrue(current.banners.none { it.id == UpdatesBannerId.DOWNLOAD_FAILED })
        assertFalse(current.allDisplayText().contains(UPDATES_CHECK_FAILED_TITLE))

        val update = syntheticAvailableUpdate()
        val available = buildUpdatesUi(
            syntheticAvailableSnapshot(update = update),
            UpdatesLocalState(),
        )
        assertTrue(available.availability is UpdatesAvailability.UpdateAvailable)
        assertEquals("גרסה זמינה: 1.2.0 (קוד 3)", available.updateVersionText)
        assertTrue(available.updateSizeText!!.contains("2.02 MB"))
        assertTrue(available.updateSizeText!!.contains("2120000"))
        assertEquals("שינויים", available.notesTitle)
        assertTrue(available.notesText!!.contains("<b>טקסט גולמי</b> &"))
        assertFalse(available.allDisplayText().contains(UPDATES_CURRENT_TITLE))
        assertTrue(available.action(UpdatesActionId.DOWNLOAD)!!.enabled)
        assertTrue(available.action(UpdatesActionId.DEFER)!!.enabled)
        assertNull(available.action(UpdatesActionId.INSTALL_NOW))

        val failure = buildUpdatesUi(
            syntheticSnapshot(
                checkStatus = UpdatesCheckStatus.FAILED,
                availableUpdate = update,
                lastFailure = UpdatesFailure.Offline(timeout = false),
                lastFailedOperation = UpdatesOperationKind.CHECK,
            ),
            UpdatesLocalState(),
        )
        assertTrue(failure.availability is UpdatesAvailability.Failed)
        assertEquals(UPDATES_CHECK_FAILED_TITLE, failure.statusTitle)
        assertTrue(failure.statusBody.contains("אין חיבור לרשת"))
        assertTrue(failure.allDisplayText().contains("אפשר לנסות שוב"))
        assertNull(failure.updateVersionText)
        assertNull(failure.notesText)
        assertTrue(failure.action(UpdatesActionId.RETRY)!!.enabled)
        assertTrue(failure.action(UpdatesActionId.CHECK_NOW)!!.enabled)
        assertFalse(failure.allDisplayText().contains(UPDATES_CURRENT_TITLE))
    }

    @Test
    fun downloadProgressAndPostDownloadActionsAreRenderable() {
        val progressSnapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.InProgress(
                versionName = "1.2.0",
                bytesDownloaded = 530_000L,
                totalBytes = 2_120_000L,
            ),
            activeOperation = UpdatesActiveOperation(UpdatesOperationKind.DOWNLOAD),
        )
        val progressUi = buildUpdatesUi(progressSnapshot, UpdatesLocalState())
        val progress = progressUi.progress
        assertNotNull(progress)
        assertEquals(25, progress!!.percent)
        assertEquals(0.25f, progress.fraction, 0.0001f)
        assertTrue(progress.text.contains("25%"))
        assertTrue(progressUi.action(UpdatesActionId.CANCEL)!!.enabled)
        assertEquals("ביטול ההורדה", progressUi.action(UpdatesActionId.CANCEL)!!.label)
        assertNull(progressUi.action(UpdatesActionId.DOWNLOAD))
        assertNull(progressUi.action(UpdatesActionId.INSTALL_NOW))

        val completedSnapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
        )
        val completedUi = buildUpdatesUi(completedSnapshot, UpdatesLocalState())
        assertEquals(
            "התקן עכשיו",
            completedUi.action(UpdatesActionId.INSTALL_NOW)!!.label,
        )
        assertTrue(completedUi.action(UpdatesActionId.INSTALL_NOW)!!.enabled)
        assertTrue(completedUi.action(UpdatesActionId.DELETE)!!.enabled)
        assertTrue(completedUi.action(UpdatesActionId.DEFER)!!.enabled)
        assertTrue(completedUi.banner(UpdatesBannerId.DOWNLOAD_COMPLETED) != null)

        val awaitingSnapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
            installState = UpdatesInstallState.AwaitingSystemConfirmation(
                versionName = "1.2.0",
                versionCode = 3L,
                userActionPending = true,
            ),
        )
        val awaitingUi = buildUpdatesUi(awaitingSnapshot, UpdatesLocalState())
        val installAction = awaitingUi.action(UpdatesActionId.INSTALL_NOW)!!
        assertFalse(installAction.enabled)
        assertTrue(installAction.label.contains("ממתין לאישור מערכת"))
        assertTrue(awaitingUi.banner(UpdatesBannerId.INSTALL_AWAITING)!!.text.contains("בשלט בלבד"))
        assertTrue(awaitingUi.allDisplayText().contains("מערכת Android"))
    }

    @Test
    fun failedDownloadShowsRetryDeleteAndSpaceMessage() {
        val ui = buildUpdatesUi(
            syntheticAvailableSnapshot(
                downloadState = UpdatesDownloadState.Failed(
                    versionName = "1.2.0",
                    failure = UpdatesFailure.InsufficientSpace(
                        requiredBytes = 48_000_000L,
                        availableBytes = 10_000_000L,
                    ),
                ),
                lastFailure = UpdatesFailure.InsufficientSpace(
                    requiredBytes = 48_000_000L,
                    availableBytes = 10_000_000L,
                ),
                lastFailedOperation = UpdatesOperationKind.DOWNLOAD,
            ),
            UpdatesLocalState(),
        )
        val retry = ui.action(UpdatesActionId.RETRY)
        assertNotNull(retry)
        assertEquals("נסה שוב להורדה", retry!!.label)
        assertTrue(retry.enabled)
        assertTrue(ui.action(UpdatesActionId.DELETE)!!.enabled)
        assertNull(ui.action(UpdatesActionId.DOWNLOAD))
        val banner = ui.banner(UpdatesBannerId.DOWNLOAD_FAILED)
        assertNotNull(banner)
        assertTrue(banner!!.text.contains("אין מספיק מקום פנוי"))
        assertTrue(banner.text.contains("נדרש"))
        assertTrue(ui.action(UpdatesActionId.DEFER)!!.enabled)
    }

    @Test
    fun modesAndMissingPermissionsAreClearAndActionable() {
        val permissions = UpdatesPermissions(
            internetGranted = true,
            networkStateGranted = false,
            installPackagesGranted = false,
            notificationsGranted = false,
            deviceApi = 34,
        )
        val snapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
            permissions = permissions,
            mode = UpdatesMode.CHECK_NOTIFY,
        )
        val ui = buildUpdatesUi(snapshot, UpdatesLocalState())

        assertEquals(
            listOf(UpdatesMode.MANUAL, UpdatesMode.CHECK_NOTIFY, UpdatesMode.AUTO_DOWNLOAD),
            ui.modes.map { it.mode },
        )
        assertEquals(1, ui.modes.count { it.selected })
        assertTrue(ui.modes.first { it.mode == UpdatesMode.CHECK_NOTIFY }.selected)
        assertTrue(ui.modes.all { it.label.isNotBlank() && it.description.isNotBlank() })

        val install = ui.action(UpdatesActionId.OPEN_INSTALL_PERMISSION)
        assertNotNull(install)
        assertTrue(install!!.enabled)
        val installNow = ui.action(UpdatesActionId.INSTALL_NOW)!!
        assertFalse(installNow.enabled)
        assertTrue(installNow.disabledReason!!.contains("הרשאת התקנה"))
        assertTrue(ui.banner(UpdatesBannerId.INSTALL_PERMISSION)!!.text.contains("הרשאת התקנה"))
        assertEquals(
            UpdatesActionId.OPEN_INSTALL_PERMISSION,
            ui.banner(UpdatesBannerId.INSTALL_PERMISSION)!!.actionId,
        )
        assertTrue(ui.banner(UpdatesBannerId.NETWORK_STATE_PERMISSION)!!.text.contains("ACCESS_NETWORK_STATE"))
        assertTrue(ui.banner(UpdatesBannerId.NOTIFICATIONS_PERMISSION)!!.text.contains("התראות"))
        val notifAction = ui.action(UpdatesActionId.REQUEST_NOTIFICATION_PERMISSION)
        assertNotNull(notifAction)
        assertTrue(notifAction!!.enabled)

        val internetMissing = buildUpdatesUi(
            syntheticAvailableSnapshot(
                permissions = UpdatesPermissions(
                    internetGranted = false,
                    installPackagesGranted = true,
                    notificationsGranted = true,
                ),
            ),
            UpdatesLocalState(),
        )
        assertFalse(internetMissing.action(UpdatesActionId.CHECK_NOW)!!.enabled)
        assertTrue(internetMissing.action(UpdatesActionId.CHECK_NOW)!!.disabledReason!!.contains("INTERNET"))
        assertTrue(internetMissing.banner(UpdatesBannerId.INTERNET_PERMISSION)!!.text.contains("INTERNET"))
        assertFalse(internetMissing.action(UpdatesActionId.DOWNLOAD)!!.enabled)

        val unsupportedDevice = buildUpdatesUi(
            syntheticSnapshot(
                permissions = UpdatesPermissions(deviceApi = 27),
            ),
            UpdatesLocalState(),
        )
        assertTrue(unsupportedDevice.availability is UpdatesAvailability.UnsupportedDevice)
        assertTrue(unsupportedDevice.statusBody.contains("API 27"))
        assertFalse(unsupportedDevice.action(UpdatesActionId.CHECK_NOW)!!.enabled)

        val manualWithNoNotifications = buildUpdatesUi(
            syntheticSnapshot(
                permissions = UpdatesPermissions(notificationsGranted = false),
                mode = UpdatesMode.MANUAL,
            ),
            UpdatesLocalState(),
        )
        assertNull(manualWithNoNotifications.banner(UpdatesBannerId.NOTIFICATIONS_PERMISSION))
    }

    @Test
    fun installConfirmationIsExplicitlyLocalOnlyAndDefaultsToCancel() {
        val snapshot = syntheticAvailableSnapshot(
            downloadState = UpdatesDownloadState.Completed(
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
            ),
        )
        val local = UpdatesLocalState(installConfirmVisible = true)
        val ui = buildUpdatesUi(snapshot, local)
        val modal = ui.modal
        assertNotNull(modal)
        assertEquals(UpdatesDialogFocus.CANCEL, modal!!.focused)
        assertEquals("אשר התקנה", modal.confirmLabel)
        assertEquals("ביטול", modal.cancelLabel)
        assertTrue(modal.title.contains("מקומית"))
        assertTrue(modal.body.contains("לשלט בלבד"))
        assertTrue(modal.body.contains("טלפון"))
        assertTrue(modal.body.contains("שרת"))
        assertTrue(modal.versionLine.contains("1.2.0"))
        assertTrue(ui.hintText.contains("BACK ביטול"))
    }

    @Test
    fun runtimeUnavailableFallbackShowsTruthfulNoDataState() {
        val snapshot = syntheticSnapshot(
            runtimeAvailable = false,
            permissions = UpdatesPermissions(installPackagesGranted = false),
        )
        val ui = buildUpdatesUi(snapshot, UpdatesLocalState())
        assertTrue(ui.availability is UpdatesAvailability.RuntimeUnavailable)
        assertEquals(UPDATES_TRUST_UNAVAILABLE_TITLE, ui.statusTitle)
        assertTrue(ui.statusBody.contains("מנוע העדכונים אינו מחובר"))
        assertNull(ui.updateVersionText)
        assertNull(ui.updateSizeText)
        assertNull(ui.notesText)
        assertNull(ui.progress)
        assertTrue(ui.actions.isEmpty())
        assertTrue(ui.banners.isEmpty())
        assertNull(ui.modal)
        assertFalse(ui.allDisplayText().contains(UPDATES_CURRENT_TITLE))

        val port = UnavailableUpdatesPort { UpdatesPermissions(deviceApi = 34) }
        assertEquals(UpdatesAvailability.RuntimeUnavailable, mapAvailability(port.currentSnapshot()))
        assertEquals(34, port.currentSnapshot().permissions.deviceApi)
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.RUNTIME_UNAVAILABLE),
            port.dispatch(UpdatesPortCommand.CheckNow),
        )
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.RUNTIME_UNAVAILABLE),
            port.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )
        assertTrue(
            updatesRejectionMessage(UpdatesRejection.RUNTIME_UNAVAILABLE)
                .contains("אינו מחובר"),
        )
    }

    @Test
    fun formattingUsesDeterministicUtcAndByteUnits() {
        assertEquals("טרם בוצעה בדיקה", formatLastSuccessfulCheck(null))
        assertEquals(
            "16/12/2026 12:34",
            formatLastSuccessfulCheck(1_797_424_496L, java.time.ZoneOffset.UTC, java.time.LocalDate.of(2026, 1, 1)),
        )
        assertEquals(
            "היום ב־12:34",
            formatLastSuccessfulCheck(1_797_424_496L, java.time.ZoneOffset.UTC, java.time.LocalDate.of(2026, 12, 16)),
        )
        assertEquals("512 בתים", formatByteSize(512L))
        assertEquals("1.00 MB (1048576 בתים)", formatByteSize(1_048_576L))
        assertEquals("2.02 MB (2120000 בתים)", formatByteSize(2_120_000L))
        assertEquals("לא זמין", formatByteSize(-1L))
        assertEquals("1.1.0 (קוד 2)", formatInstalledVersion("1.1.0", 2L))
        assertEquals("לא זמין", formatInstalledVersion(null, null))
        assertEquals(UpdatesMode.MANUAL, UpdatesMode.fromWireValue("manual"))
        assertEquals(UpdatesMode.CHECK_NOTIFY, UpdatesMode.fromWireValue("check_notify"))
        assertEquals(UpdatesMode.AUTO_DOWNLOAD, UpdatesMode.fromWireValue("check_auto_download"))
        assertNull(UpdatesMode.fromWireValue("beta"))
        assertNull(UpdatesMode.fromWireValue(null))
    }
}
