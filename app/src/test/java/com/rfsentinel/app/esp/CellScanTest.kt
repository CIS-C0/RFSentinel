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

    @Test fun recognisesTheScanner() {
        assert(CellScan.recognises("xtal: nothing stored yet; a scan that finds a cell measures it"))
        assert(!CellScan.recognises("help"))
    }
}
