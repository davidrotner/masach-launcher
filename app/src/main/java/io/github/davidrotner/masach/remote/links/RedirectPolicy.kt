package io.github.davidrotner.masach.remote.links

class ApprovedRedirectHop internal constructor(
    val index: Int,
    val link: ValidatedLink,
    val target: ApprovedHttpsTarget
) {
    val originalTlsName: String get() = target.originalTlsName
    val pinnedAddresses: List<ApprovedIpAddress> get() = target.pinnedAddresses
    fun sameOrigin(other: ApprovedRedirectHop): Boolean = link.isSameOrigin(other.link)

    fun createRequest(
        method: PinHttpMethod,
        desiredHeaders: Map<String, String> = emptyMap(),
        maxResponseBytes: Int,
        timeoutMs: Long,
        previousLink: ValidatedLink? = null
    ): RequestCreationResult = ApprovedHttpsRequest.create(
        link = link,
        target = target,
        method = method,
        desiredHeaders = desiredHeaders,
        maxResponseBytes = maxResponseBytes,
        timeoutMs = timeoutMs,
        previousLink = previousLink
    )

    override fun equals(other: Any?): Boolean =
        other is ApprovedRedirectHop &&
            other.index == index &&
            other.link == link &&
            other.target == target

    override fun hashCode(): Int = (index * 31 + link.hashCode()) * 31 + target.hashCode()
    override fun toString(): String =
        "ApprovedRedirectHop(index=$index, redacted)"
}

class RedirectChain private constructor(val hops: List<ApprovedRedirectHop>) {
    init {
        require(hops.isNotEmpty())
    }

    val initial: ApprovedRedirectHop get() = hops.first()
    val current: ApprovedRedirectHop get() = hops.last()
    val redirectCount: Int get() = hops.size - 1
    val sameOriginAsInitial: Boolean get() = initial.link.isSameOrigin(current.link)

    fun withNext(hop: ApprovedRedirectHop): RedirectChain = RedirectChain(hops + hop)

    override fun toString(): String =
        "RedirectChain(redirects=$redirectCount, redacted)"

    companion object {
        internal fun start(hop: ApprovedRedirectHop): RedirectChain = RedirectChain(listOf(hop))
    }
}

sealed interface RedirectStartResult {
    data class Started(val chain: RedirectChain) : RedirectStartResult
    data class Rejected(val rejection: LinkRejection) : RedirectStartResult
}

sealed interface RedirectFollowResult {
    data class Followed(val chain: RedirectChain) : RedirectFollowResult
    data class Rejected(val rejection: LinkRejection) : RedirectFollowResult
}

/**
 * Pure redirect guard. It never follows a Location itself. Every hop is
 * re-validated through the full URL policy, all DNS answers are checked again
 * and the new pin keeps the redirect target's canonical TLS name. At most
 * [LinkPolicyConfig.maxRedirects] (3) redirects are permitted.
 */
