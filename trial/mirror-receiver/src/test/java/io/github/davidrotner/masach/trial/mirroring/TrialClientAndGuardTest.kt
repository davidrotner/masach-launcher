package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.mirroring.MirroringDecisionResult
import io.github.davidrotner.masach.remote.mirroring.MirroringMainThread
import io.github.davidrotner.masach.remote.mirroring.MirroringMediaTeardown
import io.github.davidrotner.masach.remote.mirroring.MirroringParty
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverBinding
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverController
import io.github.davidrotner.masach.remote.mirroring.MirroringReceiverDecision
import io.github.davidrotner.masach.remote.mirroring.MirroringSessionStartResult
import io.github.davidrotner.masach.remote.mirroring.MirroringSessionState
import io.github.davidrotner.masach.remote.mirroring.MirroringStopReason
import io.github.davidrotner.masach.remote.mirroring.MirroringVideoSurface
import io.github.davidrotner.masach.remote.mirroring.MirroringWire
import io.github.davidrotner.masach.remote.mirroring.MirroringWireDecision
import io.github.davidrotner.masach.remote.mirroring.MirroringWireError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

private const val SECOND_NANOS = 1_000_000_000L

private val binding = MirroringReceiverBinding(
    sessionId = "session_01",
    ownerId = "owner:room-1",
    roomId = "room-1",
    tvDeviceId = "tv-1",
)

private fun testStatusJson(
    sessionId: String = binding.sessionId,
    state: String = "active",
): ByteArray {
    val text = "{\"protocolVersion\":\"3.0\",\"sessionId\":\"$sessionId\",\"state\":\"$state\"," +
        "\"tvPhysicalApproved\":true,\"iosConsentGranted\":true,\"canStart\":false," +
        "\"mediaAllowed\":${state == "active"},\"stopRequired\":false,\"clearFrame\":false," +
        "\"stopCapture\":false,\"autoRestart\":false,\"stopReason\":null," +
        "\"tvDeviceId\":\"tv-1\",\"constraints\":{\"directEncryptedHomeLan\":true," +
        "\"recording\":false,\"microphone\":false,\"camera\":false," +
        "\"hubTransportsMedia\":false,\"autoRestart\":false},\"identity\":{" +
        "\"sessionId\":\"$sessionId\",\"ownerId\":\"owner:room-1\",\"roomId\":\"room-1\"," +
        "\"party\":\"tv\",\"deviceId\":\"tv-1\"}}"
    return text.toByteArray(StandardCharsets.UTF_8)
}

private fun testSignalingJson(): ByteArray =
    ("{\"protocolVersion\":\"3.0\",\"offer\":null,\"answer\":null,\"revision\":0," +
        "\"iceCandidates\":{\"ios\":[],\"tv\":[]}}").toByteArray(StandardCharsets.UTF_8)

private fun decisionFrame(
    sessionId: String = binding.sessionId,
    allowed: Boolean = true,
    reason: String = "active",
    state: String = "active",
    sequence: Long = 1L,
    validForMillis: Int = 5000,
): ByteArray = MirroringWire.encodeDecision(
    MirroringWireDecision(
        probeId = "probe-1",
        sessionId = sessionId,
        ownerId = binding.ownerId,
        roomId = binding.roomId,
        party = MirroringParty.TV,
        deviceId = binding.tvDeviceId,
        state = MirroringSessionState.fromWire(state)!!,
        allowed = allowed,
        reason = reason,
        sequence = sequence,
        validForMillis = validForMillis,
        checkIntervalMillis = 1000,
        freshnessWasOverdue = false,
        stopLocal = !allowed,
        clearFrame = !allowed,
        stopCapture = !allowed,
        autoRestart = false,
    ),
)

private class RecordingTransport(
    private val responder: (TrialHttpRequest) -> ByteArray,
) : TrialHttpTransport {
    val requests = ArrayList<TrialHttpRequest>()
    override fun execute(request: TrialHttpRequest): ByteArray {
        requests += request
        return responder(request)
    }
}

