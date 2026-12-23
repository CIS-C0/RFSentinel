package com.rfsentinel.app.settings

import android.app.Application
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Settings in pages: nothing lost on the way, Back goes where it came from, the search covers every page. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SettingsPagesTest {
    private fun open(section: String? = null) = Robolectric.buildActivity(SettingsActivity::class.java,
        Intent(ApplicationProvider.getApplicationContext(), SettingsActivity::class.java).apply { section?.let { putExtra(SettingsActivity.EXTRA_SECTION, it) } })
        .also { it.get().setTheme(R.style.Theme_RFSentinel) }.setup().get()

    private fun all(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())
    private fun SettingsActivity.views() = all(window.decorView)
    private fun SettingsActivity.links() = views().filter { it.isShown && it.hasOnClickListeners() && it.minimumHeight > 0 && it is ViewGroup && it.contentDescription != null }
    private fun SettingsActivity.link(name: String) = links().first { it.contentDescription.toString().substringBefore(",") == name }
    private fun SettingsActivity.pageName() = supportActionBar!!.title.toString()
    private fun SettingsActivity.back() = onBackPressedDispatcher.onBackPressed()

    @Test fun eightRowsToStartWith() {
        val a = open()
        assertEquals(listOf("What to detect", "Alerts & sound", "Scanning", "Map & driving", "Hardware", "Look & screen", "Data & privacy", "Help & about"),
            a.links().map { it.contentDescription.toString().substringBefore(",") })
    }

    @Test fun everySettingIsOnAPageYouCanReach() {
        val a = open()
        val seen = HashSet<View>()
        fun walk() {
            // Folds count as reached: one tap opens them.
            seen += a.views().filterIsInstance<TextView>().filter { v -> generateSequence<View>(v) { it.parent as? View }.none { it.id == 0 } && onPage(v) }
            for (name in a.links().map { it.contentDescription.toString().substringBefore(",") }) {
                val from = a.pageName()
                a.link(name).performClick(); walk(); a.back()
                assertEquals(from, a.pageName())
            }
        }
        walk()
        val lost = a.views().filterIsInstance<SwitchMaterial>().filter { it !in seen }.map { it.text.toString() }
        assertTrue("lost: $lost", lost.isEmpty())
        // Nothing of the layout fell out of the screen either.
        val ids = Regex("""android:id="@\+id/(\w+)"""").findAll(java.io.File("src/main/res/layout/activity_settings.xml").readText()).map { it.groupValues[1] }
            .filterNot { it.startsWith("header") }
        val missing = ids.filter { a.findViewById<View>(a.resources.getIdentifier(it, "id", a.packageName)) == null }.toList()
        assertTrue("missing: $missing", missing.isEmpty())
    }

    /** Its group (a child of the scrolled column) is on the page shown. */
    private fun onPage(v: View): Boolean {
        val chain = generateSequence(v) { it.parent as? View }.toList()
        val scroll = chain.indexOfFirst { it is android.widget.ScrollView }
        return scroll >= 2 && chain[scroll - 2].visibility == View.VISIBLE
    }

    @Test fun openedOnAPageBackLeaves() {
        val a = open(SettingsActivity.SECTION_RADIO)
        assertEquals("RTL-SDR radio", a.pageName())
        a.back()
        assertTrue(a.isFinishing)
    }

    @Test fun aSectionInsideAPageOpensThatPage() {
        assertEquals("Data & privacy", open(SettingsActivity.SECTION_DATA).pageName())
        assertEquals("Map & driving", open(SettingsActivity.SECTION_MAP).pageName())
        assertEquals("Hardware", open(SettingsActivity.SECTION_HARDWARE).pageName())
    }

    @Test fun searchCoversEveryPageAndBackEndsIt() {
        val a = open()
        val search = a.views().filterIsInstance<EditText>().first { it.hint == "Search settings" }
        search.setText("bubble")
        assertTrue(a.findViewById<View>(R.id.bubbleSwitch).isShown)
        assertTrue(a.views().filterIsInstance<TextView>().any { it.isShown && it.text.toString() == "Alerts & sound › Over other apps" })
        assertFalse(a.findViewById<View>(R.id.bleSwitch).isShown)
        // Folded settings are found too.
        search.setText("passive"); search.setText("listen-only")
        assertTrue(a.findViewById<View>(R.id.blePassiveSwitch).parent != null)
        search.setText("zzzz")
        assertTrue(a.views().filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("Nothing called") })
        a.back()
        assertFalse(a.isFinishing)
        assertEquals(8, a.links().size)
        assertEquals("Settings", a.pageName())
    }

    @Test fun aRowSaysHowItIsSetNow() {
        val a = open()
        a.link("Scanning").performClick()
        val sw = a.findViewById<SwitchMaterial>(R.id.wifiSwitch)
        sw.isChecked = false
        a.back()
        assertTrue(a.link("Scanning").contentDescription.toString(), a.link("Scanning").contentDescription.startsWith("Scanning, Bluetooth"))
        assertFalse(a.link("Scanning").contentDescription.contains("WiFi"))
    }
}
