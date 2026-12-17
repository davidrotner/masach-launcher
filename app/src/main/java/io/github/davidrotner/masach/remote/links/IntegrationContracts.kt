package io.github.davidrotner.masach.remote.links

fun interface InstalledApps {
    fun isInstalled(packageName: String): Boolean
}

/** Mirrors DeviceCapabilities.link; defaults are fail-closed (all false). */
data class LinkCapabilities(
    val serviceAppRouting: Boolean = false,
    val builtInPlayer: Boolean = false,
    val externalBrowser: Boolean = false,
    val headPreflight: Boolean = false,
    val rangePreflight: Boolean = false
)

/** Approved browser chosen locally on the TV; never derived from a link. */
data class ApprovedBrowserConfig(val packageName: String?)

/** Pinned transport plan. Initial hop only; later redirects go via RedirectGuard. */
class PinnedTransportPlan internal constructor(
    val initialHop: ApprovedRedirectHop,
    val config: LinkPolicyConfig
) {
    val link: ValidatedLink get() = initialHop.link
    val target: ApprovedHttpsTarget get() = initialHop.target
    val originalTlsName: String get() = initialHop.originalTlsName
    val validatedAddresses: List<ApprovedIpAddress> get() = initialHop.pinnedAddresses

    fun createInitialRequest(
        method: PinHttpMethod,
        desiredHeaders: Map<String, String> = emptyMap(),
        maxResponseBytes: Int,
        timeoutMs: Long
    ): RequestCreationResult = ApprovedHttpsRequest.create(
        link = link,
        target = target,
        method = method,
        desiredHeaders = desiredHeaders,
        maxResponseBytes = maxResponseBytes,
        timeoutMs = timeoutMs
    )

    override fun toString(): String =
        "PinnedTransportPlan(pinned=${validatedAddresses.size}, redacted)"
}

sealed interface ApprovedLinkDestination {
    val disposition: LinkDisposition
    val handler: LinkHandler
    val handedOff: Boolean
}

class ApprovedServiceDestination internal constructor(
    val spec: ServiceAppSpec,
    val content: ServiceContent,
    private val targetPackageName: String = spec.packageName
) : ApprovedLinkDestination {
    val packageName: String get() = targetPackageName
    val serviceKey: String get() = spec.serviceKey
    override val disposition: LinkDisposition get() = LinkDisposition.SERVICE_APP_HANDOFF
    override val handler: LinkHandler get() = LinkHandler.SERVICE_APP
    override val handedOff: Boolean get() = true

    override fun equals(other: Any?): Boolean =
        other is ApprovedServiceDestination &&
            other.packageName == packageName &&
            other.serviceKey == serviceKey &&
            other.content == content

    override fun hashCode(): Int =
        (packageName.hashCode() * 31 + serviceKey.hashCode()) * 31 + content.hashCode()

    override fun toString(): String =
        "ApprovedServiceDestination(content=redacted)"
}

class ApprovedBrowserDestination internal constructor(
    val browserPackageName: String,
    val link: ValidatedLink
) : ApprovedLinkDestination {
    override val disposition: LinkDisposition get() = LinkDisposition.EXTERNAL_BROWSER_HANDOFF
    override val handler: LinkHandler get() = LinkHandler.EXTERNAL_BROWSER
    override val handedOff: Boolean get() = true

    /** Only the Android browser handoff adapter may call this at the boundary. */
    fun canonicalUrlForLaunch(): String = link.canonicalUrl()

    override fun equals(other: Any?): Boolean =
        other is ApprovedBrowserDestination &&
            other.browserPackageName == browserPackageName &&
            other.link == link

    override fun hashCode(): Int = browserPackageName.hashCode() * 31 + link.hashCode()

    override fun toString(): String =
        "ApprovedBrowserDestination(redacted)"
}

class ApprovedPlayerDestination internal constructor(
    val plan: PinnedTransportPlan,
    val evidence: ValidatedMediaEvidence,
    val playWhenReady: Boolean = true,
    val rangeStreaming: Boolean = true
) : ApprovedLinkDestination {
    val format: MediaFormat get() = evidence.format
    val originalTlsName: String get() = plan.originalTlsName
    val validatedAddresses: List<ApprovedIpAddress> get() = plan.validatedAddresses
    override val disposition: LinkDisposition get() = LinkDisposition.BUILT_IN_PLAYER_OPENING
    override val handler: LinkHandler get() = LinkHandler.BUILT_IN_PLAYER
    override val handedOff: Boolean get() = false

    override fun equals(other: Any?): Boolean =
        other is ApprovedPlayerDestination &&
            other.plan.initialHop == plan.initialHop &&
            other.evidence == evidence &&
            other.playWhenReady == playWhenReady &&
            other.rangeStreaming == rangeStreaming

    override fun hashCode(): Int {
        var result = plan.initialHop.hashCode()
        result = 31 * result + evidence.hashCode()
        result = 31 * result + playWhenReady.hashCode()
        result = 31 * result + rangeStreaming.hashCode()
        return result
    }

    override fun toString(): String =
        "ApprovedPlayerDestination(format=$format, playWhenReady=$playWhenReady, rangeStreaming=$rangeStreaming, redacted)"
}

