package com.mrboombastic.buwudzik.device

/**
 * A ringtone the original Qingping firmware can play, left behind before going back to it.
 *
 * Read from its code (1.0.1_0132, function at 0x13fb0): it always plays plain 8-bit 8 kHz sound from
 * 0x1b000 of the sound chip, as many bytes as the length in the settings record, over and over. Our
 * ringtones start at 0x6000, so it began in the middle of our song and played it as noise
 * (heard 30 Dec). So two uploads: [first] is long enough to put the sound at 0x1b000 as well, and
 * [second] is the sound itself, which also sets the length and works on the modified firmware too.
 */
object OriginalRing {
    /** From our place (0x6000) to the original's (0x1b000). */
    const val GAP = 0x1b000 - 0x6000
    /** In front of every ringtone on the clock. */
    const val HEADER = 24
    private const val SILENCE = 0x80.toByte()

    /** The second upload is [HEADER] longer than the sound: the original plays that many bytes too. */
    fun fits(sound: ByteArray) = sound.isNotEmpty() && HEADER + sound.size <= GAP

    /** Without the header, like every upload. */
    fun first(sound: ByteArray): ByteArray {
        require(fits(sound)) { "sound too long for the original firmware" }
        val out = ByteArray(GAP + sound.size) { SILENCE }
        sound.copyInto(out, GAP - HEADER)
        return out
    }

    /**
     * [leftByUs] = the clock still has what [first] and [second] left. Any other ringtone with our header
     * (also 8-bit) lies only in our place. One without it was sent on the original firmware, and its first
     * copy is still there: in the second slot always, in the first unless ours is long enough to reach it.
     */
    fun plays(length: Long, slot: Int, khz: Int, leftByUs: Boolean): Boolean =
        length == 0L || leftByUs || (khz == 0 && (slot == 1 || length <= GAP))

    fun second(sound: ByteArray): ByteArray = sound
}
