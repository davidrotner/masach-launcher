package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.remote.commands.UpdateMode as WireUpdateMode
import io.github.davidrotner.masach.remote.commands.UpdatePortResult
import io.github.davidrotner.masach.remote.commands.UpdateRejectionCode
import io.github.davidrotner.masach.update.engine.EngineHarness
import io.github.davidrotner.masach.update.engine.QueuedExecutor
import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateCommandOrigin
import io.github.davidrotner.masach.update.engine.UpdateCommandResult
import io.github.davidrotner.masach.update.engine.UpdateDownloadState
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RemoteUpdateCoordinatorIntegrationTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun coordinatorEngine(
        h: EngineHarness,
        schedulerModes: MutableList<UpdateMode>,
    ): RemoteUpdateEngine = object : RemoteUpdateEngine {
        override val state = h.coordinator.state

        override fun checkNow(): UpdateCommandResult =
            h.coordinator.checkNow(UpdateCommandOrigin.OWNER_PHONE)

        override fun downloadUpdate(): UpdateCommandResult =
            h.coordinator.downloadUpdate(UpdateCommandOrigin.OWNER_PHONE)

        override fun applyModeAndSchedule(mode: UpdateMode): UpdateCommandResult {
            val result = h.coordinator.setMode(mode, UpdateCommandOrigin.OWNER_PHONE)
            if (result is UpdateCommandResult.Accepted) schedulerModes.add(mode)
            return result
        }
    }

    @Test
    fun ownerPhonePortSharesSingleCoordinatorPreventsDuplicateDownloadsAndSyncsMode() {
        val queue = QueuedExecutor()
        val h = EngineHarness(temp.newFolder("owner"), defaultExecutor = queue)
        queue.runAll()
        assertTrue(h.coordinator.state.value.initialized)

        val schedulerModes = ArrayList<UpdateMode>()
        val port = OwnerPhoneUpdateCommandPort(coordinatorEngine(h, schedulerModes))

        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.DOWNLOAD_NOT_NEEDED),
            port.requestDownload(),
        )

        val artifact = h.makeArtifact()
        h.enqueueCheck(artifact)
        assertEquals(UpdatePortResult.Accepted, port.check())
        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY),
            port.check(),
        )
        assertEquals(UpdateCheckStatus.CHECKING, h.coordinator.state.value.checkStatus)
        queue.runAll()
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)
        assertEquals(2, h.coordinator.state.value.availableUpdate?.versionCode)

        h.archiveSnapshot = artifact.snapshot()
        h.enqueueDownload(artifact)
        assertEquals(UpdatePortResult.Accepted, port.requestDownload())
        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.UPDATE_BUSY),
            port.requestDownload(),
        )
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.InProgress)
        queue.runAll()
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        assertEquals(0, queue.pendingCount())
        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.DOWNLOAD_NOT_NEEDED),
            port.requestDownload(),
        )
        assertEquals(0, queue.pendingCount())

        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.CHECK_NOTIFY))
        assertEquals(UpdateMode.CHECK_AND_NOTIFY, h.coordinator.state.value.mode)
        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.CHECK_AUTO_DOWNLOAD))
        assertEquals(UpdateMode.AUTO_DOWNLOAD, h.coordinator.state.value.mode)
        assertEquals(UpdatePortResult.Accepted, port.setMode(WireUpdateMode.MANUAL))
        assertEquals(UpdateMode.MANUAL, h.coordinator.state.value.mode)
        assertEquals(
            listOf(UpdateMode.CHECK_AND_NOTIFY, UpdateMode.AUTO_DOWNLOAD, UpdateMode.MANUAL),
            schedulerModes,
        )
    }

    @Test
    fun cancelledDownloadAndUnavailableTrustProjectAndEncodeTruthfully() {
        val queue = QueuedExecutor()
        val h = EngineHarness(temp.newFolder("cancel"), defaultExecutor = queue)
        queue.runAll()
        val schedulerModes = ArrayList<UpdateMode>()
        val port = OwnerPhoneUpdateCommandPort(coordinatorEngine(h, schedulerModes))
        val artifact = h.makeArtifact()
        h.enqueueCheck(artifact)
        assertEquals(UpdatePortResult.Accepted, port.check())
        queue.runAll()
        h.archiveSnapshot = artifact.snapshot()
        h.enqueueDownload(artifact)
        assertEquals(UpdatePortResult.Accepted, port.requestDownload())
        assertTrue(h.coordinator.cancelActiveOperation(UpdateCommandOrigin.TV_LOCAL) is UpdateCommandResult.Accepted)
        queue.runAll()
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Cancelled)
        val cancelledProjection = UpdateStateProjector(testIdentity())
            .project(h.coordinator.state.value, TEST_NOW) as UpdateStateProjection.Available
        assertEquals(ContractDownloadStatus.CANCELLED, cancelledProjection.state.download.status)
        assertEquals(ContractUpdateErrorCode.CANCELLED, cancelledProjection.state.download.errorCode)
        assertNull(cancelledProjection.state.install.verifiedVersionCode)
        assertTrue(
            UpdateWireCodec.encodeUpdateState(
                TEST_DEVICE_ID,
                TEST_INSTANCE_ID,
                cancelledProjection.state,
            ) is UpdateWireResult.Encoded,
        )

        val noTrustQueue = QueuedExecutor()
        val noTrust = EngineHarness(
            temp.newFolder("no-trust"),
            trustAnchor = null,
            defaultExecutor = noTrustQueue,
        )
        noTrustQueue.runAll()
        val noTrustPort = OwnerPhoneUpdateCommandPort(coordinatorEngine(noTrust, ArrayList()))
        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.NOT_SUPPORTED),
            noTrustPort.check(),
        )
        assertEquals(
            UpdatePortResult.Rejected(UpdateRejectionCode.DOWNLOAD_NOT_NEEDED),
            noTrustPort.requestDownload(),
        )
        val noTrustState = noTrust.coordinator.state.value
        assertFalse(noTrustState.trustAnchorConfigured)
        assertEquals(UpdateEngineError.MissingTrustAnchor, noTrustState.lastError)
        val projection = UpdateStateProjector(testIdentity())
            .project(noTrustState, TEST_NOW) as UpdateStateProjection.Available
        assertEquals(ContractCheckStatus.FAILED, projection.state.lastCheck.status)
        assertEquals(ContractUpdateErrorCode.NOT_SUPPORTED, projection.state.lastCheck.errorCode)
        assertNull(projection.state.availableUpdate)
        assertEquals(ContractDownloadStatus.NONE, projection.state.download.status)
        assertEquals(ContractVerificationStatus.UNVERIFIED, projection.state.verification.status)
        assertTrue(
            UpdateWireCodec.encodeUpdateState(
                TEST_DEVICE_ID,
                TEST_INSTANCE_ID,
                projection.state,
            ) is UpdateWireResult.Encoded,
        )
        assertEquals(0, noTrustQueue.pendingCount())
    }
}
