package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkRoutingPolicyTest {
    private val resolver = FakeResolver(
        mapOf(
            "www.youtube.com" to publicAnswers("93.184.216.34"),
            "media.example.com" to publicAnswers("93.184.216.34", "2606:4700:4700::1111"),
            "cdn.example.com" to publicAnswers("151.101.1.140"),
            "private.example.com" to publicAnswers("10.0.0.1")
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
        capabilities = ALL_CAPABILITIES,
        config = LinkPolicyConfig()
    )
    private val mp4Trace = PreflightTrace(listOf(mp4Observation()))
    private val hlsTrace = PreflightTrace(listOf(hlsObservation()))

    private fun input(
        url: String,
        command: LinkOpenCommand = ownerCommand(),
        state: ReceiverLinkState = homeState(),
        approval: PhysicalApprovalState = PhysicalApprovalState.NotRequested,
        nowMs: Long = 2_000L,
        handlingStartedAtMs: Long = nowMs,
        preflight: PreflightTrace? = null,
        externalSignedHandoffApproved: Boolean = false
    ) = LinkOpenInput(
        rawUrl = url,
        command = command,
        state = state,
        approval = approval,
        nowMs = nowMs,
        handlingStartedAtMs = handlingStartedAtMs,
        preflight = preflight,
        externalSignedHandoffApproved = externalSignedHandoffApproved
    )

    private fun routed(outcome: LinkRouteOutcome): ApprovedLinkDestination =
        (outcome as LinkRouteOutcome.Routed).destination

    private fun rejected(outcome: LinkRouteOutcome): LinkRejection =
        (outcome as LinkRouteOutcome.Rejected).rejection

    @Test
    fun installedAllowlistedServiceAppRoutesWithFixedPackageAndTypedContent() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=90&package=com.evil.app"
        val destination = routed(policy.route(input(url)))
        assertTrue(destination is ApprovedServiceDestination)
        val service = destination as ApprovedServiceDestination
        assertEquals("com.google.android.youtube", service.packageName)
        assertEquals("youtube", service.serviceKey)
        assertEquals(LinkDisposition.SERVICE_APP_HANDOFF, destination.disposition)
        assertEquals(LinkHandler.SERVICE_APP, destination.handler)
        assertTrue(destination.handedOff)
        val content = service.content as ServiceContent.YouTubeVideo
        assertEquals("dQw4w9WgXcQ", content.videoId)
        assertEquals(90L, content.startSeconds)
        assertFalse(destination.toString().contains("dQw4w9WgXcQ"))
        assertFalse(destination.toString().contains("https://"))
        assertFalse(destination.toString().contains("com.evil.app"))
    }

    @Test
    fun serviceAppUnavailableOrCapabilityOffFallsBackToApprovedBrowser() {
        val url = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val noYoutube = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = FakeInstalledApps("com.example.synthetic.browser"),
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val browser = routed(noYoutube.route(input(url)))
        assertTrue(browser is ApprovedBrowserDestination)
        assertEquals("com.example.synthetic.browser", (browser as ApprovedBrowserDestination).browserPackageName)
        assertEquals(LinkDisposition.EXTERNAL_BROWSER_HANDOFF, browser.disposition)
        assertEquals(LinkHandler.EXTERNAL_BROWSER, browser.handler)
        assertTrue(browser.handedOff)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", browser.link.canonicalUrl())
        assertFalse(browser.toString().contains("watch"))

        val noRouting = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installed,
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES.copy(serviceAppRouting = false)
        )
        assertTrue(routed(noRouting.route(input(url))) is ApprovedBrowserDestination)

        val noBrowser = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = FakeInstalledApps(),
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val noBrowserRejection = rejected(noBrowser.route(input(url)))
        assertEquals(LinkRejectionReason.NO_BROWSER_AVAILABLE, noBrowserRejection.reason)
        assertEquals(LinkFailureCode.NO_BROWSER_AVAILABLE, noBrowserRejection.failureCode)
        assertEquals(CommandRejectionCode.PACKAGE_NOT_AVAILABLE, noBrowserRejection.commandRejectionCode)

        val browserCapOff = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installed,
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES.copy(externalBrowser = false, serviceAppRouting = false)
        )
        val offRejection = rejected(browserCapOff.route(input(url)))
        assertEquals(LinkRejectionReason.NO_BROWSER_AVAILABLE, offRejection.reason)
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, offRejection.commandRejectionCode)

        val unapprovedBrowser = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installed,
            browserConfig = ApprovedBrowserConfig("com.example.uninstalled"),
            capabilities = ALL_CAPABILITIES
        )
        assertEquals(
            LinkRejectionReason.NO_BROWSER_AVAILABLE,
            rejected(unapprovedBrowser.route(input("https://media.example.com/article"))).reason
        )
        val malformedConfig = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installed,
            browserConfig = ApprovedBrowserConfig("not a package"),
            capabilities = ALL_CAPABILITIES
        )
        assertEquals(
            LinkRejectionReason.NO_BROWSER_AVAILABLE,
            rejected(malformedConfig.route(input("https://media.example.com/article"))).reason
        )
    }

    @Test
    fun directMp4EvidenceRoutesToBuiltInPlayerWithPinnedPlan() {
        val url = "https://media.example.com/videos/signed?token=synthetic-secret"
        val destination = routed(policy.route(input(url, preflight = mp4Trace)))
        assertTrue(destination is ApprovedPlayerDestination)
        val player = destination as ApprovedPlayerDestination
        assertEquals(MediaFormat.MP4, player.format)
        assertEquals(LinkDisposition.BUILT_IN_PLAYER_OPENING, destination.disposition)
        assertEquals(LinkHandler.BUILT_IN_PLAYER, destination.handler)
        assertFalse(destination.handedOff)
        assertTrue(player.playWhenReady)
        assertTrue(player.rangeStreaming)
        assertEquals("media.example.com", player.originalTlsName)
        assertEquals(listOf("93.184.216.34", "2606:4700:4700::1111"), player.validatedAddresses.map { it.canonicalText })
        assertFalse(destination.toString().contains("synthetic-secret"))
        assertFalse(destination.toString().contains("videos"))

        val request = (player.plan.createInitialRequest(
            method = PinHttpMethod.GET,
            desiredHeaders = mapOf("Range" to "bytes=0-65535"),
            maxResponseBytes = 65536,
            timeoutMs = 2000
        ) as RequestCreationResult.Approved).request
        assertEquals("media.example.com", request.originalTlsName)
        assertEquals(player.validatedAddresses, request.pinnedAddresses)
    }

    @Test
    fun directHlsEvidenceRoutesToBuiltInPlayerAndUrlHintsAloneDoNot() {
        val hlsUrl = "https://media.example.com/live/stream.m3u8"
        val hls = routed(policy.route(input(hlsUrl, preflight = hlsTrace))) as ApprovedPlayerDestination
        assertEquals(MediaFormat.HLS, hls.format)
        assertEquals("media.example.com", hls.originalTlsName)

        val extensionOnly = routed(policy.route(input("https://media.example.com/videos/synthetic.mp4")))
        assertTrue(extensionOnly is ApprovedBrowserDestination)

        val fakeHtmlVideo = PreflightTrace(listOf(mp4Observation(body = "<html></html>".toByteArray())))
        val fake = routed(policy.route(input("https://media.example.com/fake.mp4", preflight = fakeHtmlVideo)))
        assertTrue(fake is ApprovedBrowserDestination)
    }

    @Test
    fun playerUnavailableFailsClosedInsteadOfHandingMediaTokenToBrowser() {
        val noPlayer = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installed,
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES.copy(builtInPlayer = false)
        )
        val auto = rejected(noPlayer.route(input("https://media.example.com/v.mp4", preflight = mp4Trace)))
        assertEquals(LinkRejectionReason.PLAYER_UNSUPPORTED, auto.reason)
        assertEquals(LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT, auto.failureCode)
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, auto.commandRejectionCode)

        val manual = rejected(noPlayer.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand(openMode = LinkOpenMode.PLAYER),
            preflight = mp4Trace
        )))
        assertEquals(LinkRejectionReason.PLAYER_UNSUPPORTED, manual.reason)
    }

    @Test
    fun manualPlayerRequiresValidatedEvidenceAndRespectsTimeout() {
        val noEvidence = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand(openMode = LinkOpenMode.PLAYER)
        )))
        assertEquals(LinkRejectionReason.NO_MEDIA_EVIDENCE, noEvidence.reason)
        assertEquals(LinkFailureCode.NO_MEDIA_EVIDENCE, noEvidence.failureCode)
        assertEquals(CommandRejectionCode.LINK_INVALID, noEvidence.commandRejectionCode)

        val timeout = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand(openMode = LinkOpenMode.PLAYER),
            preflight = PreflightTrace(listOf(mp4Observation(elapsedMs = 2001)))
        )))
        assertEquals(LinkRejectionReason.PREFLIGHT_TIMEOUT, timeout.reason)
        assertEquals(LinkFailureCode.PREFLIGHT_TIMEOUT, timeout.failureCode)

        val valid = routed(policy.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand(openMode = LinkOpenMode.PLAYER),
            preflight = mp4Trace
        )))
        assertTrue(valid is ApprovedPlayerDestination)
    }

    @Test
    fun manualBrowserOverridesAutomaticServiceAndRequiresApprovedBrowser() {
        val serviceUrl = "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        val browser = routed(policy.route(input(serviceUrl, command = ownerCommand(openMode = LinkOpenMode.BROWSER))))
        assertTrue(browser is ApprovedBrowserDestination)

        val noBrowser = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = FakeInstalledApps(),
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val rejection = rejected(noBrowser.route(input(
            serviceUrl,
            command = ownerCommand(openMode = LinkOpenMode.BROWSER)
        )))
        assertEquals(LinkRejectionReason.NO_BROWSER_AVAILABLE, rejection.reason)
    }

    @Test
    fun signedExternalBrowserHandoffRequiresApprovalButBuiltInPlayerDoesNot() {
        val signedUrl = "https://media.example.com/v.mp4?sig=synthetic-secret"
        val autoSignedNoEvidence = rejected(policy.route(input(signedUrl)))
        assertEquals(LinkRejectionReason.SIGNED_HANDOFF_REQUIRES_APPROVAL, autoSignedNoEvidence.reason)
        assertEquals(
            LinkFailureCode.SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL,
            autoSignedNoEvidence.failureCode
        )
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, autoSignedNoEvidence.commandRejectionCode)
        assertFalse(autoSignedNoEvidence.toString().contains("synthetic-secret"))

        val approvedBrowser = routed(policy.route(input(signedUrl, externalSignedHandoffApproved = true)))
        assertTrue(approvedBrowser is ApprovedBrowserDestination)
        assertFalse(approvedBrowser.toString().contains("synthetic-secret"))

        val player = routed(policy.route(input(signedUrl, preflight = mp4Trace)))
        assertTrue(player is ApprovedPlayerDestination)
        assertFalse(player.toString().contains("synthetic-secret"))

        val manualBrowserRejected = rejected(policy.route(input(
            signedUrl,
            command = ownerCommand(openMode = LinkOpenMode.BROWSER)
        )))
        assertEquals(LinkRejectionReason.SIGNED_HANDOFF_REQUIRES_APPROVAL, manualBrowserRejected.reason)
    }

    @Test
    fun guestInitialRequestOpensNoNetworkAndApprovedRequestRoutesOnce() {
        val url = "https://media.example.com/v.mp4"
        val command = guestCommand(issuedAtMs = 1_000L, expiresAtMs = 11_000L)
        val initial = policy.route(input(
            url,
            command = command,
            nowMs = 2_000L,
            preflight = mp4Trace
        ))
        assertTrue(initial is LinkRouteOutcome.RequiresGuestApproval)
        val challenge = (initial as LinkRouteOutcome.RequiresGuestApproval).challenge
        assertEquals(command.requestId, challenge.requestId)
        assertEquals(parseLink(url).fingerprint(), challenge.fingerprint)
        assertTrue(resolver.calls.isEmpty())
        assertFalse(challenge.toString().contains("media.example.com"))

        val approval = PhysicalApprovalState.Approved(
            kind = LocalApprovalKind.GUEST_LINK,
            source = PhysicalApprovalSource.PHYSICAL_REMOTE,
            requestId = command.requestId,
            fingerprint = challenge.fingerprint,
            approvedAtMs = 2_500L,
            consumed = false
        )
        val routedOutcome = policy.route(input(
            url,
            command = command,
            approval = approval,
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L,
            preflight = mp4Trace
        ))
        assertTrue(routedOutcome is LinkRouteOutcome.Routed)
        assertTrue(((routedOutcome as LinkRouteOutcome.Routed).destination) is ApprovedPlayerDestination)

        val wrongApproval = approval.copy(
            fingerprint = parseLink("https://media.example.com/other.mp4").fingerprint()
        )
        val rejected = rejected(policy.route(input(
            url,
            command = command,
            approval = wrongApproval,
            nowMs = 2_500L,
            handlingStartedAtMs = 2_000L,
            preflight = mp4Trace
        )))
        assertEquals(LinkRejectionReason.GUEST_APPROVAL_BINDING_MISMATCH, rejected.reason)
    }

    @Test
    fun invalidForbiddenAndUnsatisfiedForegroundCommandsAreRejectedBeforeDns() {
        val resolverCallsBefore = resolver.calls.size
        val invalidHttp = rejected(policy.route(input("http://media.example.com/v.mp4")))
        assertEquals(LinkRejectionReason.INVALID_URL, invalidHttp.reason)
        assertEquals(LinkFailureCode.INVALID_URL, invalidHttp.failureCode)
        assertEquals(CommandRejectionCode.LINK_INVALID, invalidHttp.commandRejectionCode)

        val privateLiteral = rejected(policy.route(input("https://10.0.0.1/v.mp4")))
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, privateLiteral.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, privateLiteral.failureCode)
        assertEquals(CommandRejectionCode.LINK_FORBIDDEN_TARGET, privateLiteral.commandRejectionCode)

        val localName = rejected(policy.route(input("https://printer.local/v.mp4")))
        assertEquals(LinkRejectionReason.FORBIDDEN_TARGET, localName.reason)

        val expiredCommand = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand(issuedAtMs = 1_000L, expiresAtMs = 11_000L),
            nowMs = 11_000L
        )))
        assertEquals(LinkRejectionReason.COMMAND_EXPIRED, expiredCommand.reason)
        assertEquals(CommandRejectionCode.EXPIRED, expiredCommand.commandRejectionCode)

        val notHome = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            state = homeState().copy(foreground = ForegroundState.EXTERNAL_APP)
        )))
        assertEquals(LinkRejectionReason.NOT_FOREGROUND, notHome.reason)
        assertEquals(LinkFailureCode.NOT_FOREGROUND, notHome.failureCode)

        val modal = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            state = homeState().copy(localApprovalActive = true, localApprovalKind = LocalApprovalKind.GUEST_LINK)
        )))
        assertEquals(LinkRejectionReason.APPROVAL_MODAL_ACTIVE, modal.reason)
        assertEquals(LinkFailureCode.APPROVAL_MODAL_ACTIVE, modal.failureCode)

        val family = rejected(policy.route(input(
            "https://media.example.com/v.mp4",
            command = ownerCommand().copy(role = LinkRole.FAMILY_REMOTE)
        )))
        assertEquals(LinkRejectionReason.ROLE_NOT_ALLOWED, family.reason)
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, family.commandRejectionCode)

        assertEquals(resolverCallsBefore, resolver.calls.size)
    }

    @Test
    fun dnsFailureAndMixedPrivateAnswersFailClosed() {
        val privateDns = rejected(policy.route(input("https://private.example.com/v.mp4", preflight = mp4Trace)))
        assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, privateDns.reason)
        assertEquals(LinkFailureCode.FORBIDDEN_TARGET, privateDns.failureCode)

        val networkFailure = rejected(policy.route(input("https://unknown.example.com/v.mp4")))
        assertEquals(LinkRejectionReason.RESOLVER_FAILED, networkFailure.reason)
        assertEquals(LinkFailureCode.NETWORK_UNAVAILABLE, networkFailure.failureCode)
        assertTrue(networkFailure.commandRejectionCode == null)

        val mixed = rejected(policy.route(input("https://mixed.example.com/v.mp4")))
        // unknown host fails resolver too; add mixed resolver below for explicit check
        assertEquals(LinkRejectionReason.RESOLVER_FAILED, mixed.reason)
        val mixedPolicy = LinkRoutingPolicy(
            resolver = FakeResolver(
                mapOf(
                    "mixed.example.com" to publicAnswers("93.184.216.34", "10.0.0.9")
                )
            ),
            installedApps = installed,
            browserConfig = APPROVED_BROWSER,
            capabilities = ALL_CAPABILITIES
        )
        val mixedResult = rejected(mixedPolicy.route(input("https://mixed.example.com/v.mp4")))
        assertEquals(LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS, mixedResult.reason)
    }

    @Test
    fun publicIpLiteralRoutesWithoutResolverAndNoLinkLeaksIntoOutcomes() {
        val before = resolver.calls.size
        val url = "https://8.8.8.8/video?sig=synthetic-secret"
        val destination = routed(policy.route(input(url, preflight = mp4Trace)))
        assertTrue(destination is ApprovedPlayerDestination)
        val player = destination as ApprovedPlayerDestination
        assertEquals("8.8.8.8", player.originalTlsName)
        assertEquals(listOf("8.8.8.8"), player.validatedAddresses.map { it.canonicalText })
        assertEquals(before, resolver.calls.size)
        assertFalse(player.toString().contains("synthetic-secret"))
        assertFalse(player.toString().contains("8.8.8.8"))
    }

    @Test
    fun noRawLinkAppearsInAnyFailureOrDestinationString() {
        val secret = "synthetic-secret-value"
        val urls = listOf(
            "https://media.example.com/path/$secret?token=$secret",
            "https://10.0.0.1/path/$secret",
            "http://media.example.com/path/$secret",
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ&token=$secret"
        )
        for (url in urls) {
            val outcomes = listOf(
                policy.route(input(url, preflight = mp4Trace)),
                policy.route(input(url, command = ownerCommand(openMode = LinkOpenMode.BROWSER))),
                policy.route(input(url, state = homeState().copy(foreground = ForegroundState.SCREEN_OFF)))
            )
            for (outcome in outcomes) {
                assertFalse(outcome.toString().contains(secret))
            }
        }
        val inputString = input("https://media.example.com/path/$secret?token=$secret").toString()
        assertFalse(inputString.contains(secret))
        assertFalse(inputString.contains("https://"))
    }
}
