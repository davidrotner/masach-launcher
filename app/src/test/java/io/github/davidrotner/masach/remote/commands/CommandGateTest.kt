package io.github.davidrotner.masach.remote.commands

import java.time.Duration
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandGateTest {
    private fun commandDecision(decision: GateDecision): CommandTerminal =
        (decision as GateDecision.Command).terminal

    private fun updateDecision(decision: GateDecision): UpdateTerminal =
        (decision as GateDecision.Update).terminal

    @Test
    fun realServerCommandFixturesDispatchThroughTypedPortsAndSharedSequence() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(500)

        val nav = commandDecision(
            gate.handle(contractFixture("valid/ws-server-command-nav.json"), now),
        )
        assertEquals(TerminalStatus.APPLIED, nav.status)
        assertEquals(CommandOutcome.NAVIGATED, nav.result?.outcome)
        assertEquals(listOf("nav:nav.left"), ports.home.calls)

        val openApp = commandDecision(
            gate.handle(contractFixture("valid/ws-server-command-openapp.json"), now),
        )
        assertEquals(CommandOutcome.APP_LAUNCHED, openApp.result?.outcome)
        assertEquals("openApp:$APPROVED_PACKAGE", ports.home.calls.last())

        val ownerLink = commandDecision(
            gate.handle(contractFixture("valid/ws-server-command-openlink-owner.json"), now),
        )
        assertEquals(CommandOutcome.LINK_OPENED, ownerLink.result?.outcome)
        assertEquals(LinkDisposition.BUILT_IN_PLAYER_OPENING, ownerLink.result?.disposition)
        assertEquals(false, ownerLink.result?.handedOff)
        assertEquals(1, ports.link.requests.size)
        assertEquals(
            "https://media.example.com/videos/synthetic.mp4",
            ports.link.requests.single().link.forDispatch(),
        )

        // Fixture sequence 4 is the guest-physical link variant. Its
        // authenticated guest identity is used from the command envelope
        // regardless of any connection-level gate setting: it must open the
        // per-item physical approval modal, not dispatch or get owner policy.
        val guestFixture = contractFixture("valid/ws-server-command-openlink-guest.json")
        val guestParsed = CommandWireParser.parseServerMessage(guestFixture) as ServerMessage.Command
        assertEquals(CommandRole.GUEST_SHARE, guestParsed.role)
        assertTrue(CommandContract.isOpaqueId(guestParsed.grantId))
        val guestVariant = gate.handle(guestFixture, now)
        assertTrue(guestVariant is GateDecision.AwaitingApproval)
        assertEquals(1, ports.link.requests.size)
        assertEquals(1, ports.localApproval.prompts.size)
        val guestBack = commandDecision(
            gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK, now.plusMillis(1))!!,
        )
        assertEquals(TerminalStatus.REJECTED, guestBack.status)
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, guestBack.rejection?.code)
        assertEquals(1, ports.link.requests.size)

        val stop = commandDecision(
            gate.handle(contractFixture("valid/ws-server-command-stop.json"), now.plusMillis(2)),
        )
        assertEquals(CommandOutcome.PLAYBACK_STOPPED, stop.result?.outcome)
        assertEquals(1, ports.player.calls)
        assertEquals(6, gate.expectedSequence)
        assertEquals(5, gate.lastCompleted)
        assertEquals(5, gate.lastApplied)
    }

    @Test
    fun outOfOrderFutureOrMissingSequenceIsRejectedWithoutDispatchOrAdvancement() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)

        val future = commandDecision(gate.handle(navCommand(sequence = 2, requestId = "req_synthetic_gate_0002"), now))
        assertEquals(TerminalStatus.REJECTED, future.status)
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, future.rejection?.code)
        assertEquals(0, ports.home.calls.size)
        assertEquals(1, gate.expectedSequence)
        assertEquals(0, gate.trackedRequestCount)

        val first = commandDecision(gate.handle(navCommand(sequence = 1, requestId = "req_synthetic_gate_0001"), now))
        assertEquals(TerminalStatus.APPLIED, first.status)
        assertEquals(2, gate.expectedSequence)

        // A previously rejected future requestId was not cached and can now be
        // applied once its sequence is expected.
        val second = commandDecision(gate.handle(navCommand(sequence = 2, requestId = "req_synthetic_gate_0002"), now))
        assertEquals(TerminalStatus.APPLIED, second.status)
        assertEquals(3, gate.expectedSequence)

        val gap = commandDecision(gate.handle(navCommand(sequence = 5, requestId = "req_synthetic_gate_0005"), now))
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, gap.rejection?.code)
        assertEquals(3, gate.expectedSequence)
        assertEquals(2, ports.home.calls.size)
    }

    @Test
    fun wrongConnectionOrStaleInstanceIsRejectedWithoutStateMutation() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)

        val wrongConnection = commandDecision(
            gate.handle(
                navCommand(1, "req_synthetic_gate_conn", connectionId = "conn_synthetic_other"),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.STALE_INSTANCE, wrongConnection.rejection?.code)

        val wrongInstance = commandDecision(
            gate.handle(
                navCommand(1, "req_synthetic_gate_inst", instanceId = "instance_synthetic_other"),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.STALE_INSTANCE, wrongInstance.rejection?.code)
        assertEquals(1, gate.expectedSequence)
        assertEquals(0, gate.trackedRequestCount)
        assertEquals(0, ports.home.calls.size)

        val cancelWrongConnection = gate.handle(
            cancelCommand(1, "req_synthetic_gate_conn", connectionId = "conn_synthetic_other"),
            now,
        )
        assertEquals(GateDecision.Ignored, cancelWrongConnection)
    }

    @Test
    fun expiredClickLinkAndUpdateCommandsAreRejectedAtDeadline() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val clickExpired = commandDecision(
            gate.handle(navCommand(1, "req_synthetic_exp_click"), CLICK_DEADLINE),
        )
        assertEquals(TerminalStatus.REJECTED, clickExpired.status)
        assertEquals(CommandRejectionCode.EXPIRED, clickExpired.rejection?.code)
        assertEquals(0, ports.home.calls.size)
        assertEquals(2, gate.expectedSequence)

        // Duplicate lookup precedes expiry/sequence and returns the cached terminal.
        val duplicate = commandDecision(
            gate.handle(navCommand(1, "req_synthetic_exp_click"), CLICK_DEADLINE.plusMillis(1)),
        )
        assertTrue(duplicate.duplicate)
        assertEquals(CommandRejectionCode.EXPIRED, duplicate.rejection?.code)
        assertEquals(0, ports.home.calls.size)

        val linkExpired = commandDecision(
            gate.handle(
                openLinkCommand(2, "req_synthetic_exp_link"),
                LINK_DEADLINE,
            ),
        )
        assertEquals(CommandRejectionCode.EXPIRED, linkExpired.rejection?.code)
        assertEquals(0, ports.link.requests.size)

        val updatePorts = TestPorts()
        val updateGate = testGate(ports = updatePorts)
        val updateExpired = updateDecision(
            updateGate.handle(updateCheckCommand(1, "req_synthetic_exp_upd"), UPDATE_DEADLINE),
        )
        assertEquals(UpdateRejectionCode.EXPIRED, updateExpired.rejection?.code)
        assertEquals(0, updatePorts.update.calls.size)
    }

    @Test
    fun requestIdDedupeLastsTenMinutesDetectsPayloadConflictAndIsBoundedByCapacity() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val acceptedAt = T0.plusMillis(100)
        val original = commandDecision(
            gate.handle(navCommand(1, "req_synthetic_dedupe_01"), acceptedAt),
        )
        assertEquals(TerminalStatus.APPLIED, original.status)
        assertEquals(1, ports.home.calls.size)

        val duplicate = commandDecision(
            gate.handle(navCommand(1, "req_synthetic_dedupe_01"), acceptedAt.plusMillis(1)),
        )
        assertTrue(duplicate.duplicate)
        assertEquals(TerminalStatus.APPLIED, duplicate.status)
        assertEquals(original.result, duplicate.result)
        assertEquals(1, ports.home.calls.size)
        assertEquals(2, gate.expectedSequence)

        val conflict = gate.handle(
            navCommand(
                1,
                "req_synthetic_dedupe_01",
                action = CommandAction.SELECT,
            ),
            acceptedAt.plusMillis(2),
        )
        assertEquals(GateDecision.DuplicateConflict("req_synthetic_dedupe_01"), conflict)
        assertEquals(1, ports.home.calls.size)
        assertEquals(2, gate.expectedSequence)

        val justInsideWindow = commandDecision(
            gate.handle(
                navCommand(1, "req_synthetic_dedupe_01"),
                acceptedAt.plus(Duration.ofSeconds(600)).minusMillis(1),
            ),
        )
        assertTrue(justInsideWindow.duplicate)
        assertEquals(1, ports.home.calls.size)

        val afterWindow = commandDecision(
            gate.handle(
                navCommand(1, "req_synthetic_dedupe_01"),
                acceptedAt.plus(Duration.ofSeconds(600)),
            ),
        )
        assertFalse(afterWindow.duplicate)
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, afterWindow.rejection?.code)
        assertEquals(1, ports.home.calls.size)

        val boundedPorts = TestPorts()
        val boundedGate = testGate(
            ports = boundedPorts,
            config = CommandGateConfig(maxDedupeEntries = 2),
        )
        commandDecision(boundedGate.handle(navCommand(1, "req_synthetic_bound_a_01"), acceptedAt))
        commandDecision(boundedGate.handle(navCommand(2, "req_synthetic_bound_b_02"), acceptedAt.plusMillis(1)))
        commandDecision(boundedGate.handle(navCommand(3, "req_synthetic_bound_c_03"), acceptedAt.plusMillis(2)))
        assertEquals(2, boundedGate.trackedRequestCount)
        assertEquals(3, boundedPorts.home.calls.size)

        val latestDuplicate = commandDecision(
            boundedGate.handle(navCommand(3, "req_synthetic_bound_c_03"), acceptedAt.plusMillis(3)),
        )
        assertTrue(latestDuplicate.duplicate)
        val evicted = commandDecision(
            boundedGate.handle(navCommand(1, "req_synthetic_bound_a_01"), acceptedAt.plusMillis(4)),
        )
        assertFalse(evicted.duplicate)
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, evicted.rejection?.code)
        assertEquals(3, boundedPorts.home.calls.size)
        assertEquals(2, boundedGate.trackedRequestCount)
    }

    @Test
    fun externalNavigationIsOwnerOnlyAndNeverDispatchesToHome() {
        val ports = TestPorts()
        val external = HostState(foreground = ForegroundState.EXTERNAL_APP, remote = RemoteControlStatus.ACTIVE)
        val gate = testGate(ports = ports, host = external)
        val now = T0.plusMillis(100)
        val nav = navCommand(1)
        assertTrue(CommandDispatchPolicy.checkCommand(nav, CommandRole.FAMILY_REMOTE, external) is PolicyDecision.Reject)
        assertEquals(CommandOutcome.NAVIGATED, commandDecision(gate.handle(nav, now)).result?.outcome)
        assertEquals(listOf("external:nav.left"), ports.home.calls)
    }

    @Test
    fun foregroundAppPausedControlPausedAndEndedGuards() {
        val ports = TestPorts()
        val pausedExternal = HostState(
            foreground = ForegroundState.EXTERNAL_APP,
            remote = RemoteControlStatus.PAUSED,
            playback = PlaybackSnapshot.IDLE,
            approvedPackages = setOf(APPROVED_PACKAGE),
        )
        val gate = testGate(ports = ports, host = pausedExternal)
        val now = T0.plusMillis(100)

        val navRejected = commandDecision(gate.handle(navCommand(1, "req_synthetic_pause_nav"), now))
        assertEquals(CommandRejectionCode.NOT_FOREGROUND, navRejected.rejection?.code)
        assertEquals(0, ports.home.calls.size)

        val updateRejected = updateDecision(
            gate.handle(updateCheckCommand(2, "req_synthetic_pause_upd"), now),
        )
        assertEquals(UpdateRejectionCode.CONTROL_PAUSED, updateRejected.rejection?.code)
        assertEquals(0, ports.update.calls.size)

        // stopPlayback stays available while another app is foreground.
        val stopApplied = commandDecision(
            gate.handle(navCommand(3, "req_synthetic_pause_stop", action = CommandAction.STOP_PLAYBACK), now),
        )
        assertEquals(CommandOutcome.PLAYBACK_STOPPED, stopApplied.result?.outcome)
        assertEquals(1, ports.player.calls)

        ports.player.result = StopPlaybackResult.NotControllable
        val stopHandoff = commandDecision(
            gate.handle(
                navCommand(4, "req_synthetic_pause_stop2", action = CommandAction.STOP_PLAYBACK),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.HANDOFF_NOT_CONTROLLABLE, stopHandoff.rejection?.code)

        val pausedHomeGate = testGate(
            ports = TestPorts(),
            host = HostState(
                foreground = ForegroundState.HOME,
                remote = RemoteControlStatus.PAUSED,
                approvedPackages = setOf(APPROVED_PACKAGE),
            ),
        )
        val pausedHome = commandDecision(pausedHomeGate.handle(navCommand(1, "req_synthetic_paused_home"), now))
        assertEquals(CommandRejectionCode.CONTROL_PAUSED, pausedHome.rejection?.code)

        val endedGate = testGate(
            ports = TestPorts(),
            host = HostState(
                foreground = ForegroundState.HOME,
                remote = RemoteControlStatus.ENDED,
                approvedPackages = setOf(APPROVED_PACKAGE),
            ),
        )
        val ended = commandDecision(endedGate.handle(navCommand(1, "req_synthetic_ended_nav"), now))
        assertEquals(CommandRejectionCode.CONTROL_PAUSED, ended.rejection?.code)
    }

    @Test
    fun localApprovalModalBlocksNetworkControlButAllowsStopPlayback() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)

        val opened = gate.onLocalApprovalModalOpened(LocalApprovalKind.PAIRING, now)
        assertTrue(opened.opened)
        assertTrue(opened.cleared.isEmpty())

        val blocked = commandDecision(gate.handle(navCommand(1, "req_synthetic_modal_nav"), now))
        assertEquals(CommandRejectionCode.APPROVAL_MODAL_ACTIVE, blocked.rejection?.code)
        assertEquals(0, ports.home.calls.size)

        val stop = commandDecision(
            gate.handle(navCommand(2, "req_synthetic_modal_stop", action = CommandAction.STOP_PLAYBACK), now),
        )
        assertEquals(TerminalStatus.APPLIED, stop.status)
        assertEquals(1, ports.player.calls)

        val updateBlocked = updateDecision(
            gate.handle(updateCheckCommand(3, "req_synthetic_modal_upd"), now),
        )
        assertEquals(UpdateRejectionCode.APPROVAL_MODAL_ACTIVE, updateBlocked.rejection?.code)
        assertEquals(0, ports.update.calls.size)

        // Host snapshot alone also blocks while the modal is active.
        gate.updateHostState(
            HostState(
                foreground = ForegroundState.APPROVAL_MODAL,
                remote = RemoteControlStatus.APPROVAL_MODAL,
                localApproval = LocalApprovalState.active(LocalApprovalKind.UPDATE_INSTALL),
                approvedPackages = setOf(APPROVED_PACKAGE),
                roomName = "סלון לדוגמה",
            ),
        )
        assertNull(gate.onLocalApprovalModalClosed(now.plusMillis(1)))
        val stillBlocked = commandDecision(gate.handle(navCommand(4, "req_synthetic_modal_host"), now.plusMillis(2)))
        assertEquals(CommandRejectionCode.APPROVAL_MODAL_ACTIVE, stillBlocked.rejection?.code)

        gate.updateHostState(defaultHost())
        val resumed = commandDecision(gate.handle(navCommand(5, "req_synthetic_modal_resume"), now.plusMillis(3)))
        assertEquals(TerminalStatus.APPLIED, resumed.status)
        assertEquals(1, ports.home.calls.size)
    }

    @Test
    fun openingAnotherLocalModalClearsPendingGuestApprovalAndQueue() {
        val ports = TestPorts()
        val gate = testGate(
            ports = ports,
            host = defaultHost(approvedPackages = emptySet(), roomName = "סלון לדוגמה"),
        )
        val now = T0.plusMillis(100)
        val pending = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_clear_001",
                approvalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now,
        )
        assertTrue(pending is GateDecision.AwaitingApproval)
        assertEquals(1, ports.localApproval.prompts.size)
        assertNotNull(gate.pendingApprovalRequestId)

        val opened = gate.onLocalApprovalModalOpened(LocalApprovalKind.PAIRING, now.plusMillis(1))
        assertEquals(1, opened.cleared.size)
        val cleared = opened.cleared.single()
        assertEquals("req_synthetic_clear_001", cleared.requestId)
        assertEquals(TerminalStatus.CANCELLED, cleared.status)
        assertNull(cleared.result)
        assertNull(cleared.rejection)
        assertNull(gate.pendingApprovalRequestId)
        assertTrue(ports.localApproval.dismissed.contains(LocalApprovalKind.GUEST_LINK))
        assertEquals(2, gate.expectedSequence)
        assertEquals(0, ports.link.requests.size)

        val blockedAfterClear = commandDecision(
            gate.handle(navCommand(2, "req_synthetic_clear_002"), now.plusMillis(2)),
        )
        assertEquals(CommandRejectionCode.APPROVAL_MODAL_ACTIVE, blockedAfterClear.rejection?.code)

        // Physical remote event has nothing pending after the modal replacement.
        assertNull(gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(3)))
        assertNull(gate.onLocalApprovalModalClosed(now.plusMillis(4)))
        val nextGuest = gate.handle(
            openLinkCommand(
                3,
                "req_synthetic_clear_003",
                approvalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(5),
        )
        assertTrue(nextGuest is GateDecision.AwaitingApproval)
    }

    @Test
    fun guestOpenLinkRequiresPhysicalRemoteOkBackAndBoundedExpiry() {
        val ports = TestPorts()
        val config = CommandGateConfig(localApprovalWindow = Duration.ofSeconds(30))
        val gate = testGate(
            ports = ports,
            host = defaultHost(approvedPackages = emptySet(), roomName = "סלון לדוגמה"),
            config = config,
        )
        val now = T0.plusMillis(100)
        val rawUrl = "https://media.example.com/videos/synthetic.mp4"

        val noApproval = commandDecision(
            gate.handle(
                openLinkCommand(
                    1,
                    "req_synthetic_guest_001",
                    approvalMode = LinkApprovalMode.NONE,
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.INVALID_PARAMS, noApproval.rejection?.code)
        assertEquals(0, ports.localApproval.prompts.size)

        val noControl = commandDecision(
            gate.handle(
                navCommand(
                    2,
                    "req_synthetic_guest_002",
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, noControl.rejection?.code)

        val guestLink = openLinkCommand(
            3,
            "req_synthetic_guest_003",
            approvalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM,
            role = CommandRole.GUEST_SHARE,
            grantId = GUEST_GRANT_ID,
        )
        val awaiting = gate.handle(guestLink, now.plusMillis(1)) as GateDecision.AwaitingApproval
        assertEquals("req_synthetic_guest_003", awaiting.requestId)
        assertFalse(awaiting.duplicate)
        assertEquals(3, gate.expectedSequence)
        assertEquals(1, ports.localApproval.prompts.size)
        assertEquals(0, ports.link.requests.size)
        assertNotNull(gate.pendingApprovalRequestId)

        val duplicatePending = gate.handle(guestLink, now.plusMillis(2)) as GateDecision.AwaitingApproval
        assertTrue(duplicatePending.duplicate)
        assertEquals(1, ports.localApproval.prompts.size)
        assertEquals(3, gate.expectedSequence)
        assertEquals(0, ports.link.requests.size)
    }

    @Test
    fun guestApprovalBackOkDuplicateExpiryAndFailureModes() {
        val ports = TestPorts()
        val config = CommandGateConfig(localApprovalWindow = Duration.ofSeconds(30))
        val gate = testGate(
            ports = ports,
            host = defaultHost(approvedPackages = emptySet(), roomName = "סלון לדוגמה"),
            config = config,
        )
        val now = T0.plusMillis(100)
        val physical = LinkApprovalMode.TV_PHYSICAL_PER_ITEM

        // Reject path.
        val first = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_guest_101",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now,
        )
        assertTrue(first is GateDecision.AwaitingApproval)
        val prompt = ports.localApproval.prompts.single()
        assertEquals("req_synthetic_guest_101", prompt.requestId)
        assertEquals("סלון לדוגמה", prompt.roomName)
        assertEquals(CommandRole.GUEST_SHARE, prompt.requesterRole)
        assertEquals(LinkMode.AUTO, prompt.openMode)
        assertEquals("https://media.example.com/videos/synthetic.mp4", prompt.link.forDispatch())
        assertFalse(prompt.toString().contains("https://"))

        val duplicatePending = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_guest_101",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(1),
        ) as GateDecision.AwaitingApproval
        assertTrue(duplicatePending.duplicate)
        assertEquals(1, ports.localApproval.prompts.size)

        val rejectedBack = commandDecision(gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK, now.plusMillis(2))!!)
        assertEquals(TerminalStatus.REJECTED, rejectedBack.status)
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, rejectedBack.rejection?.code)
        assertEquals(0, ports.link.requests.size)
        assertEquals(2, gate.expectedSequence)
        assertNull(gate.pendingApprovalRequestId)
        assertTrue(ports.localApproval.dismissed.contains(LocalApprovalKind.GUEST_LINK))

        // Approve path with external browser handoff disposition.
        ports.link.result = LinkOpenResult.Opened(LinkDisposition.EXTERNAL_BROWSER_HANDOFF, handedOff = true)
        val second = gate.handle(
            openLinkCommand(
                2,
                "req_synthetic_guest_102",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(3),
        )
        assertTrue(second is GateDecision.AwaitingApproval)
        val approved = commandDecision(gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(4))!!)
        assertEquals(TerminalStatus.APPLIED, approved.status)
        assertEquals(CommandOutcome.LINK_OPENED, approved.result?.outcome)
        assertEquals(LinkDisposition.EXTERNAL_BROWSER_HANDOFF, approved.result?.disposition)
        assertEquals(true, approved.result?.handedOff)
        assertEquals(1, ports.link.requests.size)
        assertFalse(ports.link.requests.single().toString().contains("https://"))
        assertEquals(3, gate.expectedSequence)
        assertEquals(2, gate.lastApplied)

        // Expiry path.
        val third = gate.handle(
            openLinkCommand(
                3,
                "req_synthetic_guest_103",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(5),
        )
        assertTrue(third is GateDecision.AwaitingApproval)
        val deadline = now.plusMillis(5) + Duration.ofSeconds(30)
        assertNull(gate.tick(deadline.minusMillis(1)))
        val expired = commandDecision(gate.tick(deadline)!!)
        assertEquals(CommandRejectionCode.APPROVAL_EXPIRED, expired.rejection?.code)
        assertEquals(1, ports.link.requests.size)
        assertEquals(4, gate.expectedSequence)

        // Modal cannot be shown.
        ports.localApproval.showResult = false
        val busy = commandDecision(
            gate.handle(
                openLinkCommand(
                    4,
                    "req_synthetic_guest_104",
                    approvalMode = physical,
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now.plusMillis(6),
            ),
        )
        assertEquals(CommandRejectionCode.DEVICE_BUSY, busy.rejection?.code)
        assertNull(gate.pendingApprovalRequestId)
        assertEquals(5, gate.expectedSequence)

        // Closing modal without physical decision rejects.
        ports.localApproval.showResult = true
        val fourth = gate.handle(
            openLinkCommand(
                5,
                "req_synthetic_guest_105",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(7),
        )
        assertTrue(fourth is GateDecision.AwaitingApproval)
        val dismissed = gate.onLocalApprovalModalClosed(now.plusMillis(8))
        assertNotNull(dismissed)
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, dismissed?.rejection?.code)
        assertEquals(6, gate.expectedSequence)
    }

    @Test
    fun ownerGuestAndFamilyPermissionsEnforceApprovalModesAndApprovedPackages() {
        val ownerPorts = TestPorts()
        val ownerGate = testGate(ports = ownerPorts)
        val now = T0.plusMillis(100)

        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(
                ownerGate.handle(
                    openLinkCommand(1, "req_synthetic_perm_own1", approvalMode = LinkApprovalMode.NONE),
                    now,
                ),
            ).status,
        )
        val ownerPhysical = commandDecision(
            ownerGate.handle(
                openLinkCommand(2, "req_synthetic_perm_own2", approvalMode = LinkApprovalMode.TV_PHYSICAL_PER_ITEM),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.INVALID_PARAMS, ownerPhysical.rejection?.code)
        assertEquals(0, ownerPorts.localApproval.prompts.size)

        val notApproved = commandDecision(
            ownerGate.handle(
                openAppCommand(3, "req_synthetic_perm_app3", packageId = "com.example.not.approved"),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.PACKAGE_NOT_AVAILABLE, notApproved.rejection?.code)
        assertEquals(0, ownerPorts.home.calls.count { it.startsWith("openApp:") })

        ownerPorts.home.openAppResult = false
        val launchFailed = commandDecision(ownerGate.handle(openAppCommand(4, "req_synthetic_perm_app4"), now))
        assertEquals(CommandRejectionCode.PACKAGE_NOT_AVAILABLE, launchFailed.rejection?.code)

        val familyPorts = TestPorts()
        val familyGate = testGate(ports = familyPorts, role = CommandRole.ROOM_OWNER)
        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(
                familyGate.handle(
                    navCommand(
                        1,
                        "req_synthetic_perm_fam1",
                        role = CommandRole.FAMILY_REMOTE,
                        grantId = FAMILY_GRANT_ID,
                    ),
                    now,
                ),
            ).status,
        )
        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(
                familyGate.handle(
                    openAppCommand(
                        2,
                        "req_synthetic_perm_fam2",
                        role = CommandRole.FAMILY_REMOTE,
                        grantId = FAMILY_GRANT_ID,
                    ),
                    now,
                ),
            ).status,
        )
        val familyLink = commandDecision(
            familyGate.handle(
                openLinkCommand(
                    3,
                    "req_synthetic_perm_fam3",
                    approvalMode = LinkApprovalMode.NONE,
                    role = CommandRole.FAMILY_REMOTE,
                    grantId = FAMILY_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, familyLink.rejection?.code)
        assertEquals(0, familyPorts.link.requests.size)

        val guestGate = testGate(
            ports = TestPorts(),
            role = CommandRole.ROOM_OWNER,
            host = defaultHost(approvedPackages = emptySet()),
        )
        val guestNav = commandDecision(
            guestGate.handle(
                navCommand(
                    1,
                    "req_synthetic_perm_gst1",
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, guestNav.rejection?.code)
        val guestNoApproval = commandDecision(
            guestGate.handle(
                openLinkCommand(
                    2,
                    "req_synthetic_perm_gst2",
                    approvalMode = LinkApprovalMode.NONE,
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.INVALID_PARAMS, guestNoApproval.rejection?.code)

        assertEquals(
            setOf(
                Permission.DEVICE_READ,
                Permission.REMOTE_CONTROL,
                Permission.REMOTE_OPEN_APP,
                Permission.LINK_SHARE,
                Permission.PROFILE_READ,
                Permission.PROFILE_WRITE,
                Permission.GRANT_READ,
                Permission.GRANT_REVOKE,
                Permission.UPDATE_READ,
                Permission.UPDATE_REQUEST,
                Permission.TRANSFER_CREATE,
            ),
            CommandRole.ROOM_OWNER.permissions,
        )
        assertFalse(CommandRole.FAMILY_REMOTE.has(Permission.LINK_SHARE))
        assertTrue(CommandRole.FAMILY_REMOTE.has(Permission.REMOTE_OPEN_APP))
        assertEquals(setOf(Permission.LINK_SHARE), CommandRole.GUEST_SHARE.permissions)
    }

    @Test
    fun updateCommandsAreOwnerOnlyShareSequenceAndNeverInstall() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)

        val check = updateDecision(gate.handle(updateCheckCommand(1), now))
        assertEquals(TerminalStatus.APPLIED, check.status)
        val setMode = updateDecision(gate.handle(updateSetModeCommand(2, UpdateMode.CHECK_AUTO_DOWNLOAD), now))
        assertEquals(TerminalStatus.APPLIED, setMode.status)
        val download = updateDecision(gate.handle(updateDownloadCommand(3), now))
        assertEquals(TerminalStatus.APPLIED, download.status)
        assertEquals(listOf("check", "setMode:check_auto_download", "requestDownload"), ports.update.calls)
        assertEquals(4, gate.expectedSequence)
        assertEquals(3, gate.lastCompleted)

        val duplicate = updateDecision(
            gate.handle(updateCheckCommand(1), now.plus(Duration.ofSeconds(599))),
        )
        assertTrue(duplicate.duplicate)
        assertEquals(3, ports.update.calls.size)
        val conflict = gate.handle(
            updateSetModeCommand(1, UpdateMode.MANUAL, requestId = "req_synthetic_upd_0001"),
            now.plusMillis(1),
        )
        assertEquals(GateDecision.DuplicateConflict("req_synthetic_upd_0001"), conflict)

        // Update and command streams share sequence/dedupe.
        val sharedPorts = TestPorts()
        val shared = testGate(ports = sharedPorts)
        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(shared.handle(navCommand(1, "req_synthetic_shared_01"), now)).status,
        )
        assertEquals(
            TerminalStatus.APPLIED,
            updateDecision(shared.handle(updateCheckCommand(2, "req_synthetic_shared_02"), now)).status,
        )
        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(shared.handle(navCommand(3, "req_synthetic_shared_03"), now)).status,
        )
        assertEquals(4, shared.expectedSequence)

        val familyPorts = TestPorts()
        val familyGate = testGate(ports = familyPorts, role = CommandRole.ROOM_OWNER)
        val familyUpdate = updateDecision(
            familyGate.handle(
                updateCheckCommand(
                    1,
                    role = CommandRole.FAMILY_REMOTE,
                    grantId = FAMILY_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(UpdateRejectionCode.NOT_SUPPORTED, familyUpdate.rejection?.code)
        assertEquals(0, familyPorts.update.calls.size)

        val guestGate = testGate(ports = TestPorts(), role = CommandRole.ROOM_OWNER)
        val guestUpdate = updateDecision(
            guestGate.handle(
                updateCheckCommand(
                    1,
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(UpdateRejectionCode.NOT_SUPPORTED, guestUpdate.rejection?.code)

        val modalGate = testGate(ports = TestPorts())
        modalGate.onLocalApprovalModalOpened(LocalApprovalKind.PAIRING, now)
        val modalUpdate = updateDecision(modalGate.handle(updateCheckCommand(1), now))
        assertEquals(UpdateRejectionCode.APPROVAL_MODAL_ACTIVE, modalUpdate.rejection?.code)

        val pausedGate = testGate(
            ports = TestPorts(),
            host = HostState(
                foreground = ForegroundState.EXTERNAL_APP,
                remote = RemoteControlStatus.PAUSED,
                approvedPackages = setOf(APPROVED_PACKAGE),
            ),
        )
        val pausedUpdate = updateDecision(pausedGate.handle(updateCheckCommand(1), now))
        assertEquals(UpdateRejectionCode.CONTROL_PAUSED, pausedUpdate.rejection?.code)

        val rejectedPorts = TestPorts()
        rejectedPorts.update.setModeResult = UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY)
        val rejectedGate = testGate(ports = rejectedPorts)
        val busy = updateDecision(rejectedGate.handle(updateSetModeCommand(1), now))
        assertEquals(UpdateRejectionCode.UPDATE_BUSY, busy.rejection?.code)

        val failingPorts = TestPorts()
        failingPorts.update.throwOnCall = true
        val failingGate = testGate(ports = failingPorts)
        val unavailable = updateDecision(failingGate.handle(updateCheckCommand(1), now))
        assertEquals(UpdateRejectionCode.UPDATE_UNAVAILABLE, unavailable.rejection?.code)
    }

    @Test
    fun cancelPendingConnectionCloseReconnectDedupeAndSequenceReset() {
        val ports = TestPorts()
        val guestGate = testGate(
            ports = ports,
            role = CommandRole.ROOM_OWNER,
            host = defaultHost(approvedPackages = emptySet()),
        )
        val now = T0.plusMillis(100)
        val physical = LinkApprovalMode.TV_PHYSICAL_PER_ITEM
        val pendingDecision = guestGate.handle(
            openLinkCommand(
                1,
                "req_synthetic_cancel_001",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now,
        )
        assertTrue(pendingDecision is GateDecision.AwaitingApproval)

        val cancel = guestGate.handle(
            cancelCommand(1, "req_synthetic_cancel_001"),
            now.plusMillis(1),
        )
        val cancelled = commandDecision(cancel)
        assertEquals(TerminalStatus.CANCELLED, cancelled.status)
        assertNull(cancelled.result)
        assertNull(cancelled.rejection)
        assertNull(guestGate.pendingApprovalRequestId)
        assertEquals(2, guestGate.expectedSequence)
        assertTrue(ports.localApproval.dismissed.contains(LocalApprovalKind.GUEST_LINK))

        // Second cancel for already terminal pending command is ignored.
        assertEquals(
            GateDecision.Ignored,
            guestGate.handle(cancelCommand(1, "req_synthetic_cancel_001"), now.plusMillis(2)),
        )

        // Connection loss cancels pending approval.
        val pendingAgain = guestGate.handle(
            openLinkCommand(
                2,
                "req_synthetic_cancel_002",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(3),
        )
        assertTrue(pendingAgain is GateDecision.AwaitingApproval)
        val closed = guestGate.connectionClosed(now.plusMillis(4))
        assertNotNull(closed)
        assertEquals(TerminalStatus.CANCELLED, closed?.status)
        assertNull(guestGate.pendingApprovalRequestId)
        assertEquals(3, guestGate.expectedSequence)

        // Reconnect resets sequence but preserves requestId dedupe for 10 min.
        val ownerPorts = TestPorts()
        val ownerGate = testGate(ports = ownerPorts)
        val applied = commandDecision(
            ownerGate.handle(navCommand(1, "req_synthetic_recon_001"), now),
        )
        assertEquals(TerminalStatus.APPLIED, applied.status)
        val oldSequence = navCommand(
            1,
            "req_synthetic_recon_001",
            connectionId = CONNECTION_ID,
        )
        assertEquals(2, ownerGate.expectedSequence)

        val clearedOnBegin = ownerGate.beginConnection(
            "conn_synthetic_0002",
            INSTANCE_ID,
            CommandRole.ROOM_OWNER,
            now.plusMillis(1),
        )
        assertNull(clearedOnBegin)
        assertEquals(1, ownerGate.expectedSequence)
        val replay = commandDecision(
            ownerGate.handle(
                oldSequence.copy(connectionId = "conn_synthetic_0002"),
                now.plusMillis(2),
            ),
        )
        assertTrue(replay.duplicate)
        assertEquals(TerminalStatus.APPLIED, replay.status)
        assertEquals(1, ownerGate.expectedSequence)
        assertEquals(1, ownerPorts.home.calls.size)

        val next = commandDecision(
            ownerGate.handle(
                navCommand(1, "req_synthetic_recon_002", connectionId = "conn_synthetic_0002"),
                now.plusMillis(3),
            ),
        )
        assertEquals(TerminalStatus.APPLIED, next.status)
        assertEquals(2, ownerGate.expectedSequence)
        assertEquals(2, ownerPorts.home.calls.size)
    }

    @Test
    fun mixedRolesOnOneConnectionUsePerCommandIdentityAndShareSequence() {
        val ports = TestPorts()
        val gate = testGate(
            ports = ports,
            role = CommandRole.ROOM_OWNER,
            host = defaultHost(
                approvedPackages = setOf(APPROVED_PACKAGE, "com.example.synthetic.settings"),
                roomName = "סלון לדוגמה",
            ),
        )
        val now = T0.plusMillis(100)
        val physical = LinkApprovalMode.TV_PHYSICAL_PER_ITEM

        val ownerNav = commandDecision(
            gate.handle(
                navCommand(
                    1,
                    "req_synthetic_mixed_0001",
                    role = CommandRole.ROOM_OWNER,
                    grantId = OWNER_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(TerminalStatus.APPLIED, ownerNav.status)

        val familyApp = commandDecision(
            gate.handle(
                openAppCommand(
                    2,
                    "req_synthetic_mixed_0002",
                    packageId = "com.example.synthetic.settings",
                    role = CommandRole.FAMILY_REMOTE,
                    grantId = FAMILY_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(TerminalStatus.APPLIED, familyApp.status)
        assertEquals(CommandOutcome.APP_LAUNCHED, familyApp.result?.outcome)

        val guestLink = openLinkCommand(
            3,
            "req_synthetic_mixed_0003",
            approvalMode = physical,
            role = CommandRole.GUEST_SHARE,
            grantId = GUEST_GRANT_ID,
        )
        val pending = gate.handle(guestLink, now) as GateDecision.AwaitingApproval
        assertEquals("req_synthetic_mixed_0003", pending.requestId)
        assertFalse(pending.duplicate)
        assertEquals(3, gate.expectedSequence)
        assertEquals(1, ports.localApproval.prompts.size)
        assertEquals(CommandRole.GUEST_SHARE, ports.localApproval.prompts.single().requesterRole)
        assertEquals(0, ports.link.requests.size)

        val blockedWhilePending = commandDecision(
            gate.handle(
                navCommand(
                    4,
                    "req_synthetic_mixed_0004",
                    role = CommandRole.FAMILY_REMOTE,
                    grantId = FAMILY_GRANT_ID,
                ),
                now,
            ),
        )
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, blockedWhilePending.rejection?.code)
        assertEquals(3, gate.expectedSequence)

        val approved = commandDecision(
            gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(1))!!,
        )
        assertEquals(TerminalStatus.APPLIED, approved.status)
        assertEquals(CommandOutcome.LINK_OPENED, approved.result?.outcome)
        assertEquals(1, ports.link.requests.size)
        assertEquals(4, gate.expectedSequence)

        val ownerUpdate = updateDecision(
            gate.handle(
                updateCheckCommand(
                    4,
                    "req_synthetic_mixed_0005",
                    role = CommandRole.ROOM_OWNER,
                    grantId = OWNER_GRANT_ID,
                ),
                now.plusMillis(2),
            ),
        )
        assertEquals(TerminalStatus.APPLIED, ownerUpdate.status)
        assertEquals(5, gate.expectedSequence)

        val familyNav = commandDecision(
            gate.handle(
                navCommand(
                    5,
                    "req_synthetic_mixed_0006",
                    action = CommandAction.NAV_RIGHT,
                    role = CommandRole.FAMILY_REMOTE,
                    grantId = FAMILY_GRANT_ID,
                ),
                now.plusMillis(3),
            ),
        )
        assertEquals(TerminalStatus.APPLIED, familyNav.status)

        val guestNav = commandDecision(
            gate.handle(
                navCommand(
                    6,
                    "req_synthetic_mixed_0007",
                    role = CommandRole.GUEST_SHARE,
                    grantId = GUEST_GRANT_ID,
                ),
                now.plusMillis(4),
            ),
        )
        assertEquals(CommandRejectionCode.ACTION_NOT_SUPPORTED, guestNav.rejection?.code)
        assertEquals(7, gate.expectedSequence)
        assertEquals(listOf("nav:nav.left", "openApp:com.example.synthetic.settings", "nav:nav.right"), ports.home.calls)

        // A guest-configured gate cannot authorize or block commands by a
        // fixed connection role: the same envelope identities decide policy.
        val guestFixedPorts = TestPorts()
        val guestFixedGate = testGate(
            ports = guestFixedPorts,
            role = CommandRole.GUEST_SHARE,
            host = defaultHost(approvedPackages = emptySet()),
        )
        assertEquals(
            TerminalStatus.APPLIED,
            commandDecision(
                guestFixedGate.handle(
                    navCommand(
                        1,
                        "req_synthetic_mixed_0008",
                        role = CommandRole.ROOM_OWNER,
                        grantId = OWNER_GRANT_ID,
                    ),
                    now,
                ),
            ).status,
        )
        val guestFixedPending = guestFixedGate.handle(
            openLinkCommand(
                2,
                "req_synthetic_mixed_0009",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now,
        )
        assertTrue(guestFixedPending is GateDecision.AwaitingApproval)
    }

    @Test
    fun dedupeIsBoundToAuthenticatedRoleAndGrantIdentity() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)
        val requestId = "req_synthetic_identity_001"
        val otherOwnerGrant = "grant_synthetic_owner_0002"

        val original = commandDecision(
            gate.handle(
                navCommand(1, requestId, role = CommandRole.ROOM_OWNER, grantId = OWNER_GRANT_ID),
                now,
            ),
        )
        assertEquals(TerminalStatus.APPLIED, original.status)
        val duplicate = commandDecision(
            gate.handle(
                navCommand(2, requestId, role = CommandRole.ROOM_OWNER, grantId = OWNER_GRANT_ID),
                now.plusMillis(1),
            ),
        )
        assertTrue(duplicate.duplicate)
        assertEquals(1, ports.home.calls.size)

        val differentGrant = commandDecision(
            gate.handle(
                navCommand(2, requestId, role = CommandRole.ROOM_OWNER, grantId = otherOwnerGrant),
                now.plusMillis(2),
            ),
        )
        assertFalse(differentGrant.duplicate)
        assertEquals(TerminalStatus.APPLIED, differentGrant.status)
        assertEquals(2, ports.home.calls.size)

        val differentRoleSameGrant = commandDecision(
            gate.handle(
                navCommand(3, requestId, role = CommandRole.FAMILY_REMOTE, grantId = OWNER_GRANT_ID),
                now.plusMillis(3),
            ),
        )
        assertFalse(differentRoleSameGrant.duplicate)
        assertEquals(TerminalStatus.APPLIED, differentRoleSameGrant.status)
        assertEquals(3, ports.home.calls.size)

        val conflictWithinIdentity = gate.handle(
            navCommand(
                3,
                requestId,
                action = CommandAction.NAV_RIGHT,
                role = CommandRole.ROOM_OWNER,
                grantId = OWNER_GRANT_ID,
            ),
            now.plusMillis(4),
        )
        assertEquals(GateDecision.DuplicateConflict(requestId), conflictWithinIdentity)
        assertEquals(3, ports.home.calls.size)
        assertEquals(3, gate.trackedRequestCount)
        assertEquals(4, gate.expectedSequence)
    }

    @Test
    fun guestApprovalIsBoundToGrantAndSessionAndCannotBeReused() {
        val ports = TestPorts()
        val gate = testGate(
            ports = ports,
            role = CommandRole.ROOM_OWNER,
            host = defaultHost(approvedPackages = emptySet(), roomName = "סלון לדוגמה"),
        )
        val now = T0.plusMillis(100)
        val physical = LinkApprovalMode.TV_PHYSICAL_PER_ITEM
        val otherGuestGrant = OTHER_GUEST_GRANT_ID
        val thirdGuestGrant = "grant_synthetic_guest_0003"
        val fourthGuestGrant = "grant_synthetic_guest_0004"

        val first = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_reuse_001",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now,
        )
        assertTrue(first is GateDecision.AwaitingApproval)
        assertEquals(1, ports.localApproval.prompts.size)

        val sameIdentityDuplicate = gate.handle(
            openLinkCommand(
                2,
                "req_synthetic_reuse_001",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = GUEST_GRANT_ID,
            ),
            now.plusMillis(1),
        ) as GateDecision.AwaitingApproval
        assertTrue(sameIdentityDuplicate.duplicate)
        assertEquals(1, ports.localApproval.prompts.size)

        // Another grant reusing the same requestId cannot observe or inherit
        // the pending guest approval.
        val otherGrantDuringPending = commandDecision(
            gate.handle(
                openLinkCommand(
                    2,
                    "req_synthetic_reuse_001",
                    approvalMode = physical,
                    role = CommandRole.GUEST_SHARE,
                    grantId = otherGuestGrant,
                ),
                now.plusMillis(2),
            ),
        )
        assertEquals(CommandRejectionCode.OUT_OF_ORDER, otherGrantDuringPending.rejection?.code)
        assertEquals("req_synthetic_reuse_001", gate.pendingApprovalRequestId)
        assertEquals(1, ports.localApproval.prompts.size)
        assertEquals(0, ports.link.requests.size)

        val approved = commandDecision(
            gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, now.plusMillis(3))!!,
        )
        assertEquals(TerminalStatus.APPLIED, approved.status)
        assertEquals(1, ports.link.requests.size)

        // New authenticated session: sequence resets, and a new guest grant
        // with the same requestId gets its own fresh approval window instead of
        // the old grant's cached applied result.
        assertNull(
            gate.beginConnection(
                "conn_synthetic_0002",
                INSTANCE_ID,
                CommandRole.ROOM_OWNER,
                now.plusMillis(4),
            ),
        )
        assertEquals(1, gate.expectedSequence)
        val newGrantPending = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_reuse_001",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = otherGuestGrant,
                connectionId = "conn_synthetic_0002",
            ),
            now.plusMillis(5),
        ) as GateDecision.AwaitingApproval
        assertFalse(newGrantPending.duplicate)
        assertEquals(2, ports.localApproval.prompts.size)
        assertEquals(1, ports.link.requests.size)
        val newGrantRejected = commandDecision(
            gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK, now.plusMillis(6))!!,
        )
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, newGrantRejected.rejection?.code)

        // Pending approval belongs to this grant/connection only: reconnecting
        // cancels it, and the same grant replay gets its cached cancelled
        // terminal without reopening an approval. A different grant gets a fresh
        // pending approval instead of reusing any prior approval/terminal.
        val secondPending = gate.handle(
            openLinkCommand(
                2,
                "req_synthetic_reuse_002",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = otherGuestGrant,
                connectionId = "conn_synthetic_0002",
            ),
            now.plusMillis(7),
        )
        assertTrue(secondPending is GateDecision.AwaitingApproval)
        assertEquals(3, ports.localApproval.prompts.size)
        val cancelled = gate.beginConnection(
            "conn_synthetic_0003",
            INSTANCE_ID,
            CommandRole.ROOM_OWNER,
            now.plusMillis(8),
        )
        assertNotNull(cancelled)
        assertEquals(TerminalStatus.CANCELLED, cancelled?.status)
        assertNull(gate.pendingApprovalRequestId)
        assertEquals(1, gate.expectedSequence)

        val sameGrantReconnectedReplay = commandDecision(
            gate.handle(
                openLinkCommand(
                    1,
                    "req_synthetic_reuse_002",
                    approvalMode = physical,
                    role = CommandRole.GUEST_SHARE,
                    grantId = otherGuestGrant,
                    connectionId = "conn_synthetic_0003",
                ),
                now.plusMillis(9),
            ),
        )
        assertTrue(sameGrantReconnectedReplay.duplicate)
        assertEquals(TerminalStatus.CANCELLED, sameGrantReconnectedReplay.status)
        assertEquals(3, ports.localApproval.prompts.size)

        val thirdGrantPending = gate.handle(
            openLinkCommand(
                1,
                "req_synthetic_reuse_002",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = thirdGuestGrant,
                connectionId = "conn_synthetic_0003",
            ),
            now.plusMillis(10),
        ) as GateDecision.AwaitingApproval
        assertFalse(thirdGrantPending.duplicate)
        assertEquals(4, ports.localApproval.prompts.size)
        assertEquals(1, ports.link.requests.size)

        // Even after an explicit modal close/reject, a fourth grant cannot
        // reuse the approval; it opens its own pending prompt.
        val rejected = commandDecision(
            gate.onPhysicalRemoteEvent(PhysicalRemoteEvent.BACK, now.plusMillis(11))!!,
        )
        assertEquals(CommandRejectionCode.APPROVAL_REJECTED, rejected.rejection?.code)
        val fourthGrantPending = gate.handle(
            openLinkCommand(
                2,
                "req_synthetic_reuse_003",
                approvalMode = physical,
                role = CommandRole.GUEST_SHARE,
                grantId = fourthGuestGrant,
                connectionId = "conn_synthetic_0003",
            ),
            now.plusMillis(12),
        )
        assertTrue(fourthGrantPending is GateDecision.AwaitingApproval)
        assertEquals(5, ports.localApproval.prompts.size)
    }

    @Test
    fun typedCommandsRejectInvalidGrantIdentityWithoutOwnerFallback() {
        assertThrows(IllegalArgumentException::class.java) {
            navCommand(1, "req_synthetic_bad_0001", grantId = "short")
        }
        assertThrows(IllegalArgumentException::class.java) {
            updateCheckCommand(1, "req_synthetic_bad_0002", grantId = "bad grant id")
        }
    }

    @Test
    fun portFailuresAndLinkRejectionsMapToSafeClosedRejections() {
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)

        ports.home.throwOnCall = true
        val homeFailure = commandDecision(gate.handle(navCommand(1, "req_synthetic_fail_home"), now))
        assertEquals(CommandRejectionCode.DEVICE_BUSY, homeFailure.rejection?.code)

        ports.link.throwOnOpen = true
        val linkFailure = commandDecision(
            gate.handle(openLinkCommand(2, "req_synthetic_fail_link"), now),
        )
        assertEquals(CommandRejectionCode.DEVICE_BUSY, linkFailure.rejection?.code)

        ports.link.throwOnOpen = false
        ports.link.result = LinkOpenResult.Rejected(CommandRejectionCode.LINK_FORBIDDEN_TARGET)
        val linkRejected = commandDecision(
            gate.handle(openLinkCommand(3, "req_synthetic_fail_link2"), now),
        )
        assertEquals(CommandRejectionCode.LINK_FORBIDDEN_TARGET, linkRejected.rejection?.code)

        ports.player.throwOnStop = true
        val stopFailure = commandDecision(
            gate.handle(navCommand(4, "req_synthetic_fail_stop", action = CommandAction.STOP_PLAYBACK), now),
        )
        assertEquals(CommandRejectionCode.DEVICE_BUSY, stopFailure.rejection?.code)

        val rawParse = gate.handle(
            contractFixture("invalid/ws-server-command-openlink-private-url.json"),
            now,
        )
        assertEquals(
            GateDecision.RejectedUnparseable(CommandParseFailure.FORBIDDEN_LINK_TARGET),
            rawParse,
        )
        assertEquals(5, gate.expectedSequence)
    }

    @Test
    fun rawUrlAndPackageNamesStayOutOfStringsResultsErrorsAndDedupeMemory() {
        val rawUrl = "https://media.example.com/videos/synthetic.mp4"
        val ports = TestPorts()
        val gate = testGate(ports = ports)
        val now = T0.plusMillis(100)
        val rawLinkCommand = openLinkCommand(1, "req_synthetic_secret_01")
        val rawAppCommand = openAppCommand(2, "req_synthetic_secret_02")

        val linkTerminal = commandDecision(gate.handle(rawLinkCommand, now))
        val appTerminal = commandDecision(gate.handle(rawAppCommand, now))

        for (value in listOf(
            rawLinkCommand.toString(),
            rawLinkCommand.params.toString(),
            (rawLinkCommand.params as CommandParams.OpenLink).link.toString(),
            ports.link.requests.single().toString(),
            linkTerminal.toString(),
            appTerminal.toString(),
            rawAppCommand.toString(),
            rawAppCommand.params.toString(),
            updateCheckCommand(3).toString(),
        )) {
            assertFalse(value.contains(rawUrl))
            assertFalse(value.contains("media.example.com"))
            assertFalse(value.contains(APPROVED_PACKAGE))
            assertFalse(value.contains("com.example"))
        }

        // Inspect the gate's in-memory dedupe entries: only hashes/fingerprints
        // and safe terminal strings may be stored, never raw URL/package.
        val dedupeField = CommandGate::class.java.getDeclaredField("dedupe")
        dedupeField.isAccessible = true
        val dedupeValue = dedupeField.get(gate)
        assertFalse(dedupeValue?.toString().orEmpty().contains(rawUrl))
        assertFalse(dedupeValue?.toString().orEmpty().contains(APPROVED_PACKAGE))
        assertEquals(2, gate.trackedRequestCount)

        val exception = try {
            LinkPolicy.validate("https://user:pass@10.0.0.1/secret/path")
            null
        } catch (error: CommandParseException) {
            error
        }
        assertNull(exception)
        val parseError = try {
            CommandWireParser.parseCommandRequest(
                """{"protocolVersion":"1.0","requestId":"req_synthetic_secret_03","action":"openLink","params":{"url":"https://user:pass@example.com/x","openMode":"auto"}}""",
            )
            null
        } catch (error: CommandParseException) {
            error
        }
        assertNotNull(parseError)
        assertFalse(parseError.toString().contains("user:pass"))
        assertFalse(parseError.toString().contains("example.com"))
    }

    @Test
    fun gateConfigEnforcesContractUpperBounds() {
        assertThrows(IllegalArgumentException::class.java) {
            CommandGateConfig(dedupeWindow = Duration.ofSeconds(601))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CommandGateConfig(localApprovalWindow = Duration.ofSeconds(121))
        }
        assertThrows(IllegalArgumentException::class.java) {
            CommandGateConfig(maxDedupeEntries = 0)
        }
        val max = CommandGateConfig()
        assertEquals(Duration.ofSeconds(600), max.dedupeWindow)
        assertEquals(Duration.ofSeconds(120), max.localApprovalWindow)
    }
}
