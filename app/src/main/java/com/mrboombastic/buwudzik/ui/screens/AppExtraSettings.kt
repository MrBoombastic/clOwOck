package com.mrboombastic.buwudzik.ui.screens

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.data.TempUnits
import com.mrboombastic.buwudzik.device.ClockLogEntry
import com.mrboombastic.buwudzik.ui.components.ChoiceCard
import com.mrboombastic.buwudzik.ui.components.NavCard
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.SwitchCard
import com.mrboombastic.buwudzik.ui.components.UnavailableNote
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

private const val TAG = "AppSettings"

/** The app settings that came with the modified firmware: connection, phone notifications and help. */
@Composable
fun AppExtraSettings(navController: NavController, viewModel: MainViewModel, repo: SettingsRepository) {
    ConnectionSettings(viewModel, repo)
    NotificationSettings(repo)
    HelpSettings(navController, viewModel)
}

@Composable
private fun ConnectionSettings(viewModel: MainViewModel, repo: SettingsRepository) {
    val res = LocalResources.current
    var onOpen by remember { mutableStateOf(repo.autoConnectOnOpen) }
    var stay by remember { mutableIntStateOf(repo.backgroundMinutes) }
    var fast by remember { mutableStateOf(repo.linkFast) }
    var signal by remember { mutableIntStateOf(repo.advertisingMs) }

    fun applyLink() {
        if (viewModel.deviceConnected.value && !viewModel.originalFirmware)
            viewModel.launchTask {
                try { viewModel.clock.applyLinkSettings() } catch (e: Exception) { AppLogger.w(TAG, "link apply: ${e.message}") }
            }
    }

    SectionHeader(stringResource(R.string.settings_connection_header))
    SwitchCard(stringResource(R.string.settings_connect_on_open), checked = onOpen) {
        onOpen = it; repo.autoConnectOnOpen = it
    }
    ChoiceCard(
        title = stringResource(R.string.settings_stay_connected),
        value = stay,
        options = listOf(
            0 to stringResource(R.string.setting_off),
            5 to res.getQuantityString(R.plurals.timer_minutes, 5, 5),
            15 to res.getQuantityString(R.plurals.timer_minutes, 15, 15),
            -1 to stringResource(R.string.settings_always)
        )
    ) { stay = it; repo.backgroundMinutes = it }
    SwitchCard(
        stringResource(R.string.settings_fast_connection),
        subtitle = stringResource(R.string.settings_plus_only),
        checked = fast
    ) { fast = it; repo.linkFast = it; applyLink() }
    ChoiceCard(
        title = stringResource(R.string.settings_clock_signal),
        value = signal,
        options = listOf(
            1000 to stringResource(R.string.settings_signal_1s),
            2500 to stringResource(R.string.settings_signal_2_5s),
            5000 to stringResource(R.string.settings_signal_5s),
            10000 to stringResource(R.string.settings_signal_10s)
        )
    ) { signal = it; repo.advertisingMs = it; applyLink() }
}

@Composable
private fun NotificationSettings(repo: SettingsRepository) {
    val context = LocalContext.current
    val f = remember { repo.tempF }
    var high by remember { mutableFloatStateOf(repo.alertHigh) }
    var low by remember { mutableFloatStateOf(repo.alertLow) }
    var battery by remember { mutableStateOf(repo.alertBattery) }
    val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun askIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val symbol = TempUnits.symbol(f)
    // Limits are kept in °C; shown and chosen in the app's unit.
    fun shown(c: Float) = TempUnits.show(c, f).roundToInt()
    val highRange = if (f) (75..104) else (24..40)
    val lowRange = if (f) (32..75) else (0..24)

    SectionHeader(stringResource(R.string.settings_notifications_header))
    ChoiceCard(
        title = stringResource(R.string.settings_alert_hot),
        value = if (high.isNaN()) Int.MIN_VALUE else shown(high),
        options = listOf(Int.MIN_VALUE to stringResource(R.string.setting_off)) +
            highRange.map { it to stringResource(R.string.settings_alert_from, "$it$symbol") }
    ) { v ->
        high = if (v == Int.MIN_VALUE) Float.NaN else TempUnits.toC(v.toFloat(), f)
        repo.alertHigh = high
        if (!high.isNaN()) askIfNeeded()
    }
    ChoiceCard(
        title = stringResource(R.string.settings_alert_cold),
        value = if (low.isNaN()) Int.MIN_VALUE else shown(low),
        options = listOf(Int.MIN_VALUE to stringResource(R.string.setting_off)) +
            lowRange.map { it to stringResource(R.string.settings_alert_below, "$it$symbol") }
    ) { v ->
        low = if (v == Int.MIN_VALUE) Float.NaN else TempUnits.toC(v.toFloat(), f)
        repo.alertLow = low
        if (!low.isNaN()) askIfNeeded()
    }
    SwitchCard(
        stringResource(R.string.settings_alert_battery),
        subtitle = stringResource(R.string.settings_alert_battery_desc),
        checked = battery
    ) { battery = it; repo.alertBattery = it; if (it) askIfNeeded() }
    UnavailableNote(stringResource(R.string.settings_notifications_hint))
}

