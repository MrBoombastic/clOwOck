package com.mrboombastic.buwudzik.device

/**
 * The two places for a ringtone on the clock's sound chip (firmware format >= 48, version 1.39).
 *
 * A new ringtone goes where the old one is not, so the old one stays and rings if sending stops halfway;
 * the clock changes over only after it checked the whole new one. One too long for that uses both places,
 * and then the old one is gone from the start.
 */
class RingPlace(capacity: Long, /** Longest file for the second place. */ val half: Long) {
    /** From the first place to the second, as the firmware counts it. */
    val distance = (capacity - 0x6000) / 2 / 4096 * 4096
    /** Longest file that starts in the first place. */
    val whole = distance + half

    /**
     * Where a file of [size] bytes goes: 0 or 1. [active] and [activeLength] = the ringtone in use (length 0 = none),
     * [other] = whether the second place holds another whole one: with none in use the clock may go back to it.
     */
    fun pick(size: Long, active: Int, activeLength: Long, other: Boolean): Int = when {
        size > half -> 0
        activeLength == 0L -> if (other) 0 else 1
        active == 0 -> if (activeLength > distance) 0 else 1
        else -> 0
    }

    /** Whether the ringtone in use stays until the new one is checked. */
    fun keepsOld(size: Long, place: Int, active: Int, activeLength: Long): Boolean =
        activeLength > 0 && place != active && !(place == 0 && size > distance) && !(active == 0 && activeLength > distance)
}
