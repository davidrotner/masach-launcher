package io.github.davidrotner.masach.update.runtime

import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateEvent
import io.github.davidrotner.masach.update.engine.UpdateMode

enum class UpdateNotificationKind {
    UPDATE_AVAILABLE,
    READY_TO_INSTALL,
}

data class UpdateNotificationContent(
    val kind: UpdateNotificationKind,
    val versionName: String,
    val versionCode: Int? = null,
)

sealed interface UpdateNotificationDecision {
    data object None : UpdateNotificationDecision
    data object Cancel : UpdateNotificationDecision
    data class Post(val content: UpdateNotificationContent) : UpdateNotificationDecision
}

/**
 * Pure notification decision policy for R2a background results.
 *
 * - Only automatic scheduler results can post notifications; manual checks and
 *   TV-local interactions are presented by the Updates screen itself.
 * - Manual mode never posts. Platform notification consent is required for
 *   every post and is re-checked by the Android sink before delivery.
 * - A verified automatic UPDATE_AVAILABLE posts an "available" notification;
 *   a verified automatic completed download in AUTO_DOWNLOAD posts a
 *   "ready to install" notification. Failure/cancellation posts nothing.
 * - Mode opt-out to manual, deletion/defers, installed confirmation and
 *   verified up-to-date results cancel any existing update notification.
 */
object UpdateNotificationPolicy {
    fun decide(
        event: UpdateEvent,
        mode: UpdateMode,
        notificationsAllowed: Boolean,
    ): UpdateNotificationDecision = when (event) {
        is UpdateEvent.CheckFinished -> when {
            event.status == UpdateCheckStatus.UP_TO_DATE -> UpdateNotificationDecision.Cancel
            event.origin == UpdateCommandOrigin.AUTOMATIC_SCHEDULER &&
                event.status == UpdateCheckStatus.UPDATE_AVAILABLE &&
                !event.cancelled &&
                notificationsAllowed &&
                mode != UpdateMode.MANUAL &&
                !event.versionName.isNullOrBlank() &&
                event.versionCode != null &&
                event.versionCode > 0 -> UpdateNotificationDecision.Post(
                UpdateNotificationContent(
                    kind = UpdateNotificationKind.UPDATE_AVAILABLE,
                    versionName = event.versionName,
                    versionCode = event.versionCode,
                ),
            )

            else -> UpdateNotificationDecision.None
        }

        is UpdateEvent.DownloadFinished -> {
            if (event.origin == UpdateCommandOrigin.AUTOMATIC_SCHEDULER &&
                event.completed &&
                !event.cancelled &&
                mode == UpdateMode.AUTO_DOWNLOAD &&
                notificationsAllowed &&
                !event.versionName.isNullOrBlank()
            ) {
                UpdateNotificationDecision.Post(
                    UpdateNotificationContent(
                        kind = UpdateNotificationKind.READY_TO_INSTALL,
                        versionName = event.versionName,
                    ),
                )
            } else {
                UpdateNotificationDecision.None
            }
        }

        is UpdateEvent.DownloadDeleted -> UpdateNotificationDecision.Cancel
        is UpdateEvent.UpdateDeferred -> UpdateNotificationDecision.Cancel
        is UpdateEvent.InstallConfirmed -> UpdateNotificationDecision.Cancel
        is UpdateEvent.ModeChanged -> if (event.mode == UpdateMode.MANUAL) {
            UpdateNotificationDecision.Cancel
        } else {
            UpdateNotificationDecision.None
        }

        else -> UpdateNotificationDecision.None
    }
}
