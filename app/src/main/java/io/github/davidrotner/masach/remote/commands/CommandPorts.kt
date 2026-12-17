package io.github.davidrotner.masach.remote.commands

import java.time.Instant

/**
 * Narrow integration ports for the later Home, player/browser, update and
 * local-approval UI layers. The gate never touches Android APIs directly.
 */
/**
 * Narrow draft-only nickname field port. It must update only the currently
 * focused non-secret Home field draft and never save, persist or touch any
 * other field, IME, system input or app.
 */
interface LocalFieldControlPort {
    fun applyText(fieldToken: LocalFieldToken, focusId: String, text: String): Boolean
}

data class CommandPorts(
    val home: HomeControlPort,
    val link: LinkControlPort,
    val player: PlayerControlPort,
    val update: UpdateCommandPort,
    val localApproval: LocalApprovalModalPort,
    val localField: LocalFieldControlPort? = null,
)

interface HomeControlPort {
    fun externalNavigation(action: CommandAction): Boolean = false
    fun navigate(direction: NavigationDirection)
    fun select()
    fun back()

    /** Returns true when the approved package was launched, false if unavailable. */
    fun openApp(packageId: String): Boolean
}

data class LinkOpenRequest(
    val requestId: String,
    val link: LinkUrl,
    val mode: LinkMode,
    val role: CommandRole = CommandRole.ROOM_OWNER,
    val grantId: String = "",
    val approvalMode: LinkApprovalMode? = null,
    val issuedAt: Instant = Instant.EPOCH,
    val expiresAt: Instant = Instant.EPOCH,
    val handlingStartedAt: Instant = issuedAt,
    val hostState: HostState = HostState(),
    val guestPhysicalApprovedAt: Instant? = null,
) {
    override fun toString(): String =
        "LinkOpenRequest(requestId=$requestId, link=$link, mode=${mode.wire}, role=${role.wire})"
}

sealed interface LinkOpenResult {
    data class Opened(
        val disposition: LinkDisposition,
        val handedOff: Boolean,
    ) : LinkOpenResult {
        init {
            val expectedHandoff = disposition != LinkDisposition.BUILT_IN_PLAYER_OPENING
            require(handedOff == expectedHandoff) { "handedOff must match disposition" }
        }
    }

    data class Rejected(val code: CommandRejectionCode) : LinkOpenResult
}

interface LinkControlPort {
    fun open(request: LinkOpenRequest): LinkOpenResult
}

sealed interface StopPlaybackResult {
    data object Stopped : StopPlaybackResult
    data object NotControllable : StopPlaybackResult
}

interface PlayerControlPort {
    fun stopPlayback(): StopPlaybackResult
}

sealed interface UpdatePortResult {
    data object Accepted : UpdatePortResult
    data class Rejected(val code: UpdateRejectionCode) : UpdatePortResult
}

/**
 * Deliberately has no install method: update installation approval is only
 * possible from a local TV physical remote modal, never a remote command.
 */
interface UpdateCommandPort {
    fun check(): UpdatePortResult
    fun setMode(mode: UpdateMode): UpdatePortResult
    fun requestDownload(): UpdatePortResult
}

data class GuestLinkApprovalPrompt(
    val requestId: String,
    val roomName: String,
    val requesterRole: CommandRole,
    val link: LinkUrl,
    val openMode: LinkMode,
) {
    override fun toString(): String =
        "GuestLinkApprovalPrompt(requestId=$requestId, roomName=$roomName, " +
            "requesterRole=${requesterRole.wire}, link=$link, openMode=${openMode.wire})"
}

interface LocalApprovalModalPort {
    /**
     * Opens the local guest-link approval window showing room/access type and
     * waits for physical remote OK/Back. Returns false if it cannot be shown.
     */
    fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean

    fun dismissApprovalModal(kind: LocalApprovalKind)
}
