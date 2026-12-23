package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Tier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Every kind of match answers what it is, how sure and what to do, in few and careful words. */
class PlainWordsTest {
    private val all = Category.entries.flatMap { c -> Tier.entries.flatMap { t ->
        listOf(true, false).flatMap { f -> listOf(true, false).map { r -> PlainWords.match(c, t, f, r) } } } }

    @Test fun everyMatchAnswersAllThree() = all.forEach {
        assertTrue(it.what.isNotBlank() && it.sure.isNotBlank() && it.next.isNotBlank())
        assertTrue("short enough to read at a glance: ${it.what}", it.what.length <= 130)
    }

    @Test fun noPromisesNoLegalAdviceNoJargon() = all.forEach {
        val t = (it.what + it.sure + it.next).lowercase()
        for (w in listOf("legal", "illegal", "you're safe", "is watching you", "rssi", "dbm", "uuid", "oui")) assertFalse("$w in $t", w in t)
    }

    @Test fun outOfRangeNeverSaysToLocateIt() =
        assertFalse("Locate" in PlainWords.match(Category.BODY_CAM, Tier.STRONG, following = true, inRange = false).next)

    @Test fun aWeakMatchSaysNotToRelyOnIt() =
        assertTrue("Don't rely on it" in PlainWords.match(Category.BODY_CAM, Tier.WEAK, following = false, inRange = true).sure)

    @Test fun aHomeCameraIsNamedAndNotFlagged() {
        assertTrue("not flagged" in PlainWords.ordinary(camera = true).what)
        assertEquals("", PlainWords.ordinary(camera = false).next)
    }
}
