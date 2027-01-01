package com.mrboombastic.buwudzik.device

import android.bluetooth.le.ScanResult
import com.mrboombastic.buwudzik.device.BleConstants.Advertise
import com.mrboombastic.buwudzik.device.BleConstants.UUID_SERVICE_ADVERTISING

/** Parses the passive CGD1 advertisement used by both callback and PendingIntent scans. */
object SensorAdvertisementParser {
    /** PVVX firmware: custom/ATC1441 format on 0x181A, BTHome v2 on 0xFCD2. */
    val UUID_PVVX: android.os.ParcelUuid by lazy { android.os.ParcelUuid.fromString("0000181a-0000-1000-8000-00805f9b34fb") }
    val UUID_BTHOME: android.os.ParcelUuid by lazy { android.os.ParcelUuid.fromString("0000fcd2-0000-1000-8000-00805f9b34fb") }

    fun parse(result: ScanResult, displayName: String? = null): SensorData? {
        val record = result.scanRecord ?: return null
        val payload = record.getServiceData(UUID_PVVX)?.let { parsePvvx(it) }
            ?: record.getServiceData(UUID_BTHOME)?.let { parseBtHome(it) }
            ?: record.getServiceData(UUID_SERVICE_ADVERTISING)?.let { parseServiceData(it) }
            ?: return null
        if (!possible(payload)) {
            com.mrboombastic.buwudzik.utils.AppLogger.w("SensorParser", "impossible reading ignored: ${payload.temperature}°, ${payload.humidity} %")
            return null
        }

        return SensorData(
            temperature = payload.temperature,
            humidity = payload.humidity,
            battery = payload.battery ?: -1,
            rssi = result.rssi,
            name = displayName ?: result.scanRecord?.deviceName,
            macAddress = result.device.address,
            batteryMv = payload.batteryMv
        )
    }

    /** What the clock's sensor can measure; anything else is a damaged or a false broadcast and must not reach the history or an alert. */
    internal fun possible(p: ParsedSensorAdvertisement) = p.temperature in -40.0..85.0 && p.humidity in 0.0..100.0

    /** Parses the Qingping FDCD type-length-value payload independently of Android scan APIs. */
    internal fun parseServiceData(serviceData: ByteArray): ParsedSensorAdvertisement? {
        if (serviceData.size < Advertise.MIN_PAYLOAD_SIZE) return null

        val frameControl = serviceData[Advertise.INDEX_FRAME_CONTROL].toInt() and 0xff
        val protocolVersion = (frameControl ushr 3) and 0x07
        if (protocolVersion != Advertise.PROTOCOL_VERSION) return null
        // Ciphertext must not be interpreted as plaintext sensor objects.
        if (frameControl and Advertise.FRAME_CONTROL_AES != 0) return null

        val deviceId = serviceData[Advertise.INDEX_DEVICE_ID].toInt() and 0xff
        if (deviceId != Advertise.DEVICE_ID_CGD1) return null

        var temperature: Double? = null
        var humidity: Double? = null
        var battery: Int? = null
        var offset = Advertise.HEADER_SIZE

        while (offset + 2 <= serviceData.size) {
            val type = serviceData[offset].toInt() and 0xff
            val length = serviceData[offset + 1].toInt() and 0xff
            val valueOffset = offset + 2
            val nextOffset = valueOffset + length
            if (nextOffset > serviceData.size) return null

            when (type) {
                Advertise.OBJECT_TEMPERATURE_HUMIDITY -> {
                    if (length == Advertise.TEMPERATURE_HUMIDITY_LENGTH) {
                        val tempRaw = littleEndianInt16(serviceData, valueOffset)
                        val humidityRaw = littleEndianUInt16(serviceData, valueOffset + 2)
                        temperature = tempRaw / 10.0
                        humidity = humidityRaw / 10.0
                    }
                }

                Advertise.OBJECT_BATTERY -> {
                    if (length == Advertise.BATTERY_LENGTH) {
                        battery = serviceData[valueOffset].toInt() and 0xff
                    }
                }
            }
            offset = nextOffset
        }

        val parsedTemperature = temperature ?: return null
        val parsedHumidity = humidity ?: return null
        return ParsedSensorAdvertisement(parsedTemperature, parsedHumidity, battery, -1)
    }

