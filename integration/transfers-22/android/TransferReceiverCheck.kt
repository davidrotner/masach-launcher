// Test-only JVM harness compiled directly with the real Android transfer
// receiver sources. Uses loopback TLS, real mTLS OkHttp transports, the real
// ImageIO decoder for synthetic fixtures (not Android BitmapFactory) and no
// Gradle/Android framework runtime.
package io.github.davidrotner.masach.remote.transfers

import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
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

private class Fixture(val path: File) {
    private val root: Map<String, JsonValue> = PairingJson.objectValue(path.readText(Charsets.UTF_8))
    fun str(name: String): String = (root[name] as? JsonValue.Str)?.value ?: fail("missing $name")
    fun obj(name: String): FixtureMap = FixtureMap(objMap(name))
    private fun objMap(name: String): Map<String, JsonValue> =
        (root[name] as? JsonValue.Obj)?.values ?: fail("missing object $name")
    fun arr(name: String): List<JsonValue> = (root[name] as? JsonValue.Arr)?.values ?: fail("missing array $name")
    fun stringList(name: String): List<String> = arr(name).map {
        (it as? JsonValue.Str)?.value ?: fail("invalid string in $name")
    }
}

private class FixtureMap(val values: Map<String, JsonValue>) {
    fun str(name: String): String = (values[name] as? JsonValue.Str)?.value ?: fail("missing $name")
    fun int(name: String): Int {
        val num = values[name] as? JsonValue.Num ?: fail("missing $name")
        return num.raw.toIntOrNull() ?: fail("bad int $name")
    }
}

