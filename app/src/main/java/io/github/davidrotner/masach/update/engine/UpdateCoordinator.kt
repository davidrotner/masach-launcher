package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.DefaultUpdateFileSystem
import io.github.davidrotner.masach.update.download.InstalledUpdateIdentity
import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.download.UpdateApkArtifactVerifier
import io.github.davidrotner.masach.update.download.UpdateCancellation
import io.github.davidrotner.masach.update.download.UpdateCheckResult
import io.github.davidrotner.masach.update.download.UpdateDownloadClient
import io.github.davidrotner.masach.update.download.UpdateDownloadConfig
import io.github.davidrotner.masach.update.download.UpdateDownloadResult
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.download.UpdateFailure
import io.github.davidrotner.masach.update.download.UpdateFileSystem
import io.github.davidrotner.masach.update.download.UpdateHttpTransport
import io.github.davidrotner.masach.update.download.UpdateSleeper
import io.github.davidrotner.masach.update.install.ApkArchiveInspector
import io.github.davidrotner.masach.update.install.InstallFailure
import io.github.davidrotner.masach.update.install.InstallOutcomeEvaluator
import io.github.davidrotner.masach.update.install.InstallRejection
import io.github.davidrotner.masach.update.install.InstallStartOutcome
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.install.InstallValidationResult
import io.github.davidrotner.masach.update.install.InstalledAppIdentity
import io.github.davidrotner.masach.update.install.StagingArtifactCheck
import io.github.davidrotner.masach.update.install.UpdateInstallOutcome
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import io.github.davidrotner.masach.update.install.UpdateInstallValidator
import io.github.davidrotner.masach.update.verification.UpdateLatestReleaseResult
import io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class BackgroundOperationCompletion(
    val kind: UpdateOperationKind,
    val cancelled: Boolean,
    val error: UpdateEngineError?,
    val checkStatus: UpdateCheckStatus,
    val downloadState: UpdateDownloadState,
    val availableVersionCode: Int?,
    val availableSizeBytes: Long?,
)

/**
 * Application-scoped R2a update coordinator.
 *
 * The coordinator is the single owner of per-device update state, persistent
 * mode, exact signed metadata evidence, downloaded APK validation and install
 * coordination. UI and the later scheduler/2.0 owner-phone bridge share one
 * instance via the Android provider or inject dependencies in tests.
 *
 * Threading:
 * - [state] and [events] may be observed from any thread.
 * - Commands return immediately and run work on the injected single-thread
 *   [Executor] (default daemon single-thread). Initialization also runs on that
 *   executor; commands before `state.value.initialized` return NotInitialized.
 * - [approveLocalInstall] is synchronous and must be called on the TV main
 *   thread from explicit local approval; the production gateway (existing
 *   UserConfirmedUpdateInstaller) re-enforces main-thread/foreground/permission
 *   and its own approval expiry.
 * - [onInstallOutcome] is called by the install result listener registered by
 *   the Android provider.
 */
