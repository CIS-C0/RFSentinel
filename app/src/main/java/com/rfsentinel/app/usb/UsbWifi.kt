package com.rfsentinel.app.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import androidx.core.content.ContextCompat

/** One device heard by a USB WiFi adapter in monitor mode. */
data class MonitorSighting(
    val mac: String,
    /** Network name (access points), null for client devices and hidden networks. */
    val ssid: String?,
    val rssi: Int,
    val frequencyMhz: Int,
    /** Access point (beacon / probe response) or a client device (probe request, data). */
    val isAccessPoint: Boolean,
    /** The access point a client was talking to, when known. */
    val bssid: String? = null,
    /** Network names a client device asked for by name (probe requests). */
    val probedSsids: List<String> = emptyList(),
    /** Maker / model / device name from its WPS block. */
    val wps: ProbeIntel.Wps? = null,
    /** How it builds its probe requests: marks a device model / OS ([ProbeIntel.fingerprint]). */
    val fingerprint: String? = null,
    /** What its probe requests say about it in words ([ProbeIntel.traits]). */
    val probeTraits: String? = null,
    /** FlipDeFlock's probe skeleton hash ([ProbeIntel.skeletonHash]). */
    val probeSkeleton: Long? = null,
    /** An access point hiding its name; [ssid] is then the name revealed by a device joining or asking for it. */
    val hiddenNetwork: Boolean = false,
    /** A client that sent wildcard probe requests (no network name). */
    val wildcardProbe: Boolean = false,
    /** Its probe requests carried the Wi-Fi Alliance element Flock cameras send ([MonitorFrames.Ies.flockIe]). */
    val flockProbeIe: Boolean = false,
    /** Its latest run of wildcard probes: how steadily it probes ([com.rfsentinel.app.detect.ProbeBehaviour]). */
    val probeRun: com.rfsentinel.app.detect.ProbeBehaviour.Run? = null,
    /** An access point's beacon elements, security text and WiFi generation, read like the phone's own scan. */
    val infoElements: List<Pair<Int, ByteArray>> = emptyList(),
    val capabilities: String = "",
    val standard: String? = null,
    /** When its WiFi came up, from the beacon clock. */
    val upSince: Long? = null,
    /** Data bytes it sent while heard. */
    val dataBytes: Long = 0,
    /** The random address this client used before it changed it, when linked ([MonitorFrames]: probe fingerprint and sequence number). */
    val previousMac: String? = null,
    /** Heard again with nothing new but its signal ([MonitorFrames.signal]). */
    val levelOnly: Boolean = false
)

/**
 * USB WiFi adapters on an OTG cable, put in receive-only monitor mode while
 * scanning: no Android scan throttling, longer range, and client devices (laptops,
 * phones, cameras talking to a router) that the phone's own WiFi scan never sees.
 * Android asks once per adapter for USB permission.
 */
object UsbWifi {

    private const val TAG = "UsbWifi"
    internal const val ACTION_PERMISSION = "com.rfsentinel.app.USB_WIFI_PERMISSION"

    /** Driver families. */
    enum class Driver { RTL88XXAU, RTL8812AU, RTL88X2BU, RTL8187, RT3070, RTL8814AU, MT7612U, MT7610U, MT7921U, AR9271, RTL8852AU, RTL8821CU, RTL8822CU, RTL8188EU, RTL8188FU, MT7601U, RTL8192EU, MT7925U }

    /** A supported adapter: the chip name shown to the user and the driver that runs it. */
    data class Chip(val name: String, val driver: Driver)

    private val AU = Chip("RTL8811AU / 8821AU", Driver.RTL88XXAU)
    private val AU12 = Chip("RTL8812AU", Driver.RTL8812AU)
    private val BU = Chip("RTL8812BU / 8822BU", Driver.RTL88X2BU)
    private val CU = Chip("RTL8811CU / 8821CU", Driver.RTL8821CU)
    private val C22 = Chip("RTL8812CU / 8822CU", Driver.RTL8822CU)
    private val L8187 = Chip("RTL8187L", Driver.RTL8187)
    private val B8187 = Chip("RTL8187B", Driver.RTL8187)
    private val RT3070 = Chip("RT3070", Driver.RT3070)
    private val RT53 = Chip("RT5370", Driver.RT3070)
    private val AU14 = Chip("RTL8814AU", Driver.RTL8814AU)
    private val MT = Chip("MT7612U", Driver.MT7612U)
    private val MT10 = Chip("MT7610U", Driver.MT7610U)
    private val ATH = Chip("AR9271", Driver.AR9271)
    private val MT21 = Chip("MT7921AU", Driver.MT7921U)
    private val MT25 = Chip("MT7925U", Driver.MT7925U)
    private val MT01 = Chip("MT7601U", Driver.MT7601U)
    private val EU88 = Chip("RTL8188EU / EUS", Driver.RTL8188EU)
    private val EU92 = Chip("RTL8192EU", Driver.RTL8192EU)
    private val AX52 = Chip("RTL8832AU / 8852AU", Driver.RTL8852AU)

