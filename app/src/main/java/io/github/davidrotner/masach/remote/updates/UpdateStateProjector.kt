package io.github.davidrotner.masach.remote.updates

import io.github.davidrotner.masach.update.engine.UpdateCheckStatus
import io.github.davidrotner.masach.update.engine.UpdateDownloadState
import io.github.davidrotner.masach.update.engine.UpdateEngineError
import io.github.davidrotner.masach.update.engine.UpdateInstallState
import io.github.davidrotner.masach.update.engine.UpdateMode
import io.github.davidrotner.masach.update.engine.UpdateState
import io.github.davidrotner.masach.update.install.InstallFailure
import io.github.davidrotner.masach.update.install.InstallStartRejection
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import java.time.Instant

/** Bound device/room identity for the TV-side owner-phone update bridge. */
data class RemoteUpdateIdentity(
    val deviceId: String,
    val roomId: String,
    val channel: ContractChannel,
    val gitRevision: String? = null,
) {
    init {
        require(io.github.davidrotner.masach.remote.commands.CommandContract.isOpaqueId(deviceId)) {
            "deviceId must be an opaque id"
        }
        require(io.github.davidrotner.masach.remote.commands.CommandContract.isOpaqueId(roomId)) {
            "roomId must be an opaque id"
        }
        require(UpdateContractRules.isValidChannel(channel)) { "channel" }
        require(UpdateContractRules.isValidGitRevision(gitRevision)) { "gitRevision" }
    }

    override fun toString(): String =
        "RemoteUpdateIdentity(deviceId=$deviceId, roomId=$roomId, channel=${channel.wire}, " +
            "gitRevision=$gitRevision)"
}

sealed interface UpdateStateProjection {
    data class Available(val state: ContractUpdateState) : UpdateStateProjection
    data class Unavailable(val reason: UpdateStateUnavailableReason) : UpdateStateProjection
}

enum class UpdateStateUnavailableReason {
    NOT_INITIALIZED,
    INSTALLED_VERSION_UNAVAILABLE,
}

/**
 * Pure-JVM projector from the existing engine [UpdateState] to the closed
 * contract [ContractUpdateState].
 *
 * Truthfulness rules:
 * - No state is produced until the engine initialized and observed a valid
 *   installed SemVer/versionCode; nothing is invented for a stale/offline TV.
 * - `lastCheck.succeeded`/`UP_TO_DATE` only comes from the engine's verified
 *   check state; failures map to a typed error and never claim success.
 * - Missing trust anchor strips available/download update details (fail closed)
 *   and maps the engine failure to `not_supported`.
 * - Install/verification `verified` is emitted only when the engine reports a
 *   post-install confirmation AND the live observed installed version code
 *   matches the confirmed target with a supported installed identity. Otherwise
 *   the status stays unverified/awaiting_report or failed.
 * - Timestamps/revisions are derived from state transitions observed with the
 *   supplied clock; revision increments only when projected content changes.
 */
