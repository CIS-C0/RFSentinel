// RFS-32 "works without the phone": the board keeps listening after the phone leaves, matches what it hears against
// the rules the app gave it (the app's watchlist: presets and the user's own entries), and sends the matches (then, in the room left, the strongest other devices it hears) to the
// Sentinel Link group as normal Sentinel Link LoRa packets (the app's MeshCodec, version 1).
// SPDX-License-Identifier: GPL-3.0-only
//
// Setup blob (CMD_ALONE chunks: [offset u16][total u16][bytes]; integers little endian):
//   [version u8 = 1][on u8] then, when on: [message key 32][group tag 4][channel key 32]
//   [name len u8][name][category count u8]([len u8][category name])...
//   [rule count u16]([kind u8][confidence u8][category u8][pattern len u8][pattern][label len u8][label])...
//   optional: [length u8][flags u8: bit0 the app reads short packets (MeshCodec version 5) and packets without a time][hops u8]
// Rule kinds: 1 address prefix (uppercase hex, 6 to 12 digits), 2 name contains, 3 name starts with,
// 4 probe request for exactly this network, 5 name is exactly. Names compare without case (ASCII).
// Kind | 0x80: your whitelist, checked first; a device it matches is never sent (category and label unused).
// The blob is kept on the board's flash (it holds the group key: the user turns this on knowing that).
//
// Commands to the board (over LoRa sealed with the group key, or over the phone's own link): 0 state only, 1 watch,
// 2 stop watching, 3 power saving on, 4 power saving off (kept on flash), 5 restart, once the answer is out.
#pragma once

#include "RfsNet.h"
#include <stddef.h>
#include <stdint.h>

namespace rfsalone
{
constexpr uint8_t MAX_COMMAND = 5;
void begin();                              // main loop, once: loads the saved setup
void chunk(const uint8_t *b, size_t n);    // a CMD_ALONE payload (after the command byte), from any task
bool on();                                 // a setup is loaded and the board may watch
bool wifiFits(bool fits);                  // main loop: whether WiFi left room beside the setup; false: less is kept now, try again
bool wish(uint8_t command);                // a command over Bluetooth or USB, from any task; false: unknown
bool lessRoom();                           // main loop: without PSRAM, keeps half as many devices; false: already the fewest
bool resting();                            // power saving: the radios are off for now
size_t state(char *text, size_t cap);      // "state=..;sent=..;boots=..;id=..;ctl=..;": what it does or waits for, packets sent, starts since erased, its id, control bits
void clock(uint32_t unix);                 // main loop: the phone's time, which counts more than any other clock
uint32_t setupHash();                      // FNV-1a of the setup in use, 0 when off: the app sends it again only when it differs
void record(const uint8_t *r, size_t n);   // one relay record ([type][len u16][payload]) heard with no phone linked
bool loop(bool linked);                    // main loop: applies a new setup, sends what matched; true when on() changed

// For RfsNet, main loop.
bool mayRestart(); // the app takes packets without a time: the clock a restart loses isn't missed
uint32_t fnv(const uint8_t *p, size_t n);
bool writeFile(const char *path, const uint8_t *b, size_t n);
bool removeFile(const char *path);
size_t readFile(const char *path, uint8_t *b, size_t cap);
// Something to send over WiFi: a new watchlist match, or with [any] anything new, or heard on [again] ms after it was sent.
bool netDue(bool any, uint32_t again);
int netPackets(rfsnet::Packet *to, int max, uint32_t again); // seals up to [max] packets, returns how many; -1: no number for one, the flash can't be written
void netSent(bool ok);                          // what became of the last ones: when not [ok] they are due again
} // namespace rfsalone
