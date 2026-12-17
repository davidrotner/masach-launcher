package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import java.time.Instant

/** Strict, data-free wire parsing failure. */
class TransferFormatException(val reason: String) : IllegalArgumentException(reason) {
    override fun toString(): String = "TransferFormatException(reason=$reason)"
}

/**
 * Strict parsers for the actual hub transfer wire: the v1 receipt, the
 * authenticated WSS `transfer.ready` / `transfer.approval_required` frames
 * (ws-server.schema.json) and the mTLS guest-approval decision response
 * (transfer.schema.json). Unknown top-level fields, wrong JSON types,
 * unsupported media types (including HEIC/video), out-of-range sizes and
 * invalid limits fail closed before any transport or storage work.
 */
object TransferWire {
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
    private val APPROVAL_RESPONSE_FIELDS = setOf(
        "protocolVersion", "requestId", "decision", "decidedAt",
    )

    fun parseReceipt(json: String): TransferReceipt {
        val root = parseObject(json)
        return parseReceiptObject(root)
    }

    /** Parses either actual hub -> TV transfer WSS frame (type discriminator). */
    fun parseServerEvent(json: String): TransferServerEvent {
        val root = parseObject(json)
        val type = requireString(root, "type")
        return when (type) {
            "transfer.ready" -> parseReadyObject(root)
            "transfer.approval_required" -> parseApprovalRequiredObject(root)
            else -> throw TransferFormatException("unsupported_transfer_event")
        }
    }

    /** Builds the exact physical-remote decision body accepted by the hub. */
    fun guestApprovalDecisionBody(decision: TransferApprovalDecision): String =
        """{"protocolVersion":"${TransferContract.PROTOCOL_VERSION}","decision":"${decision.wire}","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}"""

    /** Strictly parses the mTLS approval decision response for the exact request. */
    fun parseGuestApprovalDecisionResponse(
        json: String,
        expectedRequestId: String,
        expectedDecision: TransferApprovalDecision,
    ): TransferApprovalDecisionResponse {
        if (!TransferContract.isOpaqueId(expectedRequestId)) {
            throw TransferFormatException("invalid_request_id")
        }
        val root = parseObject(json)
        if (root.keys != APPROVAL_RESPONSE_FIELDS) {
            throw TransferFormatException("invalid_approval_response_fields")
        }
        val protocol = requireString(root, "protocolVersion")
        if (protocol != TransferContract.PROTOCOL_VERSION) {
            throw TransferFormatException("protocol_version_mismatch")
        }
        val requestId = requireString(root, "requestId")
        if (requestId != expectedRequestId) {
            throw TransferFormatException("approval_request_mismatch")
        }
        val decisionWire = requireString(root, "decision")
        val decision = TransferApprovalDecision.fromWire(decisionWire)
            ?: throw TransferFormatException("invalid_approval_decision")
        if (decision != expectedDecision) {
            throw TransferFormatException("approval_decision_mismatch")
        }
        val decidedAt = parseInstant(requireString(root, "decidedAt"), "invalid_decided_at")
        return TransferApprovalDecisionResponse(
            requestId = requestId,
            decision = decision,
            decidedAt = decidedAt,
        )
    }

    private fun parseReadyObject(root: Map<String, JsonValue>): TransferServerEvent.Ready {
        if (root.keys != READY_FIELDS) {
            throw TransferFormatException("invalid_ready_fields")
        }
        requireProtocol(root)
        val connectionId = requireOpaqueId(root, "connectionId")
        val targetInstanceId = requireOpaqueId(root, "targetInstanceId")
        val deviceId = requireOpaqueId(root, "deviceId")
        val roomId = requireOpaqueId(root, "roomId")
        val roleWire = requireString(root, "requesterRole")
        val requesterRole = TransferRequesterRole.fromWire(roleWire)
            ?: throw TransferFormatException("unsupported_requester_role")
        val receiptObj = (root["receipt"] as? JsonValue.Obj)?.values
            ?: throw TransferFormatException("missing_receipt")
        val receipt = parseReceiptObject(receiptObj)
        return TransferServerEvent.Ready(
            connectionId = connectionId,
            targetInstanceId = targetInstanceId,
            deviceId = deviceId,
            roomId = roomId,
            requesterRole = requesterRole,
            receipt = receipt,
        )
    }

