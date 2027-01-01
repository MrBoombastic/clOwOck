package com.mrboombastic.buwudzik.audio

import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Loudness bars for a whole file when only short pieces of it are decoded.
 *
 * Phone decoders often don't keep the time given with each piece: they count on from the first one.
 * So the pieces are handed over on one unbroken timeline ([fed]) and this class remembers which bar
 * each part of that timeline belongs to. It comes out right whether the decoder counts or keeps times.
 */
class WaveBars(private val count: Int, durationUs: Long) {
    val barUs = max(1L, durationUs / count)
    private val sums = DoubleArray(count)
    private val samples = LongArray(count)
    private val starts = ArrayList<Long>() // where on the unbroken timeline a new bar begins
    private val bars = ArrayList<Int>()
    private var timeline = 0L
    private var frameUs = 0L
    private var last = -1L
    private var hint = 0

    /** [at] = the piece's real time in the file. Returns the time to give the decoder. */
    fun fed(at: Long): Long {
        if (last >= 0) {
            if (at - last in 1..200_000) frameUs = at - last // a bigger step is a jump, not a longer piece
            timeline += frameUs
        }
        last = at
        val bar = (at / barUs).toInt().coerceIn(0, count - 1)
        if (bars.isEmpty() || bars.last() != bar) { starts.add(timeline); bars.add(bar) }
        return timeline
    }

    /** Decoded sound that came back with the time [time]. */
    fun decoded(time: Long, mono: ShortArray) {
        if (bars.isEmpty()) return
        while (hint > 0 && starts[hint] > time) hint--
        while (hint + 1 < starts.size && starts[hint + 1] <= time) hint++
        val b = bars[hint]
        var s = 0.0
        for (v in mono) s += v.toDouble() * v
        sums[b] += s; samples[b] += mono.size.toLong()
    }

    /** 0..1, the loudest bar = 1. Loudness, not the highest peak: in most songs the peaks are always at the top. */
    fun result(): FloatArray {
        val loud = DoubleArray(count) { if (samples[it] > 0) sqrt(sums[it] / samples[it]) else 0.0 }
        val top = loud.max()
        return FloatArray(count) { if (top > 0) (loud[it] / top).pow(1.5).toFloat() else 0f } // 1.5: quiet and loud parts differ more
    }
}
