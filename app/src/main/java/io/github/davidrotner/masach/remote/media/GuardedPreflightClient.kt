package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedRedirectHop
import io.github.davidrotner.masach.remote.links.CommandRejectionCode
import io.github.davidrotner.masach.remote.links.GuardedLinkTransport
import io.github.davidrotner.masach.remote.links.GuardedTransportResult
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRejection
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.MediaEvidenceClassifier
import io.github.davidrotner.masach.remote.links.MediaEvidenceResult
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.PreflightTrace
import io.github.davidrotner.masach.remote.links.PublicLinkValidator
import io.github.davidrotner.masach.remote.links.RedirectFollowResult
import io.github.davidrotner.masach.remote.links.RedirectGuard
import io.github.davidrotner.masach.remote.links.RedirectStartResult
import io.github.davidrotner.masach.remote.links.RequestCreationResult
import io.github.davidrotner.masach.remote.links.TransportFailure
import io.github.davidrotner.masach.remote.links.UrlValidationFailure
import io.github.davidrotner.masach.remote.links.UrlValidationResult
import io.github.davidrotner.masach.remote.links.ValidatedLink
import io.github.davidrotner.masach.remote.links.rejection

/**
 * Result of one bounded preflight classification. [routingTrace] can be passed
 * directly into LinkOpenInput.preflight. A timed-out run carries a synthetic
 * over-budget trace so the existing classifier reports TIMEOUT_EXCEEDED and the
 * player route can fail with preflight_timeout instead of falling back.
 */
sealed interface GuardedPreflightResult {
    val routingTrace: PreflightTrace?

    data class Observed(
        override val routingTrace: PreflightTrace,
        val classification: MediaEvidenceResult
    ) : GuardedPreflightResult

    data class TimedOut(
        override val routingTrace: PreflightTrace
    ) : GuardedPreflightResult

    data class Rejected(
        val rejection: LinkRejection,
        override val routingTrace: PreflightTrace? = null
    ) : GuardedPreflightResult
}

/**
 * Bounded receiver preflight: HEAD first, then at most one Range GET capped to
 * config.preflightMaxGetBytes (64 KiB) and config.classifyTimeoutTotalMs (2 s).
 * Redirects are never followed by the HTTP client; each Location is
 * re-validated and re-resolved through RedirectGuard (at most 3 hops), and
 * every hop pins its own validated DNS answer set while retaining the original
 * hostname for TLS. No URL or token is placed in results or exceptions.
 */
