package io.github.davidrotner.masach.remote.links

/** Resolver outputs raw addresses; policy validates every answer before use. */
sealed interface ResolverOutcome {
    data class Answers(val addresses: List<IpAddress>) : ResolverOutcome
    data class Failure(val failure: ResolverFailure) : ResolverOutcome
}

enum class ResolverFailure {
    TIMEOUT,
    NETWORK_UNAVAILABLE,
    SERVFAIL,
    REFUSED,
    UNKNOWN
}

/** No production implementation lives here; later transport agent supplies it. */
fun interface HostResolver {
    fun resolve(host: String): ResolverOutcome
}

/** Address that passed the public IPv4/IPv6 policy. */
class ApprovedIpAddress private constructor(val address: IpAddress) {
    val canonicalText: String get() = address.canonicalText

    override fun equals(other: Any?): Boolean =
        other is ApprovedIpAddress && other.address == address

    override fun hashCode(): Int = address.hashCode()
    override fun toString(): String = "ApprovedIpAddress($canonicalText)"

    internal companion object {
        fun fromValidated(address: IpAddress): ApprovedIpAddress? =
            if (PublicAddressPolicy.isPublic(address)) ApprovedIpAddress(address) else null
    }
}

/**
 * Pinned connection target. [originalTlsName] is always the canonical URL host
 * (never a resolved IP or redirect host) and [pinnedAddresses] is the complete
 * validated DNS answer set, or the single validated literal IP.
 */
class ApprovedHttpsTarget private constructor(
    val canonicalHost: CanonicalHost,
    val pinnedAddresses: List<ApprovedIpAddress>
) {
    val originalTlsName: String get() = canonicalHost.tlsServerName
    val hostHeader: String get() = canonicalHost.hostHeader

    override fun equals(other: Any?): Boolean =
        other is ApprovedHttpsTarget &&
            other.canonicalHost == canonicalHost &&
            other.pinnedAddresses == pinnedAddresses

    override fun hashCode(): Int = canonicalHost.hashCode() * 31 + pinnedAddresses.hashCode()

    override fun toString(): String =
        "ApprovedHttpsTarget(pinned=${pinnedAddresses.size}, redacted)"

    internal companion object {
        fun create(host: CanonicalHost, addresses: List<ApprovedIpAddress>): ApprovedHttpsTarget? =
            if (addresses.isEmpty()) null else ApprovedHttpsTarget(host, addresses.toList())
    }
}

sealed interface DnsResolutionResult {
    data class Success(val target: ApprovedHttpsTarget) : DnsResolutionResult
    data class Failure(
        val reason: LinkRejectionReason,
        val failureCode: LinkFailureCode?,
        val commandRejectionCode: CommandRejectionCode?
    ) : DnsResolutionResult
}

class DnsLinkResolver(private val config: LinkPolicyConfig = LinkPolicyConfig()) {

    fun resolve(link: ValidatedLink, resolver: HostResolver): DnsResolutionResult {
        if (link.isIpLiteral) {
            val address = IpAddress.parseStrict(link.canonicalHost.canonicalName)
                ?: return failure(
                    LinkRejectionReason.RESOLVER_FAILED,
                    LinkFailureCode.FORBIDDEN_TARGET,
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                )
            val approved = ApprovedIpAddress.fromValidated(address)
                ?: return failure(
                    LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS,
                    LinkFailureCode.FORBIDDEN_TARGET,
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                )
            val target = ApprovedHttpsTarget.create(link.canonicalHost, listOf(approved))
                ?: return failure(
                    LinkRejectionReason.RESOLVER_FAILED,
                    LinkFailureCode.NETWORK_UNAVAILABLE,
                    null
                )
            return DnsResolutionResult.Success(target)
        }

        val outcome = try {
            resolver.resolve(link.canonicalHost.canonicalName)
        } catch (_: Exception) {
            return failure(
                LinkRejectionReason.RESOLVER_FAILED,
                LinkFailureCode.NETWORK_UNAVAILABLE,
                null
            )
        }

        val addresses = when (outcome) {
            is ResolverOutcome.Failure -> return failure(
                LinkRejectionReason.RESOLVER_FAILED,
                LinkFailureCode.NETWORK_UNAVAILABLE,
                null
            )
            is ResolverOutcome.Answers -> outcome.addresses
        }
        if (addresses.isEmpty()) {
            return failure(
                LinkRejectionReason.RESOLVER_NO_ANSWERS,
                LinkFailureCode.FORBIDDEN_TARGET,
                CommandRejectionCode.LINK_FORBIDDEN_TARGET
            )
        }
        if (addresses.size > config.maxResolverAnswers) {
            return failure(
                LinkRejectionReason.RESOLVER_TOO_MANY_ANSWERS,
                LinkFailureCode.FORBIDDEN_TARGET,
                CommandRejectionCode.LINK_FORBIDDEN_TARGET
            )
        }

        // Inspect every answer before approving any; a mixed public/private
        // answer set is rejected as a whole (fail closed).
        val approved = ArrayList<ApprovedIpAddress>(addresses.size)
        val seen = HashSet<String>()
        for (address in addresses) {
            val checked = ApprovedIpAddress.fromValidated(address)
                ?: return failure(
                    LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS,
                    LinkFailureCode.FORBIDDEN_TARGET,
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                )
            if (seen.add(checked.canonicalText)) approved += checked
        }
        val target = ApprovedHttpsTarget.create(link.canonicalHost, approved)
            ?: return failure(
                LinkRejectionReason.RESOLVER_NO_ANSWERS,
                LinkFailureCode.FORBIDDEN_TARGET,
                CommandRejectionCode.LINK_FORBIDDEN_TARGET
            )
        return DnsResolutionResult.Success(target)
    }

