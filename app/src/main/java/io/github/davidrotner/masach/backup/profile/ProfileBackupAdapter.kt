package io.github.davidrotner.masach.backup.profile

import io.github.davidrotner.masach.backup.BackupAppSelection
import io.github.davidrotner.masach.backup.BackupCodec
import io.github.davidrotner.masach.backup.BackupDocument
import io.github.davidrotner.masach.backup.BackupFailure
import io.github.davidrotner.masach.backup.BackupFormat
import io.github.davidrotner.masach.backup.BackupFormatException
import io.github.davidrotner.masach.backup.BackupPayloadCodec
import io.github.davidrotner.masach.backup.BackupProfile
import io.github.davidrotner.masach.data.Settings
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperBackupExport
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperFailure
import io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSelectionCommitter
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalInputSource
import io.github.davidrotner.masach.data.personalwallpaper.PhysicalOwnerConfirmation
import io.github.davidrotner.masach.data.profile.PersonalWallpaperProfileCommitResult
import io.github.davidrotner.masach.data.profile.ProfileConditionalImportResult
import io.github.davidrotner.masach.data.profile.ProfileSchema
import io.github.davidrotner.masach.data.profile.ProfileSnapshot
import io.github.davidrotner.masach.data.profile.ProfileStorageProblem
import io.github.davidrotner.masach.data.profile.ProfileStorageRead
import io.github.davidrotner.masach.data.profile.ProfileValidator
import io.github.davidrotner.masach.data.profile.SelectionMode
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * SPEC P3 adapter between the P2 local profile ([Settings]) and the encrypted
 * backup codec ([BackupCodec]).
 *
 * Boundary rules:
 * - export reads only [Settings.profileSnapshot], so recent history, pairing
 *   data, keys and other secret preference keys cannot enter the document;
 * - import preview is read-only and returns typed diff and missing-package
 *   information for UI review;
 * - applying requires a separate confirmed call and uses
 *   [Settings.importProfile], which atomically replaces only profile fields
 *   while preserving history and unrelated preferences;
 * - a preview becomes stale if the local profile changed after previewing;
 * - personal wallpaper export is opt-in only (default off) and uses only the
 *   sanitized active bytes from the real store-backed controller;
 * - restore previews a bounded sanitized personal image only through an
 *   injected controller and explicit local physical confirmation, never
 *   silently dropping or auto-saving it; without that integration backing up
 *   an image fails closed as [ProfilePreviewError.UnsupportedPersonalWallpaper].
 *
 * Password arrays are passed directly to [BackupCodec]; the adapter never
 * stores, logs or resets the caller-owned array.
 */
object ProfileBackupAdapter {

