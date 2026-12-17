package io.github.davidrotner.masach.remote.transfers

import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferServerSessionTest {
    private class RecordingApprovalTransport(
        var handler: (TransferApprovalRequest) -> TransferApprovalSubmitResult = { request ->
            TransferApprovalSubmitResult.Decided(
                TransferApprovalDecisionResponse(
                    requestId = request.requestId,
                    decision = request.decision,
                    decidedAt = T0,
                )
            )
        },
    ) : TransferApprovalTransport {
        val requests = ArrayList<TransferApprovalRequest>()
        override fun submitDecision(request: TransferApprovalRequest): TransferApprovalSubmitResult {
            requests += request
            return handler(request)
        }
    }

    private class SessionHarness(
        val binding: TransferReceiverBinding = testBinding(),
        val clock: TestClock = TestClock(T0),
    ) {
        val tempStore = TrackingTempStore()
        val decoder = FakeDecoder()
        val contentTransport = FakeTransport {
            TransferContentOpenResult.Failed(TransferTransportFailure.NETWORK_UNAVAILABLE)
        }
        val approvalTransport = RecordingApprovalTransport()
        val controller = TransferReceiverController(
            binding = binding,
            transport = contentTransport,
            tempStore = tempStore,
            decoder = decoder,
            clock = clock,
        )
        val session = TransferServerSession(
            binding = binding,
            controller = controller,
            approvalTransport = approvalTransport,
            clock = clock,
        )

        fun attach() = session.attachConnection(CONNECTION, INSTANCE)

        fun serve(bytes: ByteArray) {
            contentTransport.handler = {
                TransferContentOpenResult.Opened(
                    FakeResponse(body = bytes, contentLength = bytes.size.toLong())
                )
            }
        }

        fun readyFrame(
            receipt: TransferReceipt = testReceipt(),
            role: String = "room_owner",
            roomId: String = TEST_ROOM,
            deviceId: String = TEST_DEVICE,
            connectionId: String = CONNECTION,
            targetInstanceId: String = INSTANCE,
        ): String = buildString {
            append("{")
            append("\"type\":\"transfer.ready\",")
            append("\"protocolVersion\":\"1.0\",")
            append("\"connectionId\":\"$connectionId\",")
            append("\"targetInstanceId\":\"$targetInstanceId\",")
            append("\"deviceId\":\"$deviceId\",")
            append("\"roomId\":\"$roomId\",")
            append("\"requesterRole\":\"$role\",")
            append("\"receipt\":{")
            append("\"receiptId\":\"${receipt.receiptId}\",")
            append("\"transferId\":\"${receipt.transferId}\",")
            append("\"targetDeviceId\":\"${receipt.targetDeviceId}\",")
            append("\"mediaType\":\"${receipt.mediaType.wire}\",")
            append("\"sizeBytes\":${receipt.sizeBytes},")
            append("\"sha256\":\"${receipt.sha256}\",")
            append("\"readyAt\":\"${receipt.readyAt}\",")
            append("\"expiresAt\":\"${receipt.expiresAt}\"")
            append("}}")
        }

        fun approvalFrame(
            requestId: String = APPROVAL_ID,
            mediaType: TransferMediaType = TransferMediaType.PNG,
            bytes: ByteArray = pngBytes(800, 600),
        ): String =
            """{"type":"transfer.approval_required","protocolVersion":"1.0","connectionId":"$CONNECTION","targetInstanceId":"$INSTANCE","requestId":"$requestId","role":"guest_share","grantId":"grant_synthetic_guest_001","approvalMode":"tv_physical_per_item","mediaType":"${mediaType.wire}","sizeBytes":${bytes.size},"sha256":"${sha256Hex(bytes)}"}"""
    }

    private fun assertOfferedRejected(
        outcome: TransferServerFrameOutcome,
        expected: TransferFailureCode,
    ) {
        assertTrue("expected Rejected($expected), got $outcome", outcome is TransferServerFrameOutcome.Rejected)
        assertEquals(expected, (outcome as TransferServerFrameOutcome.Rejected).failure)
    }

    @Test
    fun ownerReadyBindsConnectionRoomDeviceBeforeFetchAndOnlyDisplaysAfterVerification() {
        val h = SessionHarness()
        h.attach()
        val bytes = pngBytes(800, 600)
        val receipt = testReceipt(bytes = bytes)
        val outcome = h.session.onSocketText(h.readyFrame(receipt))
        assertTrue(outcome is TransferServerFrameOutcome.Offered)
        assertEquals(
            TransferOfferOutcome.ReadyToFetch(
                transferId = receipt.transferId,
                mediaType = receipt.mediaType,
                sizeBytes = receipt.sizeBytes,
                expiresAt = T0.plusSeconds(900),
            ),
            (outcome as TransferServerFrameOutcome.Offered).outcome,
        )
        assertTrue(h.contentTransport.requests.isEmpty())
        assertTrue(h.tempStore.created.isEmpty())

        h.serve(bytes)
        val fetched = h.controller.fetchPending(T0)
        assertTrue(fetched is TransferFetchOutcome.Displaying)
        assertEquals(800, (fetched as TransferFetchOutcome.Displaying).width)
        assertEquals(600, fetched.height)
        assertEquals(1, h.contentTransport.requests.size)
        assertTrue(h.tempStore.remainingFiles().isEmpty())
        assertTrue(h.controller.state.value.displaying)
    }

    @Test
    fun readyRejectsWrongRoomDeviceConnectionInstanceAndWireRoleWithoutSideEffects() {
        val h = SessionHarness()
        h.attach()
        val receipt = testReceipt()
        assertOfferedRejected(
            h.session.onSocketText(h.readyFrame(receipt, roomId = "room_other_0001")),
            TransferFailureCode.ROOM_MISMATCH,
        )
        assertOfferedRejected(
            h.session.onSocketText(h.readyFrame(receipt, deviceId = "dev_other_tv_0001")),
            TransferFailureCode.TARGET_DEVICE_MISMATCH,
        )
        assertOfferedRejected(
            h.session.onSocketText(
                h.readyFrame(receipt.copy(targetDeviceId = "dev_other_tv_0001"))
            ),
            TransferFailureCode.TARGET_DEVICE_MISMATCH,
        )
        assertOfferedRejected(
            h.session.onSocketText(h.readyFrame(receipt, connectionId = "conn_other_0001")),
            TransferFailureCode.STALE_SESSION,
        )
        assertOfferedRejected(
            h.session.onSocketText(h.readyFrame(receipt, targetInstanceId = "instance_other_0001")),
            TransferFailureCode.STALE_SESSION,
        )
        h.session.onConnectionLost()
        assertOfferedRejected(
            h.session.onSocketText(h.readyFrame(receipt)),
            TransferFailureCode.STALE_SESSION,
        )
        assertEquals(TransferReceiverPhase.IDLE, h.controller.state.value.phase)
        assertTrue(h.contentTransport.requests.isEmpty())
        assertTrue(h.tempStore.created.isEmpty())
        assertTrue(h.decoder.calls.isEmpty())
    }

    @Test
    fun guestApprovalRequiredCannotFetchAndNetworkCommandCannotApprove() {
        val h = SessionHarness()
        h.attach()
        val bytes = pngBytes(640, 480)
        val outcome = h.session.onSocketText(h.approvalFrame(bytes = bytes))
        assertTrue(outcome is TransferServerFrameOutcome.GuestApprovalPrompted)
        val prompt = (outcome as TransferServerFrameOutcome.GuestApprovalPrompted).prompt
        assertEquals(APPROVAL_ID, prompt.requestId)
        assertEquals(bytes.size.toLong(), prompt.sizeBytes)
        assertEquals(prompt, h.session.guestApproval.value)
        assertFalse(h.session.guestApproval.value!!.toString().contains(sha256Hex(bytes)))
        assertEquals(
            TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY),
            h.controller.fetchPending(T0),
        )
        assertTrue(h.contentTransport.requests.isEmpty())
        assertTrue(h.approvalTransport.requests.isEmpty())

        val network = h.session.decideGuestApproval(
            APPROVAL_ID,
            TransferApprovalDecision.APPROVE,
            TransferApprovalSource.NETWORK_COMMAND,
            T0,
        )
        assertEquals(
            TransferGuestApprovalOutcome.Rejected(
                TransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
            ),
            network,
        )
        assertTrue(h.approvalTransport.requests.isEmpty())
        assertNotNull(h.session.guestApproval.value)
        assertTrue(h.contentTransport.requests.isEmpty())
        assertTrue(h.tempStore.created.isEmpty())
    }

    @Test
    fun guestPhysicalApprovalPostsExactRequestThenMatchingReadyFetchesAsSatisfiedGuest() {
        val h = SessionHarness()
        h.attach()
        val bytes = pngBytes(800, 600)
        val digest = sha256Hex(bytes)
        h.session.onSocketText(h.approvalFrame(bytes = bytes))
        val decided = h.session.decideGuestApproval(
            APPROVAL_ID,
            TransferApprovalDecision.APPROVE,
            TransferApprovalSource.PHYSICAL_REMOTE,
            T0,
        )
        assertTrue(decided is TransferGuestApprovalOutcome.Submitted)
        decided as TransferGuestApprovalOutcome.Submitted
        assertEquals(APPROVAL_ID, decided.requestId)
        assertEquals(T0, decided.decidedAt)
        assertEquals(1, h.approvalTransport.requests.size)
        val request = h.approvalTransport.requests.single()
        assertEquals(APPROVAL_ID, request.requestId)
        assertEquals(TransferApprovalDecision.APPROVE, request.decision)
        assertEquals(
            "https://hub.example.test/v1/tv/transfers/approvals/$APPROVAL_ID",
            request.endpoint.url,
        )
        assertNull(h.session.guestApproval.value)
        assertFalse(request.cancelSignal.isCancelled)

        // Ready arriving for the exact approved digest is already satisfied.
        val receipt = testReceipt(bytes = bytes, sha256Override = digest)
        val ready = h.session.onSocketText(h.readyFrame(receipt, role = "guest_share"))
        assertTrue(ready is TransferServerFrameOutcome.Offered)
        val offer = (ready as TransferServerFrameOutcome.Offered).outcome
        assertTrue(offer is TransferOfferOutcome.ReadyToFetch)
        assertEquals(TransferReceiverPhase.READY_TO_FETCH, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.guestApprovalGranted)
        assertEquals(TransferRequesterRole.GUEST_SHARE, h.controller.state.value.requesterRole)
        assertTrue(h.contentTransport.requests.isEmpty())

        h.serve(bytes)
        assertTrue(h.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
        assertEquals(1, h.contentTransport.requests.size)
        assertTrue(h.tempStore.remainingFiles().isEmpty())
    }

    @Test
    fun guestReadyWithoutApprovedDigestStaysBehindPhysicalGateAndRejectsPendingOrRejected() {
        val bytes = pngBytes(800, 600)
        // Guest role over wire but no local approval record: controller still
        // requires a separate physical approval (fail closed, no fetch).
        run {
            val h = SessionHarness()
            h.attach()
            val receipt = testReceipt(bytes = bytes)
            val ready = h.session.onSocketText(h.readyFrame(receipt, role = "guest_share"))
            assertTrue(ready is TransferServerFrameOutcome.Offered)
            val offer = (ready as TransferServerFrameOutcome.Offered).outcome
            assertTrue(offer is TransferOfferOutcome.AwaitingGuestApproval)
            assertEquals(
                TransferFetchOutcome.Rejected(TransferFailureCode.NOT_APPROVED),
                h.controller.fetchPending(T0),
            )
            assertTrue(h.contentTransport.requests.isEmpty())
        }
        // Ready while approval request is still pending: reject fail closed.
        run {
            val h = SessionHarness()
            h.attach()
            h.session.onSocketText(h.approvalFrame(bytes = bytes))
            assertOfferedRejected(
                h.session.onSocketText(
                    h.readyFrame(testReceipt(bytes = bytes), role = "guest_share")
                ),
                TransferFailureCode.NOT_APPROVED,
            )
            assertEquals(TransferReceiverPhase.IDLE, h.controller.state.value.phase)
        }
        // Rejected approval: ready for same digest is rejected.
        run {
            val h = SessionHarness()
            h.attach()
            h.session.onSocketText(h.approvalFrame(bytes = bytes))
            val rejected = h.session.decideGuestApproval(
                APPROVAL_ID,
                TransferApprovalDecision.REJECT,
                TransferApprovalSource.PHYSICAL_REMOTE,
                T0,
            )
            assertTrue(rejected is TransferGuestApprovalOutcome.Submitted)
            assertOfferedRejected(
                h.session.onSocketText(
                    h.readyFrame(testReceipt(bytes = bytes), role = "guest_share")
                ),
                TransferFailureCode.GUEST_APPROVAL_REJECTED,
            )
        }
    }

    @Test
    fun failedApprovalTransportIsRetryableAndStaleResultAfterDisconnectIsIgnored() {
        run {
            val h = SessionHarness()
            h.attach()
            h.approvalTransport.handler = {
                TransferApprovalSubmitResult.Failed(TransferFailureCode.TRANSPORT_FAILURE)
            }
            h.session.onSocketText(h.approvalFrame())
            val failed = h.session.decideGuestApproval(
                APPROVAL_ID,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                T0,
            )
            assertEquals(
                TransferGuestApprovalOutcome.Failed(TransferFailureCode.TRANSPORT_FAILURE),
                failed,
            )
            assertNotNull(h.session.guestApproval.value)
            h.approvalTransport.handler = { request ->
                TransferApprovalSubmitResult.Decided(
                    TransferApprovalDecisionResponse(request.requestId, request.decision, T0)
                )
            }
            val retried = h.session.decideGuestApproval(
                APPROVAL_ID,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                T0,
            )
            assertTrue(retried is TransferGuestApprovalOutcome.Submitted)
        }
        run {
            val h = SessionHarness()
            h.attach()
            h.session.onSocketText(h.approvalFrame())
            lateinit var captured: TransferApprovalRequest
            h.approvalTransport.handler = { request ->
                captured = request
                TransferApprovalSubmitResult.Decided(
                    TransferApprovalDecisionResponse(request.requestId, request.decision, T0)
                )
            }
            var inFlight: TransferGuestApprovalOutcome? = null
            h.approvalTransport.handler = { request ->
                captured = request
                h.session.onConnectionLost()
                TransferApprovalSubmitResult.Decided(
                    TransferApprovalDecisionResponse(request.requestId, request.decision, T0)
                )
            }
            inFlight = h.session.decideGuestApproval(
                APPROVAL_ID,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                T0,
            )
            assertEquals(
                TransferGuestApprovalOutcome.Rejected(TransferFailureCode.STALE_SESSION),
                inFlight,
            )
            assertTrue(captured.cancelSignal.isCancelled)
            assertNull(h.session.guestApproval.value)
            // Stale approval must not have recorded an approved digest.
            h.attach()
            h.session.onSocketText(h.approvalFrame())
            assertOfferedRejected(
                h.session.onSocketText(
                    h.readyFrame(testReceipt(bytes = pngBytes(800, 600)), role = "guest_share")
                ),
                TransferFailureCode.NOT_APPROVED,
            )
        }
    }

    @Test
    fun promptTimeoutAndLifecycleCleanupStopMediaAndClearGuestState() {
        run {
            val h = SessionHarness()
            h.attach()
            h.session.onSocketText(h.approvalFrame())
            assertNotNull(h.session.guestApproval.value)
            h.clock.now = T0.plusSeconds(TransferContract.GUEST_APPROVAL_TIMEOUT_SECONDS)
            assertTrue(h.session.tick(h.clock.now))
            assertNull(h.session.guestApproval.value)
            assertEquals(
                TransferGuestApprovalOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_MISMATCH),
                h.session.decideGuestApproval(
                    APPROVAL_ID,
                    TransferApprovalDecision.APPROVE,
                    TransferApprovalSource.PHYSICAL_REMOTE,
                    h.clock.now,
                ),
            )
            assertTrue(h.approvalTransport.requests.isEmpty())
        }
        val hooks: List<Pair<TransferStopReason, (SessionHarness) -> Boolean>> = listOf(
            TransferStopReason.CONNECTION_LOST to { h -> h.session.onConnectionLost() },
            TransferStopReason.PAIRING_REVOKED to { h -> h.session.onPairingRevoked() },
            TransferStopReason.AUTHORIZATION_REVOKED to { h -> h.session.onAuthorizationRevoked() },
            TransferStopReason.LIFECYCLE_STOP to { h -> h.session.onLifecycleStop() },
        )
        for ((reason, action) in hooks) {
            val h = SessionHarness()
            h.attach()
            val bytes = pngBytes(50, 50)
            h.serve(bytes)
            h.session.onSocketText(h.readyFrame(testReceipt(bytes = bytes)))
            assertTrue(h.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
            val image = h.controller.state.value.image as FakeImage
            h.session.onSocketText(
                h.approvalFrame(requestId = "trappr_synthetic_0002", bytes = bytes)
            )
            assertNotNull(h.session.guestApproval.value)
            assertTrue(action(h))
            assertEquals(TransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(reason, h.controller.state.value.stopReason)
            assertNull(h.controller.state.value.image)
            assertFalse(h.controller.state.value.displaying)
            assertEquals(1, image.closedCount)
            assertNull(h.session.guestApproval.value)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
        }
    }

    @Test
    fun duplicateApprovalFrameIsIdempotentAndApprovalFailureCodesFailClosed() {
        val h = SessionHarness()
        h.attach()
        val first = h.session.onSocketText(h.approvalFrame())
        val second = h.session.onSocketText(h.approvalFrame())
        assertEquals(
            (first as TransferServerFrameOutcome.GuestApprovalPrompted).prompt,
            (second as TransferServerFrameOutcome.GuestApprovalPrompted).prompt,
        )
        h.approvalTransport.handler = {
            TransferApprovalSubmitResult.Failed(TransferFailureCode.CONFLICT)
        }
        assertEquals(
            TransferGuestApprovalOutcome.Failed(TransferFailureCode.CONFLICT),
            h.session.decideGuestApproval(
                APPROVAL_ID,
                TransferApprovalDecision.APPROVE,
                TransferApprovalSource.PHYSICAL_REMOTE,
                T0,
            ),
        )
        assertNull(h.controller.state.value.image)
        assertFalse(h.controller.state.value.displaying)
    }

    companion object {
        private const val CONNECTION = "conn_synthetic_0001"
        private const val INSTANCE = "instance_synthetic_0001"
        private const val APPROVAL_ID = "trappr_synthetic_0001"
    }
}
