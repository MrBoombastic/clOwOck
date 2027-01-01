package com.mrboombastic.buwudzik.utils

import com.mrboombastic.buwudzik.device.Alarm
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Random

class SkipDayTest {
    private fun s(t: LocalDateTime) = t.toEpochSecond(ZoneOffset.UTC)
    /** All minutes an alarm rings in the next 10 days, by the clock's rules (one skip, forgotten when it rings earlier). */
    private fun rings(a: Alarm, now: LocalDateTime, waits: Boolean = false): List<Long> {
        if (!a.enabled) return emptyList()
        if (a.days == 0) return listOf(a.date).filter { it > s(now) }
        var skip = a.skip; val out = ArrayList<Long>()
        for (d in 0L..10L) { val t = now.toLocalDate().plusDays(d).atTime(a.hour, a.minute)
            if (!t.isAfter(now) || a.days and (1 shl (t.dayOfWeek.value - 1)) == 0) continue
            if (s(t) == skip) continue
            out += s(t); if (!waits) skip = 0 }
        return out
    }
    @Test fun onlyThatDayIsSilent() = check(false)
    @Test fun aSkipThatWaits() = check(true)
    private fun check(waits: Boolean) {
        val r = Random(7); var done = 0; var blocked = 0
        repeat(60_000) {
            val now = LocalDateTime.ofEpochSecond(1_798_700_000L + r.nextInt(86_400 * 400), 0, ZoneOffset.UTC)
            val alarms = (0 until r.nextInt(6)).map { i ->
                val h = r.nextInt(24); val m = r.nextInt(60)
                if (r.nextInt(3) == 0) Alarm(i, r.nextInt(4) != 0, h, m, 0, false, date = s(now.toLocalDate().plusDays(r.nextInt(4).toLong()).atTime(h, m)), timer = r.nextInt(5) == 0)
                else Alarm(i, r.nextInt(4) != 0, h, m, 1 + r.nextInt(127), false)
            }
            val p = SkipDay.of(alarms, emptySet(), now, waits = waits)
            assertEquals(if (now.hour < 4) now.toLocalDate() else now.toLocalDate().plusDays(1), p.day)
            val before = alarms.associate { it.id to rings(it, now) }
            assertEquals(alarms.filter { !it.timer }.sumOf { a -> before[a.id]!!.count { it / 86_400 == p.day.toEpochDay() } }, p.rings.size)
            if (p.rings.isEmpty()) { assertFalse(p.on); return@repeat }
            if (p.after != null) { blocked++; assertTrue(p.after!! > s(now) && p.after!! / 86_400 < p.day.toEpochDay()); return@repeat }
            done++
            val off = p.rings.filter { it.first.days == 0 }.map { it.first.id to it.second }.toSet()
            val set = alarms.map { a -> val at = p.rings.firstOrNull { it.first.id == a.id }?.second
                if (at == null) a else if (a.days != 0) a.copy(skip = at) else a.copy(enabled = false) }
            for (a in set) assertEquals(before[a.id]!!.filter { a.timer || it / 86_400 != p.day.toEpochDay() }, rings(a, now, waits))
            val q = SkipDay.of(set, off, now, waits = waits)
            assertTrue(q.on); assertEquals(p.day, q.day); assertEquals(p.count, q.count)
            // After midnight the same skip is still shown, as today's, until the last one has passed.
            val later = p.day.atTime(5, 0); val last = p.rings.maxOf { it.second }
            if (s(later) < last && now.isBefore(later)) { val l = SkipDay.of(set, off, later, waits = waits); assertTrue(l.on && l.isToday) }
            // Undo gives back exactly what was.
            val undo = set.map { a -> if (q.skipped.none { it.first.id == a.id }) a else if (a.days != 0) a.copy(skip = 0) else a.copy(enabled = true) }
            assertEquals(alarms, undo)
        }
        println("SkipDay waits=$waits: $done skipped, $blocked wait for an earlier ring"); assertTrue(done > 5_000 && if (waits) blocked == 0 else blocked > 5_000)
    }
}
