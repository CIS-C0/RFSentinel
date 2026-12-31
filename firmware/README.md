# RFS-32, the RF Sentinel board firmware

**RFS-32 Mesh** is Meshtastic with one module added: the board stays a normal Meshtastic node and also passes the WiFi and Bluetooth it
hears to the RF Sentinel app, like a USB adapter would. Choose what it relays in the app (Settings → External hardware
→ **Board relay**); no reflashing.

- **WiFi**: listens on channels 1–13 (110 ms each, more often where networks are) and sends management frames, deauthentications, drone Remote ID
  and the addresses of WiFi clients. What the app already has goes whole again every 10 s and, in between, as a level record of a few
  bytes each time it is heard (0.6.0 with an app that knows them; otherwise a network every 5 s). Remote ID goes every second.
- **Bluetooth**: passive scan, so the board never asks a device for more. The same advert again: a level
  record, whole every 10 s (without them: every 2 s).
- **Only while linked**: it listens only while RF Sentinel is connected and subscribed, and stops when the phone
  leaves. Nothing is stored on the board.
- **Locked like Meshtastic**: with a Bluetooth PIN (the default), only the bonded phone can read or steer the relay.
- **WiFi stays with Meshtastic** when its own WiFi or the Paxcounter module is on: the relay then sends Bluetooth only
  and says why.

Boards: Seeed XIAO ESP32-S3 (with or without the Wio-SX1262 LoRa kit), Heltec V3 / V4, LilyGO T3-S3, T-Beam S3 Core,
T-Beam. Without a LoRa radio Meshtastic shows a "no radio" error and keeps running; the relay works.

**ESP32-C5** (`c5/`): Meshtastic does not run on the C5, so it gets **RFS-32 Relay**, a relay-only firmware (ESP-IDF 5.5, NimBLE) with
the same service and records, listening on 2.4 and 5 GHz. It advertises as `RFS-Relay-xxxx`, bonds with PIN `123456`,
and pairs in the app like a mesh radio (one or the other). The same firmware builds for any ESP32-S3 board (`esp32s3`, 2.4 GHz only),
for S3 boards that have no Meshtastic build.

**CiferTech ESP32-DIV V2** (`esp32div`, experimental, not tested on the real board): the ESP32-S3 relay plus a status page
on its ILI9341 screen and its CC1101 counting signals on 315 and 433.92 MHz (strength only, nothing decoded), shown in the
app's board status line. Receive only: the CC1101 is never put in transmit, and the three nRF24L01, the infrared LED and
the buzzer are held off (nRF24 carrier detection would add nothing next to WiFi and Bluetooth). V1 and CYD wiring are
not covered. Board by [CiferTech](https://github.com/cifertech/ESP32-DIV) (MIT); its schematics and pin definitions gave
the pins, none of its code is used. `test/div_test.c` checks the hardware-free parts.

**5.9 GHz vehicle radio** (ESP32-C5 relay, experimental, off unless chosen in the app): 2 s of every 8 s the board listens for ITS-G5
(802.11p, 5900 MHz) and relays the frames whole, as channel 180. It receives only. The two radio calls and their use come from
[V2X2MAP](https://github.com/pit711/V2X2MAP) (MIT), a fork of opentrafficmap/its-g5-receiver-firmware; they are not in ESP-IDF's
documentation. One radio does it all, so less WiFi is heard meanwhile. The WiFi driver starts afresh after each turn; if WiFi
stays silent all the same, the board restarts and leaves 5.9 GHz off until it is switched off and on in the app.

**USB-C**: every board also relays over its USB port. The app sends `[0x94 0xC5 length u16 BE][command]` (Meshtastic's
framing with a second byte of its own; `build.py` patches Meshtastic's StreamAPI to hand those frames to the module)
and gets record batches back framed the same way, between Meshtastic's own frames. CMD_INFO (0x04) answers with an
INFO record (0x05). The app repeats CMD_CONFIG every 15 s; the board stops 45 s after the last command. A Meshtastic
board paces its USB output to 8 KB/s (a UART bridge at 115200 baud blocks the main loop while it sends). The C5 listens
on UART0 (its USB-serial bridge) and on its own USB port.

## Flash

From the browser: <https://cis-c0.github.io/RFSentinel/esp32-firmware.html#flash> (ESP Web Tools; Chrome or Edge on a
computer, Chrome on Android with an OTG cable). Or download `rfs32-<mesh|relay>-<board>-<version>.factory.bin`
from the GitHub release and run `esptool --chip auto write_flash 0x0 <file>`.

From the app: Settings, "Update a board over USB". It writes the web flasher's files through the loader in the chip's
ROM (`EspFlasher.kt`). `EspFlasherTest` also runs against the real ROM: hold Espressif's QEMU in its loader (ESP32: strap
0x0f on `esp32.gpio`, a blank flash image, `-serial tcp::5573,server,nowait`) and set `RFS_QEMU=5573:tbeam`.

Meshtastic settings survive the flash unless you erase (their area is not written). Bluetooth pairings survive the web
flasher from 0.4.0 on; a whole `factory.bin` written at 0x0 clears them, so pair again (`esptool erase_flash` first for a
factory-fresh board).
Meshtastic boards can also update with the `.bin` (no `factory`) through Meshtastic's own update.

`python tools/firmware_site.py <folder with the images>` puts the newest image of each board (in two parts, around the pairings), its flasher manifest and
`boards.json` in `docs/firmware/` for the site.

## Pair with RF Sentinel

Settings → External hardware → **Pair mesh radio** → pick the board. The PIN is on the board's screen, or `123456`
on boards without one. Close the Meshtastic app first: the radio serves one app at a time.

Working when the mesh radio line reads `Board relay · WiFi ch … · Bluetooth · … frames, … adverts` and devices get the
**ESP32** badge. Settings → External hardware → export the mesh radio log to see each step (no addresses or names).

## Without the phone

With **Keep watching without the phone** on, the board sends its Sentinel Link group what it hears over LoRa
(`src/RfsAlone.cpp`): whole records for new devices, then three bytes each for the ones still there. `src/RfsPlan.h`
decides when, from the packets' air time, the channel's use and the region's duty cycle; `test/plan_test.cpp` checks it on
a computer and prints how long 80 devices take. The setup blob's last bytes say whether the app reads the short packets;
with an older app the board keeps 0.3.0's packets and pace. INFO ends with `state`, `sent` and `boots` (1 = first start
since erased).

