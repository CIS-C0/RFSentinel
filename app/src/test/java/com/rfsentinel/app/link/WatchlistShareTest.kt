package com.rfsentinel.app.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Watchlist › Share by code: the code, the link and the sealing ([WatchlistShare]). */
class WatchlistShareTest {
    @Test
    fun codeAndLinkGiveTheSecretBack() {
        repeat(50) {
            val s = WatchlistShare.newSecret()
            val code = WatchlistShare.code(s)
            assertEquals(32, code.length) // 26 characters + 6 dashes
            assertArrayEquals(s, WatchlistShare.secretOf(code))
            assertArrayEquals("typed in lower case, no dashes", s, WatchlistShare.secretOf(code.lowercase().replace("-", " ")))
            assertArrayEquals("the shared link", s, WatchlistShare.secretOf(WatchlistShare.link(s)))
            assertArrayEquals("the whole message", s, WatchlistShare.secretOf("RF Sentinel watchlist: " + WatchlistShare.link(s)))
            assertArrayEquals("the app link", s, WatchlistShare.secretOf(WatchlistShare.LINK + code.replace("-", "")))
        }
        // O / I / L read as 0 / 1.
        val s = ByteArray(16)
        assertArrayEquals(s, WatchlistShare.secretOf(WatchlistShare.code(s).replace('0', 'O')))
        assertNull("too short", WatchlistShare.secretOf("ABCD-EFGH"))
        assertNull("not base 32", WatchlistShare.secretOf("U".repeat(26)))
        assertNull("spare bits set", WatchlistShare.secretOf("0".repeat(25) + "1"))
    }

    @Test
    fun sealedShareOpensOnlyWithItsCode() {
        val s = WatchlistShare.newSecret()
        val json = """[{"prefix":"starts:TEST-","label":"Test"}]"""
        val sealed = WatchlistShare.seal(s, json, 1_234L)
        val opened = WatchlistShare.open(s, sealed)
        assertEquals(json, opened?.json)
        assertEquals(1_234L, opened?.sharedAt)
        assertNull("another code", WatchlistShare.open(WatchlistShare.newSecret(), sealed))
        assertNull("altered", WatchlistShare.open(s, sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }))
        assertNull("not a share", WatchlistShare.open(s, byteArrayOf(9, 9, 9)))
        assertNotEquals("each share has its own topic", WatchlistShare.topic(s), WatchlistShare.topic(WatchlistShare.newSecret()))
    }
}
