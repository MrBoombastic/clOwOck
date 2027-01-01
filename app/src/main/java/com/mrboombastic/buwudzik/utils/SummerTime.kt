package com.mrboombastic.buwudzik.utils

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** The next changes to summer and winter time, from the phone's own time zone table (no internet). */
object SummerTime {
    /** [date] is the clock's own time at which it changes; [quarters] = quarter hours, + forward. */
    data class Change(val date: LocalDateTime, val quarters: Int) {
        val clockTime: Long get() = date.toEpochSecond(ZoneOffset.UTC)
    }

    fun next(count: Int, zone: ZoneId = ClockZone.zone(), from: Instant = Instant.now()): List<Change> {
        val list = ArrayList<Change>()
        var at = from
        while (list.size < count) {
            val t = zone.rules.nextTransition(at) ?: break
            at = t.instant
            val quarters = t.duration.seconds / 900
            if (quarters != 0L && t.duration.seconds % 900 == 0L && quarters in -12..12) list.add(Change(t.dateTimeBefore, quarters.toInt()))
        }
        return list
    }
}
