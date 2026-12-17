package io.github.davidrotner.masach.update.scheduling

import io.github.davidrotner.masach.update.download.UpdateCancellation
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

enum class UpdateBackgroundStartResult {
    STARTED,
    SKIPPED_UNSUPPORTED_API,
    SKIPPED_MANUAL,
    SKIPPED_OFFLINE,
    SKIPPED_EXECUTOR_REJECTED,
}

/**
 * Process-safe lifecycle for one JobService execution.
 *
 * [start] builds the policy request and runs the engine on the supplied
 * single-thread executor. [stop] cancels the active request and suppresses its
 * completion callback so JobService never calls jobFinished after onStopJob.
 * Re-entrant starts replace the active run, cancelling the older token; the
 * engine's own single-flight dedupe remains the cross-process/remote guard.
 */
class UpdateBackgroundJobSession(
    private val engineProvider: () -> UpdateBackgroundEngine,
    private val modeProvider: () -> UpdateBackgroundMode,
    private val executor: Executor,
) {
    private val lock = Any()
    private var active: ActiveRun? = null

    fun start(
        mode: UpdateBackgroundMode,
        conditions: UpdateBackgroundConditions,
        supportedApi: Boolean = true,
        onFinished: (UpdateBackgroundOutcome) -> Unit,
    ): UpdateBackgroundStartResult {
        if (!supportedApi) {
            return UpdateBackgroundStartResult.SKIPPED_UNSUPPORTED_API
        }
        val run = ActiveRun()
        val dispatch = UpdateBackgroundPolicy.dispatch(
            mode = mode,
            conditions = conditions,
            cancellation = UpdateCancellation {
                run.cancelled.get() || !modeProvider().schedulesDailyCheck
            },
        )
        val request = when (dispatch) {
            is UpdateBackgroundDispatch.Skipped -> {
                return when (dispatch.reason) {
                    UpdateBackgroundSkipReason.MANUAL ->
                        UpdateBackgroundStartResult.SKIPPED_MANUAL

                    UpdateBackgroundSkipReason.OFFLINE ->
                        UpdateBackgroundStartResult.SKIPPED_OFFLINE
                }
            }

            is UpdateBackgroundDispatch.Run -> dispatch.request
        }

        synchronized(lock) {
            active?.cancelled?.set(true)
            active = run
        }

        return try {
            executor.execute { execute(run, request, onFinished) }
            UpdateBackgroundStartResult.STARTED
        } catch (_: RejectedExecutionException) {
            clearActive(run)
            UpdateBackgroundStartResult.SKIPPED_EXECUTOR_REJECTED
        } catch (_: RuntimeException) {
            clearActive(run)
            UpdateBackgroundStartResult.SKIPPED_EXECUTOR_REJECTED
        }
    }

    /**
     * Cancels any active engine call. Returns true if a run was active.
     * Completion callbacks for a stopped run are never delivered.
     */
    fun stop(): Boolean = synchronized(lock) {
        val run = active
        if (run != null) {
            run.cancelled.set(true)
            active = null
            true
        } else {
            false
        }
    }

    private fun clearActive(run: ActiveRun) {
        synchronized(lock) {
            run.cancelled.set(true)
            if (active === run) active = null
        }
    }

    private fun execute(
        run: ActiveRun,
        request: UpdateBackgroundRequest,
        onFinished: (UpdateBackgroundOutcome) -> Unit,
    ) {
        val outcome = try {
            if (request.cancellation.isCancelled()) {
                UpdateBackgroundOutcome.CANCELLED
            } else {
                engineProvider().runBackgroundUpdate(request)
            }
        } catch (_: CancellationException) {
            UpdateBackgroundOutcome.CANCELLED
        } catch (_: RuntimeException) {
            UpdateBackgroundOutcome.FAILED
        }

        synchronized(lock) {
            if (active !== run || run.cancelled.get()) {
                return
            }
            active = null
            try {
                onFinished(outcome)
            } catch (_: RuntimeException) {
                // JobService binding errors must not keep the session active.
            }
        }
    }

    private class ActiveRun {
        val cancelled = AtomicBoolean(false)
    }
}
