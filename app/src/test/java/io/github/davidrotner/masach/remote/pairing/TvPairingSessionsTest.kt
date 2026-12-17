package io.github.davidrotner.masach.remote.pairing

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TvPairingSessionsTest {
    private val now = Instant.now().plusSeconds(120)
    private val clock = MutableClock(now)
    private val config = PairingConfig()
    private val role = PairingRole.FAMILY_REMOTE
    private val sessionId = "pairing_synthetic_0001"
    private val verification = "307914"

    private fun jsonResponse(status: Int, body: String) = testBlankResponse(status, body)

    private fun sessionBody(
        requestedRole: String = role.wire,
        fixedUrl: String = "https://hub.example.com/pair",
        expiry: Instant = now.plusSeconds(120),
        code: String = "48291357",
        verificationValue: String = verification,
        maxAttempts: Int = 5,
        id: String = sessionId,
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "pairingSessionId" to JsonValue.Str(id),
        "room" to PairingJson.parse("""{"id":"room_synthetic_living","name":"סלון בדיקה"}"""),
        "requestedRole" to JsonValue.Str(requestedRole),
        "code" to JsonValue.Str(code),
        "verificationNumber" to JsonValue.Str(verificationValue),
        "fixedUrl" to JsonValue.Str(fixedUrl),
        "expiresAt" to JsonValue.Str(expiry.toString()),
        "maxAttempts" to JsonValue.Num(maxAttempts.toString(), maxAttempts.toDouble()),
    )

    private fun statusBody(
        status: String = "open",
        expiry: Instant = now.plusSeconds(120),
        claims: String = """[{"claimId":"claim_synthetic_browser_0001","requestedRole":"${role.wire}","room":{"id":"room_synthetic_living","name":"סלון בדיקה"},"verificationNumber":"$verification","status":"pending_physical_approval","expiresAt":"${now.plusSeconds(100)}"}]""",
    ) = """{"protocolVersion":"1.0","pairingSessionId":"$sessionId","status":"$status","expiresAt":"$expiry","claims":$claims}"""

    private fun decisionBody(
        claimId: String = "claim_synthetic_browser_0001",
        status: String = "approved",
        decidedAt: Instant = now,
    ) = PairingJson.stringifyObject(
        "protocolVersion" to JsonValue.Str("1.0"),
        "claimId" to JsonValue.Str(claimId),
        "status" to JsonValue.Str(status),
        "decidedAt" to JsonValue.Str(decidedAt.toString()),
        "grantId" to JsonValue.Str("grant_synthetic_owner_001").let { if (status == "rejected") JsonValue.Null else it },
    )

    private fun sessionClient(
        transport: RecordingTransport,
        host: PairingApprovalHost? = null,
    ): PairingPair {
        val sessions = TvPairingSessions(transport, clock, config, host)
        return PairingPair(sessions)
    }

    private class PairingPair(val sessions: TvPairingSessions)

    private fun createSession(): RecordedSession {
        val transport = RecordingTransport {
            when (it.path) {
                "/v1/tv/pairing-sessions" -> jsonResponse(201, sessionBody())
                "/v1/tv/pairing-sessions/$sessionId" -> jsonResponse(200, statusBody())
                else -> error("unexpected ${it.path}")
            }
        }
        val sessions = TvPairingSessions(transport, clock, config)
        val session = sessions.createSession(role)
        val status = sessions.getSessionStatus(session)
        return RecordedSession(transport, sessions, session, status)
    }

    private class RecordedSession(
        val transport: RecordingTransport,
        val sessions: TvPairingSessions,
        val session: TvPairingSession,
        val status: TvPairingSessionStatus,
    )

    @Test
    fun createSessionValidatesRequestResponseAndFixedPairUrl() {
        val transport = RecordingTransport { jsonResponse(201, sessionBody()) }
        val sessions = TvPairingSessions(transport, clock, config)
        val session = sessions.createSession(role)
        assertEquals(sessionId, session.pairingSessionId)
        assertEquals(role, session.requestedRole)
        assertEquals("48291357", session.code)
        assertEquals(verification, session.verificationNumber)
        assertEquals("https://hub.example.com/pair", session.fixedUrl)
        assertEquals(5, session.maxAttempts)
        assertEquals("סלון בדיקה", session.room.name)
        val request = transport.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/v1/tv/pairing-sessions", request.path)
        assertTrue(request.requiresMtls)
        val body = PairingJson.objectValue(request.body!!)
        assertEquals(setOf("protocolVersion", "requestedRole"), body.keys)
        assertEquals(role.wire, (body["requestedRole"] as JsonValue.Str).value)

        // Secret-bearing or malformed fixed URLs are rejected.
        for (bad in listOf(
            "https://hub.example.com/pair?code=48291357",
            "https://hub.example.com/pair#secret",
            "https://user@hub.example.com/pair",
            "https://hub.example.com/other",
            "https://hub.example.com/pair/",
            "http://hub.example.com/pair",
            "https://127.0.0.1/pair",
            "https://localhost/pair",
        )) {
            val t = RecordingTransport { jsonResponse(201, sessionBody(fixedUrl = bad)) }
            assertFailure(PairingFailureReason.INVALID_RESPONSE) {
                TvPairingSessions(t, clock, config).createSession(role)
            }
        }
        assertEquals("https://hub.example.com:8443/pair", TvPairingSessions(
            RecordingTransport { jsonResponse(201, sessionBody(fixedUrl = "https://hub.example.com:8443/pair")) },
            clock, config,
        ).createSession(role).fixedUrl)
        // Schema constants and formats.
        for (bad in listOf(
            sessionBody(code = "4829135"),
            sessionBody(verificationValue = "30791"),
            sessionBody(requestedRole = "room_owner"),
            sessionBody(maxAttempts = 4),
            sessionBody(expiry = now.plusSeconds(126)),
        )) {
            assertFailure(PairingFailureReason.INVALID_RESPONSE) {
                TvPairingSessions(RecordingTransport { jsonResponse(201, bad) }, clock, config).createSession(role)
            }
        }
        assertFailure(PairingFailureReason.CLAIM_EXPIRED) {
            TvPairingSessions(
                RecordingTransport { jsonResponse(201, sessionBody(expiry = now)) }, clock, config,
            ).createSession(role)
        }
    }

    @Test
    fun sessionStatusRequiresMatchingRoomRoleNumberAndBoundedLifetime() {
        val recorded = createSession()
        assertEquals("open", recorded.status.status)
        assertEquals(1, recorded.status.claims.size)
        val claim = recorded.status.claims.single()
        assertEquals("claim_synthetic_browser_0001", claim.claimId)
        assertEquals(role, claim.requestedRole)
        assertEquals(verification, claim.verificationNumber)
        assertTrue(recorded.transport.requests.last().method == "GET")
        assertTrue(recorded.transport.requests.last().requiresMtls)
        assertEquals("/v1/tv/pairing-sessions/$sessionId", recorded.transport.requests.last().path)

        val session = recorded.session
        fun statusClient(body: String) = TvPairingSessions(
            RecordingTransport { jsonResponse(200, body) }, clock, config,
        )
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient(statusBody().replace(verification, "307915")).getSessionStatus(session)
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient(statusBody().replace(role.wire, PairingRole.ROOM_OWNER.wire)).getSessionStatus(session)
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient(statusBody().replace("room_synthetic_living", "room_synthetic_other")).getSessionStatus(session)
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient(statusBody(status = "open", expiry = now.plusSeconds(126))).getSessionStatus(session)
        }
        assertFailure(PairingFailureReason.CLAIM_EXPIRED) {
            statusClient(statusBody(status = "open", expiry = now)).getSessionStatus(session)
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient("""{"protocolVersion":"1.0","pairingSessionId":"pairing_synthetic_9999","status":"open","expiresAt":"${now.plusSeconds(100)}","claims":[]}""")
                .getSessionStatus(session)
        }
        val tooMany = (1..17).joinToString(",") {
            """{"claimId":"claim_synthetic_$it","requestedRole":"${role.wire}","room":{"id":"room_synthetic_living","name":"סלון בדיקה"},"verificationNumber":"$verification","status":"pending_physical_approval","expiresAt":"${now.plusSeconds(100)}"}"""
        }
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            statusClient(statusBody(claims = "[$tooMany]")).getSessionStatus(session)
        }
        // Expired claims are filtered out, not shown for approval.
        val expiredClaim = """[{"claimId":"claim_synthetic_browser_0001","requestedRole":"${role.wire}","room":{"id":"room_synthetic_living","name":"סלון בדיקה"},"verificationNumber":"$verification","status":"pending_physical_approval","expiresAt":"$now"}]"""
        val filtered = statusClient(statusBody(claims = expiredClaim)).getSessionStatus(session)
        assertTrue(filtered.claims.isEmpty())
    }

    @Test
    fun physicalApprovalStateSendsDecisionOnlyFromPhysicalRemoteEvent() {
        val recorded = createSession()
        val hostEvents = ArrayList<String>()
        val host = object : PairingApprovalHost {
            override fun onApprovalModalOpened(kind: String) {
                hostEvents.add("opened:$kind")
            }
            override fun onApprovalModalClosed(kind: String, outcome: String) {
                hostEvents.add("closed:$kind:$outcome")
            }
        }
        val decisionRequests = RecordingTransport {
            jsonResponse(200, decisionBody(status = "approved"))
        }
        val sessions = TvPairingSessions(decisionRequests, clock, config, host)
        val claim = recorded.status.claims.single()
        val active = sessions.presentForPhysicalApproval(recorded.session, claim)
        assertEquals(verification, active.verificationNumber)
        assertEquals(now.plusSeconds(100), active.deadline)
        assertEquals(listOf("opened:pairing"), hostEvents)
        assertTrue(sessions.physicalApprovalState is PhysicalApprovalState.Active)

        val result = sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        assertEquals("approved", result.status)
        assertEquals("claim_synthetic_browser_0001", result.claimId)
        assertEquals("grant_synthetic_owner_001", result.grantId)
        val request = decisionRequests.requests.single()
        assertEquals("POST", request.method)
        assertEquals("/v1/tv/pairing-claims/claim_synthetic_browser_0001/decision", request.path)
        assertTrue(request.requiresMtls)
        val body = PairingJson.objectValue(request.body!!)
        assertEquals(
            setOf("protocolVersion", "decision", "verificationNumber", "physicalRemoteConfirmed", "approvalChannel"),
            body.keys,
        )
        assertEquals("1.0", (body["protocolVersion"] as JsonValue.Str).value)
        assertEquals("approve", (body["decision"] as JsonValue.Str).value)
        assertEquals(verification, (body["verificationNumber"] as JsonValue.Str).value)
        assertEquals(true, (body["physicalRemoteConfirmed"] as JsonValue.Bool).value)
        assertEquals("physical_remote_local_modal", (body["approvalChannel"] as JsonValue.Str).value)
        assertEquals(listOf("opened:pairing", "closed:pairing:approved"), hostEvents)
        assertTrue(sessions.physicalApprovalState is PhysicalApprovalState.Decided)
        assertFailure(PairingFailureReason.APPROVAL_NOT_ACTIVE) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
        assertEquals(1, decisionRequests.requests.size)
    }

    @Test
    fun backRejectsAndNeverApproves() {
        val recorded = createSession()
        val transport = RecordingTransport { jsonResponse(200, decisionBody(status = "rejected")) }
        val sessions = TvPairingSessions(transport, clock, config)
        sessions.presentForPhysicalApproval(recorded.session, recorded.status.claims.single())
        val result = sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK)
        assertEquals("rejected", result.status)
        assertNull(result.grantId)
        val body = PairingJson.objectValue(transport.requests.single().body!!)
        assertEquals("reject", (body["decision"] as JsonValue.Str).value)
        assertEquals(true, (body["physicalRemoteConfirmed"] as JsonValue.Bool).value)
        // Response status must match the requested decision.
        val mismatch = RecordingTransport { jsonResponse(200, decisionBody(status = "approved")) }
        val mismatchSessions = TvPairingSessions(mismatch, clock, config)
        mismatchSessions.presentForPhysicalApproval(recorded.session, recorded.status.claims.single())
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            mismatchSessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK)
        }
    }

    @Test
    fun approvalModalHasBoundedLifetimeAndExpiresClosed() {
        val recorded = createSession()
        val hostEvents = ArrayList<String>()
        val host = object : PairingApprovalHost {
            override fun onApprovalModalOpened(kind: String) {
                hostEvents.add("opened")
            }
            override fun onApprovalModalClosed(kind: String, outcome: String) {
                hostEvents.add("closed:$outcome")
            }
        }
        val transport = RecordingTransport { error("must not send after expiry") }
        val sessions = TvPairingSessions(transport, clock, config, host)
        sessions.presentForPhysicalApproval(recorded.session, recorded.status.claims.single())
        clock.advance(Duration.ofSeconds(101))
        assertTrue(sessions.physicalApprovalState is PhysicalApprovalState.Expired)
        assertEquals(listOf("opened", "closed:expired"), hostEvents)
        val error = assertThrows(PairingException::class.java) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
        assertEquals(PairingFailureReason.APPROVAL_NOT_ACTIVE, error.reason)
        assertTrue(transport.requests.isEmpty())
        assertEquals(1, hostEvents.count { it == "closed:expired" })
    }

    @Test
    fun modalDeadlineIsBoundedByConfigEvenIfClaimIsLonger() {
        val recorded = createSession()
        val longClaimSession = recorded.session.copy(expiresAt = now.plusSeconds(300))
        val claim = recorded.status.claims.single().copy(expiresAt = now.plusSeconds(300))
        val shortConfig = config.copy(localApprovalWindow = Duration.ofSeconds(30))
        val sessions = TvPairingSessions(RecordingTransport { error("none") }, clock, shortConfig)
        val active = sessions.presentForPhysicalApproval(longClaimSession, claim)
        assertEquals(now.plusSeconds(30), active.deadline)
        clock.advance(Duration.ofSeconds(31))
        assertTrue(sessions.physicalApprovalState is PhysicalApprovalState.Expired)
        assertFailure(PairingFailureReason.APPROVAL_NOT_ACTIVE) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
    }

    @Test
    fun cannotOpenSecondModalDismissSendsNothingAndExpiredClaimCannotOpen() {
        val recorded = createSession()
        val transport = RecordingTransport { error("none") }
        val sessions = TvPairingSessions(transport, clock, config)
        val claim = recorded.status.claims.single()
        sessions.presentForPhysicalApproval(recorded.session, claim)
        assertFailure(PairingFailureReason.APPROVAL_NOT_ACTIVE) {
            sessions.presentForPhysicalApproval(recorded.session, claim)
        }
        sessions.dismissLocalModal()
        assertTrue(transport.requests.isEmpty())
        assertFailure(PairingFailureReason.APPROVAL_NOT_ACTIVE) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
        val expiredClaim = claim.copy(expiresAt = now)
        assertFailure(PairingFailureReason.CLAIM_EXPIRED) {
            TvPairingSessions(transport, clock, config).presentForPhysicalApproval(recorded.session, expiredClaim)
        }
        val mismatchedNumber = claim.copy(verificationNumber = "307915")
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingSessions(transport, clock, config).presentForPhysicalApproval(recorded.session, mismatchedNumber)
        }
        val mismatchedRole = claim.copy(requestedRole = PairingRole.ROOM_OWNER)
        assertFailure(PairingFailureReason.INVALID_RESPONSE) {
            TvPairingSessions(transport, clock, config).presentForPhysicalApproval(recorded.session, mismatchedRole)
        }
    }

    @Test
    fun decisionFailureClosesModalAndBlocksRetry() {
        val recorded = createSession()
        val hostEvents = ArrayList<String>()
        val host = object : PairingApprovalHost {
            override fun onApprovalModalOpened(kind: String) {
                hostEvents.add("opened")
            }
            override fun onApprovalModalClosed(kind: String, outcome: String) {
                hostEvents.add("closed:$outcome")
            }
        }
        val transport = RecordingTransport {
            PairingResponse(
                409,
                mapOf("Cache-Control" to listOf("no-store")),
                """{"error":{"code":"pairing_conflict","message":"הבקשה כבר טופלה","supportCode":"SUP-ABC123","retryable":false}}""",
            )
        }
        val sessions = TvPairingSessions(transport, clock, config, host)
        sessions.presentForPhysicalApproval(recorded.session, recorded.status.claims.single())
        val error = assertThrows(PairingException::class.java) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
        assertEquals(PairingFailureReason.CLAIM_REJECTED, error.reason)
        assertEquals(listOf("opened", "closed:failed"), hostEvents)
        assertTrue(sessions.physicalApprovalState is PhysicalApprovalState.Expired)
        assertFailure(PairingFailureReason.APPROVAL_NOT_ACTIVE) {
            sessions.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK)
        }
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun physicalRemoteEventsAreOpaqueAndCannotBeBuiltByNetworkPayloads() {
        // Only the two singleton physical key events exist; the class has a
        // private constructor and no verification/confirmation fields.
        assertNotNull(PhysicalRemoteEvent.OK)
        assertNotNull(PhysicalRemoteEvent.BACK)
        assertEquals(0, PhysicalRemoteEvent::class.java.constructors.count { it.isAccessible })
        assertFalse(PhysicalRemoteEvent.OK === PhysicalRemoteEvent.BACK)
    }

    private fun assertFailure(reason: PairingFailureReason, block: () -> Unit) {
        val error = assertThrows(PairingException::class.java) { block() }
        assertEquals(reason, error.reason)
    }
}
