package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.ApprovedHttpsRequest
import io.github.davidrotner.masach.remote.links.ApprovedHttpsTarget
import io.github.davidrotner.masach.remote.links.ApprovedPlayerDestination
import io.github.davidrotner.masach.remote.links.DnsLinkResolver
import io.github.davidrotner.masach.remote.links.DnsResolutionResult
import io.github.davidrotner.masach.remote.links.GuardedLinkTransport
import io.github.davidrotner.masach.remote.links.GuardedTransportResponse
import io.github.davidrotner.masach.remote.links.GuardedTransportResult
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.IpAddress
import io.github.davidrotner.masach.remote.links.LinkCapabilities
import io.github.davidrotner.masach.remote.links.LinkOpenCommand
import io.github.davidrotner.masach.remote.links.LinkOpenInput
import io.github.davidrotner.masach.remote.links.LinkOpenMode
import io.github.davidrotner.masach.remote.links.LinkApprovalMode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRole
import io.github.davidrotner.masach.remote.links.LinkRouteOutcome
import io.github.davidrotner.masach.remote.links.LinkRoutingPolicy
import io.github.davidrotner.masach.remote.links.PhysicalApprovalState
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.PreflightTrace
import io.github.davidrotner.masach.remote.links.PublicLinkValidator
import io.github.davidrotner.masach.remote.links.ReceiverLinkState
import io.github.davidrotner.masach.remote.links.RemoteControlStatus
import io.github.davidrotner.masach.remote.links.ForegroundState
import io.github.davidrotner.masach.remote.links.RequestCreationResult
import io.github.davidrotner.masach.remote.links.ResolverOutcome
import io.github.davidrotner.masach.remote.links.TransportFailure
import io.github.davidrotner.masach.remote.links.UrlValidationResult
import io.github.davidrotner.masach.remote.links.ValidatedLink
import io.github.davidrotner.masach.remote.links.ApprovedRedirectHop
import io.github.davidrotner.masach.remote.links.PinnedTransportPlan
import io.github.davidrotner.masach.remote.links.ValidatedMediaEvidence
import io.github.davidrotner.masach.remote.links.MediaEvidenceResult
import io.github.davidrotner.masach.remote.links.MediaEvidenceClassifier
import io.github.davidrotner.masach.remote.links.HttpProbeObservation
import java.io.ByteArrayInputStream
import java.io.InputStream

internal class MutableClock(var nowMs: Long = 1_000L) {
    fun advance(deltaMs: Long) {
        nowMs += deltaMs
    }

    operator fun invoke(): Long = nowMs
}

internal class MediaFakeResolver(
    private val outcomes: Map<String, ResolverOutcome> = emptyMap()
) : io.github.davidrotner.masach.remote.links.HostResolver {
    val calls = ArrayList<String>()
    val overrides = LinkedHashMap<String, ResolverOutcome>()

    override fun resolve(host: String): ResolverOutcome {
        calls += host
        return overrides[host] ?: outcomes[host] ?: ResolverOutcome.Failure(
            io.github.davidrotner.masach.remote.links.ResolverFailure.NETWORK_UNAVAILABLE
        )
    }
}

internal fun mediaPublicAnswers(vararg texts: String): ResolverOutcome.Answers =
    ResolverOutcome.Answers(texts.map { requireNotNull(IpAddress.parseStrict(it)) })

internal fun mediaParseLink(raw: String, config: LinkPolicyConfig = LinkPolicyConfig()): ValidatedLink =
    when (val result = PublicLinkValidator(config).validate(raw)) {
        is UrlValidationResult.Valid -> result.link
        is UrlValidationResult.Invalid -> error("expected valid synthetic link, got ${result.failure}")
    }

internal fun mediaTarget(link: ValidatedLink, resolver: MediaFakeResolver): ApprovedHttpsTarget {
    val result = DnsLinkResolver().resolve(link, resolver) as DnsResolutionResult.Success
    return result.target
}

internal fun mediaRequest(
    rawUrl: String,
    resolver: MediaFakeResolver,
    method: PinHttpMethod = PinHttpMethod.GET,
    headers: Map<String, String> = emptyMap(),
    maxResponseBytes: Int = 1024,
    timeoutMs: Long = 2_000L
): ApprovedHttpsRequest {
    val link = mediaParseLink(rawUrl)
    val target = mediaTarget(link, resolver)
    return when (
        val created = ApprovedHttpsRequest.create(
            link = link,
            target = target,
            method = method,
            desiredHeaders = headers,
            maxResponseBytes = maxResponseBytes,
            timeoutMs = timeoutMs
        )
    ) {
        is RequestCreationResult.Approved -> created.request
        is RequestCreationResult.Rejected -> error("synthetic request rejected: ${created.reason}")
    }
}

internal fun mediaTransportResponse(
    statusCode: Int,
    contentType: String? = null,
    locationHeader: String? = null,
    contentRange: String? = null,
    contentLength: Long? = null,
    body: ByteArray = ByteArray(0),
    elapsedMs: Long = 0L
): GuardedTransportResult.Response = GuardedTransportResult.Response(
    GuardedTransportResponse(
        statusCode = statusCode,
        contentType = contentType,
        locationHeader = locationHeader,
        contentRange = contentRange,
        contentLength = contentLength,
        bodyPrefix = body,
        totalBytesRead = body.size,
        elapsedMs = elapsedMs
    )
)

