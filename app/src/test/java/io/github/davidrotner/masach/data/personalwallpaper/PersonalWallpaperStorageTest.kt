package io.github.davidrotner.masach.data.personalwallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission

class PersonalWallpaperStorageTest {

    @Test
    fun stagedReplacementCommitsAndCleansOldFile() {
        val fixture = Fixture()
        val oldRecord = saveNewWallpaper(
            fixture = fixture,
            imageId = "old-image",
            pixels = makePixels(2, 2, seed = 1),
            confirmationId = "old-confirm",
        )
        val oldName = "wallpaper-${oldRecord.id}.img"
        assertTrue(fixture.backend.files.containsKey(oldName))

        val newRecord = saveNewWallpaper(
            fixture = fixture,
            imageId = "new-image",
            pixels = makePixels(3, 2, seed = 2),
            confirmationId = "new-confirm",
        )
        assertNotEquals(oldRecord.id, newRecord.id)
        val newName = "wallpaper-${newRecord.id}.img"
        assertEquals(setOf("state.v1", newName), fixture.backend.files.keys)
        assertFalse(fixture.backend.files.containsKey(oldName))
        assertEquals(2, fixture.port.commitCalls)
        assertEquals(oldRecord.selection(), fixture.port.lastExpected)
        assertEquals(newRecord.selection(), fixture.port.lastNext)
        assertEquals(newRecord.selection(), fixture.port.committed)
        assertArrayEquals(pngBytes(3, 2), fixture.backend.files.getValue(newName))

        val loaded = fixture.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        val active = (loaded as ActiveWallpaperLoad.Active).wallpaper
        assertEquals(newRecord, active.record)
        assertArrayEquals(pngBytes(3, 2), active.sanitizedBytes)
        assertEquals(newRecord.selection(), fixture.controller.activeSelection())
    }

    @Test
    fun recoveryRollsBackWhenProfileDidNotCommit() {
        val fixture = Fixture()
        val oldRecord = saveNewWallpaper(
            fixture = fixture,
            imageId = "old-image",
            confirmationId = "old-confirm",
        )
        val oldBytes = (fixture.controller.loadActiveForHome() as ActiveWallpaperLoad.Active)
            .wallpaper.sanitizedBytes
        fixture.port.mode = PortMode.CRASH_BEFORE_COMMIT
        val confirmed = prepareAndConfirm(
            fixture = fixture,
            imageId = "new-image",
            pixels = makePixels(3, 2, seed = 3),
            confirmationId = "new-confirm",
        )
        try {
            fixture.controller.saveConfirmed(fixture.owner(), confirmed)
            fail("expected simulated crash")
        } catch (_: SimulatedCrashError) {
            // Simulated process death after journal write, before profile commit.
        }
        assertTrue(fixture.backend.files.containsKey("pending.v1"))
        assertTrue(fixture.backend.files.keys.any { it.startsWith("candidate-") && it.endsWith(".part") })
        assertEquals(oldRecord.selection(), fixture.port.committed)

        val recovered = Fixture(
            backend = fixture.backend,
            port = fixture.port,
            clock = fixture.clock,
            lifecycle = fixture.lifecycle,
            tokens = FakeTokens(500),
        )
        assertEquals(PersonalWallpaperRecoveryResult.RolledBack, recovered.controller.recover())
        assertEquals(
            setOf("state.v1", "wallpaper-${oldRecord.id}.img"),
            fixture.backend.files.keys,
        )
        assertEquals(oldRecord.selection(), fixture.port.committed)
        val loaded = recovered.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        val active = (loaded as ActiveWallpaperLoad.Active).wallpaper
        assertEquals(oldRecord, active.record)
        assertArrayEquals(oldBytes, active.sanitizedBytes)
    }

