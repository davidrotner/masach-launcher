package io.github.davidrotner.masach.remote.links

/**
 * Pure receiver input for one openLink command. [rawUrl] stays in memory and
 * this type redacts it from toString; callers must not persist or log it.
 */
class LinkOpenInput(
    val rawUrl: String,
    val command: LinkOpenCommand,
    val state: ReceiverLinkState,
    val approval: PhysicalApprovalState,
    val nowMs: Long,
    val handlingStartedAtMs: Long = nowMs,
    val preflight: PreflightTrace? = null,
    val externalSignedHandoffApproved: Boolean = false
) {
    override fun toString(): String =
        "LinkOpenInput(requestId=${command.requestId}, mode=${command.openMode}, handlingStartedAtMs=$handlingStartedAtMs, url=redacted)"
}

sealed interface LinkRouteOutcome {
    data class Routed(val destination: ApprovedLinkDestination) : LinkRouteOutcome
    data class RequiresGuestApproval(val challenge: GuestLinkApprovalChallenge) : LinkRouteOutcome
    data class Rejected(val rejection: LinkRejection) : LinkRouteOutcome
}

/**
 * Pure receiver routing policy for direct links:
 * 1. strict public HTTPS URL validation;
 * 2. role/approval/foreground/freshness consent gate;
 * 3. all-answer DNS validation and pinning (original host kept as TLS name);
 * 4. allowlisted installed service app -> built-in player with validated
 *    MP4/HLS evidence -> preselected approved browser, fail closed otherwise.
 *
 * No production network, package launch, Intent or playback is performed here.
 */
