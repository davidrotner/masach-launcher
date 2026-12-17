package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.hubLanDns
import io.github.davidrotner.masach.remote.transfers.TransferCancelSignal
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.time.Clock
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Exact private-hub content endpoint derived only from the paired origin. */
class VideoTransferContentEndpoint private constructor(
    val url: String,
    val host: String,
    val port: Int,
    val transferId: String,
) {
    override fun toString(): String =
        "VideoTransferContentEndpoint(pairedOrigin,transferId=$transferId)"

    fun sameTarget(other: VideoTransferContentEndpoint): Boolean =
        url == other.url && host == other.host && port == other.port &&
            transferId == other.transferId

    companion object {
        fun fromBinding(
            binding: TransferReceiverBinding,
            transferId: String,
        ): VideoTransferContentEndpoint {
            require(VideoTransferContract.isOpaqueId(transferId)) { "invalid_transfer_id" }
            val origin = binding.serverOrigin
            val host = origin.host
            val port = origin.port
            require(host.isNotEmpty() && port in 1..65535) { "origin_not_canonical" }
            val expectedBase = if (port == 443) "https://$host" else "https://$host:$port"
            require(origin.baseUrl == expectedBase) { "origin_not_canonical" }
            return VideoTransferContentEndpoint(
                url = "$expectedBase/v1/transfers/$transferId/content",
                host = host,
                port = port,
                transferId = transferId,
            )
        }

        fun fromIdentity(
            identity: TvClientIdentity,
            transferId: String,
        ): VideoTransferContentEndpoint =
            fromBinding(TransferReceiverBinding.fromIdentity(identity), transferId)
    }
}

/**
 * Exact single byte range for one verified video object. The receiver always
 * sends a closed range computed from the bound receipt size; it never falls
 * back to an unbounded/full-body request.
 */
data class VideoRangeRequest(
    val transferId: String,
    val endpoint: VideoTransferContentEndpoint,
    val totalBytes: Long,
    val start: Long,
    val endInclusive: Long,
    val cancelSignal: TransferCancelSignal = TransferCancelSignal(),
) {
    init {
        require(VideoTransferContract.isOpaqueId(transferId)) { "invalid_transfer_id" }
        require(totalBytes in 1..VideoTransferContract.VIDEO_MAX_BYTES) { "totalBytes" }
        require(start >= 0L && endInclusive >= start && endInclusive < totalBytes) { "range" }
        require(endpoint.transferId == transferId) { "endpoint_transfer_mismatch" }
    }

    val length: Long
        get() = endInclusive - start + 1L

    fun rangeHeader(): String = "bytes=$start-$endInclusive"

    override fun toString(): String =
        "VideoRangeRequest(transferId=$transferId,start=$start,end=$endInclusive,total=$totalBytes)"
}

sealed interface VideoRangeCalculation {
    data class Valid(val start: Long, val endInclusive: Long) : VideoRangeCalculation
    data class Invalid(val failure: VideoTransferFailureCode) : VideoRangeCalculation
}

/**
 * Maps a Media3 DataSpec position/length onto a strict closed byte range
 * bounded by the verified receipt size. `length < 0` means to end of object.
 */
object VideoRangeCalculator {
    fun calculate(sizeBytes: Long, position: Long, length: Long): VideoRangeCalculation {
        if (sizeBytes !in 1..VideoTransferContract.VIDEO_MAX_BYTES) {
            return VideoRangeCalculation.Invalid(VideoTransferFailureCode.LIMIT_EXCEEDED)
        }
        if (position < 0L || length < -1L) {
            return VideoRangeCalculation.Invalid(VideoTransferFailureCode.INVALID_RANGE)
        }
        if (position >= sizeBytes) {
            return VideoRangeCalculation.Invalid(VideoTransferFailureCode.RANGE_NOT_SATISFIABLE)
        }
        if (length == 0L) {
            return VideoRangeCalculation.Invalid(VideoTransferFailureCode.INVALID_RANGE)
        }
        val end = if (length < 0L || length > sizeBytes - position) {
            sizeBytes - 1L
        } else {
            position + length - 1L
        }
        return VideoRangeCalculation.Valid(position, end)
    }
}

