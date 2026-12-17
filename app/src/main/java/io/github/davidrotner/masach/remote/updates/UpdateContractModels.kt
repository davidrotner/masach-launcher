package io.github.davidrotner.masach.remote.updates

import java.time.Instant

/**
 * Typed model of the closed v1 contract `update.state` message
 * (`contracts/v1/schemas/update.schema.json#/$defs/UpdateState`).
 *
 * These types contain only fields that are present in the contract. Engine
 * internals (release notes, local paths, signed metadata bytes, pending install
 * request ids, URLs, keys) deliberately have no place here and therefore can
 * never leak through the wire encoder.
 */
enum class ContractChannel(val wire: String) {
    STABLE("stable"),
    BETA("beta"),
    DEBUG("debug");

    companion object {
        fun fromWire(value: String): ContractChannel? = entries.firstOrNull { it.wire == value }
    }
}

enum class ContractAutoUpdateMode(val wire: String) {
    MANUAL("manual"),
    CHECK_NOTIFY("check_notify"),
    CHECK_AUTO_DOWNLOAD("check_auto_download");

    companion object {
        fun fromWire(value: String): ContractAutoUpdateMode? = entries.firstOrNull { it.wire == value }
    }
}

enum class ContractCheckStatus(val wire: String) {
    NEVER("never"),
    IN_PROGRESS("in_progress"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
}

enum class ContractUpdateErrorCode(val wire: String) {
    NETWORK_UNAVAILABLE("network_unavailable"),
    NO_SPACE("no_space"),
    VERIFICATION_FAILED("verification_failed"),
    WRONG_CHANNEL("wrong_channel"),
    CANCELLED("cancelled"),
    SERVER_ERROR("server_error"),
    NOT_SUPPORTED("not_supported"),
    SIGNATURE_MISMATCH("signature_mismatch"),
    VERSION_NOT_HIGHER("version_not_higher"),
    VERIFICATION_TIMEOUT("verification_timeout"),
}

enum class ContractDownloadStatus(val wire: String) {
    NONE("none"),
    DOWNLOADING("downloading"),
    VERIFYING("verifying"),
    READY("ready"),
    FAILED("failed"),
    CANCELLED("cancelled"),
}

enum class ContractInstallStatus(val wire: String) {
    IDLE("idle"),
    APPROVAL_AVAILABLE("approval_available"),
    AWAITING_TV_APPROVAL("awaiting_tv_approval"),
    INSTALLING("installing"),
    INSTALLED_UNVERIFIED("installed_unverified"),
    VERIFIED("verified"),
    FAILED("failed"),
}

enum class ContractVerificationStatus(val wire: String) {
    UNVERIFIED("unverified"),
    AWAITING_REPORT("awaiting_report"),
    VERIFIED("verified"),
}

data class ContractInstalledVersion(
    val versionName: String,
    val versionCode: Int,
    val channel: ContractChannel,
    val gitRevision: String?,
) {
    override fun toString(): String =
        "ContractInstalledVersion(versionName=$versionName, versionCode=$versionCode, " +
            "channel=${channel.wire}, gitRevision=$gitRevision)"
}

data class ContractAutoUpdate(
    val mode: ContractAutoUpdateMode,
    val updatedAt: Instant,
) {
    override fun toString(): String =
        "ContractAutoUpdate(mode=${mode.wire}, updatedAt=$updatedAt)"
}

data class ContractLastCheck(
    val status: ContractCheckStatus,
    val checkedAt: Instant?,
    val errorCode: ContractUpdateErrorCode?,
) {
    override fun toString(): String =
        "ContractLastCheck(status=${status.wire}, checkedAt=$checkedAt, " +
            "errorCode=${errorCode?.wire})"
}

data class ContractAvailableUpdate(
    val versionName: String,
    val versionCode: Int,
    val channel: ContractChannel = ContractChannel.STABLE,
    val sizeBytes: Long,
    val releaseTag: String,
) {
    override fun toString(): String =
        "ContractAvailableUpdate(versionName=$versionName, versionCode=$versionCode, " +
            "channel=${channel.wire}, sizeBytes=$sizeBytes, releaseTag=$releaseTag)"
}

data class ContractDownload(
    val status: ContractDownloadStatus,
    val bytesDownloaded: Long,
    val totalBytes: Long?,
    val verifiedSha256: String?,
    val startedAt: Instant?,
    val completedAt: Instant?,
    val errorCode: ContractUpdateErrorCode?,
) {
    override fun toString(): String =
        "ContractDownload(status=${status.wire}, bytesDownloaded=$bytesDownloaded, " +
            "totalBytes=$totalBytes, hasVerifiedSha256=${verifiedSha256 != null}, " +
            "startedAt=$startedAt, completedAt=$completedAt, errorCode=${errorCode?.wire})"
}

data class ContractInstall(
    val status: ContractInstallStatus,
    val approvalPolicy: String = UPDATE_INSTALL_POLICY,
    val requestedVersionCode: Int?,
    val approvedAt: Instant?,
    val installerOpenedAt: Instant?,
    val verifiedVersionCode: Int?,
    val verifiedAt: Instant?,
    val errorCode: ContractUpdateErrorCode?,
) {
    override fun toString(): String =
        "ContractInstall(status=${status.wire}, approvalPolicy=$approvalPolicy, " +
            "requestedVersionCode=$requestedVersionCode, approvedAt=$approvedAt, " +
            "installerOpenedAt=$installerOpenedAt, verifiedVersionCode=$verifiedVersionCode, " +
            "verifiedAt=$verifiedAt, errorCode=${errorCode?.wire})"
}

data class ContractVerification(
    val status: ContractVerificationStatus,
    val expectedVersionCode: Int?,
    val reportedVersionCode: Int?,
    val verifiedAt: Instant?,
) {
    override fun toString(): String =
        "ContractVerification(status=${status.wire}, expectedVersionCode=$expectedVersionCode, " +
            "reportedVersionCode=$reportedVersionCode, verifiedAt=$verifiedAt)"
}

data class ContractUpdateState(
    val schemaVersion: Int = SCHEMA_VERSION,
    val revision: Long,
    val updatedAt: Instant,
    val installPolicy: String = UPDATE_INSTALL_POLICY,
    val installed: ContractInstalledVersion,
    val autoUpdate: ContractAutoUpdate,
    val lastCheck: ContractLastCheck,
    val availableUpdate: ContractAvailableUpdate?,
    val download: ContractDownload,
    val install: ContractInstall,
    val verification: ContractVerification,
) {
    override fun toString(): String =
        "ContractUpdateState(revision=$revision, updatedAt=$updatedAt, installed=$installed, " +
            "autoUpdate=$autoUpdate, lastCheck=$lastCheck, availableUpdate=$availableUpdate, " +
            "download=$download, install=$install, verification=$verification)"

    companion object {
        const val SCHEMA_VERSION = 1
        const val INSTALL_APPROVAL_POLICY = "tv_physical_remote_only"
    }
}

const val UPDATE_INSTALL_POLICY: String = ContractUpdateState.INSTALL_APPROVAL_POLICY
