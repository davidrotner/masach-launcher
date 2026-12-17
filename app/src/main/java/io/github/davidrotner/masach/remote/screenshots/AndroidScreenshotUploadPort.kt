package io.github.davidrotner.masach.remote.screenshots

import io.github.davidrotner.masach.remote.pairing.HubLanRoute
import io.github.davidrotner.masach.remote.pairing.HubLanRouteDns
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import okhttp3.Authenticator
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.security.KeyStore
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Paired mTLS one-shot screenshot upload (`POST /v1/tv/screenshots/{requestId}`).
 * Uses only the paired TvClientIdentity key manager (platform trust + OkHttp's
 * strict default hostname verifier), no redirects/retries/cache/disk/logs/
 * storage permissions. Cancellation between chunks or during response cancels
 * the active call.
 */
internal class AndroidScreenshotUploadPort(
    private val identityProvider: () -> TvClientIdentity?,
    private val executor: Executor,
    private val clock: Clock = Clock.systemUTC(),
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 15_000,
) : ScreenshotUploadPort {
    private val cancelled = ConcurrentHashMap.newKeySet<Long>()
    private val active = ConcurrentHashMap<Long, AtomicReference<Call>>()

    override fun upload(
        job: ScreenshotUploadJob,
        isCancelled: () -> Boolean,
        onResult: (Long, ScreenshotUploadOutcome) -> Unit,
    ) {
        try {
            executor.execute {
                val outcome = perform(job, isCancelled)
                onResult(job.token, outcome)
            }
        } catch (_: RuntimeException) {
            onResult(job.token, ScreenshotUploadOutcome.Failed())
        }
    }

    override fun cancel(token: Long) {
        cancelled.add(token)
        active.remove(token)?.let { reference ->
            runCatching { reference.get()?.cancel() }
        }
    }

    private fun perform(
        job: ScreenshotUploadJob,
        isCancelled: () -> Boolean,
    ): ScreenshotUploadOutcome {
        fun cancelled(): Boolean = cancelled.contains(job.token) || isCancelled()
        if (cancelled()) return ScreenshotUploadOutcome.Failed()
        val identity = try {
            identityProvider()
        } catch (_: RuntimeException) {
            null
        } ?: return ScreenshotUploadOutcome.Failed()
        val now = Instant.now(clock)
        if (now.isBefore(identity.notBefore) || !now.isBefore(identity.notAfter)) {
            return ScreenshotUploadOutcome.Failed()
        }
        val url: String = try {
            identity.serverOrigin.url(ScreenshotContract.uploadPath(job.requestId)).toString()
        } catch (_: RuntimeException) {
            return ScreenshotUploadOutcome.Failed()
        }
        val client = try {
            buildUploadClient(identity)
        } catch (_: Throwable) {
            return ScreenshotUploadOutcome.Failed()
        }
        val body = object : RequestBody() {
            override fun contentType() = "application/json; charset=utf-8".toMediaType()
            override fun contentLength(): Long = job.body.size.toLong()
            override fun writeTo(sink: BufferedSink) {
                var offset = 0
                while (offset < job.body.size) {
                    if (cancelled()) throw IOException("cancelled")
                    val count = minOf(CHUNK_BYTES, job.body.size - offset)
                    sink.write(job.body, offset, count)
                    offset += count
                }
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .post(body)
            .build()
        val call = client.newCall(request)
        val reference = AtomicReference(call)
        active[job.token] = reference
        try {
            if (cancelled()) {
                call.cancel()
                return ScreenshotUploadOutcome.Failed()
            }
            call.execute().use { response ->
                if (cancelled()) return ScreenshotUploadOutcome.Failed()
                val status = response.code
                val responseBytes = response.body?.byteStream()?.use { readBounded(it) }
                val responseText = responseBytes?.toString(Charsets.UTF_8)
                responseBytes?.fill(0)
                if (status != 200 || cancelled()) return ScreenshotUploadOutcome.Failed()
                val cache = response.header("Cache-Control").orEmpty()
                if (cache.split(',').none { it.trim().equals("no-store", ignoreCase = true) }) {
                    return ScreenshotUploadOutcome.Failed()
                }
                if (responseText == null || !validReadyResponse(responseText, identity, job.requestId)) {
                    return ScreenshotUploadOutcome.Failed()
                }
                return ScreenshotUploadOutcome.Sent
            }
        } catch (_: Throwable) {
            return ScreenshotUploadOutcome.Failed()
        } finally {
            active.remove(job.token, reference)
            cancelled.remove(job.token)
            runCatching { call.cancel() }
        }
    }

    private fun buildUploadClient(identity: TvClientIdentity): OkHttpClient {
        val trustManager = platformTrustManager()
        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(
            arrayOf<KeyManager>(identity.keyManager),
            arrayOf<TrustManager>(trustManager),
            null,
        )
        val route = HubLanRoute.default?.takeIf {
            it.matches(identity.serverOrigin.host, identity.serverOrigin.port)
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, trustManager)
            .dns(HubLanRouteDns(route))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .proxy(Proxy.NO_PROXY)
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(0L, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: error("platform_trust_manager_missing")
    }

    private fun validReadyResponse(text: String, identity: TvClientIdentity, requestId: String): Boolean {
        return try {
            val root = PairingJson.objectValue(text)
            val protocol = (root["protocolVersion"] as? JsonValue.Str)?.value
            val device = (root["deviceId"] as? JsonValue.Str)?.value
            val request = (root["requestId"] as? JsonValue.Str)?.value
            val status = (root["status"] as? JsonValue.Str)?.value
            protocol == ScreenshotContract.PROTOCOL_VERSION &&
                device == identity.deviceId &&
                request == requestId &&
                status == "ready" &&
                root.keys.all { it in setOf("protocolVersion", "deviceId", "requestId", "status") }
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun readBounded(stream: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(1024)
        var total = 0
        try {
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_RESPONSE_BYTES) throw IllegalStateException("response_too_large")
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        } finally {
            buffer.fill(0)
            runCatching { out.reset() }
        }
    }

    private companion object {
        const val CHUNK_BYTES = 8_192
        const val MAX_RESPONSE_BYTES = 4_096
    }
}
