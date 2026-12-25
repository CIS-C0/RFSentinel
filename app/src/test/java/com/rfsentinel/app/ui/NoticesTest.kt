package com.rfsentinel.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one timing rule of the status banners. */
class NoticesTest {
    @Test
    fun eightSecondsLongerForLongerTextUpToTwenty() {
        assertEquals(8_000L, Notices.duration(20))
        assertEquals(10_800L, Notices.duration(100))
        assertEquals(20_000L, Notices.duration(1_000))
    }

    @Test
    fun hidesAndReturnsOnlyWhenTheStateChanges() {
        Notices.clear("t")
        assertTrue(Notices.visible("t", "a", 8_000, now = 0))
        assertTrue(Notices.visible("t", "a", 8_000, now = 7_999))
        assertFalse(Notices.visible("t", "a", 8_000, now = 8_000))
        assertTrue(Notices.hidden("t"))
        assertFalse(Notices.visible("t", "a", 8_000, now = 60_000)) // a retry is not news
        assertTrue(Notices.visible("t", "b", 8_000, now = 61_000))
        Notices.clear("t") // the condition ended
        assertTrue(Notices.visible("t", "b", 8_000, now = 62_000))
    }

    @Test
    fun itsXHidesAndTheMenuBringsItBack() {
        Notices.clear("x")
        assertTrue(Notices.visible("x", "", 8_000, now = 0))
        Notices.hide("x")
        assertFalse(Notices.visible("x", "", 8_000, now = 1))
        Notices.show("x", now = 100)
        assertFalse(Notices.hidden("x"))
        assertTrue(Notices.visible("x", "", 8_000, now = 101))
    }
}