    /** pvvx custom (15 bytes, LE, x0.01) or ATC1441 (13 bytes, BE, x0.1). */
    internal fun parsePvvx(d: ByteArray): ParsedSensorAdvertisement? = when {
        d.size >= 15 -> ParsedSensorAdvertisement(
            littleEndianInt16(d, 6) / 100.0, littleEndianUInt16(d, 8) / 100.0, d[12].toInt() and 0xff, littleEndianUInt16(d, 10))
        d.size == 13 -> ParsedSensorAdvertisement(
            ((((d[6].toInt() and 0xff) shl 8) or (d[7].toInt() and 0xff)).toShort()) / 10.0,
            (d[8].toInt() and 0xff).toDouble(), d[9].toInt() and 0xff,
            ((d[10].toInt() and 0xff) shl 8) or (d[11].toInt() and 0xff))
        else -> null
    }

    /** BTHome v2, unencrypted. Object sizes from the BTHome specification. */
    internal fun parseBtHome(d: ByteArray): ParsedSensorAdvertisement? {
        if (d.isEmpty() || (d[0].toInt() and 1) != 0 || ((d[0].toInt() shr 5) and 7) != 2) return null
        var t: Double? = null; var h: Double? = null; var b: Int? = null; var mv = 0
        var o = 1
        while (o < d.size) {
            val id = d[o].toInt() and 0xff
            val len = when (id) {
                0x00, 0x01, 0x09, 0x0f, 0x10, 0x11, 0x2e, 0x2f, 0x3a, 0x46, 0x57, 0x58, 0x59, 0x5a, 0x60 -> 1
                in 0x15..0x2d -> 1
                0x02, 0x03, 0x06, 0x07, 0x08, 0x0c, 0x0d, 0x0e, 0x12, 0x13, 0x14, 0x3c, 0x3d, 0x3f, 0x40,
                0x41, 0x43, 0x44, 0x45, 0x47, 0x48, 0x49, 0x4a, 0x51, 0x52, 0x56, 0x5d, 0x5e, 0x5f, 0x61 -> 2
                0x04, 0x05, 0x0a, 0x0b, 0x42, 0x4b -> 3
                0x3e, 0x4c, 0x4d, 0x4e, 0x4f, 0x50, 0x53, 0x55, 0x5b, 0x5c, 0x62 -> 4
                else -> break // unknown object: keep what was read so far
            }
            val v = o + 1
            if (v + len > d.size) break
            when (id) {
                0x01 -> b = d[v].toInt() and 0xff
                0x0c -> mv = littleEndianUInt16(d, v)
                0x02 -> t = littleEndianInt16(d, v) / 100.0
                0x45 -> t = littleEndianInt16(d, v) / 10.0
                0x03 -> h = littleEndianUInt16(d, v) / 100.0
                0x2e -> h = (d[v].toInt() and 0xff).toDouble()
            }
            o = v + len
        }
        return ParsedSensorAdvertisement(t ?: return null, h ?: return null, b, mv)
    }

    private fun littleEndianInt16(value: ByteArray, offset: Int): Int =
        littleEndianUInt16(value, offset).toShort().toInt()

    private fun littleEndianUInt16(value: ByteArray, offset: Int): Int =
        (value[offset].toInt() and 0xff) or ((value[offset + 1].toInt() and 0xff) shl 8)
}

internal data class ParsedSensorAdvertisement(
    val temperature: Double,
    val humidity: Double,
    val battery: Int?,
    val batteryMv: Int = 0
)
