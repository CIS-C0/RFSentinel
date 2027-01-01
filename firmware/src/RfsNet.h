// RFS-32: sends what the board heard to the user's own MQTT broker over the home WiFi, while no phone is linked.
// Off until the app sends a setup (CMD_NET). One radio: the board stops listening on WiFi, joins, sends, leaves, listens again.
// SPDX-License-Identifier: GPL-3.0-only
//
// A network with a sign-in page lets nothing out until someone signs in. When the broker can't be reached, the board asks
// Android's own test address over plain HTTP: such a network answers with its page's address. The app opens that page on the
// phone; what is typed there never reaches the board. The page knows the board by what the network put in the address.
//
// Setup (CMD_NET, after the command byte): [version u8 = 1][on u8] then, when on: [network][its password][tls u8][host]
//   [port u16 LE][user][password] (each text: [len u8][UTF-8], at most 32, 63, 64, 64, 64)[topic 8 bytes]
//   [seconds between two visits / 10, u8: optional, 0 or missing = 5 minutes]
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace rfsnet
{
constexpr int MAX_PACKETS = 6;
struct Packet {
    uint8_t len, b[233];
};

void begin();                                    // main loop, once: loads the saved setup
void setup(const uint8_t *b, size_t n);          // a CMD_NET payload (after the command byte), from any task
bool on();                                       // a setup is saved
size_t info(char *text, size_t cap, bool radioBusy); // "net=<hash hex>|0;netst=<word>;"
const char *restarted();                          // the word for why the board restarted itself, "": it didn't
size_t history(int i, char *text, size_t cap);      // main loop: a line for the app's log, 0 how many sends worked, 1.. the last visits; 0: none
void look();                                     // CMD_LOOK, from any task: join now, only to look for a sign-in page
const char *answer();                            // main loop: null, or once per look() the page's address ("" = none)
int startDriver(bool small);                      // esp_wifi_init and its answer; [small]: fewer buffers on a board without PSRAM
bool busy();                                     // the WiFi radio is ours: nobody else may start, stop or tune it
// Main loop; true when the radio was just given back. [mayLook]: a look() may run, also while a phone is linked.
bool loop(bool mayRun, bool mayLook, bool radioFree, void (*freeRadio)());
} // namespace rfsnet
