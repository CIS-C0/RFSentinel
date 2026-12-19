// RF Sentinel relay for Meshtastic on ESP32 boards.
// SPDX-License-Identifier: GPL-3.0-only
//
// Lets the board hear WiFi and Bluetooth for the RF Sentinel app while it stays a normal Meshtastic node:
// - WiFi: promiscuous receive on a channel hop (management frames, plus data frame headers), raw 802.11 bytes.
// - Bluetooth: passive LE scan, raw advertising data (the board never sends a scan request).
// Both run while the phone is subscribed to the frames characteristic, or talks to the board over USB. With
// "works without the phone" on (RfsAlone.h), the board also listens on its own and sends matches over LoRa; only that
// setup is kept on flash, never what it hears.
// Wire format: see RfsWire.h and the app's SentinelBoardProtocol.kt.
#pragma once

#include "configuration.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "concurrency/Lock.h"
#include "concurrency/OSThread.h"

class NimBLEServer;
class Stream;

class RFSentinelModule : private concurrency::OSThread
{
  public:
    RFSentinelModule();

  protected:
    int32_t runOnce() override;
};

extern RFSentinelModule *rfSentinelModule;

// Hooks called from NimbleBluetooth (patched in by firmware/build.py).
void rfsentinelBleSetup(NimBLEServer *server);
void rfsentinelBleTeardown();
// Called from Meshtastic's StreamAPI (USB serial) for each [0x94 0xc5 length][command] frame (patched in by build.py).
void rfsentinelSerialIn(Stream *s, concurrency::Lock *lock, const uint8_t *b, size_t n);

#endif
