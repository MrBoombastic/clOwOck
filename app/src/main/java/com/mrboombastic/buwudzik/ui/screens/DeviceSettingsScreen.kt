package com.mrboombastic.buwudzik.ui.screens

import androidx.compose.ui.platform.LocalConfiguration
import android.content.Context
import android.icu.util.TimeZone
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import com.mrboombastic.buwudzik.device.BleConstants
import com.mrboombastic.buwudzik.ui.components.DurationPicker
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.data.BatteryType
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.data.TempUnits
import com.mrboombastic.buwudzik.data.TimeChecks
import com.mrboombastic.buwudzik.device.ClockLogEntry
import com.mrboombastic.buwudzik.device.DeviceSettings
import com.mrboombastic.buwudzik.device.GENTLE
import com.mrboombastic.buwudzik.device.Language
import com.mrboombastic.buwudzik.device.PvvxDeviceController
import com.mrboombastic.buwudzik.device.RING_FOR
import com.mrboombastic.buwudzik.device.SNOOZE_TIMES
import com.mrboombastic.buwudzik.device.SnoozeSettings
import com.mrboombastic.buwudzik.device.TempUnit
import com.mrboombastic.buwudzik.device.TimeFormat
import com.mrboombastic.buwudzik.ui.components.ChoiceCard
import com.mrboombastic.buwudzik.ui.components.ChoiceDialog
import com.mrboombastic.buwudzik.ui.components.CustomSnackbarHost
import com.mrboombastic.buwudzik.ui.components.LabeledSlider
import com.mrboombastic.buwudzik.ui.components.NavCard
import com.mrboombastic.buwudzik.ui.components.PinDialog
import com.mrboombastic.buwudzik.ui.components.PreviewSlider
import com.mrboombastic.buwudzik.ui.components.SearchDialog
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.SettingCard
import com.mrboombastic.buwudzik.ui.components.SimpleTimePickerDialog
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.components.SwitchCard
import com.mrboombastic.buwudzik.ui.components.UnavailableNote
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.utils.ClockZone
import com.mrboombastic.buwudzik.utils.SummerTime
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private const val TAG = "ClockSettings"

/** Sections of the clock's settings: each opens as "device-settings/<key>". */
object ClockSettingsSection {
    const val SOUND = "sound"
    const val BEEP = "beep"
    const val DISPLAY = "display"
    const val NIGHT = "night"
    const val ALARMS = "alarms"
    const val GENERAL = "general"
    const val TIME = "time"
    const val ACCURACY = "accuracy"
}

