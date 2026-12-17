package io.github.davidrotner.masach.trial.mirroring

import io.github.davidrotner.masach.remote.pairing.Es256
import io.github.davidrotner.masach.remote.pairing.JsonValue
import io.github.davidrotner.masach.remote.pairing.PairingApprovalHost
import io.github.davidrotner.masach.remote.pairing.PairingConfig
import io.github.davidrotner.masach.remote.pairing.PairingException
import io.github.davidrotner.masach.remote.pairing.PairingFailureReason
import io.github.davidrotner.masach.remote.pairing.PairingJson
import io.github.davidrotner.masach.remote.pairing.PairingHash
import io.github.davidrotner.masach.remote.pairing.PairingKey
import io.github.davidrotner.masach.remote.pairing.PairingProofTranscript
import io.github.davidrotner.masach.remote.pairing.PairingPurpose
import io.github.davidrotner.masach.remote.pairing.PairingRequest
import io.github.davidrotner.masach.remote.pairing.PairingResponse
import io.github.davidrotner.masach.remote.pairing.PairingRole
import io.github.davidrotner.masach.remote.pairing.PairingStorage
import io.github.davidrotner.masach.remote.pairing.PairingTransport
import io.github.davidrotner.masach.remote.pairing.PublicKeyJwk
import io.github.davidrotner.masach.remote.pairing.ServerOrigin
import io.github.davidrotner.masach.remote.pairing.StoredTvPairing
import io.github.davidrotner.masach.remote.pairing.TvClientIdentity
import io.github.davidrotner.masach.remote.pairing.TvEnrollmentVerifier
import io.github.davidrotner.masach.remote.pairing.TvPairingKeyStore
import io.github.davidrotner.masach.remote.pairing.TvPairingRepository
import io.github.davidrotner.masach.remote.pairing.TvVersionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.Principal
import java.security.PrivateKey
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager

private class TestClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId?): Clock = this
    override fun instant(): Instant = now

    fun advance(duration: Duration) {
        now = now.plus(duration)
    }
}

private class SoftwarePairingKey(
    override val alias: String,
    val keyPair: KeyPair,
) : PairingKey {
    override fun publicKeyJwk(): PublicKeyJwk = PublicKeyJwk.fromPublicKey(keyPair.public)
    override fun signRaw(message: ByteArray): ByteArray = Es256.signRaw(keyPair.private, message)
}

private class TrialTestIdentity(
    val key: SoftwarePairingKey,
    val certificateChainPem: List<String>,
    val certificates: List<X509Certificate>,
) {
    val leaf: X509Certificate get() = certificates.first()
    val fingerprint: String get() = PairingHash.sha256Hex(leaf.encoded)

    fun enrollmentJson(
        deviceId: String = "dev_trial_0001",
        roomId: String = "room_trial_0001",
        roomName: String = "חדר ניסוי",
    ): JsonValue.Obj = JsonValue.Obj(
        linkedMapOf(
            "deviceId" to JsonValue.Str(deviceId),
            "roomId" to JsonValue.Str(roomId),
            "roomName" to JsonValue.Str(roomName),
            "certificateChainPem" to JsonValue.Arr(certificateChainPem.map { JsonValue.Str(it) }),
            "certificateFingerprintSha256" to JsonValue.Str(fingerprint),
            "notBefore" to JsonValue.Str(leaf.notBefore.toInstant().toString()),
            "notAfter" to JsonValue.Str(leaf.notAfter.toInstant().toString()),
        )
    )
}

private object TrialSyntheticPki {
    private val dir: File by lazy { Files.createTempDirectory("masach-trial-bootstrap-pki").toFile() }
    private val password = "synthetic-local-test".toCharArray()
    private val keytool: String by lazy {
        val candidate = File(System.getProperty("java.home"), "bin/keytool")
        if (candidate.isFile) candidate.absolutePath else "keytool"
    }
    private val caPem: String by lazy {
        val caP12 = File(dir, "ca.p12")
        runKeytool(
            "-genkeypair", "-alias", "ca", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=Masach Trial Test CA",
            "-validity", "3650", "-ext", "bc:c", "-ext", "ku:c=keyCertSign,cRLSign",
            "-keystore", caP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-keypass", String(password),
        )
        val caPemFile = File(dir, "ca.pem")
        runKeytool(
            "-exportcert", "-alias", "ca", "-rfc", "-file", caPemFile.absolutePath,
            "-keystore", caP12.absolutePath, "-storetype", "PKCS12", "-storepass", String(password),
        )
        caPemFile.readText(Charsets.UTF_8).trim()
    }

