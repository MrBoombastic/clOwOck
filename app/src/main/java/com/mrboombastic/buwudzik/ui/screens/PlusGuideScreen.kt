package com.mrboombastic.buwudzik.ui.screens

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ShowChart
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AlarmOff
import androidx.compose.material.icons.filled.Autorenew
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.EventBusy
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.HourglassBottom
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Snooze
import androidx.compose.material.icons.filled.Update
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen

/** One thing the modified firmware adds, and how to use it. */
private data class GuideItem(val icon: ImageVector, @param:StringRes val title: Int, @param:StringRes val body: Int)

private val GUIDE = listOf(
    GuideItem(Icons.Default.BluetoothDisabled, R.string.plus_guide_bt_off_title, R.string.plus_guide_bt_off_body),
    GuideItem(Icons.Default.AlarmOff, R.string.plus_guide_all_alarms_title, R.string.plus_guide_all_alarms_body),
    GuideItem(Icons.Default.Alarm, R.string.plus_guide_alarm1_title, R.string.plus_guide_alarm1_body),
    GuideItem(Icons.Default.Schedule, R.string.plus_guide_set_time_title, R.string.plus_guide_set_time_body),
    GuideItem(Icons.Default.Snooze, R.string.plus_guide_end_alarm_title, R.string.plus_guide_end_alarm_body),
    GuideItem(Icons.AutoMirrored.Filled.VolumeUp, R.string.plus_guide_soft_start_title, R.string.plus_guide_soft_start_body),
    GuideItem(Icons.Default.EventBusy, R.string.plus_guide_skip_title, R.string.plus_guide_skip_body),
    GuideItem(Icons.Default.Snooze, R.string.plus_guide_snooze_title, R.string.plus_guide_snooze_body),
    GuideItem(Icons.Default.Event, R.string.plus_guide_date_alarm_title, R.string.plus_guide_date_alarm_body),
    GuideItem(Icons.Default.HourglassBottom, R.string.plus_guide_timer_title, R.string.plus_guide_timer_body),
    GuideItem(Icons.Default.Update, R.string.plus_guide_calibrate_title, R.string.plus_guide_calibrate_body),
    GuideItem(Icons.Default.Autorenew, R.string.plus_guide_summer_title, R.string.plus_guide_summer_body),
    GuideItem(Icons.Default.NotificationsActive, R.string.plus_guide_hourly_beep_title, R.string.plus_guide_hourly_beep_body),
    GuideItem(Icons.Default.LibraryMusic, R.string.plus_guide_ringtone_title, R.string.plus_guide_ringtone_body),
    GuideItem(Icons.Default.Folder, R.string.plus_guide_phone_ringtones_title, R.string.plus_guide_phone_ringtones_body),
    GuideItem(Icons.AutoMirrored.Filled.ShowChart, R.string.plus_guide_history_title, R.string.plus_guide_history_body),
    GuideItem(Icons.AutoMirrored.Filled.VolumeUp, R.string.plus_guide_volume_title, R.string.plus_guide_volume_body),
    GuideItem(Icons.Default.BugReport, R.string.plus_guide_log_title, R.string.plus_guide_log_body),
    GuideItem(Icons.Default.Lock, R.string.plus_guide_pin_title, R.string.plus_guide_pin_body),
    GuideItem(Icons.Default.RestartAlt, R.string.plus_guide_reset_title, R.string.plus_guide_reset_body),
)

/** What the modified firmware adds, and how to use each addition. */
@Composable
fun PlusGuideScreen(navController: NavController) {
    Scaffold(
        topBar = { StandardTopBar(title = stringResource(R.string.plus_guide_title), navController = navController) }
    ) { padding ->
        AdaptiveScreen(
            contentAlignment = Alignment.TopCenter,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            columnModifier = Modifier
                .padding(horizontal = 16.dp)
                .verticalScroll(rememberScrollState())
        ) {
            Spacer(Modifier.height(8.dp))
            GUIDE.forEach { GuideCard(it) }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun GuideCard(item: GuideItem) {
    OutlinedCard(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
            Icon(
                item.icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(24.dp)
            )
            Spacer(Modifier.width(16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(item.title), style = MaterialTheme.typography.titleSmall)
                Text(
                    stringResource(item.body),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}
