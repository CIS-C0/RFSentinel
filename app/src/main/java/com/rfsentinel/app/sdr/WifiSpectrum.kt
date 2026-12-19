package com.rfsentinel.app.sdr

/**
 * The 2.4 GHz view drawn from what the phone itself hears, for SDRs that can't tune there (an RTL-SDR stops near
 * 1.7 GHz): each Wi-Fi network as a 20 MHz block at its channel, each Bluetooth device as a narrow mark on the three
 * advertising channels (2402, 2426, 2480 MHz), at its signal strength. Pure (no Android).
 */
object WifiSpectrum {
    const val START_HZ = 2_400_000_000L
    const val END_HZ = 2_496_000_000L
    /** 100 kHz per bin. */
    const val BINS = 960
    const val FLOOR_DB = -100f
    private val BLE_ADV_MHZ = intArrayOf(2402, 2426, 2480)

    /** [heard]: (MHz, dBm) per Wi-Fi network, (0, dBm) per Bluetooth device. */
    fun segment(heard: List<Pair<Int, Int>>): SdrWaterfall.Segment {
        val db = FloatArray(BINS) { FLOOR_DB }
        fun mark(centerMhz: Double, halfMhz: Double, level: Float) {
            val from = ((centerMhz - halfMhz - 2400) * 10).toInt().coerceAtLeast(0)
            val to = ((centerMhz + halfMhz - 2400) * 10).toInt().coerceAtMost(BINS - 1)
            for (i in from..to) if (level > db[i]) db[i] = level
        }
        for ((mhz, rssi) in heard) {
            val level = rssi.toFloat().coerceIn(FLOOR_DB, 0f)
            if (mhz == 0) BLE_ADV_MHZ.forEach { mark(it.toDouble(), 0.5, level) }
            else { mark(mhz.toDouble(), 9.0, level); mark(mhz.toDouble(), 11.0, level - 20) } // the block and its skirts
        }
        return SdrWaterfall.Segment(START_HZ, END_HZ, db, "2.4 GHz")
    }
}