    val identity: TrialTestIdentity by lazy {
        val caPemText = caPem
        val base = "leaf"
        val leafP12 = File(dir, "$base.p12")
        val csr = File(dir, "$base.csr")
        val leafPemFile = File(dir, "$base.pem")
        runKeytool(
            "-genkeypair", "-alias", "leaf", "-keyalg", "EC", "-groupname", "secp256r1",
            "-sigalg", "SHA256withECDSA", "-dname", "CN=Masach Trial Test TV",
            "-validity", "3650", "-keystore", leafP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-keypass", String(password),
        )
        runKeytool(
            "-certreq", "-alias", "leaf", "-file", csr.absolutePath,
            "-keystore", leafP12.absolutePath, "-storetype", "PKCS12", "-storepass", String(password),
        )
        runKeytool(
            "-gencert", "-alias", "ca", "-infile", csr.absolutePath, "-outfile", leafPemFile.absolutePath,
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
            "-importcert", "-alias", "leaf", "-file", leafPemFile.absolutePath,
            "-keystore", leafP12.absolutePath, "-storetype", "PKCS12",
            "-storepass", String(password), "-noprompt",
        )
        val store = KeyStore.getInstance("PKCS12")
        leafP12.inputStream().use { store.load(it, password) }
        val privateKey = store.getKey("leaf", password) as PrivateKey
        val leafPem = leafPemFile.readText(Charsets.UTF_8).trim()
        val leaf = parseCert(leafPem)
        val ca = parseCert(caPemText)
        val keyAlias = "masach-tv-synthetic-leaf"
        val key = SoftwarePairingKey(keyAlias, KeyPair(leaf.publicKey, privateKey))
        TrialTestIdentity(
            key = key,
            certificateChainPem = listOf(certToPem(leaf), certToPem(ca)),
            certificates = listOf(leaf, ca),
        )
    }

    private fun parseCert(pem: String): X509Certificate {
        val factory = CertificateFactory.getInstance("X.509")
        return pem.byteInputStream(Charsets.UTF_8).use { factory.generateCertificate(it) as X509Certificate }
    }

    private fun certToPem(cert: X509Certificate): String {
        val encoded = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(cert.encoded)
        return "-----BEGIN CERTIFICATE-----\n$encoded\n-----END CERTIFICATE-----"
    }

    private fun runKeytool(vararg args: String) {
        val process = ProcessBuilder(listOf(keytool) + args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        if (!process.waitFor(60, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("keytool timeout")
        }
        if (process.exitValue() != 0) {
            error("keytool failed (${process.exitValue()}): $output")
        }
    }
}

private class FakeTrialKeyStore(
    private val keyFactory: () -> PairingKey,
) : TvPairingKeyStore {
    val keys = LinkedHashMap<String, PairingKey>()
    val createdAliases = ArrayList<String>()
    val deletedAliases = ArrayList<String>()
    var keyManagerRequests = 0

    override fun createKey(): PairingKey {
        val key = keyFactory()
        keys[key.alias] = key
        createdAliases += key.alias
        return key
    }

    override fun loadKey(alias: String, publicKeyJwk: PublicKeyJwk): PairingKey? =
        keys[alias]?.takeIf { it.publicKeyJwk() == publicKeyJwk }

    override fun deleteKey(alias: String) {
        if (keys.remove(alias) != null) deletedAliases += alias
    }

    override fun createKeyManager(
        alias: String,
        certificateChain: List<X509Certificate>,
    ): X509ExtendedKeyManager {
        keyManagerRequests += 1
        val keyAlias = alias
        val chain = certificateChain.toTypedArray()
        return object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(keyAlias)

            override fun chooseClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String = keyAlias

            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String = keyAlias

            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                socket: Socket?,
            ): String? = null
            override fun chooseEngineServerAlias(
                keyType: String?,
                issuers: Array<out Principal>?,
                engine: SSLEngine?,
            ): String? = null
            override fun getCertificateChain(alias: String?): Array<X509Certificate>? =
                if (alias == keyAlias) chain else null
            override fun getPrivateKey(alias: String?): PrivateKey? {
                if (alias != keyAlias) return null
                return (keys[alias] as? SoftwarePairingKey)?.keyPair?.private
            }
        }
    }
}

