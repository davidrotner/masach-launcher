package io.github.davidrotner.masach.remote.links

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaEvidenceTest {
    private val classifier = MediaEvidenceClassifier()

    @Test
    fun mp4MagicAndMimeProduceTypedEvidence() {
        val trace = PreflightTrace(listOf(mp4Observation()))
        val result = classifier.classify(trace) as MediaEvidenceResult.Evidence
        assertEquals(MediaFormat.MP4, result.evidence.format)
        assertEquals("video/mp4", result.evidence.mimeType)
        assertEquals(MediaMagicKind.ISO_BMFF_FTYP, result.evidence.magic)
        assertEquals(12, result.evidence.observedBytes)

        val withParams = classifier.classify(
            PreflightTrace(listOf(mp4Observation(contentType = "Video/MP4; codecs=\"avc1.42E01E, mp4a.40.2\"")))
        ) as MediaEvidenceResult.Evidence
        assertEquals("video/mp4", withParams.evidence.mimeType)

        val appMp4 = classifier.classify(
            PreflightTrace(listOf(mp4Observation(contentType = "application/mp4")))
        ) as MediaEvidenceResult.Evidence
        assertEquals(MediaFormat.MP4, appMp4.evidence.format)
    }

    @Test
    fun hlsMagicAndMimeProduceTypedEvidence() {
        val types = listOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegURL",
            "audio/mpegurl",
            "audio/x-mpegurl"
        )
        for (type in types) {
            val result = classifier.classify(
                PreflightTrace(listOf(hlsObservation(contentType = "$type; charset=utf-8")))
            ) as MediaEvidenceResult.Evidence
            assertEquals(MediaFormat.HLS, result.evidence.format)
            assertEquals(type.lowercase(), result.evidence.mimeType)
            assertEquals(MediaMagicKind.M3U8_EXTM3U, result.evidence.magic)
        }
        val minimal = classifier.classify(
            PreflightTrace(listOf(hlsObservation(body = "#EXTM3U".toByteArray(Charsets.US_ASCII))))
        )
        assertTrue(minimal is MediaEvidenceResult.Evidence)
        val crlf = classifier.classify(
            PreflightTrace(listOf(hlsObservation(body = "#EXTM3U\r\n#EXT-X-VERSION:3\r\n".toByteArray())))
        )
        assertTrue(crlf is MediaEvidenceResult.Evidence)
    }

    @Test
    fun fakeVideoResponsesAndWrongMagicDoNotProveMedia() {
        val html = "<html><body>not a video</body></html>".toByteArray()
        val cases = listOf(
            mp4Observation(body = html, contentType = "video/mp4") to NoMediaEvidenceReason.MAGIC_MISMATCH,
            mp4Observation(body = html, contentType = "text/html") to NoMediaEvidenceReason.UNSUPPORTED_CONTENT_TYPE,
            mp4Observation(body = ByteArray(4) { 'f'.code.toByte() }, contentType = "video/mp4") to NoMediaEvidenceReason.MAGIC_MISMATCH,
            mp4Observation(body = ByteArray(0), contentType = "video/mp4") to NoMediaEvidenceReason.EMPTY_BODY,
            mp4Observation(contentType = null) to NoMediaEvidenceReason.MISSING_CONTENT_TYPE,
            mp4Observation(contentType = "video/webm") to NoMediaEvidenceReason.UNSUPPORTED_CONTENT_TYPE,
            hlsObservation(body = "#EXTM3UX\n".toByteArray(), contentType = "application/vnd.apple.mpegurl") to NoMediaEvidenceReason.MAGIC_MISMATCH,
            hlsObservation(body = "  #EXTM3U\n".toByteArray(), contentType = "application/vnd.apple.mpegurl") to NoMediaEvidenceReason.MAGIC_MISMATCH,
            hlsObservation(body = "#EXTM3U\n".toByteArray(), contentType = "text/plain") to NoMediaEvidenceReason.UNSUPPORTED_CONTENT_TYPE
        )
        for ((observation, reason) in cases) {
            val result = classifier.classify(PreflightTrace(listOf(observation)))
            assertEquals("expected $reason for ${observation.contentType}", MediaEvidenceResult.NoEvidence(reason), result)
        }
    }

    @Test
    fun urlSuffixAndHeadOnlyNeverProveMedia() {
        val headOnly = HttpProbeObservation(
            method = PinHttpMethod.HEAD,
            statusCode = 200,
            contentType = "video/mp4",
            contentRange = null,
            contentLength = 1000,
            elapsedMs = 20,
            bodyPrefix = ByteArray(0)
        )
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.UNSUPPORTED_STATUS),
            classifier.classify(PreflightTrace(listOf(headOnly)))
        )
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.NO_OBSERVATION),
            classifier.classify(null)
        )
        val headThenGet = PreflightTrace(
            listOf(
                headOnly,
                mp4Observation(elapsedMs = 100)
            )
        )
        assertTrue(classifier.classify(headThenGet) is MediaEvidenceResult.Evidence)
    }

    @Test
    fun timeoutAndBodyLimitsAreEnforcedOverTheWholeTrace() {
        val timedOut = classifier.classify(
            PreflightTrace(listOf(mp4Observation(elapsedMs = 2001)))
        )
        assertEquals(MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.TIMEOUT_EXCEEDED), timedOut)

        val head = HttpProbeObservation(
            PinHttpMethod.HEAD, 200, "video/mp4", null, null, 1200, ByteArray(0)
        )
        val get = mp4Observation(elapsedMs = 900)
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.TIMEOUT_EXCEEDED),
            classifier.classify(PreflightTrace(listOf(head, get)))
        )

        val oversizedBody = ByteArray(65537) { 0 }
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.BODY_TOO_LARGE),
            classifier.classify(PreflightTrace(listOf(mp4Observation(body = oversizedBody))))
        )

        val smallLimit = MediaEvidenceClassifier(LinkPolicyConfig(preflightMaxGetBytes = 11))
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.BODY_TOO_LARGE),
            smallLimit.classify(PreflightTrace(listOf(mp4Observation())))
        )

        val headWithBody = HttpProbeObservation(
            PinHttpMethod.HEAD, 200, "video/mp4", null, null, 10, byteArrayOf(1)
        )
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION),
            classifier.classify(PreflightTrace(listOf(headWithBody)))
        )
        val negative = classifier.classify(PreflightTrace(listOf(mp4Observation(elapsedMs = -1))))
        assertEquals(MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION), negative)
    }

    @Test
    fun statusAndRangeStartChecksFailClosed() {
        val forbidden = classifier.classify(
            PreflightTrace(listOf(mp4Observation(statusCode = 403)))
        )
        assertEquals(MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.UNSUPPORTED_STATUS), forbidden)

        // Build a valid magic body with an invalid non-zero range start.
        val validBody = byteArrayOf(
            0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte()
        )
        val wrongRangeWithBody = HttpProbeObservation(
            PinHttpMethod.GET, 206, "video/mp4", "bytes 100-111/1000", null, 50, validBody
        )
        assertEquals(
            MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION),
            classifier.classify(PreflightTrace(listOf(wrongRangeWithBody)))
        )

        val correctRange = HttpProbeObservation(
            PinHttpMethod.GET, 206, "video/mp4", "bytes 0-11/1000", null, 50, validBody
        )
        assertTrue(classifier.classify(PreflightTrace(listOf(correctRange))) is MediaEvidenceResult.Evidence)
    }

    @Test
    fun observationsAndTraceRedactContent() {
        val observation = mp4Observation()
        val trace = PreflightTrace(listOf(observation))
        assertFalse(observation.toString().contains("ftyp"))
        assertFalse(observation.toString().contains("https://"))
        assertFalse(trace.toString().contains("ftyp"))
        assertEquals(50L, trace.totalElapsedMs)
        assertEquals(12, trace.totalGetBytes)
    }
}