data class VideoContentRange(
    val start: Long,
    val endInclusive: Long,
    val total: Long,
) {
    init {
        require(total in 1..VideoTransferContract.VIDEO_MAX_BYTES) { "total" }
        require(start >= 0L && endInclusive >= start && endInclusive < total) { "range" }
    }

    val length: Long
        get() = endInclusive - start + 1L

    override fun toString(): String =
        "VideoContentRange(start=$start,end=$endInclusive,total=$total)"
}

/** Minimal streaming response exposed by the private-hub range transport. */
interface VideoRangeResponse : AutoCloseable {
    val statusCode: Int
    val bodyStream: InputStream
    fun headerValues(name: String): List<String>
    fun header(name: String): String? = headerValues(name).lastOrNull()
}

enum class VideoRangeTransportFailure {
    TLS_VERIFICATION_FAILED,
    NETWORK_UNAVAILABLE,
    TIMEOUT,
    CANCELLED,
    ENDPOINT_REJECTED,
    IDENTITY_INVALID,
}

sealed interface VideoRangeOpenResult {
    data class Opened(val response: VideoRangeResponse) : VideoRangeOpenResult
    data class Failed(val failure: VideoRangeTransportFailure) : VideoRangeOpenResult
}

fun interface VideoRangeTransport {
    fun openRange(request: VideoRangeRequest): VideoRangeOpenResult
}

/**
 * Production mTLS range transport bound to one verified TV identity.
 *
 * It can only request the paired canonical origin's exact
 * `/v1/transfers/{id}/content` endpoint, uses the TV client certificate with
 * platform trust and default hostname verification, disables redirects,
 * proxy, cookies, cache and retries, and refuses requests after the client
 * certificate validity window has ended. No public link URL/DNS policy is
 * imported or consulted for this private-hub path.
 */
class OkHttpVideoRangeTransport internal constructor(
    private val identity: TvClientIdentity,
    private val clock: Clock,
    private val clientProvider: () -> OkHttpClient,
) : VideoRangeTransport {
    constructor(
        identity: TvClientIdentity,
        clock: Clock = Clock.systemUTC(),
    ) : this(
        identity = identity,
        clock = clock,
        clientProvider = { buildVideoMtlsClient(identity, videoPlatformTrustManager()) },
    )

    private val client: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { clientProvider() }

    internal fun httpClientForTest(): OkHttpClient = client

    override fun openRange(request: VideoRangeRequest): VideoRangeOpenResult {
        val now = Instant.now(clock)
        if (now.isBefore(identity.notBefore) || !now.isBefore(identity.notAfter)) {
            return VideoRangeOpenResult.Failed(VideoRangeTransportFailure.IDENTITY_INVALID)
        }
        val expected = try {
            VideoTransferContentEndpoint.fromIdentity(identity, request.transferId)
        } catch (_: Exception) {
            return VideoRangeOpenResult.Failed(VideoRangeTransportFailure.ENDPOINT_REJECTED)
        }
        if (!request.endpoint.sameTarget(expected)) {
            return VideoRangeOpenResult.Failed(VideoRangeTransportFailure.ENDPOINT_REJECTED)
        }
        if (request.cancelSignal.isCancelled) {
            return VideoRangeOpenResult.Failed(VideoRangeTransportFailure.CANCELLED)
        }
        val call = try {
            client.newCall(buildVideoRangeRequest(expected, request))
        } catch (_: Exception) {
            return VideoRangeOpenResult.Failed(VideoRangeTransportFailure.ENDPOINT_REJECTED)
        }
        val registration = request.cancelSignal.register { call.cancel() }
        return try {
            val response = call.execute()
            VideoRangeOpenResult.Opened(OkHttpVideoRangeResponse(response, registration))
        } catch (error: Throwable) {
            runCatching { registration.close() }
            VideoRangeOpenResult.Failed(
                mapVideoTransportFailure(error, request.cancelSignal),
            )
        }
    }
}

