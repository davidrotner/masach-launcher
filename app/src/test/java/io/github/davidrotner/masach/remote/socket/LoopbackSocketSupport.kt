package io.github.davidrotner.masach.remote.socket

import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import okhttp3.Dns

/** Ephemeral loopback PKI generated at test time with JDK keytool; never committed. */
class LoopbackPki(val host: String) {
    private val dir: File = Files.createTempDirectory("masach-socket-pki").toFile()
    private val caCert: X509Certificate
    private val serverKeyStore: KeyStore
    private val clientKeyStore: KeyStore
    private val clientCert: X509Certificate

    init {
        runKeytool(
            "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=Masach Socket Test CA",
            "-validity", "3650", "-ext", "bc:c", "-ext", "ku:c=keyCertSign,cRLSign",
            "-keystore", File(dir, "ca.p12").absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD, "-keypass", PASSWORD,
        )
        runKeytool(
            "-exportcert", "-alias", "ca", "-rfc", "-file", File(dir, "ca.pem").absolutePath,
            "-keystore", File(dir, "ca.p12").absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD,
        )
        caCert = loadCertificate(File(dir, "ca.pem"))
        issueCert("server", host, "serverAuth", "san=dns:$host")
        issueCert("client", "Masach Socket Test Client", "clientAuth", null)
        serverKeyStore = loadStore(File(dir, "server.p12"))
        clientKeyStore = loadStore(File(dir, "client.p12"))
        clientCert = clientKeyStore.getCertificate("client") as X509Certificate
    }

    fun clientTrustManager(): X509TrustManager {
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null, null)
        store.setCertificateEntry("ca", caCert)
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(store)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    fun serverSslContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(serverKeyStore, PASSWORD.toCharArray())
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(null, null)
        store.setCertificateEntry("ca", caCert)
        tmf.init(store)
        val context = SSLContext.getInstance("TLS")
        context.init(kmf.keyManagers, tmf.trustManagers, null)
        return context
    }

    fun clientIdentity(port: Int, originHost: String = host): TvClientIdentity {
        val origin = ServerOrigin.parse("https://$originHost:$port")
        val chain = arrayOf<X509Certificate>(clientCert, caCert)
        val keyManager = object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf("client")

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String = "client"

            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: javax.net.ssl.SSLEngine?,
            ): String = "client"

            override fun getServerAliases(
                keyType: String?,
                issuers: Array<out Principal>?,
            ): Array<String>? = null

            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null

            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: javax.net.ssl.SSLEngine?,
            ): String? = null

            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == "client") chain.copyOf() else null

            override fun getPrivateKey(alias: String?): PrivateKey? =
                if (alias == "client") {
                    clientKeyStore.getKey("client", PASSWORD.toCharArray()) as? PrivateKey
                } else {
                    null
                }
        }
        return TvClientIdentity(
            serverOrigin = origin,
            deviceId = SOCKET_DEVICE_ID,
            roomId = SOCKET_ROOM_ID,
            roomName = "סלון לדוגמה",
            keyAlias = "client",
            publicKeyJwk = PublicKeyJwk.fromPublicKey(clientCert.publicKey),
            certificateChainPem = emptyList(),
            certificateFingerprintSha256 = "0".repeat(64),
            notBefore = clientCert.notBefore.toInstant(),
            notAfter = clientCert.notAfter.toInstant(),
            keyManager = keyManager,
        )
    }

    private fun issueCert(alias: String, commonName: String, eku: String, san: String?) {
        val storeFile = File(dir, "$alias.p12")
        runKeytool(
            "-genkeypair", "-alias", alias, "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=$commonName",
            "-validity", "3650", "-keystore", storeFile.absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD, "-keypass", PASSWORD,
        )
        val csr = File(dir, "$alias.csr")
        val pem = File(dir, "$alias.pem")
        runKeytool(
            "-certreq", "-alias", alias, "-file", csr.absolutePath,
            "-keystore", storeFile.absolutePath, "-storetype", "PKCS12", "-storepass", PASSWORD,
        )
        val args = ArrayList<String>()
        args += listOf(
            "-gencert", "-alias", "ca", "-infile", csr.absolutePath, "-outfile", pem.absolutePath,
            "-rfc", "-validity", "3650", "-sigalg", "SHA256withECDSA",
            "-ext", "ku:c=digitalSignature", "-ext", "eku:c=$eku",
        )
        if (san != null) args += listOf("-ext", san)
        args += listOf(
            "-keystore", File(dir, "ca.p12").absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD,
        )
        runKeytool(*args.toTypedArray())
        runKeytool(
            "-importcert", "-alias", "ca", "-file", File(dir, "ca.pem").absolutePath,
            "-keystore", storeFile.absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD, "-noprompt",
        )
        runKeytool(
            "-importcert", "-alias", alias, "-file", pem.absolutePath,
            "-keystore", storeFile.absolutePath, "-storetype", "PKCS12",
            "-storepass", PASSWORD, "-noprompt",
        )
    }

    private fun loadStore(file: File): KeyStore {
        val store = KeyStore.getInstance("PKCS12")
        file.inputStream().use { store.load(it, PASSWORD.toCharArray()) }
        return store
    }

    private fun loadCertificate(file: File): X509Certificate {
        val factory = java.security.cert.CertificateFactory.getInstance("X.509")
        file.inputStream().use { input ->
            return factory.generateCertificate(input) as X509Certificate
        }
    }

    private fun runKeytool(vararg args: String) {
        val keytool = File(System.getProperty("java.home"), "bin/keytool")
            .takeIf { it.isFile }?.absolutePath ?: "keytool"
        val process = ProcessBuilder(listOf(keytool) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("keytool timeout")
        }
        if (process.exitValue() != 0) error("keytool failed (${process.exitValue()}): $output")
    }

    companion object {
        private const val PASSWORD = "synthetic-test-pass"
    }
}

