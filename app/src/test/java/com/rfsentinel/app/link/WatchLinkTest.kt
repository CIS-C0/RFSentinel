package com.rfsentinel.app.link

import com.rfsentinel.app.detect.Category
import com.rfsentinel.app.detect.Hit
import com.rfsentinel.app.ui.AlertCards
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.ConscryptMode(org.robolectric.annotation.ConscryptMode.Mode.OFF)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class WatchLinkTest {
    private val now = System.currentTimeMillis()
    private fun device(mac: String, hits: List<Hit>) = com.rfsentinel.app.service.DeviceRegistry.Snapshot(
        mac, com.rfsentinel.app.detect.Advert.Source.BLE, setOf(com.rfsentinel.app.detect.Advert.Source.BLE), null, null, "Phone", emptyList(), hits, -60, -60, 20.0,
        com.rfsentinel.app.detect.AddressType.entries.first(), now, now, 1, null, false, null, null, emptyList(), emptyList(), null)
    private val card = AlertCards.Card("k", null, "Body camera", "", Category.BODY_CAM, 90, false, -60, null, null, 7L)

    /** What the watch app's PhoneStateTest reads. */
    @Test fun saysWhatIsFlagged() {
        val devices = listOf(device("02:00:00:00:00:01", emptyList()), device("02:00:00:00:00:02", listOf(HIT)))
        val o = JSONObject(WatchLink.line(devices, quiet = false, discreet = false, alert = card))
        assertEquals(2, o.getInt("near")); assertEquals(1, o.getInt("flagged")); assertTrue(o.getBoolean("scan"))
        assertEquals(HIT.label, o.getJSONArray("rows").getJSONObject(0).getString("t"))
        assertEquals("Body camera", o.getJSONObject("alert").getString("t")); assertEquals(7L, o.getJSONObject("alert").getLong("id"))
        assertFalse("one line", '\n' in o.toString())
    }

    @Test fun discreetSaysOnlyHowMany() {
        val line = WatchLink.line(listOf(device("02:00:00:00:00:02", listOf(HIT))), quiet = true, discreet = true, alert = card)
        assertFalse(HIT.label in line); assertFalse("Body camera" in line); assertFalse(card.category.title in line)
        assertEquals(1, JSONObject(line).getInt("flagged"))
    }

    private companion object { val HIT = Hit(Category.BODY_CAM, "Test camera", 90, "made up", "test") }
}