class UpdateCoordinator(
    trustAnchor: UpdateTrustAnchor?,
    private val privateDownloadsDir: File,
    private val installedProvider: () -> ObservedInstalledApp,
    private val archiveInspector: ApkArchiveInspector,
    private val store: UpdateStateStore,
    private val installGateway: UpdateInstallGateway,
    transport: UpdateHttpTransport,
    private val deviceApi: Int,
    fileSystem: UpdateFileSystem = DefaultUpdateFileSystem,
    sleeper: UpdateSleeper = UpdateSleeper.DEFAULT,
    downloadConfig: UpdateDownloadConfig = UpdateDownloadConfig(),
    private val nowEpochSeconds: () -> Long = { System.currentTimeMillis() / 1000L },
    private val executor: Executor = defaultExecutor(),
    private val lastInstallOutcomeProvider: () -> UpdateInstallOutcome? = { null },
) {
    private val anchor: UpdateTrustAnchor? = trustAnchor
    private val verifier = UpdateMetadataVerifier(trustAnchor)
    private val transportWrapper = EngineTransport(transport)
    private val downloadClient = UpdateDownloadClient(
        trustAnchor = trustAnchor,
        transport = transportWrapper,
        fileSystem = fileSystem,
        sleeper = sleeper,
        config = downloadConfig,
        clockEpochSeconds = { nowEpochSeconds() },
    )
    private val validator = UpdateInstallValidator(
        privateDownloadsDir = privateDownloadsDir,
        trustAnchor = trustAnchor,
        archiveInspector = archiveInspector,
    )

    private val lock = Any()
    private val idCounter = AtomicLong(0L)
    private val _state = MutableStateFlow(
        UpdateState(trustAnchorConfigured = trustAnchor != null),
    )
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<UpdateEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val events: SharedFlow<UpdateEvent> = _events.asSharedFlow()

    private var persisted = UpdatePersistedState()
    private var verifiedMetadata: VerifiedUpdateMetadata? = null
    private var verifiedSignedMetadata: SignedUpdateMetadata? = null
    private var verifiedReleaseNotes: String? = null
    private var pendingInstall: PendingInstallRecord? = null
    private var activeOperation: ActiveOperation? = null
    private val lastHookRejection = AtomicReference<InstallRejection?>(null)
    private val operationCompletions =
        object : LinkedHashMap<String, CompletableFuture<BackgroundOperationCompletion>>(
            16,
            0.75f,
            true,
        ) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<String, CompletableFuture<BackgroundOperationCompletion>>?,
            ): Boolean = size > MAX_TRACKED_OPERATIONS
        }

    init {
        try {
            executor.execute { initialize() }
        } catch (_: RejectedExecutionException) {
            synchronized(lock) {
                _state.value = _state.value.copy(
                    initialized = true,
                    checkStatus = UpdateCheckStatus.FAILED,
                    lastError = UpdateEngineError.UnexpectedFailure,
                )
            }
        }
    }

    /** Records the persisted mode. Default is [UpdateMode.MANUAL]. */
    fun setMode(
        mode: UpdateMode,
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        val operationId = nextId("mode")
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL &&
                origin != UpdateCommandOrigin.OWNER_PHONE
            ) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.SET_MODE,
                        origin,
                    ),
                )
            }
            val current = _state.value
            if (current.mode == mode) return UpdateCommandResult.Accepted(operationId)
            val newPersisted = persisted.copy(mode = mode)
            if (!writeStoreLocked(newPersisted)) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.PersistenceFailed)
            }
            _state.value = current.copy(mode = mode)
            emitLocked(
                UpdateEvent.ModeChanged(
                    origin = origin,
                    previousMode = current.mode,
                    mode = mode,
                ),
            )
            val active = activeOperation
            if (active != null && active.origin == UpdateCommandOrigin.AUTOMATIC_SCHEDULER) {
                val disablesCheck = active.kind == UpdateOperationKind.CHECK &&
                    mode == UpdateMode.MANUAL
                val disablesDownload = active.kind == UpdateOperationKind.DOWNLOAD &&
                    mode != UpdateMode.AUTO_DOWNLOAD
                if (disablesCheck || disablesDownload) active.cancelled.set(true)
            }
            return UpdateCommandResult.Accepted(operationId)
        }
    }

    /** Checks the fixed official stable-TV GitHub releases feed. Fails closed without anchor. */
    fun checkNow(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult = startCheck(origin, externalCancellation = null)

    /**
     * Downloads and validates the current verified available APK using the
     * exact signed metadata bytes. Owner phone may request a download;
     * automatic origin requires AUTO_DOWNLOAD mode.
     */
    fun downloadUpdate(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult = startDownload(origin, externalCancellation = null)

    /** Deletes the current downloaded APK (and only engine-owned temp files). TV local only. */
    fun deleteDownload(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        val operationId = nextId("delete")
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.DELETE,
                        origin,
                    ),
                )
            }
            val active = activeOperation
            if (active != null) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.OperationInProgress(active.kind, active.operationId),
                )
            }
            if (_state.value.installState is UpdateInstallState.AwaitingSystemConfirmation) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.InstallInProgress)
            }
            val current = _state.value
            val downloadVersion = when (val download = current.downloadState) {
                is UpdateDownloadState.Completed -> download.versionName
                is UpdateDownloadState.Failed -> download.versionName
                is UpdateDownloadState.Cancelled -> download.versionName
                is UpdateDownloadState.InProgress -> download.versionName
                UpdateDownloadState.None -> null
            }
            val versionName = downloadVersion ?: current.availableUpdate?.versionName
                ?: return UpdateCommandResult.Rejected(UpdateCommandRejection.NoDownloadedUpdate)
            val fileExists = isOwnedArtifactPresent(versionName)
            val hadDownloadState = current.downloadState != UpdateDownloadState.None
            val tempCleaned = cleanupTemporaryFilesSafe()
            if (!fileExists && !hadDownloadState && tempCleaned == 0) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.NoDownloadedUpdate)
            }
            if (fileExists && !deleteOwnedArtifact(versionName)) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.DeleteFailed)
            }
            val clearDownloadFailure = current.lastFailedOperation == UpdateOperationKind.DOWNLOAD
            _state.value = current.copy(
                downloadState = UpdateDownloadState.None,
                lastError = if (clearDownloadFailure) null else current.lastError,
                lastFailedOperation = if (clearDownloadFailure) {
                    null
                } else {
                    current.lastFailedOperation
                },
            )
            emitLocked(
                UpdateEvent.DownloadDeleted(
                    origin = origin,
                    versionName = versionName.takeIf { hadDownloadState || fileExists },
                ),
            )
            return UpdateCommandResult.Accepted(operationId)
        }
    }

    /** Defers the install prompt for the current verified version (persisted). TV local only. */
    fun deferUpdate(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        val operationId = nextId("defer")
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.DEFER,
                        origin,
                    ),
                )
            }
            val active = activeOperation
            if (active != null) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.OperationInProgress(active.kind, active.operationId),
                )
            }
            if (_state.value.installState is UpdateInstallState.AwaitingSystemConfirmation) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.InstallInProgress)
            }
            val current = _state.value
            val available = current.availableUpdate ?: return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NoVerifiedUpdate,
            )
            if (current.deferredVersionName == available.versionName) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.AlreadyDeferred)
            }
            val newPersisted = persisted.copy(deferredVersionName = available.versionName)
            if (!writeStoreLocked(newPersisted)) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.PersistenceFailed)
            }
            _state.value = current.copy(deferredVersionName = available.versionName)
            emitLocked(
                UpdateEvent.UpdateDeferred(
                    origin = origin,
                    versionName = available.versionName,
                    versionCode = available.versionCode,
                ),
            )
            return UpdateCommandResult.Accepted(operationId)
        }
    }

    /** Cancels the active check or download. An in-flight system install cannot be cancelled here. */
    fun cancelActiveOperation(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.CANCEL,
                        origin,
                    ),
                )
            }
            val active = activeOperation
            if (active != null) {
                active.cancelled.set(true)
                return UpdateCommandResult.Accepted(active.operationId)
            }
            if (_state.value.installState is UpdateInstallState.AwaitingSystemConfirmation) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.CannotCancelInstall)
            }
            return UpdateCommandResult.Rejected(UpdateCommandRejection.NothingToCancel)
        }
    }

    /**
     * Retries the last failed check or download. Install retry always requires
     * fresh explicit foreground local approval via [approveLocalInstall].
     */
    fun retryLastOperation(
        origin: UpdateCommandOrigin = UpdateCommandOrigin.TV_LOCAL,
    ): UpdateCommandResult {
        if (origin != UpdateCommandOrigin.TV_LOCAL) {
            return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotAuthorizedForOrigin(UpdateOperationKind.RETRY, origin),
            )
        }
        val current = _state.value
        if (!current.initialized) {
            return UpdateCommandResult.Rejected(UpdateCommandRejection.NotInitialized)
        }
        return when (current.lastFailedOperation) {
            UpdateOperationKind.CHECK -> checkNow(origin)
            UpdateOperationKind.DOWNLOAD -> downloadUpdate(origin)
            UpdateOperationKind.INSTALL -> UpdateCommandResult.Rejected(
                UpdateCommandRejection.LocalApprovalRequired,
            )
            else -> UpdateCommandResult.Rejected(UpdateCommandRejection.NoFailedOperation)
        }
    }

    /**
     * Starts a system install ONLY after a fresh explicit local foreground
     * approval proof was supplied by the TV UI confirm action. Re-runs expiry,
     * installed identity/version and the real [UpdateInstallValidator]
     * immediately before handing the canonical private APK and exact signed
     * metadata bytes to the install gateway.
     *
     * There is no origin parameter and no remote entry point: a remote phone
     * bridge must never call this method and cannot create a foreground proof.
     */
    fun approveLocalInstall(approval: LocalInstallApproval): UpdateCommandResult {
        val operationId = nextId("install")
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            val current = _state.value
            val awaiting = current.installState as? UpdateInstallState.AwaitingSystemConfirmation
            if (awaiting != null) {
                return UpdateCommandResult.Deduplicated(
                    awaiting.requestId,
                    UpdateOperationKind.INSTALL,
                )
            }
            val active = activeOperation
            if (active != null) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.OperationInProgress(active.kind, active.operationId),
                )
            }
            val meta = verifiedMetadata
            val signed = verifiedSignedMetadata
            if (meta == null || signed == null || current.availableUpdate == null) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.NoVerifiedUpdate)
            }
            if (current.downloadState !is UpdateDownloadState.Completed) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.NoDownloadedUpdate)
            }
            if (anchor == null) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.TrustAnchorUnavailable)
            }
            if (deviceApi !in SUPPORTED_API_RANGE) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.UnsupportedDeviceApi(deviceApi),
                )
            }
            val now = nowEpochSeconds()
            if (now >= (parseEpoch(meta.expiresAt) ?: Long.MIN_VALUE)) {
                val rejection = UpdateCommandRejection.MetadataExpired
                invalidateVerifiedMetadataLocked(
                    checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                    error = UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
                    lastFailedOperation = UpdateOperationKind.CHECK,
                    deleteArtifactVersion = null,
                )
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            if (!approval.isApprovedNow()) {
                val rejection = UpdateCommandRejection.NotForegroundLocalApproval
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            val observed = safeObserveInstalled()
            val finalFile = File(
                privateDownloadsDir,
                UpdateEndpoints.apkFileName(meta.versionName),
            )
            if (!isOwnedArtifactPresent(meta.versionName)) {
                val rejection = UpdateCommandRejection.InstallValidationRejected(
                    InstallRejection.APK_NOT_REGULAR_FILE,
                )
                handleLocalInstallValidationRejectionLocked(meta, InstallRejection.APK_NOT_REGULAR_FILE)
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            val validation = try {
                validator.validate(
                    apkFile = finalFile,
                    signedMetadata = signed,
                    installed = observed.identity,
                    deviceApi = deviceApi,
                    nowEpochSeconds = now,
                )
            } catch (_: Exception) {
                InstallValidationResult.Rejected(InstallRejection.APK_READ_FAILED)
            }
            if (validation is InstallValidationResult.Rejected) {
                val rejection = UpdateCommandRejection.InstallValidationRejected(validation.reason)
                handleLocalInstallValidationRejectionLocked(meta, validation.reason)
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            val validatedApk = (validation as InstallValidationResult.Valid).apk
            val validatedVersionCode = validatedApk.apkVersionCode
            val validatedVersionName = validatedApk.apkVersionName
            val previousVersionCode = validatedApk.installedVersionCode
            validatedApk.close()
            val nowBeforeGateway = nowEpochSeconds()
            if (nowBeforeGateway >= (parseEpoch(meta.expiresAt) ?: Long.MIN_VALUE)) {
                val rejection = UpdateCommandRejection.InstallValidationRejected(
                    InstallRejection.METADATA_EXPIRED,
                )
                handleLocalInstallValidationRejectionLocked(
                    meta,
                    InstallRejection.METADATA_EXPIRED,
                )
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            if (!approval.isApprovedNow()) {
                val rejection = UpdateCommandRejection.NotForegroundLocalApproval
                emitLocked(UpdateEvent.InstallApprovalRejected(rejection))
                return UpdateCommandResult.Rejected(rejection)
            }
            val start = try {
                installGateway.startApprovedInstall(approval, finalFile, signed)
            } catch (_: Exception) {
                val error = UpdateEngineError.InstallFailed(InstallFailure.SESSION_FAILURE)
                _state.value = _state.value.copy(
                    installState = UpdateInstallState.Failed(meta.versionName, error),
                    lastError = error,
                    lastFailedOperation = UpdateOperationKind.INSTALL,
                )
                emitLocked(
                    UpdateEvent.InstallApprovalRejected(UpdateCommandRejection.InstallStartFailed),
                )
                return UpdateCommandResult.Rejected(UpdateCommandRejection.InstallStartFailed)
            }
            return when (start) {
                is InstallStartOutcome.Started -> {
                    val pending = try {
                        PendingInstallRecord(
                            requestId = start.requestId,
                            expectedVersionCode = validatedVersionCode.toInt(),
                            expectedVersionName = validatedVersionName,
                            previousVersionCode = previousVersionCode,
                        )
                    } catch (_: IllegalArgumentException) {
                        emitLocked(
                            UpdateEvent.InstallStartRejected(
                                meta.versionName,
                                InstallStartRejection.NOT_PRODUCTION_APP,
                            ),
                        )
                        return UpdateCommandResult.Rejected(
                            UpdateCommandRejection.InstallStartFailed,
                        )
                    }
                    pendingInstall = pending
                    writeStoreLocked(persisted.copy(pendingInstall = pending))
                    _state.value = _state.value.copy(
                        installState = UpdateInstallState.AwaitingSystemConfirmation(
                            requestId = pending.requestId,
                            versionName = pending.expectedVersionName,
                            versionCode = pending.expectedVersionCode,
                            userActionPending = false,
                        ),
                        lastError = null,
                        lastFailedOperation = null,
                    )
                    emitLocked(
                        UpdateEvent.InstallStarted(
                            operationId = operationId,
                            requestId = pending.requestId,
                            versionName = pending.expectedVersionName,
                            versionCode = pending.expectedVersionCode,
                        ),
                    )
                    UpdateCommandResult.Accepted(operationId)
                }

                is InstallStartOutcome.Rejected -> {
                    val error = UpdateEngineError.InstallStartRejected(start.reason)
                    _state.value = _state.value.copy(
                        installState = UpdateInstallState.Failed(meta.versionName, error),
                        lastError = error,
                        lastFailedOperation = UpdateOperationKind.INSTALL,
                    )
                    emitLocked(UpdateEvent.InstallStartRejected(meta.versionName, start.reason))
                    UpdateCommandResult.Rejected(
                        UpdateCommandRejection.InstallStartRejected(start.reason),
                    )
                }
            }
        }
    }

    /**
     * Receives PackageInstaller outcomes from [UpdateInstallResultDispatcher].
     * Stale request ids are ignored. Success is recorded only after re-reading
     * the live production app identity and confirming the expected version code,
     * version name and pinned certificate.
     */
    fun onInstallOutcome(outcome: UpdateInstallOutcome) {
        synchronized(lock) {
            val pending = pendingInstall ?: return
            if (outcome.requestId != pending.requestId) return
            when (outcome) {
                is UpdateInstallOutcome.UserActionPending -> {
                    val current = _state.value
                    val awaiting = current.installState as? UpdateInstallState.AwaitingSystemConfirmation
                    if (awaiting != null && awaiting.requestId == pending.requestId) {
                        _state.value = current.copy(
                            installState = awaiting.copy(userActionPending = true),
                        )
                        emitLocked(
                            UpdateEvent.InstallSystemConfirmationPending(pending.requestId),
                        )
                    }
                }

                is UpdateInstallOutcome.InstalledVerified -> {
                    val observed = safeObserveInstalled().identity
                    val confirmed = try {
                        InstallOutcomeEvaluator.verifyObservedInstall(
                            requestId = pending.requestId,
                            expectedVersionCode = pending.expectedVersionCode.toLong(),
                            expectedVersionName = pending.expectedVersionName,
                            previousVersionCode = pending.previousVersionCode,
                            observed = observed,
                        )
                    } catch (_: Exception) {
                        null
                    }
                    if (confirmed is UpdateInstallOutcome.InstalledVerified) {
                        confirmInstalledLocked(pending, confirmed, observed)
                    } else {
                        val supported = installedIdentityRejection(observed) == null
                        val observedCode = observed.versionCode.takeIf {
                            supported && !observed.malformed && it > 0L
                        }
                        val error = UpdateEngineError.InstalledVersionNotConfirmed(
                            expectedVersionCode = pending.expectedVersionCode.toLong(),
                            observedVersionCode = observedCode,
                        )
                        pendingInstall = null
                        writeStoreLocked(persisted.copy(pendingInstall = null))
                        _state.value = _state.value.copy(
                            installedVersionCode = observedCode ?: _state.value.installedVersionCode,
                            installedVersionName = observed.versionName
                                ?: _state.value.installedVersionName,
                            installedIdentitySupported = supported,
                            installState = UpdateInstallState.Failed(
                                pending.expectedVersionName,
                                error,
                            ),
                            lastError = error,
                            lastFailedOperation = UpdateOperationKind.INSTALL,
                        )
                        emitLocked(
                            UpdateEvent.InstallNotConfirmed(
                                requestId = pending.requestId,
                                expectedVersionCode = pending.expectedVersionCode.toLong(),
                                observedVersionCode = observedCode,
                            ),
                        )
                    }
                }

                is UpdateInstallOutcome.VerificationRejected -> {
                    pendingInstall = null
                    writeStoreLocked(persisted.copy(pendingInstall = null))
                    val error = UpdateEngineError.InstallVerificationRejected(outcome.reason)
                    handleSystemInstallRejectionLocked(pending, outcome.reason, error)
                    _state.value = _state.value.copy(
                        installState = UpdateInstallState.Failed(
                            pending.expectedVersionName,
                            error,
                        ),
                        lastError = error,
                        lastFailedOperation = UpdateOperationKind.INSTALL,
                    )
                    emitLocked(
                        UpdateEvent.InstallVerificationRejected(
                            pending.requestId,
                            outcome.reason,
                        ),
                    )
                }

                is UpdateInstallOutcome.Failed -> {
                    pendingInstall = null
                    writeStoreLocked(persisted.copy(pendingInstall = null))
                    val error = UpdateEngineError.InstallFailed(outcome.failure)
                    var nextDownloadState = _state.value.downloadState
                    if (outcome.failure == InstallFailure.INVALID_APK) {
                        deleteOwnedArtifact(pending.expectedVersionName)
                        nextDownloadState = UpdateDownloadState.Failed(
                            pending.expectedVersionName,
                            error,
                        )
                    }
                    _state.value = _state.value.copy(
                        downloadState = nextDownloadState,
                        installState = UpdateInstallState.Failed(
                            pending.expectedVersionName,
                            error,
                        ),
                        lastError = error,
                        lastFailedOperation = UpdateOperationKind.INSTALL,
                    )
                    emitLocked(UpdateEvent.InstallFailed(pending.requestId, outcome.failure))
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // Background scheduler integration (internal; see UpdateBackgroundEngineAdapter)
    // ---------------------------------------------------------------------

    internal fun awaitInitializedForBackground(cancellation: UpdateCancellation): Boolean {
        if (_state.value.initialized) return !cancellation.isCancelled()
        val latch = CountDownLatch(1)
        try {
            executor.execute { latch.countDown() }
        } catch (_: Exception) {
            return false
        }
        while (true) {
            if (cancellation.isCancelled()) return false
            try {
                if (latch.await(25L, TimeUnit.MILLISECONDS)) break
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return _state.value.initialized && !cancellation.isCancelled()
    }

    internal fun startAutomaticCheck(
        cancellation: UpdateCancellation,
        mode: UpdateMode,
    ): UpdateCommandResult = startCheck(
        origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
        externalCancellation = cancellation,
        modeOverride = mode,
    )

    internal fun startAutomaticDownload(
        cancellation: UpdateCancellation,
        mode: UpdateMode,
    ): UpdateCommandResult = startDownload(
        origin = UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
        externalCancellation = cancellation,
        modeOverride = mode,
    )

    internal fun awaitOperationCompletion(
        operationId: String,
        cancellation: UpdateCancellation?,
    ): BackgroundOperationCompletion? {
        val future = synchronized(lock) { operationCompletions[operationId] } ?: return null
        while (true) {
            if (cancellation?.isCancelled() == true && !future.isDone) return null
            try {
                return future.get(25L, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                // Poll cancellation while the worker finishes/cancels.
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (_: ExecutionException) {
                return null
            }
        }
    }

    private fun registerOperationLocked(active: ActiveOperation) {
        operationCompletions[active.operationId] = active.completion
    }

    private fun completeOperationLocked(
        active: ActiveOperation,
        cancelled: Boolean,
        error: UpdateEngineError?,
    ) {
        if (active.completion.isDone) return
        val current = _state.value
        active.completion.complete(
            BackgroundOperationCompletion(
                kind = active.kind,
                cancelled = cancelled,
                error = error,
                checkStatus = current.checkStatus,
                downloadState = current.downloadState,
                availableVersionCode = current.availableUpdate?.versionCode,
                availableSizeBytes = current.availableUpdate?.sizeBytes,
            ),
        )
    }

    // ---------------------------------------------------------------------
    // Initialization and verified metadata restoration
    // ---------------------------------------------------------------------

    private fun initialize() {
        val stored = try {
            store.read()
        } catch (_: Exception) {
            UpdatePersistedState()
        }
        val now = nowEpochSeconds()
        val observed = safeObserveInstalled()
        val identityRejection = installedIdentityRejection(observed.identity)
        val supportedIdentity = identityRejection == null
        val supportedApi = deviceApi in SUPPORTED_API_RANGE
        val updateIdentity = if (supportedIdentity && supportedApi) {
            resolveUpdateIdentity(observed).first
        } else {
            null
        }
        var checkStatus = UpdateCheckStatus.NEVER_CHECKED
        var available: AvailableUpdate? = null
        var metadataForState: VerifiedUpdateMetadata? = null
        var signedForState: SignedUpdateMetadata? = null
        var notesForState: String? = null
        var downloadState: UpdateDownloadState = UpdateDownloadState.None
        var installState: UpdateInstallState = UpdateInstallState.Idle
        var pending = stored.pendingInstall
        var lastError: UpdateEngineError? = null
        var lastFailedOperation: UpdateOperationKind? = null
        var deferred = stored.deferredVersionName
        var lastSuccess = stored.lastSuccessfulCheckAtEpochSeconds
        var metadataBytesForPersist = stored.metadataBytes
        var signatureBytesForPersist = stored.signatureBytes
        var notesForPersist = stored.releaseNotes

        if (pending != null) {
            val liveConfirm = try {
                InstallOutcomeEvaluator.verifyObservedInstall(
                    requestId = pending.requestId,
                    expectedVersionCode = pending.expectedVersionCode.toLong(),
                    expectedVersionName = pending.expectedVersionName,
                    previousVersionCode = pending.previousVersionCode,
                    observed = observed.identity,
                )
            } catch (_: Exception) {
                null
            }
            if (liveConfirm is UpdateInstallOutcome.InstalledVerified) {
                installState = UpdateInstallState.Confirmed(
                    versionName = liveConfirm.versionName,
                    versionCode = liveConfirm.versionCode,
                )
                pending = null
                deferred = null
            } else {
                val storedOutcome = try {
                    lastInstallOutcomeProvider()
                } catch (_: Exception) {
                    null
                }
                val error = when (val outcome = storedOutcome) {
                    is UpdateInstallOutcome.Failed -> if (outcome.requestId == pending.requestId) {
                        UpdateEngineError.InstallFailed(outcome.failure)
                    } else {
                        notConfirmedError(pending, observed.identity, supportedIdentity)
                    }

                    is UpdateInstallOutcome.VerificationRejected -> if (outcome.requestId == pending.requestId) {
                        UpdateEngineError.InstallVerificationRejected(outcome.reason)
                    } else {
                        notConfirmedError(pending, observed.identity, supportedIdentity)
                    }

                    else -> notConfirmedError(pending, observed.identity, supportedIdentity)
                }
                installState = UpdateInstallState.Failed(pending.expectedVersionName, error)
                lastError = error
                lastFailedOperation = UpdateOperationKind.INSTALL
                pending = null
            }
        }

        if (supportedIdentity && supportedApi && updateIdentity != null) {
            val rawMetadata = stored.metadataBytes
            val rawSignature = stored.signatureBytes
            if (rawMetadata != null && rawSignature != null) {
                val signed = SignedUpdateMetadata(rawMetadata, rawSignature)
                val restored = try {
                    verifier.checkLatestRelease(
                        metadataBytes = rawMetadata,
                        signatureBytes = rawSignature,
                        installedVersionCode = updateIdentity.versionCode,
                        installedVersionName = updateIdentity.versionName,
                        deviceApi = deviceApi,
                        installedArtifactSha256 = updateIdentity.artifactSha256,
                        nowEpochSeconds = now,
                    )
                } catch (_: Exception) {
                    UpdateLatestReleaseResult.Rejected(UpdateRejectionReason.MALFORMED_METADATA)
                }
                when (restored) {
                    is UpdateLatestReleaseResult.Newer -> {
                        val metadata = restored.metadata
                        metadataForState = metadata
                        signedForState = signed
                        metadataBytesForPersist = rawMetadata
                        signatureBytesForPersist = rawSignature
                        notesForState = stored.releaseNotes
                        notesForPersist = stored.releaseNotes
                        checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE
                        available = metadata.toAvailable(stored.releaseNotes)
                        if (installState !is UpdateInstallState.Failed) {
                            lastError = null
                            lastFailedOperation = null
                        }
                        val existing = File(
                            privateDownloadsDir,
                            UpdateEndpoints.apkFileName(metadata.versionName),
                        )
                        val existingReason = if (existing.exists()) {
                            validateFinalApk(
                                apkFile = existing,
                                signedMetadata = signed,
                                expectedMetadata = metadata,
                                installed = observed.identity,
                                nowEpochSeconds = now,
                            )
                        } else {
                            InstallRejection.APK_NOT_REGULAR_FILE
                        }
                        if (existingReason == null) {
                            downloadState = UpdateDownloadState.Completed(
                                versionName = metadata.versionName,
                                versionCode = metadata.versionCode,
                                sizeBytes = metadata.sizeBytes,
                                sha256 = metadata.sha256,
                            )
                        } else {
                            if (existing.exists()) deleteOwnedArtifact(metadata.versionName)
                            downloadState = UpdateDownloadState.None
                        }
                        if (deferred != metadata.versionName) deferred = null
                    }

                    is UpdateLatestReleaseResult.Current -> {
                        val metadata = restored.metadata
                        checkStatus = UpdateCheckStatus.UP_TO_DATE
                        metadataBytesForPersist = rawMetadata
                        signatureBytesForPersist = rawSignature
                        notesForPersist = null
                        notesForState = null
                        metadataForState = null
                        signedForState = null
                        deleteOwnedArtifact(metadata.versionName)
                        downloadState = UpdateDownloadState.None
                        deferred = null
                    }

                    is UpdateLatestReleaseResult.Rejected -> {
                        checkStatus = UpdateCheckStatus.NEEDS_CHECK
                        lastError = UpdateEngineError.VerificationRejected(restored.reason)
                        metadataBytesForPersist = null
                        signatureBytesForPersist = null
                        notesForPersist = null
                        notesForState = null
                        deferred = null
                    }
                }
            } else if (lastSuccess != null) {
                checkStatus = UpdateCheckStatus.NEEDS_CHECK
                deferred = null
                metadataBytesForPersist = null
                signatureBytesForPersist = null
                notesForPersist = null
            } else {
                checkStatus = UpdateCheckStatus.NEVER_CHECKED
                deferred = null
            }
        } else {
            val error = when {
                identityRejection != null ->
                    UpdateEngineError.InstalledIdentityRejected(identityRejection)

                !supportedApi -> UpdateEngineError.UnsupportedDeviceApi(deviceApi)
                else -> UpdateEngineError.InstalledArtifactUnavailable
            }
            checkStatus = if (lastSuccess != null || stored.metadataBytes != null) {
                UpdateCheckStatus.NEEDS_CHECK
            } else {
                UpdateCheckStatus.NEVER_CHECKED
            }
            lastError = error
            deferred = null
            metadataForState = null
            signedForState = null
            metadataBytesForPersist = null
            signatureBytesForPersist = null
            notesForState = null
            notesForPersist = null
        }

        cleanupTemporaryFilesSafe()

        val cleaned = UpdatePersistedState(
            mode = stored.mode,
            lastSuccessfulCheckAtEpochSeconds = lastSuccess,
            metadataBytes = metadataBytesForPersist,
            signatureBytes = signatureBytesForPersist,
            releaseNotes = notesForPersist,
            deferredVersionName = deferred,
            pendingInstall = pending,
        )
        synchronized(lock) {
            try {
                store.write(cleaned)
            } catch (_: Exception) {
                // State remains fail-closed; the next successful write replaces storage.
            }
            persisted = cleaned
            verifiedMetadata = metadataForState
            verifiedSignedMetadata = signedForState
            verifiedReleaseNotes = notesForState
            pendingInstall = pending
            activeOperation = null
            _state.value = UpdateState(
                initialized = true,
                installedVersionCode = observed.identity.versionCode.takeIf {
                    !observed.identity.malformed && it > 0L
                },
                installedVersionName = observed.identity.versionName.takeIf {
                    !observed.identity.malformed
                },
                installedIdentitySupported = supportedIdentity,
                mode = cleaned.mode,
                trustAnchorConfigured = anchor != null,
                checkStatus = checkStatus,
                lastSuccessfulCheckAtEpochSeconds = lastSuccess,
                availableUpdate = available,
                downloadState = downloadState,
                installState = installState,
                lastError = lastError,
                lastFailedOperation = lastFailedOperation,
                deferredVersionName = deferred,
                activeOperation = null,
            )
        }
    }

    // ---------------------------------------------------------------------
    // Check operation
    // ---------------------------------------------------------------------

    private fun startCheck(
        origin: UpdateCommandOrigin,
        externalCancellation: UpdateCancellation?,
        modeOverride: UpdateMode? = null,
    ): UpdateCommandResult {
        val operationId = nextId("check")
        val active: ActiveOperation
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL &&
                origin != UpdateCommandOrigin.OWNER_PHONE &&
                origin != UpdateCommandOrigin.AUTOMATIC_SCHEDULER
            ) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.CHECK,
                        origin,
                    ),
                )
            }
            if (origin == UpdateCommandOrigin.AUTOMATIC_SCHEDULER &&
                (modeOverride ?: _state.value.mode) == UpdateMode.MANUAL
            ) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.AutomaticOperationDisabled,
                )
            }
            val running = activeOperation
            if (running != null) {
                return if (running.kind == UpdateOperationKind.CHECK) {
                    UpdateCommandResult.Deduplicated(running.operationId, running.kind)
                } else {
                    UpdateCommandResult.Rejected(
                        UpdateCommandRejection.OperationInProgress(
                            running.kind,
                            running.operationId,
                        ),
                    )
                }
            }
            if (_state.value.installState is UpdateInstallState.AwaitingSystemConfirmation) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.InstallInProgress)
            }
            if (deviceApi !in SUPPORTED_API_RANGE) {
                val error = UpdateEngineError.UnsupportedDeviceApi(deviceApi)
                _state.value = _state.value.copy(
                    checkStatus = UpdateCheckStatus.FAILED,
                    lastError = error,
                    lastFailedOperation = UpdateOperationKind.CHECK,
                )
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.UnsupportedDeviceApi(deviceApi),
                )
            }
            if (anchor == null) {
                _state.value = _state.value.copy(
                    checkStatus = UpdateCheckStatus.FAILED,
                    lastError = UpdateEngineError.MissingTrustAnchor,
                    lastFailedOperation = UpdateOperationKind.CHECK,
                )
                return UpdateCommandResult.Rejected(UpdateCommandRejection.TrustAnchorUnavailable)
            }
            val current = _state.value
            active = ActiveOperation(
                operationId = operationId,
                kind = UpdateOperationKind.CHECK,
                origin = origin,
                stateBefore = current,
                externalCancellation = externalCancellation,
            )
            activeOperation = active
            registerOperationLocked(active)
            _state.value = current.copy(
                checkStatus = UpdateCheckStatus.CHECKING,
                lastError = null,
                activeOperation = ActiveUpdateOperation(
                    operationId = operationId,
                    kind = UpdateOperationKind.CHECK,
                    origin = origin,
                ),
            )
        }
        emit(UpdateEvent.CheckStarted(operationId, origin))
        return try {
            executor.execute { runCheck(active) }
            UpdateCommandResult.Accepted(operationId)
        } catch (_: RejectedExecutionException) {
            synchronized(lock) {
                if (activeOperation === active) activeOperation = null
                operationCompletions.remove(active.operationId)
                val current = _state.value
                _state.value = current.copy(
                    checkStatus = active.stateBefore.checkStatus,
                    lastError = UpdateEngineError.UnexpectedFailure,
                    lastFailedOperation = UpdateOperationKind.CHECK,
                    activeOperation = null,
                )
            }
            UpdateCommandResult.Rejected(UpdateCommandRejection.OperationNotStarted)
        }
    }

    private fun runCheck(active: ActiveOperation) {
        try {
            if (active.isCancelled()) {
                finishCheckCancelled(active)
                return
            }
            val now = nowEpochSeconds()
            val observed = safeObserveInstalled()
            val identityRejection = installedIdentityRejection(observed.identity)
            if (identityRejection != null) {
                finishCheckFailure(
                    active,
                    UpdateEngineError.InstalledIdentityRejected(identityRejection),
                )
                return
            }
            if (deviceApi !in SUPPORTED_API_RANGE) {
                finishCheckFailure(active, UpdateEngineError.UnsupportedDeviceApi(deviceApi))
                return
            }
            if (anchor == null) {
                finishCheckFailure(active, UpdateEngineError.MissingTrustAnchor)
                return
            }
            val updateIdentity = resolveUpdateIdentity(observed).first
            if (updateIdentity == null) {
                finishCheckFailure(active, UpdateEngineError.InstalledArtifactUnavailable)
                return
            }
            val result = try {
                downloadClient.checkForUpdate(
                    installed = updateIdentity,
                    deviceApi = deviceApi,
                    nowEpochSeconds = now,
                    cancellation = active.cancellation,
                )
            } catch (_: Exception) {
                finishCheckFailure(active, UpdateEngineError.UnexpectedFailure)
                return
            }
            when (result) {
                UpdateCheckResult.Cancelled -> finishCheckCancelled(active)
                is UpdateCheckResult.Rejected -> finishCheckFailure(
                    active,
                    mapUpdateFailure(result.failure),
                )

                is UpdateCheckResult.Available -> completeVerifiedCheck(
                    active = active,
                    metadata = result.metadata,
                    releaseNotes = result.releaseNotes,
                    signedMetadata = result.signedMetadata,
                    checkNow = now,
                )

                is UpdateCheckResult.Current -> completeVerifiedCheck(
                    active = active,
                    metadata = result.metadata,
                    releaseNotes = null,
                    signedMetadata = result.signedMetadata,
                    checkNow = now,
                )
            }
        } catch (_: Exception) {
            finishCheckFailure(active, UpdateEngineError.UnexpectedFailure)
        }
    }

    private fun completeVerifiedCheck(
        active: ActiveOperation,
        metadata: VerifiedUpdateMetadata,
        releaseNotes: String?,
        signedMetadata: SignedUpdateMetadata,
        checkNow: Long,
    ) {
        val observed = safeObserveInstalled()
        val identityRejection = installedIdentityRejection(observed.identity)
        if (identityRejection != null) {
            finishCheckFailure(
                active,
                UpdateEngineError.InstalledIdentityRejected(identityRejection),
            )
            return
        }
        if (deviceApi !in SUPPORTED_API_RANGE) {
            finishCheckFailure(active, UpdateEngineError.UnsupportedDeviceApi(deviceApi))
            return
        }
        val updateIdentity = resolveUpdateIdentity(observed).first
        if (updateIdentity == null) {
            finishCheckFailure(active, UpdateEngineError.InstalledArtifactUnavailable)
            return
        }
        val verified = try {
            verifier.checkLatestRelease(
                metadataBytes = signedMetadata.metadataBytes(),
                signatureBytes = signedMetadata.signatureBytes(),
                installedVersionCode = updateIdentity.versionCode,
                installedVersionName = updateIdentity.versionName,
                deviceApi = deviceApi,
                installedArtifactSha256 = updateIdentity.artifactSha256,
                nowEpochSeconds = checkNow,
            )
        } catch (_: Exception) {
            UpdateLatestReleaseResult.Rejected(UpdateRejectionReason.MALFORMED_METADATA)
        }
        when (verified) {
            is UpdateLatestReleaseResult.Newer -> {
                val newMetadata = verified.metadata
                if (newMetadata != metadata) {
                    finishCheckFailure(active, UpdateEngineError.InvalidMetadata)
                    return
                }
                val existing = File(
                    privateDownloadsDir,
                    UpdateEndpoints.apkFileName(metadata.versionName),
                )
                val existingReason = if (existing.exists()) {
                    validateFinalApk(
                        apkFile = existing,
                        signedMetadata = signedMetadata,
                        expectedMetadata = metadata,
                        installed = observed.identity,
                        nowEpochSeconds = checkNow,
                    )
                } else {
                    InstallRejection.APK_NOT_REGULAR_FILE
                }
                if (existing.exists() && existingReason != null) {
                    deleteOwnedArtifact(metadata.versionName)
                }
                val completedState = if (existingReason == null) {
                    UpdateDownloadState.Completed(
                        versionName = metadata.versionName,
                        versionCode = metadata.versionCode,
                        sizeBytes = metadata.sizeBytes,
                        sha256 = metadata.sha256,
                    )
                } else {
                    UpdateDownloadState.None
                }
                val metadataBytes = signedMetadata.metadataBytes()
                val signatureBytes = signedMetadata.signatureBytes()
                synchronized(lock) {
                    val deferred = persisted.deferredVersionName?.takeIf {
                        it == metadata.versionName
                    }
                    val newPersisted = persisted.copy(
                        lastSuccessfulCheckAtEpochSeconds = checkNow,
                        metadataBytes = metadataBytes,
                        signatureBytes = signatureBytes,
                        releaseNotes = releaseNotes,
                        deferredVersionName = deferred,
                    )
                    writeStoreLocked(newPersisted)
                    verifiedMetadata = metadata
                    verifiedSignedMetadata = signedMetadata
                    verifiedReleaseNotes = releaseNotes
                    if (activeOperation === active) activeOperation = null
                    _state.value = _state.value.copy(
                        initialized = true,
                        installedVersionCode = observed.identity.versionCode.takeIf {
                            !observed.identity.malformed && it > 0L
                        },
                        installedVersionName = observed.identity.versionName.takeIf {
                            !observed.identity.malformed
                        },
                        installedIdentitySupported = true,
                        mode = newPersisted.mode,
                        trustAnchorConfigured = anchor != null,
                        checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
                        lastSuccessfulCheckAtEpochSeconds = checkNow,
                        availableUpdate = metadata.toAvailable(releaseNotes),
                        downloadState = completedState,
                        lastError = null,
                        lastFailedOperation = null,
                        deferredVersionName = deferred,
                        activeOperation = null,
                    )
                    completeOperationLocked(active, cancelled = false, error = null)
                    emitLocked(
                        UpdateEvent.CheckFinished(
                            operationId = active.operationId,
                            origin = active.origin,
                            status = UpdateCheckStatus.UPDATE_AVAILABLE,
                            versionName = metadata.versionName,
                            versionCode = metadata.versionCode,
                        ),
                    )
                }
            }

            is UpdateLatestReleaseResult.Current -> {
                val currentMetadata = verified.metadata
                if (currentMetadata != metadata) {
                    finishCheckFailure(active, UpdateEngineError.InvalidMetadata)
                    return
                }
                deleteOwnedArtifact(metadata.versionName)
                val metadataBytes = signedMetadata.metadataBytes()
                val signatureBytes = signedMetadata.signatureBytes()
                synchronized(lock) {
                    val newPersisted = persisted.copy(
                        lastSuccessfulCheckAtEpochSeconds = checkNow,
                        metadataBytes = metadataBytes,
                        signatureBytes = signatureBytes,
                        releaseNotes = null,
                        deferredVersionName = null,
                    )
                    writeStoreLocked(newPersisted)
                    verifiedMetadata = null
                    verifiedSignedMetadata = null
                    verifiedReleaseNotes = null
                    if (activeOperation === active) activeOperation = null
                    _state.value = _state.value.copy(
                        initialized = true,
                        installedVersionCode = observed.identity.versionCode.takeIf {
                            !observed.identity.malformed && it > 0L
                        },
                        installedVersionName = observed.identity.versionName.takeIf {
                            !observed.identity.malformed
                        },
                        installedIdentitySupported = true,
                        mode = newPersisted.mode,
                        trustAnchorConfigured = anchor != null,
                        checkStatus = UpdateCheckStatus.UP_TO_DATE,
                        lastSuccessfulCheckAtEpochSeconds = checkNow,
                        availableUpdate = null,
                        downloadState = UpdateDownloadState.None,
                        lastError = null,
                        lastFailedOperation = null,
                        deferredVersionName = null,
                        activeOperation = null,
                    )
                    completeOperationLocked(active, cancelled = false, error = null)
                    emitLocked(
                        UpdateEvent.CheckFinished(
                            operationId = active.operationId,
                            origin = active.origin,
                            status = UpdateCheckStatus.UP_TO_DATE,
                            versionName = metadata.versionName,
                            versionCode = metadata.versionCode,
                        ),
                    )
                }
            }

            is UpdateLatestReleaseResult.Rejected -> finishCheckFailure(
                active,
                UpdateEngineError.VerificationRejected(verified.reason),
            )
        }
    }

    private fun finishCheckCancelled(active: ActiveOperation) {
        val (status, versionName, versionCode) = synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            _state.value = current.copy(
                checkStatus = active.stateBefore.checkStatus,
                lastError = active.stateBefore.lastError,
                lastFailedOperation = active.stateBefore.lastFailedOperation,
                activeOperation = null,
            )
            completeOperationLocked(active, cancelled = true, error = null)
            Triple(
                active.stateBefore.checkStatus,
                current.availableUpdate?.versionName,
                current.availableUpdate?.versionCode,
            )
        }
        emit(
            UpdateEvent.CheckFinished(
                operationId = active.operationId,
                origin = active.origin,
                status = status,
                cancelled = true,
                versionName = versionName,
                versionCode = versionCode,
                error = null,
            ),
        )
    }

    private fun finishCheckFailure(
        active: ActiveOperation,
        error: UpdateEngineError,
    ) {
        val now = nowEpochSeconds()
        val observed = safeObserveInstalled()
        val identityRejection = installedIdentityRejection(observed.identity)
        val supported = identityRejection == null
        val updateIdentity = if (supported && deviceApi in SUPPORTED_API_RANGE) {
            resolveUpdateIdentity(observed).first
        } else {
            null
        }
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            val signed = verifiedSignedMetadata
            val meta = verifiedMetadata
            var availableRemains = false
            if (signed != null && meta != null && updateIdentity != null &&
                anchor != null && deviceApi in SUPPORTED_API_RANGE
            ) {
                val reverified = try {
                    verifier.checkLatestRelease(
                        metadataBytes = signed.metadataBytes(),
                        signatureBytes = signed.signatureBytes(),
                        installedVersionCode = updateIdentity.versionCode,
                        installedVersionName = updateIdentity.versionName,
                        deviceApi = deviceApi,
                        installedArtifactSha256 = updateIdentity.artifactSha256,
                        nowEpochSeconds = now,
                    )
                } catch (_: Exception) {
                    null
                }
                availableRemains = reverified is UpdateLatestReleaseResult.Newer &&
                    reverified.metadata == meta
            }
            var nextAvailable = current.availableUpdate
            var nextDownload = current.downloadState
            var nextDeferred = current.deferredVersionName
            if (!availableRemains) {
                verifiedMetadata = null
                verifiedSignedMetadata = null
                verifiedReleaseNotes = null
                nextAvailable = null
                nextDownload = UpdateDownloadState.None
                nextDeferred = null
                val cleared = persisted.copy(
                    metadataBytes = null,
                    signatureBytes = null,
                    releaseNotes = null,
                    deferredVersionName = null,
                )
                writeStoreLocked(cleared)
            }
            _state.value = current.copy(
                installedVersionCode = observed.identity.versionCode.takeIf {
                    !observed.identity.malformed && it > 0L
                } ?: current.installedVersionCode,
                installedVersionName = observed.identity.versionName.takeIf {
                    !observed.identity.malformed
                } ?: current.installedVersionName,
                installedIdentitySupported = supported,
                checkStatus = UpdateCheckStatus.FAILED,
                availableUpdate = nextAvailable,
                downloadState = if (nextAvailable == null) {
                    UpdateDownloadState.None
                } else {
                    nextDownload
                },
                lastError = error,
                lastFailedOperation = UpdateOperationKind.CHECK,
                deferredVersionName = nextDeferred,
                activeOperation = null,
            )
            completeOperationLocked(active, cancelled = false, error = error)
            emitLocked(
                UpdateEvent.CheckFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    status = UpdateCheckStatus.FAILED,
                    error = error,
                ),
            )
        }
    }

    // ---------------------------------------------------------------------
    // Download operation
    // ---------------------------------------------------------------------

    private fun startDownload(
        origin: UpdateCommandOrigin,
        externalCancellation: UpdateCancellation?,
        modeOverride: UpdateMode? = null,
    ): UpdateCommandResult {
        val operationId = nextId("download")
        val active: ActiveOperation
        val metadata: VerifiedUpdateMetadata
        synchronized(lock) {
            if (!_state.value.initialized) return UpdateCommandResult.Rejected(
                UpdateCommandRejection.NotInitialized,
            )
            if (origin != UpdateCommandOrigin.TV_LOCAL &&
                origin != UpdateCommandOrigin.OWNER_PHONE &&
                origin != UpdateCommandOrigin.AUTOMATIC_SCHEDULER
            ) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.NotAuthorizedForOrigin(
                        UpdateOperationKind.DOWNLOAD,
                        origin,
                    ),
                )
            }
            if (origin == UpdateCommandOrigin.AUTOMATIC_SCHEDULER &&
                (modeOverride ?: _state.value.mode) != UpdateMode.AUTO_DOWNLOAD
            ) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.AutomaticOperationDisabled,
                )
            }
            val running = activeOperation
            if (running != null) {
                return if (running.kind == UpdateOperationKind.DOWNLOAD) {
                    UpdateCommandResult.Deduplicated(running.operationId, running.kind)
                } else {
                    UpdateCommandResult.Rejected(
                        UpdateCommandRejection.OperationInProgress(
                            running.kind,
                            running.operationId,
                        ),
                    )
                }
            }
            val current = _state.value
            if (current.installState is UpdateInstallState.AwaitingSystemConfirmation) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.InstallInProgress)
            }
            if (current.downloadState is UpdateDownloadState.Completed) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.AlreadyDownloaded)
            }
            val meta = verifiedMetadata
            if (meta == null || verifiedSignedMetadata == null ||
                current.availableUpdate == null
            ) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.NoVerifiedUpdate)
            }
            if (anchor == null) {
                return UpdateCommandResult.Rejected(UpdateCommandRejection.TrustAnchorUnavailable)
            }
            if (deviceApi !in SUPPORTED_API_RANGE) {
                return UpdateCommandResult.Rejected(
                    UpdateCommandRejection.UnsupportedDeviceApi(deviceApi),
                )
            }
            val now = nowEpochSeconds()
            val expiry = parseEpoch(meta.expiresAt)
            if (expiry == null || expiry <= now) {
                invalidateVerifiedMetadataLocked(
                    checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                    error = UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
                    lastFailedOperation = UpdateOperationKind.CHECK,
                    deleteArtifactVersion = null,
                )
                return UpdateCommandResult.Rejected(UpdateCommandRejection.MetadataExpired)
            }
            metadata = meta
            active = ActiveOperation(
                operationId = operationId,
                kind = UpdateOperationKind.DOWNLOAD,
                origin = origin,
                stateBefore = current,
                externalCancellation = externalCancellation,
            )
            activeOperation = active
            registerOperationLocked(active)
            _state.value = current.copy(
                downloadState = UpdateDownloadState.InProgress(
                    versionName = meta.versionName,
                    versionCode = meta.versionCode,
                    bytesDownloaded = 0L,
                    totalBytes = meta.sizeBytes,
                ),
                lastError = null,
                lastFailedOperation = null,
                activeOperation = ActiveUpdateOperation(
                    operationId = operationId,
                    kind = UpdateOperationKind.DOWNLOAD,
                    origin = origin,
                ),
            )
        }
        emit(
            UpdateEvent.DownloadStarted(
                operationId = operationId,
                origin = origin,
                versionName = metadata.versionName,
                versionCode = metadata.versionCode,
                sizeBytes = metadata.sizeBytes,
            ),
        )
        return try {
            executor.execute { runDownload(active) }
            UpdateCommandResult.Accepted(operationId)
        } catch (_: RejectedExecutionException) {
            synchronized(lock) {
                if (activeOperation === active) activeOperation = null
                operationCompletions.remove(active.operationId)
                val current = _state.value
                _state.value = current.copy(
                    downloadState = UpdateDownloadState.Failed(
                        metadata.versionName,
                        UpdateEngineError.UnexpectedFailure,
                    ),
                    lastError = UpdateEngineError.UnexpectedFailure,
                    lastFailedOperation = UpdateOperationKind.DOWNLOAD,
                    activeOperation = null,
                )
            }
            emit(
                UpdateEvent.DownloadFinished(
                    operationId = operationId,
                    origin = origin,
                    versionName = metadata.versionName,
                    completed = false,
                    error = UpdateEngineError.UnexpectedFailure,
                ),
            )
            UpdateCommandResult.Rejected(UpdateCommandRejection.OperationNotStarted)
        }
    }

    private fun runDownload(active: ActiveOperation) {
        try {
            if (active.isCancelled()) {
                finishDownloadCancelled(active, currentDownloadVersionName())
                return
            }
            val now = nowEpochSeconds()
            val observed = safeObserveInstalled()
            val identityRejection = installedIdentityRejection(observed.identity)
            if (identityRejection != null) {
                finishDownloadFailure(
                    active,
                    currentDownloadVersionName(),
                    UpdateEngineError.InstalledIdentityRejected(identityRejection),
                )
                return
            }
            if (deviceApi !in SUPPORTED_API_RANGE) {
                finishDownloadFailure(
                    active,
                    currentDownloadVersionName(),
                    UpdateEngineError.UnsupportedDeviceApi(deviceApi),
                )
                return
            }
            if (anchor == null) {
                finishDownloadFailure(
                    active,
                    currentDownloadVersionName(),
                    UpdateEngineError.MissingTrustAnchor,
                )
                return
            }
            val updateIdentity = resolveUpdateIdentity(observed).first
            if (updateIdentity == null) {
                finishDownloadFailure(
                    active,
                    currentDownloadVersionName(),
                    UpdateEngineError.InstalledArtifactUnavailable,
                )
                return
            }
            val meta: VerifiedUpdateMetadata?
            val signed: SignedUpdateMetadata?
            synchronized(lock) {
                meta = verifiedMetadata
                signed = verifiedSignedMetadata
            }
            if (meta == null || signed == null) {
                finishDownloadFailure(
                    active,
                    currentDownloadVersionName(),
                    UpdateEngineError.InvalidMetadata,
                )
                return
            }
            val expiry = parseEpoch(meta.expiresAt)
            if (expiry == null || expiry <= now) {
                finishDownloadFailure(
                    active,
                    meta.versionName,
                    UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
                )
                return
            }
            if (meta.versionCode.toLong() <= updateIdentity.versionCode.toLong()) {
                finishDownloadInstalledAdvanced(active, meta, observed.identity)
                return
            }
            val progress = ProgressSession(
                initialUrl = meta.url,
                totalBytes = meta.sizeBytes,
            ) { bytes, _ -> handleDownloadProgress(active, bytes) }
            lastHookRejection.set(null)
            transportWrapper.beginProgress(progress)
            var unexpected = false
            val result: UpdateDownloadResult? = try {
                downloadClient.downloadApk(
                    signedMetadata = signed,
                    directory = privateDownloadsDir,
                    installed = updateIdentity,
                    deviceApi = deviceApi,
                    apkVerifier = UpdateApkArtifactVerifier { tempFile, _, hookSigned ->
                        verifyTemporaryApk(
                            tempFile = tempFile,
                            signedMetadata = hookSigned,
                        )
                    },
                    nowEpochSeconds = now,
                    cancellation = active.cancellation,
                )
            } catch (_: Exception) {
                unexpected = true
                null
            } finally {
                transportWrapper.endProgress(progress)
            }
            if (unexpected || result == null) {
                finishDownloadFailure(
                    active,
                    meta.versionName,
                    UpdateEngineError.UnexpectedFailure,
                )
                return
            }
            when (result) {
                is UpdateDownloadResult.Completed -> {
                    val freshObserved = safeObserveInstalled()
                    val freshIdentityRejection = installedIdentityRejection(freshObserved.identity)
                    if (freshIdentityRejection != null) {
                        deleteOwnedArtifact(meta.versionName)
                        finishDownloadFailure(
                            active,
                            meta.versionName,
                            UpdateEngineError.InstalledIdentityRejected(freshIdentityRejection),
                        )
                        return
                    }
                    val postNow = nowEpochSeconds()
                    val postReason = validateFinalApk(
                        apkFile = result.file,
                        signedMetadata = result.signedMetadata,
                        expectedMetadata = result.metadata,
                        installed = freshObserved.identity,
                        nowEpochSeconds = postNow,
                    )
                    if (postReason != null) {
                        deleteOwnedArtifact(result.metadata.versionName)
                        finishDownloadPostValidationRejection(
                            active,
                            result.metadata,
                            freshObserved.identity,
                            postReason,
                        )
                    } else {
                        finishDownloadCompleted(
                            active,
                            result.metadata,
                            freshObserved.identity,
                        )
                    }
                }

                is UpdateDownloadResult.Failed -> {
                    val hookReason = lastHookRejection.get()
                    val error = if (result.failure == UpdateFailure.ArtifactRejected &&
                        hookReason != null
                    ) {
                        UpdateEngineError.ApkRejected(hookReason)
                    } else {
                        mapUpdateFailure(result.failure)
                    }
                    finishDownloadFailure(active, meta.versionName, error)
                }

                UpdateDownloadResult.Cancelled -> finishDownloadCancelled(active, meta.versionName)
            }
        } catch (_: Exception) {
            finishDownloadFailure(
                active,
                currentDownloadVersionName(),
                UpdateEngineError.UnexpectedFailure,
            )
        }
    }

    private fun currentDownloadVersionName(): String? {
        return when (val current = _state.value.downloadState) {
            is UpdateDownloadState.InProgress -> current.versionName
            is UpdateDownloadState.Completed -> current.versionName
            is UpdateDownloadState.Cancelled -> current.versionName
            is UpdateDownloadState.Failed -> current.versionName
            UpdateDownloadState.None -> _state.value.availableUpdate?.versionName
        }
    }

    private fun verifyTemporaryApk(
        tempFile: File,
        signedMetadata: SignedUpdateMetadata,
    ): Boolean {
        if (!isDirectPrivateTempFile(tempFile)) {
            lastHookRejection.set(InstallRejection.APK_NOT_PRIVATE)
            return false
        }
        val check = try {
            validator.checkDownloadStagingArtifact(
                apkFile = tempFile,
                signedMetadata = signedMetadata,
                installed = safeObserveInstalled().identity,
                deviceApi = deviceApi,
                nowEpochSeconds = nowEpochSeconds(),
            )
        } catch (_: Exception) {
            StagingArtifactCheck.Rejected(InstallRejection.APK_READ_FAILED)
        }
        return when (check) {
            StagingArtifactCheck.Accepted -> true
            is StagingArtifactCheck.Rejected -> {
                lastHookRejection.set(check.reason)
                false
            }
        }
    }

    private fun handleDownloadProgress(
        active: ActiveOperation,
        bytes: Long,
    ) {
        synchronized(lock) {
            if (activeOperation !== active) return
            val current = _state.value
            val inProgress = current.downloadState as? UpdateDownloadState.InProgress ?: return
            val capped = bytes.coerceAtLeast(0L).coerceAtMost(inProgress.totalBytes)
            val last = active.lastProgressBytes
            val shouldReport = capped == 0L ||
                capped >= inProgress.totalBytes ||
                last == 0L ||
                capped > last + PROGRESS_STEP_BYTES ||
                capped < last
            if (!shouldReport) return
            active.lastProgressBytes = capped
            _state.value = current.copy(
                downloadState = inProgress.copy(bytesDownloaded = capped),
            )
            emitLocked(
                UpdateEvent.DownloadProgress(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = inProgress.versionName,
                    bytesDownloaded = capped,
                    totalBytes = inProgress.totalBytes,
                ),
            )
        }
    }

    private fun finishDownloadCompleted(
        active: ActiveOperation,
        metadata: VerifiedUpdateMetadata,
        observed: InstalledAppIdentity,
    ) {
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            _state.value = current.copy(
                installedVersionCode = observed.versionCode.takeIf {
                    !observed.malformed && it > 0L
                },
                installedVersionName = observed.versionName.takeIf { !observed.malformed },
                installedIdentitySupported = installedIdentityRejection(observed) == null,
                downloadState = UpdateDownloadState.Completed(
                    versionName = metadata.versionName,
                    versionCode = metadata.versionCode,
                    sizeBytes = metadata.sizeBytes,
                    sha256 = metadata.sha256,
                ),
                lastError = null,
                lastFailedOperation = null,
                activeOperation = null,
            )
            completeOperationLocked(active, cancelled = false, error = null)
            emitLocked(
                UpdateEvent.DownloadFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = metadata.versionName,
                    completed = true,
                ),
            )
        }
    }

    private fun finishDownloadPostValidationRejection(
        active: ActiveOperation,
        metadata: VerifiedUpdateMetadata,
        observed: InstalledAppIdentity,
        reason: InstallRejection,
    ) {
        val error = UpdateEngineError.ApkRejected(reason)
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            if (metadataInvalidatingReasons.contains(reason)) {
                clearVerifiedMetadataLocked()
                val newPersisted = persisted.copy(
                    metadataBytes = null,
                    signatureBytes = null,
                    releaseNotes = null,
                    deferredVersionName = null,
                )
                writeStoreLocked(newPersisted)
                _state.value = current.copy(
                    installedVersionCode = observed.versionCode.takeIf {
                        !observed.malformed && it > 0L
                    } ?: current.installedVersionCode,
                    installedVersionName = observed.versionName
                        ?: current.installedVersionName,
                    installedIdentitySupported = installedIdentityRejection(observed) == null,
                    checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                    availableUpdate = null,
                    downloadState = UpdateDownloadState.None,
                    lastError = error,
                    lastFailedOperation = UpdateOperationKind.CHECK,
                    deferredVersionName = null,
                    activeOperation = null,
                )
            } else {
                _state.value = current.copy(
                    installedVersionCode = observed.versionCode.takeIf {
                        !observed.malformed && it > 0L
                    } ?: current.installedVersionCode,
                    installedVersionName = observed.versionName
                        ?: current.installedVersionName,
                    installedIdentitySupported = installedIdentityRejection(observed) == null,
                    downloadState = UpdateDownloadState.Failed(metadata.versionName, error),
                    lastError = error,
                    lastFailedOperation = UpdateOperationKind.DOWNLOAD,
                    activeOperation = null,
                )
            }
            completeOperationLocked(active, cancelled = false, error = error)
            emitLocked(
                UpdateEvent.DownloadFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = metadata.versionName,
                    completed = false,
                    error = error,
                ),
            )
        }
    }

    private fun finishDownloadInstalledAdvanced(
        active: ActiveOperation,
        metadata: VerifiedUpdateMetadata,
        observed: InstalledAppIdentity,
    ) {
        val error = UpdateEngineError.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER)
        val equal = metadata.versionCode.toLong() == observed.versionCode
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            clearVerifiedMetadataLocked()
            val newPersisted = if (equal) {
                persisted.copy(releaseNotes = null, deferredVersionName = null)
            } else {
                persisted.copy(
                    metadataBytes = null,
                    signatureBytes = null,
                    releaseNotes = null,
                    deferredVersionName = null,
                )
            }
            writeStoreLocked(newPersisted)
            val current = _state.value
            _state.value = current.copy(
                installedVersionCode = observed.versionCode.takeIf { it > 0L }
                    ?: current.installedVersionCode,
                installedVersionName = observed.versionName ?: current.installedVersionName,
                installedIdentitySupported = true,
                checkStatus = if (equal) {
                    UpdateCheckStatus.UP_TO_DATE
                } else {
                    UpdateCheckStatus.NEEDS_CHECK
                },
                availableUpdate = null,
                downloadState = UpdateDownloadState.None,
                lastError = error,
                lastFailedOperation = if (equal) {
                    UpdateOperationKind.DOWNLOAD
                } else {
                    UpdateOperationKind.CHECK
                },
                deferredVersionName = null,
                activeOperation = null,
            )
            completeOperationLocked(active, cancelled = false, error = error)
            emitLocked(
                UpdateEvent.DownloadFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = metadata.versionName,
                    completed = false,
                    error = error,
                ),
            )
        }
    }

    private fun finishDownloadFailure(
        active: ActiveOperation,
        versionName: String?,
        error: UpdateEngineError,
    ) {
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            val invalidates = errorInvalidatesVerifiedMetadata(error)
            if (invalidates) {
                clearVerifiedMetadataLocked()
                val newPersisted = persisted.copy(
                    metadataBytes = null,
                    signatureBytes = null,
                    releaseNotes = null,
                    deferredVersionName = null,
                )
                writeStoreLocked(newPersisted)
                _state.value = current.copy(
                    checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                    availableUpdate = null,
                    downloadState = UpdateDownloadState.None,
                    lastError = error,
                    lastFailedOperation = UpdateOperationKind.CHECK,
                    deferredVersionName = null,
                    activeOperation = null,
                )
            } else {
                _state.value = current.copy(
                    downloadState = if (current.availableUpdate != null) {
                        UpdateDownloadState.Failed(versionName, error)
                    } else {
                        UpdateDownloadState.None
                    },
                    lastError = error,
                    lastFailedOperation = if (current.availableUpdate != null) {
                        UpdateOperationKind.DOWNLOAD
                    } else {
                        UpdateOperationKind.CHECK
                    },
                    activeOperation = null,
                )
            }
            completeOperationLocked(active, cancelled = false, error = error)
            emitLocked(
                UpdateEvent.DownloadFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = versionName,
                    completed = false,
                    error = error,
                ),
            )
        }
    }

    private fun finishDownloadCancelled(
        active: ActiveOperation,
        versionName: String?,
    ) {
        synchronized(lock) {
            if (activeOperation === active) activeOperation = null
            val current = _state.value
            _state.value = current.copy(
                downloadState = UpdateDownloadState.Cancelled(versionName),
                lastError = UpdateEngineError.Cancelled,
                lastFailedOperation = UpdateOperationKind.DOWNLOAD,
                activeOperation = null,
            )
            completeOperationLocked(active, cancelled = true, error = UpdateEngineError.Cancelled)
            emitLocked(
                UpdateEvent.DownloadFinished(
                    operationId = active.operationId,
                    origin = active.origin,
                    versionName = versionName,
                    completed = false,
                    cancelled = true,
                    error = UpdateEngineError.Cancelled,
                ),
            )
        }
    }

    private fun errorInvalidatesVerifiedMetadata(error: UpdateEngineError): Boolean {
        if (error is UpdateEngineError.MissingTrustAnchor) return true
        if (error is UpdateEngineError.InstalledArtifactUnavailable) return true
        if (error is UpdateEngineError.VerificationRejected) {
            return error.reason == UpdateRejectionReason.EXPIRED ||
                error.reason == UpdateRejectionReason.VERSION_NOT_NEWER ||
                error.reason == UpdateRejectionReason.MISSING_TRUST_ANCHOR ||
                error.reason == UpdateRejectionReason.KEY_ID_MISMATCH
        }
        if (error is UpdateEngineError.ApkRejected) {
            return metadataInvalidatingReasons.contains(error.reason)
        }
        return error is UpdateEngineError.InstalledIdentityRejected ||
            error is UpdateEngineError.UnsupportedDeviceApi
    }

    // ---------------------------------------------------------------------
    // Install helpers
    // ---------------------------------------------------------------------

    private fun handleLocalInstallValidationRejectionLocked(
        metadata: VerifiedUpdateMetadata,
        reason: InstallRejection,
    ) {
        val error = UpdateEngineError.InstallVerificationRejected(reason)
        val current = _state.value
        if (metadataInvalidatingReasons.contains(reason)) {
            clearVerifiedMetadataLocked()
            val newPersisted = persisted.copy(
                metadataBytes = null,
                signatureBytes = null,
                releaseNotes = null,
                deferredVersionName = null,
            )
            writeStoreLocked(newPersisted)
            deleteOwnedArtifact(metadata.versionName)
            _state.value = current.copy(
                checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                availableUpdate = null,
                downloadState = UpdateDownloadState.None,
                installState = UpdateInstallState.Failed(metadata.versionName, error),
                lastError = error,
                lastFailedOperation = UpdateOperationKind.INSTALL,
                deferredVersionName = null,
            )
        } else {
            deleteOwnedArtifact(metadata.versionName)
            _state.value = current.copy(
                downloadState = UpdateDownloadState.Failed(metadata.versionName, error),
                installState = UpdateInstallState.Failed(metadata.versionName, error),
                lastError = error,
                lastFailedOperation = UpdateOperationKind.INSTALL,
            )
        }
    }

    private fun handleSystemInstallRejectionLocked(
        pending: PendingInstallRecord,
        reason: InstallRejection,
        error: UpdateEngineError,
    ) {
        val current = _state.value
        if (metadataInvalidatingReasons.contains(reason)) {
            clearVerifiedMetadataLocked()
            val newPersisted = persisted.copy(
                metadataBytes = null,
                signatureBytes = null,
                releaseNotes = null,
                deferredVersionName = null,
                pendingInstall = null,
            )
            writeStoreLocked(newPersisted)
            deleteOwnedArtifact(pending.expectedVersionName)
            _state.value = current.copy(
                checkStatus = UpdateCheckStatus.NEEDS_CHECK,
                availableUpdate = null,
                downloadState = UpdateDownloadState.None,
                lastError = error,
                deferredVersionName = null,
            )
        } else {
            deleteOwnedArtifact(pending.expectedVersionName)
            _state.value = current.copy(
                downloadState = UpdateDownloadState.Failed(
                    pending.expectedVersionName,
                    error,
                ),
                lastError = error,
            )
        }
    }

    private fun confirmInstalledLocked(
        pending: PendingInstallRecord,
        confirmed: UpdateInstallOutcome.InstalledVerified,
        observed: InstalledAppIdentity,
    ) {
        pendingInstall = null
        deleteOwnedArtifact(pending.expectedVersionName)
        verifiedMetadata = null
        verifiedSignedMetadata = null
        verifiedReleaseNotes = null
        val newPersisted = persisted.copy(
            pendingInstall = null,
            releaseNotes = null,
            deferredVersionName = null,
        )
        writeStoreLocked(newPersisted)
        _state.value = _state.value.copy(
            installedVersionCode = confirmed.versionCode,
            installedVersionName = confirmed.versionName,
            installedIdentitySupported = installedIdentityRejection(observed) == null,
            checkStatus = UpdateCheckStatus.UP_TO_DATE,
            availableUpdate = null,
            downloadState = UpdateDownloadState.None,
            installState = UpdateInstallState.Confirmed(
                versionName = confirmed.versionName,
                versionCode = confirmed.versionCode,
            ),
            lastError = null,
            lastFailedOperation = null,
            deferredVersionName = null,
            activeOperation = null,
        )
        emitLocked(
            UpdateEvent.InstallConfirmed(
                requestId = pending.requestId,
                versionCode = confirmed.versionCode,
                versionName = confirmed.versionName,
                previousVersionCode = confirmed.previousVersionCode,
            ),
        )
    }

    // ---------------------------------------------------------------------
    // Shared helpers
    // ---------------------------------------------------------------------

    private fun invalidateVerifiedMetadataLocked(
        checkStatus: UpdateCheckStatus,
        error: UpdateEngineError,
        lastFailedOperation: UpdateOperationKind?,
        deleteArtifactVersion: String?,
    ) {
        clearVerifiedMetadataLocked()
        if (deleteArtifactVersion != null) deleteOwnedArtifact(deleteArtifactVersion)
        val newPersisted = persisted.copy(
            metadataBytes = null,
            signatureBytes = null,
            releaseNotes = null,
            deferredVersionName = null,
        )
        writeStoreLocked(newPersisted)
        val current = _state.value
        _state.value = current.copy(
            checkStatus = checkStatus,
            availableUpdate = null,
            downloadState = UpdateDownloadState.None,
            lastError = error,
            lastFailedOperation = lastFailedOperation,
            deferredVersionName = null,
            activeOperation = null,
        )
    }

    private fun clearVerifiedMetadataLocked() {
        verifiedMetadata = null
        verifiedSignedMetadata = null
        verifiedReleaseNotes = null
    }

    /**
     * Re-runs the real install validator on a canonical private final APK and
     * closes its staging copy. Returns null when valid, or the rejection reason.
     */
    private fun validateFinalApk(
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
        expectedMetadata: VerifiedUpdateMetadata,
        installed: InstalledAppIdentity,
        nowEpochSeconds: Long,
    ): InstallRejection? {
        return try {
            if (!apkFile.exists()) return InstallRejection.APK_NOT_REGULAR_FILE
            val validation = validator.validate(
                apkFile = apkFile,
                signedMetadata = signedMetadata,
                installed = installed,
                deviceApi = deviceApi,
                nowEpochSeconds = nowEpochSeconds,
            )
            when (validation) {
                is InstallValidationResult.Valid -> {
                    val apk = validation.apk
                    val mismatch = if (apk.metadata != expectedMetadata) {
                        InstallRejection.INVALID_METADATA
                    } else {
                        null
                    }
                    apk.close()
                    mismatch
                }

                is InstallValidationResult.Rejected -> validation.reason
            }
        } catch (_: Exception) {
            InstallRejection.APK_READ_FAILED
        }
    }

    private fun resolveUpdateIdentity(
        observed: ObservedInstalledApp,
    ): Pair<InstalledUpdateIdentity?, UpdateEngineError?> {
        val rejection = installedIdentityRejection(observed.identity)
        if (rejection != null) {
            return null to UpdateEngineError.InstalledIdentityRejected(rejection)
        }
        val update = observed.updateIdentity
            ?: return null to UpdateEngineError.InstalledArtifactUnavailable
        if (update.versionCode.toLong() != observed.identity.versionCode ||
            update.versionName != observed.identity.versionName ||
            !isLowerHexSha256(update.artifactSha256)
        ) {
            return null to UpdateEngineError.InstalledArtifactUnavailable
        }
        return update to null
    }

    private fun isDirectPrivateTempFile(file: File): Boolean {
        val dirCanonical = try {
            privateDownloadsDir.canonicalFile
        } catch (_: Exception) {
            return false
        }
        val fileCanonical = try {
            file.canonicalFile
        } catch (_: Exception) {
            return false
        }
        if (fileCanonical.parentFile != dirCanonical) return false
        val declaredParent = try {
            file.parentFile?.canonicalFile
        } catch (_: Exception) {
            null
        }
        if (declaredParent != dirCanonical) return false
        if (Files.isSymbolicLink(privateDownloadsDir.toPath()) ||
            Files.isSymbolicLink(file.toPath())
        ) {
            return false
        }
        return file.name.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX) &&
            file.name.endsWith(UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX)
    }

    private fun isOwnedArtifactPresent(versionName: String): Boolean {
        val file = ownedArtifactFile(versionName) ?: return false
        return try {
            file.exists() && !Files.isSymbolicLink(file.toPath())
        } catch (_: SecurityException) {
            false
        }
    }

    private fun deleteOwnedArtifact(versionName: String): Boolean {
        val file = ownedArtifactFile(versionName) ?: return false
        return try {
            if (!file.exists() && !Files.isSymbolicLink(file.toPath())) return true
            Files.deleteIfExists(file.toPath())
        } catch (_: Exception) {
            false
        }
    }

    private fun ownedArtifactFile(versionName: String): File? {
        if (!STABLE_VERSION_NAME_REGEX.matches(versionName)) return null
        val dirCanonical = try {
            privateDownloadsDir.canonicalFile
        } catch (_: Exception) {
            return null
        }
        if (Files.isSymbolicLink(privateDownloadsDir.toPath())) return null
        val file = File(privateDownloadsDir, UpdateEndpoints.apkFileName(versionName))
        val parentCanonical = try {
            file.parentFile?.canonicalFile
        } catch (_: Exception) {
            null
        }
        if (parentCanonical != dirCanonical) return null
        return file
    }

    private fun cleanupTemporaryFilesSafe(): Int {
        return try {
            if (!privateDownloadsDir.isDirectory ||
                Files.isSymbolicLink(privateDownloadsDir.toPath())
            ) {
                0
            } else {
                downloadClient.cleanupTemporaryFiles(privateDownloadsDir)
            }
        } catch (_: Exception) {
            0
        }
    }

    private fun installedIdentityRejection(installed: InstalledAppIdentity): InstallRejection? {
        if (installed.malformed) return InstallRejection.INSTALLED_IDENTITY_MALFORMED
        if (installed.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE) {
            return InstallRejection.INSTALLED_PACKAGE_MISMATCH
        }
        if (installed.versionCode !in 1L..UpdateInstallPolicy.MAX_VERSION_CODE.toLong()) {
            return InstallRejection.INSTALLED_IDENTITY_MALFORMED
        }
        if (installed.hasMultipleSigners || installed.signerCertificatesSha256.size > 1) {
            return InstallRejection.INSTALLED_MULTIPLE_SIGNERS
        }
        if (installed.signerCertificatesSha256.isEmpty()) {
            return InstallRejection.INSTALLED_UNSIGNED_OR_MISSING_SIGNER
        }
        val signer = installed.signerCertificatesSha256.single()
        if (!isLowerHexSha256(signer) ||
            signer != UpdateInstallPolicy.PRODUCTION_CERT_SHA256
        ) {
            return InstallRejection.INSTALLED_UNEXPECTED_SIGNER
        }
        return null
    }

    private fun notConfirmedError(
        pending: PendingInstallRecord,
        observed: InstalledAppIdentity,
        supported: Boolean,
    ): UpdateEngineError.InstalledVersionNotConfirmed {
        return UpdateEngineError.InstalledVersionNotConfirmed(
            expectedVersionCode = pending.expectedVersionCode.toLong(),
            observedVersionCode = observed.versionCode.takeIf {
                supported && !observed.malformed && it > 0L
            },
        )
    }

    private fun mapUpdateFailure(failure: UpdateFailure): UpdateEngineError = when (failure) {
        is UpdateFailure.Http -> UpdateEngineError.Http(failure.statusCode)
        is UpdateFailure.Network -> UpdateEngineError.Offline(failure.timeout)
        is UpdateFailure.InvalidRedirect -> UpdateEngineError.InvalidRedirect(failure.reason)
        UpdateFailure.TooManyRedirects -> UpdateEngineError.TooManyRedirects
        is UpdateFailure.ResponseTooLarge -> UpdateEngineError.ResponseTooLarge(failure.limitBytes)
        UpdateFailure.MalformedReleaseList -> UpdateEngineError.MalformedReleaseList
        is UpdateFailure.NoStableTvRelease -> UpdateEngineError.NoStableTvRelease(
            failure.releaseCount,
        )

        is UpdateFailure.VerificationRejected -> if (
            failure.reason == UpdateRejectionReason.MISSING_TRUST_ANCHOR
        ) {
            UpdateEngineError.MissingTrustAnchor
        } else {
            UpdateEngineError.VerificationRejected(failure.reason)
        }

        is UpdateFailure.ReleaseTagMismatch -> UpdateEngineError.ReleaseTagMismatch(
            failure.expectedVersionName,
            failure.actualVersionName,
        )

        UpdateFailure.InvalidMetadata -> UpdateEngineError.InvalidMetadata
        is UpdateFailure.InsufficientSpace -> UpdateEngineError.InsufficientSpace(
            failure.requiredBytes,
            failure.availableBytes,
        )

        is UpdateFailure.SizeMismatch -> UpdateEngineError.SizeMismatch(
            failure.expectedBytes,
            failure.actualBytes,
        )

        is UpdateFailure.Sha256Mismatch -> UpdateEngineError.Sha256Mismatch(
            failure.expectedSha256,
            failure.actualSha256,
        )

        UpdateFailure.ArtifactRejected -> UpdateEngineError.ArtifactRejected
        is UpdateFailure.Storage -> UpdateEngineError.Storage(failure.operation)
    }

    private fun safeObserveInstalled(): ObservedInstalledApp = try {
        installedProvider()
    } catch (_: Exception) {
        ObservedInstalledApp(
            identity = InstalledAppIdentity(
                packageName = UpdateInstallPolicy.PRODUCTION_PACKAGE,
                versionCode = 0L,
                versionName = null,
                signerCertificatesSha256 = emptyList(),
                hasMultipleSigners = false,
                malformed = true,
            ),
            updateIdentity = null,
        )
    }

    private fun VerifiedUpdateMetadata.toAvailable(
        releaseNotes: String?,
    ): AvailableUpdate = AvailableUpdate(
        versionCode = versionCode,
        versionName = versionName,
        sizeBytes = sizeBytes,
        minApi = minApi,
        sha256 = sha256,
        expiresAt = expiresAt,
        releaseNotes = releaseNotes,
    )

    private fun writeStoreLocked(newPersisted: UpdatePersistedState): Boolean {
        return try {
            val ok = store.write(newPersisted)
            if (ok) persisted = newPersisted
            ok
        } catch (_: Exception) {
            false
        }
    }

    private fun parseEpoch(value: String): Long? = try {
        Instant.parse(value).epochSecond
    } catch (_: DateTimeParseException) {
        null
    }

    private fun emit(event: UpdateEvent) {
        _events.tryEmit(event)
    }

    private fun emitLocked(event: UpdateEvent) {
        _events.tryEmit(event)
    }

    private fun nextId(prefix: String): String = "$prefix-${idCounter.incrementAndGet()}"

    private class ActiveOperation(
        val operationId: String,
        val kind: UpdateOperationKind,
        val origin: UpdateCommandOrigin,
        val stateBefore: UpdateState,
        val externalCancellation: UpdateCancellation?,
        val cancelled: AtomicBoolean = AtomicBoolean(false),
    ) {
        val completion = CompletableFuture<BackgroundOperationCompletion>()
        val cancellation = UpdateCancellation {
            cancelled.get() || (externalCancellation?.isCancelled() == true)
        }
        var lastProgressBytes: Long = 0L
        fun isCancelled(): Boolean = cancellation.isCancelled()
    }

    private companion object {
        val SUPPORTED_API_RANGE =
            UpdateInstallPolicy.MIN_SUPPORTED_API..UpdateInstallPolicy.MAX_SUPPORTED_API
        val STABLE_VERSION_NAME_REGEX =
            Regex("^(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})$")
        const val PROGRESS_STEP_BYTES = 64L * 1024L
        const val MAX_TRACKED_OPERATIONS = 32

        val metadataInvalidatingReasons = setOf(
            InstallRejection.METADATA_EXPIRED,
            InstallRejection.VERSION_NOT_NEWER,
            InstallRejection.DEVICE_API_TOO_LOW,
            InstallRejection.UNSUPPORTED_DEVICE_API,
            InstallRejection.INVALID_METADATA,
            InstallRejection.MISSING_TRUST_ANCHOR,
            InstallRejection.METADATA_SIGNATURE_INVALID,
            InstallRejection.INSTALLED_IDENTITY_MALFORMED,
            InstallRejection.INSTALLED_PACKAGE_MISMATCH,
            InstallRejection.INSTALLED_MULTIPLE_SIGNERS,
            InstallRejection.INSTALLED_UNSIGNED_OR_MISSING_SIGNER,
            InstallRejection.INSTALLED_UNEXPECTED_SIGNER,
        )

        fun isLowerHexSha256(value: String): Boolean =
            value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

        fun defaultExecutor(): Executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "masach-update-engine").apply { isDaemon = true }
        }
    }
}