private class HarnessPki(
    val identity: TvClientIdentity,
    val binding: TransferReceiverBinding,
    val trustManager: X509TrustManager,
    val caPem: String,
) {
    fun contentTransport(): TransferContentTransport =
        OkHttpTransferContentTransport(identity, Clock.systemUTC()) {
            buildTransferMtlsClient(identity, trustManager)
        }

    fun approvalTransport(): TransferApprovalTransport =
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

private fun buildPki(f: Fixture): HarnessPki {
    val baseUrl = f.str("baseUrl")
    val uri = URI(baseUrl)
    check(uri.scheme == "https" && uri.host == "localhost" && uri.port in 1..65535, "loopback origin")
    val caPath = f.str("caCertPath")
    val clientCertPath = f.str("clientCertPath")
    val clientKeyPath = f.str("clientKeyPath")
    val caCert = loadCert(caPath)
    val clientCert = loadCert(clientCertPath)
    val privateKey = loadPrivateKey(clientKeyPath)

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
    val keyManager = keyFactory.keyManagers
        .filterIsInstance<X509KeyManager>()
        .single()

    val origin = ServerOrigin.forLoopbackTest(uri.port)
    val identity = TvClientIdentity(
        serverOrigin = origin,
        deviceId = f.str("deviceId"),
        roomId = f.str("roomId"),
        roomName = f.str("roomName"),
        keyAlias = "harness",
        publicKeyJwk = PublicKeyJwk.fromPublicKey(clientCert.publicKey),
        certificateChainPem = listOf(File(clientCertPath).readText(Charsets.UTF_8)),
        certificateFingerprintSha256 = sha256Hex(clientCert.encoded),
        notBefore = clientCert.notBefore.toInstant(),
        notAfter = clientCert.notAfter.toInstant(),
        keyManager = keyManager,
    )
    return HarnessPki(
        identity = identity,
        binding = TransferReceiverBinding.fromIdentity(identity),
        trustManager = trustManager,
        caPem = File(caPath).readText(Charsets.UTF_8),
    )
}

private class ImageIoDecoder : TransferImageDecoder {
    @Volatile var decodeCalls: Int = 0
        private set

    override fun decode(
        file: File,
        mediaType: TransferMediaType,
        width: Int,
        height: Int,
        orientation: JpegOrientation,
    ): DecodedTransferImage {
        decodeCalls += 1
        val image = ImageIO.read(file) ?: throw IllegalStateException("decode_failed")
        val outWidth = if (orientation.swapsAxes) image.height else image.width
        val outHeight = if (orientation.swapsAxes) image.width else image.height
        return object : DecodedTransferImage {
            override val width: Int = outWidth
            override val height: Int = outHeight
            @Volatile var closed: Boolean = false
            override fun close() {
                if (closed) return
                closed = true
                image.flush()
            }
            override fun toString(): String = "JvmDecodedImage(${width}x$height,closed=$closed)"
        }
    }
}

private class CountingTransport(
    private val delegate: TransferContentTransport,
) : TransferContentTransport {
    val calls = AtomicInteger(0)
    val endpoints = ArrayList<String>()
    override fun openContent(request: TransferContentRequest): TransferContentOpenResult {
        calls.incrementAndGet()
        endpoints += request.endpoint.url
        return delegate.openContent(request)
    }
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

private class ControllerHarness(
    val pki: HarnessPki,
    val tempRoot: File,
    transport: TransferContentTransport,
    decoder: TransferImageDecoder = ImageIoDecoder(),
) {
    val tempStore = PrivateTransferTempStore(tempRoot)
    val controller = TransferReceiverController(
        binding = pki.binding,
        transport = transport,
        tempStore = tempStore,
        decoder = decoder,
        clock = Clock.systemUTC(),
    )
    val session = TransferServerSession(
        binding = pki.binding,
        controller = controller,
        approvalTransport = CountingApprovalTransport(pki.approvalTransport()),
        clock = Clock.systemUTC(),
    )

    fun tempFiles(): List<String> =
        tempRoot.listFiles()?.map { it.name }?.sorted() ?: emptyList()
}

private fun readAllBytes(file: File): ByteArray = file.readBytes()

private fun expectOfferedReady(
    harness: ControllerHarness,
    frame: String,
    connectionId: String,
    instanceId: String,
) {
    harness.session.attachConnection(connectionId, instanceId)
    val outcome = harness.session.onSocketText(frame)
    check(outcome is TransferServerFrameOutcome.Offered, "ready not offered: $outcome")
    val offer = (outcome as TransferServerFrameOutcome.Offered).outcome
    check(offer is TransferOfferOutcome.ReadyToFetch, "not ready_to_fetch: $offer")
}

private fun fetchAndAssertDisplayed(
    harness: ControllerHarness,
    label: String,
    expectedWidth: Int,
    expectedHeight: Int,
    expectedSha: String,
) {
    check(harness.controller.state.value.phase == TransferReceiverPhase.READY_TO_FETCH, "$label not ready before fetch")
    check(!harness.controller.state.value.displaying, "$label displayed before fetch")
    val outcome = harness.controller.fetchPending()
    check(outcome is TransferFetchOutcome.Displaying, "$label fetch not Displaying: $outcome")
    val display = outcome as TransferFetchOutcome.Displaying
    check(display.width == expectedWidth && display.height == expectedHeight, "$label dimensions ${display.width}x${display.height}")
    val state = harness.controller.currentState
    check(state.displaying && state.image != null, "$label not displaying")
    check(state.phase == TransferReceiverPhase.DISPLAYING, "$label phase ${state.phase}")
    check(!state.toString().contains(expectedSha), "$label state leaked digest")
    check(harness.tempFiles().isEmpty(), "$label temp files remain: ${harness.tempFiles()}")
    println("OK\t$label\tDISPLAYED ${display.width}x${display.height}")
}

private fun assertStoppedCleanup(
    harness: ControllerHarness,
    label: String,
    expectedReason: TransferStopReason,
) {
    val state = harness.controller.currentState
    check(state.phase == TransferReceiverPhase.STOPPED, "$label not STOPPED: $state")
    check(state.stopReason == expectedReason, "$label stop reason ${state.stopReason}")
    check(!state.displaying && state.image == null, "$label still displaying after stop")
    check(harness.tempFiles().isEmpty(), "$label temp files remain")
    println("OK\t$label\tSTOPPED ${expectedReason.name} NO_DISPLAY")
}

private fun assertFetchFailed(
    harness: ControllerHarness,
    label: String,
    expected: TransferFailureCode,
) {
    val state = harness.controller.currentState
    check(state.phase == TransferReceiverPhase.FAILED, "$label not FAILED: $state")
    check(state.failure == expected, "$label failure ${state.failure} expected $expected")
    check(!state.displaying && state.image == null, "$label false display after failure")
    check(harness.tempFiles().isEmpty(), "$label temp files remain")
    println("OK\t$label\tFAILED ${expected.name} NO_DISPLAY")
}

private class GatedResponse(
    private val delegate: TransferContentResponse,
    private val gate: GatedInputStream,
) : TransferContentResponse {
    override val statusCode: Int get() = delegate.statusCode
    override val contentType: String? get() = delegate.contentType
    override val contentLength: Long? get() = delegate.contentLength
    override val contentEncoding: String? get() = delegate.contentEncoding
    override val location: String? get() = delegate.location
    override val bodyStream: InputStream get() = gate
    @Volatile var closed: Boolean = false
    override fun close() {
        if (closed) return
        closed = true
        delegate.close()
    }
}

private class GatedInputStream(
    private val source: InputStream,
    private val cancelSignal: TransferCancelSignal,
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
            release.await(5, TimeUnit.SECONDS)
        }
        if (cancelSignal.isCancelled) throw IOException("cancelled_gate")
        val n = source.read(b, off, minOf(len, 16_384))
        if (n > 0) delivered.addAndGet(n)
        return n
    }

    override fun close() {
        runCatching { registration.close() }
        source.close()
    }
}

