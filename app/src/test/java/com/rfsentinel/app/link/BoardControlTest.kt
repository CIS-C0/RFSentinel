package com.rfsentinel.app.link

import android.app.Application
import com.rfsentinel.app.esp.BoardAlone
import com.rfsentinel.app.esp.BoardNet
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.nio.ByteBuffer
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Commands to an RFS-32 board, its state, and its WiFi setup: the bytes firmware/src expects. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class BoardControlTest {
    private val key = MeshCodec.messageKey(ByteArray(32) { it.toByte() })
    private val board = 0x0102030405060708L

    private fun gcm(mode: Int, header: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header, 6, 12)); updateAAD(header)
    }

    @Test fun aCommandHasTheBytesTheBoardReads() {
        val p = MeshCodec.sealCommand(key, 9L, 7, 1_700_000_000_000, 1_700_000_001, board, BoardControl.STOP)
        assertEquals(6, p[1].toInt())
        val body = ByteBuffer.wrap(gcm(Cipher.DECRYPT_MODE, p.copyOf(18)).doFinal(p, 18, p.size - 18))
        assertEquals(18, body.remaining())
        assertEquals(0, body.get().toInt())
        assertEquals(1_700_000_000, body.int)
        assertEquals(1_700_000_001, body.int)
        assertEquals(board, body.long)
        assertEquals(BoardControl.STOP, body.get().toInt())
        assertNull("other phones don't take a command for devices", MeshCodec.open(key, p))
    }

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** firmware/test/golden/control.txt: the board's own tests use the same bytes. */
    @Test fun theBoardAndTheAppAgreeOnTheBytes() {
        val command = MeshCodec.sealCommand(key, 0x1122334455667788, 7, 1_790_000_000_000, 1_790_000_001, board, BoardControl.STOP)
        assertEquals("5206b974f53a1122334455667788000000078f233087a7a717d0d5bd5cf31347aa95b25dce8727b3fa64939587a37a7b65826a18",
            command.joinToString("") { "%02x".format(it) })
        val s = MeshCodec.open(key, hex("5207b974f53a0102030405060708000000402666fd53410a082abfd238b2621808cf96724592400f8cc3fc94a12b8a5dd73b01d6f7b5abedd71a75"))!!.board!!
        assertEquals(1_790_000_001L, s.lastSeq); assertEquals(61, s.upMinutes); assertEquals(87, s.battery); assertEquals("stopped", s.word)
        assertTrue(s.answer && !s.watching && !s.saving)
    }

    private fun state(seq: Int, bits: Int, battery: Int, word: String): ByteArray {
        val header = ByteBuffer.allocate(18).put(0x52).put(7).put(MeshCodec.groupTag(key)).putLong(board).putInt(3).array()
        val body = ByteBuffer.allocate(18 + word.length).put(0).putInt(0).putInt(seq).put(bits.toByte()).putShort(90).put(battery.toByte())
            .putInt(12).put(word.length.toByte()).put(word.toByteArray()).array()
        return header + gcm(Cipher.ENCRYPT_MODE, header).doFinal(body)
    }

    @Test fun aBoardsStateIsRead() {
        val s = MeshCodec.open(key, state(50, 1 or 2 or 4, 255, "sending"))!!.board!!
        assertEquals(50L, s.lastSeq); assertEquals(90, s.upMinutes); assertEquals(12L, s.sent); assertEquals("sending", s.word)
        assertTrue(s.watching && s.saving && s.answer)
        assertNull("no battery reading", s.battery)
        assertNull("cut short", MeshCodec.open(key, state(50, 1, 80, "ready").copyOf(40)))
    }

    @Test fun eachCommandIsNumberedAboveTheLast() {
        assertEquals(1_700_000_000L, BoardControl.nextSeq(1_700_000_000_000, 5))
        assertEquals("a phone whose clock is behind", 1_800_000_001L, BoardControl.nextSeq(1_700_000_000_000, 1_800_000_000))
    }

    @Test fun aBoardsNumberIsKeptForTheNextCommand() {
        val c = RuntimeEnvironment.getApplication()
        assertTrue(!BoardControl.isBoard(c, board))
        BoardControl.received(c, board, MeshCodec.open(key, state(1_800_000_000, 1, 80, "nothing"))!!.board!!, 1L)
        assertEquals(1_800_000_000L, LinkStore.boardSeq(c, board))
        assertEquals("Watching · battery 80% · hears no device yet", BoardControl.text(board))
        assertNotNull("no group and no node: says why", BoardControl.send(c, board, BoardControl.STOP))
    }

    @Test fun onlyAWebPageIsOpenedToSignIn() {
        assertEquals("https://login.test/start?mac=1&h=2;x", BoardNet.signInPage(" https://login.test/start?mac=1&amp;h=2;x "))
        assertEquals("http://10.0.0.1:8080/in", BoardNet.signInPage("http://10.0.0.1:8080/in"))
        for (bad in listOf(null, "", "http://", "https:///x", "intent://x", "javascript:alert(1)", "file:///sdcard/x", "https://bank.test@evil.test/",
            "https://bank.test\\@evil.test/", "https://b\u0430nk.test/", "https://login.test/a b", "https://login.test/" + "a".repeat(600)))
            assertNull(bad, BoardNet.signInPage(bad))
        assertEquals("evil.test", BoardNet.host("https://evil.test#@bank.test/"))
    }

    @Test fun theSignInWindowSaysWhatToDo() {
        val page = "https://login.test/a"
        assertTrue(BoardNet.signInText("portal", page, false).let { "login.test" in it && "still" !in it && "encrypted" !in it })
        assertTrue("still" in BoardNet.signInText("portal", page, true))
        assertTrue("encrypted" in BoardNet.signInText("portal", "http://login.test/a", false))
        assertTrue("an address seen before, the WiFi out of reach now", "login.test" in BoardNet.signInText("nonet", page, false))
        assertTrue("online" in BoardNet.signInText("open", null, true))
        assertTrue("didn't answer" in BoardNet.signInText(null, null, false))
        for (word in listOf("portal", "noweb", "nonet", "nomemory", "noflash", "busy")) {
            assertTrue(BoardNet.stateText(word).isNotEmpty()); assertTrue(BoardNet.signInText(word, null, false).length > 20)
        }
    }

    @Test fun theListHasWhatTheBoardHears() {
        val board = com.rfsentinel.app.esp.SentinelBoard
        fun ap(name: String?, mhz: Int, rssi: Int, network: Boolean = true) =
            com.rfsentinel.app.usb.MonitorSighting("02:00:00:00:00:01", name, rssi, mhz, network)
        val relay = board.open("02:00:00:00:00:02") {}
        board.wifi(relay, listOf(ap("far", 2412, -80), ap("near", 2437, -40), ap("five", 5180, -30), ap(null, 2412, -20), ap("client", 2412, -20, false)), 1_000_000)
        board.links -= relay
        assertEquals(listOf("near", "far"), BoardNet.choices(board.networks(1_000_000)))
        assertTrue("gone after a while", board.networks(1_000_000 + 11 * 60_000L).isEmpty())
    }

    @Test fun theWifiSetupFitsWhatTheBoardTakes() {
        val b = MqttRelay.Broker(true, "h", 8883)
        val s = BoardNet.setup("net", "password", b, "", "", ByteArray(8) { 9 })!!
        val want = byteArrayOf(1, 1, 3) + "net".toByteArray() + byteArrayOf(8) + "password".toByteArray() + byteArrayOf(1, 1) + "h".toByteArray() +
            byteArrayOf(0xB3.toByte(), 0x22, 0, 0) + ByteArray(8) { 9 }
        assertEquals(want.toList(), s.toList())
        // The time between sends: one more byte, none for the 5 minutes every firmware knows.
        assertEquals(want.toList() + 1.toByte(), BoardNet.setup("net", "password", b, "", "", ByteArray(8) { 9 }, 10)!!.toList())
        assertEquals("02:00:00:00:00:FF", BoardNet.routerMac("02:00:00:00:00:01"))
        assertNull(BoardNet.routerMac("usb"))
        assertEquals("0", BoardAlone.hash(BoardNet.OFF))
        fun seen(name: String, freq: Int, rssi: Int, how: String = "[WPA2-PSK-CCMP][ESS]") = BoardNet.Seen(name, freq, rssi, how)
        assertEquals(listOf("home", "guest"), BoardNet.choices(listOf(seen("guest", 2412, -70, "[ESS]"), seen("home", 5180, -30), seen("home", 2437, -60),
            seen("home", 2462, -80), seen("only5", 5200, -40), seen("", 2412, -20), seen("office", 2412, -20, "[RSN-EAP/SHA1-CCMP][ESS]"))))
        for (word in listOf("nonet", "badpass", "noip")) assertTrue(BoardNet.stateText(word).isNotEmpty())
        assertTrue("the trouble shows next to the phone's own status", "didn't find that WiFi" in BoardNet.line(true, "nonet"))
        val near = listOf("Home_12AB", "Cafe")
        assertEquals(listOf("Home_12AB", "Home_12AB", null, null, null), listOf("Home_12-AB", "home 12ab", "Home_12AB", "Other", "").map { BoardNet.meant(it, near) })
        assertEquals(listOf(true, true, false, false, false, false), listOf("nonet", "portal", "ok", "open", "wait", null).map { BoardNet.trouble(it) != null })
        assertEquals("RFS-32 board: last WiFi try, didn't find that WiFi", com.rfsentinel.app.ui.BoardNetOffer.apartText(true, true, null, 300, BoardNet.trouble("nonet")))
        assertTrue("heard since: the old failure is over", "ago" in com.rfsentinel.app.ui.BoardNetOffer.apartText(true, true, 120_000, 300, BoardNet.trouble("nonet")))
        assertEquals("", BoardNet.line(false, "nonet") + BoardNet.line(true, null))
        assertNull(BoardNet.setup("n".repeat(33), "", b, "", "", ByteArray(8)))
        assertNull(BoardNet.setup("", "", b, "", "", ByteArray(8)))
        assertTrue(BoardNet.command(BoardNet.setup("n".repeat(32), "p".repeat(63), MqttRelay.Broker(true, "h".repeat(64), 1), "u".repeat(64), "p".repeat(64), ByteArray(8))!!).size <= 400)
    }

    @Test fun aSilentBoardOfThisPhoneIsNotCoveredByAnotherPhones() {
        val ids = com.rfsentinel.app.ui.BoardNetOffer::apartIds
        val heard = mapOf(1L to 500L, 2L to 900L)
        assertEquals("its own, silent or not", listOf(3L), ids(listOf(3L), listOf(1L, 2L, 3L), emptyList(), heard))
        assertEquals("each its card", listOf(1L, 2L), ids(listOf(1L, 2L), listOf(1L, 2L), emptyList(), heard))
        assertEquals("the linked one has its own", listOf(1L), ids(listOf(1L, 2L), listOf(1L, 2L), listOf(2L), heard))
        assertEquals("a spare never heard", emptyList<Long>(), ids(listOf(2L, 3L), listOf(1L, 2L, 3L), listOf(2L), heard))
        assertEquals("over USB only: no address to know it by", listOf(2L, 1L), ids(emptyList(), listOf(1L, 2L, 3L), emptyList(), heard))
    }

    @Test fun theMainScreenSaysWhoseDataComesFromTheInternet() {
        val text = com.rfsentinel.app.ui.BoardNetOffer::sourcesText
        assertEquals(null, text(emptyList()))
        assertEquals("gone for half an hour", null, text(listOf("Phone 2" to 31 * 60_000L)))
        val two = text(listOf("Phone 2" to 7 * 60_000L, "Phone 2 board" to 20_000L, "Old" to 40 * 60_000L))!!
        assertEquals("From the internet: Phone 2 board just now · Phone 2 7 min ago", two)
        assertEquals(com.rfsentinel.app.ui.StatusPanel.State.LIVE, com.rfsentinel.app.ui.StatusPanel.stateOf(two))
        assertEquals("From the internet: A just now · B just now · C just now · 2 more", text(listOf("A" to 1L, "B" to 2L, "C" to 3L, "D" to 4L, "E" to 5L)))
    }
}
