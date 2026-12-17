package io.github.davidrotner.masach.data.personalwallpaper

/**
 * Narrow API for M1 "save as wallpaper" and P3 personal-wallpaper restore.
 *
 * Nothing is written to disk by [preparePreview] or by physical confirmation.
 * A sanitized image is staged/committed only by [saveConfirmed], which accepts
 * only the single-use [ConfirmedPersonalWallpaper] minted from a matching
 * physical owner event bound to the same room, image digest, preview and
 * current lifecycle.
 */
class PersonalWallpaperController(
    private val storage: PersonalWallpaperStorage,
    private val encoder: SanitizedWallpaperEncoder,
    private val lifecycle: PersonalWallpaperLifecycleProvider,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val tokens: PersonalWallpaperTokenSource = SecureRandomPersonalWallpaperTokens(),
    private val previewTtlMs: Long = PersonalWallpaperLimits.DEFAULT_PREVIEW_TTL_MS,
    private val maxEncodedBytes: Int = PersonalWallpaperLimits.MAX_ENCODED_BYTES,
) {
    init {
        require(previewTtlMs > 0L) { "previewTtlMs" }
        require(maxEncodedBytes in 1..PersonalWallpaperLimits.MAX_ENCODED_BYTES) {
            "maxEncodedBytes"
        }
    }

    private val lock = Any()
    private val previews = LinkedHashMap<String, PreviewEntry>()
    private val expiredPreviewIds = LinkedHashSet<String>()
    private val usedConfirmationIds = LinkedHashSet<String>()
    private var lastLifecycle: PersonalWallpaperLifecycle? = null

    /** Startup hook: resolves any interrupted replacement and sweep old files. */
    fun recover(): PersonalWallpaperRecoveryResult = synchronized(lock) {
        clearLifecycleTransitionsLocked()
        storage.recover()
    }

    fun cleanup(): PersonalWallpaperRecoveryResult = recover()

    /** Home hook: validated sanitized bytes or None; never rotates stored bytes again. */
    fun loadActiveForHome(): ActiveWallpaperLoad = storage.loadActive()

    /**
     * Home hook that resolves bundled fallback explicitly. Personal bytes are
     * returned only when the exact selection is durably committed in profile;
     * otherwise Home receives the bundled id (with an honest failure state when
     * storage is corrupt/unavailable).
     */
    fun resolveForHome(bundledWallpaperId: String): HomeWallpaperLoad {
        require(bundledWallpaperId.isNotBlank()) { "bundledWallpaperId" }
        return when (val load = loadActiveForHome()) {
            is ActiveWallpaperLoad.Active -> HomeWallpaperLoad.Personal(load.wallpaper)
            ActiveWallpaperLoad.None -> HomeWallpaperLoad.Bundled(bundledWallpaperId)
            is ActiveWallpaperLoad.Unavailable -> HomeWallpaperLoad.BundledFallback(
                bundledWallpaperId,
                load.failure,
            )
        }
    }

    fun activeSelection(): PersonalWallpaperSelection? = storage.currentSelection()

    /**
     * Cleanup hook after an explicit bundled-wallpaper selection atomically
     * cleared the profile's private selection. Deletes only uncommitted stale
     * private files and refuses to touch anything while a selection remains.
     */
    fun discardUnselectedWallpaper(): Boolean = storage.discardUnselected()

    /** Backup export hook; false means owner did not check "include wallpaper". */
    fun exportForBackup(include: Boolean): PersonalWallpaperBackupExport =
        storage.exportSanitizedIfChosen(include)

    /**
     * Call this from Home/remote lifecycle transitions (room switch, logout,
     * receiver session end, app stop). Per-operation validation also rejects
     * stale lifecycle ids, but this wipes preview bytes immediately.
     */
    fun onLifecycleChanged() {
        synchronized(lock) {
            clearAllPreviewsLocked()
            usedConfirmationIds.clear()
            lastLifecycle = null
        }
    }

    /**
     * Consumes verified/bounded pixels from a TV-approved M1/M3 image, applies
     * orientation exactly once, re-encodes through the sanitizer and keeps the
     * sanitized bytes in memory for local preview only. Never writes to disk.
     */
    fun preparePreview(
        owner: PersonalWallpaperOwnerContext,
        imageId: String,
        pixels: WallpaperPixels?,
        orientation: PersonalWallpaperOrientation,
    ): PersonalWallpaperPreviewResult = synchronized(lock) {
        val now = clock.nowMs()
        val current = syncLifecycleLocked()
        pruneExpiredLocked(now)
        val failure = validatePrepareLocked(owner, imageId, current)
        if (failure != null) {
            pixels?.wipe()
            return@synchronized PersonalWallpaperPreviewResult.Rejected(failure)
        }
        if (pixels == null) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.INVALID_PIXELS
            )
        }
        val outWidth = if (orientation.swapsAxes) pixels.height else pixels.width
        val outHeight = if (orientation.swapsAxes) pixels.width else pixels.height
        var oriented: WallpaperPixels? = null
        val encoded = try {
            val transformed = applyOrientationOnce(pixels, orientation)
            oriented = transformed
            encoder.encode(transformed)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        } finally {
            oriented?.wipe()
            pixels.wipe()
        }
        if (encoded == null) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.ENCODE_FAILED
            )
        }
        val bytes = encoded.bytes
        if (bytes.isEmpty()) {
            bytes.fill(0)
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.ENCODE_FAILED
            )
        }
        if (bytes.size > maxEncodedBytes ||
            bytes.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES
        ) {
            bytes.fill(0)
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.ENCODED_TOO_LARGE
            )
        }
        val check = SanitizedImageVerifier.verify(
            bytes,
            encoded.format,
            outWidth,
            outHeight,
        )
        if (check is SanitizedImageCheck.Invalid) {
            bytes.fill(0)
            return@synchronized PersonalWallpaperPreviewResult.Rejected(check.failure)
        }
        if (check !is SanitizedImageCheck.Valid) {
            bytes.fill(0)
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.ENCODED_INVALID
            )
        }
        val previewId = nextPreviewIdLocked()
        if (previewId == null) {
            bytes.fill(0)
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.STORAGE_FAILED
            )
        }
        val expiresAt = safeAdd(now, previewTtlMs)
        val preview = WallpaperPreview(
            previewId = previewId,
            roomId = owner.roomId,
            lifecycleId = owner.lifecycleId,
            imageId = imageId,
            sha256 = PersonalWallpaperValidation.sha256Hex(bytes),
            format = check.format,
            width = check.width,
            height = check.height,
            byteCount = bytes.size,
            expiresAtMonotonicMs = expiresAt,
        )
        previews[previewId] = PreviewEntry(
            preview = preview,
            bytes = bytes,
            createdAtMs = now,
            expiresAtMs = expiresAt,
        )
        PersonalWallpaperPreviewResult.Ready(preview)
    }

    /**
     * Optional encrypted backup restore: bounded-decodes the decrypted payload
     * to pixels + orientation, then runs the same sanitize/preview/confirmation
     * pipeline. Original backup bytes are never retained or copied into storage.
     */
    fun prepareRestorePreview(
        owner: PersonalWallpaperOwnerContext,
        imageId: String,
        encodedBackupBytes: ByteArray,
        decoder: BoundedWallpaperDecoder,
    ): PersonalWallpaperPreviewResult = synchronized(lock) {
        val now = clock.nowMs()
        val current = syncLifecycleLocked()
        pruneExpiredLocked(now)
        val failure = validatePrepareLocked(owner, imageId, current)
        if (failure != null) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(failure)
        }
        if (encodedBackupBytes.isEmpty()) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.DECODE_FAILED
            )
        }
        if (encodedBackupBytes.size > maxEncodedBytes ||
            encodedBackupBytes.size > PersonalWallpaperLimits.MAX_ENCODED_BYTES
        ) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.ENCODED_TOO_LARGE
            )
        }
        val decoded = try {
            decoder.decode(encodedBackupBytes)
        } catch (_: Exception) {
            null
        } catch (_: OutOfMemoryError) {
            null
        }
        if (decoded == null) {
            return@synchronized PersonalWallpaperPreviewResult.Rejected(
                PersonalWallpaperFailure.DECODE_FAILED
            )
        }
        preparePreview(owner, imageId, decoded.pixels, decoded.orientation)
    }

    /** Local preview hook: returns a display copy of sanitized bytes only. */
    fun readPreviewBytes(
        preview: WallpaperPreview,
        owner: PersonalWallpaperOwnerContext,
    ): PreviewBytesResult = synchronized(lock) {
        val now = clock.nowMs()
        val current = syncLifecycleLocked()
        pruneExpiredLocked(now)
        if (owner.role != PersonalWallpaperRole.OWNER) {
            return@synchronized PreviewBytesResult.Rejected(PersonalWallpaperFailure.NOT_OWNER)
        }
        if (!PersonalWallpaperValidation.isValidOpaqueId(
                owner.roomId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                owner.lifecycleId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            )
        ) {
            return@synchronized PreviewBytesResult.Rejected(
                PersonalWallpaperFailure.INVALID_CONTEXT
            )
        }
        if (current == null || current.roomId != preview.roomId ||
            current.lifecycleId != preview.lifecycleId ||
            owner.roomId != preview.roomId ||
            owner.lifecycleId != preview.lifecycleId
        ) {
            return@synchronized PreviewBytesResult.Rejected(
                PersonalWallpaperFailure.LIFECYCLE_CHANGED
            )
        }
        val entry = previews[preview.previewId]
            ?: return@synchronized PreviewBytesResult.Rejected(
                if (preview.previewId in expiredPreviewIds) {
                    PersonalWallpaperFailure.PREVIEW_EXPIRED
                } else {
                    PersonalWallpaperFailure.PREVIEW_NOT_FOUND
                }
            )
        if (entry.preview != preview) {
            return@synchronized PreviewBytesResult.Rejected(
                PersonalWallpaperFailure.PREVIEW_NOT_FOUND
            )
        }
        PreviewBytesResult.Ready(entry.bytes.copyOf())
    }

    /** Cancel/discard a preview; wipes its in-memory sanitized bytes. */
    fun cancelPreview(
        preview: WallpaperPreview,
        owner: PersonalWallpaperOwnerContext,
    ): PersonalWallpaperCancelResult = synchronized(lock) {
        val now = clock.nowMs()
        syncLifecycleLocked()
        pruneExpiredLocked(now)
        if (owner.role != PersonalWallpaperRole.OWNER) {
            return@synchronized PersonalWallpaperCancelResult.Rejected(
                PersonalWallpaperFailure.NOT_OWNER
            )
        }
        if (owner.roomId != preview.roomId || owner.lifecycleId != preview.lifecycleId) {
            return@synchronized PersonalWallpaperCancelResult.Rejected(
                PersonalWallpaperFailure.INVALID_CONTEXT
            )
        }
        val entry = previews[preview.previewId]
            ?: return@synchronized PersonalWallpaperCancelResult.Rejected(
                if (preview.previewId in expiredPreviewIds) {
                    PersonalWallpaperFailure.PREVIEW_EXPIRED
                } else {
                    PersonalWallpaperFailure.PREVIEW_NOT_FOUND
                }
            )
        if (entry.preview != preview) {
            return@synchronized PersonalWallpaperCancelResult.Rejected(
                PersonalWallpaperFailure.PREVIEW_NOT_FOUND
            )
        }
        entry.bytes.fill(0)
        entry.status = EntryStatus.CANCELLED
        previews.remove(preview.previewId)
        PersonalWallpaperCancelResult.Cancelled
    }

    /**
     * Validates an explicit local physical owner confirmation. Network or
     * automated sources, mismatched room/image/lifecycle, expiry, denial and
     * replay are rejected; a valid confirmation is single-use.
     */
    fun confirmPhysically(
        preview: WallpaperPreview,
        owner: PersonalWallpaperOwnerContext,
        confirmation: PhysicalOwnerConfirmation,
    ): PersonalWallpaperConfirmationResult = synchronized(lock) {
        val now = clock.nowMs()
        val current = syncLifecycleLocked()
        pruneExpiredLocked(now)
        if (owner.role != PersonalWallpaperRole.OWNER) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.NOT_OWNER
            )
        }
        if (!PersonalWallpaperValidation.isValidOpaqueId(
                owner.roomId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                owner.lifecycleId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                confirmation.confirmationId,
                PersonalWallpaperLimits.MAX_IMAGE_ID_LENGTH,
            )
        ) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.INVALID_CONTEXT
            )
        }
        if (current == null || current.roomId != preview.roomId ||
            current.lifecycleId != preview.lifecycleId ||
            owner.roomId != preview.roomId ||
            owner.lifecycleId != preview.lifecycleId
        ) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.LIFECYCLE_CHANGED
            )
        }
        val entry = previews[preview.previewId]
        if (entry == null) {
            val failure = if (preview.previewId in expiredPreviewIds) {
                PersonalWallpaperFailure.PREVIEW_EXPIRED
            } else {
                PersonalWallpaperFailure.PREVIEW_NOT_FOUND
            }
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(failure)
        }
        if (entry.preview != preview) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.PREVIEW_NOT_FOUND
            )
        }
        if (now >= entry.expiresAtMs) {
            expireEntryLocked(entry)
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.PREVIEW_EXPIRED
            )
        }
        if (entry.status != EntryStatus.PREVIEWED) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                if (entry.status == EntryStatus.CONFIRMED || entry.status == EntryStatus.CONSUMING) {
                    PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED
                } else {
                    PersonalWallpaperFailure.PREVIEW_NOT_FOUND
                }
            )
        }
        if (confirmation.source != PhysicalInputSource.LOCAL_PHYSICAL_OK) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_NOT_PHYSICAL
            )
        }
        if (!confirmation.approved) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_REJECTED
            )
        }
        if (confirmation.previewId != preview.previewId ||
            confirmation.roomId != preview.roomId ||
            confirmation.lifecycleId != preview.lifecycleId ||
            confirmation.imageId != preview.imageId ||
            !PersonalWallpaperValidation.constantTimeEquals(
                confirmation.imageSha256,
                preview.sha256,
            )
        ) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_MISMATCH
            )
        }
        if (confirmation.occurredAtMonotonicMs < entry.createdAtMs ||
            confirmation.occurredAtMonotonicMs > now
        ) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_MISMATCH
            )
        }
        if (now - confirmation.occurredAtMonotonicMs > previewTtlMs) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_EXPIRED
            )
        }
        if (confirmation.confirmationId in usedConfirmationIds) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED
            )
        }
        val commitToken = try {
            tokens.nextHex(16)
        } catch (_: Exception) {
            null
        }
        if (commitToken == null || !PersonalWallpaperValidation.isLowerHex(commitToken, 32)) {
            return@synchronized PersonalWallpaperConfirmationResult.Rejected(
                PersonalWallpaperFailure.STORAGE_FAILED
            )
        }
        usedConfirmationIds.add(confirmation.confirmationId)
        while (usedConfirmationIds.size > MAX_USED_CONFIRMATIONS) {
            usedConfirmationIds.remove(usedConfirmationIds.first())
        }
        entry.status = EntryStatus.CONFIRMED
        entry.confirmationId = confirmation.confirmationId
        entry.commitToken = commitToken
        val confirmed = ConfirmedPersonalWallpaper(
            previewId = preview.previewId,
            roomId = preview.roomId,
            lifecycleId = preview.lifecycleId,
            imageId = preview.imageId,
            sha256 = preview.sha256,
            format = preview.format,
            width = preview.width,
            height = preview.height,
            byteCount = preview.byteCount,
            confirmationId = confirmation.confirmationId,
            commitToken = commitToken,
        )
        PersonalWallpaperConfirmationResult.Confirmed(confirmed)
    }

    /**
     * Commits the staged replacement after physical confirmation. Re-checks
     * the current lifecycle and consumes the confirmation exactly once.
     */
    fun saveConfirmed(
        owner: PersonalWallpaperOwnerContext,
        confirmed: ConfirmedPersonalWallpaper,
        selectionCommitter: PersonalWallpaperSelectionCommitter? = null,
    ): PersonalWallpaperSaveResult = synchronized(lock) {
        val now = clock.nowMs()
        val current = syncLifecycleLocked()
        pruneExpiredLocked(now)
        if (owner.role != PersonalWallpaperRole.OWNER) {
            return@synchronized PersonalWallpaperSaveResult.Rejected(
                PersonalWallpaperFailure.NOT_OWNER
            )
        }
        if (!PersonalWallpaperValidation.isValidOpaqueId(
                owner.roomId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                owner.lifecycleId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            )
        ) {
            return@synchronized PersonalWallpaperSaveResult.Rejected(
                PersonalWallpaperFailure.INVALID_CONTEXT
            )
        }
        if (current == null || current.roomId != confirmed.roomId ||
            current.lifecycleId != confirmed.lifecycleId ||
            owner.roomId != confirmed.roomId ||
            owner.lifecycleId != confirmed.lifecycleId
        ) {
            return@synchronized PersonalWallpaperSaveResult.Rejected(
                PersonalWallpaperFailure.LIFECYCLE_CHANGED
            )
        }
        val entry = previews[confirmed.previewId]
            ?: return@synchronized PersonalWallpaperSaveResult.Rejected(
                if (confirmed.previewId in expiredPreviewIds) {
                    PersonalWallpaperFailure.PREVIEW_EXPIRED
                } else {
                    PersonalWallpaperFailure.NOT_CONFIRMED
                }
            )
        if (now >= entry.expiresAtMs) {
            expireEntryLocked(entry)
            return@synchronized PersonalWallpaperSaveResult.Rejected(
                PersonalWallpaperFailure.PREVIEW_EXPIRED
            )
        }
        if (entry.status != EntryStatus.CONFIRMED ||
            entry.confirmationId != confirmed.confirmationId ||
            entry.commitToken != confirmed.commitToken ||
            entry.preview.previewId != confirmed.previewId ||
            entry.preview.roomId != confirmed.roomId ||
            entry.preview.lifecycleId != confirmed.lifecycleId ||
            entry.preview.imageId != confirmed.imageId ||
            entry.preview.format != confirmed.format ||
            entry.preview.width != confirmed.width ||
            entry.preview.height != confirmed.height ||
            entry.preview.byteCount != confirmed.byteCount ||
            !PersonalWallpaperValidation.constantTimeEquals(
                entry.preview.sha256,
                confirmed.sha256,
            )
        ) {
            return@synchronized PersonalWallpaperSaveResult.Rejected(
                PersonalWallpaperFailure.CONFIRMATION_ALREADY_USED
            )
        }
        entry.status = EntryStatus.CONSUMING
        val result = try {
            storage.commitSanitized(
                bytes = entry.bytes,
                format = confirmed.format,
                width = confirmed.width,
                height = confirmed.height,
                selectionCommitter = selectionCommitter,
            )
        } catch (_: Exception) {
            PersonalWallpaperSaveResult.Rejected(PersonalWallpaperFailure.STORAGE_FAILED)
        }
        entry.bytes.fill(0)
        entry.status = EntryStatus.CONSUMED
        previews.remove(confirmed.previewId)
        result
    }

    private fun validatePrepareLocked(
        owner: PersonalWallpaperOwnerContext,
        imageId: String,
        current: PersonalWallpaperLifecycle?,
    ): PersonalWallpaperFailure? {
        if (owner.role != PersonalWallpaperRole.OWNER) return PersonalWallpaperFailure.NOT_OWNER
        if (!PersonalWallpaperValidation.isValidOpaqueId(
                owner.roomId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                owner.lifecycleId,
                PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
            ) || !PersonalWallpaperValidation.isValidOpaqueId(
                imageId,
                PersonalWallpaperLimits.MAX_IMAGE_ID_LENGTH,
            )
        ) {
            return PersonalWallpaperFailure.INVALID_CONTEXT
        }
        if (current == null || current.roomId != owner.roomId ||
            current.lifecycleId != owner.lifecycleId
        ) {
            return PersonalWallpaperFailure.LIFECYCLE_CHANGED
        }
        return null
    }

    private fun syncLifecycleLocked(): PersonalWallpaperLifecycle? {
        val raw = try {
            lifecycle.current()
        } catch (_: Exception) {
            null
        }
        val current = raw?.takeIf {
            it.active &&
                PersonalWallpaperValidation.isValidOpaqueId(
                    it.roomId,
                    PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
                ) &&
                PersonalWallpaperValidation.isValidOpaqueId(
                    it.lifecycleId,
                    PersonalWallpaperLimits.MAX_ROOM_ID_LENGTH,
                )
        }
        if (current != lastLifecycle) {
            clearAllPreviewsLocked()
            usedConfirmationIds.clear()
            lastLifecycle = current
        }
        return current
    }

    private fun clearLifecycleTransitionsLocked() {
        val current = try {
            lifecycle.current()
        } catch (_: Exception) {
            null
        }?.takeIf { it.active }
        if (current != lastLifecycle) {
            clearAllPreviewsLocked()
            usedConfirmationIds.clear()
            lastLifecycle = current
        }
    }

    private fun pruneExpiredLocked(now: Long) {
        val iterator = previews.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (now >= entry.expiresAtMs) {
                entry.bytes.fill(0)
                entry.status = EntryStatus.CANCELLED
                rememberExpired(entry.preview.previewId)
                iterator.remove()
            }
        }
    }

    private fun expireEntryLocked(entry: PreviewEntry) {
        entry.bytes.fill(0)
        entry.status = EntryStatus.CANCELLED
        rememberExpired(entry.preview.previewId)
        previews.remove(entry.preview.previewId)
    }

    private fun rememberExpired(previewId: String) {
        expiredPreviewIds.add(previewId)
        while (expiredPreviewIds.size > MAX_EXPIRED_MEMORY) {
            expiredPreviewIds.remove(expiredPreviewIds.first())
        }
    }

    private fun clearAllPreviewsLocked() {
        for (entry in previews.values) {
            entry.bytes.fill(0)
            entry.status = EntryStatus.CANCELLED
        }
        previews.clear()
        expiredPreviewIds.clear()
    }

    private fun nextPreviewIdLocked(): String? {
        repeat(16) {
            val id = try {
                tokens.nextHex(16)
            } catch (_: Exception) {
                return null
            }
            if (!PersonalWallpaperValidation.isLowerHex(id, 32)) return null
            if (id !in previews && id !in expiredPreviewIds) return id
        }
        return null
    }

    private fun safeAdd(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

    private class PreviewEntry(
        val preview: WallpaperPreview,
        val bytes: ByteArray,
        val createdAtMs: Long,
        val expiresAtMs: Long,
        var status: EntryStatus = EntryStatus.PREVIEWED,
        var confirmationId: String? = null,
        var commitToken: String? = null,
    )

    private enum class EntryStatus {
        PREVIEWED,
        CONFIRMED,
        CONSUMING,
        CONSUMED,
        CANCELLED,
    }

    private companion object {
        const val MAX_USED_CONFIRMATIONS = 512
        const val MAX_EXPIRED_MEMORY = 64
    }
}
