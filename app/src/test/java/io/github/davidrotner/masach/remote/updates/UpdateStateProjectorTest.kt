package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateDownloadState
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateInstallState
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

class UpdateStateProjectorTest {
    private val size: Long = 12_582_912L
    private val sha: String = "a".repeat(64)

    private fun baseState(): UpdateState = UpdateState(
        initialized = true,
        installedVersionCode = 2L,
        installedVersionName = "1.1.0",
        installedIdentitySupported = true,
        mode = UpdateMode.CHECK_AND_NOTIFY,
        trustAnchorConfigured = true,
        checkStatus = UpdateCheckStatus.UPDATE_AVAILABLE,
        lastSuccessfulCheckAtEpochSeconds = TEST_T0.epochSecond,
        availableUpdate = syntheticAvailableUpdate(
            versionName = "1.2.0",
            versionCode = 3,
            sizeBytes = size,
            notes = "SECRET_RELEASE_NOTES /data/private https://example.invalid/private",
        ),
    )

    private fun availableProjection(
        projector: UpdateStateProjector,
        state: UpdateState,
        now: Instant,
    ): ContractUpdateState {
        val projection = projector.project(state, now)
        assertTrue("expected Available, got $projection", projection is UpdateStateProjection.Available)
        val projected = (projection as UpdateStateProjection.Available).state
        assertTrue(UpdateContractRules.isValidUpdateState(projected))
        val wire = UpdateWireCodec.encodeUpdateState(TEST_DEVICE_ID, TEST_INSTANCE_ID, projected)
        assertTrue("expected encoding, got $wire", wire is UpdateWireResult.Encoded)
        val json = (wire as UpdateWireResult.Encoded).json
        assertTrue(json.toByteArray(Charsets.UTF_8).size <= UpdateContractRules.MAX_FRAME_BYTES)
        assertFalse(json.contains("SECRET"))
        assertFalse(json.contains("/data/"))
        assertFalse(json.contains("https://"))
        assertFalse(json.contains("releaseNotes"))
        return projected
    }

    @Test
    fun verifiedAvailableStateAndRevisionAreStableUntilEngineStateChanges() {
        val projector = UpdateStateProjector(testIdentity())
        val state = baseState()
        val first = availableProjection(projector, state, TEST_NOW)

        assertEquals(0L, first.revision)
        assertEquals(TEST_NOW, first.updatedAt)
        assertEquals("1.1.0", first.installed.versionName)
        assertEquals(2, first.installed.versionCode)
        assertEquals(ContractChannel.STABLE, first.installed.channel)
        assertEquals("abcdef0", first.installed.gitRevision)
        assertEquals(ContractAutoUpdateMode.CHECK_NOTIFY, first.autoUpdate.mode)
        assertEquals(TEST_NOW, first.autoUpdate.updatedAt)
        assertEquals(ContractCheckStatus.SUCCEEDED, first.lastCheck.status)
        assertEquals(TEST_T0, first.lastCheck.checkedAt)
        assertNull(first.lastCheck.errorCode)
        val available = first.availableUpdate!!
        assertEquals("1.2.0", available.versionName)
        assertEquals(3, available.versionCode)
        assertEquals(ContractChannel.STABLE, available.channel)
        assertEquals(size, available.sizeBytes)
        assertEquals("tv-v1.2.0", available.releaseTag)
        assertEquals(ContractDownloadStatus.NONE, first.download.status)
        assertEquals(0L, first.download.bytesDownloaded)
        assertNull(first.download.totalBytes)
        assertEquals(ContractInstallStatus.IDLE, first.install.status)
        assertNull(first.install.requestedVersionCode)
        assertEquals(ContractVerificationStatus.UNVERIFIED, first.verification.status)
        assertEquals(3, first.verification.expectedVersionCode)
        assertEquals(2, first.verification.reportedVersionCode)
        assertNull(first.verification.verifiedAt)

        val unchanged = availableProjection(projector, state, TEST_NOW.plusSeconds(30))
        assertEquals(first, unchanged)
        assertEquals(0L, unchanged.revision)
        assertEquals(TEST_NOW, unchanged.updatedAt)

        val changed = availableProjection(
            projector,
            state.copy(downloadState = UpdateDownloadState.InProgress("1.2.0", 3, 100L, size)),
            TEST_NOW.plusSeconds(31),
        )
        assertNotEquals(first.revision, changed.revision)
        assertTrue(changed.revision > first.revision)
        assertEquals(TEST_NOW.plusSeconds(31), changed.updatedAt)
    }

