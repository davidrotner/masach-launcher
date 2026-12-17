package io.github.davidrotner.masach.remote.profile

import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.profile.ProfileCodec
import io.github.davidrotner.masach.data.profile.ProfilePreferences
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileStore
import io.github.davidrotner.masach.data.profile.RemoteProfileApplyResult
import io.github.davidrotner.masach.data.profile.SelectionMode
import io.github.davidrotner.masach.data.profile.StoredProfile
import io.github.davidrotner.masach.model.AppEntry
import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandParams
import io.github.davidrotner.masach.remote.commands.CommandRejectionCode
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.GuestLinkApprovalPrompt
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LinkOpenRequest
import io.github.davidrotner.masach.remote.commands.LinkOpenResult
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.NavigationDirection
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.StopPlaybackResult
import io.github.davidrotner.masach.remote.session.HomeCatalogEntry
import io.github.davidrotner.masach.remote.session.RemoteSessionCoordinator
import io.github.davidrotner.masach.remote.session.RemoteSessionIdentity
import io.github.davidrotner.masach.remote.session.RemoteSessionTransport
import io.github.davidrotner.masach.remote.socket.HelloAck
import io.github.davidrotner.masach.remote.socket.ProtocolVersionRange
import io.github.davidrotner.masach.remote.socket.SOCKET_CONNECTION_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_DEVICE_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_INSTANCE_ID
import io.github.davidrotner.masach.remote.socket.SOCKET_T0
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import io.github.davidrotner.masach.remote.socket.SocketServerMessage
import io.github.davidrotner.masach.remote.socket.SocketWireParser
import io.github.davidrotner.masach.remote.socket.TvCatalogApp
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.socket.socketFixture
import io.github.davidrotner.masach.remote.profile.DurableProfileReceipt
import io.github.davidrotner.masach.remote.updates.ContractChannel
import io.github.davidrotner.masach.remote.updates.RemoteUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import io.github.davidrotner.masach.ui.homeApps
import io.github.davidrotner.masach.ui.restoredProfileHomeState
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val NOW = SOCKET_T0
private val COMMIT = (SocketWireParser.parseServerMessage(
    socketFixture("valid/ws-server-profile-commit.json"),
) as SocketServerMessage.ProfileCommit).commit

private class FakePrefs : ProfilePreferences {
    val memory = LinkedHashMap<String, Any?>()
    val disk = LinkedHashMap<String, Any?>()
    var failWrites = false
    var commitCalls = 0

    fun seed(key: String, value: Any?) {
        if (value == null) {
            memory.remove(key)
            disk.remove(key)
        } else {
            memory[key] = value
            disk[key] = value
        }
    }

    fun restart(): FakePrefs = FakePrefs().apply {
        memory.putAll(this@FakePrefs.disk)
        disk.putAll(this@FakePrefs.disk)
    }

    override fun contains(key: String): Boolean = memory.containsKey(key)

    override fun getString(key: String, defaultValue: String?): String? =
        memory[key] as? String ?: defaultValue

    override fun getInt(key: String, defaultValue: Int): Int =
        memory[key] as? Int ?: defaultValue

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean =
        memory[key] as? Boolean ?: defaultValue

    override fun getStringSet(key: String, defaultValue: Set<String>?): Set<String>? =
        (memory[key] as? Set<*>)?.mapNotNull { it as? String }?.toSet() ?: defaultValue

    override fun edit(): ProfilePreferences.Editor = object : ProfilePreferences.Editor {
        private val updates = LinkedHashMap<String, String?>()
        override fun putString(key: String, value: String?): ProfilePreferences.Editor {
            updates[key] = value
            return this
        }

        override fun remove(key: String): ProfilePreferences.Editor {
            updates[key] = null
            return this
        }

        override fun commit(): Boolean {
            commitCalls++
            for ((key, value) in updates) {
                if (value == null) memory.remove(key) else memory[key] = value
            }
            if (failWrites) return false
            disk.clear()
            disk.putAll(memory)
            return true
        }

        override fun apply() {
            for ((key, value) in updates) {
                if (value == null) memory.remove(key) else memory[key] = value
            }
            if (!failWrites) {
                disk.clear()
                disk.putAll(memory)
            }
        }
    }
}

private class CaptureTransport : RemoteSessionTransport {
    val states = ArrayList<TvDeviceState>()
    val profileResults = ArrayList<ProfileResult>()
    val commandResults = ArrayList<CommandTerminal>()
    var stateSendResult: SocketSendResult = SocketSendResult.Sent
    var profileSendResult: SocketSendResult = SocketSendResult.Sent

