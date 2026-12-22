package com.rfsentinel.app.link

import android.app.Application
import com.rfsentinel.app.detect.Advert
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
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.nio.ByteBuffer
import java.util.Random
import java.util.zip.DeflaterOutputStream

/** Two and three phones over bad links, hostile bytes for every decoder, and samples of the released wire format. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class LinkSimulationTest {
    private val gk = ByteArray(32) { it.toByte() }

    /** One direction of a link, as PhoneLink drives it: sealed with a counter, cut in pieces, closed at the first bad byte. */
    private class Wire(val key: ByteArray) {
        var tx = 0L
        var rx = -1L
        val reasm = LinkFrames.Reassembler()
        fun pieces(b: LinkCodec.Batch, size: Int): List<ByteArray> {
            val c = tx++
            return LinkFrames.chunks(LinkFrames.frame(LinkCodec.sealed(c, LinkCrypto.seal(key, c, LinkCodec.batch(b)))), size)
        }
        /** Null: the link must close. */
        fun take(piece: ByteArray): List<LinkCodec.Batch>? = runCatching {
            reasm.feed(piece).map { m ->
                val (c, data) = LinkCodec.readSealed(m)
                require(c > rx)
                val plain = requireNotNull(LinkCrypto.open(key, c, data))
                rx = c
                requireNotNull(LinkCodec.readBatch(plain))
            }
        }.getOrNull()
    }

    private class Phone(val id: Long) {
        val seen = SeenBatches()
        val got = ArrayList<Pair<Long, Int>>()
        val links = HashMap<Phone, Wire>()
        var restarts = 0
        val box = LinkOutbox(id)
        fun hear(b: LinkCodec.Batch): Boolean {
            if (b.origin == id || !seen.first(b.origin, b.seq)) return false
            got += b.origin to b.seq
            return true
        }
    }

    private fun wire() = Wire(LinkCrypto.sessionKey(gk, LinkCrypto.random(16), LinkCrypto.random(16), true))

    private fun send(from: Phone, to: Phone, b: LinkCodec.Batch, rnd: Random, bad: Double) {
        val w = to.links.getOrPut(from) { wire() }
        val pieces = w.pieces(b, 20 + rnd.nextInt(200)).toMutableList()
        if (rnd.nextDouble() < bad) when (rnd.nextInt(3)) {
            0 -> pieces.removeAt(rnd.nextInt(pieces.size))
            1 -> { val i = rnd.nextInt(pieces.size); pieces.add(i, pieces[i]) }
            else -> pieces.shuffle(rnd)
        }
        for (p in pieces) {
            val got = w.take(p)
            if (got == null) { to.links.remove(from); to.restarts++; return } // closed: both start a new session
            for (g in got) if (to.hear(g) && g.hops < LinkCodec.MAX_HOPS)
                for (next in to.links.keys.toList().filter { it !== from && it.id != g.origin }) send(to, next, g.relayed(), rnd, 0.0)
        }
    }

    private fun batch(p: Phone, i: Int): LinkCodec.Batch {
        p.box.add(LinkCodec.Sighting(LinkCodec.KIND_PHONE, Advert("AA:00:00:00:%02X:%02X".format(p.id, i and 0xFF), Advert.Source.BLE, -60, timestamp = i * 5_000L)))
        return p.box.drain(i * 5_000L, Double.NaN, Double.NaN)!!
    }

    @Test
    fun badLinksNeverGiveAWrongOrDoubleBatchAndRecover() {
        val rnd = Random(7)
        val a = Phone(1); val b = Phone(2)
        val sent = (1..400).map { i -> batch(a, i).also { send(a, b, it, rnd, 0.2) } }
        assertEquals(b.got.size, b.got.toSet().size)
        assertTrue(sent.map { it.origin to it.seq }.containsAll(b.got))
        assertTrue("links closed: ${b.restarts}", b.restarts > 10)
        assertTrue("got ${b.got.size}", b.got.size > 250)
        val last = batch(a, 401)
        repeat(3) { send(a, b, last, rnd, 0.0) } // whatever state it was left in, it comes back
        assertTrue((last.origin to last.seq) in b.got)
    }

    @Test
    fun threePhonesShowEachBatchOnceWithoutLoops() {
        val rnd = Random(3)
        val all = listOf(Phone(1), Phone(2), Phone(3))
        for (x in all) for (y in all) if (x !== y) x.links[y] = wire()
        for (i in 1..50) for (x in all) { val b = batch(x, i); for (y in all) if (x !== y) send(x, y, b, rnd, 0.0) }
        for (x in all) { assertEquals(100, x.got.size); assertEquals(100, x.got.toSet().size) }
    }

    @Test
    fun aRestartedPhoneIsHeardThoughItsClockWentBack() {
        val seen = SeenBatches()
        val before = LinkOutbox(1); val after = LinkOutbox(1)
        fun next(box: LinkOutbox, i: Int): LinkCodec.Batch {
            box.add(LinkCodec.Sighting(0, Advert("AA:00:00:00:00:01", Advert.Source.BLE, -60, timestamp = i * 5_000L)))
            return box.drain(i * 5_000L, 0.0, 0.0)!!
        }
        for (i in 1..100) assertTrue(seen.first(1, next(before, i).seq))
        for (i in 1..100) assertTrue(seen.first(1, next(after, i).seq))
    }

    @Test
    fun aPlaceReportCountsOnceOverSeveralWays() {
        val once = PlaceOnce()
        val note = MeshCodec.PlaceNote(MeshCodec.PLACE_GONE, "AA:00:00:00:00:01", -60, 3, null)
        val same = MeshCodec.PlaceNote(MeshCodec.PLACE_GONE, "AA:00:00:00:00:01", -60, 3, null)
        assertTrue(once.first(1, note, PhoneLink.Path.BLUETOOTH, 0))
        assertFalse(once.first(1, same, PhoneLink.Path.MESH, 60_000))
        assertFalse(once.first(1, same, PhoneLink.Path.NET, 5_000))
        assertTrue(once.first(1, same, PhoneLink.Path.BLUETOOTH, 120_000)) // it happened again
        assertTrue(once.first(2, same, PhoneLink.Path.MESH, 120_000)) // another Sentinel
        assertTrue(once.first(1, same, PhoneLink.Path.MESH, 120_000 + PlaceOutbox.KEEP_MS + 1))
    }

    @Test
    fun randomBytesNeverCrashADecoder() {
        val rnd = Random(1)
        val key = MeshCodec.messageKey(gk)
        val good = MeshCodec.seal(key, 5, 6, 1_000_000_000L, 1.0, 2.0, "x", emptyList())
        val batch = LinkCodec.batch(batch(Phone(4), 1))
        repeat(20_000) {
            val b = ByteArray(rnd.nextInt(120)).also(rnd::nextBytes)
            assertNull(MeshCodec.open(key, b))
            // These throw an ordinary exception at worst: PhoneLink closes the link on one.
            for (f in listOf<(ByteArray) -> Any?>(LinkCodec::readPairHello, LinkCodec::readMember, LinkCodec::readGroup, LinkCodec::readHello,
                LinkCodec::readSealed, LinkCodec::readInfo, { MqttCodec.read(DataInputStream(ByteArrayInputStream(it))).let(MqttCodec::payload) },
                { LinkFrames.Reassembler(LinkFrames.MAX_STRANGER_FRAME).feed(it) }, { LinkHardware.read(ByteBuffer.wrap(it)) }, { MeshProto.readFromRadio(it) }))
                runCatching { f(b) }.onFailure { e -> if (e !is Exception) throw e }
            LinkCodec.readBatch(byteArrayOf(LinkCodec.BATCH.toByte()) + b)
            LinkCodec.readBatch(batch.copyOf().also { x -> x[1 + rnd.nextInt(x.size - 1)] = rnd.nextInt().toByte() })
            assertNull(MeshCodec.open(key, good.copyOf().also { x -> val i = rnd.nextInt(x.size); x[i] = (x[i].toInt() xor 1).toByte() }))
        }
    }

    @Test
    fun aFewBytesCantUnpackToHundredsOfMegabytes() {
        val bomb = ByteArrayOutputStream().also { o -> DeflaterOutputStream(o).use { d -> d.write(ByteArray(37)); d.write(byteArrayOf(-1, -1)); repeat(200) { d.write(ByteArray(1 shl 20) { 1 }) } } }.toByteArray()
        assertNull(LinkCodec.readBatch(byteArrayOf(LinkCodec.BATCH.toByte()) + bomb))
    }

    @Test
    fun aStrangerCantMakeThePhoneHoldBigMessages() {
        val r = LinkFrames.Reassembler(LinkFrames.MAX_STRANGER_FRAME)
        assertTrue(runCatching { r.feed(ByteBuffer.allocate(4).putInt(500_000).array()) }.isFailure)
        val kp = LinkCrypto.ecKeyPair()
        val hello = LinkFrames.frame(LinkCodec.pairHello(LinkCodec.PAIR_HELLO, LinkCrypto.publicBytes(kp), LinkCrypto.random(16)))
        assertEquals(1, LinkFrames.chunks(hello, 20).flatMap { LinkFrames.Reassembler(LinkFrames.MAX_STRANGER_FRAME).let { _ -> r2.feed(it) } }.size)
        // A long message in the smallest pieces: linear, not a copy of all of it for each piece.
        val t = System.nanoTime()
        val big = LinkFrames.chunks(LinkFrames.frame(ByteArray(500_000)), 20).flatMap { r3.feed(it) }
        println("REASSEMBLE 500 KB in 20-byte pieces: ${(System.nanoTime() - t) / 1_000_000} ms")
        assertEquals(500_000, big.single().size)
    }
    private val r2 = LinkFrames.Reassembler(LinkFrames.MAX_STRANGER_FRAME)
    private val r3 = LinkFrames.Reassembler()

    @Test
    fun aRefusedSubscriptionIsSeen() {
        assertTrue(MqttCodec.refused(MqttCodec.Packet(MqttCodec.SUBACK, 0, byteArrayOf(0, 1, 0x80.toByte()))))
        assertFalse(MqttCodec.refused(MqttCodec.Packet(MqttCodec.SUBACK, 0, byteArrayOf(0, 1, 0))))
    }

    @Test
    fun releasedWireFormatStillReadsAndIsStillWritten() {
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun bytes(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val nonce = ByteArray(16) { (it + 1).toByte() }
        val adv = Advert("AA:BB:CC:01:02:03", Advert.Source.BLE, -61, name = "Cam", manufacturerData = mapOf(0x034D to byteArrayOf(1, 2)), timestamp = 999_000L)
        val batch = LinkCodec.batch(LinkCodec.Batch(42, 7, 1, 1_000_000L, 1.5, 2.5, listOf(LinkCodec.Sighting(1, adv)), emptyList()))
        val session = LinkCrypto.sessionKey(gk, nonce, nonce, true)
        val now = listOf(
            hex(LinkFrames.frame(LinkCodec.hello(LinkCodec.HELLO, nonce, LinkCrypto.proof(gk, "c", nonce)))),
            hex(LinkCodec.sealed(3, LinkCrypto.seal(session, 3, LinkCodec.info(LinkCodec.Member(5, "Phone"), listOf(LinkCodec.Member(9, "Tab")))))),
            hex(MeshCodec.seal(MeshCodec.messageKey(gk), 42, 7, 1_000_000_000L, 1.5, 2.5, "Phone", listOf(MeshCodec.Device("AA:BB:CC:01:02:03", Advert.Source.WIFI, -61, 4, "Cam", emptyList())))),
            hex(LinkCrypto.groupTag(gk, 10) + LinkCrypto.nodeTag(gk, 10, 5)))
        assertEquals(SAMPLES, now)
        val info = LinkCrypto.open(session, 3, LinkCodec.readSealed(bytes(SAMPLES[1])).second)!!
        assertEquals("Phone", LinkCodec.readInfo(info).first.name)
        assertEquals("AA:BB:CC:01:02:03", MeshCodec.open(MeshCodec.messageKey(gk), bytes(SAMPLES[2]))!!.devices.single().mac)
        for (bytes in listOf(bytes(BATCH_SAMPLE), batch)) {
            val a = LinkCodec.readBatch(bytes)!!.sightings.single().advert
            assertEquals("AA:BB:CC:01:02:03", a.mac); assertEquals("Cam", a.name); assertEquals(999_000L, a.timestamp)
            assertArrayEquals(byteArrayOf(1, 2), a.manufacturerData[0x034D])
        }
    }

    private companion object {
        // Made by the encoders of 2.55.0 (hello, sealed info, mesh packet, advert tags): released phones send and expect these.
        val SAMPLES = listOf(
            "000000250a00100102030405060708090a0b0c0d0e0f1000105b6a6c4bed9046c8b0dd07e2c2bcd91b",
            "0c000000000000000337ff195cb00715c14691817b8006495b85f9fa6402004d2d4ea81d8a8e99ef332dedfa61c5b43fdb40f129456f3d3d",
            "5201b974f53a000000000000002a00000007da8a536f488890dcceaae980da4b1bff4af14b91643a13d9df40584fb6a6b82c1fa12610f484f311e1b6a7a6f836fec1",
            "d742edb28c88c161")
        const val BATCH_SAMPLE =
            "157801636000032d20c9ce0866f23b39d8ff80883ab040680646c655bbcf30323133fc3fccc0c0fc829181d93931978191d99781899109a2860b4a43780089e8089c"
    }
}
