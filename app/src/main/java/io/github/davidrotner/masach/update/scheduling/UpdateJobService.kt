package io.github.davidrotner.masach.update.scheduling

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import android.os.Build
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Single system-bound JobService for R2a automatic update checks (API 28-34).
 *
 * It launches one daily best-effort periodic JobScheduler job requiring any
 * connected network, delegates all check/notify/download work to
 * [UpdateBackgroundRuntime], and never opens an installer or approval flow.
 * No Play Services, AlarmManager, WakeLock, foreground service or explicit
 * broadcast wakeup is used.
 */
class UpdateJobService : JobService() {
    private lateinit var scheduleStore: UpdateScheduleStore
    private lateinit var session: UpdateBackgroundJobSession
    private var executor: ExecutorService? = null

    override fun onCreate() {
        super.onCreate()
        val store = SharedPreferencesUpdateScheduleStore(applicationContext)
        scheduleStore = store
        val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "masach-update-job").apply { isDaemon = true }
        }
        executor = worker
        session = UpdateBackgroundJobSession(
            engineProvider = { UpdateBackgroundRuntime.currentEngine() },
            modeProvider = { store.readMode() },
            executor = worker,
        )
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val jobParams = params ?: return false
        val mode = scheduleStore.readMode()
        if (!mode.schedulesDailyCheck) {
            cancelScheduledJob()
            jobFinished(jobParams, false)
            return false
        }

        val conditions = AndroidUpdateConditions.read(applicationContext)
        val result = session.start(
            mode = mode,
            conditions = conditions,
            supportedApi = UpdateBackgroundPolicy.isSupportedApi(Build.VERSION.SDK_INT),
        ) {
            jobFinished(jobParams, false)
        }

        return when (result) {
            UpdateBackgroundStartResult.STARTED -> true

            UpdateBackgroundStartResult.SKIPPED_OFFLINE -> {
                // Connected-network constraint race or no usable internet:
                // do not tight-retry; keep daily best effort and let UI offer
                // explicit retry. onStopJob still requests retry on reconnect
                // while the user keeps an automatic mode selected.
                jobFinished(jobParams, false)
                false
            }

            UpdateBackgroundStartResult.SKIPPED_MANUAL -> {
                cancelScheduledJob()
                jobFinished(jobParams, false)
                false
            }

            UpdateBackgroundStartResult.SKIPPED_UNSUPPORTED_API,
            UpdateBackgroundStartResult.SKIPPED_EXECUTOR_REJECTED -> {
                jobFinished(jobParams, false)
                false
            }
        }
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        session.stop()
        val mode = scheduleStore.readMode()
        val retry = UpdateBackgroundPolicy.shouldRetryAfterSystemStop(mode)
        if (!retry) {
            cancelScheduledJob()
        }
        return retry
    }

    override fun onDestroy() {
        if (::session.isInitialized) {
            session.stop()
        }
        executor?.shutdownNow()
        executor = null
        super.onDestroy()
    }

    private fun cancelScheduledJob() {
        runCatching {
            val scheduler = getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            scheduler?.cancel(UpdateBackgroundPolicy.DAILY_JOB_ID)
        }
    }
}
