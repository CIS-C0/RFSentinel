// Checks src/relay.h on a computer, random bytes included. Any C11 compiler:
//   gcc -std=c11 -fsanitize=address -Ifirmware/src -o relay_test firmware/test/relay_test.c && ./relay_test
// SPDX-License-Identifier: GPL-3.0-only
#include "../src/relay.h"
#include <stdio.h>
#include <stdlib.h>

#define CHECK(x) do { if (!(x)) { printf("FAILED line %d: %s\n", __LINE__, #x); exit(1); } } while (0)

static uint32_t rnd(void)
{
    static uint32_t s = 2463534242u;
    s ^= s << 13; s ^= s >> 17; s ^= s << 5;
    return s;
}

int main(void)
{
    for (int i = 0; i < 300000; i++) { // exact-size copies: the address sanitizer sees any read past the end
        size_t n = 24 + rnd() % 100;
        uint8_t *f = malloc(n);
        for (size_t k = 0; k < n; k++)
            f[k] = (uint8_t)rnd();
        f[0] = i % 3 == 0 ? 0x80 : i % 3 == 1 ? 0x40 : 0x50;
        if (n > 40 && i % 2) { f[24] = f[36] = 0; f[25] = f[37] = rnd() % 40; }
        hasRemoteIdIe(f, n);
        withName(1, f, n);
        isV2x(f, n);
        free(f);
    }
    uint8_t p[40] = {0x40};
    p[25] = 1; p[26] = 'a';
    uint32_t a = withName(1, p, 40);
    p[26] = 'b';
    CHECK(withName(1, p, 40) != a);
    uint8_t b[43] = {0x80};
    memcpy(b + 36, "\xdd\x05\xfa\x0b\xbc\x0d", 6);
    CHECK(hasRemoteIdIe(b, 43) && !hasRemoteIdIe(b, 41));

    uint8_t v[40] = {0x88}; // QoS data, GeoNetworking
    memcpy(v + 26, "\xaa\xaa\x03\0\0\0\x89\x47", 8);
    CHECK(isV2x(v, 34) && !isV2x(v, 33));
    v[0] = 0x08; // without QoS the same bytes are somewhere else
    CHECK(!isV2x(v, 40));
    memcpy(v + 24, "\xaa\xaa\x03\0\0\0\x88\xdc", 8);
    CHECK(isV2x(v, 32));
    v[31] = 0; // IP: ordinary WiFi
    CHECK(!isV2x(v, 40));

    WifiBack w = {0};
    for (int i = 0; i < 50; i++)
        CHECK(wifiCameBack(&w, 0)); // nothing around from the start: no reason to blame the radio
    CHECK(wifiCameBack(&w, 9));
    for (int i = 1; i < V2X_SILENT; i++)
        CHECK(wifiCameBack(&w, 9));
    CHECK(!wifiCameBack(&w, 9));

    static Seen t[512];
    CHECK(!seen(t, 77, 100, 5000));
    remember(t, 77, 100, 5000, true);
    CHECK(seen(t, 77, 5099, 5000) && !seen(t, 77, 5100, 5000));
    remember(t, 77, 100, 5000, false); // the queue was full: again soon, not in five seconds
    CHECK(seen(t, 77, 599, 5000) && !seen(t, 77, 600, 5000));
    remember(t, 78, 0xffffffffu, 100, true); // the clock wraps after 49 days
    CHECK(seen(t, 78, 50, 100) && !seen(t, 78, 99, 100));

    remember(t, 90, 100, 5000, true);
    CHECK(!known(t, 91) && known(t, 90));
    CHECK(!whole(t, 90, 5000, 5000, true, 0) && whole(t, 90, 5100, 5000, true, 0));
    CHECK(!whole(t, 90, 5100, 5000, true, CROWDED_BYTES + 1) && whole(t, 91, 5100, 5000, true, CROWDED_BYTES + 1)); // crowded: only what is new
    CHECK(whole(t, 90, 5100, 5000, false, CROWDED_BYTES + 1)); // an older app: as before

    static Level l[256];
    CHECK(levelDue(l, 0x12345678, 1000) && !levelDue(l, 0x12345678, 1000 + LEVEL_MS - 32) && levelDue(l, 0x12345678, 1000 + LEVEL_MS + 16));
    CHECK(levelDue(l, 0xffff0001, 0xfffffff0u) && !levelDue(l, 0xffff0001, 40) && levelDue(l, 0xffff0001, 200)); // the clock wraps
    uint8_t d[24] = {0x08, 0x01};
    CHECK(tellsLevel(d)); // a device to its router
    d[1] = 0x02;
    CHECK(!tellsLevel(d));
    d[0] = 0x80;
    CHECK(tellsLevel(d));

    uint8_t bc[60] = {0x80};
    memcpy(bc + 36, "\0\3net\1\1\x82\3\1\6", 11);
    CHECK(beaconOf(bc, 60, 6) && !beaconOf(bc, 60, 7) && beaconOf(bc, 24, 9)); // cut short: nothing says otherwise
    bc[0] = 0x50;
    CHECK(!beaconOf(bc, 60, 6));

    static HopPlan h; // every channel comes back, those with networks sooner, only the ones asked for
    uint8_t chans[PLAN_MAX];
    for (int i = 0; i < PLAN_MAX; i++)
        chans[i] = i < 13 ? i + 1 : 36 + 4 * i;
    for (int count = 13; count <= PLAN_MAX; count += PLAN_MAX - 13)
        for (int round = 0; round < 3; round++) {
            uint32_t mask = round == 2 ? 0x0421 : 0x1fff, now = 0xffff0000u, last[PLAN_MAX], visits[PLAN_MAX] = {0}, worst = 0;
            planStart(&h, chans, count, now);
            for (int i = 0; i < count; i++)
                last[i] = now;
            int at = 0;
            for (int k = 0; k < 20000; k++) {
                now += STAY_MS;
                last[at] = now;
                visits[at]++;
                uint32_t beacons = round == 1 ? rnd() % 500 : at == 3 ? 30 : 0;
                at = planNext(&h, chans, count, mask, at, beacons, now);
                CHECK(at < count && (at >= 13 || (mask & (1u << at))));
                if (now - last[at] > worst)
                    worst = now - last[at];
            }
            for (int i = 0; i < count; i++)
                CHECK((visits[i] > 0) == (i >= 13 || (mask & (1u << i)) != 0));
            CHECK(worst < (uint32_t)count * STAY_MS * 3 + 1000);
            if (round == 0)
                CHECK(visits[3] > 3 * visits[0] && visits[0] < visits[1] * 6 / 5); // channel 1's head start wears off
        }

    Pace pc = {0};
    CHECK(paceDue(&pc, 5) && paceAsk(&pc, 40, 0, 5) && !paceDue(&pc, 5004) && paceDue(&pc, 5005));
    for (int i = 0; i < 20; i++)
        CHECK(paceAsk(&pc, 40, 0, 5005)); // the phone keeps its own pace: asked ever less
    CHECK(pc.waitMs >= 60000 && pc.waitMs < 120000);
    CHECK(!paceAsk(&pc, PACE_MAX, LINK_SKIPS, 5005) && pc.waitMs == 5000);

    Quiet q;
    quietReset(&q, 5, 0);
    CHECK(!stalled(&q, 5, 59999) && stalled(&q, 5, 60000) && !stalled(&q, 5, 120000) && stalled(&q, 5, 180000));
    CHECK(!stalled(&q, 6, 999999) && q.limitMs == 60000);

    Parser s = {0};
    int found = 0;
    for (int i = 0; i < 3000000; i++) {
        uint32_t r = rnd();
        size_t n = feedByte(&s, r % 3 == 0 ? 0x94 : r % 3 == 1 ? 0xc5 : (uint8_t)(r >> 8) % 40);
        CHECK(n <= 32 && s.at < sizeof s.buf);
        found += n > 0;
    }
    CHECK(found > 0);
    memset(&s, 0, sizeof s);
    static const uint8_t in[] = {'h', 0x94, 0x94, 0xc5, 0, 2, 7};
    for (size_t i = 0; i < sizeof in; i++)
        CHECK(!feedByte(&s, in[i]));
    CHECK(feedByte(&s, 8) == 2 && s.buf[4] == 7 && s.buf[5] == 8);
    printf("relay_test passed\n");
    return 0;
}
