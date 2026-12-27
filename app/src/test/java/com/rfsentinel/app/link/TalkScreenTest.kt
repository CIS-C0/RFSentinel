package com.rfsentinel.app.link

import android.Manifest
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.rfsentinel.app.ui.SentinelLinkActivity
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

/** Push to talk on the Sentinel Link screen: off until turned on, and the microphone only asked for then. Narrow phone, large text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w320dp-h640dp-mdpi")
@ConscryptMode(ConscryptMode.Mode.OFF)
class TalkScreenTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @After fun tearDown() { LinkStore.leave(ctx); PushToTalk.clear() }

    private fun views(v: View): List<View> = listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    @Test
    fun offUntilTurnedOnThenAsksForTheMicrophone() {
        RuntimeEnvironment.setFontScale(2f)
        LinkStore.createGroup(ctx)
        val control = Robolectric.buildActivity(SentinelLinkActivity::class.java).setup()
        val screen = control.get()
        shadowOf(Looper.getMainLooper()).idle()
        fun all() = views(screen.window.decorView)
        val button = all().filterIsInstance<MaterialButton>().single { it.text == "Hold to talk" }
        val switch = all().filterIsInstance<SwitchMaterial>().single { it.text == "Talk to the linked phones" }
        assertFalse(LinkStore.talkOn(ctx)); assertFalse(switch.isChecked)
        assertEquals(View.GONE, button.visibility)
        assertNull(shadowOf(screen).lastRequestedPermission)

        switch.isChecked = true
        assertTrue(LinkStore.talkOn(ctx))
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), shadowOf(screen).lastRequestedPermission.requestedPermissions.toList())
        shadowOf(ctx).grantPermissions(Manifest.permission.RECORD_AUDIO)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, button.visibility)
        assertFalse(button.isEnabled) // nobody in reach

        // A clip heard is listed, and says when some of it is missing.
        val part = ByteArray(TalkCodec.PART_BYTES).also { for (i in it.indices step TalkCodec.FRAME) it[i] = 0x14 }
        PushToTalk.received(ctx, "Tablet", TalkClip(5, 0, listOf(part, null, part)))
        shadowOf(Looper.getMainLooper()).idle()
        val clip = all().filterIsInstance<TextView>().single { it.text.contains("Tablet, ") }
        assertTrue(clip.text.toString(), clip.text.endsWith("2 s, parts missing"))
        // Neither text is cut off.
        for (v in listOf(button, clip)) assertTrue("${v.text}", v.width <= 320 && v.height >= v.layout.height)

        // Held back: it stays unheard until it's tapped.
        assertNull(PushToTalk.unheard)
        LinkStore.setTalkHeld(ctx, true)
        PushToTalk.received(ctx, "Tablet", TalkClip(5, 1, listOf(part)))
        assertEquals(1L, PushToTalk.unheard!!.clip.time)
        PushToTalk.play(ctx, PushToTalk.unheard!!, asked = true)
        assertNull(PushToTalk.unheard)

        switch.isChecked = false
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(PushToTalk.clips.isEmpty())
        assertEquals(View.GONE, button.visibility)
        control.pause().stop().destroy()
    }

    @Test
    fun holdingRecordsAndLeavingTheScreenEndsIt() {
        LinkStore.createGroup(ctx)
        PushToTalk.hold(ctx) { }
        assertEquals("switched off", 0L, PushToTalk.recordingSince)
        LinkStore.setTalkOn(ctx, true)
        PushToTalk.hold(ctx) { }
        assertEquals("microphone not allowed", 0L, PushToTalk.recordingSince)
        shadowOf(ctx).grantPermissions(Manifest.permission.RECORD_AUDIO)
        val control = Robolectric.buildActivity(SentinelLinkActivity::class.java).setup()
        var said: String? = null
        var ended = false
        PushToTalk.hold(ctx) { said = it; ended = true }
        assertTrue(PushToTalk.recordingSince != 0L)
        control.pause()
        waitUntil { ended }
        assertEquals(0L, PushToTalk.recordingSince)
        assertTrue("$said", said != null)
    }

    private fun waitUntil(done: () -> Boolean) {
        val end = System.nanoTime() + 5_000_000_000
        while (!done()) {
            assertTrue("took too long", System.nanoTime() < end)
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
    }
}
