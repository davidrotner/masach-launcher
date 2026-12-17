package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Proxy
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import okhttp3.CookieJar
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class VideoTransferWireAndRangeTest {
    private val binding = videoBinding()
    private val identity = videoIdentity()

    private fun endpoint(transferId: String = "transfer_video_00000001") =
        VideoTransferContentEndpoint.fromBinding(binding, transferId)

    private fun request(
        start: Long,
        end: Long,
        total: Long = 2_048,
        transferId: String = "transfer_video_00000001",
    ) = VideoRangeRequest(
        transferId = transferId,
        endpoint = endpoint(transferId),
        totalBytes = total,
        start = start,
        endInclusive = end,
    )

    private fun assertValidation(
        response: VideoRangeResponse,
        expected: VideoTransferFailureCode,
        req: VideoRangeRequest = request(100, 299),
    ) {
        val result = VideoRangeResponseValidator.validate(req, response)
        assertTrue("expected Invalid($expected), got $result", result is VideoRangeValidation.Invalid)
        assertEquals(expected, (result as VideoRangeValidation.Invalid).failure)
    }

    @Test
    fun parsesStrictVideoReadyAndApprovalFramesAndRoutesImageFramesAway() {
        val receipt = videoReceipt()
        val ready = VideoTransferWire.parseServerEvent(videoReadyFrame(receipt))
        assertTrue(ready is VideoTransferServerEvent.Ready)
        ready as VideoTransferServerEvent.Ready
        assertEquals(V_CONNECTION, ready.connectionId)
        assertEquals(V_INSTANCE, ready.targetInstanceId)
        assertEquals(V_DEVICE, ready.deviceId)
        assertEquals(V_ROOM, ready.roomId)
        assertEquals(TransferRequesterRole.ROOM_OWNER, ready.requesterRole)
        assertEquals(receipt, ready.receipt)
        assertFalse(ready.toString().contains(receipt.sha256))
        assertFalse(ready.receipt.toString().contains(receipt.sha256))

        val approval = VideoTransferWire.parseServerEvent(videoApprovalFrame())
        assertTrue(approval is VideoTransferServerEvent.ApprovalRequired)
        approval as VideoTransferServerEvent.ApprovalRequired
        assertEquals(V_APPROVAL, approval.requestId)
        assertEquals(V_GRANT, approval.grantId)
        assertEquals(VideoTransferMediaType.MP4, approval.mediaType)
        assertEquals(2_048L, approval.sizeBytes)
        assertFalse(approval.toString().contains(videoSha256Hex(syntheticVideoBytes())))

        assertNull(VideoTransferWire.parseServerEventIfVideo(videoReadyFrame(mediaType = "image/png")))
        assertNull(
            VideoTransferWire.parseServerEventIfVideo(
                videoApprovalFrame(mediaType = "image/jpeg")
            )
        )
        assertNotNull(VideoTransferWire.parseServerEventIfVideo(videoReadyFrame(receipt)))
        assertNotNull(VideoTransferWire.parseServerEventIfVideo(videoApprovalFrame()))
    }

    @Test
    fun rejectsNonVideoMalformedWrongBoundaryAndWrongSizesInWire() {
        val bytes = syntheticVideoBytes()
        val receipt = videoReceipt(bytes)
        val sha = videoSha256Hex(bytes)
        fun rejects(text: String, reason: String? = null) {
            try {
                VideoTransferWire.parseServerEvent(text)
                fail("expected rejection for $text")
            } catch (failure: VideoTransferFormatException) {
                if (reason != null) assertEquals(reason, failure.reason)
            }
        }
        rejects(videoReadyFrame(receipt, mediaType = "image/png"), "unsupported_media_type")
        rejects(videoApprovalFrame(bytes = bytes, mediaType = "image/png"), "unsupported_media_type")
        rejects(videoReadyFrame(receipt).replace("\"protocolVersion\":\"1.0\"", "\"protocolVersion\":\"2.0\""), "protocol_version_mismatch")
        rejects(videoReadyFrame(receipt).replace("\"sha256\":\"$sha\"", "\"sha256\":\"${sha.uppercase()}\""), "invalid_sha256")
        rejects(
            videoReadyFrame(receipt).replace("\"sizeBytes\":${bytes.size}", "\"sizeBytes\":0"),
            "invalid_size",
        )
        rejects(
            videoReadyFrame(receipt).replace(
                "\"sizeBytes\":${bytes.size}",
                "\"sizeBytes\":${VideoTransferContract.VIDEO_MAX_BYTES + 1}",
            ),
            "invalid_size",
        )
        rejects(
            videoReadyFrame(receipt).replace(
                "\"expiresAt\":\"${receipt.expiresAt}\"",
                "\"expiresAt\":\"${receipt.readyAt}\"",
            ),
            "invalid_receipt_expiry",
        )
        rejects(
            videoReadyFrame(receipt).replace(
                "\"targetDeviceId\":\"${V_DEVICE}\"",
                "\"targetDeviceId\":\"${V_DEVICE}\",\"extra\":true",
            ),
            "invalid_receipt_fields",
        )
        rejects(
            videoReadyFrame(receipt).replace(
                "\"requesterRole\":\"room_owner\",",
                "\"requesterRole\":\"room_owner\",\"extra\":1,",
            ),
            "invalid_ready_fields",
        )
        rejects(videoApprovalFrame().replace("\"approvalMode\":\"tv_physical_per_item\"", "\"approvalMode\":\"network\""), "invalid_approval_mode")
        rejects("{", "malformed_json")
        rejects("{\"type\":\"other\"}", "unsupported_transfer_event")
        // Duplicate keys are rejected by the strict JSON parser.
        rejects(
            videoApprovalFrame().replace(
                "\"decision\":\"approve\"",
                "\"decision\":\"approve\"",
            ).replace(
                "{\"type\":\"transfer.approval_required\"",
                "{\"type\":\"transfer.approval_required\",\"type\":\"transfer.approval_required\"",
            ),
            "malformed_json",
        )
    }

    @Test
    fun endpointAndRangeRequestAreExactPairedHubOnlyAndNoPublicUrlPolicy() {
        val standard = VideoTransferContentEndpoint.fromIdentity(identity, "transfer_video_00000001")
        assertEquals(
            "https://hub.example.test/v1/transfers/transfer_video_00000001/content",
            standard.url,
        )
        assertEquals(443, standard.port)
        assertFalse(standard.toString().contains("hub.example.test"))
        val nonDefault = VideoTransferContentEndpoint.fromIdentity(
            videoIdentity(origin = "https://hub.example.test:8443"),
            "transfer_video_00000001",
        )
        assertEquals(
            "https://hub.example.test:8443/v1/transfers/transfer_video_00000001/content",
            nonDefault.url,
        )
        assertEquals(8443, nonDefault.port)
        try {
            VideoTransferContentEndpoint.fromBinding(binding, "bad/id/../other")
            fail("expected invalid transfer id")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        val req = request(100, 299)
        val http = buildVideoRangeRequest(standard, req)
        assertEquals("GET", http.method)
        assertEquals(
            "https://hub.example.test/v1/transfers/transfer_video_00000001/content",
            http.url.toString(),
        )
        assertEquals("bytes=100-299", http.header("Range"))
        assertEquals("application/octet-stream", http.header("Accept"))
        assertEquals("identity", http.header("Accept-Encoding"))
        assertEquals("no-store", http.header("Cache-Control"))
        assertNull(http.header("Authorization"))
        assertNull(http.header("Cookie"))
        assertEquals("bytes=100-299", req.rangeHeader())
    }

    @Test
    fun mtlsClientPolicyDisablesFallbackAndTransportRejectsBeforeNetwork() {
        val transport = OkHttpVideoRangeTransport(identity, VideoTestClock(V_T0))
        val client = transport.httpClientForTest()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertNull(client.cache)
        assertEquals(CookieJar.NO_COOKIES, client.cookieJar)
        assertTrue(client.connectTimeoutMillis > 0)
        assertTrue(client.readTimeoutMillis > 0)
        assertEquals(0, client.callTimeoutMillis)

        var networkCalled = false
        val noNetwork = OkHttpVideoRangeTransport(identity, VideoTestClock(V_T0)) {
            networkCalled = true
            error("network must not be created")
        }
        val foreignEndpoint = VideoTransferContentEndpoint.fromBinding(
            videoBinding(origin = "https://other.example.test"),
            "transfer_video_00000001",
        )
        val foreign = noNetwork.openRange(
            VideoRangeRequest(
                transferId = "transfer_video_00000001",
                endpoint = foreignEndpoint,
                totalBytes = 2_048,
                start = 0,
                endInclusive = 99,
            )
        )
        assertEquals(
            VideoRangeOpenResult.Failed(VideoRangeTransportFailure.ENDPOINT_REJECTED),
            foreign,
        )
        val expiredIdentity = videoIdentity(
            notBefore = V_T0.minusSeconds(7_200),
            notAfter = V_T0.minusSeconds(1),
        )
        val expiredTransport = OkHttpVideoRangeTransport(expiredIdentity, VideoTestClock(V_T0)) {
            networkCalled = true
            error("network must not be created")
        }
        val expiredEndpoint = VideoTransferContentEndpoint.fromIdentity(
            expiredIdentity,
            "transfer_video_00000001",
        )
        assertEquals(
            VideoRangeOpenResult.Failed(VideoRangeTransportFailure.IDENTITY_INVALID),
            expiredTransport.openRange(
                VideoRangeRequest(
                    transferId = "transfer_video_00000001",
                    endpoint = expiredEndpoint,
                    totalBytes = 2_048,
                    start = 0,
                    endInclusive = 99,
                )
            ),
        )
        val cancelled = request(0, 99).copy()
        cancelled.cancelSignal.cancel()
        assertEquals(
            VideoRangeOpenResult.Failed(VideoRangeTransportFailure.CANCELLED),
            OkHttpVideoRangeTransport(identity, VideoTestClock(V_T0)) {
                networkCalled = true
                error("network must not be created")
            }.openRange(cancelled),
        )
        assertFalse(networkCalled)
    }

    @Test
    fun rangeCalculatorHandlesClosedOpenEndedClampedAndInvalidRanges() {
        assertEquals(
            VideoRangeCalculation.Valid(0, 99),
            VideoRangeCalculator.calculate(2_048, 0, 100),
        )
        assertEquals(
            VideoRangeCalculation.Valid(100, 2_047),
            VideoRangeCalculator.calculate(2_048, 100, -1),
        )
        assertEquals(
            VideoRangeCalculation.Valid(2_000, 2_047),
            VideoRangeCalculator.calculate(2_048, 2_000, 999),
        )
        assertEquals(
            VideoRangeCalculation.Invalid(VideoTransferFailureCode.RANGE_NOT_SATISFIABLE),
            VideoRangeCalculator.calculate(2_048, 2_048, -1),
        )
        assertEquals(
            VideoRangeCalculation.Invalid(VideoTransferFailureCode.INVALID_RANGE),
            VideoRangeCalculator.calculate(2_048, 0, 0),
        )
        assertEquals(
            VideoRangeCalculation.Invalid(VideoTransferFailureCode.INVALID_RANGE),
            VideoRangeCalculator.calculate(2_048, -1, 10),
        )
        assertEquals(
            VideoRangeCalculation.Invalid(VideoTransferFailureCode.LIMIT_EXCEEDED),
            VideoRangeCalculator.calculate(VideoTransferContract.VIDEO_MAX_BYTES + 1, 0, 1),
        )
    }

    @Test
    fun strictRangeResponseValidationRejectsStatusHeadersEncodingAndLimits() {
        val req = request(100, 299)
        val good = FakeVideoRangeResponse(
            statusCode = 206,
            headers = validRangeHeaders(100, 299, 2_048),
            body = ByteArray(200),
        )
        val valid = VideoRangeResponseValidator.validate(req, good)
        assertTrue(valid is VideoRangeValidation.Valid)
        assertEquals(100L, (valid as VideoRangeValidation.Valid).contentRange.start)
        assertEquals(299L, valid.contentRange.endInclusive)
        assertEquals(2_048L, valid.contentRange.total)
        assertEquals(200L, valid.contentLength)

        assertValidation(
            FakeVideoRangeResponse(200, validRangeHeaders(100, 299, 2_048)),
            VideoTransferFailureCode.RANGE_UNSUPPORTED,
        )
        assertValidation(
            FakeVideoRangeResponse(302, validRangeHeaders(100, 299, 2_048)),
            VideoTransferFailureCode.REDIRECT_FORBIDDEN,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048, mapOf("Location" to listOf("https://other/x"))),
            ),
            VideoTransferFailureCode.REDIRECT_FORBIDDEN,
        )
        for ((status, code) in listOf(
            401 to VideoTransferFailureCode.UNAUTHORIZED,
            403 to VideoTransferFailureCode.FORBIDDEN,
            404 to VideoTransferFailureCode.NOT_FOUND,
            409 to VideoTransferFailureCode.CONFLICT,
            416 to VideoTransferFailureCode.RANGE_NOT_SATISFIABLE,
            500 to VideoTransferFailureCode.HTTP_ERROR,
        )) {
            assertValidation(FakeVideoRangeResponse(status), code)
        }
        assertValidation(
            FakeVideoRangeResponse(206, validRangeHeaders(100, 299, 2_048) - "Content-Range"),
            VideoTransferFailureCode.CONTENT_RANGE_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Range" to listOf("bytes 101-299/2048")),
            ),
            VideoTransferFailureCode.CONTENT_RANGE_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Range" to listOf("bytes 100-299/2049")),
            ),
            VideoTransferFailureCode.CONTENT_RANGE_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Range" to listOf("bytes 100-299/999999999")),
            ),
            VideoTransferFailureCode.LIMIT_EXCEEDED,
        )
        val tooLargeTotal = request(0, 99, total = 524_288_000)
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(0, 99, 524_288_000) + ("Content-Range" to listOf("bytes 0-99/524288001")),
            ),
            VideoTransferFailureCode.LIMIT_EXCEEDED,
            tooLargeTotal,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Length" to listOf("201")),
            ),
            VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Length" to listOf("-200")),
            ),
            VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Length" to listOf("200", "200")),
            ),
            VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Type" to listOf("video/mp4")),
            ),
            VideoTransferFailureCode.UNSUPPORTED_RESPONSE,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Content-Encoding" to listOf("gzip")),
            ),
            VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Transfer-Encoding" to listOf("chunked")),
            ),
            VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING,
        )
        assertValidation(
            FakeVideoRangeResponse(
                206,
                validRangeHeaders(100, 299, 2_048) + ("Accept-Ranges" to listOf("none")),
            ),
            VideoTransferFailureCode.UNSUPPORTED_RESPONSE,
        )
    }

    @Test
    fun openerStreamsExactRangeWithoutFullBufferingAndFailsOnShortBody() {
        val payload = syntheticVideoBytes()
        val transport = RecordingVideoRangeTransport { req ->
            val slice = payload.copyOfRange(req.start.toInt(), req.endInclusive.toInt() + 1)
            VideoRangeOpenResult.Opened(
                FakeVideoRangeResponse(
                    statusCode = 206,
                    headers = validRangeHeaders(req.start, req.endInclusive, req.totalBytes),
                    body = slice,
                )
            )
        }
        val range = request(100, 299)
        val opened = VideoRangeStreamOpener(transport).open(range)
        assertEquals(200L, opened.contentLength)
        assertEquals(100L, opened.contentRange.start)
        assertEquals(299L, opened.contentRange.endInclusive)
        assertEquals("bytes 100-299/2048", opened.headers.getValue("Content-Range").single())
        val out = ArrayList<Byte>()
        val buffer = ByteArray(17)
        while (true) {
            val count = opened.read(buffer, 0, buffer.size)
            if (count < 0) break
            assertEquals(true, count <= 17)
            for (i in 0 until count) out += buffer[i]
        }
        assertArrayEquals(payload.copyOfRange(100, 300), out.toByteArray())
        opened.close()
        assertEquals("bytes=100-299", transport.requests.single().rangeHeader())
        assertEquals(1, transport.requests.size)

        // Repeated ranges for seeking are independent and never mutate the receipt.
        val second = VideoRangeStreamOpener(transport).open(request(1_000, 1_099))
        val firstChunk = ByteArray(100)
        var read = 0
        while (read < firstChunk.size) {
            val n = second.read(firstChunk, read, 1)
            if (n < 0) break
            read += n
        }
        assertArrayEquals(payload.copyOfRange(1_000, 1_100), firstChunk)
        second.close()
        assertEquals(2, transport.requests.size)

        // Short body is detected as strict Content-Length failure.
        val shortTransport = RecordingVideoRangeTransport {
            VideoRangeOpenResult.Opened(
                FakeVideoRangeResponse(
                    206,
                    validRangeHeaders(0, 199, 2_048),
                    body = ByteArray(100),
                )
            )
        }
        val shortOpened = VideoRangeStreamOpener(shortTransport).open(request(0, 199))
        val chunk = ByteArray(200)
        try {
            var total = 0
            while (true) {
                val n = shortOpened.read(chunk, total, chunk.size - total)
                if (n < 0) break
                total += n
            }
            fail("expected short body failure")
        } catch (failure: VideoTransferDataException) {
            assertEquals(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH, failure.failure)
        } finally {
            shortOpened.close()
        }

        // Extra bytes beyond Content-Length are never read into memory/output.
        val extraStream = CountingStream(ByteArray(300))
        val extraTransport = RecordingVideoRangeTransport {
            VideoRangeOpenResult.Opened(
                FakeVideoRangeResponse(
                    206,
                    validRangeHeaders(0, 199, 2_048),
                    providedStream = extraStream,
                )
            )
        }
        val extraOpened = VideoRangeStreamOpener(extraTransport).open(request(0, 199))
        val extra = ByteArray(200)
        var extraRead = 0
        while (extraRead < extra.size) {
            val n = extraOpened.read(extra, extraRead, extra.size - extraRead)
            if (n < 0) break
            extraRead += n
        }
        assertEquals(200, extraRead)
        assertEquals(-1, extraOpened.read(ByteArray(1), 0, 1))
        assertTrue(extraStream.bytesRead <= 200)
        extraOpened.close()
    }

    @Test
    fun invalidRangeResponseClosesBodyAndMapsAllTransportFailures() {
        val failedTransport = RecordingVideoRangeTransport {
            VideoRangeOpenResult.Opened(
                FakeVideoRangeResponse(200, validRangeHeaders(0, 99, 2_048)),
            )
        }
        try {
            VideoRangeStreamOpener(failedTransport).open(request(0, 99))
            fail("expected range unsupported")
        } catch (failure: VideoTransferDataException) {
            assertEquals(VideoTransferFailureCode.RANGE_UNSUPPORTED, failure.failure)
        }
        for ((failure, expected) in listOf(
            VideoRangeTransportFailure.TLS_VERIFICATION_FAILED to VideoTransferFailureCode.TLS_VERIFICATION_FAILED,
            VideoRangeTransportFailure.NETWORK_UNAVAILABLE to VideoTransferFailureCode.TRANSPORT_FAILURE,
            VideoRangeTransportFailure.TIMEOUT to VideoTransferFailureCode.TRANSPORT_FAILURE,
            VideoRangeTransportFailure.CANCELLED to VideoTransferFailureCode.CANCELLED,
            VideoRangeTransportFailure.ENDPOINT_REJECTED to VideoTransferFailureCode.ENDPOINT_REJECTED,
            VideoRangeTransportFailure.IDENTITY_INVALID to VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID,
        )) {
            val opener = VideoRangeStreamOpener {
                VideoRangeOpenResult.Failed(failure)
            }
            try {
                opener.open(request(0, 99))
                fail("expected $failure")
            } catch (error: VideoTransferDataException) {
                assertEquals(expected, error.failure)
                assertFalse(error.message.orEmpty().contains("hub.example.test"))
            }
        }
    }

    @Test
    fun inFlightRangeOpenCancellationStopsBlockedRequestWithoutFallback() {
        val req = request(0, 99)
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val transport = VideoRangeTransport { request ->
            val registration = request.cancelSignal.register { cancelled.countDown() }
            try {
                started.countDown()
                if (!cancelled.await(2, TimeUnit.SECONDS)) {
                    VideoRangeOpenResult.Failed(VideoRangeTransportFailure.NETWORK_UNAVAILABLE)
                } else if (request.cancelSignal.isCancelled) {
                    VideoRangeOpenResult.Failed(VideoRangeTransportFailure.CANCELLED)
                } else {
                    VideoRangeOpenResult.Failed(VideoRangeTransportFailure.NETWORK_UNAVAILABLE)
                }
            } finally {
                registration.close()
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<VideoTransferFailureCode?> {
                try {
                    VideoRangeStreamOpener(transport).open(req)
                    null
                } catch (error: VideoTransferDataException) {
                    error.failure
                }
            }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            req.cancelSignal.cancel()
            assertEquals(VideoTransferFailureCode.CANCELLED, future.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    private class CountingStream(private val data: ByteArray) : InputStream() {
        var bytesRead = 0
        private var index = 0
        override fun read(): Int {
            if (index >= data.size) return -1
            bytesRead += 1
            return data[index++].toInt() and 0xFF
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (index >= data.size) return -1
            val count = minOf(length, data.size - index)
            System.arraycopy(data, index, buffer, offset, count)
            index += count
            bytesRead += count
            return count
        }
    }
}
