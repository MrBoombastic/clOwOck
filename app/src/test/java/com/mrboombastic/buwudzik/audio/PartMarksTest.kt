package com.mrboombastic.buwudzik.audio

import org.junit.Assert.*
import org.junit.Test

class PartMarksTest {
    private val max = 119_000L; private val song = 240_000L

    @Test fun `as long as fits until an end is chosen`() {
        val m = PartMarks().startAt(40_000, max, song)
        assertEquals(max, m.real(max, song))
        assertEquals(40_000, m.startAt(200_000, max, song).real(max, song)) // near the end of the song
        assertEquals(max, m.startAt(200_000, max, song).startAt(10_000, max, song).real(max, song)) // and longer again
        assertEquals(song, PartMarks().real(300_000, song))
    }
    @Test fun `a chosen end stays when the start moves`() {
        val m = PartMarks(30_000).endAt(90_000, max, song)
        assertEquals(PartMarks(50_000, 40_000), m.startAt(50_000, max, song))
        assertEquals(PartMarks(150_000, 60_000), m.startAt(150_000, max, song)) // behind the end: same length
        assertEquals(PartMarks(89_000, 1_000), m.edgeAt(150_000, max, song)) // an edge stops there
        assertEquals(PartMarks(0, 90_000), m.startAt(-5, max, song))
        assertEquals(PartMarks(0, max), PartMarks(100_000).endAt(200_000, max, song).startAt(0, max, song))
    }
    @Test fun `end stays in the room and in the song`() {
        assertEquals(max, PartMarks(10_000).endAt(200_000, max, song).length)
        assertEquals(40_000, PartMarks(200_000).endAt(300_000, max, song).length)
        assertEquals(1_000, PartMarks(200_000).endAt(100, max, song).length)
        assertFalse(PartMarks(10_000).canEndAt(5_000, max)); assertFalse(PartMarks(10_000).canEndAt(130_000, max)); assertTrue(PartMarks(10_000).canEndAt(60_000, max))
    }
    @Test fun `moving keeps the length`() {
        val m = PartMarks(30_000, 60_000)
        assertEquals(PartMarks(180_000, 60_000), m.moveTo(500_000, max, song)); assertEquals(PartMarks(0, 60_000), m.moveTo(-1, max, song))
        assertEquals(PartMarks(song - max), PartMarks().moveTo(500_000, max, song))
    }
    @Test fun `length bar`() {
        assertEquals(PartMarks(30_000, 50_000), PartMarks(30_000).withLength(50_000, max, song))
        assertEquals(PartMarks(140_000, 100_000), PartMarks(200_000).withLength(100_000, max, song))
        assertEquals(PartMarks(song - max), PartMarks(200_000, 5_000).withLength(max, max, song))
        assertEquals(PartMarks(), PartMarks(9_000).withLength(20_000, max, 20_000))
    }
    @Test fun `never outside the song or the room`() {
        val rnd = java.util.Random(7)
        repeat(300) {
            val total = 1_200L + rnd.nextInt(600_000); var longest = 3_000L + rnd.nextInt(320_000); var m = PartMarks()
            repeat(60) {
                val at = rnd.nextInt((total * 1.4).toInt()).toLong() - total / 5
                when (rnd.nextInt(6)) { 5 -> m = m.withLength(at, longest, total); 0 -> m = m.startAt(at, longest, total); 1 -> m = m.endAt(at, longest, total); 2 -> m = m.moveTo(at, longest, total)
                    3 -> m = m.edgeAt(at, longest, total); 4 -> longest = 3_000L + rnd.nextInt(320_000) } // another sound format
                val len = m.real(longest, total)
                assertTrue("$m $len $longest $total", m.start >= 0 && len <= longest && m.start + len <= total && len >= 200)
            }
        }
    }
    @Test fun `what the finger holds`() {
        fun g(x: Int, a: Int = 100, b: Int = 300) = WaveGrip.at(x.toFloat(), a.toFloat(), b.toFloat(), 40f, 1000f)
        assertEquals(WaveGrip.START, g(70)); assertEquals(WaveGrip.START, g(130)); assertEquals(WaveGrip.LISTEN, g(200))
        assertEquals(WaveGrip.END, g(290)); assertEquals(WaveGrip.END, g(330)); assertEquals(WaveGrip.MOVE, g(20)); assertEquals(WaveGrip.MOVE, g(400))
        assertEquals(WaveGrip.START, g(75, 0, 600)); assertEquals(WaveGrip.LISTEN, g(85, 0, 600)) // parked at the very beginning: as wide as elsewhere
        assertEquals(WaveGrip.END, g(925, 400, 1000)); assertEquals(WaveGrip.LISTEN, g(915, 400, 1000))
        assertEquals(WaveGrip.LISTEN, g(120, 100, 140)) // a narrow part can still be listened to
    }
}
