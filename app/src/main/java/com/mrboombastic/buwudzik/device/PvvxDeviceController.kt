package com.mrboombastic.buwudzik.device

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.icu.util.TimeZone
import android.os.Build
import androidx.core.content.edit
import com.mrboombastic.buwudzik.audio.RingFormat
import com.mrboombastic.buwudzik.data.PinStorage
import com.mrboombastic.buwudzik.data.SettingsRepository
import com.mrboombastic.buwudzik.utils.AppLogger
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** One entry of the clock's event log (firmware command 90 40). */
data class ClockLogEntry(
    val epoch: Long, val seq: Int, val type: Int, val a: Int, val b: Int, val battery: Int
)

/** Firmware command 90 41. */
data class ClockStatus(
    val format: Int,
    val bluetoothOffSaved: Boolean,
    val bluetoothOffNow: Boolean,
    val driftTenthsPpm: Int,
    val driftBase: Long,
    val driftSeconds: Int
)

class ClockCommandException(message: String, val status: Int = 0) : Exception(message)

/** [on] in new alarms, length in [minutes], [shown]: "Sn 05" in place of temperature and humidity (firmware 1.36, format 45).
 * [ringSeconds]: how long an alarm nobody stops rings (firmware 1.40, format 49); null = the clock can't, or leave as it is.
 * [times]: how many times an alarm with snooze snoozes by itself when nobody presses (1.40), 0 = it ends; null as above. */
data class SnoozeSettings(val on: Boolean = true, val minutes: Int = 10, val shown: Boolean = false, val ringSeconds: Int? = null, val times: Int? = null,
                          /** Firmware 1.43+: a running timer stands in place of temperature and humidity; an alarm grows to its volume for this many seconds, 0 = at once. */
                          val timerShown: Boolean? = null, val gentle: Int? = null,
                          /** Firmware 1.45+ (format 54): a quiet beep when a hold or two clicks ended an alarm for good. Always off before. */
                          val endBeep: Boolean = false)

/** "Soft start": what can be chosen, in seconds, in the clock's order. */
val GENTLE = listOf(0, 15, 30, 60)

/** "If nobody answers": how many times it snoozes. JBL and Mudita clocks do 3, Samsung offers 3, 5 or always. */
val SNOOZE_TIMES = listOf(0, 1, 3, 5)

/** "Ring for": what can be chosen, in seconds. Shabbat clocks stop after about a minute, the clock's own default is 10. */
val RING_FOR = listOf(15, 30, 60, 120, 300, 600, 900)

/** Why the app has to ask for the clock's PIN. */
enum class PinAsk { NEEDED, WRONG, WAIT }
class PinNeededException(val ask: PinAsk) : Exception("The clock asks for its PIN ($ask)")

/** The clock still runs the Qingping firmware: it needs "Activate and install CGD1+" first. */
class OriginalFirmwareException : Exception(
    "This clock still has the original Qingping firmware. Tap Clock tools below, then Activate and install CGD1+."
)

/** What the ringtone on the clock is: [khz] 8 or 16, [tuned] for the clock's speaker; null = unknown. */
data class RingtoneInfo(val khz: Int?, val tuned: Boolean?, val format: RingFormat? = null) {
    /** "G.722 16 kHz" for the row with the name; null when unknown. */
    fun short(he: Boolean): String? = (format?.short ?: khz?.let { "$it kHz" })?.let { if (he) "\u2066$it\u2069" else it }

    /** " · G.722 · 16 kHz · tuned", ready to follow the name; empty when nothing is known. */
    fun text(he: Boolean): String = listOfNotNull(
        (format?.label ?: khz?.let { "$it kHz" })?.let { if (he) "\u2066$it\u2069" else it },
        tuned?.let { if (it) (if (he) "מותאם לרמקול" else "tuned") else (if (he) "ללא התאמה לרמקול" else "not tuned") }
    ).joinToString("") { " · $it" }
}

/**
 * Talks to the CGD1 running the PVVX-based port (redblue-pkt r8 + local additions).
 *
 * Protocol, taken from the firmware sources and the port's web page:
 *  - Service 0x1F10, characteristic 0x1F1F: write a command, the answer comes as a
 *    notification that starts with the same command byte.
 *  - 0x90 <sub> <payload>: CGD1 commands, answer [0x90, sub, status, data...].
 *  - 0x23 <LE32 local seconds>: set the time.  0x55: read config.  0x00: device id.
 *  - 0x33 notifications: [0x33, battery mV LE16, temp x0.01 LE16, humidity x0.01 LE16].
 *  - Telink OTA service ...1912 / characteristic ...2b12 for firmware updates.
 *  - BLE-Hacker (pvvx TLSR825x_OTA_Flash_Hacker): 0xd4 read, 0xd7 change boot.
 */
@SuppressLint("MissingPermission")
class PvvxDeviceController(private val context: Context) : DeviceController {

