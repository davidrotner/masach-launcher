package io.github.davidrotner.masach.data.profile

import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelection
import java.util.WeakHashMap

internal class ProfileStore(
    private val preferences: ProfilePreferences,
) {
    private val sharedState = stateFor(preferences.lockKey)
    private val lock: Any get() = sharedState.lock

    fun readSnapshot(): ProfileSnapshot = synchronized(lock) {
        load(writeMigration = true).stored.snapshot
    }

    fun readRecent(): List<String> = synchronized(lock) {
        load(writeMigration = true).stored.recent
    }

    internal fun readRemoteProfileState(): RemoteProfileState = synchronized(lock) {
        val stored = load(writeMigration = true).stored
        RemoteProfileState(
            revision = stored.remoteRevision,
            snapshot = stored.snapshot,
            remoteBaseline = stored.remoteBaseline,
        )
    }

    internal fun readRemoteAppliedReceipt(): RemoteAppliedReceipt? = synchronized(lock) {
        load(writeMigration = true).stored.remoteAppliedReceipt
    }

    /** Side-effect-free read used by Home/backup export; unavailable state fails closed as null. */
    fun readPersonalWallpaperSelectionOrNull(): PersonalWallpaperSelection? = synchronized(lock) {
        when (val loaded = load(writeMigration = false)) {
            is Loaded.Readable -> loaded.stored.personalWallpaperSelection
            is Loaded.Unreadable -> null
        }
    }

    /**
     * Side-effect-free committed selection read for the personal wallpaper
     * crash-recovery port. Corrupt/unreadable profile storage throws so
     * recovery fails closed instead of treating corruption as "not selected".
     */
    fun readPersonalWallpaperSelectionForPort(): PersonalWallpaperSelection? = synchronized(lock) {
        when (val loaded = load(writeMigration = false)) {
            is Loaded.Readable -> loaded.stored.personalWallpaperSelection
            is Loaded.Unreadable -> throw IllegalStateException(
                "Stored profile is ${loaded.problem.name.lowercase()}"
            )
        }
    }

    /**
     * Atomic compare-and-swap of only the private personal-wallpaper selection.
     * The single profile JSON commit preserves snapshot, recent history, remote
     * 2.1 revision/baseline and durable applied receipt.
     */
    fun commitPersonalWallpaperSelection(
        expectedCurrent: PersonalWallpaperSelection?,
        next: PersonalWallpaperSelection,
    ): Boolean = synchronized(lock) {
        val readable = load(writeMigration = false) as? Loaded.Readable ?: return@synchronized false
        val stored = readable.stored
        if (stored.personalWallpaperSelection != expectedCurrent) return@synchronized false
        if (stored.personalWallpaperSelection == next) return@synchronized true
        write(stored.copy(personalWallpaperSelection = next), synchronous = true)
    }

    /**
     * One-commit restore of profile fields and private wallpaper selection with
     * compare-and-swap against both the preview baseline snapshot and committed
     * selection. Failure leaves every previous value untouched.
     */
    fun commitProfileAndPersonalWallpaperSelectionIfUnchanged(
        expectedBaseline: ProfileSnapshot,
        snapshot: ProfileSnapshot,
        expectedSelection: PersonalWallpaperSelection?,
        nextSelection: PersonalWallpaperSelection?,
    ): PersonalWallpaperProfileCommitResult {
        val errors = ProfileValidator.validate(snapshot)
        if (errors.isNotEmpty()) return PersonalWallpaperProfileCommitResult.Rejected(errors)
        return synchronized(lock) {
            val readable = load(writeMigration = false) as? Loaded.Readable
                ?: return@synchronized PersonalWallpaperProfileCommitResult.StorageFailure
            val current = readable.stored
            if (current.snapshot != expectedBaseline ||
                current.personalWallpaperSelection != expectedSelection
            ) {
                readable.raw?.let(::convergeObservedRaw)
                return@synchronized PersonalWallpaperProfileCommitResult.Stale(
                    currentProfile = current.snapshot,
                    currentSelection = current.personalWallpaperSelection,
                )
            }
            val baseline = if (current.remoteBaseline == null && snapshot != current.snapshot) {
                current.snapshot
            } else {
                current.remoteBaseline
            }
            val replacement = current.copy(
                snapshot = snapshot,
                personalWallpaperSelection = nextSelection,
                remoteBaseline = baseline,
            )
            if (write(replacement, synchronous = true)) {
                PersonalWallpaperProfileCommitResult.Success
            } else {
                PersonalWallpaperProfileCommitResult.StorageFailure
            }
        }
    }

    /** Side-effect-free read used by export preview/apply paths. */
    fun readForBackup(): ProfileStorageRead = synchronized(lock) {
        when (val loaded = load(writeMigration = false)) {
            is Loaded.Readable -> ProfileStorageRead.Ready(loaded.stored.snapshot)
            is Loaded.Unreadable -> ProfileStorageRead.Unavailable(loaded.problem)
        }
    }

    fun updateSnapshot(transform: (ProfileSnapshot) -> ProfileSnapshot) {
        synchronized(lock) {
            val stored = requireWritable(load(writeMigration = false)).stored
            val previous = stored.snapshot
            val next = transform(previous)
            val errors = ProfileValidator.validate(next)
            require(errors.isEmpty()) { "Invalid profile update: $errors" }
            // Seal the pre-edit snapshot as the remote baseline so a first
            // remote commit with expectedRevision 0 cannot silently overwrite
            // local edits made before any baseline existed.
            val baseline = if (stored.remoteBaseline == null && next != previous) {
                previous
            } else {
                stored.remoteBaseline
            }
            write(stored.copy(snapshot = next, remoteBaseline = baseline), synchronous = false)
        }
    }

    fun updateRecent(recent: List<String>) {
        synchronized(lock) {
            val stored = requireWritable(load(writeMigration = false)).stored
            write(stored.copy(recent = recent), synchronous = false)
        }
    }

    /**
     * Atomic 2.1 TV-side profile commit application. Rechecks the expected
     * local revision and any local drift from the last remote baseline inside
     * the same lock, validates the proposed snapshot, preserves [recent] and
     * every unrelated preference, and commits synchronously before returning
     * success so callers never acknowledge before persistence.
     */
    internal fun applyRemoteProfile(
        expectedRevision: Long,
        proposed: ProfileSnapshot,
        requestId: String? = null,
        operationFingerprint: String? = null,
        completedAt: java.time.Instant? = null,
    ): RemoteProfileApplyResult {
        if (expectedRevision < 0L) return RemoteProfileApplyResult.Rejected(emptyList())
        val errors = ProfileValidator.validate(proposed)
        if (errors.isNotEmpty()) return RemoteProfileApplyResult.Rejected(errors)
        return synchronized(lock) {
            val readable = load(writeMigration = false) as? Loaded.Readable
                ?: return@synchronized RemoteProfileApplyResult.StorageFailure
            val stored = readable.stored
            if (stored.remoteRevision != expectedRevision) {
                return@synchronized RemoteProfileApplyResult.Stale(
                    currentRevision = stored.remoteRevision,
                    currentSnapshot = stored.snapshot,
                )
            }
            val baseline = stored.remoteBaseline
            val localDrift = if (baseline == null) {
                // No baseline yet: only the pristine initial local profile may
                // accept the first remote commit. Any existing edit fails closed.
                stored.snapshot != ProfileSnapshot()
            } else {
                stored.snapshot != baseline
            }
            if (localDrift) {
                return@synchronized RemoteProfileApplyResult.Conflict(
                    currentRevision = stored.remoteRevision,
                    currentSnapshot = stored.snapshot,
                )
            }
            if (expectedRevision == Long.MAX_VALUE) {
                return@synchronized RemoteProfileApplyResult.StorageFailure
            }
            val nextRevision = expectedRevision + 1L
            val receipt = if (
                requestId != null && operationFingerprint != null && completedAt != null
            ) {
                RemoteAppliedReceipt(
                    requestId = requestId,
                    operationFingerprint = operationFingerprint,
                    revision = nextRevision,
                    etag = "\"masach-profile-v1:$nextRevision:owner\"",
                    completedAt = completedAt,
                )
            } else {
                stored.remoteAppliedReceipt
            }
            val replacement = stored.copy(
                snapshot = proposed,
                remoteRevision = nextRevision,
                remoteBaseline = proposed,
                remoteAppliedReceipt = receipt,
            )
            if (write(replacement, synchronous = true)) {
                RemoteProfileApplyResult.Applied(nextRevision, proposed)
            } else {
                RemoteProfileApplyResult.StorageFailure
            }
        }
    }

    /**
     * Validates before touching preferences, keeps the existing non-exportable
     * history, and replaces the whole local profile in one commit.
     */
    fun importSnapshot(snapshot: ProfileSnapshot): ProfileImportResult {
        val errors = ProfileValidator.validate(snapshot)
        if (errors.isNotEmpty()) return ProfileImportResult.Rejected(errors)
        return synchronized(lock) {
            val readable = load(writeMigration = false) as? Loaded.Readable
                ?: return@synchronized ProfileImportResult.StorageFailure
            val previous = readable.stored
            val baseline = if (previous.remoteBaseline == null && snapshot != previous.snapshot) {
                previous.snapshot
            } else {
                previous.remoteBaseline
            }
            val replacement = previous.copy(snapshot = snapshot, remoteBaseline = baseline)
            if (write(replacement, synchronous = true)) {
                ProfileImportResult.Success
            } else {
                ProfileImportResult.StorageFailure
            }
        }
    }

    /**
     * Compare-and-swap import: rechecks [expectedBaseline] and commits [snapshot]
     * inside the same lock used by ordinary edits, so a concurrent local change
     * becomes [ProfileConditionalImportResult.Stale] and is never overwritten.
     */
    fun importSnapshotIfUnchanged(
        snapshot: ProfileSnapshot,
        expectedBaseline: ProfileSnapshot,
    ): ProfileConditionalImportResult {
        val errors = ProfileValidator.validate(snapshot)
        if (errors.isNotEmpty()) return ProfileConditionalImportResult.Rejected(errors)
        return synchronized(lock) {
            val readable = load(writeMigration = false) as? Loaded.Readable
                ?: return@synchronized ProfileConditionalImportResult.StorageFailure
            val current = readable.stored
            if (current.snapshot != expectedBaseline) {
                // An external writer may have changed only the in-memory map.
                // Persist the exact observed raw value so a restart keeps the
                // concurrent edit, without rewriting it into a newer schema.
                readable.raw?.let(::convergeObservedRaw)
                return@synchronized ProfileConditionalImportResult.Stale(
                    expectedProfile = expectedBaseline,
                    currentProfile = current.snapshot,
                )
            }
            val baseline = if (current.remoteBaseline == null && snapshot != current.snapshot) {
                current.snapshot
            } else {
                current.remoteBaseline
            }
            val replacement = current.copy(snapshot = snapshot, remoteBaseline = baseline)
            if (write(replacement, synchronous = true)) {
                ProfileConditionalImportResult.Success
            } else {
                ProfileConditionalImportResult.StorageFailure
            }
        }
    }

    private fun requireWritable(loaded: Loaded): Loaded.Readable =
        loaded as? Loaded.Readable
            ?: throw IllegalStateException(
                "Stored profile is ${(loaded as Loaded.Unreadable).problem.name.lowercase()}; " +
                    "refusing to overwrite the original raw value"
            )

    private fun load(writeMigration: Boolean): Loaded {
        if (!preferences.contains(KEY_PROFILE)) {
            val migrated = ProfileMigration.from(preferences)
            if (writeMigration) {
                // Initial 1.0/1.1 migration. A failed commit leaves legacy prefs readable.
                write(migrated, synchronous = true)
            }
            return Loaded.Readable(migrated, raw = null)
        }
        val raw = preferences.getString(KEY_PROFILE, null)
        if (raw == null) {
            return Loaded.Unreadable(
                stored = ProfileMigration.from(preferences),
                problem = ProfileStorageProblem.MALFORMED,
                raw = null,
            )
        }
        return when (val decoded = ProfileCodec.decodeLocalDetailed(raw)) {
            is LocalProfileDecode.Valid -> Loaded.Readable(decoded.profile, raw)
            LocalProfileDecode.Malformed -> Loaded.Unreadable(
                stored = ProfileMigration.from(preferences),
                problem = ProfileStorageProblem.MALFORMED,
                raw = raw,
            )
            is LocalProfileDecode.UnsupportedSchema -> Loaded.Unreadable(
                stored = ProfileMigration.from(preferences),
                problem = ProfileStorageProblem.UNSUPPORTED_SCHEMA,
                raw = raw,
            )
            is LocalProfileDecode.UnknownFields -> Loaded.Unreadable(
                stored = ProfileMigration.from(preferences),
                problem = ProfileStorageProblem.UNKNOWN_FIELDS,
                raw = raw,
            )
        }
    }

    private fun convergeObservedRaw(raw: String) {
        if (sharedState.lastWrittenRaw == raw) return
        val committed = runCatching {
            preferences.edit().putString(KEY_PROFILE, raw).commit()
        }.getOrDefault(false)
        if (committed) sharedState.lastWrittenRaw = raw
    }

    private fun write(profile: StoredProfile, synchronous: Boolean): Boolean {
        val encoded = ProfileCodec.encodeLocal(profile)
        if (!synchronous) {
            preferences.edit().putString(KEY_PROFILE, encoded).apply()
            sharedState.lastWrittenRaw = encoded
            return true
        }
        val hadPrevious = preferences.contains(KEY_PROFILE)
        val previousRaw = if (hadPrevious) preferences.getString(KEY_PROFILE, null) else null
        val committed = runCatching {
            preferences.edit().putString(KEY_PROFILE, encoded).commit()
        }.getOrDefault(false)
        if (committed) {
            sharedState.lastWrittenRaw = encoded
            return true
        }
        // Best-effort rollback for an implementation that mutates before a failed commit.
        runCatching {
            val rollback = preferences.edit()
            if (hadPrevious && previousRaw != null) {
                rollback.putString(KEY_PROFILE, previousRaw)
            } else {
                rollback.remove(KEY_PROFILE)
            }
            rollback.commit()
        }
        return false
    }

    private sealed interface Loaded {
        val stored: StoredProfile

        data class Readable(
            override val stored: StoredProfile,
            val raw: String?,
        ) : Loaded

        data class Unreadable(
            override val stored: StoredProfile,
            val problem: ProfileStorageProblem,
            val raw: String?,
        ) : Loaded
    }

    private class SharedState {
        val lock = Any()
        var lastWrittenRaw: String? = null
    }

    companion object {
        const val KEY_PROFILE = "profile"

        private val stateGuard = Any()
        private val states = WeakHashMap<Any, SharedState>()

        private fun stateFor(lockKey: Any): SharedState = synchronized(stateGuard) {
            states.getOrPut(lockKey) { SharedState() }
        }
    }
}
