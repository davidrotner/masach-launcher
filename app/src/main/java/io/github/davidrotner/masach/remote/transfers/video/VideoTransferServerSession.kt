package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision
import io.github.davidrotner.masach.remote.transfers.TransferApprovalEndpoint
import io.github.davidrotner.masach.remote.transfers.TransferApprovalRequest
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSubmitResult
import io.github.davidrotner.masach.remote.transfers.TransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.TransferCancelSignal
import io.github.davidrotner.masach.remote.transfers.TransferFailureCode
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import io.github.davidrotner.masach.remote.transfers.TransferSocketContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Authenticated video transfer session aligned with the hub's actual 2.2
 * video wire and the image receiver's security model.
 *
 * - Parses only `video/mp4` `transfer.ready` / `transfer.approval_required`
 *   frames and binds them to the authenticated socket connection/instance and
 *   paired room/device/certificate identity before offering anything.
 * - Guest items never start playback before the single physical-remote
 *   approval through the mTLS `POST /v1/tv/transfers/approvals/{requestId}`
 *   endpoint. Network-command approval is rejected without I/O.
 * - Cleanup hooks clear pending prompts/approval history and stop/cancel the
 *   Media3 receiver on disconnect, pairing/authorization revoke or lifecycle
 *   stop. Blocking approval network I/O must run off the main thread.
 */
