package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.mirroring.MirroringParty
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverDecision
import io.github.davidrotner.masach.remote.mirroring.MirroringWire
import io.github.davidrotner.masach.remote.mirroring.MirroringWireDecision
import io.github.davidrotner.masach.remote.mirroring.MirroringWireError
import io.github.davidrotner.masach.remote.mirroring.MirroringWireFormatException

sealed interface DecisionFrameResult {
    data class Decision(val decision: MirroringReceiverDecision) : DecisionFrameResult

    data class ErrorFrame(val error: MirroringWireError) : DecisionFrameResult

    data class Rejected(val code: String) : DecisionFrameResult
}

object WireDecisionMapper {
    fun decodeForBinding(
        frame: ByteArray,
        binding: MirroringReceiverBinding,
    ): DecisionFrameResult {
        val decoded: MirroringWireDecision = try {
            MirroringWire.decodeDecision(frame)
        } catch (error: MirroringWireFormatException) {
            val wireError: MirroringWireError? = try {
                MirroringWire.decodeError(frame)
            } catch (_: MirroringWireFormatException) {
                null
            }
            return if (wireError != null) {
                DecisionFrameResult.ErrorFrame(wireError)
            } else {
                DecisionFrameResult.Rejected(error.code.name)
            }
        }
        if (decoded.sessionId != binding.sessionId) return DecisionFrameResult.Rejected("WRONG_SESSION")
        if (decoded.ownerId != binding.ownerId) return DecisionFrameResult.Rejected("WRONG_OWNER")
        if (decoded.roomId != binding.roomId) return DecisionFrameResult.Rejected("WRONG_ROOM")
        if (decoded.deviceId != binding.tvDeviceId) return DecisionFrameResult.Rejected("WRONG_DEVICE")
        if (decoded.party != MirroringParty.TV) return DecisionFrameResult.Rejected("WRONG_PARTY")
        return DecisionFrameResult.Decision(
            MirroringReceiverDecision(
                sessionId = decoded.sessionId,
                ownerId = decoded.ownerId,
                roomId = decoded.roomId,
                tvDeviceId = decoded.deviceId,
                party = decoded.party,
                state = decoded.state,
                allowed = decoded.allowed,
                sequence = decoded.sequence,
                validForSeconds = decoded.validForMillis / 1000.0,
                reason = decoded.reason,
                checkIntervalSeconds = decoded.checkIntervalMillis / 1000.0,
                stopLocal = decoded.stopLocal,
                clearFrame = decoded.clearFrame,
                stopCapture = decoded.stopCapture,
                freshnessWasOverdue = decoded.freshnessWasOverdue,
                autoRestart = decoded.autoRestart,
                probeId = decoded.probeId,
            ),
        )
    }
}
