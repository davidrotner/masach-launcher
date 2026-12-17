package io.github.davidrotner.masach.remote.transfers

import android.content.Context
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption

/** Private temporary storage seam for bounded in-flight image bytes. */
interface TransferTempStore {
    /** Creates a fresh owner-only temp file with no client filename/extension. */
    fun createFile(transferId: String): File

    /** Deletes only files owned by this store; returns true when absent afterwards. */
    fun delete(file: File): Boolean

    /** Removes leftover receiver temp files (startup/unused cleanup). */
    fun sweep()
}

/**
 * JVM/Android private temp store rooted at one dedicated directory.
 *
 * The root is verified to be a real directory (not a symlink) and restricted
 * to the owner (0700); created files are 0600 and carry random names with no
 * media extension or filename. Deletion never follows symlinks and refuses
 * paths outside the root. Android production wiring places the root under
 * [Context.getNoBackupFilesDir], which is excluded from backup/transfer.
 */
class PrivateTransferTempStore(root: File) : TransferTempStore {
    private val root: File = root.absoluteFile
    private val lock = Any()

    init {
        ensureRoot()
    }

    override fun createFile(transferId: String): File {
        // transferId is validated by the caller, but no part of it is used in
        // the file name; only a random private temp name is created.
        require(TransferContract.isOpaqueId(transferId)) { "invalid_transfer_id" }
        synchronized(lock) {
            ensureRoot()
            val created = Files.createTempFile(root.toPath(), "masach-transfer-", ".part").toFile()
            restrictToOwner(created)
            if (!isInsideRoot(created) || isSymlink(created)) {
                runCatching { Files.deleteIfExists(created.toPath()) }
                throw IOException("temp_path_invalid")
            }
            return created
        }
    }

    override fun delete(file: File): Boolean {
        synchronized(lock) {
            if (!isInsideRoot(file)) return false
            val path = file.toPath()
            if (isSymlink(file)) {
                return try {
                    Files.deleteIfExists(path)
                } catch (_: Exception) {
                    false
                }
            }
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            return try {
                Files.deleteIfExists(path)
                !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                false
            }
        }
    }

    override fun sweep() {
        synchronized(lock) {
            ensureRoot()
            val entries = root.listFiles() ?: throw IOException("temp_root_unavailable")
            for (entry in entries) {
                val path = entry.toPath()
                if (isSymlink(entry)) {
                    Files.deleteIfExists(path)
                } else if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    // The receiver only creates flat temp files; unexpected
                    // subdirectories fail closed instead of being traversed.
                    throw IOException("unexpected_temp_directory")
                } else {
                    Files.deleteIfExists(path)
                }
            }
        }
    }

    private fun ensureRoot() {
        val rootPath = root.toPath()
        if (Files.exists(rootPath, LinkOption.NOFOLLOW_LINKS)) {
            if (isSymlink(root)) throw IOException("temp_root_symlink")
            if (!Files.isDirectory(rootPath, LinkOption.NOFOLLOW_LINKS)) {
                throw IOException("temp_root_not_directory")
            }
        } else {
            val parent = root.parentFile
            if (parent == null || (!parent.exists() && !parent.mkdirs())) {
                throw IOException("temp_root_create_failed")
            }
            if (!root.mkdirs() && !root.isDirectory) throw IOException("temp_root_create_failed")
        }
        if (!root.isDirectory) throw IOException("temp_root_not_directory")
        restrictToOwner(root)
        root.setExecutable(true, true)
    }

    private fun isInsideRoot(file: File): Boolean {
        return try {
            val candidate = file.absoluteFile.toPath().normalize()
            val rootNormalized = root.toPath().normalize()
            candidate.parent == rootNormalized
        } catch (_: Exception) {
            false
        }
    }

    private fun isSymlink(file: File): Boolean =
        try {
            Files.isSymbolicLink(file.toPath())
        } catch (_: Exception) {
            true
        }

    private fun restrictToOwner(target: File) {
        target.setReadable(false, false)
        target.setWritable(false, false)
        target.setExecutable(false, false)
        target.setReadable(true, true)
        target.setWritable(true, true)
    }
}

/**
 * Production receiver temp store. The directory lives under noBackupFilesDir
 * (never backed up or transferred) and contains only random private temp
 * files created by this receiver.
 */
class AndroidNoBackupTransferTempStore(context: Context) : TransferTempStore {
    private val appContext = context.applicationContext
    private val delegate by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        PrivateTransferTempStore(rootDirectory(appContext))
    }

    override fun createFile(transferId: String): File = delegate.createFile(transferId)
    override fun delete(file: File): Boolean = delegate.delete(file)
    override fun sweep() = delegate.sweep()

    companion object {
        fun rootDirectory(context: Context): File =
            File(context.applicationContext.noBackupFilesDir, "remote/transfers")
    }
}
