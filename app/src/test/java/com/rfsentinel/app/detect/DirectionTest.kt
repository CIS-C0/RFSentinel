package com.rfsentinel.app.detect

import com.rfsentinel.app.detect.Direction.Heard
import com.rfsentinel.app.detect.Direction.Where
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Random
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.roundToInt

/** [Direction] from fixes and readings to what is shown and said. The drive goes north from a made-up place. */
class DirectionTest {
    private val mac = "02:00:00:AA:BB:01"
    private var now = 1_700_000_000_000L
    private var y = 0.0

    @Before fun setUp() { Direction.reset(); Direction.enabled = true; Direction.frontRear = false }
    @After fun tearDown() { Direction.reset(); Direction.enabled = true; Direction.frontRear = false }

    private fun second(speed: Double, readings: () -> Unit = {}): List<String> {
        now += 1_000; y += speed
        Direction.fix(now - 300, 10.0 + (y - 0.3 * speed) / 110_540.0, 20.0, speed, if (speed > 1) 0.0 else null, 5.0)
        readings()
        return Direction.tick(now)
    }

    private fun hear(r: Random, address: String, along: Double, across: Double, n: Int = 6) {
        val d = max(hypot(along, across), 7.0); val x = -74 - 21 * log10(d / 100) + 2 * along / d
        if (x > -89) repeat(n) { Direction.sample(address.lowercase(), max(x + 2.5 * r.nextGaussian(), -86.0).roundToInt(), now, null, null) }
    }

    private fun follow(address: String = mac, heard: Heard = Heard.USB, strong: Boolean = true, wearable: Boolean = false, fixed: Boolean = false, rssi: Int = -85) =
        Direction.follow(address, "Sierra Wireless AirLink", heard, strong, wearable, fixed, if (heard == Heard.USB) 157 else 0, rssi, now)

    @Test fun aheadThenBehindYou() {
        val r = Random(1); repeat(3) { second(27.0) }
        val at = y + 600; follow()
        val seen = ArrayList<Pair<Double, Direction.Read?>>()
        repeat(38) { second(27.0) { hear(r, mac, at - y, 10.0) }; seen += (at - y) to Direction.read(mac, now) }
        val before = seen.filter { it.first in 30.0..250.0 }.mapNotNull { it.second }
        assertTrue(before.isNotEmpty() && before.all { it.where == Where.AHEAD })
        val after = seen.first { it.first < -110 }.second
        assertEquals(Where.BEHIND, after?.where)
        assertEquals("Behind you", after?.text)
        assertEquals("▼ BEHIND ${after?.sure}%", after?.badge)
        assertEquals("▼ Behind you ${after?.sure}%", after?.line)
        assertEquals(180, after?.lean)
        assertTrue("${after?.sure}", after!!.sure in 60..99)
    }

    @Test fun itStaysThroughTheSilenceAndFollowsYourOwnMovement() {
        // Heard for 10 s from 700 m off, then not at all (a hill): it stays, and turns to behind as you drive by where it stood.
        val r = Random(5); repeat(3) { second(27.0) }
        val at = y + 700; follow()
        repeat(10) { second(27.0) { hear(r, mac, at - y, 10.0) } }
        val lost = Direction.read(mac, now)!!
        assertEquals(Where.AHEAD, lost.where); assertTrue(lost.heard)
        val seen = ArrayList<Pair<Double, Direction.Read>>()
        repeat(240) { second(27.0); seen += (at - y) to Direction.read(mac, now)!! } // never null: four minutes of nothing
        assertTrue(seen.drop(13).none { it.second.heard })
        assertEquals(Where.BEHIND, seen.first { it.first < -900 }.second.where)
        assertTrue("${seen.last().second.sure}", seen.last().second.let { it.where == Where.BEHIND && it.sure >= 85 })
        // Nothing to say out loud about something that isn't heard.
        assertNull(Direction.callout(now))
    }