/**
 * The clock's own settings. With no [section] it is the list of sections; each section saves every change at once.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeviceSettingsScreen(navController: NavController, viewModel: MainViewModel, section: String? = null) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appRepo = remember { SettingsRepository(context) }
    val settings by viewModel.deviceSettings.collectAsState()
    val connected by viewModel.deviceConnected.collectAsState()
    val isBusy by viewModel.isBusy.collectAsState()
    val snackbar = remember { SnackbarHostState() }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(connected, settings == null) {
        if (connected && settings == null) viewModel.reloadDeviceSettings()
    }

    fun message(text: String) { scope.launch { snackbar.showSnackbar(text) } }
    val notSaved = stringResource(R.string.not_saved_move_closer)

    fun save(new: DeviceSettings, what: String, onSaved: (() -> Unit)? = null) {
        busy = true
        AppLogger.i(TAG, "change: $what")
        viewModel.updateDeviceSettings(new.copy(timeZone = TimeZone.getTimeZone(ClockZone.zone().id))) { r ->
            busy = false
            if (r.isSuccess) onSaved?.invoke() else message(notSaved)
        }
    }

    fun saveSnooze(new: SnoozeSettings) {
        busy = true
        AppLogger.i(TAG, "change: $new")
        viewModel.clockAction({ writeSnooze(new); viewModel.setSnoozeState(readSnooze()) }) { r ->
            busy = false
            if (r.isFailure) message(notSaved)
        }
    }

    val title = when (section) {
        ClockSettingsSection.SOUND -> stringResource(R.string.clock_section_sound)
        ClockSettingsSection.BEEP -> stringResource(R.string.clock_hourly_beep)
        ClockSettingsSection.DISPLAY -> stringResource(R.string.display_header)
        ClockSettingsSection.NIGHT -> stringResource(R.string.night_mode_header)
        ClockSettingsSection.ALARMS -> stringResource(R.string.alarm_settings_title)
        ClockSettingsSection.GENERAL -> stringResource(R.string.general_header)
        ClockSettingsSection.TIME -> stringResource(R.string.clock_section_time)
        ClockSettingsSection.ACCURACY -> stringResource(R.string.clock_accuracy)
        else -> stringResource(R.string.device_settings_title)
    }

    Scaffold(
        snackbarHost = { CustomSnackbarHost(snackbar) },
        topBar = {
            StandardTopBar(title = title, navController = navController, showProgress = busy || isBusy)
        }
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
            val needsConnection = section in setOf(
                ClockSettingsSection.SOUND, ClockSettingsSection.BEEP, ClockSettingsSection.NIGHT,
                ClockSettingsSection.ALARMS, ClockSettingsSection.GENERAL
            )
            when {
                section == null -> SectionList(navController, viewModel, connected)
                section == ClockSettingsSection.TIME -> TimeSection(navController, viewModel, appRepo, ::message)
                section == ClockSettingsSection.ACCURACY -> AccuracySection(viewModel)
                section == ClockSettingsSection.DISPLAY && !connected -> {
                    SettingCard(stringResource(R.string.clock_display_title), subtitle = stringResource(R.string.connect_first), enabled = false)
                    AppTempUnit(appRepo)
                }
                needsConnection && !connected -> UnavailableNote(stringResource(R.string.connect_first_msg))
                settings == null -> Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                else -> {
                    val st = settings!!
                    when (section) {
                        ClockSettingsSection.SOUND -> SoundSection(navController, viewModel, appRepo, st, busy, ::save, ::saveSnooze)
                        ClockSettingsSection.BEEP -> BeepSection(viewModel, busy, { busy = it }, ::message)
                        ClockSettingsSection.DISPLAY -> {
                            DisplaySection(viewModel, st, busy, ::save, ::saveSnooze)
                            AppTempUnit(appRepo)
                        }
                        ClockSettingsSection.NIGHT -> NightSection(viewModel, st, busy, ::save)
                        ClockSettingsSection.ALARMS -> AlarmsSection(viewModel, appRepo, st, busy, { busy = it }, ::save, ::saveSnooze)
                        ClockSettingsSection.GENERAL -> GeneralSection(viewModel, busy, { busy = it }, ::message)
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun SectionList(navController: NavController, viewModel: MainViewModel, connected: Boolean) {
    val settings by viewModel.deviceSettings.collectAsState()
    val connectFirst = stringResource(R.string.connect_first).takeIf { !connected }
    fun open(key: String) = navController.navigate("device-settings/$key")
    NavCard(stringResource(R.string.clock_section_sound), connectFirst ?: stringResource(R.string.clock_section_sound_desc), connected) { open(ClockSettingsSection.SOUND) }
    NavCard(stringResource(R.string.alarm_settings_title), connectFirst ?: stringResource(R.string.alarm_settings_desc), connected) { open(ClockSettingsSection.ALARMS) }
    NavCard(stringResource(R.string.display_header), stringResource(R.string.clock_section_display_desc)) { open(ClockSettingsSection.DISPLAY) }
    NavCard(stringResource(R.string.night_mode_header), connectFirst ?: stringResource(R.string.clock_section_night_desc), connected) { open(ClockSettingsSection.NIGHT) }
    NavCard(stringResource(R.string.clock_section_time), stringResource(R.string.clock_section_time_desc)) { open(ClockSettingsSection.TIME) }
    NavCard(stringResource(R.string.general_header), connectFirst ?: stringResource(R.string.clock_section_general_desc), connected) { open(ClockSettingsSection.GENERAL) }
    NavCard(stringResource(R.string.clock_tools_title), stringResource(R.string.clock_tools_desc)) { navController.navigate("clock-tools") }

    val cs by viewModel.clockStatus.collectAsState()
    // On the modified firmware the clock's own string ("v9.9 +local55") means nothing to people: show its version.
    val shownVersion = if (!viewModel.originalFirmware && cs != null) versionLabel(friendlyVersion(cs!!.format))
    else settings?.firmwareVersion
    shownVersion?.takeIf { it.isNotEmpty() }?.let { version ->
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.firmware_version_fmt, version),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center
        )
    }
}

private fun needsFw(context: Context, version: String) = context.getString(R.string.needs_clock_firmware, version)

@Composable
private fun SoundSection(
    navController: NavController,
    viewModel: MainViewModel,
    appRepo: SettingsRepository,
    st: DeviceSettings,
    busy: Boolean,
    save: (DeviceSettings, String, (() -> Unit)?) -> Unit,
    saveSnooze: (SnoozeSettings) -> Unit,
) {
    val context = LocalContext.current
    val res = LocalResources.current
    val original = viewModel.originalFirmware
    val cs by viewModel.clockStatus.collectAsState()
    val snooze by viewModel.snooze.collectAsState()
    val ringName by viewModel.ringtoneName.collectAsState()
    val ringInfo by viewModel.ringtoneInfo.collectAsState()
    val format = cs?.format ?: 0
    val needsPlus = stringResource(R.string.needs_plus_firmware)
    var volume by remember(st.volume) { mutableFloatStateOf(st.volume.toFloat()) }
    var tuneSpeaker by remember { mutableStateOf(appRepo.ringtoneSpeakerTuning) }
    var highQuality by remember { mutableStateOf(appRepo.ringtoneHighQuality) }

    LaunchedEffect(cs == null) { if (cs == null) viewModel.loadRingtoneIfMissing() }

    LabeledSlider(
        label = stringResource(R.string.alert_volume_label, volume.toInt()),
        value = volume,
        enabled = !busy,
        onValueChange = { volume = it },
        onValueChangeFinished = {
            val new = st.copy(volume = volume.toInt())
            // Saved first, then a short sample at the new level.
            save(new, "volume ${volume.toInt()}") {
                if (original) viewModel.deviceController.enqueueCommand { viewModel.deviceController.previewRingtone(new) }
                else viewModel.previewRingtoneBriefly()
            }
        },
        valueRange = 1f..5f,
        steps = 3
    )
    Spacer(Modifier.height(8.dp))

    val gentle = snooze?.gentle
    ChoiceCard(
        title = stringResource(R.string.alarm_soft_start),
        value = gentle ?: -1,
        options = GENTLE.map { it to AlarmTexts.gentle(res, it) },
        enabled = !original && gentle != null && !busy,
        subtitle = when {
            original -> needsPlus
            cs == null || snooze == null -> "…"
            gentle == null -> needsFw(context, "1.43")
            else -> AlarmTexts.gentle(res, gentle)
        }
    ) { n -> snooze?.let { saveSnooze(it.copy(gentle = n)) } }

    NavCard(
        title = stringResource(R.string.ringtone_upload_button),
        subtitle = when {
            original -> st.getRingtoneName() ?: stringResource(R.string.custom_ringtone_name)
            format >= 24 -> listOfNotNull(
                ringName ?: stringResource(R.string.ringtone_no_name),
                ringInfo.short(false)
            ).joinToString(" · ")
            cs == null -> "…"
            else -> stringResource(R.string.custom_ringtone_name)
        },
        enabled = !busy
    ) { navController.navigate("ringtone-upload") }

    if (!original) {
        val beepOk = format >= 43
        val beep by viewModel.hourlyBeep.collectAsState()
        LaunchedEffect(beepOk) { if (beepOk) viewModel.loadHourlyBeep() }
        NavCard(
            title = stringResource(R.string.clock_hourly_beep),
            subtitle = when {
                cs == null -> "…"
                !beepOk -> needsFw(context, "1.34")
                beep == null -> "…"
                beep!!.on -> hours(beep!!.first, beep!!.last)
                else -> stringResource(R.string.setting_off)
            },
            enabled = beepOk && !busy
        ) { navController.navigate("device-settings/${ClockSettingsSection.BEEP}") }
    }

    SectionHeader(stringResource(R.string.clock_next_ringtone_header))
    SwitchCard(
        title = stringResource(R.string.ringtone_tune_speaker),
        subtitle = stringResource(R.string.ringtone_for_next),
        checked = tuneSpeaker
    ) { tuneSpeaker = it; appRepo.ringtoneSpeakerTuning = it }
    if (!original) SwitchCard(
        title = stringResource(R.string.ringtone_high_quality),
        subtitle = stringResource(R.string.ringtone_for_next),
        checked = highQuality
    ) { highQuality = it; appRepo.ringtoneHighQuality = it }
}

private fun hours(first: Int, last: Int) = "%02d:00 - %02d:00".format(first, last)

@Composable
private fun BeepSection(viewModel: MainViewModel, busy: Boolean, setBusy: (Boolean) -> Unit, message: (String) -> Unit) {
    val connected by viewModel.deviceConnected.collectAsState()
    val beep by viewModel.hourlyBeep.collectAsState()
    val notSaved = stringResource(R.string.not_saved_move_closer)
    LaunchedEffect(connected) { if (connected && beep == null) viewModel.loadHourlyBeep() }
    val b = beep
    if (b == null) {
        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }
    fun put(n: PvvxDeviceController.HourlyBeep, sample: Boolean = false) {
        setBusy(true)
        viewModel.saveHourlyBeep(n, sample) { r -> setBusy(false); if (r.isFailure) message(notSaved) }
    }
    var beepVolume by remember(b.volume) { mutableFloatStateOf(b.volume.toFloat()) }
    val hourOptions = (0..23).map { it to "%02d:00".format(it) }

    SwitchCard(stringResource(R.string.clock_hourly_beep), checked = b.on, enabled = !busy) { put(b.copy(on = it), sample = it) }
    ChoiceCard(stringResource(R.string.beep_first), b.first, hourOptions, enabled = b.on && !busy) { put(b.copy(first = it)) }
    ChoiceCard(stringResource(R.string.beep_last), b.last, hourOptions, enabled = b.on && !busy) { put(b.copy(last = it)) }
    LabeledSlider(
        label = stringResource(R.string.beep_volume, beepVolume.toInt()),
        value = beepVolume,
        enabled = b.on && !busy,
        onValueChange = { beepVolume = it },
        onValueChangeFinished = { put(b.copy(volume = beepVolume.toInt()), sample = true) },
        valueRange = 1f..5f,
        steps = 3
    )
}

@Composable
private fun DisplaySection(
    viewModel: MainViewModel,
    st: DeviceSettings,
    busy: Boolean,
    save: (DeviceSettings, String, (() -> Unit)?) -> Unit,
    saveSnooze: (SnoozeSettings) -> Unit,
) {
    val context = LocalContext.current
    val original = viewModel.originalFirmware
    val cs by viewModel.clockStatus.collectAsState()
    val snooze by viewModel.snooze.collectAsState()
    val needsPlus = stringResource(R.string.needs_plus_firmware)
    var brightness by remember(st.screenBrightness) { mutableFloatStateOf(st.screenBrightness.toFloat()) }
    var light by remember(st.backlightDuration) { mutableFloatStateOf(st.backlightDuration.toFloat()) }

    SectionHeader(stringResource(R.string.clock_on_the_clock))
    PreviewSlider(
        label = stringResource(R.string.day_brightness_label, brightness.toInt()),
        value = brightness,
        enabled = !busy,
        onValueChange = { brightness = it },
        onValueChangeFinished = { save(st.copy(screenBrightness = brightness.toInt()), "brightness ${brightness.toInt()}", null) },
        onPreview = { v ->
            viewModel.deviceController.enqueueCommand { viewModel.deviceController.previewBrightness(v.toInt()) }
        },
        valueRange = 0f..100f,
        steps = 9,
        debounceMs = 200
    )
    Spacer(Modifier.height(8.dp))
    // The modified firmware keeps the light for at most 30 s.
    val maxLight = if (original) 60f else 30f
    LabeledSlider(
        label = stringResource(R.string.backlight_duration_label, light.toInt()),
        value = light.coerceAtMost(maxLight),
        enabled = !busy,
        onValueChange = { light = it },
        onValueChangeFinished = { save(st.copy(backlightDuration = light.toInt()), "backlight ${light.toInt()}", null) },
        valueRange = 0f..maxLight,
        steps = maxLight.toInt() - 1
    )
    Spacer(Modifier.height(8.dp))
    ChoiceCard(
        stringResource(R.string.temp_unit_header), st.tempUnit,
        listOf(TempUnit.Celsius to stringResource(R.string.unit_c), TempUnit.Fahrenheit to stringResource(R.string.unit_f)),
        enabled = !busy
    ) { save(st.copy(tempUnit = it), "temp $it", null) }
    ChoiceCard(
        stringResource(R.string.time_format_header), st.timeFormat,
        listOf(TimeFormat.H24 to stringResource(R.string.format_24h), TimeFormat.H12 to stringResource(R.string.format_12h)),
        enabled = !busy
    ) { save(st.copy(timeFormat = it), "format $it", null) }
    ChoiceCard(
        stringResource(R.string.language_header), st.language,
        listOf(Language.English to stringResource(R.string.lang_english), Language.Chinese to stringResource(R.string.lang_chinese)),
        enabled = !busy
    ) { save(st.copy(language = it), "clock language $it", null) }

    val canShow = !original && snooze != null && (cs?.format ?: 0) >= 45
    SwitchCard(
        title = stringResource(R.string.clock_show_snooze_minutes),
        subtitle = when {
            original -> needsPlus
            snooze != null && !canShow -> needsFw(context, "1.36")
            else -> stringResource(R.string.clock_instead_of_temp)
        },
        checked = snooze?.shown ?: false,
        enabled = canShow && !busy
    ) { v -> snooze?.let { saveSnooze(it.copy(shown = v)) } }
    val canTimer = !original && snooze?.timerShown != null
    SwitchCard(
        title = stringResource(R.string.clock_show_timer),
        subtitle = when {
            original -> needsPlus
            snooze != null && !canTimer -> needsFw(context, "1.43")
            else -> stringResource(R.string.clock_instead_of_temp)
        },
        checked = snooze?.timerShown ?: false,
        enabled = canTimer && !busy
    ) { v -> snooze?.let { saveSnooze(it.copy(timerShown = v)) } }
}

/** The unit of the app itself, its history and its widgets; the clock's own display has another one. Works without a connection. */
@Composable
private fun AppTempUnit(repo: SettingsRepository) {
    var f by remember { mutableStateOf(repo.tempF) }
    val scope = rememberCoroutineScope()
    SectionHeader(stringResource(R.string.clock_in_the_app))
    ChoiceCard(
        stringResource(R.string.app_temp_unit), f,
        listOf(false to stringResource(R.string.unit_c), true to stringResource(R.string.unit_f))
    ) { v ->
        f = v
        repo.tempF = v
        scope.launch { repo.updateAllWidgets() }
    }
}

