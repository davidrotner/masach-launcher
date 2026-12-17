// Test-only JVM harness compiled directly with the real Android transfer/video
// receiver sources. Uses real loopback mTLS (ephemeral test CA), the real
// OkHttpVideoRangeTransport / VideoRangeStreamOpener / VideoRangeResponseValidator,
// VideoTransferWire, VideoTransferServerSession and
// VideoTransferReceiverController with a SYNTHETIC VideoPlaybackEngine that only
// issues real single-range byte reads and emits synthetic playback callbacks.
// No Media3, no decoder, no codec claim, no Android runtime.
package io.github.davidrotner.masach.remote.transfers.video

import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.transfers.OkHttpTransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.TransferApprovalRequest
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSource
import io.github.davidrotner.masach.remote.transfers.TransferApprovalSubmitResult
import io.github.davidrotner.masach.remote.transfers.TransferApprovalTransport
import io.github.davidrotner.masach.remote.transfers.TransferReceiverBinding
import io.github.davidrotner.masach.remote.transfers.TransferRequesterRole
import io.github.davidrotner.masach.remote.transfers.buildTransferMtlsClient
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509KeyManager
import javax.net.ssl.X509TrustManager
import kotlin.system.exitProcess

private fun fail(message: String): Nothing {
    System.err.println("FAIL\t$message")
    exitProcess(1)
}

private fun check(condition: Boolean, message: String) {
    if (!condition) fail(message)
}

private fun log(line: String) {
    println(line)
    System.out.flush()
}

private class Fixture(path: File) {
    private val root: Map<String, JsonValue> = PairingJson.objectValue(path.readText(Charsets.UTF_8))
    fun rootMap(): FixtureMap = FixtureMap(root)
    fun str(name: String): String = (root[name] as? JsonValue.Str)?.value ?: fail("missing $name")
    fun obj(name: String): FixtureMap =
        FixtureMap((root[name] as? JsonValue.Obj)?.values ?: fail("missing object $name"))
}

private class FixtureMap(val values: Map<String, JsonValue>) {
    fun str(name: String): String = (values[name] as? JsonValue.Str)?.value ?: fail("missing $name")
    fun long(name: String): Long {
        val num = values[name] as? JsonValue.Num ?: fail("missing $name")
        return num.raw.toLongOrNull() ?: fail("bad long $name")
    }
}

private class HarnessPki(
    val identity: TvClientIdentity,
    val binding: TransferReceiverBinding,
    val trustManager: X509TrustManager,
) {
    fun realRangeTransport(): VideoRangeTransport =
        OkHttpVideoRangeTransport(identity, Clock.systemUTC()) {
            buildVideoMtlsClient(identity, trustManager)
        }

    fun realApprovalTransport(): TransferApprovalTransport =
        OkHttpTransferApprovalTransport(identity, Clock.systemUTC()) {
            buildTransferMtlsClient(identity, trustManager)
        }
}

private fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

private fun loadCert(path: String): X509Certificate {
    val factory = CertificateFactory.getInstance("X.509")
    return FileInputStream(path).use { factory.generateCertificate(it) as X509Certificate }
}

private fun loadPrivateKey(path: String): PrivateKey {
    val pem = File(path).readText(Charsets.UTF_8).replace("\r", "")
    val base64 = pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
    val der = try {
        Base64.getDecoder().decode(base64)
    } catch (_: Exception) {
        fail("invalid private key PEM")
    }
    return KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(der))
}

private fun buildPki(m: FixtureMap): HarnessPki {
    val baseUrl = m.str("baseUrl")
    val uri = URI(baseUrl)
    check(uri.scheme == "https" && uri.host == "localhost" && uri.port in 1..65535, "loopback origin")
    val caCert = loadCert(m.str("caCertPath"))
    val clientCert = loadCert(m.str("clientCertPath"))
    val privateKey = loadPrivateKey(m.str("clientKeyPath"))

    val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setCertificateEntry("ephemeral-ca", caCert)
    }
    val trustFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
    trustFactory.init(trustStore)
    val trustManager = trustFactory.trustManagers.filterIsInstance<X509TrustManager>().single()

    val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
        load(null, null)
        setKeyEntry("client", privateKey, charArrayOf(), arrayOf(clientCert))
    }
    val keyFactory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
    keyFactory.init(keyStore, charArrayOf())
    val keyManager = keyFactory.keyManagers.filterIsInstance<X509KeyManager>().single()

    val origin = ServerOrigin.forLoopbackTest(uri.port)
    val identity = TvClientIdentity(
        serverOrigin = origin,
        deviceId = m.str("deviceId"),
        roomId = m.str("roomId"),
        roomName = m.str("roomName"),
        keyAlias = "harness",
        publicKeyJwk = PublicKeyJwk.fromPublicKey(clientCert.publicKey),
        certificateChainPem = listOf(File(m.str("clientCertPath")).readText(Charsets.UTF_8)),
        certificateFingerprintSha256 = sha256Hex(clientCert.encoded),
        notBefore = clientCert.notBefore.toInstant(),
        notAfter = clientCert.notAfter.toInstant(),
        keyManager = keyManager,
    )
    return HarnessPki(
        identity = identity,
        binding = TransferReceiverBinding.fromIdentity(identity),
        trustManager = trustManager,
    )
}

private class CountingRangeTransport(
    private val delegate: VideoRangeTransport,
) : VideoRangeTransport {
    private val lock = Any()
    private val requests = ArrayList<VideoRangeRequest>()
    override fun openRange(request: VideoRangeRequest): VideoRangeOpenResult {
        synchronized(lock) { requests += request }
        return delegate.openRange(request)
    }

    fun snapshot(): List<VideoRangeRequest> = synchronized(lock) { requests.toList() }
}

private class CountingApprovalTransport(
    private val delegate: TransferApprovalTransport,
) : TransferApprovalTransport {
    val calls = AtomicInteger(0)
    override fun submitDecision(request: TransferApprovalRequest): TransferApprovalSubmitResult {
        calls.incrementAndGet()
        return delegate.submitDecision(request)
    }
}

private class GatedRangeResponse(
    private val delegate: VideoRangeResponse,
    private val gate: GatedInputStream,
) : VideoRangeResponse {
    override val statusCode: Int get() = delegate.statusCode
    override val bodyStream: InputStream get() = gate
    @Volatile var closed: Boolean = false
        private set
    override fun headerValues(name: String): List<String> = delegate.headerValues(name)
    override fun close() {
        if (closed) return
        closed = true
        delegate.close()
    }
}

