package com.rfsentinel.app.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Push to talk: cutting a clip, sealing it, and putting it back together from whatever arrives. */
class TalkTest {
    private val key = MeshCodec.messageKey(ByteArray(32) { 7 })
    private val now = 1_800_000_000_000L

    /** [n] frames as an AMR-WB encoder gives them: header byte 0x14 (mode 2, good frame), then noise. */
    private fun amr(n: Int, seed: Int = 1) = ByteArray(n * TalkCodec.FRAME).also { b ->
        Random(seed).nextBytes(b)
        for (i in b.indices step TalkCodec.FRAME) b[i] = 0x14
    }
    private fun parts(frames: Int, clip: Int = 1, origin: Long = 5) = TalkCodec.parts(amr(frames, clip))!!.let { l ->
        l.mapIndexed { i, p -> TalkPart(origin, i, now, clip, i, l.size, p) }
    }

    // ---- packing

    @Test
    fun aClipIsCutAndTenSecondsIsTheMost() {
        assertEquals(listOf(825, 825, 330), TalkCodec.parts(amr(60))!!.map { it.size })
        assertEquals(20, TalkCodec.parts(amr(5_000))!!.size)
        assertEquals(10_000, TalkCodec.MAX_MS)
    }

    @Test
    fun whatIsntTheCodecsFramesIsRefused() {
        assertNull(TalkCodec.parts(ByteArray(0)))
        assertNull(TalkCodec.parts(amr(3).copyOf(80)))
        assertNull(TalkCodec.parts(amr(3).also { it[33] = 0x24 })) // another rate in the second frame
        assertNull(TalkCodec.parts("#!AMR-WB\n".toByteArray() + amr(3)))
    }

    @Test
    fun missingPartsAreSilence() {
        val a = amr(25); val c = amr(5)
        val pcm = ByteArray(30 * TalkCodec.PCM_FRAME) { 1 }
        val out = TalkCodec.withGaps(pcm, listOf(a, null, c, null))
        assertEquals(55 * TalkCodec.PCM_FRAME, out.size)
        assertEquals(pcm.size, out.count { it.toInt() == 1 })
        assertTrue((25 * TalkCodec.PCM_FRAME until 50 * TalkCodec.PCM_FRAME).all { out[it].toInt() == 0 })
        // A decoder that gave less, or nothing, doesn't break it.
        assertEquals(0, TalkCodec.withGaps(ByteArray(0), listOf(a)).size)
    }

    // ---- sealing

    @Test
    fun aSealedPartComesBackTheSame() {
        val p = TalkPart(0x1122334455667788, 99, now, -5, 19, 20, amr(25))
        val sealed = MeshCodec.sealVoice(key, p)
        assertEquals(MeshCodec.MAX_VOICE, sealed.size)
        assertTrue(MeshCodec.isVoice(sealed))
        val r = MeshCodec.openVoice(key, sealed)!!
        assertEquals(listOf<Any>(p.origin, p.counter, p.time, p.clip, p.index, p.count), listOf<Any>(r.origin, r.counter, r.time, r.clip, r.index, r.count))
        assertArrayEquals(p.frames, r.frames)
    }

    @Test
    fun aChangedOrForeignPartIsRefused() {
        val sealed = MeshCodec.sealVoice(key, parts(25).single())
        assertNull(MeshCodec.openVoice(MeshCodec.messageKey(ByteArray(32) { 8 }), sealed))
        for (i in sealed.indices) assertNull("byte $i", MeshCodec.openVoice(key, sealed.copyOf().also { it[i] = (it[i] + 1).toByte() }))
        for (n in 0 until sealed.size) assertNull(MeshCodec.openVoice(key, sealed.copyOf(n)))
        assertFalse(MeshCodec.isVoice(ByteArray(100_000)))
    }

    @Test
    fun everyPartHasItsOwnNonce() {
        // The nonce is origin and counter, bytes 6 to 18 of the header; PushToTalk takes a new counter for each part.
        val nonces = parts(500).map { MeshCodec.sealVoice(key, it).copyOfRange(6, 18).toList() }
        assertEquals(20, nonces.toSet().size)
    }

    // ---- older versions

    @Test
    fun olderVersionsDropVoiceWithoutHarm() {
        val sealed = MeshCodec.sealVoice(key, parts(25).single())
        // Their one parser for packets ends at the versions it knows; it's also what the relay's readable JSON is made with.
        assertNull(MeshCodec.open(key, sealed))
        // Before that, PhoneLink.meshIn drops what is longer than a LoRa packet; a short last part gets to open().
        assertTrue(sealed.size > MeshProto.MAX_PAYLOAD)
        assertNull(MeshCodec.open(key, MeshCodec.sealVoice(key, parts(1).single())))
        // The relay's packets are far from the size its reader ends the connection at.
        assertTrue(MqttCodec.publish("t", sealed).size < 2_000)
    }

    @Test
    fun aVoicePacketCantPassAsAnotherKind() {
        // The version is part of what is sealed: a voice packet with its version changed doesn't open as anything.
        val sealed = MeshCodec.sealVoice(key, parts(25).single())
        for (v in 0..20) assertNull(MeshCodec.open(key, sealed.copyOf().also { it[1] = v.toByte() }))
    }

    // ---- putting together

