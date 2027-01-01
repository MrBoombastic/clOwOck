package com.mrboombastic.buwudzik.device

import com.mrboombastic.buwudzik.audio.RingFile
import java.util.zip.CRC32

/**
 * Collects the sound chip's memory as the clock sends it from the beginning (firmware 0x1e), until the whole ringtone
 * in use is there. [places] = where it may begin: the newer and the older layout; the right one is the one whose header
 * and CRC32 agree with what the clock says about it ([length], [crc]).
 */
class RingCopy(private val length: Long, private val crc: Long, places: List<Long>, capacity: Long) {
    private val places = places.distinct().filter { it >= 0 && it + length <= capacity }.sorted()
    private val end = (this.places.lastOrNull() ?: 0L) + length
    private val buf = ByteArray(end.toInt())
    private val have = java.util.BitSet(end.toInt())
    /** From the first byte wanted to the last one; what comes before it is only passed through. */
    var sound: ByteArray? = null; private set
    var reached = 0L; private set
    /** Nothing more to wait for: found, or all of it went by. */
    val done: Boolean get() = sound != null || reached >= end
    val part: Float get() = (reached.toFloat() / end.coerceAtLeast(1)).coerceIn(0f, 1f)

    init { require(length in RingFile.HEADER + 1L..16L * 1024 * 1024 && this.places.isNotEmpty()) { "no place for it" } }

    /** One notification: 90 1f status offsetLE32 data. True when it was one of these. */
    fun take(v: ByteArray): Boolean {
        if (v.size < 7 || (v[0].toInt() and 0xff) != 0x90 || v[1].toInt() != 0x1f) return false
        val at = (0 until 4).fold(0L) { a, i -> a or ((v[3 + i].toLong() and 0xff) shl (8 * i)) }
        if (v[2].toInt() != 0) { reached = end; return true } // end of the chip, or the clock could not read it
        val n = minOf(v.size - 7L, end - at).toInt()
        if (n > 0) { v.copyInto(buf, at.toInt(), 7, 7 + n); have.set(at.toInt(), at.toInt() + n) }
        val before = reached
        reached = maxOf(reached, at + v.size - 7)
        for (p in places) if (p + length in before + 1..reached) check(p)
        return true
    }

    /** From the start again, keeping what came (pieces that went missing come the next time). */
    fun again() { reached = 0 }

    private fun check(p: Long) {
        val from = p.toInt(); val to = (p + length).toInt()
        if (have.nextClearBit(from) < to) return
        val b = buf.copyOfRange(from, to)
        if (RingFile.soundLength(b) != b.size || CRC32().apply { update(b) }.value != crc) return
        sound = b
    }
}
