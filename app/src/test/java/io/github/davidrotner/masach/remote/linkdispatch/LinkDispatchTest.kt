package io.github.davidrotner.masach.remote.linkdispatch

import io.github.davidrotner.masach.remote.commands.CommandRejectionCode
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkApprovalMode as TvApprovalMode
import io.github.davidrotner.masach.remote.commands.LinkDisposition
import io.github.davidrotner.masach.remote.commands.LinkMode as TvLinkMode
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LinkPolicy
import io.github.davidrotner.masach.remote.commands.LinkValidation
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination
import io.github.davidrotner.masach.remote.links.ApprovedHttpsRequest
import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.ApprovedServiceDestination
import io.github.davidrotner.masach.remote.links.GuardedLinkTransport
import io.github.davidrotner.masach.remote.links.GuardedPlayerOpenResult
import io.github.davidrotner.masach.remote.links.GuardedPlayerStopResult
import io.github.davidrotner.masach.remote.links.GuardedTransportResponse
import io.github.davidrotner.masach.remote.links.GuardedTransportResult
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.IpAddress
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRouteOutcome
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.ResolverOutcome
import io.github.davidrotner.masach.remote.media.GuardedPreflightClient
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeResolver : HostResolver {
    val calls = ArrayList<String>()
    override fun resolve(host: String): ResolverOutcome {
        calls += host
        val answer = when (host) {
            "www.youtube.com", "media.example.com", "article.example.com" -> "93.184.216.34"
            else -> return ResolverOutcome.Failure(io.github.davidrotner.masach.remote.links.ResolverFailure.UNKNOWN)
        }
        return ResolverOutcome.Answers(listOf(requireNotNull(IpAddress.parseStrict(answer))))
    }
}

private class FakeInstalledApps(vararg packages: String) : InstalledApps {
    private val set = packages.toSet()
    override fun isInstalled(packageName: String): Boolean = packageName in set
}

private class FakeTransport(private val mediaBody: ByteArray?) : GuardedLinkTransport {
    val requests = ArrayList<ApprovedHttpsRequest>()
    override fun execute(request: ApprovedHttpsRequest): GuardedTransportResult {
        requests += request
        val get = request.method == PinHttpMethod.GET
        val body = if (get) mediaBody ?: ByteArray(0) else ByteArray(0)
        val contentType = if (mediaBody != null) "video/mp4" else "text/html"
        return GuardedTransportResult.Response(
            GuardedTransportResponse(
                statusCode = if (get && body.isEmpty()) 200 else 200,
                contentType = contentType,
                locationHeader = null,
                contentRange = null,
                contentLength = body.size.toLong(),
                bodyPrefix = body,
                totalBytesRead = body.size,
                elapsedMs = 50L,
            )
        )
    }
}

private class FakeMediaPort : DispatchMediaPlayer {
    var opened: ApprovedPlayerDestination? = null
    var listener: DispatchMediaListener? = null
    var requestId: String? = null
    var stopResult: GuardedPlayerStopResult = GuardedPlayerStopResult.Stopped(wasBuiltInPlayer = true)
    var openResult: GuardedPlayerOpenResult? = null
    var stops = 0

    override fun openForRequest(
        destination: ApprovedPlayerDestination,
        requestId: String,
        listener: DispatchMediaListener,
    ): GuardedPlayerOpenResult {
        opened = destination
        this.requestId = requestId
        this.listener = listener
        return openResult ?: GuardedPlayerOpenResult.Opening(destination.format)
    }

    override fun stopBuiltInPlayer(): GuardedPlayerStopResult {
        stops++
        return stopResult
    }
}

class LinkDispatchTest {
    private val base = 1_000_000L
    private val issued = Instant.ofEpochMilli(base)
    private val expires = Instant.ofEpochMilli(base + 10_000L)
    private val handling = Instant.ofEpochMilli(base)
    private val nowMs = base + 5_000L
    private val mp4Body = byteArrayOf(
        0, 0, 0, 0x18,
        'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
        'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
    )

    private val hostState = HostState(
        foreground = ForegroundState.HOME,
        remote = RemoteControlStatus.ACTIVE,
        localApproval = LocalApprovalState.inactive(),
        approvedPackages = setOf("com.example.synthetic.player"),
        roomName = "סלון",
    )

    private fun linkUrl(raw: String): io.github.davidrotner.masach.remote.commands.LinkUrl {
        val result = LinkPolicy.validate(raw)
        assertTrue(result is LinkValidation.Valid)
        return (result as LinkValidation.Valid).url
    }