internal class FakeGuardedLinkTransport : GuardedLinkTransport {
    private val handlers = LinkedHashMap<String, (ApprovedHttpsRequest) -> GuardedTransportResult>()
    val requests = ArrayList<ApprovedHttpsRequest>()

    fun on(url: String, handler: (ApprovedHttpsRequest) -> GuardedTransportResult) {
        handlers[url] = handler
    }

    override fun execute(request: ApprovedHttpsRequest): GuardedTransportResult {
        requests += request
        val handler = handlers[request.link.canonicalUrl()]
            ?: return GuardedTransportResult.Failure(TransportFailure.NETWORK_UNAVAILABLE)
        return handler(request)
    }
}

internal class FakeGuardedStreamResponse(
    override val statusCode: Int,
    override val contentType: String? = null,
    override val locationHeader: String? = null,
    override val contentRange: String? = null,
    override val contentLength: Long? = null,
    body: ByteArray = ByteArray(0),
    override val bodyStream: InputStream = ByteArrayInputStream(body)
) : GuardedStreamResponse {
    var closed: Boolean = false
    override fun close() {
        closed = true
        runCatching { bodyStream.close() }
    }
}

internal fun streamResult(
    statusCode: Int,
    contentType: String? = null,
    locationHeader: String? = null,
    contentRange: String? = null,
    contentLength: Long? = null,
    body: ByteArray = ByteArray(0)
): GuardedStreamResult = GuardedStreamResult.Response(
    FakeGuardedStreamResponse(
        statusCode = statusCode,
        contentType = contentType,
        locationHeader = locationHeader,
        contentRange = contentRange,
        contentLength = contentLength,
        body = body
    )
)

internal class FakeGuardedStreamingTransport : GuardedStreamingLinkTransport {
    private val handlers = LinkedHashMap<String, (ApprovedHttpsRequest) -> GuardedStreamResult>()
    val requests = ArrayList<ApprovedHttpsRequest>()

    fun on(url: String, handler: (ApprovedHttpsRequest) -> GuardedStreamResult) {
        handlers[url] = handler
    }

    override fun execute(request: ApprovedHttpsRequest): GuardedStreamResult {
        requests += request
        val handler = handlers[request.link.canonicalUrl()]
            ?: return GuardedStreamResult.Failure(TransportFailure.NETWORK_UNAVAILABLE)
        return handler(request)
    }
}

internal fun mp4MagicBody(): ByteArray = byteArrayOf(
    0, 0, 0, 0x18,
    'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
    'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()
)

internal fun hlsBody(): ByteArray = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(Charsets.US_ASCII)

internal fun mediaPreflightTrace(
    body: ByteArray = mp4MagicBody(),
    contentType: String = "video/mp4"
) = PreflightTrace(
    listOf(
        HttpProbeObservation(
            method = PinHttpMethod.GET,
            statusCode = 200,
            contentType = contentType,
            contentRange = null,
            contentLength = null,
            elapsedMs = 50L,
            bodyPrefix = body
        )
    )
)

internal fun mediaDestination(
    rawUrl: String,
    resolver: MediaFakeResolver,
    format: io.github.davidrotner.masach.remote.links.MediaFormat =
        io.github.davidrotner.masach.remote.links.MediaFormat.MP4
): ApprovedPlayerDestination {
    val trace = when (format) {
        io.github.davidrotner.masach.remote.links.MediaFormat.MP4 -> mediaPreflightTrace()
        io.github.davidrotner.masach.remote.links.MediaFormat.HLS ->
            mediaPreflightTrace(hlsBody(), "application/vnd.apple.mpegurl")
    }
    val command = LinkOpenCommand(
        requestId = "req_synthetic_media_0001",
        role = LinkRole.ROOM_OWNER,
        openMode = LinkOpenMode.AUTO,
        approvalMode = LinkApprovalMode.NONE,
        issuedAtMs = 1_000L,
        expiresAtMs = 11_000L
    )
    val state = ReceiverLinkState(
        foreground = ForegroundState.HOME,
        remoteStatus = RemoteControlStatus.ACTIVE,
        acceptingCommands = true,
        localApprovalActive = false
    )
    val policy = LinkRoutingPolicy(
        resolver = resolver,
        installedApps = InstalledApps { false },
        browserConfig = ApprovedBrowserConfig(null),
        capabilities = LinkCapabilities(builtInPlayer = true)
    )
    val outcome = policy.route(
        LinkOpenInput(
            rawUrl = rawUrl,
            command = command,
            state = state,
            approval = PhysicalApprovalState.NotRequested,
            nowMs = 1_100L,
            handlingStartedAtMs = 1_100L,
            preflight = trace
        )
    )
    return (outcome as LinkRouteOutcome.Routed).destination as ApprovedPlayerDestination
}

internal fun mediaDestinationWithRange(
    base: ApprovedPlayerDestination,
    rangeStreaming: Boolean
): ApprovedPlayerDestination = ApprovedPlayerDestination(
    plan = base.plan,
    evidence = base.evidence,
    playWhenReady = base.playWhenReady,
    rangeStreaming = rangeStreaming
)
