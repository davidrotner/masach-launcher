package io.github.davidrotner.masach.ui.updates

import io.github.davidrotner.masach.update.engine.AvailableUpdate
import io.github.davidrotner.masach.update.engine.ActiveUpdateOperation
import io.github.davidrotner.masach.update.engine.LocalInstallApproval
import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateCommandRejection
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.engine.UpdateDownloadState
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateInstallState
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateOperationKind
import io.github.davidrotner.masach.update.engine.UpdateState
import io.github.davidrotner.masach.update.install.InstallFailure
import io.github.davidrotner.masach.update.install.InstallRejection
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundMode
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine

/**
 * Narrow bridge over the update engine. It exposes only the coordinator
 * operations the TV Updates screen needs. Every call uses TV_LOCAL except
 * [approveLocalInstall], which takes an explicit foreground proof created by
 * the Activity after the local confirmation dialog. There is no remote origin
 * or remote approval method here.
 */
internal interface UpdatesEngineBackend {
    val state: StateFlow<UpdateState>
    fun setMode(mode: UpdateMode): UpdateCommandResult
    fun checkNow(): UpdateCommandResult
    fun downloadUpdate(): UpdateCommandResult
    fun deleteDownload(): UpdateCommandResult
    fun deferUpdate(): UpdateCommandResult
    fun cancelActiveOperation(): UpdateCommandResult
    fun retryLastOperation(): UpdateCommandResult
    fun approveLocalInstall(approval: LocalInstallApproval): UpdateCommandResult
}

internal class CoordinatorUpdatesBackend(
    private val coordinator: UpdateCoordinator,
) : UpdatesEngineBackend {
    override val state: StateFlow<UpdateState> = coordinator.state

    override fun setMode(mode: UpdateMode): UpdateCommandResult =
        coordinator.setMode(mode, UpdateCommandOrigin.TV_LOCAL)

    override fun checkNow(): UpdateCommandResult =
        coordinator.checkNow(UpdateCommandOrigin.TV_LOCAL)

    override fun downloadUpdate(): UpdateCommandResult =
        coordinator.downloadUpdate(UpdateCommandOrigin.TV_LOCAL)

    override fun deleteDownload(): UpdateCommandResult =
        coordinator.deleteDownload(UpdateCommandOrigin.TV_LOCAL)

    override fun deferUpdate(): UpdateCommandResult =
        coordinator.deferUpdate(UpdateCommandOrigin.TV_LOCAL)

    override fun cancelActiveOperation(): UpdateCommandResult =
        coordinator.cancelActiveOperation(UpdateCommandOrigin.TV_LOCAL)

    override fun retryLastOperation(): UpdateCommandResult =
        coordinator.retryLastOperation(UpdateCommandOrigin.TV_LOCAL)

    override fun approveLocalInstall(approval: LocalInstallApproval): UpdateCommandResult =
        coordinator.approveLocalInstall(approval)
}

/**
 * Production presentation adapter.
 *
 * [localInstallApproval] is invoked only inside dispatch of
 * [UpdatesPortCommand.ApproveLocalInstall], which the screen emits only after
 * the user presses confirm in the explicit local confirmation dialog. In the
 * Android binding it should be:
 * `{ AndroidUpdateEngine.localInstallApproval(activity) }` on the focused
 * foreground Activity main thread. [applyScheduleMode] must apply the matching
 * background mode via `UpdateJobScheduler(context)` after the engine accepted
 * the mode; returning false surfaces a truthful scheduling failure.
 */
