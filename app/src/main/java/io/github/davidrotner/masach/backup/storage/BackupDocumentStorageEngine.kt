package io.github.davidrotner.masach.backup.storage

import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.BackupFormat
import io.github.davidrotner.masach.backup.BackupFormatException
import java.io.ByteArrayOutputStream

/** Blocking, platform-independent file operations; callers run this on IO. */
internal class BackupDocumentStorageEngine(
    private val gateway: BackupContentGateway,
    private val wallpaperInspector: PersonalWallpaperInspector,
    private val maxFileBytes: Int = BackupFormat.MAX_FILE_BYTES,
) {
    fun readForPreview(
        uri: String,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupRestoreResult {
        if (cancellation.isCancelled()) {
            return BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED)
        }
        if (!BackupContentUri.isValid(uri)) {
            return BackupRestoreResult.Rejected(BackupStorageFailure.INVALID_URI)
        }
        val bytes = when (val read = readBounded(uri, cancellation)) {
            is ReadResult.Bytes -> read.bytes
            is ReadResult.Failure -> return BackupRestoreResult.Rejected(read.failure)
        }
        try {
            if (cancellation.isCancelled()) {
                return BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED)
            }
            val document = try {
                BackupCodec.decrypt(bytes, password)
            } catch (e: BackupFormatException) {
                return BackupRestoreResult.Rejected(e.failure.toStorageFailure())
            } catch (_: RuntimeException) {
                return BackupRestoreResult.Rejected(BackupStorageFailure.CRYPTO_UNAVAILABLE)
            } catch (_: OutOfMemoryError) {
                return BackupRestoreResult.Rejected(BackupStorageFailure.CRYPTO_UNAVAILABLE)
            }
            if (cancellation.isCancelled()) {
                document.profile.personalWallpaper?.fill(0)
                return BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED)
            }
            val validation = try {
                wallpaperInspector.validate(document.profile.personalWallpaper)
            } catch (_: Exception) {
                WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
            } catch (_: OutOfMemoryError) {
                WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
            }
            if (validation is WallpaperValidation.Invalid) {
                document.profile.personalWallpaper?.fill(0)
                return BackupRestoreResult.Rejected(validation.failure)
            }
            if (cancellation.isCancelled()) {
                document.profile.personalWallpaper?.fill(0)
                return BackupRestoreResult.Rejected(BackupStorageFailure.CANCELLED)
            }
            val wallpaper = when (validation) {
                WallpaperValidation.Absent -> null
                is WallpaperValidation.Valid -> validation.wallpaper
                is WallpaperValidation.Invalid -> error("handled above")
            }
            return BackupRestoreResult.Ready(
                BackupRestorePreview(
                    document = document,
                    wallpaper = wallpaper,
                ),
            )
        } finally {
            bytes.fill(0)
        }
    }

    fun exportToNewDocument(
        uri: String,
        document: BackupDocument,
        password: CharArray,
        cancellation: BackupCancellation,
    ): BackupExportResult {
        if (cancellation.isCancelled()) {
            return BackupExportResult.Failed(BackupStorageFailure.CANCELLED)
        }
        if (!BackupContentUri.isValid(uri)) {
            return BackupExportResult.Failed(BackupStorageFailure.INVALID_URI)
        }
        val validation = try {
            wallpaperInspector.validate(document.profile.personalWallpaper)
        } catch (_: Exception) {
            WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
        } catch (_: OutOfMemoryError) {
            WallpaperValidation.Invalid(BackupStorageFailure.WALLPAPER_DECODE_FAILED)
        }
        if (validation is WallpaperValidation.Invalid) {
            return BackupExportResult.Failed(validation.failure)
        }
        if (cancellation.isCancelled()) {
            return BackupExportResult.Failed(BackupStorageFailure.CANCELLED)
        }
        val encrypted = try {
            BackupCodec.encrypt(document, password)
        } catch (e: BackupFormatException) {
            return BackupExportResult.Failed(e.failure.toStorageFailure())
        } catch (_: RuntimeException) {
            return BackupExportResult.Failed(BackupStorageFailure.CRYPTO_UNAVAILABLE)
        } catch (_: OutOfMemoryError) {
            return BackupExportResult.Failed(BackupStorageFailure.CRYPTO_UNAVAILABLE)
        }
        try {
            if (encrypted.size > BackupFormat.MAX_FILE_BYTES) {
                return BackupExportResult.Failed(BackupStorageFailure.BACKUP_SIZE_UNSUPPORTED)
            }
            if (cancellation.isCancelled()) {
                return BackupExportResult.Failed(BackupStorageFailure.CANCELLED)
            }
            val handle = try {
                gateway.openWrite(uri)
            } catch (e: BackupContentException) {
                return BackupExportResult.Failed(e.failure)
            } catch (_: Exception) {
                return BackupExportResult.Failed(BackupStorageFailure.EXPORT_OPEN_FAILED)
            }

            // Once openWrite returns, SAF may already have created or truncated
            // the selected document. Even if we later write zero bytes or the
            // provider fails, the destination may contain an empty, partial or
            // unconfirmed document. Never delete it: cleanup cannot distinguish
            // a document we just created from unknown user content.
            val destinationOpened = true
            var bytesWritten = 0L
            var writeAttempted = false
            var failure: BackupStorageFailure? = null
            var closeFailed = false
            try {
                var offset = 0
                while (offset < encrypted.size) {
                    if (cancellation.isCancelled()) {
                        failure = BackupStorageFailure.CANCELLED
                        break
                    }
                    val count = minOf(WRITE_CHUNK_BYTES, encrypted.size - offset)
                    writeAttempted = true
                    try {
                        handle.output.write(encrypted, offset, count)
                    } catch (_: Exception) {
                        failure = BackupStorageFailure.EXPORT_WRITE_FAILED
                        break
                    }
                    bytesWritten += count.toLong()
                    offset += count
                }
                if (failure == null && cancellation.isCancelled()) {
                    failure = BackupStorageFailure.CANCELLED
                }
                if (failure == null) {
                    try {
                        handle.flush()
                    } catch (_: Exception) {
                        failure = BackupStorageFailure.EXPORT_WRITE_FAILED
                    }
                }
            } finally {
                try {
                    handle.close()
                } catch (_: Exception) {
                    closeFailed = true
                }
            }
            if (failure == null && closeFailed) {
                failure = BackupStorageFailure.EXPORT_WRITE_FAILED
            }
            if (failure != null) {
                return BackupExportResult.Failed(
                    failure = failure,
                    bytesWritten = bytesWritten,
                    partialWrite = destinationOpened || writeAttempted || bytesWritten > 0L,
                )
            }
            return BackupExportResult.Exported(bytesWritten.toInt())
        } finally {
            encrypted.fill(0)
        }
    }

    private fun readBounded(
        uri: String,
        cancellation: BackupCancellation,
    ): ReadResult {
        val handle = try {
            gateway.openRead(uri)
        } catch (e: BackupContentException) {
            return ReadResult.Failure(e.failure)
        } catch (_: Exception) {
            return ReadResult.Failure(BackupStorageFailure.OPEN_FAILED)
        }
        val buffer = ByteArray(READ_CHUNK_BYTES)
        var outcome: ReadResult? = null
        try {
            if (cancellation.isCancelled()) {
                outcome = ReadResult.Failure(BackupStorageFailure.CANCELLED)
                return outcome
            }
            val declared = handle.declaredSize
            if (declared != null && declared > maxFileBytes.toLong()) {
                outcome = ReadResult.Failure(BackupStorageFailure.FILE_TOO_LARGE)
                return outcome
            }
            val output = ByteArrayOutputStream()
            var total = 0L
            var zeroReads = 0
            while (true) {
                if (cancellation.isCancelled()) {
                    outcome = ReadResult.Failure(BackupStorageFailure.CANCELLED)
                    break
                }
                val count = try {
                    handle.input.read(buffer)
                } catch (_: Exception) {
                    outcome = ReadResult.Failure(BackupStorageFailure.READ_FAILED)
                    break
                }
                if (count < 0) {
                    outcome = ReadResult.Bytes(output.toByteArray())
                    break
                }
                if (count == 0) {
                    zeroReads++
                    if (zeroReads > MAX_CONSECUTIVE_ZERO_READS) {
                        outcome = ReadResult.Failure(BackupStorageFailure.READ_FAILED)
                        break
                    }
                    continue
                }
                zeroReads = 0
                total += count.toLong()
                if (total > maxFileBytes.toLong()) {
                    zeroPartial(output)
                    outcome = ReadResult.Failure(BackupStorageFailure.FILE_TOO_LARGE)
                    break
                }
                output.write(buffer, 0, count)
            }
        } finally {
            buffer.fill(0)
            val closeFailure = try {
                handle.close()
                false
            } catch (_: Exception) {
                true
            }
            if (closeFailure) {
                (outcome as? ReadResult.Bytes)?.bytes?.fill(0)
                outcome = if (outcome is ReadResult.Failure) outcome else {
                    ReadResult.Failure(BackupStorageFailure.READ_FAILED)
                }
            }
        }
        return outcome ?: ReadResult.Failure(BackupStorageFailure.READ_FAILED)
    }

    private fun zeroPartial(output: ByteArrayOutputStream) {
        runCatching { output.toByteArray().fill(0) }
    }

    private sealed interface ReadResult {
        class Bytes(val bytes: ByteArray) : ReadResult
        data class Failure(val failure: BackupStorageFailure) : ReadResult
    }

    private companion object {
        const val READ_CHUNK_BYTES = 16 * 1024
        const val WRITE_CHUNK_BYTES = 16 * 1024
        const val MAX_CONSECUTIVE_ZERO_READS = 16
    }
}