    @Test
    fun downloadingReadyApprovalAvailableAndInstallingStatesStayTruthful() {
        val projector = UpdateStateProjector(testIdentity())
        val base = baseState()
        val first = availableProjection(projector, base, TEST_NOW)

        val downloading = availableProjection(
            projector,
            base.copy(downloadState = UpdateDownloadState.InProgress("1.2.0", 3, 100L, size)),
            TEST_NOW.plusSeconds(2),
        )
        assertEquals(ContractDownloadStatus.DOWNLOADING, downloading.download.status)
        assertEquals(100L, downloading.download.bytesDownloaded)
        assertEquals(size, downloading.download.totalBytes)
        assertNull(downloading.download.verifiedSha256)
        assertEquals(TEST_NOW.plusSeconds(2), downloading.download.startedAt)
        assertNull(downloading.download.completedAt)
        assertEquals(ContractInstallStatus.IDLE, downloading.install.status)
        assertTrue(downloading.revision > first.revision)

        val ready = availableProjection(
            projector,
            base.copy(downloadState = UpdateDownloadState.Completed("1.2.0", 3, size, sha)),
            TEST_NOW.plusSeconds(10),
        )
        assertEquals(ContractDownloadStatus.READY, ready.download.status)
        assertEquals(size, ready.download.bytesDownloaded)
        assertEquals(size, ready.download.totalBytes)
        assertEquals(sha, ready.download.verifiedSha256)
        assertEquals(TEST_NOW.plusSeconds(2), ready.download.startedAt)
        assertEquals(TEST_NOW.plusSeconds(10), ready.download.completedAt)
        assertNull(ready.download.errorCode)
        assertEquals(ContractInstallStatus.APPROVAL_AVAILABLE, ready.install.status)
        assertEquals(3, ready.install.requestedVersionCode)
        assertNull(ready.install.approvedAt)
        assertNull(ready.install.installerOpenedAt)
        assertNull(ready.install.verifiedVersionCode)
        assertNull(ready.install.verifiedAt)
        assertNull(ready.install.errorCode)
        assertEquals(ContractVerificationStatus.UNVERIFIED, ready.verification.status)
        assertEquals(3, ready.verification.expectedVersionCode)
        assertEquals(2, ready.verification.reportedVersionCode)
        assertNull(ready.verification.verifiedAt)
        assertTrue(ready.revision > downloading.revision)

        val awaiting = base.copy(
            downloadState = UpdateDownloadState.Completed("1.2.0", 3, size, sha),
            installState = UpdateInstallState.AwaitingSystemConfirmation(
                requestId = "req_secret_pending_0001",
                versionName = "1.2.0",
                versionCode = 3,
                userActionPending = false,
            ),
        )
        val installing = availableProjection(projector, awaiting, TEST_NOW.plusSeconds(12))
        assertEquals(ContractInstallStatus.INSTALLING, installing.install.status)
        assertEquals(3, installing.install.requestedVersionCode)
        assertEquals(TEST_NOW.plusSeconds(12), installing.install.approvedAt)
        assertEquals(TEST_NOW.plusSeconds(12), installing.install.installerOpenedAt)
        assertNull(installing.install.verifiedVersionCode)
        assertNull(installing.install.verifiedAt)
        assertEquals(ContractVerificationStatus.AWAITING_REPORT, installing.verification.status)
        assertEquals(3, installing.verification.expectedVersionCode)
        assertEquals(2, installing.verification.reportedVersionCode)
        assertNull(installing.verification.verifiedAt)
        val awaitingJson = (UpdateWireCodec.encodeUpdateState(
            TEST_DEVICE_ID,
            TEST_INSTANCE_ID,
            installing,
        ) as UpdateWireResult.Encoded).json
        assertFalse(awaitingJson.contains("req_secret_pending_0001"))

        // Target code now observed installed, but engine has not confirmed the install yet.
        val targetObserved = availableProjection(
            projector,
            awaiting.copy(installedVersionCode = 3L, installedVersionName = "1.2.0"),
            TEST_NOW.plusSeconds(13),
        )
        assertEquals(ContractInstallStatus.INSTALLED_UNVERIFIED, targetObserved.install.status)
        assertNull(targetObserved.install.verifiedVersionCode)
        assertNull(targetObserved.install.verifiedAt)
        assertEquals(ContractVerificationStatus.AWAITING_REPORT, targetObserved.verification.status)
        assertEquals(3, targetObserved.verification.reportedVersionCode)
        assertNull(targetObserved.verification.verifiedAt)
    }

