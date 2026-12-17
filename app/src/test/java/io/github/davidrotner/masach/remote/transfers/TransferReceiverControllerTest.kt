package io.github.davidrotner.masach.remote.transfers

import java.io.IOException
import java.io.InputStream
import java.time.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferReceiverControllerTest {
    private class Harness(
        val binding: TransferReceiverBinding = testBinding(),
        val clock: TestClock = TestClock(T0),
    ) {
        val tempStore = TrackingTempStore()
        val decoder = FakeDecoder()
        val transport = FakeTransport {
            TransferContentOpenResult.Failed(TransferTransportFailure.NETWORK_UNAVAILABLE)
        }
        val controller = TransferReceiverController(
            binding = binding,
            transport = transport,
            tempStore = tempStore,
            decoder = decoder,
            clock = clock,
        )

        fun serve(bytes: ByteArray): FakeResponse {
            val response = FakeResponse(
                body = bytes,
                contentLength = bytes.size.toLong(),
            )
            transport.handler = { TransferContentOpenResult.Opened(response) }
            return response
        }

        fun offerOwner(
            bytes: ByteArray = pngBytes(800, 600),
            mediaType: TransferMediaType = TransferMediaType.PNG,
            receipt: TransferReceipt = testReceipt(bytes = bytes, mediaType = mediaType),
        ): TransferOfferOutcome =
            controller.offer(testIncoming(receipt), clock.now)
    }

    private fun assertFetchFailed(
        outcome: TransferFetchOutcome,
        expected: TransferFailureCode,
    ) {
        assertTrue("expected Failed($expected), got $outcome", outcome is TransferFetchOutcome.Failed)
        assertEquals(expected, (outcome as TransferFetchOutcome.Failed).failure)
    }

    @Test
    fun ownerOfferFetchesVerifiesDigestDeletesTempAndDisplaysUntilPhysicalStop() {
        val h = Harness()
        val bytes = pngBytes(800, 600)
        val receipt = testReceipt(bytes = bytes)
        val outcome = h.offerOwner(bytes)
        assertTrue(outcome is TransferOfferOutcome.ReadyToFetch)
        assertEquals(TransferReceiverPhase.READY_TO_FETCH, h.controller.state.value.phase)
        assertEquals(1L, h.controller.state.value.generation)
        assertTrue(h.transport.requests.isEmpty())

        var response: FakeResponse? = null
        h.transport.handler = { request ->
            val fake = FakeResponse(body = bytes, contentLength = bytes.size.toLong())
            response = fake
            TransferContentOpenResult.Opened(fake)
        }
        val fetched = h.controller.fetchPending(T0)
        assertTrue(fetched is TransferFetchOutcome.Displaying)
        val displaying = fetched as TransferFetchOutcome.Displaying
        assertEquals(receipt.transferId, displaying.transferId)
        assertEquals(800, displaying.width)
        assertEquals(600, displaying.height)

        assertEquals(1, h.transport.requests.size)
        val request = h.transport.requests.single()
        assertEquals(receipt.transferId, request.transferId)
        assertEquals("hub.example.test", request.endpoint.host)
        assertEquals(
            "https://hub.example.test/v1/transfers/${receipt.transferId}/content",
            request.endpoint.url,
        )
        assertTrue(response!!.closed)
        assertEquals(1, h.tempStore.created.size)
        assertFalse(h.tempStore.created.single().exists())
        assertTrue(h.tempStore.remainingFiles().isEmpty())
        assertEquals(1, h.decoder.calls.size)
        val call = h.decoder.calls.single()
        assertEquals(TransferMediaType.PNG, call.mediaType)
        assertEquals(800, call.width)
        assertEquals(600, call.height)
        assertEquals(JpegOrientation.NORMAL, call.orientation)

        val state = h.controller.state.value
        assertEquals(TransferReceiverPhase.DISPLAYING, state.phase)
        assertTrue(state.displaying)
        assertEquals(800, state.width)
        assertEquals(600, state.height)
        val image = state.image as FakeImage
        assertEquals(0, image.closedCount)
        assertTrue(state.toString().contains("redacted"))
        assertFalse(state.toString().contains(receipt.sha256))
        assertFalse(state.toString().contains("masach-transfer"))

        assertTrue(h.controller.stopPhysical())
        val stopped = h.controller.state.value
        assertEquals(TransferReceiverPhase.STOPPED, stopped.phase)
        assertEquals(TransferStopReason.PHYSICAL_STOP, stopped.stopReason)
        assertNull(stopped.image)
        assertFalse(stopped.displaying)
        assertEquals(1, image.closedCount)
        assertFalse(h.controller.stopPhysical())
        assertEquals(1, image.closedCount)
        assertTrue(h.tempStore.remainingFiles().isEmpty())
    }

    @Test
    fun guestRequiresExplicitPhysicalApprovalBeforeFetch() {
        val h = Harness()
        val bytes = pngBytes(640, 480)
        val guest = testIncoming(
            receipt = testReceipt(bytes = bytes),
            role = TransferRequesterRole.GUEST_SHARE,
        )
        val offered = h.controller.offer(guest, T0)
        assertTrue(offered is TransferOfferOutcome.AwaitingGuestApproval)
        assertEquals(TransferReceiverPhase.AWAITING_GUEST_APPROVAL, h.controller.state.value.phase)
        assertTrue(h.controller.state.value.needsGuestApproval)

        val unapproved = h.controller.fetchPending(T0)
        assertEquals(
            TransferFetchOutcome.Rejected(TransferFailureCode.NOT_APPROVED),
            unapproved,
        )
        assertTrue(h.transport.requests.isEmpty())
        assertTrue(h.tempStore.created.isEmpty())

        assertEquals(
            TransferApprovalOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_MISMATCH),
            h.controller.approveGuest("transfer_other_0001", TransferApprovalSource.PHYSICAL_REMOTE, T0),
        )
        assertEquals(
            TransferApprovalOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL),
            h.controller.approveGuest(guest.receipt.transferId, TransferApprovalSource.NETWORK_COMMAND, T0),
        )
        assertEquals(
            TransferFetchOutcome.Rejected(TransferFailureCode.NOT_APPROVED),
            h.controller.fetchPending(T0),
        )
        assertTrue(h.transport.requests.isEmpty())

        assertEquals(
            TransferApprovalOutcome.Approved(guest.receipt.transferId),
            h.controller.approveGuest(guest.receipt.transferId, TransferApprovalSource.PHYSICAL_REMOTE, T0),
        )
        assertTrue(h.controller.state.value.guestApprovalGranted)
        assertEquals(TransferReceiverPhase.READY_TO_FETCH, h.controller.state.value.phase)
        assertEquals(
            TransferApprovalOutcome.Rejected(TransferFailureCode.GUEST_APPROVAL_MISMATCH),
            h.controller.approveGuest(guest.receipt.transferId, TransferApprovalSource.PHYSICAL_REMOTE, T0),
        )

        h.serve(bytes)
        val fetched = h.controller.fetchPending(T0)
        assertTrue(fetched is TransferFetchOutcome.Displaying)
        assertEquals(1, h.transport.requests.size)
    }

    @Test
    fun guestRejectionCleansWithoutFetchAndBlocksLaterFetch() {
        val h = Harness()
        val guest = testIncoming(
            receipt = testReceipt(bytes = pngBytes(10, 10)),
            role = TransferRequesterRole.GUEST_SHARE,
        )
        h.controller.offer(guest, T0)
        assertFalse(h.controller.rejectGuest("wrong_transfer_id"))
        assertTrue(h.controller.rejectGuest(guest.receipt.transferId))
        val stopped = h.controller.state.value
        assertEquals(TransferReceiverPhase.STOPPED, stopped.phase)
        assertEquals(TransferStopReason.GUEST_REJECTED, stopped.stopReason)
        assertEquals(
            TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY),
            h.controller.fetchPending(T0),
        )
        assertTrue(h.transport.requests.isEmpty())
    }

    @Test
    fun offerRejectsIdentityRoomTargetExpiryAndBusyWithoutSideEffects() {
        val h = Harness()
        val bytes = pngBytes(20, 20)
        val receipt = testReceipt(bytes = bytes)
        assertEquals(
            TransferOfferOutcome.Rejected(TransferFailureCode.ROOM_MISMATCH),
            h.controller.offer(testIncoming(receipt, roomId = "room_other_0001"), T0),
        )
        assertEquals(
            TransferOfferOutcome.Rejected(TransferFailureCode.TARGET_DEVICE_MISMATCH),
            h.controller.offer(
                testIncoming(receipt.copy(targetDeviceId = "dev_other_tv_0001")),
                T0,
            ),
        )
        val expired = testReceipt(
            bytes = bytes,
            readyAt = T0.minusSeconds(1_000),
            expiresAt = T0.minusSeconds(100),
        )
        assertEquals(
            TransferOfferOutcome.Rejected(TransferFailureCode.TRANSFER_EXPIRED),
            h.controller.offer(testIncoming(expired), T0),
        )
        assertEquals(TransferReceiverPhase.IDLE, h.controller.state.value.phase)

        val expiredBinding = Harness(
            binding = testBinding(
                notBefore = T0.minusSeconds(3_600),
                notAfter = T0,
            )
        )
        assertEquals(
            TransferOfferOutcome.Rejected(TransferFailureCode.IDENTITY_CERTIFICATE_INVALID),
            expiredBinding.offerOwner(bytes),
        )

        assertTrue(h.offerOwner(bytes) is TransferOfferOutcome.ReadyToFetch)
        assertEquals(
            TransferOfferOutcome.Rejected(TransferFailureCode.BUSY),
            h.offerOwner(bytes),
        )
        assertTrue(h.transport.requests.isEmpty())
    }

    @Test
    fun redirectsAndNon200ResponsesFailClosedWithoutRetry() {
        val cases = listOf(
            302 to TransferFailureCode.REDIRECT_FORBIDDEN,
            307 to TransferFailureCode.REDIRECT_FORBIDDEN,
            401 to TransferFailureCode.UNAUTHORIZED,
            403 to TransferFailureCode.FORBIDDEN,
            404 to TransferFailureCode.NOT_FOUND,
            409 to TransferFailureCode.CONFLICT,
            500 to TransferFailureCode.HTTP_ERROR,
        )
        for ((status, expected) in cases) {
            val h = Harness()
            val bytes = pngBytes(100, 100)
            h.offerOwner(bytes)
            var response: FakeResponse? = null
            h.transport.handler = {
                FakeResponse(
                    statusCode = status,
                    body = bytes,
                    contentLength = bytes.size.toLong(),
                    location = if (status in 300..399) "https://other.example.test/evil" else null,
                ).also { response = it }.let { TransferContentOpenResult.Opened(it) }
            }
            assertFetchFailed(h.controller.fetchPending(T0), expected)
            assertEquals("status=$status", 1, h.transport.requests.size)
            assertTrue(response!!.closed)
            assertEquals(TransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertEquals(expected, h.controller.state.value.failure)
            assertNull(h.controller.state.value.image)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertTrue(h.decoder.calls.isEmpty())
        }

        // A 200 with Location is also rejected as forbidden redirect metadata.
        val h = Harness()
        val bytes = pngBytes(100, 100)
        h.offerOwner(bytes)
        h.transport.handler = {
            TransferContentOpenResult.Opened(
                FakeResponse(
                    statusCode = 200,
                    body = bytes,
                    contentLength = bytes.size.toLong(),
                    location = "https://other.example.test/evil",
                )
            )
        }
        assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.REDIRECT_FORBIDDEN)

        // Non-octet-stream content type and content encoding fail closed.
        val wrongType = Harness()
        wrongType.offerOwner(bytes)
        wrongType.transport.handler = {
            TransferContentOpenResult.Opened(
                FakeResponse(contentType = "image/jpeg", body = bytes)
            )
        }
        assertFetchFailed(wrongType.controller.fetchPending(T0), TransferFailureCode.UNSUPPORTED_RESPONSE)

        val wrongEncoding = Harness()
        wrongEncoding.offerOwner(bytes)
        wrongEncoding.transport.handler = {
            TransferContentOpenResult.Opened(
                FakeResponse(contentEncoding = "gzip", body = bytes)
            )
        }
        assertFetchFailed(
            wrongEncoding.controller.fetchPending(T0),
            TransferFailureCode.UNSUPPORTED_CONTENT_ENCODING,
        )
    }

    @Test
    fun boundedStreamRejectsOversizeUndersizeDigestAndLengthMismatch() {
        val bytes = pngBytes(320, 240)

        run {
            val h = Harness()
            h.offerOwner(bytes)
            val oversize = bytes + byteArrayOf(0x42)
            h.transport.handler = {
                TransferContentOpenResult.Opened(
                    FakeResponse(body = oversize, contentLength = bytes.size.toLong())
                )
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.SIZE_MISMATCH)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertTrue(h.decoder.calls.isEmpty())
        }

        run {
            val h = Harness()
            h.offerOwner(bytes)
            h.transport.handler = {
                TransferContentOpenResult.Opened(
                    FakeResponse(
                        body = bytes.copyOf(bytes.size - 1),
                        contentLength = bytes.size.toLong(),
                    )
                )
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.SIZE_MISMATCH)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertTrue(h.decoder.calls.isEmpty())
        }

        run {
            val h = Harness()
            h.offerOwner(bytes)
            val tampered = bytes.copyOf()
            tampered[tampered.size - 1] = (tampered[tampered.size - 1].toInt() xor 0x55).toByte()
            h.transport.handler = {
                TransferContentOpenResult.Opened(FakeResponse(body = tampered))
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.DIGEST_MISMATCH)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertTrue(h.decoder.calls.isEmpty())
        }

        run {
            val h = Harness()
            h.offerOwner(bytes)
            h.transport.handler = {
                TransferContentOpenResult.Opened(
                    FakeResponse(body = bytes, contentLength = bytes.size.toLong() + 1)
                )
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.SIZE_MISMATCH)
            assertTrue(h.decoder.calls.isEmpty())
            assertTrue(h.tempStore.remainingFiles().isEmpty())
        }

        run {
            val h = Harness()
            h.offerOwner(bytes)
            val throwingStream = object : InputStream() {
                override fun read(): Int = throw IOException("synthetic_read_failure")
                override fun read(b: ByteArray, off: Int, len: Int): Int =
                    throw IOException("synthetic_read_failure")
            }
            h.transport.handler = {
                TransferContentOpenResult.Opened(
                    FakeResponse(
                        body = ByteArray(0),
                        contentLength = bytes.size.toLong(),
                        providedStream = throwingStream,
                    )
                )
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.TRANSPORT_FAILURE)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertTrue(h.decoder.calls.isEmpty())
        }
    }

    @Test
    fun mimeMagicAndDimensionGuardsRejectBeforeDecode() {
        val png = pngBytes(100, 100)
        run {
            val h = Harness()
            h.offerOwner(png, mediaType = TransferMediaType.JPEG)
            h.serve(png)
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.MIME_MAGIC_MISMATCH)
            assertTrue(h.decoder.calls.isEmpty())
            assertTrue(h.tempStore.remainingFiles().isEmpty())
        }
        run {
            val h = Harness()
            val html = "<html><body>fake image</body></html>".toByteArray()
            h.offerOwner(html, mediaType = TransferMediaType.PNG)
            h.serve(html)
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.MIME_MAGIC_MISMATCH)
            assertTrue(h.decoder.calls.isEmpty())
        }
        run {
            val h = Harness()
            val tooManyPixels = pngBytes(10_000, 5_001)
            h.offerOwner(tooManyPixels)
            h.serve(tooManyPixels)
            assertFetchFailed(
                h.controller.fetchPending(T0),
                TransferFailureCode.INVALID_DIMENSIONS,
            )
            assertTrue(h.decoder.calls.isEmpty())
            assertTrue(h.tempStore.remainingFiles().isEmpty())
        }
        run {
            val h = Harness()
            val tooWide = pngBytes(40_000, 1)
            h.offerOwner(tooWide)
            h.serve(tooWide)
            assertFetchFailed(
                h.controller.fetchPending(T0),
                TransferFailureCode.INVALID_DIMENSIONS,
            )
            assertTrue(h.decoder.calls.isEmpty())
        }
    }

    @Test
    fun rotatedJpegPassesOrientationAndRejectsWrongDecodedDimensions() {
        val bytes = jpegBytes(400, 200, orientation = 6)
        val h = Harness()
        val receipt = testReceipt(bytes = bytes, mediaType = TransferMediaType.JPEG)
        h.offerOwner(bytes, TransferMediaType.JPEG, receipt)
        h.serve(bytes)
        val outcome = h.controller.fetchPending(T0)
        assertTrue(outcome is TransferFetchOutcome.Displaying)
        val display = outcome as TransferFetchOutcome.Displaying
        assertEquals(200, display.width)
        assertEquals(400, display.height)
        assertEquals(JpegOrientation.ROTATE_90, h.decoder.calls.single().orientation)
        assertEquals(400, h.decoder.calls.single().width)
        assertEquals(200, h.decoder.calls.single().height)

        val mismatch = Harness()
        mismatch.offerOwner(bytes, TransferMediaType.JPEG, receipt)
        mismatch.decoder.handler = { FakeImage(400, 200) }
        mismatch.serve(bytes)
        assertFetchFailed(mismatch.controller.fetchPending(T0), TransferFailureCode.DECODE_FAILED)
        assertTrue(mismatch.tempStore.remainingFiles().isEmpty())
        assertTrue(mismatch.tempStore.created.single().exists().not())

        val decoderFailure = Harness()
        decoderFailure.offerOwner(bytes, TransferMediaType.JPEG, receipt)
        decoderFailure.decoder.handler = { throw IllegalStateException("synthetic_decode_failure") }
        decoderFailure.serve(bytes)
        assertFetchFailed(decoderFailure.controller.fetchPending(T0), TransferFailureCode.DECODE_FAILED)
        assertTrue(decoderFailure.tempStore.remainingFiles().isEmpty())
    }

    @Test
    fun cleanupFailureStorageFailureAndStaleDecodeFailClosed() {
        val bytes = pngBytes(120, 90)

        run {
            val h = Harness()
            h.offerOwner(bytes)
            h.serve(bytes)
            h.tempStore.failDelete = true
            var image: FakeImage? = null
            h.decoder.handler = { call ->
                FakeImage(call.width, call.height).also { image = it }
            }
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.CLEANUP_FAILED)
            assertEquals(1, image!!.closedCount)
            assertEquals(TransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertNull(h.controller.state.value.image)
            h.tempStore.failDelete = false
            assertTrue(h.tempStore.delete(h.tempStore.created.single()))
        }

        run {
            val h = Harness()
            h.tempStore.failCreate = true
            h.offerOwner(bytes)
            assertFetchFailed(h.controller.fetchPending(T0), TransferFailureCode.STORAGE_ERROR)
            assertEquals(TransferReceiverPhase.FAILED, h.controller.state.value.phase)
            assertTrue(h.transport.requests.isEmpty())
        }

        run {
            val h = Harness()
            h.offerOwner(bytes)
            h.serve(bytes)
            var staleImage: FakeImage? = null
            h.decoder.handler = { call ->
                h.controller.stopPhysical()
                FakeImage(call.width, call.height).also { staleImage = it }
            }
            val outcome = h.controller.fetchPending(T0)
            assertEquals(TransferFetchOutcome.Cancelled, outcome)
            assertEquals(TransferReceiverPhase.STOPPED, h.controller.state.value.phase)
            assertEquals(TransferStopReason.PHYSICAL_STOP, h.controller.state.value.stopReason)
            assertNull(h.controller.state.value.image)
            assertNotNull(staleImage)
            assertEquals(1, staleImage!!.closedCount)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
        }
    }

    @Test
    fun stopDuringFetchCancelsSignalClosesStreamDeletesTempAndNeverDisplays() {
        val h = Harness()
        val bytes = pngBytes(500, 300)
        h.offerOwner(bytes)
        val firstByte = bytes[0]
        var cancelledDuringRead = false
        lateinit var response: FakeResponse
        val blockingStream = object : InputStream() {
            private var served = false

            override fun read(): Int = throw IOException("unused")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!served) {
                    served = true
                    cancelledDuringRead = h.controller.stopPhysical()
                    assertEquals(true, cancelledDuringRead)
                    b[off] = firstByte
                    return 1
                }
                return -1
            }
        }
        h.transport.handler = { request ->
            request.cancelSignal.register { /* transport call cancellation hook */ }
            response = FakeResponse(
                body = ByteArray(0),
                contentLength = bytes.size.toLong(),
                providedStream = blockingStream,
            )
            TransferContentOpenResult.Opened(response)
        }
        val outcome = h.controller.fetchPending(T0)
        assertEquals(TransferFetchOutcome.Cancelled, outcome)
        val state = h.controller.state.value
        assertEquals(TransferReceiverPhase.STOPPED, state.phase)
        assertEquals(TransferStopReason.PHYSICAL_STOP, state.stopReason)
        assertNull(state.image)
        assertTrue(response.closed)
        assertTrue(h.transport.requests.single().cancelSignal.isCancelled)
        assertTrue(h.decoder.calls.isEmpty())
        assertTrue(h.tempStore.remainingFiles().isEmpty())
        assertTrue(h.tempStore.created.single().exists().not())
    }

    @Test
    fun cleanupHooksStopDisplayingAndPendingMediaSynchronously() {
        val actions: List<Pair<TransferStopReason, (TransferReceiverController) -> Boolean>> = listOf(
            TransferStopReason.PHYSICAL_STOP to { c -> c.stopPhysical() },
            TransferStopReason.CONNECTION_LOST to { c -> c.onConnectionLost() },
            TransferStopReason.PAIRING_REVOKED to { c -> c.onPairingRevoked() },
            TransferStopReason.AUTHORIZATION_REVOKED to { c -> c.onAuthorizationRevoked() },
            TransferStopReason.LIFECYCLE_STOP to { c -> c.onLifecycleStop() },
        )
        for ((reason, action) in actions) {
            val h = Harness()
            val bytes = pngBytes(50, 50)
            h.offerOwner(bytes)
            h.serve(bytes)
            assertTrue(h.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
            val image = h.controller.state.value.image as FakeImage
            assertTrue(action(h.controller))
            val state = h.controller.state.value
            assertEquals(TransferReceiverPhase.STOPPED, state.phase)
            assertEquals(reason, state.stopReason)
            assertNull(state.image)
            assertEquals(1, image.closedCount)
            assertTrue(h.tempStore.remainingFiles().isEmpty())
            assertFalse(action(h.controller))
            assertEquals(1, image.closedCount)
        }

        val pending = Harness()
        pending.controller.offer(
            testIncoming(
                receipt = testReceipt(bytes = pngBytes(10, 10)),
                role = TransferRequesterRole.GUEST_SHARE,
            ),
            T0,
        )
        assertTrue(pending.controller.onConnectionLost())
        assertEquals(TransferReceiverPhase.STOPPED, pending.controller.state.value.phase)
        assertEquals(TransferStopReason.CONNECTION_LOST, pending.controller.state.value.stopReason)
        assertTrue(pending.transport.requests.isEmpty())
        assertTrue(pending.tempStore.created.isEmpty())
    }

    @Test
    fun expiryTickCleansDisplayingPendingAndCertificateExpiry() {
        val h = Harness()
        val bytes = pngBytes(100, 100)
        h.offerOwner(bytes)
        h.serve(bytes)
        assertTrue(h.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
        val image = h.controller.state.value.image as FakeImage
        assertEquals(T0.plusSeconds(900), h.controller.nextExpiryAt)
        h.clock.now = T0.plusSeconds(899)
        assertFalse(h.controller.tick())
        assertTrue(h.controller.state.value.displaying)
        h.clock.now = T0.plusSeconds(900)
        assertTrue(h.controller.tick())
        val stopped = h.controller.state.value
        assertEquals(TransferReceiverPhase.STOPPED, stopped.phase)
        assertEquals(TransferStopReason.EXPIRED, stopped.stopReason)
        assertNull(stopped.image)
        assertEquals(1, image.closedCount)
        assertTrue(h.tempStore.remainingFiles().isEmpty())

        val guest = Harness()
        val guestItem = testIncoming(
            receipt = testReceipt(bytes = bytes),
            role = TransferRequesterRole.GUEST_SHARE,
        )
        guest.controller.offer(guestItem, T0)
        guest.clock.now = T0.plusSeconds(900)
        assertTrue(guest.controller.tick())
        assertEquals(TransferStopReason.EXPIRED, guest.controller.state.value.stopReason)
        assertEquals(
            TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY),
            guest.controller.fetchPending(guest.clock.now),
        )

        val cert = Harness(
            binding = testBinding(
                notBefore = T0.minusSeconds(3_600),
                notAfter = T0.plusSeconds(100),
            )
        )
        cert.offerOwner(bytes)
        cert.serve(bytes)
        assertTrue(cert.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
        cert.clock.now = T0.plusSeconds(100)
        assertTrue(cert.controller.tick())
        assertEquals(TransferStopReason.IDENTITY_EXPIRED, cert.controller.state.value.stopReason)
        assertNull(cert.controller.state.value.image)
    }

    @Test
    fun noAutomaticRestartAndExplicitNewOfferWorksAfterStop() {
        val h = Harness()
        val bytes = pngBytes(60, 60)
        h.offerOwner(bytes)
        h.serve(bytes)
        assertTrue(h.controller.fetchPending(T0) is TransferFetchOutcome.Displaying)
        assertEquals(1, h.transport.requests.size)
        assertTrue(h.controller.stopPhysical())
        h.clock.now = T0.plusSeconds(5)
        assertFalse(h.controller.tick())
        assertEquals(1, h.transport.requests.size)
        assertEquals(TransferReceiverPhase.STOPPED, h.controller.state.value.phase)

        assertTrue(h.controller.resetTerminal())
        assertEquals(TransferReceiverPhase.IDLE, h.controller.state.value.phase)
        val secondBytes = pngBytes(70, 70)
        val second = h.offerOwner(secondBytes, receipt = testReceipt(
            transferId = "transfer_synthetic_0002",
            receiptId = "receipt_synthetic_0002",
            bytes = secondBytes,
        ))
        assertTrue(second is TransferOfferOutcome.ReadyToFetch)
        assertEquals(TransferReceiverPhase.READY_TO_FETCH, h.controller.state.value.phase)
        assertEquals(1, h.transport.requests.size)
        h.serve(secondBytes)
        assertTrue(h.controller.fetchPending(h.clock.now) is TransferFetchOutcome.Displaying)
        assertEquals(2, h.transport.requests.size)
    }
    @Test
    fun blockingResponseCloseNeverHoldsControllerLockOrStopsOtherStateReads() {
        val h = Harness()
        val bytes = pngBytes(100, 100)
        h.offerOwner(bytes)
        val closeStarted = CountDownLatch(1)
        val releaseClose = CountDownLatch(1)
        val failingStream = object : InputStream() {
            override fun read(): Int = throw IOException("synthetic_read_failure")
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                throw IOException("synthetic_read_failure")
        }
        val blockingResponse = object : TransferContentResponse {
            override val statusCode: Int = 200
            override val contentType: String? = "application/octet-stream"
            override val contentLength: Long = bytes.size.toLong()
            override val contentEncoding: String? = null
            override val location: String? = null
            override val bodyStream: InputStream = failingStream
            @Volatile var closed = false
            override fun close() {
                if (closed) return
                closed = true
                closeStarted.countDown()
                releaseClose.await(5, TimeUnit.SECONDS)
            }
        }
        h.transport.handler = { TransferContentOpenResult.Opened(blockingResponse) }
        val outcomeRef = AtomicReference<TransferFetchOutcome>()
        val worker = Thread { outcomeRef.set(h.controller.fetchPending(T0)) }
        worker.start()
        assertTrue(closeStarted.await(2, TimeUnit.SECONDS))
        val reader = Executors.newSingleThreadExecutor()
        try {
            val stateFuture = reader.submit<TransferReceiverState> { h.controller.currentState }
            val readable = stateFuture.get(1, TimeUnit.SECONDS)
            // The worker is blocked closing the network response outside the
            // lock; state reads remain responsive and never expose an image.
            assertTrue(
                readable.phase == TransferReceiverPhase.FETCHING ||
                    readable.phase == TransferReceiverPhase.FAILED,
            )
            assertNull(readable.image)
            assertFalse(readable.displaying)
        } finally {
            releaseClose.countDown()
            worker.join(3_000)
            reader.shutdownNow()
        }
        assertFalse(worker.isAlive)
        assertFetchFailed(outcomeRef.get(), TransferFailureCode.TRANSPORT_FAILURE)
        assertTrue(blockingResponse.closed)
        assertTrue(h.tempStore.remainingFiles().isEmpty())
        assertTrue(h.decoder.calls.isEmpty())
    }

    @Test
    fun stopReturnsPromptlyWhileTransportCallIsBlockedAndCancelsIt() {
        val h = Harness()
        val bytes = pngBytes(64, 64)
        h.offerOwner(bytes)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        h.transport.handler = { request ->
            request.cancelSignal.register { release.countDown() }
            entered.countDown()
            release.await(3, TimeUnit.SECONDS)
            TransferContentOpenResult.Failed(TransferTransportFailure.CANCELLED)
        }
        val outcomeRef = AtomicReference<TransferFetchOutcome>()
        val worker = Thread { outcomeRef.set(h.controller.fetchPending(T0)) }
        worker.start()
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val started = System.nanoTime()
            assertTrue(h.controller.stopPhysical())
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("stop blocked for ${elapsedMs}ms", elapsedMs < 1_000)
            val state = h.controller.currentState
            assertEquals(TransferReceiverPhase.STOPPED, state.phase)
            assertEquals(TransferStopReason.PHYSICAL_STOP, state.stopReason)
            assertNull(state.image)
            worker.join(3_000)
        } finally {
            release.countDown()
            worker.join(3_000)
        }
        assertFalse(worker.isAlive)
        assertEquals(TransferFetchOutcome.Cancelled, outcomeRef.get())
        assertTrue(h.controller.state.value.stopReason == TransferStopReason.PHYSICAL_STOP)
        assertTrue(h.tempStore.remainingFiles().isEmpty())
        assertTrue(h.decoder.calls.isEmpty())
    }
}
