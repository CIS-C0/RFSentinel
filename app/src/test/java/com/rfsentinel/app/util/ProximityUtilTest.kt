package com.rfsentinel.app.util

import org.junit.Assert.assertEquals
import org.junit.Test

class ProximityUtilTest {
    @Test fun noReadingIsUnknownNotFar() {
        assertEquals("Signal unknown", ProximityUtil.signal(ProximityUtil.UNKNOWN))
        assertEquals("Far -120 dBm", ProximityUtil.signal(-120))
        assertEquals("Near -20 dBm", ProximityUtil.signal(-20))
    }
}
