package io.github.davidrotner.masach.update.runtime

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * Platform notification consent check for background update notifications.
 * Never requests permission; the Updates screen owns the explicit user action.
 */
object UpdateNotificationConsent {
    const val CHANNEL_ID = "masach_updates"
    const val PERMISSION = Manifest.permission.POST_NOTIFICATIONS

    fun isAllowed(
        deviceApi: Int,
        permissionGranted: Boolean,
        appNotificationsEnabled: Boolean,
        channelBlocked: Boolean,
    ): Boolean {
        if (!appNotificationsEnabled || channelBlocked) return false
        return deviceApi < 33 || permissionGranted
    }

    fun canPost(context: Context): Boolean {
        val appContext = context.applicationContext
        val manager = try {
            appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        } catch (_: RuntimeException) {
            null
        } ?: return false

        val appNotificationsEnabled = try {
            manager.areNotificationsEnabled()
        } catch (_: RuntimeException) {
            false
        }
        val channelBlocked = try {
            val channel = manager.getNotificationChannel(CHANNEL_ID)
            channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE
        } catch (_: RuntimeException) {
            true
        }
        val permissionGranted = if (Build.VERSION.SDK_INT >= 33) {
            try {
                appContext.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
            } catch (_: RuntimeException) {
                false
            }
        } else {
            true
        }
        return isAllowed(
            deviceApi = Build.VERSION.SDK_INT,
            permissionGranted = permissionGranted,
            appNotificationsEnabled = appNotificationsEnabled,
            channelBlocked = channelBlocked,
        )
    }
}