    private fun parseApprovalRequiredObject(
        root: Map<String, JsonValue>,
    ): TransferServerEvent.ApprovalRequired {
        if (root.keys != APPROVAL_REQUIRED_FIELDS) {
            throw TransferFormatException("invalid_approval_required_fields")
        }
        requireProtocol(root)
        val connectionId = requireOpaqueId(root, "connectionId")
        val targetInstanceId = requireOpaqueId(root, "targetInstanceId")
        val requestId = requireOpaqueId(root, "requestId")
        if (requireString(root, "role") != "guest_share") {
            throw TransferFormatException("unsupported_requester_role")
        }
        val grantId = requireOpaqueId(root, "grantId")
        if (requireString(root, "approvalMode") != "tv_physical_per_item") {
            throw TransferFormatException("invalid_approval_mode")
        }
        val mediaType = TransferMediaType.fromWire(requireString(root, "mediaType"))
            ?: throw TransferFormatException("unsupported_media_type")
        val size = requireInteger(root, "sizeBytes")
        if (size !in 1..TransferContract.IMAGE_MAX_BYTES) {
            throw TransferFormatException("invalid_size")
        }
        val sha = requireString(root, "sha256")
        if (!TransferContract.isSha256Hex(sha)) throw TransferFormatException("invalid_sha256")
        return try {
            TransferServerEvent.ApprovalRequired(
                connectionId = connectionId,
                targetInstanceId = targetInstanceId,
                requestId = requestId,
                grantId = grantId,
                mediaType = mediaType,
                sizeBytes = size,
                sha256 = sha,
            )
        } catch (_: IllegalArgumentException) {
            throw TransferFormatException("invalid_approval_required")
        }
    }

    private fun requireProtocol(root: Map<String, JsonValue>) {
        if (requireString(root, "protocolVersion") != TransferContract.PROTOCOL_VERSION) {
            throw TransferFormatException("protocol_version_mismatch")
        }
    }

    private fun requireOpaqueId(root: Map<String, JsonValue>, name: String): String {
        val value = requireString(root, name)
        if (!TransferContract.isOpaqueId(value)) throw TransferFormatException("invalid_$name")
        return value
    }

    private fun parseObject(json: String): Map<String, JsonValue> {
        if (json.length > TransferContract.MAX_JSON_CHARS) {
            throw TransferFormatException("json_too_large")
        }
        val parsed = try {
            PairingJson.parse(json)
        } catch (_: Exception) {
            throw TransferFormatException("malformed_json")
        }
        if (depthOf(parsed) > MAX_DEPTH) throw TransferFormatException("json_too_deep")
        return (parsed as? JsonValue.Obj)?.values ?: throw TransferFormatException("malformed_json")
    }

    private fun depthOf(value: JsonValue): Int = when (value) {
        is JsonValue.Obj -> 1 + (value.values.values.maxOfOrNull { depthOf(it) } ?: 0)
        is JsonValue.Arr -> 1 + (value.values.maxOfOrNull { depthOf(it) } ?: 0)
        else -> 0
    }

    private fun parseReceiptObject(obj: Map<String, JsonValue>): TransferReceipt {
        val required = listOf(
            "receiptId", "transferId", "targetDeviceId", "mediaType",
            "sizeBytes", "sha256", "readyAt", "expiresAt",
        )
        if (!obj.keys.containsAll(required)) throw TransferFormatException("missing_receipt_field")

        val receiptId = requireString(obj, "receiptId")
        val transferId = requireString(obj, "transferId")
        val targetDeviceId = requireString(obj, "targetDeviceId")
        if (!TransferContract.isOpaqueId(receiptId) ||
            !TransferContract.isOpaqueId(transferId) ||
            !TransferContract.isOpaqueId(targetDeviceId)
        ) {
            throw TransferFormatException("invalid_receipt_id")
        }

        val mediaWire = requireString(obj, "mediaType")
        val mediaType = TransferMediaType.fromWire(mediaWire)
            ?: throw TransferFormatException("unsupported_media_type")
        val size = requireInteger(obj, "sizeBytes")
        if (size !in 1..TransferContract.IMAGE_MAX_BYTES) {
            throw TransferFormatException("invalid_size")
        }
        val sha = requireString(obj, "sha256")
        if (!TransferContract.isSha256Hex(sha)) throw TransferFormatException("invalid_sha256")
        val readyAt = parseInstant(requireString(obj, "readyAt"), "invalid_ready_at")
        val expiresAt = parseInstant(requireString(obj, "expiresAt"), "invalid_expires_at")
        if (!expiresAt.isAfter(readyAt)) throw TransferFormatException("invalid_receipt_expiry")

        return try {
            TransferReceipt(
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
            throw TransferFormatException("invalid_receipt")
        }
    }

    private fun requireString(obj: Map<String, JsonValue>, name: String): String =
        (obj[name] as? JsonValue.Str)?.value ?: throw TransferFormatException("invalid_$name")

    private fun requireInteger(obj: Map<String, JsonValue>, name: String): Long {
        val number = obj[name] as? JsonValue.Num ?: throw TransferFormatException("invalid_$name")
        if (!INTEGER.matches(number.raw)) throw TransferFormatException("invalid_$name")
        return number.raw.toLongOrNull() ?: throw TransferFormatException("invalid_$name")
    }

    private fun parseInstant(raw: String, reason: String): Instant {
        if (raw.length !in 20..40) throw TransferFormatException(reason)
        return try {
            Instant.parse(raw)
        } catch (_: Exception) {
            throw TransferFormatException(reason)
        }
    }
}
