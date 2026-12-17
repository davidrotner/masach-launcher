package io.github.davidrotner.masach.remote.commands

import java.time.Instant

internal object CommandTerminals {
    fun commandApplied(
        command: ServerMessage.Command,
        now: Instant,
        detail: CommandResultDetail,
    ): CommandTerminal = CommandTerminal(
        requestId = command.requestId,
        sequence = command.sequence,
        action = command.action,
        status = TerminalStatus.APPLIED,
        completedAt = now,
        result = detail,
    )

    fun commandRejected(
        command: ServerMessage.Command,
        now: Instant,
        code: CommandRejectionCode,
    ): CommandTerminal = CommandTerminal(
        requestId = command.requestId,
        sequence = command.sequence,
        action = command.action,
        status = TerminalStatus.REJECTED,
        completedAt = now,
        rejection = CommandRejection(code),
    )

    fun commandCancelled(
        requestId: String,
        sequence: Int,
        action: CommandAction,
        now: Instant,
    ): CommandTerminal = CommandTerminal(
        requestId = requestId,
        sequence = sequence,
        action = action,
        status = TerminalStatus.CANCELLED,
        completedAt = now,
    )

    fun updateApplied(
        command: ServerMessage.UpdateCommand,
        now: Instant,
    ): UpdateTerminal = UpdateTerminal(
        requestId = command.requestId,
        sequence = command.sequence,
        action = command.action,
        status = TerminalStatus.APPLIED,
        completedAt = now,
    )

    fun updateRejected(
        command: ServerMessage.UpdateCommand,
        now: Instant,
        code: UpdateRejectionCode,
    ): UpdateTerminal = UpdateTerminal(
        requestId = command.requestId,
        sequence = command.sequence,
        action = command.action,
        status = TerminalStatus.REJECTED,
        completedAt = now,
        rejection = UpdateRejection(code),
    )

    fun updateCancelled(
        requestId: String,
        sequence: Int,
        action: UpdateAction,
        now: Instant,
    ): UpdateTerminal = UpdateTerminal(
        requestId = requestId,
        sequence = sequence,
        action = action,
        status = TerminalStatus.CANCELLED,
        completedAt = now,
    )
}

/**
 * Pure guard/permission policy evaluated against the effective host state
 * before any Android port is called.
 */
