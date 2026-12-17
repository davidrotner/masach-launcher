package io.github.davidrotner.masach.trial.mirroring

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.charset.StandardCharsets

private fun sdp(
    kind: String = "offer",
    extraLines: List<String> = emptyList(),
): String {
    val lines = mutableListOf(
        "v=0",
        "o=- 123456789 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "a=group:BUNDLE 0",
        "a=ice-ufrag:syntheticUfrag",
        "a=ice-pwd:syntheticPassword0123456789",
        "a=fingerprint:sha-256 " + List(32) { "AA" }.joinToString(":"),
        "m=video 9 UDP/TLS/RTP/SAVPF 96",
        "c=IN IP4 0.0.0.0",
        "a=mid:0",
        if (kind == "offer") "a=sendonly" else "a=recvonly",
        "a=rtcp-mux",
        "a=rtpmap:96 H264/90000",
    )
    lines.addAll(extraLines)
    return lines.joinToString("\r\n") + "\r\n"
}

private fun candidate(
    address: String = "192.168.1.10",
    port: String = "50000",
    typ: String = "host",
    transport: String = "udp",
    line: String? = null,
    mid: String? = "0",
    index: Int? = 0,
): SignalingCandidate = SignalingCandidate(
    candidate = line ?: "candidate:1 1 $transport 2122260223 $address $port typ $typ",
    sdpMid = mid,
    sdpMLineIndex = index,
)

private fun candidateJson(c: SignalingCandidate): String {
    val mid = c.sdpMid?.let { "\"$it\"" } ?: "null"
    val index = c.sdpMLineIndex?.toString() ?: "null"
    return "{\"candidate\":\"${c.candidate}\",\"sdpMid\":$mid,\"sdpMLineIndex\":$index}"
}

private fun signalingJson(
    offer: String? = sdp("offer"),
    answer: String? = null,
    ios: List<SignalingCandidate> = emptyList(),
    tv: List<SignalingCandidate> = emptyList(),
    extra: String = "",
): ByteArray {
    fun enc(sdpValue: String?): String = sdpValue?.let { "\"" + it.replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "\\r").replace("\n", "\\n") + "\"" } ?: "null"
    val text = "{\"protocolVersion\":\"3.0\",\"offer\":${enc(offer)},\"answer\":${enc(answer)}," +
        "\"revision\":1,\"iceCandidates\":{\"ios\":[${ios.joinToString(",") { candidateJson(it) }}]," +
        "\"tv\":[${tv.joinToString(",") { candidateJson(it) }}]}$extra}"
    return text.toByteArray(StandardCharsets.UTF_8)
}

private fun statusJson(
    sessionId: String = "session_01",
    state: String = "active",
    autoRestart: Boolean = false,
    recording: Boolean = false,
    party: String = "tv",
    identitySession: String = sessionId,
): ByteArray {
    val text = "{\"protocolVersion\":\"3.0\",\"sessionId\":\"$sessionId\",\"state\":\"$state\"," +
        "\"tvPhysicalApproved\":true,\"iosConsentGranted\":true,\"canStart\":false," +
        "\"mediaAllowed\":${state == "active"},\"stopRequired\":false,\"clearFrame\":false," +
        "\"stopCapture\":false,\"autoRestart\":$autoRestart,\"stopReason\":null," +
        "\"tvDeviceId\":\"tv-1\",\"constraints\":{\"directEncryptedHomeLan\":true," +
        "\"recording\":$recording,\"microphone\":false,\"camera\":false," +
        "\"hubTransportsMedia\":false,\"autoRestart\":false},\"identity\":{" +
        "\"sessionId\":\"$identitySession\",\"ownerId\":\"owner:room-1\",\"roomId\":\"room-1\"," +
        "\"party\":\"$party\",\"deviceId\":\"tv-1\"}}"
    return text.toByteArray(StandardCharsets.UTF_8)
}

