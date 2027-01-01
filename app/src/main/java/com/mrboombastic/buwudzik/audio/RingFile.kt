package com.mrboombastic.buwudzik.audio

import java.util.zip.CRC32

/**
 * A finished ringtone, cut here or copied from the clock, kept as the clock holds it ([sound] = its 24-byte header and the
 * coded sound), so sending it changes nothing. After it: "QTRN", version, tuned (0 unknown, 1 no, 2 yes), the format's mark, the name, and a CRC32.
 */
class RingFile(val sound: ByteArray, val name: String, val mark: Int = 0, val tuned: Boolean? = null) {
    val codec = sound[5].toInt() and 0xff
    val rate = le(sound, 8).toInt()
    val frames = le(sound, 12).toInt()
    val format: RingFormat? = RingFormat.ofMark(mark)?.takeIf { it.codec == codec && it.rate == rate }
        ?: RingFormat.entries.firstOrNull { it.codec == codec && it.rate == rate }
    val durationMs: Long get() = frames * 1000L / rate
    /** The coded sound alone. */
    fun data(): ByteArray = sound.copyOfRange(HEADER, sound.size)

    fun toBytes(): ByteArray {
        var n = name.toByteArray(Charsets.UTF_8)
        if (n.size > 200) { var cut = 200; while (cut > 0 && (n[cut].toInt() and 0xc0) == 0x80) cut--; n = n.copyOf(cut) }
        val body = sound + TAIL + byteArrayOf(1, when (tuned) { null -> 0; false -> 1; true -> 2 }, mark.toByte(), n.size.toByte()) + n
        val crc = CRC32().apply { update(body) }.value
        return body + ByteArray(4) { (crc shr (8 * it)).toByte() }
    }

    /** 16-bit samples for the phone's speaker; null = a format only the clock can play (the SBC family). */
    fun samples(): ShortArray? {
        val d = data()
        return when (codec) {
            1 -> ShortArray(d.size) { (((d[it].toInt() and 0xff) - 128) shl 8).toShort() }
            2 -> ShortArray(d.size / 2) { ((d[2 * it].toInt() and 0xff) or (d[2 * it + 1].toInt() shl 8)).toShort() }
            3 -> {
                var p = 0; var i = 0; val next = IntArray(1)
                ShortArray(d.size * 2) { n ->
                    val b = d[n shr 1].toInt() and 0xff
                    p = ImaEncoder.decode(p, i, if (n and 1 == 0) b and 15 else b shr 4, next); i = next[0]; p.toShort()
                }
            }
            4 -> ShortArray(d.size) { aLaw(d[it].toInt() and 0xff) }
            5 -> ShortArray(d.size) { uLaw(d[it].toInt() and 0xff) }
            8 -> RingEncoders.fromG722(d)
            else -> null
        }?.let { if (it.size > frames) it.copyOf(frames) else it }
    }

    companion object {
        const val HEADER = 24
        const val EXTENSION = "cgd1ring"
        private val TAIL = "QTRN".toByteArray()
        private const val BIGGEST = 8 * 1024 * 1024

        private fun le(b: ByteArray, at: Int): Long = (0 until 4).fold(0L) { v, i -> v or ((b[at + i].toLong() and 0xff) shl (8 * i)) }
        private fun crc(b: ByteArray, n: Int) = CRC32().apply { update(b, 0, n) }.value

        /** From samples at the format's rate; cut to [room] bytes (with the header) if it is longer. */
        fun of(format: RingFormat, samples: ShortArray, room: Long, name: String, tuned: Boolean): RingFile {
            val e = format.encode(samples, room - HEADER)
            val h = "CGDA".toByteArray() + byteArrayOf(1, format.codec.toByte(), 1, 0) + int(format.rate.toLong()) + int(e.frames.toLong()) + int(e.data.size.toLong())
            return RingFile(h + int(crc(h, h.size)) + e.data, name, format.mark, tuned)
        }
        private fun int(v: Long) = ByteArray(4) { (v shr (8 * it)).toByte() }

        /** Length of the whole sound (with header) when [b] begins with a header of ours that is in order; else null. */
        fun soundLength(b: ByteArray): Int? {
            if (b.size < HEADER || b[0] != 'C'.code.toByte() || b[1] != 'G'.code.toByte() || b[2] != 'D'.code.toByte() || b[3] != 'A'.code.toByte()) return null
            if (le(b, 20) != crc(b, 20)) return null
            val n = le(b, 16); val rate = le(b, 8); val frames = le(b, 12)
            if (n !in 1..BIGGEST || rate !in 4000..48000 || frames !in 1..BIGGEST * 4L) return null
            return HEADER + n.toInt()
        }

        /** A file from the phone; null when it isn't one of these or was damaged. */
        fun parse(b: ByteArray): RingFile? {
            val n = soundLength(b) ?: return null
            if (b.size < n + 12 || !b.copyOfRange(n, n + 4).contentEquals(TAIL)) return null
            val len = b[n + 7].toInt() and 0xff
            if (b.size != n + 8 + len + 4 || le(b, n + 8 + len) != crc(b, n + 8 + len)) return null
            return RingFile(b.copyOf(n), String(b, n + 8, len, Charsets.UTF_8), b[n + 6].toInt(),
                when (b[n + 5].toInt()) { 1 -> false; 2 -> true; else -> null })
        }

        internal fun uLaw(c: Int): Short {
            val u = c.inv() and 0xff
            val t = (((u and 15) shl 3) + 132 shl ((u shr 4) and 7)) - 132
            return (if (u and 0x80 != 0) -t else t).toShort()
        }

        internal fun aLaw(c: Int): Short {
            val a = c xor 0x55
            val e = (a shr 4) and 7; val m = (a and 15) shl 4
            val t = if (e == 0) m + 8 else (m + 0x108) shl (e - 1)
            return (if (a and 0x80 != 0) t else -t).toShort()
        }
    }
}

/** An ordinary WAV file, for the phone's player. */
object PhoneWav {
    fun bytes(x: ShortArray, rate: Int): ByteArray {
        val data = x.size * 2
        val head = "RIFF".toByteArray() + int(36 + data) + "WAVEfmt ".toByteArray() + int(16) +
            byteArrayOf(1, 0, 1, 0) + int(rate) + int(rate * 2) + byteArrayOf(2, 0, 16, 0) + "data".toByteArray() + int(data)
        val out = head.copyOf(head.size + data)
        for (i in x.indices) { out[head.size + 2 * i] = x[i].toByte(); out[head.size + 2 * i + 1] = (x[i].toInt() shr 8).toByte() }
        return out
    }

    private fun int(v: Int) = ByteArray(4) { (v shr (8 * it)).toByte() }
}