object CommandDispatchPolicy {
    fun checkCommand(
        command: ServerMessage.Command,
        role: CommandRole,
        host: HostState,
        localFieldTyping: LocalFieldTypingPolicy = LocalFieldTypingPolicy.DISABLED,
    ): PolicyDecision {
        val action = command.action
        if (action == CommandAction.FIELD_TYPE) {
            return checkFieldType(command, role, host, localFieldTyping)
        }
        if (host.localApproval.active && action != CommandAction.STOP_PLAYBACK) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.APPROVAL_MODAL_ACTIVE))
        }
        // While a local nickname field is focused, remote navigation/select must
        // never leak into Home or another field behind the profile editor.
        if (host.localField != null && action != CommandAction.STOP_PLAYBACK) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.CONTROL_PAUSED))
        }

        val permission = when (action) {
            CommandAction.NAV_LEFT,
            CommandAction.NAV_RIGHT,
            CommandAction.NAV_UP,
            CommandAction.NAV_DOWN,
            CommandAction.SELECT,
            CommandAction.BACK,
            CommandAction.STOP_PLAYBACK,
            -> Permission.REMOTE_CONTROL
            CommandAction.OPEN_APP -> Permission.REMOTE_OPEN_APP
            CommandAction.OPEN_LINK -> Permission.LINK_SHARE
            CommandAction.FIELD_TYPE -> Permission.REMOTE_CONTROL
        }
        if (!role.has(permission)) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.ACTION_NOT_SUPPORTED))
        }

        // stopPlayback intentionally stays available during a local approval
        // modal and while the home is paused/another app is foreground.
        if (action != CommandAction.STOP_PLAYBACK) {
            val externalNavigation = host.foreground == ForegroundState.EXTERNAL_APP &&
                host.remote == RemoteControlStatus.ACTIVE && role == CommandRole.ROOM_OWNER && action in setOf(
                    CommandAction.NAV_LEFT, CommandAction.NAV_RIGHT, CommandAction.NAV_UP,
                    CommandAction.NAV_DOWN, CommandAction.SELECT, CommandAction.BACK,
                )
            if (host.foreground != ForegroundState.HOME && !externalNavigation) {
                return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.NOT_FOREGROUND))
            }
            if (host.remote != RemoteControlStatus.ACTIVE) {
                return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.CONTROL_PAUSED))
            }
        }

        return when (action) {
            CommandAction.NAV_LEFT,
            CommandAction.NAV_RIGHT,
            CommandAction.NAV_UP,
            CommandAction.NAV_DOWN,
            CommandAction.SELECT,
            CommandAction.BACK,
            CommandAction.STOP_PLAYBACK,
            -> if (command.params != CommandParams.Empty) {
                PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
            } else {
                PolicyDecision.Allow
            }
            CommandAction.OPEN_APP -> {
                val params = command.params as? CommandParams.OpenApp
                    ?: return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                if (!CommandContract.isPackageName(params.packageId)) {
                    return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                }
                if (params.packageId !in host.approvedPackages) {
                    return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.PACKAGE_NOT_AVAILABLE))
                }
                PolicyDecision.Allow
            }
            CommandAction.OPEN_LINK -> {
                val params = command.params as? CommandParams.OpenLink
                    ?: return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                if (params.approvalMode == null) {
                    return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                }
                when (role) {
                    CommandRole.ROOM_OWNER -> {
                        if (params.approvalMode != LinkApprovalMode.NONE) {
                            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                        }
                    }
                    CommandRole.GUEST_SHARE -> {
                        if (params.approvalMode != LinkApprovalMode.TV_PHYSICAL_PER_ITEM) {
                            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
                        }
                    }
                    CommandRole.FAMILY_REMOTE ->
                        return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.ACTION_NOT_SUPPORTED))
                }
                PolicyDecision.Allow
            }
            CommandAction.FIELD_TYPE -> PolicyDecision.Allow
        }
    }

    private fun checkFieldType(
        command: ServerMessage.Command,
        role: CommandRole,
        host: HostState,
        policy: LocalFieldTypingPolicy,
    ): PolicyDecision {
        if (!policy.actionSupported) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.ACTION_NOT_SUPPORTED))
        }
        if (!policy.supported || role != CommandRole.ROOM_OWNER) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.FIELD_NOT_SUPPORTED))
        }
        val params = command.params as? CommandParams.FieldType
            ?: return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
        if (!policy.fieldTokens.contains(params.fieldToken)) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.FIELD_NOT_SUPPORTED))
        }
        if (params.textLength > policy.maxTextLength) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.INVALID_PARAMS))
        }
        if (host.foreground != ForegroundState.HOME ||
            host.remote != RemoteControlStatus.ACTIVE ||
            host.localApproval.active
        ) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.FIELD_NOT_ACTIVE))
        }
        val activeField = host.localField
        if (activeField == null ||
            activeField.token != params.fieldToken ||
            activeField.focusId != params.focusId
        ) {
            return PolicyDecision.Reject(CommandRejection(CommandRejectionCode.FIELD_NOT_ACTIVE))
        }
        return PolicyDecision.Allow
    }

    fun requiresPhysicalGuestApproval(command: ServerMessage.Command, role: CommandRole): Boolean =
        role == CommandRole.GUEST_SHARE &&
            command.action == CommandAction.OPEN_LINK &&
            (command.params as? CommandParams.OpenLink)?.approvalMode == LinkApprovalMode.TV_PHYSICAL_PER_ITEM

    fun checkUpdate(
        action: UpdateAction,
        role: CommandRole,
        host: HostState,
    ): UpdatePolicyDecision {
        if (host.localApproval.active) {
            return UpdatePolicyDecision.Reject(UpdateRejection(UpdateRejectionCode.APPROVAL_MODAL_ACTIVE))
        }
        if (!role.has(Permission.UPDATE_REQUEST)) {
            return UpdatePolicyDecision.Reject(UpdateRejection(UpdateRejectionCode.NOT_SUPPORTED))
        }
        if (host.foreground != ForegroundState.HOME || host.remote != RemoteControlStatus.ACTIVE) {
            return UpdatePolicyDecision.Reject(UpdateRejection(UpdateRejectionCode.CONTROL_PAUSED))
        }
        if (action == UpdateAction.SET_MODE) {
            // Mode presence is validated by the wire parser; typed callers are
            // checked in the gate before dispatch.
        }
        return UpdatePolicyDecision.Allow
    }
}

/**
 * Maps validated typed commands onto the narrow Android-facing ports. It never
 * updates persistent state, logs parameters or accepts raw URLs.
 */
