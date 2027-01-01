package com.mrboombastic.buwudzik.ui.screens

import android.content.res.Resources
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.Alarm
import com.mrboombastic.buwudzik.utils.AlarmTimes
import com.mrboombastic.buwudzik.utils.Dates
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Texts about alarms, shared by Home and Alarms. Monday first, as in the rest of the app. */
object AlarmTexts {
    private val dayBits = listOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40)
    private val dayNames = listOf(R.string.day_mon, R.string.day_tue, R.string.day_wed, R.string.day_thu,
        R.string.day_fri, R.string.day_sat, R.string.day_sun)

    fun time(hour: Int, minute: Int): String = "%02d:%02d".format(hour, minute)

    /** The time of the clock's local seconds. */
    fun time(at: Long): String = LocalDateTime.ofEpochSecond(at, 0, ZoneOffset.UTC).let { time(it.hour, it.minute) }

    /** "Wed, 24 Dec" from the clock's local seconds. */
    fun date(at: Long): String = Dates.withDay(LocalDateTime.ofEpochSecond(at, 0, ZoneOffset.UTC).toLocalDate())

    fun days(r: Resources, days: Int): String = when {
        days == 0 -> r.getString(R.string.day_once)
        days and 0x7f == 0x7f -> r.getString(R.string.alarm_every_day)
        else -> dayBits.indices.filter { days and dayBits[it] != 0 }.joinToString(", ") { r.getString(dayNames[it]) }
    }

    /** The line under an alarm's time: its days, its date, or that the date has passed. */
    fun whenText(r: Resources, a: Alarm, now: Long): String = when {
        a.days != 0 || a.date <= 0 -> days(r, a.days)
        AlarmTimes.passed(a, now) -> r.getString(R.string.alarm_passed_on, date(a.date))
        else -> r.getString(R.string.alarm_once_on, date(a.date))
    }

    fun timerChoice(r: Resources, minutes: Int): String =
        if (minutes == 60) r.getString(R.string.timer_one_hour) else r.getQuantityString(R.plurals.timer_minutes, minutes, minutes)

    fun gentle(r: Resources, seconds: Int): String =
        if (seconds == 0) r.getString(R.string.setting_off) else r.getQuantityString(R.plurals.seconds_count, seconds, seconds)
}