    @Test
    fun recoveryFinalizesWhenProfileCommittedBeforeCrash() {
        val fixture = Fixture()
        val oldRecord = saveNewWallpaper(
            fixture = fixture,
            imageId = "old-image",
            confirmationId = "old-confirm",
        )
        fixture.port.mode = PortMode.CRASH_AFTER_COMMIT
        val confirmed = prepareAndConfirm(
            fixture = fixture,
            imageId = "new-image",
            pixels = makePixels(3, 2, seed = 4),
            confirmationId = "new-confirm",
        )
        try {
            fixture.controller.saveConfirmed(fixture.owner(), confirmed)
            fail("expected simulated crash")
        } catch (_: SimulatedCrashError) {
            // Simulated process death after profile commit, before final rename/state.
        }
        val newSelection = fixture.port.committed!!
        assertNotEquals(oldRecord.selection(), newSelection)
        assertTrue(fixture.backend.files.containsKey("pending.v1"))
        assertTrue(fixture.backend.files.containsKey("wallpaper-${oldRecord.id}.img"))
        assertFalse(fixture.backend.files.containsKey("wallpaper-${newSelection.id}.img"))

        val recovered = Fixture(
            backend = fixture.backend,
            port = fixture.port,
            clock = fixture.clock,
            lifecycle = fixture.lifecycle,
            tokens = FakeTokens(600),
        )
        assertEquals(PersonalWallpaperRecoveryResult.Finalized, recovered.controller.recover())
        assertEquals(
            setOf("state.v1", "wallpaper-${newSelection.id}.img"),
            fixture.backend.files.keys,
        )
        assertFalse(fixture.backend.files.containsKey("wallpaper-${oldRecord.id}.img"))
        val loaded = recovered.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        val active = (loaded as ActiveWallpaperLoad.Active).wallpaper
        assertEquals(newSelection.id, active.record.id)
        assertEquals(newSelection.sha256, active.record.sha256)
        assertArrayEquals(pngBytes(3, 2), active.sanitizedBytes)
    }

    @Test
    fun recoveryFinalizesWhenCrashHappensAfterRenameBeforeStateWrite() {
        val fixture = Fixture()
        val oldRecord = saveNewWallpaper(
            fixture = fixture,
            imageId = "old-image",
            confirmationId = "old-confirm",
        )
        val confirmed = prepareAndConfirm(
            fixture = fixture,
            imageId = "new-image",
            pixels = makePixels(4, 2, seed = 5),
            confirmationId = "new-confirm",
        )
        fixture.backend.throwOnWriteAtomicName = "state.v1"
        try {
            fixture.controller.saveConfirmed(fixture.owner(), confirmed)
            fail("expected simulated crash")
        } catch (_: SimulatedCrashError) {
            // Simulated process death after candidate rename, before state.v1 write.
        }
        val newSelection = fixture.port.committed!!
        assertNotEquals(oldRecord.selection(), newSelection)
        assertTrue(fixture.backend.files.containsKey("wallpaper-${newSelection.id}.img"))
        assertTrue(fixture.backend.files.containsKey("wallpaper-${oldRecord.id}.img"))
        assertTrue(fixture.backend.files.containsKey("pending.v1"))

        val recovered = Fixture(
            backend = fixture.backend,
            port = fixture.port,
            clock = fixture.clock,
            lifecycle = fixture.lifecycle,
            tokens = FakeTokens(700),
        )
        assertEquals(PersonalWallpaperRecoveryResult.Finalized, recovered.controller.recover())
        assertEquals(
            setOf("state.v1", "wallpaper-${newSelection.id}.img"),
            fixture.backend.files.keys,
        )
        val loaded = recovered.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        assertEquals(
            newSelection.id,
            (loaded as ActiveWallpaperLoad.Active).wallpaper.record.id,
        )
        assertArrayEquals(pngBytes(4, 2), loaded.wallpaper.sanitizedBytes)
    }