fun loopbackDns(host: String): Dns = object : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        if (!hostname.equals(host, ignoreCase = true)) throw UnknownHostException(hostname)
        return listOf(InetAddress.getByName("127.0.0.1"))
    }
}

/** Minimal RFC 6455 server for isolated loopback mTLS tests (text/close/ping only). */
class LoopbackWsServer(
    pki: LoopbackPki,
    private val rejectStatus: Int? = null,
    private val requireClientAuth: Boolean = true,
) : Closeable {
    private val serverSocket: SSLServerSocket = (
        pki.serverSslContext().serverSocketFactory.createServerSocket(
            0,
            4,
            InetAddress.getByName("127.0.0.1"),
        ) as SSLServerSocket
        ).apply { needClientAuth = requireClientAuth }

    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "masach-ws-loopback-server").apply { isDaemon = true }
    }
    private val writeLock = Any()
    private val received = LinkedBlockingQueue<String>()
    private val opened = CountDownLatch(1)
    private val requestSeen = CountDownLatch(1)
    private val accepted = AtomicInteger(0)
    private val handshakeFailures = AtomicInteger(0)

    @Volatile
    private var socket: SSLSocket? = null
    @Volatile
    private var output: OutputStream? = null
    @Volatile
    private var closeCodeFromClient: Int? = null
    @Volatile
    var requestPath: String? = null
        private set
    @Volatile
    var hostHeader: String? = null
        private set
    @Volatile
    var clientCertificateSeen: Boolean = false
        private set

    val port: Int get() = serverSocket.localPort
    val acceptedCount: Int get() = accepted.get()
    val handshakeFailureCount: Int get() = handshakeFailures.get()

    fun start() {
        executor.execute {
            try {
                val acceptedSocket = serverSocket.accept() as SSLSocket
                socket = acceptedSocket
                acceptedSocket.useClientMode = false
                acceptedSocket.needClientAuth = requireClientAuth
                try {
                    acceptedSocket.startHandshake()
                    clientCertificateSeen = acceptedSocket.session.peerCertificates.isNotEmpty()
                } catch (_: Exception) {
                    handshakeFailures.incrementAndGet()
                    return@execute
                }
                accepted.incrementAndGet()
                val input = acceptedSocket.inputStream
                val out = acceptedSocket.outputStream
                output = out
                val headers = readHttpHeaders(input)
                if (headers.isBlank()) {
                    runCatching { acceptedSocket.close() }
                    return@execute
                }
                requestSeen.countDown()
                val lines = headers.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty()
                requestPath = requestLine.split(' ').getOrNull(1)
                hostHeader = lines.drop(1)
                    .firstOrNull { it.lowercase().startsWith("host:") }
                    ?.substringAfter(':')
                    ?.trim()
                if (rejectStatus != null) {
                    val reason = when (rejectStatus) {
                        301 -> "Moved Permanently"
                        302 -> "Found"
                        401 -> "Unauthorized"
                        403 -> "Forbidden"
                        426 -> "Upgrade Required"
                        else -> "Rejected"
                    }
                    writeRaw(
                        out,
                        "HTTP/1.1 $rejectStatus $reason\r\n" +
                            "Location: https://evil.example.com/v1/tv\r\n" +
                            "Content-Length: 0\r\nConnection: close\r\n\r\n",
                    )
                    runCatching { acceptedSocket.close() }
                    return@execute
                }
                if (requestPath != "/v1/tv") {
                    writeRaw(out, "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    runCatching { acceptedSocket.close() }
                    return@execute
                }
                val key = lines.drop(1)
                    .firstOrNull { it.lowercase().startsWith("sec-websocket-key:") }
                    ?.substringAfter(':')
                    ?.trim()
                    ?: error("missing_websocket_key")
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1").digest(
                        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)
                    )
                )
                writeRaw(
                    out,
                    "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n",
                )
                opened.countDown()
                readFrames(DataInputStream(input), out)
            } catch (_: Exception) {
                if (accepted.get() == 0) handshakeFailures.incrementAndGet()
            }
        }
    }

    fun awaitOpened(timeoutMs: Long = 5_000): Boolean = opened.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun awaitRequestSeen(timeoutMs: Long = 5_000): Boolean =
        requestSeen.await(timeoutMs, TimeUnit.MILLISECONDS)

    fun nextFrame(timeoutMs: Long = 5_000): String? =
        received.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun sendText(text: String) {
        writeFrame(0x1, text.toByteArray(Charsets.UTF_8))
    }

    fun sendClose(code: Int, reason: String = "") {
        val reasonBytes = reason.toByteArray(Charsets.UTF_8)
        val payload = ByteArray(2 + reasonBytes.size)
        payload[0] = ((code ushr 8) and 0xFF).toByte()
        payload[1] = (code and 0xFF).toByte()
        reasonBytes.copyInto(payload, 2)
        writeFrame(0x8, payload)
    }

    val clientCloseCode: Int? get() = closeCodeFromClient

    private fun readFrames(input: DataInputStream, out: OutputStream) {
        while (true) {
            val first = input.read()
            if (first < 0) return
            val second = input.read()
            if (second < 0) return
            val opcode = first and 0x0F
            val masked = (second and 0x80) != 0
            var length = (second and 0x7F).toLong()
            if (length == 126L) {
                length = ((input.readUnsignedByte() shl 8) or input.readUnsignedByte()).toLong()
            } else if (length == 127L) {
                length = 0L
                repeat(8) { length = (length shl 8) or input.readUnsignedByte().toLong() }
            }
            if (length < 0 || length > 1_048_576L) return
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                }
            }
            when (opcode) {
                0x1 -> received.offer(String(payload, Charsets.UTF_8))
                0x8 -> {
                    if (payload.size >= 2) {
                        closeCodeFromClient = ((payload[0].toInt() and 0xFF) shl 8) or
                            (payload[1].toInt() and 0xFF)
                    }
                    runCatching { writeFrame(0x8, payload) }
                    return
                }
                0x9 -> runCatching { writeFrame(0xA, payload) }
                else -> Unit
            }
        }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val out = output ?: return
        synchronized(writeLock) {
            val header = ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(payload.size)
                payload.size <= 0xFFFF -> {
                    header.write(126)
                    header.write((payload.size ushr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(127)
                    var length = payload.size.toLong()
                    val bytes = ByteArray(8)
                    for (i in 7 downTo 0) {
                        bytes[i] = (length and 0xFF).toByte()
                        length = length ushr 8
                    }
                    header.write(bytes)
                }
            }
            runCatching {
                out.write(header.toByteArray())
                out.write(payload)
                out.flush()
            }
        }
    }

    private fun readHttpHeaders(input: InputStream): String {
        val out = ByteArrayOutputStream()
        var state = 0
        while (out.size() < 16_384) {
            val b = input.read()
            if (b < 0) break
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> 4
                b == '\r'.code -> 1
                else -> 0
            }
            if (state == 4) break
        }
        return out.toString(Charsets.US_ASCII.name())
    }

    private fun writeRaw(out: OutputStream, text: String) {
        synchronized(writeLock) {
            out.write(text.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }

    override fun close() {
        runCatching { serverSocket.close() }
        runCatching { socket?.close() }
        executor.shutdownNow()
    }
}