    override fun sendState(state: TvDeviceState): SocketSendResult {
        if (stateSendResult is SocketSendResult.Sent) states += state
        return stateSendResult
    }

    override fun sendAppCatalog(catalogRevision: Int, visibleApps: List<TvCatalogApp>): SocketSendResult =
        SocketSendResult.Sent

    override fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult {
        commandResults += terminal
        return SocketSendResult.Sent
    }
    override fun acknowledgeUpdate(terminal: io.github.davidrotner.masach.remote.commands.UpdateTerminal): SocketSendResult =
        SocketSendResult.Sent

    override fun sendUpdateState(json: String): SocketSendResult = SocketSendResult.Sent
    override fun acknowledgeProfile(result: ProfileResult): SocketSendResult {
        if (profileSendResult is SocketSendResult.Sent) profileResults += result
        return profileSendResult
    }
}

private class FakeUpdateEngine : RemoteUpdateEngine {
    override val state = MutableStateFlow(
        UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            mode = UpdateMode.MANUAL,
            trustAnchorConfigured = true,
        ),
    )

    override fun checkNow(): UpdateCommandResult = UpdateCommandResult.Accepted("check-1")
    override fun downloadUpdate(): UpdateCommandResult = UpdateCommandResult.Accepted("download-1")
    override fun applyModeAndSchedule(mode: UpdateMode): UpdateCommandResult =
        UpdateCommandResult.Accepted("mode-1")
}

private class FakeHome : HomeControlPort {
    val calls = ArrayList<String>()
    override fun navigate(direction: NavigationDirection) { calls += "nav:${direction.wire}" }
    override fun select() { calls += "select" }
    override fun back() { calls += "back" }
    override fun openApp(packageId: String): Boolean {
        calls += "open:$packageId"
        return true
    }
}

private class NoopLink : LinkControlPort {
    override fun open(request: LinkOpenRequest): LinkOpenResult = LinkOpenResult.Rejected(
        io.github.davidrotner.masach.remote.commands.CommandRejectionCode.LINK_INVALID,
    )
}

private class NoopPlayer : PlayerControlPort {
    override fun stopPlayback(): StopPlaybackResult = StopPlaybackResult.Stopped
}

private class NoopApproval : LocalApprovalModalPort {
    override fun showGuestLinkApproval(prompt: GuestLinkApprovalPrompt): Boolean = true
    override fun dismissApprovalModal(kind: LocalApprovalKind) = Unit
}

private class RecordingPort(
    private val settings: Settings,
) : RemoteProfilePort {
    val appliedEvents = ArrayList<Pair<Long, ProfileSnapshot>>()
    var readCalls = 0

    override fun readLocalState(): ProfileLocalState {
        readCalls++
        val state = settings.remoteProfileState()
        return ProfileLocalState(state.revision, state.snapshot, state.remoteBaseline)
    }

    override fun applyRemoteProfile(expectedRevision: Long, proposed: ProfileSnapshot): ProfileApplyOutcome =
        map(settings.applyRemoteProfile(expectedRevision, proposed))

    override fun applyRemoteProfileWithReceipt(
        expectedRevision: Long,
        proposed: ProfileSnapshot,
        requestId: String,
        operationFingerprint: String,
        completedAt: Instant,
    ): ProfileApplyOutcome = map(
        settings.applyRemoteProfile(
            expectedRevision = expectedRevision,
            snapshot = proposed,
            requestId = requestId,
            operationFingerprint = operationFingerprint,
            completedAt = completedAt,
        ),
    )

    override fun readDurableAppliedReceipt(): DurableProfileReceipt? {
        val stored = settings.remoteAppliedReceipt() ?: return null
        val result = runCatching {
            ProfileResult(
                requestId = stored.requestId,
                status = ProfileResultStatus.APPLIED,
                completedAt = stored.completedAt,
                duplicate = false,
                revision = stored.revision,
                etag = stored.etag,
                rejection = null,
            )
        }.getOrNull() ?: return null
        return DurableProfileReceipt(stored.requestId, stored.operationFingerprint, result)
    }

    private fun map(result: RemoteProfileApplyResult): ProfileApplyOutcome = when (result) {
        is RemoteProfileApplyResult.Applied ->
            ProfileApplyOutcome.Applied(result.revision, result.snapshot)
        is RemoteProfileApplyResult.Stale ->
            ProfileApplyOutcome.Stale(result.currentRevision, result.currentSnapshot)
        is RemoteProfileApplyResult.Conflict ->
            ProfileApplyOutcome.Conflict(result.currentRevision, result.currentSnapshot)
        is RemoteProfileApplyResult.Rejected ->
            ProfileApplyOutcome.Rejected(result.errors.map { it.toString() })
        RemoteProfileApplyResult.StorageFailure -> ProfileApplyOutcome.StorageFailure
    }

    override fun onRemoteProfileApplied(revision: Long, snapshot: ProfileSnapshot) {
        appliedEvents += revision to snapshot
    }
}

