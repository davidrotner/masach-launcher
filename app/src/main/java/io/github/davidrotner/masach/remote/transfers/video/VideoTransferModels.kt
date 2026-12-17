package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import java.time.Instant

/**
 * Frozen TV-side limits and protocol values for the SPEC M2/M3 private-hub
 * MP4 receiver. This package does not use the public link/URL policy: its
 * only network destination is the paired hub's exact mTLS content endpoint.
 */
object VideoTransferContract {
    const val PROTOCOL_VERSION: String = "1.0"
    const val MEDIA_TYPE_MP4: String = "video/mp4"
    const val VIDEO_MAX_BYTES: Long = 524_288_000L
    const val VIDEO_MAX_LONG_SIDE: Int = 1_920
    const val VIDEO_MAX_SHORT_SIDE: Int = 1_080
    const val VIDEO_MAX_FPS: Double = 30.0
    const val STREAM_BUFFER_BYTES: Int = 65_536
    const val MAX_JSON_CHARS: Int = 65_536
    const val MAX_APPROVAL_RESPONSE_BYTES: Int = 65_536
    const val UNUSED_TEMP_DELETE_SECONDS: Long = 900L
    const val ABSOLUTE_EXPIRY_SECONDS: Long = 7_200L
    const val GUEST_APPROVAL_TIMEOUT_SECONDS: Long = 30L
    const val SEEK_STEP_MS: Long = 10_000L

    private val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    fun isOpaqueId(value: String): Boolean =
        value.length in 8..128 && OPAQUE_ID.matches(value)

    fun isSha256Hex(value: String): Boolean = SHA256_HEX.matches(value)
}

/** Only MP4/H.264/AAC is accepted for uploaded videos in this phase. */
enum class VideoTransferMediaType(val wire: String) {
    MP4("video/mp4");

    companion object {
        fun fromWire(value: String): VideoTransferMediaType? =
            values().firstOrNull { it.wire == value }
    }
}

/** Target-bound receipt returned by the hub for a verified video. */
data class VideoTransferReceipt(
    val receiptId: String,
    val transferId: String,
    val targetDeviceId: String,
    val mediaType: VideoTransferMediaType,
    val sizeBytes: Long,
    val sha256: String,
    val readyAt: Instant,
    val expiresAt: Instant,
) {
    init {
        require(VideoTransferContract.isOpaqueId(receiptId)) { "receiptId" }
        require(VideoTransferContract.isOpaqueId(transferId)) { "transferId" }
        require(VideoTransferContract.isOpaqueId(targetDeviceId)) { "targetDeviceId" }
        require(mediaType == VideoTransferMediaType.MP4) { "unsupported_media_type" }
        require(sizeBytes in 1..VideoTransferContract.VIDEO_MAX_BYTES) { "sizeBytes" }
        require(VideoTransferContract.isSha256Hex(sha256)) { "sha256" }
        require(expiresAt.isAfter(readyAt)) { "receipt_expiry" }
    }

    override fun toString(): String =
        "VideoTransferReceipt(transferId=$transferId,targetDeviceId=$targetDeviceId," +
            "mediaType=${mediaType.wire},sizeBytes=$sizeBytes,readyAt=$readyAt," +
            "expiresAt=$expiresAt,digest=redacted)"
}

/**
 * Receiver envelope binding the hub receipt to the authenticated room and
 * source role. The receiver rechecks room/device/certificate binding against
 * the paired mTLS identity before any prompt or playback work.
 */
data class VideoIncomingTransfer(
    val receipt: VideoTransferReceipt,
    val roomId: String,
    val requesterRole: TransferRequesterRole,
    val guestApprovalSatisfied: Boolean = false,
) {
    init {
        require(VideoTransferContract.isOpaqueId(roomId)) { "roomId" }
        require(!guestApprovalSatisfied || requesterRole == TransferRequesterRole.GUEST_SHARE) {
            "guestApprovalSatisfied requires guest_share"
        }
    }

    val requiresGuestApproval: Boolean
        get() = requesterRole == TransferRequesterRole.GUEST_SHARE && !guestApprovalSatisfied

    /** Local absolute play deadline aligned with the image receiver. */
    fun effectiveDeadline(offeredAt: Instant): Instant {
        val unusedAfterReady = receipt.readyAt.plusSeconds(VideoTransferContract.UNUSED_TEMP_DELETE_SECONDS)
        val unusedAfterOffer = offeredAt.plusSeconds(VideoTransferContract.UNUSED_TEMP_DELETE_SECONDS)
        return minOf(receipt.expiresAt, unusedAfterReady, unusedAfterOffer)
    }

    override fun toString(): String =
        "VideoIncomingTransfer(transferId=${receipt.transferId},roomId=$roomId," +
            "requesterRole=${requesterRole.wire},mediaType=${receipt.mediaType.wire}," +
            "sizeBytes=${receipt.sizeBytes},digest=redacted)"
}

