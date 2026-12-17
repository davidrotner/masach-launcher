package io.github.davidrotner.masach.remote.transfers

import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransferTempStoreTest {
    @Test
    fun createsOwnerOnlyPrivateTempFilesAndSweepsLeftovers() {
        val base = Files.createTempDirectory("masach-transfer-store").toFile()
        val root = File(base, "incoming")
        val store = PrivateTransferTempStore(root)

        val first = store.createFile("transfer_synthetic_0001")
        val second = store.createFile("transfer_synthetic_0002")
        assertEquals(root.absoluteFile, first.parentFile?.absoluteFile)
        assertFalse(first.name.endsWith(".jpg"))
        assertFalse(first.name.endsWith(".png"))
        assertFalse(first.name.contains("transfer_synthetic"))
        assertTrue(first.isFile)
        assertTrue(second.isFile)

        val posix = Files.getFileStore(root.toPath()).supportsFileAttributeView("posix")
        if (posix) {
            val rootPerms = Files.getPosixFilePermissions(root.toPath())
            assertEquals(
                setOf(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE,
                    PosixFilePermission.OWNER_EXECUTE,
                ),
                rootPerms,
            )
            val filePerms = Files.getPosixFilePermissions(first.toPath())
            assertEquals(
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE),
                filePerms,
            )
        }

        assertTrue(store.delete(first))
        assertFalse(first.exists())
        assertTrue(store.delete(first))
        assertFalse(store.delete(File(base, "outside.txt")))

        // Orphan files from a previous run are swept; a fresh file remains usable.
        Files.write(File(root, "masach-transfer-orphan.part").toPath(), byteArrayOf(1, 2, 3))
        store.sweep()
        assertTrue(store.remainingFiles().isEmpty())
        assertTrue(second.exists().not())
    }

    @Test
    fun rejectsSymlinkRootAndUnexpectedSubdirectoryDuringSweep() {
        val base = Files.createTempDirectory("masach-transfer-store-symlink").toFile()
        val real = File(base, "real").apply { mkdirs() }
        val link = File(base, "link").toPath()
        try {
            Files.createSymbolicLink(link, real.toPath())
        } catch (_: Exception) {
            return // filesystem without symlink support
        }
        try {
            PrivateTransferTempStore(link.toFile())
            fail("expected symlink root rejection")
        } catch (_: java.io.IOException) {
            // expected
        }

        val root = File(base, "root")
        val store = PrivateTransferTempStore(root)
        val subdir = File(root, "unexpected").apply { mkdirs() }
        assertTrue(subdir.isDirectory)
        try {
            store.sweep()
            fail("expected unexpected directory failure")
        } catch (_: java.io.IOException) {
            // expected fail-closed
        }
    }

    private fun PrivateTransferTempStore.remainingFiles(): List<File> {
        // Helper reaches only the test-owned directory; production code has no such API.
        val rootField = PrivateTransferTempStore::class.java.getDeclaredField("root")
        rootField.isAccessible = true
        val root = rootField.get(this) as File
        return root.listFiles()?.toList() ?: emptyList()
    }
}
