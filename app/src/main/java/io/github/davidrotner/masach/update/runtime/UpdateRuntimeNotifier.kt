package io.github.davidrotner.masach.update.runtime

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import io.github.davidrotner.masach.R
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.engine.UpdateEvent
import io.github.davidrotner.masach.update.engine.UpdateState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

interface UpdateNotificationSink {
    fun post(content: UpdateNotificationContent)
    fun cancel()
}

/**
 * Collects coordinator events off the main thread and applies
 * [UpdateNotificationPolicy]. Consent is re-read on every event, and a sink
 * failure never stops future notifications or crashes Home.
 */
class UpdateRuntimeNotifier(
    private val events: SharedFlow<UpdateEvent>,
    private val state: StateFlow<UpdateState>,
    private val sink: UpdateNotificationSink,
    private val notificationsAllowed: () -> Boolean,
) {
    private val started = AtomicBoolean(false)

    fun start(scope: CoroutineScope): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch(start = CoroutineStart.UNDISPATCHED) {
            events.collect { event ->
                val decision = try {
                    UpdateNotificationPolicy.decide(
                        event = event,
                        mode = state.value.mode,
                        notificationsAllowed = notificationsAllowed(),
                    )
                } catch (_: Exception) {
                    UpdateNotificationDecision.None
                }
                when (decision) {
                    UpdateNotificationDecision.None -> Unit
                    UpdateNotificationDecision.Cancel -> {
                        try {
                            sink.cancel()
                        } catch (_: RuntimeException) {
                            // Notification failures must not break update/home runtime.
                        }
                    }

                    is UpdateNotificationDecision.Post -> {
                        try {
                            sink.post(decision.content)
                        } catch (_: RuntimeException) {
                            // Notification failures must not break update/home runtime.
                        }
                    }
                }
            }
        }
    }
}

internal class AndroidUpdateNotificationSink(private val context: Context) : UpdateNotificationSink {
    private val appContext = context.applicationContext
    private val manager: NotificationManager? = try {
        appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    } catch (_: RuntimeException) {
        null
    }

    override fun post(content: UpdateNotificationContent) {
        val notificationManager = manager ?: return
        if (!UpdateNotificationConsent.canPost(appContext)) return
        try {
            ensureChannel(notificationManager)
            val title: String
            val text: String
            when (content.kind) {
                UpdateNotificationKind.UPDATE_AVAILABLE -> {
                    title = "עדכון זמין"
                    text = "גרסה ${content.versionName} זמינה במסך העדכונים"
                }

                UpdateNotificationKind.READY_TO_INSTALL -> {
                    title = "העדכון הורד"
                    text = "גרסה ${content.versionName} מוכנה להתקנה ממסך העדכונים"
                }
            }
            val builder = Notification.Builder(appContext, UpdateNotificationConsent.CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setAutoCancel(true)
                .setOngoing(false)
            contentIntent()?.let { builder.setContentIntent(it) }
            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (_: SecurityException) {
            // Consent was revoked between check and post; fail silently.
        } catch (_: RuntimeException) {
            // Never crash Home for a notification failure.
        }
    }

    override fun cancel() {
        val notificationManager = manager ?: return
        try {
            notificationManager.cancel(NOTIFICATION_ID)
        } catch (_: RuntimeException) {
            // Best effort only.
        }
    }

    private fun ensureChannel(notificationManager: NotificationManager) {
        if (notificationManager.getNotificationChannel(UpdateNotificationConsent.CHANNEL_ID) != null) {
            return
        }
        val channel = NotificationChannel(
            UpdateNotificationConsent.CHANNEL_ID,
            "עדכוני מערכת",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "עדכון זמין או הורדה מוכנה להתקנה. אין התקנה אוטומטית."
            setShowBadge(false)
            lockscreenVisibility = Notification.VISIBILITY_PRIVATE
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun contentIntent(): PendingIntent? {
        val launchIntent = try {
            appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        } catch (_: RuntimeException) {
            null
        } ?: return null
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        return try {
            PendingIntent.getActivity(appContext, 0, launchIntent, flags)
        } catch (_: RuntimeException) {
            null
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 0x4D5355
    }
}
