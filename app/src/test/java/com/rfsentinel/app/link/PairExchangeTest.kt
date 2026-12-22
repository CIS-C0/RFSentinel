package com.rfsentinel.app.link

import android.app.Application
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.util.Random

/** Linking two phones: new and old versions, and a phone in the middle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class PairExchangeTest {
    /** A phone of a released version (up to 2.56): key and number at once, extra bytes in a hello ignored. */
    private class OldPhone(val host: Boolean) {
        val kp = LinkCrypto.ecKeyPair()
        val pub = LinkCrypto.publicBytes(kp)
        val nonce = LinkCrypto.random(16)
        var code: String? = null
        fun hello() = LinkCodec.pairHello(LinkCodec.PAIR_HELLO, pub, nonce)
        fun take(m: ByteArray): ByteArray? {
            val t = LinkCodec.readPairHello(m)
            val s = LinkCrypto.ecdh(kp, LinkCrypto.publicFrom(t.pub))
            code = if (host) LinkCrypto.code(s, t.pub, pub, t.nonce, nonce) else LinkCrypto.code(s, pub, t.pub, nonce, t.nonce)
            return if (host) LinkCodec.pairHello(LinkCodec.PAIR_REPLY, pub, nonce) else null
        }
    }

    private fun run(j: PairExchange, h: PairExchange) {
        var m: ByteArray? = j.hello()
        var toHost = true
        while (m != null) { m = (if (toHost) h else j).take(m); toHost = !toHost }
    }

    private fun fails(block: () -> Unit) = assertTrue(runCatching(block).exceptionOrNull() is Exception)

    @Test
    fun twoNewPhonesAgreeWithoutAWarning() {
        val j = PairExchange(false); val h = PairExchange(true)
        run(j, h)
        assertTrue(j.code!!.matches(Regex("\\d{6}")))
        assertEquals(j.code, h.code)
        assertFalse(j.old || h.old)
        assertArrayEquals(j.toPeer, h.fromPeer); assertArrayEquals(h.toPeer, j.fromPeer)
        assertFalse(j.toPeer!!.contentEquals(j.fromPeer))
    }

    @Test
    fun anOlderPhoneStillLinksAndTheNewOneSaysSo() {
        val oldHost = OldPhone(true); val j = PairExchange(false)
        assertNull(j.take(oldHost.take(j.hello())!!))
        assertEquals(oldHost.code, j.code); assertTrue(j.old)
        val oldJoiner = OldPhone(false); val h = PairExchange(true)
        oldJoiner.take(h.take(oldJoiner.hello())!!)
        assertEquals(oldJoiner.code, h.code); assertTrue(h.old)
    }

    /** The flaw: the joiner's code is matched to the host's by trying numbers (4 digits here; all 6 take 100 times longer). */
    @Test
    fun inTheOldWayAPhoneInTheMiddleMatchesTheCodes() {
        val joiner = OldPhone(false); val host = OldPhone(true)
        val mid = LinkCrypto.ecKeyPair(); val midPub = LinkCrypto.publicBytes(mid)
        host.take(LinkCodec.pairHello(LinkCodec.PAIR_HELLO, midPub, LinkCrypto.random(16)))
        val s = LinkCrypto.ecdh(mid, LinkCrypto.publicFrom(joiner.pub))
        val n = generateSequence { LinkCrypto.random(16) }.first {
            LinkCrypto.code(s, joiner.pub, midPub, joiner.nonce, it).take(4) == host.code!!.take(4) }
        joiner.take(LinkCodec.pairHello(LinkCodec.PAIR_REPLY, midPub, n))
        assertEquals(host.code!!.take(4), joiner.code!!.take(4))
    }

    @Test
    fun inTheNewWayTheNumberCantChangeAfterTheCommitment() {
        val j = PairExchange(false); val mid = PairExchange(true)
        val nonce = j.take(mid.take(j.hello())!!)!!
        mid.take(nonce)
        // Knowing the joiner's number, the middle now wants another of its own: refused, whatever it is.
        fails { j.take(LinkCodec.pairNonce(LinkCodec.PAIR_OPEN, LinkCrypto.random(16))) }
        assertNull(j.code)
        // Nor one of another length that pads to the same HMAC key.
        fails { LinkCodec.readPairNonce(LinkCodec.pairNonce(LinkCodec.PAIR_OPEN, ByteArray(17))) }
    }

    @Test
    fun aPhoneInTheMiddleGivesTwoCodes() {
        val j = PairExchange(false); val h = PairExchange(true)
        val midHost = PairExchange(true); val midJoiner = PairExchange(false)
        run(j, midHost); run(midJoiner, h)
        assertNotEquals(j.code, h.code) // one in a million
    }

    @Test
    fun forcingTheOldWayIsShownAndNothingInTheHelloCanChange() {
        // The version cut off on the way: both see an old phone.
        val j = PairExchange(false); val h = PairExchange(true)
        val hello = j.hello()
        val reply = h.take(hello.copyOf(hello.size - 1))!!
        j.take(reply)
        assertTrue(j.old && h.old)
        // The middle takes the old way with the joiner only (the one that can be fooled): the joiner is warned.
        val j2 = PairExchange(false); val mid = OldPhone(true)
        j2.take(mid.take(j2.hello())!!)
        assertTrue(j2.old)
        // Any other change to the hello (its version, its old number): the host's commitment doesn't fit.
        for (back in 1..2) {
            val a = PairExchange(false); val b = PairExchange(true)
            val changed = a.hello().copyOf().also { it[it.size - back] = 77 }
            val open = b.take(changed)
            val n = a.take(open!!)!!
            fails { a.take(b.take(n)!!) }
        }
        // Once committed, an old answer isn't taken any more.
        val c = PairExchange(false); val d = PairExchange(true)
        c.take(d.take(c.hello())!!)
        fails { c.take(LinkCodec.pairHello(LinkCodec.PAIR_REPLY, OldPhone(true).pub, LinkCrypto.random(16))) }
    }

    @Test
    fun brokenKeysAndMessagesOutOfTurnAreRefused() {
        val j = PairExchange(false); val h = PairExchange(true)
        fails { h.take(LinkCodec.pairNonce(LinkCodec.PAIR_NONCE, ByteArray(16))) }
        val hello = j.hello()
        fails { h.take(LinkCodec.pairHello(LinkCodec.PAIR_HELLO, ByteArray(91), ByteArray(16), 2)) }
        val p384 = java.security.KeyPairGenerator.getInstance("EC").apply { initialize(384) }.generateKeyPair().public.encoded
        fails { h.take(LinkCodec.pairHello(LinkCodec.PAIR_HELLO, p384, ByteArray(16), 2)) }
        val offCurve = LinkCodec.readPairHello(hello).pub.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        fails { h.take(LinkCodec.pairHello(LinkCodec.PAIR_HELLO, offCurve, ByteArray(16), 2)) }
        fails { j.take(LinkCodec.pairHello(LinkCodec.PAIR_COMMIT, LinkCodec.readPairHello(hello).pub, ByteArray(32))) } // its own key back
        val rnd = Random(5)
        repeat(2_000) { val b = ByteArray(1 + rnd.nextInt(130)).also(rnd::nextBytes).also { it[0] = (1 + rnd.nextInt(8)).toByte() }; fails { h.take(b) }; fails { j.take(b) } }
        // None of it got in the way of the real one.
        j.take(h.take(j.take(h.take(hello)!!)!!)!!)
        assertEquals(j.code, h.code)
    }
}
