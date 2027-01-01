package com.mrboombastic.buwudzik.audio

/**
 * The chosen part of a song, marked like in ringtone cutters: a start and an end that move on their own.
 * As long as the end was not chosen, the part is as long as fits on the clock. Times in ms from the beginning of the song.
 */
data class PartMarks(val start: Long = 0, /** chosen by the user; [ALL] = as long as fits */ val length: Long = ALL) {

    /** How long the part really is: [longest] is the room on the clock, [total] the song. */
    fun real(longest: Long, total: Long) = minOf(length, longest, total - start).coerceAtLeast(200L)

    /** The part begins at [at]. A chosen end stays where it is, unless [at] is behind it or the part would get too long. */
    fun startAt(at: Long, longest: Long, total: Long): PartMarks {
        val newStart = at.coerceIn(0L, (total - SHORTEST).coerceAtLeast(0L))
        val end = start + length
        return PartMarks(newStart, if (length != ALL && end - newStart >= SHORTEST) minOf(end - newStart, longest) else length)
    }

    /** The edge can't be pushed past the end. */
    fun edgeAt(at: Long, longest: Long, total: Long) = startAt(minOf(at, if (length == ALL) at else start + length - SHORTEST), longest, total)

    fun canEndAt(at: Long, longest: Long) = at - start in SHORTEST..longest

    fun endAt(at: Long, longest: Long, total: Long): PartMarks {
        val most = minOf(longest, total - start).coerceAtLeast(SHORTEST)
        return copy(length = (at - start).coerceIn(SHORTEST, most))
    }

    /** The length bar: near the end of the song the part begins earlier to make room. The bar's end = as long as fits. */
    fun withLength(ms: Long, longest: Long, total: Long): PartMarks {
        val most = minOf(longest, total)
        val len = ms.coerceIn(minOf(SHORTEST, most), most)
        return PartMarks(start.coerceIn(0L, (total - len).coerceAtLeast(0L)), if (len >= most) ALL else len)
    }

    /** The whole part moves, with the same length. */
    fun moveTo(at: Long, longest: Long, total: Long): PartMarks {
        val len = real(longest, total)
        return PartMarks(at.coerceIn(0L, (total - len).coerceAtLeast(0L)), if (length == ALL) ALL else len)
    }

    companion object {
        const val ALL = Long.MAX_VALUE / 2
        const val SHORTEST = 1_000L
    }
}

/** What a finger on the wave takes hold of. */
enum class WaveGrip { START, END, LISTEN, MOVE;
    companion object {
        /** [reach]: how far from an edge the finger may be. At the end of the wave there is no room outside, so it
         *  reaches as much further inside. Inside a narrow part at least half of it stays for listening. */
        fun at(x: Float, startX: Float, endX: Float, reach: Float, width: Float): WaveGrip {
            val quarter = (endX - startX) / 4
            val insideStart = minOf(reach + (reach - startX).coerceAtLeast(0f), quarter)
            val insideEnd = minOf(reach + (reach - (width - endX)).coerceAtLeast(0f), quarter)
            return when {
                x in startX - reach..startX + insideStart -> START
                x in endX - insideEnd..endX + reach -> END
                x in startX..endX -> LISTEN
                else -> MOVE
            }
        }
    }
}
