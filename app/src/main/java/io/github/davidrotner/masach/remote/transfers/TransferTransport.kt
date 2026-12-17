package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.hubLanDns
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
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

/** Exact hub content endpoint derived only from the paired origin. */
class TransferContentEndpoint private constructor(
    val url: String,
    val host: String,
    val port: Int,
    val transferId: String,
) {
    override fun toString(): String =
        "TransferContentEndpoint(pairedOrigin,transferId=$transferId)"

    fun sameTarget(other: TransferContentEndpoint): Boolean =
        url == other.url && host == other.host && port == other.port && transferId == other.transferId

    companion object {
        fun fromBinding(binding: TransferReceiverBinding, transferId: String): TransferContentEndpoint {
            require(TransferContract.isOpaqueId(transferId)) { "invalid_transfer_id" }
            val origin = binding.serverOrigin
            val host = origin.host
            val port = origin.port
            val base = canonicalPairedBase(binding)
            val url = "$base/v1/transfers/$transferId/content"
            return TransferContentEndpoint(url, host, port, transferId)
        }

        fun fromIdentity(identity: TvClientIdentity, transferId: String): TransferContentEndpoint =
            fromBinding(TransferReceiverBinding.fromIdentity(identity), transferId)
    }
}

internal fun canonicalPairedBase(binding: TransferReceiverBinding): String {
    val origin = binding.serverOrigin
    val host = origin.host
    val port = origin.port
    val expectedBase = if (port == 443) "https://$host" else "https://$host:$port"
    require(origin.baseUrl == expectedBase) { "origin_not_canonical" }
    return expectedBase
}

/**
 * Cancel signal for a blocking fetch. Transport implementations register the
 * underlying call/stream cancellation; receiver stop invokes [cancel].
 */
class TransferCancelSignal {
    private val lock = Any()
    private var cancelled = false
    private val listeners = ArrayList<() -> Unit>()

    val isCancelled: Boolean
        get() = synchronized(lock) { cancelled }

    fun cancel() {
        val snapshot: List<() -> Unit>
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            snapshot = listeners.toList()
            listeners.clear()
        }
        for (listener in snapshot) {
            runCatching { listener() }
        }
    }

    fun register(listener: () -> Unit): AutoCloseable {
        val runNow: Boolean
        synchronized(lock) {
            if (cancelled) {
                runNow = true
            } else {
                runNow = false
                listeners.add(listener)
            }
        }
        if (runNow) runCatching { listener() }
        return AutoCloseable {
            synchronized(lock) { listeners.remove(listener) }
        }
    }
}

data class TransferContentRequest(
    val transferId: String,
    val endpoint: TransferContentEndpoint,
    val cancelSignal: TransferCancelSignal = TransferCancelSignal(),
)

interface TransferContentResponse : AutoCloseable {
    val statusCode: Int
    val contentType: String?
    val contentLength: Long?
    val contentEncoding: String?
    val location: String?
    val bodyStream: InputStream
}

enum class TransferTransportFailure {
    TLS_VERIFICATION_FAILED,
    NETWORK_UNAVAILABLE,
    TIMEOUT,
    CANCELLED,
    ENDPOINT_REJECTED,
    IDENTITY_INVALID,
}

sealed interface TransferContentOpenResult {
    data class Opened(val response: TransferContentResponse) : TransferContentOpenResult
    data class Failed(val failure: TransferTransportFailure) : TransferContentOpenResult
}

interface TransferContentTransport {
    fun openContent(request: TransferContentRequest): TransferContentOpenResult
}

/**
 * Production mTLS content transport bound to one verified [TvClientIdentity].
 *
 * It can only request the exact paired hub origin `/v1/transfers/{id}/content`,
 * uses the TV client certificate from the identity with the platform trust
 * store and strict default hostname verification, disables redirects, proxy,
 * cookies, cache and retries, and refuses requests for any other endpoint or
 * after the client certificate validity window has ended.
 */
