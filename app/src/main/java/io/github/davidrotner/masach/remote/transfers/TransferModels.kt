package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import java.time.Instant

/**
 * Frozen limits from contracts/v1/policies/constants.json and SPEC M2/M3.
 * Only still images (JPEG/PNG) are enabled in this receiver; HEIC and video
 * are deliberately rejected until decoder support is proven on device.
 */
object TransferContract {
    const val PROTOCOL_VERSION: String = "1.0"
    const val IMAGE_MAX_BYTES: Long = 26_214_400L
    const val IMAGE_MAX_PIXELS: Long = 50_000_000L
    const val VIDEO_MAX_BYTES: Long = 524_288_000L
    const val MAX_IMAGE_SIDE: Int = 32_768
    const val MAX_CHUNK_BYTES: Int = 4_194_304
    const val STREAM_BUFFER_BYTES: Int = 65_536
    const val UNUSED_TEMP_DELETE_SECONDS: Long = 900L
    const val ABSOLUTE_EXPIRY_SECONDS: Long = 7_200L
    const val MAX_HEADER_BYTES: Int = 1_048_576
    const val MAX_RESPONSE_HEADER_BYTES: Int = 2_048
    const val MAX_JSON_CHARS: Int = 65_536
    const val MAX_APPROVAL_RESPONSE_BYTES: Int = 65_536

    // Matches the hub Timing default for a pending guest item; the server
    // frame carries no expiry field, so the receiver expires prompts locally.
    const val GUEST_APPROVAL_TIMEOUT_SECONDS: Long = 30L

    // Display decode is bounded independently of the accepted 50 MP original.
    const val DECODED_MAX_SIDE: Int = 2_048
    const val DECODED_MAX_PIXELS: Long = 4_194_304L

    private val OPAQUE_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{7,127}$")
    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    fun isOpaqueId(value: String): Boolean =
        value.length in 8..128 && OPAQUE_ID.matches(value)

    fun isSha256Hex(value: String): Boolean = SHA256_HEX.matches(value)
}

/** Supported still-image wire types for the first 2.2 receiver. */
enum class TransferMediaType(val wire: String) {
    JPEG("image/jpeg"),
    PNG("image/png");

    companion object {
        fun fromWire(value: String): TransferMediaType? =
            values().firstOrNull { it.wire == value }
    }
}

/** Transfer source roles that may target the TV receiver. */
enum class TransferRequesterRole(val wire: String) {
    ROOM_OWNER("room_owner"),
    GUEST_SHARE("guest_share");

    companion object {
        fun fromWire(value: String): TransferRequesterRole? =
            values().firstOrNull { it.wire == value }
    }
}

/**
 * Target-bound receipt returned by the hub for a ready transfer.
 * Every field is validated before any content fetch is considered.
 */
data class TransferReceipt(
    val receiptId: String,
    val transferId: String,
    val targetDeviceId: String,
    val mediaType: TransferMediaType,
    val sizeBytes: Long,
    val sha256: String,
    val readyAt: Instant,
    val expiresAt: Instant,
) {
    init {
        require(TransferContract.isOpaqueId(receiptId)) { "receiptId" }
        require(TransferContract.isOpaqueId(transferId)) { "transferId" }
        require(TransferContract.isOpaqueId(targetDeviceId)) { "targetDeviceId" }
        require(mediaType == TransferMediaType.JPEG || mediaType == TransferMediaType.PNG) {
            "unsupported_media_type"
        }
        require(sizeBytes in 1..TransferContract.IMAGE_MAX_BYTES) { "sizeBytes" }
        require(TransferContract.isSha256Hex(sha256)) { "sha256" }
        require(expiresAt.isAfter(readyAt)) { "receipt_expiry" }
    }

    override fun toString(): String =
        "TransferReceipt(transferId=$transferId,targetDeviceId=$targetDeviceId," +
            "mediaType=${mediaType.wire},sizeBytes=$sizeBytes,readyAt=$readyAt," +
            "expiresAt=$expiresAt,digest=redacted)"
}

