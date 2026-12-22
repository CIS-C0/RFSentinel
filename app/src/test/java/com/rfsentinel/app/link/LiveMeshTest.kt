package com.rfsentinel.app.link

import android.app.Application
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** A board alone on LoRa (short packets, no clock), pairing's words and the channel slot. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LiveMeshTest {
    private val key = MeshCodec.messageKey(ByteArray(32) { it.toByte() })
    private val none = Double.NaN
    private fun mac(i: Int) = "02:00:00:00:%02X:%02X".format(i shr 8, i and 0xFF)
    private fun dev(i: Int, hits: List<Hit> = emptyList()) = MeshCodec.Device(mac(i), Advert.Source.WIFI, -60, 0, "net$i", hits)

    @Test fun shortIdIsTheFirmwares() = assertEquals(0xce79, MeshCodec.shortId("02:11:22:33:44:55")) // printed by firmware/test/plan_test.cpp

    @Test fun shortPacketsBecomeTheDevicesSentBefore() {
        val refs = LiveRefs()
        val hit = Hit(Category.CUSTOM, "Mine", 100, "x", "y")
        val full = MeshCodec.open(key, MeshCodec.seal(key, 7, 1, 0, none, none, "board", listOf(dev(1, listOf(hit)), dev(2))))!!
        assertEquals(0L, full.time)
        assertEquals(2, refs.resolve(full, 1_000).devices.size)
        val live = MeshCodec.open(key, MeshCodec.sealRefs(key, 7, 2, 0, none, none, null,
            listOf(MeshCodec.Ref(MeshCodec.shortId(mac(1))!!, -71), MeshCodec.Ref(MeshCodec.shortId(mac(3))!!, -50))))!!
        val out = refs.resolve(live, 60_000).devices
        assertEquals(1, out.size) // 3 was never sent in full: left out, not invented
        assertEquals(listOf(mac(1), -71, "net1", "Mine"), out[0].let { listOf(it.mac, it.rssi, it.name, it.hits.single().label) })
        // Another board's ids are its own; and an old record isn't brought back.
        assertTrue(refs.resolve(MeshCodec.open(key, MeshCodec.sealRefs(key, 8, 1, 0, none, none, null, live.refs))!!, 60_000).devices.isEmpty())
        assertTrue(refs.resolve(live, 60_000 + 31 * 60_000L).devices.isEmpty())
    }

    @Test fun eightyDevicesFitTwoShortPackets() {
        val all = (1..80).map { MeshCodec.Ref(it, -60) }
        val p = MeshCodec.sealRefs(key, 7, 1, 1_700_000_000_000, 1.0, 1.0, null, all)
        assertTrue(p.size <= MeshProto.MAX_PAYLOAD)
        assertTrue(MeshCodec.open(key, p)!!.refs.size >= 60)
    }

    @Test fun packetsWithoutATimeCannotBePlayedBack() {
        val store = HashMap<Long, Int>()
        val g = CounterGuard({ store[it] ?: 0 }, { id, n -> store[id] = n })
        assertTrue(g.ok(7, 5, timed = false)); assertFalse(g.ok(7, 5, timed = false)); assertFalse(g.ok(7, 4, timed = false))
        assertTrue(g.ok(7, 4, timed = true)) // its age was checked: passed on late by the mesh
        assertTrue(g.ok(7, 40, timed = false))
        val restarted = CounterGuard({ store[it] ?: 0 }, { id, n -> store[id] = n })
        assertFalse(restarted.ok(7, 40, timed = false)); assertTrue(restarted.ok(7, 41, timed = false))
        assertTrue(restarted.ok(9, Int.MIN_VALUE, timed = false)) // unsigned
    }

    private val psk = ByteArray(32) { 9 }
    private fun ch(i: Int, name: String = "", role: Int = 0, k: ByteArray = ByteArray(0)) = MeshProto.From.ChannelInfo(i, role, name, k)
    private val ours = MeshCodec.CHANNEL_NAME

    @Test fun ourChannelTakesTheFirstFreeSlotAndNeverSomeoneElses() {
        val node = listOf(ch(0, "", 1), ch(1, "Family", 2, byteArrayOf(1)), ch(2, "", 2, byteArrayOf(1))) + (3..7).map { ch(it) }
        assertEquals(3, MeshSlots.free(node, 0))
        assertNull(MeshSlots.free(node, 1))
        assertEquals(5, MeshSlots.free(node, 5))
        assertEquals(6, MeshSlots.free(node.map { if (it.index == 6) ch(6, ours, 2, byteArrayOf(4)) else it }, 0)) // another group's: replaced
        assertNull(MeshSlots.free((0..7).map { ch(it, "x$it", if (it == 0) 1 else 2) }, 0))
    }

    @Test fun onlyOurOwnChannelIsMoved() {
        val at7 = listOf(ch(0, "", 1), ch(1, "Family", 2, byteArrayOf(1))) + (2..6).map { ch(it) } + ch(7, ours, 2, psk)
        assertEquals(MeshSlots.Move(2, listOf(7)), MeshSlots.tidy(at7, psk))
        assertNull(MeshSlots.tidy(at7, ByteArray(32))) // another group's key: not ours
        val done = at7.map { when (it.index) { 2 -> ch(2, ours, 2, psk); 7 -> ch(7); else -> it } }
        assertNull(MeshSlots.tidy(done, psk))
        assertEquals(MeshSlots.Move(null, listOf(7)), MeshSlots.tidy(done.map { if (it.index == 7) ch(7, ours, 2, psk) else it }, psk))
        val full = (0..6).map { ch(it, "x$it", 2) } + ch(7, ours, 2, psk)
        assertNull(MeshSlots.tidy(full, psk))
        // set_channel with the index and empty settings, no role: disabled.
        assertArrayEquals(MeshProto.W().apply { msg(33) { uint(1, 7); msg(2) {} } }.bytes(), MeshProto.clearChannel(7))
    }

    @Test fun pairingTriesAgainOnlyWhenThatCanHelp() {
        assertTrue(PairWords.retry(4, 1)); assertFalse(PairWords.retry(4, PairWords.TRIES))
        for (r in listOf(1, 3, 6, 7)) assertFalse("reason $r", PairWords.retry(r, 1))
        assertTrue(PairWords.failed(1).contains("PIN")); assertTrue(PairWords.failed(4).contains("one at a time"))
        assertTrue(PairWords.authRefused(137)); assertFalse(PairWords.authRefused(133)) // 133: no link, not a lost key
    }

    @Test fun namesTheRadioSettingsTwoNodesMustShare() {
        val b = MeshProto.W().apply { msg(5) { msg(6) { bool(1, true); uint(2, 4); uint(7, 1); bool(9, true) } } }.bytes()
        assertEquals("US, MediumFast", MeshProto.radioName(MeshProto.readFromRadio(b) as MeshProto.From.Lora))
    }
}
