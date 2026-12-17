package io.github.davidrotner.masach.ui.personalwallpaper

import io.github.davidrotner.masach.data.personalwallpaper.FakeBackend
import io.github.davidrotner.masach.data.personalwallpaper.FakeClock
import io.github.davidrotner.masach.data.personalwallpaper.FakeEncoder
import io.github.davidrotner.masach.data.personalwallpaper.FakeLifecycle
import io.github.davidrotner.masach.data.personalwallpaper.FakeProfilePort
import io.github.davidrotner.masach.data.personalwallpaper.FakeTokens
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOrientation
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperStorage
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.data.personalwallpaper.makePixels
import io.github.davidrotner.masach.remote.transfers.DecodedTransferImage
import io.github.davidrotner.masach.remote.transfers.TransferReceiverState
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalWallpaperM1Test {
    private class FakeTransferImage : DecodedTransferImage {
        override val width: Int = 16
        override val height: Int = 16
        override fun close() = Unit
    }

    private fun displayingState(
        role: TransferRequesterRole = TransferRequesterRole.ROOM_OWNER,
        generation: Long = 7L,
        transferId: String = "transfer-0001",
        width: Int = 2,
        height: Int = 2,
    ) = TransferReceiverState(
        phase = io.github.davidrotner.masach.remote.transfers.TransferReceiverPhase.DISPLAYING,
        transferId = transferId,
        mediaType = io.github.davidrotner.masach.remote.transfers.TransferMediaType.JPEG,
        requesterRole = role,
        sizeBytes = 100L,
        width = width,
        height = height,
        generation = generation,
        image = FakeTransferImage(),
    )

    private fun fixture(): Triple<PersonalWallpaperController, FakeLifecycle, FakeClock> {
        val backend = FakeBackend()
        val port = FakeProfilePort()
        val clock = FakeClock()
        val lifecycle = FakeLifecycle()
        val tokens = FakeTokens()
        val controller = PersonalWallpaperController(
            storage = PersonalWallpaperStorage(backend, port, tokens),
            encoder = FakeEncoder(),
            lifecycle = lifecycle,
            clock = clock,
            tokens = tokens,
        )
        return Triple(controller, lifecycle, clock)
    }

    private fun previewState(
        preview: WallpaperPreview,
        owner: PersonalWallpaperOwnerContext,
        choice: PersonalWallpaperPreviewChoice = PersonalWallpaperPreviewChoice.CANCEL,
        awaitingRelease: Boolean = true,
        saving: Boolean = false,
    ) = PersonalWallpaperM1UiState.Previewing(
        sessionId = 1L,
        source = PersonalWallpaperM1Source.fromState(displayingState())!!,
        preview = preview,
        owner = owner,
        choice = choice,
        awaitingRelease = awaitingRelease,
        saving = saving,
    )

    @Test
    fun sourceIsOwnerDisplayingValidatedOnlyAndStaleGenerationNeverMatches() {
        val source = PersonalWallpaperM1Source.fromState(displayingState())
        assertTrue(source != null)
        assertEquals("transfer-0001", source!!.transferId)
        assertEquals(7L, source.generation)
        assertTrue(source.matches(displayingState()))
        assertFalse(source.matches(displayingState(generation = 8L)))
        assertFalse(source.matches(displayingState(transferId = "transfer-0002")))
        assertNull(PersonalWallpaperM1Source.fromState(
            displayingState(role = TransferRequesterRole.GUEST_SHARE),
        ))
        assertNull(PersonalWallpaperM1Source.fromState(displayingState().copy(phase =
            io.github.davidrotner.masach.remote.transfers.TransferReceiverPhase.FETCHING)))
        assertNull(PersonalWallpaperM1Source.fromState(displayingState(width = 5000)))
    }

    @Test
    fun previewDefaultsToCancelAndRequiresFreshPhysicalOkAfterRelease() {
        val (controller, _, clock) = fixture()
        val owner = PersonalWallpaperOwnerContext("living-room", "life-1", PersonalWallpaperRole.OWNER)
        val preview = (controller.preparePreview(
            owner,
            "transfer-0001",
            makePixels(width = 2, height = 2),
            PersonalWallpaperOrientation.NORMAL,
        ) as PersonalWallpaperPreviewResult.Ready).preview
        val opened = previewState(preview, owner)
        assertEquals(PersonalWallpaperPreviewChoice.CANCEL, opened.choice)
        assertTrue(opened.awaitingRelease)

        // Repeats / long-press / the opening key before release never confirm.
        val repeated = handlePersonalWallpaperM1Key(
            opened.copy(choice = PersonalWallpaperPreviewChoice.SAVE),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = true, repeatCount = 1),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.Consumed, repeated)
        val longPress = handlePersonalWallpaperM1Key(
            opened.copy(choice = PersonalWallpaperPreviewChoice.SAVE),
            PersonalWallpaperKeyInput(
                PersonalWallpaperPhysicalKey.OK,
                isDown = true,
                repeatCount = 0,
                isLongPress = true,
            ),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.Consumed, longPress)
        val beforeRelease = handlePersonalWallpaperM1Key(
            opened.copy(choice = PersonalWallpaperPreviewChoice.SAVE),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = true),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.Consumed, beforeRelease)

        val released = handlePersonalWallpaperM1Key(
            opened.copy(choice = PersonalWallpaperPreviewChoice.SAVE),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = false),
        )
        released as PersonalWallpaperM1KeyOutcome.Updated
        assertFalse(released.state.awaitingRelease)

        // Default OK cancels without writing; explicit SAVE + fresh OK confirms.
        val defaultOk = handlePersonalWallpaperM1Key(
            opened.copy(awaitingRelease = false),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = true),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.CancelPreview, defaultOk)
        val moved = handlePersonalWallpaperM1Key(
            opened.copy(awaitingRelease = false),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.RIGHT, isDown = true),
        ) as PersonalWallpaperM1KeyOutcome.Updated
        assertEquals(PersonalWallpaperPreviewChoice.SAVE, moved.state.choice)
        val confirm = handlePersonalWallpaperM1Key(
            moved.state,
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = true),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.ConfirmSave, confirm)
        val saving = moved.state.copy(saving = true)
        assertEquals(
            PersonalWallpaperM1KeyOutcome.Consumed,
            handlePersonalWallpaperM1Key(
                saving,
                PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.OK, isDown = true),
            ),
        )
        val back = handlePersonalWallpaperM1Key(
            opened.copy(awaitingRelease = true),
            PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.BACK, isDown = true),
        )
        assertEquals(PersonalWallpaperM1KeyOutcome.CancelPreview, back)
        val preparing = PersonalWallpaperM1UiState.Preparing(opened.source)
        assertEquals(
            PersonalWallpaperM1KeyOutcome.CancelPreparing,
            handlePersonalWallpaperM1Key(
                preparing,
                PersonalWallpaperKeyInput(PersonalWallpaperPhysicalKey.BACK, isDown = true),
            ),
        )
        assertEquals(clock.now, 10_000L)
    }

    @Test
    fun physicalConfirmIsOwnerOnlySingleUseAndRejectsNetworkGuestStaleAndReplay() {
        val (controller, lifecycle, clock) = fixture()
        val owner = PersonalWallpaperOwnerContext("living-room", "life-1", PersonalWallpaperRole.OWNER)
        val preview = (controller.preparePreview(
            owner,
            "transfer-0001",
            makePixels(width = 2, height = 2),
            PersonalWallpaperOrientation.NORMAL,
        ) as PersonalWallpaperPreviewResult.Ready).preview

        // Network/automated confirmations fail closed even with exact bindings.
        for (source in listOf(PhysicalInputSource.NETWORK_COMMAND, PhysicalInputSource.AUTOMATED)) {
            val rejected = controller.confirmPhysically(
                preview,
                owner,
                PhysicalOwnerConfirmation(
                    confirmationId = "net-1",
                    previewId = preview.previewId,
                    roomId = preview.roomId,
                    lifecycleId = preview.lifecycleId,
                    imageId = preview.imageId,
                    imageSha256 = preview.sha256,
                    source = source,
                    approved = true,
                    occurredAtMonotonicMs = clock.now,
                ),
            )
            assertTrue(rejected is PersonalWallpaperConfirmationResult.Rejected)
            assertEquals(
                PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL,
                (rejected as PersonalWallpaperConfirmationResult.Rejected).failure,
            )
        }

        // Guest/family roles cannot even create a preview.
        for (role in listOf(PersonalWallpaperRole.GUEST, PersonalWallpaperRole.FAMILY)) {
            val denied = controller.preparePreview(
                PersonalWallpaperOwnerContext("living-room", "life-1", role),
                "transfer-0001",
                makePixels(width = 2, height = 2),
                PersonalWallpaperOrientation.NORMAL,
            )
            assertTrue(denied is PersonalWallpaperPreviewResult.Rejected)
            assertEquals(
                PersonalWallpaperFailure.NOT_OWNER,
                (denied as PersonalWallpaperPreviewResult.Rejected).failure,
            )
        }

        val confirmed = confirmLocalPhysicalWallpaper(
            controller,
            preview,
            owner,
            confirmationId = "ok-1",
            occurredAtMonotonicMs = clock.now,
        )
        assertTrue(confirmed is PersonalWallpaperConfirmationResult.Confirmed)
        val real = (confirmed as PersonalWallpaperConfirmationResult.Confirmed).confirmed
        val saved = controller.saveConfirmed(owner, real)
        assertTrue("save failed: $saved", saved is PersonalWallpaperSaveResult.Saved)

        // Repeated key/confirmation id and replay of the consumed preview fail.
        val replay = confirmLocalPhysicalWallpaper(
            controller,
            preview,
            owner,
            confirmationId = "ok-1",
            occurredAtMonotonicMs = clock.now,
        )
        assertTrue(replay is PersonalWallpaperConfirmationResult.Rejected)

        val preview2 = (controller.preparePreview(
            owner,
            "transfer-0002",
            makePixels(width = 2, height = 2, seed = 2),
            PersonalWallpaperOrientation.NORMAL,
        ) as PersonalWallpaperPreviewResult.Ready).preview
        val confirmed2 = confirmLocalPhysicalWallpaper(
            controller,
            preview2,
            owner,
            confirmationId = "ok-2",
            occurredAtMonotonicMs = clock.now,
        ) as PersonalWallpaperConfirmationResult.Confirmed
        // Lifecycle change before save rejects the stale confirmation.
        lifecycle.state = io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLifecycle(
            roomId = "living-room",
            lifecycleId = "life-2",
            active = true,
        )
        controller.onLifecycleChanged()
        val stale = controller.saveConfirmed(owner, confirmed2.confirmed)
        assertTrue(stale is PersonalWallpaperSaveResult.Rejected)
        assertEquals(
            PersonalWallpaperFailure.LIFECYCLE_CHANGED,
            (stale as PersonalWallpaperSaveResult.Rejected).failure,
        )
    }
}
