package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignedServiceHandoffTest {
    private val resolver = FakeResolver(
        mapOf(
            "www.youtube.com" to publicAnswers("93.184.216.34"),
            "media.example.com" to publicAnswers("93.184.216.34")
        )
    )
    private val installed = FakeInstalledApps(
        "com.google.android.youtube",
        "com.example.synthetic.browser"
    )
    private val policy = LinkRoutingPolicy(
        resolver = resolver,
        installedApps = installed,
        browserConfig = APPROVED_BROWSER,
        capabilities = ALL_CAPABILITIES
    )

    private fun input(
        url: String,
        externalSignedHandoffApproved: Boolean = false,
    ) = LinkOpenInput(
        rawUrl = url,
        command = ownerCommand(),
        state = homeState(),
        approval = PhysicalApprovalState.NotRequested,
        nowMs = 2_000L,
        externalSignedHandoffApproved = externalSignedHandoffApproved
    )

    @Test
    fun signedServiceUrlRequiresExplicitApprovalAndNeverLeaksToken() {
        val secret = "synthetic-secret-token-value"
        for (param in listOf("token", "sig")) {
            val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90&$param=$secret"
            val rejected = policy.route(input(url, externalSignedHandoffApproved = false))
            val rejection = (rejected as LinkRouteOutcome.Rejected).rejection
            assertEquals(LinkRejectionReason.SIGNED_HANDOFF_REQUIRES_APPROVAL, rejection.reason)
            assertEquals(
                LinkFailureCode.SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL,
                rejection.failureCode
            )
            assertEquals(CommandRejectionCode.APPROVAL_REJECTED, rejection.commandRejectionCode)
            assertFalse(rejected.toString().contains(secret))
            assertFalse(rejected.toString().contains("dQw4w9WgXcQ"))
            assertFalse(rejected.toString().contains("youtube.com"))

            val routed = policy.route(input(url, externalSignedHandoffApproved = true))
            val service = (routed as LinkRouteOutcome.Routed).destination as ApprovedServiceDestination
            assertEquals("com.google.android.youtube", service.packageName)
            val content = service.content as ServiceContent.YouTubeVideo
            assertEquals("dQw4w9WgXcQ", content.videoId)
            assertEquals(90L, content.startSeconds)
            assertFalse(routed.toString().contains(secret))
            assertFalse(service.toString().contains(secret))
            assertFalse(content.toString().contains(secret))
        }
    }

    @Test
    fun signedServiceUrlFallsBackToBrowserOnlyWithApprovalWhenServiceAbsent() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&token=synthetic-secret"
        val noYoutube = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = FakeInstalledApps("com.example.synthetic.browser"),
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val rejected = noYoutube.route(input(url, externalSignedHandoffApproved = false))
        assertEquals(
            LinkRejectionReason.SIGNED_HANDOFF_REQUIRES_APPROVAL,
            (rejected as LinkRouteOutcome.Rejected).rejection.reason
        )
        val routed = noYoutube.route(input(url, externalSignedHandoffApproved = true))
        assertTrue((routed as LinkRouteOutcome.Routed).destination is ApprovedBrowserDestination)
        assertFalse(routed.toString().contains("synthetic-secret"))
    }

    @Test
    fun tvPackageAlternativeIsRoutedOnlyWhenInstalledAndStillRedacted() {
        val tvPolicy = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = FakeInstalledApps(
                "com.google.android.youtube.tv",
                "com.example.synthetic.browser"
            ),
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val routed = tvPolicy.route(input("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90"))
        val service = (routed as LinkRouteOutcome.Routed).destination as ApprovedServiceDestination
        assertEquals("com.google.android.youtube.tv", service.packageName)
        assertEquals("youtube", service.serviceKey)
        val content = service.content as ServiceContent.YouTubeVideo
        assertEquals("dQw4w9WgXcQ", content.videoId)
        assertEquals(90L, content.startSeconds)
        assertFalse(service.toString().contains("youtube.tv"))
        assertFalse(service.toString().contains("dQw4w9WgXcQ"))
    }
}
