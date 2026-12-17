package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.CommandContract
import io.github.davidrotner.masach.remote.commands.CommandGate
import io.github.davidrotner.masach.remote.commands.CommandParseException
import io.github.davidrotner.masach.remote.commands.CommandParseFailure
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandWireParser
import io.github.davidrotner.masach.remote.commands.GateDecision
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import java.time.Instant

/**
 * Authenticated per-room WSS session supplied by the future socket layer.
 *
 * `role` is the authenticated grant role associated with this update command
 * context; only [CommandRole.ROOM_OWNER] may invoke owner update commands.
 * `authenticated`, `active` and the optional [expiresAt] are evaluated by the
 * bridge before the shared [CommandGate] is touched, so an unauthorized or
 * mismatched-room frame never reaches sequence/dedupe/engine dispatch.
 */
data class RemoteUpdateSession(
    val deviceId: String,
    val roomId: String,
    val instanceId: String,
    val connectionId: String,
    val role: CommandRole,
    val authenticated: Boolean,
    val active: Boolean,
    val expiresAt: Instant? = null,
    val grantId: String? = null,
) {
    override fun toString(): String =
        "RemoteUpdateSession(deviceId=$deviceId, roomId=$roomId, instanceId=$instanceId, " +
            "connectionId=$connectionId, role=${role.wire}, authenticated=$authenticated, " +
            "active=$active, expiresAt=$expiresAt)"
}

enum class UpdateSessionRejection {
    INVALID_SESSION,
    UNAUTHENTICATED,
    INACTIVE,
    SESSION_EXPIRED,
    NOT_ROOM_OWNER,
    DEVICE_MISMATCH,
    ROOM_MISMATCH,
}

/** Pure session admission policy; callable by socket wiring for early rejection too. */
object UpdateSessionPolicy {
    fun check(
        identity: RemoteUpdateIdentity,
        session: RemoteUpdateSession,
        now: Instant,
    ): UpdateSessionRejection? {
        if (!CommandContract.isOpaqueId(session.deviceId) ||
            !CommandContract.isOpaqueId(session.roomId) ||
            !CommandContract.isOpaqueId(session.instanceId) ||
            !CommandContract.isOpaqueId(session.connectionId)
        ) {
            return UpdateSessionRejection.INVALID_SESSION
        }
        if (session.grantId != null && !CommandContract.isOpaqueId(session.grantId)) {
            return UpdateSessionRejection.INVALID_SESSION
        }
        if (!session.authenticated) return UpdateSessionRejection.UNAUTHENTICATED
        if (!session.active) return UpdateSessionRejection.INACTIVE
        if (session.expiresAt != null && !now.isBefore(session.expiresAt)) {
            return UpdateSessionRejection.SESSION_EXPIRED
        }
        if (session.role != CommandRole.ROOM_OWNER) {
            return UpdateSessionRejection.NOT_ROOM_OWNER
        }
        if (session.deviceId != identity.deviceId) return UpdateSessionRejection.DEVICE_MISMATCH
        if (session.roomId != identity.roomId) return UpdateSessionRejection.ROOM_MISMATCH
        return null
    }
}

/** Result of dispatching an already-parsed typed update command through the shared gate. */
sealed interface RemoteUpdateCommandOutcome {
    data class Result(val terminal: UpdateTerminal) : RemoteUpdateCommandOutcome
    data class SessionRejected(val rejection: UpdateSessionRejection) : RemoteUpdateCommandOutcome
    data class DuplicateConflict(val requestId: String) : RemoteUpdateCommandOutcome
    data object Ignored : RemoteUpdateCommandOutcome
}

sealed interface RemoteUpdateInboundOutcome {
    /** The frame parsed as a non-update command; the shared socket/gate must route it. */
    data object NotUpdateCommand : RemoteUpdateInboundOutcome

    data class Unparseable(val reason: CommandParseFailure) : RemoteUpdateInboundOutcome

    data class SessionRejected(val rejection: UpdateSessionRejection) : RemoteUpdateInboundOutcome

    data class Result(
        val terminal: UpdateTerminal,
        val message: String,
    ) : RemoteUpdateInboundOutcome

    data class DuplicateConflict(val requestId: String) : RemoteUpdateInboundOutcome

    data object Ignored : RemoteUpdateInboundOutcome

    data class EncodingRejected(val reason: UpdateWireRejection) : RemoteUpdateInboundOutcome

    data object UnexpectedDecision : RemoteUpdateInboundOutcome
}

sealed interface RemoteUpdateStateOutcome {
    data class Encoded(
        val state: ContractUpdateState,
        val message: String,
    ) : RemoteUpdateStateOutcome

    data class SessionRejected(val rejection: UpdateSessionRejection) : RemoteUpdateStateOutcome

    data class Unavailable(val reason: UpdateStateUnavailableReason) : RemoteUpdateStateOutcome

    data class EncodingRejected(val reason: UpdateWireRejection) : RemoteUpdateStateOutcome
}

