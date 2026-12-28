package com.rfsentinel.app.link

import android.app.Application
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.link.PhoneLink.Path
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

/** What passes from one way of linking to another ([MeshGateway]), and the alerts that go every way ([AirNote]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class MeshGatewayTest {
    private val key = MeshCodec.messageKey(ByteArray(32) { 7 })
    private fun packet(counter: Int) = MeshCodec.seal(key, 5L, counter, 1_000_000L, Double.NaN, Double.NaN, "Board",
        listOf(MeshCodec.Device("AA:BB:CC:00:00:01", Advert.Source.WIFI, -60, 0, "Net", emptyList())))

    /** A phone on the broker's topic: everyone gets what anyone publishes, the sender included. */
    private inner class Phone(val broker: ArrayDeque<ByteArray>) {
        val shown = ArrayList<Int>()
        val gate = MeshGateway({ broker += it })
        fun hear(p: ByteArray, viaNet: Boolean) {
            val m = MeshCodec.open(key, p)!!
            if (gate.take(m.origin, m.counter, if (viaNet) Path.NET else Path.MESH, p)) shown += m.counter
        }
    }

    @Test
    fun aPhoneWithoutANodeGetsWhatTheBoardSentOnce() {
        val broker = ArrayDeque<ByteArray>()
        val withNode = List(2) { Phone(broker) }
        val without = Phone(broker)
        var published = 0
        for (n in 1..20) {
            withNode.forEach { it.hear(packet(n), viaNet = false) }
            while (broker.isNotEmpty()) { val p = broker.removeFirst(); published++; (withNode + without).forEach { it.hear(p, viaNet = true) } }
        }
        assertEquals((1..20).toList(), without.shown)
        withNode.forEach { assertEquals((1..20).toList(), it.shown) }
        assertEquals("once by each phone with a node, never round again", 40, published)
    }

    @Test
    fun thePacketGoesOnAsItCame() {
        val out = ArrayList<ByteArray>()
        val p = packet(1)
        assertTrue(MeshGateway({ out += it }).take(5L, 1, Path.MESH, p))
        assertArrayEquals(p, out.single())
    }

    @Test
    fun whatCameFromTheRelayFirstIsntSentBackButStillCountsOverTheMesh() {
        val out = ArrayList<ByteArray>()
        val gate = MeshGateway({ out += it })
        assertTrue(gate.take(5L, 1, Path.NET, packet(1)))
        assertFalse(gate.take(5L, 1, Path.NET, packet(1)))
        assertTrue(gate.take(5L, 1, Path.MESH, packet(1)))
        assertTrue(out.isEmpty())
    }

    @Test
    fun whatABluetoothPhoneSentGoesToTheRelayOnce() {
        val net = ArrayList<ByteArray>()
        val gate = MeshGateway({ net += it })
        assertTrue(gate.take(5L, 1, Path.BLUETOOTH, packet(1)))
        assertFalse("another linked phone passed it on too", gate.take(5L, 1, Path.BLUETOOTH, packet(1)))
        assertFalse("the relay's copy", gate.take(5L, 1, Path.NET, packet(1)))
        assertEquals(1, net.size)
    }

    private fun device(mac: String, hit: Boolean) = MeshCodec.Device(mac, Advert.Source.WIFI, -60, 0, null,
        if (hit) listOf(Hit(Category.BODY_CAM, "Camera", 80, "", "")) else emptyList())
    private fun message(vararg d: MeshCodec.Device, place: List<MeshCodec.PlaceNote>? = null, air: List<AirNote>? = null) =
        MeshCodec.Message(5L, 1, 0L, Double.NaN, Double.NaN, null, d.toList(), place = place, air = air)

    @Test
    fun onlyWhatMattersGoesFromTheInternetToTheMesh() {
        val mesh = ArrayList<ByteArray>()
        val gate = MeshGateway({}, { mesh += it })
        val p = packet(1)
        fun sent(m: MeshCodec.Message, now: Long, path: Path = Path.NET, onMesh: Boolean = false): Boolean {
            val before = mesh.size; gate.mesh(m, path, onMesh, p, now); return mesh.size > before
        }
        val match = message(device("AA:00:00:00:00:01", true))
        assertFalse("no match", sent(message(device("AA:00:00:00:00:02", false)), 0))
        assertFalse("its Sentinel is on the mesh", sent(match, 0, onMesh = true))
        assertFalse("came from there", sent(match, 0, Path.MESH))
        assertTrue(sent(match, 0))
        assertFalse("the same one again", sent(match, 60_000))
        assertTrue(sent(match, MeshGateway.AGAIN_MS + 1))
        assertFalse("too soon after", sent(message(device("AA:00:00:00:00:03", true)), MeshGateway.AGAIN_MS + 2))
        assertTrue("held back, not forgotten", sent(message(device("AA:00:00:00:00:03", true)), 2 * MeshGateway.AGAIN_MS))
        val now = 2 * MeshGateway.AGAIN_MS + 1
        assertFalse(sent(message(air = listOf(AirNote(AirNote.RADIO, 0, 20, 50, 155_475_000L, "VHF"))), now))
        assertTrue("an alert doesn't wait", sent(message(air = listOf(AirNote(AirNote.DETECTOR, 0, 6, 85, 34_700_000_000L, "Ka"))), now))
        assertTrue(sent(message(place = emptyList()), now))
    }

    @Test
    fun alertsComeOutAsTheyWentInAndFitOnePacket() {
        val notes = listOf(AirNote(AirNote.RADIO, 1 or AirNote.TDMA, 23, 55, 155_475_000L, "VHF land-mobile band"),
            AirNote(AirNote.DETECTOR, 0, 7, 90, 34_700_100_000L, "Ka"), AirNote(AirNote.SCANNER, 0, 0, 70, 0, "Dispatch é"))
        val room = MeshCodec.MAX_BODY - MeshCodec.baseSize(true, "Phone")
        val box = NoteOutbox<AirNote>(AirNote.KEEP_MS) { MeshCodec.size(it) }
        notes.forEach { box.add(it, false, 0L, skip = PlaceOutbox.BLUETOOTH) }
        assertFalse("Bluetooth has its own way", box.waiting(PlaceOutbox.BLUETOOTH, 0L))
        val bytes = MeshCodec.sealAir(key, 5L, 9, 1_000_000L, 1.0, 2.0, "Phone", box.take(PlaceOutbox.MESH, room, 0L))
        assertTrue(bytes.size <= MeshProto.MAX_PAYLOAD)
        val back = MeshCodec.open(key, bytes)!!
        fun words(l: List<AirNote>) = l.map { listOf(it.kind, it.sub, it.strength, it.confidence, it.hz, it.text) }
        assertEquals(words(notes), words(back.air!!))
        assertEquals("Phone", back.name)
        assertTrue(MeshCodec.toBatch(back).sightings.isEmpty())
        assertTrue(MeshCodec.json(back).contains("radar detector"))
        assertNull(MeshCodec.open(MeshCodec.messageKey(ByteArray(32)), bytes))
        repeat(40) { box.add(AirNote(AirNote.SCANNER, 0, 0, 70, 0, "A long channel name, number $it éé"), false, 0L) }
        assertTrue(MeshCodec.sealAir(key, 5L, 10, 1_000_000L, 1.0, 2.0, "Phone", box.take(PlaceOutbox.MESH, room, 0L)).size <= MeshProto.MAX_PAYLOAD)
    }

    @Test
    fun oneAlertHeardByTwoPhonesOrComeTwoWaysCountsOnce() {
        val once = AirOnce()
        fun ka(ghz: Double, strength: Int = 3) = AirNote(AirNote.DETECTOR, 0, strength, 70, Math.round(ghz * 1e9), "Ka")
        assertTrue("only logged", once.first(ka(34.700), 0L, quiet = true))
        assertTrue(once.first(ka(34.700), 0L))
        assertFalse(once.first(ka(34.704, 6), 5_000L))
        assertTrue(once.first(ka(35.500), 5_000L))
        assertTrue(once.first(AirNote(AirNote.RADIO, 0, 20, 50, 155_475_000L, "VHF"), 5_000L))
        assertFalse(once.first(AirNote(AirNote.RADIO, 0, 30, 60, 155_475_000L, "Dispatch"), 6_000L))
        assertTrue(once.first(AirNote(AirNote.RADIO, 0, 30, 60, 155_487_500L, "VHF"), 6_000L))
        assertTrue(once.first(ka(34.700), AirNote.KEEP_MS + 1))
    }

    @Test
    fun aCommandForABoardIsOnlyPassedOnWhenItIsTheGroups() {
        val c = MeshCodec.sealCommand(key, 5L, 3, 1_000_000L, 77L, 99L, BoardControl.STOP)
        assertEquals(Triple(5L, 3, 1_000_000L), MeshCodec.openCommand(key, c))
        assertNull(MeshCodec.openCommand(key, c.copyOf().also { it[it.size - 1] = (it.last().toInt() xor 1).toByte() }))
        assertNull(MeshCodec.openCommand(MeshCodec.messageKey(ByteArray(32)), c))
        assertNull(MeshCodec.openCommand(key, packet(1)))
    }

    @Test
    fun aPlaceReportPassedOnByAnotherPhoneCountsOnce() {
        val once = PlaceOnce()
        fun note() = MeshCodec.PlaceNote(MeshCodec.PLACE_BACK, "AA:00:00:00:00:01", -60, 300, null)
        assertTrue(once.first(5L, note(), Path.NET, 0L))
        assertFalse(once.first(5L, note(), Path.NET, 2_000L))
        assertTrue(once.first(5L, note(), Path.NET, 120_000L))
    }
}
