package com.mrboombastic.buwudzik.data

import org.junit.Assert.assertEquals
import org.junit.Test

class BatteryAlertTest {
    private fun count(readings: List<Int>, type: String = BatteryType.ALKALINE): Int {
        var told = false; var n = 0
        for (r in readings) when (ReadingEvents.batteryStep(r, type, told)) {
            ReadingEvents.BatteryStep.NOTIFY -> { n++; told = true }
            ReadingEvents.BatteryStep.NEW_BATTERIES -> told = false
            else -> {}
        }
        return n
    }
    @Test fun oncePerSet() = assertEquals(1, count(listOf(80, 40, 26, 25, 24, 30, 25, 40, 20, 55, 10, 0)))
    @Test fun againAfterNewBatteries() = assertEquals(2, count(listOf(30, 25, 10, 100, 90, 50, 25, 24)))
    @Test fun unknownIgnored() = assertEquals(0, count(listOf(-1, 255, 90, -1)))
    @Test fun rechargeableLater() = assertEquals(0, count(listOf(75, 37, 25, 20, 13), BatteryType.NIMH))
    @Test fun lithiumEarlyAndOnce() = assertEquals(2, count(listOf(100, 90, 75, 60, 62, 30, 100, 74), BatteryType.LITHIUM))
}
