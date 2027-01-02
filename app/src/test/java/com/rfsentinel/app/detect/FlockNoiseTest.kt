package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FlockNoiseTest {

    private val liteon = Hit(Category.ALPR, "Liteon module seen on Flock cameras (community list)", 35,
        "Address is in the watchlisted block 12:34:56", "flock-you")
    private val fsName = Hit(Category.ALPR, "Flock Safety device", 70,
        "Name pattern \"FS-<hex>\" (generic white-label prefix - verify)", "test")
    private val penguin = Hit(Category.ALPR, "Flock Safety device", 70, "Name pattern \"Penguin-<digits>\"", "test")

    @Test
    fun namedGadgetsLoseTheModulePrefixMatch() {
        for (name in listOf("PHANTOM", "ClickShare-Room", "SILENCE-1234567", "Brompton_Elec", "RGB smart bulb"))
            assertTrue(name, FlockNoise.filter(listOf(liteon), name, flockRegion = true).isEmpty())
        // No name, or a Flock-style one: still a (weak) clue.
        assertEquals(1, FlockNoise.filter(listOf(liteon), null, true).size)
        assertEquals(1, FlockNoise.filter(listOf(liteon), "Penguin-1234567890", true).size)
        assertEquals(1, FlockNoise.filter(listOf(liteon), "FS Ext Battery", true).size)
    }

    @Test
    fun outsideFlocksMarketNoFlockMatchCounts() {
        assertTrue(FlockNoise.filter(listOf(liteon, fsName), null, flockRegion = false).isEmpty())
        val raven = Hit(Category.AUDIO_SENSOR, "Flock Raven audio / gunshot sensor", 80, "", "")
        val axon = Hit(Category.BODY_CAM, "Axon body camera", 75, "", "")
        assertEquals(listOf(axon), FlockNoise.filter(listOf(liteon, fsName, penguin, raven, axon), "Penguin-1234567890", false))
        assertEquals(listOf(penguin), FlockNoise.filter(listOf(penguin), "Penguin-1234567890", true))
        assertEquals(1, FlockNoise.filter(listOf(fsName), "FS-ABC123", flockRegion = true).size)
        val shape = Hit(Category.ALPR, "Possible Flock camera (probe shape)", 35, "", "")
        assertTrue(FlockNoise.filter(listOf(shape), null, flockRegion = false).isEmpty())
        assertEquals(1, FlockNoise.filter(listOf(shape), null, flockRegion = true).size)
    }

    @Test
    fun probeClueOnADeviceThatNamesItselfStaysListedButWeak() {
        for (label in listOf("Possible Flock camera (probe request)", "Flock Safety camera (probe request)", "Possible Flock camera (probe shape)")) {
            val probe = Hit(Category.ALPR, label, 60, "", "")
            assertEquals(FlockNoise.NAMED, FlockNoise.filter(listOf(probe), "Living room TV", true).single().confidence)
            for (name in listOf(null, " ", "Penguin-1234567890", "FS-ABC123"))
                assertEquals(60, FlockNoise.filter(listOf(probe), name, true).single().confidence)
        }
        assertEquals(70, FlockNoise.filter(listOf(penguin), "Living room TV", true).single().confidence) // not a probe clue
    }

    @Test
    fun aDeviceThatUsesANetworkIsNoCamera() {
        val probe = Hit(Category.ALPR, "Possible Flock camera (probe request)", 60, "", "")
        val board = Hit(Category.ALPR, "Possible Flock camera (wildcard probe)", 60, "", "")
        fun score(h: Hit, bssid: String? = null, bytes: Long = 0, rare: Boolean = false, run: ProbeBehaviour.Run? = null) = FlockNoise.filter(listOf(h), null, true,
            wifi = Advert.WifiInfo(2437, "", null, emptyList(), client = true, bssid = bssid, dataBytes = bytes, probeRun = run), flockRare = rare).single().confidence
        for (h in listOf(probe, board)) {
            assertEquals(60, score(h))
            assertEquals(FlockNoise.NAMED, score(h, bssid = "02:00:00:00:00:09"))
            assertEquals(FlockNoise.NAMED, score(h, bytes = 4_000))
            // Canada alone: listed, and a strong match still alerts.
            assertEquals(FlockNoise.RARE, score(h, rare = true))
            assertEquals("probing without pause", 60, score(h, rare = true, run = ProbeBehaviour.Run(100, 0, 400_000, 50)))
        }
        assertEquals(70, score(penguin, rare = true))
    }

    @Test
    fun theSameChipIsNotASecondClue() {
        val probe = Hit(Category.ALPR, "Possible Flock camera (probe request)", 60, "", "")
        val module = Hit(Category.ALPR, "Liteon module seen on Flock cameras (community list)", 35, "", "")
        assertEquals(60, EvidenceFusion.fuse(listOf(probe, module)).first().confidence)
        // Two lists with the same address block are one fact too; a name on top of it is a second.
        val a = Hit(Category.PUBLIC_SAFETY, "A", 50, "Address starts with the watchlisted prefix 02:00:00", "x")
        val b = Hit(Category.PUBLIC_SAFETY, "B", 50, "Address starts with the watchlisted prefix 02:00:00", "y")
        val c = Hit(Category.PUBLIC_SAFETY, "C", 50, "Name \"c\"", "z")
        assertEquals(50, EvidenceFusion.fuse(listOf(a, b)).first().confidence)
        assertTrue(EvidenceFusion.fuse(listOf(a, b, c)).first().confidence > 50)
    }

    @Test
    fun flockSwitchOffDropsOnlyFlockPlateCameras() {
        val raven = Hit(Category.AUDIO_SENSOR, "Flock Raven audio / gunshot sensor", 80, "", "")
        val other = Hit(Category.ALPR, "Motorola Vigilant plate reader", 70, "", "")
        val kept = FlockNoise.filter(listOf(fsName, penguin, raven, other), null, flockRegion = true, flockCameras = false)
        assertEquals(listOf(raven, other), kept)
        assertEquals(1, FlockNoise.filter(listOf(fsName), "FS-ABC123", flockRegion = true, flockCameras = true).size)
    }

    @Test
    fun djiOsmoIsAnActionCameraNotADrone() {
        val osmo = SignatureEngine.classify(Advert("4C:43:F6:11:22:33", Advert.Source.BLE, -70, "OsmoNano-AB12"))
        assertTrue(osmo.none { it.category == Category.DRONE })
        assertEquals("DJI Osmo camera", osmo.first { it.category == Category.OTHER_CAMERA }.label)
        val drone = SignatureEngine.classify(Advert("4C:43:F6:11:22:34", Advert.Source.BLE, -70, "Mavic"))
        assertTrue(drone.any { it.category == Category.DRONE })
    }
}