private data class Env(
    val prefs: FakePrefs,
    val settings: Settings,
    val transport: CaptureTransport,
    val port: RecordingPort,
    val home: FakeHome,
    val coordinator: RemoteSessionCoordinator,
    val mono: LongArray = longArrayOf(0L),
)

class RemoteProfileCoordinatorTest {
    private fun activeHost(profileLocked: Boolean = false): HostState = HostState(
        foreground = ForegroundState.HOME,
        remote = RemoteControlStatus.ACTIVE,
        localApproval = LocalApprovalState.inactive(),
        approvedPackages = setOf("com.example.synthetic.player"),
        roomName = "סלון לדוגמה",
        profileLocked = profileLocked,
    )

    private fun helloAck(connectionId: String = SOCKET_CONNECTION_ID) = HelloAck(
        connectionId = connectionId,
        deviceId = SOCKET_DEVICE_ID,
        instanceId = SOCKET_INSTANCE_ID,
        negotiatedProtocol = "1.0",
        supportedProtocol = ProtocolVersionRange("1.0", "1.0"),
        serverTime = NOW,
        heartbeatIntervalMs = 15_000,
        heartbeatTimeoutMs = 45_000,
        commandExpiryMs = 2_000,
        openLinkExpiryMs = 10_000,
        updateCommandExpiryMs = 5_000,
        dedupeWindowMs = 600_000,
        hubCapabilities = mapOf(
            "commandBroker" to true,
            "openLinkRelay" to true,
            "profileEtags" to true,
            "updateCommands" to true,
            "grantRevocation" to true,
            "appCatalog" to true,
            "profileAtomicCommit" to true,
        ),
        appCatalog = true,
        profileAtomicCommit = true,
    )

    private fun env(initialRevision: Long = 17L, seededSnapshot: ProfileSnapshot = ProfileSnapshot()): Env {
        val prefs = FakePrefs().apply {
            seed(
                ProfileStore.KEY_PROFILE,
                ProfileCodec.encodeLocal(
                    StoredProfile(
                        snapshot = seededSnapshot,
                        recent = listOf("com.example.recent"),
                        remoteRevision = initialRevision,
                        remoteBaseline = null,
                    ),
                ),
            )
            seed("pairing_private_key", "secret-key-material")
            seed("approval_id", "approval-123")
            seed("network_host", "192.0.2.1")
        }
        val settings = Settings(prefs)
        val transport = CaptureTransport()
        val port = RecordingPort(settings)
        val home = FakeHome()
        val mono = longArrayOf(0L)
        val coordinator = RemoteSessionCoordinator(
            identity = RemoteSessionIdentity(
                deviceId = SOCKET_DEVICE_ID,
                roomId = "room_synthetic_living",
                roomName = "סלון לדוגמה",
                instanceId = SOCKET_INSTANCE_ID,
                channel = ContractChannel.STABLE,
                gitRevision = "abcdef0123456789abcdef0123456789abcdef01",
            ),
            transport = transport,
            home = home,
            link = NoopLink(),
            player = NoopPlayer(),
            localApproval = NoopApproval(),
            updateEngine = FakeUpdateEngine(),
            clock = java.time.Clock.fixed(NOW, java.time.ZoneOffset.UTC),
            initialState = activeHost(),
            initialCatalog = listOf(HomeCatalogEntry("com.example.synthetic.player", "נגן")),
            profileRevision = initialRevision,
            profilePort = port,
            monotonicMs = { mono[0] },
        )
        coordinator.onHelloAck(helloAck(), NOW)
        return Env(prefs, settings, transport, port, home, coordinator, mono)
    }

    private fun command(sequence: Int, requestId: String, action: CommandAction = CommandAction.NAV_LEFT) =
        ServerMessage.Command(
            connectionId = SOCKET_CONNECTION_ID,
            targetInstanceId = SOCKET_INSTANCE_ID,
            requestId = requestId,
            sequence = sequence,
            issuedAt = NOW,
            expiresAt = NOW.plusSeconds(2),
            role = CommandRole.ROOM_OWNER,
            grantId = "grant_synthetic_owner_0001",
            action = action,
            params = CommandParams.Empty,
        )

    @Test
    fun validCommitPersistsAtomicallyReportsRevisionAndRefreshesState() {
        val e = env()
        val result = e.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileResultStatus.APPLIED, result.status)
        assertEquals(18L, result.revision)
        assertEquals("\"masach-profile-v1:18:owner\"", result.etag)
        assertNull(result.rejection)
        assertFalse(result.duplicate)