class UpdateStateProjector(
    private val identity: RemoteUpdateIdentity,
) {
    private var lastStateFingerprint: String? = null
    private var lastRevision: Long = 0L
    private var lastUpdatedAt: Instant? = null

    private var lastEngineMode: UpdateMode? = null
    private var modeUpdatedAt: Instant? = null

    private var lastCheckStatus: UpdateCheckStatus? = null
    private var lastCheckErrorKey: String? = null
    private var checkStartedAt: Instant? = null
    private var checkSucceededAt: Instant? = null
    private var checkFailedAt: Instant? = null

    private var lastDownloadKey: String? = null
    private var downloadStartedAt: Instant? = null
    private var downloadCompletedAt: Instant? = null

    private var lastInstallKey: String? = null
    private var installTargetCode: Int? = null
    private var installTargetName: String? = null
    private var installApprovedAt: Instant? = null
    private var installOpenedAt: Instant? = null
    private var installVerifiedAt: Instant? = null

    @Synchronized
    fun project(state: UpdateState, now: Instant): UpdateStateProjection {
        if (!state.initialized) {
            return UpdateStateProjection.Unavailable(UpdateStateUnavailableReason.NOT_INITIALIZED)
        }
        val installedCodeLong = state.installedVersionCode
        val installedName = state.installedVersionName
        if (installedCodeLong == null ||
            installedCodeLong !in UpdateContractRules.MIN_VERSION_CODE.toLong()..
                UpdateContractRules.MAX_VERSION_CODE.toLong() ||
            installedName == null ||
            !UpdateContractRules.isValidVersionName(installedName)
        ) {
            return UpdateStateProjection.Unavailable(
                UpdateStateUnavailableReason.INSTALLED_VERSION_UNAVAILABLE,
            )
        }
        val installedCode = installedCodeLong.toInt()
        val nowS = now
        val trusted = state.trustAnchorConfigured

        if (lastEngineMode != state.mode || modeUpdatedAt == null) {
            lastEngineMode = state.mode
            modeUpdatedAt = nowS
        }
        val autoUpdate = ContractAutoUpdate(
            mode = state.mode.toContractMode(),
            updatedAt = modeUpdatedAt ?: nowS,
        )

        val lastCheck = projectLastCheck(state, nowS)
        val installed = ContractInstalledVersion(
            versionName = installedName,
            versionCode = installedCode,
            channel = identity.channel,
            gitRevision = identity.gitRevision,
        )
        val available = if (trusted) projectAvailable(state, installedCode) else null
        val download = projectDownload(state, trusted, available, nowS)
        val approvalAvailable = trusted &&
            state.installState == UpdateInstallState.Idle &&
            state.availableUpdate != null &&
            state.downloadState is UpdateDownloadState.Completed &&
            available != null &&
            state.availableUpdate!!.versionCode == available.versionCode &&
            state.availableUpdate!!.versionName == available.versionName &&
            (state.downloadState as UpdateDownloadState.Completed).versionCode == available.versionCode &&
            (state.downloadState as UpdateDownloadState.Completed).versionName == available.versionName
        val installAndVerification = projectInstall(
            state = state,
            installedCode = installedCode,
            available = available,
            approvalAvailable = approvalAvailable,
            now = nowS,
        )

        val draft = ContractUpdateState(
            revision = 0L,
            updatedAt = Instant.EPOCH,
            installed = installed,
            autoUpdate = autoUpdate,
            lastCheck = lastCheck,
            availableUpdate = available,
            download = download,
            install = installAndVerification.install,
            verification = installAndVerification.verification,
        )
        val fingerprint = fingerprint(draft)
        if (fingerprint != lastStateFingerprint) {
            val nextRevision = if (lastStateFingerprint == null) 0L else lastRevision + 1L
            lastStateFingerprint = fingerprint
            lastRevision = nextRevision
            lastUpdatedAt = nowS
        }
        val updatedAt = lastUpdatedAt ?: nowS
        return UpdateStateProjection.Available(
            draft.copy(
                revision = lastRevision,
                updatedAt = updatedAt,
            ),
        )
    }

    private fun projectLastCheck(state: UpdateState, now: Instant): ContractLastCheck {
        val errorCode = when (state.checkStatus) {
            UpdateCheckStatus.NEVER_CHECKED ->
                state.lastError?.let(::mapEngineError)

            UpdateCheckStatus.NEEDS_CHECK ->
                state.lastError?.let(::mapEngineError) ?: ContractUpdateErrorCode.VERIFICATION_FAILED

            UpdateCheckStatus.CHECKING -> null
            UpdateCheckStatus.UP_TO_DATE,
            UpdateCheckStatus.UPDATE_AVAILABLE,
            -> null

            UpdateCheckStatus.FAILED ->
                mapEngineError(state.lastError ?: UpdateEngineError.UnexpectedFailure)
        }
        val projectedStatus = when (state.checkStatus) {
            UpdateCheckStatus.CHECKING -> ContractCheckStatus.IN_PROGRESS
            UpdateCheckStatus.UP_TO_DATE, UpdateCheckStatus.UPDATE_AVAILABLE ->
                ContractCheckStatus.SUCCEEDED

            UpdateCheckStatus.FAILED, UpdateCheckStatus.NEEDS_CHECK ->
                ContractCheckStatus.FAILED

            UpdateCheckStatus.NEVER_CHECKED ->
                if (errorCode == null) ContractCheckStatus.NEVER else ContractCheckStatus.FAILED
        }
        val errorKey = errorCode?.wire
        if (lastCheckStatus != state.checkStatus || lastCheckErrorKey != errorKey) {
            lastCheckStatus = state.checkStatus
            lastCheckErrorKey = errorKey
            when (projectedStatus) {
                ContractCheckStatus.IN_PROGRESS -> checkStartedAt = now
                ContractCheckStatus.SUCCEEDED -> checkSucceededAt = now
                ContractCheckStatus.FAILED -> checkFailedAt = now
                ContractCheckStatus.NEVER -> Unit
            }
        }
        val checkedAt = when (projectedStatus) {
            ContractCheckStatus.NEVER -> null
            ContractCheckStatus.IN_PROGRESS -> checkStartedAt
            ContractCheckStatus.SUCCEEDED -> {
                val fromEngine = state.lastSuccessfulCheckAtEpochSeconds?.let(::instantFromEpoch)
                fromEngine ?: checkSucceededAt
            }
            ContractCheckStatus.FAILED -> checkFailedAt
        }
        return ContractLastCheck(
            status = projectedStatus,
            checkedAt = checkedAt,
            errorCode = errorCode,
        )
    }

    private fun projectAvailable(
        state: UpdateState,
        installedCode: Int,
    ): ContractAvailableUpdate? {
        val update = state.availableUpdate ?: return null
        if (!UpdateContractRules.isValidStableVersionName(update.versionName)) return null
        if (update.versionName.length > 64) return null
        if (update.versionCode !in UpdateContractRules.MIN_VERSION_CODE..UpdateContractRules.MAX_VERSION_CODE) {
            return null
        }
        if (update.versionCode <= installedCode) return null
        if (update.sizeBytes !in UpdateContractRules.MIN_BYTES..UpdateContractRules.MAX_UPDATE_BYTES) {
            return null
        }
        val releaseTag = "tv-v${update.versionName}"
        if (!UpdateContractRules.isValidReleaseTag(releaseTag)) return null
        return ContractAvailableUpdate(
            versionName = update.versionName,
            versionCode = update.versionCode,
            channel = ContractChannel.STABLE,
            sizeBytes = update.sizeBytes,
            releaseTag = releaseTag,
        )
    }

    private fun projectDownload(
        state: UpdateState,
        trusted: Boolean,
        available: ContractAvailableUpdate?,
        now: Instant,
    ): ContractDownload {
        if (!trusted) {
            if (lastDownloadKey != "none") {
                lastDownloadKey = "none"
                downloadStartedAt = null
                downloadCompletedAt = null
            }
            return emptyDownload()
        }
        val raw = state.downloadState
        val key = when (raw) {
            UpdateDownloadState.None -> "none"
            is UpdateDownloadState.InProgress -> "inprogress:${raw.versionName}:${raw.versionCode}"
            is UpdateDownloadState.Completed ->
                "completed:${raw.versionName}:${raw.versionCode}:${raw.sizeBytes}:${raw.sha256}"

            is UpdateDownloadState.Failed -> "failed:${raw.versionName}:${raw.error}"
            is UpdateDownloadState.Cancelled -> "cancelled:${raw.versionName}"
        }
        if (key != lastDownloadKey) {
            lastDownloadKey = key
            when (raw) {
                UpdateDownloadState.None -> {
                    downloadStartedAt = null
                    downloadCompletedAt = null
                }
                is UpdateDownloadState.InProgress -> {
                    downloadStartedAt = now
                    downloadCompletedAt = null
                }
                is UpdateDownloadState.Completed -> {
                    downloadCompletedAt = now
                    if (downloadStartedAt == null) downloadStartedAt = now
                }
                is UpdateDownloadState.Failed,
                is UpdateDownloadState.Cancelled,
                -> {
                    downloadCompletedAt = now
                }
            }
        }
        return when (raw) {
            UpdateDownloadState.None -> emptyDownload()
            is UpdateDownloadState.InProgress -> {
                val total = raw.totalBytes.takeIf {
                    it in UpdateContractRules.MIN_BYTES..UpdateContractRules.MAX_UPDATE_BYTES
                }
                val bytes = raw.bytesDownloaded.coerceIn(0L, UpdateContractRules.MAX_UPDATE_BYTES)
                val boundedBytes = if (total != null) bytes.coerceAtMost(total) else bytes
                ContractDownload(
                    status = ContractDownloadStatus.DOWNLOADING,
                    bytesDownloaded = boundedBytes,
                    totalBytes = total,
                    verifiedSha256 = null,
                    startedAt = downloadStartedAt ?: now,
                    completedAt = null,
                    errorCode = null,
                )
            }
            is UpdateDownloadState.Completed -> {
                val sizeValid = raw.sizeBytes in UpdateContractRules.MIN_BYTES..UpdateContractRules.MAX_UPDATE_BYTES
                val shaValid = UpdateContractRules.isValidSha256(raw.sha256)
                if (sizeValid && shaValid) {
                    val completedAt = downloadCompletedAt ?: now
                    ContractDownload(
                        status = ContractDownloadStatus.READY,
                        bytesDownloaded = raw.sizeBytes,
                        totalBytes = raw.sizeBytes,
                        verifiedSha256 = raw.sha256,
                        startedAt = downloadStartedAt ?: completedAt,
                        completedAt = completedAt,
                        errorCode = null,
                    )
                } else {
                    ContractDownload(
                        status = ContractDownloadStatus.FAILED,
                        bytesDownloaded = 0L,
                        totalBytes = null,
                        verifiedSha256 = null,
                        startedAt = downloadStartedAt,
                        completedAt = downloadCompletedAt ?: now,
                        errorCode = ContractUpdateErrorCode.VERIFICATION_FAILED,
                    )
                }
            }
            is UpdateDownloadState.Failed -> {
                val total = available?.takeIf { it.versionName == raw.versionName }?.sizeBytes
                ContractDownload(
                    status = ContractDownloadStatus.FAILED,
                    bytesDownloaded = 0L,
                    totalBytes = total,
                    verifiedSha256 = null,
                    startedAt = downloadStartedAt,
                    completedAt = downloadCompletedAt ?: now,
                    errorCode = mapEngineError(raw.error),
                )
            }
            is UpdateDownloadState.Cancelled -> {
                val total = available?.takeIf { it.versionName == raw.versionName }?.sizeBytes
                ContractDownload(
                    status = ContractDownloadStatus.CANCELLED,
                    bytesDownloaded = 0L,
                    totalBytes = total,
                    verifiedSha256 = null,
                    startedAt = downloadStartedAt,
                    completedAt = downloadCompletedAt ?: now,
                    errorCode = ContractUpdateErrorCode.CANCELLED,
                )
            }
        }
    }

    private fun projectInstall(
        state: UpdateState,
        installedCode: Int,
        available: ContractAvailableUpdate?,
        approvalAvailable: Boolean,
        now: Instant,
    ): InstallAndVerification {
        val raw = state.installState
        val key = when (raw) {
            UpdateInstallState.Idle ->
                if (approvalAvailable) "approval:${available!!.versionCode}" else "idle"

            is UpdateInstallState.AwaitingSystemConfirmation ->
                "awaiting:${raw.requestId}:${raw.versionCode}:${raw.versionName}"

            is UpdateInstallState.Confirmed ->
                "confirmed:${raw.versionCode}:${raw.versionName}"

            is UpdateInstallState.Failed ->
                "failed:${raw.versionName}:${raw.error}"
        }
        if (key != lastInstallKey) {
            val previousInstallKey = lastInstallKey
            lastInstallKey = key
            when (raw) {
                UpdateInstallState.Idle -> {
                    installApprovedAt = null
                    installOpenedAt = null
                    installVerifiedAt = null
                    if (approvalAvailable && available != null) {
                        installTargetCode = available.versionCode
                        installTargetName = available.versionName
                    } else {
                        installTargetCode = null
                        installTargetName = null
                    }
                }
                is UpdateInstallState.AwaitingSystemConfirmation -> {
                    val sameTarget = previousInstallKey?.startsWith("awaiting:") == true &&
                        installTargetCode == raw.versionCode &&
                        installTargetName == raw.versionName
                    if (!sameTarget) {
                        installTargetCode = raw.versionCode
                        installTargetName = raw.versionName
                        installApprovedAt = now
                        installOpenedAt = now
                    } else {
                        if (installApprovedAt == null) installApprovedAt = now
                        if (installOpenedAt == null) installOpenedAt = now
                    }
                    installVerifiedAt = null
                }
                is UpdateInstallState.Confirmed -> {
                    val validTargetCode = raw.versionCode.takeIf {
                        it in UpdateContractRules.MIN_VERSION_CODE.toLong()..
                            UpdateContractRules.MAX_VERSION_CODE.toLong()
                    }?.toInt()
                    val sameTarget = previousInstallKey?.startsWith("awaiting:") == true &&
                        validTargetCode != null &&
                        installTargetCode == validTargetCode &&
                        installTargetName == raw.versionName
                    if (!sameTarget) {
                        installTargetCode = validTargetCode
                        installTargetName = raw.versionName
                        installApprovedAt = now
                        installOpenedAt = now
                    }
                    if (installApprovedAt == null) installApprovedAt = now
                    if (installOpenedAt == null) installOpenedAt = now
                    installVerifiedAt = null
                }
                is UpdateInstallState.Failed -> {
                    if (raw.versionName != null &&
                        installTargetName != null &&
                        installTargetName != raw.versionName
                    ) {
                        installTargetCode = null
                        installTargetName = null
                        installApprovedAt = null
                        installOpenedAt = null
                    }
                    installVerifiedAt = null
                }
            }
        }

        return when (raw) {
            UpdateInstallState.Idle -> {
                if (approvalAvailable && available != null) {
                    InstallAndVerification(
                        install = ContractInstall(
                            status = ContractInstallStatus.APPROVAL_AVAILABLE,
                            requestedVersionCode = available.versionCode,
                            approvedAt = null,
                            installerOpenedAt = null,
                            verifiedVersionCode = null,
                            verifiedAt = null,
                            errorCode = null,
                        ),
                        verification = ContractVerification(
                            status = ContractVerificationStatus.UNVERIFIED,
                            expectedVersionCode = available.versionCode,
                            reportedVersionCode = installedCode,
                            verifiedAt = null,
                        ),
                    )
                } else {
                    InstallAndVerification(
                        install = ContractInstall(
                            status = ContractInstallStatus.IDLE,
                            requestedVersionCode = null,
                            approvedAt = null,
                            installerOpenedAt = null,
                            verifiedVersionCode = null,
                            verifiedAt = null,
                            errorCode = null,
                        ),
                        verification = ContractVerification(
                            status = ContractVerificationStatus.UNVERIFIED,
                            expectedVersionCode = available?.versionCode,
                            reportedVersionCode = installedCode,
                            verifiedAt = null,
                        ),
                    )
                }
            }

            is UpdateInstallState.AwaitingSystemConfirmation -> {
                val validCode = raw.versionCode.takeIf { UpdateContractRules.isValidVersionCode(it) }
                if (validCode == null) {
                    return failedInstall(
                        requestedVersionCode = null,
                        approvedAt = installApprovedAt,
                        installerOpenedAt = installOpenedAt,
                        errorCode = ContractUpdateErrorCode.VERIFICATION_FAILED,
                        installedCode = installedCode,
                        expectedVersionCode = null,
                    )
                }
                val approved = installApprovedAt ?: now
                val opened = installOpenedAt ?: now
                val status = if (installedCode >= validCode) {
                    ContractInstallStatus.INSTALLED_UNVERIFIED
                } else {
                    ContractInstallStatus.INSTALLING
                }
                InstallAndVerification(
                    install = ContractInstall(
                        status = status,
                        requestedVersionCode = validCode,
                        approvedAt = approved,
                        installerOpenedAt = opened,
                        verifiedVersionCode = null,
                        verifiedAt = null,
                        errorCode = null,
                    ),
                    verification = ContractVerification(
                        status = ContractVerificationStatus.AWAITING_REPORT,
                        expectedVersionCode = validCode,
                        reportedVersionCode = installedCode,
                        verifiedAt = null,
                    ),
                )
            }

            is UpdateInstallState.Confirmed -> {
                val confirmedCode = raw.versionCode.takeIf {
                    it in UpdateContractRules.MIN_VERSION_CODE.toLong()..
                        UpdateContractRules.MAX_VERSION_CODE.toLong()
                }?.toInt()
                val observedMatches = confirmedCode != null &&
                    installedCode == confirmedCode &&
                    state.installedVersionCode == raw.versionCode &&
                    state.installedIdentitySupported
                if (!observedMatches) {
                    installVerifiedAt = null
                    return failedInstall(
                        requestedVersionCode = confirmedCode,
                        approvedAt = installApprovedAt,
                        installerOpenedAt = installOpenedAt,
                        errorCode = ContractUpdateErrorCode.VERIFICATION_FAILED,
                        installedCode = installedCode,
                        expectedVersionCode = confirmedCode,
                    )
                }
                val code = confirmedCode!!
                val approved = installApprovedAt ?: now
                val opened = installOpenedAt ?: approved
                val verified = installVerifiedAt ?: now.also { installVerifiedAt = it }
                InstallAndVerification(
                    install = ContractInstall(
                        status = ContractInstallStatus.VERIFIED,
                        requestedVersionCode = code,
                        approvedAt = approved,
                        installerOpenedAt = opened,
                        verifiedVersionCode = code,
                        verifiedAt = verified,
                        errorCode = null,
                    ),
                    verification = ContractVerification(
                        status = ContractVerificationStatus.VERIFIED,
                        expectedVersionCode = code,
                        reportedVersionCode = installedCode,
                        verifiedAt = verified,
                    ),
                )
            }

            is UpdateInstallState.Failed -> {
                val knownTarget = installTargetCode?.takeIf {
                    UpdateContractRules.isValidVersionCode(it) &&
                        (raw.versionName == null || installTargetName == raw.versionName)
                } ?: available?.takeIf { it.versionName == raw.versionName }?.versionCode
                failedInstall(
                    requestedVersionCode = knownTarget,
                    approvedAt = if (knownTarget != null) installApprovedAt else null,
                    installerOpenedAt = if (knownTarget != null) installOpenedAt else null,
                    errorCode = mapEngineError(raw.error),
                    installedCode = installedCode,
                    expectedVersionCode = knownTarget,
                )
            }
        }
    }

    private fun failedInstall(
        requestedVersionCode: Int?,
        approvedAt: Instant?,
        installerOpenedAt: Instant?,
        errorCode: ContractUpdateErrorCode,
        installedCode: Int,
        expectedVersionCode: Int?,
    ): InstallAndVerification {
        installVerifiedAt = null
        return InstallAndVerification(
            install = ContractInstall(
                status = ContractInstallStatus.FAILED,
                requestedVersionCode = requestedVersionCode,
                approvedAt = approvedAt,
                installerOpenedAt = installerOpenedAt,
                verifiedVersionCode = null,
                verifiedAt = null,
                errorCode = errorCode,
            ),
            verification = ContractVerification(
                status = ContractVerificationStatus.UNVERIFIED,
                expectedVersionCode = expectedVersionCode,
                reportedVersionCode = installedCode,
                verifiedAt = null,
            ),
        )
    }

    private fun emptyDownload(): ContractDownload = ContractDownload(
        status = ContractDownloadStatus.NONE,
        bytesDownloaded = 0L,
        totalBytes = null,
        verifiedSha256 = null,
        startedAt = null,
        completedAt = null,
        errorCode = null,
    )

    private fun fingerprint(state: ContractUpdateState): String = buildString(512) {
        append(state.schemaVersion).append('|')
        append(state.installPolicy).append('|')
        append(state.installed.versionName).append('|')
        append(state.installed.versionCode).append('|')
        append(state.installed.channel.wire).append('|')
        append(state.installed.gitRevision).append('|')
        append(state.autoUpdate.mode.wire).append('|')
        append(state.autoUpdate.updatedAt).append('|')
        append(state.lastCheck.status.wire).append('|')
        append(state.lastCheck.checkedAt).append('|')
        append(state.lastCheck.errorCode?.wire).append('|')
        val available = state.availableUpdate
        append(available?.versionName).append('|')
        append(available?.versionCode).append('|')
        append(available?.channel?.wire).append('|')
        append(available?.sizeBytes).append('|')
        append(available?.releaseTag).append('|')
        append(state.download.status.wire).append('|')
        append(state.download.bytesDownloaded).append('|')
        append(state.download.totalBytes).append('|')
        append(state.download.verifiedSha256).append('|')
        append(state.download.startedAt).append('|')
        append(state.download.completedAt).append('|')
        append(state.download.errorCode?.wire).append('|')
        append(state.install.status.wire).append('|')
        append(state.install.approvalPolicy).append('|')
        append(state.install.requestedVersionCode).append('|')
        append(state.install.approvedAt).append('|')
        append(state.install.installerOpenedAt).append('|')
        append(state.install.verifiedVersionCode).append('|')
        append(state.install.verifiedAt).append('|')
        append(state.install.errorCode?.wire).append('|')
        append(state.verification.status.wire).append('|')
        append(state.verification.expectedVersionCode).append('|')
        append(state.verification.reportedVersionCode).append('|')
        append(state.verification.verifiedAt)
    }

    private fun instantFromEpoch(epochSeconds: Long): Instant? = try {
        Instant.ofEpochSecond(epochSeconds)
    } catch (_: RuntimeException) {
        null
    }

    private data class InstallAndVerification(
        val install: ContractInstall,
        val verification: ContractVerification,
    )
}