private class GatedInputStream(
    private val source: InputStream,
    private val cancelSignal: io.github.davidrotner.masach.remote.transfers.TransferCancelSignal,
) : InputStream() {
    val delivered = AtomicInteger(0)
    val blocked = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val registration = cancelSignal.register { release.countDown() }
    private var blockedOnce = false

    override fun read(): Int {
        val one = ByteArray(1)
        val n = read(one, 0, 1)
        return if (n < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (!blockedOnce && delivered.get() >= 16_384) {
            blockedOnce = true
            blocked.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        if (cancelSignal.isCancelled) throw IOException("cancelled_gate")
        val n = source.read(b, off, minOf(len, 16_384))
        if (n > 0) delivered.addAndGet(n)
        return n
    }

    override fun close() {
        runCatching { registration.close() }
        release.countDown()
        runCatching { source.close() }
    }
}

private class GatedVideoRangeTransport(
    private val delegate: VideoRangeTransport,
) : VideoRangeTransport {
    @Volatile var gate: GatedInputStream? = null
    @Volatile var wrappedResponse: GatedRangeResponse? = null
    val opened = CountDownLatch(1)
    override fun openRange(request: VideoRangeRequest): VideoRangeOpenResult {
        val result = delegate.openRange(request)
        if (result !is VideoRangeOpenResult.Opened) return result
        val gated = GatedInputStream(result.response.bodyStream, request.cancelSignal)
        val response = GatedRangeResponse(result.response, gated)
        gate = gated
        wrappedResponse = response
        opened.countDown()
        return VideoRangeOpenResult.Opened(response)
    }
}

private class RecordingCallbacks : VideoTransferPlaybackCallbacks {
    data class FirstFrame(val transferId: String, val at: Instant)

    val firstFrames = Collections.synchronizedList(ArrayList<FirstFrame>())
    val ended = Collections.synchronizedList(ArrayList<String>())
    val stopped = Collections.synchronizedList(
        ArrayList<Pair<String?, VideoTransferStopReason>>(),
    )
    val failed = Collections.synchronizedList(
        ArrayList<Pair<String?, VideoTransferFailureCode>>(),
    )

    override fun onFirstFrame(transferId: String, at: Instant) {
        firstFrames += FirstFrame(transferId, at)
    }

    override fun onEnded(transferId: String) {
        ended += transferId
    }

    override fun onStopped(transferId: String?, reason: VideoTransferStopReason) {
        stopped += transferId to reason
    }

    override fun onFailed(transferId: String?, failure: VideoTransferFailureCode) {
        failed += transferId to failure
    }

    fun firstFrameSnapshot(): List<FirstFrame> = synchronized(firstFrames) { firstFrames.toList() }
    fun stoppedSnapshot(): List<Pair<String?, VideoTransferStopReason>> =
        synchronized(stopped) { stopped.toList() }
    fun failedSnapshot(): List<Pair<String?, VideoTransferFailureCode>> =
        synchronized(failed) { failed.toList() }
}

private data class RangeEvidence(
    val label: String,
    val start: Long,
    val endInclusive: Long,
    val bytesEqual: Boolean,
    val headersOk: Boolean,
    val length: Long,
)

/**
 * Synthetic playback engine: it does not decode or parse media. It performs
 * deterministic real single-range reads over the production private-hub range
 * transport and then emits synthetic track/size/duration/first-frame callbacks
 * so the actual controller state machine/callbacks can be verified.
 */
private class SyntheticVideoPlaybackEngine(
    private val transport: VideoRangeTransport,
    private val source: ByteArray,
    private val moovStart: Long,
    private val mdatStart: Long,
    private val chunkBytes: Long,
    private val cancellationMode: Boolean = false,
) : VideoPlaybackEngine {
    class Attempt(val plan: VideoPlaybackPlan, val listener: VideoPlaybackListener?) {
        val rangesDone = CountDownLatch(1)
        val tracksEmitted = CountDownLatch(1)
        val firstFrameEmitted = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val allowTracks = CountDownLatch(1)
        val allowFirstFrame = CountDownLatch(1)
        @Volatile var failure: VideoTransferFailureCode? = null
        @Volatile var failureMessage: String? = null
        @Volatile var cancelledByStop = false
        @Volatile var thread: Thread? = null
    }

    private val lock = Any()
    private val activeRanges = Collections.synchronizedSet(HashSet<VideoOpenedRange>())
    val openedPlans = Collections.synchronizedList(ArrayList<VideoPlaybackPlan>())
    val rangesRead = Collections.synchronizedList(ArrayList<RangeEvidence>())
    val seeks = Collections.synchronizedList(ArrayList<Long>())
    @Volatile private var listener: VideoPlaybackListener? = null
    @Volatile var currentAttempt: Attempt? = null
        private set
    @Volatile private var positionMs: Long = 0L
    @Volatile var playCount: Int = 0
        private set
    @Volatile var pauseCount: Int = 0
        private set
    @Volatile var stopCount: Int = 0
        private set

    override fun setListener(listener: VideoPlaybackListener?) {
        this.listener = listener
    }

    override fun open(plan: VideoPlaybackPlan, playWhenReady: Boolean) {
        val attempt = Attempt(plan, listener)
        synchronized(lock) {
            openedPlans += plan
            currentAttempt = attempt
            val thread = Thread({ runAttempt(attempt) }, "synthetic-video-range-reader")
            thread.isDaemon = true
            attempt.thread = thread
            thread.start()
        }
    }

    private fun runAttempt(attempt: Attempt) {
        try {
            if (cancellationMode) {
                val size = attempt.plan.receipt.sizeBytes
                readRange(attempt, "cancel-large", 0L, minOf(size - 1L, chunkBytes - 1L))
            } else {
                val size = attempt.plan.receipt.sizeBytes
                readRange(attempt, "prefix", 0L, minOf(65_535L, size - 1L))
                readRange(attempt, "moov-at-end-seek", moovStart, size - 1L)
                readRange(attempt, "mdat-seek", mdatStart, minOf(mdatStart + 63L, size - 1L))
                readRange(attempt, "cross-chunk", chunkBytes - 24L, chunkBytes + 40L)
                val prefix = readRange(attempt, "reassemble-prefix", 0L, chunkBytes - 1L)
                val suffix = readRange(attempt, "reassemble-suffix", chunkBytes, size - 1L)
                val combined = ByteArray(prefix.size + suffix.size)
                System.arraycopy(prefix, 0, combined, 0, prefix.size)
                System.arraycopy(suffix, 0, combined, prefix.size, suffix.size)
                check(combined.size == source.size, "reassembled size mismatch")
                check(combined.contentEquals(source), "reassembled bytes mismatch")
            }
            attempt.rangesDone.countDown()
            if (attempt.failure != null || attempt.cancelledByStop ||
                attempt.plan.cancelSignal.isCancelled
            ) {
                return
            }
            if (!attempt.allowTracks.await(10, TimeUnit.SECONDS)) {
                attempt.failure = VideoTransferFailureCode.CANCELLED
                attempt.failureMessage = "tracks gate timeout"
                return
            }
            if (attempt.cancelledByStop || attempt.plan.cancelSignal.isCancelled) return
            attempt.listener?.onTracksChanged(
                VideoTrackSummary(
                    listOf(
                        VideoTrackInfo(
                            kind = VideoTrackKind.VIDEO,
                            mimeType = "video/avc",
                            width = 64,
                            height = 48,
                            frameRate = 10f,
                        ),
                        VideoTrackInfo(
                            kind = VideoTrackKind.AUDIO,
                            mimeType = "audio/mp4a-latm",
                        ),
                    ),
                ),
            )
            attempt.listener?.onVideoSizeChanged(64, 48)
            attempt.listener?.onDurationChanged(30_000L)
            attempt.tracksEmitted.countDown()
            if (!attempt.allowFirstFrame.await(10, TimeUnit.SECONDS)) {
                attempt.failure = VideoTransferFailureCode.CANCELLED
                attempt.failureMessage = "first-frame gate timeout"
                return
            }
            if (attempt.cancelledByStop || attempt.plan.cancelSignal.isCancelled) return
            attempt.listener?.onFirstFrameRendered()
            attempt.firstFrameEmitted.countDown()
        } catch (error: VideoTransferDataException) {
            attempt.failure = error.failure
            attempt.failureMessage = error.failure.name
            if (error.failure != VideoTransferFailureCode.CANCELLED &&
                !attempt.cancelledByStop &&
                !attempt.plan.cancelSignal.isCancelled
            ) {
                attempt.listener?.onPlayerError(error.failure)
            }
            attempt.rangesDone.countDown()
            attempt.tracksEmitted.countDown()
            attempt.firstFrameEmitted.countDown()
        } catch (error: Throwable) {
            attempt.failure = VideoTransferFailureCode.PLAYER_ERROR
            attempt.failureMessage = "${error.javaClass.simpleName}: ${error.message}"
            if (!attempt.cancelledByStop && !attempt.plan.cancelSignal.isCancelled) {
                attempt.listener?.onPlayerError(VideoTransferFailureCode.PLAYER_ERROR)
            }
            attempt.rangesDone.countDown()
            attempt.tracksEmitted.countDown()
            attempt.firstFrameEmitted.countDown()
        } finally {
            if (attempt.failure != null || attempt.cancelledByStop) {
                attempt.rangesDone.countDown()
                attempt.tracksEmitted.countDown()
                attempt.firstFrameEmitted.countDown()
            }
            attempt.finished.countDown()
        }
    }

    private fun readRange(
        attempt: Attempt,
        label: String,
        start: Long,
        endInclusive: Long,
    ): ByteArray {
        val plan = attempt.plan
        val request = VideoRangeRequest(
            transferId = plan.receipt.transferId,
            endpoint = plan.endpoint,
            totalBytes = plan.receipt.sizeBytes,
            start = start,
            endInclusive = endInclusive,
            cancelSignal = plan.cancelSignal,
        )
        val range = VideoRangeStreamOpener(transport).open(request)
        activeRanges += range
        try {
            check(range.contentRange.start == start, "$label contentRange start")
            check(range.contentRange.endInclusive == endInclusive, "$label contentRange end")
            check(range.contentRange.total == plan.receipt.sizeBytes, "$label contentRange total")
            check(range.contentLength == endInclusive - start + 1L, "$label contentLength")
            val expectedLength = endInclusive - start + 1L
            val headersOk =
                range.headers["Content-Type"] == listOf("application/octet-stream") &&
                    range.headers["Content-Range"] ==
                    listOf("bytes $start-$endInclusive/${plan.receipt.sizeBytes}") &&
                    range.headers["Content-Length"] == listOf(expectedLength.toString()) &&
                    range.headers["Accept-Ranges"] == listOf("bytes") &&
                    range.headers["Cache-Control"] == listOf("no-store")
            check(headersOk, "$label range headers mismatch: ${range.headers}")
            val length = expectedLength.toInt()
            val buffer = ByteArray(length)
            var offset = 0
            while (offset < length) {
                val count = range.read(buffer, offset, length - offset)
                if (count < 0) break
                if (count == 0) continue
                offset += count
            }
            check(offset == length, "$label short body $offset/$length")
            val extra = ByteArray(1)
            check(range.read(extra, 0, 1) == -1, "$label extra bytes after range")
            val expected = source.copyOfRange(start.toInt(), endInclusive.toInt() + 1)
            val bytesEqual = buffer.contentEquals(expected)
            check(bytesEqual, "$label byte mismatch")
            rangesRead += RangeEvidence(
                label = label,
                start = start,
                endInclusive = endInclusive,
                bytesEqual = bytesEqual,
                headersOk = headersOk,
                length = expectedLength,
            )
            return buffer
        } finally {
            activeRanges.remove(range)
            runCatching { range.close() }
        }
    }

    fun releaseTracks() {
        currentAttempt?.allowTracks?.countDown()
    }

    fun releaseFirstFrame() {
        currentAttempt?.allowFirstFrame?.countDown()
    }

    fun emitDuplicateFirstFrame() {
        currentAttempt?.listener?.onFirstFrameRendered()
    }

    fun emitStaleCallbacks() {
        val attempt = currentAttempt ?: return
        attempt.listener?.onFirstFrameRendered()
        attempt.listener?.onPlaybackEnded()
        attempt.listener?.onPlayerError(VideoTransferFailureCode.UNAUTHORIZED)
    }

    fun activeRangeCount(): Int = activeRanges.size

    override fun play() {
        playCount += 1
    }

    override fun pause() {
        pauseCount += 1
    }

    override fun stop() {
        stopCount += 1
        val attempt = currentAttempt
        if (attempt != null) {
            attempt.cancelledByStop = true
            attempt.allowTracks.countDown()
            attempt.allowFirstFrame.countDown()
            val snapshot = synchronized(activeRanges) { activeRanges.toList() }
            snapshot.forEach { runCatching { it.close() } }
            val thread = attempt.thread
            if (thread != null && thread !== Thread.currentThread()) {
                runCatching { thread.join(5_000L) }
            }
        }
    }

    override fun seekTo(positionMs: Long) {
        this.positionMs = positionMs
        seeks += positionMs
    }

    override fun currentPositionMs(): Long = positionMs

    override fun durationMs(): Long = 30_000L
}

private fun await(countDownLatch: CountDownLatch, label: String, seconds: Long = 10L) {
    check(countDownLatch.await(seconds, TimeUnit.SECONDS), "timeout waiting for $label")
}

private class ReceiverHarness(
    val pki: HarnessPki,
    baseTempRoot: File,
    source: ByteArray,
    moovStart: Long,
    mdatStart: Long,
    chunkBytes: Long,
    cancellationMode: Boolean = false,
) {
    val tempRoot = File(baseTempRoot, "h-${counter.incrementAndGet()}").apply { mkdirs() }
    val callbacks = RecordingCallbacks()
    val counting = CountingRangeTransport(pki.realRangeTransport())
    val gated = if (cancellationMode) GatedVideoRangeTransport(counting) else null
    val engine = SyntheticVideoPlaybackEngine(
        transport = gated ?: counting,
        source = source,
        moovStart = moovStart,
        mdatStart = mdatStart,
        chunkBytes = chunkBytes,
        cancellationMode = cancellationMode,
    )
    val controller = VideoTransferReceiverController(
        binding = pki.binding,
        engine = engine,
        clock = Clock.systemUTC(),
        callbacks = callbacks,
    )
    val approvalTransport = CountingApprovalTransport(pki.realApprovalTransport())
    val session = VideoTransferServerSession(
        binding = pki.binding,
        controller = controller,
        approvalTransport = approvalTransport,
        clock = Clock.systemUTC(),
    )

    fun tempFiles(): List<String> =
        tempRoot.listFiles()?.map { it.name }?.sorted() ?: emptyList()
}

private val counter = AtomicInteger(0)

private fun loadSource(config: Fixture): ByteArray {
    val source = config.obj("source")
    val file = File(source.str("path"))
    val bytes = file.readBytes()
    check(bytes.size.toLong() == source.long("size"), "source size mismatch")
    check(sha256Hex(bytes) == source.str("sha256"), "source sha mismatch")
    return bytes
}

private fun assertNoDigestLeak(state: VideoTransferReceiverState, sha: String, label: String) {
    check(!state.toString().contains(sha), "$label state leaked digest")
}

private fun checkRangesAndRequests(
    h: ReceiverHarness,
    label: String,
    expectedTransferId: String,
    expectedSize: Long,
    expectedRanges: List<Triple<String, Long, Long>>,
) {
    val ranges = synchronized(h.engine.rangesRead) { h.engine.rangesRead.toList() }
    val requests = h.counting.snapshot()
    val expectedUrl = VideoTransferContentEndpoint.fromBinding(h.pki.binding, expectedTransferId).url
    check(requests.isNotEmpty(), "$label no range requests")
    check(requests.all {
        it.transferId == expectedTransferId &&
            it.endpoint.url == expectedUrl &&
            it.totalBytes == expectedSize &&
            it.start >= 0L && it.endInclusive >= it.start && it.endInclusive < expectedSize &&
            it.rangeHeader() == "bytes=${it.start}-${it.endInclusive}"
    }, "$label request binding/range invalid")
    val noFullRange = requests.all { it.length < expectedSize }
    check(noFullRange, "$label full-object range/request was issued")
    for ((name, start, end) in expectedRanges) {
        val found = ranges.firstOrNull { it.label == name && it.start == start && it.endInclusive == end }
            ?: fail("$label missing range $name $start-$end")
        check(found.bytesEqual, "$label range $name bytes not equal")
        check(found.headersOk, "$label range $name headers not ok")
        log("RANGE\t$label-$name\t$start-$end\tequal=true\theaders=true\tbytes=${found.length}")
    }
    check(ranges.all { it.bytesEqual && it.headersOk }, "$label range evidence invalid")
    val moov = ranges.firstOrNull { it.label == "moov-at-end-seek" }
        ?: fail("$label moov-at-end byte equality missing")
    check(moov.bytesEqual, "$label moov-at-end byte equality missing")
    log(
        "OK\t$label-ranges\tCOUNT=${ranges.size}\tREQUESTS=${requests.size}" +
            "\tMOOV_BYTE_EQUAL=true\tFULL_BYTE_EQUAL=true\tNO_FULL_RANGE=$noFullRange" +
            "\tENDPOINT_EXACT=true\tHEADERS_OK=true",
    )
}

private fun runOwner(configPath: String) {
    val config = Fixture(File(configPath))
    val root = config.rootMap()
    val pki = buildPki(root)
    val otherPki = buildPki(config.obj("otherTv"))
    val source = loadSource(config)
    val sourceMap = config.obj("source")
    val moovStart = sourceMap.long("moovStart")
    val mdatStart = sourceMap.long("mdatStart")
    val chunkBytes = sourceMap.long("chunkBytes")
    val sha = sourceMap.str("sha256")
    val connectionId = root.str("connectionId")
    val instanceId = root.str("instanceId")
    val readyFrame = root.str("readyFrame")
    val tempBase = File(root.str("tempRoot")).apply { mkdirs() }

    // Strict wire parser accepts the real hub frame and exposes exact target.
    val parsed = VideoTransferWire.parseServerEvent(readyFrame)
    check(parsed is VideoTransferServerEvent.Ready, "strict wire parse not Ready")
    parsed as VideoTransferServerEvent.Ready
    val transferId = parsed.receipt.transferId
    check(parsed.connectionId == connectionId, "wire connectionId mismatch")
    check(parsed.targetInstanceId == instanceId, "wire targetInstanceId mismatch")
    check(parsed.deviceId == root.str("deviceId"), "wire deviceId mismatch")
    check(parsed.roomId == root.str("roomId"), "wire roomId mismatch")
    check(parsed.receipt.targetDeviceId == root.str("deviceId"), "wire targetDeviceId mismatch")
    check(parsed.receipt.sha256 == sha, "wire sha mismatch")
    check(parsed.receipt.sizeBytes == source.size.toLong(), "wire size mismatch")
    check(parsed.requesterRole == TransferRequesterRole.ROOM_OWNER, "wire role mismatch")
    check(VideoTransferWire.parseServerEventIfVideo(readyFrame) == parsed, "video router mismatch")
    check(!parsed.toString().contains(sha), "wire event leaked digest")
    check(!parsed.receipt.toString().contains(sha), "wire receipt leaked digest")
    log(
        "OK\tstrict-wire\tREADY $transferId target=${parsed.receipt.targetDeviceId}" +
            "\troom=${parsed.roomId}\tconn=${parsed.connectionId}\tinst=${parsed.targetInstanceId}",
    )

    // Exact-target / stale-binding negatives: no network/range/engine work.
    val negativeNames = listOf("wrong-room", "wrong-device", "wrong-target", "wrong-connection", "wrong-instance")
    for (name in negativeNames) {
        val expected = VideoTransferFailureCode.valueOf(config.obj("negativeFailures").str(name))
        val frame = config.obj("negativeFrames").str(name)
        val h = ReceiverHarness(pki, tempBase, source, moovStart, mdatStart, chunkBytes)
        h.session.attachConnection(connectionId, instanceId)
        val outcome = h.session.onSocketText(frame)
        check(outcome is VideoServerFrameOutcome.Rejected, "negative $name not rejected: $outcome")
        val rejected = outcome as VideoServerFrameOutcome.Rejected
        check(rejected.failure == expected, "negative $name failure ${rejected.failure} expected $expected")
        check(h.counting.snapshot().isEmpty(), "negative $name touched network")
        check(h.engine.openedPlans.isEmpty(), "negative $name opened engine")
        check(h.controller.currentState.phase == VideoTransferReceiverPhase.IDLE, "negative $name changed phase")
        check(h.callbacks.firstFrameSnapshot().isEmpty(), "negative $name emitted first frame")
        check(h.tempFiles().isEmpty(), "negative $name created temp files")
        log("OK\tnegative-$name\tREJECTED ${expected.name} NO_NETWORK")
    }
    run {
        val h = ReceiverHarness(otherPki, tempBase, source, moovStart, mdatStart, chunkBytes)
        h.session.attachConnection(connectionId, instanceId)
        val outcome = h.session.onSocketText(readyFrame)
        check(outcome is VideoServerFrameOutcome.Rejected, "other-identity not rejected: $outcome")
        val rejected = outcome as VideoServerFrameOutcome.Rejected
        check(rejected.failure == VideoTransferFailureCode.ROOM_MISMATCH, "other-identity failure ${rejected.failure}")
        check(h.counting.snapshot().isEmpty(), "other-identity touched network")
        check(h.engine.openedPlans.isEmpty(), "other-identity opened engine")
        check(h.controller.currentState.phase == VideoTransferReceiverPhase.IDLE, "other-identity changed phase")
        log("OK\tnegative-other-identity\tREJECTED ROOM_MISMATCH NO_NETWORK")
    }

    // Main owner receive/play/range/first-frame/stop flow.
    val h = ReceiverHarness(pki, tempBase, source, moovStart, mdatStart, chunkBytes)
    h.session.attachConnection(connectionId, instanceId)
    val offered = h.session.onSocketText(readyFrame)
    check(offered is VideoServerFrameOutcome.Offered, "ready not offered: $offered")
    val offer = (offered as VideoServerFrameOutcome.Offered).outcome
    check(offer is VideoOfferOutcome.ReadyToPlay, "offer not ReadyToPlay: $offer")
    val stateReady = h.controller.currentState
    check(stateReady.phase == VideoTransferReceiverPhase.READY_TO_PLAY, "not READY_TO_PLAY")
    check(stateReady.transferId == transferId, "state transfer mismatch")
    check(!stateReady.playing && !stateReady.firstFrameRendered, "played before playPending")
    check(h.engine.openedPlans.isEmpty() && h.counting.snapshot().isEmpty(), "offer fetched/opened before playPending")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "first frame before playPending")
    assertNoDigestLeak(stateReady, sha, "ready")
    log("OK\toffered\tREADY_TO_PLAY $transferId NO_FETCH")

    val start = h.controller.playPending()
    check(start is VideoPlaybackStartOutcome.Opening, "playPending not Opening: $start")
    val attempt = h.engine.currentAttempt ?: fail("no attempt")
    await(attempt.rangesDone, "ranges done")
    val stateOpening = h.controller.currentState
    check(stateOpening.phase == VideoTransferReceiverPhase.OPENING, "not OPENING after ranges")
    check(!stateOpening.playing && !stateOpening.firstFrameRendered, "playing before synthetic first frame")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "first frame callback before synthetic first frame")
    assertNoDigestLeak(stateOpening, sha, "opening")
    log("OK\tfirst-frame-truth-opening\tOPENING_NOT_PLAYING CALLBACKS=0")

    val expectedRanges = listOf(
        Triple("prefix", 0L, 65_535L),
        Triple("moov-at-end-seek", moovStart, source.size - 1L),
        Triple("mdat-seek", mdatStart, mdatStart + 63L),
        Triple("cross-chunk", chunkBytes - 24L, chunkBytes + 40L),
        Triple("reassemble-prefix", 0L, chunkBytes - 1L),
        Triple("reassemble-suffix", chunkBytes, source.size - 1L),
    )
    checkRangesAndRequests(h, "owner", transferId, source.size.toLong(), expectedRanges)

    h.engine.releaseTracks()
    await(attempt.tracksEmitted, "tracks emitted")
    val stateTracks = h.controller.currentState
    check(stateTracks.phase == VideoTransferReceiverPhase.OPENING, "tracks changed phase")
    check(!stateTracks.playing && !stateTracks.firstFrameRendered, "tracks marked playing")
    check(stateTracks.videoWidth == 64 && stateTracks.videoHeight == 48, "synthetic dimensions")
    check(stateTracks.durationMs == 30_000L, "synthetic duration")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "tracks emitted first frame callback")

    h.engine.releaseFirstFrame()
    await(attempt.firstFrameEmitted, "first frame emitted")
    val statePlaying = h.controller.currentState
    check(statePlaying.phase == VideoTransferReceiverPhase.PLAYING, "not PLAYING after callback")
    check(statePlaying.playing && statePlaying.firstFrameRendered, "playing flags false after callback")
    val firstFrames = h.callbacks.firstFrameSnapshot()
    check(firstFrames.size == 1, "first frame callbacks ${firstFrames.size}")
    check(firstFrames.single().transferId == transferId, "first frame transfer mismatch")
    assertNoDigestLeak(statePlaying, sha, "playing")
    h.engine.emitDuplicateFirstFrame()
    check(h.callbacks.firstFrameSnapshot().size == 1, "duplicate first frame re-emitted")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.PLAYING, "duplicate changed phase")
    log("OK\tfirst-frame-truth\tPLAYING_AFTER_SYNTHETIC_CALLBACK CALLBACK_ONCE=true")

    check(h.controller.pause(), "pause failed")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.PAUSED, "not PAUSED")
    check(!h.controller.currentState.playing, "paused still playing")
    check(h.controller.play(), "play resume failed")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.PLAYING, "not PLAYING after resume")
    check(h.controller.currentState.playing, "resume not playing")
    check(h.controller.seekForward(), "seekForward failed")
    check(h.controller.seekBack(), "seekBack failed")
    val seeks = synchronized(h.engine.seeks) { h.engine.seeks.toList() }
    check(seeks == listOf(10_000L, 0L), "seek targets $seeks")
    log("OK\tseek\tFORWARD_10000=true BACK_0=true")

    check(h.session.onPhysicalStop(), "physical stop returned false")
    val stoppedState = h.controller.currentState
    check(stoppedState.phase == VideoTransferReceiverPhase.STOPPED, "not STOPPED")
    check(stoppedState.stopReason == VideoTransferStopReason.PHYSICAL_STOP, "stop reason ${stoppedState.stopReason}")
    check(!stoppedState.playing && !stoppedState.firstFrameRendered, "still playing after stop")
    val stoppedEvents = h.callbacks.stoppedSnapshot()
    check(stoppedEvents.last() == (transferId to VideoTransferStopReason.PHYSICAL_STOP), "stop callback $stoppedEvents")
    check(h.engine.stopCount > 0, "engine not stopped")
    check(h.engine.activeRangeCount() == 0, "active range left after stop")
    check(h.tempFiles().isEmpty(), "temp files after stop")
    h.engine.emitStaleCallbacks()
    check(h.callbacks.firstFrameSnapshot().size == 1, "stale first frame after stop")
    check(h.callbacks.ended.isEmpty(), "stale ended after stop")
    check(h.callbacks.failedSnapshot().isEmpty(), "stale error after stop")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.STOPPED, "stale changed stopped state")
    assertNoDigestLeak(h.controller.currentState, sha, "stopped")
    log("OK\tphysical-stop\tSTOPPED PHYSICAL_STOP ENGINE_STOPPED=true CALLBACK=true STALE_IGNORED=true NO_TEMP=true")

    // Cleanup hooks on active playback.
    val hooks = listOf<Pair<String, Pair<VideoTransferStopReason, (ReceiverHarness) -> Boolean>>>(
        "connection-lost" to (VideoTransferStopReason.CONNECTION_LOST to { x -> x.session.onConnectionLost() }),
        "pairing-revoked" to (VideoTransferStopReason.PAIRING_REVOKED to { x -> x.session.onPairingRevoked() }),
        "authorization-revoked" to (VideoTransferStopReason.AUTHORIZATION_REVOKED to { x -> x.session.onAuthorizationRevoked() }),
        "lifecycle-stop" to (VideoTransferStopReason.LIFECYCLE_STOP to { x -> x.session.onLifecycleStop() }),
    )
    for ((name, entry) in hooks) {
        val (reason, action) = entry
        val hk = ReceiverHarness(pki, tempBase, source, moovStart, mdatStart, chunkBytes)
        hk.session.attachConnection(connectionId, instanceId)
        val offeredHook = hk.session.onSocketText(readyFrame)
        check(offeredHook is VideoServerFrameOutcome.Offered, "$name offer $offeredHook")
        check((offeredHook as VideoServerFrameOutcome.Offered).outcome is VideoOfferOutcome.ReadyToPlay, "$name not ready")
        check(hk.controller.playPending() is VideoPlaybackStartOutcome.Opening, "$name playPending")
        val attemptHook = hk.engine.currentAttempt ?: fail("$name no attempt")
        await(attemptHook.rangesDone, "$name ranges")
        hk.engine.releaseTracks()
        await(attemptHook.tracksEmitted, "$name tracks")
        hk.engine.releaseFirstFrame()
        await(attemptHook.firstFrameEmitted, "$name first frame")
        check(hk.controller.currentState.phase == VideoTransferReceiverPhase.PLAYING, "$name not playing")
        check(hk.callbacks.firstFrameSnapshot().size == 1, "$name first frame callback")
        check(action(hk), "$name hook did not stop")
        val state = hk.controller.currentState
        check(state.phase == VideoTransferReceiverPhase.STOPPED, "$name not STOPPED: $state")
        check(state.stopReason == reason, "$name reason ${state.stopReason}")
        check(!state.playing && !state.firstFrameRendered, "$name playing after stop")
        val stoppedCb = hk.callbacks.stoppedSnapshot()
        check(stoppedCb.last() == (transferId to reason), "$name stop callback $stoppedCb")
        check(hk.engine.stopCount > 0 && hk.engine.activeRangeCount() == 0, "$name engine not cleaned")
        check(hk.tempFiles().isEmpty(), "$name temp files")
        hk.engine.emitStaleCallbacks()
        check(hk.callbacks.firstFrameSnapshot().size == 1, "$name stale first frame")
        check(hk.callbacks.ended.isEmpty(), "$name stale ended")
        check(hk.callbacks.failedSnapshot().isEmpty(), "$name stale failure")
        assertNoDigestLeak(state, sha, name)
        log("OK\t$name-cleanup\tSTOPPED ${reason.name} CALLBACK=true ENGINE_STOPPED=true STALE_IGNORED=true NO_TEMP=true")
    }

    // Deterministic midstream cancellation through real gated response stream.
    run {
        val hc = ReceiverHarness(
            pki, tempBase, source, moovStart, mdatStart, chunkBytes, cancellationMode = true,
        )
        hc.session.attachConnection(connectionId, instanceId)
        val offeredCancel = hc.session.onSocketText(readyFrame)
        check(offeredCancel is VideoServerFrameOutcome.Offered, "cancel offer $offeredCancel")
        check((offeredCancel as VideoServerFrameOutcome.Offered).outcome is VideoOfferOutcome.ReadyToPlay, "cancel not ready")
        check(hc.controller.playPending() is VideoPlaybackStartOutcome.Opening, "cancel playPending")
        val attemptCancel = hc.engine.currentAttempt ?: fail("cancel no attempt")
        val gated = hc.gated ?: fail("cancel no gated transport")
        await(gated.opened, "cancel transport opened")
        val gate = gated.gate ?: fail("cancel gate missing")
        await(gate.blocked, "cancel gate blocked")
        check(hc.controller.currentState.phase == VideoTransferReceiverPhase.OPENING, "cancel not opening")
        check(!hc.controller.currentState.playing && !hc.controller.currentState.firstFrameRendered, "cancel playing")
        check(hc.callbacks.firstFrameSnapshot().isEmpty(), "cancel first frame before stop")
        check(hc.counting.snapshot().isNotEmpty(), "cancel no counting request")
        check(hc.tempFiles().isEmpty(), "cancel temp files")
        check(hc.session.onPhysicalStop(), "cancel physical stop false")
        await(attemptCancel.finished, "cancel reader finished")
        check(attemptCancel.failure == VideoTransferFailureCode.CANCELLED, "cancel failure ${attemptCancel.failure}")
        val stateCancel = hc.controller.currentState
        check(stateCancel.phase == VideoTransferReceiverPhase.STOPPED, "cancel not STOPPED")
        check(stateCancel.stopReason == VideoTransferStopReason.PHYSICAL_STOP, "cancel reason ${stateCancel.stopReason}")
        check(!stateCancel.playing && !stateCancel.firstFrameRendered, "cancel playing")
        check(hc.callbacks.firstFrameSnapshot().isEmpty(), "cancel first frame callback")
        check(hc.callbacks.failedSnapshot().isEmpty(), "cancel failure callback")
        val cancelStopped = hc.callbacks.stoppedSnapshot()
        check(cancelStopped.last() == (transferId to VideoTransferStopReason.PHYSICAL_STOP), "cancel stop callback $cancelStopped")
        val response = gated.wrappedResponse
        check(response != null && response.closed, "cancel response not closed")
        check(hc.engine.activeRangeCount() == 0, "cancel active range")
        check(hc.engine.stopCount > 0, "cancel engine not stopped")
        check(hc.tempFiles().isEmpty(), "cancel temp files after stop")
        val thread = attemptCancel.thread
        check(thread == null || !thread.isAlive, "cancel reader thread alive")
        assertNoDigestLeak(stateCancel, sha, "cancel")
        log("OK\tmidstream-cancel\tSTOPPED PHYSICAL_STOP OUTCOME=CANCELLED RESPONSE_CLOSED=true CALLBACK=true NO_TEMP=true")
    }

    log("DONE\towner")
}