    /**
     * USB IDs with a working driver: vendor:product -> chip. 88x2bu, 8821cu and 8814au IDs from the
     * Linux rtw88 driver, RTL8187 IDs from rtl8187, RT3070 IDs from rt2800usb (the RT3070
     * driver checks the chip and declines other Ralink chips sharing an ID), MT76x2U IDs from
     * mt76x2u, RTL8188EU / FU and RTL8192EU IDs from the OpenBSD urtwn driver, MT7601U IDs from its mtw driver (148f:760a stays with the MT7610U), MT7921AU IDs from mt7921u (not its MT7902, which needs other firmware), MT7925U IDs from mt7925u (not its MT7927), AR9271 IDs
     * from ath9k_htc (not its AR7010 ones, which need other firmware).
     */
    internal val SUPPORTED: Map<Pair<Int, Int>, Chip> = mapOf(
        (0x0bda to 0x0811) to AU, // ALFA AWUS036ACS and other 88xxau dongles
        (0x0bda to 0x0820) to AU, (0x0bda to 0x0821) to AU, (0x0bda to 0x0823) to AU, (0x0bda to 0x8822) to AU, // the rest of rtw8821au.c
        (0x0bda to 0xa811) to AU, (0x0411 to 0x0242) to AU, (0x0411 to 0x029b) to AU, (0x04bb to 0x0953) to AU, // Buffalo, I-O DATA
        (0x056e to 0x4007) to AU, (0x056e to 0x400e) to AU, (0x056e to 0x400f) to AU, (0x0846 to 0x9052) to AU, // ELECOM, Netgear A6100
        (0x0e66 to 0x0023) to AU, (0x2001 to 0x3314) to AU, (0x2001 to 0x3318) to AU, (0x2019 to 0xab32) to AU, // Hawking, D-Link, Planex
        (0x20f4 to 0x804b) to AU, (0x2357 to 0x011e) to AU, (0x2357 to 0x011f) to AU, (0x2357 to 0x0120) to AU, // TRENDnet, TP-Link Archer T2U
        (0x3823 to 0x6249) to AU, (0x7392 to 0xa811) to AU, (0x7392 to 0xa812) to AU, (0x7392 to 0xa813) to AU, // Edimax EW-7811U*
        (0x7392 to 0xb611) to AU,
        (0x0bda to 0x8812) to AU12, // ALFA AWUS036ACH and other RTL8812AU dongles (IDs from the rtl8812au driver)
        (0x0bda to 0x881a) to AU12, (0x0bda to 0x881b) to AU12, (0x0bda to 0x881c) to AU12,
        (0x0409 to 0x0408) to AU12, (0x0411 to 0x025d) to AU12, (0x04bb to 0x0952) to AU12, // NEC, Buffalo WI-U3-866D, I-O DATA
        (0x050d to 0x1106) to AU12, (0x050d to 0x1109) to AU12, (0x0586 to 0x3426) to AU12, (0x0789 to 0x016e) to AU12, // Belkin, ZyXEL, Logitec
        (0x07b8 to 0x8812) to AU12, (0x0846 to 0x9051) to AU12, (0x0b05 to 0x17d2) to AU12, (0x0df6 to 0x0074) to AU12, // Abocom, Netgear A6200v2, ASUS
        (0x0e66 to 0x0022) to AU12, (0x1058 to 0x0632) to AU12, (0x13b1 to 0x003f) to AU12, (0x148f to 0x9097) to AU12, // Hawking, WD, Linksys WUSB6300
        (0x1740 to 0x0100) to AU12, (0x2001 to 0x330e) to AU12, (0x2001 to 0x3313) to AU12, (0x2001 to 0x3315) to AU12, // EnGenius, D-Link
        (0x2001 to 0x3316) to AU12, (0x2019 to 0xab30) to AU12, (0x20f4 to 0x805b) to AU12, // Planex, TRENDnet
        (0x2357 to 0x0101) to AU12, (0x2357 to 0x0103) to AU12, (0x2357 to 0x010d) to AU12, // TP-Link Archer T4U / T4UH
        (0x2357 to 0x010e) to AU12, (0x2357 to 0x010f) to AU12, (0x2357 to 0x0122) to AU12,
        (0x2604 to 0x0012) to AU12, (0x7392 to 0xa822) to AU12, // Tenda U12, Edimax
        (0x0bda to 0xb812) to Chip("RTL8812BU", Driver.RTL88X2BU), // generic AC1200 dongles (e.g. Wise Tiger)
        (0x0bda to 0xb82c) to Chip("RTL8822BU", Driver.RTL88X2BU),
        (0x0bda to 0x2102) to BU, (0x0bda to 0xb81a) to BU,
        (0x7392 to 0xb822) to BU, (0x7392 to 0xc822) to BU, (0x7392 to 0xd822) to BU, // Edimax EW-7822U*
        (0x7392 to 0xe822) to BU, (0x7392 to 0xf822) to BU,
        (0x0b05 to 0x1841) to BU, (0x0b05 to 0x184c) to BU, (0x0b05 to 0x19aa) to BU, // ASUS USB-AC53 / AC55 / AC58
        (0x0b05 to 0x1870) to BU, (0x0b05 to 0x1874) to BU,
        (0x2001 to 0x331e) to BU, (0x2001 to 0x331c) to BU, (0x2001 to 0x331f) to BU, (0x2001 to 0x3322) to BU, // D-Link
        (0x13b1 to 0x0043) to BU, (0x13b1 to 0x0045) to BU, // Linksys WUSB6400M / WUSB3600 v2
        (0x2357 to 0x012d) to BU, (0x2357 to 0x0138) to BU, (0x2357 to 0x0115) to BU, // TP-Link Archer T3U / T4U v3
        (0x2357 to 0x012e) to BU, (0x2357 to 0x0116) to BU, (0x2357 to 0x0117) to BU,
        (0x0846 to 0x9055) to BU, // Netgear A6150
        (0x0e66 to 0x0025) to BU, (0x04ca to 0x8602) to BU,
        (0x20f4 to 0x808a) to BU, (0x20f4 to 0x805a) to BU, // TRENDnet
        (0x056e to 0x4011) to BU, (0x2c4e to 0x0107) to BU, (0x2c4e to 0x010a) to BU,
        (0x0411 to 0x03d1) to BU, (0x0411 to 0x03d0) to BU, // Buffalo
        (0x0bda to 0x2006) to CU, (0x0bda to 0x8731) to CU, (0x0bda to 0x8811) to CU, (0x0bda to 0xb820) to CU, // rtw8821cu.c
        (0x0bda to 0xb82b) to CU, (0x0bda to 0xc80c) to CU, (0x0bda to 0xc811) to CU, (0x0bda to 0xc820) to CU,
        (0x0bda to 0xc821) to CU, (0x0bda to 0xc82a) to CU, (0x0bda to 0xc82b) to CU,
        (0x2001 to 0x331d) to CU, (0x7392 to 0xc811) to CU, (0x7392 to 0xd811) to CU, (0x2c4e to 0x0105) to CU, // D-Link, Edimax, Mercusys
        (0x0bda to 0xc812) to C22, (0x0bda to 0xc82c) to C22, (0x0bda to 0xc82e) to C22, (0x0bda to 0xd820) to C22, // rtw8822cu.c
        (0x0bda to 0xd82b) to C22, (0x13b1 to 0x0043) to C22, (0x2001 to 0x3329) to C22, // Linksys, D-Link
        (0x0bda to 0x8187) to L8187, // ALFA AWUS036H and other RTL8187L dongles
        (0x0b05 to 0x171d) to L8187, (0x0769 to 0x11f2) to L8187, (0x0789 to 0x010c) to L8187,
        (0x0846 to 0x6100) to L8187, (0x0846 to 0x6a00) to L8187, (0x03f0 to 0xca02) to L8187, // Netgear WG111v2, HP
        (0x0df6 to 0x000d) to L8187, (0x114b to 0x0150) to L8187, (0x1371 to 0x9401) to L8187,
        (0x13d1 to 0xabe6) to L8187, (0x18e8 to 0x6232) to L8187, (0x1b75 to 0x8187) to L8187,
        (0x0bda to 0x8189) to B8187, (0x0bda to 0x8197) to B8187, (0x0bda to 0x8198) to B8187,
        (0x050d to 0x705e) to B8187, (0x0846 to 0x4260) to B8187, (0x0df6 to 0x0028) to B8187, // Belkin, Netgear WG111v3
        (0x0df6 to 0x0029) to B8187, (0x1737 to 0x0073) to B8187,
        (0x148f to 0x3070) to RT3070, // ALFA AWUS036NH / AWUS036NEH and other RT3070 dongles
        (0x148f to 0x2070) to RT3070, (0x7392 to 0x7711) to RT3070, (0x1737 to 0x0077) to RT3070, (0x2019 to 0xab25) to RT3070,
        (0x148f to 0x5370) to RT53, (0x148f to 0x5372) to Chip("RT5372", Driver.RT3070), // generic Ralink dongles
        (0x043e to 0x7a12) to RT53, (0x0b05 to 0x17e8) to RT53, (0x13d3 to 0x3329) to RT53, (0x13d3 to 0x3365) to RT53,
        (0x2001 to 0x3c15) to RT53, (0x2001 to 0x3c19) to RT53, (0x2001 to 0x3c1c) to RT53, (0x2001 to 0x3c1d) to RT53,
        (0x2001 to 0x3c1e) to RT53, (0x2001 to 0x3c20) to RT53, (0x2001 to 0x3c22) to RT53, (0x2001 to 0x3c23) to RT53,
        (0x043e to 0x7a22) to RT53, (0x043e to 0x7a42) to RT53, (0x04da to 0x1801) to RT53, (0x04da to 0x1800) to RT53,
        (0x04da to 0x23f6) to RT53, (0x0471 to 0x2104) to RT53, (0x0471 to 0x2180) to RT53, (0x0471 to 0x2181) to RT53,
        (0x0471 to 0x2182) to RT53,
        (0x148f to 0x7610) to MT10, (0x13b1 to 0x003e) to MT10, (0x0e8d to 0x7610) to MT10, (0x7392 to 0xa711) to MT10,
        (0x148f to 0x761a) to MT10, (0x148f to 0x760a) to MT10, (0x0b05 to 0x17d1) to MT10, (0x0b05 to 0x17db) to MT10,
        (0x0df6 to 0x0075) to MT10, (0x2019 to 0xab31) to MT10, (0x2001 to 0x3d02) to MT10, (0x0586 to 0x3425) to MT10,
        (0x07b8 to 0x7610) to MT10, (0x04bb to 0x0951) to MT10, (0x057c to 0x8502) to MT10, (0x293c to 0x5702) to MT10,
        (0x20f4 to 0x806b) to MT10, (0x7392 to 0xc711) to MT10, (0x0df6 to 0x0079) to MT10, (0x2357 to 0x0123) to MT10,
        (0x2357 to 0x010b) to MT10, (0x2357 to 0x0105) to MT10,
        (0x0bda to 0x8832) to AX52, // EDUP EP-AX1696GS and other RTL8832AU dongles (IDs from the Linux rtw89 rtw8852au driver)
        (0x0bda to 0x885a) to AX52, (0x0bda to 0x885c) to AX52, (0x0411 to 0x0312) to AX52, (0x056e to 0x4020) to AX52, // Buffalo, ELECOM
        (0x0b05 to 0x1997) to AX52, (0x2001 to 0x3321) to AX52, (0x2001 to 0x3323) to AX52, (0x2001 to 0x332c) to AX52, // ASUS, D-Link
        (0x2357 to 0x013f) to AX52, (0x2357 to 0x0140) to AX52, (0x2357 to 0x0141) to AX52, // TP-Link
        (0x2c4e to 0x0124) to AX52, (0x3625 to 0x010d) to AX52, (0x3625 to 0x010f) to AX52,
        (0x0bda to 0x8179) to EU88, (0x0bda to 0x0179) to EU88, (0x07b8 to 0x8179) to EU88, // generic N150 dongles, Abocom
        (0x2001 to 0x330f) to EU88, (0x2001 to 0x3310) to EU88, (0x2001 to 0x331b) to EU88, // D-Link DWA-125 D1 / DWA-123 D1 / DWA-121 B1
        (0x7392 to 0xb811) to EU88, (0x056e to 0x4008) to EU88, (0x2c4e to 0x0102) to EU88, // Edimax EW-7811Un v2, ELECOM, Mercusys
        (0x2357 to 0x010c) to EU88, (0x0b05 to 0x18f0) to EU88, // TP-Link TL-WN722N v2 / v3, ASUS USB-N10 Nano B1
        (0x0bda to 0xf179) to Chip("RTL8188FU", Driver.RTL8188FU), // generic N150 dongles
        (0x148f to 0x7601) to MT01, (0x148f to 0x760b) to MT01, (0x148f to 0x760c) to MT01, (0x148f to 0x760d) to MT01, // generic N150 dongles
        (0x0e8d to 0x760a) to MT01, (0x0e8d to 0x760b) to MT01, (0x13d3 to 0x3431) to MT01, (0x13d3 to 0x3434) to MT01, // MediaTek, AzureWave
        (0x2717 to 0x4106) to MT01, (0x0b05 to 0x17d3) to MT01, (0x2001 to 0x3d04) to MT01, // Xiaomi, ASUS USB-N10 v2, D-Link DWA-127 B1
        (0x2955 to 0x0001) to MT01, (0x2955 to 0x1001) to MT01, (0x2955 to 0x1003) to MT01, (0x2a5f to 0x1000) to MT01,
        (0x7392 to 0x7710) to MT01, // Edimax EW-7711UAn v2
        (0x0bda to 0x818b) to EU92, (0x0bda to 0x818c) to EU92, (0x2001 to 0x3319) to EU92, // generic N300 dongles, D-Link DWA-131 E1
        (0x2357 to 0x0107) to EU92, (0x2357 to 0x0108) to EU92, (0x2357 to 0x0109) to EU92, // TP-Link TL-WN821N v5 / v6, TL-WN822N v4, TL-WN823N v2 / v3
        (0x0bda to 0x8813) to AU14, // ALFA AWUS1900
        (0x056e to 0x400b) to AU14, (0x056e to 0x400d) to AU14, (0x0846 to 0x9054) to AU14, // ELECOM, Netgear A7000
        (0x0b05 to 0x1817) to AU14, (0x0b05 to 0x1852) to AU14, (0x0b05 to 0x1853) to AU14, // ASUS USB-AC68
        (0x0e66 to 0x0026) to AU14, (0x2001 to 0x331a) to AU14, (0x20f4 to 0x809a) to AU14, (0x20f4 to 0x809b) to AU14,
        (0x2357 to 0x0106) to AU14, (0x7392 to 0xa834) to AU14, (0x7392 to 0xa833) to AU14, // TP-Link Archer T9UH, Edimax
        (0x0e8d to 0x7612) to MT, // ALFA AWUS036ACM, Aukey USB-AC1200
        (0x0b05 to 0x1833) to MT, (0x0b05 to 0x17eb) to MT, (0x0b05 to 0x180b) to MT, // ASUS USB-AC54 / AC55 / N53 B1
        (0x057c to 0x8503) to MT, (0x7392 to 0xb711) to MT, (0x056e to 0x400a) to MT, (0x0e8d to 0x7632) to MT,
        (0x0471 to 0x2126) to MT, (0x0471 to 0x7600) to MT, (0x2c4e to 0x0103) to MT,
        (0x0846 to 0x9014) to MT, (0x0846 to 0x9053) to MT, // Netgear WNDA3100v3, A6210
        (0x045e to 0x02e6) to MT, (0x045e to 0x02fe) to MT, (0x2357 to 0x0137) to MT, // Xbox One wireless adapter, TP-Link
        (0x0e8d to 0x7961) to MT21, // ALFA AWUS036AXML and other MT7921AU (WiFi 6E) dongles
        (0x3574 to 0x6211) to MT21, (0x0846 to 0x9060) to MT21, (0x0846 to 0x9065) to MT21, // Comfast CF-952AX, Netgear A8000 / A7500
        (0x35bc to 0x0107) to MT21, // TP-Link TXE50UH
        (0x0e8d to 0x7925) to MT25, (0x0846 to 0x9050) to MT25, (0x0846 to 0x9072) to MT25, // MT7925U (WiFi 7): Netgear A8500, A9000
        (0x0cf3 to 0x9271) to ATH, // ALFA AWUS036NHA, TP-Link TL-WN722N v1
        (0x0cf3 to 0x1006) to ATH, (0x0846 to 0x9030) to ATH, (0x07b8 to 0x9271) to ATH, (0x07d1 to 0x3a10) to ATH,
        (0x13d3 to 0x3327) to ATH, (0x13d3 to 0x3328) to ATH, (0x13d3 to 0x3346) to ATH, (0x13d3 to 0x3348) to ATH,
        (0x13d3 to 0x3349) to ATH, (0x13d3 to 0x3350) to ATH, (0x04ca to 0x4605) to ATH, (0x040d to 0x3801) to ATH,
        (0x0cf3 to 0xb003) to ATH, (0x0cf3 to 0xb002) to ATH, (0x057c to 0x8403) to ATH, (0x0471 to 0x209e) to ATH,
        (0x1eda to 0x2315) to ATH
    )
    /** Known monitor-mode chips without a driver here yet (named in the status so users know why). */
    private val KNOWN = mapOf(
        (0x0cf3 to 0x7010) to "AR7010", (0x0cf3 to 0x7015) to "AR7010",
        (0x148f to 0x3071) to "RT3071", (0x148f to 0x3072) to "RT3072"
    )

