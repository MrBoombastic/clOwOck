package com.mrboombastic.buwudzik.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryLevelTest {
    private val a = BatteryType.ALKALINE
    @Test fun ends() { assertEquals(100, BatteryLevel.percent(3300.0, a)); assertEquals(0, BatteryLevel.percent(2100.0, a)); assertEquals(100, BatteryLevel.percent(2850.0, BatteryType.NIMH)) }
    @Test fun everyTypeOnlyFalls() { for (t in BatteryType.all) { var last = 100; for (mv in 3600 downTo 2100) { val p = BatteryLevel.percent(mv.toDouble(), t); assertTrue(p in last - 1..last); last = p }; assertEquals(0, last) } }
    @Test fun neverUpWhileDraining() { var last = 100; for (mv in 3250 downTo 2100) { val p = BatteryLevel.percent(mv.toDouble(), a); assertTrue(p <= last && p >= last - 1); last = p } }
    @Test fun drainCountsOneByOneInSpiteOfNoise() {
        val r = java.util.Random(1); var mv = 0.0; var shown: Int? = null; val seen = ArrayList<Int>()
        for (k in 0 until 40000) { val real = 3200 - k * 0.025; var now = (real + r.nextGaussian() * 6).toInt(); if (k % 5000 in 100..105) now -= 150 // an alarm rings
            mv = BatteryLevel.smooth(mv, now); val p = BatteryLevel.steady(shown, BatteryLevel.percent(mv, a)); if (p != shown) { shown = p; seen.add(p) } }
        println(seen); assertTrue(seen.zipWithNext().count { it.second > it.first } <= 1); assertTrue(seen.zipWithNext().count { it.first - it.second == 1 } > 85)
    }
    @Test fun newBatteriesAtOnce() { val mv = BatteryLevel.smooth(2450.0, 3190); assertEquals(3190.0, mv, 0.0); assertEquals(99, BatteryLevel.steady(20, BatteryLevel.percent(mv, a))) }
    @Test fun ownersClock() { assertEquals(90, BatteryLevel.percent(3044.0, a)); assertEquals(96, BatteryLevel.percent(3136.0, a)) }
}