class SignalingPolicyTest {
    @Test
    fun acceptsSyntheticVideoOnlySdpAndRejectsAudioOrPublicCandidates() {
        val offer = SignalingPolicy.validateSdp(sdp("offer"), "offer")
        assertEquals(sdp("offer"), offer)
        val answer = SignalingPolicy.validateSdp(
            sdp("answer", listOf("a=candidate:1 1 udp 2122260223 192.168.1.11 50001 typ host")),
            "answer",
        )
        assertTrue(answer.contains("a=candidate:"))
        val rejected = listOf(
            sdp("offer", listOf("m=audio 9 UDP/TLS/RTP/SAVPF 111")),
            sdp("offer", listOf("m=application 9 UDP/DTLS/SCTP webrtc-datachannel")),
            sdp("offer", listOf("a=candidate:1 1 udp 2122260223 8.8.8.8 50000 typ host")),
            sdp("offer", listOf("a=candidate:1 1 udp 2122260223 192.168.1.10 50000 typ srflx")),
            sdp("offer").replace("a=fingerprint:sha-256", "x-fingerprint"),
            sdp("offer").replace("a=ice-ufrag:syntheticUfrag\r\n", ""),
            sdp("offer") + "a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:AAAA\r\n",
        )
        for (bad in rejected) {
            try {
                SignalingPolicy.validateSdp(bad, "offer")
                fail("expected rejection for ${bad.take(80)}")
            } catch (_: SignalingFormatException) {
            }
        }
    }

    @Test
    fun fingerprintAlgorithmIsCaseInsensitiveWhileBytesStayStrict() {
        val uppercaseAlgorithm = sdp("offer").replace("a=fingerprint:sha-256 ", "a=fingerprint:SHA-256 ")
        val accepted = SignalingPolicy.validateSdp(uppercaseAlgorithm, "offer")
        assertEquals(uppercaseAlgorithm, accepted)
        val uppercaseHex = sdp("offer").replace("AA", "aB")
        assertTrue(SignalingPolicy.validateSdp(uppercaseHex, "offer").contains("aB"))
        val badFingerprints = listOf(
            sdp("offer").replace(List(32) { "AA" }.joinToString(":"), "AA:BB"),
            sdp("offer").replace(List(32) { "AA" }.joinToString(":"), "ZZ".repeat(32)),
            sdp("offer").replace("a=fingerprint:sha-256 ", "a=fingerprint:sha-512 "),
            sdp("offer").replace("a=fingerprint:sha-256 ", "a=fingerprint:sha-256 ").replace(":", "-"),
        )
        for (bad in badFingerprints) {
            try {
                SignalingPolicy.validateSdp(bad, "offer")
                fail("expected fingerprint rejection")
            } catch (_: SignalingFormatException) {
            }
        }
    }

    @Test
    fun candidatePolicyMatchesDirectLanOnlyRules() {
        for (accepted in listOf(
            candidate("192.168.1.10"),
            candidate("10.0.0.5"),
            candidate("172.16.4.9"),
            candidate("fd12:3456:789a::5"),
            candidate("synthetic-device.local"),
            candidate("192.168.1.10", mid = null, index = 0),
            candidate("192.168.1.10", mid = "0", index = null),
        )) {
            assertNotNull(SignalingPolicy.validateCandidate(accepted))
        }
        val rejected = listOf(
            candidate("8.8.8.8"),
            candidate("127.0.0.1"),
            candidate("169.254.10.2"),
            candidate("100.64.0.1"),
            candidate("224.0.0.1"),
            candidate("fe80::1"),
            candidate("::1"),
            candidate("example.com"),
            candidate("localhost"),
            candidate("192.168.1.10", typ = "srflx"),
            candidate("192.168.1.10", typ = "prflx"),
            candidate("192.168.1.10", typ = "relay"),
            candidate("192.168.1.10", transport = "tcp"),
            candidate("192.168.1.10", port = "0"),
            candidate(line = "candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host raddr 10.0.0.1 rport 9"),
            candidate(line = "candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host tcptype active"),
            candidate("192.168.1.10", mid = null, index = null),
            candidate("192.168.1.10", index = 1),
            candidate("192.168.1.10", mid = "bad mid"),
        )
        for (bad in rejected) {
            try {
                SignalingPolicy.validateCandidate(bad)
                fail("expected rejection for $bad")
            } catch (_: SignalingFormatException) {
            }
        }
    }

