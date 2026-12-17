package io.github.davidrotner.masach.backup.storage

/**
 * Strict validator for user-selected document URIs.
 *
 * Only `content://` URIs returned by the Storage Access Framework are
 * accepted. `file://`, `content://` without an authority, user-info,
 * fragments, control characters and over-long values are rejected before any
 * ContentResolver call.
 */
internal object BackupContentUri {
    private const val PREFIX = "content://"
    private const val MAX_LENGTH = 4096

    fun isValid(raw: String?): Boolean {
        if (raw == null || raw.length !in 1..MAX_LENGTH) return false
        if (!raw.startsWith(PREFIX)) return false
        for (ch in raw) {
            if (ch.isISOControl() || ch.isWhitespace() || ch == '\\' || ch == '#') return false
        }
        val remainder = raw.substring(PREFIX.length)
        if (remainder.isEmpty()) return false
        val authorityEnd = remainder.indexOfAny(charArrayOf('/', '?'))
        val authority = if (authorityEnd >= 0) remainder.substring(0, authorityEnd) else remainder
        if (authority.isEmpty()) return false
        if (authority.any { it == '@' || it == ':' }) return false
        return true
    }
}