internal class UpdatesPresentationAdapter(
    private val backend: UpdatesEngineBackend,
    private val permissions: () -> UpdatesPermissions,
    private val localInstallApproval: () -> LocalInstallApproval?,
    private val applyScheduleMode: (UpdatesMode) -> Boolean = { true },
) : UpdatesEnginePort, UpdatesLocalInstallConfirmation {
    private val refreshTrigger = MutableStateFlow(0L)

    @Volatile
    private var armedLocalInstallTarget: UpdatesInstallTarget? = null

    override val snapshots: Flow<UpdatesSnapshot> =
        combine(backend.state, refreshTrigger) { state, _ ->
            mapUpdateStateForPresentation(state, permissions())
        }

    override fun currentSnapshot(): UpdatesSnapshot =
        mapUpdateStateForPresentation(backend.state.value, permissions())

    override fun refresh() {
        invalidateLocalInstallConfirmation()
        refreshTrigger.value = refreshTrigger.value + 1L
    }

    override fun armLocalInstallConfirmation(target: UpdatesInstallTarget): Boolean {
        val current = currentSnapshot().exactInstallTarget()
        if (current == null || current != target) {
            armedLocalInstallTarget = null
            return false
        }
        armedLocalInstallTarget = target
        return true
    }

    override fun invalidateLocalInstallConfirmation() {
        armedLocalInstallTarget = null
    }

    override fun dispatch(command: UpdatesPortCommand): UpdatesCommandOutcome = when (command) {
        UpdatesPortCommand.CheckNow -> mapCommandResult(backend.checkNow())
        UpdatesPortCommand.DownloadUpdate -> mapCommandResult(backend.downloadUpdate())
        UpdatesPortCommand.CancelActiveOperation -> mapCommandResult(backend.cancelActiveOperation())
        UpdatesPortCommand.DeleteDownload -> mapCommandResult(backend.deleteDownload())
        UpdatesPortCommand.DeferUpdate -> mapCommandResult(backend.deferUpdate())
        UpdatesPortCommand.RetryLastOperation -> mapCommandResult(backend.retryLastOperation())
        is UpdatesPortCommand.SetMode -> {
            val result = mapCommandResult(backend.setMode(command.mode.toEngineMode()))
            if (result is UpdatesCommandOutcome.Accepted ||
                result is UpdatesCommandOutcome.Deduplicated
            ) {
                if (applyScheduleMode(command.mode)) {
                    result
                } else {
                    UpdatesCommandOutcome.Rejected(UpdatesRejection.SCHEDULING_FAILED)
                }
            } else {
                result
            }
        }
        UpdatesPortCommand.ApproveLocalInstall -> {
            val armed = armedLocalInstallTarget
            armedLocalInstallTarget = null
            val current = currentSnapshot().exactInstallTarget()
            if (armed == null || current == null || armed != current) {
                UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED)
            } else {
                val approval = try {
                    localInstallApproval()
                } catch (_: RuntimeException) {
                    null
                }
                if (approval == null) {
                    UpdatesCommandOutcome.Rejected(UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL)
                } else {
                    mapCommandResult(backend.approveLocalInstall(approval))
                }
            }
        }
    }
}

internal fun UpdatesMode.toEngineMode(): UpdateMode = when (this) {
    UpdatesMode.MANUAL -> UpdateMode.MANUAL
    UpdatesMode.CHECK_NOTIFY -> UpdateMode.CHECK_AND_NOTIFY
    UpdatesMode.AUTO_DOWNLOAD -> UpdateMode.AUTO_DOWNLOAD
}

internal fun UpdatesMode.toBackgroundMode(): UpdateBackgroundMode = when (this) {
    UpdatesMode.MANUAL -> UpdateBackgroundMode.MANUAL
    UpdatesMode.CHECK_NOTIFY -> UpdateBackgroundMode.CHECK_NOTIFY
    UpdatesMode.AUTO_DOWNLOAD -> UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD
}

internal fun mapUpdateMode(mode: UpdateMode): UpdatesMode = when (mode) {
    UpdateMode.MANUAL -> UpdatesMode.MANUAL
    UpdateMode.CHECK_AND_NOTIFY -> UpdatesMode.CHECK_NOTIFY
    UpdateMode.AUTO_DOWNLOAD -> UpdatesMode.AUTO_DOWNLOAD
}

internal fun mapUpdateStateForPresentation(
    state: UpdateState,
    permissions: UpdatesPermissions,
): UpdatesSnapshot {
    val trusted = state.trustAnchorConfigured
    return UpdatesSnapshot(
        initialized = state.initialized,
        installedVersionName = state.installedVersionName,
        installedVersionCode = state.installedVersionCode,
        installedIdentitySupported = state.installedIdentitySupported,
        trustAnchorConfigured = trusted,
        checkStatus = mapCheckStatus(state.checkStatus),
        lastSuccessfulCheckAtEpochSeconds = state.lastSuccessfulCheckAtEpochSeconds,
        // Never leak available/download/install details without a trust anchor.
        availableUpdate = if (trusted) state.availableUpdate?.let(::mapAvailableUpdate) else null,
        downloadState = if (trusted) mapDownloadState(state.downloadState) else UpdatesDownloadState.None,
        installState = if (trusted) mapInstallState(state.installState) else UpdatesInstallState.Idle,
        lastFailure = state.lastError?.let(::mapEngineError),
        lastFailedOperation = state.lastFailedOperation?.let(::mapOperationKind),
        deferredVersionName = state.deferredVersionName,
        activeOperation = state.activeOperation?.let(::mapActiveOperation),
        mode = mapUpdateMode(state.mode),
        permissions = permissions,
        runtimeAvailable = true,
    )
}

