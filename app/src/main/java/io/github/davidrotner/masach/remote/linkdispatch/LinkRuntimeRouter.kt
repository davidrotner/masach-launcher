package io.github.davidrotner.masach.remote.linkdispatch

import io.github.davidrotner.masach.remote.commands.CommandRejectionCode as TvRejection
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.ForegroundState as TvForeground
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkApprovalMode as TvApprovalMode
import io.github.davidrotner.masach.remote.commands.LinkMode as TvLinkMode
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind as TvApprovalKind
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus as TvRemoteStatus
import io.github.davidrotner.masach.remote.links.ApprovedBrowserConfig
import io.github.davidrotner.masach.remote.links.HandoffLaunchResult
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.InstalledApps
import io.github.davidrotner.masach.remote.links.LinkCapabilities
import io.github.davidrotner.masach.remote.links.LinkConsentPolicy
import io.github.davidrotner.masach.remote.links.LinkConsentResult
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkFingerprint
import io.github.davidrotner.masach.remote.links.LinkOpenCommand
import io.github.davidrotner.masach.remote.links.LinkOpenInput
import io.github.davidrotner.masach.remote.links.LinkOpenMode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRejection
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.LinkRole
import io.github.davidrotner.masach.remote.links.LinkRouteOutcome
import io.github.davidrotner.masach.remote.links.LinkRoutingPolicy
import io.github.davidrotner.masach.remote.links.LocalApprovalKind as LinkApprovalKind
import io.github.davidrotner.masach.remote.links.PhysicalApprovalSource
import io.github.davidrotner.masach.remote.links.PhysicalApprovalState
import io.github.davidrotner.masach.remote.links.PublicLinkValidator
import io.github.davidrotner.masach.remote.links.ReceiverLinkState
import io.github.davidrotner.masach.remote.links.RedirectStartResult
import io.github.davidrotner.masach.remote.links.ServiceAppMatchResult
import io.github.davidrotner.masach.remote.links.ServiceAppRegistry
import io.github.davidrotner.masach.remote.links.UrlValidationFailure
import io.github.davidrotner.masach.remote.links.UrlValidationResult
import io.github.davidrotner.masach.remote.links.rejection
import io.github.davidrotner.masach.remote.media.GuardedPreflightClient
import io.github.davidrotner.masach.remote.media.GuardedPreflightResult
import io.github.davidrotner.masach.remote.media.OkHttpGuardedLinkTransport
import java.time.Instant

/**
 * Pure receiver routing orchestration for one authenticated openLink request.
 * It validates/consents before network preflight, skips duplicate preflight
 * for allowlisted service URLs and browser-only requests, and delegates final
 * routing to the shared LinkRoutingPolicy (SSRF/DNS pinning/media evidence).
 */