internal fun UpdateMode.toContractMode(): ContractAutoUpdateMode = when (this) {
    UpdateMode.MANUAL -> ContractAutoUpdateMode.MANUAL
    UpdateMode.CHECK_AND_NOTIFY -> ContractAutoUpdateMode.CHECK_NOTIFY
    UpdateMode.AUTO_DOWNLOAD -> ContractAutoUpdateMode.CHECK_AUTO_DOWNLOAD
}

internal fun mapEngineError(error: UpdateEngineError): ContractUpdateErrorCode = when (error) {
    UpdateEngineError.MissingTrustAnchor -> ContractUpdateErrorCode.NOT_SUPPORTED
    is UpdateEngineError.UnsupportedDeviceApi -> ContractUpdateErrorCode.NOT_SUPPORTED
    is UpdateEngineError.InstalledIdentityRejected -> ContractUpdateErrorCode.VERIFICATION_FAILED
    UpdateEngineError.InstalledArtifactUnavailable -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.Offline ->
        if (error.timeout) ContractUpdateErrorCode.VERIFICATION_TIMEOUT
        else ContractUpdateErrorCode.NETWORK_UNAVAILABLE

    is UpdateEngineError.Http -> ContractUpdateErrorCode.SERVER_ERROR
    is UpdateEngineError.InvalidRedirect -> ContractUpdateErrorCode.SERVER_ERROR
    UpdateEngineError.TooManyRedirects -> ContractUpdateErrorCode.SERVER_ERROR
    is UpdateEngineError.ResponseTooLarge -> ContractUpdateErrorCode.SERVER_ERROR
    UpdateEngineError.MalformedReleaseList -> ContractUpdateErrorCode.SERVER_ERROR
    is UpdateEngineError.NoStableTvRelease -> ContractUpdateErrorCode.SERVER_ERROR
    is UpdateEngineError.VerificationRejected -> mapRejectionReason(error.reason)
    is UpdateEngineError.ReleaseTagMismatch -> ContractUpdateErrorCode.VERIFICATION_FAILED
    UpdateEngineError.InvalidMetadata -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.InsufficientSpace -> ContractUpdateErrorCode.NO_SPACE
    is UpdateEngineError.SizeMismatch -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.Sha256Mismatch -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.ApkRejected -> ContractUpdateErrorCode.VERIFICATION_FAILED
    UpdateEngineError.ArtifactRejected -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.Storage -> ContractUpdateErrorCode.NO_SPACE
    is UpdateEngineError.InstallStartRejected -> when (error.reason) {
        InstallStartRejection.NOT_MAIN_THREAD,
        InstallStartRejection.NOT_PRODUCTION_APP,
        InstallStartRejection.NOT_FOREGROUND,
        InstallStartRejection.INSTALL_PERMISSION_REQUIRED,
        InstallStartRejection.UNSUPPORTED_DEVICE_API,
        -> ContractUpdateErrorCode.NOT_SUPPORTED

        InstallStartRejection.INSTALL_IN_PROGRESS,
        InstallStartRejection.EXECUTOR_UNAVAILABLE,
        -> ContractUpdateErrorCode.VERIFICATION_FAILED
    }
    is UpdateEngineError.InstallVerificationRejected -> ContractUpdateErrorCode.VERIFICATION_FAILED
    is UpdateEngineError.InstallFailed -> when (error.failure) {
        InstallFailure.CANCELLED -> ContractUpdateErrorCode.CANCELLED
        InstallFailure.STORAGE -> ContractUpdateErrorCode.NO_SPACE
        InstallFailure.PERMISSION_OR_BLOCKED -> ContractUpdateErrorCode.NOT_SUPPORTED
        InstallFailure.TIMEOUT -> ContractUpdateErrorCode.VERIFICATION_TIMEOUT
        else -> ContractUpdateErrorCode.VERIFICATION_FAILED
    }
    is UpdateEngineError.InstalledVersionNotConfirmed -> ContractUpdateErrorCode.VERIFICATION_FAILED
    UpdateEngineError.Cancelled -> ContractUpdateErrorCode.CANCELLED
    UpdateEngineError.UnexpectedFailure -> ContractUpdateErrorCode.SERVER_ERROR
}

