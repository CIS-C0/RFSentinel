# USB WiFi monitor-mode drivers: sources and licenses

These drivers run USB WiFi adapters in receive-only monitor mode from userspace.

- `Rtl8821auMonitor.kt` and `Rtl8821auTables.kt` drive Realtek RTL8811AU / RTL8821AU adapters (e.g. ALFA AWUS036ACS).
- `Rtl8812auMonitor.kt` and `Rtl8812auTables.kt` drive Realtek RTL8812AU adapters (e.g. ALFA AWUS036ACH), 2.4 + 5 GHz, receive only - experimental. The tables are generated from the vendor driver (see below).
- `Rtl8822buMonitor.kt` and `Rtl8822bTables.kt` drive Realtek RTL8812BU / RTL8822BU adapters, with the register tables as text in `assets/usbwifi/rtl8822b_*.txt` (the firmware `rtl8822b_fw.bin` is downloaded on first use in the FOSS build).
- `Rtl8821c.kt` drives Realtek RTL8811CU / RTL8821CU adapters - experimental - on top of the RTL8822B driver, with the register tables as text in `assets/usbwifi/rtl8821c_*.txt`. Neither build carries its firmware `rtl8821c_fw.bin`: it is downloaded on first use.
- `Rtl8822c.kt` drives Realtek RTL8812CU / RTL8822CU adapters - experimental - on top of the RTL8822B driver, with the register tables as text in `assets/usbwifi/rtl8822c_*.txt`. Its firmware `rtl8822c_fw.bin` is downloaded on first use.
- `Rtl8187Monitor.kt` drives Realtek RTL8187L / RTL8187B adapters (e.g. ALFA AWUS036H). They need no firmware.
- `Rt3070Monitor.kt` drives Ralink RT3070 adapters (e.g. ALFA AWUS036NH / AWUS036NEH) and RT5370 / RT5372 ones, with Ralink's firmware in `assets/usbwifi/rt2870.bin`.
- `Rtl8814auMonitor.kt` and `Rtl8814auTables.kt` drive Realtek RTL8814AU adapters (e.g. ALFA AWUS1900), 2.4 + 5 GHz.
- `Mt7612uMonitor.kt` drives MediaTek MT7612U / MT7632U adapters (e.g. ALFA AWUS036ACM), 2.4 + 5 GHz, with MediaTek's firmware in `assets/usbwifi/mt7662*.bin`. It also drives MT7610U adapters (e.g. TP-Link Archer T2UHP), 2.4 + 5 GHz - experimental - with the tables in `Mt7610uTables.kt` and MediaTek's firmware in `assets/usbwifi/mt7610u.bin`.
- `Mt7921uMonitor.kt` drives MediaTek MT7921AU WiFi 6E adapters (e.g. ALFA AWUS036AXML), 2.4 + 5 + 6 GHz - experimental - with MediaTek's ROM patch and firmware in `assets/usbwifi/WIFI_*MT7961*.bin`. It also drives MT7925U WiFi 7 adapters (Netgear A8500 / A9000) - experimental; neither build carries their firmware: it is downloaded on first use.
- `Rtl8852auMonitor.kt` and `Rtl8852aTables.kt` drive Realtek RTL8832AU / RTL8852AU WiFi 6 adapters, 2.4 + 5 GHz - experimental.
- `Ar9271Monitor.kt` and `Ar9271Tables.kt` drive Atheros AR9271 adapters (e.g. ALFA AWUS036NHA) - experimental - with the open ath9k_htc firmware in `assets/usbwifi/htc_9271-1.4.0.fw`.
- `Rtl8188eMonitor.kt` drives Realtek RTL8188EU / RTL8188EUS (e.g. TP-Link TL-WN722N v2 / v3), RTL8188FU and RTL8192EU (e.g. TP-Link TL-WN823N v2 / v3) adapters, 2.4 GHz - experimental - with the register tables as text in `assets/usbwifi/rtl8188e_*.txt`, `rtl8188f_*.txt` and `rtl8192e_*.txt` and Realtek's firmware in `assets/usbwifi/rtlwifi_*.bin`.
- `Mt7601uMonitor.kt` and `Mt7601uTables.kt` drive MediaTek MT7601U adapters, 2.4 GHz - experimental - with MediaTek's firmware in `assets/usbwifi/mt7601u.bin`.
- `BulkRx.kt` is the USB receive loop of the RTL8187, RT3070, RTL8814AU, MT7612U, MT7601U, AR9271 and RTL8188 / 8192EU drivers.
- The FREE-WiLi 2 (an ESP32-C5 WiFi board with a USB console) is read by `esp/EspReader.kt` / `esp/EspReports.kt` (FreeWiliReports), ported from Wardrive Go.
- `UsbBluetooth.kt`, `HciUsb.kt`, `BtMediatek.kt` and `BtRealtek.kt` use the Bluetooth part of a USB adapter (a Bluetooth dongle, or the Bluetooth side of an MT7921AU or Realtek combo adapter) as a second LE scanner, receive only: standard HCI over USB, with MediaTek's and Realtek's firmware set-up.
- `LockOn.kt` keeps an adapter on the channel of a police-type network, `HopPlan.kt` orders the channels and `ChannelHold.kt` holds the channel for every driver.
- `MonitorFrames.kt` turns the received 802.11 frames into access points and client devices for all of them.
- `AntennaCheck.kt` (and the Antenna check screen) compares the adapter's antennas on a reference access point: per-chain signal with Zero and Identify, and an A / B swap test, after the antenna check in Wardrive Go (written anew here, no code copied).