/**
 * 2.0 owner-phone update bridge for the TV side.
 *
 * Wiring contract (later socket task):
 * 1. Build the single shared [CommandGate] for the TV WSS connection with
 *    `ports.update = OwnerPhoneUpdateCommandPort(AndroidOwnerPhoneUpdateEngine(context, coordinator))`,
 *    so `command` and `update.command` share one sequence/dedupe stream,
 *    expiry, modal and role policy. Do not add a second sequence tracker.
 * 2. Construct this bridge with the authenticated device/room identity, the
 *    same engine adapter and that shared gate.
 * 3. For inbound `update.command` text frames, call
 *    [handleServerFrame] with the socket's current authenticated room session
 *    and `Instant` clock. Send the returned encoded `update.result` text frame
 *    to the hub on [RemoteUpdateInboundOutcome.Result]. Non-update frames
 *    return [RemoteUpdateInboundOutcome.NotUpdateCommand] for the socket's
 *    normal gate routing; unauthorized/mismatched sessions never dispatch.
 * 4. Observe `engine.state` and call [encodeUpdateState] on changes (and after
 *    accepted commands) to send the encoded `update.state` text frame.
 *
 * The bridge has no install, permission, local-approval, delete, defer or
 * arbitrary-cancel command. Engine operations always use OWNER_PHONE inside
 * [AndroidOwnerPhoneUpdateEngine]; setMode routes through
 * `AndroidUpdateEngine.applyModeAndSchedule` to keep JobScheduler in sync.
 */
class RemoteUpdateBridge(
    private val identity: RemoteUpdateIdentity,
    private val engine: RemoteUpdateEngine,
    private val commandGate: CommandGate,
    private val projector: UpdateStateProjector = UpdateStateProjector(identity),
) {
    /**
     * Handles one server text frame if it is a closed `update.command`.
     * Frames that are not update commands are not dispatched here.
     */
    @Synchronized
    fun handleServerFrame(
        rawJson: String,
        session: RemoteUpdateSession,
        now: Instant,
    ): RemoteUpdateInboundOutcome {
        val parsed = try {
            CommandWireParser.parseServerMessage(rawJson)
        } catch (error: CommandParseException) {
            return RemoteUpdateInboundOutcome.Unparseable(error.reason)
        } catch (_: RuntimeException) {
            return RemoteUpdateInboundOutcome.Unparseable(CommandParseFailure.INVALID_JSON)
        }
        if (parsed !is ServerMessage.UpdateCommand) {
            return RemoteUpdateInboundOutcome.NotUpdateCommand
        }
        val outcome = when (val typed = handleUpdateCommand(parsed, session, now)) {
            is RemoteUpdateCommandOutcome.Result -> {
                val terminal = typed.terminal
                when (
                    val encoded = UpdateWireCodec.encodeUpdateResult(
                        deviceId = session.deviceId,
                        instanceId = session.instanceId,
                        terminal = terminal,
                    )
                ) {
                    is UpdateWireResult.Encoded ->
                        RemoteUpdateInboundOutcome.Result(terminal, encoded.json)

                    is UpdateWireResult.Rejected ->
                        RemoteUpdateInboundOutcome.EncodingRejected(encoded.reason)
                }
            }
            is RemoteUpdateCommandOutcome.SessionRejected ->
                RemoteUpdateInboundOutcome.SessionRejected(typed.rejection)
            is RemoteUpdateCommandOutcome.DuplicateConflict ->
                RemoteUpdateInboundOutcome.DuplicateConflict(typed.requestId)
            RemoteUpdateCommandOutcome.Ignored -> RemoteUpdateInboundOutcome.Ignored
        }
        return outcome
    }

    /**
     * Typed socket integration path: the caller supplies the per-command
     * authenticated session (role/grantId from the signed envelope) and the
     * same shared [CommandGate] remains the single sequence/dedupe owner.
     */
    @Synchronized
    fun handleUpdateCommand(
        command: ServerMessage.UpdateCommand,
        session: RemoteUpdateSession,
        now: Instant,
    ): RemoteUpdateCommandOutcome {
        if (session.grantId != null && session.grantId != command.grantId) {
            return RemoteUpdateCommandOutcome.SessionRejected(UpdateSessionRejection.INVALID_SESSION)
        }
        val rejection = UpdateSessionPolicy.check(identity, session, now)
        if (rejection != null) {
            return RemoteUpdateCommandOutcome.SessionRejected(rejection)
        }
        return when (val decision = commandGate.handle(command, now)) {
            is GateDecision.Update -> RemoteUpdateCommandOutcome.Result(decision.terminal)
            is GateDecision.DuplicateConflict ->
                RemoteUpdateCommandOutcome.DuplicateConflict(decision.requestId)
            GateDecision.Ignored -> RemoteUpdateCommandOutcome.Ignored
            else -> RemoteUpdateCommandOutcome.Ignored
        }
    }

    /** Current contract state snapshot without encoding; unavailable until a valid installed identity is observed. */
    @Synchronized
    fun currentState(now: Instant): UpdateStateProjection =
        projector.project(engine.state.value, now)

    /** Encodes a bounded `update.state` message for an active authenticated room-owner session. */
    @Synchronized
    fun encodeUpdateState(
        session: RemoteUpdateSession,
        now: Instant,
    ): RemoteUpdateStateOutcome {
        val rejection = UpdateSessionPolicy.check(identity, session, now)
        if (rejection != null) {
            return RemoteUpdateStateOutcome.SessionRejected(rejection)
        }
        return when (val projection = projector.project(engine.state.value, now)) {
            is UpdateStateProjection.Unavailable ->
                RemoteUpdateStateOutcome.Unavailable(projection.reason)

            is UpdateStateProjection.Available -> {
                when (
                    val encoded = UpdateWireCodec.encodeUpdateState(
                        deviceId = session.deviceId,
                        instanceId = session.instanceId,
                        state = projection.state,
                    )
                ) {
                    is UpdateWireResult.Encoded ->
                        RemoteUpdateStateOutcome.Encoded(projection.state, encoded.json)

                    is UpdateWireResult.Rejected ->
                        RemoteUpdateStateOutcome.EncodingRejected(encoded.reason)
                }
            }
        }
    }
}
