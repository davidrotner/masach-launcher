package io.github.davidrotner.masach.remote.session

import io.github.davidrotner.masach.remote.commands.CommandAction
import io.github.davidrotner.masach.remote.commands.CommandGate
import io.github.davidrotner.masach.remote.commands.CommandGateConfig
import io.github.davidrotner.masach.remote.commands.CommandPorts
import io.github.davidrotner.masach.remote.commands.CommandRejectionCode
import io.github.davidrotner.masach.remote.commands.CommandRole
import io.github.davidrotner.masach.remote.commands.CommandTerminal
import io.github.davidrotner.masach.remote.commands.ForegroundState
import io.github.davidrotner.masach.remote.commands.GateDecision
import io.github.davidrotner.masach.remote.commands.HomeControlPort
import io.github.davidrotner.masach.remote.commands.HostState
import io.github.davidrotner.masach.remote.commands.LinkControlPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalKind
import io.github.davidrotner.masach.remote.commands.LocalApprovalModalPort
import io.github.davidrotner.masach.remote.commands.LocalApprovalState
import io.github.davidrotner.masach.remote.commands.LocalFieldControlPort
import io.github.davidrotner.masach.remote.commands.LocalFieldTypingPolicy
import io.github.davidrotner.masach.remote.commands.PhysicalRemoteEvent
import io.github.davidrotner.masach.remote.commands.PlaybackProjection
import io.github.davidrotner.masach.remote.commands.PlaybackRoute
import io.github.davidrotner.masach.remote.commands.PlaybackSnapshot
import io.github.davidrotner.masach.remote.commands.PlaybackStatus
import io.github.davidrotner.masach.remote.commands.PlayerControlPort
import io.github.davidrotner.masach.remote.commands.RemoteControlStatus
import io.github.davidrotner.masach.remote.commands.ServerMessage
import io.github.davidrotner.masach.remote.commands.TerminalStatus
import io.github.davidrotner.masach.remote.commands.UpdateTerminal
import io.github.davidrotner.masach.remote.socket.HelloAck
import io.github.davidrotner.masach.remote.profile.ProfileApplyOutcome
import io.github.davidrotner.masach.remote.profile.ProfileCommit
import io.github.davidrotner.masach.remote.profile.ProfileContract
import io.github.davidrotner.masach.remote.profile.ProfileEditableFields
import io.github.davidrotner.masach.remote.profile.ProfileLocalState
import io.github.davidrotner.masach.remote.profile.ProfileRejection
import io.github.davidrotner.masach.remote.profile.ProfileRejectionCode
import io.github.davidrotner.masach.remote.profile.ProfileResult
import io.github.davidrotner.masach.remote.profile.ProfileResultStatus
import io.github.davidrotner.masach.remote.profile.ProfileWireValidation
import io.github.davidrotner.masach.remote.profile.RemoteProfileMapper
import io.github.davidrotner.masach.remote.profile.RemoteProfilePort
import io.github.davidrotner.masach.remote.socket.SocketContract
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCapability
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCaptureFailure
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCaptureOutcome
import io.github.davidrotner.masach.remote.screenshots.ScreenshotCapturePort
import io.github.davidrotner.masach.remote.screenshots.ScreenshotController
import io.github.davidrotner.masach.remote.screenshots.ScreenshotEffect
import io.github.davidrotner.masach.remote.screenshots.ScreenshotInvalidationReason
import io.github.davidrotner.masach.remote.screenshots.ScreenshotPhysicalDecision
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRequest
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultMessage
import io.github.davidrotner.masach.remote.screenshots.ScreenshotResultStatus
import io.github.davidrotner.masach.remote.screenshots.ScreenshotRuntimeContext
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUiState
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadJob
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadOutcome
import io.github.davidrotner.masach.remote.screenshots.ScreenshotUploadPort
import io.github.davidrotner.masach.remote.socket.SocketSendResult
import io.github.davidrotner.masach.remote.socket.TvCatalogApp
import io.github.davidrotner.masach.remote.socket.TvDeviceCapabilities
import io.github.davidrotner.masach.remote.socket.TvDeviceState
import io.github.davidrotner.masach.remote.socket.TvPlaybackState
import io.github.davidrotner.masach.remote.socket.TvRemoteState
import io.github.davidrotner.masach.remote.transfers.video.VideoTransferContract
import io.github.davidrotner.masach.remote.updates.ContractChannel
import io.github.davidrotner.masach.remote.updates.OwnerPhoneUpdateCommandPort
import io.github.davidrotner.masach.remote.updates.RemoteUpdateBridge
import io.github.davidrotner.masach.remote.updates.RemoteUpdateCommandOutcome
import io.github.davidrotner.masach.remote.updates.RemoteUpdateEngine
import io.github.davidrotner.masach.remote.updates.RemoteUpdateIdentity
import io.github.davidrotner.masach.remote.updates.RemoteUpdateSession
import io.github.davidrotner.masach.remote.updates.RemoteUpdateStateOutcome
import java.time.Clock
import java.time.Instant

/** A raw Home-visible app entry before strict catalog label/package validation. */
data class HomeCatalogEntry(
    val packageId: String,
    val label: String,
)

/**
 * Sanitizes the live visible-app projection: preserves Home display order,
 * removes controls, trims/caps labels to 128 code points, falls back to a
 * bounded package-id label when blank, dedupes package ids and caps at 512.
 */
fun buildVisibleCatalog(entries: List<HomeCatalogEntry>): List<TvCatalogApp> {
    val out = ArrayList<TvCatalogApp>(minOf(entries.size, SocketContract.MAX_CATALOG_APPS))
    val seen = HashSet<String>()
    for (entry in entries) {
        if (out.size >= SocketContract.MAX_CATALOG_APPS) break
        val packageId = entry.packageId
        if (!io.github.davidrotner.masach.remote.commands.CommandContract.isPackageName(packageId)) continue
        if (!seen.add(packageId)) continue
        val label = sanitizeCatalogLabel(entry.label, packageId)
        out += TvCatalogApp(packageId, label)
    }
    return out
}