| Part | Origin | License |
|---|---|---|
| Lock-on, police-channels-first order and gain floor per band, and the direction of a signal (`detect/Direction.kt`, `detect/AheadBehind.kt`: ahead, behind or moving with you) | [finding-life-alpha's fork of RF Sentinel](https://github.com/finding-life-alpha/RFSentinel), branch `field/direction`; extended to every adapter here | GPL-3.0 |
| RTL8811AU / 8821AU register tables (power-on sequence, MAC / BB / AGC / RF tables, channel tuning) | Realtek 88xxau Linux driver, as maintained in [aircrack-ng/rtl8812au](https://github.com/aircrack-ng/rtl8812au) | GPL-2.0 |
| RTL8811AU / 8821AU userspace USB driver and 802.11 frame parsing | [Wardrive Go](https://github.com/RocketGod-git/wardrive-go) by RocketGod | GPL-3.0 |
| RTL8812AU power-on flow (Hal8812PwrSeq), MAC / baseband / AGC / radio A and B tables (halhwimg8812a_*), board-type (RFE) pin set-up and efuse reading, band / channel / 20 MHz bandwidth switching | Realtek rtl8812au Linux driver, as maintained in [aircrack-ng/rtl8812au](https://github.com/aircrack-ng/rtl8812au) (the vendor's condition blocks resolved for a USB board without external PA / LNA; transmit, power and firmware parts left out) | GPL-2.0 |
| RTL8812BU / 8822BU bring-up (power sequence, HalMAC firmware download, MAC init, channel tuning, gain control, RX descriptor parsing) | [devourer](https://github.com/OpenIPC/devourer) by OpenIPC, `src/jaguar2/` | GPL-2.0 |
| RTL8812CU / 8822CU (power sequence, MAC set-up, DAC calibration, channel tuning, signal report) and its register tables | Linux `rtw88` (`rtw8822c.c`, `rtw8822c.h`, `rtw8822c_table.c`, `mac.c`, `phy.c`, `coex.c`; Copyright (c) 2018-2019 Realtek Corporation) | GPL-2.0 OR BSD-3-Clause |
| RTL8811CU / 8821CU (power sequence, FIFO layout, channel tuning, antenna switch, signal report) and its register tables | Linux `rtw88` (`rtw8821c.c`, `rtw8821c.h`, `rtw8821c_table.c`, `mac.c`, `coex.c`; Copyright (c) 2018-2019 Realtek Corporation) | GPL-2.0 OR BSD-3-Clause |
| RTL8832AU / 8852AU (power sequence, firmware download, MAC / BB / RF set-up, antenna grant, channel tuning, signal report) and its register tables | Linux `rtw89` (`core.c`, `mac.c`, `fw.c`, `phy.c`, `coex.c`, `efuse.c`, `usb.c`, `rtw8852a.c`, `rtw8852a_table.c`; checked against commit ec8fa15f156e; Copyright (c) 2019-2020, 2025 Realtek Corporation) | GPL-2.0 OR BSD-3-Clause |
| RTL8188EU / 8188FU / 8192EU (power-on, packet memory, firmware load, MAC / baseband / radio set-up, channel tuning, receive descriptor and signal report) and their register tables | OpenBSD [`urtwn`](https://github.com/openbsd/src/blob/8d226cac19f6b71eeb8f68e9b1db0b83fb6b11fa/sys/dev/usb/if_urtwn.c) / `rtwn`: `sys/dev/usb/if_urtwn.c` 1.115 and `sys/dev/ic/r92creg.h` 1.32 (commit 8d226cac19f6), `sys/dev/ic/rtwn.c` 1.63 (commit 1af8a7f83725); copyright notices and licence below. The Linux `rtl8xxxu` driver is GPL-2.0-only: nothing was taken from it | ISC |
| RTL8188EU / 8188FU / 8192EU firmware `rtlwifi_rtl8188eufw.bin` (28.0), `rtlwifi_rtl8188fufw.bin` (4.0) and `rtlwifi_rtl8192eu_nic.bin` (35.7) (unmodified, from linux-firmware `rtlwifi/`) | Realtek Semiconductor Corp. | Redistributable binary, see `assets/usbwifi/LICENCE.rtlwifi_firmware.txt` |
| RTL8822B firmware image and phydm BB / AGC / RF tables | Realtek rtl88x2bu Linux driver, as extracted by devourer | Realtek firmware / GPL-2.0 |
| RTL8187L / 8187B bring-up, RTL8225 / RTL8225Z2 radio tuning and RX descriptor handling | Linux kernel `rtl8187` driver (Michael Wu, Andrea Merello, Herton Ronaldo Krzesinski, Hin-Tak Leung, Larry Finger; register values from Realtek's r8187 driver), with Kismet's [Android PCAP Capture](https://www.kismetwireless.net/android-pcap/) (Mike Kershaw / Dragorn; signal-strength work by Jinghao Shi, via Gabriel Nyman's AndroidPCAP fork) as the USB reference | GPL-2.0 |
| RT3070 userspace USB driver (firmware load, MAC / BBP / RF init, channel tuning, RX parsing) | [Wardrive Go](https://github.com/RocketGod-git/wardrive-go) by RocketGod, following the Linux `rt2800usb` / `rt2800lib` driver (rt2x00 project) | GPL-3.0 / GPL-2.0-or-later |
| RT3070 firmware `rt2870.bin` (version 36, unmodified, from [linux-firmware](https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git)) | Ralink Technology Corporation (now MediaTek) | Redistributable binary, see `assets/usbwifi/LICENCE.ralink-firmware.txt` |
| RTL8814AU, MT7612U and AR9271 userspace USB drivers, FREE-WiLi 2 console reader | [Wardrive Go](https://github.com/RocketGod-git/wardrive-go) by RocketGod, following Realtek's 8814au driver and the Linux `mt76x2u` and `ath9k_htc` drivers | GPL-3.0 |
| RTL8814AU register tables | Realtek 8814au driver, as used by Wardrive Go | GPL-2.0 |
| AR9271 register tables | Linux `ath9k` (`ar9002_initvals.h`), as used by Wardrive Go | ISC |
| AR9271 raw signals (`Ar9271Spectral.kt`): spectral-scan registers and set-up, report layout and checks | Linux `ath9k` (`common-spectral.c`, `common-spectral.h`, `ar9002_phy.c`, `hw.c`; Copyright (c) 2008-2013 Atheros Communications / Qualcomm Atheros, Inc.) | ISC |
| MT7610U bring-up, channel tuning and calibration; register tables in `Mt7610uTables.kt` | Linux `mt76x0` (`initvals.h`, `initvals_init.h`, `initvals_phy.h`, `phy.c`, `init.c`, `usb.c`, `usb_mcu.c`; Ralink Technology, Felix Fietkau, Jakub Kicinski, Stanislaw Gruszka, Lorenzo Bianconi) | GPL-2.0 |
| MT7601U (start-up, firmware load, MAC / baseband / radio set-up, receiver calibration, channel tuning, receive header and signal) and its register tables in `Mt7601uTables.kt`; the transmitter's calibrations, power, keys and beacon left out, auto-responder off | OpenBSD [`mtw`](https://github.com/openbsd/src/blob/05130e4bf1562bb5b5892c6e2d2e2c5b28c5156b/sys/dev/usb/if_mtw.c): `sys/dev/usb/if_mtw.c` 1.13 (commit 05130e4bf156), `sys/dev/usb/if_mtwvar.h` 1.1 (commit 57a8187dd6ec), `sys/dev/ic/mtwreg.h` 1.2 (commit c06983ae919a); copyright notices and licence below. The Linux `mt7601u` driver is GPL-2.0-only: nothing was taken from it | ISC |
| MT7601U firmware `mt7601u.bin` (34, unmodified, from linux-firmware) | Ralink, a MediaTek company | Redistributable binary, see `assets/usbwifi/LICENCE.ralink_a_mediatek_company_firmware` |
| MeshCore companion radio protocol in `esp/MeshRadio.kt` (written from the protocol, no code copied) | [MeshCore](https://meshcore.co.uk) | MIT |
| MT7610U firmware `mt7610u.bin` (unmodified, from linux-firmware) | Ralink, a MediaTek company | Redistributable binary, see `assets/usbwifi/LICENCE.ralink_a_mediatek_company_firmware` |
| MT7612U firmware `mt7662.bin` and ROM patch `mt7662_rom_patch.bin` (unmodified, from linux-firmware) | Ralink, a MediaTek company | Redistributable binary, see `assets/usbwifi/LICENCE.ralink_a_mediatek_company_firmware` |
| MT7921AU userspace USB driver (WFSYS reset, USB / WFDMA setup, ROM patch and firmware download, MCU command framing, efuse calibration push, monitor filters and sniffer mode, channel switching, RX descriptor parsing) | [mt76-usb-macos](https://github.com/Network-Weather/mt76-usb-macos) by Network Weather (Copyright (c) 2026 Primatech Paper Co LLC d/b/a Network Weather), a transcription of the MT7921 path of the Linux mt76 driver ([openwrt/mt76](https://github.com/openwrt/mt76): Copyright (C) 2020-2023 MediaTek Inc., (C) 2018 Lorenzo Bianconi, (C) 2016 Felix Fietkau) | BSD-3-Clause-Clear |
| MT7925U part of that driver (WFSYS reset, unified commands for capability, efuse, receive filter and channel, connac3 command and RX descriptors) | [mt76-usb-macos](https://github.com/Network-Weather/mt76-usb-macos) commit 336c9f9cd6f8 (`mt7925u.py`, `rxd_connac3.py`; same copyright as above) and Linux mt76 ([openwrt/mt76](https://github.com/openwrt/mt76) commit ddead0a725de, `mt7925/`, `mt792x_usb.c`, `mt76_connac3_mac.h`; Copyright (C) 2023 MediaTek Inc.) | BSD-3-Clause-Clear |
| MT7925U ROM patch `WIFI_MT7925_PATCH_MCU_1_1_hdr.bin` and firmware `WIFI_RAM_CODE_MT7925_1_1.bin` (unmodified, downloaded from linux-firmware commit e981caea6ed3 after asking, in neither build) | MediaTek Inc. | Redistributable binary, see `assets/usbwifi/LICENCE.mediatek` |
| MT7921AU ROM patch `WIFI_MT7961_patch_mcu_1_2_hdr.bin` and firmware `WIFI_RAM_CODE_MT7961_1.bin` (unmodified, from linux-firmware commit e981caea6ed3) | MediaTek Inc. | Redistributable binary, see `assets/usbwifi/LICENCE.mediatek` |
| MT7921AU newer ROM patch and firmware, only when chosen in Settings (the same two files of linux-firmware commit fa7d56fb81f7, unmodified, in neither build: downloaded once from kernel.org after asking) | MediaTek Inc. | Redistributable binary, see `assets/usbwifi/LICENCE.mediatek` |
| MT7921AU raw I/Q capture (`Mt7921Iq.kt` and the dwells in `Mt7921uMonitor.kt`): the firmware patch runs (applied in memory at each start to the unmodified `WIFI_RAM_CODE_MT7961_1.bin`, never stored or distributed patched), the stream start / stop and register layout, the SPECTRUM_CTRL command, the IQB2 block header and the DENSE40 sample layout | [Mtk79ICAP](https://github.com/MtkWifiRev/Mtk79ICAP) (Copyright (c) 2026 the MtkWifiRev contributors): `firmware/mt7961-iq-fw-v66.py` and `userspace/libmt7921iq` (MIT), `driver/mt7921/iqstream.c` and `spectrum.c` (built on openwrt/mt76) | MIT; driver parts BSD-3-Clause-Clear |
| AR9271 firmware `htc_9271-1.4.0.fw` (unmodified, from linux-firmware; Wardrive Go ships a build that differs in 10 bytes) | [open-ath9k-htc-firmware](https://github.com/qca/open-ath9k-htc-firmware), Qualcomm Atheros and others | Free software, see `assets/usbwifi/LICENCE.open-ath9k-htc-firmware` |
| USB Bluetooth HCI transport (class control commands, interrupt-endpoint event reassembly) | Linux `btusb` driver (`drivers/bluetooth/btusb.c`: Marcel Holtmann and others) | GPL-2.0 |
| MT7921AU Bluetooth set-up (chip ID, WMT patch download, subsystem reset, function on / off) | Linux `btmtk` driver (`drivers/bluetooth/btmtk.c`, Copyright (c) 2021 MediaTek Inc.) | GPL-2.0 |
| Realtek Bluetooth set-up (chip identification, v1 epatch parsing, firmware / config download) | Linux `btrtl` driver (`drivers/bluetooth/btrtl.c`, Copyright (C) 2015 Endless Mobile, Inc.; Realtek Semiconductor Corp.) | GPL-2.0 |
| MT7921AU Bluetooth firmware `BT_RAM_CODE_MT7961_1_2_hdr.bin` (unmodified, from linux-firmware) | MediaTek Inc. | Redistributable binary, see `assets/usbwifi/LICENCE.mediatek` |
| Realtek Bluetooth firmware and config files `bt_rtl*.bin` (unmodified, from linux-firmware `rtl_bt/`) | Realtek Semiconductor Corp. | Redistributable binary, see `assets/usbwifi/LICENCE.rtlwifi_firmware.txt` |
| RTL-SDR driver (`sdr/RtlSdr.kt`: RTL2832U baseband, R820T / R828D tuner, RTL-SDR Blog V4 and V4L band switching) | [librtlsdr](https://github.com/osmocom/rtl-sdr) (osmocom: Steve Markgraf, Dimitri Stolnikov and others; R82xx code by Mauro Carvalho Chehab and Steve Markgraf; Blog V4 support by RTL-SDR Blog) | GPL-2.0-or-later |
| Integration into RF Sentinel; removal of handshake / PMKID capture (8821AU, RT3070) and of every transmit, beamforming and calibration-for-TX path (8822BU, RTL8187); RT3070 fixes checked against the kernel (eFuse addressing, EEPROM reads, DMA / frame-length setup, receive gain, external LNA, EEPROM BBP overrides); MT7612U: bad-checksum frames dropped, auto-responder off, kernel ROM-patch rule; MT7610U: auto-responder off, TSSI, TX power and beacon setup left out, channels recalibrated on a timer while hopping; AR9271: signal relative to the noise floor, FCS removed, packets spanning transfers reassembled, WMI answers matched, running firmware reused; MT7921AU: Android USB host API instead of IOKit, no port reset, commands while receiving answered on the shared endpoint without blocking, bad-checksum frames dropped, failed register reads never written back, every transmit path (injection, TX descriptors) left out | RF Sentinel (CIS-C0) | GPL-3.0 |

The non-free firmware files (Ralink, MediaTek, Realtek) ship in the full build only
(`app/src/full/assets/usbwifi`). The FOSS build asks before downloading those same
files from linux-firmware on kernel.org, pinned to commit e981caea6ed3 and checked
against their SHA-256 (`Firmware.kt`); the ath9k_htc firmware and the RTL8822B register
tables ship in both builds.

RF Sentinel is distributed under the GNU GPL v3.0 (see `LICENSE`). The register
values and firmware are hardware configuration data from Realtek's driver; credit
and thanks to Realtek, the aircrack-ng rtl8812au maintainers, RocketGod for
Wardrive Go, OpenIPC for devourer, Network Weather for mt76-usb-macos, MediaTek and
the mt76 authors, the Linux btusb / btmtk / btrtl authors, the Linux rtl8187 and rt2x00 authors, and Kismet. The Ralink and MediaTek firmware is redistributed under its own licences
(binary only, unmodified, no reverse engineering), reproduced in
`assets/usbwifi/LICENCE.ralink-firmware.txt` and
`assets/usbwifi/LICENCE.ralink_a_mediatek_company_firmware` and
`assets/usbwifi/LICENCE.mediatek` and `assets/usbwifi/LICENCE.rtlwifi_firmware.txt` (Realtek WiFi and Bluetooth firmware) (MT7961: redistributed for use with MediaTek
chipsets, as separate files not covered by this app's GPL); the ath9k_htc firmware
is free software (`assets/usbwifi/LICENCE.open-ath9k-htc-firmware`, sources at
https://github.com/qca/open-ath9k-htc-firmware).

The MT7921AU driver's BSD-3-Clause-Clear licence (copyright notices, conditions and
disclaimer) is reproduced in full in `assets/usbwifi/LICENCE.mt76-usb-macos`, which ships
inside the app. No patent rights are granted by that licence.

The ISC licence of the OpenBSD drivers (`if_urtwn.c`, `rtwn.c`, `r92creg.h`; `if_mtw.c`, `if_mtwvar.h`, `mtwreg.h`):

> Copyright (c) 2007-2010 Damien Bergamini
> Copyright (c) 2013-2014 Kevin Lo
> Copyright (c) 2015 Stefan Sperling
> Copyright (c) 2016 Nathanial Sloss
> Copyright (c) 2021 James Hastings
>
> Permission to use, copy, modify, and distribute this software for any
> purpose with or without fee is hereby granted, provided that the above
> copyright notice and this permission notice appear in all copies.
>
> THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
> WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
> MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR
> ANY SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
> WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN
> ACTION OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF
> OR IN CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.

The MIT license of Mtk79ICAP:

> Copyright (c) 2026 the MtkWifiRev contributors
>
> Permission is hereby granted, free of charge, to any person obtaining a copy
> of this software and associated documentation files (the "Software"), to deal
> in the Software without restriction, including without limitation the rights
> to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
> copies of the Software, and to permit persons to whom the Software is
> furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all
> copies or substantial portions of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
> IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
> FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
> AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
> LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
> OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
> SOFTWARE.
