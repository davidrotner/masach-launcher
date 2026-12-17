package io.github.davidrotner.masach.remote.links

class FakeResolver(private val outcomes: Map<String, ResolverOutcome> = emptyMap()) : HostResolver {
    val calls = ArrayList<String>()
    val overrides = LinkedHashMap<String, ResolverOutcome>()

    override fun resolve(host: String): ResolverOutcome {
        calls += host
        return overrides[host] ?: outcomes[host] ?: ResolverOutcome.Failure(ResolverFailure.NETWORK_UNAVAILABLE)
    }
}

class FakeInstalledApps(private vararg val packages: String) : InstalledApps {
    override fun isInstalled(packageName: String): Boolean = packageName in packages
}

fun publicAnswers(vararg texts: String): ResolverOutcome.Answers =
    ResolverOutcome.Answers(texts.map { requireNotNull(IpAddress.parseStrict(it)) })

fun parseLink(raw: String, config: LinkPolicyConfig = LinkPolicyConfig()): ValidatedLink =
    when (val result = PublicLinkValidator(config).validate(raw)) {
        is UrlValidationResult.Valid -> result.link
        is UrlValidationResult.Invalid -> error("expected valid link, got ${result.failure}")
    }

fun resolver(host: String, vararg texts: String): FakeResolver =
    FakeResolver(mapOf(host to publicAnswers(*texts)))

fun homeState() = ReceiverLinkState(
    foreground = ForegroundState.HOME,
    remoteStatus = RemoteControlStatus.ACTIVE,
    acceptingCommands = true,
    localApprovalActive = false
)

fun ownerCommand(
    openMode: LinkOpenMode = LinkOpenMode.AUTO,
    approvalMode: LinkApprovalMode = LinkApprovalMode.NONE,
    issuedAtMs: Long = 1_000L,
    expiresAtMs: Long = 11_000L,
    requestId: String = "req_synthetic_link_0001"
) = LinkOpenCommand(
    requestId = requestId,
    role = LinkRole.ROOM_OWNER,
    openMode = openMode,
    approvalMode = approvalMode,
    issuedAtMs = issuedAtMs,
    expiresAtMs = expiresAtMs
)

fun guestCommand(
    openMode: LinkOpenMode = LinkOpenMode.AUTO,
    approvalMode: LinkApprovalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM,
    issuedAtMs: Long = 1_000L,
    expiresAtMs: Long = 11_000L,
    requestId: String = "req_synthetic_guest_0001"
) = LinkOpenCommand(
    requestId = requestId,
    role = LinkRole.GUEST_SHARE,
    openMode = openMode,
    approvalMode = approvalMode,
    issuedAtMs = issuedAtMs,
    expiresAtMs = expiresAtMs
)

fun mp4Observation(
    body: ByteArray = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()),
    contentType: String? = "video/mp4",
    statusCode: Int = 200,
    elapsedMs: Long = 50L
) = HttpProbeObservation(
    method = PinHttpMethod.GET,
    statusCode = statusCode,
    contentType = contentType,
    contentRange = null,
    contentLength = null,
    elapsedMs = elapsedMs,
    bodyPrefix = body
)

fun hlsObservation(
    body: ByteArray = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray(Charsets.US_ASCII),
    contentType: String? = "application/vnd.apple.mpegurl",
    statusCode: Int = 200,
    elapsedMs: Long = 50L
) = HttpProbeObservation(
    method = PinHttpMethod.GET,
    statusCode = statusCode,
    contentType = contentType,
    contentRange = null,
    contentLength = null,
    elapsedMs = elapsedMs,
    bodyPrefix = body
)

val ALL_CAPABILITIES = LinkCapabilities(
    serviceAppRouting = true,
    builtInPlayer = true,
    externalBrowser = true,
    headPreflight = true,
    rangePreflight = true
)

val APPROVED_BROWSER = ApprovedBrowserConfig("com.example.synthetic.browser")