    private var receiver: BroadcastReceiver? = null
    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    /** Debug builds: driver commands from adb, e.g.
     *  `adb shell am broadcast -a com.rfsentinel.app.USB_WIFI_CMD -p com.rfsentinel.app.debug --es cmd "park 11"` */
    private var cmdReceiver: BroadcastReceiver? = null
    private const val ACTION_CMD = "com.rfsentinel.app.USB_WIFI_CMD"
    private var onSightings: ((List<MonitorSighting>) -> Unit)? = null
    /** Emergency vehicles and traffic lights a V2X look heard ([Rtl8822buMonitor]). */
    @Volatile var onV2x: ((List<com.rfsentinel.app.esp.EspSighting>) -> Unit)? = null

    /**
     * One running adapter. Several run side by side, each with its own driver instance and thread, and share the
     * channels between them ([share]): two adapters visit every channel twice as often, four four times.
     */
    private class Session(val device: String, val chip: Chip) {
        @Volatile var status = ""
        /** The channels its driver can tune (the number; MHz on 6 GHz), known once the driver asked for its hops. */
        @Volatile var channels: Set<Int> = emptySet()
        @Volatile var stopped = false
        @Volatile var abortDriver: (() -> Unit)? = null
        /** Its driver can capture raw signals (MT7921AU with the I/Q firmware), and whether it does only that now ([rawDedicated]). */
        @Volatile var raw = false
        @Volatile var rawOnly = false
        /** Every channel its driver planned to visit since the last per-channel log line ([takePlanned]). */
        val planned: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val turns = Turns()
        fun stop() { stopped = true; abortDriver?.invoke() }
    }
    private val sessions = java.util.concurrent.CopyOnWriteArrayList<Session>()
    /** The session of the driver thread asking. */
    private val current = ThreadLocal<Session>()
    /** Each device's last thread, so a quick stop and start waits for the old session to let go of the adapter. */
    private val lastThread = HashMap<String, Thread>()
    /** How long a new session waits for the last one on the same adapter to end. */
    internal const val PREVIOUS_WAIT_S = 20
    /** What to show while no adapter runs: waiting for access, firmware, an unsupported chip, the last error. */
    @Volatile private var idle = ""

