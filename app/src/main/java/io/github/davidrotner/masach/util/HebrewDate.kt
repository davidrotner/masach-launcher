package io.github.davidrotner.masach.util

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

object HebrewDate {
    private const val MAX_NICKNAME_CHARS = 32
    private val calendar = DateTimeFormatter.ofPattern("EEEE, dd/MM/yyyy", Locale("he", "IL"))
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.US)

    fun now(time: LocalDateTime = LocalDateTime.now()) = clock.format(time) to calendar.format(time)

    fun greeting(hour: Int, nickname: String? = null): String {
        val salutation = when (hour) {
            in 5..11 -> "בוקר טוב"
            in 12..16 -> "צהריים טובים"
            in 17..21 -> "ערב טוב"
            else -> "לילה טוב"
        }
        val name = cleanNickname(nickname)
        return if (name.isEmpty()) salutation else "$salutation $name"
    }

    /** Trims, drops control characters, and keeps up to 32 code points without splitting surrogate pairs. */
    internal fun cleanNickname(nickname: String?): String {
        val trimmed = nickname.orEmpty().filterNot { it.isISOControl() }.trim()
        if (trimmed.codePointCount(0, trimmed.length) <= MAX_NICKNAME_CHARS) return trimmed
        val end = trimmed.offsetByCodePoints(0, MAX_NICKNAME_CHARS)
        return trimmed.substring(0, end).trimEnd()
    }
}
