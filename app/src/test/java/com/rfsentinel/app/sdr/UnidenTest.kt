package com.rfsentinel.app.sdr

import com.rfsentinel.app.esp.SerialPort
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class UnidenTest {
    /** Laid out as the scanners answer GSI, carriage returns included; the names are made up. */
    private fun trunked(service: String = "Law Dispatch", name: String = "Dispatch 1", mute: String = "Unmute", sig: Int = 4, squelch: Int = 2, department: String = "Example County", status: String = "None") =
        "GSI,<XML>,\r<?xml version=\"1.0\" encoding=\"utf-8\"?>\r<ScannerInfo Mode=\"Trunk Scan\" V_Screen=\"trunk_scan\">\r" +
            "  <System Name=\"Example &amp; System\" Index=\"1\" SystemType=\"P25 Trunk\" />\r  <Department Name=\"$department\" Index=\"2\" />\r" +
            "  <TGID Name=\"$name\" Index=\"3\" TGID=\"TGID:1234\" SvcType=\"$service\" RecSlot=\"0\" />\r  <SiteFrequency Freq=\" 851.0125MHz\" />\r" +
            "  <UnitID Name=\"\" U_Id=\"UID:7654321\" />\r  <Property VOL=\"5\" SQL=\"$squelch\" Sig=\"$sig\" Mute=\"$mute\" P25Status=\"$status\" Rssi=\"-80\" />\r</ScannerInfo>\r"

    private val conventional = "GSI,<XML>,\r<ScannerInfo Mode=\"Scan\"><System Name=\"Example\" /><Department Name=\"Example Fire\" />" +
        "<ConvFrequency Name=\"Tac 2\" Freq=\" 154.4150MHz\" Mod=\"NFM\" SvcType=\"Fire-Tac\" /><Property Sig=\"3\" Mute=\"Unmute\" P25Status=\"\" /></ScannerInfo>\r"

    private fun now(answer: String) = Uniden.parse(answer)!!

    /** A screen without a system: a search, Close Call, a menu... */
    private fun screen(mode: String, inside: String) = "GSI,<XML>,\r<ScannerInfo Mode=\"$mode\" V_Screen=\"x\">\r$inside<Property SQL=\"2\" Sig=\"3\" Mute=\"Unmute\" P25Status=\"None\" /></ScannerInfo>\r"

    @org.junit.Before fun alertOnPolice() { Uniden.wants = { Uniden.wanted(it, Uniden.Alerts.POLICE) } }
    @After fun forget() { Uniden.clear(); Uniden.onCall = null; Uniden.wants = { false }; Uniden.say("") }

    @Test fun readsATrunkedCall() {
        val n = now(trunked())
        assertEquals("Example & System", n.system); assertEquals("Example County", n.department); assertEquals("Dispatch 1", n.channel)
        assertEquals("1234", n.tg); assertEquals("851.0125", n.mhz); assertEquals("7654321", n.radio)
        assertTrue(n.active); assertNull(n.digital)
    }

    @Test fun readsAConventionalCall() {
        val n = now(conventional)
        assertEquals("Tac 2", n.channel); assertNull(n.tg); assertEquals("154.4150", n.mhz); assertNull(n.radio); assertTrue(n.active)
    }

    @Test fun halfAnAnswerIsNone() {
        assertNull(Uniden.parse("")); assertNull(Uniden.parse("GSI,ERR\r")); assertNull(Uniden.parse(trunked().substringBefore("</Scanner")))
    }

    /** The screen keeps the last channel's name after its call ends. */
    @Test fun aNameLeftOnTheScreenIsNoCall() {
        assertNull(Uniden.take(now(trunked(mute = "Mute")), 1_000)); assertNull(Uniden.take(now(trunked(sig = 0, squelch = 0)), 1_000))
        // Waiting on a trunked system: no talkgroup yet.
        assertNull(Uniden.take(now(trunked(name = "").replace("TGID:1234", "TGID: ---")), 1_000))
        assertTrue(Uniden.calls(1_000).isEmpty())
    }

    @Test fun oneCallIsOneAlertAndABusyChannelWaits() {
        val n = now(trunked())
        assertNotNull(Uniden.take(n, 10_000))
        assertNull(Uniden.take(n, 10_400))
        assertNull(Uniden.take(n, 30_000)) // a second call
        assertEquals(2, Uniden.calls(30_000).single().calls)
        assertNotNull(Uniden.take(n, 10_000 + Uniden.ALERT_GAP_MS))
        assertTrue(Uniden.calls(11_000 + Uniden.ALERT_GAP_MS + Uniden.KEEP_MS).isEmpty())
    }

    /** The signal bars come a moment after the call. */
    @Test fun aCallCountsBeforeItsSignalBars() { assertNotNull(Uniden.take(now(trunked(sig = 0)), 1_000)) }

    /** The names come a moment after the call: still one row, and its alert isn't lost. */
    @Test fun aChannelNamedLateStillAlerts() {
        assertNull(Uniden.take(now(trunked("", "", department = "")), 1_000))
        val c = Uniden.take(now(trunked()), 1_400)
        assertEquals("Dispatch 1", c?.name)
        assertNull(Uniden.take(now(trunked(department = "")), 1_800))
        val row = Uniden.calls(1_800).single()
        assertEquals(1, row.calls); assertEquals("Example County", row.now.department)
    }

    @Test fun onlyWantedCallsAlert() {
        assertNull(Uniden.take(now(conventional), 1_000))
        Uniden.wants = { Uniden.wanted(it, Uniden.Alerts.RESCUE) } // chosen in the settings while it goes on
        assertNotNull(Uniden.take(now(conventional), 1_400))
    }

    @Test fun readsDigitalModes() {
        fun mode(s: String) = now(trunked(status = s)).digital
        assertEquals(listOf(null, null, "P25", "P25", "DMR", "NXDN"), listOf("Data", "", "P25", "P25P2", "CON", "NX9").map(::mode))
    }

    @Test fun readsSearchesAndCloseCall() {
        val hit = "<SrchFrequency Freq=\" 154.415000MHz\" Mod=\"NFM\" U_Id=\"UID None\" />"
        val search = now(screen("Custom Search", hit)); val close = now(screen("Close Call", hit))
        assertTrue(search.active); assertFalse(search.near); assertNull(search.radio); assertEquals("154.4150", search.mhz)
        assertTrue(close.active); assertTrue(close.near)
        assertEquals("Pager 1", now(screen("Tone-Out", "<ToneOutChannel Name=\"Pager 1\" Freq=\" 154.41625MHz\" />")).channel)
        assertFalse(now(screen("Weather", "<WxChannel Name=\"WX 1\" Freq=\" 162.4000MHz\" />")).active)
        val menu = now(screen("Menu tree", "")); assertTrue(menu.menu); assertFalse(menu.active)
    }

    /** The older ones' one line, as BC125AT, BCD325P2 and BC75XLT kinds write it. */
    @Test fun readsTheOlderScanners() {
        val analog = now("GLG,01545500,FM,,76,Police,,Dispatch,1,0\r")
        assertEquals("154.5500", analog.mhz); assertNull(analog.tg); assertEquals("Dispatch", analog.channel); assertTrue(analog.active)
        assertTrue(Uniden.wanted(analog, Uniden.Alerts.POLICE)) // by its bank's name
        val trunk = now("GLG,48,NFM,0,0,Example,Example Police,Disp 1,1,0,NONE,NONE,\r")
        assertEquals("48", trunk.tg); assertNull(trunk.mhz); assertEquals("Example Police", trunk.department); assertTrue(trunk.active)
        assertEquals("488.9375", now("GLG,488.9375,NFM,,,,,,0,1,,,\r").mhz)
        assertFalse(now("GLG,,,,,,,,,,,\r").active); assertFalse(now("GLG,01545500,FM,,76,Police,,Dispatch,0,1\r").active)
        assertNull(Uniden.parse("GLG,0154")); assertNull(Uniden.parse("GLG,ERR\r"))
    }

    @Test fun aNameIsNoRefusal() {
        for (s in listOf("ERR\r", "GSI,ERR\r", "GSI,NG\r", "\u0000ERR\r", "URC,ERR,0001\r")) assertTrue(s, Uniden.REFUSED.containsMatchIn(s))
        for (s in listOf(trunked(name = "LONG FERRY"), "GLG,48,NFM,0,0,KING,FERRY,NG,1,0\r")) assertFalse(s, Uniden.REFUSED.containsMatchIn(s))
    }

    @Test fun whoAlerts() {
        val police = now(trunked()); val fire = now(conventional); val multi = now(trunked("Multi-Dispatch"))
        val works = now(trunked("Public Works", "Roads")); val named = now(trunked("", "Sheriff 2"))
        fun all(a: Uniden.Alerts) = listOf(police, fire, multi, works, named).map { Uniden.wanted(it, a) }
        assertEquals(listOf(false, false, false, false, false), all(Uniden.Alerts.NONE))
        assertEquals(listOf(true, false, false, false, true), all(Uniden.Alerts.POLICE))
        assertEquals(listOf(true, true, true, false, true), all(Uniden.Alerts.RESCUE))
    }

    /** A scanner that answers in small pieces: found, read, and only ever asked. Its first call's status when done. */
    private fun talk(model: String, asked: MutableList<String>, answer: (String) -> String): Uniden.Call? {
        lateinit var reader: UnidenReader
        val port = object : SerialPort {
            var speed = 0
            var left = ByteArray(0)
            override fun setBaud(baud: Int) { speed = baud }
            override fun write(bytes: ByteArray) = error("text only")
            override fun write(text: String) {
                asked += text.trim()
                if (speed == 9_600) left += (if (text == "MDL\r") "MDL,$model\r" else answer(text.trim())).toByteArray()
            }
            override fun read(buf: ByteArray, timeoutMs: Int): Int {
                if (left.isEmpty()) { Thread.sleep(minOf(timeoutMs, 20).toLong()); return 0 }
                val n = minOf(60, left.size, buf.size)
                left.copyInto(buf, 0, 0, n); left = left.copyOfRange(n, left.size)
                return n
            }
            override fun close() {}
        }
        var got: Uniden.Call? = null
        Uniden.onCall = { got = it; reader.stop() }
        reader = UnidenReader(port)
        reader.run()
        assertEquals("Uniden $model · listening", Uniden.status)
        return got
    }

    @Test(timeout = 20_000) fun talksToAScanner() {
        val asked = ArrayList<String>()
        assertEquals("LONG FERRY", talk("SDS100", asked) { trunked(name = "LONG FERRY") }?.name)
        assertEquals(setOf("MDL", "GSI"), asked.toSet())
    }

    @Test(timeout = 20_000) fun talksToAnOlderScanner() {
        val asked = ArrayList<String>()
        assertEquals("Police 1", talk("BC125AT", asked) { if (it == "GLG") "GLG,01545500,FM,,76,,,Police 1,1,0,,12\r" else "ERR\r" }?.name)
        assertEquals(setOf("MDL", "GSI", "GLG"), asked.toSet())
    }

    /** Keys go out once each, by what the screen shows; the position keeps the scanner's own range. */
    @Test(timeout = 20_000) fun pressesKeysAndTellsThePosition() {
        val asked = java.util.Collections.synchronizedList(ArrayList<String>())
        val at = 10.5 to -20.25 // made up, at sea
        Uniden.position = { at }
        var tapped = false
        try {
            talk("SDS100", asked) { q -> when {
                q == "GSI" -> {
                    if (Uniden.screen != null && !tapped) { tapped = true
                        assertTrue(Uniden.press(Uniden.Button.HOLD)); assertTrue(Uniden.press(Uniden.Button.LOUDER))
                        assertTrue(Uniden.press(Uniden.Button.AVOID, 10_000)); assertTrue(Uniden.press(Uniden.Button.AVOID, 11_000)) }
                    if (asked.contains("KEY,L,P")) trunked() else trunked(mute = "Mute")
                }
                q == "LCR" -> "LCR,1.000000,2.000000,15.0\r"
                else -> q.substringBefore(',') + ",OK\r"
            } }
        } finally { Uniden.position = { null } }
        assertEquals(listOf("LCR", "LCR,10.500000,-20.250000,15.0", "KEY,C,P", "VOL,6", "KEY,L,P"), asked.filter { it != "GSI" && it != "MDL" })
        assertNull("gone with the scanner", Uniden.screen); assertFalse(Uniden.press(Uniden.Button.HOLD))
    }

    @Test fun readsHoldAndVolume() {
        val n = now(trunked()); assertEquals(5, n.volume); assertFalse(n.hold)
        assertTrue(now(trunked().replace("TGID=\"TGID:1234\"", "TGID=\"TGID:1234\" Hold=\"On\"")).hold)
        assertNull("not at the end of its scale", Uniden.Button.QUIETER.wire(n.copy(volume = 0)))
        assertNull(Uniden.moved("LCR,ERR\r", 1.0 to 2.0))
    }

    /** A made-up scanner on this computer's own network, its answer in two datagrams, the first try losing one. */
    @Test(timeout = 20_000) fun talksOverWifi() {
        java.net.DatagramSocket(0, java.net.InetAddress.getLoopbackAddress()).use { scanner ->
            var tries = 0
            Thread {
                runCatching { while (true) {
                    val p = java.net.DatagramPacket(ByteArray(300), 300); scanner.receive(p)
                    fun say(s: String) = s.toByteArray().let { scanner.send(java.net.DatagramPacket(it, it.size, p.socketAddress)) }
                    if (String(p.data, 0, p.length) == "MDL\r") { say("MDL,SDS200\r"); continue }
                    val whole = trunked(name = "LONG FERRY").replace(Regex("<Footer[^>]*>"), "").replace("</ScannerInfo>", "")
                    val body = whole.indexOf('>', whole.indexOf("<ScannerInfo")) + 1
                    val cut = whole.indexOf("<Property")
                    if (tries++ > 0) say(whole.substring(0, cut) + "<Footer No=\"1\" EOT=\"0\"/>\r")
                    say(whole.substring(0, body) + whole.substring(cut) + "<Footer No=\"2\" EOT=\"1\"/></ScannerInfo>\r")
                } }
            }.apply { isDaemon = true }.start()
            var got: Uniden.Call? = null
            lateinit var reader: UnidenReader
            Uniden.onCall = { got = it; reader.stop() }
            val port = UnidenWifi("127.0.0.1", scanner.localPort)
            reader = UnidenReader(port, wifi = true)
            reader.run(); port.close()
            assertEquals("LONG FERRY", got?.name)
            assertTrue("asked again", tries > 1)
        }
    }

    @Test fun findsAScanner() {
        val f = UnidenWifi.found("SUS,SDS200,Desk,xxxx,192.168.1.50\r", "192.168.1.50")!!
        assertEquals(listOf("SDS200", "Desk", "192.168.1.50"), listOf(f.model, f.name, f.address))
        assertNull("its own question, echoed", UnidenWifi.found("SUS,UNIDEN,SCANNER\r", "192.168.1.2"))
    }

    @Test fun aScannerIsNoEsp32() {
        for (main in listOf(0x0017, 0x0018, 0x001A)) assertEquals(SerialPort.Chip.UNIDEN, SerialPort.chipOf(0x1965, main))
        assertNull(SerialPort.chipOf(0x1965, 0x0019)) // the SDS ones' debug port
    }
}
