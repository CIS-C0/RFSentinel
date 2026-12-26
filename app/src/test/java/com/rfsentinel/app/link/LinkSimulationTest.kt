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

    /** The same keys at every run: a cut stream can read as a long frame, how often depends on the encrypted bytes. */
    private val keys = Random(11)
    private fun wire() = Wire(LinkCrypto.sessionKey(gk, ByteArray(16).also(keys::nextBytes), ByteArray(16).also(keys::nextBytes), true))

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

    // ---------------------------------------------------------------- two phones, [LinkPolicy], and a radio that fails

    /** One phone's end of a connection. [far]: the other phone's end; a phone isn't always told that it's gone. */
    private class End(val opened: Boolean, val address: String, var lastRx: Long) {
        var ready = false
        var closed = false
        var far: End? = null
    }

    private class SimPhone(val id: Long) {
        var policy = LinkPolicy()
        val ends = ArrayList<End>()
        var address = "$id/0"
        var on = true
        var hears = 0.25
        var advertAt = -10_000L
        val seen = SeenBatches()
        val got = HashSet<Int>()
        var repeated = 0
        var seq = 0
        val backlog = LinkBacklog()
    }

    /** Both phones send a batch a second; PhoneLink's rules, in 250 ms steps of made-up time. */
    private class Air(seed: Int, val refuse: Double) {
        val rnd = Random(seed.toLong())
        val a = SimPhone(1); val b = SimPhone(2)
        var now = 0L
        var inRange = true
        val later = ArrayList<Pair<Long, () -> Unit>>()
        fun other(p: SimPhone) = if (p === a) b else a
        fun at(ms: Long, block: () -> Unit) { later += now + ms to block }

        fun drop(p: SimPhone, e: End, tellAfter: Long?) {
            if (e.closed) return
            e.closed = true; p.ends -= e
            if (e.ready) p.backlog.dropped(other(p).id, e.lastRx)
            val far = e.far ?: return
            if (tellAfter != null) at(tellAfter) { drop(other(p), far, null) }
        }

        fun advert(p: SimPhone) {
            val o = other(p)
            if (now - p.advertAt < 5_000) return
            p.advertAt = now
            p.ends.filter { it.ready && LinkPolicy.stale(it.lastRx, now) }.forEach { drop(p, it, 500) }
            if (p.ends.any { it.ready || it.address == o.address }) return
            if (!p.policy.connect(p.id, o.id, o.address, now)) return
            val e = End(true, o.address, now)
            p.ends += e
            if (rnd.nextDouble() < refuse) { at(1_000) { drop(p, e, null) }; return } // GATT 133
            at(1_500L + rnd.nextInt(1_500)) {
                if (e.closed) return@at
                if (!inRange || !o.on) { at(22_000) { drop(p, e, null) }; return@at }
                val f = End(false, p.address, now).also { it.far = e; e.far = it }
                o.ends += f
                ready(p, e); if (!f.closed) ready(o, f)
            }
        }

        fun ready(p: SimPhone, e: End) {
            e.ready = true; e.lastRx = now
            for (x in p.ends.filter { it !== e && it.ready }) {
                val stays = LinkPolicy.newStays(p.id, other(p).id, e.opened, x.opened, x.lastRx, now)
                // Only the phone that opened a connection ends it for the other one too.
                val loser = if (stays) x else e
                drop(p, loser, if (loser.opened) 500 else null)
                if (!stays) break
            }
            p.ends.first { it.ready }.let { p.policy.linked(other(p).id, it.address, it.opened) }
            if (!e.closed) p.backlog.missed(other(p).id, now).forEach { deliver(p, e, it) }
        }

        fun carries(e: End) = inRange && e.far?.closed == false
        fun linked() = a.ends.any { it.ready && carries(it) && it.far!!.ready }

        fun batch(p: SimPhone) {
            val radio = LinkCodec.Radio(1, 1, "", 0, 0, "", 0, null, false, false, now)
            val entry = p.backlog.add(LinkCodec.Batch(p.id, ++p.seq, 0, now, 0.0, 0.0, emptyList(), listOf(radio)), null, now)
            for (e in p.ends.filter { it.ready }) deliver(p, e, entry)
        }

        fun deliver(p: SimPhone, e: End, entry: LinkBacklog.Entry) {
            if (!carries(e)) return
            val o = other(p)
            entry.taken[o.id] = now
            e.far!!.lastRx = now
            // Not written and read back: hundreds of thousands of batches took minutes, and the codec has its own tests.
            val b = entry.batch!!
            if (o.seen.first(b.origin, b.seq)) o.got += b.seq else o.repeated++
        }

        fun step() {
            now += 250
            later.filter { it.first <= now }.also { later.removeAll(it) }.forEach { it.second() }
            for (p in listOf(a, b)) {
                if (!p.on) continue
                p.ends.filter { it.ready && now - it.lastRx > 60_000 }.forEach { drop(p, it, 500) }
                if (inRange && other(p).on && rnd.nextDouble() < p.hears) advert(p)
                if (now % 1_000 == 0L) batch(p)
            }
        }

        fun run(ms: Long) { val end = now + ms; while (now < end) step() }

        /** Its Bluetooth or the whole phone goes: its links are gone, the other finds out after [tellAfter] or not at all. */
        fun gone(p: SimPhone, tellAfter: Long?) {
            p.on = false
            p.ends.toList().forEach { drop(p, it, tellAfter) }
            p.policy = LinkPolicy()
            p.address += "+"
        }

        /** Milliseconds until both are linked again, then how many batches after [sent] the other phone never got. */
        fun measure(sent: Pair<Int, Int>): Pair<Long, Int> {
            val from = now
            while (!linked() && now - from < 300_000) step()
            val took = now - from
            run(30_000)
            a.on = true; b.on = true
            return took to (sent.first + 1..a.seq).count { it !in b.got } + (sent.second + 1..b.seq).count { it !in a.got }
        }
    }

    private class Outcome(val median: Long, val p95: Long, val lost: Int, val repeated: Int)

    private fun simulate(name: String, refuse: Double = 0.0, setUp: Air.() -> Unit = {}, event: Air.() -> Unit): Outcome {
        var repeated = 0
        val runs = (1..300).map { seed ->
            Air(seed, refuse).run {
                setUp()
                while (!linked() && now < 300_000) step()
                run(40_000L + rnd.nextInt(20_000))
                val from = a.seq to b.seq; a.repeated = 0; b.repeated = 0
                event()
                measure(from).also { repeated += a.repeated + b.repeated }
            }
        }
        val t = runs.map { it.first }.sorted()
        return Outcome(t[150], t[285], runs.map { it.second }.sorted()[150], repeated).also {
            println("LINK SIM $name: linked again after ${it.median / 1000.0} s (95%: ${it.p95 / 1000.0} s), batches lost ${it.lost} (median), sent twice ${it.repeated}") }
    }

    @Test
    fun aPhoneThatRestartedIsLinkedAgainThoughTheOtherWasntTold() {
        val low = simulate("the lower id restarts, the other isn't told") { gone(a, null); run(8_000); a.on = true }
        val high = simulate("the higher id restarts, the other isn't told") { gone(b, null); run(8_000); b.on = true }
        assertTrue(low.p95 <= 35_000); assertTrue(high.p95 <= 35_000)
    }

    @Test
    fun bluetoothOffAndOnAndOutOfRangeAndBack() {
        val off = simulate("Bluetooth off 8 s") { gone(b, 5_000); run(8_000); b.on = true }
        val range = simulate("out of range 20 s") { inRange = false
            (a.ends + b.ends).forEach { e -> at(5_000) { drop(if (e in a.ends) a else b, e, null) } }; run(20_000); inRange = true }
        assertTrue(off.p95 <= 15_000); assertTrue(range.p95 <= 15_000)
    }

    @Test
    fun refusedConnectionsAreTriedAgainSoon() {
        val r = simulate("4 connections in 10 refused (GATT 133)", refuse = 0.4) { gone(b, 5_000); run(8_000); b.on = true }
        assertTrue(r.p95 <= 45_000)
    }

    @Test
    fun aPhoneTheOtherNeverHearsConnectsBackAtOnce() {
        // The lower id should connect, but can't hear the other (its scan is off, or the other can't advertise).
        val r = simulate("the lower id hears nothing", setUp = { a.hears = 0.0 }) { inRange = false
            (a.ends + b.ends).forEach { e -> at(5_000) { drop(if (e in a.ends) a else b, e, null) } }; run(20_000); inRange = true }
        assertTrue(r.p95 <= 15_000)
    }

    @Test
    fun connectingToEachOtherAtOnceLeavesOneLink() {
        repeat(300) { seed ->
            Air(seed, 0.0).run {
                a.hears = 1.0; b.hears = 1.0
                a.policy.linked(2, "", true); b.policy.linked(1, "", true)
                run(60_000)
                assertTrue(linked()); assertEquals(1, a.ends.size); assertEquals(1, b.ends.size)
            }
        }
    }

    @Test
    fun batchesHeardWhileTheLinkWasDownStillArrive() {
        val r = simulate("batches over a 20 s gap") { inRange = false
            (a.ends + b.ends).forEach { e -> at(5_000) { drop(if (e in a.ends) a else b, e, null) } }; run(20_000); inRange = true }
        assertEquals(0, r.lost)
    }

    @Test
    fun theBacklogKeepsAgesAndTheLastOfEachDevice() {
        val log = LinkBacklog()
        fun batch(seq: Int, time: Long) = LinkCodec.Batch(1, seq, 0, time, 0.0, 0.0,
            listOf(LinkCodec.Sighting(0, Advert("AA:00:00:00:00:01", Advert.Source.BLE, -60 - seq, timestamp = time - 500))), emptyList())
        log.add(batch(1, 1_000_000), null, 1_000)
        log.add(null, byteArrayOf(LinkCodec.HARDWARE.toByte(), 9), 1_500)
        val last = log.add(batch(2, 1_001_000), null, 2_000)
        val missed = log.missed(5, 12_000)
        assertEquals(2, missed.size)
        assertArrayEquals(byteArrayOf(LinkCodec.HARDWARE.toByte(), 9), missed[0].bytes)
        val b = LinkCodec.readBatch(missed[1].bytes)!!
        assertEquals(2, b.seq)
        assertEquals(10_500L, b.time - b.sightings.single().advert.timestamp) // half a second old, then ten waiting
        // Taken, then the link drops: only what went out after the other phone was last heard goes again.
        last.taken[5] = 12_000
        assertEquals(1, log.missed(5, 12_000).count { it.batch?.seq == 1 })
        log.dropped(5, 12_500); assertTrue(log.missed(5, 12_000).none { it.batch?.seq == 2 })
        log.dropped(5, 11_000); assertTrue(log.missed(5, 12_000).any { it.batch?.seq == 2 })
        assertTrue(log.missed(5, 2_001 + LinkBacklog.KEEP_MS).isEmpty())
    }

    @Test
    fun aSentinelWithAWrongClockIsRecognised() {
        val now = 1_700_000_000_000L
        val slots = LinkCrypto.groupSlots(gk, LinkCrypto.slot(now))
        fun off(ms: Long) = slots[ByteBuffer.wrap(LinkCrypto.groupTag(gk, LinkCrypto.slot(now + ms))).int]?.minus(LinkCrypto.slot(now))
        assertEquals(0L, off(0)); assertEquals(12L, off(3 * 3_600_000L)); assertEquals(-4L, off(-3_600_000L))
        assertNull(off(48 * 3_600_000L))
        assertNull(slots[ByteBuffer.wrap(LinkCrypto.groupTag(ByteArray(32), LinkCrypto.slot(now))).int]) // another group
    }

    @Test
    fun aClockSetBackDoesntSilenceAnything() {
        val hour = 3_600_000L
        val t = 10 * hour
        fun adv(at: Long) = Advert("AA:00:00:00:00:01", Advert.Source.BLE, -60, timestamp = at)
        val box = LinkOutbox(1)
        box.add(LinkCodec.Sighting(0, adv(t))); box.drain(t, 0.0, 0.0)
        box.add(LinkCodec.Sighting(0, adv(t - hour)))
        assertEquals("Bluetooth", 1, box.drain(t - hour, 0.0, 0.0)?.sightings?.size)

        val hit = com.rfsentinel.app.detect.Hit(com.rfsentinel.app.detect.Category.CUSTOM, "Mine", 90, "", "")
        val mesh = MeshOutbox()
        mesh.add(adv(t), listOf(hit), t); assertEquals(1, mesh.take(t, 200).size)
        mesh.add(adv(t - hour), listOf(hit), t - hour)
        assertEquals("mesh", 1, mesh.take(t - hour, 200).size)

        val items = listOf(LinkHardware.Item(LinkHardware.Kind.SDR, com.rfsentinel.app.ui.StatusPanel.State.LIVE, null))
        val beat = LinkHardware.Beat(1_000, 60_000)
        beat.sent(items, t)
        assertTrue("hardware out", beat.due(items, t - hour))
        LinkHardware.remote.remove(77)
        LinkHardware.received(77, t, items, t)
        LinkHardware.received(77, t - 60_000, emptyList(), t) // late, by another way
        assertEquals(1, LinkHardware.of(77, t).size)
        LinkHardware.received(77, t - hour, emptyList(), t + 1)
        assertEquals("hardware in", 0, LinkHardware.of(77, t + 1).size)
    }

    @Test
    fun aSharedWatchlistCantUnpackToHundredsOfMegabytes() {
        val secret = WatchlistShare.newSecret()
        assertNull(WatchlistShare.open(secret, WatchlistShare.seal(secret, "x".repeat(40_000_000), 1)))
        assertEquals("[]", WatchlistShare.open(secret, WatchlistShare.seal(secret, "[]", 1))!!.json)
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
