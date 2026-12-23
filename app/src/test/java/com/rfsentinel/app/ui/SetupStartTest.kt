package com.rfsentinel.app.ui

import android.Manifest
import android.app.Application
import android.widget.TextView
import com.rfsentinel.app.R
import com.rfsentinel.app.oui.OuiWatchlist
import com.rfsentinel.app.util.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Setup's first page: listening in one tap, or the pages first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SetupStartTest {
    private fun open() = Robolectric.buildActivity(SetupActivity::class.java).also { it.get().setTheme(R.style.Theme_RFSentinel) }.setup().get()
    private fun SetupActivity.view(id: Int) = findViewById<TextView>(id)

    @Test fun startListeningEndsSetupWhenPermissionsAreThere() {
        val a = open()
        shadowOf(a.application).grantPermissions(*(com.rfsentinel.app.util.Permissions.required() + com.rfsentinel.app.util.Permissions.optional()).toTypedArray())
        a.view(R.id.nextButton).performClick()
        assertTrue(a.isFinishing)
        assertTrue(Prefs.onboardingDone(a))
    }

    @Test fun startListeningAsksFirstWhenAPermissionIsMissing() {
        val a = open()
        shadowOf(a.application).denyPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        a.view(R.id.nextButton).performClick()
        assertFalse(a.isFinishing)
        assertFalse(Prefs.onboardingDone(a))
    }

    @Test fun thePagesAreStillThere() {
        val a = open()
        a.view(R.id.backButton).performClick()
        assertEquals("STEP 2 OF 6", a.view(R.id.stepText).text.toString())
        assertEquals("Back", a.view(R.id.backButton).text.toString())
        a.view(R.id.backButton).performClick()
        assertEquals("Start listening", a.view(R.id.nextButton).text.toString())
    }

    @Test fun theCountrysWatchlist() {
        assertEquals("france", OuiWatchlist.presetFor("fr"))
        assertNull(OuiWatchlist.presetFor("JP"))
        assertNull(OuiWatchlist.presetFor(null))
    }
}
