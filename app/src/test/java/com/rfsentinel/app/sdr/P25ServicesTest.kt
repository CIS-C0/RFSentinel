package com.rfsentinel.app.sdr

import com.rfsentinel.app.sdr.P25Services.Service
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P25ServicesTest {

    @Test
    fun aServiceTagDecidesThenTheName() {
        assertEquals(Service.LAW, P25Services.of("Law Dispatch", "Sector 4"))
        assertEquals(Service.LAW, P25Services.of("Law Talk", "Fire liaison"))
        for (tag in listOf("Fire Dispatch", "Fire-Tac", "EMS-Talk", "Public Works", "Transportation", "Security", "Utilities", "Hospital", "Schools"))
            assertEquals(tag, Service.OTHER, P25Services.of(tag, "Police annex"))
        // Shared by several services: the name says, or nobody knows.
        assertEquals(Service.LAW, P25Services.of("Multi-Dispatch", "Sample police"))
        assertEquals(Service.OTHER, P25Services.of("Interop", "Fire mutual aid"))
        assertEquals(Service.UNKNOWN, P25Services.of("Interop", "Channel 3"))
        assertEquals(Service.UNKNOWN, P25Services.of("", "Police / fire common"))
        assertEquals(Service.LAW, P25Services.of("", "XY_POL_GEN"))
        assertEquals(Service.LAW, P25Services.of("", "Transit police"))
        assertEquals(Service.UNKNOWN, P25Services.of("", "Polishing shop"))
        assertEquals(Service.UNKNOWN, P25Services.of("", ""))
    }

    @Test
    fun watchedNamesWinOverTheListAndAPatchCarriesPolice() {
        val list = listOf(P25Services.Entry(100, "Dispatch", Service.LAW), P25Services.Entry(200, "Buses", Service.OTHER)).associateBy { it.tg }
        val none = P25Log.Watched()
        assertEquals(Service.LAW, P25Services.of(100, none, list))
        assertEquals(Service.OTHER, P25Services.of(200, none, list))
        assertEquals(Service.UNKNOWN, P25Services.of(300, none, list))
        assertEquals(Service.LAW, P25Services.of(300, P25Log.watched("300 Sheriff north"), list))
        assertEquals(Service.LAW, P25Services.of(100, P25Log.watched("100"), list)) // watched without a name
        assertEquals(Service.LAW, P25Services.of(900, none, list, members = listOf(200, 100)))
        assertEquals(Service.UNKNOWN, P25Services.of(900, none, list, members = listOf(900, 200)))
    }

    @Test
    fun anUnlistedNumberBetweenTwoPoliceOnesIsProbablyPolice() {
        val list = listOf(P25Services.Entry(100, "North", Service.LAW), P25Services.Entry(105, "South", Service.LAW),
            P25Services.Entry(107, "Channel 3", Service.UNKNOWN), P25Services.Entry(110, "Buses", Service.OTHER)).associateBy { it.tg }
        val none = P25Log.Watched()
        assertTrue(P25Services.likelyLaw(103, none, list))
        assertFalse(P25Services.likelyLaw(106, none, list)) // next to one nobody could tell
        assertFalse(P25Services.likelyLaw(99, none, list)) // police on one side only
        assertFalse(P25Services.likelyLaw(107, none, list)) // listed: not guessed
        assertFalse(P25Services.likelyLaw(103, P25Log.watched("102 Fire east"), list))
        assertTrue(P25Services.likelyLaw(114, P25Log.watched("112 Police a\n116 Police b"), emptyMap()))
        assertFalse(P25Services.likelyLaw(103, none, emptyMap()))
        assertEquals(Service.UNKNOWN, P25Services.of(103, none, list)) // a guess never counts as known
    }

    @Test
    fun listsFromCsvACopiedTableAndPlainLines() {
        val csv = "Decimal,Hex,Alpha Tag,Mode,Description,Tag,Category\n100,64,PD 1,D,\"North, dispatch\",Law Dispatch,Sample\n200,c8,BUS,D,,Transportation,Sample\n"
        assertEquals(listOf(P25Services.Entry(100, "North, dispatch", Service.LAW), P25Services.Entry(200, "BUS", Service.OTHER)), P25Services.parse(csv))
        val copied = "Sample police\nDEC\tHEX\tMode\tAlpha Tag\tDescription\tTag\n100\t64\tTE\tPD 1\tNorth\tLaw Talk\nSample fire\nDEC\tHEX\tMode\tAlpha Tag\tDescription\tTag\n200\tc8\tT\tFD 1\tSouth\tFire-Tac"
        assertEquals(mapOf(100 to Service.LAW, 200 to Service.OTHER), P25Services.parse(copied).associate { it.tg to it.service })
        assertEquals(listOf(P25Services.Entry(100, "Sheriff dispatch", Service.LAW), P25Services.Entry(200, "Yard", Service.UNKNOWN)),
            P25Services.parse("100 Sheriff dispatch\n200 Yard\nnot a line\n99999 too big"))
        assertEquals(emptyList<P25Services.Entry>(), P25Services.parse(""))
        val e = P25Services.Entry(100, "North, dispatch", Service.LAW)
        assertEquals(e, P25Services.entry(P25Services.line(e)))
        assertNull(P25Services.entry("100\tPOLICE\tNorth"))
    }

    @Test
    fun radioReferenceTagsByNameOrNumber() {
        val xml = """<item><tgDec>100</tgDec><tgAlpha>A1</tgAlpha><tgDescr>North</tgDescr><tags><item><tagId>41</tagId><tagDescr>Law Dispatch</tagDescr></item></tags></item>
            <item><tgDec>200</tgDec><tgAlpha>A2</tgAlpha><tgDescr>South</tgDescr><tags><item><tagId>42</tagId><tagDescr></tagDescr></item></tags></item>
            <item><tgDec>300</tgDec><tgAlpha>A3</tgAlpha><tgDescr>East</tgDescr></item>"""
        assertEquals(setOf(42), RadioReference.unnamedTags(xml))
        assertEquals("Law Tac", RadioReference.parseTag("<return><item><tagId>42</tagId><tagDescr>Law Tac</tagDescr></item></return>"))
        assertEquals(listOf(Service.LAW, Service.LAW, Service.UNKNOWN), RadioReference.parseEntries(xml, mapOf(42 to "Law Tac")).map { it.service })
        // A tag nobody could name isn't guessed.
        assertEquals(Service.UNKNOWN, RadioReference.parseEntries(xml, emptyMap())[1].service)
    }

    @Test
    fun theSystemHeardIsPickedByRegionNetworkAndFrequencies() {
        val d = RadioReference.parseDetails(7, "<sCountry>Canada</sCountry><sysid><item><sysid>1A3</sysid><wacn>ABCDE</wacn></item></sysid>",
            "<siteFreqs><item><lcn>1</lcn><freq xsi:type=\"xsd:decimal\">851.0125</freq></item><item><freq>852.500000</freq></item></siteFreqs>")
        assertEquals(RadioReference.TrsDetails(7, "Canada", setOf(0xABCDE), listOf(851_012_500L, 852_500_000L)), d)
        val abroad = d.copy(sid = 8, country = "United States")
        val sameNetwork = d.copy(sid = 9, freqs = listOf(860_000_000L))
        val heard = listOf(851_012_500L)
        assertEquals(7, RadioReference.pick(listOf(d, abroad, sameNetwork), 0xABCDE, heard, setOf("global", "canada")))
        assertEquals(8, RadioReference.pick(listOf(d, abroad, sameNetwork), 0xABCDE, heard, setOf("global", "us")))
        // No region set and two that fit as well: not guessed.
        assertNull(RadioReference.pick(listOf(d, abroad), 0xABCDE, heard, setOf("global")))
        assertNull(RadioReference.pick(listOf(d), 0x12345, heard, setOf("canada")))
        // A site not listed yet, on the only system with that network and ID.
        assertEquals(9, RadioReference.pick(listOf(sameNetwork), 0xABCDE, heard, setOf("canada")))
        assertNull(RadioReference.pick(emptyList(), 0xABCDE, heard, emptySet()))
    }
}