class GuardedPreflightClient(
    private val resolver: io.github.davidrotner.masach.remote.links.HostResolver,
    private val transport: GuardedLinkTransport,
    private val config: LinkPolicyConfig = LinkPolicyConfig(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private val validator = PublicLinkValidator(config)
    private val redirectGuard = RedirectGuard(resolver, config)
    private val classifier = MediaEvidenceClassifier(config)

    fun probe(rawUrl: String): GuardedPreflightResult {
        val link = when (val validated = validator.validate(rawUrl)) {
            is UrlValidationResult.Valid -> validated.link
            is UrlValidationResult.Invalid -> return GuardedPreflightResult.Rejected(
                urlRejection(validated.failure)
            )
        }
        return probe(link)
    }

    fun probe(link: ValidatedLink): GuardedPreflightResult {
        val budget = config.classifyTimeoutTotalMs.coerceAtLeast(0L)
        // Include initial resolution/redirect work in the bounded classification window.
        val startedAtMs = clockMs()
        val started = when (val result = redirectGuard.start(link)) {
            is RedirectStartResult.Started -> result.chain
            is RedirectStartResult.Rejected -> return GuardedPreflightResult.Rejected(result.rejection)
        }
        var chain = started
        val observations = ArrayList<io.github.davidrotner.masach.remote.links.HttpProbeObservation>(2)
        var spentMs = 0L

        fun remainingMs(): Long {
            val wallMs = (clockMs() - startedAtMs).coerceAtLeast(0L)
            return budget - maxOf(spentMs, wallMs)
        }

        // Phase 1: bounded HEAD, following redirects manually through the guard.
        while (true) {
            val remaining = remainingMs()
            if (remaining <= 0L) return timedOut(budget)
            val hop = chain.current
            val request = when (val created = createRequest(hop, chain, PinHttpMethod.HEAD, emptyMap(), 0, remaining)) {
                is RequestCreationResult.Approved -> created.request
                is RequestCreationResult.Rejected -> return GuardedPreflightResult.Rejected(
                    rejection(created.reason, created.failureCode, created.commandRejectionCode)
                )
            }
            val requestStarted = clockMs()
            val result = transport.execute(request)
            val wallDelta = (clockMs() - requestStarted).coerceAtLeast(0L)
            when (result) {
                is GuardedTransportResult.Failure -> {
                    if (result.failure == TransportFailure.TIMEOUT) return timedOut(budget)
                    return GuardedPreflightResult.Rejected(rejectionForTransport(result.failure))
                }
                is GuardedTransportResult.Response -> {
                    val response = result.value
                    val elapsed = maxOf(wallDelta, response.elapsedMs.coerceAtLeast(0L))
                    spentMs += elapsed
                    if (spentMs > budget) return timedOut(budget)
                    if (response.statusCode in 300..399) {
                        when (val followed = redirectGuard.follow(chain, response.locationHeader, resolver)) {
                            is RedirectFollowResult.Followed -> {
                                chain = followed.chain
                                continue
                            }
                            is RedirectFollowResult.Rejected -> return GuardedPreflightResult.Rejected(followed.rejection)
                        }
                    }
                    observations += io.github.davidrotner.masach.remote.links.HttpProbeObservation(
                        method = PinHttpMethod.HEAD,
                        statusCode = response.statusCode,
                        contentType = response.contentType,
                        contentRange = response.contentRange,
                        contentLength = response.contentLength,
                        elapsedMs = elapsed,
                        bodyPrefix = ByteArray(0)
                    )
                    break
                }
            }
        }

        // Phase 2: one bounded GET with Range (0..max-1), handling redirects manually.
        while (true) {
            val remaining = remainingMs()
            if (remaining <= 0L) return timedOut(budget)
            val hop = chain.current
            val maxBytes = config.preflightMaxGetBytes.coerceAtLeast(0)
            val desiredHeaders = if (maxBytes > 0) {
                mapOf("Range" to "bytes=0-${maxBytes - 1}")
            } else {
                emptyMap()
            }
            val request = when (val created = createRequest(hop, chain, PinHttpMethod.GET, desiredHeaders, maxBytes, remaining)) {
                is RequestCreationResult.Approved -> created.request
                is RequestCreationResult.Rejected -> return GuardedPreflightResult.Rejected(
                    rejection(created.reason, created.failureCode, created.commandRejectionCode)
                )
            }
            val requestStarted = clockMs()
            val result = transport.execute(request)
            val wallDelta = (clockMs() - requestStarted).coerceAtLeast(0L)
            when (result) {
                is GuardedTransportResult.Failure -> {
                    if (result.failure == TransportFailure.TIMEOUT) return timedOut(budget)
                    return GuardedPreflightResult.Rejected(rejectionForTransport(result.failure))
                }
                is GuardedTransportResult.Response -> {
                    val response = result.value
                    val elapsed = maxOf(wallDelta, response.elapsedMs.coerceAtLeast(0L))
                    spentMs += elapsed
                    if (spentMs > budget) return timedOut(budget)
                    if (response.statusCode in 300..399) {
                        when (val followed = redirectGuard.follow(chain, response.locationHeader, resolver)) {
                            is RedirectFollowResult.Followed -> {
                                chain = followed.chain
                                continue
                            }
                            is RedirectFollowResult.Rejected -> return GuardedPreflightResult.Rejected(followed.rejection)
                        }
                    }
                    observations += io.github.davidrotner.masach.remote.links.HttpProbeObservation(
                        method = PinHttpMethod.GET,
                        statusCode = response.statusCode,
                        contentType = response.contentType,
                        contentRange = response.contentRange,
                        contentLength = response.contentLength,
                        elapsedMs = elapsed,
                        bodyPrefix = response.bodyBytes()
                    )
                    val trace = PreflightTrace(observations)
                    return GuardedPreflightResult.Observed(trace, classifier.classify(trace))
                }
            }
        }
    }

    private fun createRequest(
        hop: ApprovedRedirectHop,
        chain: io.github.davidrotner.masach.remote.links.RedirectChain,
        method: PinHttpMethod,
        headers: Map<String, String>,
        maxResponseBytes: Int,
        timeoutMs: Long
    ): RequestCreationResult {
        val previous = chain.hops.dropLast(1).lastOrNull()?.link
        return hop.createRequest(
            method = method,
            desiredHeaders = headers,
            maxResponseBytes = maxResponseBytes,
            timeoutMs = timeoutMs,
            previousLink = previous
        )
    }

    private fun timedOut(budget: Long): GuardedPreflightResult.TimedOut {
        val overBudget = if (budget == Long.MAX_VALUE) Long.MAX_VALUE else budget + 1L
        val observation = io.github.davidrotner.masach.remote.links.HttpProbeObservation(
            method = PinHttpMethod.GET,
            statusCode = 0,
            contentType = null,
            contentRange = null,
            contentLength = null,
            elapsedMs = overBudget,
            bodyPrefix = ByteArray(0)
        )
        return GuardedPreflightResult.TimedOut(PreflightTrace(listOf(observation)))
    }

    private fun urlRejection(failure: UrlValidationFailure): LinkRejection {
        val forbidden = failure == UrlValidationFailure.FORBIDDEN_HOST ||
            failure == UrlValidationFailure.FORBIDDEN_ADDRESS ||
            failure == UrlValidationFailure.OBFUSCATED_HOST
        return if (forbidden) {
            rejection(
                LinkRejectionReason.FORBIDDEN_TARGET,
                LinkFailureCode.FORBIDDEN_TARGET,
                CommandRejectionCode.LINK_FORBIDDEN_TARGET
            )
        } else {
            rejection(
                LinkRejectionReason.INVALID_URL,
                LinkFailureCode.INVALID_URL,
                CommandRejectionCode.LINK_INVALID
            )
        }
    }

    private fun rejectionForTransport(failure: TransportFailure): LinkRejection = when (failure) {
        TransportFailure.TIMEOUT -> rejection(
            LinkRejectionReason.PREFLIGHT_TIMEOUT,
            LinkFailureCode.PREFLIGHT_TIMEOUT,
            null
        )
        TransportFailure.TLS_VERIFICATION_FAILED, TransportFailure.PIN_MISMATCH -> rejection(
            LinkRejectionReason.FORBIDDEN_TARGET,
            LinkFailureCode.FORBIDDEN_TARGET,
            CommandRejectionCode.LINK_FORBIDDEN_TARGET
        )
        TransportFailure.RESPONSE_TOO_LARGE -> rejection(
            LinkRejectionReason.NO_MEDIA_EVIDENCE,
            LinkFailureCode.NO_MEDIA_EVIDENCE,
            CommandRejectionCode.LINK_INVALID
        )
        TransportFailure.NETWORK_UNAVAILABLE -> rejection(
            LinkRejectionReason.RESOLVER_FAILED,
            LinkFailureCode.NETWORK_UNAVAILABLE,
            null
        )
        TransportFailure.CANCELLED, TransportFailure.UNSUPPORTED -> rejection(
            LinkRejectionReason.UNSUPPORTED,
            LinkFailureCode.INVALID_URL,
            CommandRejectionCode.LINK_INVALID
        )
    }
}