/**
 * Trusted local integration envelope combining a typed hub receipt with the
 * room and source role supplied by the authenticated hub path. The receiver
 * verifies room/device binding again against the paired TV identity.
 */
data class IncomingTransfer(
    val receipt: TransferReceipt,
    val roomId: String,
    val requesterRole: TransferRequesterRole,
    /**
     * True only when the paired server session already obtained the single
     * physical remote approval through the real mTLS approval endpoint for
     * this exact media type/size/SHA-256 digest.
     */
    val guestApprovalSatisfied: Boolean = false,
) {
    init {
        require(TransferContract.isOpaqueId(roomId)) { "roomId" }
        require(!guestApprovalSatisfied || requesterRole == TransferRequesterRole.GUEST_SHARE) {
            "guestApprovalSatisfied requires guest_share"
        }
    }

    val requiresGuestApproval: Boolean
        get() = requesterRole == TransferRequesterRole.GUEST_SHARE && !guestApprovalSatisfied

    /**
     * Local absolute display deadline. It never extends past the hub receipt
     * expiry, the 15-minute unused-temp window after readyAt, or 15 minutes
     * from the moment the receiver was offered the item.
     */
    fun effectiveDeadline(offeredAt: Instant): Instant {
        val unusedAfterReady = receipt.readyAt.plusSeconds(TransferContract.UNUSED_TEMP_DELETE_SECONDS)
        val unusedAfterOffer = offeredAt.plusSeconds(TransferContract.UNUSED_TEMP_DELETE_SECONDS)
        return minOf(receipt.expiresAt, unusedAfterReady, unusedAfterOffer)
    }

    override fun toString(): String =
        "IncomingTransfer(transferId=${receipt.transferId},roomId=$roomId," +
            "requesterRole=${requesterRole.wire},mediaType=${receipt.mediaType.wire}," +
            "sizeBytes=${receipt.sizeBytes},digest=redacted)"
}

/**
 * Immutable pairing identity used by the receiver. Production creates this
 * from the verified [TvClientIdentity], so deviceId, roomId, original hub
 * origin and certificate validity window cannot be supplied by a caller.
 */
data class TransferReceiverBinding(
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val serverOrigin: ServerOrigin,
    val notBefore: Instant,
    val notAfter: Instant,
) {
    init {
        require(TransferContract.isOpaqueId(deviceId)) { "deviceId" }
        require(TransferContract.isOpaqueId(roomId)) { "roomId" }
        require(roomName.length <= 128) { "roomName" }
        require(notAfter.isAfter(notBefore)) { "certificate_window" }
    }

    fun isCertificateValidAt(now: Instant): Boolean =
        !now.isBefore(notBefore) && now.isBefore(notAfter)

    fun matches(item: IncomingTransfer): Boolean =
        item.roomId == roomId && item.receipt.targetDeviceId == deviceId

    override fun toString(): String =
        "TransferReceiverBinding(deviceId=$deviceId,roomId=$roomId,redacted)"

    companion object {
        fun fromIdentity(identity: TvClientIdentity): TransferReceiverBinding =
            TransferReceiverBinding(
                deviceId = identity.deviceId,
                roomId = identity.roomId,
                roomName = identity.roomName,
                serverOrigin = identity.serverOrigin,
                notBefore = identity.notBefore,
                notAfter = identity.notAfter,
            )
    }
}

/** Fixed, data-free failure codes; never contain paths, URLs, bytes or hashes. */
enum class TransferFailureCode {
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
    DIGEST_MISMATCH,
    MIME_MAGIC_MISMATCH,
    MALFORMED_IMAGE,
    INVALID_DIMENSIONS,
    DECODE_FAILED,
    STORAGE_ERROR,
    CLEANUP_FAILED,
    CANCELLED,
    INVALID_WIRE,
    STALE_SESSION,
}

