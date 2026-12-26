package com.rfsentinel.app.ui

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.test.core.app.ApplicationProvider
import com.rfsentinel.app.R
import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.util.SettingsBackup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Every built-in theme reads: text 4.5:1, large text and icons 3:1. And removed themes fall back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ThemeContrastTest {

    private val app get() = ApplicationProvider.getApplicationContext<Context>()
    private val prefs get() = app.getSharedPreferences("rf_sentinel_prefs", Context.MODE_PRIVATE)

    private fun Context.color(attr: Int): Int {
        val v = TypedValue()
        assertTrue(resources.getResourceName(attr), theme.resolveAttribute(attr, v, true))
        return if (v.resourceId != 0) ContextCompat.getColor(this, v.resourceId) else v.data
    }

    private fun ratio(fg: Int, bg: Int) = ColorUtils.calculateContrast(ColorUtils.compositeColors(fg, bg), bg)

    @Test
    fun everyBuiltInThemeIsReadable() {
        val failed = mutableListOf<String>()
        for (t in ThemeManager.builtIn) for (mode in if (t.night == null) listOf(false, true) else listOf(t.night)) {
            RuntimeEnvironment.setQualifiers(if (mode) "+night" else "+notnight")
            prefs.edit().putString("app_theme", t.name).commit()
            val c = ContextThemeWrapper(app, t.style)
            var worst = 99.0
            var worstWhat = ""
            fun check(what: String, fg: Int, bg: Int, min: Double) {
                val r = ratio(fg, bg)
                if (r / min < worst) { worst = r / min; worstWhat = "$what %.2f (needs $min)".format(r) }
                if (r < min) failed += "${t.name} night=$mode: $what %.2f < $min".format(r)
            }
            val surfaces = listOf("background" to c.color(android.R.attr.colorBackground),
                "surface" to c.color(com.google.android.material.R.attr.colorSurface))
            for ((where, bg) in surfaces) {
                check("main text on $where", c.color(android.R.attr.textColorPrimary), bg, 4.5)
                check("secondary text on $where", c.color(android.R.attr.textColorSecondary), bg, 4.5)
                check("accent on $where", c.color(R.attr.rfAccent), bg, 4.5)
                check("headers and switches on $where", c.color(com.google.android.material.R.attr.colorSecondary), bg, 4.5)
                for (k in Category.entries) {
                    check("${k.name} text on $where", DeviceRows.legible(c, k.colorArgb), bg, 4.5)
                    check("${k.name} radar blip on $where", DeviceRows.legible(c, k.colorArgb, 0.3f), bg, 3.0)
                }
            }
            check("text on accent", c.color(R.attr.rfOnAccent), c.color(R.attr.rfAccent), 4.5)
            for (k in Category.entries) check("${k.name} alert fill", ThemeManager.onSolid(c), ThemeManager.solid(c, k.colorArgb), 4.5)
            println("CONTRAST ${t.name} night=$mode worst: $worstWhat")
        }
        assertTrue(failed.joinToString("\n"), failed.isEmpty())
    }

    @Test
    fun removedThemesFallBackToSystemDefault() {
        for (old in listOf("AMBER", "SYNTHWAVE", "TACTICAL", "BLUEPRINT")) {
            prefs.edit().clear().putString("app_theme", old).commit()
            assertEquals(ThemeManager.AppTheme.SYSTEM, ThemeManager.current(app))
            // The same name coming back from a backup or shared settings file.
            val file = SettingsBackup.create(app)
            prefs.edit().clear().commit()
            SettingsBackup.restore(app, file)
            assertEquals(old, prefs.getString("app_theme", null))
            assertEquals(ThemeManager.AppTheme.SYSTEM, ThemeManager.current(app))
        }
    }
}