class LinkRuntimeRouter(
    private val resolver: HostResolver,
    private val installedApps: InstalledApps,
    private val browserConfigProvider: () -> ApprovedBrowserConfig = { ApprovedBrowserConfig(null) },
    private val config: LinkPolicyConfig = LinkPolicyConfig(),
    private val capabilities: LinkCapabilities = LinkCapabilities(
        serviceAppRouting = true,
        builtInPlayer = true,
        externalBrowser = true,
        headPreflight = true,
        rangePreflight = true,
    ),
    private val preflight: GuardedPreflightClient = GuardedPreflightClient(
        resolver,
        OkHttpGuardedLinkTransport(),
        config,
    ),
) {
    private val validator = PublicLinkValidator(config)
    private val consentPolicy = LinkConsentPolicy(config)

    fun route(request: LinkOpenRequest, nowMs: Long): LinkRouteOutcome {
        val link = when (val validated = validator.validate(request.link.forDispatch())) {
            is UrlValidationResult.Valid -> validated.link
            is UrlValidationResult.Invalid -> return LinkRouteOutcome.Rejected(urlRejection(validated.failure))
        }
        val role = request.role.toLinkRole()
        val openMode = request.mode.toLinkOpenMode()
        val approvalMode = request.approvalMode?.toLinkApprovalMode()
            ?: return LinkRouteOutcome.Rejected(
                rejection(LinkRejectionReason.APPROVAL_MODE_MISMATCH, null, io.github.davidrotner.masach.remote.links.CommandRejectionCode.INVALID_PARAMS)
            )
        val command = LinkOpenCommand(
            requestId = request.requestId,
            role = role,
            openMode = openMode,
            approvalMode = approvalMode,
            issuedAtMs = request.issuedAt.toEpochMilli(),
            expiresAtMs = request.expiresAt.toEpochMilli(),
        )
        val state = request.hostState.toReceiverLinkState()
        val fingerprint = LinkFingerprint.ofCanonicalUrl(link.canonicalUrl())
        val approval = when {
            role == LinkRole.GUEST_SHARE && request.guestPhysicalApprovedAt != null ->
                PhysicalApprovalState.Approved(
                    kind = LinkApprovalKind.GUEST_LINK,
                    source = PhysicalApprovalSource.PHYSICAL_REMOTE,
                    requestId = request.requestId,
                    fingerprint = fingerprint,
                    approvedAtMs = request.guestPhysicalApprovedAt.toEpochMilli(),
                    consumed = false,
                )
            else -> PhysicalApprovalState.NotRequested
        }
        val handlingStartedAtMs = request.handlingStartedAt.toEpochMilli()
        when (
            val consent = consentPolicy.evaluate(
                command = command,
                state = state,
                approval = approval,
                fingerprint = fingerprint,
                nowMs = nowMs,
                handlingStartedAtMs = handlingStartedAtMs,
            )
        ) {
            is LinkConsentResult.Rejected -> return LinkRouteOutcome.Rejected(consent.rejection)
            is LinkConsentResult.RequiresGuestApproval -> return LinkRouteOutcome.Rejected(
                rejection(
                    LinkRejectionReason.GUEST_APPROVAL_REJECTED,
                    LinkFailureCode.APPROVAL_REJECTED,
                    io.github.davidrotner.masach.remote.links.CommandRejectionCode.APPROVAL_REJECTED,
                )
            )
            is LinkConsentResult.Granted -> Unit
        }

        val needsPreflight = when (openMode) {
            LinkOpenMode.BROWSER -> false
            LinkOpenMode.PLAYER -> true
            LinkOpenMode.AUTO ->
                ServiceAppRegistry.match(link) !is ServiceAppMatchResult.Matched
        }
        var trace: io.github.davidrotner.masach.remote.links.PreflightTrace? = null
        if (needsPreflight) {
            when (val probed = preflight.probe(link)) {
                is GuardedPreflightResult.Rejected -> return LinkRouteOutcome.Rejected(probed.rejection)
                is GuardedPreflightResult.Observed -> trace = probed.routingTrace
                is GuardedPreflightResult.TimedOut -> trace = probed.routingTrace
            }
        }
        val policy = LinkRoutingPolicy(
            resolver = resolver,
            installedApps = installedApps,
            browserConfig = browserConfigProvider(),
            capabilities = capabilities,
            config = config,
        )
        val input = LinkOpenInput(
            rawUrl = request.link.forDispatch(),
            command = command,
            state = state,
            approval = approval,
            nowMs = nowMs,
            handlingStartedAtMs = handlingStartedAtMs,
            preflight = trace,
            externalSignedHandoffApproved = role == LinkRole.GUEST_SHARE &&
                request.guestPhysicalApprovedAt != null,
        )
        return policy.route(input)
    }

    private fun urlRejection(failure: UrlValidationFailure): LinkRejection {
        val forbidden = failure == UrlValidationFailure.FORBIDDEN_HOST ||
            failure == UrlValidationFailure.FORBIDDEN_ADDRESS ||
            failure == UrlValidationFailure.OBFUSCATED_HOST
        return if (forbidden) {
            rejection(
                LinkRejectionReason.FORBIDDEN_TARGET,
                LinkFailureCode.FORBIDDEN_TARGET,
                io.github.davidrotner.masach.remote.links.CommandRejectionCode.LINK_FORBIDDEN_TARGET,
            )
        } else {
            rejection(
                LinkRejectionReason.INVALID_URL,
                LinkFailureCode.INVALID_URL,
                io.github.davidrotner.masach.remote.links.CommandRejectionCode.LINK_INVALID,
            )
        }
    }
}

