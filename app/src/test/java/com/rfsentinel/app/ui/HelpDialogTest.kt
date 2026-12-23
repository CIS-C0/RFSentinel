package com.rfsentinel.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HelpDialogTest {
    /** Help sends people to "Settings › X": a renamed section must be renamed there too. */
    @Test
    fun settingsNamedInHelpExist() {
        val layout = File("src/main/res/layout/activity_settings.xml").readText()
        val named = HelpDialog.QUESTIONS.flatMap { (_, text) ->
            Regex("Settings › ([A-Z][\\w &-]*?)(?= can |[.:\\n]| shows| ›|$)").findAll(text).map { it.groupValues[1] }
        }.toSet()
        assertTrue(named.toString(), named.size >= 4)
        val settings = File("src/main/java/com/rfsentinel/app/settings/SettingsActivity.kt").readText()
        for (n in named) assertTrue(n, Regex("addPage\\([A-Za-z0-9_\"]+, \"${Regex.escape(n)}\"").containsMatchIn(settings))
        assertTrue(layout.contains("android:text=\"Watchlist presets\""))
    }
}
