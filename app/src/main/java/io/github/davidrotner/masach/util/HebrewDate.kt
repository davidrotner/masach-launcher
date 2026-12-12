package io.github.davidrotner.masach.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clock and Hebrew-calendar date.
 *
 * The reference renders "יום שלישי, כ״ו בטבת תשפ״ה", i.e. the Hebrew calendar
 * with Hebrew letter numerals. android.icu (API 24+) can do that; if a firmware
 * lacks the data we fall back to the Gregorian date in Hebrew, never to English.
 */
object HebrewDate {

    private const val PATTERN = "EEEE, d בMMMM y"

    private val hebrewLocale = runCatching {
        android.icu.util.ULocale.forLanguageTag("he-IL-u-ca-hebrew-nu-hebr")
    }.getOrNull()

    fun time(date: Date = Date()): String =
        SimpleDateFormat("HH:mm", Locale.US).format(date)

    fun date(date: Date = Date()): String {
        hebrewLocale?.let { locale ->
            runCatching {
                android.icu.text.SimpleDateFormat(PATTERN, locale).format(date)
            }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return runCatching {
            SimpleDateFormat(PATTERN, Locale("he", "IL")).format(date)
        }.getOrDefault("")
    }
}