class RedirectGuard(
    private val resolver: HostResolver,
    private val config: LinkPolicyConfig = LinkPolicyConfig()
) {
    private val validator = PublicLinkValidator(config)
    private val dns = DnsLinkResolver(config)
    private val locationResolver = RedirectLocationResolver(validator)

    fun start(link: ValidatedLink, preResolvedTarget: ApprovedHttpsTarget? = null): RedirectStartResult {
        val target = if (preResolvedTarget != null) {
            if (preResolvedTarget.canonicalHost != link.canonicalHost) {
                return RedirectStartResult.Rejected(
                    rejection(
                        LinkRejectionReason.FORBIDDEN_TARGET,
                        LinkFailureCode.FORBIDDEN_TARGET,
                        CommandRejectionCode.LINK_FORBIDDEN_TARGET
                    )
                )
            }
            preResolvedTarget
        } else {
            when (val result = dns.resolve(link, resolver)) {
                is DnsResolutionResult.Success -> result.target
                is DnsResolutionResult.Failure -> return RedirectStartResult.Rejected(
                    rejection(result.reason, result.failureCode, result.commandRejectionCode)
                )
            }
        }
        return RedirectStartResult.Started(RedirectChain.start(ApprovedRedirectHop(0, link, target)))
    }

    fun follow(
        chain: RedirectChain,
        locationHeader: String?,
        resolverOverride: HostResolver = resolver
    ): RedirectFollowResult {
        if (locationHeader.isNullOrEmpty()) {
            return RedirectFollowResult.Rejected(
                rejection(
                    LinkRejectionReason.REDIRECT_INVALID,
                    LinkFailureCode.INVALID_URL,
                    CommandRejectionCode.LINK_INVALID
                )
            )
        }
        if (chain.redirectCount >= config.maxRedirects) {
            return RedirectFollowResult.Rejected(
                rejection(
                    LinkRejectionReason.REDIRECT_TOO_MANY,
                    LinkFailureCode.FORBIDDEN_TARGET,
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                )
            )
        }
        val nextLink = when (val resolved = locationResolver.resolve(chain.current.link, locationHeader)) {
            is LocationResolutionResult.Resolved -> resolved.link
            is LocationResolutionResult.Rejected -> {
                val failureCode = if (resolved.forbiddenTarget) {
                    LinkFailureCode.FORBIDDEN_TARGET
                } else {
                    LinkFailureCode.INVALID_URL
                }
                val commandCode = if (resolved.forbiddenTarget) {
                    CommandRejectionCode.LINK_FORBIDDEN_TARGET
                } else {
                    CommandRejectionCode.LINK_INVALID
                }
                return RedirectFollowResult.Rejected(
                    rejection(
                        if (resolved.forbiddenTarget) LinkRejectionReason.FORBIDDEN_TARGET
                        else LinkRejectionReason.REDIRECT_INVALID,
                        failureCode,
                        commandCode
                    )
                )
            }
        }
        // DNS is re-resolved for every hop, even when host is unchanged.
        val nextTarget = when (val result = dns.resolve(nextLink, resolverOverride)) {
            is DnsResolutionResult.Success -> result.target
            is DnsResolutionResult.Failure -> {
                return RedirectFollowResult.Rejected(
                    rejection(
                        if (result.reason == LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS ||
                            result.reason == LinkRejectionReason.RESOLVER_NO_ANSWERS ||
                            result.reason == LinkRejectionReason.RESOLVER_TOO_MANY_ANSWERS
                        ) LinkRejectionReason.REDIRECT_FORBIDDEN_TARGET else result.reason,
                        result.failureCode,
                        result.commandRejectionCode
                    )
                )
            }
        }
        val hop = ApprovedRedirectHop(chain.redirectCount + 1, nextLink, nextTarget)
        return RedirectFollowResult.Followed(chain.withNext(hop))
    }
}

sealed interface LocationResolutionResult {
    data class Resolved(val link: ValidatedLink) : LocationResolutionResult
    data class Rejected(
        val failure: UrlValidationFailure?,
        val forbiddenTarget: Boolean,
        val relativeInvalid: Boolean = false
    ) : LocationResolutionResult
}

/**
 * Resolves absolute/relative Location or HLS references against the current
 * validated URL, then runs the complete URL policy. No link text is echoed
 * in failure values.
 */
class RedirectLocationResolver(
    private val validator: PublicLinkValidator = PublicLinkValidator()
) {
    fun resolve(current: ValidatedLink, reference: String): LocationResolutionResult {
        if (reference.isEmpty()) {
            return LocationResolutionResult.Rejected(null, false, true)
        }
        val absolute = when {
            reference.startsWith("https://") -> reference
            reference.startsWith("http://") -> {
                return LocationResolutionResult.Rejected(UrlValidationFailure.SCHEME_NOT_HTTPS, false)
            }
            SCHEME_PREFIX.containsMatchIn(reference) -> {
                return LocationResolutionResult.Rejected(UrlValidationFailure.SCHEME_NOT_HTTPS, false)
            }
            reference.startsWith("//") -> "https:$reference"
            reference.startsWith("/") -> current.origin + reference
            reference.startsWith("?") -> current.origin + current.pathWithoutQuery() + reference
            reference.startsWith("#") -> current.canonicalUrl()
            else -> resolveRelativePath(current, reference)
        }
        return when (val validated = validator.validate(absolute)) {
            is UrlValidationResult.Valid -> LocationResolutionResult.Resolved(validated.link)
            is UrlValidationResult.Invalid -> LocationResolutionResult.Rejected(
                failure = validated.failure,
                forbiddenTarget = validated.failure == UrlValidationFailure.FORBIDDEN_HOST ||
                    validated.failure == UrlValidationFailure.FORBIDDEN_ADDRESS ||
                    validated.failure == UrlValidationFailure.OBFUSCATED_HOST
            )
        }
    }

    private fun resolveRelativePath(current: ValidatedLink, reference: String): String {
        val currentPath = current.pathWithoutQuery()
        val directory = currentPath.substring(0, currentPath.lastIndexOf('/') + 1)
        val combined = directory + reference
        val hashIndex = combined.indexOf('#')
        val queryIndex = combined.indexOf('?')
        val end = listOf(hashIndex, queryIndex).filter { it >= 0 }.minOrNull() ?: combined.length
        val pathPart = combined.substring(0, end)
        val suffix = combined.substring(end)
        val normalized = normalizePath(pathPart)
        return current.origin + normalized + suffix
    }

    private fun normalizePath(path: String): String {
        val trailingSlash = path.endsWith("/") || path.endsWith("/.") || path.endsWith("/..")
        val segments = ArrayList<String>()
        for (segment in path.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (segments.isNotEmpty()) segments.removeAt(segments.lastIndex)
                else -> segments += segment
            }
        }
        var result = "/" + segments.joinToString("/")
        if (trailingSlash && result != "/") result += "/"
        return result
    }

    private fun ValidatedLink.pathWithoutQuery(): String = pathAndQuery.substringBefore('?')

    internal companion object {
        private val SCHEME_PREFIX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    }
}

