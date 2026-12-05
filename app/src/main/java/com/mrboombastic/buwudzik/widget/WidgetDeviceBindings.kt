package com.mrboombastic.buwudzik.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import com.mrboombastic.buwudzik.data.DeviceProfileRepository
import com.mrboombastic.buwudzik.data.WidgetPreferencesRepository
import com.mrboombastic.buwudzik.data.normalizedBluetoothMac
import com.mrboombastic.buwudzik.utils.AppLogger

/**
 * Resolves which device a placed sensor widget belongs to.
 *
 * The widget preferences mapping is the primary source. A widget also keeps its MAC in its own
 * Glance state, which survives when the mapping is lost (for example, after the device is removed
 * and added again). In that case the Glance state is used, but only for a device that is still
 * saved, and the mapping is written back so later lookups find it directly.
 */
internal object WidgetDeviceBindings {
    private const val TAG = "WidgetDeviceBindings"

    /** The device MAC of one widget, or null when it shows no saved device. */
    suspend fun macFor(context: Context, glanceId: GlanceId): String? {
        val appWidgetId =
            appWidgetIdOrNull(GlanceAppWidgetManager(context), glanceId) ?: return null
        return resolve(
            context,
            glanceId,
            appWidgetId,
            WidgetPreferencesRepository(context),
            DeviceProfileRepository(context)
        )
    }

    /** Device MACs of all placed sensor widgets. */
    suspend fun allMacs(context: Context): Set<String> {
        val manager = GlanceAppWidgetManager(context)
        val widgetPrefs = WidgetPreferencesRepository(context)
        val profiles = DeviceProfileRepository(context)
        return manager.getGlanceIds(SensorGlanceWidget::class.java)
            .mapNotNullTo(mutableSetOf()) { glanceId ->
                val appWidgetId = appWidgetIdOrNull(manager, glanceId) ?: return@mapNotNullTo null
                resolve(context, glanceId, appWidgetId, widgetPrefs, profiles)
            }
    }

    private suspend fun resolve(
        context: Context,
        glanceId: GlanceId,
        appWidgetId: Int,
        widgetPrefs: WidgetPreferencesRepository,
        profiles: DeviceProfileRepository,
    ): String? {
        widgetPrefs.getDeviceMacForWidget(appWidgetId)
            ?.normalizedBluetoothMac()
            ?.takeIf { it.isNotEmpty() }
            ?.let { return it }

        val stateMac = getAppWidgetState(
            context,
            PreferencesGlanceStateDefinition,
            glanceId
        )[SensorGlanceWidget.KEY_MAC]
            ?.normalizedBluetoothMac()
            ?.takeIf { it.isNotEmpty() }
            ?: return null
        if (profiles.getByMac(stateMac) == null) return null

        widgetPrefs.setDeviceMacForWidget(appWidgetId, stateMac)
        AppLogger.i(TAG, "Restored device binding for widget $appWidgetId")
        return stateMac
    }

    private fun appWidgetIdOrNull(manager: GlanceAppWidgetManager, glanceId: GlanceId): Int? =
        try {
            manager.getAppWidgetId(glanceId)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not resolve AppWidget id for glance", e)
            null
        }
}
