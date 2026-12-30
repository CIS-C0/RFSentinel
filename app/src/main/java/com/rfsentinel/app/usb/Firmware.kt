package com.rfsentinel.app.usb

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * The USB WiFi and Bluetooth chips' own firmware. The full build carries it in assets/usbwifi. The FOSS build leaves out the
 * firmware that isn't free software (Ralink, MediaTek and Realtek binaries) and, with your OK, downloads those exact
 * files once from linux-firmware on kernel.org, pinned to one commit and checked against their SHA-256, into the
 * app's own storage. [DOWNLOAD_ONLY] files are downloaded that way in both builds. The free ath9k_htc firmware and the Realtek register tables (GPL-2.0) ship in both builds.
 */
object Firmware {

    /** One file: its name in assets/usbwifi, its path in linux-firmware, its SHA-256 and its maker's licence there, at [commit]. */
    data class Blob(val name: String, val path: String, val sha256: String, val size: Int, val licence: String, val commit: String = COMMIT)

    /** The linux-firmware commit every download comes from, unless its [Blob] names another: the very files the full build carries. */
    const val COMMIT = "e981caea6ed33c48d25b7dbf473327dbd01df163"
    private const val REPO = "https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git"

    private val RT2870 = Blob("rt2870.bin", "rt2870.bin",
        "251b8918391eac6415d60dca239e415aad0177e885376f2a17782e64fcbbe317", 8192, "LICENCE.ralink-firmware.txt")
    private val MT7662_PATCH = Blob("mt7662_rom_patch.bin", "mediatek/mt7662_rom_patch.bin",
        "6f0e871268f6e4d99196d90d89bcc09fe493d010366260a2cfcaa5dd66095f8c", 26350, "LICENCE.ralink_a_mediatek_company_firmware")
    private val MT7662 = Blob("mt7662.bin", "mediatek/mt7662.bin",
        "f7e52492f58088cae50e51a54cca68e4abc5b74f7d0b6b731dbb4c04465a94b6", 81908, "LICENCE.ralink_a_mediatek_company_firmware")
    private val MT7610U = Blob("mt7610u.bin", "mediatek/mt7610u.bin",
        "5a4268e9021bb587426ba624b425f1e660bfc82cd63b36ad3ce6fb9ce6751760", 80288, "LICENCE.ralink_a_mediatek_company_firmware")
    private val MT7601U = Blob("mt7601u.bin", "mediatek/mt7601u.bin",
        "4511b1d840e22aea2bf5fdca419c91c0d94cbfb291b9ac4f8be6d9100d1a7046", 45412, "LICENCE.ralink_a_mediatek_company_firmware")
    private val MT7961_PATCH = Blob("WIFI_MT7961_patch_mcu_1_2_hdr.bin", "mediatek/WIFI_MT7961_patch_mcu_1_2_hdr.bin",
        "a276c06c2b772adb50b86639d33c82824ff4c21d617feb78caea74c040b873f6", 92192, "LICENCE.mediatek")
    private val MT7961_RAM = Blob("WIFI_RAM_CODE_MT7961_1.bin", "mediatek/WIFI_RAM_CODE_MT7961_1.bin",
        "b94217a951518a9c14095765f367bc5dd7698f2dc033941d6f18fc2ebd6a2ab9", 792036, "LICENCE.mediatek")
    /**
     * MT7921AU: MediaTek's newer build (2026-12-07; the usual one is 2026-02-24), only when chosen in Settings: not tried on
     * an adapter yet. The I/Q patch ([Mt7921Iq]) is for the usual one. Patch first, then RAM code.
     */
    val MT7961_NEWER = listOf(
        Blob("WIFI_MT7961_patch_mcu_1_2_hdr_20261207.bin", "mediatek/WIFI_MT7961_patch_mcu_1_2_hdr.bin",
            "66adf9aef58a44ae8d3b572f81eb8d9c7ca7a67e72d2367ae9c2972a080d7935", 92192, "LICENCE.mediatek", "fa7d56fb81f781d22f82d7930384815872cf7345"),
        Blob("WIFI_RAM_CODE_MT7961_1_20261207.bin", "mediatek/WIFI_RAM_CODE_MT7961_1.bin",
            "2a4718927c29a557463a42b7cb79172dac985bf4a2d9889c61c8c1defece48b8", 888788, "LICENCE.mediatek", "fa7d56fb81f781d22f82d7930384815872cf7345"))
    private val MT7925_PATCH = Blob("WIFI_MT7925_PATCH_MCU_1_1_hdr.bin", "mediatek/mt7925/WIFI_MT7925_PATCH_MCU_1_1_hdr.bin",
        "8eb46014d2a6b4124472eee7476d995008a6f40b1daffef87eb42f30d98699e1", 188192, "LICENCE.mediatek")
    private val MT7925_RAM = Blob("WIFI_RAM_CODE_MT7925_1_1.bin", "mediatek/mt7925/WIFI_RAM_CODE_MT7925_1_1.bin",
        "23ff53b4bb639b30481e2e06bb1688569ad1ba971b897936db539882abfbd120", 1392088, "LICENCE.mediatek")
    private val RTL8822B = Blob("rtl8822b_fw.bin", "rtw88/rtw8822b_fw.bin",
        "a72da690597bfa99d8eb6fc2ab090d18d8ad92ac2befd35db1c9e3662d8d8418", 161240, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8821C = Blob("rtl8821c_fw.bin", "rtw88/rtw8821c_fw.bin",
        "2ef409bc418549fcf294061dd0cae1fc22fd9da79b60524950b25de18732f3f0", 139472, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8822C = Blob("rtl8822c_fw.bin", "rtw88/rtw8822c_fw.bin",
        "3deecb31210986d98cdbfb000391e08d602a6eee4ffc883969faa2b907ab03ba", 202600, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8852A = Blob(Rtl8852aTables.FW_NAME, "rtw89/rtw8852a_fw-1.bin",
        "fdb5513cf7372440d7980a61aa4b753b192b056734a978458ae4a4ef7f4b2c1e", 1958648, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8188E = Blob("rtlwifi_rtl8188eufw.bin", "rtlwifi/rtl8188eufw.bin",
        "2ff74315287529dec2e50eb57d6e0c97d2116f28ae166773ccdf93b6360000c4", 15262, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8192E = Blob("rtlwifi_rtl8192eu_nic.bin", "rtlwifi/rtl8192eu_nic.bin",
        "b15bc955fba2fc3abc093affe62c9f7284a0b84d4f13f8ce55366488dc9aad8b", 32286, "LICENCE.rtlwifi_firmware.txt")
    private val RTL8188F = Blob("rtlwifi_rtl8188fufw.bin", "rtlwifi/rtl8188fufw.bin",
        "e6189d6d7032b83f0ed4284629c43db66262449a866f33fd329e611239f62e1f", 21020, "LICENCE.rtlwifi_firmware.txt")

    /** USB Bluetooth controllers' firmware ([BtMediatek], [BtRealtek]): Realtek's renamed bt_*, as two chips share a name with WiFi files. */
    private val BLUETOOTH = listOf(
        Blob("BT_RAM_CODE_MT7961_1_2_hdr.bin", "mediatek/BT_RAM_CODE_MT7961_1_2_hdr.bin",
            "7a440a0f7404c73a2f03d8cc0475ac9f7fdc931b494dce37705e7d578153dbae", 533870, "LICENCE.mediatek"),
        Blob("bt_rtl8723b_fw.bin", "rtl_bt/rtl8723b_fw.bin",
            "c9c8a9f6ebd90b7449a7e4d38ee39952dc7cc47d6c1d054e42cfbb5e4d818853", 45048, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8761a_fw.bin", "rtl_bt/rtl8761a_fw.bin",
            "581e5e81f5b51a29f475f8a276be95ad3210b3e3065987541c508e7f7a83a462", 74488, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8761bu_fw.bin", "rtl_bt/rtl8761bu_fw.bin",
            "1d7a9597349ad89344fa16c1913d3e39e9a12e966e417ca16871bc79bbe59edb", 44484, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8761bu_config.bin", "rtl_bt/rtl8761bu_config.bin",
            "6c28a3f07c6a30ed208c4b64862a23f02b7d93543ea980edd24df16bab45095f", 6, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8761cu_fw.bin", "rtl_bt/rtl8761cu_fw.bin",
            "525bfa5ab9a3ed74b788f9ac494467c522a436c1bc5290ebcb05c7f920533c09", 10296, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8761cu_config.bin", "rtl_bt/rtl8761cu_config.bin",
            "3142c2732470e4edcdb68edf58cc505b581e38d56b3ec09c64eddcb1d5099507", 11, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8821a_fw.bin", "rtl_bt/rtl8821a_fw.bin",
            "3ed5077f8f02ff2b06be257691dc72061efac976cd2dc174057833624c820b9d", 37420, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8821c_fw.bin", "rtl_bt/rtl8821c_fw.bin",
            "dfe7ef772d078ec09490c02190a32fcd40b3eaf3b040049d8930eb80e6d5743c", 54636, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8821c_config.bin", "rtl_bt/rtl8821c_config.bin",
            "292717b0610ce920f66b734c299d349ea59a4c4400044078d8fc65625f17e382", 10, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8822b_fw.bin", "rtl_bt/rtl8822b_fw.bin",
            "eecef2c3b2ff03c3a41292a93a25eca6f4ec38eb4a7491a3651b530be89a04fc", 51176, "LICENCE.rtlwifi_firmware.txt"),
        Blob("bt_rtl8822b_config.bin", "rtl_bt/rtl8822b_config.bin",
            "ea082136d5285655372e3805cd50d961bd7d42085c6fc1058a115a7e844df9c1", 14, "LICENCE.rtlwifi_firmware.txt")
    )

    /** Every file the full build carries, which the FOSS build may download. */
    val ALL = listOf(RT2870, MT7662_PATCH, MT7662, MT7610U, MT7961_PATCH, MT7961_RAM, RTL8822B, RTL8852A, RTL8188E, RTL8188F, MT7601U, RTL8192E) + BLUETOOTH
    /** Files neither build carries: both download them, with your OK, when such an adapter is plugged in ([MT7961_NEWER]: when chosen in Settings). */
    val DOWNLOAD_ONLY = listOf(RTL8821C, RTL8822C, MT7925_PATCH, MT7925_RAM) + MT7961_NEWER

    /** The non-free files a driver needs (none for the drivers that load no firmware or only free files). */
    fun needed(driver: UsbWifi.Driver): List<Blob> = when (driver) {
        UsbWifi.Driver.RT3070 -> listOf(RT2870)
        UsbWifi.Driver.MT7612U -> listOf(MT7662_PATCH, MT7662)
        UsbWifi.Driver.MT7610U -> listOf(MT7610U)
        UsbWifi.Driver.MT7601U -> listOf(MT7601U)
        UsbWifi.Driver.MT7921U -> listOf(MT7961_PATCH, MT7961_RAM)
        UsbWifi.Driver.MT7925U -> listOf(MT7925_PATCH, MT7925_RAM)
        UsbWifi.Driver.RTL88X2BU -> listOf(RTL8822B)
        UsbWifi.Driver.RTL8821CU -> listOf(RTL8821C)
        UsbWifi.Driver.RTL8822CU -> listOf(RTL8822C)
        UsbWifi.Driver.RTL8852AU -> listOf(RTL8852A)
        UsbWifi.Driver.RTL8188EU -> listOf(RTL8188E)
        UsbWifi.Driver.RTL8188FU -> listOf(RTL8188F)
        UsbWifi.Driver.RTL8192EU -> listOf(RTL8192E)
        else -> emptyList()
    }

    fun url(b: Blob) = "$REPO/plain/${b.path}?id=${b.commit}"
    fun licenceUrl(b: Blob) = "$REPO/plain/LICENSES/${b.licence}?id=${b.commit}"

    private fun dir(context: Context) = File(context.applicationContext.filesDir, "firmware")

    private fun inAssets(context: Context, name: String) =
        runCatching { context.assets.open("usbwifi/$name").close(); true }.getOrDefault(false)

    /** The files of [driver] that are neither in this APK nor downloaded yet. */
    fun missing(context: Context, driver: UsbWifi.Driver): List<Blob> =
        missing(context, needed(driver))

    /** Of [blobs], those neither in this APK nor downloaded yet. */
    fun missing(context: Context, blobs: List<Blob>): List<Blob> =
        blobs.filter { !inAssets(context, it.name) && !File(dir(context), it.name).isFile }

    /** Of the files named [names] (a USB Bluetooth controller's), those neither in this APK nor downloaded yet. */
    fun missingFiles(context: Context, names: List<String>): List<Blob> =
        missing(context, ALL.filter { it.name in names })

    /** A file from assets/usbwifi, or one downloaded earlier (checked again before use). */
    fun read(context: Context, name: String): ByteArray {
        runCatching { return context.assets.open("usbwifi/$name").use { it.readBytes() } }
        val blob = (ALL + DOWNLOAD_ONLY).firstOrNull { it.name == name } ?: throw IOException("Missing firmware $name")
        val f = File(dir(context), name)
        if (!f.isFile) throw IOException("$name isn't downloaded yet")
        val bytes = f.readBytes()
        if (sha256(bytes) != blob.sha256) { f.delete(); throw IOException("$name is damaged: download it again") }
        return bytes
    }

    /** Downloads [blobs] that are missing; each is checked against its SHA-256 before it's kept. Blocking. */
    fun download(context: Context, blobs: List<Blob>) {
        val d = dir(context).apply { mkdirs() }
        for (b in blobs) {
            val target = File(d, b.name)
            if (target.isFile) continue
            val c = URL(url(b)).openConnection() as HttpURLConnection
            c.connectTimeout = 15_000; c.readTimeout = 30_000
            c.setRequestProperty("User-Agent", "RFSentinel")
            val bytes = try {
                if (c.responseCode != 200) throw IOException("kernel.org answered ${c.responseCode} for ${b.name}")
                c.inputStream.use { input ->
                    val out = java.io.ByteArrayOutputStream(b.size)
                    val buf = ByteArray(16_384)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n)
                        if (out.size() > b.size) throw IOException("${b.name} is larger than expected")
                    }
                    out.toByteArray()
                }
            } finally { c.disconnect() }
            if (sha256(bytes) != b.sha256) throw IOException("${b.name} doesn't match its fingerprint: not kept")
            val part = File(d, b.name + ".part")
            part.writeBytes(bytes)
            if (!part.renameTo(target)) { part.delete(); throw IOException("Couldn't save ${b.name}") }
        }
    }

    /** Deletes the downloaded firmware (Settings). */
    fun clear(context: Context) { dir(context).deleteRecursively() }

    internal fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
}
