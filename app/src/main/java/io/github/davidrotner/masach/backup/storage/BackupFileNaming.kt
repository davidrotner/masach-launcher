package io.github.davidrotner.masach.backup.storage

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Safe, non-identifying default file name and MIME metadata for backup files. */
object BackupFileNaming {
    const val EXTENSION = "msbackup"
    const val MIME_TYPE = "application/x-masach-backup"
    const val FALLBACK_MIME_TYPE = "application/octet-stream"

    private const val MAX_TITLE_LENGTH = 128
    private val TIMESTAMP_FORMAT = DateTimeFormatter
        .ofPattern("yyyyMMdd-HHmmss", Locale.US)
        .withZone(ZoneOffset.UTC)

    fun suggestedName(now: Instant = Instant.now()): String =
        "masach-backup-${TIMESTAMP_FORMAT.format(now)}.$EXTENSION"

    fun sanitizeSuggestedName(raw: String?): String {
        val cleaned = buildString {
            raw.orEmpty().forEach { ch ->
                if (!ch.isISOControl() && ch != '/' && ch != '\\' && length < MAX_TITLE_LENGTH) {
                    append(ch)
                }
            }
        }.trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            "masach-backup.$EXTENSION"
        } else {
            cleaned
        }
    }
}
