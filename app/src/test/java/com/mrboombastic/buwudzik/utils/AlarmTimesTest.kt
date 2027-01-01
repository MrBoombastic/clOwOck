package com.mrboombastic.buwudzik.utils

import com.mrboombastic.buwudzik.device.Alarm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset

/** When a one-time alarm counts as passed, and when an alarm rings next. */
class AlarmTimesTest {
    private fun at(d: Int, h: Int, m: Int) = LocalDateTime.of(2026, 12, d, h, m).toEpochSecond(ZoneOffset.UTC)
    private val now = at(27, 18, 54)
    private fun alarm(on: Boolean, days: Int, date: Long, skip: Long = 0) = Alarm(0, on, 7, 0, days, false, date = date, skip = skip)

    @Test fun passed() = assertTrue(AlarmTimes.passed(alarm(false, 0, at(27, 16, 55)), now))
    @Test fun offButStillAhead() = assertFalse(AlarmTimes.passed(alarm(false, 0, at(30, 2, 10)), now))
    @Test fun onIsNeverPassed() = assertFalse(AlarmTimes.passed(alarm(true, 0, at(27, 16, 55)), now))
    @Test fun noDateStored() = assertFalse(AlarmTimes.passed(alarm(false, 0, 0), now))
    @Test fun repeatingIsNeverPassed() = assertFalse(AlarmTimes.passed(alarm(false, 0x7f, at(1, 7, 0)), now))

    @Test fun offRingsNever() = assertNull(AlarmTimes.next(alarm(false, 0x7f, 0), now))
    @Test fun onceWithoutDateRingsTomorrow() = assertEquals(at(28, 7, 0), AlarmTimes.next(alarm(true, 0, 0), now))
    @Test fun datedRingsOnItsDate() = assertEquals(at(30, 7, 0), AlarmTimes.next(alarm(true, 0, at(30, 7, 0)), now))
    @Test fun skippedDayIsJumped() {
        // 28 Dec 2026 is a Monday (bit 0); everyday alarm skipping it rings on the 29th.
        assertEquals(at(29, 7, 0), AlarmTimes.next(alarm(true, 0x7f, 0, skip = at(28, 7, 0)), now))
    }
    @Test fun countdown() {
        assertEquals("14:05", AlarmTimes.countdown(14 * 60 + 5L))
        assertEquals("1:14:05", AlarmTimes.countdown(3600 + 14 * 60 + 5L))
    }
}
