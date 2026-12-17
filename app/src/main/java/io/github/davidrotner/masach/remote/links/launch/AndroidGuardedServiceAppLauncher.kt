package io.github.davidrotner.masach.remote.links.launch

import android.app.Activity
import io.github.davidrotner.masach.remote.links.ApprovedServiceDestination
import io.github.davidrotner.masach.remote.links.GuardedServiceAppLauncher
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.ServiceAppRegistry
import io.github.davidrotner.masach.remote.links.ServiceContent

/**
 * Guarded Android service-app handoff for the fixed YouTube allowlist. It never
 * receives or forwards the original signed URL/query: the launch URL is built
 * only from validated typed videoId/startSeconds. The target must be installed
 * and resolve an exported activity for the sanitized https URL; any mismatch,
 * absent package, off-foreground or off-main-thread call fails closed. No logging.
 */
class AndroidGuardedServiceAppLauncher internal constructor(
    private val approvedPackageNames: Set<String>,
    private val installedApps: InstalledApps,
    private val foregroundGate: LaunchForegroundGate,
    private val targetResolver: LaunchTargetResolver,
    private val starter: LaunchStarter,
) : GuardedServiceAppLauncher {

    constructor(
        activity: Activity,
        installedApps: InstalledApps,
    ) : this(
        approvedPackageNames = ServiceAppRegistry.YOUTUBE.allowedPackageNames().toSet(),
        installedApps = installedApps,
        foregroundGate = AndroidActivityForegroundGate(activity),
        targetResolver = AndroidLaunchTargetResolver(activity.packageManager),
        starter = AndroidActivityLaunchStarter(activity),
    )

    override fun launch(destination: ApprovedServiceDestination): HandoffLaunchResult {
        if (!safeCanLaunch()) return unavailable(LinkFailureCode.NOT_FOREGROUND)
        val allowed = ServiceAppRegistry.YOUTUBE.allowedPackageNames()
        val packageName = destination.packageName
        if (approvedPackageNames != allowed.toSet() ||
            packageName !in allowed ||
            destination.serviceKey != ServiceAppRegistry.YOUTUBE.serviceKey
        ) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        val content = destination.content as? ServiceContent.YouTubeVideo
            ?: return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        val url = youtubeLaunchUrl(content.videoId, content.startSeconds)
            ?: return unavailable(LinkFailureCode.INVALID_URL)
        if (!safeInstalled(packageName)) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        val spec = LaunchIntentSpec(packageName = packageName, url = url)
        if (!isSupportedLaunchSpec(spec)) return unavailable(LinkFailureCode.INVALID_URL)
        val target = try {
            targetResolver.resolve(spec)
        } catch (_: Exception) {
            null
        } ?: return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        if (target.packageName != packageName) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        if (!isTrustedResolvedTarget(spec, target)) {
            return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
        }
        val started = try {
            starter.start(spec, target)
        } catch (_: Exception) {
            false
        }
        if (!started) return unavailable(LinkFailureCode.FORBIDDEN_TARGET)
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

    internal companion object {
        /**
         * Builds the only external service URL from typed content. The raw
         * signed link and all original query parameters are never available here.
         */
        fun youtubeLaunchUrl(videoId: String, startSeconds: Long?): String? {
            if (!LaunchIntentContract.YOUTUBE_VIDEO_ID.matches(videoId)) return null
            if (startSeconds != null &&
                (startSeconds < 0L || startSeconds > LaunchIntentContract.MAX_START_SECONDS)
            ) {
                return null
            }
            val raw = if (startSeconds == null) {
                "https://www.youtube.com/watch?v=$videoId"
            } else {
                "https://www.youtube.com/watch?v=$videoId&t=$startSeconds"
            }
            val canonical = sanitizedCanonicalUrl(raw) ?: return null
            return canonical.takeIf { it.startsWith("https://www.youtube.com/watch?v=$videoId") }
        }
    }
}
