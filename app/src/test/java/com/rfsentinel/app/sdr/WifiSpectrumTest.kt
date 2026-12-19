package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiSpectrumTest {
    @Test fun wifiBlockAndBluetoothMarks() {
        val db = WifiSpectrum.segment(listOf(2437 to -50, 0 to -70, 2437 to -80)).db
        fun at(mhz: Double) = db[((mhz - 2400) * 10).toInt()]
        assertEquals(-50f, at(2437.0), 0f)      // channel 6, the stronger of the two
        assertEquals(-50f, at(2445.5), 0f)
        assertEquals(-70f, at(2447.5), 0f)      // skirt
        assertEquals(-70f, at(2402.0), 0f)      // Bluetooth advertising channel 37
        assertEquals(-70f, at(2480.0), 0f)
        assertEquals(WifiSpectrum.FLOOR_DB, at(2460.0), 0f)
    }
}
