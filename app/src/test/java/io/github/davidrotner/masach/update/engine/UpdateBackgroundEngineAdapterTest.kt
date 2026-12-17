package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.FakeResponseSpec
import io.github.davidrotner.masach.update.download.UpdateCancellation
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.install.InstallRejection
import io.github.davidrotner.masach.update.download.releasesJson
import io.github.davidrotner.masach.update.download.TestRelease
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundConnectivity
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundMode
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundOutcome
import io.github.davidrotner.masach.update.scheduling.UpdateBackgroundRequest
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures as VF
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicBoolean

class UpdateBackgroundEngineAdapterTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun request(
        mode: UpdateBackgroundMode = UpdateBackgroundMode.CHECK_NOTIFY,
        connectivity: UpdateBackgroundConnectivity = UpdateBackgroundConnectivity.METERED,
        usableBytes: Long = Long.MAX_VALUE,
        reserve: Long = 0L,
        cancellation: UpdateCancellation = UpdateCancellation.NONE,
    ): UpdateBackgroundRequest = UpdateBackgroundRequest(
        mode = mode,
        connectivity = connectivity,
        usableDownloadBytes = usableBytes,
        freeSpaceReserveBytes = reserve,
        cancellation = cancellation,
    )

    private fun EngineHarness.checkAvailable(artifact: EngineReleaseArtifact) {
        enqueueCheck(artifact)
        assertTrue(coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, coordinator.state.value.checkStatus)
    }

    @Test
    fun meteredCheckNotifyChecksButAutoDownloadNeverDownloadsAndFailureIsNotUpToDate() {
        val key = VF.ephemeralKey()
        val current = EngineHarness(
            temp.newFolder("current"),
            key = key,
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
        )
        val currentArtifact = current.makeArtifact()
        current.installVersion(2L, "1.1.0", currentArtifact.sha256)
        current.enqueueCheck(currentArtifact)
        val adapterCurrent = UpdateBackgroundEngineAdapter(current.coordinator)
        assertEquals(
            UpdateBackgroundOutcome.UP_TO_DATE,
            adapterCurrent.runBackgroundUpdate(request(UpdateBackgroundMode.CHECK_NOTIFY)),
        )

        val metered = EngineHarness(temp.newFolder("metered"), key = key)
        val artifact = metered.makeArtifact(apk = ByteArray(1000) { 2 })
        metered.checkAvailable(artifact)
        val adapter = UpdateBackgroundEngineAdapter(metered.coordinator)
        // CHECK_AUTO_DOWNLOAD on metered network: check runs, no APK download.
        metered.enqueueCheck(artifact)
        assertEquals(
            UpdateBackgroundOutcome.UPDATE_AVAILABLE,
            adapter.runBackgroundUpdate(
                request(
                    mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
                    connectivity = UpdateBackgroundConnectivity.METERED,
                ),
            ),
        )
        assertFalse(metered.transport.requestUrls().any { it == UpdateEndpoints.apkUrl("1.1.0") })
        assertFalse(metered.artifactFile(artifact).exists())
        assertTrue(metered.gatewayCalls.isEmpty())

        // Storage/precondition gate via canAutoDownload prevents auto download.
        metered.enqueueCheck(artifact)
        assertEquals(
            UpdateBackgroundOutcome.UPDATE_AVAILABLE,
            adapter.runBackgroundUpdate(
                request(
                    mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
                    connectivity = UpdateBackgroundConnectivity.UNMETERED,
                    usableBytes = 10L,
                    reserve = 0L,
                ),
            ),
        )
        assertFalse(metered.transport.requestUrls().any { it == UpdateEndpoints.apkUrl("1.1.0") })

        val failing = EngineHarness(temp.newFolder("failing"), key = key)
        failing.transport.enqueueFailure(
            UpdateEndpoints.RELEASES_API_URL,
            IOException("offline"),
        )
        assertEquals(
            UpdateBackgroundOutcome.FAILED,
            UpdateBackgroundEngineAdapter(failing.coordinator).runBackgroundUpdate(
                request(UpdateBackgroundMode.CHECK_NOTIFY),
            ),
        )
        assertFalse(
            failing.coordinator.state.value.checkStatus == UpdateCheckStatus.UP_TO_DATE,
        )
        assertTrue(failing.gatewayCalls.isEmpty())
    }

    @Test
    fun autoDownloadUnmeteredRequiresVerificationAndNeverInstalls() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("auto"), key = key)
        val artifact = h.makeArtifact(apk = ByteArray(30_000) { (it % 200).toByte() })
        h.archiveSnapshot = artifact.snapshot()
        h.enqueueCheck(artifact)
        h.enqueueDownload(artifact)
        val adapter = UpdateBackgroundEngineAdapter(h.coordinator)
        val size = artifact.apk.size.toLong()
        val outcome = adapter.runBackgroundUpdate(
            request(
                mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
                connectivity = UpdateBackgroundConnectivity.UNMETERED,
                usableBytes = size + 1024L,
                reserve = 0L,
            ),
        )
        assertEquals(UpdateBackgroundOutcome.DOWNLOADED, outcome)
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        assertTrue(h.artifactFile(artifact).isFile)
        assertTrue(h.gatewayCalls.isEmpty())
        assertTrue(h.coordinator.state.value.installState is UpdateInstallState.Idle)
        assertEquals(
            1,
            h.transport.requestUrls().count { it == UpdateEndpoints.apkUrl("1.1.0") },
        )
        assertFalse(h.transport.requestUrls().any { it.contains("install") })

        val hookRejected = EngineHarness(temp.newFolder("auto-rejected"), key = key)
        val badArtifact = hookRejected.makeArtifact(apk = ByteArray(1000) { 3 })
        hookRejected.archiveSnapshot = badArtifact.snapshot(versionCode = 99L)
        hookRejected.enqueueCheck(badArtifact)
        hookRejected.enqueueDownload(badArtifact)
        assertEquals(
            UpdateBackgroundOutcome.FAILED,
            UpdateBackgroundEngineAdapter(hookRejected.coordinator).runBackgroundUpdate(
                request(
                    mode = UpdateBackgroundMode.CHECK_AUTO_DOWNLOAD,
                    connectivity = UpdateBackgroundConnectivity.UNMETERED,
                    usableBytes = badArtifact.apk.size.toLong() + 1024L,
                    reserve = 0L,
                ),
            ),
        )
        assertFalse(hookRejected.artifactFile(badArtifact).exists())
        assertEquals(
            UpdateDownloadState.Failed(
                "1.1.0",
                UpdateEngineError.ApkRejected(InstallRejection.APK_VERSION_CODE_MISMATCH),
            ),
            hookRejected.coordinator.state.value.downloadState,
        )
        assertTrue(hookRejected.gatewayCalls.isEmpty())
    }

    @Test
    fun deduplicatesAgainstActiveManualCheckAndReportsCancellation() {
        val executor = QueuedExecutor()
        val h = EngineHarness(temp.newFolder("dedupe"), defaultExecutor = executor)
        executor.runAll()
        val artifact = h.makeArtifact()
        h.enqueueCheck(artifact)
        assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        val adapter = UpdateBackgroundEngineAdapter(h.coordinator)
        assertEquals(
            UpdateBackgroundOutcome.ALREADY_IN_PROGRESS,
            adapter.runBackgroundUpdate(request(UpdateBackgroundMode.CHECK_NOTIFY)),
        )
        executor.runAll()
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)

        val cancelledHarness = EngineHarness(temp.newFolder("cancel"))
        val cancelArtifact = cancelledHarness.makeArtifact()
        val flag = AtomicBoolean(true)
        assertEquals(
            UpdateBackgroundOutcome.CANCELLED,
            UpdateBackgroundEngineAdapter(cancelledHarness.coordinator).runBackgroundUpdate(
                request(
                    mode = UpdateBackgroundMode.CHECK_NOTIFY,
                    cancellation = UpdateCancellation { flag.get() },
                ),
            ),
        )
        assertTrue(cancelledHarness.transport.requestUrls().isEmpty())

        // Cancellation during a check request returns CANCELLED, not up-to-date.
        val during = EngineHarness(temp.newFolder("cancel-during"))
        val duringArtifact = during.makeArtifact()
        val duringFlag = AtomicBoolean(false)
        val feed = releasesJson(TestRelease("tv-v${duringArtifact.versionName}"))
        during.transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            FakeResponseSpec(
                body = feed,
                streamFactory = {
                    object : InputStream() {
                        private var pos = 0
                        override fun read(): Int {
                            if (pos >= feed.size) return -1
                            val value = feed[pos++].toInt() and 0xFF
                            duringFlag.set(true)
                            return value
                        }

                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            if (pos >= feed.size) return -1
                            val count = minOf(length, 4, feed.size - pos)
                            System.arraycopy(feed, pos, bytes, offset, count)
                            pos += count
                            duringFlag.set(true)
                            return count
                        }
                    }
                },
            ),
        )
        during.transport.enqueue(
            UpdateEndpoints.metadataUrl(duringArtifact.versionName),
            FakeResponseSpec(body = duringArtifact.signedMetadata.metadataBytes()),
        )
        during.transport.enqueue(
            UpdateEndpoints.signatureUrl(duringArtifact.versionName),
            FakeResponseSpec(body = duringArtifact.signedMetadata.signatureBytes()),
        )
        assertEquals(
            UpdateBackgroundOutcome.CANCELLED,
            UpdateBackgroundEngineAdapter(during.coordinator).runBackgroundUpdate(
                request(
                    mode = UpdateBackgroundMode.CHECK_NOTIFY,
                    cancellation = UpdateCancellation { duringFlag.get() },
                ),
            ),
        )
        assertFalse(during.coordinator.state.value.checkStatus == UpdateCheckStatus.UP_TO_DATE)
        assertTrue(during.gatewayCalls.isEmpty())
    }
}
