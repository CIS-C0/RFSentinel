package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.RawSignatures.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RawSignaturesTest {
    // 16 MHz segments, 1025 bins (~15.6 kHz each), like SdrWaterfall.segment's output.
    private fun seg(center: Long, vararg blocks: Pair<Long, Long>, bump: Boolean = false): SdrWaterfall.Segment {
        val start = center - 8_000_000; val n = 1025; val bin = 16_000_000.0 / (n - 1)
        val db = FloatArray(n) { i ->
            val f = start + (i * bin).toLong()
            val inside = blocks.firstOrNull { (c, w) -> f in (c - w / 2)..(c + w / 2) }
            when {
                inside == null -> -90f
                // A hump (DSSS / FM): peaks in the middle, falls away, so not flat.
                bump -> -50f - 40f * kotlin.math.abs(f - inside.first).toFloat() / (inside.second / 2f)
                else -> -60f
            }
        }
        return SdrWaterfall.Segment(start, start + 16_000_000, db, "test")
    }
    private val quiet = listOf(seg(2_412_000_000), seg(2_428_000_000))

    @Before fun reset() = RawSignatures.reset()

    @Test fun anythingAt49GHzIsPublicSafety() {
        val f = RawSignatures.feed(listOf(seg(4_964_000_000, 4_965_000_000L to 5_000_000L)), null, 0)
        assertEquals(Kind.PS49, f.single().kind)
    }

    @Test fun steadyFlatBlockIsCofdmVideo() {
        val block = 2_430_000_000L to 8_000_000L
        val row = listOf(seg(2_428_000_000, block))
        val found = (1..8).flatMap { RawSignatures.feed(row, row, it * 1000L) }
        assertTrue(found.any { it.kind == Kind.COFDM && kotlin.math.abs(it.widthHz - 8_000_000) < 300_000 })
    }

    @Test fun burstyFlatBlockIsMeshNotVideo() {
        val row = listOf(seg(2_428_000_000, 2_430_000_000L to 5_000_000L))
        val found = (1..4).flatMap { RawSignatures.feed(row, quiet.subList(1, 2), it * 1000L) }
        assertTrue(found.any { it.kind == Kind.MESH }); assertTrue(found.none { it.kind == Kind.COFDM })
    }

    @Test fun blockAcrossTwoSegmentsIsJoined() {
        // 2420 MHz is the shared edge of the two segments: one 6 MHz block, not two 3 MHz ones.
        val row = listOf(seg(2_412_000_000, 2_420_000_000L to 6_000_000L), seg(2_428_000_000, 2_420_000_000L to 6_000_000L))
        val r = RawSignatures.runs(row).single()
        assertTrue(r.width in 5_800_000L..6_200_000L)
    }

    @Test fun humpIsNotOfdm() {
        val row = listOf(seg(2_428_000_000, 2_430_000_000L to 8_000_000L, bump = true))
        assertTrue((1..8).flatMap { RawSignatures.feed(row, row, it * 1000L) }.none { it.kind == Kind.COFDM || it.kind == Kind.MESH })
    }

    @Test fun twoSourcesKeepTheirOwnHistory() {
        // A second source (another adapter) starting with the carrier already on must not hide it from the first.
        val a = RawSignatures.Watch(); val b = RawSignatures.Watch()
        val before = listOf(seg(2_444_000_000)); val with = listOf(seg(2_444_000_000, 2_447_300_000L to 100_000L))
        repeat(3) { a.feed(before, before, it.toLong()) }
        val found = (1..10).flatMap { b.feed(with, with, 10L + it); a.feed(with, with, 10L + it) }
        assertTrue(found.any { it.kind == Kind.CARRIER })
        assertTrue((1..10).flatMap { b.feed(with, with, 30L + it) }.none { it.kind == Kind.CARRIER }) // b's baseline: it was on from b's start
    }

    @Test fun narrowCarrierAfterBaselineButNotSpur() {
        val spur = 2_440_000_000L to 100_000L
        val before = listOf(seg(2_444_000_000, spur))
        repeat(3) { RawSignatures.feed(before, before, it.toLong()) } // baseline: the receiver's own spur
        val with = listOf(seg(2_444_000_000, spur, 2_447_300_000L to 100_000L))
        val found = (1..10).flatMap { RawSignatures.feed(with, with, 10L + it) }
        assertTrue(found.any { it.kind == Kind.CARRIER && kotlin.math.abs(it.centerHz - 2_447_300_000L) < 100_000 })
        assertTrue(found.none { kotlin.math.abs(it.centerHz - 2_440_000_000L) < 300_000 })
    }

    @Test fun slowHopperMovesChannels() {
        repeat(3) { RawSignatures.feed(quiet, quiet, it.toLong()) }
        val found = (0 until 8).flatMap { k ->
            val c = 2_405_000_000L + k * 2_500_000L
            val row = listOf(seg(2_412_000_000, c to 500_000L))
            RawSignatures.feed(row, row, 1000L * k)
        }
        assertEquals(Kind.HOPPER, found.single().kind)
        assertFalse(Kind.HOPPER.alerts) // buses carry it too: listed only
    }

    @Test fun shortHopsInPeakOnlyAreIgnored() {
        // Bluetooth-like: shows in the peak hold, gone from the min hold.
        repeat(3) { RawSignatures.feed(quiet, quiet, it.toLong()) }
        val found = (0 until 10).flatMap { k -> RawSignatures.feed(listOf(seg(2_412_000_000, (2_405_000_000L + k * 1_000_000L) to 1_000_000L)), quiet.subList(0, 1), 1000L * k) }
        assertTrue(found.isEmpty())
    }

    @Test fun hopperFoundFromTimedBursts() {
        val w = RawSignatures.Watch()
        val own = listOf(2_440_200_000L to 40) // there from the start: a neighbour's or the receiver's own
        repeat(3) { w.feed(quiet, quiet, it.toLong(), own) }
        val found = (0 until 4).flatMap { k -> w.feed(quiet, quiet, 1000L * k, own + ((2_405_000_000L + k * 9_000_000L) to 110)) }
        assertEquals(Kind.HOPPER, found.single().kind)
    }

    @Test fun shortStaysAreNoHopper() {
        // Drone ID over long-range Bluetooth (17 ms) and RC links (71 ms on a channel) hop across the band too.
        val w = RawSignatures.Watch()
        repeat(3) { w.feed(quiet, quiet, it.toLong(), emptyList()) }
        val moved = (0 until 20).count { k ->
            assertTrue(w.feed(quiet, quiet, 1000L * k, listOf((2_404_000_000L + k * 3_700_000L) to if (k % 2 == 0) 17 else 71)).isEmpty())
            w.moved
        }
        assertEquals(2, moved) // worth a recording, no more often looks
        assertFalse(w.follow(19_000))
    }

    @Test fun cordlessPhoneBackOnAChannelIsNoPriorityRadio() {
        // A phone hopping every 10 ms is back on a channel often enough, now and then, to look held for a whole look.
        fun heard(shortStays: Int): List<Kind> {
            val w = RawSignatures.Watch("HackRF", longLooks = true)
            repeat(3) { w.feed(quiet, quiet, it.toLong(), emptyList()) }
            return (1..60).flatMap { k ->
                val brief = (0 until shortStays).map { (2_403_000_000L + (k * 7L + it * 11L) % 75 * 1_000_000L) to 10 }
                val held = if (k % 12 == 0) listOf((2_404_000_000L + k * 1_100_000L) to 110) else emptyList()
                w.feed(quiet, quiet, 1_100L * k, brief + held)
            }.map { it.kind }
        }
        assertEquals(setOf(Kind.UNKNOWN), heard(14).toSet())
        assertEquals(listOf(Kind.HOPPER), heard(0))
    }

    @Test fun heldSignalIsFollowedForAWhile() {
        val w = RawSignatures.Watch()
        repeat(3) { w.feed(quiet, quiet, it.toLong(), emptyList()) }
        w.feed(quiet, quiet, 10_000, listOf(2_410_000_000L to 110))
        assertTrue(w.follow(10_000) && w.follow(39_000)); assertFalse(w.follow(40_000))
        w.feed(quiet, quiet, 60_000, listOf(2_410_000_000L to 110)); assertFalse(w.follow(60_000)) // once per two minutes
        w.feed(quiet, quiet, 131_000, listOf(2_410_000_000L to 110)); assertTrue(w.follow(131_000))
    }

    @Test fun pieceOfWifiAtASegmentEdgeIsNoMesh() {
        // Channel 6 (2428-2446 MHz) in bursts, caught in one segment only: 4 MHz up to its edge.
        val row = listOf(seg(2_424_000_000, 2_437_000_000L to 18_000_000L), seg(2_440_000_000))
        assertTrue((1..12).flatMap { RawSignatures.feed(row, quiet, it * 1000L) }.isEmpty())
    }

    @Test fun oneNarrowBlipAt49GHzIsNotEnough() {
        val row = listOf(seg(4_964_000_000, 4_965_000_000L to 40_000L)); val none = listOf(seg(4_964_000_000))
        assertTrue(RawSignatures.feed(row, null, 0).isEmpty())
        assertTrue((1..12).flatMap { RawSignatures.feed(none, null, it * 1000L) }.isEmpty())
        assertEquals(Kind.PS49, (13..15).flatMap { RawSignatures.feed(row, null, it * 1000L) }.single().kind)
    }

    @Test fun driftingCarrierIsNoHopper() {
        val w = RawSignatures.Watch()
        repeat(3) { w.feed(quiet, quiet, it.toLong()) }
        assertTrue((0 until 8).flatMap { k -> w.feed(quiet, quiet, 1000L * k, listOf((2_452_000_000L + k * 1_000_000L) to 110)) }.isEmpty())
    }
}
