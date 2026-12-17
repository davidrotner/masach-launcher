package io.github.davidrotner.masach.update.runtime

import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateEvent
import io.github.davidrotner.masach.update.engine.UpdateMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateNotificationPolicyTest {
    @Test
    fun automaticVerifiedUpdatePostsAvailableOnlyOutsideManualWithConsent() {
        val event = UpdateEvent.CheckFinished(
            operationId = "check-1",
            origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
            status = UpdateCheckStatus.UPDATE_AVAILABLE,
            versionName = "1.2.0",
            versionCode = 3,
        )

        val notify = UpdateNotificationPolicy.decide(
            event,
            UpdateMode.CHECK_AND_NOTIFY,
            notificationsAllowed = true,
        )
        assertEquals(
            UpdateNotificationDecision.Post(
                UpdateNotificationContent(
                    UpdateNotificationKind.UPDATE_AVAILABLE,
                    "1.2.0",
                    3,
                ),
            ),
            notify,
        )
        assertEquals(
            UpdateNotificationDecision.Post(
                UpdateNotificationContent(
                    UpdateNotificationKind.UPDATE_AVAILABLE,
                    "1.2.0",
                    3,
                ),
            ),
            UpdateNotificationPolicy.decide(event, UpdateMode.AUTO_DOWNLOAD, true),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(event, UpdateMode.MANUAL, true),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(event, UpdateMode.CHECK_AND_NOTIFY, false),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                event.copy(origin = UpdateCommandOrigin.TV_LOCAL),
                UpdateMode.CHECK_AND_NOTIFY,
                true,
            ),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                event.copy(origin = UpdateCommandOrigin.OWNER_PHONE),
                UpdateMode.CHECK_AND_NOTIFY,
                true,
            ),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                event.copy(versionName = null),
                UpdateMode.CHECK_AND_NOTIFY,
                true,
            ),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                event.copy(versionCode = null),
                UpdateMode.CHECK_AND_NOTIFY,
                true,
            ),
        )
    }

    @Test
    fun automaticDownloadCompletedPostsReadyOnlyInAutoModeWithConsent() {
        val event = UpdateEvent.DownloadFinished(
            operationId = "download-1",
            origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
            versionName = "1.2.0",
            completed = true,
        )

        val notify = UpdateNotificationPolicy.decide(event, UpdateMode.AUTO_DOWNLOAD, true)
        assertEquals(
            UpdateNotificationDecision.Post(
                UpdateNotificationContent(
                    UpdateNotificationKind.READY_TO_INSTALL,
                    "1.2.0",
                ),
            ),
            notify,
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(event, UpdateMode.CHECK_AND_NOTIFY, true),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(event, UpdateMode.MANUAL, true),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(event, UpdateMode.AUTO_DOWNLOAD, false),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                event.copy(origin = UpdateCommandOrigin.TV_LOCAL),
                UpdateMode.AUTO_DOWNLOAD,
                true,
            ),
        )
    }

    @Test
    fun failuresCancellationsAndLocalInstallEventsDoNotPost() {
        val events = listOf(
            UpdateEvent.CheckFinished(
                operationId = "c",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.FAILED,
                error = UpdateEngineError.Offline(timeout = false),
            ),
            UpdateEvent.CheckFinished(
                operationId = "c",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UPDATE_AVAILABLE,
                cancelled = true,
                versionName = "1.2.0",
                versionCode = 3,
            ),
            UpdateEvent.DownloadFinished(
                operationId = "d",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                versionName = "1.2.0",
                completed = false,
                error = UpdateEngineError.Offline(timeout = true),
            ),
            UpdateEvent.DownloadFinished(
                operationId = "d",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                versionName = "1.2.0",
                completed = false,
                cancelled = true,
                error = UpdateEngineError.Cancelled,
            ),
            UpdateEvent.InstallStarted("i", "r", "1.2.0", 3),
            UpdateEvent.InstallApprovalRejected(
                io.github.davidrotner.masach.update.engine.UpdateCommandRejection.LocalApprovalRequired,
            ),
        )
        for (event in events) {
            assertEquals(
                event.toString(),
                UpdateNotificationDecision.None,
                UpdateNotificationPolicy.decide(event, UpdateMode.AUTO_DOWNLOAD, true),
            )
        }
    }

    @Test
    fun cancellationEventsClearStaleNotifications() {
        val events = listOf(
            UpdateEvent.CheckFinished(
                operationId = "c",
                origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
                status = UpdateCheckStatus.UP_TO_DATE,
                versionName = "1.1.0",
                versionCode = 2,
            ),
            UpdateEvent.DownloadDeleted(UpdateCommandOrigin.TV_LOCAL, "1.2.0"),
            UpdateEvent.UpdateDeferred(UpdateCommandOrigin.TV_LOCAL, "1.2.0", 3),
            UpdateEvent.InstallConfirmed("i", 3, "1.2.0", 2),
            UpdateEvent.ModeChanged(
                origin = UpdateCommandOrigin.TV_LOCAL,
                previousMode = UpdateMode.CHECK_AND_NOTIFY,
                mode = UpdateMode.MANUAL,
            ),
        )
        for (event in events) {
            assertEquals(
                event.toString(),
                UpdateNotificationDecision.Cancel,
                UpdateNotificationPolicy.decide(event, UpdateMode.AUTO_DOWNLOAD, true),
            )
        }
        assertEquals(
            UpdateNotificationDecision.Cancel,
            UpdateNotificationPolicy.decide(
                UpdateEvent.DownloadDeleted(UpdateCommandOrigin.TV_LOCAL, "1.2.0"),
                UpdateMode.MANUAL,
                notificationsAllowed = false,
            ),
        )
        assertEquals(
            UpdateNotificationDecision.None,
            UpdateNotificationPolicy.decide(
                UpdateEvent.ModeChanged(
                    UpdateCommandOrigin.TV_LOCAL,
                    UpdateMode.MANUAL,
                    UpdateMode.CHECK_AND_NOTIFY,
                ),
                UpdateMode.CHECK_AND_NOTIFY,
                true,
            ),
        )
    }

    @Test
    fun consentRequiresPermissionOnApi33AndEnabledChannel() {
        assertTrue(UpdateNotificationConsent.isAllowed(28, false, true, false))
        assertTrue(UpdateNotificationConsent.isAllowed(33, true, true, false))
        assertFalse(UpdateNotificationConsent.isAllowed(33, false, true, false))
        assertFalse(UpdateNotificationConsent.isAllowed(34, true, false, false))
        assertFalse(UpdateNotificationConsent.isAllowed(34, true, true, true))
        assertFalse(UpdateNotificationConsent.isAllowed(28, true, false, false))
    }
}