        assertEquals(listOf(result), e.transport.profileResults)
        val snapshot = e.settings.profileSnapshot()
        assertEquals(SelectionMode.ALL, snapshot.selectionMode)
        assertEquals(
            listOf(
                "com.example.synthetic.gallery",
                "com.example.synthetic.maps",
                "com.example.synthetic.music",
            ),
            snapshot.order,
        )
        assertEquals(emptySet<String>(), snapshot.hiddenPackages)
        assertFalse(snapshot.motionEnabled)
        assertEquals("כינוי בדיקה", snapshot.nickname)
        assertEquals("סלון לדוגמה", snapshot.roomName)
        assertEquals("wallpaper_synthetic_01", snapshot.remoteWallpaperId)
        assertEquals(18L, e.settings.remoteProfileState().revision)
        assertEquals(snapshot, e.settings.remoteProfileState().remoteBaseline)

        // History and unrelated private preferences are preserved, not overwritten.
        assertEquals(listOf("com.example.recent"), e.settings.recent)
        assertEquals("secret-key-material", e.prefs.disk["pairing_private_key"])
        assertEquals("approval-123", e.prefs.disk["approval_id"])
        assertEquals("192.0.2.1", e.prefs.disk["network_host"])
        assertEquals(1, e.port.appliedEvents.size)
        assertEquals(18L, e.port.appliedEvents.single().first)
        assertEquals(snapshot, e.port.appliedEvents.single().second)
        assertEquals(18L, e.transport.states.last().profileRevision)
        assertFalse(e.transport.states.last().profileLocked)

        // Durable across restart.
        val restarted = e.prefs.restart()
        val reloaded = Settings(restarted)
        assertEquals(18L, reloaded.remoteProfileState().revision)
        assertEquals(snapshot, reloaded.profileSnapshot())
        assertEquals(listOf("com.example.recent"), reloaded.recent)
        assertEquals("secret-key-material", restarted.disk["pairing_private_key"])