internal fun sanitizeCatalogLabel(raw: String, packageId: String): String {
    val filtered = buildString(raw.length) {
        var index = 0
        while (index < raw.length) {
            val cp = raw.codePointAt(index)
            index += Character.charCount(cp)
            if (cp == 0x7F || cp < 0x20) continue
            if (cp <= 0xFFFF) {
                append(cp.toChar())
            } else {
                append(Character.toChars(cp))
            }
        }
    }.trim()
    val candidate = takeCodePoints(filtered, SocketContract.MAX_CATALOG_LABEL_CODE_POINTS)
    if (candidate.isNotBlank()) return candidate
    return takeCodePoints(packageId, SocketContract.MAX_CATALOG_LABEL_CODE_POINTS)
        .ifBlank { "app" }
}

private fun takeCodePoints(value: String, max: Int): String {
    if (value.codePointCount(0, value.length) <= max) return value
    var index = 0
    var count = 0
    while (index < value.length && count < max) {
        index += Character.charCount(value.codePointAt(index))
        count++
    }
    return value.substring(0, index)
}

data class RemoteSessionIdentity(
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val instanceId: String,
    val channel: ContractChannel,
    val gitRevision: String? = null,
)

/** Outgoing transport seam implemented by the real TvSocketClient wrapper. */
interface RemoteSessionTransport {
    fun sendState(state: TvDeviceState): SocketSendResult
    fun sendAppCatalog(catalogRevision: Int, visibleApps: List<TvCatalogApp>): SocketSendResult
    fun acknowledgeCommand(terminal: CommandTerminal): SocketSendResult
    fun acknowledgeUpdate(terminal: UpdateTerminal): SocketSendResult
    fun sendUpdateState(json: String): SocketSendResult
    fun acknowledgeProfile(result: ProfileResult): SocketSendResult = SocketSendResult.NotConnected
    fun acknowledgeScreenshot(result: ScreenshotResultMessage): SocketSendResult = SocketSendResult.NotConnected
}

/**
 * Shared Android TV 2.0 protocol coordinator:
 * - one CommandGate for commands and update.command (shared sequence/dedupe);
 * - authenticated per-command role/grantId from the signed envelope;
 * - live app.catalog projection with per-connection monotonic revision;
 * - truthful device state (foreground, local approval modal, playback);
 * - owner update bridge/result/state;
 * - playback projection that only reports playing after built-in first frame.
 */