The app can tell a board to watch, stop, save power (listen 15 s of each minute while alone) or restart, over its own link
(CMD_CONTROL 0x07) or from afar over the group's LoRa channel (packet version 6, answered with version 7). A command
counts once, for one board, within 10 minutes when the board has a clock; it is written to flash before it is done.
CMD_NET (0x08) gives the board a home WiFi and an MQTT broker, off unless the app sends it (`src/RfsNet.cpp`): every
5 minutes, or down to every 10 seconds if the app says so, it stops listening on WiFi, joins, sends the same sealed packets, and listens again. TLS is encrypted, but
the broker's certificate is not checked. When the broker can't be reached it asks Android's test address
(`connectivitycheck.gstatic.com`) over plain HTTP: a network with a sign-in page answers itself, with the page's address.
After a failed send it tries again in 1, 2, 4, then every 5 minutes (10 when the network isn't there), sooner after a phone came by.
When sends that worked before fail for 30 minutes, or one never ends, the board restarts itself, once until a send works again.
CMD_LOOK (0x09) does only that test, also while a phone is linked, and sends the address to the app in REC_LINK records.

## Build

```
pip install platformio esptool
python firmware/build.py seeed-xiao-s3 heltec-v3 esp32c5 --work <empty folder> --out <folder>
```

`build.py` fetches the pinned Meshtastic release, copies `src/` into it as a module, inserts the two hooks at exact
anchors (and stops if Meshtastic moved them), and runs PlatformIO. `esp32c5` builds `c5/` instead and merges one image
for offset 0; `test/relay_test.c` checks its hardware-free parts (`src/relay.h`) on a computer. `.github/workflows/firmware.yml` builds every board
on each change and attaches the images to published releases.

## Test without a board

`firmware/test/bench.py`, on Linux or WSL:

- `host`: the module on fake hardware, under the address, undefined behaviour and thread sanitizers: phone storms, power cuts,
  60 days of uptime, hostile input, and the app's own bytes (`test/golden`, checked by the app's tests as well).
- `speed`: how soon and how often each device reaches the app, in simulated streets, next to a timing model of OUI-SPY's
  default settings; it fails when RFS-32 gets slower than what is written in `test/bench/speed_test.cpp`. No radio in it: a model, not a measurement.
- `native`: Meshtastic's own Linux build with the module, three nodes on a simulated LoRa channel, Meshtastic's Python client as the phone.
- `images FOLDER --old FOLDER`: the release images: checksum, chip, update over an older version, boot in QEMU.
- `qemu IMAGE`: the whole firmware in Espressif's QEMU with an emulated phone (Bumble). The image comes from
  `build.py heltec-v3 --emu`, which replaces the Bluetooth controller and the WiFi driver; never flash that one.

Not covered: the real radios and their sharing of one antenna, real LoRa, power supply, and the ESP32-C5 (no QEMU for it).

## Protocol

GATT service `e5f0b000-5246-5345-4e54-494e454c0000`: INFO (read), CONTROL (write), FRAMES (notify). Wire format in
`src/RfsWire.h`; the app's decoder is `SentinelBoardProtocol.kt`, with tests.

Licence: GPL-3.0, like Meshtastic and RF Sentinel.
