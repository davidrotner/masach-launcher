package io.github.davidrotner.masach.update.download

import io.github.davidrotner.masach.update.verification.UpdateMetadataVerifier

/**
 * Exact signed metadata bytes and detached RSA signature carried between the
 * network check, the downloader and the installer.
 *
 * The original bytes are never reconstructed or normalized. This type keeps
 * private copies and hands out fresh copies so callers cannot mutate the
 * evidence another stage will verify. It proves nothing by itself: every
 * security boundary re-verifies these bytes against its configured
 * [io.github.davidrotner.masach.update.verification.UpdateTrustAnchor].
 */
class SignedUpdateMetadata(
    metadataBytes: ByteArray,
    signatureBytes: ByteArray,
) {
    private val metadataCopy: ByteArray = metadataBytes.copyOf()
    private val signatureCopy: ByteArray = signatureBytes.copyOf()

    fun metadataBytes(): ByteArray = metadataCopy.copyOf()

    fun signatureBytes(): ByteArray = signatureCopy.copyOf()

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SignedUpdateMetadata) return false
        return metadataCopy.contentEquals(other.metadataCopy) &&
            signatureCopy.contentEquals(other.signatureCopy)
    }

    override fun hashCode(): Int =
        31 * metadataCopy.contentHashCode() + signatureCopy.contentHashCode()

    override fun toString(): String =
        "SignedUpdateMetadata(metadataBytes=${metadataCopy.size}, " +
            "signatureBytes=${signatureCopy.size})"

    companion object {
        /** Upper bounds are the contract's metadata and 8192-bit signature limits. */
        fun isWithinContractShape(signed: SignedUpdateMetadata): Boolean =
            signed.metadataCopy.size in 1..UpdateMetadataVerifier.MAX_METADATA_BYTES &&
                signed.signatureCopy.size in 1..MAX_SIGNATURE_BYTES

        private const val MAX_SIGNATURE_BYTES = 1024
    }
}

/**
 * Real installed application identity used by download/check verification.
 *
 * No zero/placeholder overloads or silent fallbacks are offered: the caller
 * must read the actual installed version code, version name and APK SHA-256.
 */
data class InstalledUpdateIdentity(
    val versionCode: Int,
    val versionName: String,
    /** Lowercase hex SHA-256 of the installed APK. */
    val artifactSha256: String,
) {
    init {
        require(versionCode in 1..UpdateMetadataVerifier.MAX_VERSION_CODE) {
            "Installed versionCode is out of contract range"
        }
        require(parseStableVersionName(versionName) != null) {
            "Installed versionName must be stable SemVer X.Y.Z"
        }
        require(SHA256_LOWER_HEX_REGEX.matches(artifactSha256)) {
            "Installed artifact SHA-256 must be 64 lowercase hex characters"
        }
    }

    private companion object {
        val SHA256_LOWER_HEX_REGEX = Regex("^[0-9a-f]{64}$")
    }
}
