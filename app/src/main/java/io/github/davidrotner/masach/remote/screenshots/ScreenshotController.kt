package io.github.davidrotner.masach.remote.screenshots

import io.github.davidrotner.masach.remote.commands.CommandRole
import java.time.Instant

data class ScreenshotCapability(
    val supported: Boolean = false,
    val format: String = ScreenshotContract.FORMAT,
    val maxBytes: Int = ScreenshotContract.MAX_BYTES,
    val maxWidth: Int = ScreenshotContract.MAX_DIMENSION,
    val maxHeight: Int = ScreenshotContract.MAX_DIMENSION,
    val requiresPhysicalApprovalPerCapture: Boolean = true,
    val homeWindowOnly: Boolean = true,
) {
    init {
        require(format == ScreenshotContract.FORMAT) { "format" }
        require(maxBytes in 1..ScreenshotContract.MAX_BYTES) { "maxBytes" }
        require(maxWidth in 1..ScreenshotContract.MAX_DIMENSION) { "maxWidth" }
        require(maxHeight in 1..ScreenshotContract.MAX_DIMENSION) { "maxHeight" }
        require(homeWindowOnly) { "home-only required" }
    }
}

/** Current runtime context; evaluated before request, before capture, after capture and around upload. */
data class ScreenshotRuntimeContext(
    val capability: ScreenshotCapability,
    val deviceId: String,
    val instanceId: String,
    val liveConnectionId: String?,
    val roomFingerprint: String,
    val authorizationValid: Boolean = true,
    val homeCaptureSafe: Boolean,
    val externalAppForeground: Boolean = false,
    val protectedContent: Boolean = false,
    val canShowApprovalUi: Boolean = true,
    val canSendResult: Boolean = true,
    /** Monotonic runtime epoch bumped whenever private transfer/overlay content appears. */
    val sensitiveContentGeneration: Long = 0L,
)

enum class ScreenshotInvalidationReason {
    FOCUS_LOST,
    LIFECYCLE,
    LOCAL_OVERLAY,
    EXTERNAL_APP,
    PROTECTED_CONTENT,
    ROOM_CHANGED,
    AUTHORIZATION_CHANGED,
    SESSION_CHANGED,
    EXPLICIT_CANCEL,
    PRIVATE_CONTENT,
}

enum class ScreenshotCaptureFailure(val rejectionCode: ScreenshotRejectionCode) {
    PROTECTED_CONTENT(ScreenshotRejectionCode.PROTECTED_CONTENT),
    NOT_FOREGROUND(ScreenshotRejectionCode.NOT_FOREGROUND),
    EXTERNAL_APP(ScreenshotRejectionCode.EXTERNAL_APP),
    CAPTURE_FAILED(ScreenshotRejectionCode.CAPTURE_FAILED),
}

sealed interface ScreenshotCaptureOutcome {
    /** One freshly encoded PNG; ownership transfers to the controller which clears it. */
    class Captured(val png: ByteArray) : ScreenshotCaptureOutcome

    data class Failed(val failure: ScreenshotCaptureFailure) : ScreenshotCaptureOutcome
}

sealed interface ScreenshotUploadOutcome {
    /** Hub returned 200 ready with a validated response, exactly once. */
    data object Sent : ScreenshotUploadOutcome

    data class Failed(val retryable: Boolean = true) : ScreenshotUploadOutcome
}

data class ScreenshotCaptureAttempt(
    val token: Long,
    val maxBytes: Int,
    val maxWidth: Int,
    val maxHeight: Int,
)

class ScreenshotUploadJob internal constructor(
    val token: Long,
    val requestId: String,
    internal val body: ByteArray,
) {
    val bytes: Int get() = body.size

    override fun toString(): String = "ScreenshotUploadJob(token=$token, requestId=$requestId, bytes=${body.size})"
}

sealed interface ScreenshotEffect {
    data class ShowApproval(val request: ScreenshotRequest) : ScreenshotEffect
    data class HideApproval(val requestId: String) : ScreenshotEffect
    data class OpenLocalApprovalGate(val requestId: String) : ScreenshotEffect
    data class CloseLocalApprovalGate(val requestId: String) : ScreenshotEffect
    data class SendResult(
        val connectionId: String,
        val result: ScreenshotResultMessage,
    ) : ScreenshotEffect
    data class StartCapture(val attempt: ScreenshotCaptureAttempt) : ScreenshotEffect
    data class CancelCapture(val token: Long) : ScreenshotEffect
    data class StartUpload(val job: ScreenshotUploadJob) : ScreenshotEffect
    data class CancelUpload(val token: Long) : ScreenshotEffect
    data class Feedback(val sent: Boolean) : ScreenshotEffect
}

