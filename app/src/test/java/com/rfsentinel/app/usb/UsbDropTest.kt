package com.rfsentinel.app.usb

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbDropTest {
    @Test fun tellsAHubGoingFromOneAdapterLeaving() {
        assertTrue("every USB device" in UsbDrop.cause(3, 0))
        assertTrue("other USB devices stayed" in UsbDrop.cause(3, 2))
        assertTrue("phone lost it" in UsbDrop.cause(1, 0))
    }

    @Test fun aWifiStickThatShowsOnlyADiskIsInStorageMode() {
        assertTrue(UsbDrop.storageMode(0x0bda, listOf(8)))
        assertFalse(UsbDrop.storageMode(0x0bda, listOf(8, 0xff)))
        assertFalse(UsbDrop.storageMode(0x0781, listOf(8))) // an ordinary flash drive
    }
}
