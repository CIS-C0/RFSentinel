// RF Sentinel relay: what goes over Bluetooth between the board and the app.
// SPDX-License-Identifier: GPL-3.0-only
// Keep in step with app/src/main/java/com/rfsentinel/app/esp/SentinelBoardProtocol.kt.
#pragma once

#include <stdint.h>

namespace rfs
{

// GATT service and characteristics (random base, fixed forever).
#define RFS_SERVICE_UUID "e5f0b000-5246-5345-4e54-494e454c0000"
#define RFS_INFO_UUID "e5f0b001-5246-5345-4e54-494e454c0000"    // read: "rfs=1;fw=..;mesh=..;hw=..;lora=0|1;wifi=0|1"
#define RFS_CONTROL_UUID "e5f0b002-5246-5345-4e54-494e454c0000" // write: commands below
#define RFS_FRAMES_UUID "e5f0b003-5246-5345-4e54-494e454c0000"  // notify: records below

static const char *const FW_VERSION = "0.1.0";
static const uint8_t PROTOCOL = 1;

// Each notification holds whole records: [type u8][length u16 LE][payload].
enum RecordType : uint8_t {
    REC_WIFI = 0x01,   // [channel u8][rssi i8][flags u8: bit0 cut short][802.11 frame, no FCS]
    REC_BLE = 0x02,    // [address type u8][address 6, LSB first][rssi i8][PDU type u8][advertising data]
    REC_STATUS = 0x03, // see Status below, little endian
    REC_NOTE = 0x04,   // short ASCII line for the app's hardware log (never addresses or names)
};

enum StatusFlag : uint8_t {
    ST_WIFI_ON = 0x01,
    ST_BLE_ON = 0x02,
    ST_WIFI_BLOCKED = 0x04, // Meshtastic's own WiFi or the Paxcounter holds the WiFi radio
    ST_LORA = 0x08,         // a LoRa radio answered at boot
};

#pragma pack(push, 1)
struct Status {
    uint32_t uptimeS;
    uint32_t wifiHeard, wifiSent;
    uint32_t bleHeard, bleSent;
    uint32_t dropped; // records lost because the link was slower than the air
    uint16_t freeHeapKb;
    uint8_t channel;
    uint8_t flags;
};
#pragma pack(pop)

// Control commands (first byte).
enum Command : uint8_t {
    CMD_CONFIG = 0x01, // [flags u8: bit0 WiFi, bit1 Bluetooth, bit2 WiFi data frames][dwell u8, x10 ms][channels u16 LE, bit0 = ch 1]
    CMD_PAUSE = 0x02,  // stop listening, stay connected
    CMD_STATUS = 0x03, // send a status record now
};

enum ConfigFlag : uint8_t {
    CFG_WIFI = 0x01,
    CFG_BLE = 0x02,
    CFG_DATA = 0x04,
};

} // namespace rfs
