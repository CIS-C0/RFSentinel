package com.rfsentinel.app.ui

import com.rfsentinel.app.data.AlertKind
import com.rfsentinel.app.detect.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertWhyTest {

    private val base = AlertWhy.Facts(
        category = Category.BODY_CAM, tierLabel = "Strong", confidence = 90, listOnly = false, threshold = 50,
        following = false, followerAlertsOn = true, trackerPausedUntil = null, trackerIgnored = false, whitelisted = false,
        fixedRouter = false, mutedUntil = null, silenced = false, off = emptySet(), soundOn = true, vibrateOn = true,
        ringerSilent = false,
    )

    private fun why(f: AlertWhy.Facts) = AlertWhy.reason(f) { "12:00" }

    @Test fun nothingStopsAnAlert() = assertNull(why(base))

    @Test fun underTheAlertLevelSaysBothNumbers() {
        val r = why(base.copy(tierLabel = "Probable", confidence = 40, threshold = 70))!!
        assertTrue(r, "40%" in r && "70%" in r && "probable" in r)
    }

    @Test fun aTrackerOnlyAlertsWhenFollowing() {
        assertTrue(why(base.copy(category = Category.TRACKER))!!.startsWith("No alert yet"))
        // Following skips the alert level, like the scan's follow alert.
        assertNull(why(base.copy(category = Category.TRACKER, following = true, confidence = 10)))
        assertEquals("No follow alert: tracker follow warnings are paused until 12:00.",
            why(base.copy(category = Category.TRACKER, following = true, trackerPausedUntil = 1L)))
    }

    @Test fun firstReasonWinsInTheGatesOrder() {
        assertEquals("No alert: you ignored this tracker.", why(base.copy(trackerIgnored = true, whitelisted = true)))
        assertEquals("No alert: you muted it until 12:00.", why(base.copy(mutedUntil = 5L, silenced = true)))
    }

    @Test fun silentPhoneOnlyMattersWhenSoundIsOn() {
        assertTrue(why(base.copy(ringerSilent = true))!!.endsWith("vibration only."))
        assertNull(why(base.copy(ringerSilent = true, soundOn = false)))
        assertTrue(why(base.copy(off = setOf(AlertKind.SOUND, AlertKind.VOICE, AlertKind.VIBRATE)))!!.startsWith("No alert sound"))
    }
}
