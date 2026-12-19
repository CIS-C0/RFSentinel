package com.rfsentinel.app.detect

/**
 * Find My clones that dodge "AirTag found moving with you" warnings (OpenHaystack-style tags, ESP32 and
 * Flipper firmware): a real AirTag away from its owner keeps one address for a day, so the follow check
 * catches it; a clone hops through a pool of keys every few minutes, so each address looks like a stranger's
 * tag passing by. Here each new separated Find My address that shows up right as one just went quiet, with
 * the same status byte and about as strong, continues that one's chain. A chain of addresses heard at
 * several places while you move is one tag changing its address to hide.
 */
class FindMyChain(
    private val minAddresses: Int = 4,
    private val minPlaces: Int = 3,
    private val minSpanMs: Long = 10 * 60_000L
) {
    class Clone(val addresses: List<String>, val places: Int, val spanMs: Long)

    private class Addr(val mac: String, val first: Long, var last: Long, var rssi: Int, val status: Int, var chain: Chain?)
    private class Chain(val start: Long) {
        val macs = ArrayList<String>()
        val places = ArrayList<Pair<Double, Double>>()
        var alerted = false
    }

    private val addrs = LinkedHashMap<String, Addr>()

    /**
     * A separated Find My advert (status = its byte 2) heard at [lat]/[lon]; returns the chain once it's
     * long enough to say so (once per chain).
     */
    @Synchronized
    fun heard(mac: String, status: Int, rssi: Int, now: Long, lat: Double, lon: Double): Clone? {
        addrs.values.removeAll { now - it.last > KEEP_MS }
        var a = addrs[mac]
        if (a == null) {
            // Exactly one tag like it that just went quiet: the same tag on a new address. Several: a crowd, no link.
            val before = addrs.values.filter {
                it.status == status && now - it.last in GAP_MIN_MS..GAP_MAX_MS && kotlin.math.abs(it.rssi - rssi) <= RSSI_DB &&
                    it.chain?.macs?.lastOrNull() == it.mac
            }.singleOrNull()
            val chain = before?.chain ?: Chain(now)
            a = Addr(mac, now, now, rssi, status, chain)
            chain.macs += mac
            addrs[mac] = a
            while (addrs.size > MAX_ADDRESSES) addrs.remove(addrs.keys.first())
        } else {
            a.last = now; a.rssi = rssi
        }
        val c = a.chain ?: return null
        if (c.places.none { distM(it.first, it.second, lat, lon) < PLACE_M }) c.places += lat to lon
        if (c.alerted || c.macs.size < minAddresses || c.places.size < minPlaces || now - c.start < minSpanMs) return null
        c.alerted = true
        return Clone(c.macs.toList(), c.places.size, now - c.start)
    }

    @Synchronized fun reset() = addrs.clear()

    private fun distM(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val dy = (bLat - aLat) * 111_320.0
        val dx = (bLon - aLon) * 111_320.0 * kotlin.math.cos(Math.toRadians(aLat))
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    companion object {
        private const val GAP_MIN_MS = 1_000L
        private const val GAP_MAX_MS = 90_000L
        private const val RSSI_DB = 12
        private const val PLACE_M = 300.0
        private const val KEEP_MS = 2 * 3600_000L
        private const val MAX_ADDRESSES = 2000

        /** The status byte of a separated Find My advert, or null when it isn't one. */
        fun status(a: Advert): Int? {
            val d = a.manufacturerData[0x004C] ?: return null
            if (d.size < 3 || Bytes.u8(d, 0) != 0x12 || Bytes.u8(d, 1) != 0x19) return null
            return Bytes.u8(d, 2)
        }
    }
}
