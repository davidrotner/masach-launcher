package io.github.davidrotner.masach.update.download

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.ArrayDeque

internal data class FakeResponseSpec(
    val statusCode: Int = 200,
    val body: ByteArray = ByteArray(0),
    val contentLength: Long? = if (statusCode == 200) body.size.toLong() else null,
    val location: String? = null,
    val streamFactory: (() -> InputStream)? = null,
)

internal sealed class FakeReply {
    data class Respond(val spec: FakeResponseSpec) : FakeReply()
    data class Fail(val error: IOException) : FakeReply()
}

internal class FakeUpdateTransport : UpdateHttpTransport {
    val requests = mutableListOf<UpdateHttpRequest>()
    val closedResponses = mutableListOf<Int>()
    private val routes = mutableMapOf<String, ArrayDeque<FakeReply>>()

    fun enqueue(url: String, spec: FakeResponseSpec) {
        routes.getOrPut(url) { ArrayDeque() }.addLast(FakeReply.Respond(spec))
    }

    fun enqueueFailure(url: String, error: IOException) {
        routes.getOrPut(url) { ArrayDeque() }.addLast(FakeReply.Fail(error))
    }

    fun requestUrls(): List<String> = requests.map { it.url }

    override fun execute(
        request: UpdateHttpRequest,
        cancellation: UpdateCancellation,
    ): UpdateHttpResponse {
        requests.add(request)
        val queue = routes[request.url]
        if (queue == null || queue.isEmpty()) {
            throw AssertionError("Unexpected unmocked request")
        }
        return when (val reply = queue.removeFirst()) {
            is FakeReply.Fail -> throw reply.error
            is FakeReply.Respond -> FakeResponse(reply.spec, closedResponses)
        }
    }

    private class FakeResponse(
        private val spec: FakeResponseSpec,
        private val closedResponses: MutableList<Int>,
    ) : UpdateHttpResponse {
        private var closed = false
        override val statusCode: Int = spec.statusCode
        override val contentLength: Long? = spec.contentLength
        override val location: String? = spec.location

        override fun bodyStream(): InputStream {
            check(!closed) { "Response already closed" }
            return spec.streamFactory?.invoke() ?: ByteArrayInputStream(spec.body)
        }

        override fun close() {
            if (!closed) {
                closed = true
                closedResponses.add(spec.statusCode)
            }
        }
    }
}

internal class FakeUpdateFileSystem(
    var availableSpace: Long = Long.MAX_VALUE,
    var failCreateTemp: Boolean = false,
    var failAtomicMove: Boolean = false,
) : UpdateFileSystem {
    private val delegate = DefaultUpdateFileSystem
    val atomicMoves = mutableListOf<Pair<File, File>>()
    val createdTempFiles = mutableListOf<File>()
    var spaceEvaluator: (File) -> Long = { availableSpace }

    override fun usableSpace(directory: File): Long = spaceEvaluator(directory)

    override fun createPrivateTempFile(
        directory: File,
        prefix: String,
        suffix: String,
    ): File {
        if (failCreateTemp) throw IOException("create failed")
        val file = delegate.createPrivateTempFile(directory, prefix, suffix)
        createdTempFiles.add(file)
        return file
    }

    override fun atomicMove(source: File, target: File) {
        if (failAtomicMove) throw IOException("atomic move failed")
        delegate.atomicMove(source, target)
        atomicMoves.add(source to target)
    }

    override fun delete(file: File): Boolean = delegate.delete(file)

    override fun listFiles(directory: File): Array<File>? = delegate.listFiles(directory)
}

internal data class TestRelease(
    val tag: String,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val body: String? = null,
)

internal fun releasesJson(vararg releases: TestRelease): ByteArray {
    val array = releases.joinToString(",") { release ->
        buildString {
            append('{')
            append("\"tag_name\":").append(jsonQuote(release.tag))
            append(",\"draft\":").append(release.draft)
            append(",\"prerelease\":").append(release.prerelease)
            append(",\"body\":").append(release.body?.let(::jsonQuote) ?: "null")
            append(",\"id\":1234567890123")
            append(",\"assets\":[]")
            append('}')
        }
    }
    return "[$array]".toByteArray(Charsets.UTF_8)
}

private fun jsonQuote(value: String): String {
    val out = StringBuilder("\"")
    for (c in value) {
        when (c) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\b' -> out.append("\\b")
            '\u000C' -> out.append("\\f")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (c.code < 0x20) {
                out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
            } else {
                out.append(c)
            }
        }
    }
    return out.append('"').toString()
}
