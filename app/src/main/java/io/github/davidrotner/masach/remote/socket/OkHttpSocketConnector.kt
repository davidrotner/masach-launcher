package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.hubLanDns
import java.io.IOException
import java.net.Proxy
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

/** Exact WebSocket endpoint derived from the paired owner-controlled origin. */
data class SocketEndpoint(
    val url: String,
    val host: String,
    val port: Int,
    val path: String,
) {
    override fun toString(): String = "SocketEndpoint(host=$host, port=$port, path=$path)"
}

/**
 * Builds the only endpoint the TV may connect to: the exact paired HTTPS
 * origin, upgraded to WSS on `/v1/tv`, with no path/query/userinfo ambiguity.
 */
fun pairedSocketEndpoint(origin: ServerOrigin): SocketEndpoint {
    val host = origin.host
    val port = origin.port
    val path = SocketContract.TV_PATH
    val expectedBase = if (port == 443) "https://$host" else "https://$host:$port"
    require(origin.baseUrl == expectedBase) { "origin_not_canonical" }
    val url = if (port == 443) "wss://$host$path" else "wss://$host:$port$path"
    return SocketEndpoint(url = url, host = host, port = port, path = path)
}

data class SocketTimeouts(
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 15_000,
    val writeTimeoutMs: Int = 15_000,
) {
    init {
        require(connectTimeoutMs in 1..30_000) { "connectTimeoutMs" }
        require(readTimeoutMs in 1..30_000) { "readTimeoutMs" }
        require(writeTimeoutMs in 1..30_000) { "writeTimeoutMs" }
    }
}

interface SocketConnection {
    fun send(text: String): Boolean
    fun close(code: Int, reason: String)
    fun cancel()
}

interface SocketConnectionListener {
    fun onOpen(connection: SocketConnection)
    fun onText(connection: SocketConnection, text: String)
    fun onBinary(connection: SocketConnection, size: Int)
    fun onClosing(connection: SocketConnection, code: Int, reason: String)
    fun onClosed(connection: SocketConnection, code: Int, reason: String)
    fun onFailure(connection: SocketConnection, failure: SocketTransportFailure)
}

interface SocketConnector {
    fun connect(endpoint: SocketEndpoint, listener: SocketConnectionListener): SocketConnection
}

/**
 * Production OkHttp 4.12.1 adapter for the outbound TV WebSocket.
 *
 * TLS uses the paired client [TvClientIdentity.keyManager] plus the platform
 * [TrustManagerFactory] trust store (never trust-all). Hostname verification is
 * left to OkHttp's strict default verifier for the original paired host; no
 * verifier is overridden. Redirects, SSL redirects, proxy fallback, cookies,
 * cache, retries and WebSocket ping-as-heartbeat are all disabled.
 */
