package com.mrboombastic.buwudzik.utils

import android.text.format.DateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One way to write dates in the whole app: day and short month in the phone's language, the year only when it is not this year. */
object Dates {
    fun text(d: LocalDate, today: LocalDate = ClockZone.now().toLocalDate(), locale: Locale = Locale.getDefault()): String {
        val skeleton = if (d.year != today.year) "dMMMyyyy" else "dMMM"
        return d.format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale))
    }

    /** Short weekday, day and month: "Wed, 24 Dec". */
    fun withDay(d: LocalDate, today: LocalDate = ClockZone.now().toLocalDate(), locale: Locale = Locale.getDefault()): String {
        val skeleton = if (d.year != today.year) "EEEdMMMyyyy" else "EEEdMMM"
        return d.format(DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale))
    }
}
