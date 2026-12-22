package com.rfsentinel.app.detect

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertSoonerTest {

    private fun ad(name: String?, vararg makers: Int, byte: Int = 0) = Advert("AA:BB:CC:00:00:01", Advert.Source.BLE, -90, name,
        manufacturerData = makers.associateWith { byteArrayOf(byte.toByte()) })

    @Test
    fun aNameThatComesLateIsLookedAtAtOnce() {
        val c = AdvertContents()
        assertTrue(c.isNew(ad(null)))
        assertFalse(c.isNew(ad(null)))
        assertTrue(c.isNew(ad("XXRBN000000000")))
        assertFalse(c.isNew(ad(null))) // the two kinds of packet taking turns
        assertFalse(c.isNew(ad("XXRBN000000000")))
        assertTrue(c.isNew(ad(null, 0x034D)))
        assertFalse(c.isNew(ad(null, 0x034D, byte = 7))) // a counter inside the data isn't news
        for (i in 0 until 50) c.isNew(ad("n$i"))
        assertFalse(c.isNew(ad("another"))) // a device that keeps changing stops counting
    }

    @Test
    fun onlyAMaybeThatBecomesStrongAlertsAgain() {
        assertTrue(Tier.becameStrong(Tier.WEAK, Tier.STRONG))
        assertTrue(Tier.becameStrong(Tier.MEDIUM, Tier.STRONG))
        assertFalse(Tier.becameStrong(Tier.STRONG, Tier.STRONG))
        assertFalse(Tier.becameStrong(Tier.WEAK, Tier.MEDIUM))
        assertFalse(Tier.becameStrong(null, Tier.STRONG))
    }
}