class TrialClientAndGuardTest {
    @Test
    fun clientMatchesExactCurrentTrialRoutesAndBodies() {
        val transport = RecordingTransport { request ->
            when {
                request.path.endsWith("/probe") -> decisionFrame()
                request.path.endsWith("/signaling") ||
                    request.path.endsWith("/signaling/answer") ||
                    request.path.endsWith("/signaling/candidates") -> testSignalingJson()
                request.path == "/v1/tv/mirroring/sessions" ->
                    ("{\"protocolVersion\":\"3.0\",\"sessions\":[" +
                        String(testStatusJson(), StandardCharsets.UTF_8) + "]}").toByteArray()
                else -> testStatusJson(request.path.removePrefix("/v1/tv/mirroring/sessions/").substringBefore('/'))
            }
        }
        val client = TrialHubClient(transport)

        val sessions = client.listSessions()
        assertEquals(1, sessions.size)
        assertEquals("GET", transport.requests.last().method)
        assertEquals("/v1/tv/mirroring/sessions", transport.requests.last().path)
        assertNull(transport.requests.last().body)

        val status = client.getStatus(binding.sessionId)
        assertEquals(binding.sessionId, status.sessionId)
        assertEquals("/v1/tv/mirroring/sessions/session_01", transport.requests.last().path)

        val signaling = client.getSignaling(binding.sessionId)
        assertNull(signaling.offer)
        assertEquals("/v1/tv/mirroring/sessions/session_01/signaling", transport.requests.last().path)

        val approved = client.approvePhysical(binding.sessionId)
        assertEquals(binding.sessionId, approved.sessionId)
        assertEquals("POST", transport.requests.last().method)
        assertEquals("/v1/tv/mirroring/sessions/session_01/approve", transport.requests.last().path)
        assertEquals(
            "{\"protocolVersion\":\"3.0\",\"physicalRemoteConfirmed\":true," +
                "\"approvalChannel\":\"physical_remote_local_modal\"}",
            String(transport.requests.last().body!!, StandardCharsets.UTF_8),
        )

        val sdp = "v=0\r\no=- 1 1 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n" +
            "a=ice-ufrag:u\r\na=ice-pwd:p0123456789012345678901\r\n" +
            "a=fingerprint:sha-256 " + List(32) { "AA" }.joinToString(":") + "\r\n" +
            "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=mid:0\r\na=recvonly\r\n"
        client.postAnswer(binding.sessionId, sdp)
        assertEquals("/v1/tv/mirroring/sessions/session_01/signaling/answer", transport.requests.last().path)
        val answerObj = String(transport.requests.last().body!!, StandardCharsets.UTF_8)
        assertTrue(answerObj.contains("\"type\":\"answer\""))

        client.postCandidate(
            binding.sessionId,
            SignalingCandidate("candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host", "0", 0),
        )
        assertEquals("/v1/tv/mirroring/sessions/session_01/signaling/candidates", transport.requests.last().path)
        assertTrue(String(transport.requests.last().body!!, StandardCharsets.UTF_8).contains("\"sdpMid\":\"0\""))

        val probeResponse = client.postProbe(binding.sessionId, binding, "probe-1", 1L)
        assertEquals("/v1/tv/mirroring/sessions/session_01/probe", transport.requests.last().path)
        val decodedProbe = MirroringWire.decodeProbe(transport.requests.last().body!!)
        assertEquals("probe-1", decodedProbe.probeId)
        assertEquals(binding.sessionId, decodedProbe.sessionId)
        assertEquals(MirroringParty.TV, decodedProbe.party)
        assertEquals(1L, decodedProbe.sequence)
        assertEquals(MirroringParty.TV.wireValue, decodedProbe.party.wireValue)
        assertNotNull(probeResponse)

        for (action in TrialStopAction.entries) {
            client.stopAction(binding.sessionId, action)
            assertEquals(
                "/v1/tv/mirroring/sessions/session_01/${action.pathSuffix}",
                transport.requests.last().path,
            )
            assertEquals(
                "{\"protocolVersion\":\"3.0\"}",
                String(transport.requests.last().body!!, StandardCharsets.UTF_8),
            )
        }
    }

    @Test
    fun clientAndPolicyFailClosedOnMismatchedOrUnavailableResponses() {
        val mismatchTransport = RecordingTransport { testStatusJson(sessionId = "other_session") }
        val client = TrialHubClient(mismatchTransport)
        try {
            client.getStatus(binding.sessionId)
            fail("session mismatch must fail closed")
        } catch (_: SignalingFormatException) {
        }

        val failing = object : TrialHttpTransport {
            override fun execute(request: TrialHttpRequest): ByteArray =
                throw TrialTransportException(TrialTransportFailure.HTTP, 401)
        }
        try {
            TrialHubClient(failing).listSessions()
            fail("transport failure must fail closed")
        } catch (error: TrialTransportException) {
            assertEquals(TrialTransportFailure.HTTP, error.failure)
        }
        assertFalse(binding.toString().contains(binding.sessionId))
    }

