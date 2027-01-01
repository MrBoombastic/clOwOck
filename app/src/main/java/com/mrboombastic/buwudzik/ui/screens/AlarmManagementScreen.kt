package com.mrboombastic.buwudzik.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.device.Alarm
import com.mrboombastic.buwudzik.ui.components.ChoiceDialog
import com.mrboombastic.buwudzik.ui.components.ConfirmDialog
import com.mrboombastic.buwudzik.ui.components.CustomSnackbarHost
import com.mrboombastic.buwudzik.ui.components.NavCard
import com.mrboombastic.buwudzik.ui.components.SimpleTimePickerDialog
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.components.TimerDialog
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.ui.utils.BluetoothUtils
import com.mrboombastic.buwudzik.utils.AlarmTimes
import com.mrboombastic.buwudzik.utils.ClockZone
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

private const val MAX_ALARMS = 16

@Composable
fun AlarmManagementScreen(navController: NavController, viewModel: MainViewModel) {
    val context = LocalContext.current
    val res = LocalResources.current
    val coroutineScope = rememberCoroutineScope()

    val isBluetoothEnabled = BluetoothUtils.isBluetoothEnabled(context)
    val hasPermissions = remember { BluetoothUtils.hasBluetoothPermissions(context) }

    val alarms by viewModel.alarms.collectAsState()
    val deviceConnected by viewModel.deviceConnected.collectAsState()
    val deviceSettings by viewModel.deviceSettings.collectAsState()
    val clockStatus by viewModel.clockStatus.collectAsState()
    val snooze by viewModel.snooze.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    var isUpdating by remember { mutableStateOf(false) }
    var selectedAlarm by remember { mutableStateOf<Alarm?>(null) }
    var timerAsk by remember { mutableStateOf<String?>(null) } // "pick", "own", "off"

    // The clock's time goes on while the page is open.
    var now by remember { mutableLongStateOf(ClockZone.local()) }
    LaunchedEffect(Unit) {
        while (true) { now = ClockZone.local(); delay(250) }
    }

    // Settings may be missing if the post-connect read failed (busy GATT queue), so retry here.
    LaunchedEffect(deviceConnected, deviceSettings == null) {
        if (deviceConnected && deviceSettings == null) viewModel.reloadDeviceSettings()
    }

    val alarmUpdatedMsg = stringResource(R.string.alarm_updated_msg)
    val alarmDeletedMsg = stringResource(R.string.alarm_deleted_msg)
    val errorPrefixMsg = stringResource(R.string.error_prefix)

    fun show(text: String, long: Boolean = false) {
        coroutineScope.launch {
            snackbarHostState.showSnackbar(text, duration = if (long) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }

    fun failed(r: Result<*>) = show(String.format(errorPrefixMsg, r.exceptionOrNull()?.message ?: "Unknown"), long = true)

    fun save(alarm: Alarm, done: String? = String.format(alarmUpdatedMsg, alarm.id + 1)) {
        isUpdating = true
        viewModel.updateAlarm(alarm) { result ->
            isUpdating = false
            if (result.isSuccess) done?.let { show(it) } else failed(result)
        }
    }

    fun setMaster(on: Boolean, then: (() -> Unit)? = null) {
        val st = deviceSettings ?: return
        isUpdating = true
        viewModel.updateDeviceSettings(st.copy(masterAlarmDisabled = !on)) { result ->
            isUpdating = false
            if (result.isFailure) show(res.getString(R.string.action_failed_move_closer), long = true) else then?.invoke()
        }
    }

    fun startTimer(seconds: Int) {
        timerAsk = null
        isUpdating = true
        viewModel.startTimer(seconds, res.getString(R.string.timer_title)) { result ->
            isUpdating = false
            result.fold(
                onSuccess = { at -> show(res.getString(R.string.timer_started, AlarmTexts.time(at))) },
                onFailure = { e ->
                    if (e is IllegalStateException) show(res.getString(R.string.max_alarms_message)) else failed(result)
                }
            )
        }
    }

    val masterOff = deviceSettings?.masterAlarmDisabled == true
    val timer = viewModel.timerOf(alarms)
    val format = clockStatus?.format ?: 0
    val original = viewModel.originalFirmware

    selectedAlarm?.let { alarm ->
        AlarmEditDialog(
            alarm = alarm,
            canDelete = alarms.any { it.id == alarm.id },
            dateCapable = !original && format >= 4,
            skipWhy = when {
                viewModel.canSkip -> null
                original -> stringResource(R.string.needs_plus_firmware)
                else -> stringResource(R.string.needs_clock_firmware, "1.43")
            },
            softStart = snooze?.gentle?.takeIf { it > 0 },
            softWhy = if (viewModel.canLoud) null else stringResource(R.string.needs_clock_firmware, "1.44"),
            onDismiss = { selectedAlarm = null },
            onSave = { updated ->
                selectedAlarm = null
                save(updated.copy(timer = false))
            },
            onDelete = {
                selectedAlarm = null
                isUpdating = true
                viewModel.deleteAlarm(alarm.id) { result ->
                    isUpdating = false
                    if (result.isSuccess) show(String.format(alarmDeletedMsg, alarm.id + 1)) else failed(result)
                }
            })
    }

    when (timerAsk) {
        "pick" -> {
            val choices = listOf(5, 10, 15, 20, 30, 45, 60)
            val options = choices.map { m ->
                "m$m" to AlarmTexts.timerChoice(res, m) + " · " + AlarmTexts.time(ClockZone.timerAt(m * 60, viewModel.timersExact, now))
            } + ("own" to stringResource(R.string.timer_other)) +
                (if (timer != null) listOf("stop" to stringResource(R.string.timer_cancel)) else emptyList())
            ChoiceDialog(stringResource(R.string.timer_ring_in), options, null, onDismiss = { timerAsk = null }) { key ->
                when {
                    key == "own" -> timerAsk = "own"
                    key == "stop" -> {
                        timerAsk = null
                        timer?.let { t -> viewModel.deleteAlarm(t.id) { r -> if (r.isFailure) failed(r) } }
                    }
                    else -> startTimer(key.drop(1).toInt() * 60)
                }
            }
        }

        "own" -> TimerDialog(
            exact = viewModel.timersExact,
            whyNoSeconds = if (original) stringResource(R.string.timer_seconds_need_plus)
            else stringResource(R.string.timer_seconds_need_fw, "1.42"),
            onDismiss = { timerAsk = null },
            onStart = ::startTimer
        )

        "off" -> ConfirmDialog(
            title = stringResource(R.string.timer_needs_all_on_title),
            text = stringResource(R.string.timer_needs_all_on_text),
            confirm = stringResource(R.string.turn_on),
            onDismiss = { timerAsk = null }
        ) { timerAsk = null; setMaster(true) { timerAsk = "pick" } }
    }

    Scaffold(
        topBar = {
            StandardTopBar(
                title = stringResource(R.string.alarm_management_title),
                navController = navController,
                showProgress = isUpdating
            )
        },
        floatingActionButton = {
            if (deviceConnected && hasPermissions) {
                val canAdd = !isUpdating && selectedAlarm == null
                FloatingActionButton(
                    onClick = {
                        if (!canAdd) return@FloatingActionButton
                        val newId = (0 until MAX_ALARMS).firstOrNull { id -> alarms.none { it.id == id } }
                        if (newId == null) show(res.getString(R.string.max_alarms_message))
                        else selectedAlarm = Alarm(
                            id = newId, enabled = true, hour = 7, minute = 0, days = 0,
                            snooze = snooze?.on ?: true
                        )
                    },
                    containerColor = if (canAdd) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (canAdd) MaterialTheme.colorScheme.onPrimaryContainer
                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                ) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.add_alarm_desc))
                }
            }
        }, snackbarHost = { CustomSnackbarHost(snackbarHostState) }) { padding ->
        AdaptiveScreen(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            columnModifier = Modifier.padding(horizontal = 16.dp),
            maxWidth = 720.dp,
            contentAlignment = Alignment.TopCenter,
            verticalArrangement = Arrangement.Top
        ) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Top
            ) {
                when {
                    !isBluetoothEnabled -> ErrorText(stringResource(R.string.setup_enable_bluetooth))
                    !hasPermissions -> ErrorText(stringResource(R.string.bluetooth_perms_msg))
                    !deviceConnected -> ErrorText(stringResource(R.string.connect_first_msg))
                    else -> {
                        val shown = alarms
                            .filter { it.id != timer?.id && !it.timer }
                            .sortedBy { it.hour * 60 + it.minute }
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            contentPadding = PaddingValues(bottom = 88.dp)
                        ) {
                            item {
                                MasterCard(
                                    known = deviceSettings != null,
                                    on = !masterOff,
                                    enabled = !isUpdating,
                                    onChange = { setMaster(it) }
                                )
                            }
                            item {
                                TimerCard(
                                    timer = timer,
                                    now = now,
                                    paused = timer != null && masterOff && !timer.timer,
                                    enabled = !isUpdating,
                                    onClick = { timerAsk = if (!masterOff || viewModel.timersAlone) "pick" else "off" },
                                    onCancel = { t -> viewModel.deleteAlarm(t.id) { r -> if (r.isFailure) failed(r) } }
                                )
                            }
                            if (shown.isEmpty()) item {
                                Text(
                                    text = stringResource(R.string.no_alarms_msg),
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                            items(shown, key = { it.id }) { alarm ->
                                AlarmCard(
                                    alarm = alarm,
                                    now = now,
                                    enabled = !isUpdating,
                                    paused = masterOff,
                                    onToggle = { on ->
                                        val passed = on && AlarmTimes.passed(alarm, now)
                                        // A one-time alarm whose date has passed rings at its next time.
                                        val next = if (passed) AlarmTimes.nextRing(alarm.hour, alarm.minute, now) else alarm.date
                                        save(
                                            alarm.copy(enabled = on, timer = false, skip = 0, date = next),
                                            if (passed) res.getString(R.string.alarm_date_passed_set, AlarmTexts.date(next))
                                            else String.format(alarmUpdatedMsg, alarm.id + 1)
                                        )
                                    },
                                    onEdit = { selectedAlarm = alarm })
                            }
                            item {
                                Spacer(Modifier.height(8.dp))
                                NavCard(
                                    title = stringResource(R.string.alarm_settings_title),
                                    subtitle = stringResource(R.string.alarm_settings_desc)
                                ) { navController.navigate("device-settings/alarms") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ErrorText(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.padding(16.dp)
    )
}

@Composable
private fun MasterCard(known: Boolean, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.master_alarm_label),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = when {
                        !known -> "-"
                        on -> stringResource(R.string.master_alarm_on)
                        else -> stringResource(R.string.master_alarm_off_paused)
                    },
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Switch(checked = known && on, onCheckedChange = onChange, enabled = known && enabled)
        }
    }
}

@Composable
private fun TimerCard(
    timer: Alarm?,
    now: Long,
    paused: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onCancel: (Alarm) -> Unit
) {
    Card(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.Default.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.timer_title), style = MaterialTheme.typography.titleMedium)
                if (timer != null) {
                    val at = AlarmTimes.next(timer, now) ?: timer.date
                    Text(
                        if (paused) stringResource(R.string.timer_paused)
                        else stringResource(R.string.timer_rings_at, AlarmTexts.time(at)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    Text(
                        stringResource(R.string.timer_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (timer != null) {
                val at = AlarmTimes.next(timer, now) ?: timer.date
                Text(
                    AlarmTimes.countdown((at - now).coerceAtLeast(0)),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = { onCancel(timer) }, enabled = enabled) {
                    Icon(Icons.Default.Close, contentDescription = stringResource(R.string.timer_cancel))
                }
            }
        }
    }
}

@Composable
fun AlarmCard(alarm: Alarm, now: Long, enabled: Boolean, paused: Boolean, onToggle: (Boolean) -> Unit, onEdit: () -> Unit) {
    val res = LocalResources.current
    val details = listOfNotNull(
        AlarmTexts.whenText(res, alarm, now),
        stringResource(R.string.alarm_snooze_short).takeIf { alarm.snooze },
        stringResource(R.string.alarm_skips, AlarmTexts.date(alarm.skip)).takeIf { alarm.enabled && alarm.skip > now }
    ).joinToString(" · ")

    Card(
        modifier = Modifier.fillMaxWidth(),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        onClick = onEdit,
        enabled = enabled
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
                .alpha(if (paused) 0.6f else 1f),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                if (alarm.title.isNotBlank()) {
                    Text(
                        text = alarm.title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                }
                Text(
                    text = alarm.getTimeString(),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = details,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Switch(checked = alarm.enabled, onCheckedChange = onToggle, enabled = enabled)
        }
    }
}

@Composable
private fun DialogSwitchRow(title: String, subtitle: String?, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .alpha(if (enabled) 1f else 0.5f),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            if (subtitle != null) Text(
                subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlarmEditDialog(
    alarm: Alarm,
    canDelete: Boolean,
    onDismiss: () -> Unit,
    /** The clock takes a date for a one-time alarm (modified firmware). */
    dateCapable: Boolean = false,
    /** Why "Skip next" can't be used; null = it can. */
    skipWhy: String? = null,
    /** Seconds of the soft start chosen in the clock's sound settings; null = off there, so no line for it. */
    softStart: Int? = null,
    softWhy: String? = null,
    onSave: (Alarm) -> Unit,
    onDelete: () -> Unit
) {
    val res = LocalResources.current
    var selectedHour by remember { mutableIntStateOf(alarm.hour) }
    var selectedMinute by remember { mutableIntStateOf(alarm.minute) }
    var selectedDays by remember { mutableIntStateOf(alarm.days) }
    var snoozeEnabled by remember { mutableStateOf(alarm.snooze) }
    var skipNext by remember { mutableStateOf(alarm.enabled && alarm.skip > ClockZone.local()) }
    var soft by remember { mutableStateOf(!alarm.loud) }
    var alarmTitle by remember { mutableStateOf(alarm.title) }
    var showTimePicker by remember { mutableStateOf(false) }
    var showDatePicker by remember { mutableStateOf(false) }
    var selectedDate by remember {
        mutableStateOf(
            if (alarm.date > ClockZone.local()) LocalDateTime.ofEpochSecond(alarm.date, 0, ZoneOffset.UTC).toLocalDate() else null
        )
    }
    var now by remember { mutableLongStateOf(ClockZone.local()) }
    LaunchedEffect(Unit) {
        while (true) { delay(5_000); now = ClockZone.local() }
    }
    val chosenAt = selectedDate?.takeIf { selectedDays == 0 }
        ?.atTime(selectedHour, selectedMinute)?.toEpochSecond(ZoneOffset.UTC) ?: 0L
    val datePassed = chosenAt != 0L && chosenAt <= now
    val canSkip = skipWhy == null && selectedDays != 0

    // A skip that is already set stays at its time, also when the alarm rings before it (firmware 1.44).
    fun skipAt(t: Long) =
        if (alarm.enabled && alarm.skip > t && selectedHour == alarm.hour && selectedMinute == alarm.minute && selectedDays == alarm.days) alarm.skip
        else AlarmTimes.nextOnDays(selectedHour, selectedMinute, selectedDays, t)

    if (showDatePicker) {
        val today = ClockZone.now().toLocalDate()
        val state = rememberDatePickerState(
            initialSelectedDateMillis = (selectedDate ?: today).toEpochDay() * 86_400_000L,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis / 86_400_000L >= today.toEpochDay()
                override fun isSelectableYear(year: Int) = year >= today.year
            })
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(enabled = state.selectedDateMillis != null, onClick = {
                    state.selectedDateMillis?.let { selectedDate = LocalDate.ofEpochDay(it / 86_400_000L); selectedDays = 0 }
                    showDatePicker = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = { TextButton(onClick = { showDatePicker = false }) { Text(stringResource(R.string.cancel)) } }
        ) { DatePicker(state = state) }
    }

    if (showTimePicker) {
        val timePickerState = rememberTimePickerState(
            initialHour = selectedHour, initialMinute = selectedMinute, is24Hour = true
        )
        SimpleTimePickerDialog(
            onDismiss = { showTimePicker = false },
            title = stringResource(R.string.select_time_title),
            onConfirm = {
                selectedHour = timePickerState.hour
                selectedMinute = timePickerState.minute
                showTimePicker = false
            },
            timePickerState = timePickerState
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.edit_alarm_title, alarm.id + 1)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                OutlinedButton(
                    onClick = { showTimePicker = true },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = 16.dp)
                ) {
                    Text(AlarmTexts.time(selectedHour, selectedMinute), style = MaterialTheme.typography.headlineLarge)
                }

                Spacer(modifier = Modifier.height(16.dp))

                OutlinedTextField(
                    value = alarmTitle,
                    onValueChange = { alarmTitle = it },
                    label = { Text(stringResource(R.string.alarm_title_label)) },
                    placeholder = { Text(stringResource(R.string.alarm_title_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Spacer(modifier = Modifier.height(24.dp))

                Text(
                    text = stringResource(R.string.repeat_on_label),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(bottom = 12.dp)
                )

                val days = listOf(
                    stringResource(R.string.day_mon), stringResource(R.string.day_tue),
                    stringResource(R.string.day_wed), stringResource(R.string.day_thu),
                    stringResource(R.string.day_fri), stringResource(R.string.day_sat),
                    stringResource(R.string.day_sun)
                )
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    days.indices.chunked(4).forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth()) {
                            row.forEach { index ->
                                val isSelected = (selectedDays and (1 shl index)) != 0
                                FilterChip(
                                    selected = isSelected,
                                    onClick = { selectedDays = selectedDays xor (1 shl index) },
                                    label = {
                                        Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                            Text(days[index], fontSize = 14.sp)
                                        }
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(48.dp)
                                )
                            }
                            repeat(4 - row.size) { Spacer(modifier = Modifier.weight(1f)) }
                        }
                    }
                }

                if (selectedDays == 0) {
                    Spacer(Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { showDatePicker = true },
                        enabled = dateCapable,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            when {
                                !dateCapable -> stringResource(R.string.alarm_date_update_clock)
                                selectedDate != null -> stringResource(R.string.alarm_date_fmt, AlarmTexts.date(chosenAt))
                                else -> stringResource(
                                    R.string.alarm_date_fmt,
                                    AlarmTexts.date(AlarmTimes.nextRing(selectedHour, selectedMinute, now))
                                )
                            }
                        )
                    }
                    if (datePassed) Text(
                        stringResource(R.string.alarm_date_passed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                DialogSwitchRow(stringResource(R.string.snooze_label), null, snoozeEnabled) { snoozeEnabled = it }
                if (softStart != null) DialogSwitchRow(
                    stringResource(R.string.alarm_soft_start),
                    softWhy ?: AlarmTexts.gentle(res, softStart),
                    soft, enabled = softWhy == null
                ) { soft = it }
                if (selectedDays != 0) DialogSwitchRow(
                    stringResource(R.string.alarm_skip_next),
                    skipWhy ?: AlarmTexts.date(skipAt(now)),
                    skipNext && canSkip, enabled = canSkip
                ) { skipNext = it }
            }
        },
        confirmButton = {
            Button(enabled = !datePassed, onClick = onClick@{
                val at = chosenAt
                val t = ClockZone.local()
                if (at != 0L && at <= t) { now = t; return@onClick } // passed just now
                // A new time or day for an alarm that is off means it should ring: switch it on.
                val moved = selectedHour != alarm.hour || selectedMinute != alarm.minute || selectedDays != alarm.days ||
                    (at != 0L && at != alarm.date)
                val skipping = skipNext && canSkip
                onSave(
                    alarm.copy(
                        enabled = alarm.enabled || moved || skipping,
                        loud = !soft,
                        skip = if (skipping) skipAt(t) else 0L,
                        hour = selectedHour,
                        minute = selectedMinute,
                        days = selectedDays,
                        snooze = snoozeEnabled,
                        title = alarmTitle.trim(),
                        date = if (at == 0L && !moved) alarm.date else at // only renamed: keep the passed date
                    )
                )
            }) {
                Text(stringResource(R.string.save))
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (canDelete) {
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.delete_alarm_desc),
                            tint = MaterialTheme.colorScheme.error
                        )
                    }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
            }
        })
}
