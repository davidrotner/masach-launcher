package io.github.davidrotner.masach.backup

/**
 * Stable failure categories exposed by the backup codec.
 *
 * Wrong password and tampered ciphertext intentionally share
 * [AUTHENTICATION_FAILED] so the codec does not act as a decryption oracle.
 */
enum class BackupFailure {
    /** A profile/metadata field violates the format rules. */
    INVALID_FIELD,

    /** A size bound was exceeded or a declared length does not match the input. */
    UNSUPPORTED_SIZE,

    /** Malformed header/payload structure, invalid UTF-8, or trailing data. */
    INVALID_FORMAT,

    /** Outer envelope version is not supported. */
    UNSUPPORTED_FORMAT_VERSION,

    /** KDF or cipher identifier is unknown. */
    UNSUPPORTED_ALGORITHM,

    /** Authenticated decryption failed (wrong password or tampered data). */
    AUTHENTICATION_FAILED,

    /** Decrypted payload schema identifier is unknown. */
    UNKNOWN_SCHEMA,

    /** Decrypted payload schema version is not supported. */
    UNSUPPORTED_SCHEMA_VERSION,

    /** Required JCA primitive is unavailable or failed unexpectedly. */
    CRYPTO_UNAVAILABLE,
}

/**
 * Fail-closed exception for every rejected backup operation.
 *
 * Messages never contain passwords, plaintext profile fields, or key material.
 */
class BackupFormatException(
    val failure: BackupFailure,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)