@Composable
private fun NightSection(viewModel: MainViewModel, st: DeviceSettings, busy: Boolean, save: (DeviceSettings, String, (() -> Unit)?) -> Unit) {
    var nightBright by remember(st.nightModeBrightness) { mutableFloatStateOf(st.nightModeBrightness.toFloat()) }
    var pick by remember { mutableStateOf<String?>(null) }

    SwitchCard(stringResource(R.string.night_mode_header), checked = st.nightModeEnabled, enabled = !busy) {
        save(st.copy(nightModeEnabled = it), "night $it", null)
    }
    PreviewSlider(
        label = stringResource(R.string.night_brightness_label, nightBright.toInt()),
        value = nightBright,
        enabled = st.nightModeEnabled && !busy,
        onValueChange = { nightBright = it },
        onValueChangeFinished = { save(st.copy(nightModeBrightness = nightBright.toInt()), "night brightness ${nightBright.toInt()}", null) },
        onPreview = { v -> viewModel.deviceController.enqueueCommand { viewModel.deviceController.previewBrightness(v.toInt()) } },
        valueRange = 0f..100f,
        steps = 9,
        debounceMs = 200
    )
    Spacer(Modifier.height(8.dp))
    SettingCard(
        stringResource(R.string.start_time_label),
        subtitle = AlarmTexts.time(st.nightStartHour, st.nightStartMinute),
        enabled = st.nightModeEnabled && !busy,
        onClick = { pick = "start" }
    )
    SettingCard(
        stringResource(R.string.end_time_label),
        subtitle = AlarmTexts.time(st.nightEndHour, st.nightEndMinute),
        enabled = st.nightModeEnabled && !busy,
        onClick = { pick = "end" }
    )
    pick?.let { which ->
        val isStart = which == "start"
        val state = rememberTimePickerState(
            initialHour = if (isStart) st.nightStartHour else st.nightEndHour,
            initialMinute = if (isStart) st.nightStartMinute else st.nightEndMinute,
            is24Hour = true
        )
        SimpleTimePickerDialog(
            onDismiss = { pick = null },
            title = stringResource(if (isStart) R.string.start_time_label else R.string.end_time_label),
            onConfirm = {
                pick = null
                save(
                    if (isStart) st.copy(nightStartHour = state.hour, nightStartMinute = state.minute)
                    else st.copy(nightEndHour = state.hour, nightEndMinute = state.minute),
                    "night ${if (isStart) "from" else "until"} ${state.hour}:${state.minute}", null
                )
            },
            timePickerState = state
        )
    }
}

