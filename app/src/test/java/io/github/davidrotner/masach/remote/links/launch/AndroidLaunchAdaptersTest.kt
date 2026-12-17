package io.github.davidrotner.masach.remote.links.launch

import io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination
import io.github.davidrotner.masach.remote.links.ApprovedServiceDestination
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.ServiceAppRegistry
import io.github.davidrotner.masach.remote.links.ServiceAppSpec
import io.github.davidrotner.masach.remote.links.ServiceContent
import io.github.davidrotner.masach.remote.links.parseLink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidLaunchAdaptersTest {
    private class FakeGate(var allowed: Boolean = true) : LaunchForegroundGate {
        var calls = 0
        override fun canLaunch(): Boolean {
            calls++
            return allowed
        }
    }

    private class FakeInstalledApps(private vararg val packages: String) : InstalledApps {
        var calls = 0
        var throwOnCall = false
        override fun isInstalled(packageName: String): Boolean {
            calls++
            if (throwOnCall) throw IllegalStateException("synthetic probe failure")
            return packageName in packages
        }
    }

    private class FakeResolver(
        var result: ResolvedLaunchTarget? = null,
        var throwOnCall: Boolean = false,
    ) : LaunchTargetResolver {
        val specs = ArrayList<LaunchIntentSpec>()
        override fun resolve(spec: LaunchIntentSpec): ResolvedLaunchTarget? {
            specs += spec
            if (throwOnCall) throw IllegalStateException("synthetic resolver failure")
            return result
        }
    }

    private class FakeStarter(
        var result: Boolean = true,
        var throwOnCall: Boolean = false,
    ) : LaunchStarter {
        val calls = ArrayList<Pair<LaunchIntentSpec, ResolvedLaunchTarget>>()
        override fun start(spec: LaunchIntentSpec, target: ResolvedLaunchTarget): Boolean {
            calls += spec to target
            if (throwOnCall) throw IllegalStateException("synthetic start failure")
            return result
        }
    }

    private val browser = "com.example.synthetic.browser"
    private val browserTarget = ResolvedLaunchTarget(browser, "$browser.BrowserActivity")
    private val youtube = "com.google.android.youtube"
    private val youtubeTarget = ResolvedLaunchTarget(youtube, "$youtube.YouTubeActivity")

    private fun browserDestination(
        url: String = "https://EXAMPLE.COM:443/Path/To?x=1#frag",
        packageName: String = browser,
    ) = ApprovedBrowserDestination(packageName, parseLink(url))

    private fun serviceDestination(
        videoId: String = "dQw4w9WgXcQ",
        startSeconds: Long? = 90L,
    ) = ApprovedServiceDestination(
        ServiceAppRegistry.YOUTUBE,
        ServiceContent.YouTubeVideo(videoId, startSeconds)
    )

    private fun browserLauncher(
        approved: String? = browser,
        installed: FakeInstalledApps = FakeInstalledApps(browser),
        gate: FakeGate = FakeGate(),
        resolver: FakeResolver = FakeResolver(browserTarget),
        starter: FakeStarter = FakeStarter(),
    ) = AndroidGuardedBrowserLauncher(
        approvedPackageName = approved,
        installedApps = installed,
        foregroundGate = gate,
        targetResolver = resolver,
        starter = starter,
    )

    private fun serviceLauncher(
        approved: Set<String> = ServiceAppRegistry.YOUTUBE.allowedPackageNames().toSet(),
        installed: FakeInstalledApps = FakeInstalledApps(youtube),
        gate: FakeGate = FakeGate(),
        resolver: FakeResolver = FakeResolver(youtubeTarget),
        starter: FakeStarter = FakeStarter(),
    ) = AndroidGuardedServiceAppLauncher(
        approvedPackageNames = approved,
        installedApps = installed,
        foregroundGate = gate,
        targetResolver = resolver,
        starter = starter,
    )

    @Test
    fun installedAppsRejectsMalformedNamesAndProbeFailures() {
        val probed = ArrayList<String>()
        val apps = AndroidInstalledApps { name ->
            probed += name
            when (name) {
                "com.example.enabled" -> true
                "com.example.disabled" -> false
                "com.example.throws" -> throw IllegalStateException("synthetic failure")
                else -> false
            }
        }
        assertTrue(apps.isInstalled("com.example.enabled"))
        assertFalse(apps.isInstalled("com.example.disabled"))
        assertFalse(apps.isInstalled("com.example.throws"))
        assertFalse(apps.isInstalled(""))
        assertFalse(apps.isInstalled("not a package"))
        assertFalse(apps.isInstalled("../com.example.enabled"))
        assertFalse(apps.isInstalled("singlelabel"))
        assertEquals(listOf("com.example.enabled", "com.example.disabled", "com.example.throws"), probed)
    }

    @Test
    fun browserHandoffLaunchesExplicitSanitizedUrlOnlyWhenForeground() {
        val gate = FakeGate()
        val installed = FakeInstalledApps(browser)
        val resolver = FakeResolver(browserTarget)
        val starter = FakeStarter()
        val result = browserLauncher(
            installed = installed,
            gate = gate,
            resolver = resolver,
            starter = starter,
        ).launch(browserDestination())

        assertEquals(HandoffLaunchResult.Launched(handedOff = true), result)
        assertEquals(1, gate.calls)
        assertEquals(1, installed.calls)
        assertEquals(1, resolver.specs.size)
        val spec = resolver.specs.single()
        assertEquals(browser, spec.packageName)
        assertEquals(LaunchIntentContract.ACTION_VIEW, spec.action)
        assertEquals(LaunchIntentContract.CATEGORY_BROWSABLE, spec.category)
        assertEquals("https://example.com/Path/To?x=1", spec.url)
        assertFalse(spec.url.contains("frag"))
        assertEquals(spec to browserTarget, starter.calls.single())
        assertFalse(spec.toString().contains("example.com"))
        assertFalse(spec.toString().contains(browser))
        assertFalse(browserTarget.toString().contains(browser))
        assertEquals("Launched(handedOff=true)", result.toString())
    }

    @Test
    fun browserHandoffFailsClosedOffForegroundBeforeInstalledOrResolverCalls() {
        val installed = FakeInstalledApps(browser)
        val resolver = FakeResolver(browserTarget)
        val starter = FakeStarter()
        val launcher = browserLauncher(
            installed = installed,
            gate = FakeGate(allowed = false),
            resolver = resolver,
            starter = starter,
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND),
            launcher.launch(browserDestination())
        )
        assertEquals(0, installed.calls)
        assertTrue(resolver.specs.isEmpty())
        assertTrue(starter.calls.isEmpty())

        val throwingGate = object : LaunchForegroundGate {
            override fun canLaunch(): Boolean = throw IllegalStateException("synthetic gate failure")
        }
        val throwingLauncher = AndroidGuardedBrowserLauncher(
            approvedPackageName = browser,
            installedApps = installed,
            foregroundGate = throwingGate,
            targetResolver = resolver,
            starter = starter,
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND),
            throwingLauncher.launch(browserDestination())
        )
        assertEquals(0, installed.calls)
    }

    @Test
    fun browserHandoffRejectsUnapprovedAbsentUnexportedAndFailedStart() {
        val resolver = FakeResolver(browserTarget)
        val starter = FakeStarter()
        val installed = FakeInstalledApps(browser)

        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            browserLauncher(
                approved = browser,
                installed = installed,
                resolver = resolver,
                starter = starter,
            ).launch(browserDestination(packageName = "com.evil.browser"))
        )
        assertEquals(0, installed.calls)
        assertTrue(resolver.specs.isEmpty())
        assertTrue(starter.calls.isEmpty())

        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                approved = null,
                installed = installed,
                resolver = resolver,
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                installed = FakeInstalledApps(),
                resolver = resolver,
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                installed = FakeInstalledApps(browser).apply { throwOnCall = true },
                resolver = resolver,
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                resolver = FakeResolver(result = null),
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                resolver = FakeResolver(throwOnCall = true),
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            browserLauncher(
                resolver = FakeResolver(ResolvedLaunchTarget("com.evil.browser", "EvilActivity")),
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                resolver = FakeResolver(ResolvedLaunchTarget(browser, "  ")),
                starter = starter,
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                resolver = resolver,
                starter = FakeStarter(result = false),
            ).launch(browserDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE),
            browserLauncher(
                resolver = resolver,
                starter = FakeStarter(throwOnCall = true),
            ).launch(browserDestination())
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun serviceHandoffBuildsSanitizedUrlFromTypedContentOnly() {
        val resolver = FakeResolver(youtubeTarget)
        val starter = FakeStarter()
        val installed = FakeInstalledApps(youtube)
        val result = serviceLauncher(
            installed = installed,
            resolver = resolver,
            starter = starter,
        ).launch(serviceDestination())

        assertEquals(HandoffLaunchResult.Launched(handedOff = true), result)
        assertEquals(1, installed.calls)
        val spec = resolver.specs.single()
        assertEquals(youtube, spec.packageName)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90", spec.url)
        assertFalse(spec.url.contains("token"))
        assertFalse(spec.url.contains("sig="))
        assertEquals(LaunchIntentContract.ACTION_VIEW, spec.action)
        assertEquals(LaunchIntentContract.CATEGORY_BROWSABLE, spec.category)
        assertEquals(spec to youtubeTarget, starter.calls.single())

        val noStartSpecs = FakeResolver(youtubeTarget)
        serviceLauncher(
            resolver = noStartSpecs,
            starter = FakeStarter(),
        ).launch(serviceDestination(startSeconds = null))
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ",
            noStartSpecs.specs.single().url
        )
        assertEquals(
            youtubeTarget,
            ResolvedLaunchTarget(youtube, "$youtube.YouTubeActivity")
        )
    }

    @Test
    fun serviceHandoffUrlBuilderRejectsInvalidTypedContent() {
        assertNull(AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("short", 90L))
        assertNull(AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("dQw4w9WgXcQ/evil", null))
        assertNull(AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("dQw4w9WgXcQ", -1L))
        assertNull(AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("dQw4w9WgXcQ", Int.MAX_VALUE.toLong() + 1L))
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=0",
            AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("dQw4w9WgXcQ", 0L)
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=2147483647",
            AndroidGuardedServiceAppLauncher.youtubeLaunchUrl("dQw4w9WgXcQ", Int.MAX_VALUE.toLong())
        )
    }

    @Test
    fun serviceHandoffFailsClosedForUnapprovedAbsentUnexportedAndOffForeground() {
        val installed = FakeInstalledApps(youtube)
        val resolver = FakeResolver(youtubeTarget)
        val starter = FakeStarter()

        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND),
            serviceLauncher(
                installed = installed,
                gate = FakeGate(allowed = false),
                resolver = resolver,
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(0, installed.calls)
        assertTrue(resolver.specs.isEmpty())
        assertTrue(starter.calls.isEmpty())

        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = installed,
                resolver = resolver,
                starter = starter,
            ).launch(ApprovedServiceDestination(
                ServiceAppSpec("com.evil.app", "youtube", emptySet()) { null },
                ServiceContent.YouTubeVideo("dQw4w9WgXcQ", 0L)
            ))
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                approved = setOf("com.evil.app"),
                installed = installed,
                resolver = resolver,
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = FakeInstalledApps(),
                resolver = resolver,
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = FakeInstalledApps(youtube).apply { throwOnCall = true },
                resolver = resolver,
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.INVALID_URL),
            serviceLauncher(
                installed = installed,
                resolver = resolver,
                starter = starter,
            ).launch(serviceDestination(videoId = "short", startSeconds = null))
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = installed,
                resolver = FakeResolver(result = null),
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = installed,
                resolver = FakeResolver(ResolvedLaunchTarget("com.evil.app", "EvilActivity")),
                starter = starter,
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = installed,
                resolver = resolver,
                starter = FakeStarter(result = false),
            ).launch(serviceDestination())
        )
        assertEquals(
            HandoffLaunchResult.Unavailable(LinkFailureCode.FORBIDDEN_TARGET),
            serviceLauncher(
                installed = installed,
                resolver = resolver,
                starter = FakeStarter(throwOnCall = true),
            ).launch(serviceDestination())
        )
        assertTrue(starter.calls.isEmpty())
    }

    @Test
    fun serviceHandoffAcceptsFixedTvAlternativePackageOnlyFromAllowedSet() {
        val tv = "com.google.android.youtube.tv"
        val tvTarget = ResolvedLaunchTarget(tv, "$tv.YouTubeActivity")
        val resolver = FakeResolver(tvTarget)
        val starter = FakeStarter()
        val destination = ApprovedServiceDestination(
            ServiceAppRegistry.YOUTUBE,
            ServiceContent.YouTubeVideo("dQw4w9WgXcQ", 90L),
            tv
        )
        val result = serviceLauncher(
            installed = FakeInstalledApps(tv),
            resolver = resolver,
            starter = starter,
        ).launch(destination)

        assertEquals(HandoffLaunchResult.Launched(handedOff = true), result)
        val spec = resolver.specs.single()
        assertEquals(tv, spec.packageName)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90", spec.url)
        assertEquals(spec to tvTarget, starter.calls.single())
    }

    @Test
    fun pureBoundaryHelpersRejectUnsupportedSpecsAndMismatchedTargets() {
        assertNull(sanitizedCanonicalUrl("http://example.com/"))
        assertNull(sanitizedCanonicalUrl("https://127.0.0.1/"))
        assertEquals(
            "https://example.com/Path?x=1",
            sanitizedCanonicalUrl("https://EXAMPLE.COM:443/Path?x=1#frag")
        )
        val valid = LaunchIntentSpec(
            packageName = browser,
            url = "https://example.com/Path",
        )
        assertTrue(isSupportedLaunchSpec(valid))
        assertTrue(isTrustedResolvedTarget(valid, browserTarget))
        assertFalse(isTrustedResolvedTarget(
            valid,
            ResolvedLaunchTarget("com.evil.browser", "EvilActivity")
        ))
        assertFalse(isSupportedLaunchSpec(valid.copy(url = "http://example.com/Path")))
        assertFalse(isSupportedLaunchSpec(valid.copy(url = "https://example.com/Path#fragment")))
        assertFalse(isSupportedLaunchSpec(valid.copy(action = "android.intent.action.SEND")))
        assertFalse(isSupportedLaunchSpec(valid.copy(category = "android.intent.category.DEFAULT")))
        assertFalse(isSupportedLaunchSpec(valid.copy(packageName = "not a package")))
    }
}
