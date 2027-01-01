package com.mrboombastic.buwudzik.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.edit
import com.mrboombastic.buwudzik.MainActivity
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.SensorData
import com.mrboombastic.buwudzik.utils.AppLogger
import java.util.Locale

/**
 * Every saved reading passes here (scan, widget refresh, live link).
 * - Temperature alerts: one notification when the set value is reached; it is armed again
 *   only after the temperature moved back 0.5° (no repeats while it hovers at the line).
 */
object ReadingEvents {
    private const val TAG = "Alerts"
    private const val CHANNEL = "temp_alerts"
    private const val PREFS = "reading_events"
    private const val GAP = 0.5f

    fun onReading(context: Context, d: SensorData) {
        val t = d.temperature.toFloat()
        if (t.isNaN() || (t == 0f && d.humidity == 0.0)) return // no real reading
        val settings = SettingsRepository(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        checkLimit(context, prefs, d, "high", settings.alertHigh) { v -> t >= v }
        checkLimit(context, prefs, d, "low", settings.alertLow) { v -> t <= v }
    }

    private fun checkLimit(context: Context, prefs: android.content.SharedPreferences, d: SensorData, kind: String,
                      limit: Float, reached: (Float) -> Boolean) {
        val key = "active_$kind"
        val t = d.temperature.toFloat()
        if (limit.isNaN()) { if (prefs.getBoolean(key, false)) prefs.edit { putBoolean(key, false) }; return }
        val active = prefs.getBoolean(key, false)
        if (!active && reached(limit)) {
            prefs.edit { putBoolean(key, true) }
            AppLogger.i(TAG, "$kind reached: ${fmt(t)} (set ${fmt(limit)}), notify")
            notify(context, kind, t, limit)
        } else if (active) {
            val back = if (kind == "high") t <= limit - GAP else t >= limit + GAP
            if (back) { prefs.edit { putBoolean(key, false) }; AppLogger.i(TAG, "$kind back to normal: ${fmt(t)}") }
        }
    }

    /** What to do with a fresh battery reading; [told] = this set of batteries was already reported. */
    internal enum class BatteryStep { NOTHING, NOTIFY, NEW_BATTERIES }

    /**
     * Raw 0-100 % is 2.2-3.0 V. Regular: 25 % = 2.4 V, where the clock shows its own battery sign.
     * Rechargeable cells stay near 2.4-2.5 V most of their charge, so they are reported at 2.3 V.
     * Lithium drops fast at its end, so it is reported early, at 2.8 V (75 %).
     * A new report only after 60 % (2.7 V; lithium: 3.0 V) was seen: only fresh or charged batteries reach that.
     */
    internal fun batteryStep(raw: Int, type: String, told: Boolean): BatteryStep = when {
        raw !in 0..100 -> BatteryStep.NOTHING
        told -> if (raw >= (if (type == BatteryType.LITHIUM) 100 else 60)) BatteryStep.NEW_BATTERIES else BatteryStep.NOTHING
        raw <= (when (type) { BatteryType.NIMH -> 12; BatteryType.LITHIUM -> 75; else -> 25 }) -> BatteryStep.NOTIFY
        else -> BatteryStep.NOTHING
    }

    /** [raw] must come from the clock just now, never a stored value. */
    @Synchronized
    fun onBattery(context: Context, mac: String, raw: Int, type: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "battery_told_" + mac.lowercase(Locale.ROOT)
        when (batteryStep(raw, type, prefs.getBoolean(key, false))) {
            BatteryStep.NOTHING -> return
            BatteryStep.NEW_BATTERIES -> { prefs.edit { putBoolean(key, false) }; AppLogger.i(TAG, "battery fine again: $raw%") }
            BatteryStep.NOTIFY -> {
                if (!SettingsRepository(context).alertBattery) return
                if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                    AppLogger.w(TAG, "battery low ($raw%), notifications are blocked"); return
                }
                prefs.edit { putBoolean(key, true) }
                AppLogger.i(TAG, "battery low: $raw%, notify once")
                notifyBattery(context)
            }
        }
    }

    private fun notifyBattery(context: Context) {
        val channel = "battery_alert"
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(channel) == null) nm.createNotificationChannel(NotificationChannel(channel,
            context.getString(R.string.notify_battery_channel), NotificationManager.IMPORTANCE_DEFAULT))
        val text = context.getString(R.string.notify_battery_text)
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_notify_battery)
            .setContentTitle(context.getString(R.string.notify_battery_title)).setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open).setAutoCancel(true).build()
        try { NotificationManagerCompat.from(context).notify(703, n) }
        catch (e: SecurityException) { AppLogger.w(TAG, "notification blocked: no permission") }
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.1f°", v)

    private fun notify(context: Context, kind: String, t: Float, limit: Float) {
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL,
                context.getString(R.string.notify_temp_channel), NotificationManager.IMPORTANCE_HIGH))
        }
        val f = SettingsRepository(context).tempF
        val temp = "\u2066" + String.format(Locale.getDefault(), "%.1f%s", TempUnits.show(t, f), TempUnits.symbol(f)) + "\u2069"
        val title = context.getString(if (kind == "high") R.string.notify_temp_hot else R.string.notify_temp_cold, temp)
        val shown = TempUnits.show(limit, f).let { if (f) String.format(Locale.US, "%.0f%s", it, TempUnits.symbol(f)) else String.format(Locale.US, "%.1f%s", it, TempUnits.symbol(f)) }
        val text = context.getString(R.string.notify_temp_text, "\u2066$shown\u2069")
        val open = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notify_temp)
            .setContentTitle(title).setContentText(text)
            .setContentIntent(open).setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(if (kind == "high") 701 else 702, n)
        } catch (e: SecurityException) {
            AppLogger.w(TAG, "notification blocked: no permission")
        }
    }
}
