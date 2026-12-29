package com.rfsentinel.app.wear

import org.junit.Assert.*
import org.junit.Test

class PhoneStateTest {
    /** The line the phone app's WatchLinkTest expects WatchLink to write. */
    @Test fun readsThePhonesLine() {
        val s = PhoneState.parse("""{"scan":true,"near":69,"flagged":1,"quiet":false,"rows":[{"t":"Body camera","s":"Strong","c":-65536}],"alert":{"id":7,"t":"Nearby","s":"Strong"}}""")!!
        assertTrue(s.scanning); assertEquals(69, s.near); assertEquals(1, s.flagged)
        assertEquals("Body camera", s.rows.single().title); assertEquals(-65536, s.rows.single().color); assertEquals(7L, s.alert!!.id)
    }

    @Test fun badLinesAreNoState() {
        assertNull(PhoneState.parse("")); assertNull(PhoneState.parse("{\"near\":1}")); assertNull(PhoneState.parse("{\"scan\":tr"))
    }
}