    /** The first running adapter's chip name ("MT7612U"), for the antenna check; null when none is running. */
    val runningChip: String? get() = sessions.firstOrNull()?.chip?.name

    /** How many adapters are running. */
    val running: Int get() = sessions.size

    /** Latest adapter status for the main screen and Settings ("" when none is plugged in); one part per running adapter. */
    val status: String get() = sessions.map { it.status }.filter { it.isNotBlank() }.joinToString(" + ").ifEmpty { idle }

    /**
     * The part of [all] (channel numbers; MHz on 6 GHz) that is this adapter's to visit. Alone: all of it. With others:
     * each channel belongs to one of the adapters that can tune it, in turn, so a 2.4 GHz-only adapter next to a
     * dual-band one leaves all of 5 GHz to the other and shares 2.4 GHz with it. Asked again every hop round, so the
     * split follows adapters being plugged in and out; never empty.
     */
    fun share(all: List<Int>): List<Int> {
        val me = current.get() ?: return all
        me.channels = all.toSet()
        val ours = linkShare?.invoke()?.let { l ->
            if (l.peers.size != sharedWith) { sharedWith = l.peers.size; log("sharing the channels with ${l.peers.size} linked phone${if (l.peers.size == 1) "" else "s"}") }
            linkSplit(all, l.myId, l.peers)
        } ?: all
        val live = sessions.filter { !it.stopped && it.channels.isNotEmpty() && !it.rawOnly }
        val at = live.indexOf(me)
        return if (live.size < 2 || at < 0) ours else split(ours, at, live.map { it.channels })
    }

    /** Settings › USB WiFi raw signals, read as a session starts. */
    @Volatile var rawMode = com.rfsentinel.app.util.Prefs.WifiRaw.AUTO

    /** The asking driver can capture raw signals ([raw] false: it can't, or not any more). */
    internal fun rawCapable(raw: Boolean) { current.get()?.let { it.raw = raw; if (!raw) it.rawOnly = false } }

    /**
     * Whether the asking raw-capable adapter should do only raw signals now: always on Raw signals only; on Auto when
     * another adapter is running and this is the first raw-capable one, so the others keep scanning WiFi and two
     * MT7921AU never both leave WiFi. Asked before each sweep, so it follows adapters being plugged in and out.
     */
    internal fun rawDedicated(): Boolean {
        val me = current.get() ?: return rawMode == com.rfsentinel.app.util.Prefs.WifiRaw.ONLY
        val live = sessions.filter { !it.stopped }
        val on = when (rawMode) {
            com.rfsentinel.app.util.Prefs.WifiRaw.ONLY -> true
            com.rfsentinel.app.util.Prefs.WifiRaw.AUTO -> me.raw && live.size >= 2 && live.firstOrNull { it.raw } === me
            else -> false
        }
        if (on != me.rawOnly) { me.rawOnly = on; if (on) me.channels = emptySet() }
        return on
    }

    /** True when a running adapter tunes 5 GHz too: linked phones give 5 GHz channels only to those that can. */
    val wide: Boolean get() = sessions.any { s -> !s.stopped && s.channels.any { it in 15 until SIX_GHZ } }

    /** This phone's Sentinel id and the linked ones running a USB WiFi adapter (true: it tunes 5 GHz too). */
    class LinkShare(val myId: Long, val peers: Map<Long, Boolean>)
    /** Set by the scan service while Settings › Share WiFi channels with linked phones is on; null or no peers: all channels. */
    @Volatile var linkShare: (() -> LinkShare?)? = null
    @Volatile private var sharedWith = 0