internal fun mapCheckStatus(status: UpdateCheckStatus): UpdatesCheckStatus = when (status) {
    UpdateCheckStatus.NEVER_CHECKED -> UpdatesCheckStatus.NEVER_CHECKED
    UpdateCheckStatus.NEEDS_CHECK -> UpdatesCheckStatus.NEEDS_CHECK
    UpdateCheckStatus.CHECKING -> UpdatesCheckStatus.CHECKING
    UpdateCheckStatus.UP_TO_DATE -> UpdatesCheckStatus.UP_TO_DATE
    UpdateCheckStatus.UPDATE_AVAILABLE -> UpdatesCheckStatus.UPDATE_AVAILABLE
    UpdateCheckStatus.FAILED -> UpdatesCheckStatus.FAILED
}

internal fun mapOperationKind(kind: UpdateOperationKind): UpdatesOperationKind = when (kind) {
    UpdateOperationKind.CHECK -> UpdatesOperationKind.CHECK
    UpdateOperationKind.DOWNLOAD -> UpdatesOperationKind.DOWNLOAD
    UpdateOperationKind.INSTALL -> UpdatesOperationKind.INSTALL
    UpdateOperationKind.DELETE -> UpdatesOperationKind.DELETE
    UpdateOperationKind.DEFER -> UpdatesOperationKind.DEFER
    UpdateOperationKind.CANCEL -> UpdatesOperationKind.CANCEL
    UpdateOperationKind.RETRY -> UpdatesOperationKind.RETRY
    UpdateOperationKind.SET_MODE -> UpdatesOperationKind.SET_MODE
}

internal fun mapActiveOperation(operation: ActiveUpdateOperation): UpdatesActiveOperation =
    UpdatesActiveOperation(kind = mapOperationKind(operation.kind))

internal fun mapAvailableUpdate(update: AvailableUpdate): UpdatesAvailableUpdate =
    UpdatesAvailableUpdate(
        versionName = update.versionName,
        versionCode = update.versionCode.toLong(),
        sizeBytes = update.sizeBytes,
        minApi = update.minApi,
        expiresAt = update.expiresAt,
        releaseNotes = update.releaseNotes,
        sha256 = update.sha256,
    )

internal fun mapDownloadState(state: UpdateDownloadState): UpdatesDownloadState = when (state) {
    UpdateDownloadState.None -> UpdatesDownloadState.None
    is UpdateDownloadState.InProgress -> UpdatesDownloadState.InProgress(
        versionName = state.versionName,
        bytesDownloaded = state.bytesDownloaded,
        totalBytes = state.totalBytes,
    )
    is UpdateDownloadState.Completed -> UpdatesDownloadState.Completed(
        versionName = state.versionName,
        sizeBytes = state.sizeBytes,
        versionCode = state.versionCode.toLong(),
        sha256 = state.sha256,
    )
    is UpdateDownloadState.Failed -> UpdatesDownloadState.Failed(
        versionName = state.versionName,
        failure = mapEngineError(state.error),
    )
    is UpdateDownloadState.Cancelled -> UpdatesDownloadState.Cancelled(
        versionName = state.versionName,
    )
}

internal fun mapInstallState(state: UpdateInstallState): UpdatesInstallState = when (state) {
    UpdateInstallState.Idle -> UpdatesInstallState.Idle
    is UpdateInstallState.AwaitingSystemConfirmation -> UpdatesInstallState.AwaitingSystemConfirmation(
        versionName = state.versionName,
        versionCode = state.versionCode.toLong(),
        userActionPending = state.userActionPending,
    )
    is UpdateInstallState.Confirmed -> UpdatesInstallState.Confirmed(
        versionName = state.versionName,
        versionCode = state.versionCode,
    )
    is UpdateInstallState.Failed -> UpdatesInstallState.Failed(
        versionName = state.versionName,
        failure = mapEngineError(state.error),
    )
}

