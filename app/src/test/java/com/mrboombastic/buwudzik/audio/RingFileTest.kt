package com.mrboombastic.buwudzik.audio

import com.mrboombastic.buwudzik.device.RingCopy
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import kotlin.test.*

class RingFileTest {
    private val song = ShortArray(16000) { (9000 * sin(2 * PI * 440 * it / 16000) + 4000 * sin(2 * PI * 1500 * it / 16000)).toInt().toShort() }

    private fun container(f: RingFormat) = RingFile.of(f, song, 1_000_000, "x", false).sound
    private fun le(v: Int) = ByteArray(4) { (v shr (8 * it)).toByte() }

    @Test fun allFormatsComeBackWhole() = RingFormat.entries.forEach { f ->
        val c = container(f)
        val r = RingFile.parse(RingFile(c, "שיר 1", f.mark, true).toBytes())!!
        assertContentEquals(c, r.sound); assertEquals("שיר 1", r.name); assertEquals(f, r.format); assertEquals(true, r.tuned)
        assertEquals(c.size, RingFile.soundLength(c))
    }

    @Test fun soundIsTheSame() = RingFormat.entries.forEach { f ->
        val y = RingFile(container(f), "x", f.mark).samples()
        if (f.block >= 80) { assertNull(y); return@forEach }
        // G.722 answers 22 samples late
        val late = if (f == RingFormat.G722) 22 else 0
        var s = 0.0; var n = 0.0
        for (i in 200 until y!!.size - late) { val a = song[i].toDouble(); val d = a - y[i + late]; s += a * a; n += d * d }
        val db = 10 * log10(s / n)
        assertTrue(db > 15, "$f: $db dB")
    }

    @Test fun damagedIsRefused() {
        val b = RingFile(container(RingFormat.G722), "x", 3).toBytes()
        for (i in listOf(0, 6, 15, 21, 300, b.size - 6, b.size - 1)) assertNull(RingFile.parse(b.copyOf().also { it[i] = (it[i] + 1).toByte() }), "byte $i")
        for (n in listOf(0, 3, 24, 100, b.size - 1)) assertNull(RingFile.parse(b.copyOf(n)))
        assertNull(RingFile.parse(b + 0))
        // lengths made to overflow
        val h = byteArrayOf(67, 71, 68, 65, 1, 8, 1, 0) + le(16000) + le(-1) + le(-1)
        assertNull(RingFile.parse(h + le(CRC32().apply { update(h) }.value.toInt()) + ByteArray(50)))
    }

    /** Byte for byte what the clock's own header check expects, and never longer than the room. */
    @Test fun headerAndRoom() = RingFormat.entries.forEach { f ->
        val c = container(f); val e = f.encode(song, 1_000_000)
        assertContentEquals(byteArrayOf(67, 71, 68, 65, 1, f.codec.toByte(), 1, 0) + le(f.rate) + le(e.frames) + le(e.data.size), c.copyOf(20))
        assertEquals(CRC32().apply { update(c, 0, 20) }.value.toInt(), (0 until 4).fold(0) { v, i -> v or ((c[20 + i].toInt() and 0xff) shl (8 * i)) })
        assertContentEquals(e.data, c.copyOfRange(24, c.size))
        assertTrue(RingFile.of(f, song, 2000, "x", true).sound.size <= 2000)
    }

    @Test fun phoneWav() { val w = PhoneWav.bytes(song, 8000); assertEquals(44 + song.size * 2, w.size); assertEquals(w.size - 8, (0 until 4).fold(0) { v, i -> v or ((w[4 + i].toInt() and 0xff) shl (8 * i)) }) }

    // ---- copying from the clock ----
    private val chip = ByteArray(0x80000) { (it * 7).toByte() }
    private fun packets(from: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>(); var at = 0
        while (at < from.size) { val n = minOf(13, 256 - at % 256, from.size - at); out.add(byteArrayOf(0x90.toByte(), 0x1f, 0) + le(at) + from.copyOfRange(at, at + n)); at += n }
        out.add(byteArrayOf(0x90.toByte(), 0x1f, 1) + le(at) + le(0)); return out
    }
    private fun copy(c: ByteArray, vararg p: Long) = RingCopy(c.size.toLong(), CRC32().apply { update(c) }.value, p.toList(), chip.size.toLong())

    @Test fun copiesFromEitherPlace() {
        val c = container(RingFormat.ADPCM8)
        for (place in listOf(0x6000, 0x43000, 0)) {
            val m = chip.copyOf().also { c.copyInto(it, place) }
            val r = copy(c, 0x6000, 0x43000, 0)
            for (p in packets(m)) { r.take(p); if (r.done) break }
            assertContentEquals(c, r.sound, "place $place")
        }
    }

    @Test fun missingPieceComesTheSecondTime() {
        val c = container(RingFormat.G722); val m = chip.copyOf().also { c.copyInto(it, 0x6000) }
        val r = copy(c, 0x6000, 0); val all = packets(m)
        all.forEachIndexed { i, p -> if (!r.done && i % 500 != 499) r.take(p) }
        assertTrue(r.done); assertNull(r.sound)
        r.again()
        all.forEachIndexed { i, p -> if (!r.done && i % 500 != 7) r.take(p) }
        assertContentEquals(c, r.sound)
    }

    @Test fun changedSoundIsNotTaken() {
        val c = container(RingFormat.G722); val m = chip.copyOf().also { c.copyInto(it, 0x6000); it[0x6000 + 999]++ }
        val r = copy(c, 0x6000); packets(m).forEach { r.take(it) }
        assertTrue(r.done); assertNull(r.sound)
        assertFalse(r.take(byteArrayOf(0x33, 1, 2, 3, 4, 5, 6)))
    }
}
