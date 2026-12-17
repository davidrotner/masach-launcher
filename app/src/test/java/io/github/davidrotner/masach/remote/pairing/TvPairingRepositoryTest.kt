package io.github.davidrotner.masach.remote.pairing

import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.Principal
import java.time.Duration
import java.time.Instant
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FakePairingKeyStore : TvPairingKeyStore {
    val keys = LinkedHashMap<String, PairingKey>()
    var nextKeyFactory: () -> PairingKey = { error("no key factory configured") }
    var keyManagerCreated = 0

    fun adopt(key: PairingKey) {
        keys[key.alias] = key
    }

    override fun createKey(): PairingKey {
        val key = nextKeyFactory()
        keys[key.alias] = key
        return key
    }

    override fun loadKey(alias: String, publicKeyJwk: PublicKeyJwk): PairingKey? {
        val key = keys[alias] ?: return null
        return key.takeIf { it.publicKeyJwk() == publicKeyJwk }
    }

    override fun deleteKey(alias: String) {
        keys.remove(alias)
    }

    override fun createKeyManager(
        alias: String,
        certificateChain: List<java.security.cert.X509Certificate>,
    ): X509ExtendedKeyManager {
        keyManagerCreated++
        return object : X509ExtendedKeyManager() {
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?): Array<String> =
                arrayOf(alias)
            override fun chooseClientAlias(
                keyTypes: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?,
            ): String = alias
            override fun chooseEngineClientAlias(
                keyTypes: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?,
            ): String = alias
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(
                keyType: String?, issuers: Array<out Principal>?, socket: Socket?,
            ): String? = null
            override fun chooseEngineServerAlias(
                keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?,
            ): String? = null
            override fun getCertificateChain(alias: String?): Array<java.security.cert.X509Certificate>? =
                certificateChain.toTypedArray()
            override fun getPrivateKey(alias: String?): java.security.PrivateKey? =
                (keys[alias] as? SoftwarePairingKey)?.privateKey
        }
    }
}

class TvPairingRepositoryTest {
    private val primary = SyntheticPki.identity("repo-primary")
    private val renewed = SyntheticPki.identity("repo-renewed")
    private val now = Instant.now().plusSeconds(120)
    private val clock = MutableClock(now)
    private val config = PairingConfig()
    private val origin = ServerOrigin.parse("https://hub.example.com")
    private val verifier = TvEnrollmentVerifier()

    private fun verifiedEnrollment(
        identity: TestIdentity,
        deviceId: String = "dev_synthetic_tv_0001",
        roomId: String = "room_synthetic_living",
    ): ValidatedTvEnrollment {
        val obj = PairingJson.objectValue(identity.enrollmentJson(deviceId = deviceId, roomId = roomId))
        return verifier.verify(
            obj = obj,
            expectedPublicKey = identity.key.publicKeyJwk(),
            now = clock.now,
            expectedDeviceId = deviceId,
            expectedRoomId = roomId,
        )
    }

    private fun repository(
        storage: PairingStorage,
        keyStore: FakePairingKeyStore,
    ): TvPairingRepository = TvPairingRepository(storage, keyStore, clock, config, verifier)

    private fun enrolled(
        storage: PairingStorage = FilePairingStorage(TestStorage.tempFile()),
    ): Triple<TvPairingRepository, FakePairingKeyStore, FilePairingStorage> {
        val keyStore = FakePairingKeyStore()
        keyStore.nextKeyFactory = { primary.key }
        val fileStorage = storage as? FilePairingStorage ?: FilePairingStorage(TestStorage.tempFile())
        val repo = repository(fileStorage, keyStore)
        val key = repo.createPendingKey()
        assertEquals(primary.key, key)
        val enrollment = verifiedEnrollment(primary)
        repo.completeEnrollment(origin, key, enrollment)
        return Triple(repo, keyStore, fileStorage)
    }

