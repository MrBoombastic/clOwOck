package com.mrboombastic.buwudzik.data

import android.content.Context
import androidx.core.content.edit

/**
 * The clock's connection PIN (firmware 1.21+), kept per clock so it is typed only once.
 * Two values: while a new code is being set the old one stays too, so a link that drops before
 * the clock's answer never leaves the phone without the right one. Never written to the log.
 */
class PinStorage(context: Context) {
    private val prefs = context.getSharedPreferences("clock_pins", Context.MODE_PRIVATE)
    private fun key(mac: String) = mac.lowercase().replace(":", "_")

    /** Codes to try, newest first. */
    fun codes(mac: String): List<String> =
        listOfNotNull(prefs.getString(key(mac), null), prefs.getString(key(mac) + "_old", null)).filter(::valid).distinct()

    fun save(mac: String, pin: String, old: String? = null) = prefs.edit(commit = true) {
        putString(key(mac), pin)
        if (old != null) putString(key(mac) + "_old", old) else remove(key(mac) + "_old")
    }

    fun clear(mac: String) = prefs.edit(commit = true) { remove(key(mac)); remove(key(mac) + "_old") }

    companion object {
        fun valid(pin: String) = pin.length in 4..6 && pin.all { it in '0'..'9' }

        /** As the clock stores it: the number with its length on top, so 0012 and 12 differ. */
        fun encode(pin: String): Int = pin.toInt() or (pin.length shl 24)
    }
}
