// Checks src/RfsPlan.h on a computer, and prints how long 80 devices take. Any C++14 compiler:
//   g++ -std=c++14 -o plan_test firmware/test/plan_test.cpp && ./plan_test        (or: cl /EHsc /std:c++14 plan_test.cpp)
// SPDX-License-Identifier: GPL-3.0-only
#include "../src/RfsPlan.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <deque>
#include <vector>
using namespace rfsplan;

#define CHECK(x) do { if (!(x)) { printf("FAILED line %d: %s\n", __LINE__, #x); exit(1); } } while (0)

// LoRa air time (Semtech AN1200.13), Meshtastic's 16-symbol preamble, explicit header, CRC, coding rate 4/5.
static uint32_t airMs(int payload, int sf, double bwKhz)
{
    double sym = std::pow(2, sf) / bwKhz;
    int de = sym > 16 ? 2 : 0;
    double n = 8 + std::max(std::ceil((8.0 * payload - 4 * sf + 28 + 16) / (4.0 * (sf - de))) * 5, 0.0);
    return (uint32_t)std::lround((16 + 4.25 + n) * sym);
}

struct Result { double firstAll, worstRepeat, air; };

// [n] devices heard all the time. [others]: channel use by strangers, %. [repeaters]: nodes that pass each packet on once.
static Result simulate(int n, bool live, int sf, double bw, float duty, float others, int repeaters, int recordBytes, int table)
{
    std::vector<Times> t(n);
    std::vector<uint32_t> shown(n), worst(n);
    std::deque<std::pair<uint32_t, uint32_t>> sent; // when, how long
    uint32_t last = 0, air = 0, refsAt = 0, total = 0;
    const uint32_t END = 3600000;
    double all = -1;
    for (uint32_t now = 1000; now < END; now += 250) {
        for (int i = 0; i < std::min(n, table); i++)
            t[i].lastMs = now;
        double minute = 0, hour = 0;
        for (auto &s : sent) {
            hour += s.second;
            if (now - s.first < 60000)
                minute += s.second * (1 + repeaters);
        }
        float util = others + (float)(minute / 600), airTx = (float)(hour / 36000);
        int full = 0, refs = 0, fresh = 0;
        for (auto &x : t) {
            full += fullDue(x, false, live, now);
            fresh += !x.fullMs && x.lastMs;
            refs += live && refDue(x, 0, now);
        }
        if ((!full && !refs) || (last && now - last < (live ? gapMs(air, fresh, util, airTx, duty) : OLD_GAP_MS)) ||
            !allowed(false, util, airTx, duty))
            continue;
        bool r = live && refsNext(full, refs, now - refsAt);
        int room = 196 - 13 - (live ? 0 : 17), body = 13 + (live ? 0 : 17); // time + position; 0.3.0 repeated its name
        for (int pass = 0; pass < 2; pass++) // never sent first
            for (int i = 0; i < n; i++) {
                if (!r && (pass ? !t[i].fullMs : t[i].fullMs != 0))
                    continue;
                if (!(r ? !pass && refDue(t[i], 0, now) : fullDue(t[i], false, live, now)) || room < (r ? 3 : recordBytes))
                    continue;
                room -= r ? 3 : recordBytes;
                body += r ? 3 : recordBytes;
                t[i].sentMs = now;
                if (!r)
                    t[i].fullMs = now;
                if (shown[i])
                    worst[i] = std::max(worst[i], now - shown[i]);
                shown[i] = now;
            }
        if (r)
            refsAt = now;
        air = airMs(18 + body + 16 + 21, sf, bw);
        CHECK(!last || now - last >= air); // never on top of itself
        last = now;
        total += air;
        sent.push_back({now, air});
        if (all < 0 && std::all_of(shown.begin(), shown.end(), [](uint32_t s) { return s; }))
            all = now / 1000.0;
    }
    return {all, *std::max_element(worst.begin(), worst.end()) / 1000.0, total / (END / 100.0)};
}

