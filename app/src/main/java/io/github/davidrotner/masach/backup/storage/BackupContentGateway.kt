package io.github.davidrotner.masach.backup.storage

import java.io.InputStream
import java.io.OutputStream

internal interface BackupReadHandle {
    /** Provider-reported size, or null when unknown/negative. */
    val declaredSize: Long?
    val mimeType: String?

    /** Read-only stream for the selected content URI. */
    val input: InputStream

    /** Closes the underlying stream; may throw on provider failure. */
    fun close()
}

internal interface BackupWriteHandle {
    /** Write stream for a newly created SAF document. */
    val output: OutputStream

    /** Flushes buffered bytes; may throw on provider failure. */
    fun flush()

    /** Closes the document; may throw if the provider did not commit it. */
    fun close()
}

internal class BackupContentException(
    val failure: BackupStorageFailure,
) : Exception(failure.name)

internal interface BackupContentGateway {
    fun openRead(uri: String): BackupReadHandle
    fun openWrite(uri: String): BackupWriteHandle
}
