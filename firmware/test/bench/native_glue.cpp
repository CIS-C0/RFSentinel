// Test bench only: starts the board module inside Meshtastic's own Linux build (simulated LoRa) and makes up the street it
// hears. RFS_AIR: number of devices, 0: the module stays off (stock Meshtastic). SPDX-License-Identifier: GPL-3.0-only
#include "RFSentinelModule.h"
#include "RfsNet.h"
#include "esp_fakes.h"
#include <stdlib.h>
#include <thread>
#include <unistd.h>

namespace rfsnet // no home WiFi here
{
void begin() {}
void setup(const uint8_t *, size_t) {}
bool on() { return false; }
size_t info(char *text, size_t cap, bool) { return snprintf(text, cap, "net=0;netst=off;"); }
void look() {}
const char *answer() { return nullptr; }
bool busy() { return false; }
const char *restarted() { return ""; }
size_t history(int, char *, size_t) { return 0; }
int startDriver(bool)
{
    wifi_init_config_t c = WIFI_INIT_CONFIG_DEFAULT();
    return esp_wifi_init(&c);
}
bool loop(bool, bool, bool, void (*)()) { return false; }
} // namespace rfsnet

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