    @Test fun whatItSaidBeforeIsCorrected() {
        // Closing on something slowly it says ahead; it turns out to stay with you.
        var fixed = 0
        for (seed in 1L..6L) {
            Direction.reset(); val r = Random(seed); val address = "02:00:00:AA:DD:%02X".format(seed); repeat(3) { second(27.0) }
            follow(address); var other = y + 420; val said = ArrayList<Where>(); val sure = ArrayList<Int>()
            repeat(150) {
                second(27.0) { other += if (other - y > 60) 21.0 else 27.0; hear(r, address, other - y + 6 * r.nextGaussian(), 3.0) }
                Direction.read(address, now)?.let { said += it.where; sure += it.sure }
            }
            if (Where.AHEAD in said.take(20) && said.last() == Where.WITH && sure.last() > 80) fixed++
        }
        assertTrue("$fixed of 6", fixed >= 5)
    }

    @Test fun aCarThatLeadsYouIsNotBehindYou() {
        // As loud for a kilometre and a half, shadows and fading included: with you, and never surely behind.
        var with = 0; var wrong = 0; var all = 0
        for (seed in 1L..8L) {
            Direction.reset(); val r = Random(seed); val address = "02:00:00:AA:DE:%02X".format(seed); repeat(3) { second(18.0) }; follow(address, rssi = -72)
            repeat(110) {
                second(18.0) { hear(r, address, 50 + 15 * kotlin.math.sin(it / 9.0), 3.0) }
                if (it >= 35) Direction.read(address, now)?.let { d -> all++; if (d.where == Where.WITH) with++; if (d.where == Where.BEHIND && d.sure >= 80) wrong++ }
            }
        }
        assertTrue("with you $with of $all", with >= all * 0.9)
        assertTrue("surely behind $wrong of $all", wrong <= all * 0.02)
    }

    @Test fun aParkedOneIsNeverThatSteady() {
        // Passed 25 m off the road and heard for a kilometre each way: ahead, then behind, not with you.
        for (seed in 1L..8L) {
            Direction.reset(); val r = Random(seed); val address = "02:00:00:AA:DF:%02X".format(seed); repeat(3) { second(18.0) }; val at = y + 700; follow(address)
            repeat(100) { second(18.0) { hear(r, address, at - y, 25.0) } }
            assertEquals("run $seed", Where.BEHIND, Direction.read(address, now)?.where)
        }
    }

    @Test fun theNumberGrowsWithWhatIsKnown() {
        val r = Random(2); repeat(3) { second(27.0) }; val at = y + 600; follow(); val sure = ArrayList<Int>()
        repeat(40) { second(27.0) { hear(r, mac, at - y, 8.0) }; Direction.read(mac, now)?.let { sure += if (it.where == Where.BEHIND) it.sure else -it.sure } }
        assertTrue("first ${sure.first()}", -sure.first() in 55..90)
        assertTrue("last ${sure.last()}", sure.last() >= 93)
        assertTrue(sure.all { kotlin.math.abs(it) in 1..99 })
    }

    @Test fun aHitThatComesBackIsRemembered() {
        // You pass one parked by the road, lose it, turn round and come back for it: ahead again before it is heard, and when it is.
        val r = Random(4); repeat(3) { second(27.0) }; val at = y + 400; follow()
        repeat(60) { second(27.0) { hear(r, mac, at - y, 12.0) } }
        assertEquals(Where.BEHIND, Direction.read(mac, now)?.where)
        repeat(60) {
            now += 1_000; y -= 27.0
            Direction.fix(now - 300, 10.0 + (y + 0.3 * 27) / 110_540.0, 20.0, 27.0, 180.0, 5.0); Direction.tick(now)
            if (it == 20) assertEquals(Where.AHEAD, Direction.read(mac, now)?.where)
        }
        assertTrue(Direction.follows(mac, Heard.USB))
    }

    @Test fun whatDroveOnWhereYouTurnedOffIsLeftBehind() {
        // Something with you for a mile and a half; you turn off, it goes straight on and is gone.
        val r = Random(9); repeat(3) { second(27.0) }; follow(rssi = -70)
        repeat(100) { second(27.0) { hear(r, mac, 60 + 8 * r.nextGaussian(), 3.0) } }
        assertEquals(Where.WITH, Direction.read(mac, now)?.where)
        var x = 0.0
        repeat(45) {
            now += 1_000; x += 12.0
            Direction.fix(now - 300, 10.0 + y / 110_540.0, 20.0 + (x - 0.3 * 12) / (111_320.0 * kotlin.math.cos(Math.toRadians(10.0))), 12.0, 90.0, 5.0); Direction.tick(now)
        }
        val d = Direction.read(mac, now)!!
        assertTrue(d.badge, d.where == Where.BEHIND && !d.heard)
    }

