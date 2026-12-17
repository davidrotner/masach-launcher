package io.github.davidrotner.masach.ui.updates

import kotlinx.coroutines.flow.Flow

/**
 * Self-contained presentation contract for About -> Updates (SPEC R2a / QA14).
 *
 * This package deliberately depends on the update engine through the narrow
 * [UpdatesEnginePort] below. The production bridge lives in
 * `UpdatesEngineAdapter.kt`; Compose only observes [UpdatesSnapshot] and sends
 * typed [UpdatesPortCommand] values on explicit local key presses. It never
 * opens a network connection, starts an installer, creates a local approval
 * proof, or accepts a phone/server approval.
 */

internal enum class UpdatesKey {
    Up,
    Down,
    Left,
    Right,
    Ok,
    Back,
}

/** Wire values match contracts/v1 UpdateMode; the engine adapter maps them. */
internal enum class UpdatesMode(val wireValue: String) {
    MANUAL("manual"),
    CHECK_NOTIFY("check_notify"),
    AUTO_DOWNLOAD("check_auto_download"),
    ;

    companion object {
        fun fromWireValue(value: String?): UpdatesMode? =
            entries.firstOrNull { it.wireValue == value }
    }
}

internal data class UpdatesPermissions(
    val internetGranted: Boolean = true,
    val networkStateGranted: Boolean = true,
    val installPackagesGranted: Boolean = true,
    val notificationsGranted: Boolean = true,
    val deviceApi: Int = 34,
) {
    val deviceSupported: Boolean
        get() = deviceApi in MIN_DEVICE_API..MAX_DEVICE_API

    companion object {
        const val MIN_DEVICE_API = 28
        const val MAX_DEVICE_API = 34
    }
}

internal data class UpdatesAvailableUpdate(
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long,
    val minApi: Int,
    val expiresAt: String,
    /** Unsigned release body for display only; rendered strictly as plain text. */
    val releaseNotes: String?,
    /** Exact verified APK SHA-256; empty only for legacy synthetic presentation states. */
    val sha256: String = "",
)

internal enum class UpdatesCheckStatus {
    NEVER_CHECKED,
    NEEDS_CHECK,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    FAILED,
}

internal enum class UpdatesOperationKind {
    CHECK,
    DOWNLOAD,
    INSTALL,
    DELETE,
    DEFER,
    CANCEL,
    RETRY,
    SET_MODE,
}

internal data class UpdatesActiveOperation(
    val kind: UpdatesOperationKind,
)

internal sealed interface UpdatesDownloadState {
    data object None : UpdatesDownloadState

    data class InProgress(
        val versionName: String,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdatesDownloadState

    data class Completed(
        val versionName: String,
        val sizeBytes: Long,
        val versionCode: Long? = null,
        val sha256: String? = null,
    ) : UpdatesDownloadState

    data class Failed(
        val versionName: String?,
        val failure: UpdatesFailure,
    ) : UpdatesDownloadState

    data class Cancelled(val versionName: String?) : UpdatesDownloadState
}

internal sealed interface UpdatesInstallState {
    data object Idle : UpdatesInstallState

    data class AwaitingSystemConfirmation(
        val versionName: String,
        val versionCode: Long,
        val userActionPending: Boolean,
    ) : UpdatesInstallState

    data class Failed(
        val versionName: String?,
        val failure: UpdatesFailure,
    ) : UpdatesInstallState

    data class Confirmed(
        val versionName: String,
        val versionCode: Long,
    ) : UpdatesInstallState
}

internal enum class UpdatesVerificationProblem {
    MissingTrustAnchor,
    Expired,
    NotNewer,
    KeyMismatch,
    InvalidSignature,
    InvalidMetadata,
    VersionMismatch,
    ArtifactMismatch,
    UnsupportedContract,
    Other,
}

internal enum class UpdatesInstallProblem {
    PermissionRequired,
    NotForeground,
    NotMainThread,
    NotProductionApp,
    DeviceUnsupported,
    AlreadyInProgress,
    Cancelled,
    InvalidApk,
    Conflict,
    Storage,
    Incompatible,
    Timeout,
    SessionFailed,
    MissingUserAction,
    SystemRejected,
    Unknown,
}

internal sealed interface UpdatesFailure {
    data class Offline(val timeout: Boolean) : UpdatesFailure
    data class Server(val statusCode: Int) : UpdatesFailure
    data object ResponseRejected : UpdatesFailure
    data object NoStableRelease : UpdatesFailure
    data class Verification(val problem: UpdatesVerificationProblem) : UpdatesFailure
    data class IncompatibleDevice(val deviceApi: Int?) : UpdatesFailure
    data object InstalledIdentity : UpdatesFailure
    data class InsufficientSpace(
        val requiredBytes: Long,
        val availableBytes: Long,
    ) : UpdatesFailure

    data object Integrity : UpdatesFailure
    data object Storage : UpdatesFailure
    data class InstallRejected(val problem: UpdatesInstallProblem) : UpdatesFailure
    data class InstallNotConfirmed(
        val expectedVersionCode: Long,
        val observedVersionCode: Long?,
    ) : UpdatesFailure

