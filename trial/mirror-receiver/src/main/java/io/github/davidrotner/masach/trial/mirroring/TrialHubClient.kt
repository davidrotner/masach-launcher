package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.mirroring.MirroringParty
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.mirroring.MirroringWire
import io.github.davidrotner.masach.remote.mirroring.MirroringWireFormatException
import io.github.davidrotner.masach.remote.mirroring.MirroringWireProbe

enum class TrialTransportFailure {
    UNAVAILABLE,
    NETWORK,
    TLS,
    HTTP,
    REDIRECT,
    RESPONSE_TOO_LARGE,
    UNEXPECTED_RESPONSE,
}

class TrialTransportException(
    val failure: TrialTransportFailure,
    val httpStatus: Int? = null,
) : Exception(failure.name)

data class TrialHttpRequest(
    val method: String,
    val path: String,
    val body: ByteArray? = null,
    val contentType: String? = null,
    val maxResponseBytes: Int,
)

interface TrialHttpTransport {
    /** Must fail closed on redirects, non-JSON responses, HTTP errors and oversized bodies. */
    fun execute(request: TrialHttpRequest): ByteArray
}

enum class TrialStopAction(val pathSuffix: String) {
    STOP("stop"),
    LOCK("lock"),
    DISCONNECT("disconnect"),
    MEDIA_DISCONNECT("media-disconnect"),
    PERMISSION_REVOKED("permission-revoked"),
}

object TrialHubRoutes {
    private const val BASE = "/v1/tv/mirroring/sessions"

    fun requireSessionId(sessionId: String): String {
        if (!SignalingPolicy.isValidId(sessionId)) {
            throw IllegalArgumentException("invalid_session_id")
        }
        return sessionId
    }

    fun sessions(): String = BASE
    fun status(sessionId: String): String = "$BASE/${requireSessionId(sessionId)}"
    fun approve(sessionId: String): String = "${status(sessionId)}/approve"
    fun probe(sessionId: String): String = "${status(sessionId)}/probe"
    fun signaling(sessionId: String): String = "${status(sessionId)}/signaling"
    fun answer(sessionId: String): String = "${status(sessionId)}/signaling/answer"
    fun candidates(sessionId: String): String = "${status(sessionId)}/signaling/candidates"
    fun stopAction(sessionId: String, action: TrialStopAction): String =
        "${status(sessionId)}/${action.pathSuffix}"
}

class TrialHubClient(
    private val transport: TrialHttpTransport,
) {
    fun listSessions(): List<TrialSessionStatus> {
        val body = transport.execute(
            TrialHttpRequest(
                method = "GET",
                path = TrialHubRoutes.sessions(),
                maxResponseBytes = MAX_TRIAL_SESSION_LIST_JSON_BYTES,
            ),
        )
        return SignalingPolicy.parseSessionList(body)
    }

    fun getStatus(sessionId: String): TrialSessionStatus {
        val body = transport.execute(
            TrialHttpRequest(
                method = "GET",
                path = TrialHubRoutes.status(sessionId),
                maxResponseBytes = MAX_TRIAL_STATUS_JSON_BYTES,
            ),
        )
        val status = SignalingPolicy.parseStatusPayload(body)
        if (status.sessionId != sessionId) throw SignalingFormatException("WRONG_SESSION")
        return status
    }

    fun getSignaling(sessionId: String): TrialSignalingPayload {
        val body = transport.execute(
            TrialHttpRequest(
                method = "GET",
                path = TrialHubRoutes.signaling(sessionId),
                maxResponseBytes = MAX_TRIAL_SIGNALING_JSON_BYTES,
            ),
        )
        return SignalingPolicy.parseSignalingPayload(body)
    }

    fun approvePhysical(sessionId: String): TrialSessionStatus {
        val body = transport.execute(
            TrialHttpRequest(
                method = "POST",
                path = TrialHubRoutes.approve(sessionId),
                body = SignalingPolicy.encodePhysicalApproval(),
                contentType = "application/json",
                maxResponseBytes = MAX_TRIAL_STATUS_JSON_BYTES,
            ),
        )
        val status = SignalingPolicy.parseStatusPayload(body)
        if (status.sessionId != sessionId) throw SignalingFormatException("WRONG_SESSION")
        return status
    }

    fun postAnswer(sessionId: String, sdp: String): TrialSignalingPayload {
        val requestBody = SignalingPolicy.encodeAnswerRequest(sdp)
        val body = transport.execute(
            TrialHttpRequest(
                method = "POST",
                path = TrialHubRoutes.answer(sessionId),
                body = requestBody,
                contentType = "application/json",
                maxResponseBytes = MAX_TRIAL_SIGNALING_JSON_BYTES,
            ),
        )
        return SignalingPolicy.parseSignalingPayload(body)
    }

    fun postCandidate(sessionId: String, candidate: SignalingCandidate): TrialSignalingPayload {
        val requestBody = SignalingPolicy.encodeCandidateRequest(candidate)
        val body = transport.execute(
            TrialHttpRequest(
                method = "POST",
                path = TrialHubRoutes.candidates(sessionId),
                body = requestBody,
                contentType = "application/json",
                maxResponseBytes = MAX_TRIAL_SIGNALING_JSON_BYTES,
            ),
        )
        return SignalingPolicy.parseSignalingPayload(body)
    }

    fun postProbe(
        sessionId: String,
        binding: MirroringReceiverBinding,
        probeId: String,
        sequence: Long,
    ): ByteArray {
        val request = MirroringWireProbe(
            probeId = probeId,
            sessionId = binding.sessionId,
            ownerId = binding.ownerId,
            roomId = binding.roomId,
            party = MirroringParty.TV,
            deviceId = binding.tvDeviceId,
            sequence = sequence,
        )
        val frame = try {
            MirroringWire.encodeProbe(request)
        } catch (error: MirroringWireFormatException) {
            throw SignalingFormatException(error.code.name)
        }
        return transport.execute(
            TrialHttpRequest(
                method = "POST",
                path = TrialHubRoutes.probe(sessionId),
                body = frame,
                contentType = "application/json",
                maxResponseBytes = 2048,
            ),
        )
    }

    fun stopAction(sessionId: String, action: TrialStopAction): TrialSessionStatus {
        val body = transport.execute(
            TrialHttpRequest(
                method = "POST",
                path = TrialHubRoutes.stopAction(sessionId, action),
                body = SignalingPolicy.encodeProtocolOnly(),
                contentType = "application/json",
                maxResponseBytes = MAX_TRIAL_STATUS_JSON_BYTES,
            ),
        )
        val status = SignalingPolicy.parseStatusPayload(body)
        if (status.sessionId != sessionId) throw SignalingFormatException("WRONG_SESSION")
        return status
    }
}