    private fun failure(
        reason: LinkRejectionReason,
        failureCode: LinkFailureCode?,
        commandRejectionCode: CommandRejectionCode?
    ): DnsResolutionResult.Failure = DnsResolutionResult.Failure(reason, failureCode, commandRejectionCode)
}

enum class PinHttpMethod { HEAD, GET }

enum class HeaderPolicyFailure {
    INVALID_HEADER_NAME,
    INVALID_HEADER_VALUE,
    FORBIDDEN_HEADER,
    TOO_MANY_HEADERS,
    AUTH_CROSS_ORIGIN_FORBIDDEN,
    SENSITIVE_HEADER_NOT_ALLOWED
}

sealed interface HeaderPolicyResult {
    data class Allowed(val headers: SafeRequestHeaders) : HeaderPolicyResult
    data class Rejected(val failure: HeaderPolicyFailure) : HeaderPolicyResult
}

/** Immutable header map restricted to validated, non-credential request fields. */
class SafeRequestHeaders private constructor(private val values: Map<String, String>) {
    fun valueOf(name: String): String? = values[name.lowercase()]
    fun names(): Set<String> = values.keys
    fun asMap(): Map<String, String> = values.toMap()

    override fun equals(other: Any?): Boolean = other is SafeRequestHeaders && other.values == values
    override fun hashCode(): Int = values.hashCode()
    override fun toString(): String = "SafeRequestHeaders(names=${values.keys.sorted()})"

    internal companion object {
        fun create(values: Map<String, String>): SafeRequestHeaders =
            SafeRequestHeaders(values.mapKeys { it.key.lowercase() })
    }
}

object CrossOriginHeaderPolicy {
    private val SENSITIVE = setOf(
        "authorization",
        "proxy-authorization",
        "cookie",
        "cookie2",
        "x-api-key",
        "x-auth-token",
        "x-masach-csrf",
        "x-goog-signature",
        "x-amz-security-token"
    )
    private val ALWAYS_FORBIDDEN = setOf(
        "host",
        "connection",
        "content-length",
        "transfer-encoding",
        "te",
        "trailer",
        "upgrade",
        "expect",
        "proxy-connection",
        "set-cookie"
    )
    private val SAFE_ALLOWLIST = setOf("range", "if-range", "accept")
    private val HEADER_NAME = Regex("^[a-z0-9!#$%&'*+.^_`|~-]+$")
    private const val MAX_HEADER_VALUE_CHARS = 1024

    /**
     * [from] is the URL that produced the current request (previous redirect
     * hop, playlist or page) and [to] is the approved target URL. Sensitive
     * headers are only accepted for the exact same canonical origin; callers
     * never get a cookie jar from this policy.
     */
    fun sanitize(
        desired: Map<String, String>,
        from: ValidatedLink?,
        to: ValidatedLink
    ): HeaderPolicyResult {
        if (desired.size > 16) return HeaderPolicyResult.Rejected(HeaderPolicyFailure.TOO_MANY_HEADERS)
        val sameOrigin = from != null && from.isSameOrigin(to)
        val accepted = LinkedHashMap<String, String>()
        for ((rawName, value) in desired) {
            val name = rawName.lowercase()
            if (!HEADER_NAME.matches(name)) {
                return HeaderPolicyResult.Rejected(HeaderPolicyFailure.INVALID_HEADER_NAME)
            }
            if (value.length > MAX_HEADER_VALUE_CHARS || value.any {
                    it.code < 0x20 || it.code == 0x7F || it.code > 0x7E
                }) {
                return HeaderPolicyResult.Rejected(HeaderPolicyFailure.INVALID_HEADER_VALUE)
            }
            if (name in ALWAYS_FORBIDDEN) {
                return HeaderPolicyResult.Rejected(HeaderPolicyFailure.FORBIDDEN_HEADER)
            }
            if (name in SENSITIVE) {
                if (!sameOrigin) {
                    return HeaderPolicyResult.Rejected(HeaderPolicyFailure.AUTH_CROSS_ORIGIN_FORBIDDEN)
                }
                // Public links never supply credentials even on the same origin.
                return HeaderPolicyResult.Rejected(HeaderPolicyFailure.SENSITIVE_HEADER_NOT_ALLOWED)
            }
            if (name !in SAFE_ALLOWLIST) {
                return HeaderPolicyResult.Rejected(HeaderPolicyFailure.FORBIDDEN_HEADER)
            }
            accepted[name] = value
        }
        return HeaderPolicyResult.Allowed(SafeRequestHeaders.create(accepted))
    }
}

