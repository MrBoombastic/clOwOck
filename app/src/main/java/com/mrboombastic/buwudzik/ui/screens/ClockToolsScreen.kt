package com.mrboombastic.buwudzik.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.data.ClockSettingsFile
import com.mrboombastic.buwudzik.data.MiKeyStore
import com.mrboombastic.buwudzik.device.AlreadyModified
import com.mrboombastic.buwudzik.device.FirmwareFile
import com.mrboombastic.buwudzik.device.FirmwareRefused
import com.mrboombastic.buwudzik.device.PairingRefused
import com.mrboombastic.buwudzik.device.PvvxDeviceController
import com.mrboombastic.buwudzik.ui.components.ConfirmDialog
import com.mrboombastic.buwudzik.ui.components.CustomSnackbarHost
import com.mrboombastic.buwudzik.ui.components.NavCard
import com.mrboombastic.buwudzik.ui.components.SectionHeader
import com.mrboombastic.buwudzik.ui.components.SettingCard
import com.mrboombastic.buwudzik.ui.components.StandardTopBar
import com.mrboombastic.buwudzik.ui.utils.AdaptiveScreen
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.utils.ClockZone
import com.mrboombastic.buwudzik.utils.QingpingFiles
import com.mrboombastic.buwudzik.viewmodels.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "ClockTools"

private class RingNotReplaced : Exception("ringtone not replaced")
private class OriginalNotDownloaded(cause: Exception) : Exception("original firmware not downloaded", cause)

private suspend fun bundledFirmware(context: Context): ByteArray =
    withContext(Dispatchers.IO) { context.assets.open(BUNDLED_FIRMWARE_ASSET).use { it.readBytes() } }

/** Runs [block]; a failure (a time-out included) only gives null. Other cancellations go on. */
private suspend fun <T> orNull(what: String, block: suspend () -> T): T? = try {
    block()
} catch (e: Exception) {
    if (e is CancellationException && e !is TimeoutCancellationException) throw e
    AppLogger.d(TAG, "$what not read: ${e.message}")
    null
}

