package io.github.davidrotner.masach.update.scheduling

import io.github.davidrotner.masach.update.download.UpdateCancellation
import io.github.davidrotner.masach.update.download.UpdateDownloadConfig
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy

/**
 * Per-device automatic update preference for R2a.
 *
 * Wire values match `contracts/v1/schemas/common.schema.json#/$defs/UpdateMode`.
 * [MANUAL] is the default and never keeps a JobScheduler job alive.
 */
enum class UpdateBackgroundMode(val wireValue: String) {
    MANUAL("manual"),
    CHECK_NOTIFY("check_notify"),
    CHECK_AUTO_DOWNLOAD("check_auto_download");

    /** Both automatic modes schedule a daily best-effort check. */
    val schedulesDailyCheck: Boolean
        get() = this != MANUAL

    companion object {
        fun fromWireValue(value: String?): UpdateBackgroundMode? =
            entries.firstOrNull { it.wireValue == value }
    }
}

/** Network state observed when a scheduled job runs. */
enum class UpdateBackgroundConnectivity {
    OFFLINE,
    METERED,
    UNMETERED,
}

/** Snapshot of device conditions at job start; used only for scheduling decisions. */
data class UpdateBackgroundConditions(
    val connectivity: UpdateBackgroundConnectivity,
    val usableDownloadBytes: Long,
) {
    val isConnected: Boolean
        get() = connectivity != UpdateBackgroundConnectivity.OFFLINE

    val usableBytesSafe: Long
        get() = usableDownloadBytes.coerceAtLeast(0L)
}

enum class UpdateBackgroundSkipReason {
    MANUAL,
    OFFLINE,
}

sealed class UpdateBackgroundDispatch {
    data class Run(val request: UpdateBackgroundRequest) : UpdateBackgroundDispatch()

    data class Skipped(val reason: UpdateBackgroundSkipReason) : UpdateBackgroundDispatch()
}

/**
 * Work request passed to the update engine from one background job run.
 *
 * The scheduling layer never installs, opens an approval modal or talks to
 * GitHub itself. The engine must:
 * - check on every connected network (metered included);
 * - deduplicate against manual/remote checks and downloads, returning
 *   [UpdateBackgroundOutcome.ALREADY_IN_PROGRESS] when another run is active;
 * - call [canAutoDownload] with the verified APK size before starting an
 *   automatic download and never download when it returns false;
 * - never claim up-to-date without a verified response and never install.
 */
data class UpdateBackgroundRequest(
    val mode: UpdateBackgroundMode,
    val connectivity: UpdateBackgroundConnectivity,
    val usableDownloadBytes: Long,
    val freeSpaceReserveBytes: Long = UpdateDownloadConfig.DEFAULT_FREE_SPACE_RESERVE_BYTES,
    val cancellation: UpdateCancellation = UpdateCancellation.NONE,
) {
    init {
        require(mode.schedulesDailyCheck) { "Manual mode has no background request" }
        require(connectivity != UpdateBackgroundConnectivity.OFFLINE) {
            "Offline state has no background request"
        }
        require(usableDownloadBytes >= 0L) { "usableDownloadBytes must be non-negative" }
        require(freeSpaceReserveBytes >= 0L) { "freeSpaceReserveBytes must be non-negative" }
    }

    /**
     * Network permission for an auto-download. A metered connection still
     * checks and notifies, but never starts an automatic download.
     */
    val allowAutoDownload: Boolean
        get() = mode == UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD &&
            connectivity == UpdateBackgroundConnectivity.UNMETERED

    /**
     * Final pre-download gate for the engine: auto-download requires the
     * auto-download mode, an unmetered active connection, a valid contract APK
     * size, the download reserve and enough usable private storage.
     */
    fun canAutoDownload(updateSizeBytes: Long): Boolean {
        if (!allowAutoDownload) return false
        if (updateSizeBytes <= 0L || updateSizeBytes > UpdateInstallPolicy.MAX_APK_BYTES) {
            return false
        }
        val requiredBytes = saturatingAdd(updateSizeBytes, freeSpaceReserveBytes) ?: return false
        return usableDownloadBytes.coerceAtLeast(0L) >= requiredBytes
    }

    private companion object {
        fun saturatingAdd(a: Long, b: Long): Long? {
            if (a < 0L || b < 0L || a > Long.MAX_VALUE - b) return null
            return a + b
        }
    }
}

/** Results the update engine returns to the scheduler. No UI or install actions. */
enum class UpdateBackgroundOutcome {
    /** Safe default: no engine was installed into [UpdateBackgroundRuntime]. */
    DISABLED,

    /** A verified signed response confirmed the installed version is current. */
    UP_TO_DATE,

    /** A verified newer release exists (check+notify path stores/notifies it). */
    UPDATE_AVAILABLE,

    /** The verified APK was downloaded and is ready for a later explicit TV install. */
    DOWNLOADED,

    /** The engine deduplicated this run against an existing check/download. */
    ALREADY_IN_PROGRESS,

    /** Network, verification or storage failure; never display as up-to-date. */
    FAILED,

    /** Cancelled by JobService stop, opt-out or process shutdown. */
    CANCELLED,
}

/**
 * Narrow boundary between scheduling and the R2a update engine.
 *
 * Implementations own check/notify/download orchestration, persistence and
 * single-flight dedupe. The scheduler supplies only mode, connectivity and
 * storage conditions and never starts an installer or approval flow.
 */
fun interface UpdateBackgroundEngine {
    fun runBackgroundUpdate(request: UpdateBackgroundRequest): UpdateBackgroundOutcome

    companion object {
        /** Safe default installed until the application wires a real engine. */
        val DISABLED: UpdateBackgroundEngine = UpdateBackgroundEngine {
            UpdateBackgroundOutcome.DISABLED
        }
    }
}
