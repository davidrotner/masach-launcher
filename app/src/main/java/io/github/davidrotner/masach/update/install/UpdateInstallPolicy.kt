package io.github.davidrotner.masach.update.install

import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import java.io.File

/**
 * API 28-34 contract for installing a verified R2a update on the production TV app.
 *
 * The install layer never accepts constructed [VerifiedUpdateMetadata] alone:
 * every entry point consumes [SignedUpdateMetadata] bytes, re-verifies them
 * with its configured trust anchor, and never downloads, signs or chooses a
 * trust anchor.
 */
object UpdateInstallPolicy {
    const val PRODUCTION_PACKAGE = "io.github.davidrotner.masach"
    const val PRODUCTION_CERT_SHA256 =
        "c7b6f8496613cbdfc35cbdfb5cfdef54723dc58c3df2cf7ba772ccf3a41d05d2"

    const val MIN_SUPPORTED_API = 28
    const val MAX_SUPPORTED_API = 34
    const val MAX_VERSION_CODE = 2_100_000_000
    const val MAX_APK_BYTES = 64L * 1024L * 1024L

    const val UPDATE_DOWNLOAD_DIR_NAME = "update-downloads"
    const val PRODUCT = "tv"
    const val CHANNEL = "stable"
    const val REPOSITORY = "davidrotner/masach-launcher"
    const val PROTOCOL = "https"

    /** Private, non-backed-up directory where downloaded APKs must reside. */
    fun defaultDownloadsDir(appFilesRoot: File): File =
        File(appFilesRoot, UPDATE_DOWNLOAD_DIR_NAME)

    fun apkFileName(versionName: String): String = "Masach-$versionName.apk"

    const val STAGING_PREFIX = ".masach-install-"
    const val STAGING_SUFFIX = ".apk"
}

/** Structural facts read from a downloaded APK archive by the platform parser. */
data class ApkArchiveSnapshot(
    val packageName: String? = null,
    val versionCode: Long? = null,
    val versionName: String? = null,
    val minSdk: Int? = null,
    /** SHA-256 of each current APK signer certificate (DER), lowercase hex. */
    val signerCertificatesSha256: List<String> = emptyList(),
    val hasMultipleSigners: Boolean = false,
    val malformed: Boolean = false,
)

/** Reads package, version, minSdk and current signer certificates from an APK file. */
fun interface ApkArchiveInspector {
    fun inspect(apkFile: File): ApkArchiveSnapshot
}

/** Identity of the installed production app, including its pinned signer. */
data class InstalledAppIdentity(
    val packageName: String,
    val versionCode: Long,
    val versionName: String? = null,
    /** SHA-256 of each current app signer certificate (DER), lowercase hex. */
    val signerCertificatesSha256: List<String> = emptyList(),
    val hasMultipleSigners: Boolean = false,
    val malformed: Boolean = false,
)

/** Outcome of validating a private downloaded APK against metadata and installed app. */
sealed class InstallValidationResult {
    data class Valid(val apk: ValidatedApk) : InstallValidationResult()
    data class Rejected(val reason: InstallRejection) : InstallValidationResult()
}

/** Result of screening an in-progress download staging file before promotion. */
sealed class StagingArtifactCheck {
    object Accepted : StagingArtifactCheck()
    data class Rejected(val reason: InstallRejection) : StagingArtifactCheck()
}

/**
 * Facts confirmed by the install gate before a system installer session may be
 * opened. [stagingApkFile] is a private owner-only `.apk` copy whose exact
 * bytes were hashed and parsed by the Android archive inspector; installers
 * copy from it and call [close] (or delete it) on every path.
 */
data class ValidatedApk(
    val sourceApkFile: File,
    val stagingApkFile: File,
    val signedMetadata: SignedUpdateMetadata,
    val metadata: VerifiedUpdateMetadata,
    val installedVersionCode: Long,
    val fileSizeBytes: Long,
    val fileSha256: String,
    val apkVersionCode: Long,
    val apkVersionName: String,
    val apkMinSdk: Int,
    val signerCertificateSha256: String,
) : java.io.Closeable {
    override fun close() {
        runCatching { stagingApkFile.delete() }
    }
}

/** Fail-closed reasons for refusing to hand a downloaded APK to the installer. */
enum class InstallRejection {
    UNSUPPORTED_DEVICE_API,
    MISSING_TRUST_ANCHOR,
    METADATA_SIGNATURE_INVALID,
    INVALID_METADATA,
    METADATA_EXPIRED,
    INSTALLED_IDENTITY_MALFORMED,
    INSTALLED_PACKAGE_MISMATCH,
    INSTALLED_MULTIPLE_SIGNERS,
    INSTALLED_UNSIGNED_OR_MISSING_SIGNER,
    INSTALLED_UNEXPECTED_SIGNER,
    DEVICE_API_TOO_LOW,
    VERSION_NOT_NEWER,
    APK_NOT_PRIVATE,
    APK_NOT_REGULAR_FILE,
    APK_READ_FAILED,
    APK_SIZE_OUT_OF_RANGE,
    APK_SIZE_MISMATCH,
    APK_SHA256_MISMATCH,
    MALFORMED_APK,
    UNSIGNED_APK,
    MULTIPLE_SIGNERS,
    UNEXPECTED_SIGNER,
    APK_PACKAGE_MISMATCH,
    APK_VERSION_CODE_MISMATCH,
    APK_VERSION_NAME_MISMATCH,
    APK_MIN_SDK_MISMATCH,
}
