package com.mrboombastic.buwudzik.data

/**
 * How full the clock's two AAA/AA cells are, from their voltage together (mV).
 *
 * The clock's own percentage is a straight line from 2.2 V to 3.0 V: new batteries (3.2 V) stayed at
 * 100 % for weeks. This follows the usual discharge curve of the cells at a small load instead; 0 % is
 * 2.2 V, where the clock no longer works well.
 */
object BatteryLevel {
    private val ALKALINE = listOf(2200 to 0, 2400 to 16, 2600 to 43, 2800 to 68, 3000 to 87, 3200 to 100)
    private val NIMH = listOf(2200 to 0, 2300 to 10, 2400 to 25, 2500 to 50, 2600 to 80, 2800 to 100)

    /** Falls to 3.3 V in the first tenth, stays near 3.0-3.2 V for most of its life, then drops fast: rough by nature. */
    private val LITHIUM = listOf(2200 to 0, 2600 to 4, 2800 to 10, 2900 to 20, 3000 to 40, 3100 to 65, 3200 to 82, 3300 to 92, 3500 to 100)

    fun percent(mv: Double, type: String): Int {
        val c = when (type) { BatteryType.NIMH -> NIMH; BatteryType.LITHIUM -> LITHIUM; else -> ALKALINE }
        if (mv <= c.first().first) return 0
        if (mv >= c.last().first) return 100
        val i = c.indexOfFirst { it.first > mv }
        val (x0, y0) = c[i - 1]; val (x1, y1) = c[i]
        return Math.round(y0 + (y1 - y0) * (mv - x0) / (x1 - x0)).toInt()
    }

    /** The voltage dips for a moment under load (sound, radio): follow slowly, but take new batteries at once. */
    fun smooth(before: Double, now: Int): Double = if (before <= 0 || now > before + 120) now.toDouble() else before + (now - before) / 16

    /** Only counts down: up again only by a clear step (new or charged batteries, a warmer room), so it never flickers 91-92-91. */
    fun steady(before: Int?, now: Int): Int = if (before != null && now > before && now < before + 10) before else now
}