private class MemoryPairingStorage : PairingStorage {
    var record: StoredTvPairing? = null
    var saves = 0
    var clears = 0

    override fun load(): StoredTvPairing? = record

    override fun save(record: StoredTvPairing) {
        saves += 1
        this.record = record
    }

    override fun clear() {
        clears += 1
        record = null
    }
}

private class TestPairingTransport(
    var handler: (PairingRequest) -> PairingResponse,
) : PairingTransport {
    val requests = ArrayList<PairingRequest>()

    override fun execute(request: PairingRequest): PairingResponse {
        requests += request
        return handler(request)
    }
}

private fun noStoreResponse(status: Int, body: String): PairingResponse =
    PairingResponse(status, mapOf("Cache-Control" to listOf("no-store")), body)

class TrialBootstrapTest {
    private val pki = TrialSyntheticPki.identity
    private val clock = TestClock(Instant.now().plusSeconds(60))
    private val config = PairingConfig()
    private val origin = ServerOrigin.parse("https://hub.example.com:8443")
    private val verifier = TvEnrollmentVerifier()

    private val tvInfo = TvVersionInfo("0.1.0-trial", 1, "debug")

    private fun newRepository(
        storage: MemoryPairingStorage = MemoryPairingStorage(),
        keyStore: FakeTrialKeyStore = FakeTrialKeyStore { pki.key },
    ): TvPairingRepository = TvPairingRepository(storage, keyStore, clock, config, verifier)

    private fun newController(
        repository: TvPairingRepository,
        transportFactory: (ServerOrigin) -> PairingTransport,
    ): TrialBootstrapController = TrialBootstrapController(
        repository = repository,
        clock = clock,
        config = config,
        transportFactory = transportFactory,
        enrollmentVerifier = verifier,
        tvInfoProvider = { tvInfo },
    )

    private fun verificationFor(identity: TrialTestIdentity): io.github.davidrotner.masach.remote.pairing.ValidatedTvEnrollment =
        verifier.verify(
            obj = identity.enrollmentJson().values,
            expectedPublicKey = identity.key.publicKeyJwk(),
            now = clock.now,
        )