    @Test
    fun fileStorageRoundTripsWithPrivatePermissionsAndNoPrivateKey() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        assertNull(storage.load())
        val record = StoredTvPairing(
            deviceId = primary.enrollmentJson().let { "dev_synthetic_tv_0001" },
            roomId = "room_synthetic_living",
            roomName = "סלון בדיקה",
            serverBaseUrl = "https://hub.example.com",
            keyAlias = primary.key.alias,
            publicKeyJwk = primary.key.publicKeyJwk(),
            certificateChainPem = primary.certificateChainPem,
            certificateFingerprintSha256 = primary.fingerprint,
            notBefore = primary.leaf.notBefore.toInstant(),
            notAfter = primary.leaf.notAfter.toInstant(),
            pairedAt = now,
        )
        storage.save(record)
        assertTrue(file.exists())
        val loaded = storage.load()
        assertEquals(record, loaded)
        val raw = file.readText(Charsets.UTF_8)
        assertFalse(raw.contains("\"d\""))
        assertFalse(raw.contains("PRIVATE KEY"))
        assertFalse(raw.contains("synthetic-test-pass"))
        try {
            val permissions = Files.getPosixFilePermissions(file.toPath())
            assertTrue(permissions.contains(PosixFilePermission.OWNER_READ))
            assertTrue(permissions.contains(PosixFilePermission.OWNER_WRITE))
            assertFalse(permissions.contains(PosixFilePermission.GROUP_READ))
            assertFalse(permissions.contains(PosixFilePermission.OTHERS_READ))
            assertFalse(permissions.contains(PosixFilePermission.OWNER_EXECUTE))
        } catch (_: UnsupportedOperationException) {
            // Non-POSIX test filesystem; permission tuning is a no-op there.
        }
        storage.clear()
        assertFalse(file.exists())
        assertNull(storage.load())
        storage.clear() // idempotent
    }

    @Test
    fun corruptOrTamperedStorageFailsClosed() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        file.writeText("{not json", Charsets.UTF_8)
        assertFailure(PairingFailureReason.STORAGE_ERROR) { storage.load() }
        file.writeText("""{"schema":2}""", Charsets.UTF_8)
        assertFailure(PairingFailureReason.STORAGE_ERROR) { storage.load() }
        file.writeText("[]", Charsets.UTF_8)
        assertFailure(PairingFailureReason.STORAGE_ERROR) { storage.load() }
    }

    @Test
    fun enrollmentIsPersistedAndRevalidatedWithBoundIdentityAndMtlsMaterials() {
        val (repo, keyStore, storage) = enrolled()
        val current = repo.loadCurrentOrNull()!!
        assertEquals("dev_synthetic_tv_0001", current.deviceId)
        assertEquals("room_synthetic_living", current.roomId)
        assertEquals(primary.key.alias, current.keyAlias)
        assertEquals(primary.fingerprint, current.certificateFingerprintSha256)
        assertNotNull(storage.load())

        val identity = repo.createMtlsIdentity()
        assertEquals("dev_synthetic_tv_0001", identity.deviceId)
        assertEquals("room_synthetic_living", identity.roomId)
        assertEquals("https://hub.example.com", identity.serverOrigin.baseUrl)
        assertEquals(primary.certificateChainPem, identity.certificateChainPem)
        assertEquals(primary.key.publicKeyJwk(), identity.publicKeyJwk)
        assertEquals(1, keyStore.keyManagerCreated)
        val manager = identity.keyManager
        assertEquals(arrayOf(primary.key.alias).toList(), manager.getClientAliases("EC", null)?.toList())
        assertEquals(primary.key.alias, manager.chooseClientAlias(arrayOf("EC"), null, null))
        assertEquals(primary.certificates.size, manager.getCertificateChain(primary.key.alias)?.size)
        assertNull(manager.chooseServerAlias("EC", null, null))
        val sslContext = identity.createMtlsSslContext()
        assertEquals("TLS", sslContext.protocol)
        assertNotNull(sslContext.socketFactory)
        // Certificates are valid at the injected clock.
        assertTrue(primary.leaf.notBefore.toInstant() <= clock.now)
        assertTrue(primary.leaf.notAfter.toInstant() >= clock.now)
    }

    @Test
    fun pinnedTrustAnchorIsSupportedAndNonCaRootIsRejected() {
        val anchored = TvEnrollmentVerifier(listOf(SyntheticPki.caPem)).verify(
            obj = PairingJson.objectValue(primary.enrollmentJson()),
            expectedPublicKey = primary.key.publicKeyJwk(),
            now = clock.now,
        )
        assertEquals(primary.fingerprint, anchored.certificateFingerprintSha256)
        assertThrows(IllegalArgumentException::class.java) {
            TvEnrollmentVerifier(listOf(primary.certificateChainPem[0]))
        }
        assertThrows(IllegalArgumentException::class.java) {
            TvEnrollmentVerifier(listOf("not a pem"))
        }
    }

    @Test
    fun enrollmentRejectsWrongKeyAndSaveFailureDiscardsPendingKey() {
        val keyStore = FakePairingKeyStore()
        val storage = FilePairingStorage(TestStorage.tempFile())
        val repo = repository(storage, keyStore)
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            repo.completeEnrollment(origin, renewed.key, verifiedEnrollment(primary))
        }
        // Storage failure after validation must not leave an orphan Keystore key.
        val failingStorage = object : PairingStorage {
            override fun load(): StoredTvPairing? = null
            override fun save(record: StoredTvPairing) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
            override fun clear() {}
        }
        val failingRepo = TvPairingRepository(failingStorage, keyStore, clock, config, verifier)
        keyStore.nextKeyFactory = { primary.key }
        val pending = failingRepo.createPendingKey()
        keyStore.adopt(pending)
        assertFailure(PairingFailureReason.STORAGE_ERROR) {
            failingRepo.completeEnrollment(origin, pending, verifiedEnrollment(primary))
        }
        assertFalse(keyStore.keys.containsKey(primary.key.alias))
    }

    @Test
    fun lostKeyClearsLocalPairingAndRequiresNewDeviceIdPairing() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        keyStore.keys.clear()
        assertFailure(PairingFailureReason.KEY_LOST) { repo.loadCurrentOrNull() }
        assertFalse(file.exists())
        assertNull(storage.load())
        assertFailure(PairingFailureReason.PAIRING_MISSING) { repo.createMtlsIdentity() }
    }

    @Test
    fun expiredCertificateBlocksMtlsIdentity() {
        val (repo, _, _) = enrolled()
        clock.advance(Duration.ofDays(4000))
        assertFailure(PairingFailureReason.CERTIFICATE_EXPIRED) { repo.loadCurrentOrNull() }
        assertFailure(PairingFailureReason.CERTIFICATE_EXPIRED) { repo.createMtlsIdentity() }
    }

    @Test
    fun renewalSwapsKeyAtomicallyAndKeepsDeviceRoom() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        keyStore.nextKeyFactory = { renewed.key }
        val newKey = repo.createPendingKey()
        val updated = repo.completeRenewal(newKey, verifiedEnrollment(renewed))
        assertEquals("dev_synthetic_tv_0001", updated.deviceId)
        assertEquals("room_synthetic_living", updated.roomId)
        assertEquals(renewed.key.alias, updated.keyAlias)
        assertEquals(renewed.fingerprint, updated.certificateFingerprintSha256)
        assertFalse(keyStore.keys.containsKey(primary.key.alias))
        assertTrue(keyStore.keys.containsKey(renewed.key.alias))
        val loaded = storage.load()!!
        assertEquals(renewed.key.alias, loaded.keyAlias)
        assertEquals("https://hub.example.com", loaded.serverBaseUrl)
        val identity = repo.createMtlsIdentity()
        assertEquals(renewed.key.alias, identity.keyAlias)
    }

    @Test
    fun renewalRejectsDeviceOrRoomMismatchAndStorageFailureKeepsOldKey() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        assertFailure(PairingFailureReason.RENEWAL_MISMATCH) {
            repo.completeRenewal(renewed.key, verifiedEnrollment(renewed, deviceId = "dev_synthetic_other"))
        }
        assertTrue(keyStore.keys.containsKey(primary.key.alias))
        assertEquals(primary.key.alias, storage.load()!!.keyAlias)

        val failSave = object : PairingStorage {
            override fun load(): StoredTvPairing = storage.load()!!
            override fun save(record: StoredTvPairing) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
            override fun clear() {}
        }
        val failingRepo = TvPairingRepository(failSave, keyStore, clock, config, verifier)
        keyStore.nextKeyFactory = { renewed.key }
        val newKey = failingRepo.createPendingKey()
        assertFailure(PairingFailureReason.STORAGE_ERROR) {
            failingRepo.completeRenewal(newKey, verifiedEnrollment(renewed))
        }
        assertTrue(keyStore.keys.containsKey(primary.key.alias))
        assertFalse(keyStore.keys.containsKey(renewed.key.alias))
        assertEquals(primary.key.alias, storage.load()!!.keyAlias)
    }

    @Test
    fun renewalValidationOrSameKeyFailureDiscardsPendingKeyAndKeepsOldRecord() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        keyStore.nextKeyFactory = { renewed.key }
        val pending = repo.createPendingKey()
        assertTrue(keyStore.keys.containsKey(renewed.key.alias))
        // Wrong returned key must fail validation and discard only the pending key.
        assertFailure(PairingFailureReason.IDENTITY_INVALID) {
            repo.completeRenewal(pending, verifiedEnrollment(primary))
        }
        assertTrue(keyStore.keys.containsKey(primary.key.alias))
        assertFalse(keyStore.keys.containsKey(renewed.key.alias))
        assertEquals(primary.key.alias, storage.load()!!.keyAlias)

        // Reusing the current alias must never delete the active key.
        assertFailure(PairingFailureReason.UNSUPPORTED_KEY) {
            repo.completeRenewal(primary.key, verifiedEnrollment(primary))
        }
        assertTrue(keyStore.keys.containsKey(primary.key.alias))
        assertEquals(primary.key.alias, storage.load()!!.keyAlias)
    }

    @Test
    fun renewCurrentKeepsOldIdentityOnProofFailureAndClearsPairingWhenOldCertRejected() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        keyStore.nextKeyFactory = { renewed.key }
        val challengeBody = PairingJson.stringifyObject(
            "protocolVersion" to JsonValue.Str("1.0"),
            "challengeId" to JsonValue.Str("challenge_synthetic_0003"),
            "nonce" to JsonValue.Str("A".repeat(43)),
            "purpose" to JsonValue.Str("tv_renewal"),
            "deviceId" to JsonValue.Str("dev_synthetic_tv_0001"),
            "roomId" to JsonValue.Str("room_synthetic_living"),
            "authCertificateFingerprintSha256" to JsonValue.Str(primary.fingerprint),
            "expiresAt" to JsonValue.Str(clock.now.plusSeconds(120).toString()),
        )
        val proofFailureTransport = RecordingTransport { req ->
            if (req.path == "/v1/tv/certificates/renewal-challenges") {
                testBlankResponse(201, challengeBody)
            } else {
                testBlankResponse(
                    401,
                    """{"error":{"code":"pairing_failed","message":"rejected","retryable":false}}""",
                )
            }
        }
        val proofClient = TvPairingClient(proofFailureTransport, clock, config, verifier)
        val proofError = assertThrows(PairingException::class.java) {
            repo.renewCurrent(proofClient, proofFailureTransport)
        }
        assertEquals(PairingFailureReason.RENEWAL_FAILED, proofError.reason)
        assertEquals("pairing_failed", proofError.serverErrorCode)
        assertEquals(primary.key.alias, storage.load()!!.keyAlias)
        assertEquals(primary.key.alias, repo.loadCurrentOrNull()!!.keyAlias)
        assertEquals(setOf(primary.key.alias), keyStore.keys.keys)

        // A 401 session_expired/recovery-unavailable from the old mTLS identity
        // clears local pairing so a new console pairing (new deviceId) is required.
        val expiredTransport = RecordingTransport {
            testBlankResponse(
                401,
                """{"error":{"code":"session_expired","message":"expired","retryable":false}}""",
            )
        }
        val expiredClient = TvPairingClient(expiredTransport, clock, config, verifier)
        val expiredError = assertThrows(PairingException::class.java) {
            repo.renewCurrent(expiredClient, expiredTransport)
        }
        assertEquals(PairingFailureReason.RENEWAL_FAILED, expiredError.reason)
        assertEquals("session_expired", expiredError.serverErrorCode)
        assertNull(storage.load())
        assertNull(repo.loadCurrentOrNull())
        assertTrue(keyStore.keys.isEmpty())
        assertFailure(PairingFailureReason.PAIRING_MISSING) { repo.createMtlsIdentity() }
    }

    @Test
    fun unpairAndServerRevocationDeleteKeyAndStorageAndBlockReconnect() {
        val file = TestStorage.tempFile()
        val storage = FilePairingStorage(file)
        val (repo, keyStore, _) = enrolled(storage)
        assertTrue(keyStore.keys.containsKey(primary.key.alias))
        repo.unpair()
        assertFalse(keyStore.keys.containsKey(primary.key.alias))
        assertFalse(file.exists())
        assertNull(storage.load())
        repo.unpair() // idempotent
        assertFailure(PairingFailureReason.PAIRING_MISSING) { repo.createMtlsIdentity() }

        val (repo2, keyStore2, _) = enrolled(FilePairingStorage(TestStorage.tempFile()))
        repo2.handleServerRevocation()
        assertTrue(keyStore2.keys.isEmpty())
        assertFailure(PairingFailureReason.PAIRING_MISSING) { repo2.createMtlsIdentity() }
    }

    private fun assertFailure(reason: PairingFailureReason, block: () -> Unit) {
        val error = assertThrows(PairingException::class.java) { block() }
        assertEquals(reason, error.reason)
    }
}