class OkHttpSocketConnector internal constructor(
    private val identity: TvClientIdentity,
    private val expectedEndpoint: SocketEndpoint,
    private val client: OkHttpClient,
) : SocketConnector {

    constructor(
        identity: TvClientIdentity,
        timeouts: SocketTimeouts = SocketTimeouts(),
    ) : this(
        identity,
        pairedSocketEndpoint(identity.serverOrigin),
        buildClient(identity, platformTrustManager(), null, timeouts),
    )

    constructor(identity: TvClientIdentity, config: TvSocketConfig) : this(
        identity,
        SocketTimeouts(config.connectTimeoutMs, config.readTimeoutMs, config.writeTimeoutMs),
    )

    internal constructor(
        identity: TvClientIdentity,
        trustManager: X509TrustManager,
        dns: Dns?,
        timeouts: SocketTimeouts = SocketTimeouts(),
    ) : this(
        identity,
        pairedSocketEndpoint(identity.serverOrigin),
        buildClient(identity, trustManager, dns, timeouts),
    )

    internal fun httpClientForTest(): OkHttpClient = client

    internal fun expectedEndpointForTest(): SocketEndpoint = expectedEndpoint

    override fun connect(
        endpoint: SocketEndpoint,
        listener: SocketConnectionListener,
    ): SocketConnection {
        if (endpoint != expectedEndpoint) {
            val rejected = FailedConnection()
            listener.onFailure(rejected, SocketTransportFailure(SocketTransportFailureKind.ENDPOINT_REJECTED))
            return rejected
        }
        val request = try {
            Request.Builder()
                .url(endpoint.url)
                .header("Cache-Control", "no-store")
                .build()
        } catch (_: RuntimeException) {
            val failed = FailedConnection()
            listener.onFailure(failed, SocketTransportFailure(SocketTransportFailureKind.ENDPOINT_REJECTED))
            return failed
        }
        val bridge = Bridge(listener)
        return try {
            val webSocket = client.newWebSocket(request, bridge)
            bridge.bind(webSocket)
        } catch (error: RuntimeException) {
            val failed = FailedConnection()
            listener.onFailure(failed, mapFailure(error, null))
            failed
        }
    }

    private class Bridge(private val listener: SocketConnectionListener) : WebSocketListener() {
        private val lock = Any()
        private var connection: OkHttpConnection? = null

        fun bind(webSocket: WebSocket): SocketConnection = synchronized(lock) {
            connection ?: OkHttpConnection(webSocket).also { connection = it }
        }

        private fun connectionFor(webSocket: WebSocket): OkHttpConnection = synchronized(lock) {
            connection ?: OkHttpConnection(webSocket).also { connection = it }
        }

        override fun onOpen(webSocket: WebSocket, response: Response) {
            listener.onOpen(connectionFor(webSocket))
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            listener.onText(connectionFor(webSocket), text)
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            listener.onBinary(connectionFor(webSocket), bytes.size)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            listener.onClosing(connectionFor(webSocket), code, reason)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            listener.onClosed(connectionFor(webSocket), code, reason)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            listener.onFailure(connectionFor(webSocket), mapFailure(t, response))
        }
    }

    private class OkHttpConnection(private val webSocket: WebSocket) : SocketConnection {
        @Volatile
        private var closed = false

        override fun send(text: String): Boolean {
            if (closed) return false
            return try {
                val accepted = webSocket.send(text)
                if (!accepted) closed = true
                accepted
            } catch (_: RuntimeException) {
                false
            }
        }

        override fun close(code: Int, reason: String) {
            if (closed) return
            closed = true
            try {
                webSocket.close(code, reason.take(120))
            } catch (_: RuntimeException) {
                // Already closed/cancelled.
            }
        }

        override fun cancel() {
            closed = true
            try {
                webSocket.cancel()
            } catch (_: RuntimeException) {
                // Already closed/cancelled.
            }
        }
    }

    private class FailedConnection : SocketConnection {
        override fun send(text: String): Boolean = false
        override fun close(code: Int, reason: String) = Unit
        override fun cancel() = Unit
    }

    internal companion object {
        fun platformTrustManager(): X509TrustManager {
            val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            factory.init(null as KeyStore?)
            return factory.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
                ?: error("platform_trust_manager_missing")
        }

        fun buildClient(
            identity: TvClientIdentity,
            trustManager: X509TrustManager,
            dns: Dns?,
            timeouts: SocketTimeouts,
        ): OkHttpClient {
            val sslContext = SSLContext.getInstance("TLS")
            // client key manager from Android Keystore/identity plus explicit
            // platform trust managers; hostname verification remains OkHttp's
            // strict default for the original paired hostname.
            val keyManagers = arrayOf<KeyManager>(identity.keyManager)
            val trustManagers = arrayOf<TrustManager>(trustManager)
            sslContext.init(keyManagers, trustManagers, null)
            val builder = OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .proxy(Proxy.NO_PROXY)
                .cache(null)
                .cookieJar(CookieJar.NO_COOKIES)
                .connectTimeout(timeouts.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(timeouts.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .writeTimeout(timeouts.writeTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .pingInterval(0L, TimeUnit.MILLISECONDS)
            builder.dns(dns ?: hubLanDns())
            return builder.build()
        }

        fun mapFailure(throwable: Throwable, response: Response?): SocketTransportFailure {
            if (response != null && response.code != 101) {
                return SocketTransportFailure(
                    SocketTransportFailureKind.HTTP_UPGRADE_REJECTED,
                    response.code,
                )
            }
            var sawNetwork = false
            var tls = false
            var current: Throwable? = throwable
            val seen = HashSet<Throwable>()
            while (current != null && seen.add(current)) {
                if (current is SSLException ||
                    current is CertificateException ||
                    current is GeneralSecurityException
                ) {
                    tls = true
                }
                if (current is IOException) sawNetwork = true
                current = current.cause
            }
            val kind = when {
                tls -> SocketTransportFailureKind.TLS_VERIFICATION_FAILED
                sawNetwork -> SocketTransportFailureKind.NETWORK_UNAVAILABLE
                else -> SocketTransportFailureKind.OTHER
            }
            return SocketTransportFailure(kind)
        }
    }
}
