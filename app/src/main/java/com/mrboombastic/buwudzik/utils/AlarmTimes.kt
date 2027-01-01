package com.mrboombastic.buwudzik.utils

import com.mrboombastic.buwudzik.device.Alarm

/** Alarm time maths on the clock's local seconds (seconds since 1970 in the clock's own time zone). */
object AlarmTimes {
    /** A one-time alarm that is off because its day is over (it rang, or was off then). */
    fun passed(a: Alarm, now: Long): Boolean = !a.enabled && a.days == 0 && a.date in 1..now

    /** The next time [hour]:[minute] comes after [now] (same rule as the clock). */
    fun nextRing(hour: Int, minute: Int, now: Long): Long {
        val today = now - Math.floorMod(now, 86_400L) + hour * 3600L + minute * 60L
        return if (today > now) today else today + 86_400L
    }

    /** The next time a repeating alarm comes after [now]; 0 when it has no days. */
    fun nextOnDays(hour: Int, minute: Int, days: Int, now: Long): Long {
        var at = nextRing(hour, minute, now)
        for (i in 0..7) {
            val day = Math.floorMod(at / 86_400L + 3, 7L).toInt() // 1 Jan 1970 was a Thursday, bit 0 is Monday
            if (days and (1 shl day) != 0) return at
            at += 86_400L
        }
        return 0L
    }

    /** When [a] rings next, in the clock's local seconds; null when it won't. */
    fun next(a: Alarm, now: Long): Long? = when {
        !a.enabled -> null
        a.days != 0 -> nextOnDays(a.hour, a.minute, a.days, now).takeIf { it > 0 }?.let { at ->
            if (a.skip > 0 && at == a.skip / 60 * 60) nextOnDays(a.hour, a.minute, a.days, at) else at
        }
        a.date > 0 -> a.date.takeIf { it > now }
        else -> nextRing(a.hour, a.minute, now)
    }

    /** 14:05, or 1:14:05 from an hour up. */
    fun countdown(left: Long): String =
        if (left >= 3600) "%d:%02d:%02d".format(left / 3600, left / 60 % 60, left % 60) else "%d:%02d".format(left / 60, left % 60)
}
