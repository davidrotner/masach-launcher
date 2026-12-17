package io.github.davidrotner.masach.update.install

import io.github.davidrotner.masach.update.download.SignedUpdateMetadata
import io.github.davidrotner.masach.update.download.UpdateEndpoints
import io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier
import io.github.davidrotner.masach.update.verification.UpdateRejectionReason
import io.github.davidrotner.masach.update.verification.UpdateTrustAnchor
import io.github.davidrotner.masach.update.verification.UpdateVerificationResult
import io.github.davidrotner.masach.update.verification.VerifiedUpdateMetadata
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

internal sealed class SignedMetadataCheck {
    data class Verified(val metadata: VerifiedUpdateMetadata) : SignedMetadataCheck()
    data class Rejected(val reason: InstallRejection) : SignedMetadataCheck()
}

/**
 * Fail-closed R2a gate between a downloaded APK, exact signed metadata bytes
 * and the installed production app.
 *
 * Every call re-verifies the signed bytes against the configured trust anchor
 * with the real installed version code, current time and device API. It then
 * requires the canonical private final basename `Masach-<versionName>.apk`,
 * copies the exact bytes into a private owner-only `.apk` staging file,
 * enforces size and SHA-256 while copying, and runs the archive inspector on
 * that staging file. Rejections delete the staging file.
 *
 * Call [validate] off the main thread because it reads and hashes up to
 * [UpdateInstallPolicy.MAX_APK_BYTES] bytes. A valid result owns its staging
 * file until [ValidatedApk.close] is called.
 */
