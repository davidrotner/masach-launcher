package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundEngine
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundMode
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundOutcome
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundRequest
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundRuntime

fun UpdateBackgroundMode.toUpdateMode(): UpdateMode = when (this) {
    UpdateBackgroundMode.MANUAL -> UpdateMode.MANUAL
    UpdateBackgroundMode.CHECK_NOTIFY -> UpdateMode.CHECK_AND_NOTIFY
    UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD -> UpdateMode.AUTO_DOWNLOAD
}

fun UpdateMode.toBackgroundMode(): UpdateBackgroundMode = when (this) {
    UpdateMode.MANUAL -> UpdateBackgroundMode.MANUAL
    UpdateMode.CHECK_AND_NOTIFY -> UpdateBackgroundMode.CHECK_NOTIFY
    UpdateMode.AUTO_DOWNLOAD -> UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD
}

/**
 * Scheduler-facing adapter over the shared [UpdateCoordinator].
 *
 * Implements the narrow [UpdateBackgroundEngine] contract used by
 * `update.scheduling` without adding any install/approval surface:
 * - runs a verified check on any connected network (metered included);
 * - deduplicates against manual/remote checks and downloads and returns
 *   ALREADY_IN_PROGRESS while another operation is active;
 * - CHECK_NOTIFY returns verified UPDATE_AVAILABLE / UP_TO_DATE only;
 * - CHECK_AUTO_DOWNLOAD calls [UpdateBackgroundRequest.canAutoDownload] with
 *   the verified APK size before downloading; if false (metered, mode, storage
 *   or reserve) it keeps the verified result and returns UPDATE_AVAILABLE;
 * - returns DOWNLOADED only after the download+real install-validator
 *   verification completed; never installs or opens approval;
 * - propagates [UpdateBackgroundRequest.cancellation] into the engine's
 *   check/download cancellation checks and returns CANCELLED when stopped;
 * - never reports UP_TO_DATE without a verified signed response.
 */
class UpdateBackgroundEngineAdapter(
    private val coordinator: UpdateCoordinator,
) : UpdateBackgroundEngine {
    override fun runBackgroundUpdate(request: UpdateBackgroundRequest): UpdateBackgroundOutcome {
        if (request.mode == UpdateBackgroundMode.MANUAL) {
            return UpdateBackgroundOutcome.FAILED
        }
        val cancellation = request.cancellation
        if (cancellation.isCancelled()) return UpdateBackgroundOutcome.CANCELLED
        if (!coordinator.awaitInitializedForBackground(cancellation)) {
            return if (cancellation.isCancelled()) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                UpdateBackgroundOutcome.FAILED
            }
        }
        val mode = request.mode.toUpdateMode()
        val checkStart = coordinator.startAutomaticCheck(cancellation, mode)
        val checkOperationId = when (checkStart) {
            is UpdateCommandResult.Accepted -> checkStart.operationId
            is UpdateCommandResult.Deduplicated -> return UpdateBackgroundOutcome.ALREADY_IN_PROGRESS
            is UpdateCommandResult.Rejected -> return mapStartRejection(checkStart.rejection)
        }
        val checkCompletion = coordinator.awaitOperationCompletion(
            operationId = checkOperationId,
            cancellation = cancellation,
        )
        if (checkCompletion == null) {
            return if (cancellation.isCancelled()) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                UpdateBackgroundOutcome.FAILED
            }
        }
        if (checkCompletion.cancelled || cancellation.isCancelled()) {
            return UpdateBackgroundOutcome.CANCELLED
        }
        if (checkCompletion.error != null) {
            return if (checkCompletion.error == UpdateEngineError.Cancelled) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                UpdateBackgroundOutcome.FAILED
            }
        }
        when (checkCompletion.checkStatus) {
            UpdateCheckStatus.UP_TO_DATE -> return UpdateBackgroundOutcome.UP_TO_DATE
            UpdateCheckStatus.UPDATE_AVAILABLE -> Unit
            else -> return UpdateBackgroundOutcome.FAILED
        }
        val sizeBytes = checkCompletion.availableSizeBytes
            ?: return UpdateBackgroundOutcome.FAILED
        if (mode != UpdateMode.AUTO_DOWNLOAD) {
            return UpdateBackgroundOutcome.UPDATE_AVAILABLE
        }
        if (!request.canAutoDownload(sizeBytes)) {
            return UpdateBackgroundOutcome.UPDATE_AVAILABLE
        }
        if (checkCompletion.downloadState is UpdateDownloadState.Completed) {
            return UpdateBackgroundOutcome.DOWNLOADED
        }
        val downloadStart = coordinator.startAutomaticDownload(cancellation, mode)
        val downloadOperationId = when (downloadStart) {
            is UpdateCommandResult.Accepted -> downloadStart.operationId
            is UpdateCommandResult.Deduplicated -> return UpdateBackgroundOutcome.ALREADY_IN_PROGRESS
            is UpdateCommandResult.Rejected -> return mapDownloadStartRejection(downloadStart.rejection)
        }
        val downloadCompletion = coordinator.awaitOperationCompletion(
            operationId = downloadOperationId,
            cancellation = cancellation,
        )
        if (downloadCompletion == null) {
            return if (cancellation.isCancelled()) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                UpdateBackgroundOutcome.FAILED
            }
        }
        if (downloadCompletion.cancelled || cancellation.isCancelled()) {
            return UpdateBackgroundOutcome.CANCELLED
        }
        if (downloadCompletion.error != null) {
            return if (downloadCompletion.error == UpdateEngineError.Cancelled) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                UpdateBackgroundOutcome.FAILED
            }
        }
        return if (downloadCompletion.downloadState is UpdateDownloadState.Completed) {
            UpdateBackgroundOutcome.DOWNLOADED
        } else {
            UpdateBackgroundOutcome.FAILED
        }
    }

    private fun mapStartRejection(rejection: UpdateCommandRejection): UpdateBackgroundOutcome =
        when (rejection) {
            is UpdateCommandRejection.OperationInProgress,
            UpdateCommandRejection.InstallInProgress,
            -> UpdateBackgroundOutcome.ALREADY_IN_PROGRESS

            else -> UpdateBackgroundOutcome.FAILED
        }

    private fun mapDownloadStartRejection(rejection: UpdateCommandRejection): UpdateBackgroundOutcome {
        return when (rejection) {
            UpdateCommandRejection.AlreadyDownloaded -> {
                val download = coordinator.state.value.downloadState
                if (download is UpdateDownloadState.Completed) {
                    UpdateBackgroundOutcome.DOWNLOADED
                } else {
                    UpdateBackgroundOutcome.FAILED
                }
            }

            is UpdateCommandRejection.OperationInProgress,
            UpdateCommandRejection.InstallInProgress,
            -> UpdateBackgroundOutcome.ALREADY_IN_PROGRESS

            else -> UpdateBackgroundOutcome.FAILED
        }
    }
}

/** Wiring helper for Application startup (manifest/Application edits remain integration work). */
object UpdateBackgroundEngineIntegration {
    @JvmStatic
    fun adapter(coordinator: UpdateCoordinator): UpdateBackgroundEngine =
        UpdateBackgroundEngineAdapter(coordinator)

    @JvmStatic
    fun install(coordinator: UpdateCoordinator) {
        UpdateBackgroundRuntime.installEngine(UpdateBackgroundEngineAdapter(coordinator))
    }
}
