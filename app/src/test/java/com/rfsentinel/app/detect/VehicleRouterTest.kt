package com.rfsentinel.app.detect

import com.rfsentinel.app.detect.VehicleRouter.Use
import com.rfsentinel.app.oui.OuiEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VehicleRouterTest {

    private val sierra = Hit(Category.PUBLIC_SAFETY, "Sierra Wireless AirLink vehicle gateway (police / EMS / fleet, traffic signals)", 40, "prefix", "IEEE")
    private val cradlepoint = Hit(Category.PUBLIC_SAFETY, "Cradlepoint vehicle router - police cars, buses, stores, traffic-signal cabinets", 35, "prefix", "IEEE")
    private val inseego = Hit(Category.PUBLIC_SAFETY, "Inseego (Novatel) vehicle radio / MiFi (reported in public-safety vehicles)", 40, "prefix", "IEEE")
    private val own = Hit(Category.CUSTOM, "My Cradlepoint", 100, "prefix", OuiEntry.YOURS)

    /** HE Capabilities (WiFi 6) and a VHT stream map: 0xAA = four streams, 0xFA = two. */
    private fun ax(streams: Int) = listOf(255 to byteArrayOf(35, 0),
        191 to byteArrayOf(0, 0, 0, 0, (if (streams == 4) 0xAA else 0xFA).toByte(), 0xFF.toByte()))

    private fun ap(name: String?, ies: List<Pair<Int, ByteArray>> = emptyList(), client: Boolean = false) =
        Advert("02:00:00:00:00:01", Advert.Source.WIFI, -60, name, wifi = Advert.WifiInfo(2437, "[RSN-PSK][ESS]", null, ies, client = client))

    private fun score(maker: Hit, name: String?, ies: List<Pair<Int, ByteArray>> = emptyList()): Int {
        val a = ap(name, ies)
        return EvidenceFusion.fuse(VehicleRouter.refine(SignatureEngine.classify(a) + maker, a)).first().confidence
    }

    @Test
    fun namesSayWhatTheRouterRidesIn() {
        for (n in listOf("ABC-Veh", "ABC_VEH12", "AbcVehicle", "XY-MDT-5G", "Cruiser 12", "abc-police", "PD_Unit4", "Public Safety 3", "PublicSafety-WiFi"))
            assertEquals(n, Use.FLEET_CAR, VehicleRouter.use(n))
        for (n in listOf("ABC-Flotte", "Abc Fleet", "Unit 12")) assertEquals(n, Use.FLEET, VehicleRouter.use(n))
        for (n in listOf("Bus 1234", "Circuit12", "CityTransit", "Truck-7", "Camion12", "ABC Transport", "Public-0a1", "Store_Guest", "E100-0a1", "AER2200-1f0"))
            assertEquals(n, Use.ORDINARY, VehicleRouter.use(n))
        for (n in listOf("MiFi8000-0A1B", "MiFi7000-Guest-0A1B", "INS-M2000-0A1B", "M3000-0A1B")) assertEquals(n, Use.HOTSPOT, VehicleRouter.use(n))
        // Words inside other words, and plain names, say nothing.
        for (n in listOf(null, "", "AB0100", "Vehement", "Carol", "Busby", "Scarlet", "IBR900-3ab")) assertEquals(n, Use.UNKNOWN, VehicleRouter.use(n))
    }

    @Test
    fun aFleetCarNetworkAlertsOnItsOwn() {
        // The default threshold is 50.
        assertTrue(score(sierra, "ABC-Veh") >= 50)
        assertTrue(score(cradlepoint, "ABC-Veh") >= 50)
        assertTrue(score(sierra, "ABC-Veh", ax(4)) > score(sierra, "ABC-Veh"))
        assertTrue(score(cradlepoint, "abc-police") >= 50)
    }

    @Test
    fun whatOtherFleetsHaveTooStaysUnderTheThreshold() {
        for (m in listOf(sierra, cradlepoint)) for (n in listOf(null, "AB0100", "ABC-Fleet", "IBR600C-0a1")) assertTrue("$n", score(m, n) < 50)
        // The first-responder model alone: buses have it too. With a fleet's name it's enough.
        assertTrue(score(sierra, null, ax(4)) in 41..49)
        assertEquals(40, score(sierra, null, ax(2)))
        assertEquals("only the AirLink ones", 35, score(cradlepoint, null, ax(4)))
        assertTrue(score(sierra, "ABC-Fleet", ax(4)) >= 50)
    }

    @Test
    fun busesCompaniesAndHotspotsAreLowered() {
        assertEquals(15, score(cradlepoint, "Circuit12"))
        assertEquals(15, score(sierra, "Bus-Veh 12", ax(4)))
        assertEquals(15, score(cradlepoint, "E300-0a1"))
        assertEquals(15, score(inseego, "MiFi8000-0A1B"))
        val a = ap("MiFi8000-0A1B")
        assertEquals("Inseego pocket hotspot", VehicleRouter.refine(listOf(inseego), a).single().label)
        // Still a router match: quiet near its usual spot.
        assertTrue(FixedRouter.routerOnly(VehicleRouter.refine(listOf(cradlepoint), ap("Bus 12"))))
        assertTrue(FixedRouter.routerOnly(VehicleRouter.refine(listOf(sierra), ap("ABC-Fleet", ax(4)))))
    }

    @Test
    fun yourEntriesClientsAndOtherGearAreLeftAlone() {
        assertEquals(listOf(own), VehicleRouter.refine(listOf(own), ap("Bus 12")))
        assertTrue(own in VehicleRouter.refine(listOf(own, cradlepoint), ap("Bus 12")))
        assertEquals(listOf(cradlepoint), VehicleRouter.refine(listOf(cradlepoint), ap("Bus 12", client = true)))
        val axon = Hit(Category.BODY_CAM, "Axon Enterprise (body cam)", 75, "", "")
        assertEquals(listOf(axon), VehicleRouter.refine(listOf(axon), ap("ABC-Veh")))
        // No vehicle router, no fleet match: a home network named "Veh".
        assertTrue(VehicleRouter.refine(emptyList(), ap("ABC-Veh")).isEmpty())
    }

    @Test
    fun onlyRealKitMakesAPatrolCar() {
        fun role(hits: List<Hit>, vendor: String?, name: String?) = PatrolCluster.roleOf(hits, vendor, name)
        assertEquals("vehicle cellular router", role(listOf(sierra), "Sierra Wireless, ULC", "ABC-Veh"))
        assertNull(role(emptyList(), "Inseego Wireless, Inc", "MiFi8000-0A1B"))
        assertNull(role(emptyList(), "CradlePoint, Inc", "Bus 12"))
        // Zebra's access points, scanners and tablets aren't printers.
        assertNull(role(listOf(Hit(Category.MOBILE_PRINTER, "Zebra Technologies (store handhelds, scanners, printers)", 10, "", "")), "Zebra Technologies Inc.", "Stock"))
        fun zebra(serial: String) = SignatureEngine.classify(Advert("02:00:00:00:00:02", Advert.Source.BLE, -60, serial, serviceUuids = listOf(Advert.uuid16(0xFE79))))
        assertEquals("in-car ticket printer", role(zebra("XXRBN000000001"), "Texas Instruments", "XXRBN000000001"))
        assertEquals("mobile printer", role(zebra("XXQLJ000000001"), "Texas Instruments", "XXQLJ000000001"))
    }

    @Test
    fun aTicketPrinterNeedsARouterThatMoves() {
        val now = 60_000L
        fun wave(offset: Int) = (0 until 60).map { s -> s * 1000L to offset + (8 * kotlin.math.sin(s / 5.0)).toInt() }
        fun group(second: String, fixed: Boolean = false) = PatrolCluster.groups(listOf(
            PatrolCluster.Member("02:00:00:00:00:01", "in-car ticket printer", 0, now, wave(-70)),
            PatrolCluster.Member("02:00:00:00:00:02", second, 0, now, wave(-75), fixed)), now)
        assertTrue(group("vehicle cellular router").single().confidence >= 50)
        assertTrue("the shop's own router", group("vehicle cellular router", fixed = true).isEmpty())
        assertTrue("a stockroom has both", group("two-way radio").isEmpty())
        assertFalse(PatrolCluster.isVehicle(setOf("in-car ticket printer", "mobile printer")))
        assertEquals("a known fixed router still adds to police gear", 2, group("body camera", fixed = true).single().roles.size)
    }
}
