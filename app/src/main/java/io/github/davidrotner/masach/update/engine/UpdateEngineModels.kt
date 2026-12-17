package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.RedirectRejection
import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.download.StorageOperation
import io.github.davidrotner.masach.update.install.InstallFailure
import io.github.davidrotner.masach.update.install.InstallRejection
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.install.InstalledAppIdentity
import io.github.davidrotner.masach.update.download.InstalledUpdateIdentity
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import java.io.File

/** Per-device update mode. Default is [MANUAL]; all three values are persisted. */
enum class UpdateMode {
    MANUAL,
    CHECK_AND_NOTIFY,
    AUTO_DOWNLOAD,
}

/**
 * Who initiated a command. The engine only uses this to enforce the command
 * policy; authentication and per-room authorization for [OWNER_PHONE] belong
 * to the 2.0 hub/contracts layer.
 *
 * - [TV_LOCAL]: may call every non-install command; installation additionally
 *   requires a fresh foreground [LocalInstallApproval].
 * - [AUTOMATIC_SCHEDULER]: may check only when mode != MANUAL and download only
 *   when mode == AUTO_DOWNLOAD.
 * - [OWNER_PHONE]: restricted to check, download request and mode change.
 *   Installation is never exposed for this origin.
 */
enum class UpdateCommandOrigin {
    TV_LOCAL,
    AUTOMATIC_SCHEDULER,
    OWNER_PHONE,
}

enum class UpdateOperationKind {
    CHECK,
    DOWNLOAD,
    INSTALL,
    DELETE,
    DEFER,
    CANCEL,
    RETRY,
    SET_MODE,
}

enum class UpdateCheckStatus {
    NEVER_CHECKED,
    NEEDS_CHECK,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    FAILED,
}

/** Display-safe, immutable view of a currently verified available update. */
data class AvailableUpdate(
    val versionCode: Int,
    val versionName: String,
    val sizeBytes: Long,
    val minApi: Int,
    val sha256: String,
    val expiresAt: String,
    /** Unsigned GitHub release body for display only; never used for decisions. */
    val releaseNotes: String?,
)

sealed interface UpdateDownloadState {
    data object None : UpdateDownloadState

    data class InProgress(
        val versionName: String,
        val versionCode: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateDownloadState

    data class Completed(
        val versionName: String,
        val versionCode: Int,
        val sizeBytes: Long,
        val sha256: String,
    ) : UpdateDownloadState

    data class Failed(
        val versionName: String?,
        val error: UpdateEngineError,
    ) : UpdateDownloadState

    data class Cancelled(val versionName: String?) : UpdateDownloadState
}

sealed interface UpdateInstallState {
    data object Idle : UpdateInstallState

    data class AwaitingSystemConfirmation(
        val requestId: String,
        val versionName: String,
        val versionCode: Int,
        val userActionPending: Boolean,
    ) : UpdateInstallState

    data class Confirmed(
        val versionName: String,
        val versionCode: Long,
    ) : UpdateInstallState

