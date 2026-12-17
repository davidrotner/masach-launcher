package io.github.davidrotner.masach.update.verification

/** Immutable metadata returned only after the detached signature was verified. */
data class VerifiedUpdateMetadata(
    val schema: Int,
    val product: String,
    val packageName: String,
    val channel: String,
    val versionCode: Int,
    val versionName: String,
    val minApi: Int,
    val sizeBytes: Long,
    val sha256: String,
    val expiresAt: String,
    val repository: String,
    val protocol: String,
    val url: String,
    val keyId: String,
)

sealed class UpdateVerificationResult {
    data class Verified(val metadata: VerifiedUpdateMetadata) : UpdateVerificationResult()
    data class Rejected(val reason: UpdateRejectionReason) : UpdateVerificationResult()
}

/**
 * Result of [UpdateMetadataVerifier.checkLatestRelease].
 *
 * [Newer] and [Current] both carry fully verified metadata (signature, all
 * contract fields, expiry, API and identity checks). [Rejected] never carries
 * partial metadata.
 */
sealed class UpdateLatestReleaseResult {
    data class Newer(val metadata: VerifiedUpdateMetadata) : UpdateLatestReleaseResult()
    data class Current(val metadata: VerifiedUpdateMetadata) : UpdateLatestReleaseResult()
    data class Rejected(val reason: UpdateRejectionReason) : UpdateLatestReleaseResult()
}

enum class UpdateRejectionReason {
    MISSING_TRUST_ANCHOR,
    METADATA_SIZE_INVALID,
    INVALID_SIGNATURE_LENGTH,
    INVALID_SIGNATURE,
    MALFORMED_METADATA,
    UNSUPPORTED_SCHEMA,
    UNSUPPORTED_PRODUCT,
    UNSUPPORTED_PACKAGE,
    UNSUPPORTED_CHANNEL,
    UNSUPPORTED_REPOSITORY,
    UNSUPPORTED_PROTOCOL,
    INVALID_VERSION_CODE,
    VERSION_NOT_NEWER,
    INVALID_VERSION_NAME,
    INVALID_MIN_API,
    DEVICE_API_TOO_LOW,
    INVALID_SIZE,
    INVALID_SHA256,
    INVALID_KEY_ID,
    KEY_ID_MISMATCH,
    INVALID_URL,
    INVALID_EXPIRY,
    EXPIRED,
    INSTALLED_VERSION_NAME_MISMATCH,
    INSTALLED_ARTIFACT_SHA256_MISMATCH,
}
