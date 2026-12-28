package com.rfsentinel.app.link

import com.rfsentinel.app.detect.Advert
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A phone with a node passes the mesh's packets on to the internet relay ([MeshGateway]). */
class MeshGatewayTest {
    private val key = MeshCodec.messageKey(ByteArray(32) { 7 })
    private fun packet(counter: Int) = MeshCodec.seal(key, 5L, counter, 1_000_000L, Double.NaN, Double.NaN, "Board",
        listOf(MeshCodec.Device("AA:BB:CC:00:00:01", Advert.Source.WIFI, -60, 0, "Net", emptyList())))

    /** A phone on the broker's topic: everyone gets what anyone publishes, the sender included. */
    private inner class Phone(val broker: ArrayDeque<ByteArray>) {
        val shown = ArrayList<Int>()
        val gate = MeshGateway { broker += it }
        fun hear(p: ByteArray, viaNet: Boolean) {
            val m = MeshCodec.open(key, p)!!
            if (gate.take(m.origin, m.counter, viaNet, p)) shown += m.counter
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
        assertTrue(MeshGateway { out += it }.take(5L, 1, false, p))
        assertArrayEquals(p, out.single())
    }

    @Test
    fun whatCameFromTheRelayFirstIsntSentBackButStillCountsOverTheMesh() {
        val out = ArrayList<ByteArray>()
        val gate = MeshGateway { out += it }
        assertTrue(gate.take(5L, 1, true, packet(1)))
        assertFalse(gate.take(5L, 1, true, packet(1)))
        assertTrue(gate.take(5L, 1, false, packet(1)))
        assertTrue(out.isEmpty())
    }
}
