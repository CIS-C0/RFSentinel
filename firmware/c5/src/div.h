// CiferTech ESP32-DIV V2 (build esp32div): its extra radios held silent. Pins read from the maker's V2 schematics and
// source, https://github.com/cifertech/ESP32-DIV (MIT licence). No code from it is used.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#define DIV_LED_PIN 1 // 4 WS2812 in a chain

// First thing at boot: every other chip on the board deselected and disabled.
void divQuiet(void);
