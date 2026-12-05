package com.mrboombastic.buwudzik.widget

import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.os.Build
import androidx.collection.intSetOf
import androidx.core.content.edit
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.mrboombastic.buwudzik.utils.AppLogger

/**
 * Publishes the generated widget picker preview from [SensorGlanceWidget.providePreview].
 *
 * Android 15+ keeps the published preview until the app replaces it and limits how often an app
 * may do so, so it is published once per installed build. A rate-limited attempt is retried the
 * next time this runs. Older versions use the static preview layout instead.
 */
object WidgetPreviewPublisher {
    private const val TAG = "WidgetPreviewPublisher"
    private const val PREFS_NAME = "widget_preview"
    private const val KEY_PUBLISHED_FOR_INSTALL = "published_for_install"

    suspend fun publishIfNeeded(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        // lastUpdateTime changes with every install, including debug builds with the same version.
        val install = appContext.packageManager
            .getPackageInfo(appContext.packageName, 0)
            .lastUpdateTime
        if (prefs.getLong(KEY_PUBLISHED_FOR_INSTALL, 0L) == install) return

        try {
            val result = GlanceAppWidgetManager(appContext).setWidgetPreviews(
                SensorGlanceReceiver::class,
                intSetOf(AppWidgetProviderInfo.WIDGET_CATEGORY_HOME_SCREEN)
            )
            if (result == GlanceAppWidgetManager.SET_WIDGET_PREVIEWS_RESULT_SUCCESS) {
                prefs.edit { putLong(KEY_PUBLISHED_FOR_INSTALL, install) }
                AppLogger.i(TAG, "Widget preview published")
            } else {
                AppLogger.i(TAG, "Widget preview rate limited; will retry later")
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not publish widget preview", e)
        }
    }
}
