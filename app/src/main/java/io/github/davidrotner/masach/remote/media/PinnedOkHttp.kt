package io.github.davidrotner.masach.remote.media

import io.github.davidrotner.masach.remote.links.ApprovedHttpsRequest
import io.github.davidrotner.masach.remote.links.ApprovedIpAddress
import io.github.davidrotner.masach.remote.links.IpAddress
import io.github.davidrotner.masach.remote.links.TransportFailure
import okhttp3.Authenticator
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import javax.net.ssl.SSLPeerUnverifiedException

internal class PinMismatchException : UnknownHostException("pinned host mismatch")

/**
 * OkHttp Dns that can only ever answer with the already validated pinned
 * address set for the exact original TLS hostname. Any other hostname or an
 * empty pin set fails closed before a socket is opened.
 */
internal class PinnedDns(
    private val expectedHost: String,
    private val pinnedAddresses: List<ApprovedIpAddress>
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (hostname != expectedHost || pinnedAddresses.isEmpty()) {
            throw PinMismatchException()
        }
        return pinnedAddresses.map { approved -> inetAddressOf(approved.address) }
    }

    companion object {
        fun inetAddressOf(address: IpAddress): InetAddress = when (address) {
            is IpAddress.Ipv4 -> {
                val value = address.value
                InetAddress.getByAddress(
                    byteArrayOf(
                        ((value ushr 24) and 0xFF).toByte(),
                        ((value ushr 16) and 0xFF).toByte(),
                        ((value ushr 8) and 0xFF).toByte(),
                        (value and 0xFF).toByte()
                    )
                )
            }
            is IpAddress.Ipv6 -> {
                val bytes = ByteArray(16)
                for (index in 0 until 8) {
                    val shift = 56 - index * 8
                    bytes[index] = ((address.high ushr shift) and 0xFF).toByte()
                    bytes[index + 8] = ((address.low ushr shift) and 0xFF).toByte()
                }
                InetAddress.getByAddress(bytes)
            }
        }
    }
}

/**
 * Builds fresh one-hop OkHttp clients. Every client:
 * - pins DNS to the approved request addresses and keeps the URL host (SNI,
 *   Host header and certificate hostname verification) as the original host;
 * - uses the system trust store and OkHttp's strict default hostname verifier;
 * - disables proxies, automatic redirects, cookies, retries, caches and
 *   authentication challenges;
 * - owns a zero-idle-connection pool so connections are never reused across
 *   pins or requests.
 */
internal object PinnedOkHttpClients {
    private const val STREAM_CONNECT_TIMEOUT_MS = 10_000L
    private const val STREAM_READ_TIMEOUT_MS = 15_000L
    private const val STREAM_WRITE_TIMEOUT_MS = 10_000L

    fun bounded(request: ApprovedHttpsRequest): OkHttpClient {
        val timeout = request.timeoutMs.coerceAtLeast(1L)
        return base(request)
            .callTimeout(timeout, TimeUnit.MILLISECONDS)
            .connectTimeout(timeout, TimeUnit.MILLISECONDS)
            .readTimeout(timeout, TimeUnit.MILLISECONDS)
            .writeTimeout(timeout, TimeUnit.MILLISECONDS)
            .build()
    }

    fun streaming(request: ApprovedHttpsRequest): OkHttpClient {
        return base(request)
            .connectTimeout(STREAM_CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(STREAM_READ_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .writeTimeout(STREAM_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
    }

    private fun base(request: ApprovedHttpsRequest): OkHttpClient.Builder {
        return OkHttpClient.Builder()
            .dns(PinnedDns(request.originalTlsName, request.pinnedAddresses))
            .proxy(java.net.Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .retryOnConnectionFailure(false)
            // A fresh zero-idle pool per client guarantees no reuse across pins.
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .authenticator(Authenticator.NONE)
            .proxyAuthenticator(Authenticator.NONE)
            .cache(null)
    }
}

internal fun isConsistentPinnedRequest(request: ApprovedHttpsRequest): Boolean {
    if (request.originalTlsName != request.link.canonicalHost.tlsServerName) return false
    if (request.pinnedAddresses.isEmpty()) return false
    if (request.link.isIpLiteral) {
        val canonical = request.link.canonicalHost.canonicalName
        return request.pinnedAddresses.size == 1 &&
            request.pinnedAddresses.single().canonicalText == canonical
    }
    return true
}

internal fun mapTransportException(error: Throwable): TransportFailure {
    if (error is PinMismatchException) return TransportFailure.PIN_MISMATCH
    if (error is SocketTimeoutException) return TransportFailure.TIMEOUT
    if (error is InterruptedIOException) {
        val message = error.message?.lowercase().orEmpty()
        return if (message.contains("timeout")) TransportFailure.TIMEOUT else TransportFailure.CANCELLED
    }
    if (error is SSLPeerUnverifiedException ||
        error is SSLException ||
        error is CertificateException
    ) {
        return TransportFailure.TLS_VERIFICATION_FAILED
    }
    if (error is ConnectException) return TransportFailure.NETWORK_UNAVAILABLE
    if (error is UnknownHostException) return TransportFailure.NETWORK_UNAVAILABLE
    return TransportFailure.NETWORK_UNAVAILABLE
}