@Composable
private fun AlarmsSection(
    viewModel: MainViewModel,
    appRepo: SettingsRepository,
    st: DeviceSettings,
    busy: Boolean,
    setBusy: (Boolean) -> Unit,
    save: (DeviceSettings, String, (() -> Unit)?) -> Unit,
    saveSnooze: (SnoozeSettings) -> Unit,
) {
    val context = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    val original = viewModel.originalFirmware
    val cs by viewModel.clockStatus.collectAsState()
    val snooze by viewModel.snooze.collectAsState()
    val needsPlus = stringResource(R.string.needs_plus_firmware)
    val cur = snooze
    val can = !original && cur != null && !busy

    SectionHeader(stringResource(R.string.clock_ringing))
    val ringOk = original || cur?.ringSeconds != null
    val ringNow = if (original) st.soundDuration else cur?.ringSeconds
    var customRing by remember { mutableStateOf(false) }
    // The modified firmware keeps the time in 15 s steps, up to 63 of them; the original takes any second up to 99:59.
    val ringStep = if (original) 1 else 15
    val ringMin = if (original) BleConstants.Settings.SOUND_DURATION_MIN else 15
    val ringMax = if (original) BleConstants.Settings.SOUND_DURATION_MAX else 63 * 15
    fun saveRing(s: Int) {
        if (original) save(st.copy(soundDuration = s), "ring $s", null)
        else cur?.let { saveSnooze(it.copy(ringSeconds = s)) }
    }
    ChoiceCard(
        title = stringResource(R.string.clock_ring_for),
        value = ringNow ?: -1,
        options = RING_FOR.map { it to ringFor(res, it) } + (CUSTOM_RING to stringResource(R.string.timer_other)),
        enabled = ringOk && !busy,
        subtitle = when {
            original -> ringFor(res, st.soundDuration)
            cs == null || cur == null -> "…"
            !ringOk -> needsFw(context, "1.40")
            else -> ringFor(res, cur.ringSeconds!!)
        }
    ) { s -> if (s == CUSTOM_RING) customRing = true else saveRing(s) }
    if (customRing) {
        var seconds by remember { mutableIntStateOf(((ringNow ?: 600) / ringStep * ringStep).coerceIn(ringMin, ringMax)) }
        val rounded = ((seconds + ringStep / 2) / ringStep * ringStep).coerceIn(ringMin, ringMax)
        AlertDialog(
            onDismissRequest = { customRing = false },
            title = { Text(stringResource(R.string.clock_ring_for)) },
            text = {
                DurationPicker(
                    label = ringFor(res, rounded),
                    totalSeconds = seconds,
                    onValueChange = { seconds = it },
                    onValueChangeFinished = {},
                    minTotalSeconds = ringMin,
                    maxMinutes = ringMax / 60,
                    maxTotalSeconds = ringMax,
                    secondStep = ringStep
                )
            },
            confirmButton = { TextButton(onClick = { customRing = false; saveRing(rounded) }) { Text(stringResource(R.string.save)) } },
            dismissButton = { TextButton(onClick = { customRing = false }) { Text(stringResource(R.string.cancel)) } }
        )
    }

    SectionHeader(stringResource(R.string.snooze_label))
    ChoiceCard(
        title = stringResource(R.string.clock_snooze_length),
        value = cur?.minutes ?: -1,
        options = listOf(5, 10, 15, 20, 30).map { it to res.getQuantityString(R.plurals.timer_minutes, it, it) },
        enabled = can,
        subtitle = when {
            original -> needsPlus
            cur == null -> "…"
            else -> res.getQuantityString(R.plurals.timer_minutes, cur.minutes, cur.minutes)
        }
    ) { m -> cur?.let { saveSnooze(it.copy(minutes = m)) } }
    ChoiceCard(
        title = stringResource(R.string.clock_snooze_times),
        value = cur?.times ?: -1,
        options = SNOOZE_TIMES.map { it to snoozeTimes(res, it) },
        enabled = can && cur?.times != null,
        subtitle = when {
            original -> needsPlus
            cur == null -> "…"
            cur.times == null -> needsFw(context, "1.40")
            else -> snoozeTimes(res, cur.times)
        }
    ) { n -> cur?.let { saveSnooze(it.copy(times = n)) } }
    SwitchCard(
        title = stringResource(R.string.clock_snooze_new_alarms),
        subtitle = if (original) needsPlus else null,
        checked = cur?.on ?: false,
        enabled = can
    ) { v -> cur?.let { saveSnooze(it.copy(on = v)) } }
    val canBeep = can && (cs?.format ?: 0) >= 54
    SwitchCard(
        title = stringResource(R.string.clock_end_beep),
        subtitle = when {
            original -> needsPlus
            cs != null && (cs?.format ?: 0) < 54 -> needsFw(context, "1.45")
            else -> stringResource(R.string.clock_end_beep_desc)
        },
        checked = cur?.endBeep ?: false,
        enabled = canBeep
    ) { v -> cur?.let { saveSnooze(it.copy(endBeep = v)) } }

    SectionHeader(stringResource(R.string.clock_alarm_list))
    var deletePassed by remember { mutableStateOf(appRepo.deletePassedAlarms) }
    SwitchCard(
        title = stringResource(R.string.clock_delete_passed),
        subtitle = if (original) needsPlus else stringResource(R.string.clock_delete_passed_desc),
        checked = deletePassed,
        enabled = !original && !busy
    ) { on ->
        deletePassed = on
        appRepo.deletePassedAlarms = on
        if (on) {
            setBusy(true)
            scope.launch { try { viewModel.reloadAlarms() } finally { setBusy(false) } }
        }
    }
}

