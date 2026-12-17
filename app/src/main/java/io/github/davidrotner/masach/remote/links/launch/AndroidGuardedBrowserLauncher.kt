package io.github.davidrotner.masach.remote.links.launch

import android.app.Activity
import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination
import io.github.davidrotner.masach.remote.links.GuardedBrowserLauncher
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.LinkFailureCode

/**
 * Guarded Android browser handoff. It accepts only a typed
 * [ApprovedBrowserDestination], re-checks the locally approved installed
 * browser package, canonicalizes the https URL and launches an explicit
 * exported target for ACTION_VIEW + CATEGORY_BROWSABLE. It never accepts an
 * Intent from the network or derives a package from the URL. No logging.
 */
class AndroidGuardedBrowserLauncher internal constructor(
    private val approvedPackageName: String?,
    private val installedApps: InstalledApps,
    private val foregroundGate: LaunchForegroundGate,
    private val targetResolver: LaunchTargetResolver,
    private val starter: LaunchStarter,
) : GuardedBrowserLauncher {

    constructor(
        activity: Activity,
        installedApps: InstalledApps,
        approvedBrowser: ApprovedBrowserConfig,
    ) : this(
        approvedPackageName = approvedBrowser.packageName,
        installedApps = installedApps,
        foregroundGate = AndroidActivityForegroundGate(activity),
        targetResolver = AndroidLaunchTargetResolver(activity.packageManager),
        starter = AndroidActivityLaunchStarter(activity),
    )

    override fun launch(destination: ApprovedBrowserDestination): HandoffLaunchResult {
        if (!safeCanLaunch()) return unavailable(LinkFailureCode.NOT_FOREGROUND)
        val approved = approvedPackageName
        if (approved == null || !LaunchIntentContract.PACKAGE_NAME.matches(approved)) {
            return unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        }
        if (destination.browserPackageName != approved) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        if (!safeInstalled(approved)) {
            return unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        }
        val canonical = sanitizedCanonicalUrl(destination.canonicalUrlForLaunch())
            ?: return unavailable(LinkFailureCode.INVALID_URL)
        val spec = LaunchIntentSpec(packageName = approved, url = canonical)
        if (!isSupportedLaunchSpec(spec)) return unavailable(LinkFailureCode.INVALID_URL)
        val target = try {
            targetResolver.resolve(spec)
        } catch (_: Exception) {
            null
        } ?: return unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        if (target.packageName != approved) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        if (!isTrustedResolvedTarget(spec, target)) {
            return unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        }
        val started = try {
            starter.start(spec, target)
        } catch (_: Exception) {
            false
        }
        if (!started) return unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
        return HandoffLaunchResult.Launched(handedOff = true)
    }

    private fun safeCanLaunch(): Boolean = try {
        foregroundGate.canLaunch()
    } catch (_: Exception) {
        false
    }

    private fun safeInstalled(packageName: String): Boolean = try {
        installedApps.isInstalled(packageName)
    } catch (_: Exception) {
        false
    }

    private fun unavailable(code: LinkFailureCode): HandoffLaunchResult.Unavailable =
        HandoffLaunchResult.Unavailable(code)
}