enum class HlsResourceKind { PLAYLIST, SEGMENT, KEY, SUBTITLE }

class ApprovedHlsResource internal constructor(
    val kind: HlsResourceKind,
    val hop: ApprovedRedirectHop,
    val sourceLink: ValidatedLink,
    val sameOriginAsSource: Boolean
) {
    val link: ValidatedLink get() = hop.link
    val target: ApprovedHttpsTarget get() = hop.target
    val originalTlsName: String get() = hop.originalTlsName

    fun createRequest(
        method: PinHttpMethod = PinHttpMethod.GET,
        desiredHeaders: Map<String, String> = emptyMap(),
        maxResponseBytes: Int,
        timeoutMs: Long
    ): RequestCreationResult = ApprovedHttpsRequest.create(
        link = link,
        target = target,
        method = method,
        desiredHeaders = desiredHeaders,
        maxResponseBytes = maxResponseBytes,
        timeoutMs = timeoutMs,
        previousLink = sourceLink
    )

    override fun toString(): String =
        "ApprovedHlsResource(kind=$kind, sameOrigin=$sameOriginAsSource, redacted)"
}

sealed interface HlsResourceResult {
    data class Approved(val resource: ApprovedHlsResource) : HlsResourceResult
    data class Rejected(val rejection: LinkRejection) : HlsResourceResult
}

/**
 * Applies exactly the same public URL, all-answer DNS and cross-origin header
 * policy to HLS playlists, segments, keys and subtitles. The caller's player
 * must route every network fetch through this result or stop playback.
 */
class HlsResourcePolicy(
    private val resolver: HostResolver,
    private val config: LinkPolicyConfig = LinkPolicyConfig()
) {
    private val validator = PublicLinkValidator(config)
    private val locationResolver = RedirectLocationResolver(validator)
    private val dns = DnsLinkResolver(config)

    fun validate(
        kind: HlsResourceKind,
        reference: String,
        source: ApprovedRedirectHop,
        resolverOverride: HostResolver = resolver
    ): HlsResourceResult {
        val nextLink = when (val resolved = locationResolver.resolve(source.link, reference)) {
            is LocationResolutionResult.Resolved -> resolved.link
            is LocationResolutionResult.Rejected -> return HlsResourceResult.Rejected(
                rejection(
                    if (resolved.forbiddenTarget) LinkRejectionReason.FORBIDDEN_TARGET
                    else LinkRejectionReason.REDIRECT_INVALID,
                    if (resolved.forbiddenTarget) LinkFailureCode.FORBIDDEN_TARGET
                    else LinkFailureCode.INVALID_URL,
                    if (resolved.forbiddenTarget) CommandRejectionCode.LINK_FORBIDDEN_TARGET
                    else CommandRejectionCode.LINK_INVALID
                )
            )
        }
        val target = when (val result = dns.resolve(nextLink, resolverOverride)) {
            is DnsResolutionResult.Success -> result.target
            is DnsResolutionResult.Failure -> return HlsResourceResult.Rejected(
                rejection(result.reason, result.failureCode, result.commandRejectionCode)
            )
        }
        val hop = ApprovedRedirectHop(
            index = source.index + 1,
            link = nextLink,
            target = target
        )
        return HlsResourceResult.Approved(
            ApprovedHlsResource(
                kind = kind,
                hop = hop,
                sourceLink = source.link,
                sameOriginAsSource = source.link.isSameOrigin(nextLink)
            )
        )
    }
}
