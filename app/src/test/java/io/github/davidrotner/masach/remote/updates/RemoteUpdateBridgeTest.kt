package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.GateDecision
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.PlaybackSnapshot
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.UpdateAction
import io.github.davidrotner.masach.remote.commands.UpdateCommandPort
import io.github.davidrotner.masach.remote.commands.UpdateMode as WireUpdateMode
import io.github.davidrotner.masach.remote.commands.UpdatePortResult
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandRejection
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateOperationKind
import io.github.davidrotner.masach.update.engine.UpdateState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteUpdateBridgeTest {
    private fun bridge(engine: RemoteUpdateEngine, gate: io.github.davidrotner.masach.remote.commands.CommandGate) =
        RemoteUpdateBridge(testIdentity(), engine, gate)

    private fun inboundResult(outcome: RemoteUpdateInboundOutcome): RemoteUpdateInboundOutcome.Result {
        assertTrue("expected Result, got $outcome", outcome is RemoteUpdateInboundOutcome.Result)
        return outcome as RemoteUpdateInboundOutcome.Result
    }

    private fun stateEncoded(outcome: RemoteUpdateStateOutcome): RemoteUpdateStateOutcome.Encoded {
        assertTrue("expected Encoded, got $outcome", outcome is RemoteUpdateStateOutcome.Encoded)
        return outcome as RemoteUpdateStateOutcome.Encoded
    }

    @Test
    fun contractOwnerFixturesDispatchThroughSharedGateToOnlyAllowedOwnerPhoneOperations() {
        val engine = RecordingRemoteUpdateEngine()
        val gate = testGate(engine)
        val bridge = bridge(engine, gate)

        val check = inboundResult(
            bridge.handleServerFrame(
                fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                ownerSession(),
                TEST_NOW,
            ),
        )
        assertEquals(TEST_T0.plusSeconds(1), check.terminal.completedAt)
        assertEquals(UpdateAction.CHECK, check.terminal.action)
        assertEquals(1, check.terminal.sequence)
        assertFalse(check.terminal.duplicate)
        assertEquals(
            """{"type":"update.result","protocolVersion":"1.0","deviceId":"dev_synthetic_living",""" +
                """"instanceId":"instance_synthetic_0001","requestId":"req_synthetic_upd_0001",""" +
                """"sequence":1,"action":"check","status":"applied",""" +
                """"completedAt":"2026-12-16T10:00:01Z","duplicate":false,"rejection":null}""",
            check.message,
        )
        assertEquals(2, gate.expectedSequence)

        val setMode = inboundResult(
            bridge.handleServerFrame(
                fixtureUpdateCommand("ws-server-update-command-setmode.json", sequence = 2),
                ownerSession(),
                TEST_NOW,
            ),
        )
        assertEquals(UpdateAction.SET_MODE, setMode.terminal.action)
        assertEquals(2, setMode.terminal.sequence)
        assertTrue(setMode.message.contains("\"action\":\"setMode\""))
        assertTrue(setMode.message.contains("\"status\":\"applied\""))

        val download = inboundResult(
            bridge.handleServerFrame(
                requestDownloadCommandJson(sequence = 3),
                ownerSession(),
                TEST_NOW,
            ),
        )
        assertEquals(UpdateAction.REQUEST_DOWNLOAD, download.terminal.action)
        assertEquals(3, download.terminal.sequence)
        assertEquals(
            listOf("check", "setMode:AUTO_DOWNLOAD", "requestDownload"),
            engine.calls,
        )
        assertEquals(listOf(UpdateMode.AUTO_DOWNLOAD), engine.scheduledModes)
        assertEquals(4, gate.expectedSequence)
    }

    @Test
    fun unauthorizedInactiveExpiredOrMismatchedSessionsNeverTouchGateOrEngine() {
        data class Case(val session: RemoteUpdateSession, val expected: UpdateSessionRejection)

        val cases = listOf(
            Case(ownerSession(role = CommandRole.FAMILY_REMOTE), UpdateSessionRejection.NOT_ROOM_OWNER),
            Case(ownerSession(role = CommandRole.GUEST_SHARE), UpdateSessionRejection.NOT_ROOM_OWNER),
            Case(ownerSession(authenticated = false), UpdateSessionRejection.UNAUTHENTICATED),
            Case(ownerSession(active = false), UpdateSessionRejection.INACTIVE),
            Case(ownerSession(expiresAt = TEST_NOW), UpdateSessionRejection.SESSION_EXPIRED),
            Case(ownerSession(deviceId = "dev_synthetic_other"), UpdateSessionRejection.DEVICE_MISMATCH),
            Case(ownerSession(roomId = "room_synthetic_other"), UpdateSessionRejection.ROOM_MISMATCH),
            Case(ownerSession(connectionId = "bad"), UpdateSessionRejection.INVALID_SESSION),
        )
        for (case in cases) {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(engine)
            val bridge = bridge(engine, gate)
            val outcome = bridge.handleServerFrame(
                fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                case.session,
                TEST_NOW,
            )
            assertEquals(
                RemoteUpdateInboundOutcome.SessionRejected(case.expected),
                outcome,
            )
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, gate.expectedSequence)
            assertEquals(0, gate.trackedRequestCount)

            val stateOutcome = bridge.encodeUpdateState(case.session, TEST_NOW)
            assertEquals(RemoteUpdateStateOutcome.SessionRejected(case.expected), stateOutcome)
        }
    }

    @Test
    fun staleInstanceOrConnectionIsRejectedBySharedGateWithoutDispatchOrSequenceAdvance() {
        for (
        frame in listOf(
            fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1)
                .replace(TEST_INSTANCE_ID, "instance_synthetic_other"),
            fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1)
                .replace(TEST_CONNECTION_ID, "conn_synthetic_other"),
        )
        ) {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(engine)
            val bridge = bridge(engine, gate)
            val result = inboundResult(
                bridge.handleServerFrame(frame, ownerSession(), TEST_NOW),
            )
            assertEquals(
                UpdateRejectionCode.STALE_INSTANCE,
                result.terminal.rejection?.code,
            )
            assertEquals(false, result.terminal.rejection?.retryable)
            assertTrue(result.message.contains("\"code\":\"stale_instance\""))
            assertTrue(result.message.contains("\"retryable\":false"))
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, gate.expectedSequence)
            assertEquals(0, gate.trackedRequestCount)
        }
    }

    @Test
    fun expiryModalAndForegroundGuardsRejectBeforeEngineDispatch() {
        // Expiry at the exact deadline.
        run {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(engine)
            val result = inboundResult(
                bridge(engine, gate).handleServerFrame(
                    fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                    ownerSession(),
                    TEST_UPDATE_DEADLINE,
                ),
            )
            assertEquals(UpdateRejectionCode.EXPIRED, result.terminal.rejection?.code)
            assertFalse(result.terminal.rejection!!.retryable)
            assertTrue(engine.calls.isEmpty())
            assertEquals(2, gate.expectedSequence)
        }

        // Local approval modal active (update install approval on TV).
        run {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(engine)
            gate.onLocalApprovalModalOpened(LocalApprovalKind.UPDATE_INSTALL, TEST_NOW)
            val result = inboundResult(
                bridge(engine, gate).handleServerFrame(
                    fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                    ownerSession(),
                    TEST_NOW,
                ),
            )
            assertEquals(
                UpdateRejectionCode.APPROVAL_MODAL_ACTIVE,
                result.terminal.rejection?.code,
            )
            assertEquals(true, result.terminal.rejection?.retryable)
            assertTrue(engine.calls.isEmpty())
            assertEquals(2, gate.expectedSequence)
        }

        // Host snapshot with another app foreground / paused control.
        run {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(
                engine = engine,
                host = HostState(
                    foreground = ForegroundState.EXTERNAL_APP,
                    remote = RemoteControlStatus.PAUSED,
                    approvedPackages = emptySet(),
                    roomName = "סלון לדוגמה",
                ),
            )
            val result = inboundResult(
                bridge(engine, gate).handleServerFrame(
                    fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                    ownerSession(),
                    TEST_NOW,
                ),
            )
            assertEquals(UpdateRejectionCode.CONTROL_PAUSED, result.terminal.rejection?.code)
            assertEquals(true, result.terminal.rejection?.retryable)
            assertTrue(engine.calls.isEmpty())
            assertEquals(2, gate.expectedSequence)
        }

        // Host approval modal snapshot also blocks.
        run {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(
                engine = engine,
                host = HostState(
                    foreground = ForegroundState.APPROVAL_MODAL,
                    remote = RemoteControlStatus.APPROVAL_MODAL,
                    localApproval = LocalApprovalState.active(LocalApprovalKind.PAIRING),
                    approvedPackages = emptySet(),
                    roomName = "סלון לדוגמה",
                ),
            )
            val result = inboundResult(
                bridge(engine, gate).handleServerFrame(
                    fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                    ownerSession(),
                    TEST_NOW,
                ),
            )
            assertEquals(
                UpdateRejectionCode.APPROVAL_MODAL_ACTIVE,
                result.terminal.rejection?.code,
            )
            assertTrue(engine.calls.isEmpty())
        }
    }

    @Test
    fun duplicateRequestReplaysCachedResultAndPayloadConflictNeverRedispatches() {
        val engine = RecordingRemoteUpdateEngine()
        val gate = testGate(engine)
        val bridge = bridge(engine, gate)
        val checkFrame = fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1)

        val first = inboundResult(bridge.handleServerFrame(checkFrame, ownerSession(), TEST_NOW))
        assertFalse(first.terminal.duplicate)
        assertEquals(1, engine.calls.size)

        val duplicate = inboundResult(
            bridge.handleServerFrame(checkFrame, ownerSession(), TEST_NOW.plusSeconds(1)),
        )
        assertTrue(duplicate.terminal.duplicate)
        assertEquals(first.terminal.completedAt, duplicate.terminal.completedAt)
        assertEquals(TEST_T0.plusSeconds(1), duplicate.terminal.completedAt)
        assertTrue(duplicate.message.contains("\"duplicate\":true"))
        assertTrue(duplicate.message.contains("\"completedAt\":\"2026-12-16T10:00:01Z\""))
        assertEquals(1, engine.calls.size)
        assertEquals(2, gate.expectedSequence)
        assertEquals(1, gate.trackedRequestCount)

        val conflict = bridge.handleServerFrame(
            requestDownloadCommandJson(sequence = 2, requestId = "req_synthetic_upd_0001"),
            ownerSession(),
            TEST_NOW.plusSeconds(2),
        )
        assertEquals(
            RemoteUpdateInboundOutcome.DuplicateConflict("req_synthetic_upd_0001"),
            conflict,
        )
        assertEquals(1, engine.calls.size)
        assertEquals(2, gate.expectedSequence)
    }

    @Test
    fun normalCommandsAndUpdateCommandsShareOneSequenceAndDedupeNamespace() {
        val engine = RecordingRemoteUpdateEngine()
        val gate = testGate(engine)
        val bridge = bridge(engine, gate)

        val nav = gate.handle(contractFixture("valid/ws-server-command-nav.json"), TEST_NOW)
        assertTrue(nav is GateDecision.Command)
        assertEquals(2, gate.expectedSequence)
        val update = inboundResult(
            bridge.handleServerFrame(
                fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 2),
                ownerSession(),
                TEST_NOW,
            ),
        )
        assertEquals(2, update.terminal.sequence)
        assertEquals(1, engine.calls.size)
        assertEquals(3, gate.expectedSequence)
    }

    @Test
    fun unknownInstallAndBadParamFramesAreRejectedWithoutEngineOrGateMutation() {
        val frames = listOf(
            """{"type":"update.command","protocolVersion":"1.0","connectionId":"$TEST_CONNECTION_ID",""" +
                """"targetInstanceId":"$TEST_INSTANCE_ID","requestId":"req_synthetic_upd_install",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z",""" +
                """"expiresAt":"2026-12-16T10:00:05Z","role":"room_owner",""" +
                """"grantId":"grant_synthetic_owner_001","action":"install","params":{}}""",
            """{"type":"update.command","protocolVersion":"1.0","connectionId":"$TEST_CONNECTION_ID",""" +
                """"targetInstanceId":"$TEST_INSTANCE_ID","requestId":"req_synthetic_upd_unknown",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z",""" +
                """"expiresAt":"2026-12-16T10:00:05Z","role":"room_owner",""" +
                """"grantId":"grant_synthetic_owner_001","action":"reboot","params":{}}""",
            """{"type":"update.command","protocolVersion":"1.0","connectionId":"$TEST_CONNECTION_ID",""" +
                """"targetInstanceId":"$TEST_INSTANCE_ID","requestId":"req_synthetic_upd_params",""" +
                """"sequence":1,"issuedAt":"2026-12-16T10:00:00Z",""" +
                """"expiresAt":"2026-12-16T10:00:05Z","role":"room_owner",""" +
                """"grantId":"grant_synthetic_owner_001","action":"check","params":{"mode":"manual"}}""",
        )
        for (frame in frames) {
            val engine = RecordingRemoteUpdateEngine()
            val gate = testGate(engine)
            val outcome = bridge(engine, gate).handleServerFrame(frame, ownerSession(), TEST_NOW)
            assertTrue(outcome is RemoteUpdateInboundOutcome.Unparseable)
            assertTrue(engine.calls.isEmpty())
            assertEquals(1, gate.expectedSequence)
            assertEquals(0, gate.trackedRequestCount)
        }
        val installOutcome = bridge(
            RecordingRemoteUpdateEngine(),
            testGate(RecordingRemoteUpdateEngine()),
        ).handleServerFrame(frames.first(), ownerSession(), TEST_NOW)
        assertEquals(
            RemoteUpdateInboundOutcome.Unparseable(
                io.github.davidrotner.masach.remote.commands.CommandParseFailure.INVALID_ACTION,
            ),
            installOutcome,
        )
        assertEquals(
            setOf("check", "setMode", "requestDownload"),
            UpdateCommandPort::class.java.declaredMethods.map { it.name }.toSet(),
        )
    }

    @Test
    fun unavailableTrustFailsClosedForCommandsAndState() {
        val initialState = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            mode = UpdateMode.MANUAL,
            trustAnchorConfigured = false,
        )
        val engine = RecordingRemoteUpdateEngine(initialState)
        engine.checkResult = UpdateCommandResult.Rejected(UpdateCommandRejection.TrustAnchorUnavailable)
        val gate = testGate(engine)
        val bridge = bridge(engine, gate)

        val result = inboundResult(
            bridge.handleServerFrame(
                fixtureUpdateCommand("ws-server-update-command-check.json", sequence = 1),
                ownerSession(),
                TEST_NOW,
            ),
        )
        assertEquals(UpdateRejectionCode.NOT_SUPPORTED, result.terminal.rejection?.code)
        assertFalse(result.terminal.rejection!!.retryable)
        assertTrue(result.message.contains("\"code\":\"not_supported\""))
        assertEquals(1, engine.calls.size)

        engine.state.value = failedCheckState(UpdateEngineError.MissingTrustAnchor)
            .copy(trustAnchorConfigured = false)
            .copy(availableUpdate = syntheticAvailableUpdate())
        val encoded = stateEncoded(bridge.encodeUpdateState(ownerSession(), TEST_NOW))
        assertNull(encoded.state.availableUpdate)
        assertEquals(ContractDownloadStatus.NONE, encoded.state.download.status)
        assertEquals(ContractInstallStatus.IDLE, encoded.state.install.status)
        assertEquals(ContractVerificationStatus.UNVERIFIED, encoded.state.verification.status)
        assertEquals(ContractCheckStatus.FAILED, encoded.state.lastCheck.status)
        assertEquals(ContractUpdateErrorCode.NOT_SUPPORTED, encoded.state.lastCheck.errorCode)
        assertFalse(encoded.message.contains("SECRET"))
        assertFalse(encoded.message.contains("https://"))
        assertFalse(encoded.message.contains("/data/"))
        assertFalse(encoded.message.contains("\"verified\""))
    }

    @Test
    fun uninitializedEngineReportsUnavailableInsteadOfInventingState() {
        val engine = RecordingRemoteUpdateEngine(UpdateState())
        val gate = testGate(engine)
        val bridge = bridge(engine, gate)
        assertEquals(
            RemoteUpdateStateOutcome.Unavailable(UpdateStateUnavailableReason.NOT_INITIALIZED),
            bridge.encodeUpdateState(ownerSession(), TEST_NOW),
        )
        val badIdentity = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "not-semver",
        )
        engine.state.value = badIdentity
        assertEquals(
            RemoteUpdateStateOutcome.Unavailable(
                UpdateStateUnavailableReason.INSTALLED_VERSION_UNAVAILABLE,
            ),
            bridge.encodeUpdateState(ownerSession(), TEST_NOW),
        )
    }

    @Test
    fun engineRejectionsMapTruthfullyWithoutInstallOrLocalApprovalSurface() {
        val engine = RecordingRemoteUpdateEngine()
        val port = OwnerPhoneUpdateCommandPort(engine)

        engine.checkResult = UpdateCommandResult.Deduplicated("check-active", UpdateOperationKind.CHECK)
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY), port.check())

        engine.downloadResult = UpdateCommandResult.Deduplicated("dl-active", UpdateOperationKind.DOWNLOAD)
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY), port.requestDownload())

        engine.downloadResult = UpdateCommandResult.Rejected(UpdateCommandRejection.AlreadyDownloaded)
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.DOWNLOAD_NOT_NEEDED), port.requestDownload())

        engine.downloadResult = UpdateCommandResult.Rejected(UpdateCommandRejection.NoVerifiedUpdate)
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.DOWNLOAD_NOT_NEEDED), port.requestDownload())

        engine.checkResult = UpdateCommandResult.Rejected(UpdateCommandRejection.NotInitialized)
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_UNAVAILABLE), port.check())

        engine.checkResult = UpdateCommandResult.Rejected(
            UpdateCommandRejection.UnsupportedDeviceApi(27),
        )
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.NOT_SUPPORTED), port.check())

        engine.checkResult = UpdateCommandResult.Rejected(
            UpdateCommandRejection.OperationInProgress(UpdateOperationKind.DOWNLOAD, "dl"),
        )
        assertEquals(UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY), port.check())

        engine.setModeResult = UpdateCommandResult.Accepted("mode")
        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.MANUAL))
        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.CHECK_NOTIFY))
        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.CHECK_AUTO_DOWNLOAD))
        assertEquals(
            listOf(UpdateMode.MANUAL, UpdateMode.CHECK_AND_NOTIFY, UpdateMode.AUTO_DOWNLOAD),
            engine.scheduledModes,
        )

        val methods = RemoteUpdateEngine::class.java.declaredMethods.map { it.name }.toSet()
        for (forbidden in listOf("install", "approve", "permission", "localApproval", "cancel")) {
            assertFalse(methods.any { it.contains(forbidden, ignoreCase = true) })
        }
    }
}
