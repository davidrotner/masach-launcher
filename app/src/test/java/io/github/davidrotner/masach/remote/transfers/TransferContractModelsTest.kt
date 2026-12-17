package io.github.davidrotner.masach.remote.transfers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TransferContractModelsTest {
    private val bytes = pngBytes(640, 480)
    private val sha = sha256Hex(bytes)

    private fun receiptJson(
        mediaType: String = "image/png",
        size: Long = bytes.size.toLong(),
        shaValue: String = sha,
        targetDeviceId: String = TEST_DEVICE,
        readyAt: String = T0.toString(),
        expiresAt: String = T0.plusSeconds(900).toString(),
        extra: String = "",
    ): String = buildString {
        append("{")
        append("\"receiptId\":\"receipt_synthetic_0001\",")
        append("\"transferId\":\"transfer_synthetic_0001\",")
        append("\"targetDeviceId\":\"$targetDeviceId\",")
        append("\"mediaType\":\"$mediaType\",")
        append("\"sizeBytes\":$size,")
        append("\"sha256\":\"$shaValue\",")
        append("\"readyAt\":\"$readyAt\",")
        append("\"expiresAt\":\"$expiresAt\"")
        if (extra.isNotEmpty()) append(",$extra")
        append("}")
    }

    private fun readyJson(
        receipt: String = receiptJson(),
        connectionId: String = "conn_synthetic_0001",
        targetInstanceId: String = "instance_synthetic_0001",
        deviceId: String = TEST_DEVICE,
        roomId: String = TEST_ROOM,
        role: String = "room_owner",
        protocol: String = "1.0",
        extra: String = "",
    ): String = buildString {
        append("{")
        append("\"type\":\"transfer.ready\",")
        append("\"protocolVersion\":\"$protocol\",")
        append("\"connectionId\":\"$connectionId\",")
        append("\"targetInstanceId\":\"$targetInstanceId\",")
        append("\"deviceId\":\"$deviceId\",")
        append("\"roomId\":\"$roomId\",")
        append("\"requesterRole\":\"$role\",")
        append("\"receipt\":$receipt")
        if (extra.isNotEmpty()) append(",$extra")
        append("}")
    }

    private fun approvalRequiredJson(
        requestId: String = "trappr_synthetic_0001",
        role: String = "guest_share",
        approvalMode: String = "tv_physical_per_item",
        mediaType: String = "image/png",
        size: Long = bytes.size.toLong(),
        shaValue: String = sha,
        extra: String = "",
    ): String = buildString {
        append("{")
        append("\"type\":\"transfer.approval_required\",")
        append("\"protocolVersion\":\"1.0\",")
        append("\"connectionId\":\"conn_synthetic_0001\",")
        append("\"targetInstanceId\":\"instance_synthetic_0001\",")
        append("\"requestId\":\"$requestId\",")
        append("\"role\":\"$role\",")
        append("\"grantId\":\"grant_synthetic_guest_001\",")
        append("\"approvalMode\":\"$approvalMode\",")
        append("\"mediaType\":\"$mediaType\",")
        append("\"sizeBytes\":$size,")
        append("\"sha256\":\"$shaValue\"")
        if (extra.isNotEmpty()) append(",$extra")
        append("}")
    }

    @Test
    fun parsesActualServerReceiptReadyAndApprovalRequiredFrames() {
        val receipt = TransferWire.parseReceipt(receiptJson())
        assertEquals("transfer_synthetic_0001", receipt.transferId)
        assertEquals(TransferMediaType.PNG, receipt.mediaType)
        assertEquals(bytes.size.toLong(), receipt.sizeBytes)
        assertEquals(sha, receipt.sha256)
        assertFalse(receipt.toString().contains(sha))

        val ready = TransferWire.parseServerEvent(readyJson()) as TransferServerEvent.Ready
        assertEquals("conn_synthetic_0001", ready.connectionId)
        assertEquals("instance_synthetic_0001", ready.targetInstanceId)
        assertEquals(TEST_DEVICE, ready.deviceId)
        assertEquals(TEST_ROOM, ready.roomId)
        assertEquals(TransferRequesterRole.ROOM_OWNER, ready.requesterRole)
        assertEquals(receipt, ready.receipt)
        assertFalse(ready.toString().contains(sha))

        val guestReady = TransferWire.parseServerEvent(
            readyJson(role = "guest_share", receipt = receiptJson(readyAt = "2026-12-16T12:00:02.000Z"))
        ) as TransferServerEvent.Ready
        assertEquals(TransferRequesterRole.GUEST_SHARE, guestReady.requesterRole)

        val approval = TransferWire.parseServerEvent(approvalRequiredJson()) as
            TransferServerEvent.ApprovalRequired
        assertEquals("trappr_synthetic_0001", approval.requestId)
        assertEquals("grant_synthetic_guest_001", approval.grantId)
        assertEquals(TransferMediaType.PNG, approval.mediaType)
        assertEquals(bytes.size.toLong(), approval.sizeBytes)
        assertEquals(sha, approval.sha256)
        assertFalse(approval.toString().contains(sha))

        val withExtraReceiptField = TransferWire.parseReceipt(
            receiptJson(extra = "\"futureServerField\":\"ignored\"")
        )
        assertEquals("transfer_synthetic_0001", withExtraReceiptField.transferId)
    }

    @Test
    fun parsesApprovalDecisionBodyAndResponseStrictly() {
        assertEquals(
            """{"protocolVersion":"1.0","decision":"approve","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}""",
            TransferWire.guestApprovalDecisionBody(TransferApprovalDecision.APPROVE),
        )
        assertEquals(
            """{"protocolVersion":"1.0","decision":"reject","physicalRemoteConfirmed":true,"approvalChannel":"physical_remote_local_modal"}""",
            TransferWire.guestApprovalDecisionBody(TransferApprovalDecision.REJECT),
        )
        val response = TransferWire.parseGuestApprovalDecisionResponse(
            """{"protocolVersion":"1.0","requestId":"trappr_synthetic_0001","decision":"approve","decidedAt":"2026-12-16T10:00:05Z"}""",
            "trappr_synthetic_0001",
            TransferApprovalDecision.APPROVE,
        )
        assertEquals("trappr_synthetic_0001", response.requestId)
        assertEquals(TransferApprovalDecision.APPROVE, response.decision)
        assertEquals("2026-12-16T10:00:05Z", response.decidedAt.toString())

        assertParseFails("approval_request_mismatch") {
            TransferWire.parseGuestApprovalDecisionResponse(
                """{"protocolVersion":"1.0","requestId":"trappr_other_0001","decision":"approve","decidedAt":"2026-12-16T10:00:05Z"}""",
                "trappr_synthetic_0001",
                TransferApprovalDecision.APPROVE,
            )
        }
        assertParseFails("approval_decision_mismatch") {
            TransferWire.parseGuestApprovalDecisionResponse(
                """{"protocolVersion":"1.0","requestId":"trappr_synthetic_0001","decision":"reject","decidedAt":"2026-12-16T10:00:05Z"}""",
                "trappr_synthetic_0001",
                TransferApprovalDecision.APPROVE,
            )
        }
        assertParseFails("invalid_approval_response_fields") {
            TransferWire.parseGuestApprovalDecisionResponse(
                """{"protocolVersion":"1.0","requestId":"trappr_synthetic_0001","decision":"approve","decidedAt":"2026-12-16T10:00:05Z","extra":true}""",
                "trappr_synthetic_0001",
                TransferApprovalDecision.APPROVE,
            )
        }
        assertParseFails("invalid_approval_decision") {
            TransferWire.parseGuestApprovalDecisionResponse(
                """{"protocolVersion":"1.0","requestId":"trappr_synthetic_0001","decision":"later","decidedAt":"2026-12-16T10:00:05Z"}""",
                "trappr_synthetic_0001",
                TransferApprovalDecision.APPROVE,
            )
        }
        assertParseFails("protocol_version_mismatch") {
            TransferWire.parseGuestApprovalDecisionResponse(
                """{"protocolVersion":"2.0","requestId":"trappr_synthetic_0001","decision":"approve","decidedAt":"2026-12-16T10:00:05Z"}""",
                "trappr_synthetic_0001",
                TransferApprovalDecision.APPROVE,
            )
        }
    }

    @Test
    fun rejectsUnsupportedHeicVideoMismatchedFieldsAndMalformedFrames() {
        assertParseFails("unsupported_media_type") {
            TransferWire.parseReceipt(receiptJson(mediaType = "image/heic"))
        }
        assertParseFails("unsupported_media_type") {
            TransferWire.parseReceipt(receiptJson(mediaType = "image/heif"))
        }
        assertParseFails("unsupported_media_type") {
            TransferWire.parseReceipt(receiptJson(mediaType = "video/mp4"))
        }
        assertParseFails("invalid_size") {
            TransferWire.parseReceipt(receiptJson(size = 0))
        }
        assertParseFails("invalid_size") {
            TransferWire.parseReceipt(receiptJson(size = TransferContract.IMAGE_MAX_BYTES + 1))
        }
        assertParseFails("invalid_sha256") {
            TransferWire.parseReceipt(receiptJson(shaValue = sha.uppercase()))
        }
        assertParseFails("invalid_receipt_expiry") {
            TransferWire.parseReceipt(receiptJson(expiresAt = T0.toString()))
        }
        assertParseFails("unsupported_transfer_event") {
            TransferWire.parseServerEvent("""{"type":"transfer.other","protocolVersion":"1.0"}""")
        }
        assertParseFails("invalid_ready_fields") {
            TransferWire.parseServerEvent(readyJson(extra = "\"extra\":true"))
        }
        assertParseFails("invalid_ready_fields") {
            TransferWire.parseServerEvent(
                """{"type":"transfer.ready","protocolVersion":"1.0","connectionId":"conn_synthetic_0001","targetInstanceId":"instance_synthetic_0001","deviceId":"$TEST_DEVICE","receipt":${receiptJson()}}"""
            )
        }
        assertParseFails("unsupported_requester_role") {
            TransferWire.parseServerEvent(readyJson(role = "family_remote"))
        }
        assertParseFails("protocol_version_mismatch") {
            TransferWire.parseServerEvent(readyJson(protocol = "2.0"))
        }
        assertParseFails("protocol_version_mismatch") {
            TransferWire.parseServerEvent(
                approvalRequiredJson().replace("\"protocolVersion\":\"1.0\"", "\"protocolVersion\":\"2.0\"")
            )
        }
        assertParseFails("invalid_approval_required_fields") {
            TransferWire.parseServerEvent(approvalRequiredJson(extra = "\"extra\":true"))
        }
        assertParseFails("unsupported_requester_role") {
            TransferWire.parseServerEvent(approvalRequiredJson(role = "room_owner"))
        }
        assertParseFails("invalid_approval_mode") {
            TransferWire.parseServerEvent(approvalRequiredJson(approvalMode = "none"))
        }
        assertParseFails("unsupported_media_type") {
            TransferWire.parseServerEvent(approvalRequiredJson(mediaType = "video/mp4"))
        }
        assertParseFails("invalid_size") {
            TransferWire.parseServerEvent(
                approvalRequiredJson(size = TransferContract.IMAGE_MAX_BYTES + 1)
            )
        }
        assertParseFails("invalid_sha256") {
            TransferWire.parseServerEvent(approvalRequiredJson(shaValue = "not-a-hash"))
        }
        assertParseFails("invalid_requestId") {
            TransferWire.parseServerEvent(approvalRequiredJson(requestId = "short"))
        }
        assertParseFails("malformed_json") {
            TransferWire.parseReceipt("{not json")
        }
        assertParseFails("json_too_large") {
            TransferWire.parseReceipt("{" + "x".repeat(TransferContract.MAX_JSON_CHARS) + "}")
        }
    }

    @Test
    fun effectiveDeadlineIsCappedByReceiptReadyAndOfferWindows() {
        val ready = T0
        val receipt = testReceipt(
            readyAt = ready,
            expiresAt = ready.plusSeconds(7_200),
        )
        val item = testIncoming(receipt)
        assertEquals(
            ready.plusSeconds(900),
            item.effectiveDeadline(ready.plusSeconds(10)),
        )
        val lateOffer = ready.plusSeconds(800)
        assertEquals(
            ready.plusSeconds(900),
            item.effectiveDeadline(lateOffer),
        )
        val earlierReceipt = testReceipt(
            readyAt = ready,
            expiresAt = ready.plusSeconds(30),
        )
        assertEquals(
            ready.plusSeconds(30),
            testIncoming(earlierReceipt).effectiveDeadline(ready),
        )
    }

    @Test
    fun bindingValidationGuestApprovalSatisfactionAndRedaction() {
        val binding = testBinding()
        val item = testIncoming()
        assertTrue(binding.matches(item))
        assertTrue(binding.isCertificateValidAt(T0))
        assertFalse(binding.isCertificateValidAt(T0.plusSeconds(86_400)))
        assertFalse(binding.isCertificateValidAt(T0.minusSeconds(3_601)))
        assertTrue(binding.toString().contains("redacted"))
        assertFalse(binding.toString().contains("example.test"))
        assertFalse(item.toString().contains("sha"))

        val pendingGuest = IncomingTransfer(
            receipt = testReceipt(),
            roomId = TEST_ROOM,
            requesterRole = TransferRequesterRole.GUEST_SHARE,
        )
        assertTrue(pendingGuest.requiresGuestApproval)
        val satisfiedGuest = pendingGuest.copy(guestApprovalSatisfied = true)
        assertFalse(satisfiedGuest.requiresGuestApproval)
        try {
            IncomingTransfer(
                receipt = testReceipt(),
                roomId = TEST_ROOM,
                requesterRole = TransferRequesterRole.ROOM_OWNER,
                guestApprovalSatisfied = true,
            )
            fail("owner cannot claim guest approval satisfaction")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    private fun assertParseFails(reason: String, block: () -> Unit) {
        try {
            block()
            fail("expected TransferFormatException($reason)")
        } catch (e: TransferFormatException) {
            assertEquals(reason, e.reason)
        }
    }
}
