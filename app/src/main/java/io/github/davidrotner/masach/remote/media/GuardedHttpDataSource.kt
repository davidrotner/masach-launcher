@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package io.github.davidrotner.masach.remote.media

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.hls.HlsDataSourceFactory
import io.github.davidrotner.masach.remote.links.ApprovedHttpsRequest
import io.github.davidrotner.masach.remote.links.CommandRejectionCode
import io.github.davidrotner.masach.remote.links.HlsResourceKind
import io.github.davidrotner.masach.remote.links.HostResolver
import io.github.davidrotner.masach.remote.links.LinkFailureCode
import io.github.davidrotner.masach.remote.links.LinkPolicyConfig
import io.github.davidrotner.masach.remote.links.LinkRejection
import io.github.davidrotner.masach.remote.links.LinkRejectionReason
import io.github.davidrotner.masach.remote.links.PinHttpMethod
import io.github.davidrotner.masach.remote.links.PublicLinkValidator
import io.github.davidrotner.masach.remote.links.RedirectChain
import io.github.davidrotner.masach.remote.links.RedirectFollowResult
import io.github.davidrotner.masach.remote.links.RedirectGuard
import io.github.davidrotner.masach.remote.links.RedirectStartResult
import io.github.davidrotner.masach.remote.links.RequestCreationResult
import io.github.davidrotner.masach.remote.links.TransportFailure
import io.github.davidrotner.masach.remote.links.UrlValidationFailure
import io.github.davidrotner.masach.remote.links.UrlValidationResult
import io.github.davidrotner.masach.remote.links.ValidatedLink
import io.github.davidrotner.masach.remote.links.rejection
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** No URL/host/token is ever placed in this exception message or cause. */
class GuardedMediaStreamException(
    val rejection: LinkRejection,
    val transportFailure: TransportFailure? = null
) : IOException("guarded media rejected: ${rejection.reason}")

/**
 * Pure (Android-free) guarded stream result. [finalLink] is the last manually
 * validated redirect hop; [read] caps output to the requested range length.
 */
class GuardedOpenedStream internal constructor(
    val finalLink: ValidatedLink,
    val statusCode: Int,
    val contentType: String?,
    val contentLength: Long,
    val contentRange: String?,
    private val rawBody: InputStream,
    requestedLength: Long
) : Closeable {
    private var remaining: Long = if (requestedLength >= 0L) requestedLength else Long.MAX_VALUE
    private var closed = false

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (closed) throw IOException("guarded media stream closed")
        if (offset < 0 || length < 0 || offset > buffer.size - length) throw IndexOutOfBoundsException()
        if (length == 0) return 0
        if (remaining <= 0L) return -1
        val toRead = minOf(length.toLong(), remaining).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val count = rawBody.read(buffer, offset, toRead)
        if (count < 0) return -1
        if (count == 0) return 0
        if (remaining != Long.MAX_VALUE) remaining -= count
        return count
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { rawBody.close() }
    }
}

/**
 * Shared guarded streaming core. Every open (progressive media, HLS playlist,
 * segment, key or subtitle) re-validates the public HTTPS URL, resolves and
 * checks all DNS answers, follows redirects manually through RedirectGuard
 * (max 3, revalidating each hop) and pins original TLS names per hop. Only a
 * computed Range header is sent; cookies/auth headers are never accepted here.
 */