private const val CUSTOM_RING = -2

private fun ringFor(res: android.content.res.Resources, seconds: Int): String = when {
    seconds < 60 -> res.getQuantityString(R.plurals.seconds_count, seconds, seconds)
    seconds % 60 == 0 -> res.getQuantityString(R.plurals.timer_minutes, seconds / 60, seconds / 60)
    else -> res.getString(R.string.duration_min_sec, seconds / 60, seconds % 60)
}

private fun snoozeTimes(res: android.content.res.Resources, times: Int): String =
    if (times == 0) res.getString(R.string.clock_snooze_times_none) else res.getQuantityString(R.plurals.clock_snooze_times_n, times, times)

@Composable
private fun GeneralSection(viewModel: MainViewModel, busy: Boolean, setBusy: (Boolean) -> Unit, message: (String) -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    val connected by viewModel.deviceConnected.collectAsState()
    val profile by viewModel.activeDevice.collectAsState()
    val cs by viewModel.clockStatus.collectAsState()
    val plus = connected && !viewModel.originalFirmware
    val pinOn by viewModel.clock.pinOn.collectAsState()
    val pinCapable = (cs?.format ?: 0) >= 30
    var pick by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(plus, pinCapable, pinOn == null) {
        if (plus && pinCapable && pinOn == null) try {
            viewModel.clock.refreshPin()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "pin state: ${e.message}")
        }
    }

    fun applyPin(new: String?) {
        setBusy(true)
        viewModel.clockAction({ setPin(new) }) { r ->
            setBusy(false)
            message(
                when {
                    r.isFailure -> res.getString(R.string.not_saved_move_closer)
                    new == null -> res.getString(R.string.pin_is_off)
                    else -> res.getString(R.string.pin_is_on)
                }
            )
        }
    }

    SettingCard(
        title = stringResource(R.string.pin_title),
        subtitle = when {
            !plus -> stringResource(R.string.needs_plus_firmware)
            pinOn == null && (pinCapable || cs == null) -> "…"
            pinOn == null -> needsFw(context, "1.21")
            pinOn == true -> stringResource(R.string.master_alarm_on)
            else -> stringResource(R.string.setting_off)
        },
        enabled = plus && pinOn != null && !busy,
        onClick = { pick = if (pinOn == true) "pin" else "newpin" }
    )

    val batteryType = profile?.batteryType ?: BatteryType.ALKALINE
    ChoiceCard(
        title = stringResource(R.string.battery_type_label),
        value = batteryType,
        options = listOf(
            BatteryType.ALKALINE to stringResource(R.string.battery_alkaline),
            BatteryType.NIMH to stringResource(R.string.battery_nimh),
            BatteryType.LITHIUM to stringResource(R.string.battery_lithium)
        ),
        subtitle = null
    ) { t -> profile?.mac?.let { viewModel.updateDeviceBatteryType(it, t) } }
    UnavailableNote(stringResource(R.string.local_settings_description))

    when (pick) {
        "pin" -> ChoiceDialog(
            stringResource(R.string.pin_title),
            listOf("newpin" to stringResource(R.string.pin_change), "off" to stringResource(R.string.pin_turn_off)),
            null, onDismiss = { pick = null }
        ) { if (it == "off") { pick = null; applyPin(null) } else pick = it }
        "newpin" -> PinDialog(
            stringResource(R.string.pin_new_title),
            stringResource(R.string.pin_new_text),
            stringResource(R.string.save),
            onDismiss = { pick = null }
        ) { pick = null; applyPin(it) }
    }
}

