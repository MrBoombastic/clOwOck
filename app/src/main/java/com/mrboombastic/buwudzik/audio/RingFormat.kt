package com.mrboombastic.buwudzik.audio

/**
 * Sound formats the CGD1+ firmware plays. [codec] = its number in the clock (also its bit in the list
 * the clock reports); [mark] = one unseen letter kept after the ringtone's name on the clock, so every phone
 * can tell the format (never change these numbers; 14 was SBC 20 kbit/s); [block] samples take [bytes] bytes, and a sound is always sent in whole blocks.
 */
enum class RingFormat(
    val label: String,
    val mark: Int,
    val codec: Int,
    val rate: Int,
    val block: Int,
    val bytes: Int,
    private val pool: Int = 0
) {
    ADPCM16("ADPCM · 16 kHz", 1, 3, 16000, 2, 1),
    ADPCM12("ADPCM · 12 kHz", 19, 3, 12000, 2, 1),
    ADPCM10("ADPCM · 10 kHz", 20, 3, 10000, 2, 1),
    ADPCM8("ADPCM · 8 kHz", 2, 3, 8000, 2, 1),
    ADPCM6("ADPCM · 6 kHz", 21, 3, 6000, 2, 1),
    G722("G.722 · 16 kHz", 3, 8, 16000, 2, 1),
    MSBC("mSBC · 16 kHz", 4, 11, 16000, 120, 57),
    SBC_HIGH("SBC 60 kbit/s · 16 kHz", 5, 10, 16000, 128, 60, 26),
    SBC_MIDDLE("SBC 44 kbit/s · 16 kHz", 6, 10, 16000, 128, 44, 18),
    TELINK("Telink SBC · 16 kHz", 7, 14, 16000, 80, 20),
    SBC_LOW("SBC 28 kbit/s · 16 kHz", 8, 10, 16000, 128, 28, 10),
    ADPCM5("ADPCM · 5 kHz", 22, 3, 5000, 2, 1), // same length as SBC 20 kbit/s, which sounded bad
    PCM16("PCM 16 bit · 16 kHz", 15, 2, 16000, 1, 2),
    ULAW("G.711 µ-law · 8 kHz", 16, 5, 8000, 1, 1),
    ALAW("G.711 A-law · 8 kHz", 17, 4, 8000, 1, 1),
    PCM8("PCM 8 bit · 8 kHz", 18, 1, 8000, 1, 1);

    /**
     * Too much work for the clock's chip before firmware 1.34 (status format 43): the sound ran dry after
     * 1-2 seconds and the speaker switched off (SBC 20 kbit/s, owner's clock 2026-12-29).
     */
    val needsNewFirmware: Boolean get() = codec in intArrayOf(8, 10, 11, 14)

    /** For a narrow line: SBC levels differ by their number, the others by their kHz. */
    val short: String
        get() = if (label.startsWith("SBC")) label.substringBefore(" ·") else label.replace(
            " · ",
            " "
        )

    /** 1 kHz bands sent by the SBC family; fewer and steadier when there are few bits. */
    private val bands: Int
        get() = when (this) {
            SBC_MIDDLE, TELINK -> 4; SBC_LOW -> 3; else -> 8
        }

    /** The high notes are only lifted for the speaker when the format has room for them. */
    val liftHighs: Boolean get() = rate >= 16000 && bands == 8

    val bytesPerSecond: Int get() = (rate.toLong() * bytes / block).toInt()

    /** Room this sound needs: whole blocks, and for the SBC family a little more for the filter's tail. */
    fun size(samples: Long): Long = (samples + tail + block - 1) / block * bytes

    /** SBC answers 73 samples late; without these the last bit of the fade out would be lost. */
    private val tail: Int get() = if (block >= 80) 73 else 0

    fun longestMs(room: Long): Long =
        ((room / bytes * block - tail).coerceAtLeast(0L)) * 1000L / rate

    class Encoded(val data: ByteArray, val frames: Int)

    /** Cut to [room] bytes if it is longer. */
    fun encode(samples: ShortArray, room: Long): Encoded {
        val blocks = minOf((samples.size.toLong() + tail + block - 1) / block, room / bytes).toInt()
        val x = samples.copyOf(blocks * block) // filled up with silence
        val data = when (this) {
            ADPCM16, ADPCM12, ADPCM10, ADPCM8, ADPCM6, ADPCM5 -> ImaEncoder.encode(x)
            G722 -> RingEncoders.g722(x)
            MSBC -> RingEncoders.mSbc(x)
            SBC_HIGH, SBC_MIDDLE, SBC_LOW -> RingEncoders.sbc(x, pool, bands)
            TELINK -> RingEncoders.telinkSbc(x)
            PCM16 -> ByteArray(x.size * 2) { (x[it / 2].toInt() shr (8 * (it and 1))).toByte() }
            ULAW -> RingEncoders.uLaw(x)
            ALAW -> RingEncoders.aLaw(x)
            PCM8 -> ByteArray(x.size) { ((x[it].toInt() + 32768) shr 8).toByte() }
        }
        return Encoded(data, x.size)
    }

    companion object {
        fun of(name: String?) = entries.firstOrNull { it.name == name }
        fun ofMark(mark: Int) = entries.firstOrNull { it.mark == mark }
    }
}
