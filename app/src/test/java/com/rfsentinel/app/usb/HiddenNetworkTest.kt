package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HiddenNetworkTest {

    private fun mac(s: String) = s.split(":").map { it.toInt(16).toByte() }.toByteArray()

    /** A management frame: [fc0] subtype byte, addresses, [fixed] fixed-field bytes, then an SSID element. */
    private fun mgmt(fc0: Int, a1: String, a2: String, a3: String, fixed: Int, ssid: String): ByteArray {
        val h = ByteArray(24); h[0] = fc0.toByte()
        mac(a1).copyInto(h, 4); mac(a2).copyInto(h, 10); mac(a3).copyInto(h, 16)
        return h + ByteArray(fixed) + byteArrayOf(0, ssid.length.toByte()) + ssid.toByteArray()
    }

    private val ap = "00:30:44:11:22:33"
    private val laptop = "3c:22:fb:00:00:02"

    @Test
    fun probeResponseRevealsAHiddenNetwork() {
        val t = MonitorFrames()
        val beacon = mgmt(0x80, "ff:ff:ff:ff:ff:ff", ap, ap, 12, "")
        t.frame(beacon, 0, beacon.size, 36, -60, 0)
        val first = t.drain(0, 5000).single()
        assertTrue(first.hiddenNetwork)
        assertNull(first.ssid)
        val resp = mgmt(0x50, laptop, ap, ap, 12, "PD-UNIT12-5g")
        t.frame(resp, 0, resp.size, 36, -60, 10)
        t.frame(beacon, 0, beacon.size, 36, -60, 20) // still blank in later beacons
        val s = t.drain(20, 5000).single()
        assertEquals("PD-UNIT12-5g", s.ssid)
        assertTrue(s.hiddenNetwork)
    }

    @Test
    fun onlyTheClientOfADeauthIsCountedAsOne() {
        val t = MonitorFrames()
        val fromAp = mgmt(0xC0, laptop, ap, ap, 2, "")
        t.frame(fromAp, 0, fromAp.size, 36, -60, 0)
        assertTrue(t.drain(10, 5000).none { it.mac == ap })
        val fromClient = mgmt(0xC0, ap, laptop, ap, 2, "")
        t.frame(fromClient, 0, fromClient.size, 36, -60, 20)
        assertEquals(ap, t.drain(30, 5000).single { it.mac == laptop }.bssid)
    }

    @Test
    fun associationRequestRevealsItEvenBeforeTheBeacon() {
        val t = MonitorFrames()
        val assoc = mgmt(0x00, ap, laptop, ap, 4, "Axon12-5g")
        t.frame(assoc, 0, assoc.size, 36, -60, 0)
        val beacon = mgmt(0x80, "ff:ff:ff:ff:ff:ff", ap, ap, 12, "")
        t.frame(beacon, 0, beacon.size, 36, -60, 10)
        val byMac = t.drain(10, 5000).associateBy { it.mac }
        assertEquals("Axon12-5g", byMac.getValue(ap).ssid)
        assertEquals(ap, byMac.getValue(laptop).bssid)
    }

    /** A new device reaches the app within about 400 ms, not up to 2 s, and every 2 s the app still gets all of them. */
    @Test
    fun whatIsNewIsReportedAtOnce() {
        val t = MonitorFrames(); val old = MonitorFrames()
        val r = java.util.Random(4)
        val heardAt = HashMap<String, Long>(); val toldAt = HashMap<String, Long>(); val oldAt = HashMap<String, Long>()
        val last = HashMap<String, MonitorSighting>(); val oldLast = HashMap<String, MonitorSighting>()
        var next = 1_000L; var batches = 0; var oldEmit = 1_000L
        for (now in 1_000L..55_000L step 50) {
            while (next <= now) {
                val m = "00:30:44:%02x:%02x:%02x".format(r.nextInt(2), r.nextInt(2), r.nextInt(256))
                val f = mgmt(if (r.nextBoolean()) 0x80 else 0x50, laptop, m, m, 12, if (r.nextInt(3) == 0) "" else "Net-$m".take(20))
                for (x in listOf(t, old)) x.frame(f, 0, f.size, 36, -60, now)
                heardAt.putIfAbsent(m, now)
                next += r.nextInt(120)
            }
            t.report(5_000, now) { l -> batches++; l.forEach { toldAt.putIfAbsent(it.mac, now); last[it.mac] = it } }
            if (now - oldEmit > 2_000) { oldEmit = now; old.drain(now, 5_000).forEach { oldAt.putIfAbsent(it.mac, now); oldLast[it.mac] = it } }
        }
        val waits = toldAt.map { (m, at) -> at - heardAt.getValue(m) }
        val oldWaits = oldAt.map { (m, at) -> at - heardAt.getValue(m) }
        println("USB WiFi, first frame to app: ${waits.average().toInt()} ms (max ${waits.max()}), was ${oldWaits.average().toInt()} ms (max ${oldWaits.max()}); $batches batches")
        assertTrue("$waits", waits.max() <= 400)
        assertTrue(toldAt.keys.containsAll(oldAt.keys))
        for ((m, s) in oldLast) assertEquals(m, s.ssid ?: last.getValue(m).ssid, last.getValue(m).ssid)
    }

    /** A hidden network's name, learned later, doesn't wait either; nothing new, nothing sent. */
    @Test
    fun aNameLearnedLaterIsReportedAtOnce() {
        val t = MonitorFrames()
        val got = ArrayList<Pair<Long, List<MonitorSighting>>>()
        val beacon = mgmt(0x80, "ff:ff:ff:ff:ff:ff", ap, ap, 12, "")
        val resp = mgmt(0x50, laptop, ap, ap, 12, "PD-UNIT12-5g")
        for (now in 1_000L..2_900L step 100) {
            t.frame(beacon, 0, beacon.size, 36, -60, now)
            if (now == 2_000L) t.frame(resp, 0, resp.size, 36, -60, now)
            t.report(5_000, now) { got += now to it }
        }
        assertEquals(listOf(1_300L, 2_300L), got.map { it.first })
        assertEquals(listOf(null, "PD-UNIT12-5g"), got.map { it.second.single().ssid })
    }
}
