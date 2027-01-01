package com.mrboombastic.buwudzik.data

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import com.mrboombastic.buwudzik.widget.SensorWidgetRefresher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stores app-level (non-device-specific) settings.
 */
class SettingsRepository(private val context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("settings_prefs", Context.MODE_PRIVATE)

    init { com.mrboombastic.buwudzik.utils.ClockZone.chosen = prefs.getString("clock_zone", null) }

    companion object {
        private const val KEY_SCAN_MODE = "scan_mode"
        const val DEFAULT_SCAN_MODE = android.bluetooth.le.ScanSettings.SCAN_MODE_BALANCED

        private const val KEY_LANGUAGE = "language"
        private const val KEY_UPDATE_INTERVAL = "update_interval"
        const val DEFAULT_LANGUAGE = "system"

        /**
         * Default widget update interval in minutes.
         * Supported intervals: 15, 30, 45, 60, 120, 240, 480, 720, 1440 minutes
         */
        const val DEFAULT_INTERVAL = 15L

        private const val KEY_SELECTED_APP = "selected_app_package"
        private const val KEY_THEME = "app_theme"
        const val DEFAULT_THEME = "system"

        private const val KEY_LAST_VERSION_CODE = "last_version_code"

        private const val KEY_RINGTONE_BASE_URL = "ringtone_base_url"
        const val DEFAULT_RINGTONE_BASE_URL = "https://qingplus.cleargrass.com/raw/rings"

        private const val KEY_SHOW_WIDGET_ERROR = "show_widget_error"
        const val DEFAULT_SHOW_WIDGET_ERROR = true

        private const val KEY_DEVICE_SHEET_SWIPE_HINT_SHOWN = "device_sheet_swipe_hint_shown"
        private const val KEY_AUTO_UPDATE_CHECK_ENABLED = "auto_update_check_enabled"
        private const val KEY_LAST_AUTO_UPDATE_CHECK_MS = "last_auto_update_check_ms"
        private const val KEY_DISCLAIMER_ACCEPTED = "disclaimer_accepted"
    }

    /**
     * Updates all widgets to reflect setting changes.
     */
    suspend fun updateAllWidgets() = withContext(Dispatchers.IO) {
        SensorWidgetRefresher.updateAll(context)
    }

    /** Connect to the active clock as soon as the app opens. */
    var autoConnectOnOpen: Boolean
        get() = prefs.getBoolean("auto_connect_on_open", true)
        set(value) { prefs.edit { putBoolean("auto_connect_on_open", value) } }

    /** Send the phone's time every time the clock connects (also feeds drift calibration). */
    /** Modified firmware 1.11+: the clock switches its speaker off in silence (no hiss). */
    var speakerGate: Boolean
        get() = prefs.getBoolean("speaker_gate", true)
        set(value) { prefs.edit { putBoolean("speaker_gate", value) } }

    /** Modified firmware: fast link while connected (answers every 10-15 ms, like the original firmware). */
    var linkFast: Boolean
        get() = prefs.getBoolean("link_fast", true)
        set(value) { prefs.edit { putBoolean("link_fast", value) } }

    /** Modified firmware: time between the clock's Bluetooth signals, in ms (how fast the phone finds it). */
    var advertisingMs: Int
        get() = prefs.getInt("advertising_ms", 2500)
        set(value) { prefs.edit { putInt("advertising_ms", value) } }

    /** Minutes the link stays up after leaving the app: 0 = off (default), -1 = always. */
    var backgroundMinutes: Int
        get() = prefs.getInt("background_minutes", 0)
        set(value) { prefs.edit { putInt("background_minutes", value) } }

    /** Temperature alerts in °C; NaN = off. */
    var alertHigh: Float
        get() = prefs.getFloat("alert_high", Float.NaN)
        set(value) { prefs.edit { putFloat("alert_high", value) } }

    var alertLow: Float
        get() = prefs.getFloat("alert_low", Float.NaN)
        set(value) { prefs.edit { putFloat("alert_low", value) } }

    /** One notification per set of batteries when the clock's battery gets low. */
    var alertBattery: Boolean
        get() = prefs.getBoolean("alert_battery", true)
        set(value) { prefs.edit { putBoolean("alert_battery", value) } }

    /** One-time alarms whose date has passed are deleted from the clock when the app reads the alarms. */
    var deletePassedAlarms: Boolean
        get() = prefs.getBoolean("delete_passed_alarms", false)
        set(value) { prefs.edit { putBoolean("delete_passed_alarms", value) } }

    /** App temperature unit: true = °F. Unset = by the phone's region (TempUnits.defaultF). */
    var tempF: Boolean
        get() = if (prefs.contains("temp_f")) prefs.getBoolean("temp_f", false) else TempUnits.defaultF()
        set(value) { prefs.edit { putBoolean("temp_f", value) } }

    /** Ringtones sent at 16 kHz (clearer, about twice as slow to send). Off = 8 kHz. */
    var ringtoneHighQuality: Boolean
        get() = prefs.getBoolean("ringtone_hq", false)
        set(value) { prefs.edit { putBoolean("ringtone_hq", value) } }

    /** Bytes a second of the last ringtone sent, for the time left of the next one. */
    var sendSpeed: Double
        get() = prefs.getFloat("ring_send_speed", com.mrboombastic.buwudzik.utils.SendTime.USUAL.toFloat()).toDouble().coerceIn(300.0, 20_000.0)
        set(value) { prefs.edit { putFloat("ring_send_speed", value.toFloat()) } }

    /** Sound format for the next ringtone (RingFormat name); null = the app picks one that fits. */
    var ringtoneFormat: String?
        get() = prefs.getString("ringtone_format", null)
        set(value) { prefs.edit { putString("ringtone_format", value) } }

    /** Sounds shaped for the clock's small speaker before sending (bass cut, middle softened). */
    var ringtoneSpeakerTuning: Boolean
        get() = prefs.getBoolean("ringtone_speaker_tuning", true)
        set(value) { prefs.edit { putBoolean("ringtone_speaker_tuning", value) } }

    /** The folder for the user's ringtones, as Android names it (see data/RingFolder.kt); null = not chosen. */
    var ringFolder: String?
        get() = prefs.getString("ring_folder", null)
        set(value) { prefs.edit { putString("ring_folder", value) } }

    /** Room for a ringtone and the formats of the clock connected last, for cutting a song while away from it. */
    var lastRingRoom: Long
        get() = prefs.getLong("last_ring_room", 0)
        set(value) { prefs.edit { putLong("last_ring_room", value) } }
    var lastRingFormats: List<String>
        get() = prefs.getString("last_ring_formats", "")!!.split(',').filter { it.isNotEmpty() }
        set(value) { prefs.edit { putString("last_ring_formats", value.joinToString(",")) } }

    var syncTimeOnConnect: Boolean
        get() = prefs.getBoolean("sync_time_on_connect", true)
        set(value) { prefs.edit { putBoolean("sync_time_on_connect", value) } }

    /** Time zone for the clock, null = the phone's. */
    var clockZone: String?
        get() = prefs.getString("clock_zone", null)
        set(value) { prefs.edit { putString("clock_zone", value) }; com.mrboombastic.buwudzik.utils.ClockZone.chosen = value }

    /** Timers waiting on a clock: "mac|alarm id|local seconds it rings". Deleted from the clock once over. */
    var timers: Set<String>
        get() = prefs.getStringSet("timers", emptySet())?.toSet() ?: emptySet()
        set(value) { prefs.edit { putStringSet("timers", value) } }

    /** One-time alarms switched off by "Skip tomorrow's alarms": "mac|alarm id|local seconds it would ring". */
    var skippedOnce: Set<String>
        get() = prefs.getStringSet("skipped_once", emptySet())?.toSet() ?: emptySet()
        set(value) { prefs.edit { putStringSet("skipped_once", value) } }

    /** The clock moves to summer and winter time by itself, also when no phone is near (firmware 1.33+). */
    var autoSummerTime: Boolean
        get() = prefs.getBoolean("auto_summer_time", true)
        set(value) { prefs.edit { putBoolean("auto_summer_time", value) } }

    var lastVersionCode: Int
        get() = prefs.getInt(KEY_LAST_VERSION_CODE, -1)
        set(value) {
            prefs.edit { putInt(KEY_LAST_VERSION_CODE, value) }
        }

    var disclaimerAccepted: Boolean
        get() = prefs.getBoolean(KEY_DISCLAIMER_ACCEPTED, false)
        set(value) {
            prefs.edit { putBoolean(KEY_DISCLAIMER_ACCEPTED, value) }
        }

    var ringtoneBaseUrl: String
        get() = prefs.getString(KEY_RINGTONE_BASE_URL, DEFAULT_RINGTONE_BASE_URL)
            ?: DEFAULT_RINGTONE_BASE_URL
        set(value) {
            val trimmed = value.trim().trimEnd('/')
            prefs.edit {
                putString(KEY_RINGTONE_BASE_URL, trimmed.ifEmpty { DEFAULT_RINGTONE_BASE_URL })
            }
        }

    var scanMode: Int
        get() = prefs.getInt(KEY_SCAN_MODE, DEFAULT_SCAN_MODE)
        set(value) {
            prefs.edit { putInt(KEY_SCAN_MODE, value) }
        }

    var language: String
        get() = prefs.getString(KEY_LANGUAGE, DEFAULT_LANGUAGE) ?: DEFAULT_LANGUAGE
        set(value) {
            prefs.edit { putString(KEY_LANGUAGE, value) }
        }

    var updateInterval: Long
        get() = prefs.getLong(KEY_UPDATE_INTERVAL, DEFAULT_INTERVAL).coerceAtLeast(15)
        set(value) {
            prefs.edit { putLong(KEY_UPDATE_INTERVAL, value.coerceAtLeast(15)) }
        }

    var selectedAppPackage: String?
        get() = prefs.getString(KEY_SELECTED_APP, null)
        set(value) {
            prefs.edit { putString(KEY_SELECTED_APP, value) }
        }

    var theme: String
        get() = prefs.getString(KEY_THEME, DEFAULT_THEME) ?: DEFAULT_THEME
        set(value) {
            prefs.edit { putString(KEY_THEME, value) }
        }

    var showWidgetError: Boolean
        get() = prefs.getBoolean(KEY_SHOW_WIDGET_ERROR, DEFAULT_SHOW_WIDGET_ERROR)
        set(value) {
            prefs.edit { putBoolean(KEY_SHOW_WIDGET_ERROR, value) }
        }

    /** One-time coach mark on home: swipe / chip to open the device switcher sheet. */
    var deviceSheetSwipeHintShown: Boolean
        get() = prefs.getBoolean(KEY_DEVICE_SHEET_SWIPE_HINT_SHOWN, false)
        set(value) {
            prefs.edit { putBoolean(KEY_DEVICE_SHEET_SWIPE_HINT_SHOWN, value) }
        }

    var autoUpdateCheckEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_UPDATE_CHECK_ENABLED, true)
        set(value) {
            prefs.edit { putBoolean(KEY_AUTO_UPDATE_CHECK_ENABLED, value) }
        }

    var lastAutoUpdateCheckMs: Long
        get() = prefs.getLong(KEY_LAST_AUTO_UPDATE_CHECK_MS, 0L)
        set(value) {
            prefs.edit { putLong(KEY_LAST_AUTO_UPDATE_CHECK_MS, value.coerceAtLeast(0L)) }
        }
}
