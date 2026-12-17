package io.github.davidrotner.masach.data.personalwallpaper

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/**
 * Minimal private-file abstraction for the personal-wallpaper store. Names are
 * always internally generated flat names; no caller path, filename or extension
 * is accepted. Production restricts root to 0700 and files to 0600.
 */
interface PersonalWallpaperFileBackend {
    fun ensureRoot(): Boolean
    fun exists(name: String): Boolean
    fun writeNew(name: String, bytes: ByteArray): Boolean
    fun writeAtomic(name: String, bytes: ByteArray): Boolean
    fun read(name: String, maxBytes: Int): ByteArray?
    fun rename(from: String, to: String): Boolean
    fun delete(name: String): Boolean
    fun list(): List<String>
    fun size(name: String): Long?
}

/**
 * JVM/Android private-directory backend. It fails closed on symlinks, refuses
 * names outside the flat managed namespace, fsyncs file contents, and uses
 * same-directory atomic moves for state/journal replacement.
 */
class JavaPersonalWallpaperFileBackend(
    root: File,
) : PersonalWallpaperFileBackend {
    private val root: File = root.absoluteFile
    private val lock = Any()
    private val random = SecureRandom()

    override fun ensureRoot(): Boolean = synchronized(lock) {
        try {
            val path = root.toPath()
            if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(path)) return false
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            } else {
                val parent = root.parentFile ?: return false
                if (!parent.exists() && !parent.mkdirs()) return false
                if (!root.mkdirs() && !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    return false
                }
            }
            restrictDirectory(root)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun exists(name: String): Boolean = synchronized(lock) {
        val file = resolve(name) ?: return false
        try {
            val path = file.toPath()
            !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }
    }

    override fun writeNew(name: String, bytes: ByteArray): Boolean = synchronized(lock) {
        if (!ensureRoot()) return false
        val file = resolve(name) ?: return false
        try {
            if (!file.createNewFile()) return false
            restrictFile(file)
            FileOutputStream(file).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            true
        } catch (_: Exception) {
            runCatching { Files.deleteIfExists(file.toPath()) }
            false
        }
    }

    override fun writeAtomic(name: String, bytes: ByteArray): Boolean = synchronized(lock) {
        if (!ensureRoot()) return false
        if (resolve(name) == null) return false
        val tempName = "tmp-" + randomHex(16) + ".part"
        if (!writeNew(tempName, bytes)) return false
        if (!rename(tempName, name)) {
            runCatching { delete(tempName) }
            return false
        }
        syncDirectoryBestEffort()
        true
    }

    override fun read(name: String, maxBytes: Int): ByteArray? = synchronized(lock) {
        if (maxBytes <= 0) return null
        val file = resolve(name) ?: return null
        try {
            val path = file.toPath()
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }
            val length = Files.size(path)
            if (length < 0L || length > maxBytes.toLong()) return null
            val output = ByteArrayOutputStream(length.toInt())
            val buffer = ByteArray(16 * 1024)
            try {
                FileInputStream(file).use { input ->
                    var total = 0
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > maxBytes) {
                            output.toByteArray().fill(0)
                            return null
                        }
                        output.write(buffer, 0, count)
                    }
                }
                output.toByteArray()
            } catch (_: Exception) {
                output.toByteArray().fill(0)
                null
            } finally {
                buffer.fill(0)
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun rename(from: String, to: String): Boolean = synchronized(lock) {
        val source = resolve(from) ?: return false
        val target = resolve(to) ?: return false
        try {
            val sourcePath = source.toPath()
            val targetPath = target.toPath()
            if (Files.isSymbolicLink(sourcePath)) return false
            if (Files.isSymbolicLink(targetPath)) return false
            if (!Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) return false
            try {
                Files.move(
                    sourcePath,
                    targetPath,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                return false
            }
            restrictFile(target)
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun delete(name: String): Boolean = synchronized(lock) {
        val file = resolve(name) ?: return false
        try {
            val path = file.toPath()
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) return false
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
            Files.deleteIfExists(path)
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) {
            false
        }
    }

    override fun list(): List<String> = synchronized(lock) {
        try {
            if (!ensureRoot()) return emptyList()
            val entries = root.listFiles() ?: return emptyList()
            entries
                .filter { !Files.isDirectory(it.toPath(), LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(it.toPath()) }
                .map { it.name }
                .filter { isValidName(it) }
                .sorted()
        } catch (_: Exception) {
            emptyList()
        }
    }

    override fun size(name: String): Long? = synchronized(lock) {
        val file = resolve(name) ?: return null
        try {
            val path = file.toPath()
            if (Files.isSymbolicLink(path) || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return null
            }
            Files.size(path)
        } catch (_: Exception) {
            null
        }
    }

    private fun resolve(name: String): File? {
        if (!isValidName(name)) return null
        val candidate = File(root, name).absoluteFile
        val rootPath = root.toPath().normalize()
        val candidatePath = candidate.toPath().normalize()
        if (candidatePath.parent != rootPath) return null
        return candidate
    }

    private fun restrictDirectory(dir: File) {
        dir.setReadable(false, false)
        dir.setWritable(false, false)
        dir.setExecutable(false, false)
        dir.setReadable(true, true)
        dir.setWritable(true, true)
        dir.setExecutable(true, true)
    }

    private fun restrictFile(file: File) {
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setExecutable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
    }

    private fun syncDirectoryBestEffort() {
        runCatching {
            FileChannel.open(root.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        try {
            random.nextBytes(bytes)
            return bytes.toLowerHex()
        } finally {
            bytes.fill(0)
        }
    }

    companion object {
        private val NAME = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")

        fun isValidName(name: String): Boolean =
            NAME.matches(name) && !name.contains("..")
    }
}
