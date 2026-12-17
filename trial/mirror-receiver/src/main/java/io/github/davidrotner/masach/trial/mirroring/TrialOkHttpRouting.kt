package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingRequest
import io.github.davidrotner.masach.remote.pairing.PairingResponse
import io.github.davidrotner.masach.remote.pairing.PairingTransport
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/**
 * Shared strict OkHttp routing for every trial network client:
 * TV bootstrap, owner-phone pairing enrollment, session/signaling requests and
 * probes. All of them keep the verified URL hostname (SNI + hostname
 * verification), normal platform trust, optional TV mTLS client credential,
 * no proxy, no redirect following, no cache and no cookies.
 */
internal object TrialOkHttpRouting {
    private const val MAX_PAIRING_RESPONSE_BYTES = 1_048_576

    fun routeApplies(origin: ServerOrigin, route: TrialLanRoute?): Boolean =
        route != null && route.matches(origin.host, origin.port)

    fun baseClientBuilder(
        origin: ServerOrigin,
        route: TrialLanRoute?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
    ): OkHttpClient.Builder {
        val builder = OkHttpClient.Builder()
            .connectTimeout(connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
        if (routeApplies(origin, route)) {
            builder.dns(TrialLanRouteDns(route!!))
        }
        return builder
    }

    fun pairingClient(
        origin: ServerOrigin,
        config: PairingConfig,
        keyManager: X509KeyManager?,
        route: TrialLanRoute?,
    ): OkHttpClient {
        val builder = baseClientBuilder(origin, route, config.connectTimeoutMs, config.readTimeoutMs)
        if (keyManager != null) {
            val context = SSLContext.getInstance("TLS")
            context.init(arrayOf<KeyManager>(keyManager), null, null)
            builder.sslSocketFactory(context.socketFactory, platformTrustManager())
        }
        return builder.build()
    }

    fun mtlsClient(
        origin: ServerOrigin,
        sslContext: SSLContext,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        route: TrialLanRoute?,
    ): OkHttpClient {
        val builder = baseClientBuilder(origin, route, connectTimeoutMs, readTimeoutMs)
        builder.sslSocketFactory(sslContext.socketFactory, platformTrustManager())
        return builder.build()
    }

    private fun platformTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val managers: Array<TrustManager> = factory.trustManagers
        return managers.filterIsInstance<X509TrustManager>().firstOrNull()
            ?: throw IllegalStateException("platform trust manager unavailable")
    }

    internal fun executePairingRequest(
        client: OkHttpClient,
        origin: ServerOrigin,
        request: PairingRequest,
    ): PairingResponse {
        if (request.method != "GET" && request.method != "POST") {
            throw IllegalArgumentException("method")
        }
        if (request.headers.keys.any { it.equals("Host", true) || it.equals("Origin", true) }) {
            throw IllegalArgumentException("managed_header")
        }
        val url = try {
            origin.url(request.path).toString().toHttpUrlOrNull()
        } catch (error: IllegalArgumentException) {
            throw error
        } catch (_: Throwable) {
            null
        } ?: throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)

        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        for ((name, value) in request.headers) {
            builder.header(name, value)
        }
        val requestBody = when {
            request.body != null -> request.body.toRequestBody("application/json; charset=utf-8".toMediaType())
            request.method == "POST" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        builder.method(request.method, requestBody)

        return try {
            client.newCall(builder.build()).execute().use { response ->
                val headers = LinkedHashMap<String, List<String>>()
                for ((name, values) in response.headers.toMultimap()) {
                    headers[name] = values
                }
                val stream = response.body?.byteStream()
                val body = stream?.use { readBoundedPairingBytes(it) }
                PairingResponse(response.code, headers, body)
            }
        } catch (error: PairingException) {
            throw error
        } catch (_: SSLException) {
            throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
        } catch (_: GeneralSecurityException) {
            throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
        } catch (_: IOException) {
            throw PairingException(PairingFailureReason.NETWORK_UNAVAILABLE)
        } catch (_: SecurityException) {
            throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
        } catch (_: IllegalArgumentException) {
            throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
        }
    }

    private fun readBoundedPairingBytes(input: java.io.InputStream): String? {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > MAX_PAIRING_RESPONSE_BYTES) {
                throw PairingException(PairingFailureReason.INVALID_RESPONSE)
            }
            output.write(buffer, 0, read)
        }
        return output.toString(Charsets.UTF_8.name())
    }
}

/**
 * Trial-specific pairing transport using strict OkHttp routing. It preserves
 * the existing HTTPS/mTLS origin policy and response handling without touching
 * the shared main-app [io.github.davidrotner.masach.remote.pairing.HttpsPairingTransport].
 */
class TrialPairingTransport(
    private val origin: ServerOrigin,
    private val config: PairingConfig = PairingConfig(),
    private val keyManager: X509KeyManager? = null,
    route: TrialLanRoute? = TrialLanRoute.fromBuildConfig(),
) : PairingTransport {
    private val plainClient: OkHttpClient =
        TrialOkHttpRouting.pairingClient(origin, config, keyManager = null, route = route)
    private val mtlsClient: OkHttpClient? = keyManager?.let {
        TrialOkHttpRouting.pairingClient(origin, config, keyManager = it, route = route)
    }

    override fun execute(request: PairingRequest): PairingResponse {
        if (request.requiresMtls && mtlsClient == null) {
            throw PairingException(PairingFailureReason.PAIRING_MISSING)
        }
        val client = if (request.requiresMtls) mtlsClient!! else plainClient
        return TrialOkHttpRouting.executePairingRequest(client, origin, request)
    }
}
