package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import java.time.Instant

/** Strict, data-free video transfer wire parsing failure. */
class VideoTransferFormatException(val reason: String) : IllegalArgumentException(reason) {
    override fun toString(): String = "VideoTransferFormatException(reason=$reason)"
}

/**
 * Strict parsers for the hub's video `transfer.ready` and
 * `transfer.approval_required` WSS frames. Only `video/mp4` and the exact
 * fields emitted by the current hub/contract are accepted; image frames,
 * unknown fields, wrong types, duplicate keys, extra fields, oversized or
 * malformed payloads fail closed before any prompt, network or player work.
 */
object VideoTransferWire {
    private const val MAX_DEPTH = 32
    private val INTEGER = Regex("^-?(0|[1-9][0-9]*)$")
    private val READY_FIELDS = setOf(
        "type", "protocolVersion", "connectionId", "targetInstanceId", "deviceId",
        "roomId", "requesterRole", "receipt",
    )
    private val APPROVAL_REQUIRED_FIELDS = setOf(
        "type", "protocolVersion", "connectionId", "targetInstanceId", "requestId",
        "role", "grantId", "approvalMode", "mediaType", "sizeBytes", "sha256",
    )
    private val RECEIPT_FIELDS = setOf(
        "receiptId", "transferId", "targetDeviceId", "mediaType",
        "sizeBytes", "sha256", "readyAt", "expiresAt",
    )

    /**
     * Strictly parses a video server event. Non-video transfer frames fail
     * with [VideoTransferFormatException] reason `unsupported_media_type`.
     */
    fun parseServerEvent(json: String): VideoTransferServerEvent {
        val root = parseObject(json)
        val type = requireString(root, "type")
        return when (type) {
            "transfer.ready" -> parseReadyObject(root)
            "transfer.approval_required" -> parseApprovalRequiredObject(root)
            else -> throw VideoTransferFormatException("unsupported_transfer_event")
        }
    }

    /**
     * Convenience router for the shared socket parser: returns a typed video
     * event only when the frame's media type is `video/mp4`, otherwise null
     * so the existing image transfer parser can handle it (or reject it).
     * Malformed video frames throw [VideoTransferFormatException].
     */
    fun parseServerEventIfVideo(json: String): VideoTransferServerEvent? {
        val root = try {
            parseObject(json)
        } catch (_: VideoTransferFormatException) {
            return null
        }
        val type = (root["type"] as? JsonValue.Str)?.value ?: return null
        val mediaType = when (type) {
            "transfer.ready" -> {
                val receipt = (root["receipt"] as? JsonValue.Obj)?.values ?: return null
                (receipt["mediaType"] as? JsonValue.Str)?.value
            }
            "transfer.approval_required" -> (root["mediaType"] as? JsonValue.Str)?.value
            else -> null
        }
        if (mediaType != VideoTransferContract.MEDIA_TYPE_MP4) return null
        return parseServerEvent(json)
    }

    private fun parseReadyObject(root: Map<String, JsonValue>): VideoTransferServerEvent.Ready {
        if (root.keys != READY_FIELDS) {
            throw VideoTransferFormatException("invalid_ready_fields")
        }
        requireProtocol(root)
        val connectionId = requireOpaqueId(root, "connectionId")
        val targetInstanceId = requireOpaqueId(root, "targetInstanceId")
        val deviceId = requireOpaqueId(root, "deviceId")
        val roomId = requireOpaqueId(root, "roomId")
        val roleWire = requireString(root, "requesterRole")
        val requesterRole = TransferRequesterRole.fromWire(roleWire)
            ?: throw VideoTransferFormatException("unsupported_requester_role")
        val receiptObj = (root["receipt"] as? JsonValue.Obj)?.values
            ?: throw VideoTransferFormatException("missing_receipt")
        val receipt = parseReceiptObject(receiptObj)
        return try {
            VideoTransferServerEvent.Ready(
                connectionId = connectionId,
                targetInstanceId = targetInstanceId,
                deviceId = deviceId,
                roomId = roomId,
                requesterRole = requesterRole,
                receipt = receipt,
            )
        } catch (_: IllegalArgumentException) {
            throw VideoTransferFormatException("invalid_ready")
        }
    }

    private fun parseApprovalRequiredObject(
        root: Map<String, JsonValue>,
    ): VideoTransferServerEvent.ApprovalRequired {
        if (root.keys != APPROVAL_REQUIRED_FIELDS) {
            throw VideoTransferFormatException("invalid_approval_required_fields")
        }
        requireProtocol(root)
        val connectionId = requireOpaqueId(root, "connectionId")
        val targetInstanceId = requireOpaqueId(root, "targetInstanceId")
        val requestId = requireOpaqueId(root, "requestId")
        if (requireString(root, "role") != "guest_share") {
            throw VideoTransferFormatException("unsupported_requester_role")
        }
        val grantId = requireOpaqueId(root, "grantId")
        if (requireString(root, "approvalMode") != "tv_physical_per_item") {
            throw VideoTransferFormatException("invalid_approval_mode")
        }
        val mediaType = parseMediaType(requireString(root, "mediaType"))
        val size = requireInteger(root, "sizeBytes")
        if (size !in 1..VideoTransferContract.VIDEO_MAX_BYTES) {
            throw VideoTransferFormatException("invalid_size")
        }
        val sha = requireString(root, "sha256")
        if (!VideoTransferContract.isSha256Hex(sha)) {
            throw VideoTransferFormatException("invalid_sha256")
        }
        return try {
            VideoTransferServerEvent.ApprovalRequired(
                connectionId = connectionId,
                targetInstanceId = targetInstanceId,
                requestId = requestId,
                grantId = grantId,
                mediaType = mediaType,
                sizeBytes = size,
                sha256 = sha,
            )
        } catch (_: IllegalArgumentException) {
            throw VideoTransferFormatException("invalid_approval_required")
        }
    }

