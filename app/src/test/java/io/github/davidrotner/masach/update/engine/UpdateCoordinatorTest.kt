package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.FakeUpdateTransport
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.download.TestRelease
import io.github.davidrotner.masach.update.download.releasesJson
import io.github.davidrotner.masach.update.install.InstallFailure
import io.github.davidrotner.masach.update.install.InstallRejection
import io.github.davidrotner.masach.update.install.InstallStartOutcome
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.install.UpdateInstallOutcome
import io.github.davidrotner.masach.update.install.UpdateInstallPolicy
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.UpdateVerificationTestFixtures as VF
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.time.Instant

class UpdateCoordinatorTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun EngineHarness.checkAvailable(
        artifact: EngineReleaseArtifact,
        notes: String? = null,
    ): UpdateState {
        enqueueCheck(artifact, notes)
        val result = coordinator.checkNow()
        assertTrue("expected Accepted, got $result", result is UpdateCommandResult.Accepted)
        return coordinator.state.value
    }

    private fun EngineHarness.downloadCompleted(artifact: EngineReleaseArtifact) {
        archiveSnapshot = artifact.snapshot()
        enqueueDownload(artifact)
        val result = coordinator.downloadUpdate()
        assertTrue("expected Accepted, got $result", result is UpdateCommandResult.Accepted)
        val state = coordinator.state.value
        assertTrue("expected Completed, got ${state.downloadState}", state.downloadState is UpdateDownloadState.Completed)
    }

    @Test
    fun defaultModeIsManualAndAllThreeModesPersistAcrossRestart() {
        val root = temp.newFolder("modes")
        val h = EngineHarness(root)
        val initial = h.coordinator.state.value
        assertTrue(initial.initialized)
        assertEquals(UpdateMode.MANUAL, initial.mode)
        assertTrue(initial.trustAnchorConfigured)
        assertEquals(UpdateMode.MANUAL, h.store.stored.mode)

        val events = h.collectEvents {
            assertTrue(h.coordinator.setMode(UpdateMode.CHECK_AND_NOTIFY) is UpdateCommandResult.Accepted)
        }
        assertEquals(
            listOf(
                UpdateEvent.ModeChanged(
                    UpdateCommandOrigin.TV_LOCAL,
                    UpdateMode.MANUAL,
                    UpdateMode.CHECK_AND_NOTIFY,
                ),
            ),
            events,
        )
        assertEquals(UpdateMode.CHECK_AND_NOTIFY, h.store.stored.mode)
        assertEquals(UpdateMode.CHECK_AND_NOTIFY, h.coordinator.state.value.mode)

        val unchangedEvents = h.collectEvents {
            assertTrue(h.coordinator.setMode(UpdateMode.CHECK_AND_NOTIFY) is UpdateCommandResult.Accepted)
        }
        assertEquals(emptyList<UpdateEvent>(), unchangedEvents)

        assertTrue(
            h.coordinator.setMode(UpdateMode.AUTO_DOWNLOAD, UpdateCommandOrigin.OWNER_PHONE) is
                UpdateCommandResult.Accepted,
        )
        assertEquals(UpdateMode.AUTO_DOWNLOAD, h.store.stored.mode)

        assertTrue(
            h.coordinator.setMode(UpdateMode.MANUAL, UpdateCommandOrigin.AUTOMATIC_SCHEDULER) is
                UpdateCommandResult.Rejected,
        )
        val schedulerReject = h.coordinator.setMode(
            UpdateMode.CHECK_AND_NOTIFY,
            UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
        ) as UpdateCommandResult.Rejected
        assertEquals(
            UpdateCommandRejection.NotAuthorizedForOrigin(
                UpdateOperationKind.SET_MODE,
                UpdateCommandOrigin.AUTOMATIC_SCHEDULER,
            ),
            schedulerReject.rejection,
        )

        h.store.failWrites = true
        val failedWrite = h.coordinator.setMode(UpdateMode.MANUAL)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.PersistenceFailed),
            failedWrite,
        )
        assertEquals(UpdateMode.AUTO_DOWNLOAD, h.coordinator.state.value.mode)
        assertEquals(UpdateMode.AUTO_DOWNLOAD, h.store.stored.mode)
        h.store.failWrites = false

        val restarted = EngineHarness(
            temp.newFolder("modes-restart"),
            key = h.key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = FakeUpdateTransport(),
        )
        assertEquals(UpdateMode.AUTO_DOWNLOAD, restarted.coordinator.state.value.mode)
    }

    @Test
    fun checkAvailableExposesVerifiedMetadataNotesLastSuccessAndEvents() {
        val h = EngineHarness(temp.newFolder())
        val artifact = h.makeArtifact()
        val events = h.collectEvents {
            h.enqueueCheck(artifact, "הערות עדכון")
            assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        }
        val state = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        assertNull(state.lastError)
        assertNull(state.lastFailedOperation)
        assertEquals(ENGINE_FIXED_NOW, state.lastSuccessfulCheckAtEpochSeconds)
        assertEquals(1L, state.installedVersionCode)
        assertEquals("1.0.0", state.installedVersionName)
        assertTrue(state.installedIdentitySupported)
        val available = state.availableUpdate
        assertNotNull(available)
        assertEquals(2, available!!.versionCode)
        assertEquals("1.1.0", available.versionName)
        assertEquals(artifact.apk.size.toLong(), available.sizeBytes)
        assertEquals(28, available.minApi)
        assertEquals(artifact.sha256, available.sha256)
        assertEquals(ENGINE_FUTURE_EXPIRY, available.expiresAt)
        assertEquals("הערות עדכון", available.releaseNotes)
        assertEquals(UpdateDownloadState.None, state.downloadState)
        assertNull(state.activeOperation)

        assertEquals(
            listOf(
                UpdateEndpoints.RELEASES_API_URL,
                UpdateEndpoints.metadataUrl("1.1.0"),
                UpdateEndpoints.signatureUrl("1.1.0"),
            ),
            h.transport.requestUrls(),
        )
        assertEquals(ENGINE_FIXED_NOW, h.store.stored.lastSuccessfulCheckAtEpochSeconds)
        assertEquals("הערות עדכון", h.store.stored.releaseNotes)
        assertArrayEquals(
            artifact.signedMetadata.metadataBytes(),
            h.store.stored.metadataBytes,
        )
        assertArrayEquals(
            artifact.signedMetadata.signatureBytes(),
            h.store.stored.signatureBytes,
        )
        assertTrue(events.any { it is UpdateEvent.CheckStarted })
        val finished = events.filterIsInstance<UpdateEvent.CheckFinished>().single()
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, finished.status)
        assertEquals("1.1.0", finished.versionName)
        assertEquals(2, finished.versionCode)
        assertFalse(finished.cancelled)
        assertNull(finished.error)
    }

    @Test
    fun checkCurrentIsUpToDateOnlyWithMatchingVersionNameAndInstalledArtifactHash() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("current"), key = key)
        val artifact = h.makeArtifact(versionName = "1.1.0", versionCode = 2)
        h.installVersion(2L, "1.1.0", artifact.sha256)
        h.enqueueCheck(artifact)
        assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        val current = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.UP_TO_DATE, current.checkStatus)
        assertNull(current.availableUpdate)
        assertEquals(ENGINE_FIXED_NOW, current.lastSuccessfulCheckAtEpochSeconds)
        assertNull(current.lastError)
        assertNotNull(h.store.stored.metadataBytes)
        assertNotNull(h.store.stored.signatureBytes)

        val wrongHash = EngineHarness(temp.newFolder("wrong-hash"), key = key)
        wrongHash.installVersion(2L, "1.1.0", "b".repeat(64))
        wrongHash.enqueueCheck(artifact)
        assertTrue(wrongHash.coordinator.checkNow() is UpdateCommandResult.Accepted)
        val failed = wrongHash.coordinator.state.value
        assertEquals(UpdateCheckStatus.FAILED, failed.checkStatus)
        assertNull(failed.availableUpdate)
        assertEquals(
            UpdateEngineError.VerificationRejected(
                UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
            ),
            failed.lastError,
        )
        assertNull(failed.lastSuccessfulCheckAtEpochSeconds)
    }

    @Test
    fun checkFailureIsTruthfulAndRetryUsesVerifiedResponse() {
        val h = EngineHarness(temp.newFolder())
        val artifact = h.makeArtifact()
        h.transport.enqueueFailure(
            UpdateEndpoints.RELEASES_API_URL,
            IOException("offline"),
        )
        val failureEvents = h.collectEvents {
            assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        }
        val failed = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.FAILED, failed.checkStatus)
        assertNull(failed.availableUpdate)
        assertNull(failed.lastSuccessfulCheckAtEpochSeconds)
        assertEquals(UpdateEngineError.Offline(timeout = false), failed.lastError)
        assertEquals(UpdateOperationKind.CHECK, failed.lastFailedOperation)
        val failureEvent = failureEvents.filterIsInstance<UpdateEvent.CheckFinished>().single()
        assertEquals(UpdateCheckStatus.FAILED, failureEvent.status)
        assertEquals(UpdateEngineError.Offline(false), failureEvent.error)

        val retryEvents = h.collectEvents {
            h.enqueueCheck(artifact)
            assertTrue(h.coordinator.retryLastOperation() is UpdateCommandResult.Accepted)
        }
        val recovered = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, recovered.checkStatus)
        assertNull(recovered.lastError)
        assertNull(recovered.lastFailedOperation)
        assertEquals(ENGINE_FIXED_NOW, recovered.lastSuccessfulCheckAtEpochSeconds)
        assertTrue(retryEvents.any { it is UpdateEvent.CheckFinished && it.status == UpdateCheckStatus.UPDATE_AVAILABLE })
    }

    @Test
    fun malformedNoStableReleaseAndExpiredMetadataAreRejectedNeverUpToDate() {
        val key = VF.ephemeralKey()
        val malformed = EngineHarness(temp.newFolder("malformed"), key = key)
        malformed.transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            io.github.davidrotner.masach.update.download.FakeResponseSpec(body = "{bad".toByteArray()),
        )
        assertTrue(malformed.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateEngineError.MalformedReleaseList,
            malformed.coordinator.state.value.lastError,
        )
        assertEquals(UpdateCheckStatus.FAILED, malformed.coordinator.state.value.checkStatus)
        assertNull(malformed.coordinator.state.value.availableUpdate)

        val noStable = EngineHarness(temp.newFolder("no-stable"), key = key)
        noStable.transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            io.github.davidrotner.masach.update.download.FakeResponseSpec(
                body = releasesJson(TestRelease("hub-v1.1.0"), TestRelease("tv-v1.1.0-beta.1")),
            ),
        )
        assertTrue(noStable.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateEngineError.NoStableTvRelease(2),
            noStable.coordinator.state.value.lastError,
        )
        assertEquals(UpdateCheckStatus.FAILED, noStable.coordinator.state.value.checkStatus)

        val expired = EngineHarness(temp.newFolder("expired"), key = key)
        val artifact = expired.makeArtifact(expiresAt = "2026-12-15T00:00:00Z")
        expired.enqueueCheck(artifact)
        assertTrue(expired.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
            expired.coordinator.state.value.lastError,
        )
        assertEquals(UpdateCheckStatus.FAILED, expired.coordinator.state.value.checkStatus)
        assertNull(expired.coordinator.state.value.availableUpdate)
        assertNull(expired.coordinator.state.value.lastSuccessfulCheckAtEpochSeconds)
    }

    @Test
    fun missingTrustAnchorUnsupportedIdentityAndMissingArtifactHashFailClosedWithoutNetwork() {
        val key = VF.ephemeralKey()
        val noAnchor = EngineHarness(temp.newFolder("no-anchor"), key = key, trustAnchor = null)
        assertFalse(noAnchor.coordinator.state.value.trustAnchorConfigured)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.TrustAnchorUnavailable),
            noAnchor.coordinator.checkNow(),
        )
        assertEquals(UpdateCheckStatus.FAILED, noAnchor.coordinator.state.value.checkStatus)
        assertEquals(
            UpdateEngineError.MissingTrustAnchor,
            noAnchor.coordinator.state.value.lastError,
        )
        assertTrue(noAnchor.transport.requestUrls().isEmpty())

        val debug = EngineHarness(temp.newFolder("debug"), key = key)
        debug.installVersion(
            versionCode = 1L,
            versionName = "1.0.0",
            packageName = "io.github.davidrotner.masach.debug",
        )
        assertTrue(debug.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateEngineError.InstalledIdentityRejected(
                InstallRejection.INSTALLED_PACKAGE_MISMATCH,
            ),
            debug.coordinator.state.value.lastError,
        )
        assertTrue(debug.transport.requestUrls().isEmpty())

        val noHash = EngineHarness(temp.newFolder("no-hash"), key = key)
        noHash.installedUpdateIdentity = null
        assertTrue(noHash.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateEngineError.InstalledArtifactUnavailable,
            noHash.coordinator.state.value.lastError,
        )
        assertTrue(noHash.transport.requestUrls().isEmpty())

        val badApi = EngineHarness(temp.newFolder("bad-api"), key = key, deviceApi = 27)
        assertEquals(
            UpdateCommandResult.Rejected(
                UpdateCommandRejection.UnsupportedDeviceApi(27),
            ),
            badApi.coordinator.checkNow(),
        )
        assertEquals(
            UpdateEngineError.UnsupportedDeviceApi(27),
            badApi.coordinator.state.value.lastError,
        )
        assertTrue(badApi.transport.requestUrls().isEmpty())
    }

    @Test
    fun downloadUsesRealValidatorOnPrivateStagingThenPromotesAndReportsProgress() {
        val h = EngineHarness(temp.newFolder())
        val apk = ByteArray(200_000) { (it % 251).toByte() }
        val artifact = h.makeArtifact(apk = apk)
        h.archiveSnapshot = artifact.snapshot()
        h.checkAvailable(artifact, "notes")
        h.enqueueDownload(artifact)
        val events = h.collectEvents {
            assertTrue(h.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        }
        val state = h.coordinator.state.value
        val completed = state.downloadState as UpdateDownloadState.Completed
        assertEquals("1.1.0", completed.versionName)
        assertEquals(2, completed.versionCode)
        assertEquals(apk.size.toLong(), completed.sizeBytes)
        assertEquals(artifact.sha256, completed.sha256)
        assertNull(state.lastError)
        assertNull(state.lastFailedOperation)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        val finalFile = h.artifactFile(artifact)
        assertTrue(finalFile.isFile)
        assertArrayEquals(apk, finalFile.readBytes())
        assertEquals(UpdateEndpoints.apkUrl("1.1.0"), h.transport.requestUrls().last())
        assertEquals(1, h.fileSystem.atomicMoves.size)
        assertEquals(finalFile, h.fileSystem.atomicMoves.single().second)

        val inspectedTemp = h.inspectedApkFiles.firstOrNull {
            it.parentFile == h.downloadsDir &&
                it.name.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX) &&
                it.name.endsWith(UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX)
        }
        assertNotNull("hook must inspect private .staging.apk via real validator", inspectedTemp)
        assertTrue(
            h.inspectedApkFiles.any { it.name.startsWith(UpdateInstallPolicy.STAGING_PREFIX) },
        )
        val leftovers = h.downloadsDir.listFiles().orEmpty().filter {
            it.name.startsWith(".masach-install-") ||
                it.name.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX)
        }
        assertEquals(emptyList<File>(), leftovers)

        val started = events.filterIsInstance<UpdateEvent.DownloadStarted>().single()
        assertEquals("1.1.0", started.versionName)
        assertEquals(apk.size.toLong(), started.sizeBytes)
        val progress = events.filterIsInstance<UpdateEvent.DownloadProgress>()
        assertTrue("expected progress events", progress.isNotEmpty())
        var previous = -1L
        for (event in progress) {
            assertTrue(event.bytesDownloaded > previous)
            assertTrue(event.bytesDownloaded in 1..apk.size.toLong())
            assertEquals(apk.size.toLong(), event.totalBytes)
            previous = event.bytesDownloaded
        }
        assertEquals(apk.size.toLong(), previous)
        val finished = events.filterIsInstance<UpdateEvent.DownloadFinished>().single()
        assertTrue(finished.completed)
        assertFalse(finished.cancelled)
        assertNull(finished.error)
    }

    @Test
    fun mandatoryDownloadHookRejectsWrongArchiveVersionAndWrongSignerWithTypedReason() {
        val key = VF.ephemeralKey()
        val wrongVersion = EngineHarness(temp.newFolder("wrong-version"), key = key)
        val artifact = wrongVersion.makeArtifact()
        wrongVersion.checkAvailable(artifact)
        wrongVersion.archiveSnapshot = artifact.snapshot(versionCode = 99L)
        wrongVersion.enqueueDownload(artifact)
        assertTrue(wrongVersion.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        val wrongVersionState = wrongVersion.coordinator.state.value
        assertEquals(
            UpdateDownloadState.Failed(
                "1.1.0",
                UpdateEngineError.ApkRejected(InstallRejection.APK_VERSION_CODE_MISMATCH),
            ),
            wrongVersionState.downloadState,
        )
        assertFalse(wrongVersion.artifactFile(artifact).exists())
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, wrongVersionState.checkStatus)
        assertNotNull(wrongVersionState.availableUpdate)
        assertTrue(wrongVersion.inspectedApkFiles.any { it.name.endsWith(".staging.apk") })
        assertEquals(
            emptyList<File>(),
            wrongVersion.downloadsDir.listFiles().orEmpty().filter {
                it.name.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX)
            },
        )

        val wrongSigner = EngineHarness(temp.newFolder("wrong-signer"), key = key)
        wrongSigner.checkAvailable(artifact)
        wrongSigner.archiveSnapshot = artifact.snapshot(signers = listOf("c".repeat(64)))
        wrongSigner.enqueueDownload(artifact)
        assertTrue(wrongSigner.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        assertEquals(
            UpdateDownloadState.Failed(
                "1.1.0",
                UpdateEngineError.ApkRejected(InstallRejection.UNEXPECTED_SIGNER),
            ),
            wrongSigner.coordinator.state.value.downloadState,
        )
        assertFalse(wrongSigner.artifactFile(artifact).exists())
    }

    @Test
    fun downloadRejectsTamperedArtifactHashAndInsufficientSpaceThenRetrySucceeds() {
        val key = VF.ephemeralKey()
        val tampered = EngineHarness(temp.newFolder("tampered"), key = key)
        val artifact = tampered.makeArtifact(apk = ByteArray(4096) { 7 })
        tampered.checkAvailable(artifact)
        tampered.archiveSnapshot = artifact.snapshot()
        val badBody = artifact.apk.copyOf().also { it[0] = (it[0] + 1).toByte() }
        tampered.enqueueDownload(
            artifact,
            body = badBody,
            contentLength = artifact.apk.size.toLong(),
        )
        assertTrue(tampered.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        val failed = tampered.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, failed.checkStatus)
        val downloadError = (failed.downloadState as UpdateDownloadState.Failed).error
        assertEquals(
            UpdateEngineError.Sha256Mismatch(artifact.sha256, sha256Hex(badBody)),
            downloadError,
        )
        assertFalse(tampered.artifactFile(artifact).exists())

        val space = EngineHarness(temp.newFolder("space"), key = key)
        val smallArtifact = space.makeArtifact(apk = ByteArray(1000) { 3 })
        space.checkAvailable(smallArtifact)
        space.archiveSnapshot = smallArtifact.snapshot()
        space.fileSystem.availableSpace = 0L
        space.enqueueDownload(smallArtifact)
        assertTrue(space.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        val spacing = space.coordinator.state.value
        val expectedRequired = smallArtifact.apk.size.toLong() +
            io.github.davidrotner.masach.update.download.UpdateDownloadConfig
                .DEFAULT_FREE_SPACE_RESERVE_BYTES
        assertEquals(
            UpdateDownloadState.Failed(
                "1.1.0",
                UpdateEngineError.InsufficientSpace(expectedRequired, 0L),
            ),
            spacing.downloadState,
        )
        assertEquals(UpdateOperationKind.DOWNLOAD, spacing.lastFailedOperation)

        space.fileSystem.availableSpace = Long.MAX_VALUE
        space.enqueueDownload(smallArtifact)
        assertTrue(space.coordinator.retryLastOperation() is UpdateCommandResult.Accepted)
        assertTrue(space.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        assertTrue(space.artifactFile(smallArtifact).isFile)
    }

    @Test
    fun concurrentCommandsDeduplicateAndConflictAcrossOperations() {
        val executor = QueuedExecutor()
        val h = EngineHarness(temp.newFolder(), defaultExecutor = executor)
        assertFalse(h.coordinator.state.value.initialized)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NotInitialized),
            h.coordinator.checkNow(),
        )
        executor.runAll()
        assertTrue(h.coordinator.state.value.initialized)

        val artifact = h.makeArtifact(apk = ByteArray(10_000) { 5 })
        h.enqueueCheck(artifact)
        val firstCheck = h.coordinator.checkNow() as UpdateCommandResult.Accepted
        val secondCheck = h.coordinator.checkNow() as UpdateCommandResult.Deduplicated
        assertEquals(firstCheck.operationId, secondCheck.operationId)
        assertEquals(UpdateOperationKind.CHECK, secondCheck.kind)
        assertTrue(h.transport.requests.isEmpty())
        executor.runAll()
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)
        assertEquals(3, h.transport.requestUrls().size)

        h.archiveSnapshot = artifact.snapshot()
        h.enqueueDownload(artifact)
        val firstDownload = h.coordinator.downloadUpdate() as UpdateCommandResult.Accepted
        val secondDownload = h.coordinator.downloadUpdate() as UpdateCommandResult.Deduplicated
        assertEquals(firstDownload.operationId, secondDownload.operationId)
        assertEquals(UpdateOperationKind.DOWNLOAD, secondDownload.kind)
        val busyCheck = h.coordinator.checkNow() as UpdateCommandResult.Rejected
        assertEquals(
            UpdateCommandRejection.OperationInProgress(
                UpdateOperationKind.DOWNLOAD,
                firstDownload.operationId,
            ),
            busyCheck.rejection,
        )
        val busyDelete = h.coordinator.deleteDownload() as UpdateCommandResult.Rejected
        assertEquals(
            UpdateCommandRejection.OperationInProgress(
                UpdateOperationKind.DOWNLOAD,
                firstDownload.operationId,
            ),
            busyDelete.rejection,
        )
        executor.runAll()
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        assertEquals(
            1,
            h.transport.requestUrls().count { it == UpdateEndpoints.apkUrl("1.1.0") },
        )
    }

    @Test
    fun cancelDownloadCleansTemporaryFilePreservesExistingArtifactAndAllowsRetry() {
        val h = EngineHarness(temp.newFolder())
        val apk = ByteArray(100_000) { (it % 253).toByte() }
        val artifact = h.makeArtifact(apk = apk)
        h.archiveSnapshot = artifact.snapshot()
        h.checkAvailable(artifact)
        val existingBytes = "existing-user-file".toByteArray()
        h.artifactFile(artifact).writeBytes(existingBytes)

        h.enqueueDownload(
            artifact,
            streamFactory = {
                object : InputStream() {
                    private var pos = 0
                    private var cancelSent = false
                    override fun read(): Int {
                        val value = if (pos >= apk.size) -1 else apk[pos++].toInt() and 0xFF
                        sendCancelOnce()
                        return value
                    }

                    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                        if (pos >= apk.size) return -1
                        val count = minOf(length, 4096, apk.size - pos)
                        System.arraycopy(apk, pos, bytes, offset, count)
                        pos += count
                        sendCancelOnce()
                        return count
                    }

                    private fun sendCancelOnce() {
                        if (!cancelSent) {
                            cancelSent = true
                            assertTrue(
                                h.coordinator.cancelActiveOperation() is UpdateCommandResult.Accepted,
                            )
                        }
                    }
                }
            },
        )
        val events = h.collectEvents {
            assertTrue(h.coordinator.downloadUpdate() is UpdateCommandResult.Accepted)
        }
        val cancelled = h.coordinator.state.value
        assertEquals(UpdateDownloadState.Cancelled("1.1.0"), cancelled.downloadState)
        assertEquals(UpdateEngineError.Cancelled, cancelled.lastError)
        assertEquals(UpdateOperationKind.DOWNLOAD, cancelled.lastFailedOperation)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, cancelled.checkStatus)
        assertTrue(cancelled.availableUpdate != null)
        assertArrayEquals(existingBytes, h.artifactFile(artifact).readBytes())
        assertEquals(
            emptyList<File>(),
            h.downloadsDir.listFiles().orEmpty().filter {
                it.name.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX)
            },
        )
        val finished = events.filterIsInstance<UpdateEvent.DownloadFinished>().single()
        assertTrue(finished.cancelled)
        assertFalse(finished.completed)
        assertEquals(UpdateEngineError.Cancelled, finished.error)

        h.enqueueDownload(artifact)
        assertTrue(h.coordinator.retryLastOperation() is UpdateCommandResult.Accepted)
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        assertArrayEquals(apk, h.artifactFile(artifact).readBytes())
    }

    @Test
    fun deleteDownloadRemovesOnlyOwnedApkAndStaleTempFiles() {
        val h = EngineHarness(temp.newFolder())
        val artifact = h.makeArtifact()
        h.checkAvailable(artifact)
        h.downloadCompleted(artifact)
        val keep = File(h.downloadsDir, "keep.txt").apply { writeText("keep") }
        val staleTemp = File(
            h.downloadsDir,
            UpdateEndpoints.DOWNLOAD_TEMP_PREFIX + "stale" + UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX,
        ).apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val events = h.collectEvents {
            assertTrue(h.coordinator.deleteDownload() is UpdateCommandResult.Accepted)
        }
        assertFalse(h.artifactFile(artifact).exists())
        assertFalse(staleTemp.exists())
        assertTrue(keep.isFile)
        val state = h.coordinator.state.value
        assertEquals(UpdateDownloadState.None, state.downloadState)
        assertNotNull(state.availableUpdate)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        val deleted = events.filterIsInstance<UpdateEvent.DownloadDeleted>().single()
        assertEquals("1.1.0", deleted.versionName)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NoDownloadedUpdate),
            h.coordinator.deleteDownload(),
        )
    }

    @Test
    fun deferIsPersistedSurvivesRestartAndClearsOnNewVersion() {
        val root = temp.newFolder("defer")
        val h = EngineHarness(root)
        val artifact = h.makeArtifact()
        h.checkAvailable(artifact)
        val events = h.collectEvents {
            assertTrue(h.coordinator.deferUpdate() is UpdateCommandResult.Accepted)
        }
        assertEquals("1.1.0", h.coordinator.state.value.deferredVersionName)
        assertEquals("1.1.0", h.store.stored.deferredVersionName)
        assertEquals(
            UpdateEvent.UpdateDeferred(UpdateCommandOrigin.TV_LOCAL, "1.1.0", 2),
            events.single(),
        )
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.AlreadyDeferred),
            h.coordinator.deferUpdate(),
        )

        val restartedTransport = FakeUpdateTransport()
        val restarted = EngineHarness(
            temp.newFolder("defer-restart"),
            key = h.key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = restartedTransport,
        )
        val restored = restarted.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, restored.checkStatus)
        assertEquals("1.1.0", restored.availableUpdate?.versionName)
        assertEquals("1.1.0", restored.deferredVersionName)
        assertTrue(restartedTransport.requestUrls().isEmpty())

        restarted.archiveSnapshot = artifact.snapshot()
        restarted.enqueueCheck(
            restarted.makeArtifact(versionName = "1.2.0", versionCode = 3),
        )
        assertTrue(restarted.coordinator.checkNow() is UpdateCommandResult.Accepted)
        val newer = restarted.coordinator.state.value
        assertEquals("1.2.0", newer.availableUpdate?.versionName)
        assertNull(newer.deferredVersionName)
        assertNull(restarted.store.stored.deferredVersionName)
    }

    @Test
    fun persistedSignedBytesAreReverifiedOnRestartAndTamperedOrExpiredBytesRequireFreshCheck() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("restore"), key = key)
        val artifact = h.makeArtifact()
        h.checkAvailable(artifact, "הודעת שחרור")

        val restoredTransport = FakeUpdateTransport()
        val restored = EngineHarness(
            temp.newFolder("restore-2"),
            key = key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = restoredTransport,
        )
        val state = restored.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        assertEquals("1.1.0", state.availableUpdate?.versionName)
        assertEquals("הודעת שחרור", state.availableUpdate?.releaseNotes)
        assertEquals(ENGINE_FIXED_NOW, state.lastSuccessfulCheckAtEpochSeconds)
        assertTrue(restoredTransport.requestUrls().isEmpty())

        h.store.stored = h.store.stored.copy(
            metadataBytes = h.store.stored.metadataBytes!!.copyOf().also {
                it[1] = (it[1] + 1).toByte()
            },
        )
        val tamperedTransport = FakeUpdateTransport()
        val tampered = EngineHarness(
            temp.newFolder("restore-tampered"),
            key = key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = tamperedTransport,
        )
        val tamperedState = tampered.coordinator.state.value
        assertEquals(UpdateCheckStatus.NEEDS_CHECK, tamperedState.checkStatus)
        assertNull(tamperedState.availableUpdate)
        assertEquals(
            UpdateEngineError.VerificationRejected(UpdateRejectionReason.INVALID_SIGNATURE),
            tamperedState.lastError,
        )
        assertNull(h.store.stored.metadataBytes)
        assertNull(h.store.stored.releaseNotes)
        assertTrue(tamperedTransport.requestUrls().isEmpty())

        tampered.archiveSnapshot = artifact.snapshot()
        tampered.enqueueCheck(artifact)
        assertTrue(tampered.coordinator.checkNow() is UpdateCommandResult.Accepted)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, tampered.coordinator.state.value.checkStatus)

        val expiring = EngineHarness(
            temp.newFolder("restore-expiry-source"),
            key = key,
        )
        val expiringArtifact = expiring.makeArtifact(expiresAt = "2026-12-17T00:00:00Z")
        expiring.checkAvailable(expiringArtifact)
        val afterExpiry = Instant.parse("2026-12-18T00:00:00Z").epochSecond
        val expired = EngineHarness(
            temp.newFolder("restore-expiry"),
            key = key,
            store = expiring.store,
            fileSystem = expiring.fileSystem,
            downloadsDir = expiring.downloadsDir,
            transport = FakeUpdateTransport(),
            initialNow = afterExpiry,
        )
        val expiredState = expired.coordinator.state.value
        assertEquals(UpdateCheckStatus.NEEDS_CHECK, expiredState.checkStatus)
        assertNull(expiredState.availableUpdate)
        assertEquals(
            UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
            expiredState.lastError,
        )
    }

    @Test
    fun restartRevalidatesDownloadedFileWithRealValidatorAndRejectsTamperedFile() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("restart-download"), key = key)
        val artifact = h.makeArtifact(apk = ByteArray(20_000) { (it % 200).toByte() })
        h.checkAvailable(artifact)
        h.downloadCompleted(artifact)

        val restored = EngineHarness(
            temp.newFolder("restart-download-2"),
            key = key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = FakeUpdateTransport(),
        )
        restored.archiveSnapshot = artifact.snapshot()
        assertEquals(
            UpdateDownloadState.Completed("1.1.0", 2, artifact.apk.size.toLong(), artifact.sha256),
            restored.coordinator.state.value.downloadState,
        )
        assertTrue(restored.artifactFile(artifact).isFile)

        val tamperedBytes = artifact.apk.copyOf().also { it[0] = (it[0] + 1).toByte() }
        restored.artifactFile(artifact).writeBytes(tamperedBytes)
        val afterTamper = EngineHarness(
            temp.newFolder("restart-download-3"),
            key = key,
            store = restored.store,
            fileSystem = restored.fileSystem,
            downloadsDir = restored.downloadsDir,
            transport = FakeUpdateTransport(),
        )
        afterTamper.archiveSnapshot = artifact.snapshot()
        val state = afterTamper.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        assertEquals("1.1.0", state.availableUpdate?.versionName)
        assertEquals(UpdateDownloadState.None, state.downloadState)
        assertFalse(afterTamper.artifactFile(artifact).exists())
    }

    @Test
    fun installRequiresDownloadedUpdateAndFreshForegroundLocalApprovalThenConfirmsOnlyAfterLiveReport() {
        val h = EngineHarness(temp.newFolder())
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NoVerifiedUpdate),
            h.coordinator.approveLocalInstall(h.approval()),
        )
        val artifact = h.makeArtifact(apk = ByteArray(5000) { 9 })
        h.checkAvailable(artifact)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NoDownloadedUpdate),
            h.coordinator.approveLocalInstall(h.approval()),
        )
        h.downloadCompleted(artifact)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NotForegroundLocalApproval),
            h.coordinator.approveLocalInstall(h.approval(foreground = false)),
        )
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.NotForegroundLocalApproval),
            h.coordinator.approveLocalInstall(h.approval(explicitConfirmation = false)),
        )
        assertTrue(h.gatewayCalls.isEmpty())
        assertTrue(h.coordinator.state.value.installState is UpdateInstallState.Idle)

        val approvalEvents = h.collectEvents {
            assertTrue(h.coordinator.approveLocalInstall(h.approval()) is UpdateCommandResult.Accepted)
        }
        assertEquals(1, h.gatewayCalls.size)
        val call = h.gatewayCalls.single()
        assertEquals(h.artifactFile(artifact), call.apkFile)
        assertArrayEquals(artifact.signedMetadata.metadataBytes(), call.signedMetadata.metadataBytes())
        assertArrayEquals(artifact.signedMetadata.signatureBytes(), call.signedMetadata.signatureBytes())
        assertTrue(approvalEvents.single() is UpdateEvent.InstallStarted)
        val awaiting = h.coordinator.state.value.installState as UpdateInstallState.AwaitingSystemConfirmation
        assertEquals("request-1", awaiting.requestId)
        assertEquals("1.1.0", awaiting.versionName)
        assertEquals(2, awaiting.versionCode)
        assertFalse(awaiting.userActionPending)
        assertEquals("request-1", h.store.stored.pendingInstall?.requestId)

        val duplicate = h.coordinator.approveLocalInstall(h.approval())
        assertEquals(
            UpdateCommandResult.Deduplicated("request-1", UpdateOperationKind.INSTALL),
            duplicate,
        )
        assertEquals(1, h.gatewayCalls.size)

        h.coordinator.onInstallOutcome(
            UpdateInstallOutcome.Failed("stale-request", InstallFailure.CANCELLED),
        )
        assertTrue(
            h.coordinator.state.value.installState is UpdateInstallState.AwaitingSystemConfirmation,
        )

        h.collectEvents {
            h.coordinator.onInstallOutcome(UpdateInstallOutcome.UserActionPending("request-1"))
        }
        assertTrue(
            (h.coordinator.state.value.installState as UpdateInstallState.AwaitingSystemConfirmation)
                .userActionPending,
        )

        // Success reported by system but live installed version is still old -> fail closed.
        val unconfirmedEvents = h.collectEvents {
            h.coordinator.onInstallOutcome(
                UpdateInstallOutcome.InstalledVerified("request-1", 2L, "1.1.0", 1L),
            )
        }
        val unconfirmed = h.coordinator.state.value.installState
        assertTrue(unconfirmed is UpdateInstallState.Failed)
        assertEquals(
            UpdateEngineError.InstalledVersionNotConfirmed(2L, 1L),
            (unconfirmed as UpdateInstallState.Failed).error,
        )
        assertTrue(unconfirmedEvents.single() is UpdateEvent.InstallNotConfirmed)
        assertTrue(h.store.stored.pendingInstall == null)

        // Retry install requires a fresh explicit local approval (never automatic).
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.LocalApprovalRequired),
            h.coordinator.retryLastOperation(),
        )

        // Fresh attempt, live version confirmed.
        assertTrue(h.coordinator.approveLocalInstall(h.approval()) is UpdateCommandResult.Accepted)
        val requestId = h.store.stored.pendingInstall!!.requestId
        h.installVersion(2L, "1.1.0", artifact.sha256)
        val confirmEvents = h.collectEvents {
            h.coordinator.onInstallOutcome(
                UpdateInstallOutcome.InstalledVerified(requestId, 2L, "1.1.0", 1L),
            )
        }
        val confirmed = h.coordinator.state.value
        assertEquals(UpdateInstallState.Confirmed("1.1.0", 2L), confirmed.installState)
        assertEquals(2L, confirmed.installedVersionCode)
        assertEquals("1.1.0", confirmed.installedVersionName)
        assertEquals(UpdateCheckStatus.UP_TO_DATE, confirmed.checkStatus)
        assertNull(confirmed.availableUpdate)
        assertEquals(UpdateDownloadState.None, confirmed.downloadState)
        assertNull(h.store.stored.pendingInstall)
        assertFalse(h.artifactFile(artifact).exists())
        val confirmedEvent = confirmEvents.single() as UpdateEvent.InstallConfirmed
        assertEquals(requestId, confirmedEvent.requestId)
        assertEquals(2L, confirmedEvent.versionCode)
        assertEquals(1L, confirmedEvent.previousVersionCode)
    }

    @Test
    fun installRevalidatesExpiryInstalledVersionAndTamperedApkBeforeGateway() {
        val key = VF.ephemeralKey()

        val expiring = EngineHarness(temp.newFolder("install-expiry"), key = key)
        val expiringArtifact = expiring.makeArtifact(expiresAt = "2026-12-17T00:00:00Z")
        expiring.checkAvailable(expiringArtifact)
        expiring.downloadCompleted(expiringArtifact)
        expiring.now = Instant.parse("2026-12-18T00:00:00Z").epochSecond
        val expiredEvents = expiring.collectEvents {
            assertEquals(
                UpdateCommandResult.Rejected(UpdateCommandRejection.MetadataExpired),
                expiring.coordinator.approveLocalInstall(expiring.approval()),
            )
        }
        assertTrue(expiring.gatewayCalls.isEmpty())
        assertTrue(expiredEvents.single() is UpdateEvent.InstallApprovalRejected)
        val expiredState = expiring.coordinator.state.value
        assertEquals(UpdateCheckStatus.NEEDS_CHECK, expiredState.checkStatus)
        assertNull(expiredState.availableUpdate)
        assertEquals(
            UpdateEngineError.VerificationRejected(UpdateRejectionReason.EXPIRED),
            expiredState.lastError,
        )
        assertNull(expiring.store.stored.metadataBytes)

        val stale = EngineHarness(temp.newFolder("install-stale"), key = key)
        val staleArtifact = stale.makeArtifact()
        stale.checkAvailable(staleArtifact)
        stale.downloadCompleted(staleArtifact)
        stale.installVersion(2L, "1.1.0", staleArtifact.sha256)
        val staleResult = stale.coordinator.approveLocalInstall(stale.approval())
        assertEquals(
            UpdateCommandResult.Rejected(
                UpdateCommandRejection.InstallValidationRejected(InstallRejection.VERSION_NOT_NEWER),
            ),
            staleResult,
        )
        assertTrue(stale.gatewayCalls.isEmpty())
        assertEquals(
            UpdateCheckStatus.NEEDS_CHECK,
            stale.coordinator.state.value.checkStatus,
        )
        assertNull(stale.coordinator.state.value.availableUpdate)
        assertEquals(UpdateDownloadState.None, stale.coordinator.state.value.downloadState)
        assertFalse(stale.artifactFile(staleArtifact).exists())
        assertEquals(
            UpdateEngineError.InstallVerificationRejected(InstallRejection.VERSION_NOT_NEWER),
            stale.coordinator.state.value.lastError,
        )

        val tampered = EngineHarness(temp.newFolder("install-tamper"), key = key)
        val tamperedArtifact = tampered.makeArtifact(apk = ByteArray(4096) { 4 })
        tampered.checkAvailable(tamperedArtifact)
        tampered.downloadCompleted(tamperedArtifact)
        tampered.artifactFile(tamperedArtifact).writeBytes(ByteArray(4096) { 6 })
        val tamperResult = tampered.coordinator.approveLocalInstall(tampered.approval())
        assertEquals(
            UpdateCommandResult.Rejected(
                UpdateCommandRejection.InstallValidationRejected(InstallRejection.APK_SHA256_MISMATCH),
            ),
            tamperResult,
        )
        assertTrue(tampered.gatewayCalls.isEmpty())
        val tamperState = tampered.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, tamperState.checkStatus)
        assertNotNull(tamperState.availableUpdate)
        assertTrue(tamperState.downloadState is UpdateDownloadState.Failed)
        assertEquals(
            UpdateEngineError.InstallVerificationRejected(InstallRejection.APK_SHA256_MISMATCH),
            tamperState.lastError,
        )
        assertFalse(tampered.artifactFile(tamperedArtifact).exists())
    }

    @Test
    fun installStartRejectionAndSystemFailureDoNotReportSuccess() {
        val key = VF.ephemeralKey()
        val rejected = EngineHarness(temp.newFolder("start-rejected"), key = key)
        val artifact = rejected.makeArtifact()
        rejected.checkAvailable(artifact)
        rejected.downloadCompleted(artifact)
        rejected.gatewayOutcome = { _, _, _ ->
            InstallStartOutcome.Rejected(InstallStartRejection.INSTALL_PERMISSION_REQUIRED)
        }
        val events = rejected.collectEvents {
            assertEquals(
                UpdateCommandResult.Rejected(
                    UpdateCommandRejection.InstallStartRejected(
                        InstallStartRejection.INSTALL_PERMISSION_REQUIRED,
                    ),
                ),
                rejected.coordinator.approveLocalInstall(rejected.approval()),
            )
        }
        assertTrue(events.single() is UpdateEvent.InstallStartRejected)
        assertNull(rejected.store.stored.pendingInstall)
        val startFailed = rejected.coordinator.state.value.installState
        assertTrue(startFailed is UpdateInstallState.Failed)
        assertEquals(
            UpdateEngineError.InstallStartRejected(InstallStartRejection.INSTALL_PERMISSION_REQUIRED),
            (startFailed as UpdateInstallState.Failed).error,
        )
        assertTrue(rejected.coordinator.state.value.downloadState is UpdateDownloadState.Completed)

        val failed = EngineHarness(temp.newFolder("system-failed"), key = key)
        failed.checkAvailable(artifact)
        failed.downloadCompleted(artifact)
        assertTrue(failed.coordinator.approveLocalInstall(failed.approval()) is UpdateCommandResult.Accepted)
        val requestId = failed.store.stored.pendingInstall!!.requestId
        val failureEvents = failed.collectEvents {
            failed.coordinator.onInstallOutcome(
                UpdateInstallOutcome.Failed(requestId, InstallFailure.CANCELLED),
            )
        }
        assertTrue(failureEvents.single() is UpdateEvent.InstallFailed)
        val failedState = failed.coordinator.state.value.installState as UpdateInstallState.Failed
        assertEquals("1.1.0", failedState.versionName)
        assertEquals(UpdateEngineError.InstallFailed(InstallFailure.CANCELLED), failedState.error)
        assertNull(failed.store.stored.pendingInstall)
        assertEquals(UpdateOperationKind.INSTALL, failed.coordinator.state.value.lastFailedOperation)
        assertTrue(failed.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
    }

    @Test
    fun systemVerificationRejectionClearsStaleDownloadAndRequiresFreshCheck() {
        val h = EngineHarness(temp.newFolder())
        val artifact = h.makeArtifact()
        h.checkAvailable(artifact)
        h.downloadCompleted(artifact)
        assertTrue(h.coordinator.approveLocalInstall(h.approval()) is UpdateCommandResult.Accepted)
        val requestId = h.store.stored.pendingInstall!!.requestId
        val events = h.collectEvents {
            h.coordinator.onInstallOutcome(
                UpdateInstallOutcome.VerificationRejected(
                    requestId,
                    InstallRejection.METADATA_EXPIRED,
                ),
            )
        }
        assertTrue(events.single() is UpdateEvent.InstallVerificationRejected)
        val state = h.coordinator.state.value
        assertTrue(state.installState is UpdateInstallState.Failed)
        assertEquals(
            UpdateEngineError.InstallVerificationRejected(InstallRejection.METADATA_EXPIRED),
            state.lastError,
        )
        assertEquals(UpdateCheckStatus.NEEDS_CHECK, state.checkStatus)
        assertNull(state.availableUpdate)
        assertEquals(UpdateDownloadState.None, state.downloadState)
        assertFalse(h.artifactFile(artifact).exists())
        assertNull(h.store.stored.pendingInstall)
        assertNull(h.store.stored.metadataBytes)
    }

    @Test
    fun restartConfirmsPendingInstallOnlyFromLiveInstalledVersion() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("pending"), key = key)
        val artifact = h.makeArtifact(apk = ByteArray(3000) { 2 })
        h.checkAvailable(artifact)
        h.downloadCompleted(artifact)
        assertTrue(h.coordinator.approveLocalInstall(h.approval()) is UpdateCommandResult.Accepted)
        assertEquals("request-1", h.store.stored.pendingInstall?.requestId)

        val oldVersion = EngineHarness(
            temp.newFolder("pending-old"),
            key = key,
            store = h.store,
            fileSystem = h.fileSystem,
            downloadsDir = h.downloadsDir,
            transport = FakeUpdateTransport(),
        )
        val oldState = oldVersion.coordinator.state.value
        val oldInstall = oldState.installState as UpdateInstallState.Failed
        assertEquals(
            UpdateEngineError.InstalledVersionNotConfirmed(2L, 1L),
            oldInstall.error,
        )
        assertNull(oldVersion.store.stored.pendingInstall)
        assertTrue(oldVersion.coordinator.state.value.installState !is UpdateInstallState.Confirmed)

        // Start a new pending install after the failed confirmation.
        oldVersion.archiveSnapshot = artifact.snapshot()
        assertTrue(oldVersion.coordinator.approveLocalInstall(oldVersion.approval()) is UpdateCommandResult.Accepted)
        assertEquals("request-1", oldVersion.store.stored.pendingInstall?.requestId)

        // Restart with the live installed version updated to the target version.
        val confirmed = EngineHarness(
            temp.newFolder("pending-confirmed"),
            key = key,
            store = oldVersion.store,
            fileSystem = oldVersion.fileSystem,
            downloadsDir = oldVersion.downloadsDir,
            transport = FakeUpdateTransport(),
            installedVersionCode = 2L,
            installedVersionName = "1.1.0",
            installedArtifactSha256 = artifact.sha256,
        )
        val state = confirmed.coordinator.state.value
        assertTrue(state.initialized)
        assertNull(oldVersion.store.stored.pendingInstall)
        assertEquals(
            UpdateInstallState.Confirmed("1.1.0", 2L),
            state.installState,
        )
        assertEquals(UpdateCheckStatus.UP_TO_DATE, state.checkStatus)
        assertFalse(confirmed.artifactFile(artifact).exists())
    }

    @Test
    fun originPolicyRestrictsOwnerPhoneAndAutomaticScheduler() {
        val key = VF.ephemeralKey()
        val h = EngineHarness(temp.newFolder("origin"), key = key)
        val artifact = h.makeArtifact(apk = ByteArray(1000) { 1 })
        h.archiveSnapshot = artifact.snapshot()

        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.AutomaticOperationDisabled),
            h.coordinator.checkNow(UpdateCommandOrigin.AUTOMATIC_SCHEDULER),
        )
        for (result in listOf(
            h.coordinator.deleteDownload(UpdateCommandOrigin.OWNER_PHONE),
            h.coordinator.deferUpdate(UpdateCommandOrigin.OWNER_PHONE),
            h.coordinator.cancelActiveOperation(UpdateCommandOrigin.OWNER_PHONE),
            h.coordinator.retryLastOperation(UpdateCommandOrigin.OWNER_PHONE),
        )) {
            assertTrue(result is UpdateCommandResult.Rejected)
            assertTrue(
                (result as UpdateCommandResult.Rejected).rejection
                    is UpdateCommandRejection.NotAuthorizedForOrigin,
            )
        }

        h.enqueueCheck(artifact)
        assertTrue(
            h.coordinator.checkNow(UpdateCommandOrigin.OWNER_PHONE) is UpdateCommandResult.Accepted,
        )
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)
        assertEquals(
            UpdateCommandResult.Rejected(UpdateCommandRejection.AutomaticOperationDisabled),
            h.coordinator.downloadUpdate(UpdateCommandOrigin.AUTOMATIC_SCHEDULER),
        )
        h.enqueueDownload(artifact)
        assertTrue(
            h.coordinator.downloadUpdate(UpdateCommandOrigin.OWNER_PHONE) is
                UpdateCommandResult.Accepted,
        )
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
        // Owner phone never gets an install path.
        assertTrue(
            h.coordinator.approveLocalInstall(h.approval(foreground = false)) is
                UpdateCommandResult.Rejected,
        )
        assertTrue(h.gatewayCalls.isEmpty())

        assertTrue(h.coordinator.setMode(UpdateMode.CHECK_AND_NOTIFY) is UpdateCommandResult.Accepted)
        h.archiveSnapshot = artifact.snapshot()
        h.enqueueCheck(artifact)
        assertTrue(
            h.coordinator.checkNow(UpdateCommandOrigin.AUTOMATIC_SCHEDULER) is
                UpdateCommandResult.Accepted,
        )
        assertTrue(h.coordinator.setMode(UpdateMode.AUTO_DOWNLOAD) is UpdateCommandResult.Accepted)
        h.coordinator.deleteDownload()
        h.enqueueDownload(artifact)
        assertTrue(
            h.coordinator.downloadUpdate(UpdateCommandOrigin.AUTOMATIC_SCHEDULER) is
                UpdateCommandResult.Accepted,
        )
        assertTrue(h.coordinator.state.value.downloadState is UpdateDownloadState.Completed)
    }

    @Test
    fun cancelledCheckRestoresPreviousStatusAndLaterFailureKeepsVerifiedAvailable() {
        val h = EngineHarness(temp.newFolder("check-cancel"))
        val artifact = h.makeArtifact()
        h.checkAvailable(artifact, "notes")
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)

        val feed = releasesJson(TestRelease("tv-v${artifact.versionName}"))
        h.transport.enqueue(
            UpdateEndpoints.RELEASES_API_URL,
            io.github.davidrotner.masach.update.download.FakeResponseSpec(
                body = feed,
                streamFactory = {
                    object : InputStream() {
                        private var pos = 0
                        private var cancelSent = false
                        override fun read(): Int {
                            if (pos >= feed.size) return -1
                            val value = feed[pos++].toInt() and 0xFF
                            sendCancelOnce()
                            return value
                        }

                        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
                            if (pos >= feed.size) return -1
                            val count = minOf(length, 4, feed.size - pos)
                            System.arraycopy(feed, pos, bytes, offset, count)
                            pos += count
                            sendCancelOnce()
                            return count
                        }

                        private fun sendCancelOnce() {
                            if (!cancelSent) {
                                cancelSent = true
                                assertTrue(
                                    h.coordinator.cancelActiveOperation() is UpdateCommandResult.Accepted,
                                )
                            }
                        }
                    }
                },
            ),
        )
        val cancelEvents = h.collectEvents {
            assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        }
        val afterCancel = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, afterCancel.checkStatus)
        assertEquals("1.1.0", afterCancel.availableUpdate?.versionName)
        assertEquals(ENGINE_FIXED_NOW, afterCancel.lastSuccessfulCheckAtEpochSeconds)
        assertNull(afterCancel.lastError)
        val cancelledEvent = cancelEvents.filterIsInstance<UpdateEvent.CheckFinished>().single()
        assertTrue(cancelledEvent.cancelled)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, cancelledEvent.status)

        h.transport.enqueueFailure(UpdateEndpoints.RELEASES_API_URL, IOException("offline"))
        assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        val afterFailure = h.coordinator.state.value
        assertEquals(UpdateCheckStatus.FAILED, afterFailure.checkStatus)
        assertEquals(UpdateEngineError.Offline(false), afterFailure.lastError)
        assertEquals(UpdateOperationKind.CHECK, afterFailure.lastFailedOperation)
        assertEquals("1.1.0", afterFailure.availableUpdate?.versionName)
        assertEquals(ENGINE_FIXED_NOW, afterFailure.lastSuccessfulCheckAtEpochSeconds)
        assertEquals(UpdateCheckStatus.FAILED, h.coordinator.state.value.checkStatus)
    }

    @Test
    fun modeChangeCancelsInFlightAutomaticOperation() {
        val executor = QueuedExecutor()
        val h = EngineHarness(temp.newFolder("auto-cancel"), defaultExecutor = executor)
        executor.runAll()
        val artifact = h.makeArtifact(apk = ByteArray(5000) { 8 })
        h.archiveSnapshot = artifact.snapshot()
        h.enqueueCheck(artifact)
        assertTrue(h.coordinator.checkNow() is UpdateCommandResult.Accepted)
        executor.runAll()
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, h.coordinator.state.value.checkStatus)

        assertTrue(h.coordinator.setMode(UpdateMode.AUTO_DOWNLOAD) is UpdateCommandResult.Accepted)
        h.enqueueDownload(artifact)
        assertTrue(
            h.coordinator.downloadUpdate(UpdateCommandOrigin.AUTOMATIC_SCHEDULER) is
                UpdateCommandResult.Accepted,
        )
        assertTrue(h.coordinator.setMode(UpdateMode.MANUAL) is UpdateCommandResult.Accepted)
        executor.runAll()
        val state = h.coordinator.state.value
        assertEquals(UpdateDownloadState.Cancelled("1.1.0"), state.downloadState)
        assertEquals(UpdateEngineError.Cancelled, state.lastError)
        assertEquals(UpdateCheckStatus.UPDATE_AVAILABLE, state.checkStatus)
        assertTrue(state.availableUpdate != null)
        assertFalse(h.artifactFile(artifact).exists())
        assertEquals(
            0,
            h.transport.requestUrls().count { it == UpdateEndpoints.apkUrl("1.1.0") },
        )
    }
}