@Composable
private fun TimeSection(navController: NavController, viewModel: MainViewModel, repo: SettingsRepository, message: (String) -> Unit) {
    val context = LocalContext.current
    val res = LocalResources.current
    val connected by viewModel.deviceConnected.collectAsState()
    val cs by viewModel.clockStatus.collectAsState()
    val onClock by viewModel.clock.nextChange.collectAsState()
    val clockFormat = cs?.format
    var syncTime by remember { mutableStateOf(repo.syncTimeOnConnect) }
    var summerTime by remember { mutableStateOf(repo.autoSummerTime) }
    var zone by remember { mutableStateOf(repo.clockZone) }
    var sending by remember { mutableStateOf(false) }
    var pickZone by remember { mutableStateOf(false) }
    val changes = remember(zone) { SummerTime.next(4) }

    fun applyLink() {
        if (viewModel.deviceConnected.value && !viewModel.originalFirmware)
            viewModel.launchTask {
                try { viewModel.clock.applyLinkSettings() } catch (e: Exception) { AppLogger.w(TAG, "link apply: ${e.message}") }
            }
    }

    fun send() {
        if (sending) return
        sending = true
        viewModel.sendTime { r ->
            sending = false
            message(res.getString(if (r.isSuccess) R.string.time_sent else R.string.action_failed_move_closer))
        }
    }

    val summerWhy = when {
        viewModel.originalFirmware -> stringResource(R.string.needs_plus_firmware)
        clockFormat != null && clockFormat < 42 -> needsFw(context, "1.33")
        !syncTime -> stringResource(R.string.summer_needs_sync)
        changes.isEmpty() -> stringResource(R.string.summer_no_change)
        else -> null
    }
    val want = if (summerTime && summerWhy == null) changes[0].clockTime else 0L
    val canSend = connected && syncTime && !sending
    val holds = onClock.takeIf { (clockFormat ?: 0) >= 42 }
    val differs = holds != null && holds != want
    val sendsDates = !viewModel.originalFirmware && (clockFormat == null || clockFormat >= 42)

    SwitchCard(stringResource(R.string.time_set_clock), checked = syncTime) {
        syncTime = it; repo.syncTimeOnConnect = it; applyLink()
    }
    val systemZone = ZoneId.systemDefault().id
    SettingCard(
        title = stringResource(R.string.time_zone),
        subtitle = if (zone == null) stringResource(R.string.time_zone_automatic) + " · " + ClockZone.name(systemZone)
        else ClockZone.name(zone!!),
        onClick = { pickZone = true }
    )
    SettingCard(
        title = stringResource(if (sendsDates) R.string.time_on_clock else R.string.time_now),
        subtitle = when {
            sending -> stringResource(R.string.time_sending)
            differs && canSend -> stringResource(R.string.time_not_updated)
            holds == 0L -> stringResource(R.string.time_no_auto_change)
            holds != null -> stringResource(R.string.time_will_change_on, AlarmTexts.date(holds))
            !connected -> stringResource(R.string.connect_first)
            viewModel.originalFirmware || (clockFormat != null && clockFormat < 42) -> stringResource(R.string.time_send_now)
            else -> "…"
        },
        enabled = canSend,
        onClick = { send() },
        trailing = if (canSend && (differs || viewModel.originalFirmware || (clockFormat ?: 0) < 42)) ({
            TextButton(onClick = { send() }) { Text(stringResource(R.string.time_send)) }
        }) else null
    )
    val plus = connected && !viewModel.originalFirmware
    NavCard(
        title = stringResource(R.string.clock_accuracy),
        subtitle = when {
            viewModel.originalFirmware -> stringResource(R.string.needs_plus_firmware)
            !plus -> stringResource(R.string.connect_first)
            cs == null -> "…"
            cs!!.driftTenthsPpm == 0 -> stringResource(R.string.accuracy_learning)
            else -> stringResource(R.string.accuracy_corrects, abs(cs!!.driftTenthsPpm / 10.0 * 2.592))
        },
        enabled = plus
    ) { navController.navigate("device-settings/${ClockSettingsSection.ACCURACY}") }

    SectionHeader(stringResource(R.string.summer_header))
    SwitchCard(
        title = stringResource(R.string.summer_auto),
        subtitle = summerWhy,
        checked = summerTime && summerWhy == null,
        enabled = summerWhy == null
    ) { summerTime = it; repo.autoSummerTime = it; applyLink() }

    if (changes.isNotEmpty()) {
        SectionHeader(stringResource(R.string.summer_next_changes))
        val hm = DateTimeFormatter.ofPattern("HH:mm")
        changes.forEach { c ->
            SettingCard(
                title = stringResource(if (c.quarters > 0) R.string.summer_time else R.string.winter_time),
                subtitle = AlarmTexts.date(c.clockTime),
                enabled = summerTime && summerWhy == null,
                trailing = { Text(c.date.format(hm) + " → " + c.date.plusMinutes(c.quarters * 15L).format(hm)) }
            )
        }
    }

    if (pickZone) {
        val auto = stringResource(R.string.time_zone_automatic)
        val locale = LocalConfiguration.current.locales[0]
        val places by produceState(emptyList<Triple<String, String, String>>(), locale) {
            value = withContext(Dispatchers.Default) {
                listOf(Triple("", auto, "automatic")) + ClockZone.places(locale).map { Triple(it.id, it.name, it.search) }
            }
        }
        if (places.isNotEmpty()) SearchDialog(stringResource(R.string.time_zone), places, zone ?: "", { pickZone = false }) { id ->
            zone = id.ifEmpty { null }
            repo.clockZone = zone
            if (connected && syncTime) send()
        }
    }
}

