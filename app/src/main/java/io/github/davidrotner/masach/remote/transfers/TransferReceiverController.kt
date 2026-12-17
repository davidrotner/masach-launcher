package io.github.davidrotner.masach.remote.transfers

import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * TV-side 2.2 image receiver coordinator.
 *
 * Responsibilities:
 * - bind every offered receipt to the paired TV device/room and certificate
 *   validity window before any network or disk work;
 * - keep guest items behind an explicit physical-remote approval gate and
 *   never let a network command approve them;
 * - fetch only the exact paired hub `/v1/transfers/{id}/content` endpoint over
 *   the auth-bound mTLS transport, rejecting redirects/non-200 responses;
 * - stream bytes into a bounded, private, no-backup temp file while counting
 *   size and computing SHA-256, then structurally/dimensionally validate the
 *   JPEG/PNG header and decode with a bounded plan;
 * - delete the temp file before publishing the decoded image and synchronously
 *   clear/close display resources on physical stop, connection loss, pairing
 *   or authorization revocation, lifecycle stop, expiry or failure.
 *
 * Concurrency: no transport call, response close, decoder call, temp-file
 * creation/deletion or image close runs while holding [lock]. The only
 * potentially slow work left on the caller thread in stop hooks is a
 * non-blocking cancel signal and synchronous local temp deletion/image close;
 * blocking HTTP response closes happen on the fetch worker thread. The
 * controller is synchronous and thread-safe; call [fetchPending] and approval
 * network calls on a worker, never on the Android main thread.
 */
