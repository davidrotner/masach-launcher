package io.github.davidrotner.masach.ui.personalwallpaper

import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperController
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperLimits
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperOwnerContext
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperRole
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperValidation
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.personalwallpaper.WallpaperPreview
import io.github.davidrotner.masach.remote.transfers.TransferReceiverState
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole

/**
 * Stable binding of a save-as-wallpaper action to one verified, displayed M1
 * image. Owner-only: guest uploads and stale generations can never become a
 * source even if they remain in the same receiver state object.
 */
data class PersonalWallpaperM1Source(
    val transferId: String,
    val generation: Long,
    val width: Int,
    val height: Int,
) {
    init {
        require(PersonalWallpaperValidation.isValidOpaqueId(
            transferId,
            PersonalWallpaperLimits.MAX_IMAGE_ID_LENGTH,
        )) { "transferId" }
        require(generation >= 0L) { "generation" }
        require(width in 1..PersonalWallpaperLimits.MAX_SIDE) { "width" }
        require(height in 1..PersonalWallpaperLimits.MAX_SIDE) { "height" }
        require(width.toLong() * height.toLong() <= PersonalWallpaperLimits.MAX_PIXELS) { "pixels" }
    }

    fun matches(state: TransferReceiverState): Boolean = fromState(state) == this

    override fun toString(): String =
        "PersonalWallpaperM1Source(transferId=$transferId,generation=$generation," +
            "${width}x$height)"

    companion object {
        fun fromState(state: TransferReceiverState): PersonalWallpaperM1Source? {
            if (!state.displaying) return null
            if (state.requesterRole != TransferRequesterRole.ROOM_OWNER) return null
            val transferId = state.transferId ?: return null
            if (!PersonalWallpaperValidation.isValidOpaqueId(
                    transferId,
                    PersonalWallpaperLimits.MAX_IMAGE_ID_LENGTH,
                )
            ) {
                return null
            }
            val width = state.width ?: return null
            val height = state.height ?: return null
            if (width !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
            if (height !in 1..PersonalWallpaperLimits.MAX_SIDE) return null
            if (width.toLong() * height.toLong() > PersonalWallpaperLimits.MAX_PIXELS) return null
            return PersonalWallpaperM1Source(
                transferId = transferId,
                generation = state.generation,
                width = width,
                height = height,
            )
        }
    }
}

enum class PersonalWallpaperPreviewChoice {
    CANCEL,
    SAVE,
}

enum class PersonalWallpaperPhysicalKey {
    OK,
    BACK,
    LEFT,
    RIGHT,
    OTHER,
}

data class PersonalWallpaperKeyInput(
    val key: PersonalWallpaperPhysicalKey,
    val isDown: Boolean,
    val repeatCount: Int = 0,
    val isLongPress: Boolean = false,
)

/**
 * M1 save-as-wallpaper UI state. The preview is memory-only and belongs to one
 * exact source generation. It opens with CANCEL selected and requires a fresh
 * physical OK press (release + new repeatCount==0 keydown) to save; Back or OK
 * on the default CANCEL selection cancels without writing.
 */
sealed interface PersonalWallpaperM1UiState {
    data object Idle : PersonalWallpaperM1UiState

    data class Preparing(
        val source: PersonalWallpaperM1Source,
    ) : PersonalWallpaperM1UiState

    data class Previewing(
        val sessionId: Long,
        val source: PersonalWallpaperM1Source,
        val preview: WallpaperPreview,
        val owner: PersonalWallpaperOwnerContext,
        val choice: PersonalWallpaperPreviewChoice = PersonalWallpaperPreviewChoice.CANCEL,
        val awaitingRelease: Boolean = true,
        val saving: Boolean = false,
    ) : PersonalWallpaperM1UiState

    fun sourceOrNull(): PersonalWallpaperM1Source? = when (this) {
        Idle -> null
        is Preparing -> source
        is Previewing -> source
    }
}

sealed interface PersonalWallpaperM1KeyOutcome {
    data object Consumed : PersonalWallpaperM1KeyOutcome

    data class Updated(
        val state: PersonalWallpaperM1UiState.Previewing,
    ) : PersonalWallpaperM1KeyOutcome

    data object CancelPreparing : PersonalWallpaperM1KeyOutcome

    data object CancelPreview : PersonalWallpaperM1KeyOutcome

    data object ConfirmSave : PersonalWallpaperM1KeyOutcome
}

/**
 * Pure physical-key reducer for the local M1 preview modal. Remote commands
 * never call this function. Only a new physical OK keydown, after the opening
 * key was released, on the explicitly selected SAVE action produces
 * [PersonalWallpaperM1KeyOutcome.ConfirmSave]; repeated keys and long-press
 * repeats are always consumed without confirming.
 */
fun handlePersonalWallpaperM1Key(
    state: PersonalWallpaperM1UiState,
    input: PersonalWallpaperKeyInput,
): PersonalWallpaperM1KeyOutcome {
    if (state is PersonalWallpaperM1UiState.Preparing) {
        if (input.isDown && input.key == PersonalWallpaperPhysicalKey.BACK &&
            input.repeatCount == 0 && !input.isLongPress
        ) {
            return PersonalWallpaperM1KeyOutcome.CancelPreparing
        }
        return PersonalWallpaperM1KeyOutcome.Consumed
    }
    val previewing = state as? PersonalWallpaperM1UiState.Previewing
        ?: return PersonalWallpaperM1KeyOutcome.Consumed
    if (previewing.saving) return PersonalWallpaperM1KeyOutcome.Consumed

    if (!input.isDown) {
        if (previewing.awaitingRelease) {
            return PersonalWallpaperM1KeyOutcome.Updated(
                previewing.copy(awaitingRelease = false),
            )
        }
        return PersonalWallpaperM1KeyOutcome.Consumed
    }

    if (input.key == PersonalWallpaperPhysicalKey.BACK) {
        if (input.repeatCount != 0 || input.isLongPress) {
            return PersonalWallpaperM1KeyOutcome.Consumed
        }
        return PersonalWallpaperM1KeyOutcome.CancelPreview
    }
    if (input.repeatCount != 0 || input.isLongPress) {
        return PersonalWallpaperM1KeyOutcome.Consumed
    }
    if (previewing.awaitingRelease) {
        return PersonalWallpaperM1KeyOutcome.Consumed
    }
    return when (input.key) {
        PersonalWallpaperPhysicalKey.LEFT,
        PersonalWallpaperPhysicalKey.RIGHT,
        -> PersonalWallpaperM1KeyOutcome.Updated(
            previewing.copy(
                choice = when (previewing.choice) {
                    PersonalWallpaperPreviewChoice.CANCEL -> PersonalWallpaperPreviewChoice.SAVE
                    PersonalWallpaperPreviewChoice.SAVE -> PersonalWallpaperPreviewChoice.CANCEL
                },
            ),
        )
        PersonalWallpaperPhysicalKey.OK -> when (previewing.choice) {
            PersonalWallpaperPreviewChoice.CANCEL -> PersonalWallpaperM1KeyOutcome.CancelPreview
            PersonalWallpaperPreviewChoice.SAVE -> PersonalWallpaperM1KeyOutcome.ConfirmSave
        }
        PersonalWallpaperPhysicalKey.BACK,
        PersonalWallpaperPhysicalKey.OTHER,
        -> PersonalWallpaperM1KeyOutcome.Consumed
    }
}

/**
 * Builds the physical-owner confirmation only from the local physical OK
 * handler and calls the controller. Network/automated sources are deliberately
 * not accepted by this helper; tests verify such confirmations are rejected by
 * the controller when constructed directly.
 */
fun confirmLocalPhysicalWallpaper(
    controller: PersonalWallpaperController,
    preview: WallpaperPreview,
    owner: PersonalWallpaperOwnerContext,
    confirmationId: String,
    occurredAtMonotonicMs: Long,
): PersonalWallpaperConfirmationResult {
    if (owner.role != PersonalWallpaperRole.OWNER) {
        return PersonalWallpaperConfirmationResult.Rejected(
            io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure.NOT_OWNER,
        )
    }
    val confirmation = PhysicalOwnerConfirmation(
        confirmationId = confirmationId,
        previewId = preview.previewId,
        roomId = preview.roomId,
        lifecycleId = preview.lifecycleId,
        imageId = preview.imageId,
        imageSha256 = preview.sha256,
        source = PhysicalInputSource.LOCAL_PHYSICAL_OK,
        approved = true,
        occurredAtMonotonicMs = occurredAtMonotonicMs,
    )
    return controller.confirmPhysically(preview, owner, confirmation)
}
