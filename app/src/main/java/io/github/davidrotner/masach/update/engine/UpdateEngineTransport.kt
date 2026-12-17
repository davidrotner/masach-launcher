package io.github.davidrotner.masach.update.engine

import io.github.davidrotner.masach.update.download.UpdateCancellation
import io.github.davidrotner.masach.update.download.UpdateHttpRequest
import io.github.davidrotner.masach.update.download.UpdateHttpResponse
import io.github.davidrotner.masach.update.download.UpdateHttpTransport
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

internal class ProgressSession(
    val initialUrl: String,
    val totalBytes: Long,
    private val onProgress: (Long, Long) -> Unit,
) {
    private val bytes = AtomicLong(0L)

    fun reset() {
        bytes.set(0L)
    }

    fun add(count: Int) {
        if (count <= 0) return
        val total = bytes.addAndGet(count.toLong())
        if (total < 0L) return
        onProgress(minOf(total, totalBytes), totalBytes)
    }
}

/**
 * Transport decorator used by the engine with the existing download client.
 *
 * The download module currently exposes no byte-progress callback. While the
 * engine runs its own APK download (single-flight) this wrapper counts APK
 * response body bytes for progress state/events. It never changes request or
 * response bytes and adds no headers. The check path uses the original signed
 * bytes returned by [io.github.davidrotner.masach.update.download.UpdateCheckResult]
 * directly, so no response capture is needed.
 */
internal class EngineTransport(
    private val delegate: UpdateHttpTransport,
) : UpdateHttpTransport {
    @Volatile
    private var progress: ProgressSession? = null

    fun beginProgress(session: ProgressSession) {
        progress = session
    }

    fun endProgress(session: ProgressSession) {
        if (progress === session) progress = null
    }

    override fun execute(
        request: UpdateHttpRequest,
        cancellation: UpdateCancellation,
    ): UpdateHttpResponse {
        val progressSession = progress
        if (progressSession != null && request.url == progressSession.initialUrl) {
            progressSession.reset()
        }
        val response = delegate.execute(request, cancellation)
        if (progressSession == null || response.statusCode != 200) return response
        return ObservedResponse(response, progressSession)
    }

    private class ObservedResponse(
        private val delegate: UpdateHttpResponse,
        private val progressSession: ProgressSession,
    ) : UpdateHttpResponse {
        private var wrapped: InputStream? = null

        override val statusCode: Int get() = delegate.statusCode
        override val contentLength: Long? get() = delegate.contentLength
        override val location: String? get() = delegate.location

        override fun bodyStream(): InputStream {
            val existing = wrapped
            if (existing != null) return existing
            val stream = CountingInputStream(delegate.bodyStream()) { count ->
                progressSession.add(count)
            }
            wrapped = stream
            return stream
        }

        override fun close() {
            try {
                wrapped?.close()
            } catch (_: Exception) {
                // Best effort close; the delegate connection is closed below.
            }
            delegate.close()
        }
    }

    private class CountingInputStream(
        private val delegate: InputStream,
        private val onCount: (Int) -> Unit,
    ) : InputStream() {
        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0) onCount(1)
            return value
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            val count = delegate.read(bytes, offset, length)
            if (count > 0) onCount(count)
            return count
        }

        override fun available(): Int = delegate.available()

        override fun close() = delegate.close()
    }
}
