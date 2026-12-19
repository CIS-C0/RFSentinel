package com.rfsentinel.app.esp

import com.google.gson.JsonParser
import com.rfsentinel.app.detect.CellAnalyzer

/**
 * NoModem's receive-only LTE cell scanner (github.com/jonathanmuller/NoModem, AGPL-3.0) on an ESP32-S3: its Wi-Fi
 * radio, past the Wi-Fi modem, tuned to LTE bands (about 1.84-2.78 GHz). Over USB it answers `scan` with one
 * `JSON {...}` line per cell it heard: what every phone reads before signing in, nothing sent by the board.
 */
object CellScan {

    /** Set by the scan service: the cells of each finished scan. */
    @Volatile var listener: ((List<CellAnalyzer.Cell>) -> Unit)? = null

    /** Its answer to `xtal` (stored crystal or not), or its prompt. */
    fun recognises(text: String) = text.contains("xtal:") || text.contains("lte> ")

    /** One `JSON {...}` line as a cell; null for any other line, or a cell whose system info wasn't read. */
    fun parse(line: String): CellAnalyzer.Cell? {
        val at = line.indexOf("JSON {")
        if (at < 0) return null
        val o = runCatching { JsonParser.parseString(line.substring(at + 5)).asJsonObject }.getOrNull() ?: return null
        val plmn = o.getAsJsonArray("plmn")?.firstOrNull()?.asString?.split('-')
        return CellAnalyzer.Cell(
            rat = CellAnalyzer.Rat.LTE, registered = false,
            mcc = plmn?.getOrNull(0), mnc = plmn?.getOrNull(1),
            area = o.get("tac")?.asInt, cellId = o.get("cell_id")?.asLong, dbm = null,
            pci = o.get("pci")?.asInt,
            operator = "ESP32 scan ${o.get("mhz")?.asString ?: "?"} MHz"
        )
    }

    /** A cell broadcasting a test network code: real operators never do, some IMSI catchers and lab gear do. */
    fun testNetwork(c: CellAnalyzer.Cell): CellAnalyzer.Anomaly? {
        if (c.mcc !in CellAnalyzer.TEST_MCC) return null
        return CellAnalyzer.Anomaly(
            "scan-test-plmn:${c.key}", "Test network code on a nearby cell",
            "The ESP32 cell scanner heard an LTE cell (PCI ${c.pci ?: "?"}) broadcasting network ${c.mcc}-${c.mnc}. " +
                "MCC ${c.mcc} is reserved for test networks and lab equipment: real operators never use it, but some IMSI catchers do.",
            80
        )
    }
}
