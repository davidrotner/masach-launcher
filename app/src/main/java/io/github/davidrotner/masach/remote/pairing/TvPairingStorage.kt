package io.github.davidrotner.masach.remote.pairing

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.cert.X509Certificate
import java.time.Clock
import java.time.Instant
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509KeyManager

/** Local pairing record. The private key lives only in Android Keystore. */
data class StoredTvPairing(
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val serverBaseUrl: String,
    val keyAlias: String,
    val publicKeyJwk: PublicKeyJwk,
    val certificateChainPem: List<String>,
    val certificateFingerprintSha256: String,
    val notBefore: Instant,
    val notAfter: Instant,
    val pairedAt: Instant,
) {
    override fun toString(): String =
        "StoredTvPairing(deviceId=$deviceId, roomId=$roomId, keyAlias=$keyAlias, notAfter=$notAfter)"
}

interface PairingStorage {
    fun load(): StoredTvPairing?
    fun save(record: StoredTvPairing)
    fun clear()
}

/** App-private, non-backed-up JSON file storage with 0600 permissions. */
class FilePairingStorage internal constructor(
    private val file: File,
    private val allowLoopbackTestOrigin: Boolean,
) : PairingStorage {
    constructor(file: File) : this(file, allowLoopbackTestOrigin = false)

    override fun load(): StoredTvPairing? {
        if (!file.exists()) return null
        if (!file.isFile || file.length() > MAX_FILE_BYTES) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
        return try {
            val text = file.readText(Charsets.UTF_8)
            parseRecord(PairingJson.objectValue(text))
        } catch (e: PairingException) {
            throw e
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
    }

    override fun save(record: StoredTvPairing) {
        val parent = file.parentFile ?: throw PairingException(PairingFailureReason.STORAGE_ERROR)
        val temp = File(parent, file.name + ".tmp")
        try {
            if (!parent.exists() && !parent.mkdirs()) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
            if (temp.exists()) temp.delete()
            val bytes = encodeRecord(record).toByteArray(Charsets.UTF_8)
            FileOutputStream(temp).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
            restrictToOwner(temp)
            try {
                Files.move(
                    temp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            restrictToOwner(file)
            syncDirectory(parent)
        } catch (e: PairingException) {
            temp.delete()
            throw e
        } catch (_: Exception) {
            temp.delete()
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
    }

    override fun clear() {
        try {
            val temp = File(file.parentFile, file.name + ".tmp")
            if (temp.exists() && !temp.delete()) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
            if (file.exists() && !file.delete()) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
        } catch (e: PairingException) {
            throw e
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
    }

    private fun syncDirectory(directory: File) {
        try {
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
        } catch (_: Exception) {
            // Best-effort directory fsync; some filesystems reject opening dirs.
        }
    }

    private fun restrictToOwner(target: File) {
        target.setReadable(false, false)
        target.setWritable(false, false)
        target.setExecutable(false, false)
        target.setReadable(true, true)
        target.setWritable(true, true)
    }

    private fun encodeRecord(record: StoredTvPairing): String {
        val chain = JsonValue.Arr(record.certificateChainPem.map { JsonValue.Str(it) })
        return PairingJson.stringify(
            JsonValue.Obj(
                linkedMapOf(
                    "schema" to JsonValue.Num("1", 1.0),
                    "deviceId" to JsonValue.Str(record.deviceId),
                    "roomId" to JsonValue.Str(record.roomId),
                    "roomName" to JsonValue.Str(record.roomName),
                    "serverBaseUrl" to JsonValue.Str(record.serverBaseUrl),
                    "keyAlias" to JsonValue.Str(record.keyAlias),
                    "publicKeyJwk" to record.publicKeyJwk.toJsonValue(),
                    "certificateChainPem" to chain,
                    "certificateFingerprintSha256" to JsonValue.Str(record.certificateFingerprintSha256),
                    "notBefore" to JsonValue.Str(record.notBefore.toString()),
                    "notAfter" to JsonValue.Str(record.notAfter.toString()),
                    "pairedAt" to JsonValue.Str(record.pairedAt.toString()),
                )
            )
        )
    }

    private fun parseRecord(obj: Map<String, JsonValue>): StoredTvPairing {
        try {
            val schema = obj.optionalInt("schema")
            if (schema != 1) throw PairingException(PairingFailureReason.STORAGE_ERROR)
            val deviceId = PairingValidation.requirePattern(
                PairingValidation.requireString(obj, "deviceId"),
                PairingPatterns.OPAQUE_ID,
            )
            val roomId = PairingValidation.requirePattern(
                PairingValidation.requireString(obj, "roomId"),
                PairingPatterns.OPAQUE_ID,
            )
            val roomName = PairingValidation.requireRoomName(PairingValidation.requireString(obj, "roomName"))
            val baseUrl = PairingValidation.requireString(obj, "serverBaseUrl")
            // Validate stored origin with the same owner-controlled HTTPS rules.
            parseStoredServerOrigin(baseUrl, allowLoopbackTestOrigin)
            val keyAlias = PairingValidation.requireString(obj, "keyAlias")
            if (!KEY_ALIAS.matches(keyAlias)) throw PairingException(PairingFailureReason.STORAGE_ERROR)
            val jwkValue = obj["publicKeyJwk"] ?: throw PairingException(PairingFailureReason.STORAGE_ERROR)
            val publicKeyJwk = PublicKeyJwk.parse(jwkValue)
            val chainValues = (obj["certificateChainPem"] as? JsonValue.Arr)?.values
                ?: throw PairingException(PairingFailureReason.STORAGE_ERROR)
            if (chainValues.size !in 1..4) throw PairingException(PairingFailureReason.STORAGE_ERROR)
            val chain = chainValues.map {
                (it as? JsonValue.Str)?.value ?: throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
            val fingerprint = PairingValidation.requirePattern(
                PairingValidation.requireString(obj, "certificateFingerprintSha256"),
                PairingPatterns.SHA256_HEX,
                PairingFailureReason.STORAGE_ERROR,
            )
            val notBefore = PairingValidation.parseTimestamp(
                PairingValidation.requireString(obj, "notBefore"),
                PairingFailureReason.STORAGE_ERROR,
            )
            val notAfter = PairingValidation.parseTimestamp(
                PairingValidation.requireString(obj, "notAfter"),
                PairingFailureReason.STORAGE_ERROR,
            )
            val pairedAt = PairingValidation.parseTimestamp(
                PairingValidation.requireString(obj, "pairedAt"),
                PairingFailureReason.STORAGE_ERROR,
            )
            return StoredTvPairing(
                deviceId = deviceId,
                roomId = roomId,
                roomName = roomName,
                serverBaseUrl = baseUrl,
                keyAlias = keyAlias,
                publicKeyJwk = publicKeyJwk,
                certificateChainPem = chain,
                certificateFingerprintSha256 = fingerprint,
                notBefore = notBefore,
                notAfter = notAfter,
                pairedAt = pairedAt,
            )
        } catch (e: PairingException) {
            throw e
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
    }

    private companion object {
        const val MAX_FILE_BYTES = 262_144L
        val KEY_ALIAS = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    }
}

/** Android private storage under noBackupFilesDir (excluded from cloud backup). */
class AndroidPairingStorage(context: Context) : PairingStorage {
    private val delegate = FilePairingStorage(
        File(context.applicationContext.noBackupFilesDir, "remote/pairing/identity.json")
    )

    override fun load(): StoredTvPairing? = delegate.load()
    override fun save(record: StoredTvPairing) = delegate.save(record)
    override fun clear() = delegate.clear()
}

/** mTLS identity for the future outbound WSS connection (no WSS code here). */
class TvClientIdentity internal constructor(
    val serverOrigin: ServerOrigin,
    val deviceId: String,
    val roomId: String,
    val roomName: String,
    val keyAlias: String,
    val publicKeyJwk: PublicKeyJwk,
    val certificateChainPem: List<String>,
    val certificateFingerprintSha256: String,
    val notBefore: Instant,
    val notAfter: Instant,
    val keyManager: X509KeyManager,
) {
    /**
     * SSLContext with the TV client certificate and the platform trust store.
     * Hostname verification and system trust are never overridden.
     */
    fun createMtlsSslContext(): SSLContext {
        val context = SSLContext.getInstance("TLS")
        context.init(arrayOf<KeyManager>(keyManager), null, null)
        return context
    }

    override fun toString(): String =
        "TvClientIdentity(deviceId=$deviceId, roomId=$roomId, notAfter=$notAfter)"
}

/**
 * Owns local pairing lifecycle: enrollment, certificate renewal, server
 * revocation and local unpair. Unpair deletes both Keystore key and local
 * storage; afterwards [createMtlsIdentity] fails until a new pairing creates a
 * new deviceId. Home screen state is untouched.
 */
class TvPairingRepository internal constructor(
    private val storage: PairingStorage,
    private val keyStore: TvPairingKeyStore,
    private val clock: Clock,
    val config: PairingConfig,
    private val enrollmentVerifier: TvEnrollmentVerifier,
    private val allowLoopbackTestOrigin: Boolean,
) {
    constructor(
        storage: PairingStorage,
        keyStore: TvPairingKeyStore,
        clock: Clock,
        config: PairingConfig = PairingConfig(),
        enrollmentVerifier: TvEnrollmentVerifier = TvEnrollmentVerifier(),
    ) : this(storage, keyStore, clock, config, enrollmentVerifier, false)
    /** Generate a fresh Keystore key for an in-progress bootstrap/renewal. */
    fun createPendingKey(): PairingKey = keyStore.createKey()

    fun discardPendingKey(key: PairingKey) {
        keyStore.deleteKey(key.alias)
    }

    /** Persist a validated TV enrollment bound to [key] after console approval. */
    fun completeEnrollment(
        origin: ServerOrigin,
        key: PairingKey,
        enrollment: ValidatedTvEnrollment,
    ): StoredTvPairing {
        val now = Instant.now(clock)
        val verified = try {
            verifyEnrollmentMap(
                enrollment = enrollment,
                expectedKey = key.publicKeyJwk(),
                now = now,
            )
        } catch (e: Throwable) {
            discardPendingKey(key)
            throw e
        }
        val record = StoredTvPairing(
            deviceId = verified.deviceId,
            roomId = verified.roomId,
            roomName = verified.roomName,
            serverBaseUrl = origin.baseUrl,
            keyAlias = key.alias,
            publicKeyJwk = key.publicKeyJwk(),
            certificateChainPem = verified.certificateChainPem,
            certificateFingerprintSha256 = verified.certificateFingerprintSha256,
            notBefore = verified.notBefore,
            notAfter = verified.notAfter,
            pairedAt = now,
        )
        try {
            storage.save(record)
        } catch (e: PairingException) {
            // Avoid an orphan key if local persistence fails.
            discardPendingKey(key)
            throw e
        }
        return record
    }

    /**
     * Loads the active pairing and re-validates key presence, public-key
     * binding, chain signatures and certificate validity at the injected clock.
     * A missing Keystore key clears stale local data and requires fresh pairing
     * with a new deviceId.
     */
    fun loadCurrentOrNull(): StoredTvPairing? {
        val record = storage.load() ?: return null
        val key = keyStore.loadKey(record.keyAlias, record.publicKeyJwk)
        if (key == null || key.publicKeyJwk() != record.publicKeyJwk) {
            try {
                storage.clear()
            } catch (_: Exception) {
                // Report key loss first; storage is already unusable.
            }
            throw PairingException(PairingFailureReason.KEY_LOST)
        }
        val now = Instant.now(clock)
        val origin = try {
            parseStoredServerOrigin(record.serverBaseUrl, allowLoopbackTestOrigin)
        } catch (_: Exception) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
        val map = storedToEnrollmentMap(record)
        val verified = enrollmentVerifier.verify(
            obj = map,
            expectedPublicKey = record.publicKeyJwk,
            now = now,
            expectedDeviceId = record.deviceId,
            expectedRoomId = record.roomId,
        )
        if (origin.baseUrl != record.serverBaseUrl ||
            verified.certificateChainPem != record.certificateChainPem ||
            verified.certificateFingerprintSha256 != record.certificateFingerprintSha256
        ) {
            throw PairingException(PairingFailureReason.STORAGE_ERROR)
        }
        return record
    }

    /** Future WSS integration entry point: verified mTLS client identity. */
    fun createMtlsIdentity(): TvClientIdentity {
        val record = loadCurrentOrNull() ?: throw PairingException(PairingFailureReason.PAIRING_MISSING)
        val certificates = record.certificateChainPem.map {
            try {
                PemCertificate.parse(it)
            } catch (_: Exception) {
                throw PairingException(PairingFailureReason.STORAGE_ERROR)
            }
        }
        val keyManager = keyStore.createKeyManager(record.keyAlias, certificates)
        return TvClientIdentity(
            serverOrigin = parseStoredServerOrigin(record.serverBaseUrl, allowLoopbackTestOrigin),
            deviceId = record.deviceId,
            roomId = record.roomId,
            roomName = record.roomName,
            keyAlias = record.keyAlias,
            publicKeyJwk = record.publicKeyJwk,
            certificateChainPem = record.certificateChainPem,
            certificateFingerprintSha256 = record.certificateFingerprintSha256,
            notBefore = record.notBefore,
            notAfter = record.notAfter,
            keyManager = keyManager,
        )
    }

    /**
     * Swap in a validated renewal bundle for the same deviceId/roomId. The
     * pending new key is discarded on any validation/save failure while the old
     * record and key stay intact; the old key is deleted only after the new
     * record is atomically persisted.
     */
    fun completeRenewal(newKey: PairingKey, enrollment: ValidatedTvEnrollment): StoredTvPairing {
        val current = try {
            loadCurrentOrNull()
        } catch (e: Throwable) {
            discardPendingKey(newKey)
            throw e
        } ?: run {
            discardPendingKey(newKey)
            throw PairingException(PairingFailureReason.PAIRING_MISSING)
        }
        if (newKey.alias == current.keyAlias) {
            throw PairingException(PairingFailureReason.UNSUPPORTED_KEY)
        }
        val now = Instant.now(clock)
        val verified = try {
            verifyEnrollmentMap(
                enrollment = enrollment,
                expectedKey = newKey.publicKeyJwk(),
                now = now,
                expectedDeviceId = current.deviceId,
                expectedRoomId = current.roomId,
            )
        } catch (e: Throwable) {
            discardPendingKey(newKey)
            throw e
        }
        val updated = StoredTvPairing(
            deviceId = current.deviceId,
            roomId = current.roomId,
            roomName = verified.roomName,
            serverBaseUrl = current.serverBaseUrl,
            keyAlias = newKey.alias,
            publicKeyJwk = newKey.publicKeyJwk(),
            certificateChainPem = verified.certificateChainPem,
            certificateFingerprintSha256 = verified.certificateFingerprintSha256,
            notBefore = verified.notBefore,
            notAfter = verified.notAfter,
            pairedAt = current.pairedAt,
        )
        try {
            storage.save(updated)
        } catch (e: Throwable) {
            discardPendingKey(newKey)
            throw e
        }
        if (current.keyAlias != newKey.alias) {
            runCatching { keyStore.deleteKey(current.keyAlias) }
        }
        return updated
    }

    /**
     * Performs one complete renewal attempt with a fresh pending key and fresh
     * mTLS-bound challenge over the current identity. Any network, validation or
     * save failure keeps the current record/key, discards the pending key and
     * never replays a consumed challenge. A lost response can be retried by
     * calling this method again within the server recovery grace; when the
     * server reports the old certificate is no longer accepted for renewal
     * (`session_expired` / `unauthenticated`), local pairing is cleared so a new
     * console pairing with a new deviceId is required.
     */
    fun renewCurrent(
        client: TvPairingClient,
        mtlsTransport: PairingTransport? = null,
    ): StoredTvPairing {
        val identity = createMtlsIdentity()
        val transport = mtlsTransport
            ?: HttpsPairingTransport(identity.serverOrigin, config, identity.keyManager)
        val newKey = createPendingKey()
        if (newKey.alias == identity.keyAlias) {
            throw PairingException(PairingFailureReason.UNSUPPORTED_KEY)
        }
        try {
            val challenge = client.requestRenewalChallenge(identity, transport)
            val enrollment = client.renewCertificate(identity, newKey, challenge, transport)
            return completeRenewal(newKey, enrollment)
        } catch (e: Throwable) {
            discardPendingKeyIfDifferent(newKey, identity.keyAlias)
            if (e is PairingException && isOldCertificateUnusable(e)) {
                runCatching { unpair() }
            }
            throw e
        }
    }

    private fun discardPendingKeyIfDifferent(key: PairingKey, oldAlias: String) {
        if (key.alias != oldAlias) {
            runCatching { discardPendingKey(key) }
        }
    }

    private fun isOldCertificateUnusable(error: PairingException): Boolean =
        error.reason == PairingFailureReason.RENEWAL_FAILED &&
            error.httpStatus == 401 &&
            (error.serverErrorCode == "session_expired" || error.serverErrorCode == "unauthenticated")

    /** Local unpair / server revocation: deletes key and pairing record. */
    fun unpair() {
        val record = try {
            storage.load()
        } catch (_: Exception) {
            null
        }
        var storageFailure: PairingException? = null
        if (record != null) {
            keyStore.deleteKey(record.keyAlias)
        }
        try {
            storage.clear()
        } catch (e: PairingException) {
            storageFailure = e
        }
        if (storageFailure != null) throw storageFailure
    }

    /** Alias used when WSS reports `revoked` / certificate invalidation. */
    fun handleServerRevocation() = unpair()

    private fun verifyEnrollmentMap(
        enrollment: ValidatedTvEnrollment,
        expectedKey: PublicKeyJwk,
        now: Instant,
        expectedDeviceId: String? = null,
        expectedRoomId: String? = null,
    ): ValidatedTvEnrollment = enrollmentVerifier.verify(
        obj = enrollmentToMap(enrollment),
        expectedPublicKey = expectedKey,
        now = now,
        expectedDeviceId = expectedDeviceId,
        expectedRoomId = expectedRoomId,
    )

    private fun enrollmentToMap(enrollment: ValidatedTvEnrollment): Map<String, JsonValue> = linkedMapOf(
        "deviceId" to JsonValue.Str(enrollment.deviceId),
        "roomId" to JsonValue.Str(enrollment.roomId),
        "roomName" to JsonValue.Str(enrollment.roomName),
        "certificateChainPem" to JsonValue.Arr(enrollment.certificateChainPem.map { JsonValue.Str(it) }),
        "certificateFingerprintSha256" to JsonValue.Str(enrollment.certificateFingerprintSha256),
        "notBefore" to JsonValue.Str(enrollment.notBefore.toString()),
        "notAfter" to JsonValue.Str(enrollment.notAfter.toString()),
    )

    private fun storedToEnrollmentMap(record: StoredTvPairing): Map<String, JsonValue> = linkedMapOf(
        "deviceId" to JsonValue.Str(record.deviceId),
        "roomId" to JsonValue.Str(record.roomId),
        "roomName" to JsonValue.Str(record.roomName),
        "certificateChainPem" to JsonValue.Arr(record.certificateChainPem.map { JsonValue.Str(it) }),
        "certificateFingerprintSha256" to JsonValue.Str(record.certificateFingerprintSha256),
        "notBefore" to JsonValue.Str(record.notBefore.toString()),
        "notAfter" to JsonValue.Str(record.notAfter.toString()),
    )
}