class TransferReceiverController(
    val binding: TransferReceiverBinding,
    private val transport: TransferContentTransport,
    private val tempStore: TransferTempStore,
    private val decoder: TransferImageDecoder,
    private val clock: Clock = Clock.systemUTC(),
) {
    private data class PendingTransfer(
        val item: IncomingTransfer,
        val deadline: Instant,
        var approved: Boolean,
    )

    private class ActiveFetch(
        val generation: Long,
        val transferId: String,
        val tempFile: File,
        val cancelSignal: TransferCancelSignal,
    ) {
        @Volatile
        var response: TransferContentResponse? = null
    }

    private inner class ResourceCleanup(
        val cancelSignal: TransferCancelSignal? = null,
        val response: TransferContentResponse? = null,
        val tempFile: File? = null,
        val image: DecodedTransferImage? = null,
        val closeResponse: Boolean = true,
    ) {
        fun run() {
            cancelSignal?.let { runCatching { it.cancel() } }
            if (closeResponse) response?.let { runCatching { it.close() } }
            tempFile?.let { runCatching { tempStore.delete(it) } }
            image?.let { runCatching { it.close() } }
        }
    }

    private class FetchAborted : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private val lock = Any()
    private val _state = MutableStateFlow(TransferReceiverState())
    val state: StateFlow<TransferReceiverState> = _state

    private var stateInternal = TransferReceiverState()
    private var pending: PendingTransfer? = null
    private var activeFetch: ActiveFetch? = null
    private var generation: Long = 0L

    init {
        runCatching { tempStore.sweep() }
    }

    val currentState: TransferReceiverState
        get() = synchronized(lock) { stateInternal }

    /** Local deadline for the active/pending item, or null when idle/terminal. */
    val nextExpiryAt: Instant?
        get() = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) stateInternal.expiresAt else null
        }

    /**
     * Offers one typed receipt. Owner items become READY_TO_FETCH; guest items
     * stay AWAITING_GUEST_APPROVAL unless the paired server session already
     * recorded this exact digest's physical approval. No fetch starts here and
     * nothing is retried automatically.
     */
    fun offer(
        item: IncomingTransfer,
        now: Instant = Instant.now(clock),
    ): TransferOfferOutcome {
        var staleImage: DecodedTransferImage? = null
        val outcome = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) {
                return@synchronized TransferOfferOutcome.Rejected(TransferFailureCode.BUSY)
            }
            if (stateInternal.image != null) {
                // Defensive: terminal states never retain decoded images.
                staleImage = stateInternal.image
                stateInternal = stateInternal.copy(image = null)
            }
            if (item.roomId != binding.roomId) {
                return@synchronized TransferOfferOutcome.Rejected(TransferFailureCode.ROOM_MISMATCH)
            }
            if (item.receipt.targetDeviceId != binding.deviceId) {
                return@synchronized TransferOfferOutcome.Rejected(TransferFailureCode.TARGET_DEVICE_MISMATCH)
            }
            if (!binding.isCertificateValidAt(now)) {
                return@synchronized TransferOfferOutcome.Rejected(
                    TransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
            }
            val deadline = item.effectiveDeadline(now)
            if (!now.isBefore(deadline)) {
                return@synchronized TransferOfferOutcome.Rejected(TransferFailureCode.TRANSFER_EXPIRED)
            }
            generation += 1L
            val requiresApproval = item.requiresGuestApproval
            pending = PendingTransfer(
                item = item,
                deadline = deadline,
                approved = !requiresApproval,
            )
            val phase = if (requiresApproval) {
                TransferReceiverPhase.AWAITING_GUEST_APPROVAL
            } else {
                TransferReceiverPhase.READY_TO_FETCH
            }
            stateInternal = TransferReceiverState(
                phase = phase,
                transferId = item.receipt.transferId,
                mediaType = item.receipt.mediaType,
                requesterRole = item.requesterRole,
                sizeBytes = item.receipt.sizeBytes,
                expiresAt = deadline,
                generation = generation,
                guestApprovalGranted = !requiresApproval &&
                    item.requesterRole == TransferRequesterRole.GUEST_SHARE,
                image = null,
            )
            publishLocked()
            if (requiresApproval) {
                TransferOfferOutcome.AwaitingGuestApproval(
                    transferId = item.receipt.transferId,
                    mediaType = item.receipt.mediaType,
                    sizeBytes = item.receipt.sizeBytes,
                    expiresAt = deadline,
                )
            } else {
                TransferOfferOutcome.ReadyToFetch(
                    transferId = item.receipt.transferId,
                    mediaType = item.receipt.mediaType,
                    sizeBytes = item.receipt.sizeBytes,
                    expiresAt = deadline,
                )
            }
        }
        staleImage?.let { runCatching { it.close() } }
        return outcome
    }

    /**
     * Resolves the pending guest prompt for one exact transferId. Only a
     * physical-remote event can approve; network commands are rejected and the
     * approval is single-use/bound to the offered transfer.
     */
    fun approveGuest(
        transferId: String,
        source: TransferApprovalSource,
        now: Instant = Instant.now(clock),
    ): TransferApprovalOutcome {
        var stopCleanup: ResourceCleanup? = null
        var earlyResult: TransferApprovalOutcome? = null
        var result: TransferApprovalOutcome? = null
        synchronized(lock) {
            val current = pending
            if (stateInternal.phase != TransferReceiverPhase.AWAITING_GUEST_APPROVAL ||
                current == null ||
                stateInternal.transferId != transferId ||
                current.item.requesterRole != TransferRequesterRole.GUEST_SHARE
            ) {
                earlyResult = TransferApprovalOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_MISMATCH)
                return@synchronized
            }
            if (!now.isBefore(current.deadline)) {
                stopCleanup = stopLockedResources(TransferStopReason.EXPIRED)
                earlyResult = TransferApprovalOutcome.Rejected(TransferFailureCode.TRANSFER_EXPIRED)
                return@synchronized
            }
            if (!binding.isCertificateValidAt(now)) {
                stopCleanup = stopLockedResources(TransferStopReason.IDENTITY_EXPIRED)
                earlyResult = TransferApprovalOutcome.Rejected(
                    TransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
                return@synchronized
            }
            if (source != TransferApprovalSource.PHYSICAL_REMOTE) {
                earlyResult = TransferApprovalOutcome.Rejected(
                    TransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
                )
                return@synchronized
            }
            current.approved = true
            stateInternal = stateInternal.copy(
                phase = TransferReceiverPhase.READY_TO_FETCH,
                guestApprovalGranted = true,
                generation = ++generation,
            )
            publishLocked()
            result = TransferApprovalOutcome.Approved(transferId)
        }
        stopCleanup?.run()
        return earlyResult ?: result!!
    }

    /** Explicit local rejection of the pending guest prompt. */
    fun rejectGuest(transferId: String): Boolean {
        var cleanup: ResourceCleanup? = null
        synchronized(lock) {
            val current = pending
            if (stateInternal.phase != TransferReceiverPhase.AWAITING_GUEST_APPROVAL ||
                current == null ||
                stateInternal.transferId != transferId
            ) {
                return false
            }
            cleanup = stopLockedResources(TransferStopReason.GUEST_REJECTED)
        }
        cleanup?.run()
        return true
    }

    /**
     * Fetches and displays the currently READY_TO_FETCH item, or returns a
     * Rejected outcome without touching transport when approval is missing.
     */
    fun fetchPending(now: Instant = Instant.now(clock)): TransferFetchOutcome {
        var gen = 0L
        var item: IncomingTransfer? = null
        var immediate: TransferFetchOutcome? = null
        var stopCleanup: ResourceCleanup? = null
        synchronized(lock) {
            val current = pending
            if (current == null) {
                immediate = TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY)
                return@synchronized
            }
            if (stateInternal.phase == TransferReceiverPhase.AWAITING_GUEST_APPROVAL) {
                immediate = TransferFetchOutcome.Rejected(TransferFailureCode.NOT_APPROVED)
                return@synchronized
            }
            if (stateInternal.phase != TransferReceiverPhase.READY_TO_FETCH) {
                immediate = TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY)
                return@synchronized
            }
            if (!current.approved ||
                (current.item.requiresGuestApproval && !stateInternal.guestApprovalGranted)
            ) {
                immediate = TransferFetchOutcome.Rejected(TransferFailureCode.NOT_APPROVED)
                return@synchronized
            }
            if (!now.isBefore(current.deadline)) {
                stopCleanup = stopLockedResources(TransferStopReason.EXPIRED)
                immediate = TransferFetchOutcome.Rejected(TransferFailureCode.TRANSFER_EXPIRED)
                return@synchronized
            }
            if (!binding.isCertificateValidAt(now)) {
                stopCleanup = stopLockedResources(TransferStopReason.IDENTITY_EXPIRED)
                immediate = TransferFetchOutcome.Rejected(
                    TransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
                )
                return@synchronized
            }
            generation += 1L
            gen = generation
            item = current.item
            pending = null
            stateInternal = stateInternal.copy(
                phase = TransferReceiverPhase.FETCHING,
                generation = gen,
                failure = null,
                stopReason = null,
                image = null,
            )
            publishLocked()
        }
        if (stopCleanup != null) {
            stopCleanup.run()
            return immediate!!
        }
        if (immediate != null) return immediate!!
        val transferItem = item!!

        // Temp file creation is local disk I/O and stays outside the lock.
        val tempFile = try {
            tempStore.createFile(transferItem.receipt.transferId)
        } catch (_: Throwable) {
            var failedOutcome: TransferFetchOutcome? = null
            synchronized(lock) {
                if (stateInternal.generation == gen &&
                    stateInternal.phase == TransferReceiverPhase.FETCHING &&
                    activeFetch == null
                ) {
                    generation += 1L
                    pending = null
                    stateInternal = stateInternal.copy(
                        phase = TransferReceiverPhase.FAILED,
                        failure = TransferFailureCode.STORAGE_ERROR,
                        stopReason = null,
                        generation = generation,
                        guestApprovalGranted = false,
                        image = null,
                    )
                    publishLocked()
                    failedOutcome = TransferFetchOutcome.Failed(TransferFailureCode.STORAGE_ERROR)
                } else {
                    failedOutcome = TransferFetchOutcome.Cancelled
                }
            }
            return failedOutcome ?: TransferFetchOutcome.Cancelled
        }

        var active: ActiveFetch? = null
        synchronized(lock) {
            if (stateInternal.generation == gen &&
                stateInternal.phase == TransferReceiverPhase.FETCHING &&
                activeFetch == null
            ) {
                active = ActiveFetch(
                    generation = gen,
                    transferId = transferItem.receipt.transferId,
                    tempFile = tempFile,
                    cancelSignal = TransferCancelSignal(),
                )
                activeFetch = active
            }
        }
        val fetch = active
        if (fetch == null) {
            runCatching { tempStore.delete(tempFile) }
            return TransferFetchOutcome.Cancelled
        }

        try {
            return fetchInto(gen, transferItem, fetch)
        } catch (_: FetchAborted) {
            cleanupAborted(fetch, gen)
            return TransferFetchOutcome.Cancelled
        } catch (_: Throwable) {
            return finishFailure(gen, TransferFailureCode.TRANSPORT_FAILURE)
        } finally {
            runCatching { tempStore.delete(fetch.tempFile) }
        }
    }

    private fun fetchInto(
        gen: Long,
        item: IncomingTransfer,
        active: ActiveFetch,
    ): TransferFetchOutcome {
        val receipt = item.receipt
        val endpoint = try {
            TransferContentEndpoint.fromBinding(binding, receipt.transferId)
        } catch (_: Exception) {
            return finishFailure(gen, TransferFailureCode.ENDPOINT_REJECTED)
        }
        val openResult = try {
            transport.openContent(
                TransferContentRequest(
                    transferId = receipt.transferId,
                    endpoint = endpoint,
                    cancelSignal = active.cancelSignal,
                )
            )
        } catch (_: Throwable) {
            return finishFailure(gen, TransferFailureCode.TRANSPORT_FAILURE)
        }
        val response = when (openResult) {
            is TransferContentOpenResult.Failed -> {
                val code = when (openResult.failure) {
                    TransferTransportFailure.TLS_VERIFICATION_FAILED ->
                        TransferFailureCode.TLS_VERIFICATION_FAILED
                    TransferTransportFailure.TIMEOUT,
                    TransferTransportFailure.NETWORK_UNAVAILABLE,
                    -> TransferFailureCode.TRANSPORT_FAILURE
                    TransferTransportFailure.CANCELLED -> TransferFailureCode.CANCELLED
                    TransferTransportFailure.ENDPOINT_REJECTED -> TransferFailureCode.ENDPOINT_REJECTED
                    TransferTransportFailure.IDENTITY_INVALID ->
                        TransferFailureCode.IDENTITY_CERTIFICATE_INVALID
                }
                if (code == TransferFailureCode.CANCELLED) {
                    cleanupAborted(active, gen)
                    return TransferFetchOutcome.Cancelled
                }
                return finishFailure(gen, code)
            }
            is TransferContentOpenResult.Opened -> openResult.response
        }

        if (!attachResponse(gen, active, response)) {
            runCatching { response.close() }
            cleanupAborted(active, gen)
            return TransferFetchOutcome.Cancelled
        }

        try {
            val responseFailure = validateResponse(response, receipt)
            if (responseFailure != null) {
                runCatching { response.close() }
                return finishFailure(gen, responseFailure)
            }
            readContent(response.bodyStream, active.tempFile, receipt, gen, active.cancelSignal)
            runCatching { response.close() }
        } catch (_: SizeMismatchAbort) {
            runCatching { response.close() }
            return finishFailure(gen, TransferFailureCode.SIZE_MISMATCH)
        } catch (_: DigestMismatchAbort) {
            runCatching { response.close() }
            return finishFailure(gen, TransferFailureCode.DIGEST_MISMATCH)
        } catch (_: FetchAborted) {
            runCatching { response.close() }
            cleanupAborted(active, gen)
            return TransferFetchOutcome.Cancelled
        } catch (_: FetchNetworkFailure) {
            runCatching { response.close() }
            if (!isGenerationActive(gen, active.cancelSignal)) {
                cleanupAborted(active, gen)
                return TransferFetchOutcome.Cancelled
            }
            return finishFailure(gen, TransferFailureCode.TRANSPORT_FAILURE)
        } catch (_: Throwable) {
            runCatching { response.close() }
            if (!isGenerationActive(gen, active.cancelSignal)) {
                cleanupAborted(active, gen)
                return TransferFetchOutcome.Cancelled
            }
            return finishFailure(gen, TransferFailureCode.TRANSPORT_FAILURE)
        }

        if (tick(Instant.now(clock)) || !isGenerationActive(gen, active.cancelSignal)) {
            cleanupAborted(active, gen)
            return TransferFetchOutcome.Cancelled
        }

        val prefix = try {
            readBoundedPrefix(active.tempFile, TransferContract.MAX_HEADER_BYTES)
        } catch (_: Throwable) {
            return finishFailure(gen, TransferFailureCode.STORAGE_ERROR)
        }
        val header = when (val parsed = TransferImageValidator.parseHeader(prefix, receipt.mediaType)) {
            is ImageHeaderResult.Invalid -> return finishFailure(gen, parsed.failure)
            is ImageHeaderResult.Valid -> parsed.header
        }

        if (tick(Instant.now(clock)) || !isGenerationActive(gen, active.cancelSignal)) {
            cleanupAborted(active, gen)
            return TransferFetchOutcome.Cancelled
        }
        val decoded: DecodedTransferImage = try {
            decoder.decode(
                file = active.tempFile,
                mediaType = receipt.mediaType,
                width = header.width,
                height = header.height,
                orientation = header.orientation,
            )
        } catch (_: Throwable) {
            return finishFailure(gen, TransferFailureCode.DECODE_FAILED)
        }
        val plan = TransferImageValidator.planBoundedDecode(header.width, header.height)
        if (!TransferImageValidator.decodedDimensionsMatch(
                header,
                plan,
                decoded.width,
                decoded.height,
            )
        ) {
            runCatching { decoded.close() }
            return finishFailure(gen, TransferFailureCode.DECODE_FAILED)
        }

        if (tick(Instant.now(clock))) {
            runCatching { decoded.close() }
            cleanupAborted(active, gen)
            return TransferFetchOutcome.Cancelled
        }

        // Temp bytes are removed before the decoded image can be displayed;
        // no retained copy is kept anywhere in app storage.
        if (!tempStore.delete(active.tempFile)) {
            runCatching { decoded.close() }
            return finishFailure(gen, TransferFailureCode.CLEANUP_FAILED)
        }

        val outcome = synchronized(lock) {
            if (activeFetch !== active ||
                stateInternal.generation != gen ||
                stateInternal.phase != TransferReceiverPhase.FETCHING ||
                active.cancelSignal.isCancelled
            ) {
                null
            } else {
                activeFetch = null
                pending = null
                stateInternal = stateInternal.copy(
                    phase = TransferReceiverPhase.DISPLAYING,
                    width = decoded.width,
                    height = decoded.height,
                    failure = null,
                    stopReason = null,
                    image = decoded,
                    generation = gen,
                )
                publishLocked()
                TransferFetchOutcome.Displaying(
                    transferId = receipt.transferId,
                    mediaType = receipt.mediaType,
                    width = decoded.width,
                    height = decoded.height,
                )
            }
        }
        if (outcome != null) return outcome
        runCatching { decoded.close() }
        cleanupAborted(active, gen)
        return TransferFetchOutcome.Cancelled
    }

    private fun validateResponse(
        response: TransferContentResponse,
        receipt: TransferReceipt,
    ): TransferFailureCode? {
        val status = response.statusCode
        if (status in 300..399) return TransferFailureCode.REDIRECT_FORBIDDEN
        when (status) {
            200 -> Unit
            401 -> return TransferFailureCode.UNAUTHORIZED
            403 -> return TransferFailureCode.FORBIDDEN
            404 -> return TransferFailureCode.NOT_FOUND
            409 -> return TransferFailureCode.CONFLICT
            else -> return TransferFailureCode.HTTP_ERROR
        }
        if (response.location != null) return TransferFailureCode.REDIRECT_FORBIDDEN
        val encoding = response.contentEncoding?.trim()?.lowercase()
        if (encoding != null && encoding.isNotEmpty() && encoding != "identity") {
            return TransferFailureCode.UNSUPPORTED_CONTENT_ENCODING
        }
        val contentType = response.contentType?.substringBefore(';')?.trim()?.lowercase()
        if (contentType != "application/octet-stream") {
            return TransferFailureCode.UNSUPPORTED_RESPONSE
        }
        val declaredLength = response.contentLength
        if (declaredLength == null || declaredLength != receipt.sizeBytes) {
            return TransferFailureCode.SIZE_MISMATCH
        }
        return null
    }

    private fun readContent(
        input: java.io.InputStream,
        tempFile: File,
        receipt: TransferReceipt,
        gen: Long,
        cancelSignal: TransferCancelSignal,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(TransferContract.STREAM_BUFFER_BYTES)
        var total = 0L
        val maxBytes = minOf(receipt.sizeBytes, TransferContract.IMAGE_MAX_BYTES)
        try {
            FileOutputStream(tempFile).use { output ->
                while (true) {
                    if (tick(Instant.now(clock)) || !isGenerationActive(gen, cancelSignal)) {
                        throw FetchAborted()
                    }
                    val read = try {
                        input.read(buffer)
                    } catch (_: Throwable) {
                        if (!isGenerationActive(gen, cancelSignal)) throw FetchAborted()
                        throw FetchNetworkFailure()
                    }
                    if (read < 0) break
                    if (read == 0) continue
                    if (!isGenerationActive(gen, cancelSignal)) throw FetchAborted()
                    total += read
                    if (total > maxBytes) {
                        throw SizeMismatchAbort()
                    }
                    digest.update(buffer, 0, read)
                    output.write(buffer, 0, read)
                }
                output.flush()
                runCatching { output.fd.sync() }
            }
        } catch (e: SizeMismatchAbort) {
            throw e
        }
        if (total != receipt.sizeBytes) throw SizeMismatchAbort()
        val actual = hexLower(digest.digest())
        if (actual != receipt.sha256) throw DigestMismatchAbort()
    }

    private class SizeMismatchAbort : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class DigestMismatchAbort : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private class FetchNetworkFailure : Exception() {
        override fun fillInStackTrace(): Throwable = this
    }

    private fun attachResponse(
        gen: Long,
        active: ActiveFetch,
        response: TransferContentResponse,
    ): Boolean = synchronized(lock) {
        if (activeFetch !== active ||
            stateInternal.generation != gen ||
            stateInternal.phase != TransferReceiverPhase.FETCHING ||
            active.cancelSignal.isCancelled
        ) {
            false
        } else {
            active.response = response
            true
        }
    }

    private fun isGenerationActive(gen: Long, cancelSignal: TransferCancelSignal): Boolean =
        synchronized(lock) {
            activeFetch?.generation == gen &&
                stateInternal.generation == gen &&
                stateInternal.phase == TransferReceiverPhase.FETCHING &&
                !cancelSignal.isCancelled
        }

    private fun finishFailure(gen: Long, code: TransferFailureCode): TransferFetchOutcome {
        var cleanup: ResourceCleanup? = null
        val outcome = synchronized(lock) {
            val active = activeFetch
            if (active == null ||
                active.generation != gen ||
                stateInternal.generation != gen ||
                stateInternal.phase != TransferReceiverPhase.FETCHING
            ) {
                TransferFetchOutcome.Cancelled
            } else {
                activeFetch = null
                pending = null
                generation += 1L
                cleanup = ResourceCleanup(
                    cancelSignal = active.cancelSignal,
                    response = active.response,
                    tempFile = active.tempFile,
                )
                stateInternal = stateInternal.copy(
                    phase = TransferReceiverPhase.FAILED,
                    failure = code,
                    stopReason = null,
                    generation = generation,
                    guestApprovalGranted = false,
                    image = null,
                )
                publishLocked()
                TransferFetchOutcome.Failed(code)
            }
        }
        cleanup?.run()
        return outcome
    }

    private fun cleanupAborted(active: ActiveFetch, gen: Long) {
        var cleanup: ResourceCleanup? = null
        synchronized(lock) {
            cleanup = ResourceCleanup(
                cancelSignal = active.cancelSignal,
                response = active.response,
                tempFile = active.tempFile,
            )
            if (activeFetch === active && stateInternal.generation == gen) {
                // Stop/expiry/failure path should already have transitioned the
                // state; keep a defensive terminal transition just in case.
                activeFetch = null
                pending = null
                generation += 1L
                stateInternal = stateInternal.copy(
                    phase = TransferReceiverPhase.STOPPED,
                    stopReason = TransferStopReason.CANCELLED,
                    generation = generation,
                    image = null,
                )
                publishLocked()
            }
        }
        cleanup?.run()
    }

    /** Explicit physical-remote stop / Back on the TV. */
    fun stopPhysical(): Boolean = stopActive(TransferStopReason.PHYSICAL_STOP)

    /** Auth-bound connection or hub liveness loss. */
    fun onConnectionLost(): Boolean = stopActive(TransferStopReason.CONNECTION_LOST)

    /** Local unpair or certificate identity revocation. */
    fun onPairingRevoked(): Boolean = stopActive(TransferStopReason.PAIRING_REVOKED)

    /** Grant/room/owner authorization revoke while media is active. */
    fun onAuthorizationRevoked(): Boolean = stopActive(TransferStopReason.AUTHORIZATION_REVOKED)

    /** Activity/screen lifecycle stop; never leaves media on screen. */
    fun onLifecycleStop(): Boolean = stopActive(TransferStopReason.LIFECYCLE_STOP)

    private fun stopActive(reason: TransferStopReason): Boolean {
        var cleanup: ResourceCleanup? = null
        synchronized(lock) {
            if (!isActivePhase(stateInternal.phase)) return false
            cleanup = stopLockedResources(reason)
        }
        // Network response close is deferred to the fetch worker; the cancel
        // signal unblocks OkHttp. Temp deletion and image close stay
        // synchronous so stop hooks return with no media/bytes left behind.
        cleanup?.run()
        return true
    }

    /**
     * Local timer/check hook. Enforces transfer deadline and paired certificate
     * expiry; returns true when it performed a cleanup stop.
     */
    fun tick(now: Instant = Instant.now(clock)): Boolean {
        var cleanup: ResourceCleanup? = null
        synchronized(lock) {
            if (!isActivePhase(stateInternal.phase)) return false
            val deadline = stateInternal.expiresAt
            cleanup = when {
                deadline != null && !now.isBefore(deadline) ->
                    stopLockedResources(TransferStopReason.EXPIRED)
                !binding.isCertificateValidAt(now) ->
                    stopLockedResources(TransferStopReason.IDENTITY_EXPIRED)
                else -> null
            }
        }
        if (cleanup == null) return false
        cleanup!!.run()
        return true
    }

    private fun stopLockedResources(reason: TransferStopReason): ResourceCleanup {
        val active = activeFetch
        val oldImage = stateInternal.image
        activeFetch = null
        pending = null
        generation += 1L
        val previous = stateInternal
        stateInternal = TransferReceiverState(
            phase = TransferReceiverPhase.STOPPED,
            transferId = previous.transferId,
            mediaType = previous.mediaType,
            requesterRole = previous.requesterRole,
            sizeBytes = previous.sizeBytes,
            width = null,
            height = null,
            expiresAt = previous.expiresAt,
            failure = null,
            stopReason = reason,
            generation = generation,
            guestApprovalGranted = false,
            image = null,
        )
        publishLocked()
        return ResourceCleanup(
            cancelSignal = active?.cancelSignal,
            response = null,
            tempFile = active?.tempFile,
            image = oldImage,
            closeResponse = false,
        )
    }

    /** Clear a terminal FAILED/STOPPED state so the next explicit offer starts clean. */
    fun resetTerminal(): Boolean {
        var staleImage: DecodedTransferImage? = null
        val changed = synchronized(lock) {
            if (isActivePhase(stateInternal.phase)) return false
            if (stateInternal.phase == TransferReceiverPhase.IDLE) return true
            staleImage = stateInternal.image
            stateInternal = TransferReceiverState(generation = generation, image = null)
            publishLocked()
            true
        }
        staleImage?.let { runCatching { it.close() } }
        return changed
    }

    private fun isActivePhase(phase: TransferReceiverPhase): Boolean = when (phase) {
        TransferReceiverPhase.AWAITING_GUEST_APPROVAL,
        TransferReceiverPhase.READY_TO_FETCH,
        TransferReceiverPhase.FETCHING,
        TransferReceiverPhase.DISPLAYING,
        -> true
        TransferReceiverPhase.IDLE,
        TransferReceiverPhase.FAILED,
        TransferReceiverPhase.STOPPED,
        -> false
    }

    private fun publishLocked() {
        _state.value = stateInternal
    }

    private fun hexLower(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for ((index, byte) in bytes.withIndex()) {
            val value = byte.toInt() and 0xFF
            out[index * 2] = digits[value ushr 4]
            out[index * 2 + 1] = digits[value and 0x0F]
        }
        return String(out)
    }
}
