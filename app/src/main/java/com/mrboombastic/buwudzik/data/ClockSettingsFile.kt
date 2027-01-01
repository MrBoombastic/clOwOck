package com.mrboombastic.buwudzik.data

import com.mrboombastic.buwudzik.device.Alarm
import com.mrboombastic.buwudzik.device.DeviceSettings
import com.mrboombastic.buwudzik.device.Language
import com.mrboombastic.buwudzik.device.PvvxDeviceController
import com.mrboombastic.buwudzik.device.SnoozeSettings
import com.mrboombastic.buwudzik.device.TempUnit
import com.mrboombastic.buwudzik.device.TimeFormat
import org.json.JSONArray
import org.json.JSONObject

/**
 * A copy of the clock's settings and alarms in a file (JSON, format 1; the same keys as QingTools,
 * so files move between the two apps).
 */
object ClockSettingsFile {
    const val FORMAT = 1
    const val FILE_NAME = "clock-settings.json"

    private val NEEDED = listOf(
        "volume", "screenBrightness", "nightBrightness", "nightEnabled", "nightStart", "nightEnd",
        "backlight", "alarmsOff", "h12", "fahrenheit", "chinese"
    )

    /** [snooze] and [beep] are null when the clock's firmware doesn't have them. */
    fun build(alarms: List<Alarm>, st: DeviceSettings, snooze: SnoozeSettings?, beep: PvvxDeviceController.HourlyBeep?): String {
        val o = JSONObject()
        o.put("format", FORMAT)
        o.put("alarms", JSONArray().apply {
            alarms.forEach { a ->
                put(
                    JSONObject().put("id", a.id).put("enabled", a.enabled).put("hour", a.hour)
                        .put("minute", a.minute).put("days", a.days).put("snooze", a.snooze)
                        .put("date", a.date).put("loud", a.loud)
                )
            }
        })
        val s = JSONObject()
            .put("volume", st.volume).put("screenBrightness", st.screenBrightness)
            .put("nightBrightness", st.nightModeBrightness).put("nightEnabled", st.nightModeEnabled)
            .put("nightStart", st.nightStartHour * 60 + st.nightStartMinute)
            .put("nightEnd", st.nightEndHour * 60 + st.nightEndMinute)
            .put("backlight", st.backlightDuration).put("alarmsOff", st.masterAlarmDisabled)
            .put("h12", st.timeFormat == TimeFormat.H12).put("fahrenheit", st.tempUnit == TempUnit.Fahrenheit)
            .put("chinese", st.language == Language.Chinese)
        if (snooze != null) {
            s.put("snoozeOn", snooze.on).put("snoozeMinutes", snooze.minutes).put("snoozeShown", snooze.shown)
            snooze.ringSeconds?.let { s.put("ringSeconds", it) }
            snooze.times?.let { s.put("snoozeTimes", it) }
            snooze.timerShown?.let { s.put("timerShown", it) }
            snooze.gentle?.let { s.put("gentleSeconds", it) }
            s.put("endBeep", snooze.endBeep)
        }
        if (beep != null) {
            s.put("beepOn", beep.on).put("beepFirst", beep.first).put("beepLast", beep.last).put("beepVolume", beep.volume)
        }
        o.put("settings", s)
        return o.toString(2)
    }

    /** A checked settings file. Nothing in it is sent before the whole file was read. */
    class Parsed internal constructor(val alarms: List<Alarm>, private val s: JSONObject) {
        val alarmsOff: Boolean get() = s.optBoolean("alarmsOff")
        val hasSnooze: Boolean get() = s.has("snoozeMinutes")

        /** [current] with the file's settings (everything else, like the time zone, stays). */
        fun deviceSettings(current: DeviceSettings): DeviceSettings = current.copy(
            volume = s.getInt("volume"),
            screenBrightness = s.getInt("screenBrightness"),
            nightModeBrightness = s.getInt("nightBrightness"),
            nightModeEnabled = s.getBoolean("nightEnabled"),
            nightStartHour = s.getInt("nightStart") / 60, nightStartMinute = s.getInt("nightStart") % 60,
            nightEndHour = s.getInt("nightEnd") / 60, nightEndMinute = s.getInt("nightEnd") % 60,
            backlightDuration = s.getInt("backlight"),
            masterAlarmDisabled = s.getBoolean("alarmsOff"),
            timeFormat = if (s.getBoolean("h12")) TimeFormat.H12 else TimeFormat.H24,
            tempUnit = if (s.getBoolean("fahrenheit")) TempUnit.Fahrenheit else TempUnit.Celsius,
            language = if (s.getBoolean("chinese")) Language.Chinese else Language.English
        )

        /** Snooze settings for a clock with status [format]; null = none in the file. */
        fun snooze(format: Int): SnoozeSettings? {
            if (!hasSnooze) return null
            return SnoozeSettings(
                s.optBoolean("snoozeOn", true),
                s.getInt("snoozeMinutes").coerceIn(1, 30),
                s.optBoolean("snoozeShown") && format >= 45,
                if (s.has("ringSeconds") && format >= 49) s.getInt("ringSeconds").coerceIn(15, 945) else null,
                s.optInt("snoozeTimes", 3),
                if (format >= 52) s.optBoolean("timerShown") else null,
                if (format >= 52) s.optInt("gentleSeconds", 0) else null,
                format >= 54 && s.optBoolean("endBeep")
            )
        }

        /** Hourly beep for a clock with status [format] (1.34+); null = none in the file, or the clock can't. */
        fun hourlyBeep(format: Int): PvvxDeviceController.HourlyBeep? {
            if (!s.has("beepVolume") || format < 43) return null
            return PvvxDeviceController.HourlyBeep(
                s.getBoolean("beepOn"), s.getInt("beepFirst").coerceIn(0, 23),
                s.getInt("beepLast").coerceIn(0, 23), s.getInt("beepVolume").coerceIn(1, 5)
            )
        }
    }

    /**
     * Reads a settings file; null = not a settings file saved by this app. One-time alarms whose day
     * is over ([now] = the clock's local seconds) are kept, but off.
     */
    fun parse(text: String, now: Long): Parsed? = try {
        val o = JSONObject(text)
        val s = o.getJSONObject("settings")
        require(NEEDED.all { s.has(it) })
        val list = o.getJSONArray("alarms")
        val alarms = (0 until list.length()).map { list.getJSONObject(it) }.map { a ->
            val date = a.optLong("date", 0)
            val passed = date in 1..now
            Alarm(
                a.getInt("id"), a.getBoolean("enabled") && !passed, a.getInt("hour"), a.getInt("minute"),
                a.getInt("days"), a.getBoolean("snooze"), date = if (passed) 0 else date, loud = a.optBoolean("loud")
            )
        }
        require(alarms.all { it.id in 0..15 && it.hour in 0..23 && it.minute in 0..59 })
        Parsed(alarms, s).also {
            // Every value is read once here, so a wrong one stops the restore before the clock is touched.
            it.deviceSettings(DeviceSettings())
            it.snooze(Int.MAX_VALUE)
            it.hourlyBeep(Int.MAX_VALUE)
        }
    } catch (_: Exception) {
        null
    }
}
