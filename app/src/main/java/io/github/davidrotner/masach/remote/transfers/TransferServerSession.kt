package io.github.davidrotner.masach.remote.transfers

import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Aligned receiver session for the actual hub 2.2 transfer wire.
 *
 * - Parses hub -> TV `transfer.ready` / `transfer.approval_required` frames and
 *   binds them to the authenticated socket connection/instance and the local
 *   paired room/device identity before offering anything.
 * - Guest items never fetch before the single physical-remote approval through
 *   the mTLS `POST /v1/tv/transfers/approvals/{requestId}` endpoint. A ready
 *   guest item whose exact digest was approved in this session is offered with
 *   [IncomingTransfer.guestApprovalSatisfied]; otherwise it stays behind the
 *   controller's explicit physical approval gate (fail closed).
 * - Never equates upload/complete/receipt success with display: only the
 *   controller's own size/digest/MIME/decode verification can reach DISPLAYING.
 *
 * Blocking network calls ([decideGuestApproval], controller fetch) must run on
 * a worker thread, never the Android main thread and never under a controller
 * lock.
 */
class TransferServerSession(
    val binding: TransferReceiverBinding,
    val controller: TransferReceiverController,
    private val approvalTransport: TransferApprovalTransport,
    private val clock: Clock = Clock.systemUTC(),
    private val guestApprovalTimeout: Duration = Duration.ofSeconds(
        TransferContract.GUEST_APPROVAL_TIMEOUT_SECONDS,
    ),
) {
    private data class DigestKey(
        val mediaType: TransferMediaType,
        val sizeBytes: Long,
        val sha256: String,
    )
    private data class PendingApproval(
        val prompt: TransferGuestApprovalPrompt,
        val digest: DigestKey,
        val cancelSignal: TransferCancelSignal,
        var deciding: Boolean = false,
    )

    private val lock = Any()
    private val _guestApproval = MutableStateFlow<TransferGuestApprovalPrompt?>(null)
    val guestApproval: StateFlow<TransferGuestApprovalPrompt?> = _guestApproval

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

    /**
     * Handles one raw hub -> TV WSS text frame for `transfer.ready` or
     * `transfer.approval_required`. Other frame types are not consumed here.
     */
    fun onSocketText(
        text: String,
        now: Instant = Instant.now(clock),
    ): TransferServerFrameOutcome {
        val event = try {
            TransferWire.parseServerEvent(text)
        } catch (_: TransferFormatException) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.INVALID_WIRE)
        }
        return onServerEvent(event, now)
    }

    /** Typed variant for a socket hook that already parsed the transfer frame. */
    fun onServerEvent(
        event: TransferServerEvent,
        now: Instant = Instant.now(clock),
    ): TransferServerFrameOutcome = when (event) {
        is TransferServerEvent.Ready -> handleReady(event, now)
        is TransferServerEvent.ApprovalRequired -> handleApprovalRequired(event, now)
    }

    private fun handleReady(
        event: TransferServerEvent.Ready,
        now: Instant,
    ): TransferServerFrameOutcome = synchronized(lock) {
        val context = connection
            ?: return TransferServerFrameOutcome.Rejected(TransferFailureCode.STALE_SESSION)
        if (event.connectionId != context.connectionId ||
            event.targetInstanceId != context.instanceId
        ) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.STALE_SESSION)
        }
        if (event.roomId != binding.roomId) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.ROOM_MISMATCH)
        }
        if (event.deviceId != binding.deviceId ||
            event.receipt.targetDeviceId != binding.deviceId
        ) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.TARGET_DEVICE_MISMATCH)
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
                // Server cannot create a guest transfer before physical
                // approval; this state is impossible on the real flow and is
                // failed closed without touching transport/storage.
                return TransferServerFrameOutcome.Rejected(TransferFailureCode.NOT_APPROVED)
            } else if (rejected.any { it == digest }) {
                return TransferServerFrameOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_REJECTED)
            }
        }
        val item = IncomingTransfer(
            receipt = event.receipt,
            roomId = event.roomId,
            requesterRole = event.requesterRole,
            guestApprovalSatisfied = guestApprovalSatisfied,
        )
        TransferServerFrameOutcome.Offered(controller.offer(item, now))
    }

    private fun handleApprovalRequired(
        event: TransferServerEvent.ApprovalRequired,
        now: Instant,
    ): TransferServerFrameOutcome = synchronized(lock) {
        val context = connection
            ?: return TransferServerFrameOutcome.Rejected(TransferFailureCode.STALE_SESSION)
        if (event.connectionId != context.connectionId ||
            event.targetInstanceId != context.instanceId
        ) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.STALE_SESSION)
        }
        purgeExpiredLocked(now)
        val existing = pending[event.requestId]
        if (existing != null) {
            return TransferServerFrameOutcome.GuestApprovalPrompted(existing.prompt)
        }
        if (pending.size >= MAX_PENDING_APPROVALS) {
            return TransferServerFrameOutcome.Rejected(TransferFailureCode.BUSY)
        }
        val prompt = TransferGuestApprovalPrompt(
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
        TransferServerFrameOutcome.GuestApprovalPrompted(prompt)
    }

    /**
     * Submits the physical remote decision over mTLS to the hub. The caller
     * must already have routed a real local physical OK/Back event; network
     * commands are rejected here without any I/O. This performs blocking
     * network I/O outside all locks and must not run on the main thread.
     */
    fun decideGuestApproval(
        requestId: String,
        decision: TransferApprovalDecision,
        source: TransferApprovalSource,
        now: Instant = Instant.now(clock),
    ): TransferGuestApprovalOutcome {
        if (source != TransferApprovalSource.PHYSICAL_REMOTE) {
            return TransferGuestApprovalOutcome.Rejected(
                TransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
            )
        }
        val pendingSnapshot: PendingApproval
        val cancelSignal: TransferCancelSignal
        val capturedEpoch: Long
        synchronized(lock) {
            purgeExpiredLocked(now)
            val entry = pending[requestId]
                ?: return TransferGuestApprovalOutcome.Rejected(
                    TransferFailureCode.GUEST_APPROVAL_MISMATCH,
                )
            if (!now.isBefore(entry.prompt.expiresAt)) {
                removePendingLocked(requestId)
                publishPromptLocked()
                return TransferGuestApprovalOutcome.Rejected(TransferFailureCode.TRANSFER_EXPIRED)
            }
            if (entry.deciding) {
                return TransferGuestApprovalOutcome.Rejected(TransferFailureCode.BUSY)
            }
            if (connection == null) {
                return TransferGuestApprovalOutcome.Rejected(TransferFailureCode.STALE_SESSION)
            }
            if (!binding.isCertificateValidAt(now)) {
                return TransferGuestApprovalOutcome.Rejected(
                    TransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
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
            return TransferGuestApprovalOutcome.Failed(TransferFailureCode.ENDPOINT_REJECTED)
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
        when (result) {
            is TransferApprovalSubmitResult.Failed -> {
                val stillCurrent = finishDecisionFailure(requestId, pendingSnapshot, capturedEpoch)
                return if (stillCurrent) {
                    TransferGuestApprovalOutcome.Failed(result.failure)
                } else {
                    TransferGuestApprovalOutcome.Rejected(TransferFailureCode.STALE_SESSION)
                }
            }
            is TransferApprovalSubmitResult.Decided -> {
                val response = result.response
                if (response.requestId != requestId || response.decision != decision) {
                    finishDecisionFailure(requestId, pendingSnapshot, capturedEpoch)
                    return TransferGuestApprovalOutcome.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
                }
                synchronized(lock) {
                    val current = pending[requestId]
                    if (epoch != capturedEpoch ||
                        connection == null ||
                        current !== pendingSnapshot
                    ) {
                        return TransferGuestApprovalOutcome.Rejected(TransferFailureCode.STALE_SESSION)
                    }
                    pending.remove(requestId)
                    if (decision == TransferApprovalDecision.APPROVE) {
                        addBounded(approved, pendingSnapshot.digest)
                    } else {
                        addBounded(rejected, pendingSnapshot.digest)
                    }
                    publishPromptLocked()
                }
                return TransferGuestApprovalOutcome.Submitted(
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

    /** Expires local prompts and enforces the controller's deadline/cert hooks. */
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
        for (requestId in expired) {
            removePendingLocked(requestId)
        }
        if (expired.isNotEmpty()) publishPromptLocked()
    }

    private fun removePendingLocked(requestId: String) {
        pending.remove(requestId)
    }

    private fun publishPromptLocked() {
        _guestApproval.value = pending.values.firstOrNull()?.prompt
    }

    private fun addBounded(queue: ArrayDeque<DigestKey>, value: DigestKey) {
        queue.removeAll { it == value }
        queue.addLast(value)
        while (queue.size > MAX_DIGEST_HISTORY) queue.removeFirst()
    }

    companion object {
        private const val MAX_PENDING_APPROVALS = 16
        private const val MAX_DIGEST_HISTORY = 32
    }
}
