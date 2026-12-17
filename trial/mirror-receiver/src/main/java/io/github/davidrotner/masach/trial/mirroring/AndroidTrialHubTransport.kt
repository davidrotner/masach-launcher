package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.GeneralSecurityException
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException

/**
 * Fail-closed HTTPS/mTLS transport for the trial receiver. The origin is the
 * verified hostname persisted by the pairing repository, and the OkHttp client
 * uses the paired AndroidKeyStore client certificate via
 * TvClientIdentity.createMtlsSslContext(). Platform trust and hostname
 * verification remain active. There are no redirects, proxies, caches,
 * cookies, retries or custom trust/hostname overrides. When the opt-in LAN
 * route matches the exact origin host and fixed port 8454, only DNS resolution
 * is redirected to the configured RFC1918 address; the URL/SNI hostname stays
 * unchanged.
 */
class AndroidTrialHubTransport(
    private val origin: ServerOrigin,
    private val sslContext: SSLContext,
    connectTimeoutMs: Int = 10_000,
    readTimeoutMs: Int = 15_000,
    route: TrialLanRoute? = TrialLanRoute.fromBuildConfig(),
) : TrialHttpTransport {
    internal val client: OkHttpClient =
        TrialOkHttpRouting.mtlsClient(origin, sslContext, connectTimeoutMs, readTimeoutMs, route)

    override fun execute(request: TrialHttpRequest): ByteArray {
        if (request.method != "GET" && request.method != "POST") {
            throw TrialTransportException(TrialTransportFailure.UNAVAILABLE)
        }
        val url = try {
            origin.url(request.path).toString().toHttpUrlOrNull()
        } catch (_: Throwable) {
            null
        } ?: throw TrialTransportException(TrialTransportFailure.UNAVAILABLE)

        val requestBody = request.body
        if (requestBody != null && requestBody.size > MAX_TRIAL_SIGNALING_JSON_BYTES) {
            throw TrialTransportException(TrialTransportFailure.UNEXPECTED_RESPONSE)
        }
        val builder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Connection", "close")
        val body = when {
            requestBody != null -> {
                val mediaType = (request.contentType ?: "application/json").toMediaTypeOrNull()
                    ?: throw TrialTransportException(TrialTransportFailure.UNAVAILABLE)
                requestBody.toRequestBody(mediaType)
            }
            request.method == "POST" -> ByteArray(0).toRequestBody(null)
            else -> null
        }
        builder.method(request.method, body)
        try {
            client.newCall(builder.build()).execute().use { response ->
                val code = response.code
                if (code in 300..399) {
                    throw TrialTransportException(TrialTransportFailure.REDIRECT, code)
                }
                if (code !in 200..299) {
                    throw TrialTransportException(TrialTransportFailure.HTTP, code)
                }
                val contentType = (response.header("Content-Type") ?: "")
                    .substringBefore(';').trim().lowercase()
                if (contentType != "application/json") {
                    throw TrialTransportException(TrialTransportFailure.UNEXPECTED_RESPONSE)
                }
                val stream = response.body?.byteStream()
                if (stream == null) return ByteArray(0)
                return stream.use { input ->
                    readBoundedBytes(input, request.maxResponseBytes)
                } ?: throw TrialTransportException(TrialTransportFailure.RESPONSE_TOO_LARGE)
            }
        } catch (error: TrialTransportException) {
            throw error
        } catch (_: SSLException) {
            throw TrialTransportException(TrialTransportFailure.TLS)
        } catch (_: GeneralSecurityException) {
            throw TrialTransportException(TrialTransportFailure.TLS)
        } catch (_: IOException) {
            throw TrialTransportException(TrialTransportFailure.NETWORK)
        } catch (_: Throwable) {
            throw TrialTransportException(TrialTransportFailure.UNAVAILABLE)
        }
    }
}

object TrialMtlsClientFactory {
    /** Real TrialHubClient over the paired identity's verified-host mTLS context. */
    fun create(
        identity: TvClientIdentity,
        config: PairingConfig,
        route: TrialLanRoute? = TrialLanRoute.fromBuildConfig(),
    ): TrialHubClient {
        val sslContext = identity.createMtlsSslContext()
        return TrialHubClient(
            AndroidTrialHubTransport(
                identity.serverOrigin,
                sslContext,
                config.connectTimeoutMs,
                config.readTimeoutMs,
                route,
            ),
        )
    }
}