internal fun BackupFailure.toStorageFailure(): BackupStorageFailure = when (this) {
    BackupFailure.INVALID_FIELD -> BackupStorageFailure.INVALID_BACKUP_FIELD
    BackupFailure.UNSUPPORTED_SIZE -> BackupStorageFailure.BACKUP_SIZE_UNSUPPORTED
    BackupFailure.INVALID_FORMAT -> BackupStorageFailure.INVALID_BACKUP_FORMAT
    BackupFailure.UNSUPPORTED_FORMAT_VERSION -> BackupStorageFailure.UNSUPPORTED_BACKUP_VERSION
    BackupFailure.UNSUPPORTED_ALGORITHM -> BackupStorageFailure.UNSUPPORTED_BACKUP_ALGORITHM
    BackupFailure.AUTHENTICATION_FAILED -> BackupStorageFailure.AUTHENTICATION_FAILED
    BackupFailure.UNKNOWN_SCHEMA -> BackupStorageFailure.UNKNOWN_SCHEMA
    BackupFailure.UNSUPPORTED_SCHEMA_VERSION -> BackupStorageFailure.UNSUPPORTED_SCHEMA_VERSION
    BackupFailure.CRYPTO_UNAVAILABLE -> BackupStorageFailure.CRYPTO_UNAVAILABLE
}