class OkHttpTransferContentTransport internal constructor(
    private val identity: TvClientIdentity,
    private val clock: Clock,
    private val clientProvider: () -> OkHttpClient,
) : TransferContentTransport {
    constructor(
        identity: TvClientIdentity,
        clock: Clock = Clock.systemUTC(),
    ) : this(
        identity = identity,
        clock = clock,
        clientProvider = { buildTransferMtlsClient(identity, platformTrustManager()) },
    )

    private val client: OkHttpClient by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { clientProvider() }

    internal fun httpClientForTest(): OkHttpClient = client

    override fun openContent(request: TransferContentRequest): TransferContentOpenResult {
        val now = Instant.now(clock)
        if (now.isBefore(identity.notBefore) || !now.isBefore(identity.notAfter)) {
            return TransferContentOpenResult.Failed(TransferTransportFailure.IDENTITY_INVALID)
        }
        val expected = try {
            TransferContentEndpoint.fromIdentity(identity, request.transferId)
        } catch (_: Exception) {
            return TransferContentOpenResult.Failed(TransferTransportFailure.ENDPOINT_REJECTED)
        }
        if (!request.endpoint.sameTarget(expected)) {
            return TransferContentOpenResult.Failed(TransferTransportFailure.ENDPOINT_REJECTED)
        }
        if (request.cancelSignal.isCancelled) {
            return TransferContentOpenResult.Failed(TransferTransportFailure.CANCELLED)
        }
        val call = try {
            client.newCall(buildTransferContentRequest(expected))
        } catch (_: Exception) {
            return TransferContentOpenResult.Failed(TransferTransportFailure.ENDPOINT_REJECTED)
        }
        val registration = request.cancelSignal.register { call.cancel() }
        return try {
            val response = call.execute()
            TransferContentOpenResult.Opened(OkHttpTransferContentResponse(response, registration))
        } catch (error: Throwable) {
            runCatching { registration.close() }
            TransferContentOpenResult.Failed(mapTransferTransportFailure(error, request.cancelSignal))
        }
    }
}

internal fun buildTransferContentRequest(endpoint: TransferContentEndpoint): Request =
    Request.Builder()
        .url(endpoint.url)
        .get()
        .header("Accept", "application/octet-stream")
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-store")
        .build()

private class OkHttpTransferContentResponse(
    private val response: Response,
    private val registration: AutoCloseable,
) : TransferContentResponse {
    private var closed = false

    override val statusCode: Int = response.code
    override val contentType: String? = response.header("Content-Type")
    override val contentEncoding: String? = response.header("Content-Encoding")
    override val location: String? = response.header("Location")
    override val contentLength: Long? =
        response.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0L }
            ?: response.body?.contentLength()?.takeIf { it >= 0L }

    override val bodyStream: InputStream by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        response.body?.byteStream() ?: ByteArrayInputStream(ByteArray(0))
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { response.close() }
        runCatching { registration.close() }
    }
}

internal fun platformTrustManager(): X509TrustManager {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        ?: error("platform_trust_manager_missing")
}

internal fun buildTransferMtlsClient(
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
        .callTimeout(60_000L, TimeUnit.MILLISECONDS)
        .build()
}

internal fun mapTransferTransportFailure(
    error: Throwable,
    cancelSignal: TransferCancelSignal? = null,
): TransferTransportFailure {
    if (cancelSignal?.isCancelled == true) return TransferTransportFailure.CANCELLED
    val cancelled = error is IOException &&
        (error.message?.contains("cancel", ignoreCase = true) == true ||
            error is java.io.InterruptedIOException && error !is SocketTimeoutException)
    if (cancelled) return TransferTransportFailure.CANCELLED
    var current: Throwable? = error
    val seen = HashSet<Throwable>()
    while (current != null && seen.add(current)) {
        if (current is SSLPeerUnverifiedException ||
            current is SSLException ||
            current is CertificateException ||
            current is GeneralSecurityException
        ) {
            return TransferTransportFailure.TLS_VERIFICATION_FAILED
        }
        if (current is SocketTimeoutException) return TransferTransportFailure.TIMEOUT
        if (current is UnknownHostException) return TransferTransportFailure.NETWORK_UNAVAILABLE
        current = current.cause
    }
    return TransferTransportFailure.NETWORK_UNAVAILABLE
}
