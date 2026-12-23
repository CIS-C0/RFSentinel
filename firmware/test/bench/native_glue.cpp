// Test bench only: starts the board module inside Meshtastic's own Linux build (simulated LoRa) and makes up the street it
// hears. RFS_AIR: number of devices, 0: the module stays off (stock Meshtastic). SPDX-License-Identifier: GPL-3.0-only
#include "RFSentinelModule.h"
#include "esp_fakes.h"
#include <stdlib.h>
#include <thread>
#include <unistd.h>

static void air(int devices, int first)
{
    for (uint32_t i = 0;; i++) {
        usleep(20000);
        int who = first + i % devices;
        uint8_t f[60] = {0x80};
        memset(f + 4, 0xff, 6);
        const uint8_t mac[6] = {2, 1, 2, 3, (uint8_t)(who >> 8), (uint8_t)who};
        memcpy(f + 10, mac, 6);
        memcpy(f + 16, mac, 6);
        int n = snprintf((char *)f + 38, 20, "%s-%d", who % 20 == 1 ? "camera" : "net", who);
        f[37] = n;
        if (i % 2)
            emuWifiFrame(f, 38 + n, -40 - who % 50);
        else {
            uint8_t ad[20] = {8, 9, 't', 'a', 'g', '-', (uint8_t)('0' + who / 100 % 10), (uint8_t)('0' + who / 10 % 10), (uint8_t)('0' + who % 10)};
            const uint8_t lsb[6] = {(uint8_t)who, (uint8_t)(who >> 8), 3, 4, 5, 0xc2};
            emuAdvert(lsb, ad, 9, -50 - who % 40);
        }
    }
}

void rfsNativeStart()
{
    const char *n = getenv("RFS_AIR"), *first = getenv("RFS_FIRST");
    if (!n || !atoi(n))
        return;
    rfSentinelModule = new RFSentinelModule();
    std::thread(air, atoi(n), first ? atoi(first) : 0).detach();
}