    private fun request(
        raw: String,
        mode: TvLinkMode = TvLinkMode.AUTO,
        role: CommandRole = CommandRole.ROOM_OWNER,
        grantId: String = "grant_synthetic_owner_0001",
        approvalMode: TvApprovalMode? = TvApprovalMode.NONE,
        approvedAt: Instant? = null,
    ) = LinkOpenRequest(
        requestId = "req_synthetic_link_0001",
        link = linkUrl(raw),
        mode = mode,
        role = role,
        grantId = grantId,
        approvalMode = approvalMode,
        issuedAt = issued,
        expiresAt = expires,
        handlingStartedAt = handling,
        hostState = hostState,
        guestPhysicalApprovedAt = approvedAt,
    )

    private fun router(
        transport: FakeTransport,
        installed: FakeInstalledApps = FakeInstalledApps("com.google.android.youtube", "com.example.synthetic.browser"),
    ) = LinkRuntimeRouter(
        resolver = FakeResolver(),
        installedApps = installed,
        browserConfigProvider = { ApprovedBrowserConfig("com.example.synthetic.browser") },
        config = LinkPolicyConfig(),
        preflight = GuardedPreflightClient(
            resolver = FakeResolver(),
            transport = transport,
            config = LinkPolicyConfig(),
            clockMs = { 0L },
        ),
    )

    @Test
    fun serviceAndBrowserRoutesSkipPreflightWhileUnknownAutoProbesOnce() {
        val serviceTransport = FakeTransport(mediaBody = null)
        val service = router(serviceTransport).route(
            request("https://www.youtube.com/watch?v=dQw4w9WgXcQ", mode = TvLinkMode.AUTO),
            nowMs,
        )
        assertTrue(service is LinkRouteOutcome.Routed)
        assertTrue((service as LinkRouteOutcome.Routed).destination is ApprovedServiceDestination)
        assertTrue(serviceTransport.requests.isEmpty())

        val browserTransport = FakeTransport(mediaBody = null)
        val browser = router(browserTransport).route(
            request("https://article.example.com/story", mode = TvLinkMode.BROWSER),
            nowMs,
        )
        assertTrue(browser is LinkRouteOutcome.Routed)
        assertTrue((browser as LinkRouteOutcome.Routed).destination is ApprovedBrowserDestination)
        assertTrue(browserTransport.requests.isEmpty())

        val mediaTransport = FakeTransport(mediaBody = mp4Body)
        val media = router(mediaTransport).route(
            request("https://media.example.com/videos/clip.mp4", mode = TvLinkMode.AUTO),
            nowMs,
        )
        assertTrue(media is LinkRouteOutcome.Routed)
        assertTrue((media as LinkRouteOutcome.Routed).destination is ApprovedPlayerDestination)
        assertEquals(2, mediaTransport.requests.size)
        assertEquals(PinHttpMethod.HEAD, mediaTransport.requests[0].method)
        assertEquals(PinHttpMethod.GET, mediaTransport.requests[1].method)
    }

    @Test
    fun guestLinkRequiresPhysicalApprovalBeforeAnyNetworkPreflight() {
        val transport = FakeTransport(mediaBody = mp4Body)
        val pending = router(transport).route(
            request(
                "https://media.example.com/videos/clip.mp4",
                role = CommandRole.GUEST_SHARE,
                grantId = "grant_synthetic_guest_0001",
                approvalMode = TvApprovalMode.TV_PHYSICAL_PER_ITEM,
                approvedAt = null,
            ),
            nowMs,
        )
        assertTrue(pending is LinkRouteOutcome.Rejected)
        assertEquals(
            CommandRejectionCode.APPROVAL_REJECTED,
            (pending as LinkRouteOutcome.Rejected).rejection.toCommandRejectionCode(),
        )
        assertTrue(transport.requests.isEmpty())

        val approved = router(transport).route(
            request(
                "https://media.example.com/videos/clip.mp4",
                role = CommandRole.GUEST_SHARE,
                grantId = "grant_synthetic_guest_0001",
                approvalMode = TvApprovalMode.TV_PHYSICAL_PER_ITEM,
                approvedAt = Instant.ofEpochMilli(nowMs - 500L),
            ),
            nowMs,
        )
        assertTrue(approved is LinkRouteOutcome.Routed)
        assertTrue((approved as LinkRouteOutcome.Routed).destination is ApprovedPlayerDestination)
    }

