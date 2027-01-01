package com.mrboombastic.buwudzik.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PvvxAdvertisementTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun pvvxCustom() {
        // mac(6) temp 21.53 hum 45.67 bat 2950 mV 87% cnt flags
        val d = b(1, 2, 3, 4, 5, 6, 0x69, 0x08, 0xD7, 0x11, 0x86, 0x0B, 87, 9, 0)
        val p = SensorAdvertisementParser.parsePvvx(d)!!
        assertEquals(21.53, p.temperature, 0.001); assertEquals(
            45.67,
            p.humidity,
            0.001
        ); assertEquals(87, p.battery); assertEquals(2950, p.batteryMv)
    }

    @Test
    fun atc1441() {
        val d = b(1, 2, 3, 4, 5, 6, 0x00, 0xD7, 46, 90, 0x0B, 0x86, 1)
        val p = SensorAdvertisementParser.parsePvvx(d)!!
        assertEquals(21.5, p.temperature, 0.001); assertEquals(
            46.0,
            p.humidity,
            0.001
        ); assertEquals(90, p.battery); assertEquals(2950, p.batteryMv)
    }

    @Test
    fun btHome() {
        // v2 unencrypted: id, battery 88, temp -3.20, humidity 55.00, voltage
        val d = b(0x40, 0x00, 7, 0x01, 88, 0x02, 0xC0, 0xFE, 0x03, 0x7C, 0x15, 0x0C, 0x86, 0x0B)
        val p = SensorAdvertisementParser.parseBtHome(d)!!
        assertEquals(-3.2, p.temperature, 0.001); assertEquals(
            55.0,
            p.humidity,
            0.001
        ); assertEquals(88, p.battery); assertEquals(2950, p.batteryMv)
    }

    @Test
    fun btHomeEncryptedIgnored() {
        assertNull(SensorAdvertisementParser.parseBtHome(b(0x41, 1, 2, 3)))
    }
}