    @Test
    fun approvalPolicyDefaultsToRejectWithoutAction() {
        assertEquals(ApprovalOutcome.SEND_PHYSICAL_APPROVAL, PhysicalApprovalPolicy.outcome(ApprovalUserAction.EXPLICIT_APPROVE))
        assertEquals(ApprovalOutcome.SEND_EXPLICIT_REJECT, PhysicalApprovalPolicy.outcome(ApprovalUserAction.EXPLICIT_REJECT))
        for (action in listOf(
            ApprovalUserAction.DISMISS,
            ApprovalUserAction.BACK,
            ApprovalUserAction.TIMEOUT,
        )) {
            assertEquals(ApprovalOutcome.NO_ACTION, PhysicalApprovalPolicy.outcome(action))
        }
        assertEquals(
            "{\"protocolVersion\":\"3.0\",\"physicalRemoteConfirmed\":true," +
                "\"approvalChannel\":\"physical_remote_local_modal\"}",
            String(PhysicalApprovalPolicy.approvalRequestBody(), StandardCharsets.UTF_8),
        )
    }

    @Test
    fun verifiedOriginPolicyMatchesIncludedPairingRules() {
        val origin = io.github.davidrotner.masach.remote.pairing.ServerOrigin.parse(
            "https://hub.example.com:8443/",
        )
        assertEquals("https://hub.example.com:8443", origin.baseUrl)
        assertEquals(
            "https://hub.example.com:8443/v1/tv/mirroring/sessions",
            origin.url("/v1/tv/mirroring/sessions").toString(),
        )
        for (bad in listOf(
            "http://hub.example.com",
            "https://user@hub.example.com",
            "https://hub.example.com/path",
            "https://hub.example.com?x=1",
            "https://hub.example.com#x",
            "https://hub.example.com:0",
            "https://hub.example.com:70000",
            "https://192.168.1.10:8443",
            "https://localhost:8443",
            "not a url",
        )) {
            try {
                io.github.davidrotner.masach.remote.pairing.ServerOrigin.parse(bad)
                fail("expected rejected origin: $bad")
            } catch (_: io.github.davidrotner.masach.remote.pairing.PairingException) {
            }
        }
        assertTrue(TrialBootstrapPolicy.isValidInvitationCode("12345678"))
        assertFalse(TrialBootstrapPolicy.isValidInvitationCode("1234567"))
        assertFalse(TrialBootstrapPolicy.isValidInvitationCode("1234567a"))
        assertTrue(
            TrialBootstrapPolicy.isAuthRejection(
                TrialTransportException(TrialTransportFailure.HTTP, 403),
            ),
        )
        assertFalse(
            TrialBootstrapPolicy.isAuthRejection(
                TrialTransportException(TrialTransportFailure.HTTP, 500),
            ),
        )
        assertFalse(
            TrialBootstrapPolicy.isAuthRejection(
                TrialTransportException(TrialTransportFailure.NETWORK),
            ),
        )
    }

    @Test
    fun decisionMapperBindsIdentityAndDecodesErrorFrames() {
        val ok = WireDecisionMapper.decodeForBinding(decisionFrame(), binding)
        assertTrue(ok is DecisionFrameResult.Decision)
        val decision = (ok as DecisionFrameResult.Decision).decision
        assertEquals(binding.sessionId, decision.sessionId)
        assertEquals(5.0, decision.validForSeconds, 0.0001)
        assertEquals("probe-1", decision.probeId)

        val denied = WireDecisionMapper.decodeForBinding(
            decisionFrame(allowed = false, reason = "stopped_by_tv", state = "stopped", validForMillis = 0),
            binding,
        )
        assertTrue(denied is DecisionFrameResult.Decision)
        assertFalse((denied as DecisionFrameResult.Decision).decision.allowed)

        val wrong = WireDecisionMapper.decodeForBinding(
            decisionFrame(sessionId = "other_session"),
            binding,
        )
        assertEquals(DecisionFrameResult.Rejected("WRONG_SESSION"), wrong)

        val error = MirroringWire.encodeError(MirroringWireError(probeId = "probe-1", code = "denied"))
        assertTrue(WireDecisionMapper.decodeForBinding(error, binding) is DecisionFrameResult.ErrorFrame)
        assertTrue(
            WireDecisionMapper.decodeForBinding("{}".toByteArray(), binding) is DecisionFrameResult.Rejected,
        )
    }

    @Test
    fun frameGateBlocksReleasedAndDeniedFrames() {
        val gate = VideoFrameGate()
        var rendered = 0
        gate.withPermission(allow = { true }, render = { rendered += 1 })
        assertEquals(1, rendered)
        gate.withPermission(allow = { false }, render = { rendered += 1 })
        assertEquals(1, rendered)
        gate.withPermission(
            allow = { gate.release(); true },
            render = { rendered += 1 },
        )
        assertEquals(1, rendered)
        gate.withPermission(allow = { true }, render = { rendered += 1 })
        assertEquals(1, rendered)
    }

