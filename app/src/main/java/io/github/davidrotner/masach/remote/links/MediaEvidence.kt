package io.github.davidrotner.masach.remote.links

enum class MediaFormat(val wire: String) {
    MP4("mp4"),
    HLS("hls")
}

enum class MediaMagicKind {
    ISO_BMFF_FTYP,
    M3U8_EXTM3U
}

enum class NoMediaEvidenceReason {
    NO_OBSERVATION,
    INVALID_OBSERVATION,
    TIMEOUT_EXCEEDED,
    BODY_TOO_LARGE,
    UNSUPPORTED_STATUS,
    MISSING_CONTENT_TYPE,
    UNSUPPORTED_CONTENT_TYPE,
    EMPTY_BODY,
    MAGIC_MISMATCH
}

/** Bounded HTTP observation produced by a later guarded preflight client. */
class HttpProbeObservation(
    val method: PinHttpMethod,
    val statusCode: Int,
    val contentType: String?,
    val contentRange: String?,
    val contentLength: Long?,
    val elapsedMs: Long,
    bodyPrefix: ByteArray
) {
    private val body: ByteArray = bodyPrefix.copyOf()
    val bodySize: Int get() = body.size

    internal fun bodyBytes(): ByteArray = body

    override fun equals(other: Any?): Boolean =
        other is HttpProbeObservation &&
            other.method == method &&
            other.statusCode == statusCode &&
            other.contentType == contentType &&
            other.contentRange == contentRange &&
            other.contentLength == contentLength &&
            other.elapsedMs == elapsedMs &&
            other.body.contentEquals(body)

    override fun hashCode(): Int {
        var result = method.hashCode()
        result = 31 * result + statusCode
        result = 31 * result + (contentType?.hashCode() ?: 0)
        result = 31 * result + (contentRange?.hashCode() ?: 0)
        result = 31 * result + (contentLength?.hashCode() ?: 0)
        result = 31 * result + elapsedMs.hashCode()
        result = 31 * result + body.contentHashCode()
        return result
    }

    override fun toString(): String =
        "HttpProbeObservation(method=$method, status=$statusCode, bytes=$bodySize, elapsedMs=$elapsedMs, redacted)"
}

/** Sequential HEAD/GET-Range observations; timeout is the sum of phases. */
class PreflightTrace(val observations: List<HttpProbeObservation>) {
    val totalElapsedMs: Long get() = observations.sumOf { it.elapsedMs }
    val totalGetBytes: Int get() = observations.filter { it.method == PinHttpMethod.GET }.sumOf { it.bodySize }

    override fun toString(): String =
        "PreflightTrace(observations=${observations.size}, elapsedMs=$totalElapsedMs, bytes=$totalGetBytes, redacted)"
}

/** Opaque evidence created only by [MediaEvidenceClassifier]. */
class ValidatedMediaEvidence private constructor(
    val format: MediaFormat,
    val mimeType: String,
    val magic: MediaMagicKind,
    val observedBytes: Int
) {
    override fun equals(other: Any?): Boolean =
        other is ValidatedMediaEvidence &&
            other.format == format &&
            other.mimeType == mimeType &&
            other.magic == magic &&
            other.observedBytes == observedBytes

    override fun hashCode(): Int {
        var result = format.hashCode()
        result = 31 * result + mimeType.hashCode()
        result = 31 * result + magic.hashCode()
        result = 31 * result + observedBytes
        return result
    }

    override fun toString(): String =
        "ValidatedMediaEvidence(format=$format, mime=$mimeType, magic=$magic, bytes=$observedBytes)"

    internal companion object {
        fun create(
            format: MediaFormat,
            mimeType: String,
            magic: MediaMagicKind,
            observedBytes: Int
        ): ValidatedMediaEvidence = ValidatedMediaEvidence(format, mimeType, magic, observedBytes)
    }
}

sealed interface MediaEvidenceResult {
    data class Evidence(val evidence: ValidatedMediaEvidence) : MediaEvidenceResult
    data class NoEvidence(val reason: NoMediaEvidenceReason) : MediaEvidenceResult
}

/**
 * Fail-closed media evidence classification from a bounded HEAD + GET Range
 * trace. URL suffixes and MIME alone never open the built-in player: both a
 * supported Content-Type and the file magic bytes (first 64 KiB, total trace
 * <= 2s) are required.
 */
class MediaEvidenceClassifier(private val config: LinkPolicyConfig = LinkPolicyConfig()) {

