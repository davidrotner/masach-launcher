package io.github.davidrotner.masach.update.download

import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.concurrent.CancellationException
import javax.net.ssl.HttpsURLConnection

/** One bounded GET request (without redirects; redirect policy is enforced by the client). */
data class UpdateHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
)

interface UpdateHttpResponse : Closeable {
    val statusCode: Int
    /** Null when the server omitted Content-Length or supplied no valid length. */
    val contentLength: Long?
    val location: String?
    fun bodyStream(): InputStream
}

/** Injected HTTP transport. Implementations must not add credentials or follow redirects. */
interface UpdateHttpTransport {
    @Throws(IOException::class)
    fun execute(
        request: UpdateHttpRequest,
        cancellation: UpdateCancellation,
    ): UpdateHttpResponse
}

internal class UpdateOperationCancelledException : CancellationException("Update operation cancelled")

/** Cancellation-aware retry backoff. Returns false when cancelled before the delay ends. */
fun interface UpdateSleeper {
    fun sleep(millis: Long, cancellation: UpdateCancellation): Boolean

    companion object {
        val DEFAULT = UpdateSleeper { millis, cancellation ->
            if (cancellation.isCancelled()) {
                false
            } else {
                var remaining = millis
                var cancelled = false
                while (remaining > 0L) {
                    if (cancellation.isCancelled()) {
                        cancelled = true
                        break
                    }
                    val chunk = minOf(remaining, 50L)
                    try {
                        Thread.sleep(chunk)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        cancelled = true
                        break
                    }
                    remaining -= chunk
                }
                !cancelled && !cancellation.isCancelled()
            }
        }
    }
}

/**
 * Default Android/JVM transport using HttpsURLConnection with platform TLS.
 *
 * Redirects are disabled here; the client validates every Location before
 * issuing the next request. No authenticator, cookie store or auth header is
 * installed, and caching is disabled.
 */
class UrlConnectionUpdateTransport : UpdateHttpTransport {
    override fun execute(
        request: UpdateHttpRequest,
        cancellation: UpdateCancellation,
    ): UpdateHttpResponse {
        if (cancellation.isCancelled()) throw UpdateOperationCancelledException()
        val uri = try {
            URI(request.url)
        } catch (_: Exception) {
            throw IOException("Malformed update URL")
        }
        if (!"https".equals(uri.scheme, ignoreCase = true) ||
            uri.host.isNullOrEmpty() ||
            uri.userInfo != null
        ) {
            throw IOException("Update URL must be HTTPS without user info")
        }
        for (name in request.headers.keys) {
            if (name.equals("Authorization", ignoreCase = true) ||
                name.equals("Proxy-Authorization", ignoreCase = true) ||
                name.equals("Cookie", ignoreCase = true)
            ) {
                throw IllegalArgumentException("Credential headers are not supported by the update client")
            }
        }

        val connection = (URL(request.url).openConnection() as? HttpsURLConnection)
            ?: throw IOException("HTTPS connection required")
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.requestMethod = "GET"
        connection.connectTimeout = request.connectTimeoutMs
        connection.readTimeout = request.readTimeoutMs
        connection.setRequestProperty("Accept-Encoding", "identity")
        for ((name, value) in request.headers) {
            connection.setRequestProperty(name, value)
        }

        try {
            if (cancellation.isCancelled()) throw UpdateOperationCancelledException()
            val statusCode = connection.responseCode
            if (cancellation.isCancelled()) throw UpdateOperationCancelledException()
            val rawLength = connection.getHeaderField("Content-Length")
            val contentLength = when {
                rawLength == null -> null
                rawLength.trim().isEmpty() -> null
                rawLength.trim().all { it in '0'..'9' } -> rawLength.trim().toLongOrNull()
                else -> throw IOException("Invalid Content-Length")
            }
            val location = connection.getHeaderField("Location")
            return object : UpdateHttpResponse {
                private var stream: InputStream? = null
                private var closed = false

                override val statusCode: Int = statusCode
                override val contentLength: Long? = contentLength
                override val location: String? = location

                override fun bodyStream(): InputStream {
                    val existing = stream
                    if (existing != null) return existing
                    if (closed) throw IOException("Response is closed")
                    val opened = if (statusCode in 200..299) {
                        connection.inputStream
                    } else {
                        ByteArrayInputStream(ByteArray(0))
                    }
                    stream = opened
                    return opened
                }

                override fun close() {
                    if (closed) return
                    closed = true
                    val opened = stream
                    if (opened != null) {
                        try {
                            opened.close()
                        } catch (_: Exception) {
                            // Best effort close; the connection is disconnected below.
                        }
                    }
                    try {
                        connection.disconnect()
                    } catch (_: Exception) {
                        // Best effort cleanup.
                    }
                }
            }
        } catch (e: Throwable) {
            try {
                connection.disconnect()
            } catch (_: Exception) {
                // Best effort cleanup.
            }
            throw e
        }
    }
}

internal fun isTimeoutException(error: IOException): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 8) {
        if (current is SocketTimeoutException) return true
        current = current.cause
        depth++
    }
    return false
}