    /**
     * The part of [all] that is phone [me]'s to visit, shared with the linked phones [peers]: each 2.4 / 5 GHz channel
     * belongs to one of the phones that can tune it, by Sentinel id, so every phone works out the same split from its
     * own list. Owner by the channel's number, not its place in a list, as phones' adapters list different channels.
     * 6 GHz isn't shared (few adapters tune it): every phone that can visits it. Never empty.
     */
    internal fun linkSplit(all: List<Int>, me: Long, peers: Map<Long, Boolean>): List<Int> {
        // shortcut: dual-band adapters are taken to tune the same 5 GHz channels; one only some tune (DFS) can fall to a
        // phone that can't, so nobody visits it. Send each adapter's channel list if testers see gaps.
        if (peers.isEmpty()) return all
        val ids = (peers.keys + me).sorted()
        val mine = all.filter { c ->
            if (c >= SIX_GHZ) return@filter true
            val can = ids.filter { it == me || c <= 14 || peers[it] == true }
            can[(if (c <= 14) c else c / 4) % can.size] == me
        }
        return mine.ifEmpty { all }
    }
    /** 6 GHz channels are given in MHz (5955 and up). */
    private const val SIX_GHZ = 5_000

    /** [all] for adapter [me] of the adapters whose tunable channels are [caps]: see [share]. */
    internal fun split(all: List<Int>, me: Int, caps: List<Set<Int>>): List<Int> {
        val order = caps.flatten().distinct().sorted()
        val mine = all.filter { c -> caps.indices.filter { c in caps[it] }.let { can -> can[order.indexOf(c) % can.size] == me } }
        return mine.ifEmpty { all }
    }

    /** Settings > WiFi bands, read as a session starts. */
    @Volatile var band = com.rfsentinel.app.util.Prefs.WifiBand.ALL
    /** True when a channel of the 5 / 6 GHz bands ([high]) or of 2.4 GHz is in the chosen band. */
    fun inBand(high: Boolean) = when (band) {
        com.rfsentinel.app.util.Prefs.WifiBand.LOW -> !high
        com.rfsentinel.app.util.Prefs.WifiBand.HIGH -> high
        else -> true
    }
    /** [all]'s channels in the chosen band (2.4 GHz is 1-14); all of them when none are (a 2.4 GHz-only adapter on 5 GHz). */
    fun hops(all: IntArray): IntArray = (share(all.toList()).filter { inBand(it > 14) }.takeIf { it.isNotEmpty() }
        ?: all.filter { inBand(it > 14) }.takeIf { it.isNotEmpty() } ?: all.toList()).let { p -> mostlyLow(p) { it <= 14 } }.toIntArray()
        .let(::arranged).also { p -> current.get()?.planned?.addAll(p.asList()) }

    /** A session's way through the police-first plan: its cycle, and the cycle each rotating channel last had its turn. */
    private class Turns { var cycle = 0; val last = HashMap<Int, Int>() }
    private val noSession = Turns()

    /**
     * One round's channels ([plan], MHz on 6 GHz) in the order to visit them: with Police channels first, the
     * [HopPlan.police] cycle; on any other setting as they are, with one more visit, half a round later, to the
     * channels that had a police-type hit lately ([HopPlan.hotChannels]).
     */
    internal fun arranged(plan: IntArray): IntArray {
        val hot = HopPlan.hotChannels().filter { it in plan }
        if (band != com.rfsentinel.app.util.Prefs.WifiBand.POLICE || plan.none { it in 149..165 }) {
            if (plan.size < 8) return plan
            return hot.filter { c -> plan.count { it == c } == 1 }.fold(plan.toList()) { p, c ->
                val at = (p.indexOf(c) + p.size / 2) % p.size
                p.take(at) + c + p.drop(at)
            }.toIntArray()
        }
        val t = current.get()?.turns ?: noSession
        val k = t.cycle++
        // One radar channel a cycle, the one that waited longest: drivers list some of them or all.
        val radar = plan.filter { it in 52..144 }.minByOrNull { t.last[it] ?: -1 }?.also { t.last[it] = k }
        val cycle = HopPlan.police(k, plan.toSet(), if (radar != null) intArrayOf(radar) else IntArray(0), hot)
        return cycle + plan.filter { it !in cycle && it !in 52..144 && !HopPlan.rotates(it) }
    }

    /** Settings › Log everything the USB WiFi adapter hears: each device as it comes and goes ([MonitorFrames]). */
    @Volatile var logAll = false
    /** The asking driver thread's chip name, for its log lines. */
    internal val label: String get() = current.get()?.chip?.name ?: "USB WiFi"
    /** A driver that plans its own hops (MT7921AU) tunes [channel]: for the per-channel log, as [hops] does. */
    internal fun visiting(channel: Int) { current.get()?.planned?.add(channel) }
    /** The channels the asking driver planned since the last call ([hops]). */
    internal fun takePlanned(): Set<Int> = current.get()?.planned?.let { p -> p.toSet().also { p.removeAll(it) } }.orEmpty()

    /**
     * Mostly 2.4 GHz: [plan] with its 2.4 GHz hops ([isLow]) woven between the 5 / 6 GHz ones, [LOW_PER_HIGH] to one,
     * so 2.4 GHz gets about three quarters of the time and every 5 / 6 GHz channel is still visited once a round.
     * Every 2.4 GHz channel is visited at least once. Any other band setting: [plan] as it is.
     */
    fun <T> mostlyLow(plan: List<T>, isLow: (T) -> Boolean): List<T> {
        if (band != com.rfsentinel.app.util.Prefs.WifiBand.MOSTLY_LOW) return plan
        val (low, high) = plan.partition(isLow)
        if (low.isEmpty() || high.isEmpty()) return plan
        val per = maxOf(LOW_PER_HIGH, (low.size + high.size - 1) / high.size)
        var i = 0
        return high.flatMap { h -> List(per) { low[i++ % low.size] } + h }
    }
    private const val LOW_PER_HIGH = 3

    /**
     * The 2.4 GHz channels in hop order. Neighbouring channels overlap (a beacon on 6 is heard from 5 and 7 too), so
     * visiting them far apart in time halves the longest wait before an access point is heard again, at no cost.
     */
    val HOP_24 = intArrayOf(1, 6, 11, 3, 9, 2, 7, 13, 4, 10, 5, 8, 12)

    /** The adapter waiting for its chip firmware (FOSS build, not downloaded yet), for [FirmwarePrompt]; null when none. */
    @Volatile var firmwareNeeded: Chip? = null
        private set

    /** The USB WiFi adapter's own log ([HwLogs.usbWifi]); the USB drivers write to it. */
    fun log(line: String) = com.rfsentinel.app.util.HwLogs.usbWifi.log(line)

    /** An error for a log: its type, message and where it happened. */
    fun describe(e: Throwable): String = com.rfsentinel.app.util.HwLog.describe(e)

    /** The USB devices plugged in now, for a hardware log's export. No nearby devices' addresses or network names. */
    fun usbDevices(context: Context): String {
        val mgr = context.applicationContext.getSystemService(UsbManager::class.java)
        val devices = runCatching { mgr?.deviceList?.values?.toList() }.getOrNull().orEmpty()
        val sb = StringBuilder("USB devices plugged in now:\n")
        if (devices.isEmpty()) sb.append("  none\n")
        for (d in devices) sb.append(describe(mgr, d))
        return sb.toString()
    }