@Composable
private fun AccuracySection(viewModel: MainViewModel) {
    val context = LocalContext.current
    val cs by viewModel.clockStatus.collectAsState()
    val connected by viewModel.deviceConnected.collectAsState()
    val profile by viewModel.activeDevice.collectAsState()
    val mac = profile?.mac ?: ""
    var checks by remember { mutableStateOf<List<ClockLogEntry>?>(null) }
    var failed by remember { mutableStateOf(false) }

    LaunchedEffect(connected) {
        if (!connected || viewModel.originalFirmware) {
            checks = TimeChecks.merge(context, mac, emptyList()); return@LaunchedEffect
        }
        viewModel.clockAction({ checks = TimeChecks.merge(context, mac, readLog()) }) { r ->
            if (r.isFailure) { failed = true; checks = TimeChecks.merge(context, mac, emptyList()) }
        }
    }

    fun day(epoch: Long): String = AlarmTexts.date(epoch) + ", " + AlarmTexts.time(epoch)
    val unit = stringResource(R.string.seconds_short)
    fun secs(v: Int) = (if (v > 0) "+" else "") + v + unit

    val s = cs
    SectionHeader(stringResource(R.string.accuracy_result))
    val drift = s?.driftTenthsPpm ?: 0
    val month = abs(drift / 10.0 * 2.592)
    SettingCard(
        title = when {
            s == null -> "…"
            drift == 0 -> stringResource(R.string.accuracy_learning)
            drift > 0 -> stringResource(R.string.accuracy_fast, month)
            else -> stringResource(R.string.accuracy_slow, month)
        },
        subtitle = when {
            s == null -> null
            drift == 0 -> stringResource(R.string.accuracy_first_result)
            else -> stringResource(R.string.accuracy_corrects_itself) + " · " + String.format(Locale.US, "%.1f ppm", drift / 10.0)
        }
    )
    if (s != null && s.driftBase > 0) {
        val days = if (drift == 0) 3 else 7
        SettingCard(
            title = stringResource(R.string.accuracy_since, day(s.driftBase)),
            subtitle = stringResource(R.string.accuracy_collected, secs(s.driftSeconds), day(s.driftBase + days * 86_400L))
        )
    }

    SectionHeader(stringResource(R.string.accuracy_checks))
    val list = checks
    when {
        list == null -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        else -> {
            if (failed) UnavailableNote(stringResource(R.string.accuracy_read_failed))
            if (list.isEmpty()) UnavailableNote(stringResource(R.string.accuracy_no_checks))
            Column {
                list.take(60).forEach { e ->
                    val a = e.a.toByte().toInt()
                    SettingCard(
                        title = day(e.epoch),
                        subtitle = if (e.type == 8) {
                            // 127 is the most the log holds: the time or the zone was changed.
                            if (abs(a) >= 127) stringResource(R.string.accuracy_time_changed)
                            else stringResource(R.string.accuracy_from_phone, secs(a))
                        } else stringResource(R.string.accuracy_self_corrected, secs(a))
                    )
                }
            }
        }
    }
}
