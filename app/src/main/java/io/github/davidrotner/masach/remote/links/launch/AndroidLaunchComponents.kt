package io.github.davidrotner.masach.remote.links.launch

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Looper
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.PublicLinkValidator
import io.github.davidrotner.masach.remote.links.UrlValidationResult

/**
 * Pure launch contract. The adapters build only explicit package-targeted
 * ACTION_VIEW + CATEGORY_BROWSABLE intents for a sanitized https URL; callers
 * cannot supply an Intent, extras, flags or arbitrary components.
 */
internal object LaunchIntentContract {
    const val ACTION_VIEW = "android.intent.action.VIEW"
    const val CATEGORY_BROWSABLE = "android.intent.category.BROWSABLE"
    val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    val YOUTUBE_VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    const val MAX_START_SECONDS = Int.MAX_VALUE.toLong()
}

internal data class LaunchIntentSpec(
    val packageName: String,
    val url: String,
    val action: String = LaunchIntentContract.ACTION_VIEW,
    val category: String = LaunchIntentContract.CATEGORY_BROWSABLE,
) {
    override fun toString(): String =
        "LaunchIntentSpec(action=$action, category=$category, redacted)"
}

internal data class ResolvedLaunchTarget(
    val packageName: String,
    val activityName: String,
) {
    override fun toString(): String = "ResolvedLaunchTarget(redacted)"
}

internal fun interface LaunchForegroundGate {
    fun canLaunch(): Boolean
}

internal fun interface LaunchTargetResolver {
    fun resolve(spec: LaunchIntentSpec): ResolvedLaunchTarget?
}

internal fun interface LaunchStarter {
    fun start(spec: LaunchIntentSpec, target: ResolvedLaunchTarget): Boolean
}

/** Validates and canonicalizes a URL at the last possible boundary. */
internal fun sanitizedCanonicalUrl(raw: String): String? {
    return when (val result = PublicLinkValidator(LinkPolicyConfig()).validate(raw)) {
        is UrlValidationResult.Valid -> result.link.canonicalUrl()
        is UrlValidationResult.Invalid -> null
    }
}

internal fun isSupportedLaunchSpec(spec: LaunchIntentSpec): Boolean {
    if (!LaunchIntentContract.PACKAGE_NAME.matches(spec.packageName)) return false
    if (spec.action != LaunchIntentContract.ACTION_VIEW) return false
    if (spec.category != LaunchIntentContract.CATEGORY_BROWSABLE) return false
    return sanitizedCanonicalUrl(spec.url) == spec.url
}

internal fun isTrustedResolvedTarget(
    spec: LaunchIntentSpec,
    target: ResolvedLaunchTarget,
): Boolean =
    target.packageName == spec.packageName &&
        LaunchIntentContract.PACKAGE_NAME.matches(target.packageName) &&
        target.activityName.isNotBlank()

/**
 * Production foreground guard: main thread only, our live/resumed Activity,
 * still focused, not finishing/destroyed. Any failure closes the launch.
 */
internal class AndroidActivityForegroundGate(private val activity: Activity) : LaunchForegroundGate {
    override fun canLaunch(): Boolean {
        return try {
            if (Looper.myLooper() != Looper.getMainLooper()) return false
            if (activity.isFinishing || activity.isDestroyed) return false
            if (activity.packageName != activity.applicationContext.packageName) return false
            val lifecycleOwner = activity as? LifecycleOwner
            if (lifecycleOwner != null &&
                !lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
            ) {
                return false
            }
            activity.window?.decorView?.hasWindowFocus() == true
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * Resolves an exported, enabled activity in the exact approved package that
 * declares a filter matching ACTION_VIEW + CATEGORY_BROWSABLE + https data.
 * Non-exported, disabled, foreign-package and absent matches fail closed.
 */
internal class AndroidLaunchTargetResolver(
    private val packageManager: PackageManager,
) : LaunchTargetResolver {
    override fun resolve(spec: LaunchIntentSpec): ResolvedLaunchTarget? {
        if (!isSupportedLaunchSpec(spec)) return null
        val intent = Intent(spec.action)
            .setData(Uri.parse(spec.url))
            .addCategory(spec.category)
            .setPackage(spec.packageName)
        return try {
            val matches = packageManager.queryIntentActivities(intent, 0)
            for (resolveInfo in matches) {
                val info: ActivityInfo = resolveInfo.activityInfo ?: continue
                if (!isUsableExportedMatch(info, spec.packageName)) continue
                return ResolvedLaunchTarget(info.packageName, info.name)
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun isUsableExportedMatch(info: ActivityInfo, packageName: String): Boolean {
        val app = info.applicationInfo ?: return false
        return info.packageName == packageName &&
            app.packageName == packageName &&
            info.name.isNotBlank() &&
            info.exported &&
            info.enabled &&
            app.enabled
    }
}

/** Starts only the resolved explicit component with no extras or extra flags. */
internal class AndroidActivityLaunchStarter(private val activity: Activity) : LaunchStarter {
    override fun start(spec: LaunchIntentSpec, target: ResolvedLaunchTarget): Boolean {
        if (!isSupportedLaunchSpec(spec)) return false
        if (!isTrustedResolvedTarget(spec, target)) return false
        val component = ComponentName(target.packageName, target.activityName)
        if (component.packageName != spec.packageName) return false
        val intent = Intent(spec.action)
            .setData(Uri.parse(spec.url))
            .addCategory(spec.category)
            .setPackage(spec.packageName)
            .setComponent(component)
        return try {
            activity.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }
}

/** Narrow seam so InstalledApps remains fail-closed and JVM-testable. */
internal fun interface AndroidPackageProbe {
    fun isEnabledInstalled(packageName: String): Boolean
}

/**
 * PackageManager-backed InstalledApps. Missing/unapproved/disabled packages and
 * visibility-restricted packages return false without logging.
 */
class AndroidInstalledApps internal constructor(
    private val probe: AndroidPackageProbe,
) : io.github.davidrotner.masach.remote.links.InstalledApps {
    constructor(context: Context) : this(
        androidPackageProbe(context.applicationContext.packageManager)
    )

    override fun isInstalled(packageName: String): Boolean {
        if (!LaunchIntentContract.PACKAGE_NAME.matches(packageName)) return false
        return try {
            probe.isEnabledInstalled(packageName)
        } catch (_: Exception) {
            false
        }
    }

    private companion object {
        fun androidPackageProbe(packageManager: PackageManager): AndroidPackageProbe =
            AndroidPackageProbe { packageName ->
                try {
                    @Suppress("DEPRECATION")
                    val info = packageManager.getPackageInfo(packageName, 0)
                    val app = info.applicationInfo ?: return@AndroidPackageProbe false
                    info.packageName == packageName &&
                        app.packageName == packageName &&
                        app.enabled
                } catch (_: Exception) {
                    false
                }
            }
    }
}