    @Test
    fun verifiedOnlyAfterEngineConfirmationAndMatchingObservedInstall() {
        val projector = UpdateStateProjector(testIdentity())
        val base = baseState()
        availableProjection(projector, base, TEST_NOW)
        val awaiting = base.copy(
            downloadState = UpdateDownloadState.Completed("1.2.0", 3, size, sha),
            installState = UpdateInstallState.AwaitingSystemConfirmation(
                requestId = "req_secret_pending_0001",
                versionName = "1.2.0",
                versionCode = 3,
                userActionPending = false,
            ),
        )
        availableProjection(projector, awaiting, TEST_NOW.plusSeconds(12))
        availableProjection(
            projector,
            awaiting.copy(installedVersionCode = 3L, installedVersionName = "1.2.0"),
            TEST_NOW.plusSeconds(13),
        )
        val confirmedState = base.copy(
            installedVersionCode = 3L,
            installedVersionName = "1.2.0",
            checkStatus = UpdateCheckStatus.UP_TO_DATE,
            availableUpdate = null,
            downloadState = UpdateDownloadState.None,
            installState = UpdateInstallState.Confirmed("1.2.0", 3L),
        )
        val verified = availableProjection(projector, confirmedState, TEST_NOW.plusSeconds(20))
        assertEquals(ContractInstallStatus.VERIFIED, verified.install.status)
        assertEquals(3, verified.install.requestedVersionCode)
        assertEquals(TEST_NOW.plusSeconds(12), verified.install.approvedAt)
        assertEquals(TEST_NOW.plusSeconds(12), verified.install.installerOpenedAt)
        assertEquals(3, verified.install.verifiedVersionCode)
        assertEquals(TEST_NOW.plusSeconds(20), verified.install.verifiedAt)
        assertNull(verified.install.errorCode)
        assertEquals(ContractVerificationStatus.VERIFIED, verified.verification.status)
        assertEquals(3, verified.verification.expectedVersionCode)
        assertEquals(3, verified.verification.reportedVersionCode)
        assertEquals(TEST_NOW.plusSeconds(20), verified.verification.verifiedAt)
        assertEquals(ContractCheckStatus.SUCCEEDED, verified.lastCheck.status)
        assertNull(verified.availableUpdate)

        // Contradictory confirmation without the live observed installed version never claims verified.
        val mismatchProjector = UpdateStateProjector(testIdentity())
        val mismatchState = base.copy(
            installState = UpdateInstallState.Confirmed("1.2.0", 3L),
            availableUpdate = null,
            downloadState = UpdateDownloadState.None,
        )
        val mismatch = availableProjection(mismatchProjector, mismatchState, TEST_NOW.plusSeconds(20))
        assertEquals(ContractInstallStatus.FAILED, mismatch.install.status)
        assertEquals(ContractUpdateErrorCode.VERIFICATION_FAILED, mismatch.install.errorCode)
        assertNull(mismatch.install.verifiedVersionCode)
        assertNull(mismatch.install.verifiedAt)
        assertEquals(ContractVerificationStatus.UNVERIFIED, mismatch.verification.status)
        assertNull(mismatch.verification.verifiedAt)
        assertFalse(mismatch.install.status == ContractInstallStatus.VERIFIED)

        // Unsupported installed identity also blocks verified.
        val unsupported = availableProjection(
            UpdateStateProjector(testIdentity()),
            base.copy(
                installedVersionCode = 3L,
                installedVersionName = "1.2.0",
                installedIdentitySupported = false,
                installState = UpdateInstallState.Confirmed("1.2.0", 3L),
                availableUpdate = null,
                downloadState = UpdateDownloadState.None,
            ),
            TEST_NOW.plusSeconds(20),
        )
        assertEquals(ContractInstallStatus.FAILED, unsupported.install.status)
        assertNull(unsupported.install.verifiedVersionCode)
        assertEquals(ContractVerificationStatus.UNVERIFIED, unsupported.verification.status)

        // First observation after restart of a genuinely confirmed install is still verified.
        val restart = availableProjection(
            UpdateStateProjector(testIdentity()),
            base.copy(
                installedVersionCode = 3L,
                installedVersionName = "1.2.0",
                checkStatus = UpdateCheckStatus.UP_TO_DATE,
                availableUpdate = null,
                downloadState = UpdateDownloadState.None,
                installState = UpdateInstallState.Confirmed("1.2.0", 3L),
            ),
            TEST_NOW.plusSeconds(30),
        )
        assertEquals(ContractInstallStatus.VERIFIED, restart.install.status)
        assertEquals(TEST_NOW.plusSeconds(30), restart.install.approvedAt)
        assertEquals(TEST_NOW.plusSeconds(30), restart.install.installerOpenedAt)
        assertEquals(TEST_NOW.plusSeconds(30), restart.install.verifiedAt)
        assertEquals(ContractVerificationStatus.VERIFIED, restart.verification.status)
    }

