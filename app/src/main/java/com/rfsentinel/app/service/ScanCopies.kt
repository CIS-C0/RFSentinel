package com.rfsentinel.app.service

/**
 * Spots the second copy of a Bluetooth advert when two scans run side by side ([BleScanEngine]) and Android reports it
 * to both: same address and signal, from the other scan, at the same moment. Each report pairs once, so the several
 * reports of one advertising event (a device sends on three channels) all stay. Scan callbacks come on one thread.
 */
class ScanCopies {
    private class Report(val rssi: Int, val nanos: Long, val filtered: Boolean)
    private val last = object : LinkedHashMap<String, Report>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Report>) = size > 1024
    }

    fun isCopy(address: String, rssi: Int, nanos: Long, filtered: Boolean): Boolean {
        val before = last[address]
        if (before != null && before.filtered != filtered && before.rssi == rssi && kotlin.math.abs(nanos - before.nanos) < WINDOW_NS) {
            last.remove(address)
            return true
        }
        last[address] = Report(rssi, nanos, filtered)
        return false
    }

    private companion object {
        /** Android stamps each scan's copy separately, microseconds to a few ms apart; a device's next event is 20 ms away or more. */
        const val WINDOW_NS = 15_000_000L
    }
}