class RemoteSessionCoordinator(
    private val identity: RemoteSessionIdentity,
    private val transport: RemoteSessionTransport,
    home: HomeControlPort,
    link: LinkControlPort,
    player: PlayerControlPort,
    localApproval: LocalApprovalModalPort,
    updateEngine: RemoteUpdateEngine,
    private val clock: Clock = Clock.systemUTC(),
    config: CommandGateConfig = CommandGateConfig(),
    initialState: HostState = HostState(),
    initialCatalog: List<HomeCatalogEntry> = emptyList(),
    private val capabilities: TvDeviceCapabilities = TvDeviceCapabilities(),
    profileRevision: Long = 0L,
    private val profilePort: RemoteProfilePort? = null,
    private val monotonicMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val localField: LocalFieldControlPort? = null,
    private val screenshotCapture: ScreenshotCapturePort? = null,
    private val screenshotUpload: ScreenshotUploadPort? = null,
    private val screenshotCaptureSafe: () -> Boolean = { true },
    private val screenshotCanShowUi: () -> Boolean = { true },
    private val screenshotProtectedContent: () -> Boolean = { false },
    private val onScreenshotUiState: (ScreenshotUiState) -> Unit = {},
    private val screenshotRequestSafe: () -> Boolean = screenshotCaptureSafe,
    private val sensitiveContentGeneration: () -> Long = { 0L },
) {
    private val updateIdentity = RemoteUpdateIdentity(
        deviceId = identity.deviceId,
        roomId = identity.roomId,
        channel = identity.channel,
        gitRevision = identity.gitRevision,
    )

    private val fieldTypingPolicy = LocalFieldTypingPolicy(
        actionSupported = CommandAction.FIELD_TYPE in capabilities.supportedActions,
        supported = capabilities.localFieldTyping.supported,
        fieldTokens = capabilities.localFieldTyping.fieldTokens,
        maxTextLength = capabilities.localFieldTyping.maxTextLength,
    )

    private val gate = CommandGate(
        config = config.copy(localFieldTyping = fieldTypingPolicy),
        ports = CommandPorts(
            home = home,
            link = link,
            player = player,
            update = OwnerPhoneUpdateCommandPort(updateEngine),
            localApproval = localApproval,
            localField = localField,
        ),
        instanceId = identity.instanceId,
        role = CommandRole.ROOM_OWNER,
        connectionId = null,
        initialState = initialState,
    )
    private val updateBridge = RemoteUpdateBridge(updateIdentity, updateEngine, gate)
    private val playback = PlaybackProjection()
    private val screenshots = ScreenshotController()
    private var screenshotUi: ScreenshotUiState = ScreenshotUiState.Idle
    private var feedbackSequence: Long = 0L

    private var baseHost: HostState = initialState
    private var playbackFailureCode: String? = null
    private var connected: Boolean = false
    private var connectionId: String? = null
    private var hubAppCatalogSupported: Boolean = false
    private var catalogRevision: Int = 0
    private var catalog: List<TvCatalogApp> = buildVisibleCatalog(initialCatalog)
    private var sentCatalogSignature: String? = null
    private var lastDeviceSignature: String? = null
    private var stateRevision: Long = 0L
    private var localProfileRevision: Long = profileRevision
    private var lastUpdateStateJson: String? = null

    private data class CachedProfileOutcome(
        val fingerprint: String,
        val receivedMonoMs: Long,
        val result: ProfileResult,
    )

    private data class ServerTimeSync(
        val serverTime: Instant,
        val monotonicAtSyncMs: Long,
    )

    private val profileDedupe = LinkedHashMap<String, CachedProfileOutcome>()
    private var serverTimeSync: ServerTimeSync? = null

    val appCatalogSupported: Boolean get() = hubAppCatalogSupported
    val currentCatalogRevision: Int get() = catalogRevision
    val currentStateRevision: Long get() = stateRevision
    val pendingApprovalRequestId: String? get() = gate.pendingApprovalRequestId
    val playbackSnapshot: PlaybackSnapshot get() = playback.snapshot

    @Synchronized
    fun updateHostState(state: HostState) {
        baseHost = state
        invalidateScreenshotIfNeeded(now())
        publishDeviceState()
    }

    @Synchronized
    fun updateCatalog(entries: List<HomeCatalogEntry>) {
        val sanitized = buildVisibleCatalog(entries)
        if (sanitized == catalog) return
        catalog = sanitized
        sendCatalogIfNeeded(force = false)
    }

    @Synchronized
    fun onHelloAck(ack: HelloAck, now: Instant = now()) {
        if (ack.deviceId != identity.deviceId || ack.instanceId != identity.instanceId) return
        val staleScreenshotEffects = screenshots.onConnectionClosed()
        processScreenshotEffects(staleScreenshotEffects, now)
        connectionId = ack.connectionId
        connected = true
        serverTimeSync = ServerTimeSync(ack.serverTime, monotonicMs())
        localProfileRevision = try {
            profilePort?.readLocalState()?.revision ?: localProfileRevision
        } catch (_: RuntimeException) {
            localProfileRevision
        }
        hubAppCatalogSupported = ack.appCatalog
        catalogRevision = 0
        sentCatalogSignature = null
        lastDeviceSignature = null
        lastUpdateStateJson = null
        gate.beginConnection(ack.connectionId, identity.instanceId, CommandRole.ROOM_OWNER, now)
        publishDeviceState(force = true)
        sendCatalogIfNeeded(force = true)
        publishUpdateState(force = true)
    }

    @Synchronized
    fun onConnectionClosed(now: Instant = now()) {
        val effects = screenshots.onConnectionClosed()
        connected = false
        connectionId = null
        sentCatalogSignature = null
        lastDeviceSignature = null
        lastUpdateStateJson = null
        baseHost = baseHost.copy(localField = null)
        processScreenshotEffects(effects, now)
        gate.connectionClosed(now)
    }

    @Synchronized
    fun handleCommand(command: ServerMessage.Command, now: Instant = now()) {
        // Remote input has a two-second TTL. Compare it on the authenticated
        // hub timeline even when the TV wall clock runs ahead.
        val decision = gate.handle(command, serverAlignedNow(now))
        when (decision) {
            is GateDecision.Command -> {
                transport.acknowledgeCommand(decision.terminal)
                if (command.action == io.github.davidrotner.masach.remote.commands.CommandAction.STOP_PLAYBACK) {
                    publishDeviceState()
                }
            }
            is GateDecision.AwaitingApproval -> publishDeviceState(force = true)
            is GateDecision.Update -> transport.acknowledgeUpdate(decision.terminal)
            is GateDecision.DuplicateConflict,
            is GateDecision.RejectedUnparseable,
            GateDecision.Ignored,
            -> Unit
        }
    }

    @Synchronized
    fun handleCancel(cancel: ServerMessage.Cancel, now: Instant = now()) {
        val decision = gate.handle(cancel, now)
        if (decision is GateDecision.Command) {
            transport.acknowledgeCommand(decision.terminal)
            publishDeviceState(force = true)
        }
    }

    @Synchronized
    fun handleUpdateCommand(command: ServerMessage.UpdateCommand, now: Instant = now()) {
        val session = updateSession(role = command.role, grantId = command.grantId) ?: return
        when (val outcome = updateBridge.handleUpdateCommand(command, session, now)) {
            is RemoteUpdateCommandOutcome.Result -> {
                transport.acknowledgeUpdate(outcome.terminal)
                publishUpdateState()
            }
            is RemoteUpdateCommandOutcome.DuplicateConflict,
            is RemoteUpdateCommandOutcome.SessionRejected,
            RemoteUpdateCommandOutcome.Ignored,
            -> Unit
        }
    }

    /**
     * TV-side 2.1 profile.commit algorithm (contracts/PROFILE-2.1.md §2.4):
     * idempotent requestId memory with a stable operation fingerprint
     * (transport timestamps/connection excluded), durable applied receipt
     * recovery for reconnect, monotonic elapsed expiry aligned to the hub
     * hello server clock, local lock/approval-modal check, revision+ETag
     * recheck, schema/semantic validation, atomic ProfileStore persistence with
     * next revision+receipt, then profile.result and an immediate state with
     * the new profileRevision. Never acknowledges before synchronous
     * persistence succeeds; a lost acknowledgement after persistence leaves the
     * new local revision and receipt durable for fail-closed recovery.
     */
    @Synchronized
    fun handleProfileCommit(commit: ProfileCommit, now: Instant = now()): ProfileResult {
        val monoNow = monotonicMs()
        purgeProfileDedupe(monoNow)
        val currentConnection = if (connected) connectionId else null
        val port = profilePort
        val statePreview = readProfileLocalState()
        val previewRevision = statePreview?.revision ?: localProfileRevision
        val fingerprint = profileCommitFingerprint(commit)

        // Idempotent duplicate memory and durable applied receipt are checked
        // before transport-envelope validation/expiry so a replayed operation
        // after reconnect with fresh connection/timestamps is answered
        // duplicate:true without reapplying or leaking a stale-instance error.
        if (currentConnection != null) {
            val cached = profileDedupe[commit.requestId]
            if (cached != null) {
                val replay = if (cached.fingerprint != fingerprint) {
                    rejectedProfileResult(
                        commit.requestId,
                        ProfileRejectionCode.DUPLICATE_CONFLICT,
                        now,
                        previewRevision,
                    )
                } else {
                    cached.result.copy(duplicate = true)
                }
                transport.acknowledgeProfile(replay)
                return replay
            }
            val durable = try {
                port?.readDurableAppliedReceipt()
            } catch (_: RuntimeException) {
                null
            }
            if (durable != null) {
                val receiptResult = durable.result
                val ageMs = try {
                    java.time.Duration.between(receiptResult.completedAt, now).toMillis()
                } catch (_: ArithmeticException) {
                    -1L
                }
                val fresh = ageMs in 0L..ProfileContract.DEDUPE_WINDOW_MS
                if (fresh) {
                    if (durable.operationFingerprint == fingerprint) {
                        val localStillClean = statePreview != null &&
                            statePreview.revision == receiptResult.revision &&
                            statePreview.remoteBaseline != null &&
                            statePreview.snapshot == statePreview.remoteBaseline
                        if (localStillClean) {
                            val replay = receiptResult.copy(
                                requestId = commit.requestId,
                                duplicate = true,
                            )
                            transport.acknowledgeProfile(replay)
                            cacheProfileResult(
                                commit.requestId,
                                fingerprint,
                                monoNow,
                                receiptResult.copy(
                                    requestId = commit.requestId,
                                    duplicate = false,
                                ),
                            )
                            return replay
                        }
                    } else if (durable.requestId == commit.requestId) {
                        val conflict = rejectedProfileResult(
                            commit.requestId,
                            ProfileRejectionCode.DUPLICATE_CONFLICT,
                            now,
                            previewRevision,
                        )
                        transport.acknowledgeProfile(conflict)
                        return conflict
                    }
                }
            }
        }

        if (currentConnection == null ||
            commit.connectionId != currentConnection ||
            commit.targetInstanceId != identity.instanceId
        ) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.STALE_INSTANCE,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        if (!serverAlignedNow(now).isBefore(commit.expiresAt)) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.EXPIRED,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        if (port == null) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.PROFILE_LOCKED,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        val activeModal = gate.activeModalKind
        if (activeModal != null || baseHost.localApproval.active) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.APPROVAL_MODAL_ACTIVE,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }
        if (baseHost.profileLocked ||
            baseHost.foreground != ForegroundState.HOME ||
            baseHost.remote != RemoteControlStatus.ACTIVE
        ) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.PROFILE_LOCKED,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        val localState = statePreview ?: run {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.PROFILE_LOCKED,
                now,
                previewRevision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }
        localProfileRevision = localState.revision
        if (commit.expectedRevision != localState.revision ||
            commit.expectedEtag != ProfileContract.ownerEtag(localState.revision)
        ) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.REVISION_MISMATCH,
                now,
                localState.revision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        val issue = ProfileWireValidation.validate(commit.profile)
        if (issue != null) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.INVALID_PROFILE,
                now,
                localState.revision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }
        val proposed = RemoteProfileMapper.toLocalSnapshot(commit.profile, localState.snapshot)
        if (RemoteProfileMapper.validateLocalSnapshot(proposed).isNotEmpty()) {
            val result = rejectedProfileResult(
                commit.requestId,
                ProfileRejectionCode.INVALID_PROFILE,
                now,
                localState.revision,
            )
            transport.acknowledgeProfile(result)
            cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
            return result
        }

        val outcome = try {
            port.applyRemoteProfileWithReceipt(
                expectedRevision = localState.revision,
                proposed = proposed,
                requestId = commit.requestId,
                operationFingerprint = fingerprint,
                completedAt = now,
            )
        } catch (_: RuntimeException) {
            ProfileApplyOutcome.StorageFailure
        }
        return when (outcome) {
            is ProfileApplyOutcome.Applied -> {
                val expectedNext = localState.revision + 1L
                if (outcome.revision != expectedNext) {
                    val result = rejectedProfileResult(
                        commit.requestId,
                        ProfileRejectionCode.PROFILE_LOCKED,
                        now,
                        localState.revision,
                    )
                    transport.acknowledgeProfile(result)
                    cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
                    result
                } else {
                    localProfileRevision = outcome.revision
                    val result = ProfileResult(
                        requestId = commit.requestId,
                        status = ProfileResultStatus.APPLIED,
                        completedAt = now,
                        duplicate = false,
                        revision = outcome.revision,
                        etag = ProfileContract.ownerEtag(outcome.revision),
                        rejection = null,
                    )
                    transport.acknowledgeProfile(result)
                    cacheProfileResult(
                        commit.requestId,
                        fingerprint,
                        monoNow,
                        result,
                    )
                    try {
                        port.onRemoteProfileApplied(outcome.revision, outcome.snapshot)
                    } catch (_: RuntimeException) {
                        // Persistence already succeeded; UI refresh is best effort.
                    }
                    publishDeviceState(force = true)
                    result
                }
            }
            is ProfileApplyOutcome.Stale -> {
                localProfileRevision = outcome.currentRevision
                val result = rejectedProfileResult(
                    commit.requestId,
                    ProfileRejectionCode.REVISION_MISMATCH,
                    now,
                    outcome.currentRevision,
                )
                transport.acknowledgeProfile(result)
                cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
                result
            }
            is ProfileApplyOutcome.Conflict -> {
                localProfileRevision = outcome.currentRevision
                val result = rejectedProfileResult(
                    commit.requestId,
                    ProfileRejectionCode.REVISION_MISMATCH,
                    now,
                    outcome.currentRevision,
                )
                transport.acknowledgeProfile(result)
                cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
                result
            }
            is ProfileApplyOutcome.Rejected -> {
                val result = rejectedProfileResult(
                    commit.requestId,
                    ProfileRejectionCode.INVALID_PROFILE,
                    now,
                    localState.revision,
                )
                transport.acknowledgeProfile(result)
                cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
                result
            }
            ProfileApplyOutcome.StorageFailure -> {
                val result = rejectedProfileResult(
                    commit.requestId,
                    ProfileRejectionCode.PROFILE_LOCKED,
                    now,
                    localState.revision,
                )
                transport.acknowledgeProfile(result)
                cacheProfileResult(commit.requestId, fingerprint, monoNow, result)
                result
            }
        }
    }

    private fun serverAlignedNow(fallback: Instant): Instant {
        val sync = serverTimeSync ?: return fallback
        val elapsed = (monotonicMs() - sync.monotonicAtSyncMs).coerceAtLeast(0L)
        return try {
            sync.serverTime.plusMillis(elapsed)
        } catch (_: ArithmeticException) {
            fallback
        } catch (_: java.time.DateTimeException) {
            fallback
        }
    }

    private fun readProfileLocalState(): ProfileLocalState? = try {
        profilePort?.readLocalState()
    } catch (_: RuntimeException) {
        null
    }

    private fun rejectedProfileResult(
        requestId: String,
        code: ProfileRejectionCode,
        now: Instant,
        revision: Long,
    ): ProfileResult {
        val safeRevision = revision.coerceAtLeast(0L)
        localProfileRevision = safeRevision
        return ProfileResult(
            requestId = requestId,
            status = ProfileResultStatus.REJECTED,
            completedAt = now,
            duplicate = false,
            revision = safeRevision,
            etag = ProfileContract.ownerEtag(safeRevision),
            rejection = ProfileRejection(code),
        )
    }

    private fun cacheProfileResult(
        requestId: String,
        fingerprint: String,
        receivedMonoMs: Long,
        result: ProfileResult,
    ) {
        profileDedupe.remove(requestId)
        profileDedupe[requestId] = CachedProfileOutcome(fingerprint, receivedMonoMs, result)
        while (profileDedupe.size > 512) {
            val iterator = profileDedupe.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    private fun purgeProfileDedupe(monoNow: Long) {
        val iterator = profileDedupe.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            val age = monoNow - entry.receivedMonoMs
            if (age < 0L || age >= ProfileContract.DEDUPE_WINDOW_MS) iterator.remove()
        }
    }

    /** Stable operation identity: excludes connection, requestId and transport timestamps. */
    private fun profileCommitFingerprint(commit: ProfileCommit): String {
        val p = commit.profile
        return io.github.davidrotner.masach.remote.commands.CommandDigest.sha256Hex(
            buildString {
                append(commit.expectedRevision).append('|')
                append(commit.expectedEtag).append('|')
                append(p.schemaVersion).append('|')
                append(p.selectionMode.wireValue).append('|')
                append(p.order.size).append(':')
                p.order.forEach { append(it.length).append(':').append(it).append(',') }
                append('|')
                append(p.hidden.size).append(':')
                p.hidden.forEach { append(it.length).append(':').append(it).append(',') }
                append('|')
                append(p.wallpaperId.length).append(':').append(p.wallpaperId).append('|')
                append(p.motionEnabled).append('|')
                append(p.nickname.length).append(':').append(p.nickname).append('|')
                append(p.roomName.length).append(':').append(p.roomName)
            }
        )
    }

    @Synchronized
    fun onLocalApprovalModalOpened(kind: LocalApprovalKind, now: Instant = now()) {
        if (kind != LocalApprovalKind.SCREENSHOT && screenshots.hasActiveRequest) {
            val ctx = screenshotContext()
            val effects = screenshots.invalidate(ScreenshotInvalidationReason.LOCAL_OVERLAY, now, ctx)
            processScreenshotEffects(effects, now)
        }
        // Every local approval modal (including SCREENSHOT) blurs the nickname
        // field; a fresh focusId is required after it closes.
        baseHost = baseHost.copy(localField = null)
        val result = gate.onLocalApprovalModalOpened(kind, now)
        for (terminal in result.cleared) transport.acknowledgeCommand(terminal)
        publishDeviceState(force = true)
    }

    @Synchronized
    fun onLocalApprovalModalClosed(kind: LocalApprovalKind, outcome: String, now: Instant = now()) {
        val terminal = gate.onLocalApprovalModalClosed(now)
        if (terminal != null) transport.acknowledgeCommand(terminal)
        baseHost = baseHost.copy(localField = null)
        publishDeviceState(force = true)
    }

    @Synchronized
    fun onPhysicalRemoteEvent(event: PhysicalRemoteEvent, now: Instant = now()): GateDecision? {
        if (screenshots.isAwaitingPhysicalApproval) {
            val physical = if (event === PhysicalRemoteEvent.OK) {
                ScreenshotPhysicalDecision.APPROVE
            } else {
                ScreenshotPhysicalDecision.REJECT
            }
            processScreenshotEffects(
                screenshots.onPhysicalDecision(physical, now, screenshotContext()),
                now,
            )
            publishDeviceState(force = true)
            return null
        }
        val decision = gate.onPhysicalRemoteEvent(event, now)
        if (decision is GateDecision.Command) transport.acknowledgeCommand(decision.terminal)
        publishDeviceState(force = true)
        return decision
    }

    @Synchronized
    fun tick(now: Instant = now()): GateDecision? {
        val screenshotEffects = screenshots.tick(now, screenshotContext())
        if (screenshotEffects.isNotEmpty()) {
            processScreenshotEffects(screenshotEffects, now)
            publishDeviceState(force = true)
        }
        val decision = gate.tick(now)
        if (decision is GateDecision.Command) {
            transport.acknowledgeCommand(decision.terminal)
            publishDeviceState(force = true)
        }
        return decision
    }

    /**
     * Handles one WSS screenshot.request from the authenticated live hub.
     * Fails closed unless capability, connection/instance, expiry and active
     * Home capture scope are all valid; otherwise opens a fresh physical
     * per-request modal and never captures automatically.
     */
    @Synchronized
    fun handleScreenshotRequest(request: ScreenshotRequest, now: Instant = now()) {
        val effects = screenshots.handleRequest(
            request,
            now,
            screenshotContext(allowLocalFieldForRequest = request.approvalMode != io.github.davidrotner.masach.remote.screenshots.ScreenshotContract.OWNER_MODE),
        )
        if (effects.any { it is ScreenshotEffect.ShowApproval }) {
            // A valid Home-only approval blurs the nickname field before the
            // modal can render/capture; the old focusId can never survive it.
            baseHost = baseHost.copy(localField = null)
        }
        processScreenshotEffects(effects, now)
        if (effects.isNotEmpty()) publishDeviceState(force = true)
    }

    @Synchronized
    fun onScreenshotPhysicalDecision(
        decision: ScreenshotPhysicalDecision,
        now: Instant = now(),
    ) {
        val effects = screenshots.onPhysicalDecision(decision, now, screenshotContext())
        processScreenshotEffects(effects, now)
        if (effects.isNotEmpty()) publishDeviceState(force = true)
    }

    @Synchronized
    fun onScreenshotCaptureResult(
        token: Long,
        outcome: ScreenshotCaptureOutcome,
        now: Instant = now(),
    ) {
        val effects = screenshots.onCaptureResult(token, outcome, now, screenshotContext())
        processScreenshotEffects(effects, now)
        if (effects.isNotEmpty()) publishDeviceState(force = true)
    }

    @Synchronized
    fun onScreenshotUploadResult(
        token: Long,
        outcome: ScreenshotUploadOutcome,
        now: Instant = now(),
    ) {
        val effects = screenshots.onUploadResult(token, outcome, now, screenshotContext())
        processScreenshotEffects(effects, now)
        if (effects.isNotEmpty()) publishDeviceState(force = true)
    }

    @Synchronized
    fun onScreenshotTick(now: Instant = now()) {
        val effects = screenshots.tick(now, screenshotContext())
        if (effects.isNotEmpty()) {
            processScreenshotEffects(effects, now)
            publishDeviceState(force = true)
        }
    }

    @Synchronized
    fun invalidateScreenshot(reason: ScreenshotInvalidationReason, now: Instant = now()) {
        invalidateScreenshotWithReason(reason, now)
    }

    /** Fail-closed hook called before any private transfer fetch/display. */
    @Synchronized
    fun onPrivateContentVisible(now: Instant = now()) {
        invalidateScreenshotWithReason(ScreenshotInvalidationReason.PRIVATE_CONTENT, now)
    }

    @Synchronized
    fun onScreenshotCaptureSafeChanged(safe: Boolean, now: Instant = now()) {
        if (!safe) invalidateScreenshotWithReason(ScreenshotInvalidationReason.FOCUS_LOST, now)
    }

    private fun invalidateScreenshotWithReason(reason: ScreenshotInvalidationReason, now: Instant) {
        if (!screenshots.hasActiveRequest) return
        val effects = screenshots.invalidate(reason, now, screenshotContext())
        processScreenshotEffects(effects, now)
        publishDeviceState(force = true)
    }

    @Synchronized
    fun currentScreenshotUiState(): ScreenshotUiState = screenshotUi

    private fun invalidateScreenshotIfNeeded(now: Instant) {
        if (!screenshots.hasActiveRequest) return
        val ctx = screenshotContext()
        val reason = when {
            !ctx.authorizationValid || ctx.liveConnectionId != screenshots.boundConnectionId() ->
                ScreenshotInvalidationReason.SESSION_CHANGED
            screenshots.boundRoomFingerprint() != ctx.roomFingerprint ->
                ScreenshotInvalidationReason.ROOM_CHANGED
            ctx.externalAppForeground -> ScreenshotInvalidationReason.EXTERNAL_APP
            ctx.protectedContent -> ScreenshotInvalidationReason.PROTECTED_CONTENT
            !ctx.homeCaptureSafe -> ScreenshotInvalidationReason.FOCUS_LOST
            else -> null
        } ?: return
        val effects = screenshots.invalidate(reason, now, ctx)
        processScreenshotEffects(effects, now)
    }

    private fun screenshotContext(
        allowLocalFieldForRequest: Boolean = false,
    ): ScreenshotRuntimeContext {
        val composed = composeHost(baseHost, playback.snapshot)
        val activeModal = gate.activeModalKind
        val baseApprovalKind = if (composed.localApproval.active) composed.localApproval.kind else null
        val otherModal = (activeModal != null && activeModal != LocalApprovalKind.SCREENSHOT) ||
            (baseApprovalKind != null && baseApprovalKind != LocalApprovalKind.SCREENSHOT)
        val protectedNow = runCatching { screenshotProtectedContent() }.getOrDefault(true)
        val surfaceSafe = runCatching {
            if (allowLocalFieldForRequest) screenshotRequestSafe() else screenshotCaptureSafe()
        }.getOrDefault(false)
        val canShow = runCatching { screenshotCanShowUi() }.getOrDefault(false)
        val live = if (connected) connectionId else null
        val cleanHome = composed.foreground == ForegroundState.HOME &&
            composed.remote == RemoteControlStatus.ACTIVE &&
            !composed.localApproval.active &&
            (allowLocalFieldForRequest || composed.localField == null)
        // Home truthfully reports its own screenshot approval modal while the
        // physical prompt is open; that modal must not self-cancel the request,
        // but every other overlay/modal remains fail-closed.
        val ownScreenshotModal = !allowLocalFieldForRequest &&
            screenshots.hasActiveRequest &&
            composed.foreground == ForegroundState.APPROVAL_MODAL &&
            composed.remote == RemoteControlStatus.APPROVAL_MODAL &&
            composed.localApproval.active &&
            composed.localApproval.kind == LocalApprovalKind.SCREENSHOT &&
            composed.localField == null
        val homeSafe = connected &&
            !otherModal &&
            !protectedNow &&
            surfaceSafe &&
            (cleanHome || ownScreenshotModal)
        val cap = capabilities.homeScreenshot
        val generation = runCatching { sensitiveContentGeneration() }.getOrDefault(0L)
        return ScreenshotRuntimeContext(
            capability = ScreenshotCapability(
                supported = cap.supported,
                format = cap.format,
                maxBytes = cap.maxBytes,
                maxWidth = cap.maxWidth,
                maxHeight = cap.maxHeight,
                requiresPhysicalApprovalPerCapture = cap.requiresPhysicalApprovalPerCapture,
                homeWindowOnly = cap.homeWindowOnly,
            ),
            deviceId = identity.deviceId,
            instanceId = identity.instanceId,
            liveConnectionId = live,
            roomFingerprint = identity.roomId + "\u0001" + baseHost.roomName,
            authorizationValid = connected && live != null,
            homeCaptureSafe = homeSafe,
            externalAppForeground = composed.foreground == ForegroundState.EXTERNAL_APP,
            protectedContent = protectedNow,
            canShowApprovalUi = canShow && connected,
            canSendResult = connected && live != null,
            sensitiveContentGeneration = generation,
        )
    }

    private fun processScreenshotEffects(effects: List<ScreenshotEffect>, now: Instant) {
        for (effect in effects) {
            when (effect) {
                is ScreenshotEffect.OpenLocalApprovalGate -> {
                    if (gate.activeModalKind != LocalApprovalKind.SCREENSHOT) {
                        val result = gate.onLocalApprovalModalOpened(LocalApprovalKind.SCREENSHOT, now)
                        for (terminal in result.cleared) transport.acknowledgeCommand(terminal)
                    }
                }
                is ScreenshotEffect.ShowApproval -> {
                    setScreenshotUi(
                        ScreenshotUiState.AwaitingApproval(
                            requestId = effect.request.requestId,
                            expiresAt = effect.request.expiresAt,
                            maxBytes = effect.request.maxBytes,
                        )
                    )
                }
                is ScreenshotEffect.HideApproval -> {
                    val current = screenshotUi
                    if (current is ScreenshotUiState.AwaitingApproval &&
                        current.requestId == effect.requestId
                    ) {
                        setScreenshotUi(ScreenshotUiState.Idle)
                    }
                }
                is ScreenshotEffect.CloseLocalApprovalGate -> {
                    if (gate.activeModalKind == LocalApprovalKind.SCREENSHOT) {
                        gate.onLocalApprovalModalClosed(now)
                    }
                }
                is ScreenshotEffect.SendResult -> {
                    if (connected &&
                        connectionId == effect.connectionId &&
                        effect.result.deviceId == identity.deviceId &&
                        effect.result.instanceId == identity.instanceId
                    ) {
                        transport.acknowledgeScreenshot(effect.result)
                    }
                }
                is ScreenshotEffect.StartCapture -> {
                    val port = screenshotCapture
                    if (port == null) {
                        val token = effect.attempt.token
                        val effects2 = screenshots.onCaptureResult(
                            token,
                            ScreenshotCaptureOutcome.Failed(ScreenshotCaptureFailure.CAPTURE_FAILED),
                            now,
                            screenshotContext(),
                        )
                        processScreenshotEffects(effects2, now)
                    } else {
                        val attempt = effect.attempt
                        port.capture(
                            attempt,
                            { isScreenshotCaptureKeep(attempt.token) },
                        ) { token, outcome ->
                            onScreenshotCaptureResult(token, outcome, now())
                        }
                    }
                }
                is ScreenshotEffect.CancelCapture -> screenshotCapture?.cancel(effect.token)
                is ScreenshotEffect.StartUpload -> {
                    val port = screenshotUpload
                    if (port == null) {
                        val token = effect.job.token
                        val effects2 = screenshots.onUploadResult(
                            token,
                            ScreenshotUploadOutcome.Failed(),
                            now,
                            screenshotContext(),
                        )
                        processScreenshotEffects(effects2, now)
                    } else {
                        val job = effect.job
                        port.upload(
                            job,
                            { isScreenshotUploadCancelled(job.token) },
                        ) { token, outcome ->
                            onScreenshotUploadResult(token, outcome, now())
                        }
                    }
                }
                is ScreenshotEffect.CancelUpload -> screenshotUpload?.cancel(effect.token)
                is ScreenshotEffect.Feedback -> {
                    feedbackSequence += 1L
                    setScreenshotUi(ScreenshotUiState.Feedback(feedbackSequence, effect.sent))
                }
            }
        }
    }

    @Synchronized
    private fun isScreenshotCaptureKeep(token: Long): Boolean {
        if (screenshots.activeCaptureToken() != token) return false
        val ctx = screenshotContext()
        return ctx.authorizationValid &&
            screenshots.boundConnectionId() == ctx.liveConnectionId &&
            screenshots.boundRoomFingerprint() == ctx.roomFingerprint &&
            screenshots.boundSensitiveContentGeneration() == ctx.sensitiveContentGeneration &&
            ctx.homeCaptureSafe &&
            !ctx.externalAppForeground &&
            !ctx.protectedContent
    }

    @Synchronized
    private fun isScreenshotUploadCancelled(token: Long): Boolean {
        if (screenshots.activeUploadToken() != token) return true
        val ctx = screenshotContext()
        return !ctx.authorizationValid ||
            screenshots.boundConnectionId() != ctx.liveConnectionId ||
            screenshots.boundRoomFingerprint() != ctx.roomFingerprint ||
            screenshots.boundSensitiveContentGeneration() != ctx.sensitiveContentGeneration ||
            !ctx.homeCaptureSafe ||
            ctx.externalAppForeground ||
            ctx.protectedContent
    }

    private fun setScreenshotUi(state: ScreenshotUiState) {
        if (screenshotUi == state) return
        screenshotUi = state
        runCatching { onScreenshotUiState(state) }
    }

    @Synchronized
    fun onLinkRouted(requestId: String, disposition: io.github.davidrotner.masach.remote.commands.LinkDisposition) {
        playbackFailureCode = null
        playback.onLinkRouted(requestId, disposition)
        publishDeviceState()
    }

    /**
     * Projects a verified video transfer into the same built-in player opening
     * state without claiming playing; only a matching first-frame callback may
     * transition it to PLAYING.
     */
    @Synchronized
    fun onVideoPlaybackOpening(requestId: String, now: Instant = now()) {
        if (!VideoTransferContract.isOpaqueId(requestId)) return
        playbackFailureCode = null
        playback.onBuiltInPlayerOpening(requestId)
        publishDeviceState()
    }

    @Synchronized
    fun onFirstFrame(requestId: String, at: Instant) {
        if (!playback.onFirstFrameEvent(requestId, PlaybackRoute.BUILT_IN_PLAYER, at)) return
        playbackFailureCode = null
        publishDeviceState()
    }

    @Synchronized
    fun onPlaybackFailed(failureCode: String?) {
        playback.onFailed()
        playbackFailureCode = failureCode?.takeIf { it in TvPlaybackState.LINK_FAILURE_CODES } ?: "device_busy"
        publishDeviceState()
    }

    @Synchronized
    fun onPlaybackStopped() {
        playback.onStopped()
        playbackFailureCode = null
        publishDeviceState()
    }

    @Synchronized
    fun publishUpdateState(force: Boolean = false) {
        if (!connected) return
        val session = updateSession(CommandRole.ROOM_OWNER, grantId = null) ?: return
        val outcome = updateBridge.encodeUpdateState(session, now())
        if (outcome !is RemoteUpdateStateOutcome.Encoded) return
        if (!force && outcome.message == lastUpdateStateJson) return
        if (transport.sendUpdateState(outcome.message) is SocketSendResult.Sent) {
            lastUpdateStateJson = outcome.message
        }
    }

    private fun publishDeviceState(force: Boolean = false) {
        if (!connected) return
        gate.updateHostState(composeHost(baseHost, playback.snapshot))
        val host = gate.currentHostState()
        val snapshot = playback.snapshot
        val playbackState = TvPlaybackState(
            status = snapshot.status,
            route = snapshot.route,
            requestId = snapshot.requestId,
            errorCode = if (snapshot.status == PlaybackStatus.FAILED) {
                playbackFailureCode ?: "device_busy"
            } else {
                null
            },
            firstFrameAt = snapshot.firstFrameAt,
            updatedAt = now(),
        )
        val signature = listOf(
            host.foreground,
            host.remote,
            host.localApproval,
            host.approvedPackages.hashCode(),
            host.roomName,
            host.profileLocked,
            host.localField?.token,
            host.localField?.focusId,
            localProfileRevision,
            playbackState.status,
            playbackState.route,
            playbackState.requestId,
            playbackState.errorCode,
            playbackState.firstFrameAt,
        ).joinToString("|")
        if (!force && signature == lastDeviceSignature) return
        val nextRevision = if (stateRevision == Long.MAX_VALUE) stateRevision else stateRevision + 1
        val device = TvDeviceState(
            stateRevision = nextRevision,
            reportedAt = now(),
            foreground = host.foreground,
            remote = toTvRemote(host.remote),
            playback = playbackState,
            localApproval = host.localApproval,
            profileRevision = localProfileRevision,
            capabilities = capabilities,
            profileLocked = host.profileLocked,
            localField = host.localField,
        )
        if (transport.sendState(device) is SocketSendResult.Sent) {
            stateRevision = nextRevision
            lastDeviceSignature = signature
        }
    }

    private fun sendCatalogIfNeeded(force: Boolean) {
        if (!connected || !hubAppCatalogSupported) return
        val signature = catalog.joinToString("\u0001") { it.packageId + "\u0002" + it.label }
        if (!force && signature == sentCatalogSignature) return
        if (catalogRevision >= Int.MAX_VALUE) return
        val nextRevision = catalogRevision + 1
        if (transport.sendAppCatalog(nextRevision, catalog) is SocketSendResult.Sent) {
            catalogRevision = nextRevision
            sentCatalogSignature = signature
        }
    }

    private fun composeHost(base: HostState, snapshot: PlaybackSnapshot): HostState {
        if (!base.localApproval.active &&
            snapshot.route == PlaybackRoute.BUILT_IN_PLAYER &&
            (snapshot.status == PlaybackStatus.OPENING_LINK || snapshot.status == PlaybackStatus.PLAYING)
        ) {
            return HostState(
                foreground = ForegroundState.BUILTIN_PLAYER,
                remote = RemoteControlStatus.PAUSED,
                localApproval = LocalApprovalState.inactive(),
                playback = snapshot,
                approvedPackages = base.approvedPackages,
                roomName = base.roomName,
                localField = null,
            )
        }
        if (!base.localApproval.active &&
            snapshot.status == PlaybackStatus.HANDED_OFF_TO_APP &&
            base.remote == RemoteControlStatus.PAUSED &&
            base.foreground == ForegroundState.UNKNOWN
        ) {
            return HostState(
                foreground = ForegroundState.EXTERNAL_APP,
                remote = RemoteControlStatus.PAUSED,
                localApproval = LocalApprovalState.inactive(),
                playback = snapshot,
                approvedPackages = base.approvedPackages,
                roomName = base.roomName,
                localField = null,
            )
        }
        return base.copy(playback = snapshot)
    }

    private fun toTvRemote(status: RemoteControlStatus): TvRemoteState = when (status) {
        RemoteControlStatus.ACTIVE -> TvRemoteState(status, acceptingCommands = true, reason = null)
        RemoteControlStatus.PAUSED -> TvRemoteState(status, acceptingCommands = false, reason = "home_not_foreground")
        RemoteControlStatus.APPROVAL_MODAL ->
            TvRemoteState(status, acceptingCommands = false, reason = "approval_modal_active")
        RemoteControlStatus.ENDED -> TvRemoteState(status, acceptingCommands = false, reason = "control_ended")
    }

    private fun updateSession(role: CommandRole, grantId: String?): RemoteUpdateSession? {
        val connection = connectionId ?: return null
        return RemoteUpdateSession(
            deviceId = identity.deviceId,
            roomId = identity.roomId,
            instanceId = identity.instanceId,
            connectionId = connection,
            role = role,
            authenticated = true,
            active = connected,
            expiresAt = null,
            grantId = grantId,
        )
    }

    private fun now(): Instant = Instant.now(clock)
}
