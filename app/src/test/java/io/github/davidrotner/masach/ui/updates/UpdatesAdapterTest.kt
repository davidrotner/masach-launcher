package io.github.davidrotner.masach.ui.updates

import io.github.davidrotner.masach.update.engine.AvailableUpdate
import io.github.davidrotner.masach.update.engine.ActiveUpdateOperation
import io.github.davidrotner.masach.update.engine.LocalForegroundApprovalProof
import io.github.davidrotner.masach.update.engine.LocalInstallApproval
import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateCommandRejection
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateDownloadState
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateInstallState
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateOperationKind
import io.github.davidrotner.masach.update.engine.UpdateState
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundMode
import io.github.davidrotner.masach.update.scheduling.UpdateScheduleStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

class UpdatesAdapterTest {
    private class FakeBackend(initial: UpdateState) : UpdatesEngineBackend {
        private val stateFlow = MutableStateFlow(initial)
        override val state: StateFlow<UpdateState> = stateFlow
        val calls = mutableListOf<String>()
        var resultFor: (String) -> UpdateCommandResult = { UpdateCommandResult.Accepted("op-1") }
        var approved: LocalInstallApproval? = null

        fun updateState(state: UpdateState) {
            stateFlow.value = state
        }

        override fun setMode(mode: UpdateMode): UpdateCommandResult {
            calls += "setMode:${mode.name}"
            return resultFor("setMode")
        }

        override fun checkNow(): UpdateCommandResult {
            calls += "checkNow"
            return resultFor("checkNow")
        }

        override fun downloadUpdate(): UpdateCommandResult {
            calls += "downloadUpdate"
            return resultFor("downloadUpdate")
        }

        override fun deleteDownload(): UpdateCommandResult {
            calls += "deleteDownload"
            return resultFor("deleteDownload")
        }

        override fun deferUpdate(): UpdateCommandResult {
            calls += "deferUpdate"
            return resultFor("deferUpdate")
        }

        override fun cancelActiveOperation(): UpdateCommandResult {
            calls += "cancelActiveOperation"
            return resultFor("cancelActiveOperation")
        }

        override fun retryLastOperation(): UpdateCommandResult {
            calls += "retryLastOperation"
            return resultFor("retryLastOperation")
        }

        override fun approveLocalInstall(approval: LocalInstallApproval): UpdateCommandResult {
            calls += "approveLocalInstall"
            approved = approval
            return resultFor("approveLocalInstall")
        }
    }

    private fun proofApproval(): LocalInstallApproval =
        LocalInstallApproval(LocalForegroundApprovalProof { true })

    private fun installReadyState(
        versionName: String = "1.2.0",
        versionCode: Int = 3,
        sha256: String = "a".repeat(64),
    ): UpdateState = UpdateState(
        initialized = true,
        installedVersionCode = 2L,
        installedVersionName = "1.1.0",
        installedIdentitySupported = true,
        trustAnchorConfigured = true,
        checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
        availableUpdate = AvailableUpdate(
            versionCode = versionCode,
            versionName = versionName,
            sizeBytes = 2_120_000L,
            minApi = 28,
            sha256 = sha256,
            expiresAt = "2027-01-15T00:00:00Z",
            releaseNotes = "הערות",
        ),
        downloadState = UpdateDownloadState.Completed(
            versionName = versionName,
            versionCode = versionCode,
            sizeBytes = 2_120_000L,
            sha256 = sha256,
        ),
    )

