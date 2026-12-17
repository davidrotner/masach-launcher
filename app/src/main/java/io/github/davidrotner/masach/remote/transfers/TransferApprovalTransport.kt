package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.net.Proxy
import java.time.Clock
import java.time.Instant

/**
 * Exact mTLS guest-approval decision endpoint derived only from the paired
 * canonical hub origin: POST /v1/tv/transfers/approvals/{requestId}.
 */
class TransferApprovalEndpoint private constructor(
    val url: String,
    val host: String,
    val port: Int,
    val requestId: String,
) {
    override fun toString(): String =
        "TransferApprovalEndpoint(pairedOrigin,requestId=$requestId)"

    fun sameTarget(other: TransferApprovalEndpoint): Boolean =
        url == other.url && host == other.host && port == other.port && requestId == other.requestId

    companion object {
        fun fromBinding(
            binding: TransferReceiverBinding,
            requestId: String,
        ): TransferApprovalEndpoint {
            require(TransferContract.isOpaqueId(requestId)) { "invalid_request_id" }
            val base = canonicalPairedBase(binding)
            val origin = binding.serverOrigin
            return TransferApprovalEndpoint(
                url = "$base/v1/tv/transfers/approvals/$requestId",
                host = origin.host,
                port = origin.port,
                requestId = requestId,
            )
        }
    }
}

data class TransferApprovalRequest(
    val requestId: String,
    val decision: TransferApprovalDecision,
    val endpoint: TransferApprovalEndpoint,
    val cancelSignal: TransferCancelSignal = TransferCancelSignal(),
)

sealed interface TransferApprovalSubmitResult {
    data class Decided(val response: TransferApprovalDecisionResponse) : TransferApprovalSubmitResult
    data class Failed(val failure: TransferFailureCode) : TransferApprovalSubmitResult
}

interface TransferApprovalTransport {
    fun submitDecision(request: TransferApprovalRequest): TransferApprovalSubmitResult
}

/**
 * Production mTLS implementation of the physical-remote guest approval call.
 * Shares the exact same hardened OkHttp client policy as content fetch:
 * no redirects/proxy/cookies/cache/retries, paired identity certificate,
 * platform trust store and strict default hostname verification. Callers must
 * run this synchronous call off the main thread and outside controller locks.
 */
class OkHttpTransferApprovalTransport internal constructor(
    private val identity: TvClientIdentity,
    private val clock: Clock,
    private val clientProvider: () -> OkHttpClient,
) : TransferApprovalTransport {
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

    override fun submitDecision(request: TransferApprovalRequest): TransferApprovalSubmitResult {
        val now = Instant.now(clock)
        if (now.isBefore(identity.notBefore) || !now.isBefore(identity.notAfter)) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.IDENTITY_CERTIFICATE_INVALID)
        }
        val expected = try {
            TransferApprovalEndpoint.fromBinding(
                TransferReceiverBinding.fromIdentity(identity),
                request.requestId,
            )
        } catch (_: Exception) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.ENDPOINT_REJECTED)
        }
        if (!request.endpoint.sameTarget(expected)) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.ENDPOINT_REJECTED)
        }
        if (request.cancelSignal.isCancelled) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.CANCELLED)
        }
        val call = try {
            client.newCall(buildTransferApprovalRequest(expected, request.decision))
        } catch (_: Exception) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.ENDPOINT_REJECTED)
        }
        val registration = request.cancelSignal.register { call.cancel() }
        try {
            call.execute().use { response ->
                return validateApprovalResponse(response, request)
            }
        } catch (error: Throwable) {
            val failure = mapTransferTransportFailure(error, request.cancelSignal)
            return TransferApprovalSubmitResult.Failed(
                when (failure) {
                    TransferTransportFailure.TLS_VERIFICATION_FAILED ->
                        TransferFailureCode.TLS_VERIFICATION_FAILED
                    TransferTransportFailure.CANCELLED -> TransferFailureCode.CANCELLED
                    TransferTransportFailure.ENDPOINT_REJECTED ->
                        TransferFailureCode.ENDPOINT_REJECTED
                    TransferTransportFailure.IDENTITY_INVALID ->
                        TransferFailureCode.IDENTITY_CERTIFICATE_INVALID
                    TransferTransportFailure.TIMEOUT,
                    TransferTransportFailure.NETWORK_UNAVAILABLE,
                    -> TransferFailureCode.TRANSPORT_FAILURE
                }
            )
        } finally {
            runCatching { registration.close() }
        }
    }

    private fun validateApprovalResponse(
        response: Response,
        request: TransferApprovalRequest,
    ): TransferApprovalSubmitResult {
        val status = response.code
        if (status in 300..399) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.REDIRECT_FORBIDDEN)
        }
        if (status != 200) {
            return TransferApprovalSubmitResult.Failed(
                when (status) {
                    401 -> TransferFailureCode.UNAUTHORIZED
                    403 -> TransferFailureCode.FORBIDDEN
                    404 -> TransferFailureCode.NOT_FOUND
                    409 -> TransferFailureCode.CONFLICT
                    else -> TransferFailureCode.HTTP_ERROR
                }
            )
        }
        if (response.header("Location") != null) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.REDIRECT_FORBIDDEN)
        }
        val encoding = response.header("Content-Encoding")?.trim()?.lowercase()
        if (encoding != null && encoding.isNotEmpty() && encoding != "identity") {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_CONTENT_ENCODING)
        }
        val contentType = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        if (contentType != "application/json") {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        }
        val declaredLength = response.header("Content-Length")?.toLongOrNull()
        if (declaredLength != null &&
            (declaredLength < 1L || declaredLength > TransferContract.MAX_APPROVAL_RESPONSE_BYTES)
        ) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        }
        val body = response.body?.byteStream()
            ?: return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        val raw = readBounded(body, TransferContract.MAX_APPROVAL_RESPONSE_BYTES)
            ?: return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        val text = try {
            raw.toString(Charsets.UTF_8)
        } catch (_: Exception) {
            return TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        }
        return try {
            val parsed = TransferWire.parseGuestApprovalDecisionResponse(
                text,
                expectedRequestId = request.requestId,
                expectedDecision = request.decision,
            )
            TransferApprovalSubmitResult.Decided(parsed)
        } catch (_: TransferFormatException) {
            TransferApprovalSubmitResult.Failed(TransferFailureCode.UNSUPPORTED_RESPONSE)
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        try {
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
        } catch (_: IOException) {
            return null
        }
        return out.toByteArray()
    }
}

internal fun buildTransferApprovalRequest(
    endpoint: TransferApprovalEndpoint,
    decision: TransferApprovalDecision,
): Request {
    val body = TransferWire.guestApprovalDecisionBody(decision)
        .toRequestBody("application/json; charset=utf-8".toMediaType())
    return Request.Builder()
        .url(endpoint.url)
        .post(body)
        .header("Accept", "application/json")
        .header("Accept-Encoding", "identity")
        .header("Cache-Control", "no-store")
        .build()
}