    @Test
    fun corruptMetadataActiveFileAndProfileMismatchFailClosed() {
        val fixture = Fixture()
        val record = saveNewWallpaper(fixture, confirmationId = "confirm-1")
        val fileName = "wallpaper-${record.id}.img"
        val stateName = "state.v1"

        // Profile switched away: stored bytes are never exposed.
        val oldSelection = fixture.port.committed!!
        fixture.port.committed = null
        assertEquals(ActiveWallpaperLoad.None, fixture.controller.loadActiveForHome())
        assertEquals(null, fixture.controller.activeSelection())
        assertEquals(
            PersonalWallpaperBackupExport.Absent,
            fixture.controller.exportForBackup(include = true),
        )
        fixture.port.committed = oldSelection
        val restored = fixture.controller.loadActiveForHome()
        assertTrue(restored is ActiveWallpaperLoad.Active)

        // Tampered active file fails digest/sanitizer verification.
        val originalFile = fixture.backend.files.getValue(fileName).copyOf()
        fixture.backend.files[fileName] = originalFile.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        val corruptActive = fixture.controller.loadActiveForHome()
        assertEquals(
            ActiveWallpaperLoad.Unavailable(PersonalWallpaperFailure.CORRUPT_STATE),
            corruptActive,
        )
        fixture.backend.files[fileName] = originalFile

        // Corrupt state metadata fails closed and does not delete files.
        fixture.backend.files[stateName] = byteArrayOf(1, 2, 3)
        val recoveredState = Fixture(
            backend = fixture.backend,
            port = fixture.port,
            clock = fixture.clock,
            lifecycle = fixture.lifecycle,
            tokens = FakeTokens(800),
        )
        assertEquals(
            PersonalWallpaperRecoveryResult.Failed(PersonalWallpaperFailure.CORRUPT_STATE),
            recoveredState.controller.recover(),
        )
        assertEquals(
            ActiveWallpaperLoad.Unavailable(PersonalWallpaperFailure.CORRUPT_STATE),
            recoveredState.controller.loadActiveForHome(),
        )
        assertTrue(fixture.backend.files.containsKey(fileName))

        // Corrupt journal fails closed and leaves candidates/old files untouched.
        val journalFixture = Fixture()
        val journalRecord = saveNewWallpaper(journalFixture, confirmationId = "journal-confirm")
        journalFixture.backend.files["pending.v1"] = byteArrayOf(9, 9, 9)
        val recoveredJournal = Fixture(
            backend = journalFixture.backend,
            port = journalFixture.port,
            clock = journalFixture.clock,
            lifecycle = journalFixture.lifecycle,
            tokens = FakeTokens(900),
        )
        assertEquals(
            PersonalWallpaperRecoveryResult.Failed(PersonalWallpaperFailure.CORRUPT_STATE),
            recoveredJournal.controller.recover(),
        )
        assertTrue(
            journalFixture.backend.files.containsKey("wallpaper-${journalRecord.id}.img")
        )
    }

    @Test
    fun cleanupRemovesOnlyManagedOrphansAndPreservesUnrelatedFiles() {
        val fixture = Fixture()
        val record = saveNewWallpaper(fixture, confirmationId = "confirm-1")
        fixture.backend.files["candidate-${"a".repeat(32)}.part"] = byteArrayOf(1)
        fixture.backend.files["tmp-${"b".repeat(32)}.part"] = byteArrayOf(2)
        fixture.backend.files["wallpaper-${"c".repeat(32)}.img"] = byteArrayOf(3)
        fixture.backend.files["keep.txt"] = byteArrayOf(4)
        assertEquals(PersonalWallpaperRecoveryResult.Clean, fixture.controller.cleanup())
        assertEquals(
            setOf(
                "state.v1",
                "wallpaper-${record.id}.img",
                "keep.txt",
            ),
            fixture.backend.files.keys,
        )
        assertArrayEquals(pngBytes(2, 2), fixture.backend.files.getValue("wallpaper-${record.id}.img"))
    }

    @Test
    fun javaFileBackendUsesPrivateNoBackupDirectoryAndRestrictsPermissions() {
        val temp = Files.createTempDirectory("masach-personal-wallpaper-test").toFile()
        try {
            val noBackup = File(temp, "no-backup").apply { assertTrue(mkdirs()) }
            val root = PersonalWallpaperStoragePaths.underNoBackup(noBackup)
            assertEquals("personal-wallpaper", root.name)
            assertEquals(noBackup.canonicalFile, root.parentFile!!.canonicalFile)
            val backend = JavaPersonalWallpaperFileBackend(root)
            assertTrue(backend.ensureRoot())
            assertTrue(root.isDirectory)
            val posix = runCatching { Files.getPosixFilePermissions(root.toPath()) }.getOrNull()
            if (posix != null) {
                assertTrue(PosixFilePermission.OWNER_READ in posix)
                assertTrue(PosixFilePermission.OWNER_WRITE in posix)
                assertTrue(PosixFilePermission.OWNER_EXECUTE in posix)
                assertFalse(PosixFilePermission.GROUP_READ in posix)
                assertFalse(PosixFilePermission.OTHERS_READ in posix)
                assertFalse(PosixFilePermission.GROUP_WRITE in posix)
                assertFalse(PosixFilePermission.OTHERS_WRITE in posix)
            }

            assertFalse(backend.writeNew("../escape", byteArrayOf(1)))
            assertFalse(backend.writeNew("a/b", byteArrayOf(1)))
            assertFalse(backend.writeNew(".hidden", byteArrayOf(1)))
            assertFalse(backend.exists("../escape"))

            val name = "wallpaper-${"1".repeat(32)}.img"
            assertTrue(backend.writeNew(name, byteArrayOf(5, 6, 7)))
            assertFalse(backend.writeNew(name, byteArrayOf(8)))
            assertArrayEquals(byteArrayOf(5, 6, 7), backend.read(name, 100))
            val file = File(root, name)
            val filePosix = runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()
            if (filePosix != null) {
                assertTrue(PosixFilePermission.OWNER_READ in filePosix)
                assertTrue(PosixFilePermission.OWNER_WRITE in filePosix)
                assertFalse(PosixFilePermission.GROUP_READ in filePosix)
                assertFalse(PosixFilePermission.OTHERS_READ in filePosix)
                assertFalse(PosixFilePermission.OWNER_EXECUTE in filePosix)
            }
            assertTrue(backend.writeAtomic("state.v1", byteArrayOf(1, 2, 3, 4)))
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), backend.read("state.v1", 100))
            assertFalse(backend.writeAtomic("../bad", byteArrayOf(1)))
            assertTrue(backend.rename(name, "wallpaper-${"2".repeat(32)}.img"))
            assertFalse(backend.exists(name))
            assertTrue(backend.exists("wallpaper-${"2".repeat(32)}.img"))
            assertTrue(backend.delete("wallpaper-${"2".repeat(32)}.img"))
            assertFalse(backend.exists("wallpaper-${"2".repeat(32)}.img"))
            // Too-small read bound refuses instead of truncating.
            assertEquals(null, backend.read("state.v1", 2))
            assertTrue(backend.list().contains("state.v1"))