        // Home derives visible apps from the persisted snapshot without writing again.
        val homeState = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = listOf(
                AppEntry("com.example.synthetic.player", "p", "נגן", "generic"),
                AppEntry("com.example.synthetic.maps", "m", "מפות", "generic"),
            ),
            currentCatalog = emptyList(),
            currentPackage = "com.example.synthetic.maps",
        )
        assertEquals(
            listOf("com.example.synthetic.maps", "com.example.synthetic.player"),
            homeState.apps.map { it.packageName },
        )
    }

    @Test
    fun duplicateRequestIdReturnsCachedResultAndConflictingPayloadIsRejected() {
        val e = env()
        val first = e.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileResultStatus.APPLIED, first.status)
        val commitsBefore = e.prefs.commitCalls
        val statesBefore = e.transport.states.size
        val replay = e.coordinator.handleProfileCommit(COMMIT, NOW.plusMillis(100))
        assertTrue(replay.duplicate)
        assertEquals(first.revision, replay.revision)
        assertEquals(first.etag, replay.etag)
        assertEquals(first.completedAt, replay.completedAt)
        assertEquals(commitsBefore, e.prefs.commitCalls)
        assertEquals(1, e.port.appliedEvents.size)
        assertEquals(statesBefore, e.transport.states.size)

        val changedPayload = COMMIT.copy(
            profile = COMMIT.profile.copy(order = listOf("com.example.synthetic.settings")),
        )
        val conflict = e.coordinator.handleProfileCommit(changedPayload, NOW.plusMillis(200))
        assertEquals(ProfileResultStatus.REJECTED, conflict.status)
        assertEquals(ProfileRejectionCode.DUPLICATE_CONFLICT, conflict.rejection?.code)
        assertFalse(conflict.rejection!!.retryable)
        assertEquals(18L, conflict.revision)
        assertEquals(1, e.port.appliedEvents.size)
    }

    @Test
    fun expiredAndStaleRevisionCommitsRejectWithoutMutation() {
        val expiredEnv = env()
        expiredEnv.mono[0] = 5_000L
        val expired = expiredEnv.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileResultStatus.REJECTED, expired.status)
        assertEquals(ProfileRejectionCode.EXPIRED, expired.rejection?.code)
        assertTrue(expired.rejection!!.retryable)
        assertEquals(17L, expired.revision)
        assertEquals(17L, expiredEnv.settings.remoteProfileState().revision)
        assertTrue(expiredEnv.port.appliedEvents.isEmpty())
        assertTrue(expiredEnv.transport.profileResults.none { it.status == ProfileResultStatus.APPLIED })

        val staleEnv = env()
        val staleCommit = COMMIT.copy(
            expectedRevision = 16,
            expectedEtag = ProfileContract.ownerEtag(16),
            requestId = "prof_synthetic_0002",
        )
        val stale = staleEnv.coordinator.handleProfileCommit(staleCommit, NOW)
        assertEquals(ProfileResultStatus.REJECTED, stale.status)
        assertEquals(ProfileRejectionCode.REVISION_MISMATCH, stale.rejection?.code)
        assertTrue(stale.rejection!!.retryable)
        assertEquals(17L, stale.revision)
        assertEquals(17L, staleEnv.settings.remoteProfileState().revision)
        assertTrue(staleEnv.port.appliedEvents.isEmpty())
    }

    @Test
    fun localReorderLockAndApprovalModalBlockCommitAndClearRemoteActions() {
        val reorderEnv = env()
        reorderEnv.coordinator.updateHostState(activeHost(profileLocked = true))
        assertTrue(reorderEnv.transport.states.last().profileLocked)
        val locked = reorderEnv.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileRejectionCode.PROFILE_LOCKED, locked.rejection?.code)
        assertTrue(locked.rejection!!.retryable)
        assertEquals(17L, reorderEnv.settings.remoteProfileState().revision)
        assertTrue(reorderEnv.port.appliedEvents.isEmpty())

        val modalEnv = env()
        modalEnv.coordinator.onLocalApprovalModalOpened(LocalApprovalKind.RESTORE, NOW)
        modalEnv.coordinator.handleCommand(command(1, "req_synthetic_modal_0001"), NOW.plusMillis(1))
        assertEquals(
            CommandRejectionCode.APPROVAL_MODAL_ACTIVE,
            modalEnv.transport.commandResults.last().rejection?.code,
        )
        assertEquals(0, modalEnv.home.calls.size)
        assertTrue(modalEnv.transport.states.last().localApproval.active)
        assertEquals(LocalApprovalKind.RESTORE, modalEnv.transport.states.last().localApproval.kind)

        val modal = modalEnv.coordinator.handleProfileCommit(COMMIT, NOW.plusMillis(2))
        assertEquals(ProfileRejectionCode.APPROVAL_MODAL_ACTIVE, modal.rejection?.code)
        assertTrue(modal.rejection!!.retryable)
        assertTrue(modalEnv.port.appliedEvents.isEmpty())
        assertEquals(17L, modalEnv.settings.remoteProfileState().revision)

        // Physical OK during a local modal cannot approve a profile commit.
        modalEnv.coordinator.onPhysicalRemoteEvent(PhysicalRemoteEvent.OK, NOW.plusMillis(3))
        assertTrue(modalEnv.port.appliedEvents.isEmpty())
    }

    @Test
    fun localStorageFailureNeverProducesFalseAppliedAckOrRevisionChange() {
        val e = env()
        e.prefs.failWrites = true
        val result = e.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileResultStatus.REJECTED, result.status)
        assertEquals(ProfileRejectionCode.PROFILE_LOCKED, result.rejection?.code)
        assertTrue(result.rejection!!.retryable)
        assertEquals(17L, result.revision)
        assertTrue(e.transport.profileResults.none { it.status == ProfileResultStatus.APPLIED })
        assertTrue(e.port.appliedEvents.isEmpty())
        assertEquals(17L, e.settings.remoteProfileState().revision)
        assertEquals(ProfileSnapshot(), e.settings.profileSnapshot())
        assertTrue(e.settings.remoteProfileState().remoteBaseline == null)
        assertEquals(listOf("com.example.recent"), e.settings.recent)
        // Restart keeps the previous durable state; no partial write leaked.
        val restarted = Settings(e.prefs.restart())
        assertEquals(17L, restarted.remoteProfileState().revision)
        assertEquals(ProfileSnapshot(), restarted.profileSnapshot())
    }

    @Test
    fun connectionLossAfterLocalPersistenceKeepsRevisionTruthfulAndFailsClosedLater() {
        val e = env()
        e.transport.profileSendResult = SocketSendResult.NotConnected
        e.transport.stateSendResult = SocketSendResult.NotConnected
        val result = e.coordinator.handleProfileCommit(COMMIT, NOW)
        assertEquals(ProfileResultStatus.APPLIED, result.status)
        assertEquals(18L, result.revision)
        // Local ProfileStore persisted, but no profile.result reached the hub.
        assertEquals(18L, e.settings.remoteProfileState().revision)
        assertEquals(1, e.port.appliedEvents.size)
        assertTrue(e.transport.profileResults.isEmpty())
        assertTrue(e.transport.states.none { it.profileRevision == 18L })

        e.coordinator.onConnectionClosed(NOW.plusSeconds(1))
        e.transport.profileSendResult = SocketSendResult.Sent
        e.transport.stateSendResult = SocketSendResult.Sent
        e.coordinator.onHelloAck(helloAck("conn_synthetic_0002"), NOW.plusSeconds(2))
        assertEquals(18L, e.transport.states.last().profileRevision)

        // Reconnect replay of the same stable operation under fresh transport
        // fields/new requestId recovers from the durable applied receipt.
        val replay = COMMIT.copy(
            requestId = "prof_synthetic_0003",
            connectionId = "conn_synthetic_0002",
            issuedAt = NOW.plusSeconds(2),
            expiresAt = NOW.plusSeconds(7),
        )
        val recovered = e.coordinator.handleProfileCommit(replay, NOW.plusSeconds(2))
        assertEquals(ProfileResultStatus.APPLIED, recovered.status)
        assertTrue(recovered.duplicate)
        assertEquals("prof_synthetic_0003", recovered.requestId)
        assertEquals(18L, recovered.revision)
        assertEquals("\"masach-profile-v1:18:owner\"", recovered.etag)
        assertEquals(1, e.port.appliedEvents.size)
        assertEquals(18L, e.settings.remoteProfileState().revision)

        // A different operation with the stale revision still fails closed.
        val different = COMMIT.copy(
            requestId = "prof_synthetic_0004",
            connectionId = "conn_synthetic_0002",
            expectedRevision = 17,
            expectedEtag = ProfileContract.ownerEtag(17),
            issuedAt = NOW.plusSeconds(2),
            expiresAt = NOW.plusSeconds(7),
            profile = COMMIT.profile.copy(order = listOf("com.example.synthetic.settings")),
        )
        val rejected = e.coordinator.handleProfileCommit(different, NOW.plusSeconds(2))
        assertEquals(ProfileRejectionCode.REVISION_MISMATCH, rejected.rejection?.code)
        assertEquals(18L, rejected.revision)
        assertEquals(18L, e.settings.remoteProfileState().revision)
    }

    @Test
    fun localEditAfterRemoteApplyIsNotSilentlyOverwritten() {
        val e = env()
        assertEquals(ProfileResultStatus.APPLIED, e.coordinator.handleProfileCommit(COMMIT, NOW).status)
        e.settings.nickname = "מקומי חדש"
        assertEquals("מקומי חדש", e.settings.profileSnapshot().nickname)
        val next = COMMIT.copy(
            requestId = "prof_synthetic_0004",
            expectedRevision = 18,
            expectedEtag = ProfileContract.ownerEtag(18),
            profile = COMMIT.profile.copy(
                nickname = "מרוחק",
                order = listOf("com.example.synthetic.settings"),
            ),
        )
        val rejected = e.coordinator.handleProfileCommit(next, NOW)
        assertEquals(ProfileResultStatus.REJECTED, rejected.status)
        assertEquals(ProfileRejectionCode.REVISION_MISMATCH, rejected.rejection?.code)
        assertTrue(rejected.rejection!!.retryable)
        assertEquals("מקומי חדש", e.settings.profileSnapshot().nickname)
        assertEquals(1, e.port.appliedEvents.size)
        assertEquals(18L, e.settings.remoteProfileState().revision)
    }

    @Test
    fun destinationCopyKeepsTargetOnlyOrderHiddenAndPrivateFieldsWithoutInstalling() {
        val proposed = ProfileEditableFields(
            schemaVersion = 1,
            selectionMode = SelectionMode.SELECTED,
            order = listOf(
                "com.example.synthetic.gallery",
                "com.example.synthetic.maps",
                "com.example.synthetic.music",
            ),
            hidden = listOf("com.example.synthetic.maps"),
            wallpaperId = "wallpaper_synthetic_02",
            motionEnabled = false,
            nickname = "",
            roomName = "חדר שינה",
        )
        val copyCommit = COMMIT.copy(
            requestId = "prof_synthetic_copy_0001",
            profile = proposed,
        )
        val e = env()
        val result = e.coordinator.handleProfileCommit(copyCommit, NOW)
        assertEquals(ProfileResultStatus.APPLIED, result.status)
        val snapshot = e.settings.profileSnapshot()
        assertEquals(
            listOf(
                "com.example.synthetic.gallery",
                "com.example.synthetic.maps",
                "com.example.synthetic.music",
            ),
            snapshot.order,
        )
        assertEquals(setOf("com.example.synthetic.gallery", "com.example.synthetic.music"), snapshot.selectedPackages)
        assertEquals(setOf("com.example.synthetic.maps"), snapshot.hiddenPackages)
        assertFalse(snapshot.order.contains("com.example.synthetic.settings"))
        assertFalse(snapshot.order.contains("com.example.synthetic.player"))
        assertEquals("", snapshot.nickname)
        assertEquals("חדר שינה", snapshot.roomName)
        assertEquals("wallpaper_synthetic_02", snapshot.remoteWallpaperId)

        val home = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = listOf(
                AppEntry("com.example.synthetic.gallery", "g", "גלריה", "generic"),
                AppEntry("com.example.synthetic.maps", "m", "מפות", "generic"),
                AppEntry("com.example.synthetic.music", "mu", "מוזיקה", "generic"),
                AppEntry("com.example.synthetic.new", "n", "חדש", "generic"),
            ),
            currentCatalog = emptyList(),
            currentPackage = "com.example.synthetic.maps",
        )
        assertEquals(
            listOf("com.example.synthetic.gallery", "com.example.synthetic.music"),
            home.apps.map { it.packageName },
        )
    }

    @Test
    fun hiddenFlagInAllModeAndMissingOrderEntriesArePreservedAndFiltered() {
        val fields = ProfileEditableFields(
            selectionMode = SelectionMode.ALL,
            order = listOf(
                "com.example.synthetic.gallery",
                "com.example.synthetic.missing",
                "com.example.synthetic.maps",
            ),
            hidden = listOf("com.example.synthetic.maps"),
            wallpaperId = "default",
            motionEnabled = true,
            nickname = "דנה",
            roomName = "סלון",
        )
        val e = env()
        val result = e.coordinator.handleProfileCommit(
            COMMIT.copy(requestId = "prof_synthetic_hidden_0001", profile = fields),
            NOW,
        )
        assertEquals(ProfileResultStatus.APPLIED, result.status)
        val snapshot = e.settings.profileSnapshot()
        assertEquals(SelectionMode.ALL, snapshot.selectionMode)
        assertEquals(emptySet<String>(), snapshot.selectedPackages)
        assertEquals(setOf("com.example.synthetic.maps"), snapshot.hiddenPackages)
        assertTrue(snapshot.order.contains("com.example.synthetic.missing"))
        assertEquals("default", snapshot.remoteWallpaperId)
        assertEquals("דנה", snapshot.nickname)

        val catalog = listOf(
            AppEntry("com.example.synthetic.gallery", "g", "גלריה", "generic"),
            AppEntry("com.example.synthetic.maps", "m", "מפות", "generic"),
            AppEntry("com.example.synthetic.new", "n", "חדש", "generic"),
        )
        assertEquals(
            listOf("com.example.synthetic.gallery", "com.example.synthetic.new"),
            homeApps(catalog, null, snapshot.hiddenPackages).map { it.packageName },
        )
        val restored = restoredProfileHomeState(
            snapshot = snapshot,
            baseCatalog = catalog,
            currentCatalog = emptyList(),
            currentPackage = "com.example.synthetic.maps",
        )
        assertEquals(
            listOf("com.example.synthetic.gallery", "com.example.synthetic.new"),
            restored.apps.map { it.packageName },
        )
    }

    @Test
    fun firstCommitCannotOverwriteLocalEditsWhenBaselineIsNull() {
        val e = env(initialRevision = 0L)
        e.settings.nickname = "מקומי"
        val commit = COMMIT.copy(
            requestId = "prof_synthetic_first_0001",
            expectedRevision = 0,
            expectedEtag = ProfileContract.ownerEtag(0),
        )
        val rejected = e.coordinator.handleProfileCommit(commit, NOW)
        assertEquals(ProfileResultStatus.REJECTED, rejected.status)
        assertEquals(ProfileRejectionCode.REVISION_MISMATCH, rejected.rejection?.code)
        assertTrue(rejected.rejection!!.retryable)
        assertEquals("מקומי", e.settings.profileSnapshot().nickname)
        assertEquals(0L, e.settings.remoteProfileState().revision)
        assertTrue(e.port.appliedEvents.isEmpty())

        // A seeded existing profile with a custom snapshot and null baseline
        // also fails closed instead of accepting expectedRevision=0 blindly.
        val custom = ProfileSnapshot(wallpaperId = "city", order = listOf("com.example.synthetic.player"))
        val seeded = env(initialRevision = 0L, seededSnapshot = custom)
        val seededRejected = seeded.coordinator.handleProfileCommit(
            COMMIT.copy(
                requestId = "prof_synthetic_first_0002",
                expectedRevision = 0,
                expectedEtag = ProfileContract.ownerEtag(0),
            ),
            NOW,
        )
        assertEquals(ProfileRejectionCode.REVISION_MISMATCH, seededRejected.rejection?.code)
        assertEquals(custom, seeded.settings.profileSnapshot())
    }

    @Test
    fun nicknameWhitespaceIsNormalizedConsistentlyAndWallSkewDoesNotExpireFreshCommit() {
        val e = env()
        val commit = COMMIT.copy(
            requestId = "prof_synthetic_nick_0001",
            profile = COMMIT.profile.copy(nickname = " דנה "),
        )
        // Coordinator server clock sync is NOW; a skewed local wall now far in
        // the future must not reject a fresh commit (monotonic deadline).
        val result = e.coordinator.handleProfileCommit(commit, NOW.plusSeconds(3_600))
        assertEquals(ProfileResultStatus.APPLIED, result.status)
        assertEquals("דנה", e.settings.profileSnapshot().nickname)
    }

    @Test
    fun durableReceiptSurvivesProcessRestartAndRecoversDroppedAckReplay() {
        val e = env()
        e.transport.profileSendResult = SocketSendResult.NotConnected
        e.transport.stateSendResult = SocketSendResult.NotConnected
        assertEquals(ProfileResultStatus.APPLIED, e.coordinator.handleProfileCommit(COMMIT, NOW).status)
        assertTrue(e.transport.profileResults.isEmpty())
        val receipt = e.settings.remoteAppliedReceipt()
        assertNotNull(receipt)
        assertEquals(18L, receipt!!.revision)

        // New process/session over the same durable prefs.
        val restartedPrefs = e.prefs.restart()
        val restartedSettings = Settings(restartedPrefs)
        val restartedTransport = CaptureTransport()
        val restartedPort = RecordingPort(restartedSettings)
        val restartedHome = FakeHome()
        val mono = longArrayOf(0L)
        val restarted = RemoteSessionCoordinator(
            identity = RemoteSessionIdentity(
                deviceId = SOCKET_DEVICE_ID,
                roomId = "room_synthetic_living",
                roomName = "סלון לדוגמה",
                instanceId = SOCKET_INSTANCE_ID,
                channel = ContractChannel.STABLE,
                gitRevision = "abcdef0123456789abcdef0123456789abcdef01",
            ),
            transport = restartedTransport,
            home = restartedHome,
            link = NoopLink(),
            player = NoopPlayer(),
            localApproval = NoopApproval(),
            updateEngine = FakeUpdateEngine(),
            clock = java.time.Clock.fixed(NOW.plusSeconds(1), java.time.ZoneOffset.UTC),
            initialState = activeHost(),
            initialCatalog = listOf(HomeCatalogEntry("com.example.synthetic.player", "נגן")),
            profileRevision = restartedSettings.remoteProfileState().revision,
            profilePort = restartedPort,
            monotonicMs = { mono[0] },
        )
        restarted.onHelloAck(helloAck("conn_synthetic_0002"), NOW.plusSeconds(1))
        val replay = COMMIT.copy(
            requestId = "prof_synthetic_retry_0001",
            connectionId = "conn_synthetic_0002",
            issuedAt = NOW.plusSeconds(1),
            expiresAt = NOW.plusSeconds(6),
        )
        val recovered = restarted.handleProfileCommit(replay, NOW.plusSeconds(1))
        assertEquals(ProfileResultStatus.APPLIED, recovered.status)
        assertTrue(recovered.duplicate)
        assertEquals("prof_synthetic_retry_0001", recovered.requestId)
        assertEquals(18L, recovered.revision)
        assertEquals(1, restartedTransport.profileResults.size)
        assertTrue(restartedPort.appliedEvents.isEmpty())
        assertEquals(18L, restartedSettings.remoteProfileState().revision)
    }

    @Test
    fun oldLocalProfileJsonWithout2_1FieldsDecodesWithoutLosingPrivateData() {
        val legacy = """{"schema":1,"wallpaperId":"city","motionEnabled":true,"selectionMode":"selected","selectedPackages":["com.example.a"],"order":["com.example.a"],"nickname":"דנה","recent":["com.example.recent"]}"""
        val decoded = ProfileCodec.decodeLocalDetailed(legacy) as? io.github.davidrotner.masach.data.profile.LocalProfileDecode.Valid
        assertNotNull(decoded)
        val stored = decoded!!.profile
        assertEquals("city", stored.snapshot.wallpaperId)
        assertEquals(setOf("com.example.a"), stored.snapshot.selectedPackages)
        assertEquals(emptySet<String>(), stored.snapshot.hiddenPackages)
        assertEquals("", stored.snapshot.roomName)
        assertNull(stored.snapshot.remoteWallpaperId)
        assertEquals(0L, stored.remoteRevision)
        assertNull(stored.remoteBaseline)
        assertEquals(listOf("com.example.recent"), stored.recent)
    }
}
