package com.rfsentinel.app.settings

import android.app.Application
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.detect.Direction
import com.rfsentinel.app.util.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The direction and lock-on switches are built in code: each on a row of its own with its ⓘ, where it belongs, and live. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DirectionSettingsTest {
    @After fun reset() { Direction.enabled = true; Direction.frontRear = false; Direction.reset(); com.rfsentinel.app.usb.LockOn.enabled = true }

    private fun switches(v: View): List<SwitchMaterial> =
        if (v is SwitchMaterial) listOf(v) else if (v is ViewGroup) (0 until v.childCount).flatMap { switches(v.getChildAt(it)) } else emptyList()

    @Test fun whereTheyBelongAndLive() {
        val activity = Robolectric.buildActivity(SettingsActivity::class.java).create().get()
        val all = switches(activity.window.decorView); val names = all.map { it.text?.toString().orEmpty() }
        fun at(name: String) = names.indexOf(name).also { assertTrue("$name in $names", it >= 0) }
        // With the USB WiFi adapter, right after ending alerts out of range; the direction with the alerts.
        val clear = at("USB WiFi: end alerts out of range")
        assertEquals(listOf("Lock on to police signals", "Antennas point front and rear"), names.subList(clear + 1, clear + 3))
        assertEquals(at("Radar-detector beeps") + 1, at("Ahead, behind or with you"))
        val lock = all[clear + 1]; val frontRear = all[clear + 2]; val direction = all[at("Ahead, behind or with you")]
        for (sw in listOf(lock, frontRear, direction)) {
            val r = sw.parent as ViewGroup // a row of its own, with its ⓘ
            assertEquals(1, switches(r).size)
            assertTrue((0 until r.childCount).any { i -> r.getChildAt(i).let { c -> c is TextView && c !is SwitchMaterial || c is android.widget.ImageView } })
        }

        val context = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(direction.isChecked); assertFalse(frontRear.isChecked); assertTrue(frontRear.isEnabled)
        direction.isChecked = false
        assertFalse(Prefs.hitDirection(context)); assertFalse(Direction.enabled); assertFalse(frontRear.isEnabled)
        direction.isChecked = true
        assertTrue(Prefs.hitDirection(context)); assertTrue(Direction.enabled)
        frontRear.isChecked = true
        assertTrue(Prefs.usbFrontRear(context)); assertTrue(Direction.frontRear)
        assertTrue(lock.isChecked)
        lock.isChecked = false
        assertFalse(Prefs.usbLockOn(context)); assertFalse(com.rfsentinel.app.usb.LockOn.enabled)
    }
}