private fun CommandRole.toLinkRole(): LinkRole = when (this) {
    CommandRole.ROOM_OWNER -> LinkRole.ROOM_OWNER
    CommandRole.FAMILY_REMOTE -> LinkRole.FAMILY_REMOTE
    CommandRole.GUEST_SHARE -> LinkRole.GUEST_SHARE
}

private fun TvLinkMode.toLinkOpenMode(): LinkOpenMode = when (this) {
    TvLinkMode.AUTO -> LinkOpenMode.AUTO
    TvLinkMode.PLAYER -> LinkOpenMode.PLAYER
    TvLinkMode.BROWSER -> LinkOpenMode.BROWSER
}

private fun TvApprovalMode.toLinkApprovalMode(): io.github.davidrotner.masach.remote.links.LinkApprovalMode = when (this) {
    TvApprovalMode.NONE -> io.github.davidrotner.masach.remote.links.LinkApprovalMode.NONE
    TvApprovalMode.TV_PHYSICAL_PER_ITEM ->
        io.github.davidrotner.masach.remote.links.LinkApprovalMode.TV_PHYSICAL_PER_ITEM
}

private fun HostState.toReceiverLinkState(): ReceiverLinkState = ReceiverLinkState(
    foreground = when (foreground) {
        TvForeground.HOME -> io.github.davidrotner.masach.remote.links.ForegroundState.HOME
        TvForeground.EXTERNAL_APP -> io.github.davidrotner.masach.remote.links.ForegroundState.EXTERNAL_APP
        TvForeground.BUILTIN_PLAYER -> io.github.davidrotner.masach.remote.links.ForegroundState.BUILTIN_PLAYER
        TvForeground.APPROVAL_MODAL -> io.github.davidrotner.masach.remote.links.ForegroundState.APPROVAL_MODAL
        TvForeground.SCREEN_OFF -> io.github.davidrotner.masach.remote.links.ForegroundState.SCREEN_OFF
        TvForeground.UNKNOWN -> io.github.davidrotner.masach.remote.links.ForegroundState.UNKNOWN
    },
    remoteStatus = when (remote) {
        TvRemoteStatus.ACTIVE -> io.github.davidrotner.masach.remote.links.RemoteControlStatus.ACTIVE
        TvRemoteStatus.PAUSED -> io.github.davidrotner.masach.remote.links.RemoteControlStatus.PAUSED
        TvRemoteStatus.APPROVAL_MODAL ->
            io.github.davidrotner.masach.remote.links.RemoteControlStatus.APPROVAL_MODAL
        TvRemoteStatus.ENDED -> io.github.davidrotner.masach.remote.links.RemoteControlStatus.ENDED
    },
    acceptingCommands = remote == TvRemoteStatus.ACTIVE,
    localApprovalActive = localApproval.active,
    localApprovalKind = localApproval.kind?.let { kind ->
        when (kind) {
            TvApprovalKind.PAIRING -> LinkApprovalKind.PAIRING
            TvApprovalKind.GUEST_LINK -> LinkApprovalKind.GUEST_LINK
            TvApprovalKind.UPDATE_INSTALL -> LinkApprovalKind.UPDATE_INSTALL
            TvApprovalKind.SCREENSHOT -> LinkApprovalKind.SCREENSHOT
            TvApprovalKind.RESTORE -> LinkApprovalKind.RESTORE
            TvApprovalKind.TRANSFER_GUEST -> LinkApprovalKind.TRANSFER_GUEST
            TvApprovalKind.TRANSFER_VIDEO_GUEST -> LinkApprovalKind.TRANSFER_VIDEO_GUEST
        }
    },
)

fun interface LinkServiceLauncherPort {
    fun launch(destination: io.github.davidrotner.masach.remote.links.ApprovedServiceDestination): HandoffLaunchResult
}

fun interface LinkBrowserLauncherPort {
    fun launch(destination: io.github.davidrotner.masach.remote.links.ApprovedBrowserDestination): HandoffLaunchResult
}