private class GatedTransport(
    private val delegate: TransferContentTransport,
) : TransferContentTransport {
    @Volatile var gate: GatedInputStream? = null
    @Volatile var wrappedResponse: GatedResponse? = null
    val opened = CountDownLatch(1)
    override fun openContent(request: TransferContentRequest): TransferContentOpenResult {
        val result = delegate.openContent(request)
        if (result !is TransferContentOpenResult.Opened) return result
        val gated = GatedInputStream(result.response.bodyStream, request.cancelSignal)
        val response = GatedResponse(result.response, gated)
        gate = gated
        wrappedResponse = response
        opened.countDown()
        return TransferContentOpenResult.Opened(response)
    }
}

private class BlockingDecoder(
    private val delegate: TransferImageDecoder,
) : TransferImageDecoder {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    override fun decode(
        file: File,
        mediaType: TransferMediaType,
        width: Int,
        height: Int,
        orientation: JpegOrientation,
    ): DecodedTransferImage {
        entered.countDown()
        release.await(5, TimeUnit.SECONDS)
        return delegate.decode(file, mediaType, width, height, orientation)
    }
}

private fun runOwner(configPath: String) {
    val fixture = Fixture(File(configPath))
    val pki = buildPki(fixture)
    val tempRoot = File(fixture.str("tempRoot"))
    val connectionId = fixture.str("connectionId")
    val instanceId = fixture.str("instanceId")
    val png = fixture.obj("png")
    val jpeg = fixture.obj("jpeg")
    val pngBytes = readAllBytes(File(png.str("path")))
    val jpegBytes = readAllBytes(File(jpeg.str("path")))
    val pngSha = sha256Hex(pngBytes)
    val jpegSha = sha256Hex(jpegBytes)
    check(pngBytes.size == png.int("size") && pngSha == png.str("sha256"), "png fixture mismatch")
    check(jpegBytes.size == jpeg.int("size") && jpegSha == jpeg.str("sha256"), "jpeg fixture mismatch")
    val pngFrame = png.str("readyFrame")
    val jpegFrame = jpeg.str("readyFrame")

    // Negative frames: wrong connection/instance/room/device/target binding.
    val negativeFailures = fixture.obj("negativeFailures")
    for (name in negativeFailures.values.keys) {
        val expectedName = negativeFailures.str(name)
        val expected = TransferFailureCode.valueOf(expectedName)
        val transport = CountingTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        h.session.attachConnection(connectionId, instanceId)
        val outcome = h.session.onSocketText(NameFrames.value(name, fixture))
        check(outcome is TransferServerFrameOutcome.Rejected, "negative $name not rejected: $outcome")
        check((outcome as TransferServerFrameOutcome.Rejected).failure == expected, "negative $name failure ${outcome.failure}")
        check(transport.calls.get() == 0, "negative $name touched network")
        check(decoder.decodeCalls == 0, "negative $name touched decoder")
        check(h.controller.currentState.phase == TransferReceiverPhase.IDLE, "negative $name changed state")
        check(h.controller.currentState.image == null, "negative $name displayed")
        check(h.tempFiles().isEmpty(), "negative $name temp files")
        println("OK\tnegative-$name\tREJECTED ${expected.name} NO_FETCH")
    }

    // Tampered digest: actual server bytes fetched, exact digest check rejects.
    run {
        val transport = CountingTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        expectOfferedReady(h, fixture.str("tamperedDigestFrame"), connectionId, instanceId)
        check(transport.calls.get() == 0, "tampered digest fetched before fetchPending")
        val outcome = h.controller.fetchPending()
        check(outcome is TransferFetchOutcome.Failed, "tampered digest outcome $outcome")
        assertFetchFailed(h, "tampered-digest", TransferFailureCode.DIGEST_MISMATCH)
        check(transport.calls.get() == 1, "tampered digest did not fetch real content")
        check(decoder.decodeCalls == 0, "tampered digest decoded")
    }

    // Wrong declared size: server Content-Length differs, rejected before read.
    run {
        val transport = CountingTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        expectOfferedReady(h, fixture.str("tamperedSizeFrame"), connectionId, instanceId)
        val outcome = h.controller.fetchPending()
        check(outcome is TransferFetchOutcome.Failed, "tampered size outcome $outcome")
        assertFetchFailed(h, "tampered-size", TransferFailureCode.SIZE_MISMATCH)
        check(transport.calls.get() == 1, "tampered size did not fetch")
        check(decoder.decodeCalls == 0, "tampered size decoded")
    }

    // Valid PNG owner fetch via real mtls OkHttp + loopback TLS.
    run {
        val transport = CountingTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        expectOfferedReady(h, pngFrame, connectionId, instanceId)
        check(transport.calls.get() == 0, "owner png fetched before fetchPending")
        fetchAndAssertDisplayed(h, "owner-png", png.int("width"), png.int("height"), pngSha)
        check(transport.calls.get() == 1, "owner png transport calls")
        check(transport.endpoints.single().contains("/v1/transfers/"), "owner png endpoint")
        check(decoder.decodeCalls == 1, "owner png decoder calls")
        check(h.session.onPhysicalStop(), "owner png stopPhysical")
        assertStoppedCleanup(h, "owner-png-physical-stop", TransferStopReason.PHYSICAL_STOP)
    }

    // Valid JPEG + cleanup hooks on disconnect/revocation/lifecycle after real fetch.
    val hooks = listOf<Triple<String, TransferStopReason, (ControllerHarness) -> Boolean>>(
        Triple("connection-lost", TransferStopReason.CONNECTION_LOST) { h -> h.session.onConnectionLost() },
        Triple("pairing-revoked", TransferStopReason.PAIRING_REVOKED) { h -> h.session.onPairingRevoked() },
        Triple("authorization-revoked", TransferStopReason.AUTHORIZATION_REVOKED) { h -> h.session.onAuthorizationRevoked() },
        Triple("lifecycle-stop", TransferStopReason.LIFECYCLE_STOP) { h -> h.session.onLifecycleStop() },
    )
    for ((name, reason, action) in hooks) {
        val transport = CountingTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        expectOfferedReady(h, jpegFrame, connectionId, instanceId)
        fetchAndAssertDisplayed(h, "jpeg-$name", jpeg.int("width"), jpeg.int("height"), jpegSha)
        check(action(h), "hook $name did not stop")
        assertStoppedCleanup(h, "jpeg-$name-cleanup", reason)
    }

    // Cancellation midstream during real content streaming.
    run {
        val gated = GatedTransport(pki.contentTransport())
        val decoder = ImageIoDecoder()
        val h = ControllerHarness(pki, tempRoot, gated, decoder)
        expectOfferedReady(h, pngFrame, connectionId, instanceId)
        val outcomeRef = AtomicReference<TransferFetchOutcome>()
        val worker = Thread { outcomeRef.set(h.controller.fetchPending()) }
        worker.start()
        try {
            check(gated.opened.await(5, TimeUnit.SECONDS), "gated transport never opened")
            val gate = gated.gate ?: fail("gate missing")
            check(gate.blocked.await(5, TimeUnit.SECONDS), "gate never blocked midstream")
            check(h.controller.currentState.phase == TransferReceiverPhase.FETCHING, "not fetching before cancel")
            check(h.tempFiles().isNotEmpty(), "no temp file during fetch")
            check(h.session.onPhysicalStop(), "stop midstream")
            worker.join(5_000)
        } finally {
            worker.interrupt()
        }
        check(!worker.isAlive, "fetch worker stuck after cancel")
        check(outcomeRef.get() == TransferFetchOutcome.Cancelled, "midstream outcome ${outcomeRef.get()}")
        check(decoder.decodeCalls == 0, "midstream decode ran")
        assertStoppedCleanup(h, "midstream-cancel", TransferStopReason.PHYSICAL_STOP)
        val response = gated.wrappedResponse
        check(response != null && response.closed, "gated response not closed")
    }

    // Stale decode completion after stop must never display.
    run {
        val decoder = BlockingDecoder(ImageIoDecoder())
        val transport = CountingTransport(pki.contentTransport())
        val h = ControllerHarness(pki, tempRoot, transport, decoder)
        expectOfferedReady(h, pngFrame, connectionId, instanceId)
        val outcomeRef = AtomicReference<TransferFetchOutcome>()
        val worker = Thread { outcomeRef.set(h.controller.fetchPending()) }
        worker.start()
        try {
            check(decoder.entered.await(5, TimeUnit.SECONDS), "decoder never entered")
            check(h.session.onPhysicalStop(), "stop during decode")
            decoder.release.countDown()
            worker.join(5_000)
        } finally {
            decoder.release.countDown()
            worker.interrupt()
        }
        check(!worker.isAlive, "decode worker stuck")
        check(outcomeRef.get() == TransferFetchOutcome.Cancelled, "stale decode outcome ${outcomeRef.get()}")
        assertStoppedCleanup(h, "stale-decode", TransferStopReason.PHYSICAL_STOP)
    }
    println("DONE\towner")
}