/** Immutable pinned request; [originalTlsName] is retained from the URL host. */
class ApprovedHttpsRequest private constructor(
    val link: ValidatedLink,
    val target: ApprovedHttpsTarget,
    val method: PinHttpMethod,
    val headers: SafeRequestHeaders,
    val maxResponseBytes: Int,
    val timeoutMs: Long
) {
    val originalTlsName: String get() = target.originalTlsName
    val pinnedAddresses: List<ApprovedIpAddress> get() = target.pinnedAddresses
    val requestTarget: String get() = link.pathAndQuery

    override fun equals(other: Any?): Boolean =
        other is ApprovedHttpsRequest &&
            other.link == link &&
            other.target == target &&
            other.method == method &&
            other.headers == headers &&
            other.maxResponseBytes == maxResponseBytes &&
            other.timeoutMs == timeoutMs

    override fun hashCode(): Int {
        var result = link.hashCode()
        result = result * 31 + target.hashCode()
        result = result * 31 + method.hashCode()
        result = result * 31 + headers.hashCode()
        result = result * 31 + maxResponseBytes
        result = result * 31 + timeoutMs.hashCode()
        return result
    }

    override fun toString(): String =
        "ApprovedHttpsRequest(method=$method, maxBytes=$maxResponseBytes, redacted)"

    companion object {
        fun create(
            link: ValidatedLink,
            target: ApprovedHttpsTarget,
            method: PinHttpMethod,
            desiredHeaders: Map<String, String> = emptyMap(),
            maxResponseBytes: Int,
            timeoutMs: Long,
            previousLink: ValidatedLink? = null
        ): RequestCreationResult {
            if (link.canonicalHost != target.canonicalHost) {
                return RequestCreationResult.Rejected(
                    LinkRejectionReason.FORBIDDEN_TARGET,
                    LinkFailureCode.FORBIDDEN_TARGET,
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                )
            }
            if (maxResponseBytes < 0 || timeoutMs < 0) {
                return RequestCreationResult.Rejected(
                    LinkRejectionReason.UNSUPPORTED,
                    LinkFailureCode.INVALID_URL,
                    CommandRejectionCode.INVALID_PARAMS
                )
            }
            val safeHeaders = when (val result = CrossOriginHeaderPolicy.sanitize(desiredHeaders, previousLink, link)) {
                is HeaderPolicyResult.Rejected -> {
                    val failure = when (result.failure) {
                        HeaderPolicyFailure.AUTH_CROSS_ORIGIN_FORBIDDEN -> LinkRejectionReason.CROSS_ORIGIN_AUTH_FORBIDDEN
                        else -> LinkRejectionReason.UNSUPPORTED
                    }
                    val failureCode = when (result.failure) {
                        HeaderPolicyFailure.AUTH_CROSS_ORIGIN_FORBIDDEN -> LinkFailureCode.FORBIDDEN_TARGET
                        else -> LinkFailureCode.INVALID_URL
                    }
                    return RequestCreationResult.Rejected(
                        failure,
                        failureCode,
                        CommandRejectionCode.LINK_FORBIDDEN_TARGET
                    )
                }
                is HeaderPolicyResult.Allowed -> result.headers
            }
            return RequestCreationResult.Approved(
                ApprovedHttpsRequest(
                    link = link,
                    target = target,
                    method = method,
                    headers = safeHeaders,
                    maxResponseBytes = maxResponseBytes,
                    timeoutMs = timeoutMs
                )
            )
        }
    }
}

sealed interface RequestCreationResult {
    data class Approved(val request: ApprovedHttpsRequest) : RequestCreationResult
    data class Rejected(
        val reason: LinkRejectionReason,
        val failureCode: LinkFailureCode?,
        val commandRejectionCode: CommandRejectionCode?
    ) : RequestCreationResult
}
