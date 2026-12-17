package io.github.davidrotner.masach.ui.remotehome

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import io.github.davidrotner.masach.MasachApplication
import io.github.davidrotner.masach.data.AppsRepository
import io.github.davidrotner.masach.remote.commands.CommandAction

class AppNavigationService : AccessibilityService() {
    private val runtime get() = (application as MasachApplication).remoteRuntime

    override fun onServiceConnected() = runtime.bindNavigation(this)
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = runtime.refreshNavigation()
    override fun onInterrupt() = Unit
    override fun onUnbind(intent: Intent?): Boolean {
        runtime.unbindNavigation(this)
        return super.onUnbind(intent)
    }

    private fun target(): AccessibilityNodeInfo? {
        if (!getSystemService(PowerManager::class.java).isInteractive ||
            getSystemService(KeyguardManager::class.java).isKeyguardLocked
        ) return null
        val root = rootInActiveWindow ?: return null
        val pkg = root.packageName?.toString() ?: return null
        if (!root.isVisibleToUser || pkg == packageName || pkg in protectedPackages) return null
        if (windows.none { it.id == root.windowId && it.isActive && it.isFocused &&
                it.type == AccessibilityWindowInfo.TYPE_APPLICATION }) return null
        // Resolve on demand so new TV and sideloaded phone apps work without a restart.
        val launchable = listOf(Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER).any {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(it).setPackage(pkg)
            packageManager.queryIntentActivities(intent, 0).any { info -> info.activityInfo.exported }
        }
        return root.takeIf { launchable }
    }

    internal fun available() = runCatching { target() != null }.getOrDefault(false)

    internal fun send(action: CommandAction): Boolean {
        val root = target() ?: return false
        if (action == CommandAction.BACK) return performGlobalAction(GLOBAL_ACTION_BACK)
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused?.isPassword == true) return false
        if (Build.VERSION.SDK_INT >= 33) {
            val key = when (action) {
                CommandAction.NAV_UP -> GLOBAL_ACTION_DPAD_UP
                CommandAction.NAV_DOWN -> GLOBAL_ACTION_DPAD_DOWN
                CommandAction.NAV_LEFT -> GLOBAL_ACTION_DPAD_LEFT
                CommandAction.NAV_RIGHT -> GLOBAL_ACTION_DPAD_RIGHT
                CommandAction.SELECT -> GLOBAL_ACTION_DPAD_CENTER
                else -> return false
            }
            if (performGlobalAction(key)) return true
        }
        if (focused?.isEditable == true) return false
        if (action == CommandAction.SELECT) {
            return focused?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
        val direction = when (action) {
            CommandAction.NAV_LEFT -> View.FOCUS_LEFT
            CommandAction.NAV_RIGHT -> View.FOCUS_RIGHT
            CommandAction.NAV_UP -> View.FOCUS_UP
            CommandAction.NAV_DOWN -> View.FOCUS_DOWN
            else -> return false
        }
        val next = (focused ?: root).focusSearch(direction) ?: return false
        return next.windowId == root.windowId && next.packageName == root.packageName &&
            next.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
    }

    private val protectedPackages by lazy {
        setOfNotNull(
            "io.github.davidrotner.masach.trial", // Physical pairing approval must stay local.
            "android", "com.android.systemui", "com.android.settings", "com.android.tv.settings",
            "com.android.packageinstaller", "com.google.android.packageinstaller",
            "com.android.permissioncontroller", "com.google.android.permissioncontroller",
            AppsRepository(this).settingsComponent()?.packageName,
        )
    }
}
