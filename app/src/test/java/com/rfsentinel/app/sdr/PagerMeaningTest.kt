package com.rfsentinel.app.sdr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PagerMeaningTest {

    private fun alpha(t: String) = PagerMeaning.of(PagerLog.Page("POCSAG 1200", 1L, PagerLog.Kind.ALPHA, t))?.label
    private fun num(t: String) = PagerMeaning.of(PagerLog.Page("POCSAG 1200", 1L, PagerLog.Kind.NUMERIC, t))?.label

    @Test fun `call-outs are told apart by their words`() {
        assertEquals("Ambulance call-out", alpha("A1 Ambulance 12-345 Chest pains"))
        assertEquals("Fire or rescue call-out", alpha("P 1 BRT-01 Brand woning"))
        assertEquals("Fire or rescue call-out", alpha("STRUCTURE FIRE 123 MAIN ST XST OAK"))
        assertEquals("Hospital staff page", alpha("PLS CALL EXT 4412 RE BED 7"))
        assertEquals("Ambulance call-out", alpha("A2 PT unconscious"))
        assertEquals("Test page", alpha("TEST TEST TEST"))
        assertEquals("Dispatch message", alpha("INC 2026-1234 UNIT 12 RESPOND"))
        assertEquals("Radio code", alpha("Car 4 10-50 at the corner"))
    }

    @Test fun `ordinary words do not trip a kind`() {
        // "fire" inside another word, "test" inside "latest", "pt" inside "apt".
        assertNull(alpha("Firestone apt latest prices attached"))
        assertNull(alpha("Meet at 6 for dinner"))
    }

    @Test fun `numeric pages`() {
        assertEquals("Callback number", num("555-1234"))
        assertEquals("Callback number", num("5551234567"))
        assertEquals("Urgent callback", num("5551234567-911"))
        assertEquals("Urgent numeric page", num("U 42"))
        assertEquals("Clock sync", num("202612141530"))
        assertEquals("Numeric code", num("42"))
    }

    @Test fun `clock needs a real date`() {
        assertTrue(PagerMeaning.clock("2612141530"))
        assertFalse(PagerMeaning.clock("2125551234")) // month 25
        assertFalse(PagerMeaning.clock("19991399"))
    }

    @Test fun `tone and unreadable pages`() {
        assertEquals("Tone alert", PagerMeaning.of(PagerLog.Page("FLEX", 1L, PagerLog.Kind.TONE, ""))?.label)
        assertEquals("Unreadable", alpha("\u0001\u0013}~|\u007F{\u0002\u0010^~|"))
        assertFalse(PagerMeaning.unreadable("Normal text, with commas & a #."))
    }
}