    @Test fun nothingWithoutGpsOrWhenOff() {
        follow(); repeat(5) { now += 1_000; Direction.sample(mac.lowercase(), -70, now, null, null); Direction.tick(now) }
        assertNull(Direction.read(mac, now))
        assertFalse(Direction.workingOn(mac, now))
        repeat(3) { second(27.0) { Direction.sample(mac.lowercase(), -70, now, null, null) } }
        assertTrue(Direction.read(mac, now) != null || Direction.workingOn(mac, now))
        Direction.enabled = false
        assertNull(Direction.read(mac, now)); assertFalse(Direction.active(now))
    }

    @Test fun bluetoothOnlyAtDrivingSpeed() {
        repeat(3) { second(4.0) }
        follow(heard = Heard.BLUETOOTH, wearable = true, rssi = -80)
        assertFalse(Direction.follows(mac, Heard.BLUETOOTH))
        repeat(3) { second(20.0) }
        follow(heard = Heard.BLUETOOTH, wearable = true, rssi = -80)
        assertTrue(Direction.follows(mac, Heard.BLUETOOTH))
        repeat(6) { second(20.0) { Direction.reading(mac, -80, Heard.BLUETOOTH, now, now) } }
        val driving = Direction.read(mac, now)!!
        // Slowed down: its direction stays, but a signal at walking pace changes nothing.
        repeat(20) { second(1.0) { Direction.reading(mac, -40 - it, Heard.BLUETOOTH, now, now) } }
        val slow = Direction.read(mac, now)!!
        assertFalse(slow.heard); assertEquals(driving.where, slow.where)
        val other = "02:00:00:AA:BB:77"
        assertFalse(Direction.follows(other, Heard.BLUETOOTH)); follow(other, Heard.BLUETOOTH, wearable = true, rssi = -80)
        assertFalse(Direction.follows(other, Heard.BLUETOOTH))
        // And after three minutes it is no longer followed at all.
        repeat(170) { second(1.0) { Direction.reading(mac, -60, Heard.BLUETOOTH, now, now) } }
        assertFalse(Direction.follows(mac, Heard.BLUETOOTH)); assertNull(Direction.read(mac, now))
    }

    @Test fun walkingPaceReadingsCannotFindWornGear() {
        // The same slow walk with a signal that rises and one that falls: not a hair of difference in what is shown.
        fun walk(step: Int): List<String> {
            Direction.reset(); now = 1_700_000_000_000L; y = 0.0; repeat(3) { second(20.0) }
            follow(heard = Heard.BLUETOOTH, wearable = true, rssi = -80); repeat(6) { second(20.0) { Direction.reading(mac, -80, Heard.BLUETOOTH, now, now) } }
            return (0 until 60).map { second(1.5) { Direction.reading(mac, -80 + step * it / 2, Heard.BLUETOOTH, now, now) }; Direction.read(mac, now)!!.badge }
        }
        assertEquals(walk(1), walk(-1))
    }

    @Test fun carGearStaysFollowedAtALight() {
        repeat(3) { second(15.0) }; follow()
        repeat(20) { second(0.0) { Direction.sample(mac.lowercase(), -75, now, null, null) } }
        assertTrue(Direction.follows(mac, Heard.USB))
    }

    @Test fun withYouIsShownAndSaidOnce() {
        val r = Random(7); repeat(3) { second(27.0) }; follow(rssi = -72)
        val said = ArrayList<String>()
        repeat(110) {
            second(27.0) { hear(r, mac, -45.0 + 8 * r.nextGaussian(), 3.0) }
            Direction.callout(now)?.let { said += it.read.text }
        }
        assertEquals(Where.WITH, Direction.read(mac, now)?.where)
        assertTrue(said.toString(), said.count { it.startsWith("Moving with you") } == 1)
    }

