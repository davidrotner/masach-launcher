package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class BackupStorageTest {
    private val uri = "content://com.example.documents/document/backup"

    private fun storage(
        gateway: FakeGateway,
        inspector: PersonalWallpaperInspector = PersonalWallpaperInspector(),
        maxFileBytes: Int = BackupFormat.MAX_FILE_BYTES,
    ): BackupStorage = BackupStorage.forTesting(
        gateway = gateway,
        imageInspector = inspector,
        maxFileBytes = maxFileBytes,
    )

    private fun readRejected(result: BackupRestoreResult): BackupStorageFailure {
        assertTrue("Expected Rejected but was $result", result is BackupRestoreResult.Rejected)
        return (result as BackupRestoreResult.Rejected).failure
    }

    @Test
    fun validBackupRoundTripsThroughExportAndPreviewWithNoSideEffects() = runBlocking {
        val gateway = FakeGateway()
        val output = MemoryOutputStream()
        val stored = linkedMapOf<String, ByteArray>()
        gateway.writeHandler = { target ->
            output.onWrite = { b, off, len ->
                stored[target] = (stored[target] ?: ByteArray(0)) + b.copyOfRange(off, off + len)
            }
            FakeWriteHandle(output)
        }
        val wallpaper = pngHeaderBytes(1920, 1080)
        val document = testDocument(
            profile = testProfile(
                personalWallpaper = wallpaper,
                selection = BackupAppSelection.Selected(setOf("com.example.app")),
                order = listOf("com.example.app"),
            ),
        )
        val password = testPassword()
        val passwordCopy = password.copyOf()
        val storage = storage(gateway)

        val exported = storage.exportToNewDocument(uri, document, password)
        assertTrue(exported is BackupExportResult.Exported)
        val bytes = stored.getValue(uri)
        assertEquals(bytes.size, (exported as BackupExportResult.Exported).bytesWritten)
        assertArrayEquals(passwordCopy, password)
        assertEquals("MSCHBAK\u0000", String(bytes.copyOfRange(0, 8), Charsets.US_ASCII))
        // The written document is ciphertext only.
        assertFalse(bytes.containsSubarray("com.example.app".toByteArray()))
        assertFalse(bytes.containsSubarray("דנה".toByteArray(Charsets.UTF_8)))
        assertFalse(bytes.containsSubarray(wallpaper))

        val encryptedFile = BackupCodec.encrypt(document, password)
        gateway.readHandler = {
            FakeReadHandle(
                declaredSize = encryptedFile.size.toLong(),
                mimeType = "application/octet-stream",
                input = FailingInputStream(encryptedFile),
            )
        }
        val result = storage.readForPreview(uri, password)
        assertTrue(result is BackupRestoreResult.Ready)
        val preview = (result as BackupRestoreResult.Ready).preview
        assertEquals(document, preview.document)
        assertEquals(BackupWallpaperFormat.PNG, preview.wallpaper?.format)
        assertEquals(1920, preview.wallpaper?.width)
        assertEquals(1080, preview.wallpaper?.height)
        assertEquals(wallpaper.size, preview.wallpaper?.byteCount)
        assertArrayEquals(passwordCopy, password)
        assertFalse(result.toString().contains(uri))
    }

    @Test
    fun unknownSizeAndDeclaredBoundsAreEnforcedAndStreamIsNotOverRead() = runBlocking {
        val encrypted = ByteArray(2048) { (it * 31 and 0xFF).toByte() }
        val input = FailingInputStream(encrypted)
        val handle = FakeReadHandle(declaredSize = null, mimeType = null, input = input)
        val gateway = FakeGateway().apply {
            readHandler = { handle }
        }
        val result = storage(gateway, maxFileBytes = 1024).readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.FILE_TOO_LARGE, readRejected(result))
        assertTrue(handle.closed)
        assertTrue(input.closed)
        assertTrue(input.readCalls >= 1)

        val declaredInput = FailingInputStream(encrypted)
        val declaredHandle = FakeReadHandle(
            declaredSize = 1024L + 1L,
            mimeType = null,
            input = declaredInput,
        )
        val declaredGateway = FakeGateway().apply {
            readHandler = { declaredHandle }
        }
        val declared = storage(declaredGateway, maxFileBytes = 1024)
            .readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.FILE_TOO_LARGE, readRejected(declared))
        assertEquals(0, declaredInput.readCalls)
        assertTrue(declaredHandle.closed)
    }

    @Test
    fun defaultBoundRejectsDeclaredOversizeFile() = runBlocking {
        val input = FailingInputStream(ByteArray(64))
        val handle = FakeReadHandle(
            declaredSize = BackupFormat.MAX_FILE_BYTES.toLong() + 1L,
            mimeType = "application/octet-stream",
            input = input,
        )
        val gateway = FakeGateway().apply { readHandler = { handle } }
        val result = storage(gateway).readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.FILE_TOO_LARGE, readRejected(result))
        assertEquals(0, input.readCalls)
        assertTrue(handle.closed)
    }

    @Test
    fun actualStreamLargerThanDeclaredOrMaxIsRejected() = runBlocking {
        val data = ByteArray(4096)
        val input = FailingInputStream(data)
        val handle = FakeReadHandle(declaredSize = 10L, mimeType = null, input = input)
        val gateway = FakeGateway().apply { readHandler = { handle } }
        val result = storage(gateway, maxFileBytes = 1000).readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.FILE_TOO_LARGE, readRejected(result))
        assertTrue(input.closed)
    }

    @Test
    fun badFilesAndWrongPasswordNeverReturnPartialPreview() = runBlocking {
        val gateway = FakeGateway()
        val storage = storage(gateway)

        fun readBytes(bytes: ByteArray): BackupRestoreResult {
            gateway.readHandler = {
                FakeReadHandle(bytes.size.toLong(), "application/octet-stream", FailingInputStream(bytes))
            }
            return runBlocking { storage.readForPreview(uri, testPassword()) }
        }

        assertEquals(BackupStorageFailure.INVALID_BACKUP_FORMAT, readRejected(readBytes(ByteArray(0))))
        assertEquals(
            BackupStorageFailure.INVALID_BACKUP_FORMAT,
            readRejected(readBytes("not a backup".toByteArray())),
        )
        assertEquals(
            BackupStorageFailure.INVALID_BACKUP_FORMAT,
            readRejected(readBytes(ByteArray(48))),
        )

        val valid = BackupCodec.encrypt(testDocument(), testPassword())
        gateway.readHandler = {
            FakeReadHandle(valid.size.toLong(), "application/octet-stream", FailingInputStream(valid))
        }
        val wrong = storage.readForPreview(uri, "סיסמה-שגויה".toCharArray())
        assertEquals(BackupStorageFailure.AUTHENTICATION_FAILED, readRejected(wrong))

        val tampered = valid.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        gateway.readHandler = {
            FakeReadHandle(tampered.size.toLong(), "application/octet-stream", FailingInputStream(tampered))
        }
        assertEquals(
            BackupStorageFailure.AUTHENTICATION_FAILED,
            readRejected(storage.readForPreview(uri, testPassword())),
        )

        val unsupportedVersion = valid.copyOf().also { it[8] = 2 }
        gateway.readHandler = {
            FakeReadHandle(
                unsupportedVersion.size.toLong(),
                "application/octet-stream",
                FailingInputStream(unsupportedVersion),
            )
        }
        assertEquals(
            BackupStorageFailure.UNSUPPORTED_BACKUP_VERSION,
            readRejected(storage.readForPreview(uri, testPassword())),
        )
    }

    @Test
    fun wallpaperFailureRejectsTheWholeRestoreBeforePreview() = runBlocking {
        val gateway = FakeGateway()
        val badWallpaper = "GIF89a-not-supported".toByteArray()
        val document = testDocument(profile = testProfile(personalWallpaper = badWallpaper))
        val encrypted = BackupCodec.encrypt(document, testPassword())
        gateway.readHandler = {
            FakeReadHandle(encrypted.size.toLong(), "application/octet-stream", FailingInputStream(encrypted))
        }
        val result = storage(gateway).readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED, readRejected(result))
        assertFalse(result is BackupRestoreResult.Ready)

        // The same unsupported wallpaper is refused before opening an export target.
        val outputGateway = FakeGateway()
        val failed = storage(outputGateway).exportToNewDocument(uri, document, testPassword())
        assertTrue(failed is BackupExportResult.Failed)
        assertEquals(BackupStorageFailure.WALLPAPER_TYPE_UNSUPPORTED, (failed as BackupExportResult.Failed).failure)
        assertEquals(0L, failed.bytesWritten)
        assertFalse(failed.partialWrite)
        assertTrue(outputGateway.openedWrites.isEmpty())
    }

    @Test
    fun platformDecodeFailureRejectsWallpaper() = runBlocking {
        val gateway = FakeGateway()
        val document = testDocument(profile = testProfile(personalWallpaper = pngHeaderBytes(640, 360)))
        val encrypted = BackupCodec.encrypt(document, testPassword())
        gateway.readHandler = {
            FakeReadHandle(encrypted.size.toLong(), "application/octet-stream", FailingInputStream(encrypted))
        }
        val rejectingInspector = PersonalWallpaperInspector { _, _, _, _ -> false }
        val result = storage(gateway, inspector = rejectingInspector)
            .readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.WALLPAPER_DECODE_FAILED, readRejected(result))

        val throwingInspector = PersonalWallpaperInspector { _, _, _, _ -> throw IllegalStateException("boom") }
        assertEquals(
            BackupStorageFailure.WALLPAPER_DECODE_FAILED,
            readRejected(storage(gateway, inspector = throwingInspector).readForPreview(uri, testPassword())),
        )
    }

    @Test
    fun streamReadFailureCloseFailureAndOpenFailureAreReportedWithoutResult() = runBlocking {
        val gateway = FakeGateway()
        val storage = storage(gateway)
        val valid = BackupCodec.encrypt(testDocument(), testPassword())

        val failingInput = FailingInputStream(valid, failAfterBytes = 10)
        gateway.readHandler = {
            FakeReadHandle(valid.size.toLong(), "application/octet-stream", failingInput)
        }
        val readFail = storage.readForPreview(uri, testPassword())
        assertEquals(BackupStorageFailure.READ_FAILED, readRejected(readFail))
        assertTrue(failingInput.closed)

        val failingClose = FailingInputStream(valid, failOnClose = true)
        gateway.readHandler = {
            FakeReadHandle(valid.size.toLong(), "application/octet-stream", failingClose)
        }
        assertEquals(
            BackupStorageFailure.READ_FAILED,
            readRejected(storage.readForPreview(uri, testPassword())),
        )

        val handleClose = FailingInputStream(valid)
        val failingHandle = FakeReadHandle(valid.size.toLong(), null, handleClose, failOnClose = true)
        gateway.readHandler = { failingHandle }
        assertEquals(
            BackupStorageFailure.READ_FAILED,
            readRejected(storage.readForPreview(uri, testPassword())),
        )
        assertTrue(failingHandle.closed)

        gateway.readHandler = { throw BackupContentException(BackupStorageFailure.OPEN_FAILED) }
        assertEquals(
            BackupStorageFailure.OPEN_FAILED,
            readRejected(storage.readForPreview(uri, testPassword())),
        )
    }

    @Test
    fun cancellationBeforeReadDuringReadAndDuringExportIsTruthful() = runBlocking {
        val gateway = FakeGateway()
        val storage = storage(gateway)
        val cancelledBefore = AtomicBoolean(true)
        val result = storage.readForPreview(uri, testPassword()) { cancelledBefore.get() }
        assertEquals(BackupStorageFailure.CANCELLED, readRejected(result))
        assertTrue(gateway.openedReads.isEmpty())

        val data = ByteArray(64 * 1024) { 1 }
        val cancelled = AtomicBoolean(false)
        val input = FailingInputStream(data, onRead = { cancelled.set(true) })
        gateway.readHandler = {
            FakeReadHandle(null, null, input)
        }
        val midRead = storage.readForPreview(uri, testPassword()) { cancelled.get() }
        assertEquals(BackupStorageFailure.CANCELLED, readRejected(midRead))
        assertTrue(input.closed)
        assertEquals(1, input.readCalls)

        val exportGateway = FakeGateway()
        val output = MemoryOutputStream()
        val handle = FakeWriteHandle(output)
        exportGateway.writeHandler = { handle }
        val exportCancel = AtomicBoolean(false)
        output.onWrite = { _, _, _ -> exportCancel.set(true) }
        val exportResult = storage(exportGateway).exportToNewDocument(
            uri,
            testDocument(),
            testPassword(),
        ) { exportCancel.get() }
        assertTrue(exportResult is BackupExportResult.Failed)
        val failed = exportResult as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.CANCELLED, failed.failure)
        assertTrue(failed.bytesWritten > 0L)
        assertTrue(failed.partialWrite)
        assertTrue(handle.closed)

        // Structured coroutine cancellation also preserves partial-write truth.
        val jobGateway = FakeGateway()
        val largeDocument = testDocument(
            profile = testProfile(
                personalWallpaper = pngHeaderBytes(64, 64) + ByteArray(30_000),
            ),
        )
        val password = testPassword()
        val expectedBytes = BackupCodec.encrypt(largeDocument, password).size
        assertTrue("Fixture must span multiple write chunks", expectedBytes > 16_384)
        val jobOutput = MemoryOutputStream()
        val jobRef = AtomicReference<Job?>()
        val cancelTriggered = AtomicBoolean(false)
        jobOutput.onWrite = { _, _, _ ->
            cancelTriggered.set(true)
            jobRef.get()?.cancel()
        }
        jobGateway.writeHandler = { FakeWriteHandle(jobOutput) }
        val jobResult = CompletableDeferred<BackupExportResult>()
        val job = launch(start = CoroutineStart.LAZY) {
            jobResult.complete(
                storage(jobGateway).exportToNewDocument(uri, largeDocument, password),
            )
        }
        jobRef.set(job)
        job.start()
        val cancelledByJob = jobResult.await()
        assertTrue(job.isCancelled)
        assertTrue("Cancellation must trigger during a write", cancelTriggered.get())
        assertTrue(cancelledByJob is BackupExportResult.Failed)
        val jobFailure = cancelledByJob as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.CANCELLED, jobFailure.failure)
        assertEquals(16_384L, jobFailure.bytesWritten)
        assertEquals(16_384, jobOutput.writtenBytes)
        assertTrue("Output must be incomplete", jobFailure.bytesWritten < expectedBytes.toLong())
        assertTrue(jobFailure.partialWrite)
    }

    @Test
    fun cancellationAfterDestinationOpenedWithZeroBytesReportsPotentialEmptyDocument() = runBlocking {
        val gateway = FakeGateway()
        val output = MemoryOutputStream()
        val handle = FakeWriteHandle(output)
        val cancelled = AtomicBoolean(false)
        gateway.writeHandler = {
            // SAF CREATE_DOCUMENT may already create/truncate the document in
            // openWrite; cancellation is observed right after it returns.
            cancelled.set(true)
            handle
        }
        val result = storage(gateway).exportToNewDocument(
            uri,
            testDocument(),
            testPassword(),
        ) { cancelled.get() }

        val failed = result as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.CANCELLED, failed.failure)
        assertEquals(0L, failed.bytesWritten)
        assertTrue(gateway.openedWrites.isNotEmpty())
        assertEquals(0, output.writtenBytes)
        assertTrue(handle.closed)
        assertTrue(
            "An opened/created SAF destination may exist even with zero bytes",
            failed.partialWrite,
        )
    }

    @Test
    fun exportPartialWriteFlushAndCloseFailuresAreReportedTruthfully() = runBlocking {
        val storage = storage(FakeGateway())

        val largeDocument = testDocument(
            profile = testProfile(
                personalWallpaper = pngHeaderBytes(64, 64) + ByteArray(30_000),
            ),
        )

        fun runExport(
            failAfterBytes: Int = Int.MAX_VALUE,
            failFlush: Boolean = false,
            failClose: Boolean = false,
            outputFailClose: Boolean = false,
            document: BackupDocument = largeDocument,
        ): Pair<BackupExportResult, MemoryOutputStream> {
            val gateway = FakeGateway()
            val output = MemoryOutputStream(
                failAfterBytes = failAfterBytes,
                failOnFlush = failFlush,
                failOnClose = outputFailClose,
            )
            gateway.writeHandler = {
                FakeWriteHandle(output, failOnFlush = failFlush, failOnClose = failClose)
            }
            val result = runBlocking {
                storage(gateway).exportToNewDocument(uri, document, testPassword())
            }
            return result to output
        }

        val (partialResult, partialOutput) = runExport(failAfterBytes = 20_000)
        val partial = partialResult as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.EXPORT_WRITE_FAILED, partial.failure)
        assertEquals(16_384L, partial.bytesWritten)
        assertEquals(20_000, partialOutput.writtenBytes)
        assertTrue(partial.partialWrite)

        val (firstWriteResult, firstWriteOutput) = runExport(failAfterBytes = 0)
        val firstWrite = firstWriteResult as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.EXPORT_WRITE_FAILED, firstWrite.failure)
        assertEquals(0L, firstWrite.bytesWritten)
        assertTrue(firstWrite.partialWrite)
        assertEquals(0, firstWriteOutput.writtenBytes)

        val (flushResult, flushOutput) = runExport(failFlush = true)
        val flushFailure = flushResult as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.EXPORT_WRITE_FAILED, flushFailure.failure)
        assertEquals(flushOutput.writtenBytes.toLong(), flushFailure.bytesWritten)
        assertTrue(flushFailure.partialWrite)

        val (closeResult, closeOutput) = runExport(failClose = true)
        val closeFailure = closeResult as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.EXPORT_WRITE_FAILED, closeFailure.failure)
        assertEquals(closeOutput.writtenBytes.toLong(), closeFailure.bytesWritten)
        assertTrue(closeFailure.partialWrite)

        val (outputCloseResult, _) = runExport(outputFailClose = true)
        assertTrue(outputCloseResult is BackupExportResult.Failed)
        assertTrue((outputCloseResult as BackupExportResult.Failed).partialWrite)
    }

    @Test
    fun unrelatedDocumentsAreNeverTouchedAndValidationFailureDoesNotOpenTarget() = runBlocking {
        val unrelatedUri = "content://com.example.documents/document/unrelated"
        val documents = linkedMapOf(
            unrelatedUri to "keep me intact".toByteArray(),
            uri to ByteArray(0),
        )
        val gateway = FakeGateway()
        gateway.writeHandler = { target ->
            val output = object : java.io.OutputStream() {
                private var failed = false
                private val buf = java.io.ByteArrayOutputStream()
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failed) throw IOException("failed")
                    if (buf.size() + len > PARTIAL_LIMIT) {
                        val allowed = (PARTIAL_LIMIT - buf.size()).coerceAtLeast(0)
                        if (allowed > 0) buf.write(b, off, allowed)
                        documents[target] = buf.toByteArray()
                        failed = true
                        throw IOException("disk full")
                    }
                    buf.write(b, off, len)
                    documents[target] = buf.toByteArray()
                }
            }
            FakeWriteHandle(output)
        }
        val result = storage(gateway).exportToNewDocument(uri, testDocument(), testPassword())
        assertTrue(result is BackupExportResult.Failed)
        assertTrue((result as BackupExportResult.Failed).partialWrite)
        assertArrayEquals("keep me intact".toByteArray(), documents.getValue(unrelatedUri))
        assertEquals(PARTIAL_LIMIT, documents.getValue(uri).size)

        val untouchedUri = "content://com.example.documents/document/untouched"
        documents[untouchedUri] = "old content".toByteArray()
        val before = documents[untouchedUri]!!.copyOf()
        val gateway2 = FakeGateway()
        val invalidDocument = testDocument(profile = testProfile(nickname = " bad"))
        val failedBeforeOpen = storage(gateway2)
            .exportToNewDocument(untouchedUri, invalidDocument, testPassword())
        assertTrue(failedBeforeOpen is BackupExportResult.Failed)
        assertEquals(
            BackupStorageFailure.INVALID_BACKUP_FIELD,
            (failedBeforeOpen as BackupExportResult.Failed).failure,
        )
        assertTrue(gateway2.openedWrites.isEmpty())
        assertArrayEquals(before, documents.getValue(untouchedUri))
    }

    @Test
    fun invalidUriExportOpenFailureAndCancellationDoNotWrite() = runBlocking {
        val gateway = FakeGateway()
        val storage = storage(gateway)
        val invalidUri = "file:///sdcard/backup.msbackup"
        val invalidRead = storage.readForPreview(invalidUri, testPassword())
        assertEquals(BackupStorageFailure.INVALID_URI, readRejected(invalidRead))
        assertTrue(gateway.openedReads.isEmpty())

        val invalidExport = storage.exportToNewDocument(invalidUri, testDocument(), testPassword())
        val invalidFailed = invalidExport as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.INVALID_URI, invalidFailed.failure)
        assertEquals(0L, invalidFailed.bytesWritten)
        assertFalse(invalidFailed.partialWrite)
        assertTrue(gateway.openedWrites.isEmpty())

        gateway.writeHandler = { throw BackupContentException(BackupStorageFailure.EXPORT_OPEN_FAILED) }
        val openFailed = storage.exportToNewDocument(uri, testDocument(), testPassword())
        val openFailure = openFailed as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.EXPORT_OPEN_FAILED, openFailure.failure)
        assertEquals(0L, openFailure.bytesWritten)
        assertFalse(openFailure.partialWrite)

        val cancelledGateway = FakeGateway()
        val cancelled = storage(cancelledGateway).exportToNewDocument(
            uri,
            testDocument(),
            testPassword(),
        ) { true }
        val cancelFailure = cancelled as BackupExportResult.Failed
        assertEquals(BackupStorageFailure.CANCELLED, cancelFailure.failure)
        assertFalse(cancelFailure.partialWrite)
        assertTrue(cancelledGateway.openedWrites.isEmpty())
    }

    @Test
    fun failureOutputDoesNotLeakUriOrPassword() = runBlocking {
        val gateway = FakeGateway()
        gateway.readHandler = { throw BackupContentException(BackupStorageFailure.OPEN_FAILED) }
        val secretPassword = "סיסמה-סודית-987".toCharArray()
        val result = storage(gateway).readForPreview(uri, secretPassword)
        val text = result.toString()
        assertFalse(text.contains(uri))
        assertFalse(text.contains("סיסמה-סודית-987"))
        val exported = storage(gateway).exportToNewDocument(
            "file:///private/path",
            testDocument(),
            secretPassword,
        )
        assertFalse(exported.toString().contains("private/path"))
        assertFalse(exported.toString().contains("סיסמה-סודית-987"))
        assertNotNull(result)
    }

    @Test
    fun pickerCancellationMissingPickerAndContentOnlyResults() {
        assertEquals(BackupPickerOutcome.Cancelled, BackupPickerResults.parse(false, "content://p/d"))
        assertEquals(BackupPickerOutcome.Cancelled, BackupPickerResults.parse(false, null))
        assertEquals(
            BackupPickerOutcome.Failed(BackupPickerFailure.INVALID_URI),
            BackupPickerResults.parse(true, null),
        )
        assertEquals(
            BackupPickerOutcome.Failed(BackupPickerFailure.INVALID_URI),
            BackupPickerResults.parse(true, "file:///etc/passwd"),
        )
        assertEquals(
            BackupPickerOutcome.Failed(BackupPickerFailure.INVALID_URI),
            BackupPickerResults.parse(true, "content://user@authority/doc"),
        )
        val selected = BackupPickerResults.parse(true, "content://authority/doc")
        assertTrue(selected is BackupPickerOutcome.Selected)
        assertEquals("content://authority/doc", (selected as BackupPickerOutcome.Selected).uri)
        assertFalse(selected.toString().contains("content://"))
        assertEquals(
            BackupPickerLaunchResult.Unavailable,
            BackupSafPicker.launchPicker { throw SecurityException("blocked") },
        )
        assertEquals(
            BackupPickerLaunchResult.Launched,
            BackupSafPicker.launchPicker { },
        )
    }

    private companion object {
        const val PARTIAL_LIMIT = 80
    }

    private fun ByteArray.containsSubarray(needle: ByteArray): Boolean {
        if (needle.isEmpty()) return true
        if (needle.size > size) return false
        for (start in 0..size - needle.size) {
            var match = true
            for (index in needle.indices) {
                if (this[start + index] != needle[index]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }
}
