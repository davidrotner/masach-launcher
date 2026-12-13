package io.github.davidrotner.masach.data

import android.app.ActivityManager
import android.content.Context
import android.os.Environment
import android.os.StatFs
import java.io.File

/**
 * Read-only system facts for the control centre. Everything here works without
 * special permissions; anything that would need root or a system signature is
 * deliberately absent.
 */
class SystemMetrics(private val context: Context) {

    data class Snapshot(
        val usedMemMb: Int,
        val totalMemMb: Int,
        val freeStorageGb: Float,
        val totalStorageGb: Float,
        val temperatureC: Float?,
    )

    private val activityManager =
        context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

    fun snapshot(): Snapshot {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        val totalMb = (info.totalMem / MB).toInt()
        val availMb = (info.availMem / MB).toInt()

        val stat = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val freeGb = stat?.let { it.availableBlocksLong.toDouble() * it.blockSizeLong / GB } ?: 0.0
        val totalGb = stat?.let { it.blockCountLong.toDouble() * it.blockSizeLong / GB } ?: 1.0

        return Snapshot(
            usedMemMb = (totalMb - availMb).coerceAtLeast(0),
            totalMemMb = totalMb,
            freeStorageGb = freeGb.toFloat(),
            totalStorageGb = totalGb.toFloat(),
            temperatureC = readTemperature(),
        )
    }

    /**
     * Asks the system to kill background processes of apps that are known to
     * sit in RAM on a TV box. On Android 9 this is effective; from Android 11
     * the platform only honours it for our own process.
     */
    fun releaseBackground(): Pair<Int, Int> {
        val before = availableMb()
        HEAVY_PACKAGES.forEach { pkg ->
            runCatching { activityManager.killBackgroundProcesses(pkg) }
        }
        val after = availableMb()
        return before to after
    }

    private fun availableMb(): Int {
        val info = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(info)
        return (info.availMem / MB).toInt()
    }

    private fun readTemperature(): Float? {
        val zones = File("/sys/class/thermal").listFiles { file ->
            file.name.startsWith("thermal_zone")
        } ?: return null
        var max = 0f
        for (zone in zones) {
            val raw = runCatching { File(zone, "temp").readText().trim().toFloat() }.getOrNull()
                ?: continue
            val celsius = if (raw > 1000f) raw / 1000f else raw
            if (celsius in 5f..150f && celsius > max) max = celsius
        }
        return max.takeIf { it > 0f }
    }

    private companion object {
        const val MB = 1024.0 * 1024.0
        const val GB = 1024.0 * 1024.0 * 1024.0
        val HEAVY_PACKAGES = listOf(
            "com.google.android.youtube.tv",
            "com.netflix.ninja",
            "com.android.chrome",
            "org.xbmc.kodi",
            "com.stremio.one",
        )
    }
}
