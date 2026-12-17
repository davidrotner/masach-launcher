package io.github.davidrotner.masach.remote.pairing

import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit

class MutableClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now
    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}

class SoftwarePairingKey(
    override val alias: String,
    internal val privateKey: PrivateKey,
    private val publicKey: PublicKey,
) : PairingKey {
    override fun publicKeyJwk(): PublicKeyJwk = PublicKeyJwk.fromPublicKey(publicKey)
    override fun signRaw(message: ByteArray): ByteArray = Es256.signRaw(privateKey, message)
}

class TestIdentity(
    val alias: String,
    val key: SoftwarePairingKey,
    val certificateChainPem: List<String>,
    val certificates: List<X509Certificate>,
    val leaf: X509Certificate = certificates.first(),
    val fingerprint: String = PairingHash.sha256Hex(certificates.first().encoded),
) {
    fun enrollmentJson(
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
        roomName: String = "סלון בדיקה",
        fingerprintOverride: String? = fingerprint,
        notBeforeOverride: String? = leaf.notBefore.toInstant().toString(),
        notAfterOverride: String? = leaf.notAfter.toInstant().toString(),
    ): String = PairingJson.stringify(
        JsonValue.Obj(
            linkedMapOf(
                "deviceId" to JsonValue.Str(deviceId),
                "roomId" to JsonValue.Str(roomId),
                "roomName" to JsonValue.Str(roomName),
                "certificateChainPem" to JsonValue.Arr(certificateChainPem.map { JsonValue.Str(it) }),
                "certificateFingerprintSha256" to JsonValue.Str(fingerprintOverride ?: ""),
                "notBefore" to JsonValue.Str(notBeforeOverride ?: ""),
                "notAfter" to JsonValue.Str(notAfterOverride ?: ""),
            )
        )
    )
}

/**
 * Synthetic PKI generated locally with the JDK keytool at test time. No keys,
 * certificates or secrets are checked into the repository.
 */
object SyntheticPki {
    private val dir: File by lazy { Files.createTempDirectory("masach-pairing-pki").toFile() }
    private val password = "synthetic-test-pass".toCharArray()
    private val issued = LinkedHashMap<String, TestIdentity>()

    val caPem: String by lazy {
        ensureCa()
        File(dir, "ca.pem").readText(Charsets.UTF_8).trim()
    }

    fun identity(name: String = "primary"): TestIdentity = synchronized(issued) {
        issued.getOrPut(name) { createIdentity(name) }
    }

    private val keytool: String by lazy {
        val candidate = File(System.getProperty("java.home"), "bin/keytool")
        if (candidate.isFile) candidate.absolutePath else "keytool"
    }

    private fun ensureCa() {
        synchronized(this) {
            val caP12 = File(dir, "ca.p12")
            if (caP12.exists()) return
            runKeytool(
                "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1",
                "-sigalg", "SHA256withECDSA", "-dname", "CN=Masach Synthetic Test CA",
                "-validity", "3650", "-ext", "bc:c", "-ext", "ku:c=keyCertSign,cRLSign",
                "-keystore", caP12.absolutePath, "-storetype", "PKCS12",
                "-storepass", String(password), "-keypass", String(password),
            )
            runKeytool(
                "-exportcert", "-alias", "ca", "-rfc", "-file", File(dir, "ca.pem").absolutePath,
                "-keystore", caP12.absolutePath, "-storetype", "PKCS12", "-storepass", String(password),
            )
        }
    }

    private fun createIdentity(name: String): TestIdentity {
        ensureCa()
        val base = "leaf_$name"
        val leafP12 = File(dir, "$base.p12")
        val csr = File(dir, "$base.csr")
        val leafPem = File(dir, "$base.pem")
        runKeytool(
            "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=Masach Synthetic TV $name",
            "-validity", "3650", "-keystore", leafP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-keypass", String(password),
        )
        runKeytool(
            "-certreq", "-alias", "leaf", "-file", csr.absolutePath,
            "-keystore", leafP12.absolutePath, "-storetype", "PKCS12", "-storepass", String(password),
        )
        runKeytool(
            "-gencert", "-alias", "ca", "-infile", csr.absolutePath, "-outfile", leafPem.absolutePath,
            "-rfc", "-validity", "3650", "-sigalg", "SHA256withECDSA",
            "-ext", "ku:c=digitalSignature", "-ext", "eku:c=clientAuth",
            "-keystore", File(dir, "ca.p12").absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password),
        )
        runKeytool(
            "-importcert", "-alias", "ca", "-file", File(dir, "ca.pem").absolutePath,
            "-keystore", leafP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-noprompt",
        )
        runKeytool(
            "-importcert", "-alias", "leaf", "-file", leafPem.absolutePath,
            "-keystore", leafP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-noprompt",
        )
        val store = KeyStore.getInstance("PKCS12")
        leafP12.inputStream().use { store.load(it, password) }
        val privateKey = store.getKey("leaf", password) as PrivateKey
        val leaf = PemCertificate.parse(leafPem.readText(Charsets.UTF_8).trim())
        val ca = PemCertificate.parse(File(dir, "ca.pem").readText(Charsets.UTF_8).trim())
        val chain = listOf(leaf, ca)
        val key = SoftwarePairingKey("test-$name", privateKey, leaf.publicKey)
        val chainPem = chain.map { certToPem(it) }
        return TestIdentity(
            alias = "test-$name",
            key = key,
            certificateChainPem = chainPem,
            certificates = chain,
            leaf = leaf,
            fingerprint = PairingHash.sha256Hex(leaf.encoded),
        )
    }

    private fun certToPem(cert: X509Certificate): String {
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----"
    }

    private fun runKeytool(vararg args: String) {
        val command = listOf(keytool) + args
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(60, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("keytool timeout")
        }
        if (process.exitValue() != 0) {
            error("keytool failed (${process.exitValue()}): $output")
        }
    }
}

fun testBlankResponse(
    status: Int,
    body: String?,
    headers: Map<String, List<String>> = mapOf("Cache-Control" to listOf("no-store")),
): PairingResponse = PairingResponse(status, headers, body)

fun testNoStore(body: String): String = body

class RecordingTransport(
    var handler: (PairingRequest) -> PairingResponse,
) : PairingTransport {
    val requests = ArrayList<PairingRequest>()

    override fun execute(request: PairingRequest): PairingResponse {
        requests.add(request)
        return handler(request)
    }
}

object TestStorage {
    fun tempFile(): File {
        val dir = Files.createTempDirectory("masach-pairing-storage").toFile()
        return File(dir, "identity.json")
    }
}

fun generateSoftwarePairingKey(alias: String? = null): SoftwarePairingKey {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    val pair = generator.generateKeyPair()
    val random = ByteArray(8).also { SecureRandom().nextBytes(it) }
    val resolvedAlias = alias ?: ("test-key-" + PairingBase64Url.encodeNoPadding(random))
    return SoftwarePairingKey(resolvedAlias, pair.private, pair.public)
}

fun repoFile(relative: String): File {
    val candidates = listOf(File(relative), File("../$relative"), File("app/$relative"))
    return candidates.firstOrNull { it.isFile }
        ?: error("Missing repository file: $relative")
}