internal fun mapEngineError(error: UpdateEngineError): UpdatesFailure = when (error) {
    UpdateEngineError.MissingTrustAnchor -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.MissingTrustAnchor,
    )
    is UpdateEngineError.UnsupportedDeviceApi ->
        UpdatesFailure.IncompatibleDevice(error.deviceApi)
    is UpdateEngineError.InstalledIdentityRejected ->
        mapInstallRejection(error.reason).let { mapped ->
            when (mapped) {
                is UpdatesFailure.InstalledIdentity,
                is UpdatesFailure.Verification,
                is UpdatesFailure.IncompatibleDevice,
                -> mapped
                else -> UpdatesFailure.InstalledIdentity
            }
        }
    UpdateEngineError.InstalledArtifactUnavailable -> UpdatesFailure.InstalledIdentity
    is UpdateEngineError.Offline -> UpdatesFailure.Offline(error.timeout)
    is UpdateEngineError.Http -> UpdatesFailure.Server(error.statusCode)
    is UpdateEngineError.InvalidRedirect -> UpdatesFailure.ResponseRejected
    UpdateEngineError.TooManyRedirects -> UpdatesFailure.ResponseRejected
    is UpdateEngineError.ResponseTooLarge -> UpdatesFailure.ResponseRejected
    UpdateEngineError.MalformedReleaseList -> UpdatesFailure.ResponseRejected
    is UpdateEngineError.NoStableTvRelease -> UpdatesFailure.NoStableRelease
    is UpdateEngineError.VerificationRejected -> mapRejectionReason(error.reason)
    is UpdateEngineError.ReleaseTagMismatch -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.VersionMismatch,
    )
    UpdateEngineError.InvalidMetadata -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.InvalidMetadata,
    )
    is UpdateEngineError.InsufficientSpace -> UpdatesFailure.InsufficientSpace(
        requiredBytes = error.requiredBytes,
        availableBytes = error.availableBytes,
    )
    is UpdateEngineError.SizeMismatch -> UpdatesFailure.Integrity
    is UpdateEngineError.Sha256Mismatch -> UpdatesFailure.Integrity
    is UpdateEngineError.ApkRejected -> mapInstallRejection(error.reason)
    UpdateEngineError.ArtifactRejected -> UpdatesFailure.Integrity
    is UpdateEngineError.Storage -> UpdatesFailure.Storage
    is UpdateEngineError.InstallStartRejected -> mapInstallStartRejection(error.reason)
    is UpdateEngineError.InstallVerificationRejected -> mapInstallRejection(error.reason)
    is UpdateEngineError.InstallFailed -> mapInstallFailure(error.failure)
    is UpdateEngineError.InstalledVersionNotConfirmed -> UpdatesFailure.InstallNotConfirmed(
        expectedVersionCode = error.expectedVersionCode,
        observedVersionCode = error.observedVersionCode,
    )
    UpdateEngineError.Cancelled -> UpdatesFailure.Cancelled
    UpdateEngineError.UnexpectedFailure -> UpdatesFailure.Unexpected
}

private fun mapRejectionReason(reason: UpdateRejectionReason): UpdatesFailure = when (reason) {
    UpdateRejectionReason.MISSING_TRUST_ANCHOR -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.MissingTrustAnchor,
    )
    UpdateRejectionReason.EXPIRED -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.Expired,
    )
    UpdateRejectionReason.VERSION_NOT_NEWER -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.NotNewer,
    )
    UpdateRejectionReason.KEY_ID_MISMATCH -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.KeyMismatch,
    )
    UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
    UpdateRejectionReason.INVALID_SIGNATURE,
    -> UpdatesFailure.Verification(UpdatesVerificationProblem.InvalidSignature)
    UpdateRejectionReason.DEVICE_API_TOO_LOW,
    UpdateRejectionReason.INVALID_MIN_API,
    -> UpdatesFailure.IncompatibleDevice(null)
    UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH ->
        UpdatesFailure.Verification(UpdatesVerificationProblem.VersionMismatch)
    UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH ->
        UpdatesFailure.Verification(UpdatesVerificationProblem.ArtifactMismatch)
    UpdateRejectionReason.MALFORMED_METADATA,
    UpdateRejectionReason.INVALID_VERSION_CODE,
    UpdateRejectionReason.INVALID_VERSION_NAME,
    UpdateRejectionReason.INVALID_SIZE,
    UpdateRejectionReason.INVALID_SHA256,
    UpdateRejectionReason.INVALID_KEY_ID,
    UpdateRejectionReason.INVALID_EXPIRY,
    UpdateRejectionReason.INVALID_URL,
    -> UpdatesFailure.Verification(UpdatesVerificationProblem.InvalidMetadata)
    UpdateRejectionReason.UNSUPPORTED_SCHEMA,
    UpdateRejectionReason.UNSUPPORTED_PRODUCT,
    UpdateRejectionReason.UNSUPPORTED_PACKAGE,
    UpdateRejectionReason.UNSUPPORTED_CHANNEL,
    UpdateRejectionReason.UNSUPPORTED_REPOSITORY,
    UpdateRejectionReason.UNSUPPORTED_PROTOCOL,
    UpdateRejectionReason.METADATA_SIZE_INVALID,
    -> UpdatesFailure.Verification(UpdatesVerificationProblem.UnsupportedContract)
}