    @Test
    fun serializesExactRequestBodiesForCurrentTrialEndpoints() {
        val approval = String(SignalingPolicy.encodePhysicalApproval(), StandardCharsets.UTF_8)
        assertEquals(
            "{\"protocolVersion\":\"3.0\",\"physicalRemoteConfirmed\":true," +
                "\"approvalChannel\":\"physical_remote_local_modal\"}",
            approval,
        )
        assertEquals(
            "{\"protocolVersion\":\"3.0\"}",
            String(SignalingPolicy.encodeProtocolOnly(), StandardCharsets.UTF_8),
        )
        val answer = String(SignalingPolicy.encodeAnswerRequest(sdp("answer")), StandardCharsets.UTF_8)
        assertTrue(answer.startsWith("{\"protocolVersion\":\"3.0\",\"type\":\"answer\",\"sdp\":\"v=0"))
        val cand = String(
            SignalingPolicy.encodeCandidateRequest(candidate()),
            StandardCharsets.UTF_8,
        )
        assertEquals(
            "{\"protocolVersion\":\"3.0\",\"candidate\":{\"candidate\":" +
                "\"candidate:1 1 udp 2122260223 192.168.1.10 50000 typ host\"," +
                "\"sdpMid\":\"0\",\"sdpMLineIndex\":0}}",
            cand,
        )
    }

    @Test
    fun sanitizesLocalAnswerCandidatesAndRejectsNonVideoAnswer() {
        val answerWithPublic = sdp(
            "answer",
            listOf("a=candidate:1 1 udp 2122260223 8.8.8.8 50000 typ host"),
        )
        val cleaned = SignalingPolicy.sanitizeLocalAnswer(answerWithPublic)
        assertFalse(cleaned.contains("a=candidate:"))
        assertTrue(cleaned.contains("m=video"))
        try {
            SignalingPolicy.sanitizeLocalAnswer(sdp("answer", listOf("m=audio 9 UDP/TLS/RTP/SAVPF 111")))
            fail("audio answer must fail closed")
        } catch (_: SignalingFormatException) {
        }
    }

    @Test
    fun parsesStrictSignalingAndStatusPayloads() {
        val payload = SignalingPolicy.parseSignalingPayload(
            signalingJson(
                offer = sdp("offer"),
                answer = sdp("answer"),
                ios = listOf(candidate()),
                tv = listOf(candidate("192.168.1.12", "50002")),
            ),
        )
        assertEquals(sdp("offer"), payload.offer)
        assertEquals(sdp("answer"), payload.answer)
        assertEquals(1, payload.iosCandidates.size)
        assertEquals(1, payload.tvCandidates.size)

        val baseSignaling = String(signalingJson(), StandardCharsets.UTF_8)
        val badPayloads = listOf(
            signalingJson(offer = sdp("offer", listOf("m=audio 9 UDP/TLS/RTP/SAVPF 111"))),
            signalingJson(ios = listOf(candidate("8.8.8.8"))),
            (baseSignaling.dropLast(1) + ",\"extra\":1}").toByteArray(StandardCharsets.UTF_8),
        )
        for (bad in badPayloads) {
            try {
                SignalingPolicy.parseSignalingPayload(bad)
                fail("expected invalid signaling payload")
            } catch (_: SignalingFormatException) {
            }
        }

        val status = SignalingPolicy.parseStatusPayload(statusJson())
        assertEquals("session_01", status.sessionId)
        assertEquals("tv-1", status.tvDeviceId)
        assertEquals("owner:room-1", status.ownerId)
        assertTrue(status.mediaAllowed)
        assertFalse(status.autoRestart)

        val badStatuses = listOf(
            statusJson(autoRestart = true),
            statusJson(recording = true),
            statusJson(party = "ios"),
            statusJson(identitySession = "other_session"),
        )
        for (bad in badStatuses) {
            try {
                SignalingPolicy.parseStatusPayload(bad)
                fail("expected invalid status")
            } catch (_: SignalingFormatException) {
            }
        }

        val listText = "{\"protocolVersion\":\"3.0\",\"sessions\":[" +
            String(statusJson(), StandardCharsets.UTF_8) + "]}"
        val sessions = SignalingPolicy.parseSessionList(listText.toByteArray(StandardCharsets.UTF_8))
        assertEquals(1, sessions.size)
        assertNull(sessions[0].stopReason)
    }
}
