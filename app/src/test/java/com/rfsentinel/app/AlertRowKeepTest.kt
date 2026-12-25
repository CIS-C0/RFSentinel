package com.rfsentinel.app

import com.rfsentinel.app.detect.Category
import org.junit.Assert.assertEquals
import org.junit.Test

class AlertRowKeepTest {
    @Test fun radioAlertsLeaveAfterTwoMinutesLikeCamerasAndAircraft() {
        for (key in listOf("jammer:433.92 MHz", "p25:100", "tpmsbt:x", "pager:x"))
            assertEquals(120_000L, MainActivity.listedMs(Category.RADIO, key))
        assertEquals(120_000L, MainActivity.listedMs(Category.AIRCRAFT, "a"))
        assertEquals(15 * 60_000L, MainActivity.listedMs(Category.CELL_ANOMALY, "cell:x"))
    }
}