    private fun parseReceiptObject(obj: Map<String, JsonValue>): VideoTransferReceipt {
        if (obj.keys != RECEIPT_FIELDS) {
            throw VideoTransferFormatException("invalid_receipt_fields")
        }
        val receiptId = requireString(obj, "receiptId")
        val transferId = requireString(obj, "transferId")
        val targetDeviceId = requireString(obj, "targetDeviceId")
        if (!VideoTransferContract.isOpaqueId(receiptId) ||
            !VideoTransferContract.isOpaqueId(transferId) ||
            !VideoTransferContract.isOpaqueId(targetDeviceId)
        ) {
            throw VideoTransferFormatException("invalid_receipt_id")
        }
        val mediaType = parseMediaType(requireString(obj, "mediaType"))
        val size = requireInteger(obj, "sizeBytes")
        if (size !in 1..VideoTransferContract.VIDEO_MAX_BYTES) {
            throw VideoTransferFormatException("invalid_size")
        }
        val sha = requireString(obj, "sha256")
        if (!VideoTransferContract.isSha256Hex(sha)) {
            throw VideoTransferFormatException("invalid_sha256")
        }
        val readyAt = parseInstant(requireString(obj, "readyAt"), "invalid_ready_at")
        val expiresAt = parseInstant(requireString(obj, "expiresAt"), "invalid_expires_at")
        if (!expiresAt.isAfter(readyAt)) {
            throw VideoTransferFormatException("invalid_receipt_expiry")
        }
        return try {
            VideoTransferReceipt(
                receiptId = receiptId,
                transferId = transferId,
                targetDeviceId = targetDeviceId,
                mediaType = mediaType,
                sizeBytes = size,
                sha256 = sha,
                readyAt = readyAt,
                expiresAt = expiresAt,
            )
        } catch (_: IllegalArgumentException) {
            throw VideoTransferFormatException("invalid_receipt")
        }
    }

    private fun parseMediaType(wire: String): VideoTransferMediaType =
        VideoTransferMediaType.fromWire(wire)
            ?: throw VideoTransferFormatException("unsupported_media_type")

    private fun requireProtocol(root: Map<String, JsonValue>) {
        if (requireString(root, "protocolVersion") != VideoTransferContract.PROTOCOL_VERSION) {
            throw VideoTransferFormatException("protocol_version_mismatch")
        }
    }

    private fun requireOpaqueId(root: Map<String, JsonValue>, name: String): String {
        val value = requireString(root, name)
        if (!VideoTransferContract.isOpaqueId(value)) {
            throw VideoTransferFormatException("invalid_$name")
        }
        return value
    }

    private fun parseObject(json: String): Map<String, JsonValue> {
        if (json.length > VideoTransferContract.MAX_JSON_CHARS) {
            throw VideoTransferFormatException("json_too_large")
        }
        val parsed = try {
            PairingJson.parse(json)
        } catch (_: Exception) {
            throw VideoTransferFormatException("malformed_json")
        }
        if (depthOf(parsed) > MAX_DEPTH) {
            throw VideoTransferFormatException("json_too_deep")
        }
        return (parsed as? JsonValue.Obj)?.values
            ?: throw VideoTransferFormatException("malformed_json")
    }

    private fun depthOf(value: JsonValue): Int = when (value) {
        is JsonValue.Obj -> 1 + (value.values.values.maxOfOrNull { depthOf(it) } ?: 0)
        is JsonValue.Arr -> 1 + (value.values.maxOfOrNull { depthOf(it) } ?: 0)
        else -> 0
    }

    private fun requireString(obj: Map<String, JsonValue>, name: String): String =
        (obj[name] as? JsonValue.Str)?.value
            ?: throw VideoTransferFormatException("invalid_$name")

    private fun requireInteger(obj: Map<String, JsonValue>, name: String): Long {
        val number = obj[name] as? JsonValue.Num
            ?: throw VideoTransferFormatException("invalid_$name")
        if (!INTEGER.matches(number.raw)) {
            throw VideoTransferFormatException("invalid_$name")
        }
        return number.raw.toLongOrNull()
            ?: throw VideoTransferFormatException("invalid_$name")
    }

    private fun parseInstant(raw: String, reason: String): Instant {
        if (raw.length !in 20..40) throw VideoTransferFormatException(reason)
        return try {
            Instant.parse(raw)
        } catch (_: Exception) {
            throw VideoTransferFormatException(reason)
        }
    }
}
