package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.Tier
import com.rfsentinel.app.service.DeviceRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The main screen's answer: never "nothing flagged" from a scan that can't hear or hasn't heard yet, and never "clear" or "safe". */
class AnswerTest {
    private fun line(ms: Long = 60 * 60_000L, checked: Int = 318, location: Boolean = true, bluetooth: Boolean = true) =
        Answer.quiet(ms, checked, location, bluetooth)

    @Test fun bluetoothOffDoesNotClaimWifiWhenThatIsOffToo() {
        assertEquals("Only hearing WiFi: Bluetooth is off", Answer.quiet(60_000, 3, true, false, wifiOn = true).title)
        assertEquals(Answer.NOT_LISTENING, Answer.quiet(60_000, 3, true, false, wifiOn = false).title)
    }

    @Test fun aScanThatCantHearSaysSo() {
        assertEquals(Answer.State.DEAF, line(location = false).state)
        assertEquals(Answer.State.DEAF, line(bluetooth = false).state)
        assertEquals(Answer.LOCATION_OFF, line(location = false, bluetooth = false).title)
    }

    @Test fun nothingIsClaimedBeforeAnythingWasHeard() {
        assertEquals(Answer.State.STARTING, line(ms = 3_000, checked = 5).state)
        assertEquals(Answer.State.STARTING, line(checked = 0).state)
    }

    @Test fun aQuietHourShowsItsWork() {
        assertEquals("Listening 1 h 0 min · 318 devices checked", line().detail)
        assertEquals("Listening under 1 min · 1 device checked", line(ms = 30_000, checked = 1).detail)
    }

    @Test fun neverPromisesSafety() {
        val words = listOf(line(), line(ms = 0), line(location = false), line(checked = 0))
            .joinToString { it.title + it.detail + Answer.explain(it) }.lowercase()
        for (w in listOf("all clear", "safe", "no police")) assertFalse(w, w in words)
        assertTrue("can't tell you nobody is there" in words)
    }

    @Test fun anAlertSaysHowSureHowFarAndWhichWay() {
        assertEquals("Strong match, 90% · ~20 m · getting closer · +2 more", Answer.alertDetail(Tier.STRONG, 90, "~20 m", 1, 2))
        assertEquals("Weak match, 30%: often something else", Answer.alertDetail(Tier.WEAK, 30, null, 0, 0))
    }

    @Test fun movementNeedsMoreThanNoise() {
        fun samples(before: Int, now: Int) = (0..45).map { DeviceRegistry.Sample(it * 1000L, if (it < 40) before else now) }
        assertEquals(0, DeviceRows.trend(samples(-70, -66)))
        assertEquals(1, DeviceRows.trend(samples(-70, -60)))
        assertEquals(-1, DeviceRows.trend(samples(-60, -70)))
        assertEquals(0, DeviceRows.trend(emptyList()))
    }
}
