package io.github.davidrotner.masach.backup

import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.BadPaddingException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Binary envelope and cryptography for the backup codec.
 *
 * Wire format (big-endian), documented in docs/spec/BACKUP-FORMAT.md:
 * magic[8] + envelopeVersion[1] + kdfId[1] + cipherId[1] +
 * iterations[u32] + saltLength[1] + salt[16] + nonceLength[1] + nonce[12] +
 * ciphertextLength[u32, includes GCM tag] + ciphertext || tag[16].
 *
 * The entire 49-byte header is authenticated as AES-GCM AAD.
 */
internal object BackupContainer {
    internal const val HEADER_SIZE = 49
    internal const val SALT_SIZE = 16
    internal const val NONCE_SIZE = 12
    internal const val TAG_SIZE = 16

    private const val KEY_SIZE_BYTES = 32
    private const val TAG_BITS = 128
    private const val KDF_ID = 1
    private const val CIPHER_ID = 1
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KDF_ALGORITHM = "PBKDF2WithHmacSHA256"
    private val MAGIC = byteArrayOf(0x4D, 0x53, 0x43, 0x48, 0x42, 0x41, 0x4B, 0x00)
    private val secureRandom = SecureRandom()

    internal fun seal(payload: ByteArray, password: CharArray): ByteArray {
        validatePassword(password)
        if (payload.isEmpty()) {
            fail(BackupFailure.INVALID_FORMAT, "Backup payload must not be empty")
        }
        val ciphertextLength = payload.size.toLong() + TAG_SIZE.toLong()
        if (HEADER_SIZE.toLong() + ciphertextLength > BackupFormat.MAX_FILE_BYTES.toLong()) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Backup file exceeds size limit")
        }

