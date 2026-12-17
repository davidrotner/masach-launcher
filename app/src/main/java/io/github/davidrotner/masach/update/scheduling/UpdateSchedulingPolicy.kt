package io.github.davidrotner.masach.update.scheduling

import io.github.davidrotner.masach.update.download.UpdateCancellation

/** Network constraint of the single periodic job; always connected, never unmetered-only. */
enum class UpdateBackgroundNetworkRequirement {
    CONNECTED,
}

/** Description of the one daily periodic job used for all automatic modes. */
data class DailyUpdateJobSpec(
    val jobId: Int = UpdateBackgroundPolicy.DAILY_JOB_ID,
    val intervalMs: Long = UpdateBackgroundPolicy.DAILY_INTERVAL_MS,
    val flexMs: Long = UpdateBackgroundPolicy.DAILY_FLEX_MS,
    val networkRequirement: UpdateBackgroundNetworkRequirement =
        UpdateBackgroundNetworkRequirement.CONNECTED,
) {
    init {
        require(intervalMs > 0L) { "intervalMs must be positive" }
        require(flexMs in 1L..intervalMs) { "flexMs must be within the interval" }
    }
}

/**
 * Pure API 28-34 scheduling policy shared by the JobScheduler adapter and tests.
 *
 * One periodic job ID is reused for [UpdateBackgroundMode.CHECK_NOTIFY] and
 * [UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD] so mode changes are idempotent
 * and cannot leave duplicate jobs. The job always requires a connected
 * network (JobInfo.NETWORK_TYPE_ANY), never an unmetered network: metered
 * connections must still run checks and notifications. Automatic download is
 * gated at execution time by [UpdateBackgroundRequest.canAutoDownload].
 */
object UpdateBackgroundPolicy {
    const val MIN_SUPPORTED_API = 28
    const val MAX_SUPPORTED_API = 34

    /** Single system job ID; reuse replaces any prior job with the same ID. */
    const val DAILY_JOB_ID = 0x4D535550 // "MSUP"

    /** 24 hours, Android JobScheduler minimum is 15 minutes. */
    const val DAILY_INTERVAL_MS = 24L * 60L * 60L * 1000L

    /** Best-effort window (6 hours) avoids exact-time/explicit wakeup behavior. */
    const val DAILY_FLEX_MS = 6L * 60L * 60L * 1000L

    val DAILY_JOB_SPEC = DailyUpdateJobSpec()

    fun isSupportedApi(deviceApi: Int): Boolean =
        deviceApi in MIN_SUPPORTED_API..MAX_SUPPORTED_API

    /**
     * Builds a background request only for automatic modes on a connected
     * network. It never suppresses checks on metered networks; it only clears
     * the auto-download gate in that case.
     */
    fun dispatch(
        mode: UpdateBackgroundMode,
        conditions: UpdateBackgroundConditions,
        cancellation: UpdateCancellation = UpdateCancellation.NONE,
    ): UpdateBackgroundDispatch {
        if (!mode.schedulesDailyCheck) {
            return UpdateBackgroundDispatch.Skipped(UpdateBackgroundSkipReason.MANUAL)
        }
        if (!conditions.isConnected) {
            return UpdateBackgroundDispatch.Skipped(UpdateBackgroundSkipReason.OFFLINE)
        }
        return UpdateBackgroundDispatch.Run(
            UpdateBackgroundRequest(
                mode = mode,
                connectivity = conditions.connectivity,
                usableDownloadBytes = conditions.usableBytesSafe,
                cancellation = cancellation,
            )
        )
    }

    /**
     * JobService.onStopJob return value: keep the periodic job eligible to run
     * again after a reconnect/system stop while an automatic mode is active;
     * drop it once the user opted out (or state disappeared) to manual.
     */
    fun shouldRetryAfterSystemStop(mode: UpdateBackgroundMode): Boolean =
        mode.schedulesDailyCheck
}