enum class TransportFailure {
    TIMEOUT,
    NETWORK_UNAVAILABLE,
    TLS_VERIFICATION_FAILED,
    PIN_MISMATCH,
    CANCELLED,
    RESPONSE_TOO_LARGE,
    UNSUPPORTED
}

/** Bounded response; [locationHeader] is returned to RedirectGuard, never auto-followed. */
class GuardedTransportResponse(
    val statusCode: Int,
    val contentType: String?,
    val locationHeader: String?,
    val contentRange: String?,
    val contentLength: Long?,
    bodyPrefix: ByteArray,
    val totalBytesRead: Int,
    val elapsedMs: Long
) {
    private val body: ByteArray = bodyPrefix.copyOf()
    val bodySize: Int get() = body.size
    fun bodyBytes(): ByteArray = body.copyOf()

    override fun toString(): String =
        "GuardedTransportResponse(status=$statusCode, bytes=$bodySize, elapsedMs=$elapsedMs, redacted)"
}

sealed interface GuardedTransportResult {
    data class Response(val value: GuardedTransportResponse) : GuardedTransportResult
    data class Failure(val failure: TransportFailure) : GuardedTransportResult
}

/**
 * Later guarded transport agent implements this. Contract:
 * - connect only to request.pinnedAddresses;
 * - verify TLS against request.originalTlsName (never an IP substitute);
 * - send only request.headers and Host from request.target.hostHeader;
 * - never follow redirects internally, return 3xx + Location to RedirectGuard;
 * - bound body to request.maxResponseBytes and honor timeoutMs/cancellation;
 * - honor system certificate store, no warning bypass, no proxy credential leak.
 */
fun interface GuardedLinkTransport {
    fun execute(request: ApprovedHttpsRequest): GuardedTransportResult
}

sealed interface GuardedPlayerOpenResult {
    data class Opening(val format: MediaFormat) : GuardedPlayerOpenResult
    data class Failure(
        val failureCode: LinkFailureCode?,
        val reason: String
    ) : GuardedPlayerOpenResult {
        override fun toString(): String =
            "GuardedPlayerOpenResult.Failure(code=$failureCode, reasonLength=${reason.length})"
    }
}

/**
 * Later guarded player agent implements this. Contract:
 * - accept only ApprovedPlayerDestination; never an arbitrary Uri/Intent;
 * - stream by ranges, never load the whole file to RAM;
 * - use RedirectGuard/HlsResourcePolicy for playlists, segments, keys,
 *   subtitles with the same pinning and cross-origin header rules;
 * - stop the player path if the library cannot enforce pinning/policy;
 * - report "playing" only after the built-in player's first frame callback;
 * - stopping playback is local and must survive revocation/modal transitions.
 */
interface GuardedMediaPlayer {
    fun open(destination: ApprovedPlayerDestination): GuardedPlayerOpenResult
    fun stopBuiltInPlayer(): GuardedPlayerStopResult
}

sealed interface GuardedPlayerStopResult {
    data class Stopped(val wasBuiltInPlayer: Boolean) : GuardedPlayerStopResult
    data class Failure(val failureCode: LinkFailureCode?) : GuardedPlayerStopResult
}

sealed interface HandoffLaunchResult {
    data class Launched(val handedOff: Boolean) : HandoffLaunchResult
    data class Unavailable(val failureCode: LinkFailureCode) : HandoffLaunchResult
}

/** Adapter builds an explicit package-targeted Intent from this typed value. */
fun interface GuardedBrowserLauncher {
    fun launch(destination: ApprovedBrowserDestination): HandoffLaunchResult
}

/** Adapter builds an explicit package-targeted Intent from allowlisted spec/content. */
fun interface GuardedServiceAppLauncher {
    fun launch(destination: ApprovedServiceDestination): HandoffLaunchResult
}
