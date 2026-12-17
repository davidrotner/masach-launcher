package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedHttpsRequest
import io.github.davidrotner.masach.remote.links.GuardedLinkTransport
import io.github.davidrotner.masach.remote.links.GuardedTransportResponse
import io.github.davidrotner.masach.remote.links.GuardedTransportResult
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.TransportFailure
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream

/** Streaming counterpart of remote.links.GuardedLinkTransport. */
interface GuardedStreamResponse : Closeable {
    val statusCode: Int
    val contentType: String?
    val locationHeader: String?
    val contentRange: String?
    val contentLength: Long?
    val bodyStream: InputStream
}

sealed interface GuardedStreamResult {
    data class Response(val response: GuardedStreamResponse) : GuardedStreamResult
    data class Failure(val failure: TransportFailure) : GuardedStreamResult
}

fun interface GuardedStreamingLinkTransport {
    fun execute(request: ApprovedHttpsRequest): GuardedStreamResult
}

/**
 * Real bounded one-hop transport. It never follows redirects internally: a 3xx
 * response and its Location header are returned to RedirectGuard. Body bytes
 * are capped at request.maxResponseBytes and the whole call is bounded by
 * request.timeoutMs. No proxy, cookie jar, cache, retry or cross-pin reuse.
 */
class OkHttpGuardedLinkTransport internal constructor(
    private val clockNanos: () -> Long = System::nanoTime,
    private val clientFactory: (ApprovedHttpsRequest) -> OkHttpClient = PinnedOkHttpClients::bounded
) : GuardedLinkTransport {

    constructor() : this(System::nanoTime, PinnedOkHttpClients::bounded)

    override fun execute(request: ApprovedHttpsRequest): GuardedTransportResult {
        if (!isConsistentPinnedRequest(request)) {
            return GuardedTransportResult.Failure(TransportFailure.PIN_MISMATCH)
        }
        val startNanos = clockNanos()
        val client = try {
            clientFactory(request)
        } catch (_: Exception) {
            return GuardedTransportResult.Failure(TransportFailure.UNSUPPORTED)
        }
        val call = try {
            client.newCall(buildRequest(request))
        } catch (_: Exception) {
            return GuardedTransportResult.Failure(TransportFailure.UNSUPPORTED)
        }
        return try {
            call.execute().use { response ->
                val elapsedMs = elapsedMillis(startNanos, clockNanos())
                val (body, totalRead) = readBounded(response, request)
                GuardedTransportResult.Response(
                    GuardedTransportResponse(
                        statusCode = response.code,
                        contentType = response.header("Content-Type"),
                        locationHeader = response.header("Location"),
                        contentRange = response.header("Content-Range"),
                        contentLength = contentLength(response),
                        bodyPrefix = body,
                        totalBytesRead = totalRead,
                        elapsedMs = elapsedMs
                    )
                )
            }
        } catch (error: Throwable) {
            if (Thread.currentThread().isInterrupted && error !is java.io.InterruptedIOException) {
                GuardedTransportResult.Failure(TransportFailure.CANCELLED)
            } else {
                GuardedTransportResult.Failure(mapTransportException(error))
            }
        }
    }

    private fun readBounded(response: Response, request: ApprovedHttpsRequest): Pair<ByteArray, Int> {
        if (request.method == PinHttpMethod.HEAD) return ByteArray(0) to 0
        val maxBytes = request.maxResponseBytes.coerceAtLeast(0)
        val body = response.body ?: return ByteArray(0) to 0
        if (maxBytes == 0) return ByteArray(0) to 0
        val stream = body.byteStream()
        val buffer = ByteArray(maxBytes)
        var total = 0
        while (total < buffer.size) {
            val read = stream.read(buffer, total, buffer.size - total)
            if (read < 0) break
            if (read == 0) continue
            total += read
        }
        return buffer.copyOf(total) to total
    }

    private fun contentLength(response: Response): Long? {
        response.header("Content-Length")?.toLongOrNull()?.let { if (it >= 0L) return it }
        val bodyLength = response.body?.contentLength() ?: -1L
        return bodyLength.takeIf { it >= 0L }
    }
}

/**
 * Real streaming transport used only after an approved player destination or
 * an HLS subresource has passed URL/DNS/redirect policy. Each call builds a
 * fresh pinned client; no default OkHttp fallback is ever used.
 */
class OkHttpGuardedStreamingTransport internal constructor(
    private val clientFactory: (ApprovedHttpsRequest) -> OkHttpClient = PinnedOkHttpClients::streaming
) : GuardedStreamingLinkTransport {

    constructor() : this(PinnedOkHttpClients::streaming)

    override fun execute(request: ApprovedHttpsRequest): GuardedStreamResult {
        if (!isConsistentPinnedRequest(request)) {
            return GuardedStreamResult.Failure(TransportFailure.PIN_MISMATCH)
        }
        val client = try {
            clientFactory(request)
        } catch (_: Exception) {
            return GuardedStreamResult.Failure(TransportFailure.UNSUPPORTED)
        }
        val call = try {
            client.newCall(buildRequest(request))
        } catch (_: Exception) {
            return GuardedStreamResult.Failure(TransportFailure.UNSUPPORTED)
        }
        return try {
            val response = call.execute()
            GuardedStreamResult.Response(OkHttpStreamResponse(response))
        } catch (error: Throwable) {
            if (Thread.currentThread().isInterrupted && error !is java.io.InterruptedIOException) {
                GuardedStreamResult.Failure(TransportFailure.CANCELLED)
            } else {
                GuardedStreamResult.Failure(mapTransportException(error))
            }
        }
    }
}

private class OkHttpStreamResponse(private val response: Response) : GuardedStreamResponse {
    override val statusCode: Int = response.code
    override val contentType: String? = response.header("Content-Type")
    override val locationHeader: String? = response.header("Location")
    override val contentRange: String? = response.header("Content-Range")
    override val contentLength: Long? =
        response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: response.body?.contentLength()?.takeIf { it >= 0L }

    override val bodyStream: InputStream by lazy {
        response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
    }

    override fun close() {
        runCatching { response.close() }
    }
}

private fun buildRequest(request: ApprovedHttpsRequest): Request {
    val builder = Request.Builder().url(request.link.canonicalUrl())
    for ((name, value) in request.headers.asMap()) {
        builder.header(name, value)
    }
    if (request.method == PinHttpMethod.HEAD) builder.head() else builder.get()
    return builder.build()
}

private fun elapsedMillis(startNanos: Long, endNanos: Long): Long =
    ((endNanos - startNanos) / 1_000_000L).coerceAtLeast(0L)