    data class Failed(
        val versionName: String?,
        val error: UpdateEngineError,
    ) : UpdateInstallState
}

data class ActiveUpdateOperation(
    val operationId: String,
    val kind: UpdateOperationKind,
    val origin: UpdateCommandOrigin,
)

/**
 * Typed, user-presentable engine failures. UI copy mapping belongs to the UI
 * layer; this model distinguishes offline/timeout, server, verification,
 * storage/space, cancellation and install failures without exposing raw URLs
 * or response bodies.
 */
sealed interface UpdateEngineError {
    data object MissingTrustAnchor : UpdateEngineError
    data class UnsupportedDeviceApi(val deviceApi: Int) : UpdateEngineError
    data class InstalledIdentityRejected(val reason: InstallRejection) : UpdateEngineError
    data object InstalledArtifactUnavailable : UpdateEngineError
    data class Offline(val timeout: Boolean) : UpdateEngineError
    data class Http(val statusCode: Int) : UpdateEngineError
    data class InvalidRedirect(val reason: RedirectRejection) : UpdateEngineError
    data object TooManyRedirects : UpdateEngineError
    data class ResponseTooLarge(val limitBytes: Long) : UpdateEngineError
    data object MalformedReleaseList : UpdateEngineError
    data class NoStableTvRelease(val releaseCount: Int) : UpdateEngineError
    data class VerificationRejected(val reason: UpdateRejectionReason) : UpdateEngineError
    data class ReleaseTagMismatch(
        val expectedVersionName: String,
        val actualVersionName: String,
    ) : UpdateEngineError
    data object InvalidMetadata : UpdateEngineError
    data class InsufficientSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : UpdateEngineError
    data class SizeMismatch(
        val expectedBytes: Long,
        val actualBytes: Long,
    ) : UpdateEngineError
    data class Sha256Mismatch(
        val expectedSha256: String,
        val actualSha256: String,
    ) : UpdateEngineError
    data class ApkRejected(val reason: InstallRejection) : UpdateEngineError
    data object ArtifactRejected : UpdateEngineError
    data class Storage(val operation: StorageOperation) : UpdateEngineError
    data class InstallStartRejected(val reason: InstallStartRejection) : UpdateEngineError
    data class InstallVerificationRejected(val reason: InstallRejection) : UpdateEngineError
    data class InstallFailed(val failure: InstallFailure) : UpdateEngineError
    data class InstalledVersionNotConfirmed(
        val expectedVersionCode: Long,
        val observedVersionCode: Long?,
    ) : UpdateEngineError
    data object Cancelled : UpdateEngineError
    data object UnexpectedFailure : UpdateEngineError
}

/**
 * Complete immutable state exposed through [UpdateCoordinator.state].
 *
 * [trustAnchorConfigured] is false until a real trust anchor is injected; all
 * verification-dependent commands then fail closed. [availableUpdate] is only
 * populated from metadata verified in this process or re-verified from the
 * persisted original signed metadata/signature bytes at startup.
 */
data class UpdateState(
    val initialized: Boolean = false,
    val installedVersionCode: Long? = null,
    val installedVersionName: String? = null,
    val installedIdentitySupported: Boolean = false,
    val mode: UpdateMode = UpdateMode.MANUAL,
    val trustAnchorConfigured: Boolean = false,
    val checkStatus: UpdateCheckStatus = UpdateCheckStatus.NEVER_CHECKED,
    val lastSuccessfulCheckAtEpochSeconds: Long? = null,
    val availableUpdate: AvailableUpdate? = null,
    val downloadState: UpdateDownloadState = UpdateDownloadState.None,
    val installState: UpdateInstallState = UpdateInstallState.Idle,
    val lastError: UpdateEngineError? = null,
    val lastFailedOperation: UpdateOperationKind? = null,
    val deferredVersionName: String? = null,
    val activeOperation: ActiveUpdateOperation? = null,
)

/** Synchronous command acceptance result. Work itself completes on the engine executor. */
sealed interface UpdateCommandResult {
    data class Accepted(val operationId: String) : UpdateCommandResult
    data class Deduplicated(
        val operationId: String,
        val kind: UpdateOperationKind,
    ) : UpdateCommandResult
    data class Rejected(val rejection: UpdateCommandRejection) : UpdateCommandResult
}

sealed interface UpdateCommandRejection {
    data object NotInitialized : UpdateCommandRejection
    data class NotAuthorizedForOrigin(
        val kind: UpdateOperationKind,
        val origin: UpdateCommandOrigin,
    ) : UpdateCommandRejection

    data object AutomaticOperationDisabled : UpdateCommandRejection
    data object TrustAnchorUnavailable : UpdateCommandRejection
    data class UnsupportedDeviceApi(val deviceApi: Int) : UpdateCommandRejection
    data object NoVerifiedUpdate : UpdateCommandRejection
    data object MetadataExpired : UpdateCommandRejection
    data object AlreadyDownloaded : UpdateCommandRejection
    data class OperationInProgress(
        val kind: UpdateOperationKind,
        val operationId: String,
    ) : UpdateCommandRejection

    data object InstallInProgress : UpdateCommandRejection
    data object NothingToCancel : UpdateCommandRejection
    data object CannotCancelInstall : UpdateCommandRejection
    data object NoDownloadedUpdate : UpdateCommandRejection
    data object DeleteFailed : UpdateCommandRejection
    data object AlreadyDeferred : UpdateCommandRejection
    data object NoFailedOperation : UpdateCommandRejection
    data object LocalApprovalRequired : UpdateCommandRejection
    data object NotForegroundLocalApproval : UpdateCommandRejection
    data class InstallValidationRejected(val reason: InstallRejection) : UpdateCommandRejection
    data class InstallStartRejected(val reason: InstallStartRejection) : UpdateCommandRejection
    data object InstallStartFailed : UpdateCommandRejection
    data object PersistenceFailed : UpdateCommandRejection
    data object OperationNotStarted : UpdateCommandRejection
}

/**
 * Explicit immutable events for TV notifications and restricted owner-phone
 * state reporting. Events never contain local file paths, raw signed bytes or
 * response bodies.
 */
sealed interface UpdateEvent {
    data class CheckStarted(
        val operationId: String,
        val origin: UpdateCommandOrigin,
    ) : UpdateEvent

    data class CheckFinished(
        val operationId: String,
        val origin: UpdateCommandOrigin,
        val status: UpdateCheckStatus,
        val cancelled: Boolean = false,
        val versionName: String? = null,
        val versionCode: Int? = null,
        val error: UpdateEngineError? = null,
    ) : UpdateEvent

    data class DownloadStarted(
        val operationId: String,
        val origin: UpdateCommandOrigin,
        val versionName: String,
        val versionCode: Int,
        val sizeBytes: Long,
    ) : UpdateEvent