@Composable
private fun HelpSettings(navController: NavController, viewModel: MainViewModel) {
    val context = LocalContext.current
    SectionHeader(stringResource(R.string.settings_help_header))
    NavCard(stringResource(R.string.settings_plus_guide), stringResource(R.string.settings_plus_guide_desc)) {
        navController.navigate("plus-guide")
    }
    NavCard(stringResource(R.string.settings_button_guide), stringResource(R.string.settings_button_guide_desc)) {
        navController.navigate("clock-manual")
    }
    NavCard(stringResource(R.string.settings_send_log), stringResource(R.string.settings_send_log_desc)) {
        if (viewModel.deviceConnected.value && !viewModel.originalFirmware) {
            var entries: List<ClockLogEntry>? = null
            viewModel.clockAction({ entries = readLog() }) { r ->
                r.exceptionOrNull()?.let { AppLogger.w(TAG, "clock log not read: ${it.message}") }
                shareLog(context, viewModel, entries)
            }
        } else shareLog(context, viewModel, null)
    }
    NavCard(stringResource(R.string.licences_title), stringResource(R.string.licences_desc)) {
        navController.navigate("licences")
    }
}

/** Sends the app's log (kept only on the phone) as a file, through the share sheet the user picks from. */
private fun shareLog(context: Context, viewModel: MainViewModel, entries: List<ClockLogEntry>?) {
    val text = buildString {
        appendLine("clOwOck log")
        appendLine(problemHeader(context, viewModel))
        appendLine()
        appendLine("== Clock events ==")
        if (entries.isNullOrEmpty()) appendLine(if (viewModel.deviceConnected.value) "(none)" else "(the clock was not connected)")
        else entries.forEach { e ->
            appendLine("${clockLocalTime(e.epoch)}  ${clockLogText(context.resources, e)}  (${e.battery}%)")
        }
        appendLine()
        appendLine("== App ==")
        AppLogger.tail().forEach { appendLine(it) }
    }
    val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
    val file = File(context.cacheDir, "clowock-log-$stamp.txt").apply { writeText(text) }
    val uri = FileProvider.getUriForFile(context, context.packageName + ".provider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "clOwOck log")
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    // The share sheet pauses the app; keep the clock link.
    viewModel.keepLinkThroughPause = true
    context.startActivity(Intent.createChooser(intent, context.getString(R.string.settings_send_log)))
}

/** What the log starts with: app, phone and clock versions, and the app settings that change how it works. No names or places. */
private fun problemHeader(context: Context, viewModel: MainViewModel): String {
    val app = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    } catch (_: Exception) {
        "?"
    }
    val st = viewModel.clockStatus.value
    val r = SettingsRepository(context)
    return buildString {
        append("App $app · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}\n")
        append("Clock firmware ${viewModel.deviceSettings.value?.firmwareVersion ?: "?"}")
        if (st != null) append(" · format ${st.format} · BT off saved ${st.bluetoothOffSaved} · drift ${st.driftTenthsPpm / 10.0} ppm")
        append("\nConnected ${viewModel.deviceConnected.value} · original fw ${viewModel.originalFirmware}")
        append("\nSettings: unit ${TempUnits.symbol(r.tempF)} · ringtones folder ${if (r.ringFolder == null) "not chosen" else "chosen"}")
        append(" · sound format ${r.ringtoneFormat ?: "automatic"} · speaker tuning ${r.ringtoneSpeakerTuning}")
        append("\nConnection: on opening ${r.autoConnectOnOpen} · fast ${r.linkFast} · sets the time ${r.syncTimeOnConnect} · summer time ${r.autoSummerTime}")
    }
}