/** Closed data-free failure vocabulary for the video receiver. */
enum class VideoTransferFailureCode {
    INVALID_RECEIPT,
    UNSUPPORTED_MEDIA_TYPE,
    ROOM_MISMATCH,
    TARGET_DEVICE_MISMATCH,
    IDENTITY_CERTIFICATE_INVALID,
    TRANSFER_EXPIRED,
    BUSY,
    NOT_READY,
    NOT_APPROVED,
    GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
    GUEST_APPROVAL_MISMATCH,
    GUEST_APPROVAL_REJECTED,
    REDIRECT_FORBIDDEN,
    UNAUTHORIZED,
    FORBIDDEN,
    NOT_FOUND,
    CONFLICT,
    HTTP_ERROR,
    UNSUPPORTED_RESPONSE,
    UNSUPPORTED_CONTENT_ENCODING,
    ENDPOINT_REJECTED,
    TLS_VERIFICATION_FAILED,
    TRANSPORT_FAILURE,
    SIZE_MISMATCH,
    RANGE_UNSUPPORTED,
    RANGE_NOT_SATISFIABLE,
    CONTENT_RANGE_MISMATCH,
    CONTENT_LENGTH_MISMATCH,
    INVALID_RANGE,
    LIMIT_EXCEEDED,
    UNSUPPORTED_CODEC,
    UNSUPPORTED_TRACKS,
    DRM_NOT_ALLOWED,
    HDR_NOT_ALLOWED,
    VIDEO_LIMITS_EXCEEDED,
    INVALID_DIMENSIONS,
    PLAYER_ERROR,
    CANCELLED,
    INVALID_WIRE,
    STALE_SESSION,
}

enum class VideoTransferStopReason {
    PHYSICAL_STOP,
    CONNECTION_LOST,
    PAIRING_REVOKED,
    AUTHORIZATION_REVOKED,
    EXPIRED,
    IDENTITY_EXPIRED,
    LIFECYCLE_STOP,
    GUEST_REJECTED,
    CANCELLED,
}

enum class VideoTransferReceiverPhase {
    IDLE,
    AWAITING_GUEST_APPROVAL,
    READY_TO_PLAY,
    OPENING,
    PLAYING,
    PAUSED,
    ENDED,
    FAILED,
    STOPPED,
}

/**
 * Redacted receiver state exposed to Home/integration. [playing] is true only
 * after Media3's real first rendered frame for the current generation. No URL,
 * digest or media bytes are retained in this state or its string form.
 */
data class VideoTransferReceiverState(
    val phase: VideoTransferReceiverPhase = VideoTransferReceiverPhase.IDLE,
    val transferId: String? = null,
    val mediaType: VideoTransferMediaType? = null,
    val requesterRole: TransferRequesterRole? = null,
    val sizeBytes: Long? = null,
    val expiresAt: Instant? = null,
    val failure: VideoTransferFailureCode? = null,
    val stopReason: VideoTransferStopReason? = null,
    val generation: Long = 0L,
    val guestApprovalGranted: Boolean = false,
    val firstFrameRendered: Boolean = false,
    val videoWidth: Int? = null,
    val videoHeight: Int? = null,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
) {
    val active: Boolean
        get() = when (phase) {
            VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL,
            VideoTransferReceiverPhase.READY_TO_PLAY,
            VideoTransferReceiverPhase.OPENING,
            VideoTransferReceiverPhase.PLAYING,
            VideoTransferReceiverPhase.PAUSED,
            VideoTransferReceiverPhase.ENDED,
            -> true
            VideoTransferReceiverPhase.IDLE,
            VideoTransferReceiverPhase.FAILED,
            VideoTransferReceiverPhase.STOPPED,
            -> false
        }

    val needsGuestApproval: Boolean
        get() = phase == VideoTransferReceiverPhase.AWAITING_GUEST_APPROVAL

    /** Only a real first rendered video frame may report playing. */
    val playing: Boolean
        get() = phase == VideoTransferReceiverPhase.PLAYING && firstFrameRendered

    /** Whether a Media3 PlayerView/surface should be mounted. */
    val playerVisible: Boolean
        get() = when (phase) {
            VideoTransferReceiverPhase.OPENING,
            VideoTransferReceiverPhase.PLAYING,
            VideoTransferReceiverPhase.PAUSED,
            VideoTransferReceiverPhase.ENDED,
            -> true
            else -> false
        }

    override fun toString(): String =
        "VideoTransferReceiverState(phase=$phase,transferId=$transferId," +
            "mediaType=$mediaType,requesterRole=$requesterRole,sizeBytes=$sizeBytes," +
            "expiresAt=$expiresAt,failure=$failure,stopReason=$stopReason," +
            "generation=$generation,guestApprovalGranted=$guestApprovalGranted," +
            "firstFrameRendered=$firstFrameRendered,videoWidth=$videoWidth," +
            "videoHeight=$videoHeight,positionMs=$positionMs,durationMs=$durationMs,redacted)"
}