/** Updates and backup: firmware (install, update, back up, return to the original) and a copy of the settings. */
@Composable
fun ClockToolsScreen(navController: NavController, viewModel: MainViewModel) {
    val context = LocalContext.current
    val res = LocalResources.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val connected by viewModel.deviceConnected.collectAsState()
    val status by viewModel.clockStatus.collectAsState()
    val updatingNow by viewModel.updating.collectAsState()
    var message by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pendingFirmware by remember { mutableStateOf<Pair<ByteArray, String>?>(null) }
    var pendingBackup by remember { mutableStateOf<ByteArray?>(null) }
    var pendingSettingsJson by remember { mutableStateOf<String?>(null) }
    var confirmFullBackup by remember { mutableStateOf(false) }
    var confirmActivation by remember { mutableStateOf(false) }
    var confirmRevert by remember { mutableStateOf(false) }
    /** Firmware from a file, to install over the original one (null = the version that comes with the app). */
    var activationFile by remember { mutableStateOf<Pair<ByteArray, String>?>(null) }

    LaunchedEffect(message) {
        message?.let { snackbar.showSnackbar(it); message = null }
    }

    fun run(label: String, done: String? = null, block: suspend PvvxDeviceController.() -> Unit) {
        if (busy) {
            if (done != null) message = res.getString(R.string.tools_clock_busy)
            return
        }
        busy = true
        AppLogger.i(TAG, "action: $label")
        viewModel.clockAction(block) { r ->
            busy = false
            message = r.exceptionOrNull()?.let { res.getString(R.string.tools_action_failed_fmt, label, it.message ?: "") } ?: done
        }
    }

    val plus = connected && !viewModel.originalFirmware
    val format = status?.format
    val locked = busy || updatingNow
    LaunchedEffect(plus) {
        if (plus) run(res.getString(R.string.tools_action_read_status)) { viewModel.setClockStatus(readStatus()) }
    }

    /** After the original firmware was sent: forget the login key, wait for the clock, result text. */
    suspend fun originalSent(): String {
        // The original software needs its own login; the next connect detects it.
        viewModel.stopActiveConnection()
        AppLogger.i(TAG, "original software sent")
        MiKeyStore.forgetOriginalLogin(context, viewModel.activeMac)
        AppLogger.i(TAG, "old login key forgotten: the next connect pairs")
        viewModel.installStep(3)
        return res.getString(if (viewModel.clockBackOnAir()) R.string.tools_original_done else R.string.tools_original_not_found)
    }

    // ---- file pickers ----
    val firmwarePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val data = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(uri)?.use { it.readBytes() } }
            // A full backup holds the whole memory: install only the firmware inside it.
            val backup = data != null && data.size == FirmwareFile.BACKUP_SIZE
            val image = if (data != null && backup) withContext(Dispatchers.Default) { FirmwareFile.fromBackup(data) } else data
            val kind = image?.let { describeFirmware(res, it) }
            AppLogger.i(TAG, "firmware file: ${data?.size} bytes, full backup $backup, firmware ${image?.size} bytes, $kind")
            when {
                backup && kind == null -> message = res.getString(R.string.tools_backup_no_firmware)
                image == null || kind == null -> message = res.getString(R.string.tools_not_firmware)
                else -> {
                    // An old CGD1+ version can damage the settings memory (a backup from a week before cost the PIN and the ringtone name).
                    val otherVersion = FirmwareFile.kind(image) == FirmwareFile.Kind.MODIFIED && !image.contentEquals(bundledFirmware(context))
                    AppLogger.i(TAG, "firmware file: other version than the app's = $otherVersion")
                    val label = kind +
                        (if (backup) res.getString(R.string.tools_fw_from_backup) else "") +
                        (if (otherVersion) res.getString(R.string.tools_fw_other_version) else "")
                    when {
                        plus -> pendingFirmware = image to label
                        FirmwareFile.kind(image) == FirmwareFile.Kind.ORIGINAL -> message = res.getString(R.string.tools_file_is_original)
                        else -> { activationFile = image to label; confirmActivation = true }
                    }
                }
            }
        }
    }
    val saveBackup = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val data = pendingBackup
        pendingBackup = null
        if (uri == null) message = res.getString(R.string.tools_backup_not_saved)
        if (uri == null || data == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(data) } }
            AppLogger.i(TAG, "full backup saved, ${data.size} bytes")
            message = res.getString(R.string.tools_backup_saved)
        }
    }
    val saveSettings = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val json = pendingSettingsJson
        pendingSettingsJson = null
        if (uri == null || json == null) return@rememberLauncherForActivityResult
        scope.launch {
            withContext(Dispatchers.IO) { context.contentResolver.openOutputStream(uri)?.use { it.write(json.toByteArray()) } }
            AppLogger.i(TAG, "settings file saved")
            message = res.getString(R.string.tools_settings_saved)
        }
    }
    val restorePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
            } ?: return@launch
            // The whole file is checked before anything on the clock is touched.
            val file = ClockSettingsFile.parse(text, ClockZone.local())
            if (file == null) {
                AppLogger.w(TAG, "restore: not a settings file, ${text.length} characters")
                message = res.getString(R.string.tools_not_settings_file)
                return@launch
            }
            val done = res.getString(if (file.alarmsOff) R.string.tools_restored_alarms_off else R.string.tools_restored)
            run(res.getString(R.string.tools_action_restore_settings), done = done) {
                val fmt = viewModel.clockStatus.value?.format
                for (i in 0 until 16) deleteAlarm(i)
                for (a in file.alarms) saveAlarm(a, fmt ?: 4)
                val restored = file.deviceSettings(readDeviceSettings())
                writeDeviceSettings(restored)
                viewModel.showDeviceSettings(restored)
                file.snooze(fmt ?: 0)?.let {
                    writeSnooze(it)
                    viewModel.setSnoozeState(readSnooze())
                }
                file.hourlyBeep(fmt ?: 0)?.let {
                    writeHourlyBeep(it)
                    viewModel.loadHourlyBeep()
                    AppLogger.i(TAG, "settings restored: hourly beep")
                }
                viewModel.reloadAlarms()
                AppLogger.i(TAG, "settings restored: ${file.alarms.size} alarms, ${file.alarms.count { it.date > 0 }} with a date, snooze ${file.hasSnooze}")
            }
        }
    }

    fun saveSettingsCopy() = run(res.getString(R.string.tools_action_save_settings)) {
        val alarms = readAlarms()
        val st = readDeviceSettings()
        // Older clock firmware has no snooze settings or hourly beep.
        val snooze = orNull("snooze") { readSnooze() }
        val beep = if ((viewModel.clockStatus.value?.format ?: 0) >= 43) orNull("hourly beep") { readHourlyBeep() } else null
        pendingSettingsJson = ClockSettingsFile.build(alarms, st, snooze, beep)
        withContext(Dispatchers.Main) {
            viewModel.keepLinkThroughPause = true
            saveSettings.launch(ClockSettingsFile.FILE_NAME)
        }
    }

    Scaffold(
        snackbarHost = { CustomSnackbarHost(snackbar) },
        topBar = {
            StandardTopBar(
                title = stringResource(R.string.clock_tools_title),
                navController = navController,
                showProgress = locked,
                navigationEnabled = !locked
            )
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
            val needsConnection = stringResource(R.string.tools_needs_connection)
            val needsPlus = if (connected) stringResource(R.string.needs_plus_firmware) else needsConnection

            SectionHeader(stringResource(R.string.tools_group_firmware))
            SettingCard(
                title = stringResource(R.string.tools_clock_firmware),
                subtitle = when {
                    plus -> friendlyBuild(res, format)
                    connected -> stringResource(R.string.tools_fw_original)
                    else -> stringResource(R.string.tools_fw_not_connected)
                },
                trailing = if (connected) null else ({
                    TextButton(onClick = { viewModel.autoConnect() }, enabled = !locked) { Text(stringResource(R.string.connect)) }
                })
            )
            NavCard(
                title = stringResource(R.string.tools_backup),
                subtitle = when {
                    !plus -> needsPlus
                    (format ?: 99) < 35 -> stringResource(R.string.needs_clock_firmware, versionLabel(friendlyVersion(35)))
                    else -> null
                },
                enabled = plus && (format ?: 0) >= 35 && !locked
            ) { confirmFullBackup = true }
            NavCard(
                title = stringResource(R.string.tools_install_file),
                subtitle = if (connected) stringResource(R.string.tools_install_file_desc) else needsConnection,
                enabled = connected && !locked
            ) {
                viewModel.keepLinkThroughPause = true
                firmwarePicker.launch(arrayOf("*/*"))
            }
            val installedVersion = if (plus) friendlyVersion(format) else null
            val canUpdate = plus && installedVersion != null && installedVersion < BUNDLED_VERSION
            NavCard(
                title = if (canUpdate) stringResource(R.string.tools_update_to, versionLabel(BUNDLED_VERSION))
                else stringResource(R.string.tools_install_plus),
                subtitle = when {
                    canUpdate && installedVersion == 0 -> stringResource(R.string.tools_installed_test)
                    canUpdate -> stringResource(R.string.tools_installed_version, versionLabel(installedVersion))
                    plus -> stringResource(R.string.tools_up_to_date)
                    else -> stringResource(R.string.tools_version, versionLabel(BUNDLED_VERSION))
                },
                enabled = (!plus || canUpdate) && !locked
            ) {
                if (canUpdate) scope.launch {
                    val data = bundledFirmware(context)
                    AppLogger.i(TAG, "tap: update to bundled version $BUNDLED_VERSION from $installedVersion")
                    pendingFirmware = data to res.getString(R.string.tools_plus_firmware_version, versionLabel(BUNDLED_VERSION))
                } else {
                    activationFile = null
                    confirmActivation = true
                }
            }
            NavCard(
                title = stringResource(R.string.tools_return_original),
                subtitle = when {
                    plus -> null
                    connected -> stringResource(R.string.tools_already_original)
                    else -> needsConnection
                },
                enabled = plus && !locked
            ) { confirmRevert = true }

            SectionHeader(stringResource(R.string.tools_group_settings))
            NavCard(
                title = stringResource(R.string.tools_save_file),
                subtitle = if (plus) null else needsPlus,
                enabled = plus && !locked
            ) { saveSettingsCopy() }
            NavCard(
                title = stringResource(R.string.tools_restore_file),
                subtitle = if (plus) null else needsPlus,
                enabled = plus && !locked
            ) {
                viewModel.keepLinkThroughPause = true
                restorePicker.launch(arrayOf("application/json", "*/*"))
            }

            Spacer(Modifier.height(24.dp))
        }
    }

    fun backToOriginal(ring: Boolean, file: ByteArray?) {
        busy = true
        AppLogger.i(TAG, "tap: return to original software (change the ringtone: $ring, from a file: ${file != null})")
        if (file == null) {
            // Qingping's firmware is never shipped with the app: fetched from their server first.
            viewModel.jobLabel.value = res.getString(R.string.tools_downloading_original)
            viewModel.jobProgress.floatValue = 0f
        } else if (!ring) viewModel.installStep(1)
        viewModel.launchTask {
            try {
                val image = file ?: try {
                    QingpingFiles.originalFirmware()
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    throw OriginalNotDownloaded(e)
                }
                if (file == null) {
                    viewModel.jobProgress.floatValue = -1f
                    if (!ring) viewModel.installStep(1)
                }
                viewModel.exclusive(dropLink = false) {
                    if (ring) {
                        try {
                            viewModel.ringtoneForOriginal()
                        } catch (e: Exception) {
                            if (e is CancellationException && e !is TimeoutCancellationException) throw e
                            AppLogger.w(TAG, "ringtone not replaced: ${e.message}")
                            throw RingNotReplaced()
                        }
                        viewModel.installStep(1)
                    }
                    viewModel.flashWithRetry(image, onLabel = { viewModel.installStep(1) }) { p -> viewModel.installSent(p) }
                }
                message = originalSent()
            } catch (e: Exception) {
                AppLogger.e(TAG, "return to original failed", e)
                message = when {
                    e is OriginalNotDownloaded -> res.getString(R.string.tools_original_download_failed)
                    e is RingNotReplaced -> res.getString(R.string.tools_ring_not_replaced)
                    e is FirmwareRefused && e.message != null -> e.message
                    else -> res.getString(R.string.tools_original_failed)
                }
            } finally {
                busy = false
                viewModel.installStep(0)
            }
        }
    }

    if (confirmRevert) {
        OriginalQuestion(viewModel, onDismiss = { confirmRevert = false }) { ring ->
            confirmRevert = false
            backToOriginal(ring, null)
        }
    }

    // ---- confirmations ----
    pendingFirmware?.let { (data, kind) ->
        if (FirmwareFile.kind(data) == FirmwareFile.Kind.ORIGINAL) {
            OriginalQuestion(viewModel, onDismiss = { pendingFirmware = null }) { ring ->
                pendingFirmware = null
                backToOriginal(ring, data)
            }
        } else ConfirmDialog(
            title = stringResource(R.string.tools_update_confirm_title),
            text = stringResource(R.string.tools_label_then_text, kind, stringResource(R.string.tools_update_confirm_text)),
            confirm = stringResource(R.string.tools_install),
            onDismiss = { pendingFirmware = null }
        ) {
            pendingFirmware = null
            busy = true
            viewModel.installStep(1)
            viewModel.launchTask {
                try {
                    val ok = viewModel.exclusive(dropLink = false) {
                        viewModel.flashWithRetry(data, onLabel = { viewModel.installStep(1) }) { p -> viewModel.installSent(p) }
                        viewModel.reconnectAfterRestart()
                    }
                    message = res.getString(if (ok) R.string.tools_updated_connected else R.string.tools_update_sent)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "flash failed", e)
                    message = if (e is TimeoutCancellationException) res.getString(R.string.tools_update_stopped)
                    else res.getString(R.string.tools_update_failed, e.message ?: "")
                } finally {
                    busy = false
                    viewModel.installStep(0)
                }
            }
        }
    }

    if (confirmActivation) {
        val steps = stringResource(R.string.tools_activate_text)
        ConfirmDialog(
            title = stringResource(R.string.tools_activate_title),
            text = activationFile?.let { stringResource(R.string.tools_label_then_text, it.second, steps) } ?: steps,
            confirm = stringResource(R.string.tools_start),
            onDismiss = { confirmActivation = false }
        ) {
            confirmActivation = false
            val chosen = activationFile?.first
            activationFile = null
            busy = true
            viewModel.installStep(1, activates = true)
            viewModel.launchTask { // goes on when the page is left
                try {
                    val firmware = chosen ?: bundledFirmware(context)
                    AppLogger.i(TAG, "install over the original: ${firmware.size} bytes, from a file: ${chosen != null}")
                    val ok = viewModel.exclusive(dropLink = true) {
                        val keys = viewModel.clock.activateOriginal(viewModel.activeBluetoothDevice()) {
                            AppLogger.i(TAG, "install over the original: $it")
                            if (viewModel.jobStep.intValue == 1) viewModel.installStep(MainViewModel.ACTIVATING) // connected
                        }
                        // Keep the keys: they are the clock's.
                        MiKeyStore(context).store(viewModel.activeMac, keys)
                        viewModel.clock.flashFirmware(firmware) { p -> viewModel.installSent(p) }
                        viewModel.reconnectAfterRestart()
                    }
                    message = res.getString(if (ok) R.string.tools_activate_connected else R.string.tools_activate_sent)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "activation/flash failed", e)
                    message = when (e) {
                        is PairingRefused -> res.getString(R.string.tools_pairing_refused)
                        is AlreadyModified -> res.getString(R.string.tools_already_modified)
                        is TimeoutCancellationException -> res.getString(R.string.tools_activate_stopped)
                        else -> res.getString(R.string.tools_failed, e.message ?: "")
                    }
                } finally {
                    busy = false
                    viewModel.installStep(0)
                }
            }
        }
    }

    if (confirmFullBackup) {
        ConfirmDialog(
            title = stringResource(R.string.tools_backup),
            text = stringResource(R.string.tools_backup_confirm_text),
            confirm = stringResource(R.string.tools_start),
            onDismiss = { confirmFullBackup = false }
        ) {
            confirmFullBackup = false
            busy = true
            viewModel.jobProgress.floatValue = 0f
            viewModel.launchTask {
                try {
                    viewModel.exclusive(dropLink = false) {
                        viewModel.jobLabel.value = res.getString(R.string.tools_backing_up)
                        val image = viewModel.clock.readFullFlash { p -> viewModel.jobProgress.floatValue = p }
                        pendingBackup = image
                        AppLogger.i(TAG, "full backup read: ${image.size} bytes")
                        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                        withContext(Dispatchers.Main) {
                            try {
                                viewModel.keepLinkThroughPause = true
                                saveBackup.launch("cgd1-flash-$stamp.bin")
                            } catch (e: Exception) {
                                AppLogger.w(TAG, "save dialog not available: ${e.message}")
                            }
                        }
                        message = res.getString(R.string.tools_backup_ready)
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "full backup failed", e)
                    message = res.getString(R.string.tools_backup_failed)
                } finally {
                    busy = false
                    viewModel.jobProgress.floatValue = -1f
                }
            }
        }
    }
}

/**
 * Both ways back to the original firmware (the button, a file) ask this. The ringtone is asked
 * about only when the original firmware can't play it. [onGo] gets whether to replace the ringtone first.
 */
@Composable
private fun OriginalQuestion(viewModel: MainViewModel, onDismiss: () -> Unit, onGo: (ring: Boolean) -> Unit) {
    var plays by remember { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(Unit) {
        plays = orNull("ringtone check") { viewModel.clock.originalPlaysRingtone() } ?: false
    }
    val fine = plays ?: return
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.tools_return_original)) },
        text = if (fine) null else ({ Text(stringResource(R.string.tools_original_ring_text)) }),
        confirmButton = {
            if (fine) {
                TextButton(onClick = { onGo(false) }) { Text(stringResource(R.string.tools_return)) }
            } else {
                TextButton(onClick = { onGo(false) }) { Text(stringResource(R.string.tools_dont_change)) }
                TextButton(onClick = { onGo(true) }) { Text(stringResource(R.string.tools_change)) }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } }
    )
}
