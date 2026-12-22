// RFS-32 "works without the phone": when to send and what goes in the next packet. No Arduino or Meshtastic code here,
// so firmware/test/plan_test.cpp checks it on a computer.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

#include <stddef.h>
#include <stdint.h>

namespace rfsplan
{

constexpr uint32_t FORGET_MS = 10 * 60000;       // a device not heard for 10 min is sent again as new
constexpr uint32_t FULL_AGAIN_MS = 5 * 60000;    // the whole record again: an app that doesn't read short packets needs it
constexpr uint32_t FULL_AGAIN_LIVE_MS = 10 * 60000; // ...with short packets in between
constexpr uint32_t MATCH_AGAIN_LIVE_MS = 60000;  // a watchlist match, for the apps that read only whole records
constexpr uint32_t REF_AGAIN_MS = 60000;         // "still here"
constexpr uint32_t REF_CHANGED_MS = 15000;       // ...sooner when its signal moved
constexpr int REF_CHANGED_DB = 8;
constexpr uint32_t REF_WAIT_MS = 90000;          // new devices hold those back this long at most
constexpr uint32_t MIN_GAP_MS = 2000, MAX_GAP_MS = 5 * 60000;
constexpr uint32_t OLD_GAP_MS = 30000;           // the fixed pace of 0.3.0, kept for the setup of an older app
constexpr float POLITE_UTIL = 25;                // Meshtastic's own limit for traffic that can wait

// When a device was heard and sent. Zero: never.
struct Times {
    uint32_t lastMs, sentMs, fullMs;
};

inline uint16_t shortId(const uint8_t *mac)
{
    uint32_t h = 2166136261u;
    for (int i = 0; i < 6; i++)
        h = (h ^ mac[i]) * 16777619u;
    return (uint16_t)(h ^ (h >> 16));
}

// Its whole record goes in the next packet that has room. [matched]: a watchlist match; [live]: short packets are used.
inline bool fullDue(const Times &t, bool matched, bool live, uint32_t now)
{
    if (!t.lastMs || (t.fullMs && (int32_t)(t.lastMs - t.fullMs) <= 0))
        return false;
    if (!t.fullMs)
        return true;
    uint32_t again = matched ? (live ? MATCH_AGAIN_LIVE_MS : 0) : (live ? FULL_AGAIN_LIVE_MS : FULL_AGAIN_MS);
    return now - t.fullMs >= again;
}

// Known to the group and heard since it was last sent: three bytes say so.
inline bool refDue(const Times &t, int movedDb, uint32_t now)
{
    bool moved = movedDb >= REF_CHANGED_DB || movedDb <= -REF_CHANGED_DB;
    return t.fullMs && (int32_t)(t.lastMs - t.sentMs) > 0 && now - t.sentMs >= (moved ? REF_CHANGED_MS : REF_AGAIN_MS);
}

// Short packet or whole records? New devices first, but the known ones get a turn.
inline bool refsNext(int full, int refs, uint32_t sinceRefsMs)
{
    return refs > 0 && (full == 0 || sinceRefsMs >= REF_WAIT_MS);
}

// Time to leave after a packet that took [airMs] on the air. Three times that on a quiet channel, longer as the channel
// fills (every packet of ours counts, so it settles by itself; repeats give way sooner than [fresh] devices), and in a region with a duty cycle never more than 70 %
// of it once 40 % is used. [util]: channel use, last minute, %. [airTx]: our own air time, last hour, %. [duty]: 100 = no limit.
inline uint32_t gapMs(uint32_t airMs, bool fresh, float util, float airTx, float duty)
{
    float gap = 3.0f * airMs;
    float quiet = fresh ? 10.0f : 5.0f;
    if (util > quiet)
        gap *= util / quiet;
    if (duty < 100 && airTx > 0.4f * duty) {
        float floor = airMs * 100.0f / (0.7f * duty);
        if (gap < floor)
            gap = floor;
    }
    return gap < MIN_GAP_MS ? MIN_GAP_MS : gap > MAX_GAP_MS ? MAX_GAP_MS : (uint32_t)gap;
}

// May a packet go out at all? A new watchlist match may use a busier channel (Meshtastic's 40 % limit), never the duty cycle.
inline bool allowed(bool match, float util, float airTx, float duty)
{
    return util < (match ? 40.0f : POLITE_UTIL) && (duty >= 100 || airTx < 0.9f * duty);
}

} // namespace rfsplan
