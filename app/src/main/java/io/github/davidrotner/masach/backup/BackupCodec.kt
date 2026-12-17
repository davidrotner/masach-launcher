package io.github.davidrotner.masach.backup

/**
 * Portable encrypted local backup codec (SPEC P3).
 *
 * Use [encrypt] to create an authenticated encrypted file and [decrypt] to
 * validate and restore its allowlisted document. The codec is pure JVM/JCA
 * (available on Android API 28 and 34) and performs no UI, file, or
 * SharedPreferences persistence of its own.
 *
 * Password handling:
 * - passwords are accepted as [CharArray] and are never stored, serialized,
 *   logged, or included in exceptions;
 * - the caller owns the array and should zero it after use;
 * - a wrong password and tampered data both fail closed with
 *   [BackupFailure.AUTHENTICATION_FAILED].
 *
 * Storage adapters remain responsible for controlled-directory IO, atomic
 * replacement, preview/confirmation, and never pairing a device on restore.
 */
object BackupCodec {
    /**
     * Validates [document], encodes the canonical payload, and seals it with
     * PBKDF2-HMAC-SHA256 + AES-256-GCM using fresh random salt and nonce.
     *
     * @throws BackupFormatException on invalid fields, size bounds, or crypto
     * failure. No partial file or password is persisted by this method.
     */
    fun encrypt(document: BackupDocument, password: CharArray): ByteArray {
        val payload = BackupPayloadCodec.encode(document)
        return try {
            BackupContainer.seal(payload, password)
        } finally {
            payload.fill(0)
        }
    }

    /**
     * Verifies the authenticated envelope and returns the validated document.
     *
     * @throws BackupFormatException on bad format/version/schema/size/fields,
     * wrong password, or any tampering. No partial document is returned.
     */
    fun decrypt(file: ByteArray, password: CharArray): BackupDocument {
        val payload = BackupContainer.open(file, password)
        return try {
            BackupPayloadCodec.decode(payload)
        } finally {
            payload.fill(0)
        }
    }
}