    @Test fun oneYouPassedThatFollowsIsWithYouBehind() {
        // Parked 500 m up the road; pulls out 4 s after you pass, catches up and settles 70 m behind.
        var with = 0; var behind = 0; var ahead = 0
        for (seed in 1L..8L) {
            Direction.reset(); val r = Random(seed); repeat(3) { second(27.0) }
            val address = "02:00:00:AA:CC:%02X".format(seed); val at = y + 500; follow(address); var other = at; var v = 0.0
            repeat(140) {
                second(27.0) {
                    if (y > at + 100) { v = if (y - other <= 70) 27.0 else minOf(v + 3, 35.0); other += v }
                    hear(r, address, other - y, 5.0)
                }
            }
            val d = Direction.read(address, now)
            if (d?.where == Where.WITH) with++
            if (d?.side == Where.BEHIND) behind++ else if (d?.side == Where.AHEAD) ahead++
        }
        assertTrue("with you in $with of 8", with >= 7)
        assertTrue("behind in $behind, ahead in $ahead of 8", behind >= 4 && ahead <= 1)
    }

    @Test fun firstHeardAfterALongQuietTime() {
        // Parked with no new fixes for a minute: the first hit must not be thrown away as if you had come out of a tunnel.
        repeat(5) { second(10.0) }
        now += 60_000; follow(); Direction.tick(now)
        assertTrue(Direction.follows(mac, Heard.USB)); assertTrue(Direction.active(now))
        repeat(4) { second(15.0) { Direction.sample(mac.lowercase(), -80, now, null, null) } }
        assertNotNull(Direction.read(mac, now))
    }

    @Test fun aPlateCameraNeverMovesWithYou() {
        val r = Random(7); repeat(3) { second(27.0) }; follow(fixed = true, rssi = -72)
        repeat(110) { second(27.0) { hear(r, mac, -45.0, 3.0) }; assertTrue(Direction.read(mac, now)?.where != Where.WITH) }
    }

    @Test fun oneRouterWithTwoAddressesIsSaidOnce() {
        val twin = "02:00:00:AA:BB:02"; val r = Random(3); repeat(3) { second(27.0) }
        val at = y + 500; follow(); follow(twin); val said = ArrayList<String>()
        repeat(34) {
            second(27.0) { hear(r, mac, at - y, 10.0); hear(r, twin, at - y, 10.0) }
            Direction.callout(now) { a, b -> a.dropLast(1) == b.dropLast(1) }?.let { said += it.read.text }
        }
        assertEquals(said.toString(), 1, said.count { it == "Behind you" })
    }

    @Test fun onlyFollowedAddressesAreTaken() {
        repeat(3) { second(27.0) }
        Direction.sample("02:00:00:00:00:99", -50, now, null, null)
        Direction.reading("02:00:00:00:00:99", -50, Heard.PHONE_WIFI, now, now)
        assertFalse(Direction.active(now)); assertNull(Direction.read("02:00:00:00:00:99", now))
        follow(); assertTrue(Direction.active(now))
        // Old results of a scan say where it was, not where it is.
        follow("02:00:00:00:00:98", Heard.PHONE_WIFI)
        val t = now; now += 6_000; Direction.reading("02:00:00:00:00:98", -50, Heard.PHONE_WIFI, t + 500, now)
        assertTrue(second(27.0).none { it.contains("-50 dBm") })
    }

    @Test fun aStrongHitTakesAWeakOnesPlace() {
        repeat(3) { second(27.0) }
        for (i in 1..24) follow("02:00:00:00:01:%02X".format(i), strong = false)
        follow("02:00:00:00:02:01", strong = false)
        assertFalse(Direction.follows("02:00:00:00:02:01", Heard.USB))
        follow("02:00:00:00:02:02", strong = true)
        assertTrue(Direction.follows("02:00:00:00:02:02", Heard.USB))
        assertEquals(23, (1..24).count { Direction.follows("02:00:00:00:01:%02X".format(it), Heard.USB) })
    }

    @Test fun theClockSetBackDoesNotStopIt() {
        repeat(3) { second(27.0) }; follow(); repeat(3) { second(27.0) { Direction.sample(mac.lowercase(), -80, now, null, null) } }
        now -= 3_600_000
        repeat(2) { second(27.0) }; follow()
        assertEquals(1, second(27.0) { Direction.sample(mac.lowercase(), -80, now, null, null) }.size)
    }

