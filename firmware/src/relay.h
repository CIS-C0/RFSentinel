// The relay parts that need no hardware, for both firmwares (the module and c5/), so test/relay_test.c checks them on a computer. Plain C.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>

#include "RfsWire.h"

// ---- Duplicate filter: the air repeats itself (beacons ten times a second), the link is narrow.
#define RETRY_MS 500 // a record the queue refused may try again this soon
typedef struct {
    uint32_t key, at;
} Seen;

static inline uint32_t mix(const uint8_t *p, size_t n, uint32_t h)
{
    for (size_t i = 0; i < n; i++)
        h = (h ^ p[i]) * 16777619u;
    return h;
}
#define FNV 2166136261u

// True when [key] was sent less than [windowMs] ago.
static inline bool seen(const Seen *table, uint32_t key, uint32_t now, uint32_t windowMs)
{
    const Seen *s = &table[(key ^ (key >> 9)) & 511];
    return s->key == key && now - s->at < windowMs;
}

static inline void remember(Seen *table, uint32_t key, uint32_t now, uint32_t windowMs, bool sent)
{
    Seen *s = &table[(key ^ (key >> 9)) & 511];
    s->key = key;
    s->at = sent || windowMs <= RETRY_MS ? now : now - (windowMs - RETRY_MS);
}

// Why the board last started (esp_reset_reason), for the app's hardware log: a crash, its power or a restart asked for.
static inline const char *resetText(int reason)
{
    static const char *const T[] = {"unknown", "power on", "reset pin", "restart", "crash", "interrupt watchdog", "task watchdog",
                                    "watchdog", "deep sleep", "power too low", "SDIO", "USB", "JTAG", "eFuse error", "power glitch", "CPU lockup"};
    return reason >= 0 && reason < (int)(sizeof T / sizeof T[0]) ? T[reason] : "unknown";
}

// ---- WiFi management frames [f] of [n] bytes.
static inline bool hasRemoteIdIe(const uint8_t *f, size_t n)
{
    static const uint8_t astm[] = {0xfa, 0x0b, 0xbc, 0x0d}; // ASTM F3411 vendor element
    for (size_t i = 36; i + 2 <= n;) {
        uint8_t id = f[i], len = f[i + 1];
        if (id == 221 && len >= 4 && i + 6 <= n && !memcmp(f + i + 2, astm, 4))
            return true;
        i += 2 + len;
    }
    return false;
}

// Adds the network name to [key]: a phone asks for several, a rogue access point answers to all of them.
static inline uint32_t withName(uint32_t key, const uint8_t *f, size_t n)
{
    uint8_t sub = f[0] >> 4;
    size_t at = sub == 4 ? 24 : 36;
    if ((sub != 4 && sub != 5 && sub != 8) || n < at + 2 || f[at] != 0 || f[at + 1] > 32 || n < at + 2 + f[at + 1])
        return key;
    return mix(f + at + 2, f[at + 1], key);
}

// ---- 5.9 GHz vehicle radio (802.11p).
// A data frame that carries GeoNetworking (Europe, 0x8947) or WSMP (North America, 0x88dc): all that is relayed from there.
static inline bool isV2x(const uint8_t *f, size_t n)
{
    static const uint8_t snap[] = {0xaa, 0xaa, 3, 0, 0, 0};
    if (n < 24 || (f[0] & 0x0c) != 0x08)
        return false;
    size_t at = f[0] & 0x80 ? 26 : 24; // QoS data has two bytes more
    return n >= at + 8 && !memcmp(f + at, snap, 6) &&
           ((f[at + 6] == 0x89 && f[at + 7] == 0x47) || (f[at + 6] == 0x88 && f[at + 7] == 0xdc));
}

// One radio does WiFi and 5.9 GHz in turns: most of the time WiFi, since it also needs a moment to come back.
#define V2X_WIFI_MS 6000 // one pass over all channels at 150 ms each
#define V2X_MS 2000      // a vehicle sends once a second at least
#define V2X_SILENT 10    // passes without any WiFi frame, after passes with some: the radio did not come back

typedef struct {
    uint32_t count;
    uint8_t silent;
    bool heard;
} WifiBack;

// After each WiFi pass, with the frames heard so far. False: WiFi stopped hearing anything since 5.9 GHz is on.
static inline bool wifiCameBack(WifiBack *w, uint32_t count)
{
    bool some = count != w->count;
    w->count = count;
    w->heard |= some;
    w->silent = some || !w->heard ? 0 : w->silent + 1;
    return w->silent < V2X_SILENT;
}

// ---- A radio that hears nothing at all for a minute may have stalled: start it again, less often while nothing
// changes (there may really be nothing around).
typedef struct {
    uint32_t count, at, limitMs;
} Quiet;

static inline void quietReset(Quiet *q, uint32_t count, uint32_t now)
{
    q->count = count;
    q->at = now;
    q->limitMs = 60000;
}

static inline bool stalled(Quiet *q, uint32_t count, uint32_t now)
{
    if (count != q->count) {
        quietReset(q, count, now);
        return false;
    }
    if (now - q->at < q->limitMs)
        return false;
    q->at = now;
    if (q->limitMs < 900000)
        q->limitMs *= 2;
    return true;
}

// ---- USB: [0x94 0xc5 length u16 BE][command] frames from the app.
typedef struct {
    uint8_t buf[4 + 32];
    size_t at;
} Parser;

// One byte from the line; the command's length when it completes one (then at buf + 4), else 0.
static inline size_t feedByte(Parser *p, uint8_t c)
{
    if ((p->at == 0 && c != RFS_SERIAL_START1) || (p->at == 1 && c != RFS_SERIAL_START2)) {
        p->at = c == RFS_SERIAL_START1; // a real start may follow a false one
        p->buf[0] = c;
        return 0;
    }
    p->buf[p->at++] = c;
    if (p->at < 4)
        return 0;
    size_t len = (p->buf[2] << 8) | p->buf[3];
    if (len == 0 || len > sizeof p->buf - 4) {
        p->at = 0;
        return 0;
    }
    if (p->at < 4 + len)
        return 0;
    p->at = 0;
    return len;
}