    @Test
    fun outOfOrderAndRepeatedPartsMakeOneClip() {
        val all = parts(230)
        val inbox = TalkInbox()
        val order = (all + all.take(9)).shuffled(Random(3))
        val clips = order.mapNotNull { inbox.add(it, 0) }
        assertEquals(1, clips.size)
        assertTrue(clips[0].complete)
        assertEquals(4_600, clips[0].ms)
        assertArrayEquals(amr(230), clips[0].frames())
        // Late repeats don't start it again.
        assertEquals(0, inbox.waiting)
        all.forEach { assertNull(inbox.add(it, 1)) }
        assertEquals(0, inbox.waiting)
    }

    @Test
    fun aLostPartIsWaitedForThenTheRestIsPlayed() {
        val inbox = TalkInbox()
        parts(100).filter { it.index != 1 }.forEach { assertNull(inbox.add(it, 1_000)) }
        assertTrue(inbox.late(1_000 + TalkInbox.WAIT_MS - 1).isEmpty())
        val (clip, enough) = inbox.late(1_000 + TalkInbox.WAIT_MS).single()
        assertTrue(enough); assertFalse(clip.complete)
        assertNull(clip.parts[1]); assertEquals(2_000, clip.ms)
        assertTrue(inbox.late(99_000).isEmpty())
        assertNull(inbox.add(parts(100)[1], 99_000)) // too late
        assertEquals(0, inbox.waiting)
    }

    @Test
    fun tooLittleOfAClipIsDropped() {
        val inbox = TalkInbox()
        inbox.add(parts(500)[3], 0)
        assertFalse(inbox.late(TalkInbox.WAIT_MS).single().second)
    }

    @Test
    fun hostileSizesAreRefused() {
        val inbox = TalkInbox()
        val whole = amr(25)
        fun part(index: Int, count: Int, frames: ByteArray = whole, clip: Int = 1) = TalkPart(5, 0, now, clip, index, count, frames)
        for (p in listOf(part(0, 0), part(0, -1), part(0, 21), part(0, 127), part(-1, 3), part(3, 3), part(0, 3, amr(26)),
            part(0, 3, amr(5)), part(0, 1, ByteArray(0)), part(0, 1, ByteArray(825)))) assertNull(inbox.add(p, 0))
        assertEquals(0, inbox.waiting)
        // Another count for a clip already open: ignored, the clip still ends well.
        inbox.add(part(0, 2), 0)
        assertNull(inbox.add(part(1, 3), 0))
        assertNotNull(inbox.add(part(1, 2), 0))
    }

    @Test
    fun aFloodOfClipsStaysBounded() {
        val inbox = TalkInbox()
        for (i in 1..10_000) inbox.add(TalkPart(i.toLong(), 0, now, i, 0, 20, amr(25)), i.toLong())
        assertEquals(TalkInbox.MAX_OPEN, inbox.waiting)
        assertEquals(TalkInbox.MAX_OPEN, inbox.late(1_000_000).size)
    }

    @Test
    fun twoPhonesTalkingAtOnceDontMix() {
        val inbox = TalkInbox()
        val a = parts(60, clip = 1, origin = 5); val b = parts(60, clip = 1, origin = 6)
        val clips = a.zip(b).flatMap { listOf(it.first, it.second) }.mapNotNull { inbox.add(it, 0) }
        assertEquals(listOf(5L, 6L), clips.map { it.origin })
    }

    // ---- over the mesh

    private fun meshVoice(ms: Int) = ByteArray(ms / MeshVoice.FRAME_MS * MeshVoice.FRAME).also { Random(4).nextBytes(it) }
    private fun meshParts(ms: Int, clip: Int = 1) = TalkCodec.meshParts(meshVoice(ms)).let { l -> l.mapIndexed { i, p -> TalkPart(5, 100 + i, now, clip, i, l.size, p, mesh = true) } }

    @Test
    fun fiveSecondsAreFivePacketsThatFitLoRa() {
        val all = meshParts(9_000)
        assertEquals(5, all.size)
        val inbox = TalkInbox()
        val clip = all.mapNotNull { p ->
            val sealed = MeshCodec.sealVoice(key, p)
            assertTrue("${sealed.size}", sealed.size <= MeshProto.MAX_PAYLOAD && MeshCodec.isVoice(sealed))
            assertNull(MeshCodec.open(key, sealed))
            inbox.add(MeshCodec.openVoice(key, sealed)!!, 0)
        }.single()
        assertTrue(clip.mesh); assertEquals(5_000, clip.ms)
        assertArrayEquals(meshVoice(9_000).copyOf(clip.frames().size), clip.frames())
        assertEquals(clip.ms * 32, MeshVoice.decode(clip.frames()).size)
    }

    @Test
    fun aClipComingBothWaysIsHeardOnce() {
        val inbox = TalkInbox()
        // A mesh packet first, then all of Bluetooth's, then the mesh's rest: one clip, the better one.
        assertNull(inbox.add(meshParts(3_000)[0], 0))
        val got = (parts(150) + meshParts(3_000)).mapNotNull { inbox.add(it, 0) }
        assertEquals(1, got.size); assertFalse(got[0].mesh)
        assertEquals(0, inbox.waiting); assertTrue(inbox.late(1_000_000).isEmpty())
    }

    @Test
    fun aMeshClipIsWaitedForLonger() {
        val inbox = TalkInbox()
        meshParts(4_000).drop(1).forEach { inbox.add(it, 0) }
        assertTrue(inbox.late(TalkInbox.WAIT_MS).isEmpty())
        val (clip, enough) = inbox.late(TalkInbox.MESH_WAIT_MS).single()
        assertTrue(enough); assertEquals(4_000, clip.ms)
        assertEquals(4_000 * 32, TalkCodec.withGaps(MeshVoice.decode(clip.frames()), clip.parts, true).size)
    }
}