internal fun buildVideoRangeRequest(
    endpoint: VideoTransferContentEndpoint,
    request: VideoRangeRequest,
): Request =
    Request.Builder()
        .url(endpoint.url)
        .get()
        .header("Range", request.rangeHeader())
        .header("Accept", "application/octet-stream")
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-store")
        .build()

private class OkHttpVideoRangeResponse(
    private val response: Response,
    private val registration: AutoCloseable,
) : VideoRangeResponse {
    private var closed = false

    override val statusCode: Int = response.code
    override val bodyStream: InputStream by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
    }

    override fun headerValues(name: String): List<String> = response.headers(name)

    override fun close() {
        if (closed) return
        closed = true
        runCatching { response.close() }
        runCatching { registration.close() }
    }
}

internal fun videoPlatformTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        ?: error("platform_trust_manager_missing")
}

internal fun buildVideoMtlsClient(
    identity: TvClientIdentity,
    trustManager: X509TrustManager,
): OkHttpClient {
    val sslContext = SSLContext.getInstance("TLS")
    sslContext.init(
        arrayOf<KeyManager>(identity.keyManager),
        arrayOf<TrustManager>(trustManager),
        null,
    )
    return OkHttpClient.Builder()
        .sslSocketFactory(sslContext.socketFactory, trustManager)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .proxy(Proxy.NO_PROXY)
        .cache(null)
        .cookieJar(CookieJar.NO_COOKIES)
        .dns(hubLanDns())
        .authenticator(Authenticator.NONE)
        .proxyAuthenticator(Authenticator.NONE)
        .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
        .connectTimeout(10_000L, TimeUnit.MILLISECONDS)
        .readTimeout(20_000L, TimeUnit.MILLISECONDS)
        .writeTimeout(10_000L, TimeUnit.MILLISECONDS)
        // Streaming range responses may legitimately stay open for longer than
        // a short request; stop/close/cancel handles auth/lifecycle teardown.
        .callTimeout(0L, TimeUnit.MILLISECONDS)
        .build()
}

internal fun mapVideoTransportFailure(
    error: Throwable,
    cancelSignal: TransferCancelSignal? = null,
): VideoRangeTransportFailure {
    if (cancelSignal?.isCancelled == true) return VideoRangeTransportFailure.CANCELLED
    val cancelled = error is IOException &&
        (error.message?.contains("cancel", ignoreCase = true) == true ||
            error is InterruptedIOException && error !is SocketTimeoutException)
    if (cancelled) return VideoRangeTransportFailure.CANCELLED
    var current: Throwable? = error
    val seen = HashSet<Throwable>()
    while (current != null && seen.add(current)) {
        if (current is SSLPeerUnverifiedException ||
            current is SSLException ||
            current is CertificateException ||
            current is GeneralSecurityException
        ) {
            return VideoRangeTransportFailure.TLS_VERIFICATION_FAILED
        }
        if (current is SocketTimeoutException) return VideoRangeTransportFailure.TIMEOUT
        if (current is UnknownHostException) return VideoRangeTransportFailure.NETWORK_UNAVAILABLE
        current = current.cause
    }
    return VideoRangeTransportFailure.NETWORK_UNAVAILABLE
}

sealed interface VideoRangeValidation {
    data class Valid(
        val contentRange: VideoContentRange,
        val contentLength: Long,
    ) : VideoRangeValidation

    data class Invalid(val failure: VideoTransferFailureCode) : VideoRangeValidation
}

/**
 * Strict validation of the hub's range response: only 206 Partial Content with
 * exact single Content-Range matching the requested closed range/total,
 * exact Content-Length, MP4-private octet-stream content type, identity
 * encoding and no redirect/Location are accepted. A 200 full response is
 * rejected as RANGE_UNSUPPORTED so a server ignoring Range can never force
 * full-file streaming.
 */
