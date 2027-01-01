package com.mrboombastic.buwudzik.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AlarmOff
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.EventBusy
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.Alarm
import com.mrboombastic.buwudzik.ui.components.ConfirmDialog
import com.mrboombastic.buwudzik.utils.AlarmTimes
import com.mrboombastic.buwudzik.utils.ClockZone
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.delay
import java.time.ZoneOffset

/** Home while connected: the next alarm, quick switches, skipping a day and the firmware offer. */
@Composable
fun HomeClockSection(viewModel: MainViewModel, onOpenAlarms: () -> Unit, onOpenTools: () -> Unit, onMessage: (String) -> Unit) {
    val res = LocalResources.current
    val alarms by viewModel.alarms.collectAsState()
    val settings by viewModel.deviceSettings.collectAsState()
    val status by viewModel.clockStatus.collectAsState()
    val busyLink by viewModel.isBusy.collectAsState()
    val updating by viewModel.updating.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var confirmOff by remember { mutableStateOf(false) }
    val failed = stringResource(R.string.action_failed_move_closer)

    val known = settings != null
    val allOff = settings?.masterAlarmDisabled == true
    val idle = !busy && !busyLink && !updating

    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
        NextAlarmCard(alarms, viewModel.timerOf(alarms), allOff, reading = !known, onClick = onOpenAlarms)

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
            val canOff = !viewModel.originalFirmware && (status?.format ?: 0) >= 2
            QuickTile(
                modifier = Modifier.weight(1f),
                icon = Icons.Default.Bluetooth,
                title = stringResource(R.string.home_clock_bluetooth),
                state = if (viewModel.originalFirmware) stringResource(R.string.home_bt_always_on)
                else stringResource(R.string.home_bt_on_tap_off),
                active = true,
                enabled = idle && canOff
            ) { confirmOff = true }
            QuickTile(
                modifier = Modifier.weight(1f),
                icon = if (allOff) Icons.Default.AlarmOff else Icons.Default.Alarm,
                title = stringResource(R.string.home_all_alarms),
                state = when {
                    !known -> "-"
                    !allOff -> stringResource(R.string.home_alarms_on_tap_off)
                    else -> stringResource(R.string.home_alarms_off_tap_on)
                },
                active = known && !allOff,
                enabled = known && idle
            ) {
                val st = settings ?: return@QuickTile
                busy = true
                viewModel.updateDeviceSettings(st.copy(masterAlarmDisabled = !allOff)) { r ->
                    busy = false
                    if (r.isFailure) onMessage(failed)
                }
            }
        }

        SkipDayCard(viewModel, alarms, known, allOff, busy = !idle) { day, on ->
            busy = true
            viewModel.skipDay(day, on) { r ->
                busy = false
                if (r.isFailure) onMessage(failed)
            }
        }

        if (viewModel.originalFirmware) {
            Card(
                onClick = onOpenTools,
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SystemUpdate, contentDescription = null)
                    Spacer(Modifier.width(16.dp))
                    Column {
                        Text(stringResource(R.string.home_install_plus), style = MaterialTheme.typography.titleMedium)
                        Text(stringResource(R.string.home_install_plus_desc), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }

    if (confirmOff) {
        ConfirmDialog(
            title = stringResource(R.string.home_bt_off_title),
            text = stringResource(R.string.home_bt_off_text),
            confirm = stringResource(R.string.home_bt_off_confirm),
            onDismiss = { confirmOff = false }
        ) {
            confirmOff = false
            busy = true
            viewModel.clockAction({
                requestBluetoothOff(true)
                viewModel.stopActiveConnection()
            }) { r ->
                busy = false
                onMessage(if (r.isSuccess) res.getString(R.string.home_bt_off_done) else failed)
            }
        }
    }
}

@Composable
private fun QuickTile(
    modifier: Modifier,
    icon: ImageVector,
    title: String,
    state: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    ElevatedCard(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier,
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            contentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
            disabledContainerColor = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer,
            disabledContentColor = if (active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
        )
    ) {
        Column(Modifier.padding(16.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp))
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(state, style = MaterialTheme.typography.bodySmall, modifier = Modifier.alpha(0.8f), minLines = 2)
        }
    }
}

@Composable
private fun NextAlarmCard(alarms: List<Alarm>, timer: Alarm?, allOff: Boolean, reading: Boolean, onClick: () -> Unit) {
    var now by remember { mutableLongStateOf(ClockZone.local()) }
    LaunchedEffect(timer) {
        while (true) { now = ClockZone.local(); delay(if (timer != null) 250 else 5_000) }
    }
    val next = if (reading) null else alarms
        .filter { !allOff || it.timer }
        .mapNotNull { a -> AlarmTimes.next(a, now)?.let { a to it } }
        .minByOrNull { it.second }
    val at = next?.second
    val counting = next != null && next.first.id == timer?.id

    ElevatedCard(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(20.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (counting) R.string.timer_title else R.string.home_next_alarm),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (at == null) {
                    Text(
                        when {
                            reading -> "-"
                            allOff -> stringResource(R.string.home_all_alarms_off)
                            else -> stringResource(R.string.home_no_next_alarm)
                        },
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold
                    )
                } else {
                    Text(
                        if (counting) AlarmTimes.countdown((at - now).coerceAtLeast(0)) else AlarmTexts.time(at),
                        style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold
                    )
                    val mins = (at - now).coerceAtLeast(0) / 60
                    val today = now / 86_400
                    val day = when (at / 86_400 - today) {
                        0L -> stringResource(R.string.home_today)
                        1L -> stringResource(R.string.home_tomorrow)
                        else -> AlarmTexts.date(at)
                    }
                    Text(
                        if (counting) stringResource(R.string.timer_rings_at, AlarmTexts.time(at))
                        else day + " · " + stringResource(R.string.home_in_hours_minutes, mins / 60, mins % 60),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            Icon(
                if (counting) Icons.Default.Timer else if (allOff) Icons.Default.AlarmOff else Icons.Default.Alarm,
                contentDescription = null,
                tint = if (allOff && !counting) MaterialTheme.colorScheme.outline else MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(40.dp)
            )
        }
    }
}

@Composable
private fun SkipDayCard(
    viewModel: MainViewModel,
    alarms: List<Alarm>,
    known: Boolean,
    allOff: Boolean,
    busy: Boolean,
    onChange: (java.time.LocalDate, Boolean) -> Unit
) {
    var now by remember { mutableStateOf(ClockZone.now()) }
    LaunchedEffect(Unit) {
        while (true) { now = ClockZone.now(); delay(5_000) }
    }
    val s = viewModel.skipDayOf(alarms, now)
    // Only when there is something to skip, on a clock that can.
    if (!known || viewModel.originalFirmware || allOff || s.count == 0 || !viewModel.canSkip) return
    val date = AlarmTexts.date(s.day.atTime(12, 0).toEpochSecond(ZoneOffset.UTC))
    val why = s.after?.let { stringResource(R.string.home_skip_after, AlarmTexts.time(it)) }
    val usable = why == null

    Card(
        onClick = { if (!busy && usable) onChange(s.day, !s.on) },
        enabled = usable && !busy,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.EventBusy, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (s.isToday) R.string.home_skip_today else R.string.home_skip_tomorrow),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    why ?: (date + " · " + pluralStringResource(R.plurals.alarm_count, s.count, s.count)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = s.on, onCheckedChange = { onChange(s.day, it) }, enabled = usable && !busy)
        }
    }
}
