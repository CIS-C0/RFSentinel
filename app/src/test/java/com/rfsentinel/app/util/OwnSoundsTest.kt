package com.rfsentinel.app.util

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class OwnSoundsTest {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val uri = Uri.parse("content://sounds/1")

    @Test
    fun eachAlertHasItsOwnSound() {
        assertEquals(OwnSounds.Level.entries.toSet(),
            setOf(VoiceQueue.FOLLOWING, VoiceQueue.STRONG, VoiceQueue.PROBABLE, VoiceQueue.WEAK).map { OwnSounds.level(it) }.toSet())
        assertEquals(OwnSounds.Level.FOLLOWING, OwnSounds.level(VoiceQueue.FOLLOWING))
        assertEquals(OwnSounds.Level.WEAK, OwnSounds.level(VoiceQueue.WEAK))
    }

    @Test
    fun aFileThatIsNotSoundKeepsTheOneBefore() {
        val f = OwnSounds.file(app, OwnSounds.Level.STRONG)
        f.parentFile!!.mkdirs(); f.writeText("before")
        shadowOf(app.contentResolver).registerInputStream(uri, "not audio".byteInputStream())
        assertFalse(OwnSounds.set(app, OwnSounds.Level.STRONG, uri))
        assertEquals("before", f.readText())
        assertEquals("only the sound is left", listOf(f.name), f.parentFile!!.list()!!.toList())
        OwnSounds.clear(app, OwnSounds.Level.STRONG)
        assertNull(OwnSounds.name(app, OwnSounds.Level.STRONG))
        assertTrue(OwnSounds.play(app, AlertPlayer.alertSpeech(app), OwnSounds.Level.STRONG) == 0)
    }
}
