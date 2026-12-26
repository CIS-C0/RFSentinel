// CiferTech ESP32-DIV V2 (build esp32div): its extra radios held silent. Pins read from the maker's V2 schematics and
// source, https://github.com/cifertech/ESP32-DIV (MIT licence). No code from it is used.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <stdbool.h>
#include <stdint.h>

#define DIV_LED_PIN 1 // 4 WS2812 in a chain

// First thing at boot: every other chip on the board deselected and disabled.
void divQuiet(void);

// The status page. A screen that doesn't start is left dark; the relay runs without it.
void divScreenStart(void);
// Call as often as you like; it redraws once a second. [link] is null when no phone is linked.
void divScreen(const char *version, const char *link, bool running, unsigned wifi, unsigned ble);

// The CC1101, receive only: counts signals on 315 and 433.92 MHz, one band at a time. It is never put in transmit.
// False when the chip doesn't answer.
bool divRadioStart(void);
void divListen(bool on);
void divSignals(uint32_t out[2]); // since the board started: 315, 433.92 MHz