class VideoTransferServerSession(
    val binding: TransferReceiverBinding,
    val controller: VideoTransferReceiverController,
    private val approvalTransport: TransferApprovalTransport,
    private val clock: Clock = Clock.systemUTC(),
    private val guestApprovalTimeout: Duration = Duration.ofSeconds(
        VideoTransferContract.GUEST_APPROVAL_TIMEOUT_SECONDS,
    ),
) {
    private data class DigestKey(
        val mediaType: VideoTransferMediaType,
        val sizeBytes: Long,
        val sha256: String,
    )

    private data class PendingApproval(
        val prompt: VideoGuestApprovalPrompt,
        val digest: DigestKey,
        val cancelSignal: TransferCancelSignal,
        var deciding: Boolean = false,
    )

    private val lock = Any()
    private val _guestApproval = MutableStateFlow<VideoGuestApprovalPrompt?>(null)
    val guestApproval: StateFlow<VideoGuestApprovalPrompt?> = _guestApproval

    private var connection: TransferSocketContext? = null
    private var epoch: Long = 0L
    private val pending = LinkedHashMap<String, PendingApproval>()
    private val approved = ArrayDeque<DigestKey>()
    private val rejected = ArrayDeque<DigestKey>()

    init {
        require(!guestApprovalTimeout.isNegative && !guestApprovalTimeout.isZero) {
            "guestApprovalTimeout"
        }
    }

    /** Called only after socket hello.ack with the verified connection/instance. */
    fun attachConnection(connectionId: String, instanceId: String) {
        val context = TransferSocketContext(connectionId, instanceId)
        val signals: List<TransferCancelSignal>
        synchronized(lock) {
            epoch += 1L
            connection = context
            signals = clearGuestStateLocked()
        }
        signals.forEach { it.cancel() }
    }

    /** Handles one raw hub -> TV video transfer WSS text frame. */
    fun onSocketText(
        text: String,
        now: Instant = Instant.now(clock),
    ): VideoServerFrameOutcome {
        val event = try {
            VideoTransferWire.parseServerEvent(text)
        } catch (_: VideoTransferFormatException) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.INVALID_WIRE)
        }
        return onServerEvent(event, now)
    }

    /** Typed variant for a socket hook that already parsed the video frame. */
    fun onServerEvent(
        event: VideoTransferServerEvent,
        now: Instant = Instant.now(clock),
    ): VideoServerFrameOutcome = when (event) {
        is VideoTransferServerEvent.Ready -> handleReady(event, now)
        is VideoTransferServerEvent.ApprovalRequired -> handleApprovalRequired(event, now)
    }

    private fun handleReady(
        event: VideoTransferServerEvent.Ready,
        now: Instant,
    ): VideoServerFrameOutcome = synchronized(lock) {
        val context = connection
            ?: return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
        if (event.connectionId != context.connectionId ||
            event.targetInstanceId != context.instanceId
        ) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
        }
        if (event.roomId != binding.roomId) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.ROOM_MISMATCH)
        }
        if (event.deviceId != binding.deviceId ||
            event.receipt.targetDeviceId != binding.deviceId
        ) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.TARGET_DEVICE_MISMATCH)
        }
        purgeExpiredLocked(now)
        val digest = DigestKey(
            event.receipt.mediaType,
            event.receipt.sizeBytes,
            event.receipt.sha256,
        )
        var guestApprovalSatisfied = false
        if (event.requesterRole == TransferRequesterRole.GUEST_SHARE) {
            val approvedMatch = approved.indexOfFirst { it == digest }
            if (approvedMatch >= 0) {
                repeat(approvedMatch + 1) { approved.removeFirst() }
                guestApprovalSatisfied = true
            } else if (pending.values.any { it.digest == digest }) {
                return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.NOT_APPROVED)
            } else if (rejected.any { it == digest }) {
                return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.GUEST_APPROVAL_REJECTED)
            }
        }
        val item = VideoIncomingTransfer(
            receipt = event.receipt,
            roomId = event.roomId,
            requesterRole = event.requesterRole,
            guestApprovalSatisfied = guestApprovalSatisfied,
        )
        VideoServerFrameOutcome.Offered(controller.offer(item, now))
    }

    private fun handleApprovalRequired(
        event: VideoTransferServerEvent.ApprovalRequired,
        now: Instant,
    ): VideoServerFrameOutcome = synchronized(lock) {
        val context = connection
            ?: return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
        if (event.connectionId != context.connectionId ||
            event.targetInstanceId != context.instanceId
        ) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
        }
        purgeExpiredLocked(now)
        val existing = pending[event.requestId]
        if (existing != null) {
            return VideoServerFrameOutcome.GuestApprovalPrompted(existing.prompt)
        }
        if (pending.size >= MAX_PENDING_APPROVALS) {
            return VideoServerFrameOutcome.Rejected(VideoTransferFailureCode.BUSY)
        }
        val prompt = VideoGuestApprovalPrompt(
            requestId = event.requestId,
            grantId = event.grantId,
            mediaType = event.mediaType,
            sizeBytes = event.sizeBytes,
            sha256 = event.sha256,
            receivedAt = now,
            expiresAt = now.plus(guestApprovalTimeout),
        )
        pending[event.requestId] = PendingApproval(
            prompt = prompt,
            digest = DigestKey(event.mediaType, event.sizeBytes, event.sha256),
            cancelSignal = TransferCancelSignal(),
        )
        publishPromptLocked()
        VideoServerFrameOutcome.GuestApprovalPrompted(prompt)
    }

    /**
     * Submits the physical remote decision over mTLS to the hub. The caller
     * must already have routed a real local physical OK/Back event; network
     * commands are rejected without I/O. Runs blocking network I/O only
     * outside locks; never call on the Android main thread.
     */
    fun decideGuestApproval(
        requestId: String,
        decision: TransferApprovalDecision,
        source: TransferApprovalSource,
        now: Instant = Instant.now(clock),
    ): VideoGuestApprovalOutcome {
        if (source != TransferApprovalSource.PHYSICAL_REMOTE) {
            return VideoGuestApprovalOutcome.Rejected(
                VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
            )
        }
        val pendingSnapshot: PendingApproval
        val cancelSignal: TransferCancelSignal
        val capturedEpoch: Long
        synchronized(lock) {
            purgeExpiredLocked(now)
            val entry = pending[requestId]
                ?: return VideoGuestApprovalOutcome.Rejected(
                    VideoTransferFailureCode.GUEST_APPROVAL_MISMATCH,
                )
            if (!now.isBefore(entry.prompt.expiresAt)) {
                pending.remove(requestId)
                publishPromptLocked()
                return VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.TRANSFER_EXPIRED)
            }
            if (entry.deciding) {
                return VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.BUSY)
            }
            if (connection == null) {
                return VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
            }
            if (!binding.isCertificateValidAt(now)) {
                return VideoGuestApprovalOutcome.Rejected(
                    VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
            }
            entry.deciding = true
            pendingSnapshot = entry
            cancelSignal = entry.cancelSignal
            capturedEpoch = epoch
        }
        val endpoint = try {
            TransferApprovalEndpoint.fromBinding(binding, requestId)
        } catch (_: Exception) {
            finishDecisionFailure(requestId, pendingSnapshot, capturedEpoch)
            return VideoGuestApprovalOutcome.Failed(VideoTransferFailureCode.ENDPOINT_REJECTED)
        }
        val result = try {
            approvalTransport.submitDecision(
                TransferApprovalRequest(
                    requestId = requestId,
                    decision = decision,
                    endpoint = endpoint,
                    cancelSignal = cancelSignal,
                )
            )
        } catch (_: Throwable) {
            TransferApprovalSubmitResult.Failed(TransferFailureCode.TRANSPORT_FAILURE)
        }
        return when (result) {
            is TransferApprovalSubmitResult.Failed -> {
                val stillCurrent = finishDecisionFailure(requestId, pendingSnapshot, capturedEpoch)
                if (stillCurrent) {
                    VideoGuestApprovalOutcome.Failed(mapApprovalFailure(result.failure))
                } else {
                    VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
                }
            }
            is TransferApprovalSubmitResult.Decided -> {
                val response = result.response
                if (response.requestId != requestId || response.decision != decision) {
                    finishDecisionFailure(requestId, pendingSnapshot, capturedEpoch)
                    return VideoGuestApprovalOutcome.Failed(VideoTransferFailureCode.UNSUPPORTED_RESPONSE)
                }
                synchronized(lock) {
                    val current = pending[requestId]
                    if (epoch != capturedEpoch ||
                        connection == null ||
                        current !== pendingSnapshot
                    ) {
                        return VideoGuestApprovalOutcome.Rejected(VideoTransferFailureCode.STALE_SESSION)
                    }
                    pending.remove(requestId)
                    if (decision == TransferApprovalDecision.APPROVE) {
                        addBounded(approved, pendingSnapshot.digest)
                    } else {
                        addBounded(rejected, pendingSnapshot.digest)
                    }
                    publishPromptLocked()
                }
                VideoGuestApprovalOutcome.Submitted(
                    requestId = requestId,
                    decision = decision,
                    decidedAt = response.decidedAt,
                )
            }
        }
    }

    private fun finishDecisionFailure(
        requestId: String,
        snapshot: PendingApproval,
        capturedEpoch: Long,
    ): Boolean = synchronized(lock) {
        if (epoch != capturedEpoch) return false
        val current = pending[requestId]
        if (current === snapshot) {
            current.deciding = false
            publishPromptLocked()
            return true
        }
        false
    }

    /** Expires local prompts and enforces controller deadline/cert hooks. */
    fun tick(now: Instant = Instant.now(clock)): Boolean {
        var promptChanged = false
        val signals = ArrayList<TransferCancelSignal>()
        synchronized(lock) {
            val before = pending.size
            purgeExpiredLocked(now)
            if (!binding.isCertificateValidAt(now) && pending.isNotEmpty()) {
                signals += clearGuestStateLocked()
            }
            if (pending.size != before || signals.isNotEmpty()) {
                publishPromptLocked()
                promptChanged = true
            }
        }
        signals.forEach { it.cancel() }
        val stopped = controller.tick(now)
        return stopped || promptChanged
    }

    fun onPhysicalStop(): Boolean = controller.stopPhysical()

    fun onConnectionLost(): Boolean {
        val signals = clearGuestState(dropConnection = true)
        signals.forEach { it.cancel() }
        return controller.onConnectionLost()
    }

    fun onPairingRevoked(): Boolean {
        val signals = clearGuestState(dropConnection = true)
        signals.forEach { it.cancel() }
        return controller.onPairingRevoked()
    }

    fun onAuthorizationRevoked(): Boolean {
        val signals = clearGuestState(dropConnection = true)
        signals.forEach { it.cancel() }
        return controller.onAuthorizationRevoked()
    }

    fun onLifecycleStop(): Boolean {
        val signals = clearGuestState(dropConnection = false)
        signals.forEach { it.cancel() }
        return controller.onLifecycleStop()
    }

    private fun clearGuestState(dropConnection: Boolean): List<TransferCancelSignal> =
        synchronized(lock) {
            epoch += 1L
            if (dropConnection) connection = null
            val signals = clearGuestStateLocked()
            publishPromptLocked()
            signals
        }

    private fun clearGuestStateLocked(): List<TransferCancelSignal> {
        val signals = pending.values.map { it.cancelSignal }
        pending.clear()
        approved.clear()
        rejected.clear()
        return signals
    }

    private fun purgeExpiredLocked(now: Instant) {
        val expired = pending.entries
            .filter { !now.isBefore(it.value.prompt.expiresAt) }
            .map { it.key }
        for (requestId in expired) pending.remove(requestId)
        if (expired.isNotEmpty()) publishPromptLocked()
    }

    private fun publishPromptLocked() {
        _guestApproval.value = pending.values.firstOrNull()?.prompt
    }

    private fun addBounded(queue: ArrayDeque<DigestKey>, value: DigestKey) {
        queue.removeAll { it == value }
        queue.addLast(value)
        while (queue.size > MAX_DIGEST_HISTORY) queue.removeFirst()
    }

    private fun mapApprovalFailure(failure: TransferFailureCode): VideoTransferFailureCode =
        when (failure) {
            TransferFailureCode.TLS_VERIFICATION_FAILED ->
                VideoTransferFailureCode.TLS_VERIFICATION_FAILED
            TransferFailureCode.CANCELLED -> VideoTransferFailureCode.CANCELLED
            TransferFailureCode.ENDPOINT_REJECTED -> VideoTransferFailureCode.ENDPOINT_REJECTED
            TransferFailureCode.IDENTITY_CERTIFICATE_INVALID ->
                VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID
            TransferFailureCode.REDIRECT_FORBIDDEN -> VideoTransferFailureCode.REDIRECT_FORBIDDEN
            TransferFailureCode.UNAUTHORIZED -> VideoTransferFailureCode.UNAUTHORIZED
            TransferFailureCode.FORBIDDEN -> VideoTransferFailureCode.FORBIDDEN
            TransferFailureCode.NOT_FOUND -> VideoTransferFailureCode.NOT_FOUND
            TransferFailureCode.CONFLICT -> VideoTransferFailureCode.CONFLICT
            TransferFailureCode.UNSUPPORTED_RESPONSE ->
                VideoTransferFailureCode.UNSUPPORTED_RESPONSE
            TransferFailureCode.UNSUPPORTED_CONTENT_ENCODING ->
                VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING
            TransferFailureCode.BUSY -> VideoTransferFailureCode.BUSY
            TransferFailureCode.TRANSFER_EXPIRED -> VideoTransferFailureCode.TRANSFER_EXPIRED
            TransferFailureCode.NOT_APPROVED -> VideoTransferFailureCode.NOT_APPROVED
            TransferFailureCode.GUEST_APPROVAL_REJECTED ->
                VideoTransferFailureCode.GUEST_APPROVAL_REJECTED
            TransferFailureCode.INVALID_WIRE -> VideoTransferFailureCode.INVALID_WIRE
            TransferFailureCode.STALE_SESSION -> VideoTransferFailureCode.STALE_SESSION
            else -> VideoTransferFailureCode.TRANSPORT_FAILURE
        }

    companion object {
        private const val MAX_PENDING_APPROVALS = 16
        private const val MAX_DIGEST_HISTORY = 32
    }
}
