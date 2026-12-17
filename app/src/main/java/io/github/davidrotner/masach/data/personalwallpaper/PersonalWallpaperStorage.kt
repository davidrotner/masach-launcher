package io.github.davidrotner.masach.data.personalwallpaper

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Crash-safe private storage for sanitized personal wallpapers.
 *
 * Files live only in the injected private/no-backup root:
 * - `state.v1` (sealed active record metadata)
 * - `pending.v1` (sealed replacement journal)
 * - `wallpaper-<id>.img` (sanitized re-encoded bytes only)
 * - `candidate-<tx>.part` (staged sanitized bytes before profile commit)
 *
 * Replacement order: write candidate -> write journal -> ask [profilePort] to
 * commit atomically -> rename candidate to final -> write state -> delete
 * journal -> delete previous/orphan files. A failed profile commit removes the
 * candidate/journal and leaves the old state/file untouched. Startup recovery
 * resolves an interrupted journal by asking the profile port whether the next
 * selection was durably committed: finalized only then, otherwise rolled back.
 */
class PersonalWallpaperStorage(
    private val backend: PersonalWallpaperFileBackend,
    private val profilePort: PersonalWallpaperProfilePort,
    private val tokens: PersonalWallpaperTokenSource = SecureRandomPersonalWallpaperTokens(),
    maxEncodedBytes: Int = PersonalWallpaperLimits.MAX_ENCODED_BYTES,
) {
    private val maxBytes = maxEncodedBytes.coerceIn(1, PersonalWallpaperLimits.MAX_ENCODED_BYTES)
    private val lock = Any()

    init {
        require(maxEncodedBytes in 1..PersonalWallpaperLimits.MAX_ENCODED_BYTES) { "maxEncodedBytes" }
    }

    fun recover(): PersonalWallpaperRecoveryResult = synchronized(lock) {
        recoverLocked()
    }

    /** Explicit maintenance/cleanup hook; identical to [recover] plus orphan sweep. */
    fun cleanup(): PersonalWallpaperRecoveryResult = recover()

    /**
     * Stages and commits sanitized bytes only after a physical confirmation
     * already happened in the controller. Re-verifies the bytes and digest
     * again here so nothing unclean can be persisted.
     */
    fun commitSanitized(
        bytes: ByteArray,
        format: PersonalWallpaperFormat,
        width: Int,
        height: Int,
        selectionCommitter: PersonalWallpaperSelectionCommitter? = null,
    ): PersonalWallpaperSaveResult {
        if (bytes.isEmpty()) {
            return PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.ENCODED_INVALID)
        }
        if (bytes.size > maxBytes) {
            return PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.ENCODED_TOO_LARGE)
        }
        val check = SanitizedImageVerifier.verify(bytes, format, width, height)
        if (check is SanitizedImageCheck.Invalid) {
            return PersonalWallpaperSaveResult.Rejected(check.failure)
        }
        return synchronized(lock) {
            when (val recovery = recoverLocked()) {
                is PersonalWallpaperRecoveryResult.Failed ->
                    return@synchronized PersonalWallpaperSaveResult.Rejected(recovery.failure)
                else -> Unit
            }
            val previous = when (val state = readStateLocked()) {
                StateRead.Absent -> null
                is StateRead.Valid -> state.record
                StateRead.Corrupt ->
                    return@synchronized PersonalWallpaperSaveResult.Rejected(
                        PersonalWallpaperFailure.CORRUPT_STATE
                    )
            }
            val existing = backend.list().toSet()
            val recordId = nextFreshId(existing)
                ?: return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            val txId = nextFreshId(existing + recordId)
                ?: return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            val record = try {
                PersonalWallpaperRecord(
                    id = recordId,
                    sha256 = PersonalWallpaperValidation.sha256Hex(bytes),
                    format = format,
                    width = width,
                    height = height,
                    byteCount = bytes.size,
                )
            } catch (_: IllegalArgumentException) {
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            val candidateName = candidateFile(txId)
            if (!backend.writeNew(candidateName, bytes)) {
                backend.delete(candidateName)
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            if (!verifyFile(record, candidateName)) {
                backend.delete(candidateName)
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            val journal = Journal(transactionId = txId, previous = previous, next = record)
            if (!backend.writeAtomic(JOURNAL_FILE, encodeJournal(journal))) {
                backend.delete(candidateName)
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            val committed = try {
                val committer = selectionCommitter
                if (committer != null) {
                    committer.commit(
                        txId,
                        previous?.selection(),
                        record.selection(),
                    )
                } else {
                    profilePort.commitWallpaperSelection(
                        transactionId = txId,
                        expectedCurrent = previous?.selection(),
                        next = record.selection(),
                    )
                }
            } catch (_: Exception) {
                false
            }
            if (!committed) {
                backend.delete(candidateName)
                backend.delete(JOURNAL_FILE)
                cleanupLocked(previous)
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.PROFILE_COMMIT_FAILED
                )
            }
            val finalName = wallpaperFile(record.id)
            if (!backend.rename(candidateName, finalName)) {
                // Profile is committed; the journal stays for startup recovery
                // to finish finalizing the already-staged sanitized candidate.
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            if (!backend.writeAtomic(STATE_FILE, encodeState(record))) {
                return@synchronized PersonalWallpaperSaveResult.Rejected(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            backend.delete(JOURNAL_FILE)
            cleanupLocked(record)
            PersonalWallpaperSaveResult.Saved(record)
        }
    }

    /**
     * Loads the active sanitized wallpaper for Home after recovery and full
     * digest/sanitizer verification. Returns None when no wallpaper is active
     * or when the profile no longer selects the stored record.
     */
    fun loadActive(): ActiveWallpaperLoad = synchronized(lock) {
        when (val recovery = recoverLocked()) {
            is PersonalWallpaperRecoveryResult.Failed ->
                return@synchronized ActiveWallpaperLoad.Unavailable(recovery.failure)
            else -> Unit
        }
        val committed = try {
            profilePort.readCommittedSelection()
        } catch (_: Exception) {
            return@synchronized ActiveWallpaperLoad.Unavailable(
                PersonalWallpaperFailure.STORAGE_UNAVAILABLE
            )
        }
        val record = when (val state = readStateLocked()) {
            StateRead.Absent ->
                return@synchronized if (committed == null) {
                    ActiveWallpaperLoad.None
                } else {
                    ActiveWallpaperLoad.Unavailable(PersonalWallpaperFailure.CORRUPT_STATE)
                }
            is StateRead.Valid -> state.record
            StateRead.Corrupt ->
                return@synchronized ActiveWallpaperLoad.Unavailable(
                    PersonalWallpaperFailure.CORRUPT_STATE
                )
        }
        val bytes = backend.read(wallpaperFile(record.id), maxBytes)
            ?: return@synchronized ActiveWallpaperLoad.Unavailable(
                PersonalWallpaperFailure.CORRUPT_STATE
            )
        if (bytes.size != record.byteCount) {
            bytes.fill(0)
            return@synchronized ActiveWallpaperLoad.Unavailable(
                PersonalWallpaperFailure.CORRUPT_STATE
            )
        }
        val digest = PersonalWallpaperValidation.sha256Hex(bytes)
        if (!PersonalWallpaperValidation.constantTimeEquals(digest, record.sha256)) {
            bytes.fill(0)
            return@synchronized ActiveWallpaperLoad.Unavailable(
                PersonalWallpaperFailure.CORRUPT_STATE
            )
        }
        val check = SanitizedImageVerifier.verify(
            bytes,
            record.format,
            record.width,
            record.height,
        )
        if (check is SanitizedImageCheck.Invalid) {
            bytes.fill(0)
            return@synchronized ActiveWallpaperLoad.Unavailable(
                PersonalWallpaperFailure.CORRUPT_STATE
            )
        }
        if (committed != record.selection()) {
            bytes.fill(0)
            return@synchronized ActiveWallpaperLoad.None
        }
        ActiveWallpaperLoad.Active(ActivePersonalWallpaper(record, bytes))
    }

    /**
     * Removes the stale private state/file after the profile has explicitly
     * cleared its personal-wallpaper selection (selecting a bundled wallpaper
     * again). Fails closed and deletes nothing while a selection is still
     * committed, recovery failed, or metadata is corrupt.
     */
    fun discardUnselected(): Boolean = synchronized(lock) {
        when (val recovery = recoverLocked()) {
            is PersonalWallpaperRecoveryResult.Failed -> return@synchronized false
            else -> Unit
        }
        val committed = try {
            profilePort.readCommittedSelection()
        } catch (_: Exception) {
            return@synchronized false
        }
        if (committed != null) return@synchronized false
        if (backend.exists(STATE_FILE) && !backend.delete(STATE_FILE)) {
            return@synchronized false
        }
        if (backend.exists(JOURNAL_FILE) && !backend.delete(JOURNAL_FILE)) {
            return@synchronized false
        }
        cleanupLocked(null)
        true
    }

    fun currentSelection(): PersonalWallpaperSelection? = synchronized(lock) {
        when (val recovery = recoverLocked()) {
            is PersonalWallpaperRecoveryResult.Failed -> return@synchronized null
            else -> Unit
        }
        val record = when (val state = readStateLocked()) {
            StateRead.Absent -> return@synchronized null
            is StateRead.Valid -> state.record
            StateRead.Corrupt -> return@synchronized null
        }
        if (!backend.exists(wallpaperFile(record.id))) return@synchronized null
        val committed = try {
            profilePort.readCommittedSelection()
        } catch (_: Exception) {
            return@synchronized null
        }
        if (committed == record.selection()) record.selection() else null
    }

    /**
     * Optional encrypted backup export. Only an explicit owner opt-in includes
     * the active sanitized bytes; the original encoded upload was never stored.
     */
    fun exportSanitizedIfChosen(include: Boolean): PersonalWallpaperBackupExport {
        if (!include) return PersonalWallpaperBackupExport.NotChosen
        return when (val load = loadActive()) {
            is ActiveWallpaperLoad.Active -> PersonalWallpaperBackupExport.Exported(
                load.wallpaper.sanitizedBytes
            )
            ActiveWallpaperLoad.None -> PersonalWallpaperBackupExport.Absent
            is ActiveWallpaperLoad.Unavailable ->
                PersonalWallpaperBackupExport.Rejected(load.failure)
        }
    }

    private fun recoverLocked(): PersonalWallpaperRecoveryResult {
        if (!backend.ensureRoot()) {
            return PersonalWallpaperRecoveryResult.Failed(PersonalWallpaperFailure.STORAGE_UNAVAILABLE)
        }
        if (backend.exists(JOURNAL_FILE)) {
            val journalBytes = backend.read(JOURNAL_FILE, MAX_METADATA_BYTES)
                ?: return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.CORRUPT_STATE
                )
            val journal = decodeJournal(journalBytes)
                ?: return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.CORRUPT_STATE
                )
            val committed = try {
                profilePort.readCommittedSelection()
            } catch (_: Exception) {
                return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.STORAGE_UNAVAILABLE
                )
            }
            if (committed == journal.next.selection()) {
                val finalName = wallpaperFile(journal.next.id)
                val candidateName = candidateFile(journal.transactionId)
                if (!backend.exists(finalName)) {
                    if (!backend.exists(candidateName)) {
                        return PersonalWallpaperRecoveryResult.Failed(
                            PersonalWallpaperFailure.CORRUPT_STATE
                        )
                    }
                    if (!backend.rename(candidateName, finalName)) {
                        return PersonalWallpaperRecoveryResult.Failed(
                            PersonalWallpaperFailure.STORAGE_FAILED
                        )
                    }
                }
                if (!verifyFile(journal.next, finalName)) {
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.CORRUPT_STATE
                    )
                }
                if (!backend.writeAtomic(STATE_FILE, encodeState(journal.next))) {
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.STORAGE_FAILED
                    )
                }
                if (!backend.delete(JOURNAL_FILE)) {
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.STORAGE_FAILED
                    )
                }
                cleanupLocked(journal.next)
                return PersonalWallpaperRecoveryResult.Finalized
            }
            // Profile did not commit the next selection: roll back only the
            // candidate/next files; previous state and file remain untouched.
            val current = when (val state = readStateLocked()) {
                StateRead.Absent -> if (journal.previous != null) {
                    // Previous active metadata vanished while rolling back:
                    // preserve files and fail closed rather than deleting them.
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.CORRUPT_STATE
                    )
                } else {
                    null
                }
                is StateRead.Valid -> state.record
                StateRead.Corrupt ->
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.CORRUPT_STATE
                    )
            }
            if (!backend.delete(candidateFile(journal.transactionId))) {
                return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            if (current?.id != journal.next.id) {
                if (!backend.delete(wallpaperFile(journal.next.id))) {
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.STORAGE_FAILED
                    )
                }
            }
            if (!backend.delete(JOURNAL_FILE)) {
                return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.STORAGE_FAILED
                )
            }
            cleanupLocked(current)
            return PersonalWallpaperRecoveryResult.RolledBack
        }
        val active = when (val state = readStateLocked()) {
            StateRead.Absent -> {
                val committed = try {
                    profilePort.readCommittedSelection()
                } catch (_: Exception) {
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.STORAGE_UNAVAILABLE
                    )
                }
                if (committed != null) {
                    // Profile still selects a private wallpaper but its sealed
                    // metadata is missing: fail closed without deleting files.
                    return PersonalWallpaperRecoveryResult.Failed(
                        PersonalWallpaperFailure.CORRUPT_STATE
                    )
                }
                null
            }
            is StateRead.Valid -> state.record
            StateRead.Corrupt ->
                return PersonalWallpaperRecoveryResult.Failed(
                    PersonalWallpaperFailure.CORRUPT_STATE
                )
        }
        cleanupLocked(active)
        return PersonalWallpaperRecoveryResult.Clean
    }

    private fun readStateLocked(): StateRead {
        if (!backend.exists(STATE_FILE)) return StateRead.Absent
        val bytes = backend.read(STATE_FILE, MAX_METADATA_BYTES) ?: return StateRead.Corrupt
        val record = decodeState(bytes) ?: return StateRead.Corrupt
        return StateRead.Valid(record)
    }

    private fun verifyFile(record: PersonalWallpaperRecord, fileName: String): Boolean {
        if (record.byteCount > maxBytes) return false
        val bytes = backend.read(fileName, maxBytes) ?: return false
        return try {
            if (bytes.size != record.byteCount) return false
            val digest = PersonalWallpaperValidation.sha256Hex(bytes)
            if (!PersonalWallpaperValidation.constantTimeEquals(digest, record.sha256)) {
                return false
            }
            SanitizedImageVerifier.verify(
                bytes,
                record.format,
                record.width,
                record.height,
            ) is SanitizedImageCheck.Valid
        } finally {
            bytes.fill(0)
        }
    }

    private fun cleanupLocked(active: PersonalWallpaperRecord?) {
        val names = backend.list()
        val activeFile = active?.let { wallpaperFile(it.id) }
        for (name in names) {
            val shouldDelete = when {
                name.startsWith(TEMP_PREFIX) && name.endsWith(".part") -> true
                name.startsWith(CANDIDATE_PREFIX) && name.endsWith(CANDIDATE_SUFFIX) -> true
                name.startsWith(WALLPAPER_PREFIX) && name.endsWith(WALLPAPER_SUFFIX) -> {
                    val id = name.removePrefix(WALLPAPER_PREFIX).removeSuffix(WALLPAPER_SUFFIX)
                    PersonalWallpaperValidation.isLowerHex(id, 32) && name != activeFile
                }

                else -> false
            }
            if (shouldDelete) backend.delete(name)
        }
    }

    private fun nextFreshId(reserved: Set<String>): String? {
        repeat(16) {
            val id = try {
                tokens.nextHex(16)
            } catch (_: Exception) {
                return null
            }
            if (!PersonalWallpaperValidation.isLowerHex(id, 32)) return null
            if (id in reserved) return null
            if (backend.exists(wallpaperFile(id))) return null
            return id
        }
        return null
    }

    private fun encodeState(record: PersonalWallpaperRecord): ByteArray {
        val body = ByteArray(STATE_MAGIC.size + RECORD_BYTES)
        System.arraycopy(STATE_MAGIC, 0, body, 0, STATE_MAGIC.size)
        writeRecord(body, STATE_MAGIC.size, record)
        return seal(body)
    }

    private fun decodeState(bytes: ByteArray): PersonalWallpaperRecord? {
        val body = openSealed(bytes) ?: return null
        if (body.size != STATE_MAGIC.size + RECORD_BYTES) return null
        if (!magicMatches(body, STATE_MAGIC)) return null
        return readRecord(body, STATE_MAGIC.size)
    }

    private fun encodeJournal(journal: Journal): ByteArray {
        val previousBytes = if (journal.previous != null) RECORD_BYTES else 0
        val body = ByteArray(
            JOURNAL_MAGIC.size + TRANSACTION_BYTES + 1 + previousBytes + RECORD_BYTES
        )
        var offset = 0
        System.arraycopy(JOURNAL_MAGIC, 0, body, offset, JOURNAL_MAGIC.size)
        offset += JOURNAL_MAGIC.size
        System.arraycopy(
            journal.transactionId.toByteArray(StandardCharsets.US_ASCII),
            0,
            body,
            offset,
            TRANSACTION_BYTES,
        )
        offset += TRANSACTION_BYTES
        body[offset++] = if (journal.previous != null) 1 else 0
        if (journal.previous != null) {
            writeRecord(body, offset, journal.previous)
            offset += RECORD_BYTES
        }
        writeRecord(body, offset, journal.next)
        return seal(body)
    }

    private fun decodeJournal(bytes: ByteArray): Journal? {
        val body = openSealed(bytes) ?: return null
        if (body.size < JOURNAL_MAGIC.size + TRANSACTION_BYTES + 1 + RECORD_BYTES) return null
        if (!magicMatches(body, JOURNAL_MAGIC)) return null
        var offset = JOURNAL_MAGIC.size
        val txId = String(
            body,
            offset,
            TRANSACTION_BYTES,
            StandardCharsets.US_ASCII,
        )
        if (!PersonalWallpaperValidation.isLowerHex(txId, 32)) return null
        offset += TRANSACTION_BYTES
        val flags = body[offset].toInt() and 0xFF
        offset++
        val expectedSize = JOURNAL_MAGIC.size + TRANSACTION_BYTES + 1 +
            (if (flags == 1) RECORD_BYTES else 0) + RECORD_BYTES
        if (flags !in 0..1 || body.size != expectedSize) return null
        val previous = if (flags == 1) {
            val record = readRecord(body, offset) ?: return null
            offset += RECORD_BYTES
            record
        } else {
            null
        }
        val next = readRecord(body, offset) ?: return null
        return Journal(transactionId = txId, previous = previous, next = next)
    }

    private fun seal(body: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        val out = ByteArray(body.size + digest.size)
        System.arraycopy(body, 0, out, 0, body.size)
        System.arraycopy(digest, 0, out, body.size, digest.size)
        return out
    }

    private fun openSealed(bytes: ByteArray): ByteArray? {
        if (bytes.size <= SEAL_BYTES) return null
        val bodyLength = bytes.size - SEAL_BYTES
        val body = bytes.copyOfRange(0, bodyLength)
        val digest = MessageDigest.getInstance("SHA-256").digest(body)
        for (i in 0 until SEAL_BYTES) {
            if (digest[i] != bytes[bodyLength + i]) return null
        }
        return bytes.copyOfRange(0, bodyLength)
    }

    private fun writeRecord(target: ByteArray, offset: Int, record: PersonalWallpaperRecord) {
        val idBytes = record.id.toByteArray(StandardCharsets.US_ASCII)
        val digestBytes = record.sha256.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(idBytes, 0, target, offset, RECORD_ID_BYTES)
        System.arraycopy(digestBytes, 0, target, offset + RECORD_ID_BYTES, RECORD_SHA_BYTES)
        val bb = ByteBuffer.wrap(target, offset + 96, 13).order(ByteOrder.BIG_ENDIAN)
        bb.put(
            when (record.format) {
                PersonalWallpaperFormat.PNG -> 0
                PersonalWallpaperFormat.JPEG -> 1
            }.toByte()
        )
        bb.putInt(record.width)
        bb.putInt(record.height)
        bb.putInt(record.byteCount)
    }

    private fun readRecord(bytes: ByteArray, offset: Int): PersonalWallpaperRecord? {
        if (offset < 0 || offset + RECORD_BYTES > bytes.size) return null
        val id = String(bytes, offset, RECORD_ID_BYTES, StandardCharsets.US_ASCII)
        val sha = String(
            bytes,
            offset + RECORD_ID_BYTES,
            RECORD_SHA_BYTES,
            StandardCharsets.US_ASCII,
        )
        if (!PersonalWallpaperValidation.isLowerHex(id, 32)) return null
        if (!PersonalWallpaperValidation.isLowerHex(sha, 64)) return null
        val bb = ByteBuffer.wrap(bytes, offset + 96, 13).order(ByteOrder.BIG_ENDIAN)
        val format = when (bb.get().toInt() and 0xFF) {
            0 -> PersonalWallpaperFormat.PNG
            1 -> PersonalWallpaperFormat.JPEG
            else -> return null
        }
        val width = bb.int
        val height = bb.int
        val byteCount = bb.int
        return try {
            PersonalWallpaperRecord(id, sha, format, width, height, byteCount)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun magicMatches(bytes: ByteArray, magic: ByteArray): Boolean {
        if (bytes.size < magic.size) return false
        for (i in magic.indices) if (bytes[i] != magic[i]) return false
        return true
    }

    private sealed interface StateRead {
        data object Absent : StateRead
        data class Valid(val record: PersonalWallpaperRecord) : StateRead
        data object Corrupt : StateRead
    }

    private data class Journal(
        val transactionId: String,
        val previous: PersonalWallpaperRecord?,
        val next: PersonalWallpaperRecord,
    )

    companion object {
        private const val STATE_FILE = "state.v1"
        private const val JOURNAL_FILE = "pending.v1"
        private const val WALLPAPER_PREFIX = "wallpaper-"
        private const val WALLPAPER_SUFFIX = ".img"
        private const val CANDIDATE_PREFIX = "candidate-"
        private const val CANDIDATE_SUFFIX = ".part"
        private const val TEMP_PREFIX = "tmp-"
        private const val TRANSACTION_BYTES = 32
        private const val RECORD_ID_BYTES = 32
        private const val RECORD_SHA_BYTES = 64
        private const val RECORD_BYTES = 109
        private const val SEAL_BYTES = 32
        private const val MAX_METADATA_BYTES = 4096
        private val STATE_MAGIC = byteArrayOf(
            'M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(),
            'P'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte(), 0,
        )
        private val JOURNAL_MAGIC = byteArrayOf(
            'M'.code.toByte(), 'S'.code.toByte(), 'W'.code.toByte(),
            'P'.code.toByte(), 'J'.code.toByte(), '1'.code.toByte(), 0,
        )

        private fun wallpaperFile(id: String): String = "$WALLPAPER_PREFIX$id$WALLPAPER_SUFFIX"
        private fun candidateFile(txId: String): String = "$CANDIDATE_PREFIX$txId$CANDIDATE_SUFFIX"
    }
}
