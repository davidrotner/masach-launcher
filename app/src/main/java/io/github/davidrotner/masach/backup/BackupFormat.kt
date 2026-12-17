package io.github.davidrotner.masach.backup

/**
 * Public, platform-independent constants of the Masach local backup format.
 *
 * The on-disk byte layout is documented in `docs/spec/BACKUP-FORMAT.md`.
 * Changing any value that affects existing files requires a new envelope or
 * schema version and a migration/decoder for the old version.
 */
object BackupFormat {
    /** Outer binary container version. Stored in the authenticated header. */
    const val ENVELOPE_VERSION = 1

    /** Inner payload schema identifier. */
    const val SCHEMA_ID = "masach.backup.profile"

    /** Inner payload schema version. */
    const val SCHEMA_VERSION = 1

    /** Current PBKDF2-HMAC-SHA256 work factor used for new exports. */
    const val PBKDF2_ITERATIONS = 210_000

    /** Bounded accepted work factors for decoding. */
    const val MIN_PBKDF2_ITERATIONS = 100_000
    const val MAX_PBKDF2_ITERATIONS = 1_000_000

    /** Optional personal wallpaper image bound (matches the SPEC image limit). */
    const val MAX_PERSONAL_WALLPAPER_BYTES = 25 * 1024 * 1024

    const val MAX_SELECTED_PACKAGES = 512
    const val MAX_ORDER_ENTRIES = 512
    const val MAX_PACKAGE_NAME_BYTES = 255
    const val MAX_NICKNAME_CODE_POINTS = 32
    const val MAX_WALLPAPER_ID_LENGTH = 64
    const val MAX_VERSION_NAME_LENGTH = 64
    const val MAX_SOURCE_VERSION_CODE = 2_100_000_000
    const val MAX_PASSWORD_UTF8_BYTES = 1024

    /** Hard upper bound for an entire encrypted backup file. */
    const val MAX_FILE_BYTES = 27 * 1024 * 1024
}
