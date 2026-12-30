package com.rfsentinel.app.util

import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateAndSpokenTest {

    @Test
    fun versionsCompareNumerically() {
        assertTrue(UpdateChecker.isNewer("2.11.1", "2.11.0"))
        assertTrue(UpdateChecker.isNewer("v2.12.0", "2.11.9"))
        assertTrue(UpdateChecker.isNewer("2.11.10", "2.11.9")) // not a string comparison
        assertFalse(UpdateChecker.isNewer("2.11.0", "2.11.0"))
        assertFalse(UpdateChecker.isNewer("2.10.6", "2.11.0"))
        assertTrue(UpdateChecker.isNewer("3.0", "2.11.0"))
        // Prereleases are tagged v2.61.1-pre: offered over an older version, not over the same one, and the full release wins.
        assertTrue(UpdateChecker.isNewer("v2.61.1-pre", "2.61.0"))
        assertFalse(UpdateChecker.isNewer("v2.61.1-pre", "2.61.1"))
        assertTrue(UpdateChecker.isNewer("2.62.0", "2.61.1-pre"))
    }

    @Test
    fun fdroidCopiesAreSentToFDroid() {
        fun via(signedByUs: Boolean, installer: String?, flavor: String = "foss") =
            UpdateChecker.updatesViaFDroid(flavor, signedByUs, installer)
        assertTrue(via(true, "org.fdroid.fdroid")) // reproducible build: our signature, F-Droid's install
        assertTrue(via(true, "com.looker.droidify"))
        assertTrue(via(false, null)) // signed with F-Droid's own key
        assertFalse(via(true, null))
        assertFalse(via(true, "com.google.android.packageinstaller"))
        assertFalse(via(true, "com.rfsentinel.app"))
        assertFalse(via(true, "org.fdroid.fdroid", flavor = "full"))
    }

    private fun hit(c: Category, label: String) = Hit(c, label, 80, "", "")

    @Test
    fun shortWordsAreShort() {
        assertEquals("Body cam", Spoken.shortWord(hit(Category.BODY_CAM, "Axon body camera")))
        assertEquals("Police car", Spoken.shortWord(hit(Category.PUBLIC_SAFETY, "Two-way radio in a possible police vehicle (3 kinds of gear together)")))
        assertEquals("Police gear", Spoken.shortWord(hit(Category.PUBLIC_SAFETY, "Motorola Solutions equipment")))
        Category.entries.forEach { c -> assertTrue(Spoken.shortWord(hit(c, "x")).split(' ').size <= 2) }
    }

    @Test
    fun distancesAreSaidInFeetAndMilesToo() {
        assertEquals("100 feet", Spoken.distanceWords(10.0, feet = true))
        assertEquals("500 feet", Spoken.distanceWords(150.0, feet = true))
        assertEquals("0.2 miles", Spoken.distanceWords(300.0, feet = true))
        assertEquals("1 mile", Spoken.distanceWords(1609.0, feet = true))
        assertEquals("1.2 miles", Spoken.distanceWords(1931.0, feet = true))
        assertEquals("2 miles", Spoken.distanceWords(3219.0, feet = true))
    }
}
