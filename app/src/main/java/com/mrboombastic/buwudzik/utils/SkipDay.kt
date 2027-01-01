package com.mrboombastic.buwudzik.utils

import com.mrboombastic.buwudzik.device.Alarm
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * "Skip tomorrow's alarms" on the home screen: every alarm of one day stays silent, the day after all is as before.
 * A repeating alarm stays on and gets the clock's own "skip next"; a one-time alarm is switched off and
 * remembered in [off] ("id" to the time it would ring), so undo switches only those on again. Timers are left alone.
 */
class SkipDay private constructor(
    val day: LocalDate,
    val isToday: Boolean,
    /** Will ring that day, with the time (the clock's local seconds). */
    val rings: List<Pair<Alarm, Long>>,
    /** Silent that day because of a skip. */
    val skipped: List<Pair<Alarm, Long>>,
    /** Time of an alarm that rings before the one to skip: the clock keeps one skip and forgets it when that alarm rings. */
    val after: Long?
) {
    val count: Int get() = rings.size + skipped.size
    val on: Boolean get() = rings.isEmpty() && skipped.isNotEmpty()

    companion object {
        /** Until this hour of the night "tomorrow" is the morning that comes. */
        const val NIGHT_ENDS = 4

        fun of(alarms: List<Alarm>, off: Set<Pair<Int, Long>>, now: LocalDateTime, timerId: Int? = null, waits: Boolean = false): SkipDay {
            val today = at(alarms, off, now, now.toLocalDate(), timerId, waits)
            // A skip that is still to come today stays on the line until it has passed, so it can be undone.
            return if (now.hour < NIGHT_ENDS || today.on) today else at(alarms, off, now, now.toLocalDate().plusDays(1), timerId, waits)
        }

        /** [waits]: clock firmware 1.44+ keeps a skip also when the alarm rings before it. */
        fun at(alarms: List<Alarm>, off: Set<Pair<Int, Long>>, now: LocalDateTime, day: LocalDate, timerId: Int? = null, waits: Boolean = false): SkipDay {
            val nowS = now.toEpochSecond(ZoneOffset.UTC)
            val rings = ArrayList<Pair<Alarm, Long>>(); val skipped = ArrayList<Pair<Alarm, Long>>(); var after: Long? = null
            for (a in alarms) {
                if (a.timer || a.id == timerId) continue
                val time = day.atTime(a.hour, a.minute).toEpochSecond(ZoneOffset.UTC)
                if (a.days != 0) {
                    if (!a.enabled || time <= nowS || a.days and (1 shl (day.dayOfWeek.value - 1)) == 0) continue
                    if (a.skip == time) { skipped += a to time; continue }
                    rings += a to time
                    val next = com.mrboombastic.buwudzik.utils.AlarmTimes.nextOnDays(a.hour, a.minute, a.days, nowS)
                    // One skip for each alarm: one that waits for an earlier time must pass first.
                    if (next < time && (!waits || a.skip in nowS until time)) after = maxOf(after ?: 0L, if (waits) a.skip else next)
                } else {
                    // Without a date it rings the next time its hour comes.
                    val at = if (a.date > 0) a.date / 60 * 60 else com.mrboombastic.buwudzik.utils.AlarmTimes.nextRing(a.hour, a.minute, nowS)
                    if (at <= nowS || at / 86_400L != day.toEpochDay()) continue
                    if (a.enabled) rings += a to at else if ((a.id to at) in off) skipped += a to at
                }
            }
            return SkipDay(day, day == now.toLocalDate(), rings, skipped, after)
        }
    }
}
