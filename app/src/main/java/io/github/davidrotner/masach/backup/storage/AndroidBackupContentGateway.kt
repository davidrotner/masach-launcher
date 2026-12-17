package io.github.davidrotner.masach.backup.storage

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import java.io.InputStream
import java.io.OutputStream

/**
 * ContentResolver-backed gateway for SAF `content://` documents.
 *
 * It never accepts `file://` paths, never requests persistable permissions,
 * never logs URIs, and only touches the single document URI supplied by the
 * caller.
 */
internal class AndroidBackupContentGateway(
    private val resolver: ContentResolver,
) : BackupContentGateway {

    override fun openRead(uri: String): BackupReadHandle {
        if (!BackupContentUri.isValid(uri)) {
            throw BackupContentException(BackupStorageFailure.INVALID_URI)
        }
        val parsed = Uri.parse(uri)
        val declaredSize = queryDeclaredSize(parsed)
        val mimeType = try {
            resolver.getType(parsed)
        } catch (_: Exception) {
            null
        }
        val input: InputStream = try {
            resolver.openInputStream(parsed)
        } catch (_: Exception) {
            null
        } ?: throw BackupContentException(BackupStorageFailure.OPEN_FAILED)

        return object : BackupReadHandle {
            override val declaredSize: Long? = declaredSize
            override val mimeType: String? = mimeType
            override val input: InputStream = input

            override fun close() {
                input.close()
            }
        }
    }

    override fun openWrite(uri: String): BackupWriteHandle {
        if (!BackupContentUri.isValid(uri)) {
            throw BackupContentException(BackupStorageFailure.INVALID_URI)
        }
        val parsed = Uri.parse(uri)
        val output: OutputStream = try {
            // "wt" asks the provider for a fresh/truncated write, never append.
            resolver.openOutputStream(parsed, "wt")
        } catch (_: Exception) {
            null
        } ?: throw BackupContentException(BackupStorageFailure.EXPORT_OPEN_FAILED)

        return object : BackupWriteHandle {
            override val output: OutputStream = output

            override fun flush() {
                output.flush()
            }

            override fun close() {
                output.close()
            }
        }
    }

    private fun queryDeclaredSize(uri: Uri): Long? {
        return try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                val index = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (index < 0 || cursor.isNull(index)) {
                    null
                } else {
                    cursor.getLong(index).takeIf { it >= 0L }
                }
            }
        } catch (_: Exception) {
            null
        }
    }
}
