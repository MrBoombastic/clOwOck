package com.mrboombastic.buwudzik.utils

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Random

/** The time "Skip next" names must be the one the clock would ring at. */
class NextOnDaysTest {
    @Test fun sameAsTheCalendar() {
        val r = Random(4)
        repeat(20_000) {
            val now = 1_798_761_600L + r.nextInt(86_400 * 400)
            val h = r.nextInt(24); val m = r.nextInt(60); val days = 1 + r.nextInt(127)
            val from = LocalDateTime.ofEpochSecond(now, 0, ZoneOffset.UTC)
            val want = (0L..8L).map { from.toLocalDate().plusDays(it).atTime(h, m) }
                .first { it.isAfter(from) && days and (1 shl (it.dayOfWeek.value - 1)) != 0 }
            assertEquals(want.toEpochSecond(ZoneOffset.UTC), AlarmTimes.nextOnDays(h, m, days, now))
        }
        assertEquals(0L, AlarmTimes.nextOnDays(7, 0, 0, 1_798_761_600L))
    }
}