    data object Cancelled : UpdatesFailure
    data object Unexpected : UpdatesFailure
}

internal enum class UpdatesRejection {
    NOT_INITIALIZED,
    NOT_AUTHORIZED,
    AUTOMATIC_DISABLED,
    TRUST_UNAVAILABLE,
    UNSUPPORTED_DEVICE,
    NO_VERIFIED_UPDATE,
    METADATA_EXPIRED,
    ALREADY_DOWNLOADED,
    OPERATION_IN_PROGRESS,
    INSTALL_IN_PROGRESS,
    NOTHING_TO_CANCEL,
    CANNOT_CANCEL_INSTALL,
    NO_DOWNLOADED_UPDATE,
    DELETE_FAILED,
    ALREADY_DEFERRED,
    NO_FAILED_OPERATION,
    LOCAL_APPROVAL_REQUIRED,
    NOT_FOREGROUND_LOCAL_APPROVAL,
    INSTALL_VALIDATION_REJECTED,
    INSTALL_START_REJECTED,
    INSTALL_START_FAILED,
    PERSISTENCE_FAILED,
    OPERATION_NOT_STARTED,
    SCHEDULING_FAILED,
    UNKNOWN,
    RUNTIME_UNAVAILABLE,
}

/** Exact identity of the verified APK a local confirmation may approve. */
internal data class UpdatesInstallTarget(
    val versionName: String,
    val versionCode: Long,
    val sizeBytes: Long,
    val minApi: Int,
    val expiresAt: String,
    val sha256: String,
)

internal sealed interface UpdatesCommandOutcome {
    data object Accepted : UpdatesCommandOutcome
    data object Deduplicated : UpdatesCommandOutcome
    data class Rejected(val rejection: UpdatesRejection) : UpdatesCommandOutcome
}

/** Per-device state snapshot shaped for presentation; no engine-only fields leak into UI copy. */
internal data class UpdatesSnapshot(
    val initialized: Boolean = false,
    val installedVersionName: String? = null,
    val installedVersionCode: Long? = null,
    val installedIdentitySupported: Boolean = true,
    val trustAnchorConfigured: Boolean = true,
    val checkStatus: UpdatesCheckStatus = UpdatesCheckStatus.NEVER_CHECKED,
    val lastSuccessfulCheckAtEpochSeconds: Long? = null,
    val availableUpdate: UpdatesAvailableUpdate? = null,
    val downloadState: UpdatesDownloadState = UpdatesDownloadState.None,
    val installState: UpdatesInstallState = UpdatesInstallState.Idle,
    val lastFailure: UpdatesFailure? = null,
    val lastFailedOperation: UpdatesOperationKind? = null,
    val deferredVersionName: String? = null,
    val activeOperation: UpdatesActiveOperation? = null,
    val mode: UpdatesMode = UpdatesMode.MANUAL,
    val permissions: UpdatesPermissions = UpdatesPermissions(),
    /** False when the process has not installed an update engine provider yet. */
    val runtimeAvailable: Boolean = true,
)

internal sealed interface UpdatesPortCommand {
    data object CheckNow : UpdatesPortCommand
    data object DownloadUpdate : UpdatesPortCommand
    data object CancelActiveOperation : UpdatesPortCommand
    data object DeleteDownload : UpdatesPortCommand
    data object DeferUpdate : UpdatesPortCommand
    data object RetryLastOperation : UpdatesPortCommand
    data class SetMode(val mode: UpdatesMode) : UpdatesPortCommand
    data object ApproveLocalInstall : UpdatesPortCommand
}

/**
 * Narrow typed gateway between the presentation layer and the update engine.
 *
 * [ApproveLocalInstall] is the only install entry point and must be produced
 * by an explicit local confirmation on the focused TV Activity. There is no
 * origin parameter and no remote approval command in this contract.
 */
internal interface UpdatesEnginePort {
    val snapshots: Flow<UpdatesSnapshot>
    fun currentSnapshot(): UpdatesSnapshot

    /** Re-reads permission state after returning to the foreground or granting a permission. */
    fun refresh() = Unit

    fun dispatch(command: UpdatesPortCommand): UpdatesCommandOutcome
}

/**
 * Explicit local confirmation capability. The screen arms it only from a
 * fresh physical D-pad confirm press on the focused foreground TV Activity and
 * binds it to the exact current verified APK target. Implementations clear the
 * arm immediately, invalidate it on leaving the foreground/screen, and never
 * expose an approval through a phone/server path.
 */
internal interface UpdatesLocalInstallConfirmation {
    fun armLocalInstallConfirmation(target: UpdatesInstallTarget): Boolean
    fun invalidateLocalInstallConfirmation()
}

internal sealed interface UpdatesHostEffect {
    data object Close : UpdatesHostEffect
    data object OpenInstallPermissionSettings : UpdatesHostEffect
    data object RequestNotificationPermission : UpdatesHostEffect
}
