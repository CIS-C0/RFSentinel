package com.rfsentinel.app.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The FOSS build downloads exactly the files the full build carries. */
class FirmwareTest {

    @Test
    fun fingerprintsMatchTheFullBuildsFiles() {
        for (b in Firmware.ALL) {
            val f = File("src/full/assets/usbwifi/${b.name}")
            assertTrue("${b.name} is in the full build", f.isFile)
            val bytes = f.readBytes()
            assertEquals(b.name, b.size, bytes.size)
            assertEquals(b.name, b.sha256, Firmware.sha256(bytes))
            // Never in the assets both builds share.
            assertFalse("${b.name} isn't in main", File("src/main/assets/usbwifi/${b.name}").exists())
        }
    }

    @Test
    fun onlyTheNonFreeFirmwareIsDownloaded() {
        assertTrue(Firmware.needed(UsbWifi.Driver.AR9271).isEmpty())
        assertTrue(Firmware.needed(UsbWifi.Driver.RTL88XXAU).isEmpty())
        assertEquals(2, Firmware.needed(UsbWifi.Driver.MT7921U).size)
        assertTrue(Firmware.url(Firmware.needed(UsbWifi.Driver.RT3070).single()).startsWith("https://git.kernel.org/"))
        assertTrue(Firmware.url(Firmware.ALL.first()).endsWith("?id=${Firmware.COMMIT}"))
    }

    @Test
    fun theNewerMt7921FirmwareIsAnExtraNeverTheDefault() {
        val usual = Firmware.needed(UsbWifi.Driver.MT7921U)
        val newer = Firmware.MT7961_NEWER
        assertEquals("patch, then RAM code: the same files of a later commit", usual.map { it.path }, newer.map { it.path })
        assertTrue("kept next to the usual files, not over them", usual.none { u -> newer.any { it.name == u.name || it.sha256 == u.sha256 } })
        assertTrue("found by read()", Firmware.DOWNLOAD_ONLY.containsAll(newer))
        for (b in newer) {
            assertTrue(Firmware.url(b).endsWith("?id=${b.commit}")); assertTrue(Firmware.licenceUrl(b).endsWith("?id=${b.commit}"))
            assertFalse(b.commit == Firmware.COMMIT)
        }
    }

    @Test
    fun everyDownloadIsPinned() {
        for (b in Firmware.ALL + Firmware.DOWNLOAD_ONLY) {
            assertTrue(b.name, Regex("[0-9a-f]{64}").matches(b.sha256)); assertTrue(b.name, Regex("[0-9a-f]{40}").matches(b.commit))
        }
        assertEquals("one name, one file", (Firmware.ALL + Firmware.DOWNLOAD_ONLY).size, (Firmware.ALL + Firmware.DOWNLOAD_ONLY).map { it.name }.toSet().size)
    }
}
