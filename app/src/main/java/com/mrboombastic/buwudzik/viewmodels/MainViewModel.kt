package com.mrboombastic.buwudzik.viewmodels

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.icu.util.TimeZone
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mrboombastic.buwudzik.R
import com.mrboombastic.buwudzik.data.AlarmTitleRepository
import com.mrboombastic.buwudzik.data.DeviceLocalDataCleaner
import com.mrboombastic.buwudzik.data.DeviceProfile
import com.mrboombastic.buwudzik.data.DeviceProfileRepository
import com.mrboombastic.buwudzik.data.SensorRepository
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.data.TokenStorage
import com.mrboombastic.buwudzik.data.normalizedBluetoothMac
import com.mrboombastic.buwudzik.device.Alarm
import com.mrboombastic.buwudzik.device.BleDeviceController
import com.mrboombastic.buwudzik.device.PvvxDeviceController
import com.mrboombastic.buwudzik.device.BluetoothScanner
import com.mrboombastic.buwudzik.device.DeviceController
import com.mrboombastic.buwudzik.device.DeviceSettings
import com.mrboombastic.buwudzik.device.DisconnectionReason
import com.mrboombastic.buwudzik.device.SensorData
import com.mrboombastic.buwudzik.ui.utils.BluetoothUtils
import com.mrboombastic.buwudzik.utils.AppLogger
import com.mrboombastic.buwudzik.widget.SensorWidgetRefresher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.milliseconds

sealed interface UploadEvent {
    data class Success(val message: String) : UploadEvent
    data class Error(val message: String) : UploadEvent
}

