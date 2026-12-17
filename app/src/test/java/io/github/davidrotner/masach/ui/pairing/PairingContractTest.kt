package io.github.davidrotner.masach.ui.pairing

import androidx.compose.ui.input.key.Key
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingRole
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingContractTest {
    @Test
    fun homeApprovalHostForwardsPreciseRequiredStateAndOutcome() {
        val hooks = RecordingHomeHooks()
        val host = PairingHomeApprovalHost(hooks)
        host.onApprovalModalOpened("pairing")
        assertEquals(1, hooks.opened.size)
        val (kind, state) = hooks.opened.single()
        assertEquals("pairing", kind)
        assertEquals(PAIRING_APPROVAL_KIND, kind)
        assertEquals("approval_modal", state.foreground)
        assertEquals("approval_modal", state.remoteStatus)
        assertFalse(state.acceptingCommands)
        assertTrue(state.localApprovalActive)
        assertEquals(PAIRING_APPROVAL_REQUIRED_STATE, state)

        for (outcome in listOf("approved", "rejected", "expired", "dismissed", "failed")) {
            host.onApprovalModalClosed("pairing", outcome)
        }
        assertEquals(
            listOf(
                "pairing" to "approved",
                "pairing" to "rejected",
                "pairing" to "expired",
                "pairing" to "dismissed",
                "pairing" to "failed",
            ),
            hooks.closed,
        )

        // No-op hooks are safe and never affect Home.
        PairingHomeHooks.None.onPairingApprovalModalOpened(
            "pairing",
            PAIRING_APPROVAL_REQUIRED_STATE,
        )
        PairingHomeHooks.None.onPairingApprovalModalClosed("pairing", "dismissed")
        PairingHomeHooks.None.onPairingStatusChanged(false, null)
    }

    @Test
    fun pairingVersionInfoUsesSafeRevisionMapping() {
        assertEquals(
            "abcdef0123456789abcdef0123456789abcdef01",
            pairingVersionInfo("1.1.0", 2, "stable", "abcdef0123456789abcdef0123456789abcdef01").gitRevision,
        )
        assertEquals("unknown", pairingVersionInfo("1.1.0", 2, "stable", "unknown").gitRevision)
        assertNull(pairingVersionInfo("1.1.0", 2, "debug", "not-a-revision").gitRevision)
        assertEquals("debug", pairingVersionInfo("1.1.0", 2, "debug", "abc1234").channel)
    }

    @Test
    fun pairingModelsRedactCodesClaimsAndMatchingDetailsFromToString() {
        val session = sampleSession()
        assertFalse(session.toString().contains(session.code))
        val approval = sampleApproval(session)
        assertFalse(approval.toString().contains(approval.claimId))
        val decision = PhoneDecisionInfo("claim_00000001", approved = false, status = "rejected", decidedAt = TEST_NOW)
        assertFalse(decision.toString().contains("claim_00000001"))
        val pendingClaim = sampleClaim(session)
        assertFalse(pendingClaim.toString().contains(pendingClaim.claimId))
        val claimInfo = PairingConsoleClaimInfo("claim_00000001", "654321", TEST_NOW)
        assertFalse(claimInfo.toString().contains("claim_00000001"))
        val buffer = PairingCodeBuffer()
        assertTrue(buffer.appendDigit('7'))
        assertFalse(buffer.toString().contains("7"))
        val command = PairingCommand.ClaimConsole(
            hostInput = "hub.example.com",
            serverBaseUrl = "https://hub.example.com",
            code = "12345678".toCharArray(),
            operationId = 3,
        )
        assertFalse(command.toString().contains("12345678"))
        assertTrue(command.toString().contains("<redacted>"))
    }

    @Test
    fun fixedPairUrlValidationRequiresHttpsPairWithoutSecrets() {
        validateFixedPairUrl("https://hub.example.com/pair")
        validateFixedPairUrl("https://hub.example.com:8443/pair")
        for (bad in listOf(
            "http://hub.example.com/pair",
            "https://hub.example.com/pair?code=12345678",
            "https://hub.example.com/pair#x",
            "https://user@hub.example.com/pair",
            "https://hub.example.com/PAIR",
            "https://hub.example.com/pair/",
            "https://192.168.1.2/pair",
            "https://localhost/pair",
        )) {
            try {
                validateFixedPairUrl(bad)
                throw AssertionError("expected rejection for $bad")
            } catch (e: PairingException) {
                assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
            }
        }
    }

    @Test
    fun parseGrantsResponseValidatesContractAndRejectsForeignRoomData() {
        val json = """
            {
              "protocolVersion": "1.0",
              "deviceId": "dev_00000001",
              "grants": [
                {
                  "grantId": "grant_00000001",
                  "deviceId": "dev_00000001",
                  "room": {"id": "room_00000001", "name": "סלון"},
                  "role": "family_remote",
                  "permissions": ["device.read", "remote.control"],
                  "scope": {"kind": "room"},
                  "status": "active",
                  "createdAt": "2026-12-16T11:55:00Z",
                  "expiresAt": null,
                  "revokedAt": null
                },
                {
                  "grantId": "grant_00000002",
                  "deviceId": "dev_00000001",
                  "room": {"id": "room_00000001", "name": "סלון"},
                  "role": "guest_share",
                  "permissions": ["device.read"],
                  "scope": {
                    "kind": "single_link_item",
                    "remainingItems": 1,
                    "requiresTvApprovalPerItem": true
                  },
                  "status": "revoked",
                  "createdAt": "2026-12-16T11:40:00Z",
                  "expiresAt": "2026-12-16T13:40:00Z",
                  "revokedAt": "2026-12-16T11:50:00Z"
                }
              ]
            }
        """.trimIndent()
        val grants = parseGrantsResponse(PairingJson.objectValue(json), "dev_00000001")
        assertEquals(2, grants.size)
        assertEquals("grant_00000001", grants[0].grantId)
        assertEquals("סלון", grants[0].roomName)
        assertEquals(PairingRole.FAMILY_REMOTE, grants[0].role)
        assertEquals(listOf("device.read", "remote.control"), grants[0].permissions)
        assertTrue(grants[0].active)
        assertNull(grants[0].expiresAt)
        assertEquals(PairingRole.GUEST_SHARE, grants[1].role)
        assertFalse(grants[1].active)
        assertEquals(TEST_NOW.minusSeconds(600), grants[1].revokedAt)

        val foreign = json.replace("\"deviceId\": \"dev_00000001\",", "\"deviceId\": \"dev_other0001\",")
        try {
            parseGrantsResponse(PairingJson.objectValue(foreign), "dev_00000001")
            throw AssertionError("expected foreign device rejection")
        } catch (e: PairingException) {
            assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
        }
        val unknownPermission = json.replace("\"remote.control\"", "\"shell.exec\"")
        try {
            parseGrantsResponse(PairingJson.objectValue(unknownPermission), "dev_00000001")
            throw AssertionError("expected permission rejection")
        } catch (e: PairingException) {
            assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
        }
        val badStatus = json.replace("\"status\": \"active\"", "\"status\": \"pending\"")
        try {
            parseGrantsResponse(PairingJson.objectValue(badStatus), "dev_00000001")
            throw AssertionError("expected status rejection")
        } catch (e: PairingException) {
            assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
        }
    }

    @Test
    fun parseGrantRevocationResponseValidatesIdentityAndStatus() {
        val json = """
            {
              "protocolVersion": "1.0",
              "grantId": "grant_00000001",
              "deviceId": "dev_00000001",
              "status": "revoked",
              "revokedAt": "2026-12-16T12:00:00Z"
            }
        """.trimIndent()
        val root = PairingJson.objectValue(json)
        val revocation = parseGrantRevocationResponse(root, "dev_00000001", "grant_00000001")
        assertEquals("grant_00000001", revocation.grantId)
        assertEquals("dev_00000001", revocation.deviceId)
        assertEquals(TEST_NOW, revocation.revokedAt)

        for (incorrect in listOf(
            PairingJson.objectValue(json.replace("grant_00000001", "grant_other0001")),
            PairingJson.objectValue(json.replace("dev_00000001", "dev_other0001")),
            PairingJson.objectValue(json.replace("\"revoked\"", "\"active\"")),
        )) {
            try {
                parseGrantRevocationResponse(incorrect, "dev_00000001", "grant_00000001")
                throw AssertionError("expected invalid revocation rejection")
            } catch (e: PairingException) {
                assertEquals(PairingFailureReason.INVALID_RESPONSE, e.reason)
            }
        }
        val oldProtocol = PairingJson.objectValue(
            json.replace("\"protocolVersion\": \"1.0\"", "\"protocolVersion\": \"2.0\"")
        )
        try {
            parseGrantRevocationResponse(oldProtocol, "dev_00000001", "grant_00000001")
            throw AssertionError("expected protocol rejection")
        } catch (e: PairingException) {
            assertEquals(PairingFailureReason.PROTOCOL_MISMATCH, e.reason)
        }
    }

    @Test
    fun countdownAndPhoneOutcomeTextsAreTruthful() {
        assertEquals(0L, remainingSeconds(TEST_NOW.minusSeconds(1), TEST_NOW))
        assertEquals(1L, remainingSeconds(TEST_NOW.plusMillis(1), TEST_NOW))
        assertEquals("2:00", formatCountdown(TEST_NOW.plusSeconds(120), TEST_NOW))
        assertEquals("0:05", formatCountdown(TEST_NOW.plusSeconds(5), TEST_NOW))
        assertTrue(isExpired(TEST_NOW, TEST_NOW))

        val approved = phoneOutcomeText(PhoneOutcome.Approved("סלון", PairingRole.FAMILY_REMOTE))
        assertTrue(approved.first.contains("סלון"))
        assertTrue(approved.second.contains("שלט משפחתי"))
        val rejected = phoneOutcomeText(PhoneOutcome.Rejected("סלון", PairingRole.FAMILY_REMOTE))
        assertTrue(rejected.second.contains("לא ניתנה הרשאה"))
        val cancelled = phoneOutcomeText(PhoneOutcome.Cancelled(PairingRole.FAMILY_REMOTE))
        assertTrue(cancelled.second.contains("לא ניתנה הרשאה"))
        val approvalExpired = phoneOutcomeText(
            PhoneOutcome.Expired(PhoneExpiryStage.Approval, PairingRole.FAMILY_REMOTE)
        )
        assertTrue(approvalExpired.first.contains("חלון האישור"))
        val closedConsumed = phoneOutcomeText(PhoneOutcome.Closed("consumed", PairingRole.FAMILY_REMOTE))
        assertTrue(closedConsumed.first.contains("אינו פעיל"))
        val failed = phoneOutcomeText(PhoneOutcome.Failed("הפעולה לא הושלמה."))
        assertEquals("הפעולה לא הושלמה.", failed.second)
    }

    @Test
    fun screenProvidesRtlDpadSingleFireAndNoSecretsInLogsOrSavedState() {
        val files = sourceFiles()
        assertTrue(files.isNotEmpty())
        val allSource = files.joinToString("\n") { it.readText() }
        assertFalse(allSource.contains("android.util.Log"))
        assertFalse(allSource.contains("println("))
        assertFalse(allSource.contains("rememberSaveable"))
        assertFalse(allSource.contains("SavedStateHandle"))
        assertFalse(allSource.contains("SharedPreferences"))
        assertTrue(allSource.contains("LayoutDirection.Rtl"))
        assertTrue(allSource.contains("onPreviewKeyEvent"))
        assertTrue(allSource.contains("repeatCount == 0"))
        assertFalse(allSource.contains("BasicTextField"))
        assertFalse(allSource.contains("TextField("))

        val controller = files.first { it.name == "PairingController.kt" }.readText()
        // No method accepts a physical/remote decision object; only local key
        // handling turns OK/Back into commands.
        assertFalse(Regex("""fun\s+\w+\s*\([^)]*PhysicalRemoteEvent""").containsMatchIn(controller))
        assertFalse(Regex("""fun\s+\w+\s*\([^)]*verificationNumber""").containsMatchIn(controller))
        assertTrue(controller.contains("PhysicalRemoteEvent.OK"))
        assertTrue(controller.contains("PhysicalRemoteEvent.BACK"))
    }

    @Test
    fun pairingKeyMappingCoversDpadOkAndBack() {
        assertEquals(PairingKey.Up, pairingKey(Key.DirectionUp))
        assertEquals(PairingKey.Down, pairingKey(Key.DirectionDown))
        assertEquals(PairingKey.Left, pairingKey(Key.DirectionLeft))
        assertEquals(PairingKey.Right, pairingKey(Key.DirectionRight))
        assertEquals(PairingKey.Ok, pairingKey(Key.DirectionCenter))
        assertEquals(PairingKey.Ok, pairingKey(Key.Enter))
        assertEquals(PairingKey.Ok, pairingKey(Key.NumPadEnter))
        assertEquals(PairingKey.Back, pairingKey(Key.Back))
        assertEquals(PairingKey.Back, pairingKey(Key.Escape))
        assertNull(pairingKey(Key.Spacebar))
    }

    private fun sourceFiles(): List<File> {
        val candidates = listOf(
            File("src/main/java/io/github/davidrotner/masach/ui/pairing"),
            File("app/src/main/java/io/github/davidrotner/masach/ui/pairing"),
        )
        val dir = candidates.firstOrNull { it.isDirectory } ?: error("pairing source dir not found")
        return dir.listFiles { file -> file.isFile && file.extension == "kt" }?.toList().orEmpty()
    }
}