internal fun mapInstallRejection(reason: InstallRejection): UpdatesFailure = when (reason) {
    InstallRejection.MISSING_TRUST_ANCHOR -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.MissingTrustAnchor,
    )
    InstallRejection.METADATA_SIGNATURE_INVALID -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.InvalidSignature,
    )
    InstallRejection.METADATA_EXPIRED -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.Expired,
    )
    InstallRejection.VERSION_NOT_NEWER -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.NotNewer,
    )
    InstallRejection.INVALID_METADATA -> UpdatesFailure.Verification(
        UpdatesVerificationProblem.InvalidMetadata,
    )
    InstallRejection.UNSUPPORTED_DEVICE_API,
    InstallRejection.DEVICE_API_TOO_LOW,
    -> UpdatesFailure.IncompatibleDevice(null)
    InstallRejection.INSTALLED_IDENTITY_MALFORMED,
    InstallRejection.INSTALLED_PACKAGE_MISMATCH,
    InstallRejection.INSTALLED_MULTIPLE_SIGNERS,
    InstallRejection.INSTALLED_UNSIGNED_OR_MISSING_SIGNER,
    InstallRejection.INSTALLED_UNEXPECTED_SIGNER,
    -> UpdatesFailure.InstalledIdentity
    InstallRejection.APK_NOT_PRIVATE,
    InstallRejection.APK_NOT_REGULAR_FILE,
    InstallRejection.APK_READ_FAILED,
    InstallRejection.APK_SIZE_OUT_OF_RANGE,
    InstallRejection.APK_SIZE_MISMATCH,
    InstallRejection.APK_SHA256_MISMATCH,
    InstallRejection.MALFORMED_APK,
    InstallRejection.UNSIGNED_APK,
    InstallRejection.MULTIPLE_SIGNERS,
    InstallRejection.UNEXPECTED_SIGNER,
    InstallRejection.APK_PACKAGE_MISMATCH,
    InstallRejection.APK_VERSION_CODE_MISMATCH,
    InstallRejection.APK_VERSION_NAME_MISMATCH,
    InstallRejection.APK_MIN_SDK_MISMATCH,
    -> UpdatesFailure.InstallRejected(UpdatesInstallProblem.InvalidApk)
}

private fun mapInstallStartRejection(reason: InstallStartRejection): UpdatesFailure =
    UpdatesFailure.InstallRejected(
        when (reason) {
            InstallStartRejection.NOT_MAIN_THREAD -> UpdatesInstallProblem.NotMainThread
            InstallStartRejection.NOT_PRODUCTION_APP -> UpdatesInstallProblem.NotProductionApp
            InstallStartRejection.NOT_FOREGROUND -> UpdatesInstallProblem.NotForeground
            InstallStartRejection.INSTALL_PERMISSION_REQUIRED ->
                UpdatesInstallProblem.PermissionRequired
            InstallStartRejection.UNSUPPORTED_DEVICE_API ->
                UpdatesInstallProblem.DeviceUnsupported
            InstallStartRejection.INSTALL_IN_PROGRESS ->
                UpdatesInstallProblem.AlreadyInProgress
            InstallStartRejection.EXECUTOR_UNAVAILABLE ->
                UpdatesInstallProblem.SessionFailed
        }
    )

