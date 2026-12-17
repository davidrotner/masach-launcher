package io.github.davidrotner.masach.update.install

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.content.pm.SigningInfo
import java.io.File
import java.security.MessageDigest

private data class SignerFacts(
    val certificatesSha256: List<String>,
    val hasMultipleSigners: Boolean,
)

private fun extractSignerFacts(
    signingInfo: SigningInfo?,
    legacySignatures: Array<Signature>?,
): SignerFacts {
    if (signingInfo != null) {
        val current = signingInfo.apkContentsSigners ?: emptyArray()
        return SignerFacts(
            certificatesSha256 = current.map { sha256Hex(it.toByteArray()) },
            hasMultipleSigners = signingInfo.hasMultipleSigners() || current.size > 1,
        )
    }
    val legacy = legacySignatures ?: emptyArray()
    return SignerFacts(
        certificatesSha256 = legacy.map { sha256Hex(it.toByteArray()) },
        hasMultipleSigners = legacy.size > 1,
    )
}

private fun sha256Hex(bytes: ByteArray): String = try {
    MessageDigest.getInstance("SHA-256").digest(bytes).toLowerHex()
} catch (_: Exception) {
    ""
}

@Suppress("DEPRECATION")
private val ARCHIVE_INFO_FLAGS =
    PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_SIGNATURES

/**
 * Reads the downloaded APK archive with Android's package parser on API 28-34.
 * Any parser/signature failure is reported as malformed so the gate rejects it.
 */
class AndroidApkArchiveInspector(
    context: Context,
) : ApkArchiveInspector {
    private val packageManager: PackageManager = context.applicationContext.packageManager

    @Suppress("DEPRECATION")
    override fun inspect(apkFile: File): ApkArchiveSnapshot {
        val info: PackageInfo = try {
            packageManager.getPackageArchiveInfo(apkFile.absolutePath, ARCHIVE_INFO_FLAGS)
        } catch (_: RuntimeException) {
            null
        } ?: return ApkArchiveSnapshot(malformed = true)

        val applicationInfo = info.applicationInfo
            ?: return ApkArchiveSnapshot(malformed = true)
        val signers = extractSignerFacts(info.signingInfo, info.signatures)
        return ApkArchiveSnapshot(
            packageName = info.packageName,
            versionCode = info.longVersionCode,
            versionName = info.versionName,
            minSdk = applicationInfo.minSdkVersion,
            signerCertificatesSha256 = signers.certificatesSha256,
            hasMultipleSigners = signers.hasMultipleSigners,
            malformed = false,
        )
    }
}

/**
 * Reads the installed production app identity from PackageManager. Debug builds
 * and malformed identities fail closed in [UpdateInstallValidator].
 */
class AndroidInstalledAppInspector(
    context: Context,
) {
    private val appContext: Context = context.applicationContext

    @Suppress("DEPRECATION")
    fun inspect(): InstalledAppIdentity {
        if (appContext.packageName != UpdateInstallPolicy.PRODUCTION_PACKAGE) {
            return InstalledAppIdentity(
                packageName = appContext.packageName,
                versionCode = 0L,
                versionName = null,
                signerCertificatesSha256 = emptyList(),
                hasMultipleSigners = false,
                malformed = false,
            )
        }
        val info: PackageInfo = try {
            appContext.packageManager.getPackageInfo(
                UpdateInstallPolicy.PRODUCTION_PACKAGE,
                ARCHIVE_INFO_FLAGS,
            )
        } catch (_: PackageManager.NameNotFoundException) {
            return malformedInstalledIdentity()
        } catch (_: RuntimeException) {
            return malformedInstalledIdentity()
        }
        val signers = extractSignerFacts(info.signingInfo, info.signatures)
        return InstalledAppIdentity(
            packageName = info.packageName,
            versionCode = info.longVersionCode,
            versionName = info.versionName,
            signerCertificatesSha256 = signers.certificatesSha256,
            hasMultipleSigners = signers.hasMultipleSigners,
            malformed = false,
        )
    }

    private fun malformedInstalledIdentity(): InstalledAppIdentity =
        InstalledAppIdentity(
            packageName = UpdateInstallPolicy.PRODUCTION_PACKAGE,
            versionCode = 0L,
            versionName = null,
            signerCertificatesSha256 = emptyList(),
            hasMultipleSigners = false,
            malformed = true,
        )
}
