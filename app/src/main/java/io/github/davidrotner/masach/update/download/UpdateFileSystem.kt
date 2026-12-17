package io.github.davidrotner.masach.update.download

import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Filesystem operations used by the APK downloader; injectable for tests. */
interface UpdateFileSystem {
    fun usableSpace(directory: File): Long
    @Throws(IOException::class)
    fun createPrivateTempFile(directory: File, prefix: String, suffix: String): File
    @Throws(IOException::class)
    fun atomicMove(source: File, target: File)
    fun delete(file: File): Boolean
    fun listFiles(directory: File): Array<File>?
}

/**
 * Default filesystem implementation.
 *
 * Temporary files are created only inside the caller-supplied directory (which
 * the app must make private, e.g. noBackupFilesDir/filesDir under the app
 * sandbox), restricted to owner read/write, and promoted with an atomic move in
 * the same directory.
 */
object DefaultUpdateFileSystem : UpdateFileSystem {
    override fun usableSpace(directory: File): Long = directory.usableSpace

    override fun createPrivateTempFile(
        directory: File,
        prefix: String,
        suffix: String,
    ): File {
        val file = File.createTempFile(prefix, suffix, directory)
        val secured = file.setExecutable(false, false) &&
            file.setReadable(false, false) &&
            file.setWritable(false, false) &&
            file.setReadable(true, true) &&
            file.setWritable(true, true)
        if (!secured) {
            file.delete()
            throw IOException("Unable to restrict temp file permissions")
        }
        return file
    }

    override fun atomicMove(source: File, target: File) {
        try {
            Files.move(
                source.toPath(),
                target.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (e: AtomicMoveNotSupportedException) {
            throw IOException("Atomic move is not supported", e)
        }
    }

    override fun delete(file: File): Boolean = !file.exists() || file.delete()

    override fun listFiles(directory: File): Array<File>? = directory.listFiles()
}

/**
 * Mandatory pre-commit hook for APK archive checks (package, versionCode,
 * versionName, minSdk and signing certificate). Returning false deletes the
 * private staging file without exposing a completed artifact.
 *
 * The size and SHA-256 contract is always enforced by the client before this
 * hook runs. The hook receives a private owner-only staging file whose name
 * ends with `.apk` so Android's package archive parser can inspect it. There is
 * deliberately no accepting default.
 */
fun interface UpdateApkArtifactVerifier {
    fun verify(
        apkFile: File,
        metadata: VerifiedUpdateMetadata,
        signedMetadata: SignedUpdateMetadata,
    ): Boolean
}