class MainViewModel(
    private val scanner: BluetoothScanner,
    private val settingsRepository: SettingsRepository,
    private val deviceProfileRepository: DeviceProfileRepository,
    private val applicationContext: Context
) : ViewModel() {

    companion object {
        /** Install step: this phone is made known to a clock with the original firmware. */
        const val ACTIVATING = 4
        private const val TAG = "MainViewModel"
        private const val METADATA_READ_ATTEMPTS = 3

        /** How long [ensureConnected] waits for the connection to be (re)established. */
        private const val TIMEOUT_ENSURE_CONNECTED = 45000L
        private const val AUTO_CONNECT_MS = 70_000L
    }

    private fun sensorRepo() = SensorRepository(
        applicationContext,
        deviceProfileRepository.getActiveDeviceId() ?: "",
        deviceProfileRepository
    )

    private fun alarmTitleRepo() = AlarmTitleRepository(
        applicationContext,
        deviceProfileRepository.getActiveDeviceId() ?: ""
    )

    val activeDevice: StateFlow<DeviceProfile?> = deviceProfileRepository.activeProfile
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = deviceProfileRepository.getActiveProfile()
        )

    val activeMac: String
        get() = deviceProfileRepository.getActiveDeviceId() ?: ""

    val devices: StateFlow<List<DeviceProfile>> = deviceProfileRepository.profilesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun setActiveDevice(mac: String) {
        if (deviceProfileRepository.getByMac(mac) == null) {
            AppLogger.w(TAG, "Ignoring request to activate unsaved device $mac")
            return
        }
        if (activeMac.normalizedBluetoothMac() == mac.normalizedBluetoothMac()) {
            checkPairingStatus()
            return
        }
        AppLogger.d(TAG, "Setting active device to $mac")
        deviceProfileRepository.setActiveDeviceId(mac)
    }

    fun getSavedDevice(mac: String): DeviceProfile? = deviceProfileRepository.getByMac(mac)

    /**
     * Saves [profile], makes it the active device and, if it already has a token, connects to it.
     * Without a token the Home screen guides the user through pairing, which needs the clock
     * to be put in pairing mode first.
     *
     * @param replacedToken the device's token from before it was overwritten for this call.
     * The clock keeps only the token it was last paired with, so a shared QR code can be out
     * of date; if the clock rejects the new token, this one is put back.
     */
    fun addDevice(profile: DeviceProfile, replacedToken: ByteArray? = null) {
        deviceProfileRepository.addOrUpdate(profile)
        val mac = profile.mac.normalizedBluetoothMac()
        val hasToken = _deviceController.isDevicePaired(mac)
        tokenBeforeImport = replacedToken?.let { mac to it }

        if (activeMac.normalizedBluetoothMac() != mac) {
            connectAfterActivation = mac.takeIf { hasToken }
            setActiveDevice(mac)
            return
        }

        // Already active, so the active device flow will not fire. The token may have just
        // changed, so any existing link has to be replaced.
        checkPairingStatus()
        if (hasToken) {
            stopActiveConnection()
            connectOrScan(connect = true)
        }
    }

    /** Connects when possible, otherwise makes sure the device can at least be seen. */
    private fun connectOrScan(connect: Boolean) {
        if (!_isBluetoothEnabled.value) return
        if (connect && BluetoothUtils.hasBluetoothPermissions(applicationContext)) {
            connectToDevice()
        } else {
            startScanning()
        }
    }

    fun removeDevice(mac: String) {
        DeviceLocalDataCleaner.wipeAllLocalStateForDevice(applicationContext, mac)
        deviceProfileRepository.remove(mac)
        viewModelScope.launch {
            SensorWidgetRefresher.updateDeviceData(applicationContext, mac)
            SensorWidgetRefresher.updateAll(applicationContext)
        }
    }

    fun updateDeviceAlias(mac: String, alias: String) {
        val profile = deviceProfileRepository.getByMac(mac)
        if (profile != null) {
            deviceProfileRepository.addOrUpdate(profile.copy(alias = alias))
        }
    }

    fun updateDeviceBatteryType(mac: String, batteryType: String) {
        val profile = deviceProfileRepository.getByMac(mac)
        if (profile != null) {
            deviceProfileRepository.addOrUpdate(profile.copy(batteryType = batteryType))
            // Recompute cached battery immediately so UI reflects battery-type change without waiting for next scan.
            if (activeMac == mac) {
                sensorRepo().reapplyBatteryCorrection()?.let { corrected ->
                    _sensorData.value = corrected
                }
            }
        }
    }

    private val _sensorData = MutableStateFlow<SensorData?>(null)
    val sensorData: StateFlow<SensorData?> = _sensorData.asStateFlow()

    private val _deviceConnected = MutableStateFlow(false)
    val deviceConnected: StateFlow<Boolean> = _deviceConnected.asStateFlow()

    private val _deviceConnecting = MutableStateFlow(false)
    val deviceConnecting: StateFlow<Boolean> = _deviceConnecting.asStateFlow()

    private val _alarms = MutableStateFlow<List<Alarm>>(emptyList())
    val alarms: StateFlow<List<Alarm>> = _alarms.asStateFlow()

    private val _deviceSettings = MutableStateFlow<DeviceSettings?>(null)
    val deviceSettings: StateFlow<DeviceSettings?> = _deviceSettings.asStateFlow()

    private val _isBluetoothEnabled = MutableStateFlow(false)
    val isBluetoothEnabled: StateFlow<Boolean> = _isBluetoothEnabled.asStateFlow()

    private val _isPaired = MutableStateFlow(false)
    val isPaired: StateFlow<Boolean> = _isPaired.asStateFlow()

    // ── Upload state (survives configuration changes) ──────────────────────────
    private val _isUploading = MutableStateFlow(false)
    val isUploading: StateFlow<Boolean> = _isUploading.asStateFlow()

    private val _isConverting = MutableStateFlow(false)
    val isConverting: StateFlow<Boolean> = _isConverting.asStateFlow()

    private val _uploadProgress = MutableStateFlow(0f)
    val uploadProgress: StateFlow<Float> = _uploadProgress.asStateFlow()

    private val _uploadEndsAt = MutableStateFlow<Long?>(null)
    /** When the ringtone will be ready on the clock (phone time in ms); null = not known yet. */
    val uploadEndsAt: StateFlow<Long?> = _uploadEndsAt.asStateFlow()
    private var sendTime: com.mrboombastic.buwudzik.utils.SendTime? = null
    /** Size of the sound being sent; set before step 2. */
    var uploadBytes = 0L

    private val _uploadStartTime = MutableStateFlow(0L)

    private val _uploadEvents = Channel<UploadEvent>(Channel.BUFFERED)
    val uploadEvents = _uploadEvents.receiveAsFlow()

    /** CGD1+ firmware link (also used for activation, updates and backup). */
    private val pvvx = PvvxDeviceController(applicationContext)
    /** Original Qingping firmware link (Mi login with the clock's token). */
    private val original by lazy { BleDeviceController(applicationContext) }
    private var _deviceController: DeviceController = pvvx
    private val _controllerState = MutableStateFlow(_deviceController)
    val deviceController: DeviceController get() = _deviceController

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val isBusy: StateFlow<Boolean> = _controllerState
        .flatMapLatest { controller -> controller.isBusy }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), _deviceController.isBusy.value)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val disconnectionEvent: StateFlow<DisconnectionReason?> = _controllerState
        .flatMapLatest { controller -> controller.disconnectionEvent }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), _deviceController.disconnectionEvent.value)

    fun clearDisconnectionEvent() = _deviceController.clearDisconnectionEvent()

    private val _connectionError = MutableStateFlow<String?>(null)
    val connectionError: StateFlow<String?> = _connectionError.asStateFlow()

    fun clearConnectionError() {
        _connectionError.value = null
    }

    private val _pinAsk = MutableStateFlow<com.mrboombastic.buwudzik.device.PinAsk?>(null)
    /** Set when the clock wants a PIN this phone does not know. */
    val pinAsk: StateFlow<com.mrboombastic.buwudzik.device.PinAsk?> = _pinAsk.asStateFlow()

    fun dismissPin() { _pinAsk.value = null }

    fun enterPin(pin: String) {
        _pinAsk.value = null
        com.mrboombastic.buwudzik.data.PinStorage(applicationContext).save(activeMac, pin)
        AppLogger.i(TAG, "pin typed, connecting again")
        connectToDevice()
    }

    fun checkPairingStatus() {
        val mac = activeMac
        _isPaired.value = mac.isNotEmpty() && _deviceController.isDevicePaired(mac)
    }

    fun deviceSheetSwipeHintAlreadyShown(): Boolean = settingsRepository.deviceSheetSwipeHintShown

    fun markDeviceSheetSwipeHintSeen() {
        settingsRepository.deviceSheetSwipeHintShown = true
    }

    fun handleUnexpectedDisconnect() {
        rssiPollJob?.cancel()
        rssiPollJob = null
        _deviceConnected.value = false
        _deviceConnecting.value = false
        AppLogger.d(TAG, "Handled unexpected disconnect, restarting scan")
        // Always restart: connect failures often call startScanning() first; a second start is ignored
        // while the job is still winding down, leaving no active collection.
        restartScanning()
    }

    private var scanJob: Job? = null
    private var rssiPollJob: Job? = null
    private var connectionJob: Job? = null

    /** Device to connect to as soon as it becomes active, set when adding one with a token. */
    private var connectAfterActivation: String? = null
    private var reconnectOnResume = false

    /** MAC and token to restore if the token that replaced it is rejected; see [addDevice]. */
    private var tokenBeforeImport: Pair<String, ByteArray>? = null

    /**
     * Puts back the token a QR import replaced, when the clock has just rejected the imported
     * one (the controller removes a rejected token). Returns true if a token was restored.
     */
    private fun restoreTokenAfterRejectedImport(mac: String): Boolean {
        val (importedMac, previousToken) = tokenBeforeImport ?: return false
        if (importedMac != mac.normalizedBluetoothMac() || _deviceController.isDevicePaired(mac)) {
            return false
        }
        tokenBeforeImport = null
        TokenStorage(applicationContext).storeToken(mac, previousToken)
        AppLogger.w(TAG, "Imported token for $mac was rejected, restored the previous one")
        return true
    }

    init {
        _isBluetoothEnabled.value = BluetoothUtils.isBluetoothEnabled(applicationContext)
        deviceProfileRepository.activeDeviceIdFlow
            .distinctUntilChanged()
            .onEach { mac ->
                AppLogger.d(TAG, "Active device changed to $mac, resetting UI and connections")

                // A new clock is probed with CGD1+ first; original firmware is detected on connect.
                useController(pvvx)
                originalFirmware = false

                stopActiveConnection()
                updateActiveDeviceUiState()

                // Ensure callbacks are attached to the current controller instance
                attachLiveSensorCallbacks()

                val connect = mac != null && mac == connectAfterActivation
                connectAfterActivation = null
                if (mac != null) connectOrScan(connect)
            }
            .launchIn(viewModelScope)
    }

    /** Reset cached device UI when there is no selected profile (e.g. all devices removed). */
    private fun updateActiveDeviceUiState() {
        _sensorData.value = if (activeMac.isNotEmpty()) sensorRepo().getSensorData() else null
        _alarms.value = emptyList()
        _deviceSettings.value = null
        _deviceConnected.value = false
        _deviceConnecting.value = false
        _connectionError.value = null
        _pinAsk.value = null
        checkPairingStatus()
    }

    fun updateBluetoothState(enabled: Boolean) {
        // Logged so a report shows when the phone itself turned Bluetooth off (auto-off timers, airplane mode).
        // Only real changes: the screen re-registers the listener on every return and gets the
        // current state again, which logged "turned on" while Bluetooth never went off.
        if (enabled != _isBluetoothEnabled.value)
            AppLogger.i(TAG, "phone Bluetooth turned ${if (enabled) "on" else "off"} (connected=${_deviceConnected.value}, busy=$holdConnections)")
        _isBluetoothEnabled.value = enabled
        if (enabled) {
            startScanning()
        } else {
            scanJob?.cancel()
            stopActiveConnection()
        }
    }

    fun refreshBluetoothState() {
        updateBluetoothState(BluetoothUtils.isBluetoothEnabled(applicationContext))
    }

    fun stopActiveConnection() {
        reconnectOnResume = false
        rssiPollJob?.cancel(); rssiPollJob = null
        connectionJob?.cancel()
        scanJob?.cancel(); scanJob = null
        _deviceController.disconnect()
        _deviceConnected.value = false
        _deviceConnecting.value = false
    }

    /**
     * Drops the GATT link when the app leaves the foreground, but remembers that it has to come
     * back. System pickers (e.g. choosing an audio file for a ringtone) pause the activity too,
     * so without this the device would stay disconnected after returning to the app.
     */
    /** Set before opening a file picker: the activity pauses, but the link must stay. */
    @Volatile var keepLinkThroughPause = false

    fun suspendActiveConnection() {
        if (keepLinkThroughPause) {
            keepLinkThroughPause = false
            AppLogger.d(TAG, "File picker open, keeping the connection")
            return
        }
        // A ringtone upload takes tens of seconds; dropping GATT because the screen dimmed or the
        // user glanced at another app would corrupt the transfer, so keep the link in that case.
        // Also between update attempts and during backups (holdConnections), not only mid-transfer.
        if (_deviceController.isBusy.value || holdConnections) {
            AppLogger.d(TAG, "Device operation in progress, keeping the connection alive")
            return
        }
        val keep = settingsRepository.backgroundMinutes
        if (keep != 0 && _deviceConnected.value) {
            backgroundJob?.cancel()
            if (keep < 0) { AppLogger.d(TAG, "Left the app: staying connected (always)"); return }
            AppLogger.d(TAG, "Left the app: staying connected for $keep min")
            backgroundJob = viewModelScope.launch {
                delay((keep * 60_000L).milliseconds)
                AppLogger.d(TAG, "Background time over, disconnecting")
                dropForBackground()
            }
            return
        }
        dropForBackground()
    }

    private var backgroundJob: Job? = null

    private fun dropForBackground() {
        val wasLinked = _deviceConnected.value || _deviceConnecting.value
        stopActiveConnection()
        reconnectOnResume = wasLinked
        if (wasLinked) AppLogger.d(TAG, "Connection suspended, will reconnect when app returns")
    }

    /**
     * Back in the app: the "stay connected after leaving" time no longer runs. It used to go on when
     * the link was still up, and dropped it in the middle of using the app.
     */
    fun cancelBackgroundDisconnect() {
        if (backgroundJob?.isActive == true) AppLogger.d(TAG, "Back in the app: staying connected")
        backgroundJob?.cancel(); backgroundJob = null
    }

    /** Restores the connection dropped by [suspendActiveConnection]. Returns true if reconnecting. */
    fun resumeConnectionIfNeeded(): Boolean {
        backgroundJob?.cancel(); backgroundJob = null
        if (!reconnectOnResume) return false
        reconnectOnResume = false
        if (activeMac.isEmpty() || !_isBluetoothEnabled.value) return false
        AppLogger.d(TAG, "App returned to foreground, reconnecting to $activeMac")
        connectToDevice()
        return true
    }

    /**
     * Makes sure the device is connected before a long BLE operation (e.g. ringtone upload)
     * and waits for an in-flight connection attempt to finish.
     */
    suspend fun ensureConnected(timeoutMs: Long = TIMEOUT_ENSURE_CONNECTED): Boolean {
        if (_deviceConnected.value) return true
        if (activeMac.isEmpty() || !_isBluetoothEnabled.value) return false
        if (!_deviceConnecting.value) {
            AppLogger.d(TAG, "Device not connected, connecting before operation...")
            connectToDevice()
        }
        return withTimeoutOrNull(timeoutMs.milliseconds) {
            deviceConnected.first { it }
        } == true
    }

    /**
     * Runs a long device operation (e.g. a ringtone upload) in the ViewModel scope, so that
     * navigating away or a configuration change does not cancel it midway.
     */
    fun runDeviceOperation(block: suspend () -> Unit): Job? {
        if (_isUploading.value || _isConverting.value) return null
        return viewModelScope.launch { block() }
    }

    private val _uploadStep = MutableStateFlow(1)
    /** 1 = preparing the sound and the clock, 2 = sending, 3 = the clock checks it. */
    val uploadStep: StateFlow<Int> = _uploadStep.asStateFlow()

    fun beginUpload() {
        _uploadStep.value = 1
        _isUploading.value = true
        _uploadProgress.value = 0f
        _uploadStartTime.value = System.currentTimeMillis()
        _uploadEndsAt.value = null; sendTime = null
    }

    fun endUpload() {
        _isUploading.value = false
        _isConverting.value = false
    }

    fun setConverting(converting: Boolean) {
        _isConverting.value = converting
    }

    fun updateUploadProgress(step: Int, part: Float) {
        val now = System.currentTimeMillis()
        if (step != _uploadStep.value) {
            AppLogger.i(TAG, "ringtone: step ${_uploadStep.value} took ${(now - _uploadStartTime.value) / 1000.0} s")
            if (_uploadStep.value == 2) { // remembered for the next one
                val speed = uploadBytes * 1000.0 / (now - _uploadStartTime.value).coerceAtLeast(1)
                if (now - _uploadStartTime.value > 5_000) settingsRepository.sendSpeed = speed
                AppLogger.i(TAG, "ringtone: sent $uploadBytes bytes at ${speed.toInt()} bytes/s")
            }
            _uploadStep.value = step; _uploadStartTime.value = now; _uploadProgress.value = 0f
        }
        _uploadProgress.value = maxOf(_uploadProgress.value, part.coerceIn(0f, 1f)) // never back within a step
        if (step >= 2) {
            val t = sendTime ?: com.mrboombastic.buwudzik.utils.SendTime(uploadBytes, settingsRepository.sendSpeed).also { sendTime = it }
            t.progress(step, part, now)
            _uploadEndsAt.value = t.endsAt
        }
    }

    fun sendUploadEvent(event: UploadEvent) {
        _uploadEvents.trySend(event)
    }

    fun startScanning() {
        // A running connection attempt restarts the scan itself if it fails.
        if (_deviceConnecting.value) {
            AppLogger.v(TAG, "Connection attempt in progress, ignoring scan request.")
            return
        }

        if (scanJob?.isActive == true) {
            AppLogger.v(TAG, "Scan already active, ignoring start request.")
            return
        }

        val scanMode = settingsRepository.scanMode
        AppLogger.d(TAG, "Starting global scanning flow with mode $scanMode...")
        scanJob = viewModelScope.launch(Dispatchers.IO) {
            scanner.scan(null, scanMode).collect { data ->
                val mac = data.macAddress.normalizedBluetoothMac()
                val profile = deviceProfileRepository.getByMac(mac)

                if (profile != null) {
                    AppLogger.d(TAG, "Received data for saved device $mac: $data")
                    val repo = SensorRepository(applicationContext, mac, deviceProfileRepository)
                    val correctedData = repo.saveSensorData(data)

                    if (mac == activeMac.normalizedBluetoothMac()) {
                        _sensorData.value = correctedData
                    }

                    SensorWidgetRefresher.updateDeviceData(applicationContext, mac)
                }
            }
        }
    }

    fun restartScanning() {
        AppLogger.d(TAG, "Restarting scan...")
        scanJob?.cancel()
        scanJob = null
        _sensorData.value = null
        startScanning()
    }

    fun stopScanning() {
        AppLogger.d(TAG, "Stopping scan (app going to background)...")
        scanJob?.cancel()
        scanJob = null
    }

    @SuppressLint("MissingPermission")
    fun connectToDevice(reloadAlarms: Boolean = true) {
        if (holdConnections) return
        if (_deviceConnecting.value || _deviceConnected.value) return
        disconnectedByUser = false

        val targetMac = activeMac
        if (targetMac.isEmpty()) {
            AppLogger.e(TAG, "No active device MAC configured")
            return
        }

        _deviceConnecting.value = true
        scanJob?.cancel()
        val previousConnection = connectionJob
        previousConnection?.cancel()

        connectionJob = viewModelScope.launch {
            try {
                // A cancelled attempt must finish unwinding before this one uses the same link.
                previousConnection?.join()

                val bluetoothManager =
                    applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
                val adapter = bluetoothManager.adapter
                val device = adapter.getRemoteDevice(targetMac)

                AppLogger.d(TAG, "Connecting with ${if (_deviceController === pvvx) "CGD1+" else "original firmware"} controller")
                _deviceController.connectAndAuthenticate(device)
                originalFirmware = _deviceController !== pvvx
                _deviceConnected.value = true
                _connectionError.value = null
                // The current token works, so there is nothing left to fall back to.
                if (tokenBeforeImport?.first == targetMac.normalizedBluetoothMac()) {
                    tokenBeforeImport = null
                }
                checkPairingStatus()

                attachLiveSensorCallbacks()

                rssiPollJob?.cancel()
                rssiPollJob = viewModelScope.launch {
                    while (isActive && _deviceConnected.value) {
                        try {
                            _deviceController.readRssi()
                        } catch (e: Exception) {
                            AppLogger.w(TAG, "RSSI poll failed: ${e.message}", e)
                        }
                        delay(BleDeviceController.DELAY_RSSI_POLL.milliseconds)
                    }
                }

                if (reloadAlarms) {
                    launch { loadDeviceMetadataAfterConnect() }
                }
            } catch (e: Exception) {
                // Cancelled on purpose (device switch, app in background): not a connection error.
                // A BLE timeout also arrives as a cancellation but leaves this job active.
                ensureActive()

                AppLogger.e(TAG, "Error connecting to clock ($targetMac): ${e.message}", e)
                val switchToOriginal = e is com.mrboombastic.buwudzik.device.OriginalFirmwareException && _deviceController === pvvx
                if (switchToOriginal) {
                    originalFirmware = true
                    // No token seeding from the Mi activation: that key is not the Qingping login
                    // token, and a wrong token makes the clock drop every login (2026-12-23 log).
                    AppLogger.i(TAG, "Original firmware found: switching to the original controller")
                }
                (e as? com.mrboombastic.buwudzik.device.PinNeededException)?.let { _pinAsk.value = it.ask }
                _deviceConnected.value = false
                val restoredToken = restoreTokenAfterRejectedImport(targetMac)
                _connectionError.value = if (restoredToken) {
                    applicationContext.getString(R.string.import_token_outdated)
                } else if (e is com.mrboombastic.buwudzik.device.PinNeededException) {
                    null // the PIN window says it
                } else {
                    e.message ?: "Connection failed"
                }
                checkPairingStatus()
                // Tear the half-open link down: otherwise the GATT client stays alive, keeps
                // delivering notifications and collides with the next connection attempt.
                // A running transfer is the exception - it owns the link and must finish.
                if (!_deviceController.isBusy.value) _deviceController.disconnect()
                _deviceConnecting.value = false
                if (switchToOriginal) {
                    useController(original)
                    _connectionError.value = null
                    connectToDevice(reloadAlarms)
                } else if (_deviceController !== pvvx) {
                    // Next attempt probes CGD1+ again (the clock may have been updated meanwhile).
                    useController(pvvx); restartScanning()
                } else if (restoredToken) connectToDevice(reloadAlarms) else restartScanning()
            } finally {
                // A newer attempt owns this flag once it has replaced this job.
                if (reloadAlarms && connectionJob == coroutineContext[Job]) {
                    _deviceConnecting.value = false
                }
            }
        }
    }

    /**
     * Shows changes made with the clock's button while the app is connected. The app read them only when
     * connecting: "all alarms on" by a 6 s hold still showed off (owner, 28 Dec 13:48). Called every few
     * seconds while the app is open.
     */
    suspend fun checkClockButton() {
        val settings = _deviceSettings.value ?: return
        val alarms = _alarms.value
        if (originalFirmware || _deviceController !== pvvx || !_deviceConnected.value || _clockStatus.value == null
            || holdConnections || pvvx.isBusy.value) return
        try {
            val (off, first) = pvvx.readButtonState()
            // Changed in the app meanwhile: what was read may be older. The next check looks again.
            if (_deviceSettings.value !== settings || _alarms.value !== alarms) return
            if (off != settings.masterAlarmDisabled) {
                AppLogger.i(TAG, "changed on the clock: all alarms off $off")
                pvvx.noteAllAlarmsOff(off)
                _deviceSettings.value = settings.copy(masterAlarmDisabled = off)
            }
            if (alarms.find { it.id == 0 }?.copy(title = "") != first) {
                AppLogger.i(TAG, "changed on the clock: alarm 1 is ${first?.let { "${it.getTimeString()} on=${it.enabled}" } ?: "empty"}")
                reloadAlarms()
            }
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            AppLogger.d(TAG, "clock button check: ${e.message}")
        }
    }

    suspend fun reloadAlarms() {
        try {
            delay(BleDeviceController.DELAY_ALARM_RELOAD.milliseconds)
            AppLogger.d(TAG, "Reloading alarms...")
            _alarms.value = fetchAlarmsWithTitles()
            AppLogger.d(TAG, "Reloaded ${_alarms.value.size} alarms")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error reloading alarms", e)
        }
    }

    private suspend fun fetchAlarmsWithTitles(): List<Alarm> {
        val titleRepo = alarmTitleRepo()
        val now = com.mrboombastic.buwudzik.utils.ClockZone.local()
        val mine = settingsRepository.timers.filter { it.startsWith("$activeMac|") }
        val deviceAlarms = _deviceController.readAlarms().filterNot { a ->
            // A timer that is over goes away by itself, whatever the setting for passed alarms says.
            val timer = mine.firstOrNull { it.split('|').getOrNull(1) == "${a.id}" }
                ?: if (a.timer) "$activeMac|${a.id}|${a.date}" /* set from another phone */ else return@filterNot false
            val at = timer.split('|').getOrNull(2)?.toLongOrNull() ?: 0L
            val sameTime = at / 60 % 1440 == a.hour * 60L + a.minute && a.days == 0
            if (sameTime && (a.enabled || at > now)) return@filterNot false
            settingsRepository.timers = settingsRepository.timers - timer
            if (!sameTime) return@filterNot false // the user made it into another alarm: keep it
            try {
                _deviceController.deleteAlarm(a.id); titleRepo.deleteTitle(a.id)
                AppLogger.i(TAG, "timer ${a.getTimeString()} is over, deleted"); true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                settingsRepository.timers = settingsRepository.timers + timer // next time
                AppLogger.w(TAG, "timer ${a.id} not deleted: ${e.message}"); false
            }
        }.filterNot { a ->
            // Only alarms that are off with a known, passed date (the clock switches them off after ringing).
            if (_deviceController !== pvvx || !settingsRepository.deletePassedAlarms ||
                !com.mrboombastic.buwudzik.utils.AlarmTimes.passed(a, now)) return@filterNot false
            try {
                pvvx.deleteAlarm(a.id); titleRepo.deleteTitle(a.id)
                AppLogger.i(TAG, "passed alarm ${a.id} (${a.getTimeString()}) deleted")
                true
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                AppLogger.w(TAG, "passed alarm ${a.id} not deleted: ${e.message}"); false
            }
        }
        return deviceAlarms.map { alarm ->
            alarm.copy(title = titleRepo.getTitle(alarm.id))
        }
    }

    private suspend fun <T> retryRead(what: String, block: suspend () -> T): T? {
        repeat(METADATA_READ_ATTEMPTS) { attempt ->
            try {
                return block()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error loading $what (attempt ${attempt + 1})", e)
                delay(BleDeviceController.DELAY_BLE_OPERATION.milliseconds)
            }
        }
        return null
    }

    /** Name, format and kHz of the ringtone on the clock. */
    private suspend fun readRingtone() {
        val version = _clockStatus.value?.format ?: 0
        if (version >= 48) try { clock.songAfterOriginal() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { AppLogger.w(TAG, "song after the original firmware: ${e.message}") }
        val named = if (version >= 24) retryRead("ringtone name") { clock.readRingtoneName() } else null
        val info = if (version >= 32) retryRead("ringtone details") { clock.readRingtoneInfo() } else null
        _ringtoneName.value = named?.first
        _ringtoneInfo.value = (info ?: com.mrboombastic.buwudzik.device.RingtoneInfo(null, null)).copy(format = named?.second)
        AppLogger.i(TAG, "ringtone on the clock: ${_ringtoneName.value ?: "(no name)"} ${_ringtoneInfo.value}")
    }

    /** The clock's version, asked again when it didn't answer right after connecting. */
    suspend fun clockVersion(): Int {
        if (_clockStatus.value == null && !originalFirmware) _clockStatus.value = retryRead("clock status") { clock.readStatus() }
        return _clockStatus.value?.format ?: 0
    }

    /** For the Sound page: fills in what is still missing. */
    fun loadRingtoneIfMissing() {
        if (originalFirmware || !_deviceConnected.value || _clockStatus.value != null || _isUploading.value || holdConnections) return
        viewModelScope.launch { if (clockVersion() > 0) readRingtone() }
    }

    /** True while the first reads after connecting run. */
    private val readingClock = MutableStateFlow(false)

    /**
     * Lets the first reads after a connection finish. A ringtone sent right after connecting made them
     * fail ("clock busy"), and then its name was not saved (owner's log 29 Dec 22:56).
     */
    suspend fun awaitClockRead() {
        val begun = System.currentTimeMillis()
        delay(300.milliseconds)
        if (withTimeoutOrNull(20_000.milliseconds) { readingClock.first { !it } } == null) AppLogger.w(TAG, "first reads still running")
        AppLogger.d(TAG, "waited ${System.currentTimeMillis() - begun} ms for the first reads")
    }

    private suspend fun loadDeviceMetadataAfterConnect() {
        readingClock.value = true
        try { readClockAfterConnect() } finally { readingClock.value = false }
        // Last: after a long time offline this can take minutes (and it needs the fast link).
        if (!originalFirmware && (_clockStatus.value?.format ?: 0) >= 5 && !_isUploading.value) syncHistory()
    }

    private suspend fun readClockAfterConnect() {
        AppLogger.d(TAG, "Clock connected, reading alarms and settings...")
        retryRead("alarms") { fetchAlarmsWithTitles() }?.let { alarmsWithTitles ->
            _alarms.value = alarmsWithTitles
            AppLogger.d(TAG, "Loaded ${alarmsWithTitles.size} alarms")
        }

        delay(BleDeviceController.DELAY_BLE_OPERATION.milliseconds)

        retryRead("settings") { _deviceController.readDeviceSettings() }?.let { settings ->
            _deviceSettings.value = settings
            AppLogger.d(TAG, "Loaded device settings: volume ${settings.volume}, brightness ${settings.screenBrightness}, " +
                "night ${settings.nightModeEnabled} ${settings.nightStartHour}:${settings.nightStartMinute}-${settings.nightEndHour}:${settings.nightEndMinute}, " +
                "all alarms off ${settings.masterAlarmDisabled}, ${settings.tempUnit}, ${settings.timeFormat}")

            // Check if the timezone needs sync (e.g. DST change)
            val currentPhoneTz = TimeZone.getTimeZone(com.mrboombastic.buwudzik.utils.ClockZone.zone().id) // or the zone chosen for the clock
            val now = System.currentTimeMillis()
            if (settings.timeZone.getOffset(now) != currentPhoneTz.getOffset(now)) {
                AppLogger.d(TAG, "Device timezone offset differs from phone, auto-syncing...")
                val updatedSettings = settings.copy(timeZone = currentPhoneTz)
                try {
                    _deviceController.writeDeviceSettings(updatedSettings)
                    _deviceSettings.value = updatedSettings
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error syncing timezone", e)
                }
            }
        }

        delay(BleDeviceController.DELAY_BLE_OPERATION.milliseconds)

        if (originalFirmware) {
            _clockStatus.value = null; _snooze.value = null
        } else _clockStatus.value = retryRead("clock status") { clock.readStatus() } // asked once before: no answer = no ringtone name for the whole connection

        if (!originalFirmware) try { _snooze.value = clock.readSnooze() } catch (e: Exception) {
            AppLogger.d(TAG, "Snooze settings not available: ${e.message}")
            _snooze.value = null
        }

        if (originalFirmware) { _ringtoneName.value = null; _ringtoneInfo.value = com.mrboombastic.buwudzik.device.RingtoneInfo(null, null) }
        else readRingtone()
        if (!originalFirmware && _clockStatus.value != null) restoreAfterUpdate()

        retryRead("firmware version") { _deviceController.readFirmwareVersion() }?.let { version ->
            _deviceSettings.value = _deviceSettings.value?.copy(firmwareVersion = version)
            AppLogger.d(TAG, "Loaded firmware version: $version")
        }
        // Link settings after the first reads: right after connecting the clock does not answer
        // for a few seconds (log 2026-12-24 11:32: the format query timed out, link stayed slow).
        if (_deviceController === pvvx) {
            try { pvvx.applyLinkSettings() } catch (e: Exception) { AppLogger.w(TAG, "link settings: ${e.message}") }
        }
    }

    private fun attachLiveSensorCallbacks() {
        _deviceController.onSensorData = { temperature, humidity ->
            val currentData = _sensorData.value
            val mac = activeMac
            val batteryFromStore = sensorRepo().getSensorData()?.battery
            val resolvedBattery = currentData?.battery ?: batteryFromStore ?: 0
            val updated = currentData?.copy(
                temperature = temperature.toDouble(),
                humidity = humidity.toDouble(),
                battery = resolvedBattery,
                timestamp = System.currentTimeMillis(),
                batteryMv = if (_deviceController === pvvx) pvvx.batteryMv else -1
            ) ?: SensorData(
                name = "clOwOck",
                macAddress = mac,
                temperature = temperature.toDouble(),
                humidity = humidity.toDouble(),
                battery = resolvedBattery,
                rssi = 0,
                timestamp = System.currentTimeMillis(),
                batteryMv = if (_deviceController === pvvx) pvvx.batteryMv else -1
            )
            if (mac.isNotEmpty()) {
                val repo = SensorRepository(applicationContext, mac, deviceProfileRepository)
                _sensorData.value = repo.saveConnectedSensorData(updated)
                // Live readings carry the voltage: same scale as the clock's own percentage.
                if (_deviceController === pvvx && pvvx.batteryMv > 1500) try {
                    com.mrboombastic.buwudzik.data.ReadingEvents.onBattery(applicationContext, mac,
                        ((pvvx.batteryMv - 2200) / 8).coerceIn(0, 100),
                        deviceProfileRepository.getByMac(mac)?.batteryType ?: com.mrboombastic.buwudzik.data.BatteryType.ALKALINE)
                } catch (e: Exception) { AppLogger.w(TAG, "battery alert: ${e.message}") }
                viewModelScope.launch {
                    SensorWidgetRefresher.updateDeviceData(applicationContext, mac)
                }
            } else {
                _sensorData.value = updated
            }
        }
        _deviceController.onRssiUpdate = { rssi ->
            // Only update a real reading; never invent a 0° / 0% one.
            _sensorData.value?.let { _sensorData.value = it.copy(rssi = rssi) }
        }

    }

    fun updateAlarm(alarm: Alarm, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            try {
                if (_deviceController === pvvx) pvvx.saveAlarm(alarm, clockStatus.value?.format ?: 0)
                else _deviceController.setAlarm(
                    hour = alarm.hour,
                    minute = alarm.minute,
                    alarmId = alarm.id,
                    enable = alarm.enabled,
                    days = alarm.days,
                    snooze = alarm.snooze
                )
                alarmTitleRepo().setTitle(alarm.id, alarm.title)
                reloadAlarms()
                onResult(Result.success(Unit))
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error updating alarm", e)
                onResult(Result.failure(e))
            }
        }
    }

    /** Clock firmware 1.43+: a repeating alarm can stay silent once. */
    val canSkip: Boolean get() = !originalFirmware && (clockStatus.value?.format ?: 0) >= 52

    /** One-time alarms that "Skip tomorrow's alarms" switched off on this clock. */
    private fun skippedOnce(): Set<Pair<Int, Long>> = settingsRepository.skippedOnce.map { it.split('|') }.filter { it[0] == activeMac }
        .mapNotNull { p -> (p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null) to (p.getOrNull(2)?.toLongOrNull() ?: return@mapNotNull null) }.toSet()

    /** Clock firmware 1.44+: an alarm without soft start, and a skip that waits also when the alarm rings before it. */
    val canLoud: Boolean get() = !originalFirmware && (clockStatus.value?.format ?: 0) >= 53

    /** The day the home screen can skip, and what rings then. */
    fun skipDayOf(alarms: List<Alarm>, now: java.time.LocalDateTime = com.mrboombastic.buwudzik.utils.ClockZone.now()) =
        com.mrboombastic.buwudzik.utils.SkipDay.of(alarms, skippedOnce(), now, timerOf(alarms)?.id, canLoud)

    /**
     * Skips every alarm of [day], or undoes it. Reads the clock first and again after writing: success only
     * when the clock itself says that nothing (undo: everything) rings that day.
     */
    fun skipDay(day: java.time.LocalDate, on: Boolean, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            fun plan(l: List<Alarm>) = com.mrboombastic.buwudzik.utils.SkipDay.at(l, skippedOnce(),
                com.mrboombastic.buwudzik.utils.ClockZone.now(), day, timerOf(l)?.id, canLoud)
            onResult(try {
                check(canSkip && _deviceController === pvvx) { "not possible with this clock" }
                val format = clockStatus.value?.format ?: 0
                val before = plan(fetchAlarmsWithTitles().also { _alarms.value = it })
                AppLogger.i(TAG, "skip day $day on=$on: rings=${before.rings.map { it.first.id }} skipped=${before.skipped.map { it.first.id }} after=${before.after}")
                if (on) {
                    check(before.after == null) { "an alarm rings before the one to skip" }
                    for ((a, at) in before.rings) {
                        if (a.days != 0) pvvx.saveAlarm(a.copy(skip = at), format)
                        else {
                            // Remembered first: if the connection is lost after the clock saved it, undo still knows it.
                            settingsRepository.skippedOnce = settingsRepository.skippedOnce.filterNot { it.startsWith("$activeMac|${a.id}|") }.toSet() + "$activeMac|${a.id}|$at"
                            pvvx.saveAlarm(a.copy(enabled = false, date = at), format)
                        }
                    }
                } else for ((a, at) in before.skipped) {
                    pvvx.saveAlarm(if (a.days != 0) a.copy(skip = 0) else a.copy(enabled = true, date = at), format)
                }
                delay(BleDeviceController.DELAY_ALARM_RELOAD.milliseconds)
                val now = plan(fetchAlarmsWithTitles().also { _alarms.value = it })
                AppLogger.i(TAG, "skip day $day read back: rings=${now.rings.map { it.first.id }} skipped=${now.skipped.map { it.first.id }}")
                check(if (on) now.rings.isEmpty() else now.skipped.isEmpty()) { "the clock did not save every alarm" }
                if (!on) settingsRepository.skippedOnce = settingsRepository.skippedOnce.filterNot { e ->
                    before.skipped.any { e == "$activeMac|${it.first.id}|${it.second}" } }.toSet()
                Result.success(Unit)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                AppLogger.w(TAG, "skip day $day on=$on failed: ${e.message}")
                reloadAlarms() // show what the clock really has
                Result.failure(e)
            })
        }
    }

    /** The alarm that is a waiting timer, if any. */
    fun timerOf(alarms: List<Alarm>): Alarm? {
        val mine = settingsRepository.timers.filter { it.startsWith("$activeMac|") }.map { it.split('|') }
        return alarms.firstOrNull { a -> a.enabled && a.days == 0 && (a.timer || mine.any {
            it.getOrNull(1) == "${a.id}" && (it.getOrNull(2)?.toLongOrNull() ?: 0L) / 60 % 1440 == a.hour * 60L + a.minute }) }
    }

    /** Clock firmware 1.41+: a timer rings also while all alarms are off. */
    val timersAlone: Boolean get() = !originalFirmware && (clockStatus.value?.format ?: 0) >= 50

    /** Clock firmware 1.42+: a timer rings to the second. */
    val timersExact: Boolean get() = !originalFirmware && (clockStatus.value?.format ?: 0) >= 51

    /** Timer: a one-time alarm [seconds] from now (before firmware 1.42 to the nearest whole minute). Gives the time it rings, local seconds. */
    fun startTimer(seconds: Int, title: String, onResult: (Result<Long>) -> Unit) {
        // One timer at a time: a new one takes the place of the one that is running.
        val id = timerOf(_alarms.value)?.id ?: (0..15).firstOrNull { i -> _alarms.value.none { it.id == i } }
        if (id == null) { onResult(Result.failure(IllegalStateException("full"))); return }
        val at = com.mrboombastic.buwudzik.utils.ClockZone.timerAt(seconds, timersExact)
        val t = java.time.LocalDateTime.ofEpochSecond(at, 0, java.time.ZoneOffset.UTC)
        AppLogger.i(TAG, "timer: $seconds s, alarm $id at $t, also while all alarms are off=$timersAlone, to the second=$timersExact")
        settingsRepository.timers = settingsRepository.timers.filterNot { it.startsWith("$activeMac|$id|") }.toSet() + "$activeMac|$id|$at"
        updateAlarm(Alarm(id, true, t.hour, t.minute, 0, false, title, at, timersAlone)) { r ->
            if (r.isFailure) settingsRepository.timers = settingsRepository.timers - "$activeMac|$id|$at"
            onResult(r.map { at })
        }
    }

    private val _hourlyBeep = MutableStateFlow<PvvxDeviceController.HourlyBeep?>(null)
    val hourlyBeep: StateFlow<PvvxDeviceController.HourlyBeep?> = _hourlyBeep.asStateFlow()
    fun loadHourlyBeep() = clockAction({ _hourlyBeep.value = readHourlyBeep() }) { r ->
        r.exceptionOrNull()?.let { AppLogger.w(TAG, "hourly beep not read: ${it.message}") } }
    fun saveHourlyBeep(b: PvvxDeviceController.HourlyBeep, sample: Boolean, onResult: (Result<Unit>) -> Unit) {
        AppLogger.i(TAG, "hourly beep: $b")
        clockAction({ writeHourlyBeep(b); _hourlyBeep.value = b; if (sample) beepOnce(b.volume) }, onResult)
    }

    /** Sends the time (and the next time changes) to the clock now, also after the zone was changed. */
    fun sendTime(onResult: (Result<Unit>) -> Unit) {
        if (!originalFirmware) {
            clockAction({ sendTimeNow((clockStatus.value?.format ?: 0) >= 42) }, onResult); return
        }
        viewModelScope.launch {
            onResult(try {
                _deviceController.synchronizeTime()
                _deviceSettings.value?.let { st ->
                    val n = st.copy(timeZone = TimeZone.getTimeZone(com.mrboombastic.buwudzik.utils.ClockZone.zone().id))
                    _deviceController.writeDeviceSettings(n); _deviceSettings.value = n
                }
                Result.success(Unit)
            } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                AppLogger.w(TAG, "time not sent: ${e.message}"); Result.failure(e) })
        }
    }

    fun deleteAlarm(alarmId: Int, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            try {
                _deviceController.deleteAlarm(alarmId)
                alarmTitleRepo().deleteTitle(alarmId)
                reloadAlarms()
                onResult(Result.success(Unit))
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error deleting alarm", e)
                onResult(Result.failure(e))
            }
        }
    }

    fun updateDeviceSettings(settings: DeviceSettings, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            try {
                val currentVersion = _deviceSettings.value?.firmwareVersion ?: ""
                _deviceController.writeDeviceSettings(settings)
                _deviceSettings.value = settings.copy(firmwareVersion = currentVersion)
                onResult(Result.success(Unit))
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error updating settings", e)
                onResult(Result.failure(e))
            }
        }
    }

    fun reloadDeviceSettings() {
        viewModelScope.launch {
            try {
                AppLogger.d(TAG, "Reloading device settings...")
                val settings = _deviceController.readDeviceSettings()
                val currentVersion = _deviceSettings.value?.firmwareVersion ?: ""
                _deviceSettings.value = settings.copy(firmwareVersion = currentVersion)
                AppLogger.d(TAG, "Reloaded device settings")
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error reloading device settings", e)
            }
        }
    }

    /** The modified-firmware connection (this fork only talks to that firmware). */
    val clock: PvvxDeviceController get() = pvvx

    /** After a flash the CGD1+ link is already up: point the app at it without closing it. */
    private fun useControllerQuiet() { _deviceController = pvvx; _controllerState.value = pvvx }

    private fun useController(c: DeviceController) {
        if (_deviceController === c) return
        AppLogger.d(TAG, "Switching controller to ${c::class.simpleName}")
        try { _deviceController.disconnect() } catch (_: Exception) {}
        _deviceController = c
        _controllerState.value = c
    }

    /** The token from our own activation lets the original controller log in without pairing. */
    private fun seedOriginalToken(mac: String) {
        val tokens = com.mrboombastic.buwudzik.data.TokenStorage(applicationContext)
        if (tokens.getToken(mac) != null) return
        val hex = applicationContext.getSharedPreferences("mi_keys", Context.MODE_PRIVATE).getString(mac + "_token", null) ?: return
        tokens.storeToken(mac, tokens.hexToBytes(hex))
        AppLogger.i(TAG, "Token from activation copied for the original firmware")
    }

    private var autoConnectJob: Job? = null

    /** Clock's snooze settings (default for new alarms, length in minutes); null = unknown. */
    /** Name of the ringtone on the clock (firmware 1.15+); null = unknown. */
    private val _ringtoneName = MutableStateFlow<String?>(null)
    val ringtoneName: StateFlow<String?> = _ringtoneName.asStateFlow()
    fun setRingtoneName(value: String?) { _ringtoneName.value = value }
    private val _ringtoneInfo = MutableStateFlow(com.mrboombastic.buwudzik.device.RingtoneInfo(null, null))
    /** Quality and tuning of the sound on the clock (not this phone's settings for the next one). */
    val ringtoneInfo: StateFlow<com.mrboombastic.buwudzik.device.RingtoneInfo> = _ringtoneInfo.asStateFlow()
    fun setRingtoneInfo(value: com.mrboombastic.buwudzik.device.RingtoneInfo) { _ringtoneInfo.value = value }

    private val _snooze = MutableStateFlow<com.mrboombastic.buwudzik.device.SnoozeSettings?>(null)
    val snooze: StateFlow<com.mrboombastic.buwudzik.device.SnoozeSettings?> = _snooze.asStateFlow()
    fun setSnoozeState(value: com.mrboombastic.buwudzik.device.SnoozeSettings?) { _snooze.value = value }
    fun showDeviceSettings(value: com.mrboombastic.buwudzik.device.DeviceSettings) { _deviceSettings.value = value }

    // ---------------- history (firmware format 5+) ----------------
    data class HistoryPoint(val at: Long, val t: Float, val h: Float)
    private val _historyState = MutableStateFlow<PvvxDeviceController.HistoryState?>(null)
    val historyState: StateFlow<PvvxDeviceController.HistoryState?> = _historyState.asStateFlow()
    private val _history = MutableStateFlow<List<HistoryPoint>>(emptyList())
    val history: StateFlow<List<HistoryPoint>> = _history.asStateFlow()
    private val _historySyncing = MutableStateFlow(false)
    val historySyncing: StateFlow<Boolean> = _historySyncing.asStateFlow()

    private fun historyFile() = java.io.File(applicationContext.filesDir, "history_${activeMac.replace(":", "")}.csv")

    /** Readings dated after this are wrong (the phone or clock had a wrong date for a while). */
    private fun historyLatest() = System.currentTimeMillis() / 1000 + 2 * 86_400L

    fun loadHistoryCache() {
        // One saved reading from the future hid the day, week and month views, and stopped every later
        // sync (owner, 2026-12-29, after the summer time test with a fake date).
        val latest = historyLatest()
        val f = historyFile()
        // A half-written line (app closed while saving) must not crash the app at every start.
        _history.value = if (!f.exists()) emptyList() else f.readLines().mapNotNull { line ->
            val p = line.split(',')
            HistoryPoint(p.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null,
                p.getOrNull(1)?.toFloatOrNull() ?: return@mapNotNull null, p.getOrNull(2)?.toFloatOrNull() ?: return@mapNotNull null)
        }.let { all ->
            val ok = all.filter { it.at <= latest }
            if (ok.size < all.size) AppLogger.i(TAG, "History: ${all.size - ok.size} readings from the future left out")
            ok
        }
    }

    /** Reads new records from the clock (newest first) until it reaches what the phone already has. */
    suspend fun syncHistory() {
        if (originalFirmware || (clockStatus.value?.format ?: 0) < 5 || _historySyncing.value || holdConnections) return
        _historySyncing.value = true
        try {
            loadHistoryCache()
            val st = pvvx.readHistoryState()
            _historyState.value = st
            val known = _history.value.lastOrNull()?.at ?: 0L
            val fresh = ArrayList<HistoryPoint>()
            var i = 0
            // Everything the clock kept (up to 5.6 months). It stopped at 1440 (a month), so readings
            // from a longer time offline were never fetched later either.
            val max = st.count.coerceAtMost(8192L).toInt()
            val latest = historyLatest()
            loop@ while (i < max) {
                val recs = pvvx.readHistory(i)
                if (recs.isEmpty()) break
                for (r in recs) {
                    // A damaged record: a date in the future would block every later sync.
                    if (r.first > latest || r.first < 1_700_000_000L) continue
                    if (r.first <= known) break@loop
                    fresh.add(HistoryPoint(r.first, r.second, r.third))
                }
                i += recs.size
            }
            if (fresh.isNotEmpty()) {
                val all = (_history.value + fresh.reversed()).takeLast(20000)
                _history.value = all
                // Written beside the old file and swapped in, so it is always whole.
                val target = historyFile(); val tmp = java.io.File(target.path + ".new")
                tmp.writeText(all.joinToString("\n") { "${it.at},${it.t},${it.h}" })
                if (!tmp.renameTo(target)) { target.writeText(tmp.readText()); tmp.delete() }
            }
            AppLogger.i(TAG, "History: ${fresh.size} new readings (clock has ${st.count}, on=${st.on})")
        } catch (e: Exception) {
            AppLogger.w(TAG, "History read failed: ${e.message}")
        } finally {
            _historySyncing.value = false
        }
    }

    fun setHistoryEnabled(on: Boolean, onResult: (Result<Unit>) -> Unit) {
        clockAction({ _historyState.value = setHistory(on) }, onResult)
    }

    /** CGD1+ status (format, Bluetooth-off setting, drift); null = unknown or not connected yet. */
    private val _clockStatus = MutableStateFlow<com.mrboombastic.buwudzik.device.ClockStatus?>(null)
    val clockStatus: StateFlow<com.mrboombastic.buwudzik.device.ClockStatus?> = _clockStatus.asStateFlow()
    fun setClockStatus(value: com.mrboombastic.buwudzik.device.ClockStatus?) { _clockStatus.value = value }

    /** Set when the last connection found the original Qingping firmware. */
    @Volatile var originalFirmware = false
        private set

    /** The running update or backup: 0..1, below 0 = none, and its step in words. */
    val jobProgress = androidx.compose.runtime.mutableFloatStateOf(-1f)
    val jobLabel = androidx.compose.runtime.mutableStateOf("")

    /** Installing on the clock goes in 3 steps like a ringtone: 1 connecting, 2 sending, 3 the clock restarts. 0 = no steps.
     * Over the original firmware there are 4: [ACTIVATING] comes between 1 and 2. */
    val jobStep = androidx.compose.runtime.mutableIntStateOf(0)
    val jobActivates = androidx.compose.runtime.mutableStateOf(false)
    /** When sending will be done (time in ms), known during step 2. */
    @Volatile var jobEndsAt: Long? = null
        private set
    private var jobStepBegan = 0L

    fun installStep(step: Int, activates: Boolean = jobActivates.value) {
        jobActivates.value = activates && step != 0
        val now = System.currentTimeMillis()
        if (step != jobStep.intValue) AppLogger.i(TAG, "install: step ${jobStep.intValue} -> $step" +
            if (jobStep.intValue > 0) " after ${(now - jobStepBegan) / 1000.0} s" else "")
        jobEndsAt = null
        jobStepBegan = now
        jobStep.intValue = step
        jobProgress.floatValue = if (step == 0) -1f else 0f
    }

    /** Part of the sending that is done; the last block starts step 3. */
    fun installSent(part: Float) {
        if (part >= 1f) { installStep(3); return }
        if (jobStep.intValue != 2) installStep(2)
        // 8 s on one phone, 30 s on another: only told once measured (after 2 s), then corrected slowly.
        val now = System.currentTimeMillis()
        val passed = now - jobStepBegan
        if (passed > 2_000 && part > 0f) {
            val ends = now + (passed / part * (1 - part)).toLong()
            jobEndsAt = jobEndsAt?.let { it + (ends - it) / 16 } ?: ends
        }
        jobProgress.floatValue = part
    }

    /** While a firmware flash, backup or activation runs, no automatic connection may start. */
    @Volatile var holdConnections = false
        private set(v) { field = v; _updating.value = v }
    private val _updating = MutableStateFlow(false)
    /** True while an update, backup or activation runs: screens block a second one. */
    val updating: StateFlow<Boolean> = _updating.asStateFlow()

    /** Runs [block] with automatic connections paused; [dropLink] also ends the current link. */
    suspend fun <T> exclusive(dropLink: Boolean, block: suspend () -> T): T {
        if (holdConnections) throw Exception(applicationContext.getString(R.string.tools_busy))
        holdConnections = true
        autoConnectJob?.cancel()
        scanJob?.cancel()
        if (dropLink) stopActiveConnection()
        try {
            return block()
        } finally {
            holdConnections = false
        }
    }

    fun activeBluetoothDevice(): android.bluetooth.BluetoothDevice =
        (applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.getRemoteDevice(activeMac)

    /**
     * "Connect when opening": keeps trying for about a minute. While the clock is not found
     * it shows how to wake its Bluetooth (hold the button for 10 seconds).
     */
    fun autoConnect() {
        if (!settingsRepository.autoConnectOnOpen) { startScanning(); return }
        if (autoConnectJob?.isActive == true) return
        autoConnectJob = viewModelScope.launch {
            val until = System.currentTimeMillis() + AUTO_CONNECT_MS
            var attempt = 0
            while (isActive && System.currentTimeMillis() < until && !_deviceConnected.value) {
                if (activeMac.isEmpty() || !_isBluetoothEnabled.value) break
                if (!_deviceConnecting.value) {
                    attempt++
                    AppLogger.d(TAG, "Auto-connect attempt $attempt")
                    connectToDevice()
                }
                withTimeoutOrNull(20_000.milliseconds) { deviceConnecting.first { !it } }
                if (_deviceConnected.value) break
                if (_pinAsk.value != null) break // waits for the user's PIN
                if (originalFirmware) break // retrying cannot help; the error says what to do
                // No pop-up per failed try (it came back every ~20 s): Home already shows
                // "Not connected" and the hint how to wake the clock's Bluetooth.
                AppLogger.d(TAG, "Auto-connect attempt $attempt: clock not found")
                delay(2_000.milliseconds)
            }
            if (_deviceConnected.value) _connectionError.value = null
            else AppLogger.d(TAG, "Auto-connect gave up after $attempt attempts")
        }
    }

    /** Runs a clock action and reports the result (used by the Clock tools screen). */
    fun clockAction(block: suspend PvvxDeviceController.() -> Unit, onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            // While an update or backup runs, nothing else may write to the clock (a status read
            // during a backup's restart gave "Write could not start" and can break the transfer).
            if (holdConnections) {
                AppLogger.d(TAG, "clock action skipped: update or backup running")
                onResult(Result.failure(Exception(applicationContext.getString(R.string.tools_busy)))); return@launch
            }
            val result = try {
                if (!ensureConnected()) throw Exception(applicationContext.getString(R.string.tools_not_connected))
                clock.block()
                Result.success(Unit)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Clock action failed", e)
                Result.failure(e)
            }
            onResult(result)
        }
    }

    /** Waits until the clock advertises again and reconnects (after a firmware change). */
    suspend fun reconnectAfterRestart(raw: Boolean = false, loadMetadata: Boolean = true): Boolean {
        stopActiveConnection()
        delay(4_000.milliseconds)
        val mac = activeMac
        val adapter = (applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        repeat(10) {
            try {
                // The backup helper advertises as "BLE_…" with an address of its own (seen in a report:
                // clock AA:BB:CC:DD:EE:FF, helper AA:BB:CC:DD:EE:00), so it has to be found by a scan.
                val device = if (raw) (findClockOrHelper(preferHelper = true) ?: adapter.getRemoteDevice(mac)) else adapter.getRemoteDevice(mac)
                if (raw) AppLogger.i(TAG, "helper: connecting to ${device.address}")
                if (raw) clock.connectRaw(device) else clock.connectAndAuthenticate(device)
                if (!raw) {
                    useControllerQuiet()
                    originalFirmware = false
                    _deviceConnected.value = true
                    // New firmware: read version, settings and alarms again (not between update tries).
                    if (loadMetadata) viewModelScope.launch { loadDeviceMetadataAfterConnect() }
                }
                return true
            } catch (e: Exception) {
                AppLogger.w(TAG, "Reconnect attempt failed: ${e.message}")
                delay(3_000.milliseconds)
            }
        }
        return false
    }

    /** Scans up to 12 s for the clock's address or a backup helper ("BLE_…", strongest signal). */
    @SuppressLint("MissingPermission")
    private suspend fun findClockOrHelper(preferHelper: Boolean = false): android.bluetooth.BluetoothDevice? {
        val adapter = (applicationContext.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        val scanner = adapter?.bluetoothLeScanner ?: return null
        val mac = activeMac.uppercase()
        val seen = HashMap<String, Int>()
        var helper: android.bluetooth.le.ScanResult? = null
        val found = kotlinx.coroutines.CompletableDeferred<android.bluetooth.BluetoothDevice>()
        val cb = object : android.bluetooth.le.ScanCallback() {
            override fun onScanResult(type: Int, r: android.bluetooth.le.ScanResult) {
                val name = r.scanRecord?.deviceName ?: r.device.name ?: ""
                val key = r.device.address
                if (seen.put(key, r.rssi) == null) AppLogger.d(TAG, "rescue: seen $key '$name' ${r.rssi} dBm")
                if (key.equals(mac, true)) { if (!preferHelper) found.complete(r.device) }
                else if (name.startsWith("BLE_") && (helper == null || r.rssi > helper!!.rssi)) {
                    helper = r
                    // Right after the helper was installed: a close BLE_ device is it (it uses its own address).
                    if (preferHelper && r.rssi > -80) found.complete(r.device)
                }
            }
        }
        val settings = android.bluetooth.le.ScanSettings.Builder().setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        try { scanner.startScan(null, settings, cb) } catch (e: Exception) { AppLogger.w(TAG, "rescue: scan failed: ${e.message}"); return null }
        val dev = withTimeoutOrNull(12_000.milliseconds) { found.await() }
        try { scanner.stopScan(cb) } catch (_: Exception) {}
        val pick = dev ?: helper?.device
        AppLogger.i(TAG, "rescue: scan done, ${seen.size} devices, clock seen: ${dev != null}, helper: ${helper?.device?.address}")
        return pick
    }

    /** After the original firmware was sent: does the clock really show up again (up to about 40 s)? */
    suspend fun clockBackOnAir(): Boolean {
        delay(4_000.milliseconds)
        repeat(3) { if (findClockOrHelper()?.address.equals(activeMac, true)) return true }
        AppLogger.w(TAG, "the clock did not show up after the firmware was sent")
        return false
    }

    private var previewJob: Job? = null

    /**
     * Plays the selected ringtone at the new volume for 5 s, then stops it. Without the stop the
     * clock repeats the sound for its full ring time (up to 10 min) until the button is pressed.
     */
    /** Firmware 1.11+: what the speaker did (logged; the answer to "why was it silent"). */
    private suspend fun logSpeaker(at: String) {
        // No version check: the status read can fail right after connecting (log 13:19).
        // Older firmware answers "invalid request", which is ignored below.
        try {
            val r = clock.command(0x46)
            if (r.size >= 9) {
                val toggles = (r[6].toInt() and 0xff) or ((r[7].toInt() and 0xff) shl 8)
                AppLogger.i(TAG, "speaker $at: switch-off in silence ${if (r[3].toInt() != 0) "on" else "off"}, " +
                    "sound playing ${r[4].toInt() != 0}, speaker on ${r[5].toInt() != 0}, switched $toggles times, beep reason ${r[8].toInt() and 0xff}" +
                    if (r.size >= 20) {
                        fun b(i: Int) = r[i].toInt() and 0xff
                        " | hw: amp pin ${(b(9) shr 4) and 1}, PC0/PC1 as GPIO ${b(10) and 1}/${(b(10) shr 1) and 1}, " +
                            "PWM4 on ${(b(11) shr 4) and 1}, PWM0 on ${b(12) and 1}, duty ${b(13) or (b(14) shl 8)}/${b(15) or (b(16) shl 8)}, " +
                            "ref ${b(17)}, invert %02x, outputs restarted ${b(19)}".format(b(18))
                    } else "")
            }
        } catch (e: Exception) { AppLogger.d(TAG, "speaker check: ${e.message}") }
    }

    fun previewRingtoneBriefly() = playOnClock(whole = false)

    private val _clockPlaying = MutableStateFlow(false)
    /** The clock plays its ringtone because Play was tapped (not a volume sample). */
    val clockPlaying: StateFlow<Boolean> = _clockPlaying.asStateFlow()

    fun stopOnClock(why: String) {
        if (!_clockPlaying.value) return
        AppLogger.i(TAG, "ringtone on the clock: stop ($why)")
        _clockPlaying.value = false
        previewJob?.cancel()
    }

    /** [whole]: until Stop, the clock's button, or 3 minutes (the longest ringtone is 2:58), else 5 s. */
    fun playOnClock(whole: Boolean) {
        val old = previewJob
        previewJob = viewModelScope.launch {
            old?.cancelAndJoin() // the old one stops its sound before this one starts
            if (holdConnections || !_deviceConnected.value) return@launch
            val begun = System.currentTimeMillis()
            try {
                _clockPlaying.value = whole
                var r = clock.command(5, 1)
                var why = if (r.size >= 4) r[3].toInt() and 0xff else -1
                if (why == 2) {
                    // "No ringtone stored": the sound is usually still in one of the clock's two
                    // ringtone places. Ask which ones hold a sound and select it again (the clock
                    // checks it first), then play again.
                    try {
                        val st = clock.command(0x1d)
                        val active = st[3].toInt() and 1
                        val has = listOf(st[4].toInt() != 0, st[5].toInt() != 0)
                        AppLogger.i(TAG, "ringtone places: active=$active, A=${has[0]}, B=${has[1]}")
                        for (slot in listOf(active, active xor 1)) {
                            if (!has[slot]) continue
                            val ok = try { clock.command(0x1d, slot); true } catch (e: Exception) {
                                AppLogger.w(TAG, "ringtone place $slot not usable: ${e.message}"); false }
                            if (ok) {
                                AppLogger.i(TAG, "ringtone place $slot selected again")
                                clock.command(5, 0)
                                r = clock.command(5, 1)
                                why = if (r.size >= 4) r[3].toInt() and 0xff else -1
                                break
                            }
                        }
                    } catch (e: Exception) { AppLogger.w(TAG, "ringtone places: ${e.message}") }
                }
                AppLogger.i(TAG, "ringtone preview started" + when (why) {
                    0 -> ": stored sound"; 1 -> ": beep (memory not found)"; 2 -> ": beep (no sound stored)"
                    3 -> ": beep (memory busy)"; 4 -> ": beep (stored sound not readable)"; 5, 6 -> ": beep (stored sound broken)"
                    else -> "" })
                delay(600.milliseconds)
                logSpeaker("0.6 s after start")
                delay(4_400.milliseconds)
                logSpeaker("5 s")
                // Firmware counts samples it had to repeat because its main loop ran late.
                try {
                    val st = clock.command(0)
                    if (st.size >= 14) {
                        val gaps = (st[10].toLong() and 0xff) or ((st[11].toLong() and 0xff) shl 8) or
                            ((st[12].toLong() and 0xff) shl 16) or ((st[13].toLong() and 0xff) shl 24)
                        AppLogger.i(TAG, "playback: $gaps late moments in 5 s" + if (gaps > 0) " (speaker held a level: heard as a click or bang)" else "")
                    }
                } catch (e: Exception) { AppLogger.d(TAG, "playback check: ${e.message}") }
                var misses = 0
                while (whole && System.currentTimeMillis() - begun < 180_000) {
                    delay(1_500.milliseconds)
                    val s = try { clock.command(0x46) } catch (e: kotlinx.coroutines.TimeoutCancellationException) { null }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { null }
                    if (s != null && s.size >= 5) { misses = 0; if (s[4].toInt() == 0) { AppLogger.i(TAG, "ringtone on the clock: stopped there"); break } }
                    else if (++misses >= 3) { AppLogger.w(TAG, "ringtone on the clock: no answer"); break }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "ringtone preview: ${e.message}")
            } finally {
                try { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { clock.command(5, 0) } } catch (_: Exception) {}
                if (whole) { _clockPlaying.value = false; AppLogger.i(TAG, "ringtone on the clock: played ${(System.currentTimeMillis() - begun) / 1000} s") }
            }
        }
    }

    /** Long clock jobs (update, backup) run here, so leaving the screen does not cancel them. */
    fun launchTask(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit): Job = viewModelScope.launch(block = block)

    /**
     * An update empties the clock's own settings memory (seen on every update so far): what is not
     * also kept elsewhere is read before it and put back on the first connection after it.
     */
    private class KeptOverUpdate(val mac: String, val snooze: com.mrboombastic.buwudzik.device.SnoozeSettings?, val ringName: String?,
                                 val tuned: Boolean?, val format: com.mrboombastic.buwudzik.audio.RingFormat?, val pin: String?,
                                 val beep: PvvxDeviceController.HourlyBeep?)
    private var keptOverUpdate: KeptOverUpdate? = null
    /** Set once the new firmware is on: reads still running from before the update must not use it up. */
    @Volatile private var updateSent = false

    private suspend fun keepOverUpdate() {
        if (originalFirmware || !_deviceConnected.value) return
        // Asked now: an update tapped right after connecting starts before the normal reads are done.
        var beep: PvvxDeviceController.HourlyBeep? = null
        try {
            _snooze.value = clock.readSnooze()
            val format = clock.readStatus().format
            val named = if (format >= 24) clock.readRingtoneName() else null
            if (named != null) { _ringtoneName.value = named.first; _ringtoneInfo.value = _ringtoneInfo.value.copy(format = named.second) }
            if (format >= 32) _ringtoneInfo.value = clock.readRingtoneInfo().copy(format = named?.second)
            if (format >= 43) beep = clock.readHourlyBeep()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
            AppLogger.w(TAG, "before the update: not everything read: ${e.message}")
        }
        keptOverUpdate = KeptOverUpdate(activeMac, _snooze.value, _ringtoneName.value, _ringtoneInfo.value.tuned, _ringtoneInfo.value.format,
            if (clock.pinOn.value == true) clock.savedPin() else null, beep)
        AppLogger.i(TAG, "before the update: snooze=${_snooze.value} ringtone name=${_ringtoneName.value} pin=${clock.pinOn.value} beep=$beep")
    }

    private suspend fun restoreAfterUpdate() {
        val k = keptOverUpdate ?: return
        if (!updateSent || k.mac != activeMac) return
        updateSent = false
        keptOverUpdate = null
        suspend fun step(what: String, block: suspend () -> Unit) = try { block(); AppLogger.i(TAG, "after the update: $what put back") }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { AppLogger.w(TAG, "after the update: $what not put back: ${e.message}") }
        val had = _snooze.value
        if (k.snooze != null && had != null) {
            // The older firmware may not have had all of these: what it did not know stays as the new one has it.
            val back = k.snooze.copy(ringSeconds = k.snooze.ringSeconds ?: had.ringSeconds, times = k.snooze.times ?: had.times,
                timerShown = k.snooze.timerShown ?: had.timerShown, gentle = k.snooze.gentle ?: had.gentle)
            if (back != had) step("snooze") { clock.writeSnooze(back); _snooze.value = clock.readSnooze() }
        }
        if (k.ringName != null && _ringtoneName.value == null) step("ringtone name") {
            clock.writeRingtoneName(k.ringName, k.format); _ringtoneName.value = k.ringName
            _ringtoneInfo.value = _ringtoneInfo.value.copy(format = k.format)
            if (k.tuned != null) { clock.writeRingtoneTuned(k.tuned); _ringtoneInfo.value = _ringtoneInfo.value.copy(tuned = k.tuned) }
        }
        // Not the same after the update = erased by it: nobody can have changed it in between.
        if (k.beep != null) step("hourly beep") { if (clock.readHourlyBeep() != k.beep) clock.writeHourlyBeep(k.beep); _hourlyBeep.value = k.beep }
        if (k.pin != null && clock.pinOn.value == false) step("PIN") { clock.setPin(k.pin) }
    }

    /** Before going back to the original firmware: a built-in ringtone that it can play takes the place of the song. */
    suspend fun ringtoneForOriginal() {
        jobLabel.value = applicationContext.getString(R.string.tools_replacing_ringtone)
        jobProgress.floatValue = 0f
        if (!ensureConnected()) throw Exception(applicationContext.getString(R.string.tools_not_connected))
        stopOnClock("going back")
        awaitClockRead()
        val sig = "0961bb77"
        val file = java.io.File(applicationContext.cacheDir, "original_ring.wav")
        val sound = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            // Qingping's own ringtone, fetched from their server (never shipped inside the app).
            file.writeBytes(com.mrboombastic.buwudzik.utils.QingpingFiles.ringtone(settingsRepository.ringtoneBaseUrl, sig))
            com.mrboombastic.buwudzik.audio.AudioConverter(applicationContext).convertToPcm(android.net.Uri.fromFile(file), durationMs = 5000, speakerTuning = true).pcmData
        }
        clock.uploadForOriginal(sound, sig.chunked(2).map { it.toInt(16).toByte() }.toByteArray()) { jobProgress.floatValue = it }
        try { clock.writeRingtoneName("Digital Ringtone", com.mrboombastic.buwudzik.audio.RingFormat.PCM8); _ringtoneName.value = "Digital Ringtone" }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (e: Exception) { AppLogger.w(TAG, "ringtone name not saved: ${e.message}") }
        AppLogger.i(TAG, "ringtone replaced for the original firmware")
    }

    /**
     * Firmware update with up to [attempts] tries. A broken transfer leaves the old firmware
     * running (Telink keeps it until the new image checks out), so trying again is safe.
     */
    suspend fun flashWithRetry(image: ByteArray, attempts: Int = 4, onLabel: (Int) -> Unit, onProgress: (Float) -> Unit) {
        var last: Exception? = null
        for (attempt in 1..attempts) {
            onLabel(attempt)
            try {
                if (!ensureConnected()) throw Exception(applicationContext.getString(R.string.tools_not_connected))
                AppLogger.i(TAG, "Firmware update attempt $attempt of $attempts")
                if (clock.batteryMv in 1501..2299) throw com.mrboombastic.buwudzik.device.FirmwareRefused(applicationContext.getString(R.string.tools_battery_low))
                if (attempt == 1) { updateSent = false; keptOverUpdate = null; keepOverUpdate() }
                if (image.size > 128 * 1024) {
                    // Large image (the original firmware): always the separate area at 0x40000.
                    clock.prepareBigUpdate(image.size)
                    AppLogger.i(TAG, "big image: sending ${image.size} bytes to 0x40000")
                    clock.flashFirmware(image, onProgress)
                    return
                }
                if (attempt > 1) {
                    // After a dropped start: restart the clock so it wipes its update area at start-up.
                    clock.restartToClearUpdateArea()
                    if (!reconnectAfterRestart(loadMetadata = false)) throw Exception("No reconnect after restart")
                }
                clock.flashFirmware(image, onProgress)
                updateSent = true
                return
            } catch (e: Exception) {
                // A time-out is also a CancellationException: it ended the update without the next tries (28 Dec 13:26).
                if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                last = e
                AppLogger.w(TAG, "Firmware update attempt $attempt failed: ${e.message}")
                if (e is com.mrboombastic.buwudzik.device.FirmwareRefused || e.message?.startsWith("Clock rejected") == true) break // a real refusal, not the radio
                if (attempt < attempts && !reconnectAfterRestart(loadMetadata = false)) {
                    AppLogger.w(TAG, "No reconnect after failed attempt $attempt")
                    break
                }
            }
        }
        throw last ?: Exception("update failed")
    }

    fun markDisconnected() {
        _deviceConnected.value = false
        _deviceConnecting.value = false
    }

    /** "Disconnect" tapped: no automatic connection until Connect is tapped or the app is opened anew. */
    @Volatile var disconnectedByUser = false
        private set

    fun disconnectFromDevice() {
        if (holdConnections || _deviceController.isBusy.value) return // never in the middle of a transfer
        disconnectedByUser = true
        autoConnectJob?.cancel()
        stopActiveConnection()
        AppLogger.d(TAG, "Disconnected from clock, restarting scan.")
        startScanning()
    }


    override fun onCleared() {
        autoConnectJob?.cancel()
        _deviceController.close()
    }
}