class GuardedStreamOpener(
    private val resolver: HostResolver,
    private val transport: GuardedStreamingLinkTransport,
    private val config: LinkPolicyConfig = LinkPolicyConfig()
) {
    fun open(
        rawUri: String,
        position: Long = 0L,
        length: Long = -1L,
        resourceKind: HlsResourceKind? = null
    ): GuardedOpenedStream {
        if (position < 0L || length < -1L) {
            throw GuardedMediaStreamException(
                rejection(
                    LinkRejectionReason.UNSUPPORTED,
                    LinkFailureCode.INVALID_URL,
                    CommandRejectionCode.LINK_INVALID
                )
            )
        }
        val link = when (val validated = PublicLinkValidator(config).validate(rawUri)) {
            is UrlValidationResult.Valid -> validated.link
            is UrlValidationResult.Invalid -> throw GuardedMediaStreamException(urlRejection(validated.failure))
        }
        val state = OpenState()
        val guard = RedirectGuard(resolver, config)
        var chain = when (val started = guard.start(link)) {
            is RedirectStartResult.Started -> started.chain
            is RedirectStartResult.Rejected -> throw GuardedMediaStreamException(started.rejection)
        }
        val rangeHeader = computeRangeHeader(position, length)
        val desiredHeaders = if (rangeHeader == null) emptyMap() else mapOf("Range" to rangeHeader)

        while (true) {
            val hop = chain.current
            val request = when (
                val created = hop.createRequest(
                    method = PinHttpMethod.GET,
                    desiredHeaders = desiredHeaders,
                    maxResponseBytes = 0,
                    timeoutMs = STREAM_REQUEST_TIMEOUT_MS,
                    previousLink = previousLink(chain)
                )
            ) {
                is RequestCreationResult.Approved -> created.request
                is RequestCreationResult.Rejected -> throw GuardedMediaStreamException(
                    rejection(created.reason, created.failureCode, created.commandRejectionCode)
                )
            }
            val result = transport.execute(request)
            state.requests++
            when (result) {
                is GuardedStreamResult.Failure -> throw GuardedMediaStreamException(
                    rejectionForTransport(result.failure),
                    result.failure
                )
                is GuardedStreamResult.Response -> {
                    val response = result.response
                    if (response.statusCode in 300..399) {
                        runCatching { response.close() }
                        val followed = guard.follow(chain, response.locationHeader, resolver)
                        when (followed) {
                            is RedirectFollowResult.Followed -> {
                                chain = followed.chain
                                state.redirects++
                                continue
                            }
                            is RedirectFollowResult.Rejected -> throw GuardedMediaStreamException(followed.rejection)
                        }
                    }
                    try {
                        validateRangeResponse(response.statusCode, response.contentRange, position, length)
                    } catch (failure: GuardedMediaStreamException) {
                        runCatching { response.close() }
                        throw failure
                    }
                    val body = try {
                        response.bodyStream
                    } catch (_: Exception) {
                        runCatching { response.close() }
                        throw GuardedMediaStreamException(networkRejection())
                    }
                    return GuardedOpenedStream(
                        finalLink = hop.link,
                        statusCode = response.statusCode,
                        contentType = response.contentType,
                        contentLength = response.contentLength ?: -1L,
                        contentRange = response.contentRange,
                        rawBody = body,
                        requestedLength = length
                    )
                }
            }
        }
    }

    private fun previousLink(chain: RedirectChain): ValidatedLink? =
        chain.hops.dropLast(1).lastOrNull()?.link

    private fun computeRangeHeader(position: Long, length: Long): String? {
        if (length > 0L) {
            if (position > Long.MAX_VALUE - (length - 1L)) {
                throw GuardedMediaStreamException(
                    rejection(
                        LinkRejectionReason.UNSUPPORTED,
                        LinkFailureCode.INVALID_URL,
                        CommandRejectionCode.LINK_INVALID
                    )
                )
            }
            return "bytes=$position-${position + length - 1L}"
        }
        if (position > 0L) return "bytes=$position-"
        return null
    }

    private fun validateRangeResponse(
        statusCode: Int,
        contentRange: String?,
        position: Long,
        length: Long
    ) {
        if (statusCode != 200 && statusCode != 206) {
            throw GuardedMediaStreamException(httpStatusRejection())
        }
        if (position > 0L) {
            // Ignoring Range for a non-zero start would stream the wrong bytes.
            if (statusCode != 206) throw GuardedMediaStreamException(httpStatusRejection())
            val parsed = parseContentRange(contentRange)
                ?: throw GuardedMediaStreamException(httpStatusRejection())
            if (parsed.start != position) throw GuardedMediaStreamException(httpStatusRejection())
            if (length > 0L) {
                val requestedEnd = position + length - 1L
                if (parsed.end > requestedEnd) throw GuardedMediaStreamException(httpStatusRejection())
            }
        } else if (statusCode == 206) {
            val parsed = parseContentRange(contentRange)
                ?: throw GuardedMediaStreamException(httpStatusRejection())
            if (parsed.start != 0L) throw GuardedMediaStreamException(httpStatusRejection())
            if (length > 0L && parsed.end > length - 1L) {
                throw GuardedMediaStreamException(httpStatusRejection())
            }
        }
    }

    private fun urlRejection(failure: UrlValidationFailure): LinkRejection {
        val forbidden = failure == UrlValidationFailure.FORBIDDEN_HOST ||
            failure == UrlValidationFailure.FORBIDDEN_ADDRESS ||
            failure == UrlValidationFailure.OBFUSCATED_HOST
        return if (forbidden) {
            rejection(
                LinkRejectionReason.FORBIDDEN_TARGET,
                LinkFailureCode.FORBIDDEN_TARGET,
                CommandRejectionCode.LINK_FORBIDDEN_TARGET
            )
        } else {
            rejection(
                LinkRejectionReason.INVALID_URL,
                LinkFailureCode.INVALID_URL,
                CommandRejectionCode.LINK_INVALID
            )
        }
    }

    private fun rejectionForTransport(failure: TransportFailure): LinkRejection = when (failure) {
        TransportFailure.TIMEOUT -> rejection(
            LinkRejectionReason.PREFLIGHT_TIMEOUT,
            LinkFailureCode.PREFLIGHT_TIMEOUT,
            null
        )
        TransportFailure.TLS_VERIFICATION_FAILED, TransportFailure.PIN_MISMATCH -> rejection(
            LinkRejectionReason.FORBIDDEN_TARGET,
            LinkFailureCode.FORBIDDEN_TARGET,
            CommandRejectionCode.LINK_FORBIDDEN_TARGET
        )
        TransportFailure.CANCELLED -> rejection(
            LinkRejectionReason.UNSUPPORTED,
            LinkFailureCode.INVALID_URL,
            CommandRejectionCode.LINK_INVALID
        )
        TransportFailure.RESPONSE_TOO_LARGE -> rejection(
            LinkRejectionReason.NO_MEDIA_EVIDENCE,
            LinkFailureCode.NO_MEDIA_EVIDENCE,
            CommandRejectionCode.LINK_INVALID
        )
        TransportFailure.NETWORK_UNAVAILABLE -> networkRejection()
        TransportFailure.UNSUPPORTED -> rejection(
            LinkRejectionReason.UNSUPPORTED,
            LinkFailureCode.INVALID_URL,
            CommandRejectionCode.LINK_INVALID
        )
    }

    private fun httpStatusRejection(): LinkRejection = rejection(
        LinkRejectionReason.UNSUPPORTED,
        LinkFailureCode.INVALID_URL,
        CommandRejectionCode.LINK_INVALID
    )

    private fun networkRejection(): LinkRejection = rejection(
        LinkRejectionReason.RESOLVER_FAILED,
        LinkFailureCode.NETWORK_UNAVAILABLE,
        null
    )

    private class OpenState {
        var requests: Int = 0
        var redirects: Int = 0
    }

    private companion object {
        const val STREAM_REQUEST_TIMEOUT_MS = 30_000L
    }
}

