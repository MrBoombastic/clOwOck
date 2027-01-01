package com.mrboombastic.buwudzik.ui.screens

import android.content.res.Resources
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.audio.RingFormat
import com.mrboombastic.buwudzik.device.ClockLogEntry
import com.mrboombastic.buwudzik.device.FirmwareFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The CGD1+ firmware built into the app (assets/cgd1_plus.bin), as its order number. Update with every new firmware.
 * Order number = the clock's status format - 8: 1 = format 9 ("1"), 2 = format 10 ("1.1"), … 41 = format 49 ("1.40");
 * 0 = earlier test versions.
 */
const val BUNDLED_VERSION = 47

/** Name of the firmware file built into the app. */
const val BUNDLED_FIRMWARE_ASSET = "cgd1_plus.bin"

/** Shown name of a firmware order number: 1 -> "1", 2 -> "1.1", 3 -> "1.2"… */
fun versionLabel(order: Int?): String = when (order) {
    null, 0 -> "0"
    1 -> "1"
    else -> "1.${order - 1}"
}

/** The modified firmware's order number from the clock's status format (null = unknown, 0 = a test version). */
fun friendlyVersion(format: Int?): Int? = when {
    format == null -> null
    format >= 9 -> format - 8
    else -> 0
}

/** "Modified · version 1.38" from the clock's status format. */
fun friendlyBuild(res: Resources, format: Int?): String {
    val v = friendlyVersion(format)
    return when (v) {
        null -> res.getString(R.string.tools_fw_modified)
        0 -> res.getString(R.string.tools_fw_modified_test)
        else -> res.getString(R.string.tools_fw_modified_version, versionLabel(v))
    }
}

/** What a firmware file is, checked before anything is sent (null = not for this clock). */
fun describeFirmware(res: Resources, data: ByteArray): String? = when (FirmwareFile.kind(data)) {
    FirmwareFile.Kind.MODIFIED -> res.getString(R.string.tools_fw_kind_modified)
    FirmwareFile.Kind.ORIGINAL -> res.getString(R.string.tools_fw_kind_original)
    null -> null
}

/** Time of a clock log entry. The clock counts local time, so it is shown without another offset. */
fun clockLocalTime(epoch: Long): String {
    if (epoch <= 0) return "--"
    val f = SimpleDateFormat("dd.MM HH:mm", Locale.US)
    f.timeZone = TimeZone.getTimeZone("UTC")
    return f.format(Date(epoch * 1000))
}

/** One line of the clock's event log, in the app's language. */
fun clockLogText(res: Resources, e: ClockLogEntry): String {
    fun s(id: Int, vararg args: Any): String = res.getString(id, *args)
    fun signed(v: Int) = v.toByte().toInt()
    fun hm(h: Int, m: Int) = "%02d:%02d".format(Locale.US, h, m)
    fun onOff(on: Boolean, onId: Int, offId: Int) = s(if (on) onId else offId)
    return when (e.type) {
        1 -> buildString {
            append(s(R.string.log_started))
            if (e.a == 1) append(" (").append(s(R.string.log_started_bt_5min)).append(")")
            val memory = when (e.b) {
                1 -> R.string.log_settings_empty
                2 -> R.string.log_settings_other
                3 -> R.string.log_settings_repaired
                4 -> R.string.log_settings_renewed
                else -> null
            }
            if (memory != null) append(" · ").append(s(memory))
        }
        2 -> when (e.b) {
            3 -> s(R.string.log_alarm_skipped, e.a + 1)
            2 -> s(R.string.log_alarm_rang_again, e.a + 1)
            else -> s(R.string.log_alarm_rang, e.a + 1)
        }
        3 -> onOff(e.a == 1, R.string.log_alarm_stopped_button, R.string.log_alarm_stopped_itself)
        25 -> res.getQuantityString(R.plurals.log_button_touched, e.a, e.a)
        4 -> onOff(e.a == 1, R.string.log_all_alarms_on, R.string.log_all_alarms_off)
        5 -> buildString {
            append(onOff(e.a == 1, R.string.log_bluetooth_on, R.string.log_bluetooth_off))
            val why = when (e.b) {
                1 -> R.string.log_reason_button
                2 -> R.string.log_reason_5min
                3 -> R.string.log_reason_app
                else -> null
            }
            if (why != null) append(" (").append(s(why)).append(")")
        }
        6 -> s(R.string.log_alarm1_set_button, hm(e.a, e.b))
        7 -> s(R.string.log_time_set_button, hm(e.a, e.b))
        8 -> s(R.string.log_time_from_phone, signed(e.a))
        9 -> s(R.string.log_self_corrected, (if (signed(e.a) > 0) "+" else "") + signed(e.a))
        10 -> s(R.string.log_factory_reset)
        11 -> {
            val minutes = res.getQuantityString(R.plurals.log_minutes, e.b, e.b)
            s(if (e.a and 1 == 1) R.string.log_snooze_settings_on else R.string.log_snooze_settings_off, minutes)
        }
        12 -> onOff(e.a == 1, R.string.log_alarm1_snooze_on, R.string.log_alarm1_snooze_off)
        13 -> if (e.a == 0xff) s(R.string.log_alarm_off_app, e.b + 1) else s(R.string.log_alarm_set_app, hm(e.a, e.b))
        14 -> s(R.string.log_setting_changed)
        16 -> onOff(e.a == 1, R.string.log_history_on, R.string.log_history_off)
        18 -> s(R.string.log_ring_found_again)
        26 -> s(R.string.log_ring_taken_over)
        27 -> s(R.string.log_ring_repaired_after_original)
        20 -> s(R.string.log_rang_on_request)
        23 -> s(if (signed(e.a) > 0) R.string.log_summer_time else R.string.log_winter_time)
        24 -> {
            val codec = RingFormat.entries.firstOrNull { it.codec == e.b }?.label?.substringBefore(" ·") ?: e.b.toString()
            s(R.string.log_ring_late, "%.2f".format(Locale.US, e.a / 100.0).trimEnd('0').trimEnd('.'), codec)
        }
        22 -> s(
            when (e.a) {
                1 -> R.string.log_ended_two_clicks
                2 -> R.string.log_end_beeped
                else -> R.string.log_ended_hold
            }
        )
        21 -> s(
            when (e.a) {
                0 -> R.string.log_pin_off
                1 -> R.string.log_pin_set
                else -> R.string.log_pin_wrong
            }
        )
        19 -> s(
            R.string.log_digit_darkness, s(
                when (e.a) {
                    0 -> R.string.log_darkness_normal
                    1 -> R.string.log_darkness_darker
                    else -> R.string.log_darkness_darkest
                }
            )
        )
        17 -> s(
            R.string.log_beeped_instead, s(
                when (e.a) {
                    1 -> R.string.log_beep_no_memory
                    2 -> R.string.log_beep_no_ringtone
                    3 -> R.string.log_beep_memory_busy
                    4 -> R.string.log_beep_unreadable
                    else -> R.string.log_beep_damaged
                }
            )
        )
        15 -> s(if (e.a == 1) R.string.log_update_started else R.string.log_update_not_finished)
        else -> s(R.string.log_event, e.type, e.a, e.b)
    }
}