private fun runRevoked(configPath: String) {
    val config = Fixture(File(configPath))
    val root = config.rootMap()
    val pki = buildPki(root)
    val source = loadSource(config)
    val sourceMap = config.obj("source")
    val moovStart = sourceMap.long("moovStart")
    val mdatStart = sourceMap.long("mdatStart")
    val chunkBytes = sourceMap.long("chunkBytes")
    val sha = sourceMap.str("sha256")
    val connectionId = root.str("connectionId")
    val instanceId = root.str("instanceId")
    val readyFrame = root.str("readyFrame")
    val tempBase = File(root.str("tempRoot")).apply { mkdirs() }
    val parsed = VideoTransferWire.parseServerEvent(readyFrame) as VideoTransferServerEvent.Ready
    val transferId = parsed.receipt.transferId

    val h = ReceiverHarness(pki, tempBase, source, moovStart, mdatStart, chunkBytes)
    h.session.attachConnection(connectionId, instanceId)
    val offered = h.session.onSocketText(readyFrame)
    check(offered is VideoServerFrameOutcome.Offered, "revoked offer $offered")
    check((offered as VideoServerFrameOutcome.Offered).outcome is VideoOfferOutcome.ReadyToPlay, "revoked not ready")
    check(h.controller.playPending() is VideoPlaybackStartOutcome.Opening, "revoked playPending")
    val attempt = h.engine.currentAttempt ?: fail("revoked no attempt")
    await(attempt.finished, "revoked attempt finished")
    check(attempt.failure == VideoTransferFailureCode.CONFLICT, "revoked failure ${attempt.failure} ${attempt.failureMessage}")
    val state = h.controller.currentState
    check(state.phase == VideoTransferReceiverPhase.FAILED, "revoked not FAILED: $state")
    check(state.failure == VideoTransferFailureCode.CONFLICT, "revoked state failure ${state.failure}")
    check(!state.playing && !state.firstFrameRendered, "revoked false playing")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "revoked first frame callback")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "revoked duplicate first frame")
    val failed = h.callbacks.failedSnapshot()
    check(failed.last() == (transferId to VideoTransferFailureCode.CONFLICT), "revoked failure callback $failed")
    check(h.engine.stopCount > 0 && h.engine.activeRangeCount() == 0, "revoked engine not cleaned")
    check(h.tempFiles().isEmpty(), "revoked temp files")
    assertNoDigestLeak(state, sha, "revoked")
    log("OK\trevoked-fetch\tFAILED CONFLICT NO_FIRST_FRAME CALLBACK_FAILED=true ENGINE_STOPPED=true NO_TEMP=true")
    log("DONE\trevoked")
}

