package io.github.davidrotner.masach.backup.storage

import android.content.Context
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFormat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/**
 * Android 28-34 local Storage Access Framework layer for encrypted backups.
 *
 * Callers obtain a `content://` URI from [BackupSafIntents] /
 * [BackupSafPicker] and pass it directly here:
 *
 * - [exportToNewDocument] validates the document and wallpaper, encrypts with
 *   [io.github.davidrotner.masach.backup.BackupCodec], and writes only
 *   ciphertext to a newly created document. Once the destination is opened it
 *   reports potential empty/partial/unconfirmed documents truthfully (including
 *   cancellation with zero bytes) and never deletes unknown documents.
 * - [readForPreview] performs a bounded read (including unknown sizes),
 *   authenticates/decrypts, validates schema/fields and the optional wallpaper
 *   bytes/MIME/dimensions/pixel budget, and returns a [BackupRestorePreview].
 *   It performs no apply/replace/pairing. Any failure returns no document.
 *
 * I/O, crypto and image checks run on [ioDispatcher] (IO by default). The
 * caller owns the password `CharArray`; it is never stored, logged or included
 * in errors. The selected URI is not retained and no persistable URI
 * permission is requested or taken.
 */
class BackupStorage private constructor(
    private val gateway: BackupContentGateway,
    private val imageInspector: PersonalWallpaperInspector,
    private val ioDispatcher: CoroutineDispatcher,
    private val maxFileBytes: Int,
) {
    constructor(context: Context) : this(
        gateway = AndroidBackupContentGateway(context.applicationContext.contentResolver),
        imageInspector = PersonalWallpaperInspector(AndroidWallpaperDecodeVerifier()),
        ioDispatcher = Dispatchers.IO,
        maxFileBytes = BackupFormat.MAX_FILE_BYTES,
    )

    private val engine = BackupDocumentStorageEngine(
        gateway = gateway,
        wallpaperInspector = imageInspector,
        maxFileBytes = maxFileBytes,
    )

    suspend fun readForPreview(
        contentUri: String,
        password: CharArray,
        cancellation: BackupCancellation = BackupCancellation.NONE,
    ): BackupRestoreResult = runOnIo(
        cancellation = cancellation,
        cancelled = { BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED) },
    ) { effectiveCancellation ->
        engine.readForPreview(contentUri, password, effectiveCancellation)
    }

    suspend fun exportToNewDocument(
        contentUri: String,
        document: BackupDocument,
        password: CharArray,
        cancellation: BackupCancellation = BackupCancellation.NONE,
    ): BackupExportResult = runOnIo(
        cancellation = cancellation,
        cancelled = { BackupExportResult.Failed(BackupStorageFailure.CANCELLED) },
    ) { effectiveCancellation ->
        engine.exportToNewDocument(contentUri, document, password, effectiveCancellation)
    }

    /**
     * Runs blocking work on [ioDispatcher]. NonCancellable keeps a mid-write
     * cancellation from discarding the engine's truthful partial-write count;
     * the combined token checks both the caller's token and the coroutine Job
     * between bounded chunks.
     */
    private suspend fun <T> runOnIo(
        cancellation: BackupCancellation,
        cancelled: () -> T,
        block: (BackupCancellation) -> T,
    ): T {
        val job = currentCoroutineContext()[Job]
        val effective = BackupCancellation {
            cancellation.isCancelled() || job?.isActive == false
        }
        if (effective.isCancelled()) return cancelled()
        var result: Box<T>? = null
        try {
            withContext(ioDispatcher + NonCancellable) {
                result = Box(block(effective))
            }
        } catch (_: CancellationException) {
            // If the parent Job was cancelled mid-write, the engine still
            // completed under NonCancellable and its truthful result is in
            // `result`; only synthesize CANCELLED when no result was produced.
        }
        return result?.value ?: cancelled()
    }

    private class Box<T>(val value: T)

    companion object {
        /** Convenience factory for Android; uses the application ContentResolver. */
        fun forAndroid(context: Context): BackupStorage = BackupStorage(context)

        internal fun forTesting(
            gateway: BackupContentGateway,
            imageInspector: PersonalWallpaperInspector = PersonalWallpaperInspector(),
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            maxFileBytes: Int = BackupFormat.MAX_FILE_BYTES,
        ): BackupStorage = BackupStorage(
            gateway = gateway,
            imageInspector = imageInspector,
            ioDispatcher = ioDispatcher,
            maxFileBytes = maxFileBytes,
        )
    }
}
