package com.mrboombastic.buwudzik.device

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The clock's sound chip, written like the modified firmware and read like the original one. */
class OriginalRingTest {
    private val chip = ByteArray(0x100000).also { java.util.Random(1).nextBytes(it) } // the old song
    private var length = 0

    private fun upload(data: ByteArray) {
        val file = ByteArray(24) { 'h'.code.toByte() } + data
        val end = (file.size + 4095) / 4096 * 4096
        chip.fill(0xff.toByte(), 0x6000, 0x6000 + end)
        file.copyInto(chip, 0x6000)
        length = file.size
    }

    @Test fun originalPlaysTheSound() {
        for (n in listOf(1, 10_911, 23_196, OriginalRing.GAP - 24)) {
            val sound = ByteArray(n) { (it * 7 + 1).toByte() }
            upload(OriginalRing.first(sound))
            upload(OriginalRing.second(sound))
            val played = chip.copyOfRange(0x1b000, 0x1b000 + length)
            assertArrayEquals(sound + ByteArray(24) { 0x80.toByte() }, played)
            assertArrayEquals(sound, chip.copyOfRange(0x6000 + 24, 0x6000 + 24 + n)) // and ours
        }
    }

    @Test fun tooLongIsRefused() {
        assertTrue(OriginalRing.fits(ByteArray(OriginalRing.GAP - 24)))
        assertFalse(OriginalRing.fits(ByteArray(OriginalRing.GAP - 23)))
        assertFalse(OriginalRing.fits(ByteArray(0)))
    }

    @Test fun askedOnlyWhenNeeded() {
        assertFalse(OriginalRing.plays(445_976, 0, 16, false)) // G.722 song
        assertFalse(OriginalRing.plays(50_000, 0, 8, false))   // 8-bit, but only in our place
        assertTrue(OriginalRing.plays(10_935, 0, 8, true))     // the one left for the original
        assertTrue(OriginalRing.plays(63_118, 0, 0, false))    // sent on the original firmware
        assertFalse(OriginalRing.plays(96_000, 0, 0, false))   // the same, written over by our copy
        assertTrue(OriginalRing.plays(96_000, 1, 0, false))
        assertTrue(OriginalRing.plays(0, 0, 0, false))
    }
}