    @Test
    fun failuresCancellationOfflineAndTimeoutNeverClaimSuccess() {
        val projector = UpdateStateProjector(testIdentity())

        val offline = availableProjection(
            projector,
            failedCheckState(UpdateEngineError.Offline(timeout = false)),
            TEST_NOW,
        )
        assertEquals(ContractCheckStatus.FAILED, offline.lastCheck.status)
        assertEquals(ContractUpdateErrorCode.NETWORK_UNAVAILABLE, offline.lastCheck.errorCode)
        assertNotNull(offline.lastCheck.checkedAt)
        assertNull(offline.availableUpdate)
        assertEquals(ContractVerificationStatus.UNVERIFIED, offline.verification.status)
        assertFalse(offline.checkSucceeded())

        val timeout = availableProjection(
            UpdateStateProjector(testIdentity()),
            failedCheckState(UpdateEngineError.Offline(timeout = true)),
            TEST_NOW,
        )
        assertEquals(ContractUpdateErrorCode.VERIFICATION_TIMEOUT, timeout.lastCheck.errorCode)

        val noSpaceDownload = availableProjection(
            UpdateStateProjector(testIdentity()),
            baseState().copy(
                downloadState = UpdateDownloadState.Failed(
                    "1.2.0",
                    UpdateEngineError.InsufficientSpace(requiredBytes = 100, availableBytes = 1),
                ),
            ),
            TEST_NOW,
        )
        assertEquals(ContractDownloadStatus.FAILED, noSpaceDownload.download.status)
        assertEquals(ContractUpdateErrorCode.NO_SPACE, noSpaceDownload.download.errorCode)
        assertEquals(ContractInstallStatus.IDLE, noSpaceDownload.install.status)
        assertEquals(ContractVerificationStatus.UNVERIFIED, noSpaceDownload.verification.status)

        val cancelProjector = UpdateStateProjector(testIdentity())
        availableProjection(
            cancelProjector,
            baseState().copy(downloadState = UpdateDownloadState.InProgress("1.2.0", 3, 10L, size)),
            TEST_NOW,
        )
        val cancelled = availableProjection(
            cancelProjector,
            baseState().copy(downloadState = UpdateDownloadState.Cancelled("1.2.0")),
            TEST_NOW.plusSeconds(5),
        )
        assertEquals(ContractDownloadStatus.CANCELLED, cancelled.download.status)
        assertEquals(ContractUpdateErrorCode.CANCELLED, cancelled.download.errorCode)
        assertEquals(TEST_NOW, cancelled.download.startedAt)
        assertEquals(TEST_NOW.plusSeconds(5), cancelled.download.completedAt)
        assertNull(cancelled.install.verifiedVersionCode)

        val wrongChannel = availableProjection(
            UpdateStateProjector(testIdentity()),
            failedCheckState(
                UpdateEngineError.VerificationRejected(UpdateRejectionReason.UNSUPPORTED_CHANNEL),
            ),
            TEST_NOW,
        )
        assertEquals(ContractUpdateErrorCode.WRONG_CHANNEL, wrongChannel.lastCheck.errorCode)

        val notHigher = availableProjection(
            UpdateStateProjector(testIdentity()),
            failedCheckState(
                UpdateEngineError.VerificationRejected(UpdateRejectionReason.VERSION_NOT_NEWER),
            ),
            TEST_NOW,
        )
        assertEquals(ContractUpdateErrorCode.VERSION_NOT_HIGHER, notHigher.lastCheck.errorCode)

        val badSignature = availableProjection(
            UpdateStateProjector(testIdentity()),
            failedCheckState(
                UpdateEngineError.VerificationRejected(UpdateRejectionReason.INVALID_SIGNATURE),
            ),
            TEST_NOW,
        )
        assertEquals(ContractUpdateErrorCode.SIGNATURE_MISMATCH, badSignature.lastCheck.errorCode)
    }

    @Test
    fun unavailableIdentityAndStaleAvailableVersionProduceNoFalseClaims() {
        val projector = UpdateStateProjector(testIdentity())
        assertEquals(
            UpdateStateProjection.Unavailable(UpdateStateUnavailableReason.NOT_INITIALIZED),
            projector.project(UpdateState(), TEST_NOW),
        )
        assertEquals(
            UpdateStateProjection.Unavailable(UpdateStateUnavailableReason.INSTALLED_VERSION_UNAVAILABLE),
            projector.project(UpdateState(initialized = true), TEST_NOW),
        )
        val staleAvailable = availableProjection(
            UpdateStateProjector(testIdentity()),
            baseState().copy(
                availableUpdate = syntheticAvailableUpdate(
                    versionName = "1.1.0",
                    versionCode = 2,
                    sizeBytes = size,
                ),
            ),
            TEST_NOW,
        )
        assertNull(staleAvailable.availableUpdate)
        assertEquals(ContractInstallStatus.IDLE, staleAvailable.install.status)
        assertEquals(ContractVerificationStatus.UNVERIFIED, staleAvailable.verification.status)
    }

    private fun ContractUpdateState.checkSucceeded(): Boolean =
        lastCheck.status == ContractCheckStatus.SUCCEEDED
}
