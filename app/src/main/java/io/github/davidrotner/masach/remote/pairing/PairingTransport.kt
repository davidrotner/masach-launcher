package io.github.davidrotner.masach.remote.pairing

import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager

/** Transport request. Path is always relative to the pinned HTTPS origin. */
data class PairingRequest(
    val method: String,
    val path: String,
    val body: String? = null,
    val requiresMtls: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
)

class PairingResponse(
    val status: Int,
    private val headers: Map<String, List<String>>,
    val body: String?,
) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value?.firstOrNull()
}

interface PairingTransport {
    fun execute(request: PairingRequest): PairingResponse
}

/**
 * Owner-controlled HTTPS origin. HTTP, userinfo, queries/fragments and IP
 * literals (IP alone is never authentication) are rejected.
 */
class ServerOrigin private constructor(val baseUrl: String, val host: String, val port: Int) {
    fun url(path: String): URL {
        PairingUrlPolicy.validatePath(path)
        return URL("$baseUrl$path")
    }

    override fun toString(): String = baseUrl

    companion object {
        private val HOST_LABEL = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")

        fun parse(raw: String): ServerOrigin {
            if (raw.length !in 9..2048 || raw.any { it.isWhitespace() || it.code < 0x20 || it.code > 0x7E }) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            val uri = try {
                URI(raw)
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            if (!uri.scheme.equals("https", ignoreCase = true)) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            if (uri.rawPath != null && uri.rawPath != "" && uri.rawPath != "/") {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            val host = uri.host?.lowercase() ?: throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            if (host.isEmpty() || host == "localhost" || isIpLiteral(host)) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            val labels = host.trimEnd('.').split('.')
            if (labels.size < 2 || labels.any { !HOST_LABEL.matches(it) }) {
                throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            }
            val port = if (uri.port == -1) 443 else uri.port
            if (port !in 1..65535) throw PairingException(PairingFailureReason.HTTPS_REQUIRED)
            val normalized = if (port == 443) "https://$host" else "https://$host:$port"
            return ServerOrigin(normalized, host, port)
        }

        private fun isIpLiteral(host: String): Boolean {
            if (host.contains(':') || host.startsWith("[")) return true
            return host.split('.').let { parts ->
                parts.size == 4 && parts.all { part ->
                    part.isNotEmpty() && part.length <= 3 && part.all { it.isDigit() } &&
                        part.toIntOrNull()?.let { it in 0..255 } == true
                }
            }
        }

        internal fun forLoopbackTest(port: Int): ServerOrigin {
            if (port !in 1..65535) throw IllegalArgumentException("port")
            return ServerOrigin("https://localhost:$port", "localhost", port)
        }
    }
}

/**
 * Test-only loopback origin factory. Production [ServerOrigin.parse] still
 * rejects localhost and IP literals; this is internal and exists solely so
 * isolated local-hub integration tests can use real TLS without weakening the
 * public origin policy.
 */
internal fun loopbackTestOrigin(port: Int): ServerOrigin = ServerOrigin.forLoopbackTest(port)

/**
 * Stored-origin validation for the pairing record. Production storage keeps
 * the strict [ServerOrigin.parse] policy; internal loopback test mode accepts
 * only the exact ephemeral `https://localhost:<port>` origin.
 */
internal fun parseStoredServerOrigin(raw: String, allowLoopbackTestOrigin: Boolean): ServerOrigin {
    if (!allowLoopbackTestOrigin) return ServerOrigin.parse(raw)
    try {
        return ServerOrigin.parse(raw)
    } catch (e: PairingException) {
        val uri = try {
            URI(raw)
        } catch (_: Exception) {
            throw e
        }
        val port = uri.port
        if (uri.scheme.equals("https", ignoreCase = true) &&
            uri.host.equals("localhost", ignoreCase = true) &&
            port in 1..65535 &&
            uri.rawUserInfo == null &&
            uri.rawQuery == null &&
            uri.rawFragment == null &&
            (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") &&
            uri.rawAuthority == "localhost:$port"
        ) {
            return loopbackTestOrigin(port)
        }
        throw e
    }
}

internal object PairingUrlPolicy {
    private val PATH = Regex("^/v1/[A-Za-z0-9/_.-]{1,256}$")

    fun validatePath(path: String) {
        if (!PATH.matches(path) || path.contains("..") || path.contains("//")) {
            throw IllegalArgumentException("invalid_pairing_path")
        }
    }
}

/**
 * Production transport: verified HTTPS only, system trust manager, platform
 * hostname verification, no redirects, no cache, no logging of bodies.
 * Optional client [keyManager] supplies the TV mTLS identity.
 */
class HttpsPairingTransport private constructor(
    private val origin: ServerOrigin,
    private val config: PairingConfig,
    private val keyManager: X509KeyManager?,
    /** Internal-only ephemeral test roots; production constructors never set this. */
    private val testTrustedRootsPem: List<String>?,
) : PairingTransport {
    constructor(
        origin: ServerOrigin,
        config: PairingConfig = PairingConfig(),
        keyManager: X509KeyManager? = null,
    ) : this(origin, config, keyManager, null)

    override fun execute(request: PairingRequest): PairingResponse {
        PairingUrlPolicy.validatePath(request.path)
        if (request.method != "GET" && request.method != "POST") {
            throw IllegalArgumentException("method")
        }
        return executePairingHttps(
            origin = origin,
            config = config,
            keyManager = keyManager,
            testTrustedRootsPem = testTrustedRootsPem,
            request = request,
        )
    }

    companion object {
        /**
         * Isolated loopback tests only: verifies the local hub's ephemeral test
         * CA and keeps platform hostname verification enabled. Never exposed as
         * a production trust bypass.
         */
        internal fun forTestTrust(
            origin: ServerOrigin,
            config: PairingConfig,
            keyManager: X509KeyManager?,
            testTrustedRootsPem: List<String>,
        ): HttpsPairingTransport =
            HttpsPairingTransport(origin, config, keyManager, testTrustedRootsPem.toList())
    }
}

private const val MAX_RESPONSE_BYTES = 1_048_576

internal fun executePairingHttps(
    origin: ServerOrigin,
    config: PairingConfig,
    keyManager: X509KeyManager?,
    testTrustedRootsPem: List<String>?,
    request: PairingRequest,
): PairingResponse {
    PairingUrlPolicy.validatePath(request.path)
    if (request.method != "GET" && request.method != "POST" && request.method != "DELETE") {
        throw IllegalArgumentException("method")
    }
    if (request.requiresMtls && keyManager == null) {
        throw PairingException(PairingFailureReason.PAIRING_MISSING)
    }
    if (request.headers.keys.any { it.equals("Host", true) || it.equals("Origin", true) }) {
        throw IllegalArgumentException("managed_header")
    }
    val url = try {
        origin.url(request.path).toString()
    } catch (e: PairingException) {
        throw e
    } catch (_: Exception) {
        throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
    }
    val route = HubLanRoute.default
    val dns = HubLanRouteDns(route?.takeIf { it.matches(origin.host, origin.port) })
    try {
        val builder = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cache(null)
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(config.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(config.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .dns(dns)
        val trustManagers: Array<TrustManager>? = when {
            testTrustedRootsPem != null -> trustManagersFromPem(testTrustedRootsPem)
            keyManager != null -> platformTrustManagers()
            else -> null
        }
        if (keyManager != null || trustManagers != null) {
            val context = SSLContext.getInstance("TLS")
            val keyManagers = keyManager?.let { arrayOf<KeyManager>(it) }
            // No trust-all and no hostname-verifier override: either explicit
            // platform/test trust managers or the platform default remain strict.
            context.init(keyManagers, trustManagers, null)
            val x509 = trustManagers?.filterIsInstance<X509TrustManager>()?.firstOrNull()
                ?: platformTrustManagers().filterIsInstance<X509TrustManager>().firstOrNull()
                ?: throw PairingException(PairingFailureReason.INSECURE_TRANSPORT)
            builder.sslSocketFactory(context.socketFactory, x509)
        }
        val requestBuilder = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
        for ((name, value) in request.headers) {
            requestBuilder.header(name, value)
        }
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val bodyText = request.body
        if (bodyText != null) {
            requestBuilder.header("Content-Type", "application/json; charset=utf-8")
            requestBuilder.method(request.method, bodyText.toByteArray(Charsets.UTF_8).toRequestBody(mediaType))
        } else if (request.method == "GET") {
            requestBuilder.method("GET", null)
        } else {
            requestBuilder.method(request.method, ByteArray(0).toRequestBody(null))
        }
        val client = builder.build()
        client.newCall(requestBuilder.build()).execute().use { response ->
            val headers = LinkedHashMap<String, List<String>>()
            for (name in response.headers.names()) {
                headers[name] = response.headers.values(name)
            }
            val stream = response.body?.byteStream()
            val body = stream?.use { readBoundedPairing(it) }
            return PairingResponse(response.code, headers, body)
        }
    } catch (e: PairingException) {
        throw e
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

private fun platformTrustManagers(): Array<TrustManager> {
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(null as KeyStore?)
    return factory.trustManagers
}

private fun trustManagersFromPem(roots: List<String>): Array<TrustManager> {
    val store = KeyStore.getInstance(KeyStore.getDefaultType())
    store.load(null, null)
    roots.forEachIndexed { index, pem ->
        val certificate = try {
            PemCertificate.parse(pem)
        } catch (e: Exception) {
            throw PairingException(PairingFailureReason.INSECURE_TRANSPORT, cause = e)
        }
        store.setCertificateEntry("ephemeral-test-root-$index", certificate)
    }
    val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    factory.init(store)
    return factory.trustManagers
}

private fun readBoundedPairing(stream: InputStream): String {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var total = 0
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        total += read
        if (total > MAX_RESPONSE_BYTES) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        out.write(buffer, 0, read)
    }
    return out.toString(Charsets.UTF_8.name())
}

/** Validates HTTP success/error responses and maps errors without leaking bodies. */
internal object PairingHttp {
    private val SECRET_PATTERN = Regex("[0-9]{8}|pollSecret", RegexOption.IGNORE_CASE)
    private val KNOWN_ERROR_CODES = setOf(
        "invalid_request", "unauthenticated", "session_expired", "pairing_failed", "pairing_conflict",
        "forbidden", "host_not_allowed", "origin_not_allowed", "csrf_invalid", "not_found",
        "method_not_allowed", "conflict", "control_paused", "approval_modal_active", "update_busy",
        "request_id_reused", "profile_conflict", "profile_locked", "precondition_required",
        "payload_too_large", "unsupported_media_type", "rate_limited", "device_unavailable",
        "no_live_connection", "protocol_version_mismatch", "internal_error",
    )

    fun requireStatus(response: PairingResponse, expected: Int): String {
        if (response.status != expected) throw failureFrom(response)
        requireNoStore(response)
        val body = response.body
        if (body.isNullOrBlank()) throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        return body
    }

    fun requireNoStore(response: PairingResponse) {
        val cache = response.header("Cache-Control") ?: throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        if (cache.split(',').none { it.trim().equals("no-store", ignoreCase = true) }) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }

    fun failureFrom(response: PairingResponse): PairingException {
        var serverCode: String? = null
        var supportCode: String? = null
        var reason = when (response.status) {
            401 -> PairingFailureReason.CLAIM_REJECTED
            403 -> PairingFailureReason.CLAIM_REJECTED
            404 -> PairingFailureReason.INVALID_RESPONSE
            409 -> PairingFailureReason.CLAIM_CONSUMED
            429 -> PairingFailureReason.RATE_LIMITED
            else -> PairingFailureReason.HTTP_ERROR
        }
        try {
            val body = response.body
            if (!body.isNullOrBlank() && !SECRET_PATTERN.containsMatchIn(body.take(4096))) {
                val root = PairingJson.objectValue(body)
                val error = (root["error"] as? JsonValue.Obj)?.values
                if (error != null) {
                    val code = (error["code"] as? JsonValue.Str)?.value
                    if (code != null && code in KNOWN_ERROR_CODES) {
                        serverCode = code
                        when (code) {
                            "rate_limited" -> reason = PairingFailureReason.RATE_LIMITED
                            "protocol_version_mismatch" -> reason = PairingFailureReason.PROTOCOL_MISMATCH
                            "pairing_failed", "pairing_conflict" -> reason = PairingFailureReason.CLAIM_REJECTED
                            "unauthenticated", "session_expired", "forbidden" -> reason = PairingFailureReason.CLAIM_REJECTED
                            "invalid_request", "not_found", "conflict" -> reason = PairingFailureReason.HTTP_ERROR
                        }
                    }
                    val support = (error["supportCode"] as? JsonValue.Str)?.value
                    supportCode = PairingException.supportCodeOrNull(support)
                }
            }
        } catch (_: Exception) {
            // Never echo the raw body in failures.
        }
        val retryAfter = response.header("Retry-After")?.toIntOrNull()?.takeIf { it in 1..3600 }
        return PairingException(
            reason = reason,
            httpStatus = response.status,
            serverErrorCode = serverCode,
            supportCode = supportCode,
            retryAfterSeconds = retryAfter,
        )
    }

    fun parseObject(response: PairingResponse, expectedStatus: Int): Map<String, JsonValue> {
        val body = requireStatus(response, expectedStatus)
        return try {
            PairingJson.objectValue(body)
        } catch (_: PairingJsonException) {
            throw PairingException(PairingFailureReason.INVALID_RESPONSE)
        }
    }
}

internal fun ClockNow(clock: java.time.Clock): Instant = Instant.now(clock)