    @Test
    fun commandsDispatchThroughLocalBackendAndSyncScheduleAfterAcceptedMode() {
        val backend = FakeBackend(UpdateState(initialized = true, trustAnchorConfigured = true))
        val scheduleCalls = mutableListOf<UpdatesMode>()
        var scheduleSuccess = true
        var approvalFactoryCalls = 0
        val adapter = UpdatesPresentationAdapter(
            backend = backend,
            permissions = { UpdatesPermissions() },
            localInstallApproval = {
                approvalFactoryCalls++
                proofApproval()
            },
            applyScheduleMode = { mode ->
                scheduleCalls += mode
                backend.calls += "schedule:${mode.name}"
                scheduleSuccess
            },
        )

        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.CheckNow))
        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.DownloadUpdate))
        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.CancelActiveOperation))
        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.DeleteDownload))
        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.DeferUpdate))
        assertEquals(UpdatesCommandOutcome.Accepted, adapter.dispatch(UpdatesPortCommand.RetryLastOperation))
        assertEquals(
            listOf(
                "checkNow",
                "downloadUpdate",
                "cancelActiveOperation",
                "deleteDownload",
                "deferUpdate",
                "retryLastOperation",
            ),
            backend.calls,
        )
        assertEquals(0, approvalFactoryCalls)
        assertTrue(scheduleCalls.isEmpty())

        backend.calls.clear()
        assertEquals(
            UpdatesCommandOutcome.Accepted,
            adapter.dispatch(UpdatesPortCommand.SetMode(UpdatesMode.CHECK_NOTIFY)),
        )
        assertEquals(
            listOf("setMode:CHECK_AND_NOTIFY", "schedule:CHECK_NOTIFY"),
            backend.calls,
        )
        assertEquals(listOf(UpdatesMode.CHECK_NOTIFY), scheduleCalls)

        backend.calls.clear()
        backend.resultFor = { method ->
            if (method == "setMode") {
                UpdateCommandResult.Rejected(UpdateCommandRejection.PersistenceFailed)
            } else {
                UpdateCommandResult.Accepted("op")
            }
        }
        val rejected = adapter.dispatch(UpdatesPortCommand.SetMode(UpdatesMode.AUTO_DOWNLOAD))
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.PERSISTENCE_FAILED),
            rejected,
        )
        assertEquals(listOf("setMode:AUTO_DOWNLOAD"), backend.calls)
        assertEquals(1, scheduleCalls.size)

        backend.calls.clear()
        backend.resultFor = { UpdateCommandResult.Accepted("op") }
        scheduleSuccess = false
        val scheduleFailed = adapter.dispatch(UpdatesPortCommand.SetMode(UpdatesMode.MANUAL))
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.SCHEDULING_FAILED),
            scheduleFailed,
        )
        assertEquals(listOf("setMode:MANUAL", "schedule:MANUAL"), backend.calls)
        assertEquals(UpdateBackgroundMode.MANUAL, UpdatesMode.MANUAL.toBackgroundMode())
        assertEquals(UpdateBackgroundMode.CHECK_NOTIFY, UpdatesMode.CHECK_NOTIFY.toBackgroundMode())
        assertEquals(UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD, UpdatesMode.AUTO_DOWNLOAD.toBackgroundMode())
        assertEquals(UpdateScheduleStatus.FAILED, UpdateScheduleStatus.FAILED)
    }

    @Test
    fun approvalRequiresFreshExplicitConfirmationForExactCurrentApkTarget() {
        val backend = FakeBackend(installReadyState())
        val proof = proofApproval()
        var factoryCalls = 0
        var factoryResult: (() -> LocalInstallApproval?)? = {
            factoryCalls++
            proof
        }
        val adapter = UpdatesPresentationAdapter(
            backend = backend,
            permissions = { UpdatesPermissions() },
            localInstallApproval = { factoryResult!!.invoke() },
        )
        val target = adapter.currentSnapshot().exactInstallTarget()
        assertNotNull(target)

        adapter.dispatch(UpdatesPortCommand.CheckNow)
        assertEquals(0, factoryCalls)
        assertTrue(backend.approved == null)

        // No arm: fail closed, no proof and no backend install call.
        val unarmed = adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall)
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            unarmed,
        )
        assertEquals(0, factoryCalls)
        assertTrue(backend.calls.none { it == "approveLocalInstall" })

        // Stale/different APK target cannot be armed.
        assertFalse(adapter.armLocalInstallConfirmation(target!!.copy(sha256 = "b".repeat(64))))
        assertFalse(adapter.armLocalInstallConfirmation(target.copy(versionCode = 4L)))
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )
        assertEquals(0, factoryCalls)

        // Fresh confirmation is one-shot and creates the proof only now.
        assertTrue(adapter.armLocalInstallConfirmation(target))
        val accepted = adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall)
        assertEquals(UpdatesCommandOutcome.Accepted, accepted)
        assertEquals(1, factoryCalls)
        assertEquals(proof, backend.approved)
        assertEquals(
            listOf("checkNow", "approveLocalInstall"),
            backend.calls,
        )
        // Replaying without a new explicit arm is rejected.
        backend.calls.clear()
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )
        assertTrue(backend.calls.isEmpty())
        assertEquals(1, factoryCalls)

        // Leaving/refreshing invalidates an armed confirmation.
        assertTrue(adapter.armLocalInstallConfirmation(target))
        adapter.invalidateLocalInstallConfirmation()
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )
        assertTrue(adapter.armLocalInstallConfirmation(target))
        adapter.refresh()
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )

        // Current APK/state change between arm and dispatch invalidates.
        assertTrue(adapter.armLocalInstallConfirmation(target))
        backend.updateState(installReadyState(versionName = "1.2.1", sha256 = "c".repeat(64)))
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.LOCAL_APPROVAL_REQUIRED),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )

        // Fresh foreground proof missing/failing still rejects after valid arm.
        backend.updateState(installReadyState())
        val current = adapter.currentSnapshot().exactInstallTarget()!!
        backend.calls.clear()
        backend.approved = null
        factoryResult = { null }
        assertTrue(adapter.armLocalInstallConfirmation(current))
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL),
            adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall),
        )
        assertTrue(backend.calls.isEmpty())

        factoryResult = { throw IllegalStateException("no foreground") }
        assertTrue(adapter.armLocalInstallConfirmation(current))
        val thrown = adapter.dispatch(UpdatesPortCommand.ApproveLocalInstall)
        assertEquals(
            UpdatesCommandOutcome.Rejected(UpdatesRejection.NOT_FOREGROUND_LOCAL_APPROVAL),
            thrown,
        )
        assertTrue(backend.calls.isEmpty())
    }

    @Test
    fun missingTrustStripsAllUntrustedEngineDetails() {
        val state = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            mode = UpdateMode.AUTO_DOWNLOAD,
            trustAnchorConfigured = false,
            checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
            lastSuccessfulCheckAtEpochSeconds = 1_797_424_496L,
            availableUpdate = AvailableUpdate(
                versionCode = 3,
                versionName = "1.2.0",
                sizeBytes = 2_120_000L,
                minApi = 28,
                sha256 = "a".repeat(64),
                expiresAt = "2027-01-15T00:00:00Z",
                releaseNotes = "לא להציג",
            ),
            downloadState = UpdateDownloadState.Completed(
                versionName = "1.2.0",
                versionCode = 3,
                sizeBytes = 2_120_000L,
                sha256 = "a".repeat(64),
            ),
            installState = UpdateInstallState.Confirmed("1.2.0", 3L),
        )
        val snapshot = mapUpdateStateForPresentation(state, UpdatesPermissions())
        assertFalse(snapshot.trustAnchorConfigured)
        assertNull(snapshot.availableUpdate)
        assertEquals(UpdatesDownloadState.None, snapshot.downloadState)
        assertEquals(UpdatesInstallState.Idle, snapshot.installState)
        assertEquals(UpdatesMode.AUTO_DOWNLOAD, snapshot.mode)

        val ui = buildUpdatesUi(snapshot, UpdatesLocalState())
        assertTrue(ui.availability is UpdatesAvailability.TrustUnavailable)
        val text = ui.allDisplayText()
        assertFalse(text.contains("1.2.0"))
        assertFalse(text.contains("לא להציג"))
        assertFalse(text.contains(UPDATES_CURRENT_TITLE))
        assertNull(ui.progress)
    }

    @Test
    fun trustedEngineStateAndErrorsMapToTruthfulPresentation() {
        val available = AvailableUpdate(
            versionCode = 3,
            versionName = "1.2.0",
            sizeBytes = 2_120_000L,
            minApi = 28,
            sha256 = "a".repeat(64),
            expiresAt = "2027-01-15T00:00:00Z",
            releaseNotes = "<b>raw notes</b>",
        )
        val availableState = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            trustAnchorConfigured = true,
            checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
            lastSuccessfulCheckAtEpochSeconds = 1_797_424_496L,
            availableUpdate = available,
            activeOperation = ActiveUpdateOperation(
                operationId = "op-1",
                kind = UpdateOperationKind.DOWNLOAD,
                origin = UpdateCommandOrigin.TV_LOCAL,
            ),
        )
        val snapshot = mapUpdateStateForPresentation(availableState, UpdatesPermissions())
        assertEquals("1.1.0", snapshot.installedVersionName)
        assertEquals(2L, snapshot.installedVersionCode)
        assertEquals(available.versionName, snapshot.availableUpdate!!.versionName)
        assertEquals(available.releaseNotes, snapshot.availableUpdate!!.releaseNotes)
        assertEquals(UpdatesCheckStatus.UPDATE_AVAILABLE, snapshot.checkStatus)
        assertEquals(UpdatesOperationKind.DOWNLOAD, snapshot.activeOperation!!.kind)
        val ui = buildUpdatesUi(snapshot, UpdatesLocalState())
        assertTrue(ui.availability is UpdatesAvailability.UpdateAvailable)
        assertEquals("<b>raw notes</b>", ui.notesText)

        val offlineState = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            trustAnchorConfigured = true,
            checkStatus = UpdateCheckStatus.FAILED,
            lastError = UpdateEngineError.Offline(timeout = false),
            lastFailedOperation = UpdateOperationKind.CHECK,
        )
        val offlineUi = buildUpdatesUi(
            mapUpdateStateForPresentation(offlineState, UpdatesPermissions()),
            UpdatesLocalState(),
        )
        assertTrue(offlineUi.availability is UpdatesAvailability.Failed)
        assertEquals(UPDATES_CHECK_FAILED_TITLE, offlineUi.statusTitle)
        assertTrue(offlineUi.statusBody.contains("אין חיבור לרשת"))
        assertTrue(offlineUi.action(UpdatesActionId.RETRY)!!.enabled)

        val spaceState = UpdateState(
            initialized = true,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedIdentitySupported = true,
            trustAnchorConfigured = true,
            checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
            availableUpdate = available,
            downloadState = UpdateDownloadState.Failed(
                versionName = "1.2.0",
                error = UpdateEngineError.InsufficientSpace(
                    requiredBytes = 40_000_000L,
                    availableBytes = 1_000_000L,
                ),
            ),
            lastError = UpdateEngineError.InsufficientSpace(
                requiredBytes = 40_000_000L,
                availableBytes = 1_000_000L,
            ),
            lastFailedOperation = UpdateOperationKind.DOWNLOAD,
        )
        val spaceUi = buildUpdatesUi(
            mapUpdateStateForPresentation(spaceState, UpdatesPermissions()),
            UpdatesLocalState(),
        )
        assertTrue(spaceUi.banner(UpdatesBannerId.DOWNLOAD_FAILED)!!.text.contains("אין מספיק מקום"))

        val permissionUi = buildUpdatesUi(
            mapUpdateStateForPresentation(availableState, UpdatesPermissions(installPackagesGranted = false)),
            UpdatesLocalState(),
        )
        assertTrue(permissionUi.banner(UpdatesBannerId.INSTALL_PERMISSION)!!.text.contains("הרשאת התקנה"))

        assertEquals(
            UpdatesFailure.Verification(UpdatesVerificationProblem.MissingTrustAnchor),
            mapEngineError(UpdateEngineError.MissingTrustAnchor),
        )
        assertEquals(
            UpdatesFailure.NoStableRelease,
            mapEngineError(UpdateEngineError.NoStableTvRelease(4)),
        )
        assertEquals(
            UpdatesFailure.Server(503),
            mapEngineError(UpdateEngineError.Http(503)),
        )
        assertEquals(
            UpdatesRejection.NOT_INITIALIZED,
            mapCommandRejection(UpdateCommandRejection.NotInitialized),
        )
    }

    @Test
    fun snapshotsFlowReflectsPermissionRefreshAndInitialSnapshot() = runBlocking {
        val backend = FakeBackend(
            UpdateState(
                initialized = true,
                installedVersionCode = 2L,
                installedVersionName = "1.1.0",
                installedIdentitySupported = true,
                trustAnchorConfigured = true,
                checkStatus = UpdateCheckStatus.UP_TO_DATE,
            ),
        )
        var permissions = UpdatesPermissions(installPackagesGranted = false)
        val adapter = UpdatesPresentationAdapter(
            backend = backend,
            permissions = { permissions },
            localInstallApproval = { proofApproval() },
        )
        assertFalse(adapter.currentSnapshot().permissions.installPackagesGranted)
        assertFalse(adapter.snapshots.first().permissions.installPackagesGranted)

        permissions = UpdatesPermissions(installPackagesGranted = true)
        adapter.refresh()
        val refreshed = adapter.snapshots.first()
        assertTrue(refreshed.permissions.installPackagesGranted)
        assertNull(refreshed.availableUpdate)
        assertEquals(UpdatesCheckStatus.UP_TO_DATE, refreshed.checkStatus)
    }
}