/**
 * Pure per-request physical-approval screenshot state machine.
 *
 * Default is reject: no image is captured or uploaded unless an explicit
 * physical OK resolves this exact pending request. Every transition owns a
 * fresh token so stale callbacks, duplicate OKs or old requests cannot capture
 * or upload. Buffers are zeroed on every terminal/invalidation path.
 */
class ScreenshotController(
    private val maxSeenRequestIds: Int = 128,
) {
    private enum class Stage { Idle, AwaitingApproval, Capturing, Uploading }

    private var stage: Stage = Stage.Idle
    private var activeRequest: ScreenshotRequest? = null
    private var bindingConnectionId: String? = null
    private var bindingRoomFingerprint: String? = null
    private var bindingSensitiveContentGeneration: Long? = null
    private var nextToken: Long = 0L
    private var activeCaptureToken: Long? = null
    private var activeUploadToken: Long? = null
    private var uploadBody: ByteArray? = null
    private val seen = LinkedHashSet<String>()

    val activeRequestId: String?
        get() = activeRequest?.requestId

    val hasActiveRequest: Boolean
        get() = stage != Stage.Idle

    val isAwaitingPhysicalApproval: Boolean
        get() = stage == Stage.AwaitingApproval

    val isUploading: Boolean
        get() = stage == Stage.Uploading

    fun activeCaptureToken(): Long? = activeCaptureToken

    fun activeUploadToken(): Long? = activeUploadToken

    fun boundConnectionId(): String? = bindingConnectionId

    fun boundRoomFingerprint(): String? = bindingRoomFingerprint

    fun boundSensitiveContentGeneration(): Long? = bindingSensitiveContentGeneration

    fun handleRequest(
        request: ScreenshotRequest,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        if (!markSeen(request.requestId)) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejectionCode.OUT_OF_ORDER,
                now,
                context,
            )
        }
        if (stage != Stage.Idle) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejectionCode.OUT_OF_ORDER,
                now,
                context,
            )
        }
        val capability = context.capability
        if (request.role != CommandRole.ROOM_OWNER ||
            !capability.supported ||
            (request.approvalMode == ScreenshotContract.OWNER_MODE && capability.requiresPhysicalApprovalPerCapture) ||
            request.format != capability.format ||
            request.maxBytes > capability.maxBytes ||
            request.maxBytes > ScreenshotContract.MAX_BYTES
        ) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejectionCode.UNSUPPORTED,
                now,
                context,
            )
        }
        if (request.connectionId != context.liveConnectionId ||
            request.targetInstanceId != context.instanceId
        ) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejectionCode.STALE_INSTANCE,
                now,
                context,
            )
        }
        if (!now.isBefore(request.expiresAt)) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejectionCode.EXPIRED,
                now,
                context,
            )
        }
        if (!context.authorizationValid) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.CANCELLED,
                null,
                now,
                context,
            )
        }
        val foregroundRejection = foregroundRejection(context)
        if (foregroundRejection != null) {
            return rejectWithoutModal(request, foregroundRejection.first, foregroundRejection.second.code, now, context)
        }
        if (!context.canShowApprovalUi) {
            return rejectWithoutModal(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejectionCode.NOT_FOREGROUND,
                now,
                context,
            )
        }
        activeRequest = request
        bindingConnectionId = request.connectionId
        bindingRoomFingerprint = context.roomFingerprint
        bindingSensitiveContentGeneration = context.sensitiveContentGeneration
        if (request.approvalMode == ScreenshotContract.OWNER_MODE) return beginCapture(request, context)
        stage = Stage.AwaitingApproval
        return listOf(
            ScreenshotEffect.OpenLocalApprovalGate(request.requestId),
            ScreenshotEffect.ShowApproval(request),
        )
    }

    /** Physical remote OK/Back only; any other key never reaches this method. */
    fun onPhysicalDecision(
        decision: ScreenshotPhysicalDecision,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        val request = activeRequest ?: return emptyList()
        if (stage != Stage.AwaitingApproval) return emptyList()
        if (!bindingMatches(context)) {
            return finishRejected(
                request,
                ScreenshotResultStatus.CANCELLED,
                null,
                now,
                context,
                feedback = true,
            )
        }
        if (!now.isBefore(request.expiresAt)) {
            return finishRejected(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejection(ScreenshotRejectionCode.APPROVAL_EXPIRED),
                now,
                context,
                feedback = true,
            )
        }
        val unsafe = foregroundRejection(context)
        if (unsafe != null) {
            return finishRejected(request, unsafe.first, unsafe.second, now, context, feedback = true)
        }
        if (decision == ScreenshotPhysicalDecision.REJECT) {
            return finishRejected(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejection(ScreenshotRejectionCode.APPROVAL_REJECTED),
                now,
                context,
                feedback = true,
            )
        }
        return listOf(ScreenshotEffect.HideApproval(request.requestId)) + beginCapture(request, context)
    }

    private fun beginCapture(request: ScreenshotRequest, context: ScreenshotRuntimeContext): List<ScreenshotEffect> {
        val token = ++nextToken
        activeCaptureToken = token
        stage = Stage.Capturing
        val capability = context.capability
        val maxBytes = minOf(request.maxBytes, capability.maxBytes, ScreenshotContract.MAX_BYTES)
        val maxWidth = minOf(capability.maxWidth, ScreenshotContract.MAX_DIMENSION)
        val maxHeight = minOf(capability.maxHeight, ScreenshotContract.MAX_DIMENSION)
        return listOf(
            ScreenshotEffect.StartCapture(
                ScreenshotCaptureAttempt(
                    token = token,
                    maxBytes = maxBytes,
                    maxWidth = maxWidth,
                    maxHeight = maxHeight,
                ),
            ),
        )
    }

    fun onCaptureResult(
        token: Long,
        outcome: ScreenshotCaptureOutcome,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        val request = activeRequest
        if (request == null || stage != Stage.Capturing || activeCaptureToken != token) {
            if (outcome is ScreenshotCaptureOutcome.Captured) outcome.png.fill(0)
            return emptyList()
        }
        activeCaptureToken = null
        if (!bindingMatches(context)) {
            if (outcome is ScreenshotCaptureOutcome.Captured) outcome.png.fill(0)
            return finishRejected(request, ScreenshotResultStatus.CANCELLED, null, now, context, feedback = true)
        }
        val unsafe = foregroundRejection(context)
        if (unsafe != null) {
            if (outcome is ScreenshotCaptureOutcome.Captured) outcome.png.fill(0)
            return finishRejected(request, unsafe.first, unsafe.second, now, context, feedback = true)
        }
        if (outcome is ScreenshotCaptureOutcome.Failed) {
            val status = if (outcome.failure == ScreenshotCaptureFailure.CAPTURE_FAILED) {
                ScreenshotResultStatus.FAILED
            } else {
                ScreenshotResultStatus.REJECTED
            }
            return finishRejected(
                request,
                status,
                ScreenshotRejection(outcome.failure.rejectionCode),
                now,
                context,
                feedback = true,
            )
        }
        val captured = outcome as ScreenshotCaptureOutcome.Captured
        val capability = context.capability
        val maxBytes = minOf(request.maxBytes, capability.maxBytes, ScreenshotContract.MAX_BYTES)
        val maxWidth = minOf(capability.maxWidth, ScreenshotContract.MAX_DIMENSION)
        val maxHeight = minOf(capability.maxHeight, ScreenshotContract.MAX_DIMENSION)
        val meta = PngInspector.inspect(captured.png, maxBytes, maxWidth, maxHeight)
        if (meta == null) {
            captured.png.fill(0)
            return finishRejected(
                request,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejection(ScreenshotRejectionCode.CAPTURE_FAILED),
                now,
                context,
                feedback = true,
            )
        }
        val body = try {
            ScreenshotUploadCodec.encode(
                ScreenshotUploadMeta(
                    requestId = request.requestId,
                    deviceId = context.deviceId,
                    instanceId = request.targetInstanceId,
                    capturedAt = now,
                    width = meta.width,
                    height = meta.height,
                    bytes = meta.bytes,
                    sha256 = meta.sha256,
                ),
                captured.png,
            )
        } catch (_: RuntimeException) {
            captured.png.fill(0)
            return finishRejected(
                request,
                ScreenshotResultStatus.FAILED,
                ScreenshotRejection(ScreenshotRejectionCode.CAPTURE_FAILED),
                now,
                context,
                feedback = true,
            )
        } finally {
            captured.png.fill(0)
        }
        // Re-check immediately before upload; a focus/lifecycle/room/session
        // change between capture completion and upload must discard the image.
        if (!bindingMatches(context)) {
            body.fill(0)
            return finishRejected(request, ScreenshotResultStatus.CANCELLED, null, now, context, feedback = true)
        }
        val lateUnsafe = foregroundRejection(context)
        if (lateUnsafe != null) {
            body.fill(0)
            return finishRejected(request, lateUnsafe.first, lateUnsafe.second, now, context, feedback = true)
        }
        val uploadToken = ++nextToken
        activeUploadToken = uploadToken
        uploadBody = body
        stage = Stage.Uploading
        return listOf(
            ScreenshotEffect.StartUpload(
                ScreenshotUploadJob(
                    token = uploadToken,
                    requestId = request.requestId,
                    body = body,
                ),
            ),
        )
    }

    fun onUploadResult(
        token: Long,
        outcome: ScreenshotUploadOutcome,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        val request = activeRequest
        if (request == null || stage != Stage.Uploading || activeUploadToken != token) {
            return emptyList()
        }
        activeUploadToken = null
        clearUploadBody()
        if (!bindingMatches(context)) {
            return finishRejected(request, ScreenshotResultStatus.CANCELLED, null, now, context, feedback = false)
        }
        val lateUnsafe = foregroundRejection(context)
        if (lateUnsafe != null) {
            return finishRejected(request, lateUnsafe.first, lateUnsafe.second, now, context, feedback = true)
        }
        if (outcome is ScreenshotUploadOutcome.Sent) {
            val result = listOf<ScreenshotEffect>(
                ScreenshotEffect.CloseLocalApprovalGate(request.requestId),
                ScreenshotEffect.Feedback(sent = true),
            )
            finishActive()
            return result
        }
        return finishRejected(
            request,
            ScreenshotResultStatus.FAILED,
            ScreenshotRejection(ScreenshotRejectionCode.CAPTURE_FAILED),
            now,
            context,
            feedback = true,
        )
    }

    fun invalidate(
        reason: ScreenshotInvalidationReason,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        val request = activeRequest ?: return emptyList()
        val cancellation = reason in setOf(
            ScreenshotInvalidationReason.ROOM_CHANGED,
            ScreenshotInvalidationReason.AUTHORIZATION_CHANGED,
            ScreenshotInvalidationReason.SESSION_CHANGED,
            ScreenshotInvalidationReason.EXPLICIT_CANCEL,
        )
        val (status, rejection) = when (reason) {
            ScreenshotInvalidationReason.EXTERNAL_APP ->
                ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.EXTERNAL_APP)
            ScreenshotInvalidationReason.PROTECTED_CONTENT ->
                ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.PROTECTED_CONTENT)
            ScreenshotInvalidationReason.FOCUS_LOST,
            ScreenshotInvalidationReason.LIFECYCLE,
            ScreenshotInvalidationReason.LOCAL_OVERLAY,
            ScreenshotInvalidationReason.PRIVATE_CONTENT,
            -> ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.NOT_FOREGROUND)
            ScreenshotInvalidationReason.ROOM_CHANGED,
            ScreenshotInvalidationReason.AUTHORIZATION_CHANGED,
            ScreenshotInvalidationReason.SESSION_CHANGED,
            ScreenshotInvalidationReason.EXPLICIT_CANCEL,
            -> if (cancellation) {
                ScreenshotResultStatus.CANCELLED to null
            } else {
                ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.NOT_FOREGROUND)
            }
        }
        return finishRejected(request, status, rejection, now, context, feedback = true)
    }

    /** Connection/session loss: clear everything locally and never send on a dead/replaced connection. */
    fun onConnectionClosed(): List<ScreenshotEffect> {
        val request = activeRequest ?: return emptyList()
        val effects = ArrayList<ScreenshotEffect>()
        effects += ScreenshotEffect.HideApproval(request.requestId)
        activeCaptureToken?.let { effects += ScreenshotEffect.CancelCapture(it) }
        activeUploadToken?.let { effects += ScreenshotEffect.CancelUpload(it) }
        effects += ScreenshotEffect.CloseLocalApprovalGate(request.requestId)
        finishActive()
        return effects
    }

    fun tick(now: Instant, context: ScreenshotRuntimeContext): List<ScreenshotEffect> {
        val request = activeRequest ?: return emptyList()
        if (stage != Stage.AwaitingApproval) return emptyList()
        if (!bindingMatches(context)) {
            return finishRejected(request, ScreenshotResultStatus.CANCELLED, null, now, context, feedback = true)
        }
        if (!now.isBefore(request.expiresAt)) {
            return finishRejected(
                request,
                ScreenshotResultStatus.REJECTED,
                ScreenshotRejection(ScreenshotRejectionCode.APPROVAL_EXPIRED),
                now,
                context,
                feedback = true,
            )
        }
        val unsafe = foregroundRejection(context)
        if (unsafe != null) {
            return finishRejected(request, unsafe.first, unsafe.second, now, context, feedback = true)
        }
        return emptyList()
    }

    private fun bindingMatches(context: ScreenshotRuntimeContext): Boolean {
        val request = activeRequest ?: return false
        return request.connectionId == context.liveConnectionId &&
            request.targetInstanceId == context.instanceId &&
            bindingConnectionId == context.liveConnectionId &&
            bindingRoomFingerprint == context.roomFingerprint &&
            bindingSensitiveContentGeneration == context.sensitiveContentGeneration &&
            context.authorizationValid
    }

    private fun foregroundRejection(context: ScreenshotRuntimeContext): Pair<ScreenshotResultStatus, ScreenshotRejection>? {
        if (context.externalAppForeground) {
            return ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.EXTERNAL_APP)
        }
        if (context.protectedContent) {
            return ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.PROTECTED_CONTENT)
        }
        if (!context.homeCaptureSafe) {
            return ScreenshotResultStatus.REJECTED to ScreenshotRejection(ScreenshotRejectionCode.NOT_FOREGROUND)
        }
        return null
    }

    private fun finishRejected(
        request: ScreenshotRequest,
        status: ScreenshotResultStatus,
        rejection: ScreenshotRejection?,
        now: Instant,
        context: ScreenshotRuntimeContext,
        feedback: Boolean,
    ): List<ScreenshotEffect> {
        val effects = ArrayList<ScreenshotEffect>()
        effects += ScreenshotEffect.HideApproval(request.requestId)
        activeCaptureToken?.let { effects += ScreenshotEffect.CancelCapture(it) }
        activeUploadToken?.let { effects += ScreenshotEffect.CancelUpload(it) }
        if (context.canSendResult &&
            context.liveConnectionId == request.connectionId &&
            context.instanceId == request.targetInstanceId
        ) {
            effects += ScreenshotEffect.SendResult(
                connectionId = request.connectionId,
                result = ScreenshotResultMessage(
                    deviceId = context.deviceId,
                    instanceId = request.targetInstanceId,
                    requestId = request.requestId,
                    status = status,
                    completedAt = now,
                    duplicate = false,
                    rejection = rejection,
                ),
            )
        }
        effects += ScreenshotEffect.CloseLocalApprovalGate(request.requestId)
        if (feedback) effects += ScreenshotEffect.Feedback(sent = false)
        finishActive()
        return effects
    }

    private fun rejectWithoutModal(
        request: ScreenshotRequest,
        status: ScreenshotResultStatus,
        code: ScreenshotRejectionCode?,
        now: Instant,
        context: ScreenshotRuntimeContext,
    ): List<ScreenshotEffect> {
        if (!context.canSendResult ||
            context.liveConnectionId != request.connectionId ||
            context.instanceId != request.targetInstanceId
        ) {
            return emptyList()
        }
        return listOf(
            ScreenshotEffect.SendResult(
                connectionId = request.connectionId,
                result = ScreenshotResultMessage(
                    deviceId = context.deviceId,
                    instanceId = request.targetInstanceId,
                    requestId = request.requestId,
                    status = status,
                    completedAt = now,
                    duplicate = false,
                    rejection = code?.let { ScreenshotRejection(it) },
                ),
            ),
        )
    }

    private fun markSeen(requestId: String): Boolean {
        if (requestId in seen) return false
        seen.add(requestId)
        while (seen.size > maxSeenRequestIds) {
            val iterator = seen.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
        return true
    }

    private fun finishActive() {
        activeRequest = null
        bindingConnectionId = null
        bindingRoomFingerprint = null
        bindingSensitiveContentGeneration = null
        activeCaptureToken = null
        activeUploadToken = null
        clearUploadBody()
        stage = Stage.Idle
    }

    private fun clearUploadBody() {
        uploadBody?.fill(0)
        uploadBody = null
    }

}
