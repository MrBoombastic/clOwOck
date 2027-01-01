package com.mrboombastic.buwudzik.utils

/** What is typed for the timer: two digits a box, the next box follows by itself, and a tap on a box starts it anew. */
data class TimerInput(val parts: List<String> = listOf("", "", ""), val at: Int = 1, val fresh: Boolean = true, val last: Int = 2) {
    val total: Int get() = (parts[0].toIntOrNull() ?: 0) * 3600 + (parts[1].toIntOrNull() ?: 0) * 60 + (parts[2].toIntOrNull() ?: 0)

    /** From 10 seconds (sending it takes a moment) to 24 hours; the clock knows one day ahead. */
    val ok: Boolean get() = total in 10..86_399

    private fun with(i: Int, v: String) = parts.toMutableList().also { it[i] = v }
    fun select(i: Int) = if (i <= last) copy(at = i, fresh = true) else this
    fun digit(d: Int): TimerInput {
        val v = if (fresh) "$d" else parts[at] + d
        val full = v.length == 2
        return copy(parts = with(at, v), at = if (full && at < last) at + 1 else at, fresh = full)
    }

    /** Takes back one digit; from an empty box it goes on to the one before. */
    fun back(): TimerInput = when {
        parts[at].isNotEmpty() -> copy(parts = with(at, parts[at].dropLast(1)), fresh = false)
        at > 0 -> copy(at = at - 1, parts = with(at - 1, parts[at - 1].dropLast(1)), fresh = false)
        else -> this
    }

    fun clear() = TimerInput(last = last)
}