class LinkRoutingPolicy(
    private val resolver: HostResolver,
    private val installedApps: InstalledApps,
    private val browserConfig: ApprovedBrowserConfig = ApprovedBrowserConfig(null),
    private val capabilities: LinkCapabilities = LinkCapabilities(),
    private val config: LinkPolicyConfig = LinkPolicyConfig(),
    private val serviceSpecs: List<ServiceAppSpec> = ServiceAppRegistry.defaultSpecs
) {
    private val validator = PublicLinkValidator(config)
    private val dnsResolver = DnsLinkResolver(config)
    private val consentPolicy = LinkConsentPolicy(config)
    private val mediaClassifier = MediaEvidenceClassifier(config)

    fun route(input: LinkOpenInput): LinkRouteOutcome {
        val link = when (val validated = validator.validate(input.rawUrl)) {
            is UrlValidationResult.Valid -> validated.link
            is UrlValidationResult.Invalid -> return LinkRouteOutcome.Rejected(urlRejection(validated.failure))
        }

        val fingerprint = link.fingerprint()
        when (val consent = consentPolicy.evaluate(
            command = input.command,
            state = input.state,
            approval = input.approval,
            fingerprint = fingerprint,
            nowMs = input.nowMs,
            handlingStartedAtMs = input.handlingStartedAtMs
        )) {
            is LinkConsentResult.Rejected -> return LinkRouteOutcome.Rejected(consent.rejection)
            is LinkConsentResult.RequiresGuestApproval -> return LinkRouteOutcome.RequiresGuestApproval(consent.challenge)
            is LinkConsentResult.Granted -> Unit
        }

        // No DNS or routing side effect happens before URL validation and consent.
        val target = when (val resolved = dnsResolver.resolve(link, resolver)) {
            is DnsResolutionResult.Success -> resolved.target
            is DnsResolutionResult.Failure -> return LinkRouteOutcome.Rejected(
                rejection(resolved.reason, resolved.failureCode, resolved.commandRejectionCode)
            )
        }
        val initialHop = ApprovedRedirectHop(0, link, target)

        return when (input.command.openMode) {
            LinkOpenMode.BROWSER -> routeBrowser(link, input)
            LinkOpenMode.PLAYER -> routePlayer(initialHop, input)
            LinkOpenMode.AUTO -> routeAuto(initialHop, input)
        }
    }

    private fun routeAuto(hop: ApprovedRedirectHop, input: LinkOpenInput): LinkRouteOutcome {
        val link = hop.link
        when (val service = ServiceAppRegistry.match(link, serviceSpecs)) {
            is ServiceAppMatchResult.Matched -> {
                val installedPackage = if (capabilities.serviceAppRouting) {
                    service.spec.allowedPackageNames().firstOrNull { isInstalledSafely(it) }
                } else {
                    null
                }
                if (installedPackage != null) {
                    // A signed service URL is still an external app handoff. The
                    // launcher only receives typed ID/start (never the token),
                    // but approval is still required before any external handoff.
                    if (SignedLinkDetector.looksSigned(link) && !input.externalSignedHandoffApproved) {
                        return LinkRouteOutcome.Rejected(signedHandoffRejection())
                    }
                    return LinkRouteOutcome.Routed(
                        ApprovedServiceDestination(service.spec, service.content, installedPackage)
                    )
                }
                // Installed allowlisted app unavailable -> approved browser fallback.
                return routeBrowser(link, input)
            }
            ServiceAppMatchResult.NotMatched -> Unit
        }

        val evidenceResult = mediaClassifier.classify(input.preflight)
        if (evidenceResult is MediaEvidenceResult.Evidence) {
            if (capabilities.builtInPlayer) {
                return routeToPlayer(hop, evidenceResult.evidence)
            }
            // Unsupported/unenforced player path: fail closed, do not silently
            // hand a media token to another app.
            return LinkRouteOutcome.Rejected(playerUnsupportedRejection())
        }
        // No validated media evidence (including timeout): fall back only to
        // an approved browser, never to a player or arbitrary app.
        return routeBrowser(link, input)
    }

    private fun routePlayer(hop: ApprovedRedirectHop, input: LinkOpenInput): LinkRouteOutcome {
        return when (val evidence = mediaClassifier.classify(input.preflight)) {
            is MediaEvidenceResult.Evidence -> {
                if (!capabilities.builtInPlayer) {
                    return LinkRouteOutcome.Rejected(playerUnsupportedRejection())
                }
                routeToPlayer(hop, evidence.evidence)
            }
            is MediaEvidenceResult.NoEvidence -> {
                if (evidence.reason == NoMediaEvidenceReason.TIMEOUT_EXCEEDED) {
                    LinkRouteOutcome.Rejected(
                        rejection(
                            LinkRejectionReason.PREFLIGHT_TIMEOUT,
                            LinkFailureCode.PREFLIGHT_TIMEOUT,
                            null
                        )
                    )
                } else {
                    LinkRouteOutcome.Rejected(
                        rejection(
                            LinkRejectionReason.NO_MEDIA_EVIDENCE,
                            LinkFailureCode.NO_MEDIA_EVIDENCE,
                            CommandRejectionCode.LINK_INVALID
                        )
                    )
                }
            }
        }
    }

    private fun routeToPlayer(
        hop: ApprovedRedirectHop,
        evidence: ValidatedMediaEvidence
    ): LinkRouteOutcome {
        val plan = PinnedTransportPlan(hop, config)
        return LinkRouteOutcome.Routed(
            ApprovedPlayerDestination(
                plan = plan,
                evidence = evidence,
                playWhenReady = true,
                rangeStreaming = true
            )
        )
    }

    private fun routeBrowser(link: ValidatedLink, input: LinkOpenInput): LinkRouteOutcome {
        val packageName = approvedBrowserPackage()
            ?: return LinkRouteOutcome.Rejected(noBrowserRejection())
        if (SignedLinkDetector.looksSigned(link) && !input.externalSignedHandoffApproved) {
            return LinkRouteOutcome.Rejected(signedHandoffRejection())
        }
        return LinkRouteOutcome.Routed(ApprovedBrowserDestination(packageName, link))
    }

    private fun approvedBrowserPackage(): String? {
        if (!capabilities.externalBrowser) return null
        val packageName = browserConfig.packageName ?: return null
        if (!PACKAGE_NAME.matches(packageName)) return null
        if (!isInstalledSafely(packageName)) return null
        return packageName
    }

    private fun isInstalledSafely(packageName: String): Boolean = try {
        installedApps.isInstalled(packageName)
    } catch (_: Exception) {
        false
    }

    private fun noBrowserRejection(): LinkRejection = rejection(
        LinkRejectionReason.NO_BROWSER_AVAILABLE,
        LinkFailureCode.NO_BROWSER_AVAILABLE,
        if (!capabilities.externalBrowser) {
            CommandRejectionCode.ACTION_NOT_SUPPORTED
        } else {
            CommandRejectionCode.PACKAGE_NOT_AVAILABLE
        }
    )

    private fun signedHandoffRejection(): LinkRejection = rejection(
        LinkRejectionReason.SIGNED_HANDOFF_REQUIRES_APPROVAL,
        LinkFailureCode.SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL,
        CommandRejectionCode.APPROVAL_REJECTED
    )

    private fun playerUnsupportedRejection(): LinkRejection = rejection(
        LinkRejectionReason.PLAYER_UNSUPPORTED,
        LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT,
        CommandRejectionCode.ACTION_NOT_SUPPORTED
    )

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

    private companion object {
        private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$")
    }
}