object VideoRangeResponseValidator {
    private val CONTENT_RANGE = Regex("^bytes ([0-9]{1,9})-([0-9]{1,9})/([0-9]{1,9})$")
    private val DECIMAL = Regex("^[0-9]{1,12}$")

    fun validate(
        request: VideoRangeRequest,
        response: VideoRangeResponse,
    ): VideoRangeValidation {
        val status = response.statusCode
        if (status in 300..399) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.REDIRECT_FORBIDDEN)
        }
        if (response.headerValues("Location").isNotEmpty()) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.REDIRECT_FORBIDDEN)
        }
        when (status) {
            206 -> Unit
            200 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.RANGE_UNSUPPORTED)
            401 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNAUTHORIZED)
            403 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.FORBIDDEN)
            404 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.NOT_FOUND)
            409 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONFLICT)
            416 -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.RANGE_NOT_SATISFIABLE)
            else -> return VideoRangeValidation.Invalid(VideoTransferFailureCode.HTTP_ERROR)
        }

        val encodings = response.headerValues("Content-Encoding")
        if (encodings.size > 1) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING)
        }
        if (encodings.isNotEmpty()) {
            val encoding = encodings.single().trim().lowercase()
            if (encoding != "identity") {
                return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING)
            }
        }
        val transferEncodings = response.headerValues("Transfer-Encoding")
        if (transferEncodings.size > 1) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING)
        }
        if (transferEncodings.isNotEmpty()) {
            val encoding = transferEncodings.single().trim().lowercase()
            if (encoding != "identity") {
                return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_CONTENT_ENCODING)
            }
        }

        val contentTypes = response.headerValues("Content-Type")
        if (contentTypes.size != 1 ||
            contentTypes.single().substringBefore(';').trim().lowercase() !=
            "application/octet-stream"
        ) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_RESPONSE)
        }

        val contentRanges = response.headerValues("Content-Range")
        if (contentRanges.size != 1) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        }
        val match = CONTENT_RANGE.matchEntire(contentRanges.single())
            ?: return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        val start = match.groupValues[1].toLongOrNull()
            ?: return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        val end = match.groupValues[2].toLongOrNull()
            ?: return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        val total = match.groupValues[3].toLongOrNull()
            ?: return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        if (total !in 1..VideoTransferContract.VIDEO_MAX_BYTES) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.LIMIT_EXCEEDED)
        }
        if (total != request.totalBytes ||
            start != request.start ||
            end != request.endInclusive ||
            start < 0L ||
            end < start ||
            end >= total
        ) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_RANGE_MISMATCH)
        }
        val contentRange = VideoContentRange(start, end, total)

        val contentLengths = response.headerValues("Content-Length")
        if (contentLengths.size != 1) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
        }
        val lengthText = contentLengths.single()
        if (!DECIMAL.matches(lengthText)) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
        }
        val contentLength = lengthText.toLongOrNull()
            ?: return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
        if (contentLength > VideoTransferContract.VIDEO_MAX_BYTES) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.LIMIT_EXCEEDED)
        }
        if (contentLength != contentRange.length) {
            return VideoRangeValidation.Invalid(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
        }

        val acceptRanges = response.headerValues("Accept-Ranges")
        if (acceptRanges.isNotEmpty()) {
            if (acceptRanges.size != 1 ||
                !acceptRanges.single().trim().equals("bytes", ignoreCase = true)
            ) {
                return VideoRangeValidation.Invalid(VideoTransferFailureCode.UNSUPPORTED_RESPONSE)
            }
        }
        return VideoRangeValidation.Valid(contentRange, contentLength)
    }
}

class VideoTransferDataException(
    val failure: VideoTransferFailureCode,
) : IOException("video transfer failure: ${failure.name}") {
    override fun fillInStackTrace(): Throwable = this
}

/**
 * Streams one validated range directly from the response without ever reading
 * or buffering the whole object in memory. The wrapper fails closed if the
 * body ends before the validated Content-Length.
 */
