package io.github.davidrotner.masach.remote.commands

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFieldTypingTest {
    private class RecordingFieldPort : LocalFieldControlPort {
        val calls = ArrayList<String>()
        var result = true
        override fun applyText(fieldToken: LocalFieldToken, focusId: String, text: String): Boolean {
            calls += "${fieldToken.wire}|$focusId|$text"
            return result
        }
    }

    private fun fieldHost(
        focusId: String = "fld_synthetic_0001",
        foreground: ForegroundState = ForegroundState.HOME,
        remote: RemoteControlStatus = RemoteControlStatus.ACTIVE,
        approval: LocalApprovalState = LocalApprovalState.inactive(),
    ): HostState = HostState(
        foreground = foreground,
        remote = remote,
        localApproval = approval,
        approvedPackages = setOf(APPROVED_PACKAGE),
        roomName = "סלון",
        localField = if (foreground == ForegroundState.HOME && remote == RemoteControlStatus.ACTIVE && !approval.active) {
            LocalFieldFocus(LocalFieldToken.NICKNAME, focusId)
        } else {
            null
        },
    )

    private fun enabledPolicy() = LocalFieldTypingPolicy(
        actionSupported = true,
        supported = true,
        fieldTokens = setOf(LocalFieldToken.NICKNAME),
        maxTextLength = 32,
    )

    private fun fieldCommand(
        sequence: Int,
        requestId: String,
        focusId: String = "fld_synthetic_0001",
        text: String = "כינוי בדיקה",
        token: LocalFieldToken = LocalFieldToken.NICKNAME,
        role: CommandRole = CommandRole.ROOM_OWNER,
        grantId: String = OWNER_GRANT_ID,
    ): ServerMessage.Command = ServerMessage.Command(
        connectionId = CONNECTION_ID,
        targetInstanceId = INSTANCE_ID,
        requestId = requestId,
        sequence = sequence,
        issuedAt = T0,
        expiresAt = CLICK_DEADLINE,
        role = role,
        grantId = grantId,
        action = CommandAction.FIELD_TYPE,
        params = CommandParams.FieldType(token, focusId, text),
    )

    @Test
    fun contractFixturesParseAndInvalidFixturesRejectClosedGrammar() {
        val ws = CommandWireParser.parseServerMessage(
            contractFixture("valid/ws-server-command-field-type.json"),
        ) as ServerMessage.Command
        assertEquals(CommandAction.FIELD_TYPE, ws.action)
        assertEquals(CommandRole.ROOM_OWNER, ws.role)
        val params = ws.params as CommandParams.FieldType
        assertEquals(LocalFieldToken.NICKNAME, params.fieldToken)
        assertEquals("fld_synthetic_0001", params.focusId)
        assertEquals("כינוי בדיקה", params.forDispatch())
        assertFalse(params.toString().contains("כינוי"))
        assertFalse(ws.toString().contains("כינוי"))

        val http = CommandWireParser.parseCommandRequest(
            contractFixture("valid/command-request-field-type.json"),
        )
        assertEquals(CommandAction.FIELD_TYPE, http.action)
        assertEquals("כינוי בדיקה", (http.params as CommandParams.FieldType).forDispatch())

        for (name in listOf(
            "invalid/command-request-field-type-bad-token.json",
            "invalid/command-request-field-type-control-char.json",
            "invalid/command-request-field-type-extra-param.json",
        )) {
            val error = assertThrows(CommandParseException::class.java) {
                CommandWireParser.parseCommandRequest(contractFixture(name))
            }
            assertEquals(CommandParseFailure.INVALID_PARAMS, error.reason)
            assertFalse(error.toString().contains("secret"))
        }
        val tooLong = assertThrows(CommandParseException::class.java) {
            CommandWireParser.parseServerMessage(
                contractFixture("invalid/ws-server-command-field-type-too-long-expiry.json"),
            )
        }
        assertEquals(CommandParseFailure.EXPIRY_TOO_LONG, tooLong.reason)

        // Family envelope is syntactically parsed then rejected by the gate,
        // never dispatched to the draft port.
        val familyFixture = CommandWireParser.parseServerMessage(
            contractFixture("invalid/ws-server-command-field-type-family-role.json"),
        ) as ServerMessage.Command
        assertEquals(CommandRole.FAMILY_REMOTE, familyFixture.role)
        val ports = TestPorts()
        val fieldPort = RecordingFieldPort()
        val gate = CommandGate(
            config = CommandGateConfig(localFieldTyping = enabledPolicy()),
            ports = ports.toCommandPorts().copy(localField = fieldPort),
            instanceId = INSTANCE_ID,
            role = CommandRole.ROOM_OWNER,
            connectionId = CONNECTION_ID,
            initialState = fieldHost(),
        )
        val family = fieldCommand(
            sequence = 1,
            requestId = "req_synthetic_field_family",
            role = CommandRole.FAMILY_REMOTE,
        )
        val decision = gate.handle(family, T0.plusMillis(100)) as GateDecision.Command
        assertEquals(CommandRejectionCode.FIELD_NOT_SUPPORTED, decision.terminal.rejection?.code)
        assertTrue(fieldPort.calls.isEmpty())

        // Cancel reason extension parses closed.
        val cancel = contractFixture("valid/ws-server-command-cancel.json")
            .replace("\"reason\": \"local_approval_modal\"", "\"reason\": \"field_blurred\"")
        val parsedCancel = CommandWireParser.parseServerMessage(cancel) as ServerMessage.Cancel
        assertEquals(CommandCancelReason.FIELD_BLURRED, parsedCancel.reason)

        // Closed parser rejects empty/invalid surrogate and >32 code point text.
        for (badText in listOf("א".repeat(33), "a\u007fb", "a\u0000b", "\uD800")) {
            assertFalse(CommandContract.isValidLocalFieldText(badText))
        }
        assertTrue(CommandContract.isValidLocalFieldText(""))
        assertTrue(CommandContract.isValidLocalFieldText("😀".repeat(32)))
        assertFalse(CommandContract.isValidLocalFieldText("😀".repeat(33)))
    }

    @Test
    fun ownerFieldTypeReplacesOnlyBoundFocusAndDedupesWithoutKeepingTextInTerminal() {
        val ports = TestPorts()
        val fieldPort = RecordingFieldPort()
        val gate = CommandGate(
            config = CommandGateConfig(localFieldTyping = enabledPolicy()),
            ports = ports.toCommandPorts().copy(localField = fieldPort),
            instanceId = INSTANCE_ID,
            role = CommandRole.ROOM_OWNER,
            connectionId = CONNECTION_ID,
            initialState = fieldHost(),
        )
        val now = T0.plusMillis(100)
        val applied = (gate.handle(fieldCommand(1, "req_field_apply_0001"), now) as GateDecision.Command).terminal
        assertEquals(TerminalStatus.APPLIED, applied.status)
        assertEquals(CommandOutcome.FIELD_TYPED, applied.result?.outcome)
        assertNull(applied.result?.disposition)
        assertEquals(false, applied.result?.handedOff)
        assertNull(applied.rejection)
        assertEquals(listOf("nickname|fld_synthetic_0001|כינוי בדיקה"), fieldPort.calls)
        assertFalse(applied.toString().contains("כינוי"))

        // Duplicate same requestId+payload returns cached applied without reapply.
        val duplicate = (gate.handle(
            fieldCommand(1, "req_field_apply_0001"),
            now.plusMillis(50),
        ) as GateDecision.Command).terminal
        assertTrue(duplicate.duplicate)
        assertEquals(TerminalStatus.APPLIED, duplicate.status)
        assertEquals(1, fieldPort.calls.size)

        // Same requestId with different text is a payload conflict, no execution.
        val conflict = gate.handle(
            fieldCommand(1, "req_field_apply_0001", text = "אחר"),
            now.plusMillis(60),
        )
        assertEquals(GateDecision.DuplicateConflict("req_field_apply_0001"), conflict)
        assertEquals(1, fieldPort.calls.size)

        // Empty replacement is a valid clear.
        val cleared = (gate.handle(
            fieldCommand(2, "req_field_apply_0002", text = ""),
            now.plusMillis(100),
        ) as GateDecision.Command).terminal
        assertEquals(TerminalStatus.APPLIED, cleared.status)
        assertTrue(fieldPort.calls.last().endsWith("|"))

        // Stale focus rejects field_not_active without touching the port.
        val stale = (gate.handle(
            fieldCommand(3, "req_field_apply_0003", focusId = "fld_stale_00000001"),
            now.plusMillis(150),
        ) as GateDecision.Command).terminal
        assertEquals(TerminalStatus.REJECTED, stale.status)
        assertEquals(CommandRejectionCode.FIELD_NOT_ACTIVE, stale.rejection?.code)
        assertTrue(stale.rejection?.retryable == true)
        assertEquals(2, fieldPort.calls.size)

        // Blurred state (no localField) rejects without touching port.
        gate.updateHostState(HostState(approvedPackages = setOf(APPROVED_PACKAGE)))
        val blurred = (gate.handle(
            fieldCommand(4, "req_field_apply_0004"),
            now.plusMillis(200),
        ) as GateDecision.Command).terminal
        assertEquals(CommandRejectionCode.FIELD_NOT_ACTIVE, blurred.rejection?.code)
        assertEquals(2, fieldPort.calls.size)

        // Approval modal blocks with field_not_active.
        val modalHost = HostState(
            foreground = ForegroundState.APPROVAL_MODAL,
            remote = RemoteControlStatus.APPROVAL_MODAL,
            localApproval = LocalApprovalState.active(LocalApprovalKind.SCREENSHOT),
        )
        gate.updateHostState(modalHost)
        val modal = (gate.handle(
            fieldCommand(5, "req_field_apply_0005"),
            now.plusMillis(250),
        ) as GateDecision.Command).terminal
        assertEquals(CommandRejectionCode.FIELD_NOT_ACTIVE, modal.rejection?.code)
        assertEquals(2, fieldPort.calls.size)
    }

    @Test
    fun capabilityAndPortFailuresFailClosed() {
        val ports = TestPorts()
        val fieldPort = RecordingFieldPort()
        val disabled = CommandGate(
            config = CommandGateConfig(),
            ports = ports.toCommandPorts().copy(localField = fieldPort),
            instanceId = INSTANCE_ID,
            role = CommandRole.ROOM_OWNER,
            connectionId = CONNECTION_ID,
            initialState = fieldHost(),
        )
        val unsupported = (disabled.handle(
            fieldCommand(1, "req_field_disabled_001"),
            T0.plusMillis(100),
        ) as GateDecision.Command).terminal
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, unsupported.rejection?.code)
        assertTrue(fieldPort.calls.isEmpty())
        assertEquals(0, ports.home.calls.size)

        // Advertised capability but port refuses current focus -> field_not_active.
        fieldPort.result = false
        val enabled = CommandGate(
            config = CommandGateConfig(localFieldTyping = enabledPolicy()),
            ports = ports.toCommandPorts().copy(localField = fieldPort),
            instanceId = INSTANCE_ID,
            role = CommandRole.ROOM_OWNER,
            connectionId = CONNECTION_ID,
            initialState = fieldHost(),
        )
        val refused = (enabled.handle(
            fieldCommand(1, "req_field_refused_001"),
            T0.plusMillis(100),
        ) as GateDecision.Command).terminal
        assertEquals(CommandRejectionCode.FIELD_NOT_ACTIVE, refused.rejection?.code)
        assertEquals(1, fieldPort.calls.size)

        // Another command during active local field cannot touch Home actions.
        val nav = enabled.handle(
            navCommand(2, "req_field_nav_0002"),
            T0.plusMillis(150),
        ) as GateDecision.Command
        assertEquals(CommandRejectionCode.CONTROL_PAUSED, nav.terminal.rejection?.code)
        assertTrue(ports.home.calls.isEmpty())
    }
}
