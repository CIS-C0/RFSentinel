package com.rfsentinel.app.detect

/** The kinds of content (name, maker IDs, services) one device's adverts have carried, not their changing bytes. */
class AdvertContents {
    private val seen = IntArray(MAX)
    private var n = 0

    /** True the first time an advert carries this mix. At most [MAX] mixes, so a device that keeps changing costs nothing more. */
    fun isNew(a: Advert): Boolean {
        val h = ((a.name?.hashCode() ?: 0) * 31 + a.manufacturerData.keys.hashCode()) * 31 +
            a.serviceUuids.hashCode() * 31 + a.serviceData.keys.hashCode() +
            (a.wifi?.let { (if (it.wildcardProbe) 7 else 0) + (if (it.flockProbeIe) 11 else 0) } ?: 0)
        for (i in 0 until n) if (seen[i] == h) return false
        if (n == MAX) return false
        seen[n++] = h
        return true
    }

    private companion object { const val MAX = 8 }
}