class VideoOpenedRange internal constructor(
    val request: VideoRangeRequest,
    val contentRange: VideoContentRange,
    val contentLength: Long,
    val headers: Map<String, List<String>>,
    private val response: VideoRangeResponse,
    private val input: InputStream,
) : AutoCloseable {
    private var remaining = contentLength
    private var closed = false

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) {
            throw VideoTransferDataException(VideoTransferFailureCode.CANCELLED)
        }
        if (offset < 0 || length < 0 || offset > buffer.size - length) {
            throw IndexOutOfBoundsException()
        }
        if (length == 0) return 0
        if (remaining <= 0L) return -1
        val toRead = minOf(length.toLong(), remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val count = try {
            input.read(buffer, offset, toRead)
        } catch (error: VideoTransferDataException) {
            throw error
        } catch (error: IOException) {
            if (request.cancelSignal.isCancelled) {
                throw VideoTransferDataException(VideoTransferFailureCode.CANCELLED)
            }
            throw VideoTransferDataException(VideoTransferFailureCode.TRANSPORT_FAILURE)
        }
        if (count < 0) {
            if (remaining > 0L) {
                throw VideoTransferDataException(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
            }
            return -1
        }
        if (count == 0) return 0
        if (count > remaining) {
            throw VideoTransferDataException(VideoTransferFailureCode.CONTENT_LENGTH_MISMATCH)
        }
        remaining -= count
        return count
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { input.close() }
        runCatching { response.close() }
    }
}

/** Opens and strictly validates one ranged request over the private hub. */
class VideoRangeStreamOpener(
    private val transport: VideoRangeTransport,
) {
    fun open(request: VideoRangeRequest): VideoOpenedRange {
        if (request.cancelSignal.isCancelled) {
            throw VideoTransferDataException(VideoTransferFailureCode.CANCELLED)
        }
        val result = try {
            transport.openRange(request)
        } catch (_: Throwable) {
            VideoRangeOpenResult.Failed(VideoRangeTransportFailure.NETWORK_UNAVAILABLE)
        }
        val response = when (result) {
            is VideoRangeOpenResult.Failed -> throw VideoTransferDataException(
                mapRangeTransportFailure(result.failure),
            )
            is VideoRangeOpenResult.Opened -> result.response
        }
        val validation = VideoRangeResponseValidator.validate(request, response)
        if (validation is VideoRangeValidation.Invalid) {
            runCatching { response.close() }
            throw VideoTransferDataException(validation.failure)
        }
        val valid = validation as VideoRangeValidation.Valid
        val headers = LinkedHashMap<String, List<String>>()
        for (name in listOf(
            "Content-Type", "Content-Length", "Content-Range",
            "Accept-Ranges", "Cache-Control",
        )) {
            val values = response.headerValues(name)
            if (values.isNotEmpty()) headers[name] = values.toList()
        }
        val stream = response.bodyStream
        val opened = VideoOpenedRange(
            request = request,
            contentRange = valid.contentRange,
            contentLength = valid.contentLength,
            headers = headers,
            response = response,
            input = stream,
        )
        return opened
    }

    private fun mapRangeTransportFailure(
        failure: VideoRangeTransportFailure,
    ): VideoTransferFailureCode = when (failure) {
        VideoRangeTransportFailure.TLS_VERIFICATION_FAILED ->
            VideoTransferFailureCode.TLS_VERIFICATION_FAILED
        VideoRangeTransportFailure.NETWORK_UNAVAILABLE,
        VideoRangeTransportFailure.TIMEOUT,
        -> VideoTransferFailureCode.TRANSPORT_FAILURE
        VideoRangeTransportFailure.CANCELLED -> VideoTransferFailureCode.CANCELLED
        VideoRangeTransportFailure.ENDPOINT_REJECTED -> VideoTransferFailureCode.ENDPOINT_REJECTED
        VideoRangeTransportFailure.IDENTITY_INVALID ->
            VideoTransferFailureCode.IDENTITY_CERTIFICATE_INVALID
    }
}