private fun mapRejectionReason(reason: UpdateRejectionReason): ContractUpdateErrorCode = when (reason) {
    UpdateRejectionReason.MISSING_TRUST_ANCHOR -> ContractUpdateErrorCode.NOT_SUPPORTED
    UpdateRejectionReason.UNSUPPORTED_CHANNEL -> ContractUpdateErrorCode.WRONG_CHANNEL
    UpdateRejectionReason.VERSION_NOT_NEWER -> ContractUpdateErrorCode.VERSION_NOT_HIGHER
    UpdateRejectionReason.DEVICE_API_TOO_LOW,
    UpdateRejectionReason.INVALID_MIN_API,
    -> ContractUpdateErrorCode.NOT_SUPPORTED

    UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
    UpdateRejectionReason.INVALID_SIGNATURE,
    UpdateRejectionReason.KEY_ID_MISMATCH,
    -> ContractUpdateErrorCode.SIGNATURE_MISMATCH

    UpdateRejectionReason.EXPIRED -> ContractUpdateErrorCode.VERIFICATION_FAILED
    UpdateRejectionReason.METADATA_SIZE_INVALID,
    UpdateRejectionReason.MALFORMED_METADATA,
    UpdateRejectionReason.UNSUPPORTED_SCHEMA,
    UpdateRejectionReason.UNSUPPORTED_PRODUCT,
    UpdateRejectionReason.UNSUPPORTED_PACKAGE,
    UpdateRejectionReason.UNSUPPORTED_REPOSITORY,
    UpdateRejectionReason.UNSUPPORTED_PROTOCOL,
    UpdateRejectionReason.INVALID_VERSION_CODE,
    UpdateRejectionReason.INVALID_VERSION_NAME,
    UpdateRejectionReason.INVALID_SIZE,
    UpdateRejectionReason.INVALID_SHA256,
    UpdateRejectionReason.INVALID_KEY_ID,
    UpdateRejectionReason.INVALID_URL,
    UpdateRejectionReason.INVALID_EXPIRY,
    UpdateRejectionReason.INSTALLED_VERSION_NAME_MISMATCH,
    UpdateRejectionReason.INSTALLED_ARTIFACT_SHA256_MISMATCH,
    -> ContractUpdateErrorCode.VERIFICATION_FAILED
}