private fun mapInstallFailure(failure: InstallFailure): UpdatesFailure =
    UpdatesFailure.InstallRejected(
        when (failure) {
            InstallFailure.CANCELLED -> UpdatesInstallProblem.Cancelled
            InstallFailure.PERMISSION_OR_BLOCKED -> UpdatesInstallProblem.PermissionRequired
            InstallFailure.INVALID_APK -> UpdatesInstallProblem.InvalidApk
            InstallFailure.CONFLICT -> UpdatesInstallProblem.Conflict
            InstallFailure.STORAGE -> UpdatesInstallProblem.Storage
            InstallFailure.INCOMPATIBLE -> UpdatesInstallProblem.Incompatible
            InstallFailure.TIMEOUT -> UpdatesInstallProblem.Timeout
            InstallFailure.STATUS_FAILURE -> UpdatesInstallProblem.SystemRejected
            InstallFailure.MISSING_USER_ACTION_INTENT -> UpdatesInstallProblem.MissingUserAction
            InstallFailure.SESSION_FAILURE -> UpdatesInstallProblem.SessionFailed
            InstallFailure.OBSERVED_IDENTITY_MALFORMED,
            InstallFailure.OBSERVED_PACKAGE_MISMATCH,
            InstallFailure.OBSERVED_SIGNER_MISMATCH,
            InstallFailure.OBSERVED_VERSION_MISMATCH,
            InstallFailure.OBSERVED_VERSION_NOT_NEWER,
            InstallFailure.OBSERVED_VERSION_NAME_MISMATCH,
            -> UpdatesInstallProblem.InvalidApk
        }
    )

internal fun mapCommandResult(result: UpdateCommandResult): UpdatesCommandOutcome = when (result) {
    is UpdateCommandResult.Accepted -> UpdatesCommandOutcome.Accepted
    is UpdateCommandResult.Deduplicated -> UpdatesCommandOutcome.Deduplicated
    is UpdateCommandResult.Rejected -> UpdatesCommandOutcome.Rejected(
        mapCommandRejection(result.rejection),
    )
}

internal fun mapCommandRejection(rejection: UpdateCommandRejection): UpdatesRejection = when (rejection) {
    UpdateCommandRejection.NotInitialized -> UpdatesRejection.NOT_INITIALIZED
    is UpdateCommandRejection.NotAuthorizedForOrigin -> UpdatesRejection.NOT_AUTHORIZED
    UpdateCommandRejection.AutomaticOperationDisabled -> UpdatesRejection.AUTOMATIC_DISABLED
    UpdateCommandRejection.TrustAnchorUnavailable -> UpdatesRejection.TRUST_UNAVAILABLE
    is UpdateCommandRejection.UnsupportedDeviceApi -> UpdatesRejection.UNSUPPORTED_DEVICE
    UpdateCommandRejection.NoVerifiedUpdate -> UpdatesRejection.NO_VERIFIED_UPDATE
    UpdateCommandRejection.MetadataExpired -> UpdatesRejection.METADATA_EXPIRED
    UpdateCommandRejection.AlreadyDownloaded -> UpdatesRejection.ALREADY_DOWNLOADED
    is UpdateCommandRejection.OperationInProgress -> UpdatesRejection.OPERATION_IN_PROGRESS
    UpdateCommandRejection.InstallInProgress -> UpdatesRejection.INSTALL_IN_PROGRESS
    UpdateCommandRejection.NothingToCancel -> UpdatesRejection.NOTHING_TO_CANCEL
    UpdateCommandRejection.CannotCancelInstall -> UpdatesRejection.CANNOT_CANCEL_INSTALL
    UpdateCommandRejection.NoDownloadedUpdate -> UpdatesRejection.NO_DOWNLOADED_UPDATE
    UpdateCommandRejection.DeleteFailed -> UpdatesRejection.DELETE_FAILED
    UpdateCommandRejection.AlreadyDeferred -> UpdatesRejection.ALREADY_DEFERRED
    UpdateCommandRejection.NoFailedOperation -> UpdatesRejection.NO_FAILED_OPERATION
    UpdateCommandRejection.LocalApprovalRequired -> UpdatesRejection.LOCAL_APPROVAL_REQUIRED
    UpdateCommandRejection.NotForegroundLocalApproval ->
        UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL
    is UpdateCommandRejection.InstallValidationRejected ->
        UpdatesRejection.INSTALL_VALIDATION_REJECTED
    is UpdateCommandRejection.InstallStartRejected -> UpdatesRejection.INSTALL_START_REJECTED
    UpdateCommandRejection.InstallStartFailed -> UpdatesRejection.INSTALL_START_FAILED
    UpdateCommandRejection.PersistenceFailed -> UpdatesRejection.PERSISTENCE_FAILED
    UpdateCommandRejection.OperationNotStarted -> UpdatesRejection.OPERATION_NOT_STARTED
}
