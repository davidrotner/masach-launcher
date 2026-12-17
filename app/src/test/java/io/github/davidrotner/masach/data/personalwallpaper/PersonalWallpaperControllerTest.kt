package io.github.davidrotner.masach.data.personalwallpaper

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWallpaperControllerTest {

    @Test
    fun ownerAndPhysicalConfirmationAreBoundToRoomImageAndLifecycle() {
        val fixture = Fixture()
        val familyPixels = makePixels()
        val familyResult = fixture.controller.preparePreview(
            fixture.owner(role = PersonalWallpaperRole.FAMILY),
            "image-1",
            familyPixels,
            PersonalWallpaperOrientation.NORMAL,
        )
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.NOT_OWNER),
            familyResult,
        )
        assertTrue(familyPixels.copyArgb().all { it == 0 })

        val preview = previewOnly(fixture)
        assertTrue(fixture.backend.files.isEmpty())
        assertEquals(0, fixture.port.commitCalls)
        val sanitized = pngBytes(2, 2)
        val bytes = fixture.controller.readPreviewBytes(preview, fixture.owner())
        assertTrue(bytes is PreviewBytesResult.Ready)
        assertArrayEquals(sanitized, (bytes as PreviewBytesResult.Ready).bytes)
        assertEquals(
            PreviewBytesResult.Rejected(PersonalWallpaperFailure.NOT_OWNER),
            fixture.controller.readPreviewBytes(preview, fixture.owner(role = PersonalWallpaperRole.GUEST)),
        )

        fun rejectWith(confirmation: PhysicalOwnerConfirmation, failure: PersonalWallpaperFailure) {
            assertEquals(
                PersonalWallpaperConfirmationResult.Rejected(failure),
                fixture.controller.confirmPhysically(preview, fixture.owner(), confirmation),
            )
        }

        rejectWith(
            physicalConfirmation(
                preview,
                source = PhysicalInputSource.NETWORK_COMMAND,
                occurredAt = fixture.clock.now,
            ),
            PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL,
        )
        rejectWith(
            physicalConfirmation(preview, source = PhysicalInputSource.AUTOMATED, occurredAt = fixture.clock.now),
            PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL,
        )
        rejectWith(
            physicalConfirmation(preview, approved = false, occurredAt = fixture.clock.now),
            PersonalWallpaperFailure.CONFIRMATION_REJECTED,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now, roomId = "bedroom"),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now, lifecycleId = "other-life"),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now, imageId = "other-image"),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now, imageSha256 = "0".repeat(64)),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now + 1),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )
        rejectWith(
            physicalConfirmation(preview, occurredAt = fixture.clock.now - 1),
            PersonalWallpaperFailure.CONFIRMATION_MISMATCH,
        )

        val valid = physicalConfirmation(preview, occurredAt = fixture.clock.now)
        val confirmed = fixture.controller.confirmPhysically(preview, fixture.owner(), valid)
        assertTrue(confirmed is PersonalWallpaperConfirmationResult.Confirmed)
        // Physical confirmation still does not write or commit anything.
        assertTrue(fixture.backend.files.isEmpty())
        assertEquals(0, fixture.port.commitCalls)

        assertEquals(
            PersonalWallpaperConfirmationResult.Rejected(PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED),
            fixture.controller.confirmPhysically(preview, fixture.owner(), valid),
        )
        val saved = fixture.controller.saveConfirmed(
            fixture.owner(),
            (confirmed as PersonalWallpaperConfirmationResult.Confirmed).confirmed,
        )
        assertTrue(saved is PersonalWallpaperSaveResult.Saved)
        assertEquals(1, fixture.port.commitCalls)
        assertEquals(
            PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.NOT_CONFIRMED),
            fixture.controller.saveConfirmed(fixture.owner(), confirmed.confirmed),
        )
        val loaded = fixture.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        assertArrayEquals(
            sanitized,
            (loaded as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes,
        )
    }

    @Test
    fun previewsExpireAreCancellableAndNeverAutoSave() {
        val fixture = Fixture(previewTtlMs = 1_000L)
        val first = previewOnly(fixture)
        fixture.clock.now += 1_000L
        assertEquals(
            PreviewBytesResult.Rejected(PersonalWallpaperFailure.PREVIEW_EXPIRED),
            fixture.controller.readPreviewBytes(first, fixture.owner()),
        )
        assertEquals(
            PersonalWallpaperConfirmationResult.Rejected(PersonalWallpaperFailure.PREVIEW_EXPIRED),
            fixture.controller.confirmPhysically(
                first,
                fixture.owner(),
                physicalConfirmation(first, occurredAt = fixture.clock.now),
            ),
        )
        assertTrue(fixture.backend.files.isEmpty())

        val second = previewOnly(fixture)
        val cancelled = fixture.controller.cancelPreview(second, fixture.owner())
        assertEquals(PersonalWallpaperCancelResult.Cancelled, cancelled)
        assertEquals(
            PreviewBytesResult.Rejected(PersonalWallpaperFailure.PREVIEW_NOT_FOUND),
            fixture.controller.readPreviewBytes(second, fixture.owner()),
        )
        assertTrue(fixture.backend.files.isEmpty())

        val third = previewOnly(fixture)
        val confirmed = fixture.controller.confirmPhysically(
            third,
            fixture.owner(),
            physicalConfirmation(third, occurredAt = fixture.clock.now),
        )
        assertTrue(confirmed is PersonalWallpaperConfirmationResult.Confirmed)
        fixture.clock.now += 1_000L
        assertEquals(
            PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.PREVIEW_EXPIRED),
            fixture.controller.saveConfirmed(
                fixture.owner(),
                (confirmed as PersonalWallpaperConfirmationResult.Confirmed).confirmed,
            ),
        )
        assertTrue(fixture.backend.files.isEmpty())
        assertEquals(0, fixture.port.commitCalls)
    }

    @Test
    fun lifecycleRoomAndInactiveChangesInvalidatePreviewConfirmationAndSave() {
        val fixture = Fixture()
        val preview = previewOnly(fixture)
        val confirmed = fixture.controller.confirmPhysically(
            preview,
            fixture.owner(),
            physicalConfirmation(preview, occurredAt = fixture.clock.now),
        )
        assertTrue(confirmed is PersonalWallpaperConfirmationResult.Confirmed)

        // Lifecycle changes between confirmation and save.
        fixture.lifecycle.state = PersonalWallpaperLifecycle("living-room", "life-2", true)
        assertEquals(
            PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.LIFECYCLE_CHANGED),
            fixture.controller.saveConfirmed(
                fixture.owner(),
                (confirmed as PersonalWallpaperConfirmationResult.Confirmed).confirmed,
            ),
        )
        assertEquals(
            PreviewBytesResult.Rejected(PersonalWallpaperFailure.LIFECYCLE_CHANGED),
            fixture.controller.readPreviewBytes(preview, fixture.owner(lifecycleId = "life-2")),
        )
        assertTrue(fixture.backend.files.isEmpty())
        assertEquals(0, fixture.port.commitCalls)

        // New lifecycle permits a fresh preview; switching room rejects old context.
        val second = previewOnly(
            fixture,
            owner = fixture.owner(lifecycleId = "life-2"),
        )
        fixture.lifecycle.state = PersonalWallpaperLifecycle("bedroom", "life-3", true)
        assertEquals(
            PersonalWallpaperConfirmationResult.Rejected(PersonalWallpaperFailure.LIFECYCLE_CHANGED),
            fixture.controller.confirmPhysically(
                second,
                fixture.owner(lifecycleId = "life-2"),
                physicalConfirmation(second, occurredAt = fixture.clock.now),
            ),
        )
        // Inactive lifecycle refuses even a new preview; onLifecycleChanged wipes.
        fixture.controller.onLifecycleChanged()
        fixture.lifecycle.state = PersonalWallpaperLifecycle("bedroom", "life-4", false)
        val inactivePixels = makePixels()
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.LIFECYCLE_CHANGED),
            fixture.controller.preparePreview(
                fixture.owner(roomId = "bedroom", lifecycleId = "life-4"),
                "image-2",
                inactivePixels,
                PersonalWallpaperOrientation.NORMAL,
            ),
        )
        assertTrue(inactivePixels.copyArgb().all { it == 0 })
        fixture.lifecycle.state = PersonalWallpaperLifecycle("bedroom", "life-5", true)
        val fresh = previewOnly(
            fixture,
            imageId = "image-3",
            owner = fixture.owner(roomId = "bedroom", lifecycleId = "life-5"),
        )
        assertEquals("bedroom", fresh.roomId)
        assertTrue(fixture.backend.files.isEmpty())
    }

    @Test
    fun failedProfileCommitRollsBackAndPreservesOldWallpaper() {
        val fixture = Fixture()
        val oldRecord = saveNewWallpaper(fixture, imageId = "old-image", confirmationId = "old-confirm")
        val oldState = fixture.backend.files.getValue("state.v1").copyOf()
        val oldFile = fixture.backend.files.getValue("wallpaper-${oldRecord.id}.img").copyOf()
        assertEquals(setOf("state.v1", "wallpaper-${oldRecord.id}.img"), fixture.backend.files.keys)

        for (mode in listOf(PortMode.FAIL, PortMode.THROW)) {
            fixture.port.mode = mode
            val confirmed = prepareAndConfirm(
                fixture = fixture,
                imageId = "new-image-$mode",
                pixels = makePixels(width = 3, height = 2, seed = 2),
                confirmationId = "new-confirm-$mode",
            )
            val result = fixture.controller.saveConfirmed(fixture.owner(), confirmed)
            assertEquals(
                PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.PROFILE_COMMIT_FAILED),
                result,
            )
            assertEquals(
                setOf("state.v1", "wallpaper-${oldRecord.id}.img"),
                fixture.backend.files.keys,
            )
            assertArrayEquals(oldState, fixture.backend.files.getValue("state.v1"))
            assertArrayEquals(oldFile, fixture.backend.files.getValue("wallpaper-${oldRecord.id}.img"))
            assertEquals(oldRecord.selection(), fixture.port.committed)
            val loaded = fixture.controller.loadActiveForHome()
            assertTrue(loaded is ActiveWallpaperLoad.Active)
            val active = (loaded as ActiveWallpaperLoad.Active).wallpaper
            assertEquals(oldRecord, active.record)
            assertArrayEquals(oldFile, active.sanitizedBytes)
            assertEquals(
                PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.NOT_CONFIRMED),
                fixture.controller.saveConfirmed(fixture.owner(), confirmed),
            )
        }
        // No candidate/journal/temp files remain after rollback.
        assertFalse(fixture.backend.files.keys.any { it.startsWith("candidate-") || it == "pending.v1" })
    }

    @Test
    fun restorePreviewReencodesSanitizedAndNeverStoresOriginalBackupBytes() {
        val fixture = Fixture()
        val originalBackup = jpegBytes(
            width = 2,
            height = 3,
            extraSegments = listOf(0xE1 to "Exif\u0000\u0000GPS-secret-location".toByteArray()),
        )
        var decodeCalls = 0
        val decoder = BoundedWallpaperDecoder { encoded ->
            decodeCalls++
            assertArrayEquals(originalBackup, encoded)
            DecodedWallpaperPixels(
                pixels = makePixels(width = 2, height = 3, seed = 7),
                orientation = PersonalWallpaperOrientation.ROTATE_270,
            )
        }
        val preview = fixture.controller.prepareRestorePreview(
            fixture.owner(),
            "backup-image",
            originalBackup,
            decoder,
        )
        assertTrue(preview is PersonalWallpaperPreviewResult.Ready)
        val ready = (preview as PersonalWallpaperPreviewResult.Ready).preview
        assertEquals(3, ready.width)
        assertEquals(2, ready.height)
        assertEquals(1, decodeCalls)
        assertTrue(fixture.backend.files.isEmpty())

        val confirmed = fixture.controller.confirmPhysically(
            ready,
            fixture.owner(),
            physicalConfirmation(ready, occurredAt = fixture.clock.now),
        )
        assertTrue(confirmed is PersonalWallpaperConfirmationResult.Confirmed)
        val saved = fixture.controller.saveConfirmed(
            fixture.owner(),
            (confirmed as PersonalWallpaperConfirmationResult.Confirmed).confirmed,
        )
        assertTrue(saved is PersonalWallpaperSaveResult.Saved)
        val stored = fixture.backend.snapshotFiles()
        val expectedSanitized = pngBytes(3, 2)
        assertFalse(stored.values.any { bytes -> bytes.containsSubsequence("GPS-secret".toByteArray()) })
        assertTrue(stored.values.any { it.contentEquals(expectedSanitized) })
        val loaded = fixture.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        assertArrayEquals(
            expectedSanitized,
            (loaded as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes,
        )

        // Decoder failure/oversize/non-owner fail closed with no writes.
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.DECODE_FAILED),
            fixture.controller.prepareRestorePreview(
                fixture.owner(),
                "bad-image",
                originalBackup,
                BoundedWallpaperDecoder { null },
            ),
        )
        var forbiddenDecodeCalls = 0
        val forbiddenDecoder = BoundedWallpaperDecoder {
            forbiddenDecodeCalls++
            DecodedWallpaperPixels(makePixels(), PersonalWallpaperOrientation.NORMAL)
        }
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.NOT_OWNER),
            fixture.controller.prepareRestorePreview(
                fixture.owner(role = PersonalWallpaperRole.GUEST),
                "guest-image",
                originalBackup,
                forbiddenDecoder,
            ),
        )
        assertEquals(0, forbiddenDecodeCalls)
        val tiny = Fixture(maxEncodedBytes = 16)
        assertEquals(
            PersonalWallpaperPreviewResult.Rejected(PersonalWallpaperFailure.ENCODED_TOO_LARGE),
            tiny.controller.prepareRestorePreview(
                tiny.owner(),
                "large-image",
                originalBackup,
                DecodedDecoder(DecodedWallpaperPixels(makePixels(), PersonalWallpaperOrientation.NORMAL)),
            ),
        )
    }

    @Test
    fun backupExportRequiresExplicitChoiceAndUsesOnlySanitizedActiveBytes() {
        val fixture = Fixture()
        assertEquals(
            PersonalWallpaperBackupExport.NotChosen,
            fixture.controller.exportForBackup(include = false),
        )
        assertEquals(
            PersonalWallpaperBackupExport.Absent,
            fixture.controller.exportForBackup(include = true),
        )
        saveNewWallpaper(fixture)
        assertEquals(
            PersonalWallpaperBackupExport.NotChosen,
            fixture.controller.exportForBackup(include = false),
        )
        val exported = fixture.controller.exportForBackup(include = true)
        assertTrue(exported is PersonalWallpaperBackupExport.Exported)
        val bytes = (exported as PersonalWallpaperBackupExport.Exported).sanitizedBytes
        assertArrayEquals(pngBytes(2, 2), bytes)
        assertTrue(exported.toString().contains("<redacted"))
        // Mutating the returned copy does not affect the stored sanitized file.
        bytes.fill(0)
        val loaded = fixture.controller.loadActiveForHome()
        assertTrue(loaded is ActiveWallpaperLoad.Active)
        assertArrayEquals(
            pngBytes(2, 2),
            (loaded as ActiveWallpaperLoad.Active).wallpaper.sanitizedBytes,
        )
    }


    @Test
    fun homeResolutionFallsBackToBundledAndReportsMissingMetadataWithoutDeletingFiles() {
        val fixture = Fixture()
        assertEquals(
            HomeWallpaperLoad.Bundled("mountains"),
            fixture.controller.resolveForHome("mountains"),
        )
        val record = saveNewWallpaper(fixture)
        val personal = fixture.controller.resolveForHome("mountains")
        assertTrue(personal is HomeWallpaperLoad.Personal)
        assertArrayEquals(
            pngBytes(2, 2),
            (personal as HomeWallpaperLoad.Personal).wallpaper.sanitizedBytes,
        )

        // Profile switched away from the private selection -> bundled fallback.
        fixture.port.committed = null
        assertEquals(
            HomeWallpaperLoad.Bundled("mountains"),
            fixture.controller.resolveForHome("mountains"),
        )
        fixture.port.committed = record.selection()

        // Profile still selects a private wallpaper but sealed metadata is
        // missing: fail closed honestly and preserve the managed file.
        val fileName = "wallpaper-${record.id}.img"
        fixture.backend.files.remove("state.v1")
        assertEquals(
            HomeWallpaperLoad.BundledFallback(
                wallpaperId = "mountains",
                failure = PersonalWallpaperFailure.CORRUPT_STATE,
            ),
            fixture.controller.resolveForHome("mountains"),
        )
        assertTrue(fixture.backend.files.containsKey(fileName))
    }

    private class DecodedDecoder(
        private val result: DecodedWallpaperPixels?,
    ) : BoundedWallpaperDecoder {
        override fun decode(encoded: ByteArray): DecodedWallpaperPixels? = result
    }
}

private fun ByteArray.containsSubsequence(needle: ByteArray): Boolean {
    if (needle.isEmpty()) return true
    if (needle.size > size) return false
    outer@ for (start in 0..(size - needle.size)) {
        for (i in needle.indices) {
            if (this[start + i] != needle[i]) continue@outer
        }
        return true
    }
    return false
}
