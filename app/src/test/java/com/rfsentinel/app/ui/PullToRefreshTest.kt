package com.rfsentinel.app.ui

import com.rfsentinel.app.detect.AddressType
import com.rfsentinel.app.detect.Advert
import com.rfsentinel.app.esp.HeardBy
import com.rfsentinel.app.service.DeviceRegistry
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pulling the list down: what leaves it, and what comes back when. */
class PullToRefreshTest {
    private val pull = 10_000_000L

    @After fun reset() { LiveWindow.clearedAt = 0L; LiveWindow.wifiResultAt = 0L; LiveWindow.wifiRefusedAt = 0L; HeardBy.peerMesh.clear() }

    private fun snap(lastSeen: Long, source: Advert.Source = Advert.Source.BLE) = DeviceRegistry.Snapshot(
        "AA:BB:CC:00:00:01", source, setOf(source), null, null, "", emptyList(), emptyList(), -70, -70, 0.0,
        AddressType.entries.first(), lastSeen, lastSeen, 1, null, false, null, null, emptyList(), emptyList(), null
    )

    @Test
    fun nothingIsClearedWithoutAPull() = assertFalse(LiveWindow.cleared(snap(pull - 60_000), pull))

    @Test
    fun bluetoothLeavesAtOnceAndComesBackWhenHeard() {
        LiveWindow.clearedAt = pull
        assertTrue(LiveWindow.cleared(snap(pull - 1), pull))
        assertFalse(LiveWindow.cleared(snap(pull + 300), pull + 300))
    }

    @Test
    fun wifiStaysWhenAndroidRefusesTheScanUntilTheNextAnswer() {
        LiveWindow.clearedAt = pull
        val old = snap(pull - 5_000, Advert.Source.WIFI)
        assertTrue("asked", LiveWindow.cleared(old, pull + 1))
        LiveWindow.wifiRefusedAt = pull + 10
        assertFalse("refused", LiveWindow.cleared(old, pull + 20))
        LiveWindow.wifiResultAt = pull + 15_000
        assertTrue("answered without it", LiveWindow.cleared(old, pull + 15_001))
    }

    @Test
    fun wifiComesBackWhenNoAnswerComes() {
        LiveWindow.clearedAt = pull
        assertFalse(LiveWindow.cleared(snap(pull - 5_000, Advert.Source.WIFI), pull + 10_001))
    }

    @Test
    fun whatComesOverTheMeshStays() {
        LiveWindow.clearedAt = pull
        HeardBy.peerMesh.mark("AA:BB:CC:00:00:01", pull - 60_000)
        assertFalse(LiveWindow.cleared(snap(pull - 60_000), pull))
    }
}