private object NameFrames {
    fun value(name: String, fixture: Fixture): String {
        val map = fixture.obj("negativeFrames")
        return map.str(name)
    }
}

private fun runInteractiveGuest(configPath: String) {
    val fixture = Fixture(File(configPath))
    val pki = buildPki(fixture)
    val tempRoot = File(fixture.str("tempRoot"))
    val connectionId = fixture.str("connectionId")
    val instanceId = fixture.str("instanceId")
    val contentTransport = CountingTransport(pki.contentTransport())
    val decoder = ImageIoDecoder()
    val h = ControllerHarness(pki, tempRoot, contentTransport, decoder)
    val realApproval = CountingApprovalTransport(pki.approvalTransport())
    val session = TransferServerSession(
        binding = pki.binding,
        controller = h.controller,
        approvalTransport = realApproval,
        clock = Clock.systemUTC(),
    )
    session.attachConnection(connectionId, instanceId)
    val approvalFrame = fixture.str("approvalFrame")
    val prompted = session.onSocketText(approvalFrame)
    check(prompted is TransferServerFrameOutcome.GuestApprovalPrompted, "approval not prompted: $prompted")
    val prompt = (prompted as TransferServerFrameOutcome.GuestApprovalPrompted).prompt
    check(session.guestApproval.value?.requestId == prompt.requestId, "prompt state mismatch")
    check(h.controller.currentState.phase == TransferReceiverPhase.IDLE, "guest item offered before approval")
    val earlyFetch = h.controller.fetchPending()
    check(earlyFetch == TransferFetchOutcome.Rejected(TransferFailureCode.NOT_READY), "early fetch $earlyFetch")
    check(contentTransport.calls.get() == 0 && realApproval.calls.get() == 0, "network before approval")
    check(h.tempFiles().isEmpty(), "temp before approval")
    println("PROMPT\t${prompt.requestId}\tNO_FETCH")
    System.out.flush()

    val networkDecision = session.decideGuestApproval(
        prompt.requestId,
        TransferApprovalDecision.APPROVE,
        TransferApprovalSource.NETWORK_COMMAND,
    )
    check(networkDecision is TransferGuestApprovalOutcome.Rejected, "network decision allowed")
    check((networkDecision as TransferGuestApprovalOutcome.Rejected).failure ==
        TransferFailureCode.GUEST_APPROVAL_SOURCE_NOT_PHYSICAL, "network decision failure")
    check(realApproval.calls.get() == 0 && contentTransport.calls.get() == 0, "network command hit transport")

    val decision = session.decideGuestApproval(
        prompt.requestId,
        TransferApprovalDecision.APPROVE,
        TransferApprovalSource.PHYSICAL_REMOTE,
    )
    check(decision is TransferGuestApprovalOutcome.Submitted, "physical decision failed: $decision")
    check(realApproval.calls.get() == 1, "approval HTTP calls ${realApproval.calls.get()}")
    check(session.guestApproval.value == null, "prompt not cleared after decide")
    println("APPROVED\t${prompt.requestId}")
    System.out.flush()

    val reader = BufferedReader(System.`in`.reader())
    val line = reader.readLine() ?: fail("missing READY line from coordinator")
    val parts = line.split('\t', limit = 2)
    check(parts.size == 2 && parts[0] == "READY", "bad coordinator line")
    val frame = String(Base64.getDecoder().decode(parts[1]), Charsets.UTF_8)
    val ready = session.onSocketText(frame)
    check(ready is TransferServerFrameOutcome.Offered, "guest ready not offered: $ready")
    val offer = (ready as TransferServerFrameOutcome.Offered).outcome
    check(offer is TransferOfferOutcome.ReadyToFetch, "guest offer not ready: $offer")
    check(h.controller.currentState.phase == TransferReceiverPhase.READY_TO_FETCH, "guest phase")
    check(h.controller.currentState.guestApprovalGranted, "guest approval not recorded")
    check(h.controller.currentState.requesterRole == TransferRequesterRole.GUEST_SHARE, "guest role")
    check(contentTransport.calls.get() == 0, "guest fetched before fetchPending")
    println("READY_ACCEPTED")
    System.out.flush()

    val png = fixture.obj("png")
    val pngBytes = readAllBytes(File(png.str("path")))
    val pngSha = sha256Hex(pngBytes)
    fetchAndAssertDisplayed(h, "guest-png", png.int("width"), png.int("height"), pngSha)
    check(contentTransport.calls.get() == 1, "guest fetch calls ${contentTransport.calls.get()}")
    check(h.session.onPhysicalStop(), "guest stop")
    assertStoppedCleanup(h, "guest-png-stop", TransferStopReason.PHYSICAL_STOP)
    println("DISPLAYED_AND_STOPPED")
    System.out.flush()
}

fun main(args: Array<String>) {
    if (args.size != 2) fail("usage: owner|guest <config.json>")
    try {
        when (args[0]) {
            "owner" -> runOwner(args[1])
            "guest" -> runInteractiveGuest(args[1])
            else -> fail("unknown mode ${args[0]}")
        }
    } catch (error: Throwable) {
        fail("${error.javaClass.name}: ${error.message}")
    }
    exitProcess(0)
}