    private fun approvedEnrollment(
        controller: TrialBootstrapController,
        keyStore: FakeTrialKeyStore,
        storage: MemoryPairingStorage,
    ): TvClientIdentity {
        var state = "pending"
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val expiresAt = clock.now.plus(Duration.ofSeconds(120)).toString()
        val claimId = "claim_trial_0001"
        val pollSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        val transport = TestPairingTransport { request ->
            when {
                request.path == "/v1/pairings/challenges" -> noStoreResponse(
                    201,
                    "{\"protocolVersion\":\"1.0\",\"challengeId\":\"challenge_trial_0001\"," +
                        "\"nonce\":\"$nonce\",\"purpose\":\"tv_claim\",\"expiresAt\":\"$expiresAt\"}",
                )
                request.path == "/v1/pairings/claim" -> noStoreResponse(
                    202,
                    "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"pollSecret\":\"$pollSecret\"," +
                        "\"kind\":\"tv\",\"status\":\"pending_console_approval\"," +
                        "\"verificationNumber\":\"654321\",\"expiresAt\":\"$expiresAt\"}",
                )
                request.path == "/v1/pairings/claims/$claimId/status" -> when (state) {
                    "pending" -> noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                            "\"status\":\"pending_console_approval\",\"verificationNumber\":\"654321\"," +
                            "\"expiresAt\":\"$expiresAt\"}",
                    )
                    "approved" -> {
                        val enrollment = PairingJson.stringify(pki.enrollmentJson())
                        noStoreResponse(
                            200,
                            "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                                "\"status\":\"approved\",\"enrollment\":$enrollment}",
                        )
                    }
                    else -> noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\",\"status\":\"$state\"}",
                    )
                }
                else -> error("unexpected path")
            }
        }
        val repository = newRepository(storage, keyStore)
        val controller = newController(repository) { transport }
        controller.start(origin.baseUrl, "12345678")
        assertEquals(1, keyStore.keys.size)
        assertNull(storage.record)
        state = "approved"
        val paired = controller.poll()
        assertTrue(paired is TrialBootstrapState.Paired)
        assertEquals("dev_trial_0001", (paired as TrialBootstrapState.Paired).deviceId)
        assertEquals("room_trial_0001", paired.roomId)
        assertNotNull(storage.record)
        assertEquals(1, storage.saves)
        val identity = controller.createMtlsIdentity()
        assertEquals("dev_trial_0001", identity.deviceId)
        assertEquals("room_trial_0001", identity.roomId)
        assertEquals(origin.baseUrl, identity.serverOrigin.baseUrl)
        TrialMtlsClientFactory.create(identity, config)
        assertNotNull(keyStore.keys[pki.key.alias])
        return identity
    }

    @Test
    fun rejectsUnverifiedHostAndInvalidCodeBeforeCreatingKeyOrTransport() {
        val storage = MemoryPairingStorage()
        val keyStore = FakeTrialKeyStore { error("key must not be created") }
        val repository = newRepository(storage, keyStore)
        var transportFactoryCalls = 0
        val controller = newController(repository) {
            transportFactoryCalls += 1
            error("transport must not be created")
        }
        for (bad in listOf(
            "http://hub.example.com",
            "https://192.168.1.10:8443",
            "https://localhost:8443",
            "https://user@hub.example.com",
            "https://hub.example.com/path",
            "https://hub.example.com?x=1",
        )) {
            try {
                controller.start(bad, "12345678")
                fail("expected host rejection for $bad")
            } catch (error: PairingException) {
                assertEquals(PairingFailureReason.HTTPS_REQUIRED, error.reason)
            }
        }
        try {
            controller.start("https://hub.example.com", "1234567")
            fail("short code must be rejected")
        } catch (error: PairingException) {
            assertEquals(PairingFailureReason.CODE_INVALID, error.reason)
        }
        assertEquals(0, keyStore.createdAliases.size)
        assertEquals(0, storage.saves)
        assertEquals(0, transportFactoryCalls)
    }

    @Test
    fun bootstrapSignsChallengeWithKeyAndPersistsOnlyAfterConsoleApproval() {
        val storage = MemoryPairingStorage()
        val keyStore = FakeTrialKeyStore { pki.key }
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val expiresAt = clock.now.plus(Duration.ofSeconds(120)).toString()
        val claimId = "claim_trial_0001"
        val pollSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
        var status = "pending"
        var verifiedSignature = false
        val transport = TestPairingTransport { request ->
            when (request.path) {
                "/v1/pairings/challenges" -> noStoreResponse(
                    201,
                    "{\"protocolVersion\":\"1.0\",\"challengeId\":\"challenge_trial_0001\"," +
                        "\"nonce\":\"$nonce\",\"purpose\":\"tv_claim\",\"expiresAt\":\"$expiresAt\"}",
                )
                "/v1/pairings/claim" -> {
                    val body = request.body ?: error("missing claim body")
                    val obj = PairingJson.objectValue(body)
                    assertEquals("tv", (obj["kind"] as JsonValue.Str).value)
                    assertEquals("12345678", (obj["code"] as JsonValue.Str).value)
                    val challengeId = (obj["challengeId"] as JsonValue.Str).value
                    val jwk = PublicKeyJwk.parse(obj["clientPublicKey"] ?: error("missing key"))
                    assertEquals(pki.key.publicKeyJwk(), jwk)
                    val proof = (obj["proof"] as JsonValue.Obj).values
                    val signature = (proof["signature"] as JsonValue.Str).value
                    val raw = Base64.getUrlDecoder().decode(signature)
                    val transcript = PairingProofTranscript.canonical(
                        challengeId,
                        nonce,
                        PairingPurpose.TV_CLAIM,
                        "12345678",
                    )
                    verifiedSignature = Es256.verifyRaw(jwk.toEcPublicKey(), transcript, raw)
                    noStoreResponse(
                        202,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"pollSecret\":\"$pollSecret\"," +
                            "\"kind\":\"tv\",\"status\":\"pending_console_approval\"," +
                            "\"verificationNumber\":\"654321\",\"expiresAt\":\"$expiresAt\"}",
                    )
                }
                "/v1/pairings/claims/$claimId/status" -> when (status) {
                    "pending" -> noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                            "\"status\":\"pending_console_approval\",\"verificationNumber\":\"654321\"," +
                            "\"expiresAt\":\"$expiresAt\"}",
                    )
                    "approved" -> noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                            "\"status\":\"approved\",\"enrollment\":${PairingJson.stringify(pki.enrollmentJson())}}",
                    )
                    else -> error("bad status")
                }
                else -> error("unexpected path ${request.path}")
            }
        }
        val repository = newRepository(storage, keyStore)
        val controller = newController(repository) { transport }

        val started = controller.start(origin.baseUrl, "12345678")
        assertEquals("654321", started.verificationNumber)
        assertTrue(controller.hasPending())
        assertEquals(1, keyStore.createdAliases.size)
        assertNull(storage.record)
        assertEquals(0, storage.saves)
        assertTrue(verifiedSignature)

        val pending = controller.poll()
        assertTrue(pending is TrialBootstrapState.Pending)
        assertNull(storage.record)
        assertEquals(0, storage.saves)

        status = "approved"
        val paired = controller.poll()
        assertTrue(paired is TrialBootstrapState.Paired)
        assertEquals("dev_trial_0001", (paired as TrialBootstrapState.Paired).deviceId)
        assertNotNull(storage.record)
        assertEquals(1, storage.saves)
        assertFalse(controller.hasPending())
        assertEquals(pki.key.alias, storage.record?.keyAlias)
        assertFalse(storage.record.toString().contains("PRIVATE KEY"))

        val identity = controller.createMtlsIdentity()
        assertEquals("dev_trial_0001", identity.deviceId)
        assertEquals("room_trial_0001", identity.roomId)
        assertEquals(origin.baseUrl, identity.serverOrigin.baseUrl)
        assertEquals(pki.fingerprint, identity.certificateFingerprintSha256)
        assertNotNull(TrialMtlsClientFactory.create(identity, config))

        try {
            controller.start(origin.baseUrl, "12345678")
            fail("paired identity must not be silently replaced")
        } catch (error: TrialBootstrapException) {
            assertEquals("already_paired", error.code)
        }
        assertEquals(1, keyStore.createdAliases.size)
    }

    @Test
    fun cancelExpiryRejectionConsumedAndNetworkRetryCleanPendingKey() {
        val storage = MemoryPairingStorage()
        val keyStore = FakeTrialKeyStore { pki.key }
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        var status = "pending"
        var throwNetwork = false
        val claimId = "claim_trial_0001"
        val pollSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 2).toByte() })
        val transport = TestPairingTransport { request ->
            when (request.path) {
                "/v1/pairings/challenges" -> noStoreResponse(
                    201,
                    "{\"protocolVersion\":\"1.0\",\"challengeId\":\"challenge_trial_0001\"," +
                        "\"nonce\":\"$nonce\",\"purpose\":\"tv_claim\"," +
                        "\"expiresAt\":\"${clock.now.plus(Duration.ofSeconds(120))}\"}",
                )
                "/v1/pairings/claim" -> noStoreResponse(
                    202,
                    "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"pollSecret\":\"$pollSecret\"," +
                        "\"kind\":\"tv\",\"status\":\"pending_console_approval\"," +
                        "\"verificationNumber\":\"654321\"," +
                        "\"expiresAt\":\"${clock.now.plus(Duration.ofSeconds(120))}\"}",
                )
                "/v1/pairings/claims/$claimId/status" -> {
                    if (throwNetwork) throw PairingException(PairingFailureReason.NETWORK_UNAVAILABLE)
                    when (status) {
                        "pending" -> noStoreResponse(
                            200,
                            "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                                "\"status\":\"pending_console_approval\",\"verificationNumber\":\"654321\"," +
                                "\"expiresAt\":\"${clock.now.plus(Duration.ofSeconds(120))}\"}",
                        )
                        "rejected" -> noStoreResponse(
                            200,
                            "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                                "\"status\":\"rejected\",\"reason\":\"console_rejected\"}",
                        )
                        "consumed", "expired" -> noStoreResponse(
                            200,
                            "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\",\"status\":\"$status\"}",
                        )
                        else -> error("bad status")
                    }
                }
                else -> error("unexpected path")
            }
        }
        val repository = newRepository(storage, keyStore)
        val controller = newController(repository) { transport }

        controller.start(origin.baseUrl, "12345678")
        assertEquals(1, keyStore.keys.size)
        controller.cancelPending()
        assertEquals(0, keyStore.keys.size)
        assertEquals(1, keyStore.deletedAliases.size)
        assertFalse(controller.hasPending())
        try {
            controller.poll()
            fail("poll after cancel must not continue")
        } catch (error: TrialBootstrapException) {
            assertEquals("not_pending", error.code)
        }

        controller.start(origin.baseUrl, "12345678")
        clock.advance(Duration.ofSeconds(121))
        val expiredLocally = controller.poll()
        assertTrue(expiredLocally is TrialBootstrapState.Unpaired)
        assertEquals(PairingFailureReason.CLAIM_EXPIRED, (expiredLocally as TrialBootstrapState.Unpaired).reason)
        assertEquals(0, keyStore.keys.size)
        assertNull(storage.record)
        assertEquals(0, storage.saves)

        // Restore a fresh clock/claim window for server-side terminal outcomes.
        for ((serverStatus, expectedReason) in listOf(
            "rejected" to PairingFailureReason.CLAIM_REJECTED,
            "consumed" to PairingFailureReason.CLAIM_CONSUMED,
            "expired" to PairingFailureReason.CLAIM_EXPIRED,
        )) {
            clock.now = Instant.now().plusSeconds(60)
            status = "pending"
            controller.start(origin.baseUrl, "12345678")
            assertEquals(1, keyStore.keys.size)
            status = serverStatus
            val result = controller.poll()
            assertTrue(result is TrialBootstrapState.Unpaired)
            assertEquals(expectedReason, (result as TrialBootstrapState.Unpaired).reason)
            assertEquals(0, keyStore.keys.size)
            assertNull(storage.record)
        }

        clock.now = Instant.now().plusSeconds(60)
        status = "pending"
        controller.start(origin.baseUrl, "12345678")
        throwNetwork = true
        try {
            controller.poll()
            fail("network failure should surface")
        } catch (error: PairingException) {
            assertEquals(PairingFailureReason.NETWORK_UNAVAILABLE, error.reason)
        }
        assertTrue(controller.hasPending())
        assertEquals(1, keyStore.keys.size)
        clock.advance(Duration.ofSeconds(121))
        val expiredAfterNetwork = controller.poll()
        assertEquals(
            PairingFailureReason.CLAIM_EXPIRED,
            (expiredAfterNetwork as TrialBootstrapState.Unpaired).reason,
        )
        assertEquals(0, keyStore.keys.size)
        assertFalse(controller.hasPending())
    }

    @Test
    fun unpairServerRevocationAndExpiredCertificateClearKeyAndStorage() {
        val storage = MemoryPairingStorage()
        val keyStore = FakeTrialKeyStore { pki.key }
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val claimId = "claim_trial_0001"
        val pollSecret = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 3).toByte() })
        val transport = TestPairingTransport { request ->
            when (request.path) {
                "/v1/pairings/challenges" -> noStoreResponse(
                    201,
                    "{\"protocolVersion\":\"1.0\",\"challengeId\":\"challenge_trial_0001\"," +
                        "\"nonce\":\"$nonce\",\"purpose\":\"tv_claim\"," +
                        "\"expiresAt\":\"${clock.now.plus(Duration.ofSeconds(120))}\"}",
                )
                "/v1/pairings/claim" -> noStoreResponse(
                    202,
                    "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"pollSecret\":\"$pollSecret\"," +
                        "\"kind\":\"tv\",\"status\":\"pending_console_approval\"," +
                        "\"verificationNumber\":\"654321\"," +
                        "\"expiresAt\":\"${clock.now.plus(Duration.ofSeconds(120))}\"}",
                )
                "/v1/pairings/claims/$claimId/status" -> noStoreResponse(
                    200,
                    "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\",\"kind\":\"tv\"," +
                        "\"status\":\"approved\",\"enrollment\":${PairingJson.stringify(pki.enrollmentJson())}}",
                )
                else -> error("unexpected path")
            }
        }
        val repository = newRepository(storage, keyStore)
        val controller = newController(repository) { transport }

        fun enroll() {
            controller.start(origin.baseUrl, "12345678")
            val paired = controller.poll()
            assertTrue(paired is TrialBootstrapState.Paired)
            assertNotNull(storage.record)
            assertEquals(1, keyStore.keys.size)
        }

        enroll()
        controller.unpair()
        assertNull(storage.record)
        assertEquals(0, keyStore.keys.size)
        assertTrue(keyStore.deletedAliases.contains(pki.key.alias))
        try {
            controller.createMtlsIdentity()
            fail("unpaired identity must fail closed")
        } catch (error: PairingException) {
            assertEquals(PairingFailureReason.PAIRING_MISSING, error.reason)
        }

        enroll()
        controller.onServerRevocation()
        assertNull(storage.record)
        assertEquals(0, keyStore.keys.size)

        enroll()
        clock.now = pki.leaf.notAfter.toInstant().plusSeconds(1)
        val expired = controller.loadState()
        assertTrue(expired is TrialBootstrapState.Unpaired)
        assertEquals(PairingFailureReason.CERTIFICATE_EXPIRED, (expired as TrialBootstrapState.Unpaired).reason)
        assertNull(storage.record)
        assertEquals(0, keyStore.keys.size)
        try {
            controller.createMtlsIdentity()
            fail("expired certificate must fail closed")
        } catch (error: PairingException) {
            assertEquals(PairingFailureReason.PAIRING_MISSING, error.reason)
        }
    }

    @Test
    fun orphanKeyPolicyOnlyDeletesTrialPrefixAndKeepsActiveAlias() {
        val aliases = listOf(
            "masach-tv-active",
            "masach-tv-orphan-1",
            "masach-tv-orphan-2",
            "unrelated-key",
            "another-tv-alias",
        )
        assertEquals(
            listOf("masach-tv-orphan-1", "masach-tv-orphan-2"),
            TrialBootstrapPolicy.pendingKeyAliasesToDelete(aliases, keepAlias = "masach-tv-active"),
        )
        assertEquals(
            listOf("masach-tv-active", "masach-tv-orphan-1", "masach-tv-orphan-2"),
            TrialBootstrapPolicy.pendingKeyAliasesToDelete(aliases, keepAlias = null),
        )
    }

    @Test
    fun ownerPhonePairingUsesVerifiedHostMtlsAndPhysicalDecisionOnly() {
        val approvalEvents = ArrayList<String>()
        val approvalHost = object : PairingApprovalHost {
            override fun onApprovalModalOpened(kind: String) {
                approvalEvents += "open:$kind"
            }

            override fun onApprovalModalClosed(kind: String, outcome: String) {
                approvalEvents += "close:$kind:$outcome"
            }
        }
        val nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { it.toByte() })
        val claimId = "claim_browser_0001"
        val sessionId = "pairing_trial_0001"
        val expiresAt = clock.now.plus(Duration.ofSeconds(120)).toString()
        var claimReady = false
        var sessionStatus = "open"
        var decisionStatus: String? = null
        var decisionBodies = ArrayList<String>()
        val transport = TestPairingTransport { request ->
            when (request.path) {
                "/v1/tv/pairing-sessions" -> {
                    assertTrue(request.requiresMtls)
                    noStoreResponse(
                        201,
                        "{\"protocolVersion\":\"1.0\",\"pairingSessionId\":\"$sessionId\"," +
                            "\"room\":{\"id\":\"room_trial_0001\",\"name\":\"חדר ניסוי\"}," +
                            "\"requestedRole\":\"room_owner\",\"code\":\"87654321\"," +
                            "\"verificationNumber\":\"112233\",\"fixedUrl\":\"https://hub.example.com:8443/pair\"," +
                            "\"expiresAt\":\"$expiresAt\",\"maxAttempts\":5}",
                    )
                }
                "/v1/tv/pairing-sessions/$sessionId" -> {
                    assertTrue(request.requiresMtls)
                    val claims = if (claimReady && sessionStatus == "open") {
                        "[{\"claimId\":\"$claimId\",\"requestedRole\":\"room_owner\"," +
                            "\"room\":{\"id\":\"room_trial_0001\",\"name\":\"חדר ניסוי\"}," +
                            "\"verificationNumber\":\"112233\",\"status\":\"pending_physical_approval\"," +
                            "\"expiresAt\":\"$expiresAt\"}]"
                    } else {
                        "[]"
                    }
                    noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"pairingSessionId\":\"$sessionId\"," +
                            "\"status\":\"$sessionStatus\",\"expiresAt\":\"$expiresAt\",\"claims\":$claims}",
                    )
                }
                "/v1/tv/pairing-claims/$claimId/decision" -> {
                    assertTrue(request.requiresMtls)
                    val body = request.body ?: error("missing decision body")
                    decisionBodies += body
                    val obj = PairingJson.objectValue(body)
                    val decision = (obj["decision"] as JsonValue.Str).value
                    assertEquals("112233", (obj["verificationNumber"] as JsonValue.Str).value)
                    assertEquals(true, (obj["physicalRemoteConfirmed"] as JsonValue.Bool).value)
                    assertEquals(
                        "physical_remote_local_modal",
                        (obj["approvalChannel"] as JsonValue.Str).value,
                    )
                    decisionStatus = if (decision == "approve") "approved" else "rejected"
                    sessionStatus = if (decision == "approve") "consumed" else "cancelled"
                    val grant = if (decision == "approve") "\"grant_00000001\"" else "null"
                    noStoreResponse(
                        200,
                        "{\"protocolVersion\":\"1.0\",\"claimId\":\"$claimId\"," +
                            "\"status\":\"$decisionStatus\",\"decidedAt\":\"${clock.now}\"," +
                            "\"grantId\":$grant}",
                    )
                }
                else -> error("unexpected path ${request.path}")
            }
        }
        val storage = MemoryPairingStorage()
        val keyStore = FakeTrialKeyStore { pki.key }
        val repository = newRepository(storage, keyStore)
        val enrollment = verificationFor(pki)
        val key = repository.createPendingKey()
        repository.completeEnrollment(origin, key, enrollment)
        val identity = repository.createMtlsIdentity()
        var factoryCalls = 0
        val controller = TrialOwnerPairingController(
            clock = clock,
            config = config,
            approvalHost = approvalHost,
            transportFactory = { factoryIdentity, _ ->
                factoryCalls += 1
                assertEquals("dev_trial_0001", factoryIdentity.deviceId)
                transport
            },
        )

        val session = controller.createSession(identity, PairingRole.ROOM_OWNER)
        assertEquals("87654321", session.code)
        assertEquals("112233", session.verificationNumber)
        assertEquals("https://hub.example.com:8443/pair", session.fixedUrl)
        assertEquals("room_trial_0001", session.room.id)
        assertEquals(1, factoryCalls)

        val waiting = controller.poll()
        assertTrue(waiting is TrialOwnerPairingPoll.Waiting)
        claimReady = true
        val pending = controller.poll()
        assertTrue(pending is TrialOwnerPairingPoll.ClaimPending)
        val claim = (pending as TrialOwnerPairingPoll.ClaimPending).claim
        assertEquals(claimId, claim.claimId)

        controller.presentClaim(claim)
        assertEquals(listOf("open:pairing"), approvalEvents)
        val approved = controller.approveActive()
        assertEquals("approved", approved.status)
        assertEquals("grant_00000001", approved.grantId)
        assertEquals(listOf("open:pairing", "close:pairing:approved"), approvalEvents)
        assertEquals(1, decisionBodies.size)
        assertTrue(decisionBodies[0].contains("\"decision\":\"approve\""))
        val closed = controller.poll()
        assertTrue(closed is TrialOwnerPairingPoll.Closed)
        assertEquals("consumed", (closed as TrialOwnerPairingPoll.Closed).status)
        assertNull(controller.currentSession())

        // Reject path uses BACK and closes the server session; dismiss sends nothing.
        approvalEvents.clear()
        decisionBodies.clear()
        claimReady = false
        sessionStatus = "open"
        controller.createSession(identity, PairingRole.ROOM_OWNER)
        claimReady = true
        val rejectPoll = controller.poll() as TrialOwnerPairingPoll.ClaimPending
        controller.presentClaim(rejectPoll.claim)
        val rejected = controller.rejectActive()
        assertEquals("rejected", rejected.status)
        assertNull(rejected.grantId)
        assertEquals(listOf("open:pairing", "close:pairing:rejected"), approvalEvents)
        assertEquals(1, decisionBodies.size)
        assertTrue(decisionBodies[0].contains("\"decision\":\"reject\""))
        controller.poll()

        approvalEvents.clear()
        decisionBodies.clear()
        claimReady = false
        sessionStatus = "open"
        controller.createSession(identity, PairingRole.ROOM_OWNER)
        claimReady = true
        val dismissPoll = controller.poll() as TrialOwnerPairingPoll.ClaimPending
        controller.presentClaim(dismissPoll.claim)
        controller.dismissActive()
        assertEquals(listOf("open:pairing", "close:pairing:dismissed"), approvalEvents)
        assertTrue(decisionBodies.isEmpty())
        controller.cancelLocal()
        assertNull(controller.currentSession())

        // Local expiry clears state and never sends a decision.
        approvalEvents.clear()
        decisionBodies.clear()
        claimReady = false
        sessionStatus = "open"
        controller.createSession(identity, PairingRole.ROOM_OWNER)
        clock.advance(Duration.ofSeconds(121))
        val expired = controller.poll()
        assertTrue(expired is TrialOwnerPairingPoll.Closed)
        assertEquals("expired", (expired as TrialOwnerPairingPoll.Closed).status)
        assertEquals(PairingFailureReason.CLAIM_EXPIRED, expired.reason)
        assertNull(controller.currentSession())
        assertTrue(decisionBodies.isEmpty())
    }
}