            // Symlinked managed file is never followed or read.
            val outside = File(temp, "outside-secret")
            Files.write(outside.toPath(), byteArrayOf(9, 9, 9))
            val linkName = "wallpaper-${"3".repeat(32)}.img"
            runCatching {
                Files.createSymbolicLink(File(root, linkName).toPath(), outside.toPath())
            }.onSuccess {
                assertFalse(backend.exists(linkName))
                assertEquals(null, backend.read(linkName, 100))
                assertFalse(backend.writeNew(linkName, byteArrayOf(1)))
                assertTrue(Files.exists(outside.toPath()))
            }
        } finally {
            temp.deleteRecursively()
        }
    }

    @Test
    fun javaFileBackendAndStoragePersistOnlySanitizedFilesUnderNoBackup() {
        val temp = Files.createTempDirectory("masach-personal-wallpaper-store").toFile()
        try {
            val noBackup = File(temp, "no-backup").apply { assertTrue(mkdirs()) }
            val root = PersonalWallpaperStoragePaths.underNoBackup(noBackup)
            val backend = JavaPersonalWallpaperFileBackend(root)
            val port = FakeProfilePort()
            val tokens = FakeTokens(10)
            val storage = PersonalWallpaperStorage(backend, port, tokens)
            val controller = PersonalWallpaperController(
                storage = storage,
                encoder = FakeEncoder(),
                lifecycle = FakeLifecycle(),
                clock = FakeClock(),
                tokens = tokens,
            )
            val owner = ownerContext()
            val preview = (controller.preparePreview(
                owner,
                "image-1",
                makePixels(2, 2, seed = 1),
                PersonalWallpaperOrientation.NORMAL,
            ) as PersonalWallpaperPreviewResult.Ready).preview
            val confirmed = (controller.confirmPhysically(
                preview,
                owner,
                physicalConfirmation(preview, occurredAt = 10_000L),
            ) as PersonalWallpaperConfirmationResult.Confirmed).confirmed
            assertTrue(controller.saveConfirmed(owner, confirmed) is PersonalWallpaperSaveResult.Saved)
            val names = backend.list()
            assertTrue(names.contains("state.v1"))
            assertTrue(names.any { it.startsWith("wallpaper-") && it.endsWith(".img") })
            assertFalse(names.any { it == "pending.v1" || it.startsWith("candidate-") || it.startsWith("tmp-") })
            val loaded = controller.loadActiveForHome()
            assertTrue(loaded is ActiveWallpaperLoad.Active)
            assertArrayEquals(
                pngBytes(2, 2),
                (loaded as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes,
            )
            // Everything lives under noBackupFilesDir, not files/cache/external.
            assertEquals(noBackup.canonicalFile, root.parentFile!!.canonicalFile)
            assertTrue(backend.list().all { File(root, it).canonicalFile.parentFile == root.canonicalFile })
        } finally {
            temp.deleteRecursively()
        }
    }
}