    @Test
    fun includedGuardEnforcesFiveSecondCutoffAndSynchronousMainTeardown() {
        var now = 0L
        class FakeMain : MirroringMainThread {
            var main = true
            override fun isMainThread(): Boolean = main
            override fun runOnMainSync(action: () -> Unit) {
                val previous = main
                main = true
                try {
                    action()
                } finally {
                    main = previous
                }
            }
        }
        val main = FakeMain()
        val events = ArrayList<String>()
        val surface = MirroringVideoSurface {
            assertTrue(main.main)
            events += "surface"
        }
        val media = MirroringMediaTeardown {
            assertTrue(main.main)
            events += "media"
        }
        val probes = ArrayList<MirroringReceiverBinding>()
        val controller = MirroringReceiverController(
            surface = surface,
            media = media,
            mainThread = main,
            onProbeRequired = { probes += it },
            clock = { now },
        )
        assertTrue(controller.startSession(binding) is MirroringSessionStartResult.Started)
        val probe = controller.prepareProbe("probe-1", now)
        assertTrue(probe is io.github.davidrotner.masach.remote.mirroring.MirroringProbeRequestResult.Prepared)
        val decision = MirroringReceiverDecision(
            sessionId = binding.sessionId,
            ownerId = binding.ownerId,
            roomId = binding.roomId,
            tvDeviceId = binding.tvDeviceId,
            party = MirroringParty.TV,
            state = MirroringSessionState.ACTIVE,
            allowed = true,
            sequence = 1L,
            validForSeconds = 5.0,
            reason = "active",
            probeId = "probe-1",
        )
        val accepted = controller.offerDecision(decision)
        assertTrue(accepted is MirroringDecisionResult.Accepted)

        // Continuous media frames near the deadline do not extend authorization.
        now = 4_500_000_000L
        assertTrue(controller.onMediaFrame(binding.sessionId))
        now = 4_900_000_000L
        assertTrue(controller.onMediaFrame(binding.sessionId))
        assertEquals(listOf<String>(), events)

        now = 5_000_000_000L
        assertFalse(controller.onMediaFrame(binding.sessionId))
        assertEquals(listOf("surface", "media"), events)
        assertEquals(MirroringStopReason.AUTHORIZATION_TIMEOUT, controller.snapshot().stopReason)
        assertTrue(controller.snapshot().teardownPerformed)
        // Same session id is retired; no automatic restart.
        assertEquals(
            io.github.davidrotner.masach.remote.mirroring.MirroringRejectionCode.SESSION_RETIRED,
            (controller.startSession(binding) as MirroringSessionStartResult.Rejected).code,
        )
        // Further frames after teardown do not render or trigger teardown again.
        now = 6_000_000_000L
        assertFalse(controller.onMediaFrame(binding.sessionId))
        assertEquals(2, events.size)
    }

    @Test
    fun teardownAfterDeniedDecisionClearsSurfaceFirstAndCanStopOffMain() {
        var now = 0L
        class FakeMain : MirroringMainThread {
            var main = false
            override fun isMainThread(): Boolean = main
            override fun runOnMainSync(action: () -> Unit) {
                main = true
                try {
                    action()
                } finally {
                    main = false
                }
            }
        }
        val main = FakeMain()
        val events = ArrayList<String>()
        val controller = MirroringReceiverController(
            surface = MirroringVideoSurface { events += "surface" },
            media = MirroringMediaTeardown { events += "media" },
            mainThread = main,
            onProbeRequired = {},
            clock = { now },
        )
        main.runOnMainSync { controller.startSession(binding) }
        var probe: io.github.davidrotner.masach.remote.mirroring.MirroringProbeRequestResult? = null
        main.runOnMainSync {
            probe = controller.prepareProbe("probe-2", now)
        }
        assertTrue(probe is io.github.davidrotner.masach.remote.mirroring.MirroringProbeRequestResult.Prepared)
        val denied = MirroringReceiverDecision(
            sessionId = binding.sessionId,
            ownerId = binding.ownerId,
            roomId = binding.roomId,
            tvDeviceId = binding.tvDeviceId,
            party = MirroringParty.TV,
            state = MirroringSessionState.STOPPED,
            allowed = false,
            sequence = 1L,
            validForSeconds = 0.0,
            reason = "stopped_by_tv",
            stopLocal = true,
            clearFrame = true,
            stopCapture = true,
            probeId = "probe-2",
        )
        val result = controller.offerDecision(denied)
        assertTrue(result is MirroringDecisionResult.Stopped)
        assertEquals(listOf("surface", "media"), events)
        assertFalse(main.main)
    }
}
