package io.github.davidrotner.masach.remote.linkdispatch

import io.github.davidrotner.masach.remote.commands.CommandRejectionCode as TvCommandRejectionCode
import io.github.davidrotner.masach.remote.links.CommandRejectionCode as LinkCommandRejectionCode
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkRejection
import io.github.davidrotner.masach.remote.links.LinkRejectionReason

/** Maps a receiver-side link rejection to the closed TV command rejection code. */
fun LinkRejection.toCommandRejectionCode(): TvCommandRejectionCode {
    commandRejectionCode?.let { code ->
        TvCommandRejectionCode.values().firstOrNull { it.wire == code.wire }?.let { return it }
    }
    failureCode?.let { return it.toCommandRejectionCode() }
    return when (reason) {
        LinkRejectionReason.NOT_FOREGROUND -> TvCommandRejectionCode.NOT_FOREGROUND
        LinkRejectionReason.APPROVAL_MODAL_ACTIVE -> TvCommandRejectionCode.APPROVAL_MODAL_ACTIVE
        LinkRejectionReason.COMMAND_EXPIRED -> TvCommandRejectionCode.EXPIRED
        LinkRejectionReason.ROLE_NOT_ALLOWED -> TvCommandRejectionCode.ACTION_NOT_SUPPORTED
        LinkRejectionReason.GUEST_APPROVAL_REJECTED,
        LinkRejectionReason.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
        LinkRejectionReason.GUEST_APPROVAL_BINDING_MISMATCH,
        -> TvCommandRejectionCode.APPROVAL_REJECTED
        LinkRejectionReason.GUEST_APPROVAL_EXPIRED,
        LinkRejectionReason.GUEST_APPROVAL_CONSUMED,
        -> TvCommandRejectionCode.APPROVAL_EXPIRED
        LinkRejectionReason.FORBIDDEN_TARGET,
        LinkRejectionReason.REDIRECT_FORBIDDEN_TARGET,
        LinkRejectionReason.RESOLVER_FORBIDDEN_ADDRESS,
        -> TvCommandRejectionCode.LINK_FORBIDDEN_TARGET
        LinkRejectionReason.NO_BROWSER_AVAILABLE -> TvCommandRejectionCode.PACKAGE_NOT_AVAILABLE
        LinkRejectionReason.PLAYER_UNSUPPORTED -> TvCommandRejectionCode.ACTION_NOT_SUPPORTED
        else -> TvCommandRejectionCode.LINK_INVALID
    }
}

fun LinkFailureCode.toCommandRejectionCode(): TvCommandRejectionCode = when (this) {
    LinkFailureCode.INVALID_URL,
    LinkFailureCode.NO_MEDIA_EVIDENCE,
    LinkFailureCode.PREFLIGHT_TIMEOUT,
    LinkFailureCode.NETWORK_UNAVAILABLE,
    -> TvCommandRejectionCode.LINK_INVALID
    LinkFailureCode.FORBIDDEN_TARGET -> TvCommandRejectionCode.LINK_FORBIDDEN_TARGET
    LinkFailureCode.NO_BROWSER_AVAILABLE -> TvCommandRejectionCode.PACKAGE_NOT_AVAILABLE
    LinkFailureCode.PLAYER_UNSUPPORTED_FORMAT -> TvCommandRejectionCode.ACTION_NOT_SUPPORTED
    LinkFailureCode.SIGNED_TOKEN_EXTERNAL_HANDOFF_REQUIRES_APPROVAL,
    LinkFailureCode.APPROVAL_REJECTED,
    -> TvCommandRejectionCode.APPROVAL_REJECTED
    LinkFailureCode.APPROVAL_MODAL_ACTIVE -> TvCommandRejectionCode.APPROVAL_MODAL_ACTIVE
    LinkFailureCode.APPROVAL_EXPIRED -> TvCommandRejectionCode.APPROVAL_EXPIRED
    LinkFailureCode.NOT_FOREGROUND -> TvCommandRejectionCode.NOT_FOREGROUND
    LinkFailureCode.HANDOFF_NOT_CONTROLLABLE -> TvCommandRejectionCode.HANDOFF_NOT_CONTROLLABLE
    LinkFailureCode.DEVICE_BUSY -> TvCommandRejectionCode.DEVICE_BUSY
}
