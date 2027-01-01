package com.mrboombastic.buwudzik.utils

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/**
 * The time zone the clock shows: the phone's, or one chosen in the settings (the clock stays home while
 * the phone travels). Every place that needs "now on the clock" asks here.
 */
object ClockZone {
    /** Chosen zone, null = the phone's. Set from SettingsRepository. */
    @Volatile var chosen: String? = null

    fun zone(): ZoneId = chosen?.let { id -> try { ZoneId.of(id) } catch (_: Exception) { null } } ?: ZoneId.systemDefault()
    fun now(): LocalDateTime = LocalDateTime.now(zone())
    /** Now, in the clock's own local seconds (the scale of an alarm's date). */
    fun local(): Long = now().toEpochSecond(ZoneOffset.UTC)

    /** When a timer of [seconds] rings, in the clock's local seconds: [exact] (clock firmware 1.42+), or the nearest whole minute. */
    fun timerAt(seconds: Int, exact: Boolean = false, now: Long = local()): Long =
        (now + seconds).let { if (exact) it else (it + 30) / 60 * 60 }

    data class Place(val id: String, val name: String, val search: String, val region: String?)

    /** "IL" for Asia/Jerusalem; null when the zone belongs to no country. */
    fun region(id: String): String? =
        try { android.icu.util.TimeZone.getRegion(id) } catch (_: Exception) { null }?.takeIf { it.length == 2 && it != "ZZ" }

    /** "Jerusalem, Israel" in the app's language. */
    fun name(id: String, locale: Locale = Locale.getDefault()): String {
        val city = try { android.icu.text.TimeZoneNames.getInstance(locale).getExemplarLocationName(id) } catch (_: Exception) { null }
            ?: id.substringAfterLast('/').replace('_', ' ')
        val country = region(id)?.let { Locale("", it).getDisplayCountry(locale) }
        return if (country.isNullOrBlank() || country == city) city else "$city, $country"
    }

    /** Every zone with a place name, sorted; searchable in the app's language, in English and by its id. */
    fun places(locale: Locale = Locale.getDefault()): List<Place> =
        android.icu.util.TimeZone.getAvailableIDs(android.icu.util.TimeZone.SystemTimeZoneType.CANONICAL_LOCATION, null, null)
            .map { id -> Place(id, name(id, locale), (name(id, locale) + " " + name(id, Locale.ENGLISH) + " " + id.replace('_', ' ')).lowercase(), region(id)) }
            .sortedWith(compareBy(java.text.Collator.getInstance(locale)) { it.name })
}
