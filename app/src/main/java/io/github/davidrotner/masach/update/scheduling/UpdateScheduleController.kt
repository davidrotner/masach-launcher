package io.github.davidrotner.masach.update.scheduling

/** Persistent source of truth for the scheduling module's automatic mode. */
interface UpdateScheduleStore {
    /** Missing/invalid values must read back as [UpdateBackgroundMode.MANUAL]. */
    fun readMode(): UpdateBackgroundMode

    /** Returns true only when the mode was durably written. */
    fun writeMode(mode: UpdateBackgroundMode): Boolean
}

/** Thin port over android.app.job.JobScheduler; replaceable for pure JVM tests. */
interface UpdateJobSchedulerPort {
    fun isScheduled(spec: DailyUpdateJobSpec): Boolean
    fun schedule(spec: DailyUpdateJobSpec): Boolean
    fun cancel(jobId: Int)
}

enum class UpdateScheduleStatus {
    SCHEDULED,
    ALREADY_SCHEDULED,
    CANCELLED,
    FAILED,
}

enum class UpdateScheduleFailureStage {
    PERSIST_MODE,
    SCHEDULE_JOB,
    CANCEL_JOB,
}

data class UpdateScheduleOutcome(
    val mode: UpdateBackgroundMode,
    val status: UpdateScheduleStatus,
    val failureStage: UpdateScheduleFailureStage? = null,
)

/**
 * Pure scheduling state machine.
 *
 * - Manual (default) persists first, then always cancels the single job ID.
 * - Automatic modes persist first, then schedule only when the pending job
 *   does not already match the policy spec (same ID/config = no churn).
 * - [reconcile] is safe to call on every application/process start: it
 *   follows the persisted mode, schedules missing automatic work, and cancels
 *   a stale job left behind in manual mode.
 */
class UpdateScheduleController(
    private val store: UpdateScheduleStore,
    private val port: UpdateJobSchedulerPort,
) {
    fun currentMode(): UpdateBackgroundMode = store.readMode()

    fun applyMode(mode: UpdateBackgroundMode): UpdateScheduleOutcome {
        val persisted = try {
            store.writeMode(mode)
        } catch (_: RuntimeException) {
            false
        }
        if (!persisted) {
            // Opt-out must still make the best effort to remove automatic work.
            if (!mode.schedulesDailyCheck) cancelBestEffort()
            return UpdateScheduleOutcome(
                mode = mode,
                status = UpdateScheduleStatus.FAILED,
                failureStage = UpdateScheduleFailureStage.PERSIST_MODE,
            )
        }
        return if (mode.schedulesDailyCheck) {
            ensureScheduled(mode)
        } else {
            cancelAndReport(mode)
        }
    }

    fun reconcile(): UpdateScheduleOutcome {
        val mode = store.readMode()
        return if (mode.schedulesDailyCheck) {
            ensureScheduled(mode)
        } else {
            cancelAndReport(mode)
        }
    }

    private fun ensureScheduled(mode: UpdateBackgroundMode): UpdateScheduleOutcome {
        val spec = UpdateBackgroundPolicy.DAILY_JOB_SPEC
        val alreadyScheduled = try {
            port.isScheduled(spec)
        } catch (_: RuntimeException) {
            false
        }
        if (alreadyScheduled) {
            return UpdateScheduleOutcome(mode, UpdateScheduleStatus.ALREADY_SCHEDULED)
        }
        val scheduled = try {
            port.schedule(spec)
        } catch (_: RuntimeException) {
            false
        }
        return if (scheduled) {
            UpdateScheduleOutcome(mode, UpdateScheduleStatus.SCHEDULED)
        } else {
            UpdateScheduleOutcome(
                mode = mode,
                status = UpdateScheduleStatus.FAILED,
                failureStage = UpdateScheduleFailureStage.SCHEDULE_JOB,
            )
        }
    }

    private fun cancelAndReport(mode: UpdateBackgroundMode): UpdateScheduleOutcome {
        val cancelled = try {
            port.cancel(UpdateBackgroundPolicy.DAILY_JOB_ID)
            true
        } catch (_: RuntimeException) {
            false
        }
        return if (cancelled) {
            UpdateScheduleOutcome(mode, UpdateScheduleStatus.CANCELLED)
        } else {
            UpdateScheduleOutcome(
                mode = mode,
                status = UpdateScheduleStatus.FAILED,
                failureStage = UpdateScheduleFailureStage.CANCEL_JOB,
            )
        }
    }

    private fun cancelBestEffort() {
        runCatching { port.cancel(UpdateBackgroundPolicy.DAILY_JOB_ID) }
    }
}
