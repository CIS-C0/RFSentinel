package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnBoardsTest {
    private val espressif = "Espressif Inc."

    @Test
    fun fromItsBluetoothAddressEveryAddressOfTheChip() {
        val f = OwnBoards.family("02:00:00:00:01:01", -2, espressif).let { it + OwnBoards.family("00:00:00:00:01:01", -2, espressif) }
        for (last in listOf("00:FF", "01:00", "01:01", "01:02")) {
            assertTrue(last, "00:00:00:00:$last" in f)
            assertTrue(last, "02:00:00:00:$last" in f) // its own network, on chips given two addresses
        }
        assertEquals(8, f.size)
    }

    @Test
    fun fromItsWifiAddressOverUsbAndNeverTheNeighbours() {
        val f = OwnBoards.family("00:00:00:00:01:10", 0, espressif)
        assertTrue("00:00:00:00:01:12" in f)
        assertTrue("00:00:00:00:01:0F" !in f && "00:00:00:00:01:14" !in f)
    }

    @Test
    fun anotherMakersBoardIsOnlyItself() {
        assertEquals(setOf("C0:00:00:00:01:10"), OwnBoards.family("c0:00:00:00:01:10", -2, null))
        assertEquals(emptySet<String>(), OwnBoards.family("nonsense", -2, espressif))
    }
}