    fun classify(trace: PreflightTrace?): MediaEvidenceResult {
        if (trace == null || trace.observations.isEmpty()) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.NO_OBSERVATION)
        }
        if (trace.observations.any { it.elapsedMs < 0 }) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION)
        }
        if (trace.observations.any { it.elapsedMs > config.classifyTimeoutTotalMs } ||
            trace.totalElapsedMs > config.classifyTimeoutTotalMs
        ) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.TIMEOUT_EXCEEDED)
        }
        if (trace.observations.any { it.bodySize > config.preflightMaxGetBytes } ||
            trace.totalGetBytes > config.preflightMaxGetBytes
        ) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.BODY_TOO_LARGE)
        }
        for (observation in trace.observations) {
            if (observation.method == PinHttpMethod.HEAD && observation.bodySize != 0) {
                return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION)
            }
            if (observation.method == PinHttpMethod.GET && observation.contentLength != null &&
                observation.contentLength < 0
            ) {
                return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION)
            }
        }

        val getIndex = trace.observations.indexOfLast {
            it.method == PinHttpMethod.GET && (it.statusCode == 200 || it.statusCode == 206)
        }
        if (getIndex < 0) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.UNSUPPORTED_STATUS)
        }
        val response = trace.observations[getIndex]
        if (response.statusCode == 206 && response.contentRange != null &&
            !response.contentRange.startsWith("bytes 0-", ignoreCase = true)
        ) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.INVALID_OBSERVATION)
        }

        val mime = parseMediaType(response.contentType)
            ?: return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MISSING_CONTENT_TYPE)
        val body = response.bodyBytes()
        if (body.isEmpty()) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.EMPTY_BODY)
        }

        return when {
            mime in MP4_MIME_TYPES -> classifyMp4(mime, body)
            mime in HLS_MIME_TYPES -> classifyHls(mime, body)
            else -> MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.UNSUPPORTED_CONTENT_TYPE)
        }
    }

    private fun classifyMp4(mime: String, body: ByteArray): MediaEvidenceResult {
        if (body.size < 12) return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
        if (body[4] != 'f'.code.toByte() || body[5] != 't'.code.toByte() ||
            body[6] != 'y'.code.toByte() || body[7] != 'p'.code.toByte()
        ) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
        }
        for (index in 8..11) {
            val value = body[index].toInt() and 0xFF
            if (value !in 0x20..0x7E) {
                return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
            }
        }
        return MediaEvidenceResult.Evidence(
            ValidatedMediaEvidence.create(MediaFormat.MP4, mime, MediaMagicKind.ISO_BMFF_FTYP, body.size)
        )
    }

    private fun classifyHls(mime: String, body: ByteArray): MediaEvidenceResult {
        if (body.size < 7) return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
        val signature = "#EXTM3U".toByteArray(Charsets.US_ASCII)
        for (index in signature.indices) {
            if (body[index] != signature[index]) {
                return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
            }
        }
        if (body.size > 7 && body[7] != '\r'.code.toByte() && body[7] != '\n'.code.toByte()) {
            return MediaEvidenceResult.NoEvidence(NoMediaEvidenceReason.MAGIC_MISMATCH)
        }
        return MediaEvidenceResult.Evidence(
            ValidatedMediaEvidence.create(MediaFormat.HLS, mime, MediaMagicKind.M3U8_EXTM3U, body.size)
        )
    }

    private fun parseMediaType(header: String?): String? {
        if (header == null) return null
        if (header.any { it.code < 0x20 && it != '\t' || it.code == 0x7F || it.code > 0x7E }) return null
        val mime = header.substringBefore(';').trim().lowercase()
        if (mime.isEmpty() || mime.count { it == '/' } != 1) return null
        val type = mime.substringBefore('/')
        val subtype = mime.substringAfter('/')
        if (type.isEmpty() || subtype.isEmpty()) return null
        if (!TOKEN.matches(type) || !TOKEN.matches(subtype)) return null
        return mime
    }

    internal companion object {
        private val TOKEN = Regex("^[a-z0-9!#$%&'*+.^_`|~-]+$")
        private val MP4_MIME_TYPES = setOf("video/mp4", "application/mp4")
        private val HLS_MIME_TYPES = setOf(
            "application/vnd.apple.mpegurl",
            "application/x-mpegurl",
            "audio/mpegurl",
            "audio/x-mpegurl"
        )
    }
}
