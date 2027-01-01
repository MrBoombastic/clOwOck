package com.mrboombastic.buwudzik.utils

/**
 * When a ringtone will be on the clock: the rest of the sending, and the clock's check after it.
 * Starts from the speed of the last time, so the first number is already near, and moves towards the
 * speed measured now. The end time is only corrected slowly; the screen counts down to it by itself.
 */
class SendTime(private val bytes: Long, private val usualSpeed: Double) {
    private var begun = 0L
    private var last = 0L
    private var checkBegun = 0L
    var endsAt = 0L
        private set
    var speed = usualSpeed
        private set

    /** [part] of step 2 (sending) or 3 (the clock checks), at time [now] in ms. */
    fun progress(step: Int, part: Float, now: Long) {
        val wanted = when (step) {
            2 -> {
                if (begun == 0L) begun = now
                val seconds = (now - begun) / 1000.0
                // what is known already counts as 20 seconds of sending
                speed = (usualSpeed * 20 + bytes * part) / (20 + seconds)
                now + (bytes * (1 - part) / speed * 1000 + bytes / CHECK * 1000).toLong()
            }
            3 -> {
                if (checkBegun == 0L) checkBegun = now
                val passed = now - checkBegun
                if (part > 0.1f) now + (passed / part - passed).toLong() else checkBegun + (bytes / CHECK * 1000).toLong()
            }
            else -> return
        }
        if (endsAt == 0L) endsAt = wanted
        else {
            val pull = ((now - last) / (if (step == 3) 1_000.0 else 8_000.0)).coerceIn(0.0, 1.0)
            endsAt += ((wanted - endsAt) * pull).toLong()
        }
        last = now
    }

    companion object {
        /** Bytes a second the clock reads back while checking (log 30 Dec: 446 KB in 12.2 s). */
        const val CHECK = 36_500.0
        const val USUAL = 2_150.0
    }
}