private data class ParsedContentRange(val start: Long, val end: Long, val total: Long?)

private fun parseContentRange(header: String?): ParsedContentRange? {
    if (header == null) return null
    val match = CONTENT_RANGE.matchEntire(header.trim()) ?: return null
    val start = match.groupValues[1].toLongOrNull() ?: return null
    val end = match.groupValues[2].toLongOrNull() ?: return null
    val totalText = match.groupValues[3]
    val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
    if (start < 0L || end < start) return null
    if (total != null && end >= total) return null
    return ParsedContentRange(start, end, total)
}

private val CONTENT_RANGE = Regex("^bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)$", RegexOption.IGNORE_CASE)

/** Android Media3 DataSource wrapper around [GuardedStreamOpener]. */
class GuardedHttpDataSource internal constructor(
    private val opener: GuardedStreamOpener,
    internal val resourceKind: HlsResourceKind? = null
) : DataSource {
    private val listeners = ArrayList<TransferListener>()
    private var stream: GuardedOpenedStream? = null
    private var currentUri: Uri? = null
    private var currentDataSpec: DataSpec? = null
    private var responseHeaders: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) {
        if (transferListener !in listeners) listeners += transferListener
    }

    override fun open(dataSpec: DataSpec): Long {
        close()
        currentDataSpec = dataSpec
        if (dataSpec.httpMethod != DataSpec.HTTP_METHOD_GET) {
            throw HttpDataSource.HttpDataSourceException(
                "guarded media requires GET",
                IOException("guarded media requires GET"),
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        for (listener in listeners) {
            runCatching { listener.onTransferInitializing(this, dataSpec, false) }
        }
        val opened = try {
            opener.open(
                rawUri = dataSpec.uri.toString(),
                position = dataSpec.position,
                length = dataSpec.length,
                resourceKind = resourceKind
            )
        } catch (failure: GuardedMediaStreamException) {
            throw HttpDataSource.HttpDataSourceException(
                "guarded media rejected: ${failure.rejection.reason}",
                IOException("guarded media rejected: ${failure.rejection.reason}"),
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        } catch (_: Exception) {
            throw HttpDataSource.HttpDataSourceException(
                "guarded media failed",
                IOException("guarded media failed"),
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_OPEN
            )
        }
        stream = opened
        currentUri = Uri.parse(opened.finalLink.canonicalUrl())
        responseHeaders = buildMap {
            opened.contentType?.let { put("Content-Type", listOf(it)) }
            if (opened.contentLength >= 0L) put("Content-Length", listOf(opened.contentLength.toString()))
            opened.contentRange?.let { put("Content-Range", listOf(it)) }
        }
        for (listener in listeners) {
            runCatching { listener.onTransferStart(this, dataSpec, false) }
        }
        val reportedLength = when {
            opened.contentLength < 0L -> dataSpec.length
            dataSpec.length >= 0L -> minOf(opened.contentLength, dataSpec.length)
            else -> opened.contentLength
        }
        return reportedLength
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val active = stream ?: throw HttpDataSource.HttpDataSourceException(
            "guarded media stream not open",
            IOException("guarded media stream not open"),
            currentDataSpec ?: throw IOException("guarded media stream not open"),
            HttpDataSource.HttpDataSourceException.TYPE_READ
        )
        val dataSpec = currentDataSpec ?: throw IOException("guarded media stream not open")
        val count = try {
            active.read(buffer, offset, length)
        } catch (_: Exception) {
            throw HttpDataSource.HttpDataSourceException(
                "guarded media read failed",
                IOException("guarded media read failed"),
                dataSpec,
                HttpDataSource.HttpDataSourceException.TYPE_READ
            )
        }
        if (count > 0) {
            for (listener in listeners) {
                runCatching { listener.onBytesTransferred(this, dataSpec, false, count) }
            }
        }
        return if (count < 0) C.RESULT_END_OF_INPUT else count
    }

    override fun getUri(): Uri? = currentUri

    override fun getResponseHeaders(): Map<String, List<String>> = responseHeaders

    override fun close() {
        val dataSpec = currentDataSpec
        val active = stream
        stream = null
        currentUri = null
        currentDataSpec = null
        responseHeaders = emptyMap()
        if (active != null) {
            active.close()
            if (dataSpec != null) {
                for (listener in listeners) {
                    runCatching { listener.onTransferEnd(this, dataSpec, false) }
                }
            }
        }
    }
}

class GuardedDataSourceFactory(
    private val opener: GuardedStreamOpener
) : DataSource.Factory {
    override fun createDataSource(): DataSource = GuardedHttpDataSource(opener)
}

/**
 * HLS factory that guards every data source type through the same opener:
 * playlists, media/initialization segments, encryption keys and subtitles all
 * receive full URL/DNS/redirect/range enforcement. There is no default
 * fallback transport.
 */
class GuardedHlsDataSourceFactory(
    private val opener: GuardedStreamOpener
) : HlsDataSourceFactory {
    override fun createDataSource(dataType: Int): DataSource =
        GuardedHttpDataSource(opener, kindFor(dataType))

    internal companion object {
        fun kindFor(dataType: Int): HlsResourceKind = when (dataType) {
            C.DATA_TYPE_MANIFEST -> HlsResourceKind.PLAYLIST
            C.DATA_TYPE_DRM -> HlsResourceKind.KEY
            C.DATA_TYPE_MEDIA,
            C.DATA_TYPE_MEDIA_INITIALIZATION,
            C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE -> HlsResourceKind.SEGMENT
            else -> HlsResourceKind.SUBTITLE
        }
    }
}
