package com.mrboombastic.buwudzik.data

import java.util.Locale

/**
 * The app's own temperature unit (Settings › Display › In the app). Readings, history and
 * alert limits stay stored in °C; only what is shown changes. Default: °F in the countries
 * that use it (US, Liberia, Myanmar, Bahamas, Belize, Cayman Islands, Palau, Micronesia,
 * Marshall Islands), else °C.
 */
object TempUnits {
    private val F_COUNTRIES = setOf("US", "LR", "MM", "BS", "BZ", "KY", "PW", "FM", "MH")
    fun defaultF(): Boolean = Locale.getDefault().country.uppercase() in F_COUNTRIES
    fun show(c: Double, f: Boolean): Double = if (f) c * 9.0 / 5.0 + 32.0 else c
    fun show(c: Float, f: Boolean): Float = if (f) c * 9f / 5f + 32f else c
    fun toC(v: Float, f: Boolean): Float = if (f) (v - 32f) * 5f / 9f else v
    fun symbol(f: Boolean): String = if (f) "°F" else "°C"
    fun text(c: Double, f: Boolean): String = String.format(Locale.US, "%.1f%s", show(c, f), symbol(f))
}