int main()
{
    // One device's life.
    Times t{0, 0, 0};
    CHECK(!fullDue(t, false, true, 1000));
    t.lastMs = 1000;
    CHECK(fullDue(t, false, true, 1000) && !refDue(t, 0, 1000));
    t.sentMs = t.fullMs = 2000;
    CHECK(!fullDue(t, false, true, 2000 + FULL_AGAIN_LIVE_MS)); // not heard since
    t.lastMs = 5000;
    CHECK(!refDue(t, 0, 61000) && refDue(t, 0, 2000 + REF_AGAIN_MS));
    CHECK(!refDue(t, 7, 2000 + REF_CHANGED_MS) && refDue(t, -8, 2000 + REF_CHANGED_MS)); // sooner when it moved
    CHECK(!fullDue(t, false, false, 2000 + FULL_AGAIN_MS - 1) && fullDue(t, false, false, 2000 + FULL_AGAIN_MS));
    CHECK(fullDue(t, true, false, 6000)); // 0.3.0's matches: every packet
    // The clock of a board that runs for 50 days wraps.
    Times w{0xffffff00u, 0xffffff80u, 0xffffff80u};
    CHECK(!refDue(w, 0, 100000));
    w.lastMs = 500;
    CHECK(refDue(w, 0, 100000));
    // New devices first, the known ones after 45 s at most.
    CHECK(!refsNext(3, 5, 1000) && refsNext(3, 5, REF_WAIT_MS) && refsNext(0, 5, 0) && !refsNext(0, 0, 99999));
    // Pace.
    CHECK(gapMs(2156, true, 0, 0, 100) == 6468 && gapMs(60, true, 0, 0, 100) == MIN_GAP_MS);
    CHECK(gapMs(2156, false, 20, 0, 100) > 25000 && gapMs(2156, true, 20, 0, 100) < 13000);
    CHECK(gapMs(2156, true, 0, 5, 10) >= 30800 && gapMs(2156, true, 0, 1, 10) == 6468);
    CHECK(!allowed(false, 25, 0, 100) && allowed(true, 25, 0, 100) && !allowed(true, 40, 0, 100) && !allowed(true, 0, 9, 10));
    const uint8_t mac[6] = {0x02, 0x11, 0x22, 0x33, 0x44, 0x55};
    printf("short id of 02:11:22:33:44:55: %04x (LiveRefsTest.kt has the same)\n", shortId(mac));

    struct { const char *name; int sf; double bw; float duty, others; int rep; } c[] = {
        {"LongFast, no duty cycle, alone", 11, 250, 100, 0, 0},
        {"LongFast, no duty cycle, 1 node passes it on", 11, 250, 100, 0, 1},
        {"LongFast, no duty cycle, busy mesh (12 %)", 11, 250, 100, 12, 1},
        {"LongFast, 10 % duty cycle", 11, 250, 10, 0, 1},
        {"MediumFast, no duty cycle", 9, 250, 100, 0, 1},
        {"ShortFast, no duty cycle", 7, 250, 100, 0, 1},
    };
    printf("full packet on LongFast: %u ms\n80 devices, 16 bytes each:                      first time all | longest wait | air time\n", airMs(251, 11, 250));
    for (auto &x : c) {
        Result a = simulate(80, false, x.sf, x.bw, x.duty, x.others, x.rep, 16, 80);
        Result b = simulate(80, true, x.sf, x.bw, x.duty, x.others, x.rep, 16, 80);
        printf("%-46s 0.3.0 %4.0f s %5.0f s %5.1f %%   now %4.0f s %5.0f s %5.1f %%\n", x.name, a.firstAll, a.worstRepeat, a.air,
               b.firstAll, b.worstRepeat, b.air);
        CHECK(b.firstAll > 0 && b.firstAll <= a.firstAll && b.worstRepeat < 400 && b.air <= 0.9 * x.duty);
    }
    puts("ok");
}