private fun runGuest(configPath: String) {
    val config = Fixture(File(configPath))
    val root = config.rootMap()
    val pki = buildPki(root)
    val source = loadSource(config)
    val sourceMap = config.obj("source")
    val moovStart = sourceMap.long("moovStart")
    val mdatStart = sourceMap.long("mdatStart")
    val chunkBytes = sourceMap.long("chunkBytes")
    val sha = sourceMap.str("sha256")
    val connectionId = root.str("connectionId")
    val instanceId = root.str("instanceId")
    val approvalFrame = root.str("approvalFrame")
    val tempBase = File(root.str("tempRoot")).apply { mkdirs() }

    val h = ReceiverHarness(pki, tempBase, source, moovStart, mdatStart, chunkBytes)
    h.session.attachConnection(connectionId, instanceId)
    val prompted = h.session.onSocketText(approvalFrame)
    check(prompted is VideoServerFrameOutcome.GuestApprovalPrompted, "guest not prompted: $prompted")
    val prompt = (prompted as VideoServerFrameOutcome.GuestApprovalPrompted).prompt
    check(h.session.guestApproval.value?.requestId == prompt.requestId, "guest prompt state mismatch")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.IDLE, "guest item offered before approval")
    val early = h.controller.playPending()
    check(early == VideoPlaybackStartOutcome.Rejected(VideoTransferFailureCode.NOT_READY), "guest early fetch $early")
    check(h.counting.snapshot().isEmpty() && h.approvalTransport.calls.get() == 0, "guest network before approval")
    check(h.engine.openedPlans.isEmpty(), "guest engine opened before approval")
    check(h.tempFiles().isEmpty(), "guest temp before approval")
    log("PROMPT\t${prompt.requestId}\tNO_FETCH")

    val networkDecision = h.session.decideGuestApproval(
        prompt.requestId,
        io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision.APPROVE,
        TransferApprovalSource.NETWORK_COMMAND,
    )
    check(networkDecision is VideoGuestApprovalOutcome.Rejected, "guest network decision allowed: $networkDecision")
    check(
        (networkDecision as VideoGuestApprovalOutcome.Rejected).failure ==
            VideoTransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL,
        "guest network decision failure ${networkDecision.failure}",
    )
    check(h.approvalTransport.calls.get() == 0 && h.counting.snapshot().isEmpty(), "guest network command hit transport")
    log("OK\tguest-network-decision\tREJECTED GUEST_APPROVAL_SOURCE_NOT_PHYSICAL NO_NETWORK=true")

    val decision = h.session.decideGuestApproval(
        prompt.requestId,
        io.github.davidrotner.masach.remote.transfers.TransferApprovalDecision.APPROVE,
        TransferApprovalSource.PHYSICAL_REMOTE,
    )
    check(decision is VideoGuestApprovalOutcome.Submitted, "guest physical decision failed: $decision")
    check(h.approvalTransport.calls.get() == 1, "guest physical approval HTTP calls ${h.approvalTransport.calls.get()}")
    check(h.session.guestApproval.value == null, "guest prompt not cleared after decision")
    log("APPROVED\t${prompt.requestId}\tMUTUAL_TLS=true")

    val reader = BufferedReader(System.`in`.reader())
    val line = reader.readLine() ?: fail("missing READY line from coordinator")
    val parts = line.split('\t', limit = 2)
    check(parts.size == 2 && parts[0] == "READY", "bad READY line")
    val frame = String(Base64.getDecoder().decode(parts[1]), Charsets.UTF_8)
    val ready = h.session.onSocketText(frame)
    check(ready is VideoServerFrameOutcome.Offered, "guest ready not offered: $ready")
    val offer = (ready as VideoServerFrameOutcome.Offered).outcome
    check(offer is VideoOfferOutcome.ReadyToPlay, "guest offer not ready: $offer")
    val offered = offer as VideoOfferOutcome.ReadyToPlay
    val transferId = offered.transferId
    val stateReady = h.controller.currentState
    check(stateReady.phase == VideoTransferReceiverPhase.READY_TO_PLAY, "guest phase ${stateReady.phase}")
    check(stateReady.guestApprovalGranted, "guest approval not recorded")
    check(stateReady.requesterRole == TransferRequesterRole.GUEST_SHARE, "guest role ${stateReady.requesterRole}")
    check(!stateReady.playing && !stateReady.firstFrameRendered, "guest played before playPending")
    check(h.counting.snapshot().isEmpty(), "guest fetched before playPending")
    check(h.engine.openedPlans.isEmpty(), "guest engine opened before playPending")
    check(h.tempFiles().isEmpty(), "guest temp files before play")
    assertNoDigestLeak(stateReady, sha, "guest-ready")
    log("READY_ACCEPTED\t$transferId\tGUEST_APPROVED=true")

    val start = h.controller.playPending()
    check(start is VideoPlaybackStartOutcome.Opening, "guest playPending not Opening: $start")
    val attempt = h.engine.currentAttempt ?: fail("guest no attempt")
    await(attempt.rangesDone, "guest ranges done")
    val stateOpening = h.controller.currentState
    check(stateOpening.phase == VideoTransferReceiverPhase.OPENING, "guest not OPENING")
    check(!stateOpening.playing && !stateOpening.firstFrameRendered, "guest playing before first frame")
    check(h.callbacks.firstFrameSnapshot().isEmpty(), "guest first frame callback before first frame")
    assertNoDigestLeak(stateOpening, sha, "guest-opening")
    log("OK\tguest-first-frame-truth-opening\tOPENING_NOT_PLAYING CALLBACKS=0")

    val expectedRanges = listOf(
        Triple("prefix", 0L, 65_535L),
        Triple("moov-at-end-seek", moovStart, source.size - 1L),
        Triple("mdat-seek", mdatStart, mdatStart + 63L),
        Triple("cross-chunk", chunkBytes - 24L, chunkBytes + 40L),
        Triple("reassemble-prefix", 0L, chunkBytes - 1L),
        Triple("reassemble-suffix", chunkBytes, source.size - 1L),
    )
    checkRangesAndRequests(h, "guest", transferId, source.size.toLong(), expectedRanges)

    h.engine.releaseTracks()
    await(attempt.tracksEmitted, "guest tracks emitted")
    check(h.controller.currentState.phase == VideoTransferReceiverPhase.OPENING, "guest tracks changed phase")
    check(!h.controller.currentState.playing, "guest tracks set playing")
    h.engine.releaseFirstFrame()
    await(attempt.firstFrameEmitted, "guest first frame emitted")
    val statePlaying = h.controller.currentState
    check(statePlaying.phase == VideoTransferReceiverPhase.PLAYING, "guest not PLAYING")
    check(statePlaying.playing && statePlaying.firstFrameRendered, "guest playing flags false")
    val firstFrames = h.callbacks.firstFrameSnapshot()
    check(firstFrames.size == 1 && firstFrames.single().transferId == transferId, "guest first frame callback")
    check(!statePlaying.toString().contains(sha), "guest playing state leaked digest")
    log("OK\tguest-first-frame-truth\tPLAYING_AFTER_SYNTHETIC_CALLBACK CALLBACK_ONCE=true")

    check(h.session.onPhysicalStop(), "guest stop false")
    val stateStopped = h.controller.currentState
    check(stateStopped.phase == VideoTransferReceiverPhase.STOPPED, "guest not STOPPED")
    check(stateStopped.stopReason == VideoTransferStopReason.PHYSICAL_STOP, "guest stop reason ${stateStopped.stopReason}")
    check(!stateStopped.playing && !stateStopped.firstFrameRendered, "guest playing after stop")
    val stopped = h.callbacks.stoppedSnapshot()
    check(stopped.last() == (transferId to VideoTransferStopReason.PHYSICAL_STOP), "guest stop callback $stopped")
    check(h.engine.stopCount > 0 && h.engine.activeRangeCount() == 0, "guest engine not cleaned")
    check(h.tempFiles().isEmpty(), "guest temp files after stop")
    assertNoDigestLeak(stateStopped, sha, "guest-stopped")
    log("OK\tguest-stop\tSTOPPED PHYSICAL_STOP CALLBACK=true ENGINE_STOPPED=true NO_TEMP=true")
    log("DONE\tguest")
}

fun main(args: Array<String>) {
    if (args.size != 2) fail("usage: owner|revoked|guest <config.json>")
    try {
        when (args[0]) {
            "owner" -> runOwner(args[1])
            "revoked" -> runRevoked(args[1])
            "guest" -> runGuest(args[1])
            else -> fail("unknown mode ${args[0]}")
        }
    } catch (error: Throwable) {
        fail("${error.javaClass.name}: ${error.message}")
    }
    exitProcess(0)
}
