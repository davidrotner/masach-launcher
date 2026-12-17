package io.github.davidrotner.masach.update.scheduling

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import java.io.File

/** Private SharedPreferences source of truth for the scheduling mode. */
class SharedPreferencesUpdateScheduleStore(context: Context) : UpdateScheduleStore {
    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE,
    )

    override fun readMode(): UpdateBackgroundMode {
        val stored = try {
            prefs.getString(KEY_MODE, null)
        } catch (_: RuntimeException) {
            null
        }
        return UpdateBackgroundMode.fromWireValue(stored) ?: UpdateBackgroundMode.MANUAL
    }

    override fun writeMode(mode: UpdateBackgroundMode): Boolean {
        return try {
            prefs.edit().putString(KEY_MODE, mode.wireValue).commit()
        } catch (_: RuntimeException) {
            false
        }
    }

    private companion object {
        const val PREFS_NAME = "masach_update_scheduling"
        const val KEY_MODE = "mode"
    }
}

/**
 * Snapshot reader for JobService. Connectivity failure never assumes
 * unmetered: missing ACCESS_NETWORK_STATE degrades to metered (checks still
 * run, auto-download is disabled).
 */
object AndroidUpdateConditions {
    fun read(context: Context): UpdateBackgroundConditions {
        val connectivity = readConnectivity(context)
        val usableBytes = if (connectivity == UpdateBackgroundConnectivity.OFFLINE) {
            0L
        } else {
            readUsableDownloadBytes(context)
        }
        return UpdateBackgroundConditions(
            connectivity = connectivity,
            usableDownloadBytes = usableBytes,
        )
    }

    internal fun readConnectivity(context: Context): UpdateBackgroundConnectivity {
        val manager = try {
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        } catch (_: RuntimeException) {
            null
        } ?: return UpdateBackgroundConnectivity.OFFLINE

        return try {
            val network = manager.activeNetwork ?: return UpdateBackgroundConnectivity.OFFLINE
            val capabilities = manager.getNetworkCapabilities(network)
                ?: return UpdateBackgroundConnectivity.OFFLINE
            if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return UpdateBackgroundConnectivity.OFFLINE
            }
            if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
                UpdateBackgroundConnectivity.UNMETERED
            } else {
                UpdateBackgroundConnectivity.METERED
            }
        } catch (_: SecurityException) {
            // JobScheduler's connected constraint still gates this job; treat
            // unknown metering as metered so automatic download stays off.
            UpdateBackgroundConnectivity.METERED
        } catch (_: RuntimeException) {
            UpdateBackgroundConnectivity.OFFLINE
        }
    }

    private fun readUsableDownloadBytes(context: Context): Long {
        return try {
            val directory: File = UpdateInstallPolicy.defaultDownloadsDir(
                context.applicationContext.noBackupFilesDir,
            )
            if (!directory.exists() && !directory.mkdirs() && !directory.isDirectory) {
                return 0L
            }
            if (!directory.isDirectory) return 0L
            directory.usableSpace.coerceAtLeast(0L)
        } catch (_: RuntimeException) {
            0L
        }
    }
}

internal class AndroidUpdateJobSchedulerPort(context: Context) : UpdateJobSchedulerPort {
    private val appContext = context.applicationContext
    private val jobScheduler: JobScheduler? = try {
        appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
    } catch (_: RuntimeException) {
        null
    }
    private val serviceComponent = ComponentName(appContext, UpdateJobService::class.java)

    @Suppress("DEPRECATION")
    override fun isScheduled(spec: DailyUpdateJobSpec): Boolean {
        val scheduler = jobScheduler ?: return false
        return try {
            val pending = scheduler.getPendingJob(spec.jobId) ?: return false
            pending.service == serviceComponent &&
                pending.isPeriodic &&
                pending.intervalMillis == spec.intervalMs &&
                pending.flexMillis == spec.flexMs &&
                pending.networkType == networkTypeFor(spec.networkRequirement)
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun schedule(spec: DailyUpdateJobSpec): Boolean {
        val scheduler = jobScheduler ?: return false
        val persisted = try {
            scheduler.schedule(buildJobInfo(spec, persisted = true)) ==
                JobScheduler.RESULT_SUCCESS
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
        if (persisted) return true
        // Safe fallback when RECEIVE_BOOT_COMPLETED has not been integrated:
        // the system still retains the job across process death; app-start
        // reconcile restores it after a reboot.
        return try {
            scheduler.schedule(buildJobInfo(spec, persisted = false)) ==
                JobScheduler.RESULT_SUCCESS
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun cancel(jobId: Int) {
        jobScheduler?.cancel(jobId)
    }

    private fun buildJobInfo(spec: DailyUpdateJobSpec, persisted: Boolean): JobInfo {
        val builder = JobInfo.Builder(spec.jobId, serviceComponent)
            .setRequiredNetworkType(networkTypeFor(spec.networkRequirement))
            .setPeriodic(spec.intervalMs, spec.flexMs)
        if (persisted) {
            builder.setPersisted(true)
        }
        return builder.build()
    }

    private fun networkTypeFor(requirement: UpdateBackgroundNetworkRequirement): Int =
        when (requirement) {
            UpdateBackgroundNetworkRequirement.CONNECTED -> JobInfo.NETWORK_TYPE_ANY
        }
}

/**
 * Android-facing scheduling entry point; delegates all state transitions to
 * [UpdateScheduleController]. Call [reconcile] once from the Application
 * startup path and [applyMode] whenever the per-device update preference
 * changes. This class never triggers checks, downloads or installs directly.
 */
class UpdateJobScheduler(
    context: Context,
    store: UpdateScheduleStore = SharedPreferencesUpdateScheduleStore(context.applicationContext),
    port: UpdateJobSchedulerPort = AndroidUpdateJobSchedulerPort(context.applicationContext),
) {
    private val controller = UpdateScheduleController(store, port)

    fun currentMode(): UpdateBackgroundMode = controller.currentMode()

    fun applyMode(mode: UpdateBackgroundMode): UpdateScheduleOutcome =
        controller.applyMode(mode)

    fun reconcile(): UpdateScheduleOutcome = controller.reconcile()

    fun disableAutomaticUpdates(): UpdateScheduleOutcome =
        controller.applyMode(UpdateBackgroundMode.MANUAL)
}