enum class TransferStopReason {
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

enum class TransferReceiverPhase {
    IDLE,
    AWAITING_GUEST_APPROVAL,
    READY_TO_FETCH,
    FETCHING,
    DISPLAYING,
    FAILED,
    STOPPED,
}

/** Sync visual teardown port; implementations release native resources on close. */
interface DecodedTransferImage : AutoCloseable {
    val width: Int
    val height: Int
}

/**
 * Redacted receiver state exposed to Compose/integration. The decoded image
 * is only present while [phase] is DISPLAYING and is cleared synchronously on
 * stop, revoke, expiry or failure.
 */
data class TransferReceiverState(
    val phase: TransferReceiverPhase = TransferReceiverPhase.IDLE,
    val transferId: String? = null,
    val mediaType: TransferMediaType? = null,
    val requesterRole: TransferRequesterRole? = null,
    val sizeBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val expiresAt: Instant? = null,
    val failure: TransferFailureCode? = null,
    val stopReason: TransferStopReason? = null,
    val generation: Long = 0L,
    val guestApprovalGranted: Boolean = false,
    val image: DecodedTransferImage? = null,
) {
    val displaying: Boolean get() = phase == TransferReceiverPhase.DISPLAYING && image != null
    val needsGuestApproval: Boolean get() = phase == TransferReceiverPhase.AWAITING_GUEST_APPROVAL

    override fun toString(): String =
        "TransferReceiverState(phase=$phase,transferId=$transferId," +
            "mediaType=$mediaType,requesterRole=$requesterRole,sizeBytes=$sizeBytes," +
            "width=$width,height=$height,expiresAt=$expiresAt,failure=$failure," +
            "stopReason=$stopReason,generation=$generation," +
            "guestApprovalGranted=$guestApprovalGranted," +
            "image=${if (image != null) "present" else "none"},redacted)"
}

/** Explicit physical-remote-only approval source. Network commands never approve. */
enum class TransferApprovalSource {
    PHYSICAL_REMOTE,
    NETWORK_COMMAND,
}


/** Authenticated WSS connection identity supplied by the already-verified socket. */
data class TransferSocketContext(
    val connectionId: String,
    val instanceId: String,
) {
    init {
        require(TransferContract.isOpaqueId(connectionId)) { "connectionId" }
        require(TransferContract.isOpaqueId(instanceId)) { "instanceId" }
    }

    override fun toString(): String =
        "TransferSocketContext(connectionId=$connectionId,instanceId=$instanceId)"
}

/**
 * Strictly parsed hub -> TV WSS transfer events matching ws-server.schema.json.
 * Connection/instance and paired room/device binding are checked separately by
 * [TransferServerSession] against the authenticated socket and local pairing.
 */
sealed interface TransferServerEvent {
    data class Ready(
        val connectionId: String,
        val targetInstanceId: String,
        val deviceId: String,
        val roomId: String,
        val requesterRole: TransferRequesterRole,
        val receipt: TransferReceipt,
    ) : TransferServerEvent {
        init {
            require(TransferContract.isOpaqueId(roomId)) { "roomId" }
        }

        override fun toString(): String =
            "TransferServerEvent.Ready(roomId=$roomId," +
                "requesterRole=${requesterRole.wire},deviceId=$deviceId,receipt=$receipt)"
    }

    data class ApprovalRequired(
        val connectionId: String,
        val targetInstanceId: String,
        val requestId: String,
        val grantId: String,
        val mediaType: TransferMediaType,
        val sizeBytes: Long,
        val sha256: String,
    ) : TransferServerEvent {
        init {
            require(TransferContract.isOpaqueId(requestId)) { "requestId" }
            require(TransferContract.isOpaqueId(grantId)) { "grantId" }
            require(sizeBytes in 1..TransferContract.IMAGE_MAX_BYTES) { "sizeBytes" }
            require(TransferContract.isSha256Hex(sha256)) { "sha256" }
        }

        override fun toString(): String =
            "TransferServerEvent.ApprovalRequired(requestId=$requestId," +
                "mediaType=${mediaType.wire},sizeBytes=$sizeBytes,digest=redacted)"
    }
}

enum class TransferApprovalDecision(val wire: String) {
    APPROVE("approve"),
    REJECT("reject");

