package com.rfsentinel.app.ui

import android.app.Application
import com.rfsentinel.app.detect.Direction
import com.rfsentinel.app.usb.LockOn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The live card after a lock-on: it stays with its direction when the signal goes, until its time is up or you close it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LiveReadLastHitTest {
    private val mac = "02:00:00:AA:BB:31"
    private var now = 1_700_000_000_000L
    private var y = 0.0

    private fun idle() = org.robolectric.shadows.ShadowLooper.idleMainLooper()
    @Before fun setUp() { Direction.reset(); Direction.enabled = true; LockOn.enabled = true; LockOn.reset(); LiveRead.reset(); idle() }
    @After fun tearDown() { Direction.reset(); LockOn.reset(); LiveRead.reset(); idle() }

    /** A second at 60 mph north; [rssi]: heard at that level. */
    private fun second(rssi: Int?) {
        now += 1_000; y += 27.0
        Direction.fix(now - 200, 10.0 + y / 110_540.0, 20.0, 27.0, 0.0, 5.0)
        if (rssi != null) repeat(6) { Direction.sample(mac.lowercase(), rssi, now, null, null); LockOn.sample(rssi, now) }
        Direction.tick(now)
    }

    private fun lockAndLose() {
        repeat(3) { second(null) }
        Direction.follow(mac, "Sierra Wireless AirLink", Direction.Heard.USB, true, false, false, 157, -80, now)
        assertTrue(LockOn.offer(mac, 157, "Sierra Wireless AirLink", 2, now))
        repeat(10) { second(-80 + it) }
        val card = LiveRead.current(now)
        assertEquals(LiveRead.Mode.LOCKED, card?.mode); assertNotNull(card?.direction)
        LockOn.release("signal lost", 0L, now)
    }

    @Test fun theDirectionStaysOnTheCardAfterTheSignalIsGone() {
        lockAndLose()
        val words = LinkedHashSet<Direction.Where>()
        repeat(55) {
            second(null)
            val card = LiveRead.current(now)
            assertEquals("second $it", LiveRead.Mode.LAST, card?.mode)
            words += card!!.direction!!.where
        }
        // It went on being worked out: what was ahead is behind by then.
        assertEquals(Direction.Where.BEHIND, words.last())
        repeat(10) { second(null) }
        assertNull(LiveRead.current(now))
    }

    @Test fun closingTheCardEndsIt() {
        lockAndLose(); second(null)
        assertEquals(LiveRead.Mode.LAST, LiveRead.current(now)?.mode)
        LiveRead.dismiss()
        assertNull(LiveRead.current(now))
    }

    @Test fun withoutADirectionTheCardGoesAsBefore() {
        lockAndLose(); second(null)
        Direction.enabled = false
        assertNull(LiveRead.current(now))
    }
}
