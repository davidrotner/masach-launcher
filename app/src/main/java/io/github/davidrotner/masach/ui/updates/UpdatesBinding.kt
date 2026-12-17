package io.github.davidrotner.masach.ui.updates

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.davidrotner.masach.update.engine.AndroidUpdateEngine
import io.github.davidrotner.masach.update.scheduling.UpdateJobScheduler
import io.github.davidrotner.masach.update.scheduling.UpdateScheduleStatus

/**
 * Binding contract for About -> Updates and the shared update engine.
 *
 * ## About integration
 *
 * `InfoScreens.kt` owns the About overlay with two selectable entries
 * (credits and updates). Selecting "עדכונים" opens [UpdatesProcessHostScreen]
 * as the active overlay and closes it back to About with the Updates entry
 * focused. The screen is self-contained: it installs its own RTL/D-pad focus
 * handler, consumes Up/Down/Left/Right/OK/Back, renders plain text release
 * notes only through Compose text, and supports D-pad scrolling of long
 * release notes. Home gates its parent preview-key handler while Updates is
 * open exactly like BackupScreen.
 *
 * ## Engine and scheduler binding (host/Activity)
 *
 * 1. `MasachApplication.onCreate` now calls `UpdateRuntimeBootstrap.start(this)`
 *    and exposes the single application-scoped coordinator as
 *    `MasachApplication.updateEngine`; [UpdatesProcessRegistry] binds that
 *    coordinator automatically when the Activity application is
 *    `MasachApplication`. For any other host/Application class the explicit
 *    integration hook is still `installAndroidUpdatesProcessProvider(...)`.
 *    That calls `AndroidUpdateEngine.installBackgroundRuntime` once with the
 *    owner-approved injected anchor and installs the process provider. Never
 *    invent or embed a key in UI code and never call
 *    `AndroidUpdateEngine.getInstance(context, null)` from the UI: the engine
 *    singleton keeps the first anchor forever.
 * 2. The provider builds one [UpdatesPresentationAdapter] per bound Activity
 *    using [CoordinatorUpdatesBackend], [AndroidUpdatesPermissions],
 *    `AndroidUpdateEngine.localInstallApproval(activity)` and
 *    [bindUpdatesSchedulerMode].
 * 3. `UpdatesProcessHostScreen` mounts `UpdatesScreen(port = adapter, ...)`.
 *    The screen observes Activity lifecycle: `ON_RESUME` refreshes permissions
 *    and restores focus; `ON_PAUSE`/`ON_STOP`/dispose invalidate pending local
 *    confirmation and call `AndroidUpdateEngine.onForegroundLost()`.
 *    Permission effects launch the real Android settings intents and, on API
 *    33+, the Activity `POST_NOTIFICATIONS` permission request.
 * 4. The screen never accepts a remote approval. Its only install command is
 *    `ApproveLocalInstall`, emitted only after a fresh explicit D-pad confirm
 *    press on the local dialog. The adapter first arms the exact current APK
 *    target (`UpdatesInstallTarget`), then invokes the foreground proof and
 *    forwards it to `UpdateCoordinator.approveLocalInstall`. No phone/server
 *    path is exposed by this package.
 *
 * The mode labels map to wire values `manual`, `check_notify`,
 * `check_auto_download`; the adapter persists the mode in the engine first and
 * then calls the scheduler so opting out cancels the JobScheduler job. All
 * displayed update version/size/notes come from the trusted snapshot; when
 * the runtime provider is not installed or the trust anchor is missing, the
 * adapter/failsafe strips all update details and the presentation shows only a
 * clear unavailable state.
 */
internal object UpdatesBindingContract

/** Read-only permission snapshot used by the presentation adapter. */
internal object AndroidUpdatesPermissions {
    fun read(context: Context): UpdatesPermissions {
        val appContext = context.applicationContext
        val packageName = appContext.packageName
        val packageManager = appContext.packageManager
        fun granted(permission: String): Boolean = try {
            packageManager.checkPermission(permission, packageName) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: RuntimeException) {
            false
        }
        val installAllowed = try {
            packageManager.canRequestPackageInstalls()
        } catch (_: RuntimeException) {
            false
        }
        val notificationsAllowed = if (Build.VERSION.SDK_INT >= 33) {
            granted(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            true
        }
        return UpdatesPermissions(
            internetGranted = granted(Manifest.permission.INTERNET),
            networkStateGranted = granted(Manifest.permission.ACCESS_NETWORK_STATE),
            installPackagesGranted = installAllowed,
            notificationsGranted = notificationsAllowed,
            deviceApi = Build.VERSION.SDK_INT,
        )
    }
}

/**
 * Host-only system Settings intents. The composable never launches these; the
 * foreground Activity launches them only from explicit user actions.
 */
internal object UpdatesSystemIntents {
    fun unknownSourcesSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}"),
        )

    fun appNotificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)

    /**
     * Convenience for the system notification permission request; the caller
     * must still invoke the Activity permission launcher and refresh the
     * adapter on resume.
     */
    fun notificationPermission(): String = Manifest.permission.POST_NOTIFICATIONS
}

internal fun bindUpdatesSchedulerMode(activity: Activity, mode: UpdatesMode): Boolean =
    UpdateJobScheduler(activity).applyMode(mode.toBackgroundMode()).status !=
        UpdateScheduleStatus.FAILED

/**
 * Real Android permission effects. Invoked only from explicit D-pad actions
 * on the focused foreground Activity; failures return false so the screen can
 * show a truthful local error instead of pretending the settings opened.
 */
internal object AndroidUpdatesHostEffects {
    const val NOTIFICATION_PERMISSION_REQUEST_CODE = 4107

    fun findActivity(context: Context?): Activity? {
        var current = context
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }

    fun openInstallPermissionSettings(context: Context?): Boolean {
        val target = context ?: return false
        val activity = findActivity(target)
        val intent = UpdatesSystemIntents.unknownSourcesSettingsIntent(
            activity ?: target.applicationContext ?: target,
        )
        if (activity == null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (activity ?: target).startActivity(intent)
            true
        }.getOrDefault(false)
    }

    fun requestNotificationPermission(context: Context?): Boolean {
        val target = context ?: return false
        val activity = findActivity(target)
        if (Build.VERSION.SDK_INT >= 33 && activity != null) {
            return runCatching {
                activity.requestPermissions(
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    NOTIFICATION_PERMISSION_REQUEST_CODE,
                )
                true
            }.getOrDefault(false)
        }
        return openAppNotificationSettings(target, activity)
    }

    private fun openAppNotificationSettings(target: Context, activity: Activity?): Boolean {
        val intent = UpdatesSystemIntents.appNotificationSettingsIntent(
            activity ?: target.applicationContext ?: target,
        )
        if (activity == null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            (activity ?: target).startActivity(intent)
            true
        }.getOrDefault(false)
    }
}