class UpdateInstallValidator(
    privateDownloadsDir: File,
    trustAnchor: UpdateTrustAnchor?,
    private val archiveInspector: ApkArchiveInspector,
) {
    private val privateRoot: File = privateDownloadsDir
    private val trustAnchorKeyId: String? = trustAnchor?.keyId
    private val verifier = UpdateMetadataVerifier(trustAnchor)

    fun validate(
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
        installed: InstalledAppIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): InstallValidationResult {
        if (deviceApi !in UpdateInstallPolicy.MIN_SUPPORTED_API..UpdateInstallPolicy.MAX_SUPPORTED_API) {
            return rejected(InstallRejection.UNSUPPORTED_DEVICE_API)
        }
        val metadataCheck = verifySignedMetadata(
            signedMetadata = signedMetadata,
            installed = installed,
            deviceApi = deviceApi,
            nowEpochSeconds = nowEpochSeconds,
        )
        if (metadataCheck is SignedMetadataCheck.Rejected) {
            return rejected(metadataCheck.reason)
        }
        val metadata = (metadataCheck as SignedMetadataCheck.Verified).metadata

        if (metadata.minApi > deviceApi) {
            return rejected(InstallRejection.DEVICE_API_TOO_LOW)
        }
        if (metadata.versionCode.toLong() <= installed.versionCode) {
            return rejected(InstallRejection.VERSION_NOT_NEWER)
        }

        val rootPath = resolvePrivateRootPath() ?: return rejected(InstallRejection.APK_NOT_PRIVATE)
        val expectedName = UpdateInstallPolicy.apkFileName(metadata.versionName)
        val expectedPath = rootPath.resolve(expectedName).normalize()
        if (Files.isSymbolicLink(apkFile.toPath())) {
            return rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        val sourcePath = try {
            apkFile.canonicalFile.toPath()
        } catch (_: IOException) {
            return rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        if (sourcePath != expectedPath || !sourcePath.startsWith(rootPath)) {
            return rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        if (apkFile.name != expectedName ||
            !Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)
        ) {
            return rejected(InstallRejection.APK_NOT_REGULAR_FILE)
        }
        val sourceSize = try {
            Files.size(sourcePath)
        } catch (_: IOException) {
            return rejected(InstallRejection.APK_READ_FAILED)
        }
        if (sourceSize <= 0L || sourceSize > UpdateInstallPolicy.MAX_APK_BYTES) {
            return rejected(InstallRejection.APK_SIZE_OUT_OF_RANGE)
        }
        if (sourceSize != metadata.sizeBytes) {
            return rejected(InstallRejection.APK_SIZE_MISMATCH)
        }

        val staging = try {
            createPrivateStagingFile()
        } catch (_: IOException) {
            return rejected(InstallRejection.APK_READ_FAILED)
        }
        var keepStaging = false
        try {
            val copyResult = copyAndVerify(sourcePath.toFile(), staging, metadata)
            if (copyResult != null) return rejected(copyResult)

            val archive = try {
                archiveInspector.inspect(staging)
            } catch (_: Exception) {
                ApkArchiveSnapshot(malformed = true)
            }
            val archiveFailure = validateArchive(
                archive = archive,
                metadata = metadata,
                installed = installed,
                deviceApi = deviceApi,
            )
            if (archiveFailure != null) return rejected(archiveFailure)

            val signer = archive.signerCertificatesSha256.single()
            keepStaging = true
            return InstallValidationResult.Valid(
                ValidatedApk(
                    sourceApkFile = apkFile,
                    stagingApkFile = staging,
                    signedMetadata = signedMetadata,
                    metadata = metadata,
                    installedVersionCode = installed.versionCode,
                    fileSizeBytes = metadata.sizeBytes,
                    fileSha256 = metadata.sha256,
                    apkVersionCode = archive.versionCode!!,
                    apkVersionName = archive.versionName!!,
                    apkMinSdk = archive.minSdk!!,
                    signerCertificateSha256 = signer,
                ),
            )
        } finally {
            if (!keepStaging) {
                runCatching { staging.delete() }
            }
        }
    }

    /**
     * Screens the downloader's private in-progress staging file before atomic
     * promotion to the canonical final name. Requires the exact owner-only
     * `.masach-update-*.staging.apk` basename directly inside the private root,
     * re-verifies signed metadata against actual identity/time/API, checks
     * exact size/SHA-256, and parses/validates the archive on that `.apk`
     * staging file. Does not copy or delete the caller's staging file.
     */
    fun checkDownloadStagingArtifact(
        apkFile: File,
        signedMetadata: SignedUpdateMetadata,
        installed: InstalledAppIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000L,
    ): StagingArtifactCheck {
        if (deviceApi !in UpdateInstallPolicy.MIN_SUPPORTED_API..UpdateInstallPolicy.MAX_SUPPORTED_API) {
            return StagingArtifactCheck.Rejected(InstallRejection.UNSUPPORTED_DEVICE_API)
        }
        val metadataCheck = verifySignedMetadata(
            signedMetadata = signedMetadata,
            installed = installed,
            deviceApi = deviceApi,
            nowEpochSeconds = nowEpochSeconds,
        )
        if (metadataCheck is SignedMetadataCheck.Rejected) {
            return StagingArtifactCheck.Rejected(metadataCheck.reason)
        }
        val metadata = (metadataCheck as SignedMetadataCheck.Verified).metadata
        if (metadata.minApi > deviceApi) {
            return StagingArtifactCheck.Rejected(InstallRejection.DEVICE_API_TOO_LOW)
        }
        if (metadata.versionCode.toLong() <= installed.versionCode) {
            return StagingArtifactCheck.Rejected(InstallRejection.VERSION_NOT_NEWER)
        }

        val rootPath = resolvePrivateRootPath()
            ?: return StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_PRIVATE)
        if (Files.isSymbolicLink(apkFile.toPath())) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        val sourcePath = try {
            apkFile.canonicalFile.toPath()
        } catch (_: IOException) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        val fileName = apkFile.name
        if (sourcePath.parent != rootPath ||
            !fileName.startsWith(UpdateEndpoints.DOWNLOAD_TEMP_PREFIX) ||
            !fileName.endsWith(UpdateEndpoints.DOWNLOAD_TEMP_SUFFIX)
        ) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_PRIVATE)
        }
        if (!Files.isRegularFile(sourcePath, LinkOption.NOFOLLOW_LINKS)) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_NOT_REGULAR_FILE)
        }
        val sourceSize = try {
            Files.size(sourcePath)
        } catch (_: IOException) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_READ_FAILED)
        }
        if (sourceSize <= 0L || sourceSize > UpdateInstallPolicy.MAX_APK_BYTES) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_SIZE_OUT_OF_RANGE)
        }
        if (sourceSize != metadata.sizeBytes) {
            return StagingArtifactCheck.Rejected(InstallRejection.APK_SIZE_MISMATCH)
        }
        when (val hashFailure = verifyExistingFileHash(sourcePath.toFile(), metadata)) {
            null -> Unit
            else -> return StagingArtifactCheck.Rejected(hashFailure)
        }
        val archive = try {
            archiveInspector.inspect(sourcePath.toFile())
        } catch (_: Exception) {
            ApkArchiveSnapshot(malformed = true)
        }
        val archiveFailure = validateArchive(
            archive = archive,
            metadata = metadata,
            installed = installed,
            deviceApi = deviceApi,
        )
        if (archiveFailure != null) {
            return StagingArtifactCheck.Rejected(archiveFailure)
        }
        return StagingArtifactCheck.Accepted
    }

    /**
     * Re-verifies signed metadata against the configured anchor and actual
     * installed identity/time/API. Used by both [validate] and the installer's
     * immediate pre-commit check.
     */
    internal fun verifySignedMetadata(
        signedMetadata: SignedUpdateMetadata,
        installed: InstalledAppIdentity,
        deviceApi: Int,
        nowEpochSeconds: Long,
    ): SignedMetadataCheck {
        if (deviceApi !in UpdateInstallPolicy.MIN_SUPPORTED_API..UpdateInstallPolicy.MAX_SUPPORTED_API) {
            return SignedMetadataCheck.Rejected(InstallRejection.UNSUPPORTED_DEVICE_API)
        }
        if (trustAnchorKeyId == null) {
            return SignedMetadataCheck.Rejected(InstallRejection.MISSING_TRUST_ANCHOR)
        }
        validateInstalledIdentity(installed)?.let {
            return SignedMetadataCheck.Rejected(it)
        }

        val metadataBytes = signedMetadata.metadataBytes()
        val signatureBytes = signedMetadata.signatureBytes()
        val result = verifier.verify(
            metadataBytes = metadataBytes,
            signatureBytes = signatureBytes,
            installedVersionCode = installed.versionCode.toInt(),
            deviceApi = deviceApi,
            nowEpochSeconds = nowEpochSeconds,
        )
        return when (result) {
            is UpdateVerificationResult.Verified ->
                SignedMetadataCheck.Verified(result.metadata)

            is UpdateVerificationResult.Rejected ->
                SignedMetadataCheck.Rejected(mapVerificationReason(result.reason))
        }
    }

    private fun validateInstalledIdentity(installed: InstalledAppIdentity): InstallRejection? {
        if (installed.malformed) {
            return InstallRejection.INSTALLED_IDENTITY_MALFORMED
        }
        if (installed.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE) {
            return InstallRejection.INSTALLED_PACKAGE_MISMATCH
        }
        if (installed.versionCode !in 1L..UpdateInstallPolicy.MAX_VERSION_CODE.toLong()) {
            return InstallRejection.INSTALLED_IDENTITY_MALFORMED
        }
        if (installed.hasMultipleSigners || installed.signerCertificatesSha256.size > 1) {
            return InstallRejection.INSTALLED_MULTIPLE_SIGNERS
        }
        if (installed.signerCertificatesSha256.isEmpty()) {
            return InstallRejection.INSTALLED_UNSIGNED_OR_MISSING_SIGNER
        }
        val installedSigner = installed.signerCertificatesSha256.single()
        if (!isLowerHexSha256(installedSigner) ||
            installedSigner != UpdateInstallPolicy.PRODUCTION_CERT_SHA256
        ) {
            return InstallRejection.INSTALLED_UNEXPECTED_SIGNER
        }
        return null
    }

    private fun mapVerificationReason(reason: UpdateRejectionReason): InstallRejection = when (reason) {
        UpdateRejectionReason.MISSING_TRUST_ANCHOR -> InstallRejection.MISSING_TRUST_ANCHOR
        UpdateRejectionReason.INVALID_SIGNATURE,
        UpdateRejectionReason.INVALID_SIGNATURE_LENGTH,
        -> InstallRejection.METADATA_SIGNATURE_INVALID
        UpdateRejectionReason.EXPIRED -> InstallRejection.METADATA_EXPIRED
        UpdateRejectionReason.DEVICE_API_TOO_LOW -> InstallRejection.DEVICE_API_TOO_LOW
        UpdateRejectionReason.VERSION_NOT_NEWER -> InstallRejection.VERSION_NOT_NEWER
        else -> InstallRejection.INVALID_METADATA
    }

    private fun validateArchive(
        archive: ApkArchiveSnapshot,
        metadata: VerifiedUpdateMetadata,
        installed: InstalledAppIdentity,
        deviceApi: Int,
    ): InstallRejection? {
        if (archive.malformed) {
            return InstallRejection.MALFORMED_APK
        }
        if (archive.hasMultipleSigners || archive.signerCertificatesSha256.size > 1) {
            return InstallRejection.MULTIPLE_SIGNERS
        }
        if (archive.signerCertificatesSha256.isEmpty()) {
            return InstallRejection.UNSIGNED_APK
        }
        val signer = archive.signerCertificatesSha256.single()
        if (!isLowerHexSha256(signer)) {
            return InstallRejection.MALFORMED_APK
        }
        val installedSigner = installed.signerCertificatesSha256.single()
        if (signer != UpdateInstallPolicy.PRODUCTION_CERT_SHA256 ||
            signer != installedSigner
        ) {
            return InstallRejection.UNEXPECTED_SIGNER
        }

        val apkPackage = archive.packageName
        val apkVersionCode = archive.versionCode
        val apkVersionName = archive.versionName
        val apkMinSdk = archive.minSdk
        if (
            apkPackage.isNullOrEmpty() || apkVersionCode == null || apkVersionCode <= 0L ||
            apkVersionName.isNullOrEmpty() || apkMinSdk == null || apkMinSdk <= 0
        ) {
            return InstallRejection.MALFORMED_APK
        }
        if (apkPackage != UpdateInstallPolicy.PRODUCTION_PACKAGE ||
            apkPackage != metadata.packageName
        ) {
            return InstallRejection.APK_PACKAGE_MISMATCH
        }
        if (apkVersionCode != metadata.versionCode.toLong()) {
            return InstallRejection.APK_VERSION_CODE_MISMATCH
        }
        if (apkVersionCode <= installed.versionCode) {
            return InstallRejection.VERSION_NOT_NEWER
        }
        if (apkVersionName != metadata.versionName) {
            return InstallRejection.APK_VERSION_NAME_MISMATCH
        }
        if (apkMinSdk != metadata.minApi) {
            return InstallRejection.APK_MIN_SDK_MISMATCH
        }
        if (apkMinSdk > deviceApi) {
            return InstallRejection.DEVICE_API_TOO_LOW
        }
        return null
    }

    private fun resolvePrivateRootPath() = try {
        if (!privateRoot.isDirectory || Files.isSymbolicLink(privateRoot.toPath())) {
            null
        } else {
            privateRoot.canonicalFile.toPath()
        }
    } catch (_: IOException) {
        null
    }

    private fun createPrivateStagingFile(): File {
        val file = File.createTempFile(
            UpdateInstallPolicy.STAGING_PREFIX,
            UpdateInstallPolicy.STAGING_SUFFIX,
            privateRoot,
        )
        val secured = file.setExecutable(false, false) &&
            file.setReadable(false, false) &&
            file.setWritable(false, false) &&
            file.setReadable(true, true) &&
            file.setWritable(true, true)
        if (!secured || Files.isSymbolicLink(file.toPath())) {
            runCatching { file.delete() }
            throw IOException("Unable to create private staging file")
        }
        return file
    }

    private fun verifyExistingFileHash(
        file: File,
        metadata: VerifiedUpdateMetadata,
    ): InstallRejection? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileInputStream(file).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    total += count.toLong()
                    if (total > metadata.sizeBytes || total > UpdateInstallPolicy.MAX_APK_BYTES) {
                        return InstallRejection.APK_SIZE_MISMATCH
                    }
                    digest.update(buffer, 0, count)
                }
            }
            if (total != metadata.sizeBytes) {
                InstallRejection.APK_SIZE_MISMATCH
            } else if (digest.digest().toLowerHex() != metadata.sha256) {
                InstallRejection.APK_SHA256_MISMATCH
            } else {
                null
            }
        } catch (_: IOException) {
            InstallRejection.APK_READ_FAILED
        } catch (_: java.security.GeneralSecurityException) {
            InstallRejection.APK_READ_FAILED
        }
    }

    private fun copyAndVerify(
        source: File,
        staging: File,
        metadata: VerifiedUpdateMetadata,
    ): InstallRejection? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            FileInputStream(source).use { input ->
                FileOutputStream(staging).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count.toLong()
                        if (total > metadata.sizeBytes || total > UpdateInstallPolicy.MAX_APK_BYTES) {
                            return InstallRejection.APK_SIZE_MISMATCH
                        }
                        output.write(buffer, 0, count)
                        digest.update(buffer, 0, count)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            if (total != metadata.sizeBytes || staging.length() != metadata.sizeBytes) {
                return InstallRejection.APK_SIZE_MISMATCH
            }
            val sha256 = digest.digest().toLowerHex()
            if (sha256 != metadata.sha256) {
                return InstallRejection.APK_SHA256_MISMATCH
            }
            null
        } catch (_: IOException) {
            InstallRejection.APK_READ_FAILED
        } catch (_: java.security.GeneralSecurityException) {
            InstallRejection.APK_READ_FAILED
        }
    }

    private fun rejected(reason: InstallRejection): InstallValidationResult = InstallValidationResult.Rejected(reason)
}

internal fun ByteArray.toLowerHex(): String {
    val chars = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xFF
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
    }
    return String(chars)
}

internal fun isLowerHexSha256(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

private const val HEX_DIGITS = "0123456789abcdef"
