package io.github.davidrotner.masach.remote.commands

import java.time.Duration
import java.time.Instant

/**
 * Independent TV-side command gate for the 2.0 remote-control protocol.
 *
 * Responsibilities:
 * - accept only closed typed [ServerMessage.Command]/[UpdateCommand]/[Cancel]
 *   messages produced by [CommandWireParser];
 * - enforce target instance/connection, expiry, per-connection sequence,
 *   requestId idempotency (10 minutes, bounded memory) and duplicate-payload
 *   conflicts;
 * - enforce role permissions, home foreground, app-paused/control-paused,
 *   local approval modal blocking and queue clearing;
 * - require a physical remote OK/Back for guest `openLink`;
 * - never expose an install action for updates and never store/log raw URLs or
 *   package names in dedupe/results/errors.
 */
class CommandGate(
    private val config: CommandGateConfig = CommandGateConfig(),
    private val ports: CommandPorts,
    instanceId: String,
    @Suppress("UNUSED_PARAMETER") role: CommandRole,
    connectionId: String? = null,
    initialState: HostState = HostState(),
) {
    init {
        require(CommandContract.isOpaqueId(instanceId)) { "instanceId" }
        if (connectionId != null) require(CommandContract.isOpaqueId(connectionId)) { "connectionId" }
    }

    private val dispatcher = CommandDispatcher(ports)

    private var connectionId: String? = connectionId
    private var instanceId: String = instanceId
    private var host: HostState = initialState

    private var modalLatchKind: LocalApprovalKind? = null
    private var pendingGuest: PendingGuest? = null

    private var nextSequence: Int = 1
    private var lastCompletedSequence: Int = 0
    private var lastAppliedSequence: Int = 0

    private val dedupe = LinkedHashMap<DedupeKey, DedupeEntry>()

    val expectedSequence: Int get() = nextSequence
    val lastCompleted: Int get() = lastCompletedSequence
    val lastApplied: Int get() = lastAppliedSequence
    val pendingApprovalRequestId: String? get() = pendingGuest?.command?.requestId
    val trackedRequestCount: Int get() = dedupe.size

    /** Current local approval latch or host approval kind, for truthful state publication. */
    val activeModalKind: LocalApprovalKind? get() = effectiveModalKind()

    /** Effective host snapshot including local approval latch, for port/device state. */
    fun currentHostState(): HostState = effectiveHost()

    /**
     * Starts a new authenticated WSS connection/session. Pending guest approval
     * from the old connection is cancelled and sequence/dedupe rules reset per
     * connection, while the 10-minute requestId dedupe cache survives reconnect.
     */
    @Suppress("UNUSED_PARAMETER")
    fun beginConnection(
        connectionId: String,
        instanceId: String,
        role: CommandRole,
        now: Instant,
    ): CommandTerminal? {
        require(CommandContract.isOpaqueId(connectionId)) { "connectionId" }
        require(CommandContract.isOpaqueId(instanceId)) { "instanceId" }
        val cleared = cancelPending(now)
        this.connectionId = connectionId
        this.instanceId = instanceId
        this.nextSequence = 1
        this.lastCompletedSequence = 0
        this.lastAppliedSequence = 0
        return cleared
    }

    /** Connection loss cancels a not-yet-dispatched guest approval entirely. */
    fun connectionClosed(now: Instant): CommandTerminal? {
        connectionId = null
        return cancelPending(now)
    }

    fun updateHostState(state: HostState) {
        host = state
    }

    fun handle(rawJson: String, now: Instant): GateDecision {
        return try {
            handle(CommandWireParser.parseServerMessage(rawJson), now)
        } catch (error: CommandParseException) {
            GateDecision.RejectedUnparseable(error.reason)
        }
    }

    fun handle(message: ServerMessage, now: Instant): GateDecision = when (message) {
        is ServerMessage.Command -> handleCommand(message, now)
        is ServerMessage.UpdateCommand -> handleUpdateCommand(message, now)
        is ServerMessage.Cancel -> handleCancel(message, now)
    }

    /**
     * Host integration must call this before showing any local approval modal
     * (pairing, guest link, update install, screenshot, restore, ...). It
     * immediately clears pending commands and blocks network control until
     * [onLocalApprovalModalClosed].
     */
    fun onLocalApprovalModalOpened(kind: LocalApprovalKind, now: Instant): ModalOpenResult {
        val previous = effectiveModalKind()
        val cleared = ArrayList<CommandTerminal>()
        val pending = pendingGuest
        if (pending != null) {
            pendingGuest = null
            if (modalLatchKind == LocalApprovalKind.GUEST_LINK) {
                modalLatchKind = null
                runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
            }
            val terminal = CommandTerminals.commandCancelled(
                pending.command.requestId,
                pending.command.sequence,
                pending.command.action,
                now,
            )
            commitCommand(
                dedupeKey(pending.command),
                pending.command.sequence,
                pending.fingerprint,
                pending.receivedAt,
                terminal,
            )
            cleared.add(terminal)
        }
        modalLatchKind = kind
        return ModalOpenResult(opened = previous == null, cleared = cleared)
    }

    fun onLocalApprovalModalClosed(now: Instant): CommandTerminal? {
        modalLatchKind = null
        val pending = pendingGuest ?: return null
        pendingGuest = null
        runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
        val terminal = CommandTerminals.commandRejected(
            pending.command,
            now,
            CommandRejectionCode.APPROVAL_REJECTED,
        )
        commitCommand(
            dedupeKey(pending.command),
            pending.command.sequence,
            pending.fingerprint,
            pending.receivedAt,
            terminal,
        )
        return terminal
    }

    /**
     * Physical remote OK/Back is the only input that resolves a guest link
     * approval. Returns null when no guest approval is pending.
     */
    fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent, now: Instant): GateDecision? {
        val pending = pendingGuest ?: return null
        pendingGuest = null
        if (modalLatchKind == LocalApprovalKind.GUEST_LINK) {
            modalLatchKind = null
            runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
        }
        val terminal = when {
            !now.isBefore(pending.approvalDeadline) -> CommandTerminals.commandRejected(
                pending.command,
                now,
                CommandRejectionCode.APPROVAL_EXPIRED,
            )
            event === PhysicalRemoteEvent.OK -> dispatcher.dispatchCommand(
                command = pending.command,
                now = now,
                host = effectiveHost(),
                handlingStartedAt = pending.receivedAt,
                guestPhysicalApprovedAt = now,
            )
            else -> CommandTerminals.commandRejected(
                pending.command,
                now,
                CommandRejectionCode.APPROVAL_REJECTED,
            )
        }
        commitCommand(
            dedupeKey(pending.command),
            pending.command.sequence,
            pending.fingerprint,
            pending.receivedAt,
            terminal,
        )
        return GateDecision.Command(terminal)
    }

    /** Expires a pending guest-link approval modal when its bounded window ends. */
    fun tick(now: Instant): GateDecision? {
        val pending = pendingGuest ?: return null
        if (now.isBefore(pending.approvalDeadline)) return null
        pendingGuest = null
        if (modalLatchKind == LocalApprovalKind.GUEST_LINK) {
            modalLatchKind = null
            runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
        }
        val terminal = CommandTerminals.commandRejected(
            pending.command,
            now,
            CommandRejectionCode.APPROVAL_EXPIRED,
        )
        commitCommand(
            dedupeKey(pending.command),
            pending.command.sequence,
            pending.fingerprint,
            pending.receivedAt,
            terminal,
        )
        return GateDecision.Command(terminal)
    }

    private fun handleCommand(command: ServerMessage.Command, now: Instant): GateDecision {
        if (!connectionMatches(command.connectionId, command.targetInstanceId)) {
            return GateDecision.Command(
                CommandTerminals.commandRejected(command, now, CommandRejectionCode.STALE_INSTANCE),
            )
        }
        purgeDedupe(now)
        val fingerprint = commandFingerprint(command)
        val key = dedupeKey(command)
        val cached = dedupe[key]
        if (cached != null) {
            if (cached.fingerprint != fingerprint) {
                return GateDecision.DuplicateConflict(command.requestId)
            }
            return when (val outcome = cached.outcome) {
                is StoredOutcome.CommandDone ->
                    GateDecision.Command(outcome.terminal.copy(duplicate = true))
                is StoredOutcome.GuestPending ->
                    GateDecision.AwaitingApproval(
                        requestId = command.requestId,
                        sequence = command.sequence,
                        action = command.action,
                        duplicate = true,
                    )
                is StoredOutcome.UpdateDone -> GateDecision.DuplicateConflict(command.requestId)
            }
        }
        if (pendingGuest != null) {
            return GateDecision.Command(
                CommandTerminals.commandRejected(command, now, CommandRejectionCode.OUT_OF_ORDER),
            )
        }
        if (command.sequence != nextSequence) {
            return GateDecision.Command(
                CommandTerminals.commandRejected(command, now, CommandRejectionCode.OUT_OF_ORDER),
            )
        }
        if (!now.isBefore(command.expiresAt)) {
            val terminal = CommandTerminals.commandRejected(command, now, CommandRejectionCode.EXPIRED)
            return commitAndReturn(key, command.sequence, fingerprint, now, terminal)
        }

        when (
            val policy = CommandDispatchPolicy.checkCommand(
                command,
                command.role,
                effectiveHost(),
                config.localFieldTyping,
            )
        ) {
            is PolicyDecision.Reject -> {
                val terminal = CommandTerminals.commandRejected(command, now, policy.rejection.code)
                return commitAndReturn(key, command.sequence, fingerprint, now, terminal)
            }
            PolicyDecision.Allow -> Unit
        }

        if (CommandDispatchPolicy.requiresPhysicalGuestApproval(command, command.role)) {
            val params = command.params as? CommandParams.OpenLink
                ?: return commitAndReturn(
                    key,
                    command.sequence,
                    fingerprint,
                    now,
                    CommandTerminals.commandRejected(command, now, CommandRejectionCode.INVALID_PARAMS),
                )
            modalLatchKind = LocalApprovalKind.GUEST_LINK
            val prompt = GuestLinkApprovalPrompt(
                requestId = command.requestId,
                roomName = host.roomName,
                requesterRole = command.role,
                link = params.link,
                openMode = params.openMode,
            )
            val shown = try {
                ports.localApproval.showGuestLinkApproval(prompt)
            } catch (_: RuntimeException) {
                false
            }
            if (!shown) {
                modalLatchKind = null
                val terminal = CommandTerminals.commandRejected(
                    command,
                    now,
                    CommandRejectionCode.DEVICE_BUSY,
                )
                return commitAndReturn(key, command.sequence, fingerprint, now, terminal)
            }
            val deadline = try {
                now.plus(config.localApprovalWindow)
            } catch (_: ArithmeticException) {
                now.plus(Duration.ofSeconds(120))
            }
            pendingGuest = PendingGuest(command, fingerprint, now, deadline)
            putDedupe(
                key,
                DedupeEntry(
                    fingerprint = fingerprint,
                    receivedAt = now,
                    outcome = StoredOutcome.GuestPending(
                        command.requestId,
                        command.sequence,
                        command.action,
                    ),
                ),
            )
            return GateDecision.AwaitingApproval(command.requestId, command.sequence, command.action)
        }

        val terminal = dispatcher.dispatchCommand(
            command = command,
            now = now,
            host = effectiveHost(),
            handlingStartedAt = now,
        )
        return commitAndReturn(key, command.sequence, fingerprint, now, terminal)
    }

    private fun handleUpdateCommand(
        command: ServerMessage.UpdateCommand,
        now: Instant,
    ): GateDecision {
        if (!connectionMatches(command.connectionId, command.targetInstanceId)) {
            return GateDecision.Update(
                CommandTerminals.updateRejected(command, now, UpdateRejectionCode.STALE_INSTANCE),
            )
        }
        purgeDedupe(now)
        val fingerprint = updateFingerprint(command)
        val key = dedupeKey(command)
        val cached = dedupe[key]
        if (cached != null) {
            if (cached.fingerprint != fingerprint) {
                return GateDecision.DuplicateConflict(command.requestId)
            }
            return when (val outcome = cached.outcome) {
                is StoredOutcome.UpdateDone ->
                    GateDecision.Update(outcome.terminal.copy(duplicate = true))
                is StoredOutcome.CommandDone,
                is StoredOutcome.GuestPending,
                -> GateDecision.DuplicateConflict(command.requestId)
            }
        }
        if (pendingGuest != null || command.sequence != nextSequence) {
            return GateDecision.Update(
                CommandTerminals.updateRejected(command, now, UpdateRejectionCode.OUT_OF_ORDER),
            )
        }
        if (!now.isBefore(command.expiresAt)) {
            val terminal = CommandTerminals.updateRejected(command, now, UpdateRejectionCode.EXPIRED)
            return commitUpdateAndReturn(key, command.sequence, fingerprint, now, terminal)
        }
        if (command.action == UpdateAction.SET_MODE && command.mode == null) {
            val terminal = CommandTerminals.updateRejected(command, now, UpdateRejectionCode.MODE_INVALID)
            return commitUpdateAndReturn(key, command.sequence, fingerprint, now, terminal)
        }
        if (command.action != UpdateAction.SET_MODE && command.mode != null) {
            val terminal = CommandTerminals.updateRejected(command, now, UpdateRejectionCode.MODE_INVALID)
            return commitUpdateAndReturn(key, command.sequence, fingerprint, now, terminal)
        }
        when (val policy = CommandDispatchPolicy.checkUpdate(command.action, command.role, effectiveHost())) {
            is UpdatePolicyDecision.Reject -> {
                val terminal = CommandTerminals.updateRejected(command, now, policy.rejection.code)
                return commitUpdateAndReturn(key, command.sequence, fingerprint, now, terminal)
            }
            UpdatePolicyDecision.Allow -> Unit
        }
        val terminal = dispatcher.dispatchUpdate(command, now)
        return commitUpdateAndReturn(key, command.sequence, fingerprint, now, terminal)
    }

    private fun handleCancel(cancel: ServerMessage.Cancel, now: Instant): GateDecision {
        if (connectionId == null || cancel.connectionId != connectionId) {
            return GateDecision.Ignored
        }
        val pending = pendingGuest ?: return GateDecision.Ignored
        if (pending.command.requestId != cancel.requestId || pending.command.sequence != cancel.sequence) {
            return GateDecision.Ignored
        }
        pendingGuest = null
        if (modalLatchKind == LocalApprovalKind.GUEST_LINK) {
            modalLatchKind = null
            runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
        }
        val terminal = CommandTerminals.commandCancelled(
            pending.command.requestId,
            pending.command.sequence,
            pending.command.action,
            now,
        )
        commitCommand(
            dedupeKey(pending.command),
            pending.command.sequence,
            pending.fingerprint,
            pending.receivedAt,
            terminal,
        )
        return GateDecision.Command(terminal)
    }

    private fun cancelPending(now: Instant): CommandTerminal? {
        val pending = pendingGuest ?: return null
        pendingGuest = null
        if (modalLatchKind == LocalApprovalKind.GUEST_LINK) {
            modalLatchKind = null
            runCatching { ports.localApproval.dismissApprovalModal(LocalApprovalKind.GUEST_LINK) }
        }
        val terminal = CommandTerminals.commandCancelled(
            pending.command.requestId,
            pending.command.sequence,
            pending.command.action,
            now,
        )
        commitCommand(
            dedupeKey(pending.command),
            pending.command.sequence,
            pending.fingerprint,
            pending.receivedAt,
            terminal,
        )
        return terminal
    }

    private fun commitAndReturn(
        key: DedupeKey,
        sequence: Int,
        fingerprint: String,
        receivedAt: Instant,
        terminal: CommandTerminal,
    ): GateDecision.Command {
        commitCommand(key, sequence, fingerprint, receivedAt, terminal)
        return GateDecision.Command(terminal)
    }

    private fun commitUpdateAndReturn(
        key: DedupeKey,
        sequence: Int,
        fingerprint: String,
        receivedAt: Instant,
        terminal: UpdateTerminal,
    ): GateDecision.Update {
        if (sequence == nextSequence) {
            nextSequence = sequence + 1
            if (sequence > lastCompletedSequence) lastCompletedSequence = sequence
        }
        putDedupe(
            key,
            DedupeEntry(fingerprint, receivedAt, StoredOutcome.UpdateDone(terminal)),
        )
        return GateDecision.Update(terminal)
    }

    private fun commitCommand(
        key: DedupeKey,
        sequence: Int,
        fingerprint: String,
        receivedAt: Instant,
        terminal: CommandTerminal,
    ) {
        if (sequence == nextSequence) {
            nextSequence = sequence + 1
            if (sequence > lastCompletedSequence) lastCompletedSequence = sequence
            if (terminal.status == TerminalStatus.APPLIED && sequence > lastAppliedSequence) {
                lastAppliedSequence = sequence
            }
        }
        putDedupe(
            key,
            DedupeEntry(fingerprint, receivedAt, StoredOutcome.CommandDone(terminal)),
        )
    }

    private fun putDedupe(key: DedupeKey, entry: DedupeEntry) {
        dedupe.remove(key)
        dedupe[key] = entry
        while (dedupe.size > config.maxDedupeEntries) {
            val iterator = dedupe.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun purgeDedupe(now: Instant) {
        val iterator = dedupe.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val expiry = try {
                entry.receivedAt.plus(config.dedupeWindow)
            } catch (_: ArithmeticException) {
                now
            }
            if (!now.isBefore(expiry)) iterator.remove()
        }
    }

    private fun connectionMatches(connection: String, targetInstance: String): Boolean =
        connectionId != null && connection == connectionId && targetInstance == instanceId

    private fun effectiveModalKind(): LocalApprovalKind? =
        modalLatchKind ?: if (host.localApproval.active) host.localApproval.kind else null

    private fun effectiveHost(): HostState {
        val latch = modalLatchKind ?: return host
        return HostState(
            foreground = ForegroundState.APPROVAL_MODAL,
            remote = RemoteControlStatus.APPROVAL_MODAL,
            localApproval = LocalApprovalState.active(latch),
            playback = host.playback,
            approvedPackages = host.approvedPackages,
            roomName = host.roomName,
            profileLocked = host.profileLocked,
            localField = null,
        )
    }

    private fun commandFingerprint(command: ServerMessage.Command): String {
        val params = when (val value = command.params) {
            CommandParams.Empty -> "empty"
            is CommandParams.OpenApp -> "app:${CommandDigest.sha256Hex(value.packageId)}"
            is CommandParams.OpenLink ->
                "link:${value.link.fingerprint}:${value.openMode.wire}:${value.approvalMode?.wire}"
            is CommandParams.FieldType ->
                "field:${value.fieldToken.wire}:${value.focusId}:${CommandDigest.sha256Hex(value.forDispatch())}"
        }
        return CommandDigest.sha256Hex(
            "command|${command.role.wire}|${command.grantId}|${command.action.wire}|$params",
        )
    }

    private fun updateFingerprint(command: ServerMessage.UpdateCommand): String =
        CommandDigest.sha256Hex(
            "update|${command.role.wire}|${command.grantId}|${command.action.wire}|${command.mode?.wire ?: ""}",
        )

    private fun dedupeKey(command: ServerMessage.Command): DedupeKey =
        DedupeKey(command.role, command.grantId, command.requestId)

    private fun dedupeKey(command: ServerMessage.UpdateCommand): DedupeKey =
        DedupeKey(command.role, command.grantId, command.requestId)

    private data class DedupeKey(
        val role: CommandRole,
        val grantId: String,
        val requestId: String,
    )

    private data class PendingGuest(
        val command: ServerMessage.Command,
        val fingerprint: String,
        val receivedAt: Instant,
        val approvalDeadline: Instant,
    )

    private data class DedupeEntry(
        val fingerprint: String,
        val receivedAt: Instant,
        val outcome: StoredOutcome,
    )

    private sealed interface StoredOutcome {
        data class CommandDone(val terminal: CommandTerminal) : StoredOutcome
        data class UpdateDone(val terminal: UpdateTerminal) : StoredOutcome
        data class GuestPending(
            val requestId: String,
            val sequence: Int,
            val action: CommandAction,
        ) : StoredOutcome
    }
}
