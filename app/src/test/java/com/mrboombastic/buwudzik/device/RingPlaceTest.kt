package com.mrboombastic.buwudzik.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RingPlaceTest {
    private val p = RingPlace(0x100000, 442_368)

    @Test
    fun sameNumbersAsTheFirmware() {
        assertEquals(512_000L, p.distance)
        assertEquals(954_368L, p.whole)
        assertEquals(0xef000L, 0x6000 + p.whole) // the 4 KB kept for the repair, then the history
    }

    @Test
    fun placeNotInUse() {
        assertEquals(1, p.pick(400_000, 0, 445_976, false))
        assertEquals(0, p.pick(400_000, 1, 400_000, true))
        assertEquals(0, p.pick(442_369, 1, 400_000, true)) // too long for the second place
        assertEquals(0, p.pick(10_000, 0, 900_000, false)) // a long one lies over both
        assertEquals(1, p.pick(10_000, 0, 0, false))
        assertEquals(0, p.pick(10_000, 0, 0, true))
    }

    @Test
    fun oldOneStays() {
        assertTrue(p.keepsOld(400_000, 1, 0, 445_976))
        assertTrue(p.keepsOld(442_369, 0, 1, 400_000))
        assertFalse(p.keepsOld(900_000, 0, 1, 400_000))
        assertFalse(p.keepsOld(10_000, 0, 0, 900_000))
        assertFalse(p.keepsOld(10_000, 1, 0, 0))
    }
}
