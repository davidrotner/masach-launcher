package io.github.davidrotner.masach.remote.screenshots

import io.github.davidrotner.masach.remote.commands.CommandContract
import io.github.davidrotner.masach.remote.commands.CommandRole
import java.time.Duration
import java.time.Instant

/** Frozen 2.1 approved Home-only screenshot bounds from contracts/LOCAL-2.1.md. */
object ScreenshotContract {
    const val PROTOCOL_VERSION = "1.0"
    const val OWNER_MODE = "paired_owner"
    const val APPROVAL_MODE = "physical_remote_per_capture"
    const val CAPTURE_SCOPE = "masach_home_window"
    const val FORMAT = "png"
    const val APPROVAL_CHANNEL = "physical_remote_local_modal"
    const val MAX_BYTES = 4_194_304
    const val MAX_DIMENSION = 4_096
    const val APPROVAL_TIMEOUT_MS = 30_000L
    const val DELIVERY_TTL_MS = 15_000L
    val APPROVAL_TIMEOUT: Duration = Duration.ofMillis(APPROVAL_TIMEOUT_MS)
    const val UPLOAD_PATH_PREFIX = "/v1/tv/screenshots/"

    fun uploadPath(requestId: String): String {
        require(CommandContract.isOpaqueId(requestId)) { "requestId" }
        return "$UPLOAD_PATH_PREFIX$requestId"
    }
}

enum class ScreenshotRejectionCode(val wire: String, val retryable: Boolean) {
    APPROVAL_REJECTED("approval_rejected", true),
    APPROVAL_EXPIRED("approval_expired", true),
    DELIVERY_EXPIRED("delivery_expired", true),
    PROTECTED_CONTENT("protected_content", true),
    NOT_FOREGROUND("not_foreground", true),
    EXTERNAL_APP("external_app", true),
    CAPTURE_FAILED("capture_failed", true),
    UNSUPPORTED("unsupported", false),
    INVALID_REQUEST("invalid_request", false),
    EXPIRED("expired", false),
    CANCELLED("cancelled", true),
    STALE_INSTANCE("stale_instance", false),
    OUT_OF_ORDER("out_of_order", false);

    companion object {
        fun fromWire(value: String): ScreenshotRejectionCode? = values().firstOrNull { it.wire == value }
    }
}

data class ScreenshotRejection(
    val code: ScreenshotRejectionCode,
    val retryable: Boolean = code.retryable,
) {
    override fun toString(): String = "ScreenshotRejection(code=${code.wire}, retryable=$retryable)"
}

enum class ScreenshotResultStatus(val wire: String) {
    REJECTED("rejected"),
    FAILED("failed"),
    CANCELLED("cancelled");

    companion object {
        fun fromWire(value: String): ScreenshotResultStatus? = values().firstOrNull { it.wire == value }
    }
}

/** WSS screenshot.result body; it never carries image bytes or the captured image. */
data class ScreenshotResultMessage(
    val deviceId: String,
    val instanceId: String,
    val requestId: String,
    val status: ScreenshotResultStatus,
    val completedAt: Instant,
    val duplicate: Boolean = false,
    val rejection: ScreenshotRejection? = null,
) {
    init {
        require(SocketIds.isOpaque(deviceId)) { "deviceId" }
        require(SocketIds.isOpaque(instanceId)) { "instanceId" }
        require(SocketIds.isOpaque(requestId)) { "requestId" }
        when (status) {
            ScreenshotResultStatus.REJECTED, ScreenshotResultStatus.FAILED ->
                require(rejection != null) { "rejected/failed requires rejection" }
            ScreenshotResultStatus.CANCELLED ->
                require(rejection == null) { "cancelled requires null rejection" }
        }
    }

    override fun toString(): String =
        "ScreenshotResultMessage(requestId=$requestId, status=${status.wire}, " +
            "completedAt=$completedAt, duplicate=$duplicate, rejection=${rejection?.code?.wire})"
}

/** Strict hub-to-TV screenshot.request envelope (validated before any modal/capture). */
data class ScreenshotRequest(
    val connectionId: String,
    val targetInstanceId: String,
    val requestId: String,
    val issuedAt: Instant,
    val expiresAt: Instant,
    val role: CommandRole,
    val grantId: String,
    val approvalMode: String,
    val captureScope: String,
    val format: String,
    val maxBytes: Int,
) {
    init {
        require(SocketIds.isOpaque(connectionId)) { "connectionId" }
        require(SocketIds.isOpaque(targetInstanceId)) { "targetInstanceId" }
        require(SocketIds.isOpaque(requestId)) { "requestId" }
        require(SocketIds.isOpaque(grantId)) { "grantId" }
        require(approvalMode == ScreenshotContract.APPROVAL_MODE || approvalMode == ScreenshotContract.OWNER_MODE) { "approvalMode" }
        require(captureScope == ScreenshotContract.CAPTURE_SCOPE) { "captureScope" }
        require(format == ScreenshotContract.FORMAT) { "format" }
        require(maxBytes in 1..ScreenshotContract.MAX_BYTES) { "maxBytes" }
        require(expiresAt.isAfter(issuedAt)) { "expiry" }
        val lifetime = try {
            Duration.between(issuedAt, expiresAt)
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("expiry")
        }
        require(lifetime.toMillis() in 1..ScreenshotContract.APPROVAL_TIMEOUT_MS) { "expiry" }
    }

    override fun toString(): String =
        "ScreenshotRequest(requestId=$requestId, expiresAt=$expiresAt, maxBytes=$maxBytes)"
}

internal object SocketIds {
    fun isOpaque(value: String): Boolean = CommandContract.isOpaqueId(value)
}

/** Typed physical decision; only the Activity physical key path may create it. */
enum class ScreenshotPhysicalDecision {
    APPROVE,
    REJECT,
}

/** Local UI operation state shared with Compose; never contains image bytes/base64. */
sealed interface ScreenshotUiState {
    data object Idle : ScreenshotUiState

    data class AwaitingApproval(
        val requestId: String,
        val expiresAt: Instant,
        val maxBytes: Int,
    ) : ScreenshotUiState

    data class Uploading(
        val requestId: String,
    ) : ScreenshotUiState

    data class Feedback(
        val eventId: Long,
        val sent: Boolean,
    ) : ScreenshotUiState
}