    companion object {
        fun fromWire(value: String): TransferApprovalDecision? =
            values().firstOrNull { it.wire == value }
    }
}

/** Strictly parsed POST /v1/tv/transfers/approvals/{requestId} response. */
data class TransferApprovalDecisionResponse(
    val requestId: String,
    val decision: TransferApprovalDecision,
    val decidedAt: Instant,
) {
    init {
        require(TransferContract.isOpaqueId(requestId)) { "requestId" }
    }

    override fun toString(): String =
        "TransferApprovalDecisionResponse(requestId=$requestId," +
            "decision=${decision.wire},decidedAt=$decidedAt)"
}

/** Local physical-remote prompt derived from transfer.approval_required. */
data class TransferGuestApprovalPrompt(
    val requestId: String,
    val grantId: String,
    val mediaType: TransferMediaType,
    val sizeBytes: Long,
    val sha256: String,
    val receivedAt: Instant,
    val expiresAt: Instant,
) {
    init {
        require(TransferContract.isOpaqueId(requestId)) { "requestId" }
        require(TransferContract.isOpaqueId(grantId)) { "grantId" }
        require(sizeBytes in 1..TransferContract.IMAGE_MAX_BYTES) { "sizeBytes" }
        require(TransferContract.isSha256Hex(sha256)) { "sha256" }
        require(expiresAt.isAfter(receivedAt)) { "expiresAt" }
    }

    override fun toString(): String =
        "TransferGuestApprovalPrompt(requestId=$requestId," +
            "mediaType=${mediaType.wire},sizeBytes=$sizeBytes,digest=redacted)"
}

sealed interface TransferServerFrameOutcome {
    data class Offered(val outcome: TransferOfferOutcome) : TransferServerFrameOutcome
    data class GuestApprovalPrompted(val prompt: TransferGuestApprovalPrompt) : TransferServerFrameOutcome
    data class Rejected(val failure: TransferFailureCode) : TransferServerFrameOutcome
}

sealed interface TransferGuestApprovalOutcome {
    data class Submitted(
        val requestId: String,
        val decision: TransferApprovalDecision,
        val decidedAt: Instant,
    ) : TransferGuestApprovalOutcome

    data class Rejected(val failure: TransferFailureCode) : TransferGuestApprovalOutcome
    data class Failed(val failure: TransferFailureCode) : TransferGuestApprovalOutcome
}

sealed interface TransferOfferOutcome {
    data class AwaitingGuestApproval(
        val transferId: String,
        val mediaType: TransferMediaType,
        val sizeBytes: Long,
        val expiresAt: Instant,
    ) : TransferOfferOutcome

    data class ReadyToFetch(
        val transferId: String,
        val mediaType: TransferMediaType,
        val sizeBytes: Long,
        val expiresAt: Instant,
    ) : TransferOfferOutcome

    data class Rejected(val failure: TransferFailureCode) : TransferOfferOutcome
}

sealed interface TransferApprovalOutcome {
    data class Approved(val transferId: String) : TransferApprovalOutcome
    data class Rejected(val failure: TransferFailureCode) : TransferApprovalOutcome
}

sealed interface TransferFetchOutcome {
    data class Displaying(
        val transferId: String,
        val mediaType: TransferMediaType,
        val width: Int,
        val height: Int,
    ) : TransferFetchOutcome

    data class Rejected(val failure: TransferFailureCode) : TransferFetchOutcome
    data class Failed(val failure: TransferFailureCode) : TransferFetchOutcome
    data object Cancelled : TransferFetchOutcome
}
