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
    private fun trunked(service: String = "Law Dispatch", name: String = "Dispatch 1", mute: String = "Unmute", sig: Int = 4) =
        "GSI,<XML>,\r<?xml version=\"1.0\" encoding=\"utf-8\"?>\r<ScannerInfo Mode=\"Trunk Scan\" V_Screen=\"trunk_scan\">\r" +
            "  <System Name=\"Example &amp; System\" Index=\"1\" SystemType=\"P25 Trunk\" />\r  <Department Name=\"Example County\" Index=\"2\" />\r" +
            "  <TGID Name=\"$name\" Index=\"3\" TGID=\"TGID:1234\" SvcType=\"$service\" RecSlot=\"0\" />\r  <SiteFrequency Freq=\" 851.0125MHz\" />\r" +
            "  <UnitID Name=\"\" U_Id=\"UID:7654321\" />\r  <Property VOL=\"5\" SQL=\"2\" Sig=\"$sig\" Mute=\"$mute\" P25Status=\"None\" Rssi=\"-80\" />\r</ScannerInfo>\r"

    private val conventional = "GSI,<XML>,\r<ScannerInfo Mode=\"Scan\"><System Name=\"Example\" /><Department Name=\"Example Fire\" />" +
        "<ConvFrequency Name=\"Tac 2\" Freq=\" 154.4150MHz\" Mod=\"NFM\" SvcType=\"Fire-Tac\" /><Property Sig=\"3\" Mute=\"Unmute\" P25Status=\"\" /></ScannerInfo>\r"

    private fun now(answer: String) = Uniden.parse(answer)!!

    @After fun forget() { Uniden.clear(); Uniden.onCall = null; Uniden.say("") }

    @Test fun readsATrunkedCall() {
        val n = now(trunked())
        assertEquals("Example & System", n.system); assertEquals("Example County", n.department); assertEquals("Dispatch 1", n.channel)
        assertEquals(1234, n.tg); assertEquals("851.0125", n.mhz); assertEquals("7654321", n.radio)
        assertTrue(n.active); assertFalse(n.p25)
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
        assertNull(Uniden.take(now(trunked(mute = "Mute")), 1_000)); assertNull(Uniden.take(now(trunked(sig = 0)), 1_000))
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

    @Test fun whoAlerts() {
        val police = now(trunked()); val fire = now(conventional); val multi = now(trunked("Multi-Dispatch"))
        val works = now(trunked("Public Works", "Roads")); val named = now(trunked("", "Sheriff 2"))
        fun all(a: Uniden.Alerts) = listOf(police, fire, multi, works, named).map { Uniden.wanted(it, a) }
        assertEquals(listOf(false, false, false, false, false), all(Uniden.Alerts.NONE))
        assertEquals(listOf(true, false, false, false, true), all(Uniden.Alerts.POLICE))
        assertEquals(listOf(true, true, true, false, true), all(Uniden.Alerts.RESCUE))
    }

    /** A scanner at 9600 baud that answers in small pieces: found, read, and only ever asked. */
    @Test(timeout = 20_000) fun talksToAScanner() {
        val asked = ArrayList<String>()
        lateinit var reader: UnidenReader
        val port = object : SerialPort {
            var speed = 0
            var left = ByteArray(0)
            override fun setBaud(baud: Int) { speed = baud }
            override fun write(bytes: ByteArray) = error("text only")
            override fun write(text: String) {
                asked += text
                if (speed == 9_600) left += (if (text == "MDL\r") "MDL,SDS100\r" else trunked()).toByteArray()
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
        assertEquals("Dispatch 1", got?.name)
        assertEquals("Uniden SDS100 · listening", Uniden.status)
        assertEquals(setOf("MDL\r", "GSI\r"), asked.toSet())
    }

    @Test fun aScannerIsNoEsp32() {
        assertEquals(SerialPort.Chip.UNIDEN, SerialPort.chipOf(0x1965, 0x0017))
    }
}