class CommandDispatcher(private val ports: CommandPorts) {
    fun dispatchCommand(
        command: ServerMessage.Command,
        now: Instant,
        host: HostState = HostState(),
        handlingStartedAt: Instant = now,
        guestPhysicalApprovedAt: Instant? = null,
    ): CommandTerminal {
        val action = command.action
        return try {
            when (action) {
                CommandAction.NAV_LEFT,
                CommandAction.NAV_RIGHT,
                CommandAction.NAV_UP,
                CommandAction.NAV_DOWN,
                -> {
                    val direction = NavigationDirection.fromAction(action)
                        ?: return CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.INVALID_PARAMS,
                        )
                    if (host.foreground == ForegroundState.EXTERNAL_APP) {
                        if (!ports.home.externalNavigation(action)) return CommandTerminals.commandRejected(
                            command, now, CommandRejectionCode.NOT_FOREGROUND,
                        )
                    } else ports.home.navigate(direction)
                    CommandTerminals.commandApplied(
                        command,
                        now,
                        CommandResultDetail(CommandOutcome.NAVIGATED, null, false),
                    )
                }
                CommandAction.SELECT -> {
                    if (host.foreground == ForegroundState.EXTERNAL_APP) {
                        if (!ports.home.externalNavigation(action)) return CommandTerminals.commandRejected(
                            command, now, CommandRejectionCode.NOT_FOREGROUND,
                        )
                    } else ports.home.select()
                    CommandTerminals.commandApplied(
                        command,
                        now,
                        CommandResultDetail(CommandOutcome.SELECTED, null, false),
                    )
                }
                CommandAction.BACK -> {
                    if (host.foreground == ForegroundState.EXTERNAL_APP) {
                        if (!ports.home.externalNavigation(action)) return CommandTerminals.commandRejected(
                            command, now, CommandRejectionCode.NOT_FOREGROUND,
                        )
                    } else ports.home.back()
                    CommandTerminals.commandApplied(
                        command,
                        now,
                        CommandResultDetail(CommandOutcome.BACK_PRESSED, null, false),
                    )
                }
                CommandAction.OPEN_APP -> {
                    val params = command.params as? CommandParams.OpenApp
                        ?: return CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.INVALID_PARAMS,
                        )
                    if (ports.home.openApp(params.packageId)) {
                        CommandTerminals.commandApplied(
                            command,
                            now,
                            CommandResultDetail(CommandOutcome.APP_LAUNCHED, null, false),
                        )
                    } else {
                        CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.PACKAGE_NOT_AVAILABLE,
                        )
                    }
                }
                CommandAction.OPEN_LINK -> {
                    val params = command.params as? CommandParams.OpenLink
                        ?: return CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.INVALID_PARAMS,
                        )
                    when (
                        val result = ports.link.open(
                            LinkOpenRequest(
                                requestId = command.requestId,
                                link = params.link,
                                mode = params.openMode,
                                role = command.role,
                                grantId = command.grantId,
                                approvalMode = params.approvalMode,
                                issuedAt = command.issuedAt,
                                expiresAt = command.expiresAt,
                                handlingStartedAt = handlingStartedAt,
                                hostState = host,
                                guestPhysicalApprovedAt = guestPhysicalApprovedAt,
                            ),
                        )
                    ) {
                        is LinkOpenResult.Opened -> CommandTerminals.commandApplied(
                            command,
                            now,
                            CommandResultDetail(
                                outcome = CommandOutcome.LINK_OPENED,
                                disposition = result.disposition,
                                handedOff = result.handedOff,
                            ),
                        )
                        is LinkOpenResult.Rejected -> CommandTerminals.commandRejected(
                            command,
                            now,
                            result.code,
                        )
                    }
                }
                CommandAction.STOP_PLAYBACK -> when (ports.player.stopPlayback()) {
                    StopPlaybackResult.Stopped -> CommandTerminals.commandApplied(
                        command,
                        now,
                        CommandResultDetail(CommandOutcome.PLAYBACK_STOPPED, null, false),
                    )
                    StopPlaybackResult.NotControllable -> CommandTerminals.commandRejected(
                        command,
                        now,
                        CommandRejectionCode.HANDOFF_NOT_CONTROLLABLE,
                    )
                }
                CommandAction.FIELD_TYPE -> {
                    val params = command.params as? CommandParams.FieldType
                        ?: return CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.INVALID_PARAMS,
                        )
                    val port = ports.localField
                    val applied = port != null &&
                        port.applyText(params.fieldToken, params.focusId, params.forDispatch())
                    if (applied) {
                        CommandTerminals.commandApplied(
                            command,
                            now,
                            CommandResultDetail(CommandOutcome.FIELD_TYPED, null, false),
                        )
                    } else {
                        CommandTerminals.commandRejected(
                            command,
                            now,
                            CommandRejectionCode.FIELD_NOT_ACTIVE,
                        )
                    }
                }
            }
        } catch (_: RuntimeException) {
            CommandTerminals.commandRejected(command, now, CommandRejectionCode.DEVICE_BUSY)
        }
    }

    fun dispatchUpdate(command: ServerMessage.UpdateCommand, now: Instant): UpdateTerminal {
        return try {
            val result = when (command.action) {
                UpdateAction.CHECK -> ports.update.check()
                UpdateAction.SET_MODE -> {
                    val mode = command.mode
                        ?: return CommandTerminals.updateRejected(
                            command,
                            now,
                            UpdateRejectionCode.MODE_INVALID,
                        )
                    ports.update.setMode(mode)
                }
                UpdateAction.REQUEST_DOWNLOAD -> ports.update.requestDownload()
            }
            when (result) {
                UpdatePortResult.Accepted -> CommandTerminals.updateApplied(command, now)
                is UpdatePortResult.Rejected -> CommandTerminals.updateRejected(command, now, result.code)
            }
        } catch (_: RuntimeException) {
            CommandTerminals.updateRejected(command, now, UpdateRejectionCode.UPDATE_UNAVAILABLE)
        }
    }
}