    @Test fun aTunnelIsBridged() {
        // 40 s without a fix, half a mile on: what was ahead before the tunnel is behind you after it, and it never went blank.
        val r = Random(6); repeat(3) { second(27.0) }; val at = y + 500; follow()
        repeat(8) { second(27.0) { hear(r, mac, at - y, 10.0) } }
        assertEquals(Where.AHEAD, Direction.read(mac, now)?.where)
        repeat(40) { now += 1_000; y += 27.0; Direction.tick(now); assertNotNull(Direction.read(mac, now)) }
        repeat(3) { second(27.0) }
        assertEquals(Where.BEHIND, Direction.read(mac, now)?.where)
    }

    @Test fun aVeryLongBreakStartsOver() {
        repeat(3) { second(27.0) }; follow()
        repeat(4) { second(27.0) { Direction.sample(mac.lowercase(), -80, now, null, null) } }
        now += 400_000; second(27.0)
        assertFalse(Direction.follows(mac, Heard.USB))
    }

    @Test fun theAdaptersFramesArriveByThemselves() {
        // Beacons from the followed router and from another one, as the driver hands them over (each antenna's level too).
        fun beacon(last: Int): ByteArray {
            val h = ByteArray(24); h[0] = 0x80.toByte(); for (i in 4..9) h[i] = 0xFF.toByte()
            for (at in listOf(10, 16)) byteArrayOf(0x02, 0, 0, 0xAA.toByte(), 0xBB.toByte(), last.toByte()).copyInto(h, at)
            return h + ByteArray(12) + byteArrayOf(0, 3, 'c'.code.toByte(), 'a'.code.toByte(), 'r'.code.toByte(), 3, 1, 157.toByte())
        }
        val frames = com.rfsentinel.app.usb.MonitorFrames()
        repeat(3) { second(27.0) }; follow()
        val lines = second(27.0) {
            repeat(5) { val b = beacon(1); frames.frame(b, 0, b.size, 157, -70, now, pathA = -70, pathB = -78) }
            repeat(9) { val b = beacon(2); frames.frame(b, 0, b.size, 157, -40, now, pathA = -40, pathB = -45) }
        }
        // The first reading (from follow, -85) and the five frames, not the other router's.
        assertTrue(lines.toString(), lines.single().contains("-71 dBm x6"))
    }

    @Test fun theCarsScreenChangesInStepsOfFive() {
        val o = AheadBehind.Odds(0.9, 0.1, 0.0, 0.0, 0.9, 0.1)
        fun at(sure: Int) = Direction.Read(Where.AHEAD, sure, null, 0L, true, o).carLine
        assertEquals("▲ Ahead 80%", at(82)); assertEquals("▲ Ahead 85%", at(83)); assertEquals("▲ Ahead 95%", at(99))
        val w = Direction.Read(Where.WITH, 91, Where.BEHIND, 0L, true, o)
        assertEquals("◆ With you, behind 91%", w.line); assertEquals("◆ WITH YOU ▼ 91%", w.badge); assertEquals("Moving with you, behind", w.text)
        assertTrue(Direction.Read(Where.WITH, 91, null, 0L, false, o).boxArgb != w.boxArgb)
    }

    @Test fun logLinesNameNoAddress() {
        repeat(3) { second(27.0) }; follow()
        val lines = second(27.0) { Direction.sample(mac.lowercase(), -80, now, null, null) }
        assertEquals(1, lines.size)
        assertTrue(lines[0], lines[0].startsWith("direction: Sierra Wireless AirLink (USB): "))
        assertFalse(lines[0].contains("AA:BB", ignoreCase = true))
    }

    @Test fun policeTypeHitsOnly() {
        fun hit(c: Category, conf: Int = 60) = Hit(c, "x", conf, "", "")
        assertNotNull(Direction.wants(listOf(hit(Category.PUBLIC_SAFETY))))
        assertNotNull(Direction.wants(listOf(hit(Category.BODY_CAM))))
        assertNotNull(Direction.wants(listOf(hit(Category.ALPR))))
        assertNull(Direction.wants(listOf(hit(Category.CUSTOM), hit(Category.TRACKER), hit(Category.GLASSES))))
        assertNull(Direction.wants(listOf(hit(Category.PUBLIC_SAFETY, 5))))
    }
}