/** Local physical-remote prompt derived from `transfer.approval_required`. */
data class VideoGuestApprovalPrompt(
    val requestId: String,
    val grantId: String,
    val mediaType: VideoTransferMediaType,
    val sizeBytes: Long,
    val sha256: String,
    val receivedAt: Instant,
    val expiresAt: Instant,
) {
    init {
        require(VideoTransferContract.isOpaqueId(requestId)) { "requestId" }
        require(VideoTransferContract.isOpaqueId(grantId)) { "grantId" }
        require(mediaType == VideoTransferMediaType.MP4) { "unsupported_media_type" }
        require(sizeBytes in 1..VideoTransferContract.VIDEO_MAX_BYTES) { "sizeBytes" }
        require(VideoTransferContract.isSha256Hex(sha256)) { "sha256" }
        require(expiresAt.isAfter(receivedAt)) { "expiresAt" }
    }

    override fun toString(): String =
        "VideoGuestApprovalPrompt(requestId=$requestId,mediaType=${mediaType.wire}," +
            "sizeBytes=$sizeBytes,digest=redacted)"
}

sealed interface VideoTransferServerEvent {
    data class Ready(
        val connectionId: String,
        val targetInstanceId: String,
        val deviceId: String,
        val roomId: String,
        val requesterRole: TransferRequesterRole,
        val receipt: VideoTransferReceipt,
    ) : VideoTransferServerEvent {
        init {
            require(VideoTransferContract.isOpaqueId(roomId)) { "roomId" }
        }

        override fun toString(): String =
            "VideoTransferServerEvent.Ready(roomId=$roomId," +
                "requesterRole=${requesterRole.wire},deviceId=$deviceId,receipt=$receipt)"
    }

    data class ApprovalRequired(
        val connectionId: String,
        val targetInstanceId: String,
        val requestId: String,
        val grantId: String,
        val mediaType: VideoTransferMediaType,
        val sizeBytes: Long,
        val sha256: String,
    ) : VideoTransferServerEvent {
        init {
            require(VideoTransferContract.isOpaqueId(requestId)) { "requestId" }
            require(VideoTransferContract.isOpaqueId(grantId)) { "grantId" }
            require(mediaType == VideoTransferMediaType.MP4) { "unsupported_media_type" }
            require(sizeBytes in 1..VideoTransferContract.VIDEO_MAX_BYTES) { "sizeBytes" }
            require(VideoTransferContract.isSha256Hex(sha256)) { "sha256" }
        }

        override fun toString(): String =
            "VideoTransferServerEvent.ApprovalRequired(requestId=$requestId," +
                "mediaType=${mediaType.wire},sizeBytes=$sizeBytes,digest=redacted)"
    }
}

sealed interface VideoOfferOutcome {
    data class AwaitingGuestApproval(
        val transferId: String,
        val mediaType: VideoTransferMediaType,
        val sizeBytes: Long,
        val expiresAt: Instant,
    ) : VideoOfferOutcome

    data class ReadyToPlay(
        val transferId: String,
        val mediaType: VideoTransferMediaType,
        val sizeBytes: Long,
        val expiresAt: Instant,
    ) : VideoOfferOutcome

    data class Rejected(val failure: VideoTransferFailureCode) : VideoOfferOutcome
}

sealed interface VideoLocalApprovalOutcome {
    data class Approved(val transferId: String) : VideoLocalApprovalOutcome
    data class Rejected(val failure: VideoTransferFailureCode) : VideoLocalApprovalOutcome
}

sealed interface VideoGuestApprovalOutcome {
    data class Submitted(
        val requestId: String,
        val decision: TransferApprovalDecision,
        val decidedAt: Instant,
    ) : VideoGuestApprovalOutcome

    data class Rejected(val failure: VideoTransferFailureCode) : VideoGuestApprovalOutcome
    data class Failed(val failure: VideoTransferFailureCode) : VideoGuestApprovalOutcome
}

sealed interface VideoServerFrameOutcome {
    data class Offered(val outcome: VideoOfferOutcome) : VideoServerFrameOutcome
    data class GuestApprovalPrompted(val prompt: VideoGuestApprovalPrompt) : VideoServerFrameOutcome
    data class Rejected(val failure: VideoTransferFailureCode) : VideoServerFrameOutcome
}

sealed interface VideoPlaybackStartOutcome {
    data class Opening(val transferId: String) : VideoPlaybackStartOutcome
    data class Rejected(val failure: VideoTransferFailureCode) : VideoPlaybackStartOutcome
    data class Failed(val failure: VideoTransferFailureCode) : VideoPlaybackStartOutcome
}

/** Physical-remote keys the shared Home input owner may route to the receiver. */
enum class VideoRemoteKey {
    PLAY_PAUSE,
    SEEK_BACK,
    SEEK_FORWARD,
    STOP,
}
