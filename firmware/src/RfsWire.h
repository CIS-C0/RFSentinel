// RF Sentinel relay: what goes over Bluetooth or USB between the board and the app.
// SPDX-License-Identifier: GPL-3.0-only
// Keep in step with app/src/main/java/com/rfsentinel/app/esp/SentinelBoardProtocol.kt.
// Plain C as well: the ESP32-C5 relay (c5/) is an ESP-IDF C program.
#pragma once

#include <stdint.h>

#ifdef __cplusplus
namespace rfs
{
#endif

// GATT service and characteristics (random base, fixed forever).
#define RFS_SERVICE_UUID "e5f0b000-5246-5345-4e54-494e454c0000"
#define RFS_INFO_UUID "e5f0b001-5246-5345-4e54-494e454c0000"    // read: "rfs=1;fw=..;mesh=..;hw=..;lora=0|1;wifi=0|1;reset=<esp_reset_reason>;alone=<hash hex>|0;state=..;sent=..;boots=..;id=..;ctl=<bits hex>;net=<hash hex>|0;netst=.."
#define RFS_CONTROL_UUID "e5f0b002-5246-5345-4e54-494e454c0000" // write: commands below, up to 512 bytes
#define RFS_FRAMES_UUID "e5f0b003-5246-5345-4e54-494e454c0000"  // notify: records below

static const char *const FW_VERSION = "0.6.1";
static const uint8_t PROTOCOL = 1;

// Each notification holds whole records: [type u8][length u16 LE][payload].
enum RecordType {
    REC_WIFI = 0x01,   // [channel u8][rssi i8][flags u8: bit0 cut short][802.11 frame, no FCS]
    REC_BLE = 0x02,    // [address type u8][address 6, LSB first][rssi i8][PDU type u8][advertising data]
    REC_STATUS = 0x03, // see Status below, little endian
    REC_NOTE = 0x04,   // short ASCII line for the app's hardware log (never addresses or names)
    REC_INFO = 0x05,   // the INFO characteristic's text, answering CMD_INFO (USB has no characteristics)
    REC_LINK = 0x07,   // answers CMD_LOOK, after an info record: [part u8, from 0][parts u8][a piece of the sign-in page's address], "" = none
    REC_WIFI_LEVEL = 0x08, // [channel u8][address 6][rssi i8]: this sender again, nothing new but its level (CFG_LEVELS)
    REC_BLE_LEVEL = 0x09,  // [address type u8][address 6, LSB first][rssi i8]: same for its last advert
    REC_SUBGHZ = 0x06, // [signals on 315 MHz u32][on 433.92 MHz u32] since the board started (ESP32-DIV); older apps skip it
};

enum StatusFlag {
    ST_WIFI_ON = 0x01,
    ST_BLE_ON = 0x02,
    ST_WIFI_BLOCKED = 0x04, // Meshtastic's own WiFi or the Paxcounter holds the WiFi radio
    ST_LORA = 0x08,         // a LoRa radio answered at boot
    ST_5GHZ = 0x10,         // the board also listens on 5 GHz (ESP32-C5)
    ST_ALONE = 0x20,        // the board keeps watching and sends matches over LoRa when no phone is linked
};

#pragma pack(push, 1)
typedef struct Status {
    uint32_t uptimeS;
    uint32_t wifiHeard, wifiSent;
    uint32_t bleHeard, bleSent;
    uint32_t dropped; // records lost because the link was slower than the air
    uint16_t freeHeapKb;
    uint8_t channel;
    uint8_t flags;
} Status;
#pragma pack(pop)

// Control commands (first byte).
enum Command {
    CMD_CONFIG = 0x01, // [flags u8: bit0 WiFi, bit1 Bluetooth, bit2 WiFi data frames][dwell u8, x10 ms][channels u16 LE, bit0 = ch 1]
                       // [unix time u32 LE, optional: sets the clock when the board has none]
    CMD_PAUSE = 0x02,  // stop listening, stay connected
    CMD_STATUS = 0x03, // send a status record now
    CMD_INFO = 0x04,   // send an info record now
    CMD_ALONE = 0x05,  // Meshtastic boards: one chunk of the "works without the phone" setup (RfsAlone.h)
    CMD_FLASH = 0x06,  // the app raised an alert on something the board heard: flash the board's LEDs
    CMD_CONTROL = 0x07, // Meshtastic boards: [command u8] (RfsAlone.h); answered with an info record
    CMD_NET = 0x08,    // Meshtastic boards: the "send over the home WiFi" setup (RfsNet.h); not over Bluetooth without a PIN
    CMD_LOOK = 0x09,   // join that WiFi now and look for a sign-in page; same rule. Answered with an info and a link record
};

// USB serial: each command and each batch of records is framed [0x94][0xc5][length u16 BE][...], Meshtastic's own
// framing with a second byte of its own, so it can share Meshtastic's serial console. The app repeats CMD_CONFIG
// every 15 s; the board stops relaying 45 s after the last command.
#define RFS_SERIAL_START1 0x94
#define RFS_SERIAL_START2 0xc5

#define V2X_CHANNEL 180 // 5900 MHz, the control channel of ITS-G5

enum ConfigFlag {
    CFG_WIFI = 0x01,
    CFG_BLE = 0x02,
    CFG_DATA = 0x04,
    CFG_LEVELS = 0x10, // the app knows the level records: what it already has comes as those, much more often
    CFG_FRESH = 0x20,  // the app starts with nothing on this link: everything whole again
    CFG_V2X = 0x08, // ESP32-C5 relay: part of the time on 5.9 GHz (its records say channel [V2X_CHANNEL])
};

#ifdef __cplusplus
} // namespace rfs
#endif