    data class DownloadProgress(
        val operationId: String,
        val origin: UpdateCommandOrigin,
        val versionName: String,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateEvent

    data class DownloadFinished(
        val operationId: String,
        val origin: UpdateCommandOrigin,
        val versionName: String?,
        val completed: Boolean,
        val cancelled: Boolean = false,
        val error: UpdateEngineError? = null,
    ) : UpdateEvent

    data class DownloadDeleted(
        val origin: UpdateCommandOrigin,
        val versionName: String?,
    ) : UpdateEvent

    data class UpdateDeferred(
        val origin: UpdateCommandOrigin,
        val versionName: String,
        val versionCode: Int,
    ) : UpdateEvent

    data class ModeChanged(
        val origin: UpdateCommandOrigin,
        val previousMode: UpdateMode,
        val mode: UpdateMode,
    ) : UpdateEvent

    data class InstallApprovalRejected(
        val rejection: UpdateCommandRejection,
    ) : UpdateEvent

    data class InstallStartRejected(
        val versionName: String,
        val reason: InstallStartRejection,
    ) : UpdateEvent

    data class InstallStarted(
        val operationId: String,
        val requestId: String,
        val versionName: String,
        val versionCode: Int,
    ) : UpdateEvent

    data class InstallSystemConfirmationPending(
        val requestId: String,
    ) : UpdateEvent

    data class InstallConfirmed(
        val requestId: String,
        val versionCode: Long,
        val versionName: String,
        val previousVersionCode: Long,
    ) : UpdateEvent

    data class InstallVerificationRejected(
        val requestId: String,
        val reason: InstallRejection,
    ) : UpdateEvent

    data class InstallFailed(
        val requestId: String,
        val failure: InstallFailure,
    ) : UpdateEvent

    data class InstallNotConfirmed(
        val requestId: String,
        val expectedVersionCode: Long,
        val observedVersionCode: Long?,
    ) : UpdateEvent
}

/**
 * Marker that a fresh, explicit local TV approval is active now. It is not a
 * serializable credential and must never be created or forwarded by a remote
 * phone/hub path. Android production code creates it from a focused Activity
 * after the user presses the local approve action.
 */
fun interface LocalForegroundApprovalProof {
    fun isApprovedLocally(): Boolean
}

class LocalInstallApproval(
    private val proof: LocalForegroundApprovalProof,
    /** Opaque platform token (the focused Activity in Android wiring); never persisted. */
    val platformToken: Any? = null,
    /** True only when the confirmation came from the explicit local approve action. */
    val explicitUserConfirmation: Boolean = true,
) {
    fun isApprovedNow(): Boolean = try {
        explicitUserConfirmation && proof.isApprovedLocally()
    } catch (_: RuntimeException) {
        false
    }
}

/**
 * Live installed app snapshot injected into the engine.
 *
 * [updateIdentity] is required for check/download verification and must be
 * built from the actual installed production APK SHA-256 (never a placeholder).
 * It is null when the app identity itself is unsupported or the APK hash could
 * not be read; update operations then fail closed.
 */
data class ObservedInstalledApp(
    val identity: InstalledAppIdentity,
    val updateIdentity: InstalledUpdateIdentity? = null,
)

/**
 * Platform install bridge. The production Android implementation delegates to
 * [io.github.davidrotner.masach.update.install.UserConfirmedUpdateInstaller.startApprovedInstall]
 * with the foreground Activity from [LocalInstallApproval.platformToken], the
 * canonical private APK file and the exact original signed metadata bytes.
 */
fun interface UpdateInstallGateway {
    fun startApprovedInstall(
        approval: LocalInstallApproval,
        validatedApkFile: File,
        signedMetadata: SignedUpdateMetadata,
    ): io.github.davidrotner.masach.update.install.InstallStartOutcome
}

/** Persisted install request; used only to confirm the installed version after restart. */
data class PendingInstallRecord(
    val requestId: String,
    val expectedVersionCode: Int,
    val expectedVersionName: String,
    val previousVersionCode: Long,
) {
    init {
        require(requestId.isNotBlank()) { "requestId must not be blank" }
        require(expectedVersionCode > 0) { "expectedVersionCode must be positive" }
        require(expectedVersionName.isNotBlank()) { "expectedVersionName must not be blank" }
        require(previousVersionCode > 0L) { "previousVersionCode must be positive" }
    }
}

/**
 * Serialized engine state. It intentionally stores the original signed
 * metadata/signature bytes (not a serialized [VerifiedUpdateMetadata]) so
 * startup can re-run [io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier].
 * If those bytes are missing or rejected, the engine requires a fresh signed
 * check before presenting an available update or allowing download/install.
 */
data class UpdatePersistedState(
    val mode: UpdateMode = UpdateMode.MANUAL,
    val lastSuccessfulCheckAtEpochSeconds: Long? = null,
    val metadataBytes: ByteArray? = null,
    val signatureBytes: ByteArray? = null,
    val releaseNotes: String? = null,
    val deferredVersionName: String? = null,
    val pendingInstall: PendingInstallRecord? = null,
)

interface UpdateStateStore {
    fun read(): UpdatePersistedState
    /** Must persist atomically and return false on failure. */
    fun write(state: UpdatePersistedState): Boolean
}
