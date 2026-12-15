# RF Sentinel board firmware

Meshtastic with one module added: the board stays a normal Meshtastic node and also passes the WiFi and Bluetooth it
hears to the RF Sentinel app, like a USB adapter would. Choose what it relays in the app (Settings → External hardware
→ **Board relay**); no reflashing.

- **WiFi**: listens on channels 1–13 (150 ms each) and sends management frames, deauthentications, drone Remote ID
  and the addresses of WiFi clients. Repeats are held back on the board (a network every 5 s, Remote ID every second).
- **Bluetooth**: passive scan, so the board never asks a device for more. Same advert from the same device every 2 s.
- **Only while linked**: it listens only while RF Sentinel is connected and subscribed, and stops when the phone
  leaves. Nothing is stored on the board.
- **Locked like Meshtastic**: with a Bluetooth PIN (the default), only the bonded phone can read or steer the relay.
- **WiFi stays with Meshtastic** when its own WiFi or the Paxcounter module is on: the relay then sends Bluetooth only
  and says why.

Boards: Seeed XIAO ESP32-S3 (with or without the Wio-SX1262 LoRa kit), Heltec V3 / V4, LilyGO T3-S3, T-Beam S3 Core,
T-Beam. Without a LoRa radio Meshtastic shows a "no radio" error and keeps running; the relay works.

## Flash

1. Download `rfsentinel-mesh-<board>-<version>.factory.bin` from the GitHub release (or a build of this workflow).
2. Open <https://espressif.github.io/esptool-js/> in Chrome or Edge, connect the board by USB, add the file at address
   `0x0`, and press **Program**. From a computer with Python: `esptool --chip auto write_flash 0x0 <file>`.
3. Meshtastic settings and Bluetooth pairing survive the flash (the settings area is not written).

Update later with the `.bin` (no `factory`) through Meshtastic's own update, or flash the factory image again.

## Pair with RF Sentinel

Settings → External hardware → **Pair mesh radio** → pick the board. The PIN is on the board's screen, or `123456`
on boards without one. Close the Meshtastic app first: the radio serves one app at a time.

Working when the mesh radio line reads `Board relay · WiFi ch … · Bluetooth · … frames, … adverts` and devices get the
**ESP32** badge. Settings → External hardware → export the mesh radio log to see each step (no addresses or names).

## Build

```
pip install platformio
python firmware/build.py seeed-xiao-s3 heltec-v3 --work <empty folder> --out <folder>
```

`build.py` fetches the pinned Meshtastic release, copies `src/` into it as a module, inserts the two hooks at exact
anchors (and stops if Meshtastic moved them), and runs PlatformIO. `.github/workflows/firmware.yml` builds every board
on each change and attaches the images to published releases.

## Protocol

GATT service `e5f0b000-5246-5345-4e54-494e454c0000`: INFO (read), CONTROL (write), FRAMES (notify). Wire format in
`src/RfsWire.h`; the app's decoder is `SentinelBoardProtocol.kt`, with tests.

Licence: GPL-3.0, like Meshtastic and RF Sentinel.