    /**
     * Maps the current stable-id profile into a validated backup document.
     * No password or personal wallpaper is included; the profile snapshot has
     * no history or secret fields.
     */
    fun exportDocument(
        settings: Settings,
        sourceVersionName: String,
        sourceVersionCode: Int,
        exportedAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS),
        includePersonalWallpaper: Boolean = false,
        personalWallpaperSource: PersonalWallpaperExportSource? = null,
    ): ProfileExportResult<BackupDocument> {
        val snapshot = when (val read = settings.profileSnapshotForBackup()) {
            is ProfileStorageRead.Ready -> read.snapshot
            is ProfileStorageRead.Unavailable -> return ProfileExportResult.Rejected(
                ProfileExportError.InvalidBackupDocument(
                    read.problem.toBackupFailure()
                )
            )
        }
        val profileErrors = ProfileValidator.validate(snapshot)
        if (profileErrors.isNotEmpty()) {
            return ProfileExportResult.Rejected(ProfileExportError.InvalidProfile(profileErrors))
        }
        val personalBytes = if (!includePersonalWallpaper) {
            null
        } else {
            val outcome = when {
                personalWallpaperSource != null -> try {
                    personalWallpaperSource.exportForBackup(true)
                } catch (_: Exception) {
                    PersonalWallpaperBackupExport.Rejected(PersonalWallpaperFailure.STORAGE_FAILED)
                }
                settings.personalWallpaperSelection != null ->
                    PersonalWallpaperBackupExport.Rejected(PersonalWallpaperFailure.STORAGE_UNAVAILABLE)
                else -> PersonalWallpaperBackupExport.Absent
            }
            when (outcome) {
                PersonalWallpaperBackupExport.NotChosen ->
                    return ProfileExportResult.Rejected(
                        ProfileExportError.PersonalWallpaper(PersonalWallpaperFailure.NOT_CHOSEN)
                    )
                PersonalWallpaperBackupExport.Absent -> null
                is PersonalWallpaperBackupExport.Rejected ->
                    return ProfileExportResult.Rejected(
                        ProfileExportError.PersonalWallpaper(outcome.failure)
                    )
                is PersonalWallpaperBackupExport.Exported -> outcome.sanitizedBytes
            }
        }
        val document = BackupDocument(
            // The codec accepts whole UTC seconds only; normalize caller clocks here.
            exportedAt = exportedAt.truncatedTo(ChronoUnit.SECONDS),
            sourceVersionName = sourceVersionName,
            sourceVersionCode = sourceVersionCode,
            profile = snapshot.toBackupProfile(personalBytes),
            schemaVersion = BackupFormat.SCHEMA_VERSION,
        )
        return validateDocument(document)?.let {
            personalBytes?.fill(0)
            ProfileExportResult.Rejected(
                ProfileExportError.InvalidBackupDocument(it.failure)
            )
        } ?: ProfileExportResult.Success(document)
    }

    /** Validates and encrypts the allowlisted profile document with [BackupCodec]. */
    fun exportEncrypted(
        settings: Settings,
        sourceVersionName: String,
        sourceVersionCode: Int,
        password: CharArray,
        exportedAt: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS),
        includePersonalWallpaper: Boolean = false,
        personalWallpaperSource: PersonalWallpaperExportSource? = null,
    ): ProfileExportResult<ByteArray> {
        return when (val document = exportDocument(
            settings = settings,
            sourceVersionName = sourceVersionName,
            sourceVersionCode = sourceVersionCode,
            exportedAt = exportedAt,
            includePersonalWallpaper = includePersonalWallpaper,
            personalWallpaperSource = personalWallpaperSource,
        )) {
            is ProfileExportResult.Success -> try {
                ProfileExportResult.Success(BackupCodec.encrypt(document.value, password))
            } catch (e: BackupFormatException) {
                ProfileExportResult.Rejected(
                    ProfileExportError.InvalidBackupDocument(e.failure)
                )
            } finally {
                document.value.profile.personalWallpaper?.fill(0)
            }

            is ProfileExportResult.Rejected -> document
        }
    }

    /**
     * Decrypts [file] and builds a side-effect-free preview against [settings].
     * Wrong password, tampering and malformed files fail closed as
     * [ProfilePreviewError.BackupFormat] without touching preferences.
     */
    fun previewEncrypted(
        file: ByteArray,
        password: CharArray,
        settings: Settings,
        installedPackages: Set<String>,
        personalWallpaperConfig: PersonalWallpaperBackupConfig? = null,
    ): ProfilePreviewResult {
        val document = try {
            BackupCodec.decrypt(file, password)
        } catch (e: BackupFormatException) {
            return ProfilePreviewResult.Rejected(ProfilePreviewError.BackupFormat(e.failure))
        }
        return try {
            previewDocument(document, settings, installedPackages, personalWallpaperConfig)
        } finally {
            document.profile.personalWallpaper?.fill(0)
        }
    }

    /**
     * Builds a read-only preview from an already decoded document. Validates
     * backup schema/fields plus local profile constraints (including known
     * stable wallpaper IDs) before exposing diff and missing packages.
     */
    fun previewDocument(
        document: BackupDocument,
        settings: Settings,
        installedPackages: Set<String>,
        personalWallpaperConfig: PersonalWallpaperBackupConfig? = null,
    ): ProfilePreviewResult {
        val documentError = validateDocument(document)
        if (documentError != null) {
            return ProfilePreviewResult.Rejected(
                ProfilePreviewError.BackupFormat(documentError.failure)
            )
        }
        if (document.profile.personalWallpaper != null && personalWallpaperConfig == null) {
            return ProfilePreviewResult.Rejected(
                ProfilePreviewError.UnsupportedPersonalWallpaper
            )
        }

        val backupProfile = document.profile
        val selection = backupProfile.selection
        val baseline = when (val read = settings.profileSnapshotForBackup()) {
            is ProfileStorageRead.Ready -> read.snapshot
            is ProfileStorageRead.Unavailable -> return ProfilePreviewResult.Rejected(
                ProfilePreviewError.BackupFormat(read.problem.toBackupFailure())
            )
        }
        val baselineSelection = settings.personalWallpaperSelection
        val target = ProfileSnapshot(
            schemaVersion = ProfileSchema.CURRENT_VERSION,
            wallpaperId = backupProfile.wallpaperId,
            motionEnabled = backupProfile.motionEnabled,
            selectionMode = when (selection) {
                BackupAppSelection.All -> SelectionMode.ALL
                is BackupAppSelection.Selected -> SelectionMode.SELECTED
            },
            selectedPackages = when (selection) {
                BackupAppSelection.All -> emptySet()
                is BackupAppSelection.Selected -> selection.packages.toSet()
            },
            order = backupProfile.order.toList(),
            nickname = backupProfile.nickname,
            // Backup P3 never transfers room name or 2.1-only hidden metadata.
            roomName = baseline.roomName,
        )
        val profileErrors = ProfileValidator.validate(target)
        if (profileErrors.isNotEmpty()) {
            return ProfilePreviewResult.Rejected(
                ProfilePreviewError.InvalidProfile(profileErrors)
            )
        }
        val personalWallpaperPreview = backupProfile.personalWallpaper?.let { encoded ->
            val config = personalWallpaperConfig ?: return ProfilePreviewResult.Rejected(
                ProfilePreviewError.UnsupportedPersonalWallpaper
            )
            val prepared = config.controller.prepareRestorePreview(
                owner = config.owner,
                imageId = config.imageId,
                encodedBackupBytes = encoded,
                decoder = config.decoder,
            )
            when (prepared) {
                is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult.Rejected ->
                    return ProfilePreviewResult.Rejected(
                        ProfilePreviewError.PersonalWallpaper(prepared.failure)
                    )
                is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperPreviewResult.Ready ->
                    prepared.preview
            }
        }
        val diff = diffProfiles(baseline, target).copy(
            personalWallpaperIncluded = personalWallpaperPreview != null,
        )
        val missingSelected = if (target.selectionMode == SelectionMode.SELECTED) {
            target.selectedPackages.filterNot { it in installedPackages }.sorted()
        } else {
            emptyList()
        }
        val missingOrder = target.order.filterNot { it in installedPackages }
        val missingPackages = (missingSelected + missingOrder).distinct().sorted()
        return ProfilePreviewResult.Ready(
            ProfileImportPreview(
                sourceVersionName = document.sourceVersionName,
                sourceVersionCode = document.sourceVersionCode,
                exportedAt = document.exportedAt,
                baseline = baseline,
                target = target,
                diff = diff,
                missingPackages = missingPackages,
                missingSelectedPackages = missingSelected,
                missingOrderPackages = missingOrder,
                personalWallpaperPreview = personalWallpaperPreview,
                personalWallpaperBaselineSelection = baselineSelection,
            )
        )
    }

    /**
     * Applies a previously shown preview after explicit confirmation.
     *
     * Re-checks that the local profile still equals the preview baseline before
     * delegating to [Settings.importProfile]. Stale previews and no-op previews
     * perform no writes; a validation or storage failure leaves the previous
     * profile and all unrelated preferences untouched.
     */
    fun applyImport(
        preview: ProfileImportPreview,
        settings: Settings,
        personalWallpaperConfig: PersonalWallpaperBackupConfig? = null,
        localConfirmation: PhysicalOwnerConfirmation? = null,
    ): ProfileImportApplyResult {
        val current = when (val read = settings.profileSnapshotForBackup()) {
            is ProfileStorageRead.Ready -> read.snapshot
            is ProfileStorageRead.Unavailable -> return ProfileImportApplyResult.StorageFailure
        }
        if (current != preview.baseline) {
            return ProfileImportApplyResult.StalePreview(
                expectedProfile = preview.baseline,
                currentProfile = current,
            )
        }
        if (!preview.hasChanges) {
            return ProfileImportApplyResult.NoChanges
        }
        val personalPreview = preview.personalWallpaperPreview
        if (personalPreview == null) {
            return when (
                val result = settings.importProfileIfUnchanged(
                    expectedBaseline = preview.baseline,
                    snapshot = preview.target,
                )
            ) {
                ProfileConditionalImportResult.Success ->
                    ProfileImportApplyResult.Applied(preview.target)
                is ProfileConditionalImportResult.Rejected ->
                    ProfileImportApplyResult.Rejected(result.errors)
                is ProfileConditionalImportResult.Stale ->
                    ProfileImportApplyResult.StalePreview(
                        expectedProfile = result.expectedProfile,
                        currentProfile = result.currentProfile,
                    )
                ProfileConditionalImportResult.StorageFailure ->
                    ProfileImportApplyResult.StorageFailure
            }
        }
        val config = personalWallpaperConfig
            ?: return ProfileImportApplyResult.PersonalWallpaperRejected(
                PersonalWallpaperFailure.STORAGE_UNAVAILABLE
            )
        if (settings.personalWallpaperSelection != preview.personalWallpaperBaselineSelection) {
            return ProfileImportApplyResult.StalePreview(
                expectedProfile = preview.baseline,
                currentProfile = current,
            )
        }
        if (localConfirmation == null) {
            return ProfileImportApplyResult.PersonalWallpaperRejected(
                PersonalWallpaperFailure.NOT_CONFIRMED
            )
        }
        val confirmed = when (
            val result = config.controller.confirmPhysically(
                personalPreview,
                config.owner,
                localConfirmation,
            )
        ) {
            is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Rejected ->
                return ProfileImportApplyResult.PersonalWallpaperRejected(result.failure)
            is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperConfirmationResult.Confirmed ->
                result.confirmed
        }
        var commitResult: PersonalWallpaperProfileCommitResult? = null
        var selectionChanged = false
        val committer = PersonalWallpaperSelectionCommitter { _, expectedCurrent, next ->
            if (expectedCurrent != preview.personalWallpaperBaselineSelection) {
                selectionChanged = true
                false
            } else {
                val result = settings.commitProfileAndPersonalWallpaperSelectionIfUnchanged(
                    expectedBaseline = preview.baseline,
                    snapshot = preview.target,
                    expectedSelection = preview.personalWallpaperBaselineSelection,
                    nextSelection = next,
                )
                commitResult = result
                result is PersonalWallpaperProfileCommitResult.Success
            }
        }
        return when (val saved = config.controller.saveConfirmed(config.owner, confirmed, committer)) {
            is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult.Saved -> {
                if (commitResult is PersonalWallpaperProfileCommitResult.Success) {
                    ProfileImportApplyResult.Applied(preview.target)
                } else {
                    ProfileImportApplyResult.StorageFailure
                }
            }
            is io.github.davidrotner.masach.data.personalwallpaper.PersonalWallpaperSaveResult.Rejected -> {
                when (val commit = commitResult) {
                    is PersonalWallpaperProfileCommitResult.Rejected ->
                        ProfileImportApplyResult.Rejected(commit.errors)
                    is PersonalWallpaperProfileCommitResult.Stale ->
                        ProfileImportApplyResult.StalePreview(
                            expectedProfile = preview.baseline,
                            currentProfile = commit.currentProfile,
                        )
                    PersonalWallpaperProfileCommitResult.StorageFailure ->
                        ProfileImportApplyResult.StorageFailure
                    PersonalWallpaperProfileCommitResult.Success,
                    null -> if (selectionChanged && saved.failure == PersonalWallpaperFailure.PROFILE_COMMIT_FAILED) {
                        val currentProfile = when (val read = settings.profileSnapshotForBackup()) {
                            is ProfileStorageRead.Ready -> read.snapshot
                            else -> preview.baseline
                        }
                        ProfileImportApplyResult.StalePreview(
                            expectedProfile = preview.baseline,
                            currentProfile = currentProfile,
                        )
                    } else if (saved.failure == PersonalWallpaperFailure.PROFILE_COMMIT_FAILED) {
                        ProfileImportApplyResult.StorageFailure
                    } else {
                        ProfileImportApplyResult.PersonalWallpaperRejected(saved.failure)
                    }
                }
            }
        }
    }

    private fun ProfileStorageProblem.toBackupFailure(): BackupFailure = when (this) {
        ProfileStorageProblem.MALFORMED -> BackupFailure.INVALID_FORMAT
        ProfileStorageProblem.UNSUPPORTED_SCHEMA -> BackupFailure.UNSUPPORTED_SCHEMA_VERSION
        ProfileStorageProblem.UNKNOWN_FIELDS -> BackupFailure.INVALID_FIELD
    }

    private fun ProfileSnapshot.toBackupProfile(
        personalWallpaper: ByteArray? = null,
    ): BackupProfile = BackupProfile(
        wallpaperId = wallpaperId,
        motionEnabled = motionEnabled,
        nickname = nickname,
        selection = when (selectionMode) {
            SelectionMode.ALL -> BackupAppSelection.All
            SelectionMode.SELECTED -> BackupAppSelection.Selected(selectedPackages.toSet())
        },
        order = order.toList(),
        personalWallpaper = personalWallpaper,
    )

    private fun validateDocument(document: BackupDocument): BackupFormatException? = try {
        // Reuse the codec's strict allowlist validator without persisting bytes.
        BackupPayloadCodec.encode(document)
        null
    } catch (e: BackupFormatException) {
        e
    }

    private fun diffProfiles(
        before: ProfileSnapshot,
        after: ProfileSnapshot,
    ): ProfileDiff = ProfileDiff(
        wallpaper = fieldChange(before.wallpaperId, after.wallpaperId),
        motionEnabled = fieldChange(before.motionEnabled, after.motionEnabled),
        nickname = fieldChange(before.nickname, after.nickname),
        selection = selectionDiff(before, after),
        order = orderDiff(before.order, after.order),
    )

    private fun <T> fieldChange(before: T, after: T): ProfileFieldChange<T>? =
        if (before == after) null else ProfileFieldChange(before, after)

    private fun selectionDiff(
        before: ProfileSnapshot,
        after: ProfileSnapshot,
    ): ProfileSelectionDiff {
        val beforePackages = if (before.selectionMode == SelectionMode.SELECTED) {
            before.selectedPackages
        } else {
            emptySet()
        }
        val afterPackages = if (after.selectionMode == SelectionMode.SELECTED) {
            after.selectedPackages
        } else {
            emptySet()
        }
        return ProfileSelectionDiff(
            beforeMode = before.selectionMode,
            afterMode = after.selectionMode,
            addedPackages = (afterPackages - beforePackages).sorted(),
            removedPackages = (beforePackages - afterPackages).sorted(),
        )
    }

    private fun orderDiff(before: List<String>, after: List<String>): ProfileOrderDiff {
        val beforeSet = before.toSet()
        val afterSet = after.toSet()
        val commonBefore = before.filter { it in afterSet }
        val commonAfter = after.filter { it in beforeSet }
        return ProfileOrderDiff(
            before = before,
            after = after,
            added = after.filter { it !in beforeSet },
            removed = before.filter { it !in afterSet },
            reordered = commonBefore != commonAfter,
        )
    }
}