        val salt = ByteArray(SALT_SIZE).also(secureRandom::nextBytes)
        val nonce = ByteArray(NONCE_SIZE).also(secureRandom::nextBytes)
        val iterations = BackupFormat.PBKDF2_ITERATIONS
        val key = deriveKey(password, salt, iterations)
        try {
            val header = buildHeader(salt, nonce, iterations, ciphertextLength)
            val ciphertext = try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(
                    Cipher.ENCRYPT_MODE,
                    SecretKeySpec(key, "AES"),
                    GCMParameterSpec(TAG_BITS, nonce),
                )
                cipher.updateAAD(header)
                cipher.doFinal(payload)
            } catch (e: GeneralSecurityException) {
                throw BackupFormatException(
                    BackupFailure.CRYPTO_UNAVAILABLE,
                    "Backup encryption unavailable",
                    e,
                )
            }
            if (ciphertext.size.toLong() != ciphertextLength) {
                fail(BackupFailure.CRYPTO_UNAVAILABLE, "Unexpected ciphertext length")
            }
            val file = ByteArray(HEADER_SIZE + ciphertext.size)
            header.copyInto(file, 0)
            ciphertext.copyInto(file, HEADER_SIZE)
            return file
        } finally {
            key.fill(0)
        }
    }

    internal fun open(file: ByteArray, password: CharArray): ByteArray {
        validatePassword(password)
        if (file.size > BackupFormat.MAX_FILE_BYTES) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Backup file exceeds size limit")
        }
        if (file.size < HEADER_SIZE) {
            fail(BackupFailure.INVALID_FORMAT, "Truncated backup header")
        }
        if (!hasMagic(file)) {
            fail(BackupFailure.INVALID_FORMAT, "Invalid backup magic")
        }
        val envelopeVersion = file[8].toInt() and 0xFF
        if (envelopeVersion != BackupFormat.ENVELOPE_VERSION) {
            fail(BackupFailure.UNSUPPORTED_FORMAT_VERSION, "Unsupported backup format version")
        }
        val kdfId = file[9].toInt() and 0xFF
        val cipherId = file[10].toInt() and 0xFF
        if (kdfId != KDF_ID || cipherId != CIPHER_ID) {
            fail(BackupFailure.UNSUPPORTED_ALGORITHM, "Unsupported backup algorithm")
        }

        val iterationsLong = getU32(file, 11)
        if (iterationsLong !in BackupFormat.MIN_PBKDF2_ITERATIONS.toLong()..BackupFormat.MAX_PBKDF2_ITERATIONS.toLong()) {
            fail(BackupFailure.INVALID_FIELD, "KDF iteration count is out of range")
        }
        val iterations = iterationsLong.toInt()

        val saltLength = file[15].toInt() and 0xFF
        if (saltLength != SALT_SIZE) {
            fail(BackupFailure.INVALID_FORMAT, "Invalid salt length")
        }
        val salt = file.copyOfRange(16, 16 + SALT_SIZE)

        val nonceLength = file[32].toInt() and 0xFF
        if (nonceLength != NONCE_SIZE) {
            fail(BackupFailure.INVALID_FORMAT, "Invalid nonce length")
        }
        val nonce = file.copyOfRange(33, 33 + NONCE_SIZE)

        val ciphertextLength = getU32(file, 45)
        if (ciphertextLength < TAG_SIZE.toLong()) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Ciphertext is too short")
        }
        val expectedSize = HEADER_SIZE.toLong() + ciphertextLength
        if (expectedSize > BackupFormat.MAX_FILE_BYTES.toLong()) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Backup file exceeds size limit")
        }
        if (expectedSize != file.size.toLong()) {
            fail(BackupFailure.UNSUPPORTED_SIZE, "Backup file length does not match header")
        }

        val header = file.copyOfRange(0, HEADER_SIZE)
        val key = deriveKey(password, salt, iterations)
        try {
            val cipher = try {
                Cipher.getInstance(TRANSFORMATION).also {
                    it.init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(key, "AES"),
                        GCMParameterSpec(TAG_BITS, nonce),
                    )
                    it.updateAAD(header)
                }
            } catch (e: GeneralSecurityException) {
                throw BackupFormatException(
                    BackupFailure.CRYPTO_UNAVAILABLE,
                    "Backup decryption unavailable",
                    e,
                )
            }
            return try {
                cipher.doFinal(file, HEADER_SIZE, ciphertextLength.toInt())
            } catch (e: AEADBadTagException) {
                throw authenticationFailed(e)
            } catch (e: BadPaddingException) {
                throw authenticationFailed(e)
            } catch (e: GeneralSecurityException) {
                throw BackupFormatException(
                    BackupFailure.CRYPTO_UNAVAILABLE,
                    "Backup decryption failed",
                    e,
                )
            }
        } finally {
            key.fill(0)
        }
    }

    internal fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        validatePassword(password)
        val spec = PBEKeySpec(password, salt, iterations, KEY_SIZE_BYTES * 8)
        try {
            val secret = SecretKeyFactory.getInstance(KDF_ALGORITHM).generateSecret(spec)
            val encoded = secret.encoded
            if (encoded.size != KEY_SIZE_BYTES) {
                fail(BackupFailure.CRYPTO_UNAVAILABLE, "Unexpected key length")
            }
            return encoded
        } catch (e: GeneralSecurityException) {
            throw BackupFormatException(
                BackupFailure.CRYPTO_UNAVAILABLE,
                "Backup key derivation unavailable",
                e,
            )
        } finally {
            spec.clearPassword()
        }
    }

    internal fun validatePassword(password: CharArray) {
        if (password.isEmpty()) {
            fail(BackupFailure.INVALID_FIELD, "Password must not be empty")
        }
        if (!BackupPayloadCodec.isWellFormedUtf16(password)) {
            fail(BackupFailure.INVALID_FIELD, "Password contains invalid Unicode")
        }
        var utf8Bytes = 0L
        var index = 0
        while (index < password.size) {
            val codePoint = Character.codePointAt(password, index, password.size)
            utf8Bytes += when {
                codePoint <= 0x7F -> 1
                codePoint <= 0x7FF -> 2
                codePoint <= 0xFFFF -> 3
                else -> 4
            }
            if (utf8Bytes > BackupFormat.MAX_PASSWORD_UTF8_BYTES) {
                fail(BackupFailure.INVALID_FIELD, "Password is too long")
            }
            index += Character.charCount(codePoint)
        }
    }

    private fun buildHeader(
        salt: ByteArray,
        nonce: ByteArray,
        iterations: Int,
        ciphertextLength: Long,
    ): ByteArray {
        val header = ByteArray(HEADER_SIZE)
        MAGIC.copyInto(header, 0)
        header[8] = BackupFormat.ENVELOPE_VERSION.toByte()
        header[9] = KDF_ID.toByte()
        header[10] = CIPHER_ID.toByte()
        putU32(header, 11, iterations.toLong())
        header[15] = SALT_SIZE.toByte()
        salt.copyInto(header, 16)
        header[32] = NONCE_SIZE.toByte()
        nonce.copyInto(header, 33)
        putU32(header, 45, ciphertextLength)
        return header
    }

    private fun hasMagic(file: ByteArray): Boolean {
        if (file.size < MAGIC.size) return false
        for (index in MAGIC.indices) {
            if (file[index] != MAGIC[index]) return false
        }
        return true
    }

    private fun getU32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    private fun putU32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = ((value ushr 24) and 0xFF).toByte()
        bytes[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        bytes[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        bytes[offset + 3] = (value and 0xFF).toByte()
    }

    private fun authenticationFailed(cause: Throwable): BackupFormatException =
        BackupFormatException(
            BackupFailure.AUTHENTICATION_FAILED,
            "Authentication failed: wrong password or corrupted backup",
            cause,
        )

    private fun fail(failure: BackupFailure, message: String): Nothing =
        throw BackupFormatException(failure, message)
}
