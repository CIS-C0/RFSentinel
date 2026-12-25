package com.rfsentinel.app.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BoardListTest {
    private val a = SavedBoard("AA:BB:CC:00:00:01", "Relay one", "0.4.0")
    private val b = SavedBoard("AA:BB:CC:00:00:02", "Node two")
    private val c = SavedBoard("AA:BB:CC:00:00:03", "Node three")

    @Test fun theSingleRadioOfOlderVersionsCarriesOver() {
        assertEquals(listOf(SavedBoard(a.address, "", "0.4.0")), BoardList.read(null, a.address, "0.4.0"))
        assertEquals(emptyList<SavedBoard>(), BoardList.read(null, null, null))
        assertEquals(emptyList<SavedBoard>(), BoardList.read(null, "", null))
        // Once there is a list, an emptied one stays empty: the old radio doesn't come back.
        assertEquals(emptyList<SavedBoard>(), BoardList.read("", a.address, "0.4.0"))
    }

    @Test fun savedAndReadBackTheSame() {
        assertEquals(listOf(a, b), BoardList.read(BoardList.write(listOf(a, b)), null, null))
        val odd = BoardList.read(BoardList.write(listOf(SavedBoard(a.address, "a|b\nc", "1|2"))), null, null).single()
        assertEquals(SavedBoard(a.address, "a b c", "1 2"), odd)
        assertEquals(listOf(a), BoardList.read("junk\n" + BoardList.write(listOf(a, a)), null, null))
    }

    @Test fun addsUpToTheCapAndRemovesWhateverTheCase() {
        assertEquals(listOf(a), BoardList.add(listOf(a), a.copy(address = a.address.lowercase())))
        val full = listOf(a, b, c)
        assertEquals(BoardList.MAX, full.size)
        assertEquals(full, BoardList.add(full, SavedBoard("AA:BB:CC:00:00:04")))
        assertEquals(listOf(a, c), BoardList.remove(full, b.address.lowercase()))
        assertTrue(BoardList.has(full, c.address.lowercase()))
        assertFalse(BoardList.has(listOf(a), b.address))
    }

    @Test fun firstBoardKeepsItsNameSoItsSetupIsNotWrittenAgain() {
        assertEquals("Me board", BoardList.ownName("Me", listOf(a), a.address))
        assertEquals("Me board", BoardList.ownName("Me", listOf(a, b), a.address))
        assertEquals("Me board 2", BoardList.ownName("Me", listOf(a, b), b.address))
        assertEquals("Me board", BoardList.ownName("Me", listOf(a, b), null)) // over USB
    }
}
