package io.github.davidrotner.masach.remote.updates

import android.content.Context
import io.github.davidrotner.masach.remote.commands.UpdateCommandPort
import io.github.davidrotner.masach.remote.commands.UpdatePortResult
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.remote.commands.UpdateMode as WireUpdateMode
import io.github.davidrotner.masach.update.engine.AndroidUpdateEngine
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateCommandRejection
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateCoordinator
import io.github.davidrotner.masach.update.engine.UpdateMode as EngineUpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import kotlinx.coroutines.flow.StateFlow

/**
 * Tiny owner-phone-only view of the shared update coordinator.
 *
 * Deliberately exposes ONLY:
 * - [checkNow] -> coordinator `checkNow(OWNER_PHONE)`;
 * - [downloadUpdate] -> coordinator `downloadUpdate(OWNER_PHONE)`;
 * - [applyModeAndSchedule] -> persists `setMode(mode, OWNER_PHONE)` and
 *   synchronises the separate scheduler store/JobScheduler in one call.
 *
 * There is no install, permission, local approval, delete, defer, retry or
 * arbitrary cancel method. All three operations use the single shared
 * application-scoped coordinator, so a phone request cannot start a duplicate
 * TV/scheduler download.
 */
interface RemoteUpdateEngine {
    val state: StateFlow<UpdateState>

    fun checkNow(): UpdateCommandResult

    fun downloadUpdate(): UpdateCommandResult

    fun applyModeAndSchedule(mode: EngineUpdateMode): UpdateCommandResult
}

/**
 * Production Android adapter. Construct it with the same application-scoped
 * coordinator created by `UpdateRuntimeBootstrap` / `AndroidUpdateEngine`.
 *
 * `applyModeAndSchedule` delegates to the existing
 * [AndroidUpdateEngine.applyModeAndSchedule] helper with [OWNER_PHONE] so the
 * engine preference and scheduling store/JobScheduler stay in sync (manual
 * cancels the periodic job; automatic modes schedule one daily connected job).
 */
class AndroidOwnerPhoneUpdateEngine(
    context: Context,
    private val coordinator: UpdateCoordinator,
) : RemoteUpdateEngine {
    private val appContext: Context = context.applicationContext

    override val state: StateFlow<UpdateState> = coordinator.state

    override fun checkNow(): UpdateCommandResult =
        coordinator.checkNow(UpdateCommandOrigin.OWNER_PHONE)

    override fun downloadUpdate(): UpdateCommandResult =
        coordinator.downloadUpdate(UpdateCommandOrigin.OWNER_PHONE)

    override fun applyModeAndSchedule(mode: EngineUpdateMode): UpdateCommandResult =
        AndroidUpdateEngine.applyModeAndSchedule(
            appContext,
            mode,
            UpdateCommandOrigin.OWNER_PHONE,
        )
}

/**
 * Shared [UpdateCommandPort] implementation for the existing TV command gate.
 *
 * The gate owns sequence/dedupe/expiry/modal/role checks; this port only maps
 * the three closed update operations onto [RemoteUpdateEngine], always using
 * the owner-phone origin inside the engine adapter. Installation is not a
 * method here or on the port interface.
 */
class OwnerPhoneUpdateCommandPort(
    private val engine: RemoteUpdateEngine,
) : UpdateCommandPort {
    override fun check(): UpdatePortResult = mapEngineResult(engine.checkNow())

    override fun setMode(mode: WireUpdateMode): UpdatePortResult =
        mapEngineResult(engine.applyModeAndSchedule(mode.toEngineMode()))

    override fun requestDownload(): UpdatePortResult = mapEngineResult(engine.downloadUpdate())
}

internal fun WireUpdateMode.toEngineMode(): EngineUpdateMode = when (this) {
    WireUpdateMode.MANUAL -> EngineUpdateMode.MANUAL
    WireUpdateMode.CHECK_NOTIFY -> EngineUpdateMode.CHECK_AND_NOTIFY
    WireUpdateMode.CHECK_AUTO_DOWNLOAD -> EngineUpdateMode.AUTO_DOWNLOAD
}

internal fun EngineUpdateMode.toWireMode(): WireUpdateMode = when (this) {
    EngineUpdateMode.MANUAL -> WireUpdateMode.MANUAL
    EngineUpdateMode.CHECK_AND_NOTIFY -> WireUpdateMode.CHECK_NOTIFY
    EngineUpdateMode.AUTO_DOWNLOAD -> WireUpdateMode.CHECK_AUTO_DOWNLOAD
}

internal fun mapEngineResult(result: UpdateCommandResult): UpdatePortResult = when (result) {
    is UpdateCommandResult.Accepted -> UpdatePortResult.Accepted
    is UpdateCommandResult.Deduplicated -> UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY)
    is UpdateCommandResult.Rejected -> UpdatePortResult.Rejected(
        mapEngineRejection(result.rejection),
    )
}

internal fun mapEngineRejection(rejection: UpdateCommandRejection): UpdateRejectionCode = when (rejection) {
    UpdateCommandRejection.NotInitialized -> UpdateRejectionCode.UPDATE_UNAVAILABLE
    is UpdateCommandRejection.NotAuthorizedForOrigin -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.AutomaticOperationDisabled -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.TrustAnchorUnavailable -> UpdateRejectionCode.NOT_SUPPORTED
    is UpdateCommandRejection.UnsupportedDeviceApi -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.NoVerifiedUpdate -> UpdateRejectionCode.DOWNLOAD_NOT_NEEDED
    UpdateCommandRejection.MetadataExpired -> UpdateRejectionCode.UPDATE_UNAVAILABLE
    UpdateCommandRejection.AlreadyDownloaded -> UpdateRejectionCode.DOWNLOAD_NOT_NEEDED
    is UpdateCommandRejection.OperationInProgress -> UpdateRejectionCode.UPDATE_BUSY
    UpdateCommandRejection.InstallInProgress -> UpdateRejectionCode.UPDATE_BUSY
    UpdateCommandRejection.NothingToCancel -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.CannotCancelInstall -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.NoDownloadedUpdate -> UpdateRejectionCode.DOWNLOAD_NOT_NEEDED
    UpdateCommandRejection.DeleteFailed -> UpdateRejectionCode.UPDATE_UNAVAILABLE
    UpdateCommandRejection.AlreadyDeferred -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.NoFailedOperation -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.LocalApprovalRequired -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.NotForegroundLocalApproval -> UpdateRejectionCode.NOT_SUPPORTED
    is UpdateCommandRejection.InstallValidationRejected -> UpdateRejectionCode.NOT_SUPPORTED
    is UpdateCommandRejection.InstallStartRejected -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.InstallStartFailed -> UpdateRejectionCode.NOT_SUPPORTED
    UpdateCommandRejection.PersistenceFailed -> UpdateRejectionCode.UPDATE_UNAVAILABLE
    UpdateCommandRejection.OperationNotStarted -> UpdateRejectionCode.UPDATE_UNAVAILABLE
}