    @Test
    fun dispatcherReportsHandoffsFirstFrameOnlyFromPlayerListenerAndStopsTruthfully() {
        val media = FakeMediaPort()
        val callbacks = RecordingCallbacks()
        val dispatcher = LinkDispatcher(
            router = router(FakeTransport(mediaBody = mp4Body)),
            serviceLauncher = LinkServiceLauncherPort {
                HandoffLaunchResult.Launched(handedOff = true)
            },
            browserLauncher = LinkBrowserLauncherPort {
                HandoffLaunchResult.Launched(handedOff = true)
            },
            mediaPlayer = media,
            clock = Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC),
        )
        dispatcher.callbacks = callbacks
        val service = dispatcher.open(
            request("https://www.youtube.com/watch?v=dQw4w9WgXcQ", mode = TvLinkMode.AUTO),
        )
        assertTrue(service is LinkOpenResult.Opened)
        assertEquals(LinkDisposition.SERVICE_APP_HANDOFF, (service as LinkOpenResult.Opened).disposition)
        assertTrue(service.handedOff)
        assertEquals(listOf("routed:SERVICE_APP_HANDOFF"), callbacks.events)

        val player = dispatcher.open(request("https://media.example.com/videos/clip.mp4"))
        assertTrue(player is LinkOpenResult.Opened)
        assertEquals(LinkDisposition.BUILT_IN_PLAYER_OPENING, (player as LinkOpenResult.Opened).disposition)
        assertFalse(player.handedOff)
        assertEquals("req_synthetic_link_0001", media.requestId)
        assertEquals(StopPlaybackResult.Stopped, dispatcher.stopPlayback())
        assertEquals(1, media.stops)

        // No active built-in player left: stop is not a fake success.
        assertEquals(StopPlaybackResult.NotControllable, dispatcher.stopPlayback())

        media.openResult = null
        val reopened = dispatcher.open(request("https://media.example.com/videos/clip2.mp4"))
        assertTrue(reopened is LinkOpenResult.Opened)
        val listener = media.listener!!
        listener.onFirstFrame("wrong_request", Instant.ofEpochMilli(nowMs))
        assertFalse(callbacks.events.any { it.startsWith("frame:") })
        listener.onFirstFrame("req_synthetic_link_0001", Instant.ofEpochMilli(nowMs + 200L))
        assertTrue(callbacks.events.contains("frame:req_synthetic_link_0001"))
        listener.onFailed(LinkFailureCode.NETWORK_UNAVAILABLE)
        assertTrue(callbacks.events.contains("failed:network_unavailable"))
        assertEquals(StopPlaybackResult.NotControllable, dispatcher.stopPlayback())
    }

    @Test
    fun unavailableHandoffMapsToTypedRejectionWithoutRoutedPlayback() {
        val callbacks = RecordingCallbacks()
        val dispatcher = LinkDispatcher(
            router = router(FakeTransport(mediaBody = null)),
            serviceLauncher = LinkServiceLauncherPort {
                HandoffLaunchResult.Unavailable(LinkFailureCode.NOT_FOREGROUND)
            },
            browserLauncher = LinkBrowserLauncherPort {
                HandoffLaunchResult.Unavailable(LinkFailureCode.NO_BROWSER_AVAILABLE)
            },
            mediaPlayer = FakeMediaPort(),
            clock = Clock.fixed(Instant.ofEpochMilli(nowMs), ZoneOffset.UTC),
        )
        dispatcher.callbacks = callbacks
        val service = dispatcher.open(
            request("https://www.youtube.com/watch?v=dQw4w9WgXcQ", mode = TvLinkMode.AUTO),
        )
        assertEquals(
            LinkOpenResult.Rejected(CommandRejectionCode.NOT_FOREGROUND),
            service,
        )
        val browser = dispatcher.open(
            request("https://article.example.com/story", mode = TvLinkMode.BROWSER),
        )
        assertEquals(
            LinkOpenResult.Rejected(CommandRejectionCode.PACKAGE_NOT_AVAILABLE),
            browser,
        )
        assertTrue(callbacks.events.isEmpty())
    }

    private class RecordingCallbacks : LinkPlaybackCallbacks {
        val events = ArrayList<String>()
        override fun onLinkRouted(requestId: String, disposition: LinkDisposition) {
            events += "routed:${disposition.name}"
        }
        override fun onFirstFrame(requestId: String, at: Instant) {
            events += "frame:$requestId"
        }
        override fun onPlaybackFailed(failureCode: String?) {
            events += "failed:$failureCode"
        }
        override fun onPlaybackStopped() {
            events += "stopped"
        }
    }
}
