package com.rfsentinel.app.detect

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PoliceSsidTest {

    @Test
    fun axonFleetNamesMatch() {
        val axon = SignatureEngine.policeVehicleSsid("Axon12-5g")!!
        assertEquals(Category.PUBLIC_SAFETY, axon.category)
        assertTrue(axon.confidence >= 80)
        assertTrue(SignatureEngine.policeVehicleSsid("AXON 304 5G")!!.confidence >= 80)
        val number = SignatureEngine.policeVehicleSsid("8554-5g")!!
        assertTrue(number.confidence < 50) // weak alone
    }

    @Test
    fun zteAxonPhonesAreNotAxonFleet() {
        for (n in listOf("Axon 30 5G", "AXON 10 5G", "axon 40 5g")) assertTrue(n, SignatureEngine.policeVehicleSsid(n)!!.confidence < 50)
        for (n in listOf("Axon30-5g", "Axon 304 5G", "Axon 31 5G")) assertTrue(n, SignatureEngine.policeVehicleSsid(n)!!.confidence >= 80)
    }

    @Test
    fun jokesAndCarsAreNotPolice() {
        for (n in listOf("Nissan Patrol", "Ski Patrol 2", "Police surveillance van", "Totally Not Police", "Neighbourhood Patrol"))
            assertNull(n, SignatureEngine.policeVehicleSsid(n))
        assertTrue(SignatureEngine.namesPolice("Polski Patrol 4"))
    }

    @Test
    fun aHintInTheNameCountsForLessOnAHomeRouter() {
        fun weigh(name: String, mac: String) = VehicleRouter.weigh(SignatureEngine.policeVehicleSsid(name)!!, name, mac).confidence
        // The makers' own blocks, from the address table; "02"-type addresses are a router's extra networks.
        val sierra = block("Sierra Wireless"); val home = block("TP-LINK")
        assertEquals(45, weigh("8554-5g", sierra)); assertEquals(45, weigh("8554-5g", extra(sierra)))
        assertEquals(25, weigh("8554-5g", home)); assertEquals(25, weigh("8554-5g", "02:00:00:00:00:01"))
        assertEquals(45, weigh("Town PD", sierra)); assertEquals(30, weigh("Town PD", home))
        // No maker to go by: a unit name keeps its weight, bare initials don't.
        assertEquals(45, weigh("PD_Unit4", "02:00:00:00:00:01")); assertEquals(30, weigh("Jones-PD", "02:00:00:00:00:01"))
        assertEquals(45, weigh("Sheriff PD", "02:00:00:00:00:01"))
    }

    @Test
    fun aVehicleRoutersExtraNetworkAndABridgeInTheCarAreRecognised() {
        fun hits(name: String, mac: String, caps: String = "[RSN-PSK+SAE-CCMP][ESS]", client: Boolean = false) = VehicleRouter.refine(emptyList(),
            Advert(mac, Advert.Source.WIFI, -60, name, wifi = Advert.WifiInfo(2437, caps, null, emptyList(), client = client)))
        val sierra = block("Sierra Wireless"); val bridge = block("silex"); val home = block("TP-LINK")
        assertEquals(55, hits("ABC-Veh", extra(sierra)).single().confidence)
        assertEquals(50, hits("ABC-Veh", bridge).single().confidence)
        assertTrue("open: a machine's setup network", hits("ABC-Veh", bridge, "[ESS]").single().confidence < 50)
        for ((n, m) in listOf("ABC-Veh" to home, "ABC-Veh" to "02:00:00:00:00:01", "Bus-Veh" to bridge, "Printer 4" to bridge, "ABC-Fleet" to bridge))
            assertTrue("$n $m", hits(n, m).isEmpty())
        // A name with a police word has its own match: one fact, one match.
        assertTrue(hits("abc-police", bridge).isEmpty())
        // Away from its car's network it asks for it.
        assertEquals(45, VehicleRouter.seeking(bridge, listOf("Guest", "ABC-Veh"))!!.confidence)
        assertNull(VehicleRouter.seeking(home, listOf("ABC-Veh"))); assertNull(VehicleRouter.seeking(bridge, listOf("Guest")))
    }

    private val table by lazy { java.io.File("src/main/assets/vendors/oui.tsv").readLines().filter { '\t' in it && !it.startsWith("#") } }
    /** A made-up address in one of [maker]'s blocks. */
    private fun block(maker: String): String {
        VendorDb.load { java.io.File("src/main/assets", it).inputStream() }
        val hex = table.first { it.substringAfter('\t').contains(maker, ignoreCase = true) && it.substringBefore('\t').length == 6 }.substringBefore('\t')
        return hex.chunked(2).joinToString(":") + ":00:00:01"
    }
    private fun extra(mac: String) = "%02X".format(mac.take(2).toInt(16) or 2) + mac.drop(2)

    @Test
    fun cradlepointDefaultsMatch() {
        assertTrue(SignatureEngine.policeVehicleSsid("IBR900-3ab") != null)
        assertTrue(SignatureEngine.policeVehicleSsid("IBR1700-1F2-5g") != null)
        assertTrue(SignatureEngine.policeVehicleSsid("R1900-c0d") != null)
    }

    @Test
    fun emergencyNamesMatchAsWholeWords() {
        for (name in listOf("SHERIFF-12", "PD_Unit4", "K9-12", "Patrol 7"))
            assertTrue(name, SignatureEngine.policeVehicleSsid(name)!!.confidence < 50) // weak alone
        // Fire and EMS vehicles, and words they share with police, aren't flagged.
        for (name in listOf("Medic 7", "Engine12 FD", "FIRE-3", "EMS_Unit2", "Ambulance 4", "Rescue1", "MDT-4", "Dispatch 2"))
            assertNull(name, SignatureEngine.policeVehicleSsid(name))
        // A familiar router named for an agency still alerts: the name match isn't a router-only match.
        assertTrue(!FixedRouter.routerOnly(listOf(SignatureEngine.policeVehicleSsid("SHERIFF-12")!!)))
    }

    @Test
    fun ordinaryNetworksDont() {
        for (name in listOf("NETGEAR42-5G", "Home-5G", "papillon", "Axon", "IBR900", "MBR1400-3e2", "5g", "1-5g",
                "Firefly", "Spdnet", "Remedics", "Patrolla"))
            assertNull(name, SignatureEngine.policeVehicleSsid(name))
    }

    @Test
    fun ignoredNamesMatchWhereAWordStartsAndNeverHidePolice() {
        val words = listOf("ATT", "Rogers", "Virgin")
        for (name in listOf("ATT4ia9c2", "Rogers-5G", "MyRogers", "rogers home", "Virgin Hub 7"))
            assertTrue(name, SignatureEngine.ignoredSsid(name, words))
        // Inside another word: not ignored, as a plain contains would.
        for (name in listOf("SEATTLE-FLEET", "Seattle12", "Matt's iPhone", "PATTERSON"))
            assertTrue(name, !SignatureEngine.ignoredSsid(name, words))
        // A name that also says police stays flagged.
        for (name in listOf("SEATTLE-PD", "ATT-PD-12", "Virginia State Police", "Rogers Sheriff 3"))
            assertTrue(name, !SignatureEngine.ignoredSsid(name, words))
    }

    @Test
    fun pdInsideASerialOrACartoonIsNotPolice() {
        for (name in listOf("AB36PD", "Living-2PD", "Paw Patrol", "PAW_PATROL 2", "pawpatrol"))
            assertTrue(name, !SignatureEngine.namesPolice(name))
        for (name in listOf("PD12", "PD-12", "Town PD", "police69", "12Sheriff", "Patrol 7"))
            assertTrue(name, SignatureEngine.namesPolice(name))
    }
}