    private fun describe(mgr: UsbManager?, d: UsbDevice): String {
        val sb = StringBuilder()
        val what = chipOf(d)?.let { "supported (${it.name})" }
            ?: knownOnly(d)?.let { "$it, not supported yet" }
            ?: if (com.rfsentinel.app.sdr.RtlSdr.isRtlSdr(d.vendorId, d.productId)) "RTL-SDR (radio activity detector)"
            else if (com.rfsentinel.app.sdr.HackRf.isHackRf(d.vendorId, d.productId)) "HackRF (radio activity detector, receive only)"
            else if (com.rfsentinel.app.sdr.HackRf.isPortaPackMenu(d.vendorId, d.productId)) "PortaPack in its own menu (choose HackRF mode on it)"
            else if (com.rfsentinel.app.esp.EspBoards.isUniden(d)) "Uniden scanner (serial mode)"
            else "not a supported WiFi adapter"
        val allowed = runCatching { mgr?.hasPermission(d) }.getOrNull() == true
        // Names are only readable once USB access is allowed.
        val name = listOfNotNull(runCatching { d.manufacturerName }.getOrNull(), runCatching { d.productName }.getOrNull())
            .joinToString(" ").ifBlank { "(name shown once USB access is allowed)" }
        sb.append("  %04x:%04x %s - %s - USB access %s\n".format(d.vendorId, d.productId, name, what,
            if (allowed) "allowed" else "not allowed yet"))
        for (i in 0 until d.interfaceCount) {
            val intf = d.getInterface(i)
            val eps = (0 until intf.endpointCount).joinToString(", ") { e ->
                val ep = intf.getEndpoint(e)
                val type = when (ep.type) { 0 -> "control"; 1 -> "iso"; 2 -> "bulk"; else -> "interrupt" }
                val dir = if (ep.direction == android.hardware.usb.UsbConstants.USB_DIR_IN) "in" else "out"
                "0x%02x %s %s %d".format(ep.address, type, dir, ep.maxPacketSize)
            }
            sb.append("    interface %d class %02x/%02x: %s\n".format(i, intf.interfaceClass, intf.interfaceSubclass, eps.ifBlank { "no endpoints" }))
        }
        return sb.toString()
    }


    fun chipOf(d: UsbDevice): Chip? = chipOf(d.vendorId, d.productId)

    /** The chip behind a USB ID (listed, or recognised earlier by [WifiProbe]), for tests and the status line. */
    fun chipOf(vendorId: Int, productId: Int): Chip? = SUPPORTED[vendorId to productId] ?: probed[vendorId to productId]
    private fun knownOnly(d: UsbDevice): String? = KNOWN[d.vendorId to d.productId] ?: probedUnsupported[d.deviceName]

