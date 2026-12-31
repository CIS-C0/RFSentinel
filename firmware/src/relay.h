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

static inline bool known(const Seen *table, uint32_t key) { return table[(key ^ (key >> 9)) & 511].key == key; }

// ---- Level records: once the phone has a frame or an advert, only its sender's level goes, a few bytes instead of 250.
#define WHOLE_MS 10000    // a network's beacon and an advert that did not change go whole again this often
#ifndef LEVEL_MS
#define LEVEL_MS 150       // at most one level per sender in this time
#endif
#define CROWDED_BYTES 2048 // more than this waiting for the link: only what is new goes

typedef struct {
    uint16_t tag, at; // at: in 16 ms
} Level;

// True when the level of sender [who] is due; the time is noted.
static inline bool levelDue(Level *table, uint32_t who, uint32_t now)
{
    Level *l = &table[who & 255];
    uint16_t tag = who >> 16, at = now >> 4;
    if (l->tag == tag && (uint16_t)(at - l->at) < LEVEL_MS / 16)
        return false;
    l->tag = tag;
    l->at = at;
    return true;
}

// Whether a record goes whole: not sent within [window], and with an app that knows level records ([levels]) only a new one
// while [waiting] bytes crowd the link.
static inline bool whole(const Seen *table, uint32_t key, uint32_t now, uint32_t window, bool levels, uint32_t waiting)
{
    return !seen(table, key, now, window) && !(levels && waiting > CROWDED_BYTES && known(table, key));
}

// The key of everything heard changes with the era: a new one, and all of it goes whole again.
#define NEXT_ERA 0x9e3779b9u

// Whether a frame says how loud its sender is to the app: not one from a router to its device, there the app notes the device.
static inline bool tellsLevel(const uint8_t *f) { return (f[0] & 0x0c) != 0x08 || (f[1] & 3) != 2; }

// ---- Which channel next. A network sends its beacon every 102.4 ms: a stay of one beacon and a little hears every network
// there once. Channels where networks are get more of the stays, and none is left out.
#ifndef STAY_MS
#define STAY_MS 110
#endif
#define PLAN_MAX 41

typedef struct {
    uint32_t leftMs[PLAN_MAX];
    uint16_t beacons[PLAN_MAX]; // per stay, averaged, in sixteenths
} HopPlan;

// How long to stay: the app's wish, except 150 ms, which every app sends: then the board knows better.
static inline uint32_t stayMs(uint8_t dwell10ms) { return dwell10ms == 15 ? STAY_MS : dwell10ms * 10u; }

static inline void planStart(HopPlan *p, const uint8_t *channels, int count, uint32_t now)
{
    for (int i = 0; i < count; i++) {
        p->leftMs[i] = now - 1000;
        p->beacons[i] = channels[i] == 1 || channels[i] == 6 || channels[i] == 11 ? 12 * 16 : 0; // where most networks are
    }
}

// The next channel's index, after a stay on [at] that heard [beacons] of its own networks. [mask]: bit 0 = channel 1; 5 GHz always.
static inline int planNext(HopPlan *p, const uint8_t *channels, int count, uint32_t mask, int at, uint32_t beacons, uint32_t now)
{
    p->leftMs[at] = now;
    p->beacons[at] = (p->beacons[at] * 3 + (beacons > 80 ? 80 : beacons) * 16) / 4;
    int best = at;
    uint32_t most = 0;
    for (int i = 0; i < count; i++) {
        if (channels[i] <= 13 && !(mask & (1u << (channels[i] - 1))))
            continue;
        uint32_t share = 2; // twice the square root: what gives the shortest wait on average
        while (share * share < 4 + p->beacons[i] / 4u)
            share++;
        uint32_t away = now - p->leftMs[i], score = (away > 60000 ? 60000 : away) * share;
        if (away > (uint32_t)count * STAY_MS * 5 / 2)
            score += 1u << 24; // among busy channels a silent one would wait three times longer: a car can pass meanwhile
        if (score > most) {
            most = score;
            best = i;
        }
    }
    return best;
}

// A beacon [f] sent on channel [ch] itself: strong networks are heard on the neighbouring channels too.
static inline bool beaconOf(const uint8_t *f, size_t n, uint8_t ch)
{
    if (f[0] != 0x80)
        return false;
    for (size_t i = 36; i + 3 <= n && f[i] <= 3; i += 2 + f[i + 1])
        if (f[i] == 3)
            return f[i + 2] == ch;
    return true; // 5 GHz networks don't say it there
}

// ---- Bluetooth scan, in 0.625 ms: a WiFi that isn't connected gets the radio only outside of these windows. Beacons come
// every 102.4 ms, so an interval near that (100 ms until 0.5.5) hid the same networks for seconds.
#ifndef SCAN_INTERVAL
#define SCAN_INTERVAL 176
#define SCAN_WINDOW 72
#endif

// ---- Pace of the Bluetooth link, in 1.25 ms: 20 to 30 ms. Every event of the link takes the radio away from listening (at
// 15 ms one beacon in five was lost to it), so the board may leave out some in a row while it has nothing for the phone.
#define PACE_MIN 16
#define PACE_MAX 24
#ifndef LINK_SKIPS
#define LINK_SKIPS 4
#endif
#define PACE_TIMEOUT 600 // 6 s, in 10 ms

typedef struct {
    uint32_t at, waitMs; // all 0 on a new link: asked at once
} Pace;

static inline bool paceDue(const Pace *p, uint32_t now) { return !p->waitMs || now - p->at >= p->waitMs; }

// True to ask for the pace above, the link being at [itvl] and [latency]; less and less often from a phone that keeps its own.
static inline bool paceAsk(Pace *p, uint16_t itvl, uint16_t latency, uint32_t now)
{
    bool fine = itvl >= PACE_MIN && itvl <= PACE_MAX && latency == LINK_SKIPS;
    p->waitMs = fine || !p->waitMs ? 5000 : p->waitMs < 60000 ? p->waitMs * 2 : p->waitMs;
    p->at = now;
    return !fine;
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
