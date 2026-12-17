package io.github.davidrotner.masach.ui.pairing

import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost

/**
 * Precise Home integration hooks for the standalone pairing screen.
 *
 * ## Mounting contract (subsequent HomeScreen integration)
 *
 * 1. Add an entry for pairing/management (Control Center or About) that mounts
 *    [PairingScreen] as the active overlay/screen and closes it through
 *    `onClose = { overlay = Overlay.Home }`. Do not change Home apps, order,
 *    selection, wallpaper, nickname or launcher HOME resolution from this flow.
 * 2. Gate HomeScreen's root `onPreviewKeyEvent` while the pairing screen is
 *    visible. `PairingScreen` installs its own RTL/D-pad handler and consumes
 *    every D-pad/OK/Back key without bubbling; ancestor preview handlers run
 *    first, so the ancestor must not also act on them.
 * 3. Implement [PairingHomeHooks] and pass it as `homeHooks`. Before the local
 *    approval modal accepts any physical key, [PairingHomeApprovalHost] calls
 *    `onPairingApprovalModalOpened` synchronously with [PAIRING_APPROVAL_REQUIRED_STATE].
 *    Home MUST synchronously pause remote control, clear the network command
 *    queue and expose `foreground = "approval_modal"`,
 *    `remote.status = "approval_modal"`, `acceptingCommands = false`,
 *    `localApproval.active = true`. Only the local physical remote dispatcher
 *    may forward D-pad events to [PairingScreen]/[PairingController]; no phone
 *    or server command may produce a [io.github.davidrotner.masach.remote.pairing.PhysicalRemoteEvent]
 *    or call approval commands.
 * 4. On [io.github.davidrotner.masach.remote.pairing.PairingApprovalHost.onApprovalModalClosed]
 *    with (`"pairing"`, `approved|rejected|expired|dismissed|failed`) Home may
 *    restore its previous remote state. `onPairingStatusChanged` is called
 *    only after local record load, console enrollment completion, or local
 *    unpair; use it to update status labels (for example About) while keeping
 *    Home intact.
 * 5. Use [createAndroidPairingGateways] (or inject synthetic gateways in
 *    tests). The production factory delegates to the real `remote.pairing`
 *    repository, TLS/mTLS transports, Keystore-backed keys and session state
 *    machine.
 */
internal data class PairingRemoteApprovalState(
    val foreground: String,
    val remoteStatus: String,
    val acceptingCommands: Boolean,
    val localApprovalActive: Boolean,
)

internal const val PAIRING_APPROVAL_KIND = "pairing"
internal const val PAIRING_FOREGROUND_APPROVAL_MODAL = "approval_modal"
internal const val PAIRING_REMOTE_STATUS_APPROVAL_MODAL = "approval_modal"

/**
 * Exact Home state that must be active before the pairing approval modal
 * accepts a physical remote key (SPEC C2, T3; remote/pairing README).
 */
internal val PAIRING_APPROVAL_REQUIRED_STATE = PairingRemoteApprovalState(
    foreground = PAIRING_FOREGROUND_APPROVAL_MODAL,
    remoteStatus = PAIRING_REMOTE_STATUS_APPROVAL_MODAL,
    acceptingCommands = false,
    localApprovalActive = true,
)

internal interface PairingHomeHooks {
    /**
     * Called synchronously from the physical approval modal open path, before
     * any key can approve anything. Home must pause remote input, clear the
     * network command queue and expose [state] (`foreground`, `remote.status`,
     * `acceptingCommands`, `localApproval.active`).
     */
    fun onPairingApprovalModalOpened(kind: String, state: PairingRemoteApprovalState)

    /**
     * Called when the local physical approval modal closes. [outcome] is one
     * of `approved`, `rejected`, `expired`, `dismissed` or `failed`.
     */
    fun onPairingApprovalModalClosed(kind: String, outcome: String)

    /**
     * Called only for verified local record changes (load, enrollment complete,
     * local unpair). Home layout/apps/settings must not change.
     */
    fun onPairingStatusChanged(paired: Boolean, roomName: String?)

    companion object {
        val None: PairingHomeHooks = object : PairingHomeHooks {
            override fun onPairingApprovalModalOpened(
                kind: String,
                state: PairingRemoteApprovalState,
            ) = Unit

            override fun onPairingApprovalModalClosed(kind: String, outcome: String) = Unit

            override fun onPairingStatusChanged(paired: Boolean, roomName: String?) = Unit
        }
    }
}

/**
 * Adapts the existing [PairingApprovalHost] callbacks used by
 * `TvPairingSessions` to the precise Home hooks. The real sessions state
 * machine remains the only producer of open/close callbacks.
 */
internal class PairingHomeApprovalHost(
    private val hooks: PairingHomeHooks,
) : PairingApprovalHost {
    override fun onApprovalModalOpened(kind: String) {
        hooks.onPairingApprovalModalOpened(kind, PAIRING_APPROVAL_REQUIRED_STATE)
    }

    override fun onApprovalModalClosed(kind: String, outcome: String) {
        hooks.onPairingApprovalModalClosed(kind, outcome)
    }
}