    /** Unlisted adapters whose chip [WifiProbe] recognised, by USB ID (kept in Prefs). */
    @Volatile private var probed: Map<Pair<Int, Int>, Chip> = emptyMap()
    /** Plugged-in unlisted adapters whose chip has no driver here, by device path: the chip's name. */
    private val probedUnsupported = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** Unlisted adapters probed (or being probed) or asked about since they were plugged in, by device path. */
    private val probedPaths: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val askedPaths: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * Unlisted adapters that look like WiFi ([WifiProbe.looksLikeWifi]): asks for USB access once per plug-in, then asks
     * the chip what it is on its own thread and tries again once it's known. Returns true when it asked for access.
     */
    private fun probeUnlisted(app: Context, mgr: UsbManager, all: List<UsbDevice>, ask: Boolean): Boolean {
        var asked = false
        for (d in all) {
            if (chipOf(d) != null || KNOWN.containsKey(d.vendorId to d.productId) || d.deviceName in probedPaths) continue
            if (com.rfsentinel.app.sdr.SdrRadio.isSdr(d) || !WifiProbe.looksLikeWifi(d)) continue
            val id = "%04x:%04x".format(d.vendorId, d.productId)
            if (!mgr.hasPermission(d)) {
                if (ask && !asked && askedPaths.add(d.deviceName)) {
                    asked = true
                    log("$id: unlisted USB device that may be a WiFi adapter - asking for USB access to read its chip")
                    idle = "USB device found that may be a WiFi adapter - allow USB access to check its chip"
                    val pi = PendingIntent.getBroadcast(app, 1, Intent(ACTION_PERMISSION).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
                    runCatching { mgr.requestPermission(d, pi) }
                }
                continue
            }
            probedPaths += d.deviceName
            Thread({
                val found = runCatching {
                    val conn = mgr.openDevice(d) ?: run { log("$id: couldn't open it to read its chip"); return@runCatching null }
                    try { WifiProbe.identify(conn, d.vendorId) { log("$id $it") } } finally { conn.close() }
                }.onFailure { log("$id: chip probe failed: ${describe(it)}") }.getOrNull()
                when {
                    found == null -> log("$id: no WiFi chip this app knows answered; send this log if it is a WiFi adapter")
                    found.chip == null -> {
                        log("$id: ${found.name} - this chip isn't supported yet")
                        probedUnsupported[d.deviceName] = found.name
                        main.post { if (receiver != null) connect(app, ask = false) }
                    }
                    else -> {
                        log("$id: recognised as ${found.chip.name}; starting it like a listed adapter")
                        WifiProbe.remember(app, d.vendorId, d.productId, found.chip)
                        probed = probed + ((d.vendorId to d.productId) to found.chip)
                        main.post { if (receiver != null) connect(app) }
                    }
                }
            }, "usb-wifi-probe").start()
        }
        return asked
    }

    @Synchronized
    fun start(context: Context, sightings: (List<MonitorSighting>) -> Unit) {
        val app = context.applicationContext
        onSightings = sightings
        probed = WifiProbe.remembered(app)
        UsbDenied.paths.clear(); failures.clear()
        if (receiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    when (intent.action) {
                        // Just plugged in: Android's "Open RF Sentinel?" prompt comes first; ask ourselves only if it didn't help.
                        UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                            deviceOf(intent)?.let { d -> UsbDrop.back(d)?.let { log(it) } }
                            connect(app, ask = false)
                            main.postDelayed({ if (receiver != null) connect(app) }, UsbAttachActivity.ATTACH_GRACE_MS)
                        }
                        ACTION_PERMISSION, UsbAttachActivity.ACTION_READY -> { UsbDenied.answered(intent, deviceOf(intent)); connect(app) }
                        UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                            val d = deviceOf(intent)
                            d?.let { DropGuard.left(it) }
                            d?.deviceName?.let { probedPaths -= it; askedPaths -= it; probedUnsupported -= it; UsbDenied.paths -= it; failures -= it }
                            if (d != null && sessions.any { it.device == d.deviceName }) {
                                log("%04x:%04x (%s): Android reports the adapter unplugged (off the USB bus)".format(d.vendorId, d.productId, chipOf(d)?.name))
                                val before = UsbDrop.seen
                                UsbDrop.left(d)
                                stopAdapter(d.deviceName, "USB WiFi adapter unplugged")
                                // A moment later: a hub going takes its devices off one by one.
                                main.postDelayed({
                                    val why = UsbDrop.cause(before, UsbDrop.count(app))
                                    log("USB WiFi adapter gone: $why (${UsbDrop.phoneState(app)})")
                                    synchronized(this@UsbWifi) { if (receiver != null && sessions.isEmpty() && idle == "USB WiFi adapter unplugged") idle = "USB WiFi adapter unplugged · $why" }
                                }, DROP_SETTLE_MS)
                            }
                            else if (firmwareNeeded != null && d != null && chipOf(d) == firmwareNeeded) {
                                firmwareNeeded = null; idle = ""; FirmwarePrompt.cancel(app)
                            }
                            // It had already stopped by itself: "stopped answering - unplug it" is out of date now.
                            else if (d != null && chipOf(d) != null && sessions.isEmpty()) { idle = ""; connect(app, ask = false); if (status.isEmpty()) idle = "USB WiFi adapter unplugged" }
                        }
                    }
                }
            }
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                addAction(ACTION_PERMISSION)
                addAction(UsbAttachActivity.ACTION_READY)
            }
            ContextCompat.registerReceiver(app, r, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = r
        }
        if (com.rfsentinel.app.BuildConfig.DEBUG && cmdReceiver == null) {
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    val cmd = intent.getStringExtra("cmd") ?: return
                    log("adb command: $cmd")
                    Rtl8822buMonitor.commands.add(cmd)
                }
            }
            ContextCompat.registerReceiver(app, r, IntentFilter(ACTION_CMD), ContextCompat.RECEIVER_EXPORTED)
            cmdReceiver = r
        }
        connect(app)
    }

    /** Tries the plugged-in adapters again (firmware was just downloaded). */
    fun retry(context: Context) = connect(context.applicationContext)

    @Synchronized
    fun stop(context: Context) {
        receiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        receiver = null
        cmdReceiver?.let { runCatching { context.applicationContext.unregisterReceiver(it) } }
        cmdReceiver = null
        stopAdapter(null, "")
        onSightings = null; onV2x = null
    }

    private fun deviceOf(intent: Intent): UsbDevice? =
        if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)

    /**
     * Starts every supported adapter that is plugged in and not running yet: all of them on Auto, only the one picked
     * in Settings otherwise. [ask]: false right after a plug-in, while Android's own prompt may still give access.
     */
    @Synchronized
    private fun connect(context: Context, ask: Boolean = true) {
        val mgr = context.getSystemService(UsbManager::class.java) ?: return
        val all = runCatching { mgr.deviceList.values.toList() }.getOrDefault(emptyList())
        if (all.isNotEmpty()) UsbDrop.seen = all.size
        val askedUnlisted = probeUnlisted(context.applicationContext, mgr, all, ask)
        val saved = com.rfsentinel.app.util.Prefs.usbPick(context, UsbPick.Kind.WIFI.key)
        val wanted = UsbPick.candidates(UsbPick.Kind.WIFI, all).filter { saved == null || UsbPick.id(it) == saved }
        if (wanted.isEmpty()) {
            if (sessions.isNotEmpty()) return
            UsbPick.waitingFor(context, UsbPick.Kind.WIFI, all)?.let { idle = "USB WiFi: waiting for $it, picked in Settings"; return }
            if (askedUnlisted) return
            if (all.any { d -> UsbDrop.storageMode(d.vendorId, (0 until d.interfaceCount).map { d.getInterface(it).interfaceClass }) }) {
                val storage = "USB WiFi adapter is in storage mode (it shows up as a driver disk): this kind isn't supported"
                if (storage != idle) log(storage)
                idle = storage
                return
            }
            val known = all.firstOrNull { knownOnly(it) != null }
            val newStatus = known?.let { "USB WiFi adapter (${knownOnly(it)}) found - this chip isn't supported yet" }.orEmpty()
            if (known != null && newStatus != idle) log("%04x:%04x (%s) plugged in: not supported yet".format(known.vendorId, known.productId, knownOnly(known)))
            idle = newStatus
            return
        }
        // Back on the bus before Android said it was gone (or it never says): the old session would keep its share of the channels.
        for (s in sessions.filter { s -> all.none { it.deviceName == s.device } }) {
            log("${s.chip.name}: that adapter is off the USB bus - ending its session")
            s.stop(); sessions -= s
        }
        var asked = askedUnlisted
        for (d in wanted) {
            if (sessions.any { it.device == d.deviceName }) continue
            if (!mgr.hasPermission(d)) {
                idle = if (d.deviceName in UsbDenied.paths) "USB WiFi adapter found - USB access was refused; plug it in again to be asked again"
                    else "USB WiFi adapter found - allow USB access on the prompt"
                // One prompt at a time: Android shows the next adapter's after this one is answered.
                if (ask && !asked && d.deviceName !in UsbDenied.paths) {
                    asked = true
                    log("%04x:%04x (%s) plugged in - asking for USB access".format(d.vendorId, d.productId, chipOf(d)?.name))
                    val pi = PendingIntent.getBroadcast(context, 1, Intent(ACTION_PERMISSION).setPackage(context.packageName),
                        PendingIntent.FLAG_MUTABLE)
                    runCatching { mgr.requestPermission(d, pi) }
                }
                continue
            }
            val chip = chipOf(d)!!
            val missing = Firmware.missing(context, chip.driver)
            if (missing.isNotEmpty()) {
                if (firmwareNeeded != chip) {
                    log("${chip.name} needs firmware that isn't downloaded yet: ${missing.joinToString { it.name }}")
                    FirmwarePrompt.notify(context, chip.name)
                }
                firmwareNeeded = chip
                idle = "USB WiFi (${chip.name}) needs its chip firmware: tap the notification, or this line in Settings, to download it"
                continue
            }
            if (firmwareNeeded == chip) firmwareNeeded = null
            launch(context, d, chip)
        }
    }

    private fun launch(context: Context, d: UsbDevice, chip: Chip) {
        val s = Session(d.deviceName, chip)
        s.status = "USB WiFi (${chip.name}) · starting…"
        sessions += s
        log("Starting ${chip.name} (${"%04x:%04x".format(d.vendorId, d.productId)}) - RF Sentinel ${com.rfsentinel.app.BuildConfig.VERSION_NAME}, " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}" +
            if (sessions.size > 1) " - adapter ${sessions.size} of ${sessions.size}, sharing the channels" else "")
        val previous = lastThread[d.deviceName]
        lastThread[d.deviceName] = Thread({
            current.set(s)
            var last = ""
            val began = System.currentTimeMillis()
            runCatching {
                // A quick stop and start: the last session switches the adapter off as it ends; let it finish first.
                // An adapter that just dropped off USB (the car's power going) ends slowly: its transfers time out one by one
                // (4 s seen). Giving up after 3 s left it off for the rest of the scan, with nothing in the log.
                var waited = 0
                while (previous?.isAlive == true && !s.stopped && waited < PREVIOUS_WAIT_S) { previous?.join(1_000); waited++ }
                if (previous?.isAlive == true) {
                    if (!s.stopped) log("${chip.name}: not started - the last session is still stopping after $waited s (unplug and replug the adapter)")
                    last = "USB WiFi (${chip.name}): the last session is still stopping - unplug and replug the adapter"; return@runCatching
                }
                if (waited > 3) log("${chip.name}: the last session took $waited s to stop")
                band = com.rfsentinel.app.util.Prefs.wifiBand(context)
                logAll = com.rfsentinel.app.util.Prefs.usbWifiLogAll(context)
                LockOn.enabled = com.rfsentinel.app.util.Prefs.usbLockOn(context)
                rawMode = com.rfsentinel.app.util.Prefs.wifiRaw(context)
                UsbCtl.reset()
                val onStatus: (String) -> Unit = { text -> s.status = text; last = text }
                val onFrames: (List<MonitorSighting>) -> Unit = { list -> onSightings?.invoke(list) }
                /** Runs one driver instance, stoppable through the session. */
                fun go(abort: () -> Unit, run: () -> Unit) { s.abortDriver = abort; if (!s.stopped) run() }
                when (chip.driver) {
                    Driver.RTL88XXAU -> {
                        Rtl8821auMonitor.scan5g = com.rfsentinel.app.util.Prefs.rtl8821au5g(context)
                        Rtl8821auMonitor.lightEnabled = com.rfsentinel.app.util.Prefs.usbAdapterLight(context)
                        Rtl8821auMonitor().let { m -> go(m::abort) { m.run(context, d, onStatus, onFrames) } }
                    }
                    Driver.RTL8812AU -> Rtl8812auMonitor().let { m -> go(m::abort) { m.run(context, d, onStatus, onFrames) } }
                    Driver.RTL88X2BU -> {
                        Rtl8822buMonitor.v2xOn = com.rfsentinel.app.util.Prefs.usbV2x(context)
                        Rtl8822buMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    }
                    Driver.RTL8821CU -> {
                        Rtl8822buMonitor.v2xOn = com.rfsentinel.app.util.Prefs.usbV2x(context)
                        Rtl8822buMonitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames, cu = true) } }
                    }
                    Driver.RTL8822CU ->
                        Rtl8822buMonitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames, c22 = true) } }
                    Driver.RTL8187 -> Rtl8187Monitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.RT3070 -> Rt3070Monitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.RTL8814AU -> Rtl8814auMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.MT7612U -> Mt7612uMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames) } }
                    Driver.MT7610U -> Mt7612uMonitor().let { m -> go(m::abort) { m.run(context, d, chip.name, onStatus, onFrames, x0 = true) } }
                    Driver.MT7921U -> Mt7921uMonitor().let { m -> go(m::abort) {
                        var tries = 0
                        do { m.run(context, d, chip.name, onStatus, onFrames) } while (m.reopen && !s.stopped && tries++ < 2)
                    } }
                    Driver.MT7925U -> Mt7921uMonitor(c3 = true).let { m -> go(m::abort) {
                        var tries = 0
                        do { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } while (m.reopen && !s.stopped && tries++ < 2)
                    } }
                    Driver.AR9271 -> Ar9271Monitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } }
                    Driver.MT7601U -> Mt7601uMonitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } }
                    Driver.RTL8188EU, Driver.RTL8188FU, Driver.RTL8192EU ->
                        Rtl8188eMonitor(Rtl8188Chip.valueOf(chip.driver.name)) // same names in both
                            .let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } }
                    Driver.RTL8852AU -> Rtl8852auMonitor().let { m -> go(m::abort) { m.run(context, d, "${chip.name} (experimental)", onStatus, onFrames) } }
                }
            }.onFailure {
                log("Driver stopped: ${describe(it)}"); last = "USB WiFi adapter error: ${it.message}"
                // The firmware file vanished or failed to load after the check above: offer the download again.
                if (Firmware.missing(context, chip.driver).isNotEmpty()) { firmwareNeeded = chip; FirmwarePrompt.notify(context, chip.name) }
            }
            synchronized(this) {
                // Never leave the last "live" line behind when the adapter stopped answering on its own.
                if (UsbCtl.gone && !s.stopped) {
                    log("${chip.name}: the adapter stopped answering (${UsbCtl.run} register accesses failed in a row)")
                    val listed = runCatching { context.getSystemService(UsbManager::class.java).deviceList.containsKey(d.deviceName) }.getOrDefault(false)
                    log("${chip.name}: " + (if (listed) "still on USB, so the chip or driver hung" else "no longer on USB: power, cable or hub") + " (${UsbDrop.phoneState(context)})")
                    last = "USB WiFi (${chip.name}): the adapter stopped answering" +
                        (if (listed) " but is still on USB (chip or driver)" else " and left USB (power, cable or hub)") + " - unplug it and plug it back in"
                }
                // Only power brings a hung chip back: that stays on screen while the retries go on.
                val hung = !s.stopped && "unplug it" in last
                if (!s.stopped) retryWait(context, d, System.currentTimeMillis() - began)?.let { wait ->
                    log("${chip.name}: stopped by itself and still plugged in - starting it again in ${wait / 1000} s")
                    if (!hung) last = "USB WiFi (${chip.name}): stopped, starting it again…"
                    main.postDelayed({ if (receiver != null) connect(context, ask = false) }, wait)
                }
                sessions -= s
                // It ended on its own (an error, a failed start): its last word stays up while nothing else runs.
                if (!s.stopped && sessions.isEmpty()) idle = last
                if (!s.stopped && sessions.isNotEmpty()) log("${chip.name} stopped; ${sessions.size} adapter${if (sessions.size == 1) "" else "s"} still running, taking over its channels")
            }
        }, "usb-wifi-${sessions.size}").also { it.start() }
    }

    /** How often each device (by path) stopped by itself in a row. */
    private val failures = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** [d]'s session ended by itself after [ranMs]: how long to wait before the next try; null: unplugged. */
    private fun retryWait(context: Context, d: UsbDevice, ranMs: Long): Long? {
        val there = runCatching { context.getSystemService(UsbManager::class.java).deviceList.containsKey(d.deviceName) }.getOrDefault(false)
        if (!there) return null
        val n = failuresNow(failures[d.deviceName] ?: 0, ranMs)
        failures[d.deviceName] = n
        return retryWaitMs(n)
    }
    /** A session that held for a minute starts the count over. */
    internal fun failuresNow(before: Int, ranMs: Long) = if (ranMs > 60_000) 1 else before + 1
    private const val DROP_SETTLE_MS = 1_500L
    private val RETRY_WAITS_MS = longArrayOf(3_000, 10_000, 30_000)
    /** After the quick tries, every 2 minutes as long as it is plugged in: nobody should have to replug it on the road. */
    internal fun retryWaitMs(failures: Int) = RETRY_WAITS_MS.getOrElse(failures - 1) { 120_000L }

    /** Stops the adapter [device], or all of them (null); [newStatus] shows once none is left. */
    @Synchronized
    private fun stopAdapter(device: String?, newStatus: String) {
        for (s in sessions.filter { device == null || it.device == device }) { s.stop(); sessions -= s }
        if (sessions.isEmpty()) {
            idle = newStatus
            com.rfsentinel.app.esp.HeardBy.usb.clear() // unplugged or stopped: nothing is "heard by USB" any more
        }
    }
}