    companion object {
        /** Last status format (firmware 1.46) that brings the original firmware's unused alarm slots over as alarms. */
        const val LAST_FORMAT_WITH_EMPTY_IMPORTS = 55
        private const val TAG = "PvvxClock"
        private fun uuid16(v: Int): UUID =
            UUID.fromString(String.format("%08x-0000-1000-8000-00805f9b34fb", v))

        val UUID_SERVICE: UUID = uuid16(0x1F10)
        val UUID_COMMAND: UUID = uuid16(0x1F1F)
        val UUID_CCC: UUID = uuid16(0x2902)
        val UUID_OTA_SERVICE: UUID = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d1912")
        val UUID_OTA_CHAR: UUID = UUID.fromString("00010203-0405-0607-0809-0a0b0c0d2b12")
        val UUID_MI_SERVICE: UUID = uuid16(0xFE95)
        val UUID_MI_10: UUID = uuid16(0x0010)
        val UUID_MI_19: UUID = uuid16(0x0019)

        private const val TIMEOUT_CONNECT = 15_000L
        private const val TIMEOUT_GATT = 5_000L
        private const val TIMEOUT_COMMAND = 6_000L
        const val FLASH_SIZE = 0x80000
        const val OTA_BLOCK_DELAY_MS = 15L

        /** Telink OTA status codes, as listed by TelinkMiFlasher. */
        val OTA_ERRORS = listOf("success", "lost packets", "data CRC error", "flash write error",
            "lost last packets", "timeout", "firmware CRC check failed")

        val STATUS_TEXT = mapOf(
            1 to "invalid request", 2 to "clock busy", 3 to "flash/RTC error",
            4 to "set the date and time first", 5 to "PIN needed", 6 to "wrong PIN", 7 to "too many wrong PINs"
        )
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settingsRepository = SettingsRepository(context)

    private val _isBusy = MutableStateFlow(false)
    override val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()
    private val _disconnectionEvent = MutableStateFlow<DisconnectionReason?>(null)
    override val disconnectionEvent: StateFlow<DisconnectionReason?> = _disconnectionEvent.asStateFlow()

    override var onSensorData: ((temperature: Float, humidity: Float) -> Unit)? = null
    override var onRssiUpdate: ((rssi: Int) -> Unit)? = null
    override var onLastUpdated: ((timestamp: Long) -> Unit)? = null

    /** Last battery reading from a 0x33 notification, in mV. */
    @Volatile var batteryMv: Int = 0
        private set

    private var gatt: BluetoothGatt? = null
    private var commandChar: BluetoothGattCharacteristic? = null
    private val gattMutex = Mutex()
    private val commandMutex = Mutex()
    private var connected: CompletableDeferred<Unit>? = null
    /** Completed when the clock ends the link itself (used after a firmware update). */
    private var linkLost: CompletableDeferred<Unit>? = null
    private var servicesDone: CompletableDeferred<Int>? = null
    private var writeDone: CompletableDeferred<Int>? = null
    private var readDone: CompletableDeferred<ByteArray?>? = null
    private var descDone: CompletableDeferred<Int>? = null
    private var mtuDone: CompletableDeferred<Int>? = null
    private val waiters = ConcurrentHashMap<Int, CompletableDeferred<ByteArray>>()
    private var userDisconnect = false
    private var lastSettings: DeviceSettings? = null
    private var lastConfig: ByteArray? = null

    /** Notifications of the Mi service while activating an original-firmware clock. */
    @Volatile private var miChannel: kotlinx.coroutines.channels.Channel<Pair<UUID, ByteArray>>? = null

    /** Raw notifications, used by the full flash backup. */
    @Volatile var rawListener: ((ByteArray) -> Unit)? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            AppLogger.d(TAG, "connection state $newState status $status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected?.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                miChannel?.close(PairingRefused()) // before: the app waited a full minute for an answer that could not come
                linkLost?.complete(Unit)
                val error = Exception("Disconnected ($status)")
                connected?.completeExceptionally(error)
                servicesDone?.completeExceptionally(error)
                writeDone?.completeExceptionally(error)
                readDone?.completeExceptionally(error)
                descDone?.completeExceptionally(error)
                mtuDone?.completeExceptionally(error)
                waiters.values.forEach { it.completeExceptionally(error) }
                waiters.clear()
                commandChar = null
                try { g.close() } catch (_: Exception) {}
                if (gatt === g) gatt = null
                if (!userDisconnect) _disconnectionEvent.value = DisconnectionReason.fromGattStatus(status)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { servicesDone?.complete(status) }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) { mtuDone?.complete(mtu) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { descDone?.complete(status) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { writeDone?.complete(status) }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            @Suppress("DEPRECATION") readDone?.complete(if (status == 0) c.value else null)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            readDone?.complete(if (status == 0) value else null)
        }

        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            @Suppress("DEPRECATION") val v = c.value ?: return
            if (!routeMi(c.uuid, v)) handleNotification(v)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (!routeMi(c.uuid, value)) handleNotification(value)
        }

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            if (status == 0) onRssiUpdate?.invoke(rssi)
        }
    }

    private fun routeMi(uuid: UUID, v: ByteArray): Boolean {
        val ch = miChannel ?: return false
        if (uuid != UUID_MI_10 && uuid != UUID_MI_19) return false
        ch.trySend(uuid to v.copyOf())
        return true
    }

    private fun handleNotification(v: ByteArray) {
        if (v.isEmpty()) return
        rawListener?.invoke(v)
        val cmd = v[0].toInt() and 0xff
        when {
            cmd == 0x33 && v.size >= 7 -> {
                AppLogger.d(TAG, "reading: ${MiCrypto.hex(v)}")
                batteryMv = u16(v, 1)
                val t = u16(v, 3).toShort() / 100f
                val h = u16(v, 5).toShort() / 100f
                onSensorData?.invoke(t, h)
                onLastUpdated?.invoke(System.currentTimeMillis())
            }
            cmd == 0x90 && v.size >= 3 -> waiters.remove(0x9000 or (v[1].toInt() and 0xff))?.complete(v)
            else -> waiters.remove(cmd)?.complete(v)
        }
    }

    // ---------------- GATT helpers ----------------

    private suspend fun <T> gattOp(block: suspend () -> T): T = gattMutex.withLock { block() }

    private suspend fun write(c: BluetoothGattCharacteristic, data: ByteArray, noResponse: Boolean = false) = gattOp {
        val g = gatt ?: throw Exception("Not connected")
        val canSkipResponse = c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
        val type = if (noResponse && canSkipResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val done = CompletableDeferred<Int>().also { writeDone = it }
        val started = if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(c, data, type) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION") run { c.writeType = type; c.value = data; g.writeCharacteristic(c) }
        }
        if (!started) throw Exception("Write could not start")
        val status = withTimeout(TIMEOUT_GATT.milliseconds) { done.await() }
        if (status != 0) throw Exception("Write failed ($status)")
    }

    private suspend fun read(c: BluetoothGattCharacteristic): ByteArray? = gattOp {
        val g = gatt ?: throw Exception("Not connected")
        val done = CompletableDeferred<ByteArray?>().also { readDone = it }
        if (!g.readCharacteristic(c)) throw Exception("Read could not start")
        withTimeout(TIMEOUT_GATT.milliseconds) { done.await() }
    }

    private suspend fun enableNotify(c: BluetoothGattCharacteristic) = gattOp {
        val g = gatt ?: throw Exception("Not connected")
        g.setCharacteristicNotification(c, true)
        val d = c.getDescriptor(UUID_CCC) ?: return@gattOp
        val done = CompletableDeferred<Int>().also { descDone = it }
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val started = if (Build.VERSION.SDK_INT >= 33) g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        else @Suppress("DEPRECATION") run { d.value = value; g.writeDescriptor(d) }
        if (!started) throw Exception("Notify could not start")
        withTimeout(TIMEOUT_GATT.milliseconds) { done.await() }
    }

    private fun u16(v: ByteArray, o: Int) = (v[o].toInt() and 0xff) or ((v[o + 1].toInt() and 0xff) shl 8)
    private fun u32(v: ByteArray, o: Int): Long =
        (u16(v, o).toLong()) or (u16(v, o + 2).toLong() shl 16)

    /** Sends [data] on 0x1F1F and waits for the notification with key [key]. */
    private suspend fun request(key: Int, data: ByteArray, timeout: Long = TIMEOUT_COMMAND): ByteArray =
        commandMutex.withLock {
            val c = commandChar ?: throw Exception("Not connected")
            val waiter = CompletableDeferred<ByteArray>()
            waiters[key] = waiter
            try {
                write(c, data)
                withTimeout(timeout.milliseconds) { waiter.await() }
            } finally {
                waiters.remove(key, waiter)
            }
        }

    /** CGD1 command 0x90 <sub>; returns the whole answer, throws on a status error. */
    suspend fun command(sub: Int, vararg payload: Int): ByteArray {
        val data = ByteArray(2 + payload.size)
        data[0] = 0x90.toByte(); data[1] = sub.toByte()
        payload.forEachIndexed { i, b -> data[2 + i] = b.toByte() }
        var r = request(0x9000 or sub, data)
        var status = r[2].toInt() and 0xff
        // "Busy" passes (a sample sound, a settings save): wait and send again a few times.
        var tries = 0
        while (status == 2 && tries < 5) {
            tries++
            AppLogger.d(TAG, "command 0x%02x: clock busy, retry %d".format(sub, tries))
            delay(800)
            r = request(0x9000 or sub, data)
            status = r[2].toInt() and 0xff
        }
        if (status != 0) {
            AppLogger.w(TAG, "command 0x%02x failed: %s".format(sub, STATUS_TEXT[status] ?: "error $status"))
            throw ClockCommandException(STATUS_TEXT[status] ?: "error $status", status)
        }
        return r
    }

    // ---------------- connection ----------------

    override suspend fun connectAndAuthenticate(device: BluetoothDevice) {
        connectGatt(device)
        val service = gatt?.getService(UUID_SERVICE) ?: run {
            val original = gatt?.getService(UUID_MI_SERVICE) != null
            disconnect()
            if (original) throw OriginalFirmwareException()
            throw Exception("Clock service 1F10 not found")
        }
        val c = service.getCharacteristic(UUID_COMMAND) ?: throw Exception("Command characteristic not found")
        commandChar = c
        enableNotify(c)
        AppLogger.i(TAG, "connected to ${device.address}")
        unlock(device.address)
        // While connected the clock stops advertising, so ask it to keep sending its readings over the
        // link (0xff = every measurement while connected). Its answer is not waited for.
        setReadings(true)
        if (settingsRepository.syncTimeOnConnect) {
            try { synchronizeTime() } catch (e: Exception) { AppLogger.w(TAG, "time sync on connect failed", e) }
        }
    }

    // ---------------- connection PIN (firmware 1.21+) ----------------

    private val pins = PinStorage(context)
    private val _pinOn = MutableStateFlow<Boolean?>(null)
    /** Whether the connected clock has a PIN; null = its firmware has no PIN yet. */
    val pinOn: StateFlow<Boolean?> = _pinOn.asStateFlow()

    /** This connection's key; made when first needed (takes the clock 2-3 seconds). */
    private var pinCrypto: PinCrypto? = null

    private suspend fun pinCommand(action: Int, value: Int) {
        val c = pinCrypto ?: PinCrypto().also { pc ->
            val t = System.currentTimeMillis()
            for (i in 0..3) command(0x4b, i, *IntArray(16) { pc.publicKey[i * 16 + it].toInt() and 0xff })
            var clockKey = ByteArray(0)
            for (i in 0..3) {
                var r: ByteArray? = null
                var left = 3 // each try already waits about 4 s while the clock is busy
                while (r == null) try { r = command(0x4c, i) }
                catch (e: ClockCommandException) { if (e.status != 2 || --left == 0) throw e }
                clockKey += r.copyOfRange(3, 19)
            }
            pc.agree(clockKey)
            pinCrypto = pc
            AppLogger.i(TAG, "pin: encrypted link ready in ${System.currentTimeMillis() - t} ms")
        }
        command(0x4a, *c.message(action, value).map { it.toInt() and 0xff }.toIntArray())
    }

    /**
     * Whether the clock has a PIN and is unlocked. This is the first question after connecting, and
     * that answer is often lost (358 of 475 connections in the owner's logs: the Bluetooth library
     * holds notifications back just after service discovery), so it is asked again quickly.
     * Null = this firmware has no PIN, or no answer.
     */
    private suspend fun askPin(): ByteArray? {
        pinUnsupported = false
        for (t in 1..6) {
            val r = try { request(0x904a, byteArrayOf(0x90.toByte(), 0x4a), 1_000L) }
            catch (e: kotlinx.coroutines.TimeoutCancellationException) { AppLogger.d(TAG, "pin: no answer, try $t"); continue }
            when (val status = r[2].toInt() and 0xff) {
                0 -> { _pinOn.value = r[3].toInt() != 0; return r }
                2 -> { AppLogger.d(TAG, "pin: clock busy, try $t"); delay(800) }
                else -> { AppLogger.d(TAG, "pin: not supported by this firmware ($status)"); pinUnsupported = true; return null }
            }
        }
        AppLogger.w(TAG, "pin: no answer")
        return null
    }

    /** The clock did answer: its firmware is older than the PIN (not the same as no answer). */
    private var pinUnsupported = false

    /** Asks again when the state is still unknown (the PIN row of the settings page). */
    suspend fun refreshPin() { if (_pinOn.value == null && commandChar != null) askPin() }

    /** Sends the saved PIN if the clock asks for one; throws [PinNeededException] when the user must type it. */
    private suspend fun unlock(mac: String) {
        _pinOn.value = null
        pinCrypto = null
        val r = askPin()
        if (r == null) {
            // A clock with a PIN refuses everything until unlocked: start over rather than go on half connected.
            // An older firmware (put back by cable or from a file) has no PIN: a code saved here must not block it.
            if (!pinUnsupported && pins.codes(mac).isNotEmpty()) throw Exception("The clock did not answer")
            return
        }
        AppLogger.i(TAG, "pin: on=${r[3].toInt() != 0} unlocked=${r[4].toInt() != 0}")
        if (r[4].toInt() != 0) return
        val known = pins.codes(mac)
        for (pin in known) {
            try {
                pinCommand(1, PinStorage.encode(pin))
                if (known.size > 1) pins.save(mac, pin)
                AppLogger.i(TAG, "pin: accepted")
                return
            } catch (e: ClockCommandException) {
                AppLogger.w(TAG, "pin: refused (${e.status})")
                if (e.status == 7) throw PinNeededException(PinAsk.WAIT)
                if (e.status != 6) throw e // not about the code: keep it and let the connection be retried
            }
        }
        pins.clear(mac)
        throw PinNeededException(if (known.isEmpty()) PinAsk.NEEDED else PinAsk.WRONG)
    }

    /** The PIN this phone keeps for the connected clock. */
    fun savedPin(): String? = gatt?.device?.address?.let { pins.codes(it).firstOrNull() }

    /** Sets a new PIN of 4 to 6 digits, or turns it off (null). */
    suspend fun setPin(pin: String?) {
        val mac = gatt?.device?.address ?: throw Exception("Not connected")
        val old = pins.codes(mac).firstOrNull()
        if (pin != null) pins.save(mac, pin, old) // before sending: the answer may get lost
        try {
            pinCommand(2, pin?.let(PinStorage::encode) ?: 0)
        } catch (e: ClockCommandException) { // the clock said no: the old code is still the right one
            if (pin != null) { if (old != null) pins.save(mac, old) else pins.clear(mac) }
            throw e
        }
        if (pin != null) pins.save(mac, pin) else pins.clear(mac)
        _pinOn.value = pin != null
        AppLogger.i(TAG, "pin: ${if (pin != null) "set" else "turned off"}")
    }

    private suspend fun connectGatt(device: BluetoothDevice) {
        disconnect()
        userDisconnect = false
        _disconnectionEvent.value = null
        val c = CompletableDeferred<Unit>().also { connected = it }
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        try {
            withTimeout(TIMEOUT_CONNECT.milliseconds) { c.await() }
            // Android caches the service list per device; after a firmware change it would
            // keep offering the old firmware's services. Clear it before every discovery.
            refreshServiceCache()
            delay(600)
            val s = CompletableDeferred<Int>().also { servicesDone = it }
            if (gatt?.discoverServices() != true) throw Exception("Service discovery could not start")
            withTimeout(TIMEOUT_CONNECT.milliseconds) { s.await() }
            val m = CompletableDeferred<Int>().also { mtuDone = it }
            if (gatt?.requestMtu(247) == true) withTimeoutOrNull(3_000.milliseconds) { m.await() }
        } catch (e: Exception) {
            disconnect()
            throw e
        }
    }

    private fun refreshServiceCache() {
        try {
            val g = gatt ?: return
            val ok = g.javaClass.getMethod("refresh").invoke(g) as? Boolean
            AppLogger.d(TAG, "service cache refresh: $ok")
        } catch (e: Exception) {
            AppLogger.w(TAG, "service cache refresh not available: ${e.message}")
        }
    }

    override fun disconnect() {
        userDisconnect = true
        val g = gatt ?: return
        gatt = null
        commandChar = null
        try { g.disconnect() } catch (_: Exception) {}
        try { g.close() } catch (_: Exception) {}
    }

    override fun readRssi() { gatt?.readRemoteRssi() }

    override fun enqueueCommand(command: suspend () -> Unit) {
        scope.launch {
            try { command() } catch (e: Exception) { AppLogger.e(TAG, "queued command failed", e) }
        }
    }

    override fun isDevicePaired(macAddress: String): Boolean = true
    override fun clearDisconnectionEvent() { _disconnectionEvent.value = null }
    override fun close() { disconnect() }

    // ---------------- alarms ----------------

    /** One alarm from the clock's answer, null for an empty slot. */
    private fun alarmOf(id: Int, r: ByteArray, format: Int = 0): Alarm? {
        if (r.size < 9) return null
        val enabled = r[4].toInt() == 1
        val hour = r[5].toInt() and 0xff
        val minute = r[6].toInt() and 0xff
        val days = r[7].toInt() and 0xff
        val flags = r[8].toInt() and 0xff // 1 = snooze, 2 = a timer, + 16 = without soft start
        // An empty slot is stored as all zeros.
        if (!enabled && hour == 0 && minute == 0 && days == 0 && flags and 1 == 0) return null
        // Firmware up to 1.46 (format 55) imports the original firmware's unused slots as alarms:
        // off, 00:00, no days, snooze on and a date. The original reports them as empty, so hide them.
        if (format in 1..LAST_FORMAT_WITH_EMPTY_IMPORTS && !enabled && hour == 0 && minute == 0 && days == 0 && flags and 2 == 0) return null
        val at = if (r.size >= 13) u32(r, 9) else 0L
        // Repeating: the time to skip is kept as that minute and 30 seconds, anything else there is when it last rang.
        return Alarm(id, enabled, hour, minute, days, flags and 1 != 0, date = if (days == 0) at else 0L, timer = flags and 2 != 0,
            skip = if (days != 0 && at % 60 == 30L) at - 30 else 0L, loud = flags and 16 != 0)
    }

    override suspend fun readAlarms(): List<Alarm> {
        val list = ArrayList<Alarm>()
        val format = try { readStatus().format } catch (_: Exception) { 0 }
        for (i in 0 until 16) {
            val r = command(3, i)
            alarmOf(i, r, format)?.let { list.add(it) }
        }
        return list
    }

    override suspend fun setAlarm(hour: Int, minute: Int, alarmId: Int, enable: Boolean, days: Int, snooze: Boolean): Boolean {
        command(4, alarmId, if (enable) 1 else 0, hour, minute, days and 0x7f, if (snooze) 1 else 0)
        return true
    }

    /**
     * Saves everything about an alarm that the clock knows ([format] = its status format):
     * 4+: the day a one-time alarm rings (kept also while it is off, firmware 1.21); 50+: a timer, which rings
     * also while all alarms are off; 52+: a repeating alarm stays silent once, at [Alarm.skip]; 53+: without soft start.
     */
    suspend fun saveAlarm(a: Alarm, format: Int) {
        val flags = (if (a.timer) 2 else if (a.snooze) 1 else 0) + (if (a.loud && format >= 53) 16 else 0)
        val at = when {
            a.days == 0 && a.date > 0 && format >= 4 -> a.date
            a.days != 0 && a.enabled && a.skip > 0 && format >= 52 -> a.skip / 60 * 60 + 30
            else -> 0L
        }
        AppLogger.i(TAG, "alarm ${a.id} ${a.getTimeString()} on=${a.enabled} days=${a.days} flags=$flags at=$at")
        val body = intArrayOf(a.id, if (a.enabled) 1 else 0, a.hour, a.minute, a.days and 0x7f, flags)
        command(4, *body, *(if (at == 0L) IntArray(0) else IntArray(4) { (at shr (8 * it) and 0xff).toInt() }))
    }

    override suspend fun deleteAlarm(alarmId: Int): Boolean {
        command(4, alarmId, 0, 0, 0, 0, 0)
        return true
    }

    // ---------------- settings ----------------

    private suspend fun readConfig(): ByteArray? = try {
        request(0x55, byteArrayOf(0x55)).also { lastConfig = it }
    } catch (e: Exception) { AppLogger.w(TAG, "config read failed", e); null }

    private fun ringPrefs() = context.getSharedPreferences("ringtones", Context.MODE_PRIVATE)
    private fun savedRingSig(): ByteArray? = ringPrefs().getString("sig_" + (gatt?.device?.address ?: ""), null)
        ?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()

    override suspend fun readDeviceSettings(): DeviceSettings {
        val s = command(1)
        val night = command(0x19)
        val light = command(0x1c)
        val cfg = readConfig()
        val brightness = s[4].toInt() and 0xff
        val volume = s[5].toInt() and 0xff
        val language = s[6].toInt() and 0xff
        val flags = s[10].toInt() and 0xff
        val nightStart = u16(night, 6)
        val nightEnd = u16(night, 8)
        val fahrenheit = cfg != null && cfg.size > 2 && (cfg[2].toInt() and 0x10) != 0
        val settings = DeviceSettings(
            tempUnit = if (fahrenheit) TempUnit.Fahrenheit else TempUnit.Celsius,
            timeFormat = if (flags and 1 != 0) TimeFormat.H12 else TimeFormat.H24,
            language = if (language == 1) Language.Chinese else Language.English,
            volume = volume.coerceIn(1, 5),
            timeZone = TimeZone.getTimeZone(com.mrboombastic.buwudzik.utils.ClockZone.zone().id),
            screenBrightness = brightness * 10,
            nightModeBrightness = (night[5].toInt() and 0xff) * 10,
            nightModeEnabled = night[4].toInt() != 0,
            nightStartHour = nightStart / 60, nightStartMinute = nightStart % 60,
            nightEndHour = nightEnd / 60, nightEndMinute = nightEnd % 60,
            backlightDuration = light[3].toInt() and 0xff,
            masterAlarmDisabled = flags and 2 != 0
        ).let { st -> savedRingSig()?.let { st.copy(ringtoneSignature = it) } ?: st }
        lastSettings = settings
        return settings
    }

    /** What the clock's button can change: all alarms off, and alarm 1 (as in [readAlarms]; null = empty). */
    suspend fun readButtonState(): Pair<Boolean, Alarm?> {
        val off = command(7)[3].toInt() == 0
        val r = command(3, 0)
        return off to alarmOf(0, r)
    }

    /** The clock's button switched all alarms: the next settings save compares with the real state. */
    fun noteAllAlarmsOff(off: Boolean) { lastSettings = lastSettings?.copy(masterAlarmDisabled = off) }

    override suspend fun writeDeviceSettings(settings: DeviceSettings): Boolean {
        val old = lastSettings
        val brightness = (settings.screenBrightness / 10).coerceIn(0, 10)
        val lang = if (settings.language == Language.Chinese) 1 else 0
        val h12 = if (settings.timeFormat == TimeFormat.H12) 1 else 0
        if (old == null || old.screenBrightness != settings.screenBrightness || old.volume != settings.volume ||
            old.language != settings.language || old.timeFormat != settings.timeFormat) {
            command(2, brightness, settings.volume.coerceIn(1, 5), lang, 0, 0, h12)
        }
        if (old == null || old.masterAlarmDisabled != settings.masterAlarmDisabled) {
            command(7, 1, if (settings.masterAlarmDisabled) 0 else 1)
        }
        val start = settings.nightStartHour * 60 + settings.nightStartMinute
        val end = settings.nightEndHour * 60 + settings.nightEndMinute
        if (old == null || old.nightModeEnabled != settings.nightModeEnabled ||
            old.nightModeBrightness != settings.nightModeBrightness ||
            old.nightStartHour * 60 + old.nightStartMinute != start || old.nightEndHour * 60 + old.nightEndMinute != end) {
            command(0x19, if (settings.nightModeEnabled) 1 else 0, (settings.nightModeBrightness / 10).coerceIn(0, 10),
                start and 0xff, start shr 8, end and 0xff, end shr 8)
        }
        if (old == null || old.backlightDuration != settings.backlightDuration) {
            command(0x1c, settings.backlightDuration.coerceIn(0, 30))
        }
        if (old == null || old.tempUnit != settings.tempUnit) {
            // Reply layout: [0x55, header, cfg...]; a write is [0x55, cfg...]. Re-read first
            // so the write always starts from the clock's current settings.
            val reply = readConfig()
            if (reply != null && reply.size >= 14) {
                val out = ByteArray(12)
                out[0] = 0x55
                System.arraycopy(reply, 2, out, 1, 11)
                out[1] = if (settings.tempUnit == TempUnit.Fahrenheit) (out[1].toInt() or 0x10).toByte()
                else (out[1].toInt() and 0x10.inv()).toByte()
                AppLogger.i(TAG, "config write ${MiCrypto.hex(out)} (read ${MiCrypto.hex(reply)})")
                request(0x55, out)
            }
        }
        lastSettings = settings
        return true
    }

    override suspend fun readFirmwareVersion(): String {
        val id = request(0x00, byteArrayOf(0x00))
        val sw = if (id.size >= 6) u16(id, 4) else 0
        val local = try { readStatus().format } catch (_: Exception) { 0 }
        val base = "v%x.%x".format(sw shr 4 and 0xf, sw and 0xf)
        return if (local > 0) "$base +local$local" else base
    }

    /**
     * Own ringtone on the modified firmware (method of the CGD1 web page): a 24-byte "CGDA" header
     * (codec 1 = 8-bit unsigned, 8 kHz) + the sound, sent in 14-byte pieces, 256 bytes per page,
     * then checked by the clock against a CRC32. [audioData] is the app's 8 kHz 8-bit sound.
     */
    override suspend fun uploadAudio(audioData: ByteArray, signature: ByteArray, sampleRate: Int, onProgress: (Float) -> Unit): Boolean {
        // Up to 3 tries: on firmware before 1.1 one missing piece stops the whole transfer.
        var last: Exception? = null
        for (attempt in 1..3) {
            try { return uploadAudioOnce(audioData, signature, sampleRate, { step, part -> if (step == 2) onProgress(part) }) }
            catch (e: Exception) {
                last = e
                if (e.message?.contains("Not connected") == true || e.message?.contains("can't take") == true) throw e
                AppLogger.w(TAG, "ringtone upload try $attempt failed: ${e.message}")
                delay(800)
            }
        }
        throw last ?: Exception("upload failed")
    }

    /** A ringtone in one of the formats the clock's firmware plays; 8-bit when it lacks that one. */
    suspend fun uploadRingtone16(samples: ShortArray, signature: ByteArray, format: RingFormat, onProgress: (step: Int, part: Float) -> Unit): Boolean {
        val geo = command(0x18)
        if (u16(geo, 14) and (1 shl format.codec) == 0) {
            AppLogger.i(TAG, "ringtone: clock has no $format, sending 8-bit")
            val pcm8 = ByteArray(samples.size) { ((samples[it].toInt() + 32768) shr 8).toByte() }
            return uploadAudio(pcm8, signature, format.rate) { onProgress(2, it) }
        }
        val places = ringPlaces(geo)
        val e = withContext(Dispatchers.Default) { format.encode(samples, (places?.whole ?: u32(geo, 10)) - 24) }
        AppLogger.i(TAG, "ringtone: $format, ${samples.size} samples -> ${e.data.size} bytes, ${e.frames} frames")
        var last: Exception? = null
        for (attempt in 1..3) {
            try { return uploadAudioOnce(e.data, signature, format.rate, onProgress, codec = format.codec, frames = e.frames) }
            catch (x: Exception) {
                last = x
                if (x.message?.contains("Not connected") == true || x.message?.contains("can't take") == true) throw x
                AppLogger.w(TAG, "ringtone upload try $attempt failed: ${x.message}")
                delay(800)
            }
        }
        throw last ?: Exception("upload failed")
    }

    /** Leaves [sound] (8-bit, 8 kHz) where the original firmware plays it from, see [OriginalRing]. */
    suspend fun uploadForOriginal(sound: ByteArray, signature: ByteArray, onProgress: (Float) -> Unit) {
        val parts = listOf(OriginalRing.first(sound), OriginalRing.second(sound))
        val total = parts.sumOf { it.size }.toFloat()
        AppLogger.i(TAG, "ringtone for the original firmware: ${sound.size} bytes, sent as ${parts.map { it.size }}")
        // The song in the second place is not touched by any of this, nor by the original firmware (it writes
        // below 0x4c000): it is taken back into use after coming back, see [songAfterOriginal].
        val song = try { command(0x1d).let { it.size >= 8 && it[3].toInt() == 1 } && u32(command(1), 11) > 0 && ringPlaces(command(0x18)) != null }
            catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { false }
        var before = 0
        for ((i, data) in parts.withIndex()) {
            var sent = false
            for (attempt in 1..3) try {
                uploadAudioOnce(data, signature, 8000, { step, part -> if (step == 2) onProgress((before + part * data.size) / total) }, place = 0)
                sent = true
                break
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException && e !is kotlinx.coroutines.TimeoutCancellationException) throw e
                AppLogger.w(TAG, "ringtone for the original firmware: part ${i + 1} try $attempt failed: ${e.message}")
                if (attempt == 3) throw e
                delay(800)
            }
            if (!sent) throw Exception("not sent")
            before += data.size
        }
        val mac = gatt?.device?.address ?: ""
        ringPrefs().edit { putLong("original_$mac", u32(command(1), 15)); putBoolean("song_$mac", song) }
        AppLogger.i(TAG, "ringtone for the original firmware: in place; the song stays in the second place: $song")
    }

    /** Back on the modified firmware: the song used before [uploadForOriginal] rings again, if it is still there. */
    suspend fun songAfterOriginal(): Boolean {
        val mac = gatt?.device?.address ?: ""
        if (!ringPrefs().getBoolean("song_$mac", false)) return false
        val same = u32(command(1), 15) == ringPrefs().getLong("original_$mac", -1L)
        val r = command(0x1d)
        val there = r.size >= 8 && r[5].toInt() == 1
        if (same && there) command(0x1d, 1)
        // Not again: from here on the user's own choice counts.
        ringPrefs().edit { putBoolean("song_$mac", false) }
        AppLogger.i(TAG, "back from the original firmware: ${if (same && there) "the song is in use again" else "song not taken back (ringtone changed since: ${!same}, song there: $there)"}")
        return same && there
    }

    /** Whether the original firmware can play the ringtone now on the clock, see [OriginalRing]. */
    suspend fun originalPlaysRingtone(): Boolean {
        val a = command(1)
        val length = u32(a, 11)
        val left = ringPrefs().getLong("original_" + (gatt?.device?.address ?: ""), -1L) == u32(a, 15)
        val r = command(0x1d)
        if (r.size < 8) return false // old firmware does not tell
        val slot = r[3].toInt(); val khz = r[6].toInt() and 0xff // 0 = no header of ours: the original's own sound
        val ok = OriginalRing.plays(length, slot, khz, left)
        AppLogger.i(TAG, "ringtone on the original firmware: ${if (ok) "plays" else "not supported"} ($length bytes, slot $slot, $khz kHz, put there by this app: $left)")
        return ok
    }

    /** Bytes free for one ringtone (firmware 0x18), without its header, and the formats the clock plays. */
    suspend fun ringtoneRoom(version: Int): Pair<Long, List<RingFormat>> = command(0x18).let { g ->
        ((ringPlaces(g)?.whole ?: u32(g, 10)) - 24) to RingFormat.entries.filter { (version >= 43 || !it.needsNewFirmware) && u16(g, 14) and (1 shl it.codec) != 0 } }

    /** Both places for a ringtone; null = older firmware, only the first is used. [geo] = answer to 0x18. */
    private suspend fun ringPlaces(geo: ByteArray): RingPlace? =
        if ((command(0x41)[3].toInt() and 0xff) >= 48) RingPlace(u32(geo, 6), u32(geo, 10)) else null

    private suspend fun uploadAudioOnce(audioData: ByteArray, signature: ByteArray, sampleRate: Int, onProgress: (step: Int, part: Float) -> Unit,
                                        codec: Int = 1, frames: Int = -1, place: Int? = null): Boolean {
        val c = commandChar ?: throw Exception("Not connected")
        val cap = command(0x16)
        if (cap.size < 7 || cap[3].toInt() != 2 || cap[4].toInt() != 14 || u16(cap, 5) != 256)
            throw Exception("This clock can't take ringtones")
        val geo = command(0x18)
        val places = ringPlaces(geo)
        val slot = places?.whole ?: u32(geo, 10)
        val codecs = u16(geo, 14)
        val rates = geo[16].toInt() and 0xff
        // rates bits: 0 = 4 kHz, 1 = 8 kHz, 2 = 16 kHz
        val rateBit = if (sampleRate == 16000) 4 else 2
        if (codecs and (1 shl codec) == 0 || rates and rateBit == 0) throw Exception("This clock can't take this sound format")
        val bytes = minOf(audioData.size.toLong(), slot - 24).toInt()
        // PCM8: one byte per sample. The other formats come with their own count of samples.
        val nFrames = if (frames >= 0) frames else bytes
        val file = ByteArray(24 + bytes)
        byteArrayOf(67, 71, 68, 65, 1, codec.toByte(), 1, 0).copyInto(file)
        fun put32(o: Int, v: Long) { for (i in 0 until 4) file[o + i] = (v shr (8 * i)).toByte() }
        put32(8, sampleRate.toLong()); put32(12, nFrames.toLong()); put32(16, bytes.toLong())
        val hc = java.util.zip.CRC32().apply { update(file, 0, 20) }.value
        put32(20, hc)
        audioData.copyInto(file, 24, 0, bytes)
        val crc = java.util.zip.CRC32().apply { update(file) }.value
        AppLogger.i(TAG, "ringtone upload: ${file.size} bytes, $sampleRate Hz, crc %08x, slot size $slot".format(crc))
        var to = place ?: 0
        if (places != null) {
            val inUse = u32(command(1), 11); val r = command(0x1d); val active = r[3].toInt()
            if (place == null) to = places.pick(file.size.toLong(), active, inUse, r[5].toInt() == 1)
            AppLogger.i(TAG, "ringtone place: ${to + 1} (in use: ${if (inUse > 0) "${active + 1}, $inUse bytes" else "none"}); the old one stays until the new one is checked: ${places.keepsOld(file.size.toLong(), to, active, inUse)}")
        }
        _isBusy.value = true
        try {
            val len = file.size.toLong()
            command(0x10, (len and 0xff).toInt(), ((len shr 8) and 0xff).toInt(), ((len shr 16) and 0xff).toInt(), ((len shr 24) and 0xff).toInt(),
                (crc and 0xff).toInt(), ((crc shr 8) and 0xff).toInt(), ((crc shr 16) and 0xff).toInt(), ((crc shr 24) and 0xff).toInt(), to + 1)
            // Step 1, preparing: the clock clears the place. 2 = sending. 3 = the clock checks what it got.
            val t0 = System.currentTimeMillis()
            waitUpload(2, 0, 180_000) { onProgress(1, u32(it, 9).toFloat() / file.size) }
            val t1 = System.currentTimeMillis()
            onProgress(2, 0f)
            var offset = 0
            var resends = 0
            while (offset < file.size) {
                val end = minOf(file.size, (offset / 256 + 1) * 256)
                val from = offset
                while (offset < end) {
                    val n = minOf(14, end - offset)
                    val pkt = ByteArray(6 + n)
                    pkt[0] = 0x90.toByte(); pkt[1] = 0x15
                    for (i in 0 until 4) pkt[2 + i] = (offset shr (8 * i)).toByte()
                    file.copyInto(pkt, 6, offset, offset + n)
                    // The last piece of a page is acknowledged: it is the barrier for that page.
                    write(c, pkt, noResponse = offset + n < end)
                    offset += n
                }
                val got = waitPage(end.toLong())
                if (got < end) {
                    // A piece went missing (firmware 1.1+ keeps the transfer): send again from
                    // where the clock is. Older firmware stops instead; the retry below handles it.
                    resends++
                    AppLogger.w(TAG, "ringtone piece missing at $got (page from $from), sending again ($resends)")
                    if (resends > 40 + file.size / 2048) throw Exception("too many missing pieces")
                    offset = got.toInt()
                }
                onProgress(2, offset.toFloat() / file.size)
            }
            val t2 = System.currentTimeMillis()
            onProgress(3, 0f)
            command(0x12)
            waitUpload(4, len, 180_000) { onProgress(3, u32(it, 13).toFloat() / file.size) }
            val active = command(1)
            if (active.size >= 19 && (u32(active, 11) != len || u32(active, 15) != crc))
                throw Exception("The clock did not keep the ringtone")
            onProgress(3, 1f)
            AppLogger.i(TAG, "ringtone saved and checked, $resends pieces sent again; cleared ${t1 - t0} ms, sent ${t2 - t1} ms (${file.size * 1000L / (t2 - t1).coerceAtLeast(1)} bytes/s), checked ${System.currentTimeMillis() - t2} ms")
            // The clock keeps the sound, not which one it was: remember it here so the app can
            // show the right "current ringtone" (it showed the default name before).
            ringPrefs().edit { putString("sig_" + (gatt?.device?.address ?: ""), signature.joinToString("") { "%02x".format(it) }) }
            return true
        } catch (e: Exception) {
            AppLogger.e(TAG, "ringtone upload failed: ${e.message}", e)
            try { for (i in 0 until 20) { val st = command(0x13); if (st[4].toInt() == 0) { command(0x14); break }; delay(25) } } catch (_: Exception) {}
            throw e
        } finally {
            _isBusy.value = false
        }
    }

    /**
     * Images over 128 KB (the original Qingping firmware is 143 KB) go to the separate area at
     * 0x40000, as TelinkMiFlasher does (pvvx command 0x73) and as the original firmware itself
     * does for its own updates. The clock runs from 0x0 or 0x20000, both below that area, so a
     * broken transfer never touches the running firmware.
     * Never 0x0 for a large image: it runs over 0x20000, where the running firmware is, and any
     * error or lost link then leaves the clock with no firmware (bricked 2026-12-23 and 12-27).
     */
    suspend fun prepareBigUpdate(size: Int) {
        val needK = (size + 1023) / 1024
        val r = request(0x73, byteArrayOf(0x73))
        val offset = u32(r, 2); val limitK = u32(r, 6)
        AppLogger.i(TAG, "update area: at 0x%x, %d KB, needed %d KB".format(offset, limitK, needK))
        bigAreaReady = false
        if (offset == BIG_AREA && limitK >= needK) { bigAreaReady = true; return }
        val p = ByteArray(9); p[0] = 0x73
        for (i in 0 until 4) { p[1 + i] = (BIG_AREA shr (8 * i)).toByte(); p[5 + i] = (needK shr (8 * i)).toByte() }
        val code = request(0x73, p)[1].toInt() and 0xff
        AppLogger.i(TAG, "area at 0x40000 asked: status $code")
        if (code != 2) throw Exception("The clock did not prepare room for the firmware (status $code)")
        // Normally 2-10 s. Longer: the clock hangs in this step (seen once with 1.26). Giving up closes
        // the link, which restarts the clock with its own firmware, and the update is tried again.
        val until = System.currentTimeMillis() + 25_000
        while (System.currentTimeMillis() < until) {
            delay(700)
            if (gatt == null) throw Exception("The clock disconnected while preparing")
            val q = try { request(0x73, byteArrayOf(0x73)) } catch (e: kotlinx.coroutines.CancellationException) {
                if (e !is kotlinx.coroutines.TimeoutCancellationException) throw e; continue
            } catch (e: Exception) { continue }
            if (u32(q, 2) == BIG_AREA && u32(q, 6) >= needK) { AppLogger.i(TAG, "area at 0x40000 ready"); bigAreaReady = true; return }
        }
        throw Exception("The clock did not prepare room for the firmware")
    }
    private val BIG_AREA = 0x40000L
    /** Set only by [prepareBigUpdate], used up by the next transfer. */
    private var bigAreaReady = false

    /**
     * Link settings (firmware config bytes: [4] advertising x62.5 ms, [5] measure = advertising x N,
     * [7] connect latency). Fast link = latency 0: firmware 1.8+ then asks 10-15 ms and answers every
     * event, as the original firmware does; 49 = the thermometer default (may wait up to 1 s).
     * Written only when something differs; the firmware applies it at once.
     */
    suspend fun applyLinkSettings() {
        // Before firmware 1.8 (format 17) latency 0 meant a ~1 s interval: slower, so leave it.
        val fmt = try { command(0x41)[3].toInt() and 0xff } catch (e: Exception) { AppLogger.d(TAG, "link: status read failed: ${e.message}"); 0 }
        if (fmt < 17) { AppLogger.d(TAG, "link: firmware format $fmt, link settings need 1.8"); return }
        if (fmt >= 20) {
            // Speaker switch-off in silence (firmware 1.11+): always on. The setting was removed
            // (test 2026-12-24 12:56: silence happened with it off too); turn it back on if it was off.
            try {
                val want = true
                val r = command(0x46)
                if (r.size >= 4 && (r[3].toInt() != 0) != want) {
                    command(0x46, if (want) 1 else 0)
                    AppLogger.i(TAG, "speaker switch-off in silence: ${if (want) "on" else "off"}")
                }
            } catch (e: Exception) { AppLogger.w(TAG, "speaker setting: ${e.message}") }
        }
        if (fmt >= 23) {
            // Digit darkness (firmware 1.14+) was removed: no visible change on the owner's clock
            // (2026-12-25), and stronger drive uses more battery. Put the clock back to normal.
            try {
                if (readDarkness().first != 0) { writeDarkness(0); AppLogger.i(TAG, "digit darkness set back to normal") }
            } catch (e: Exception) { AppLogger.w(TAG, "darkness reset: ${e.message}") }
        }
        if (fmt >= 42) try { sendSummerTime() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { AppLogger.w(TAG, "summer time: ${e.message}") }
        val reply = readConfig() ?: return
        if (reply.size < 13) return
        val cfg = reply.copyOfRange(2, 13)
        val latency = if (settingsRepository.linkFast) 0 else 49
        val adv = (settingsRepository.advertisingMs / 62.5).toInt().coerceIn(8, 160)
        val measure = (10_000 / (adv * 62.5)).toInt().coerceIn(2, 25) // keep readings about every 10 s
        val now = Triple(cfg[4].toInt() and 0xff, cfg[5].toInt() and 0xff, cfg[7].toInt() and 0xff)
        if (now == Triple(adv, measure, latency)) {
            AppLogger.d(TAG, "link: fast=${latency == 0}, signal every ${adv * 62.5} ms (no change)")
            return
        }
        cfg[4] = adv.toByte(); cfg[5] = measure.toByte(); cfg[7] = latency.toByte()
        val out = ByteArray(12); out[0] = 0x55; System.arraycopy(cfg, 0, out, 1, 11)
        AppLogger.i(TAG, "link: fast=${latency == 0}, signal every ${adv * 62.5} ms, readings x$measure (was adv ${now.first}, x${now.second}, latency ${now.third})")
        request(0x55, out)
    }

    /** Readings over the link on/off (off during an update, so nothing else uses the radio). */
    suspend fun setReadings(on: Boolean) {
        val c = commandChar ?: return
        try { write(c, byteArrayOf(0x33, if (on) 0xff.toByte() else 0)); AppLogger.d(TAG, "readings over the link: $on") }
        catch (e: Exception) { AppLogger.w(TAG, "readings switch failed: ${e.message}") }
    }

    /** Firmware format 5+: history on/off, records stored, seconds between records. */
    data class HistoryState(val on: Boolean, val ready: Boolean, val count: Long, val step: Int)

    suspend fun readHistoryState(): HistoryState {
        val r = command(0x44)
        return HistoryState(r[3].toInt() != 0, r[4].toInt() != 0, u32(r, 5), u16(r, 9))
    }

    suspend fun setHistory(on: Boolean): HistoryState {
        val r = command(0x44, if (on) 1 else 0)
        return HistoryState(r[3].toInt() != 0, r[4].toInt() != 0, u32(r, 5), u16(r, 9))
    }

    /** Up to 2 records from [index] (0 = newest): local seconds, °C, %. */
    suspend fun readHistory(index: Int): List<Triple<Long, Float, Float>> {
        val r = command(0x45, index and 0xff, (index shr 8) and 0xff)
        val out = ArrayList<Triple<Long, Float, Float>>()
        var o = 5
        while (o + 8 <= r.size) {
            out.add(Triple(u32(r, o), u16(r, o + 4).toShort() / 100f, u16(r, o + 6) / 100f))
            o += 8
        }
        return out
    }

    /** After a page: returns how much the clock has (== [end] when complete). */
    private suspend fun waitPage(end: Long): Long {
        val until = System.currentTimeMillis() + 5_000
        var last = -1L; var since = System.currentTimeMillis()
        while (System.currentTimeMillis() < until) {
            val r = command(0x13)
            val state = r[3].toInt() and 0xff
            if (state == 5 || state == 0) {
                val why = if (r.size > 17) r[17].toInt() else 0
                throw Exception(when (why) { 1 -> "memory write timeout"; 2 -> "receive timeout"; 3 -> "check failed"; 4 -> "bad sound header"; 6 -> "pieces out of order"; else -> "the clock stopped the transfer" })
            }
            if (state == 2 && r[4].toInt() == 0) {
                val received = u32(r, 5)
                if (received >= end) return received
                if (received != last) { last = received; since = System.currentTimeMillis() }
                else if (System.currentTimeMillis() - since > 300) return received
            }
            delay(10)
        }
        throw Exception("the clock did not finish in time")
    }

    /** Polls the clock's transfer state until it reaches [state] with [expected] bytes received. */
    private suspend fun waitUpload(state: Int, expected: Long?, timeoutMs: Long, onAnswer: (ByteArray) -> Unit = {}) {
        val until = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < until) {
            val r = command(0x13)
            val actual = r[3].toInt() and 0xff
            if (actual == 5 || actual == 0) {
                val why = if (r.size > 17) r[17].toInt() else 0
                throw Exception(when (why) { 1 -> "memory write timeout"; 2 -> "receive timeout"; 3 -> "check failed"; 4 -> "bad sound header"; else -> "the clock stopped the transfer" })
            }
            if (actual == state && r[4].toInt() == 0) {
                val received = u32(r, 5)
                if (expected == null || received == expected) return
                if (received > expected) throw Exception("the clock got more than was sent")
            }
            onAnswer(r)
            delay(10)
        }
        throw Exception("the clock did not finish in time")
    }

    override suspend fun previewRingtone(settings: DeviceSettings?): Boolean {
        command(5, 1)
        return true
    }

    override suspend fun previewBrightness(brightness: Int): Boolean {
        command(0x1a, (brightness / 10).coerceIn(0, 10))
        return true
    }

    /** The firmware keeps local time: send UTC plus the phone's offset. */
    override suspend fun synchronizeTime(timestamp: Long?): Boolean {
        val utcMs = (timestamp?.times(1000)) ?: System.currentTimeMillis()
        val local = utcMs / 1000 + com.mrboombastic.buwudzik.utils.ClockZone.zone().rules.getOffset(java.time.Instant.ofEpochMilli(utcMs)).totalSeconds
        val data = byteArrayOf(0x23, local.toByte(), (local shr 8).toByte(), (local shr 16).toByte(), (local shr 24).toByte())
        // The clock sets the time at once; its answer is sometimes lost right after connecting,
        // so a missing answer is logged but not treated as a failure.
        val r = try { request(0x23, data, 2_000L) } catch (e: kotlinx.coroutines.TimeoutCancellationException) { null }
        if (r == null) AppLogger.w(TAG, "time sent ($local local s), clock gave no answer")
        else if (r.size >= 2 && r[1].toInt() == 2 && r.size == 2) AppLogger.w(TAG, "time not set: clock busy")
        else AppLogger.i(TAG, "time synchronized ($local local s)")
        return true
    }

    // ---------------- local additions ----------------

    private val _nextChange = MutableStateFlow<Long?>(null)
    /** The next time change saved on the clock (its local seconds), 0 = none, null = not read yet. */
    val nextChange: StateFlow<Long?> = _nextChange.asStateFlow()

    /** Sends the time and the next changes now, and reads the changes back. */
    suspend fun sendTimeNow(summer: Boolean) {
        if (!synchronizeTime()) throw Exception("time not set")
        if (summer) sendSummerTime()
    }

    /** Firmware 0x4e (format >= 43): beep every hour. [first]..[last] may go over midnight. */
    data class HourlyBeep(val on: Boolean, val first: Int, val last: Int, val volume: Int)
    suspend fun readHourlyBeep(): HourlyBeep = command(0x4e).let { r ->
        // never set: all zero
        if (r[6].toInt() == 0) HourlyBeep(false, 8, 22, 2) else HourlyBeep(r[3].toInt() != 0, r[4].toInt(), r[5].toInt(), r[6].toInt())
    }
    suspend fun writeHourlyBeep(b: HourlyBeep) { command(0x4e, if (b.on) 1 else 0, b.first, b.last, b.volume) }
    /** One beep at [volume] 1..5; saves nothing. */
    suspend fun beepOnce(volume: Int) { command(0x1b, volume.coerceIn(1, 5)) }

    /**
     * Firmware 0x4d (format >= 42): the next four changes to summer or winter time, so the clock moves
     * by itself. Sent only when its next change differs. It counts on the time set by this phone, so it
     * is empty when that setting is off.
     */
    private suspend fun sendSummerTime() {
        val on = settingsRepository.autoSummerTime && settingsRepository.syncTimeOnConnect
        val want = if (on) com.mrboombastic.buwudzik.utils.SummerTime.next(4) else emptyList()
        val r = command(0x4d)
        val has = u32(r, 3) to r[7].toInt()
        val first = want.firstOrNull()
        if (if (first == null) has.first == 0L else has.first == first.clockTime && has.second == first.quarters) {
            AppLogger.d(TAG, "summer time: no change (on=$on, next=${first?.date})")
            _nextChange.value = has.first
            return
        }
        for (i in 0 until 4) {
            val c = want.getOrNull(i)
            val t = c?.clockTime ?: 0L
            command(0x4d, i, t.toInt() and 0xff, (t shr 8).toInt() and 0xff, (t shr 16).toInt() and 0xff, (t shr 24).toInt() and 0xff, c?.quarters ?: 0)
        }
        _nextChange.value = u32(command(0x4d), 3) // read back: what the clock really holds
        AppLogger.i(TAG, "summer time sent (on=$on): ${want.joinToString { "${it.date} ${it.quarters / 4.0} h" }}")
    }

    suspend fun readStatus(): ClockStatus {
        val r = command(0x41)
        return ClockStatus(
            format = r[3].toInt() and 0xff,
            bluetoothOffSaved = r[4].toInt() != 0,
            bluetoothOffNow = r[5].toInt() != 0,
            driftTenthsPpm = (u16(r, 6)).toShort().toInt(),
            driftBase = u32(r, 8),
            driftSeconds = u16(r, 12).toShort().toInt()
        )
    }

    suspend fun readLog(): List<ClockLogEntry> {
        val list = ArrayList<ClockLogEntry>()
        for (i in 0 until 30) {
            val r = command(0x40, i)
            if (r.size < 14) continue
            val o = 4
            val seq = u16(r, o + 4)
            if (seq == 0) continue
            list.add(ClockLogEntry(u32(r, o), seq, r[o + 6].toInt() and 0xff, r[o + 7].toInt() and 0xff,
                r[o + 8].toInt() and 0xff, r[o + 9].toInt() and 0xff))
        }
        return list.sortedByDescending { it.seq }
    }

    /** Asks the clock to turn Bluetooth off once this connection ends (needs format >= 2). */
    /**
     * Restart the clock (pvvx 0x72: restart when the link closes). At start-up the clock wipes its
     * spare update area before the radio runs. Left full, the clock wipes it when an update starts
     * and stops answering for over 5 s, and the phone drops the link at block 0 (status 8, log
     * 2026-12-24 10:08–10:11, firmware 1.4).
     */
    suspend fun restartToClearUpdateArea() {
        try { request(0x72, byteArrayOf(0x72)) } catch (e: Exception) { AppLogger.d(TAG, "restart request: ${e.message}") }
        AppLogger.i(TAG, "restart asked, closing the link so the clock restarts")
        disconnect()
    }

    suspend fun requestBluetoothOff(off: Boolean): Boolean = command(0x42, if (off) 1 else 0)[3].toInt() != 0

    suspend fun stopRingtone() { command(5, 0) }

    /** Short beep at the current volume (firmware 0x05 with 2), for the volume slider. */
    suspend fun volumeBeep() { command(5, 2) }

    /**
     * Firmware 0x47 (1.14, format >= 23): display darkness 0 normal, 1 darker, 2 darkest
     * (LCD drive current; darkest also 1/2 bias). Reply: level, display chip (0 ROHM, 1 Holtek).
     */
    suspend fun readDarkness(): Pair<Int, Int> {
        val r = command(0x47)
        return (r[3].toInt() and 0xff) to (if (r.size > 4) r[4].toInt() and 0xff else -1)
    }

    suspend fun writeDarkness(level: Int): Int {
        val r = command(0x47, level.coerceIn(0, 2))
        return r[3].toInt() and 0xff
    }

    /** Firmware 0x48 (1.15, format >= 24): name of the ringtone now on the clock; null = none saved. */
    /** The name saved for the ringtone, and its format when the app that sent it marked it. */
    suspend fun readRingtoneName(): Pair<String?, RingFormat?> {
        val first = command(0x48)
        val len = first[3].toInt() and 0xff
        if (len == 0) return null to null
        val out = java.io.ByteArrayOutputStream()
        out.write(first, 4, first.size - 4)
        while (out.size() < len) {
            val r = command(0x48, out.size())
            if (r.size <= 4) break
            out.write(r, 4, r.size - 4)
        }
        val bytes = out.toByteArray().copyOf(minOf(out.size(), len))
        val format = RingFormat.ofMark(bytes.last().toInt())
        val name = String(if (bytes.last() in 1..31) bytes.copyOf(bytes.size - 1) else bytes, Charsets.UTF_8)
        return name.ifEmpty { null } to format
    }

    /** The ringtone now on the clock (firmware 1.23, format >= 32): kHz and whether it was tuned; null = unknown. */
    suspend fun readRingtoneInfo(): RingtoneInfo {
        val r = command(0x1d)
        if (r.size < 8) return RingtoneInfo(null, null)
        return RingtoneInfo((r[6].toInt() and 0xff).takeIf { it > 0 },
            when (r[7].toInt()) { 1 -> false; 2 -> true; else -> null })
    }

    /** Marks the ringtone now on the clock as tuned for its speaker or not. Call after [writeRingtoneName]. */
    suspend fun writeRingtoneTuned(tuned: Boolean) { command(0x48, 0x80 or 27, if (tuned) 2 else 1) }

    /** Saves [name] for the ringtone now on the clock (UTF-8, cut to 26 bytes with the format mark, on a whole letter; byte 27 is [writeRingtoneTuned]). */
    suspend fun writeRingtoneName(name: String, format: RingFormat?) {
        var bytes = name.trim().toByteArray(Charsets.UTF_8)
        val room = if (format != null) 25 else 26
        if (bytes.size > room) {
            var cut = room
            while (cut > 0 && (bytes[cut].toInt() and 0xc0) == 0x80) cut-- // never split a letter
            bytes = bytes.copyOf(cut)
        }
        if (format != null) bytes += format.mark.toByte()
        if (bytes.isEmpty()) return
        var off = 0
        while (off < bytes.size) {
            val n = minOf(16, bytes.size - off)
            val payload = IntArray(1 + n)
            payload[0] = 0x80 or off
            for (i in 0 until n) payload[1 + i] = bytes[off + i].toInt() and 0xff
            command(0x48, *payload)
            off += n
        }
    }

    /** Firmware 0x43 (format >= 3): snooze on for new alarms, and snooze length in minutes; format >= 49 also how long
     *  an alarm rings, in steps of 15 s, 0 = 10 minutes, and how many times it snoozes by itself. */
    suspend fun readSnooze(): SnoozeSettings {
        val r = command(0x43)
        return SnoozeSettings(r[3].toInt() and 1 != 0, r[4].toInt() and 0xff, r[3].toInt() and 2 != 0,
            if (r.size >= 6) (r[5].toInt() and 0xff).let { if (it == 0) 600 else it * 15 } else null,
            if (r.size >= 7) r[6].toInt() and 0xff else null,
            if (r.size >= 8) r[7].toInt() and 1 != 0 else null, if (r.size >= 8) GENTLE[(r[7].toInt() shr 1) and 3] else null,
            r.size >= 8 && r[7].toInt() and 8 != 0)
    }

    suspend fun writeSnooze(s: SnoozeSettings) {
        val flags = (if (s.on) 1 else 0) or (if (s.shown) 2 else 0)
        val minutes = s.minutes.coerceIn(1, 30)
        // Older firmware refuses more numbers; without them the clock keeps what it has.
        if (s.ringSeconds == null || s.times == null) command(0x43, flags, minutes)
        else {
            val ring = if (s.ringSeconds == 600) 0 else (s.ringSeconds / 15).coerceIn(1, 63)
            if (s.timerShown == null || s.gentle == null) command(0x43, flags, minutes, ring, s.times.coerceIn(0, 7))
            else command(0x43, flags, minutes, ring, s.times.coerceIn(0, 7), (if (s.timerShown) 1 else 0) or (GENTLE.indexOf(s.gentle).coerceAtLeast(0) shl 1) or (if (s.endBeep) 8 else 0))
        }
    }

    /** PVVX 0x56: display and radio configuration back to firmware defaults (alarms and time stay). */
    suspend fun resetConfigToDefaults() {
        request(0x55, byteArrayOf(0x56))
        lastSettings = null
    }

    // ---------------- firmware update (Telink OTA) ----------------

    /** Writes [image] with the Telink OTA protocol; the clock restarts into it at the end. */
    suspend fun flashFirmware(image: ByteArray, onProgress: (Float) -> Unit) {
        if (gatt == null) throw Exception("Not connected, connect and try again")
        val big = bigAreaReady
        bigAreaReady = false
        // Last guard: a large image anywhere but 0x40000 would run over the running firmware.
        if (image.size > 128 * 1024 && !big) throw FirmwareRefused("over 128 KB without the separate area")
        if (FirmwareFile.kind(image) == null) throw FirmwareRefused("not a firmware for this clock")
        var service = gatt?.getService(UUID_OTA_SERVICE)
        if (service == null) {
            // Stale service list: refresh and discover once more.
            refreshServiceCache()
            val s2 = CompletableDeferred<Int>().also { servicesDone = it }
            if (gatt?.discoverServices() == true) withTimeoutOrNull(TIMEOUT_CONNECT.milliseconds) { s2.await() }
            service = gatt?.getService(UUID_OTA_SERVICE)
            commandChar = gatt?.getService(UUID_SERVICE)?.getCharacteristic(UUID_COMMAND) ?: commandChar
        }
        if (service == null) throw Exception("OTA service not found")
        val c = service.getCharacteristic(UUID_OTA_CHAR) ?: throw Exception("OTA characteristic not found")
        _isBusy.value = true
        setReadings(false)
        // The clock gives the WHOLE update a fixed time (Telink SDK: bls_ota_procTimeout counts from
        // the start command, ~38 s on firmware up to v5) and then drops it and restarts (the 888
        // screen). So the update must be fast: fast link, unacknowledged writes back to back, and
        // no status read between blocks (each read cost a round trip and made it 10x too slow).
        // No fast-link request: the link change it causes dropped the clock about 5 s after the
        // start (reports 10:39, 10:50, 11:12; same as with v4 before). The clock's own pace is
        // enough now that its update time limit is 120 s (v6+).
        AppLogger.d(TAG, "OTA on the clock's own link pace")
        delay(300)
        try {
            val padded = if (image.size % 16 == 0) image else image.copyOf((image.size + 15) / 16 * 16).also {
                for (i in image.size until it.size) it[i] = 0xff.toByte()
            }
            val blocks = padded.size / 16
            AppLogger.i(TAG, "OTA start: ${image.size} bytes, $blocks blocks, acknowledged writes: ${c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0}")
            write(c, byteArrayOf(0x00, 0xff.toByte()), noResponse = true)
            write(c, byteArrayOf(0x01, 0xff.toByte()), noResponse = true)
            delay(300)
            val packet = ByteArray(20)
            val t0 = System.currentTimeMillis()
            for (n in 0 until blocks) {
                packet[0] = n.toByte(); packet[1] = (n shr 8).toByte()
                System.arraycopy(padded, n * 16, packet, 2, 16)
                val crc = crc16Modbus(packet, 18)
                packet[18] = crc.toByte(); packet[19] = (crc shr 8).toByte()
                write(c, packet, noResponse = true)
                if (n % 1024 == 1023) {
                    // Rare check only: a non-zero first byte means the clock dropped the update.
                    val st = read(c)
                    val e = if (st != null && st.isNotEmpty()) st[0].toInt() and 0xff else 0
                    AppLogger.d(TAG, "OTA status after block $n: ${st?.let { MiCrypto.hex(it) } ?: "none"}")
                    if (e != 0) {
                        AppLogger.e(TAG, "OTA status $e after block $n")
                        throw Exception("Clock rejected the update: ${OTA_ERRORS.getOrElse(e) { "error $e" }} (block $n of $blocks)")
                    }
                }
                if (n % 64 == 0) onProgress(n.toFloat() / blocks)
                if (n % 512 == 0) AppLogger.i(TAG, "OTA block $n of $blocks, ${(System.currentTimeMillis() - t0) / 1000.0} s")
            }
            AppLogger.i(TAG, "OTA all blocks sent in ${(System.currentTimeMillis() - t0) / 1000.0} s")
            val last = blocks - 1
            val inv = last.inv() and 0xffff
            val lost = CompletableDeferred<Unit>().also { linkLost = it }
            write(c, byteArrayOf(0x02, 0xff.toByte(), last.toByte(), (last shr 8).toByte(), inv.toByte(), (inv shr 8).toByte()), noResponse = true)
            onProgress(1f)
            // Do not hang up: the clock checks the image and restarts by itself, which ends
            // the link. Cutting it early can make the clock drop the update.
            val restarted = withTimeoutOrNull(20_000.milliseconds) { lost.await() } != null
            AppLogger.i(TAG, "OTA end sent, clock restarted by itself: $restarted")
            if (!restarted) throw Exception("The clock did not restart after the update; it probably kept its old firmware")
            AppLogger.i(TAG, "OTA sent, clock restarts")
        } catch (e: Exception) {
            AppLogger.e(TAG, "OTA failed: ${e.message}", e)
            throw e
        } finally {
            _isBusy.value = false
        }
    }

    private fun crc16Modbus(data: ByteArray, len: Int): Int {
        var crc = 0xffff
        for (i in 0 until len) {
            crc = crc xor (data[i].toInt() and 0xff)
            repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xa001 else crc ushr 1 }
        }
        return crc
    }

    // ---------------- full flash backup ----------------

    /**
     * Reads the whole 512 KB main flash (command 0xd4, firmware 1.26+; the clock keeps running).
     * Older app versions replaced the clock's firmware by a helper for this. Missing 16-byte pieces are asked for again until the image is complete.
     */
    suspend fun readFullFlash(onProgress: (Float) -> Unit): ByteArray {
        val c = commandChar ?: throw Exception("Not connected")
        val buf = ByteArray(FLASH_SIZE)
        val have = BooleanArray(FLASH_SIZE / 16)
        var count = 0
        var lastTick = System.currentTimeMillis()
        rawListener = { v ->
            if ((v[0].toInt() and 0xff) == 0xd4 && v.size >= 20) {
                val addr = ((v[1].toInt() and 0xff) or (u16(v, 2) shl 8)) and (FLASH_SIZE - 1)
                if (addr % 16 == 0) {
                    System.arraycopy(v, 4, buf, addr, 16)
                    if (!have[addr / 16]) { have[addr / 16] = true; count++ }
                }
                lastTick = System.currentTimeMillis()
            }
        }
        _isBusy.value = true
        try {
            fun req(addr: Int, len: Int) = byteArrayOf(0xd4.toByte(), addr.toByte(), (addr shr 8).toByte(),
                (addr shr 16).toByte(), len.toByte(), (len shr 8).toByte(), (len shr 16).toByte())
            write(c, req(0, FLASH_SIZE))
            while (System.currentTimeMillis() - lastTick < 4000 && count < have.size) {
                delay(200); onProgress(count.toFloat() / have.size)
            }
            repeat(6) { pass ->
                val missing = have.indices.filter { !have[it] }
                if (missing.isEmpty()) return@repeat
                // Ask again in runs of neighbouring pieces (one request per run, not per 16 bytes):
                // asking piece by piece took over a minute per pass and looked stuck at 94%.
                val runs = ArrayList<Pair<Int, Int>>()
                for (m in missing) {
                    val last = runs.lastOrNull()
                    if (last != null && last.first + last.second == m && last.second < 64) runs[runs.size - 1] = last.first to last.second + 1
                    else runs.add(m to 1)
                }
                AppLogger.w(TAG, "flash read pass ${pass + 1}: ${missing.size} pieces missing in ${runs.size} runs")
                for ((start, n) in runs) {
                    write(c, req(start * 16, n * 16))
                    delay(40L + n * 4)
                    onProgress(count.toFloat() / have.size)
                }
                lastTick = System.currentTimeMillis()
                while (System.currentTimeMillis() - lastTick < 1500) { delay(100); onProgress(count.toFloat() / have.size) }
            }
            if (count < have.size) throw Exception("Flash read incomplete: ${have.size - count} pieces missing")
            return buf
        } finally {
            rawListener = null
            _isBusy.value = false
        }
    }

    /**
     * The ringtone now on the clock, as it lies there; null = there is none of the user's own (or one sent by the original
     * firmware, which has no header). The clock sends its sound chip from the start, so one in the second place takes longer.
     */
    suspend fun readRingtoneSound(onProgress: (Float) -> Unit): ByteArray? {
        val now = command(1)
        val length = u32(now, 11); val crc = u32(now, 15)
        if (length <= 24) { AppLogger.i(TAG, "ringtone copy: nothing of the user's own on the clock"); return null }
        val slot = command(0x1d)[3].toInt()
        val capacity = u32(command(0x18), 6)
        val second = (capacity - 0x6000) / 2 / 4096 * 4096
        val copy = RingCopy(length, crc, listOf(0x6000L + slot * second, slot * capacity / 2), capacity)
        AppLogger.i(TAG, "ringtone copy: $length bytes, place ${slot + 1}")
        val t0 = System.currentTimeMillis()
        var last = t0
        rawListener = { v -> if (copy.take(v)) last = System.currentTimeMillis() }
        _isBusy.value = true
        try {
            for (attempt in 1..3) {
                copy.again()
                command(0x1e, 1)
                last = System.currentTimeMillis()
                while (!copy.done && System.currentTimeMillis() - last < 5_000) { delay(200); onProgress(copy.part) }
                try { command(0x1e, 0) } catch (e: ClockCommandException) { AppLogger.w(TAG, "ringtone copy: stop not answered: ${e.message}") }
                if (copy.sound != null) break
                AppLogger.w(TAG, "ringtone copy: try $attempt not whole, came to ${copy.reached}")
                if (!copy.done) delay(800)
            }
            onProgress(1f)
            AppLogger.i(TAG, "ringtone copy: ${if (copy.sound != null) "whole and checked" else "not whole"}, ${System.currentTimeMillis() - t0} ms")
            return copy.sound ?: throw Exception("The ringtone could not be read")
        } finally {
            rawListener = null
            _isBusy.value = false
        }
    }

    /** Sends a ringtone kept by [readRingtoneSound] back, exactly as it was. */
    suspend fun uploadRingFile(ring: com.mrboombastic.buwudzik.audio.RingFile, signature: ByteArray, onProgress: (step: Int, part: Float) -> Unit): Boolean {
        AppLogger.i(TAG, "ringtone from a backup: codec ${ring.codec}, ${ring.rate} Hz, ${ring.sound.size} bytes")
        val room = command(0x18).let { ringPlaces(it)?.whole ?: u32(it, 10) }
        if (ring.sound.size > room) throw Exception("The clock has no room for it")
        var last: Exception? = null
        for (attempt in 1..3) {
            try { return uploadAudioOnce(ring.data(), signature, ring.rate, onProgress, codec = ring.codec, frames = ring.frames) }
            catch (x: Exception) {
                if (x is kotlinx.coroutines.CancellationException && x !is kotlinx.coroutines.TimeoutCancellationException) throw x
                last = x
                if (x.message?.contains("Not connected") == true || x.message?.contains("can't take") == true) throw x
                AppLogger.w(TAG, "ringtone from a backup: try $attempt failed: ${x.message}")
                delay(800)
            }
        }
        throw last ?: Exception("upload failed")
    }

    /** Connects without any clock-specific steps (for BLE-Hacker). */
    suspend fun connectRaw(device: BluetoothDevice) {
        connectGatt(device)
        val c = gatt?.getService(UUID_SERVICE)?.getCharacteristic(UUID_COMMAND)
            ?: throw Exception("BLE-Hacker service not found")
        commandChar = c
        enableNotify(c)
    }

    fun hasOtaService(): Boolean = gatt?.getService(UUID_OTA_SERVICE) != null

    // ---------------- first flash: Xiaomi local activation of the original firmware ----------------

    data class MiKeys(val token: ByteArray, val bindKey: ByteArray)

    /**
     * Registers and logs in to an original-firmware clock the way pvvx's TelinkMiFlasher does
     * ("Do Activation" + login), entirely on the phone. After this the clock accepts a
     * Telink OTA image ([flashFirmware]). The clock must be in pairing mode (button 2-3 s).
     * Each step mirrors the web page's state machine (TelinkMiFlasher.html, miAuthorization).
     */
    suspend fun activateOriginal(device: BluetoothDevice, step: (String) -> Unit): MiKeys {
        connectGatt(device)
        // Our own firmware also answers on the Mi service, without its login part.
        if (gatt?.getService(UUID_MI_SERVICE)?.getCharacteristic(UUID_MI_10) == null && gatt?.getService(UUID_SERVICE)?.getCharacteristic(UUID_COMMAND) != null) throw AlreadyModified()
        val svc = gatt?.getService(UUID_MI_SERVICE) ?: throw Exception("No Xiaomi service: is this clock on the original firmware?")
        val c10 = svc.getCharacteristic(UUID_MI_10) ?: throw Exception("Mi characteristic 0010 not found")
        val c19 = svc.getCharacteristic(UUID_MI_19) ?: throw Exception("Mi characteristic 0019 not found")
        val ch = kotlinx.coroutines.channels.Channel<Pair<UUID, ByteArray>>(128)
        miChannel = ch
        val rnd = java.security.SecureRandom()
        fun hx(b: ByteArray) = MiCrypto.hex(b)
        fun ux(s: String) = MiCrypto.unhex(s)
        try {
            enableNotify(c10)
            enableNotify(c19)
            var kp = MiCrypto.newKeyPair()
            var activation = true
            var state = 0
            var activated = false
            var newId = ""
            var knownId = ""
            var devPub = ""
            var token: ByteArray? = null
            var bind: ByteArray? = null
            var didEnc = ByteArray(0)
            var randKey = ByteArray(16)
            var randRecv = ByteArray(0)
            var expected = ""
            var infoSend = ByteArray(0)
            var infoRecv = ""

            suspend fun w10(h: String) { AppLogger.d(TAG, "mi 10 <- $h"); write(c10, ux(h)) }
            suspend fun w19(h: String) { AppLogger.d(TAG, "mi 19 <- $h"); write(c19, ux(h)) }
            suspend fun startRegister() {
                delay(250)
                w10("15000000")
                activation = true; state = 1
                kp = MiCrypto.newKeyPair()
                w19("000000030400")
            }
            suspend fun sendLogin() {
                rnd.nextBytes(randKey)
                state = 0; activation = false
                step("Logging in…")
                w10("24000000")
                w19("0000000b0100")
            }
            fun loginGenerate() {
                val t = token ?: throw Exception("No token")
                val salt = randKey + randRecv
                val salt1 = randRecv + randKey
                val d = MiCrypto.hkdf(t, salt, "mible-login-info", 64)
                expected = hx(MiCrypto.hmac(d.copyOfRange(0, 16), salt1))
                infoSend = MiCrypto.hmac(d.copyOfRange(16, 32), salt)
            }
            suspend fun deriveKeys() {
                val shared = MiCrypto.sharedSecret(kp, ux(devPub))
                val d = MiCrypto.hkdf(shared, null, "mible-setup-info", 64)
                token = d.copyOfRange(0, 12)
                bind = d.copyOfRange(12, 28)
                val bindA = d.copyOfRange(28, 44)
                didEnc = MiCrypto.ccmEncrypt(bindA, ux("101112131415161718191A1B"), ux(newId), "devID".toByteArray(), 4)
                w19("000000000200")
            }

            step("Activating…")
            w10("a2000000")
            // The clock answers within 0.1 s, or, when its button was not held, stays silent for 40 s and hangs up.
            val first = withTimeoutOrNull(5_000.milliseconds) { ch.receive() } ?: throw PairingRefused()
            ch.trySend(first)
            withTimeout(60_000.milliseconds) {
                loop@ for ((uuid, raw) in ch) {
                    val v = hx(raw)
                    AppLogger.d(TAG, "mi ${if (uuid == UUID_MI_10) "10" else "19"} -> $v")
                    if (uuid == UUID_MI_10) {
                        when (v) {
                            "11000000" -> { step("Registered"); sendLogin() }
                            "12000000" -> throw Exception("Registration failed. Hold the button 2-3 s and try again.")
                            "14000000" -> throw Exception("Registration check failed")
                            "21000000", "e2000000" -> { step("Logged in"); break@loop }
                            "22000000", "23000000" -> throw Exception("Login failed")
                            "e0000000" -> throw Exception("Not registered")
                            "e3000000" -> throw Exception("Invalid pairing data")
                        }
                        continue@loop
                    }
                    if (v.startsWith("000004")) {
                        if (v.substring(6, 8) == "00") w19("00000500" + v.substring(8))
                        else if (v.substring(6, 8) == "01") { w19("00000501" + v.substring(8)); delay(250); sendLogin() }
                        continue@loop
                    }
                    if (activation) {
                        when {
                            v.startsWith("0000020001000000") -> { newId = v.substring(16); w19("00000100"); startRegister() }
                            v == "000000000100" -> { activated = false; w19("00000101") }
                            v == "000000000200" -> { activated = true; w19("00000101") }
                            activated && state == 0 && v.startsWith("0100") -> knownId = v.substring(4)
                            activated && state == 0 && v.startsWith("0200") -> {
                                knownId += v.substring(4); newId = knownId.substring(8); w19("00000100"); startRegister()
                            }
                            v == "010001000000" -> { w19("00000100"); startRegister() }
                            state == 1 && v == "00000101" -> {
                                state = 2
                                val pub = hx(MiCrypto.publicXY(kp))
                                w19("0100" + pub.substring(0, 36)); w19("0200" + pub.substring(36, 72))
                                w19("0300" + pub.substring(72, 108)); w19("0400" + pub.substring(108))
                            }
                            v == "000000030400" -> w19("00000101")
                            state == 2 && v.startsWith("0100") -> devPub = v.substring(4)
                            state == 2 && (v.startsWith("0200") || v.startsWith("0300")) -> devPub += v.substring(4)
                            state == 2 && v.startsWith("0400") -> { devPub += v.substring(4); w19("00000100"); deriveKeys() }
                            state == 2 && v == "00000101" -> {
                                state = 3
                                val e = hx(didEnc)
                                w19("0100" + e.substring(0, minOf(36, e.length)))
                                if (e.length > 36) w19("0200" + e.substring(36))
                            }
                            state == 3 && v == "00000100" -> { state = 0; w10("13000000") }
                            v == "000001050100" -> throw Exception("The clock timed out. Hold the button 2-3 s and try again.")
                        }
                    } else {
                        when {
                            state == 0 && v == "00000101" -> { state = 1; w19("0100" + hx(randKey)) }
                            state == 1 && v == "0000000d0100" -> { state = 2; w19("00000101") }
                            state == 1 && v.startsWith("0000020d") -> {
                                state = 12; randRecv = ux(v.substring(8)); loginGenerate(); w19("00000300")
                            }
                            state == 2 && v.startsWith("0100") -> {
                                state = 3; randRecv = ux(v.substring(4)); loginGenerate(); w19("00000100")
                            }
                            state == 3 && v == "0000000c0200" -> { state = 4; w19("00000101") }
                            state == 12 && v.startsWith("0000020c") -> {
                                state = 13; infoRecv = v.substring(8); w19("00000300")
                                if (infoRecv == expected) w19("0000000a0100") else { state = 0; w19("00000100") }
                            }
                            state == 4 && v.startsWith("0100") -> { state = 5; infoRecv = v.substring(4) }
                            state == 5 && v.startsWith("0200") -> {
                                state = 6; infoRecv += v.substring(4)
                                if (infoRecv != expected) AppLogger.w(TAG, "device info differs from expected")
                                w19("00000100"); w19("0000000a0200")
                            }
                            state == 6 && v == "00000101" -> {
                                state = 7
                                val e = hx(infoSend)
                                w19("0100" + e.substring(0, 36)); w19("0200" + e.substring(36))
                            }
                            state == 13 && v == "00000101" -> { state = 14; w19("0100" + hx(infoSend)) }
                            state == 14 && v == "00000100" -> state = 0
                        }
                    }
                }
            }
            val t = token ?: throw Exception("Activation did not finish")
            val b = bind ?: throw Exception("Activation did not finish")
            AppLogger.i(TAG, "activation done")
            return MiKeys(t, b)
        } finally {
            miChannel = null
            ch.close()
        }
    }
}

/** The original firmware hung up during the activation: its button was not held just before. */
class PairingRefused : Exception("The clock closed the connection")
