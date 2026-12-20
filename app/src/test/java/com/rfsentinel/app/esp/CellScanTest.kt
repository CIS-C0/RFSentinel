package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CellScanTest {
    // Format from NoModem's scan.c (example values from its README).
    private val full = """JSON {"mhz":2140.0,"band":1,"pci":37,"duplex":"FDD","cp":"normal","signal_db":-47.8,"snr_db":9.6,"prb":50,"ports":2,"offset_hz":-35,"xtal_ppb":9636,"plmn":["001-01","999-99"],"tac":4321,"cell_id":26113,"barred":false}"""
    private val noSib = """JSON {"mhz":2145.0,"band":1,"pci":211,"duplex":"FDD","cp":"normal","signal_db":-55.2,"snr_db":4.1}"""

    @Test fun parsesACellWithSystemInfo() {
        val c = CellScan.parse(full)!!
        assertEquals("001", c.mcc); assertEquals("01", c.mnc)
        assertEquals(4321, c.area); assertEquals(26113L, c.cellId); assertEquals(37, c.pci)
    }

    @Test fun cellWithoutSib1HasNoId() {
        val c = CellScan.parse(noSib)!!
        assertNull(c.cellId); assertNull(c.mcc); assertEquals(211, c.pci)
    }

    @Test fun otherLinesAreIgnored() {
        assertNull(CellScan.parse("scan: cell at 2140.0 MHz PCI 37"))
        assertNull(CellScan.parse("JSON {broken"))
    }

    @Test fun testNetworkCodeIsFlagged() {
        assertNotNull(CellScan.testNetwork(CellScan.parse(full)!!))
        assertNull(CellScan.testNetwork(CellScan.parse(full.replace("001-01", "302-720"))!!))
    }

    private fun cell(tac: Int, id: Long, plmn: String = "302-720", pci: Int = 1) =
        CellScan.parse(full.replace("001-01", plmn).replace("\"tac\":4321", "\"tac\":$tac").replace("\"cell_id\":26113", "\"cell_id\":$id").replace("\"pci\":37", "\"pci\":$pci"))!!

    @Test fun reservedIdentityIsFlagged() {
        assertNotNull(CellScan.reserved(cell(65535, 5)))
        assertNotNull(CellScan.reserved(cell(100, 0)))
        assertNull(CellScan.reserved(cell(100, 5)))
    }

    @Test fun oddAreaAmongNeighboursIsFlagged() {
        val area = listOf(cell(100, 1), cell(100, 2), cell(100, 3))
        assertEquals(1, CellScan.oddArea(area + cell(777, 4)).size)
        assertEquals(0, CellScan.oddArea(area + cell(101, 4, plmn = "302-610")).size) // another network
        assertEquals(0, CellScan.oddArea(listOf(cell(100, 1), cell(200, 2), cell(300, 3), cell(777, 4))).size) // a border
    }

    @Test fun clonedCellIsFlaggedThenAdopted() {
        val w = CellScan.Watch()
        assertEquals(0, w.check(listOf(cell(100, 9))).size)
        assertEquals(1, w.check(listOf(cell(555, 9))).count { it.key.startsWith("scan-clone") })
        repeat(3) { w.check(listOf(cell(555, 9))) } // persisted: a re-planned network
        assertEquals(0, w.check(listOf(cell(555, 9))).size)
    }

    @Test fun recognisesTheScanner() {
        assert(CellScan.recognises("xtal: nothing stored yet; a scan that finds a cell measures it"))
        assert(!CellScan.recognises("help"))
    }
}
