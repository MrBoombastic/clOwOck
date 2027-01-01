package com.mrboombastic.buwudzik.data

import android.content.Context
import androidx.core.content.edit
import com.mrboombastic.buwudzik.device.ClockLogEntry

/**
 * The app's own copy of the clock's time checks, since the clock's log holds only the last 30.
 * Clock log: type 8 = time from the phone, a = seconds the clock was off (signed), b = drift in ppm;
 * type 9 = self-correction, a = seconds (signed).
 */
object TimeChecks {
    private fun prefs(c: Context) = c.getSharedPreferences("time_checks", Context.MODE_PRIVATE)

    fun merge(c: Context, mac: String, fresh: List<ClockLogEntry>): List<ClockLogEntry> {
        val key = mac.replace(":", "")
        val old = (prefs(c).getString(key, "") ?: "").lines().mapNotNull { l ->
            val p = l.split(',')
            if (p.size < 5) null
            else ClockLogEntry(
                p[0].toLongOrNull() ?: return@mapNotNull null,
                p[1].toIntOrNull() ?: 0, p[2].toIntOrNull() ?: 0, p[3].toIntOrNull() ?: 0, p[4].toIntOrNull() ?: 0, 0
            )
        }
        val all = (old + fresh.filter { it.type == 8 || it.type == 9 })
            .distinctBy { "${it.epoch}/${it.type}/${it.a}" }.sortedByDescending { it.epoch }.take(200)
        prefs(c).edit { putString(key, all.joinToString("\n") { "${it.epoch},${it.seq},${it.type},${it.a},${it.b}" }) }
        return all
    }

    /** Forgets a clock's checks (when the clock is removed from the app). */
    fun forget(c: Context, mac: String) = prefs(c).edit { remove(mac.replace(":", "")) }
}
