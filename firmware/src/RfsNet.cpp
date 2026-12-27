// RFS-32 sending over the home WiFi. See RfsNet.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RfsNet.h"
#include "configuration.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "RfsAlone.h"
#include "concurrency/LockGuard.h"
#include <WiFiClient.h>
#include <WiFiClientSecure.h>
#include <atomic>
#include <esp_event.h>
#include <esp_heap_caps.h>
#include <esp_netif.h>
#include <esp_random.h>
#include <esp_wifi.h>
#include <lwip/netdb.h>
#include <new>
#include <string.h>

namespace rfsnet
{
namespace
{

constexpr size_t MAX_SETUP = 399;
constexpr const char *FILE_NAME = "/prefs/rfsnet.bin";
constexpr uint32_t JOIN_MS = 15000, REPLY_MS = 8000;
constexpr uint32_t MATCH_MS = 60000, EVERY_MS = 5 * 60000, MAX_WAIT_MS = 30 * 60000;

struct Conf {
    char ssid[33], wifiPass[64], host[65], user[65], pass[65], topic[28];
    bool tls;
    uint16_t port;
};

// One visit to the network. The task writes [result] then [done]; the main loop writes [cancel] and frees it after [done].
struct Job {
    Conf conf;
    Packet packets[MAX_PACKETS];
    int count;
    const char *result;
    std::atomic<bool> cancel, done;
};

Conf *conf;                       // main loop only, null: off
Job *job;                         // main loop only
uint32_t lastMs, fails;
std::atomic<uint32_t> hash;       // these two are read by the Bluetooth task as well
std::atomic<const char *> word{"wait"};
concurrency::Lock lock;           // [incoming]
uint8_t *incoming;
size_t incomingLen;

bool parse(const uint8_t *b, size_t n, Conf &c)
{
    size_t p = 2;
    bool ok = true;
    auto text = [&](char *to, size_t cap) {
        if (!ok || p >= n || b[p] >= cap || p + 1 + b[p] > n) {
            ok = false;
            return;
        }
        memcpy(to, b + p + 1, b[p]);
        to[b[p]] = 0;
        p += 1 + b[p];
    };
    text(c.ssid, sizeof c.ssid);
    text(c.wifiPass, sizeof c.wifiPass);
    if (!ok || p >= n)
        return false;
    c.tls = b[p++];
    text(c.host, sizeof c.host);
    if (!ok || p + 2 > n)
        return false;
    c.port = b[p] | (b[p + 1] << 8);
    p += 2;
    text(c.user, sizeof c.user);
    text(c.pass, sizeof c.pass);
    if (!ok || p + 8 > n || !c.ssid[0] || !c.host[0] || !c.port)
        return false;
    strcpy(c.topic, "rfsentinel/");
    for (int i = 0; i < 8; i++)
        snprintf(c.topic + 11 + 2 * i, 3, "%02x", b[p + i]);
    return true;
}

// True when the setup in use changed.
bool use(const uint8_t *b, size_t n)
{
    if (n < 2 || b[0] != 1)
        return false;
    Conf *fresh = nullptr;
    if (b[1]) {
        fresh = new (std::nothrow) Conf();
        if (!fresh || !parse(b, n, *fresh)) {
            delete fresh;
            LOG_WARN("RFSentinel: the WiFi setup was not valid, kept the old one");
            return false;
        }
    }
    delete conf;
    conf = fresh;
    hash = fresh ? rfsalone::fnv(b, n) : 0;
    word = "wait";
    fails = 0;
    return true;
}

// ---- The task: one visit, then it ends.

bool pause(const Job &j, uint32_t ms)
{
    vTaskDelay(pdMS_TO_TICKS(ms));
    return !j.cancel;
}

std::atomic<uint8_t> dropped; // why the last try to join ended (wifi_err_reason_t), 0: it didn't

void onDrop(void *, esp_event_base_t, int32_t, void *data)
{
    dropped = ((wifi_event_sta_disconnected_t *)data)->reason;
}

// Why it never joined, from the driver's last answer. The handshake ends in a timeout when the password is wrong.
const char *joinTrouble(uint8_t reason)
{
    switch (reason) {
    case WIFI_REASON_NO_AP_FOUND:
        return "nonet";
    case WIFI_REASON_AUTH_EXPIRE:
    case WIFI_REASON_MIC_FAILURE:
    case WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT:
    case WIFI_REASON_AUTH_FAIL:
    case WIFI_REASON_HANDSHAKE_TIMEOUT:
        return "badpass";
    }
    return "nowifi";
}

// Null when it joined, else the word for what went wrong.
const char *join(const Job &j)
{
    static esp_netif_t *netif; // made once and kept: the driver's own handlers point at it
    esp_netif_init();
    esp_event_loop_create_default(); // both answer "already there" from the second time on
    if (!netif) {
        netif = esp_netif_create_default_wifi_sta();
        esp_event_handler_register(WIFI_EVENT, WIFI_EVENT_STA_DISCONNECTED, onDrop, nullptr);
    }
    dropped = 0;
    wifi_init_config_t init = WIFI_INIT_CONFIG_DEFAULT();
    init.nvs_enable = 0;
    if (!netif || esp_wifi_init(&init) != ESP_OK)
        return "nomemory";
    wifi_config_t w = {};
    memcpy(w.sta.ssid, j.conf.ssid, strnlen(j.conf.ssid, sizeof w.sta.ssid));
    memcpy(w.sta.password, j.conf.wifiPass, strlen(j.conf.wifiPass));
    // A network of the same name without a password never gets what was meant for the protected one.
    w.sta.threshold.authmode = j.conf.wifiPass[0] ? WIFI_AUTH_WPA_PSK : WIFI_AUTH_OPEN;
    w.sta.pmf_cfg.capable = true;
    w.sta.sae_pwe_h2e = WPA3_SAE_PWE_BOTH; // some WPA3 networks take only the newer way
    w.sta.scan_method = WIFI_ALL_CHANNEL_SCAN; // several access points of one name: the strongest, not the first
    if (esp_wifi_set_storage(WIFI_STORAGE_RAM) != ESP_OK || esp_wifi_set_mode(WIFI_MODE_STA) != ESP_OK ||
        esp_wifi_set_config(WIFI_IF_STA, &w) != ESP_OK || esp_wifi_start() != ESP_OK)
        return "nowifi";
    bool joined = false;
    for (uint32_t t = 0; t < JOIN_MS; t += 100) {
        if (t % 5000 == 0 && !joined)
            esp_wifi_connect(); // again now and then: the driver doesn't retry by itself
        if (!pause(j, 100))
            return "nowifi";
        wifi_ap_record_t ap;
        esp_netif_ip_info_t ip;
        joined = esp_wifi_sta_get_ap_info(&ap) == ESP_OK;
        if (joined && esp_netif_get_ip_info(netif, &ip) == ESP_OK && ip.ip.addr)
            return nullptr;
    }
    return joined ? "noip" : joinTrouble(dropped);
}

void leave()
{
    esp_wifi_disconnect();
    vTaskDelay(pdMS_TO_TICKS(100)); // the driver's events are handled before it goes
    esp_wifi_stop();
    vTaskDelay(pdMS_TO_TICKS(100));
    esp_wifi_deinit();
}

size_t text(uint8_t *to, const char *s)
{
    size_t n = strlen(s);
    to[0] = n >> 8;
    to[1] = n;
    memcpy(to + 2, s, n);
    return 2 + n;
}

// One MQTT packet: type, length, [n] bytes of [body].
bool put(WiFiClient &c, uint8_t type, const uint8_t *body, size_t n)
{
    uint8_t out[3 + 300];
    size_t h = 0;
    out[h++] = type;
    if (n > 127) {
        out[h++] = (n & 127) | 128;
        out[h++] = n >> 7;
    } else {
        out[h++] = n;
    }
    if (n)
        memcpy(out + h, body, n);
    return c.write(out, h + n) == h + n;
}

bool get(const Job &j, WiFiClient &c, uint8_t *b, int n)
{
    for (uint32_t t = 0; t < REPLY_MS; t += 20) {
        if (c.available() >= n)
            return c.read(b, n) == n;
        if (!c.connected() || !pause(j, 20))
            return false;
    }
    return false;
}

// MQTT 3.1.1 as far as sending goes. The ping's answer proves that the broker read everything before it.
const char *publish(const Job &j, WiFiClient &c)
{
    uint8_t b[300], r[4];
    size_t n = text(b, "MQTT");
    b[n++] = 4;
    b[n++] = 2 | (j.conf.user[0] ? 0x80 : 0) | (j.conf.user[0] && j.conf.pass[0] ? 0x40 : 0); // clean session
    b[n++] = 0;
    b[n++] = 60;
    uint8_t rnd[6];
    esp_fill_random(rnd, sizeof rnd);
    char id[17];
    snprintf(id, sizeof id, "rfs-%02x%02x%02x%02x%02x%02x", rnd[0], rnd[1], rnd[2], rnd[3], rnd[4], rnd[5]);
    n += text(b + n, id);
    if (j.conf.user[0]) {
        n += text(b + n, j.conf.user);
        if (j.conf.pass[0])
            n += text(b + n, j.conf.pass);
    }
    if (!put(c, 0x10, b, n) || !get(j, c, r, 4) || r[0] != 0x20)
        return "nobroker";
    if (r[3])
        return "refused";
    for (int i = 0; i < j.count; i++) {
        n = text(b, j.conf.topic);
        memcpy(b + n, j.packets[i].b, j.packets[i].len);
        if (!put(c, 0x30, b, n + j.packets[i].len))
            return "nobroker";
    }
    if (!put(c, 0xc0, nullptr, 0) || !get(j, c, r, 2) || r[0] != 0xd0)
        return "nobroker";
    put(c, 0xe0, nullptr, 0);
    return "ok";
}

const char *visit(const Job &j)
{
    if (const char *trouble = join(j))
        return trouble;
    // What a TLS session takes at its peak (two 16 KB buffers and the handshake). Meshtastic restarts when it runs out.
    if (heap_caps_get_free_size(MALLOC_CAP_INTERNAL) < (j.conf.tls ? 60000u : 16000u) ||
        heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) < (j.conf.tls ? 18000u : 4000u))
        return "nomemory";
    addrinfo hints = {}, *found = nullptr;
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    if (getaddrinfo(j.conf.host, nullptr, &hints, &found) || !found)
        return "nobroker";
    IPAddress ip(((sockaddr_in *)found->ai_addr)->sin_addr.s_addr);
    freeaddrinfo(found);
    if (j.cancel)
        return "nobroker";
    const char *r = "nobroker";
    if (j.conf.tls) {
        WiFiClientSecure c;
        c.setInsecure(); // no certificate store on the board: the app says so
        c.setTimeout(5);
        c.setHandshakeTimeout(8);
        if (c.connect(ip, j.conf.port, j.conf.host, nullptr, nullptr, nullptr))
            r = publish(j, c);
        c.stop();
    } else {
        WiFiClient c;
        if (c.connect(ip, j.conf.port, 5000))
            r = publish(j, c);
        c.stop();
    }
    return r;
}

void task(void *p)
{
    Job *j = (Job *)p;
    j->result = visit(*j);
    leave();
    j->done = true; // the main loop frees it: not touched after this
    vTaskDelete(nullptr);
}

} // namespace

void begin()
{
    uint8_t b[MAX_SETUP];
    size_t n = rfsalone::readFile(FILE_NAME, b, sizeof b);
    if (n)
        use(b, n);
}

void setup(const uint8_t *b, size_t n)
{
    if (n < 2 || n > MAX_SETUP)
        return;
    uint8_t *copy = (uint8_t *)malloc(n), *drop;
    if (!copy)
        return;
    memcpy(copy, b, n);
    {
        concurrency::LockGuard g(&lock);
        drop = incoming;
        incoming = copy;
        incomingLen = n;
    }
    free(drop);
}

bool on()
{
    return hash;
}

size_t info(char *text, size_t cap, bool radioBusy)
{
    return snprintf(text, cap, "net=%x;netst=%s;", (unsigned)hash, !hash ? "off" : radioBusy ? "busy" : word.load());
}

bool busy()
{
    return job;
}

bool loop(bool mayRun, bool radioFree, void (*freeRadio)())
{
    uint8_t *b;
    size_t n;
    {
        concurrency::LockGuard g(&lock);
        b = incoming;
        n = incomingLen;
        incoming = nullptr;
    }
    if (b) {
        if (use(b, n)) {
            if (job)
                job->cancel = true; // it still uses the old setup
            if (!(conf ? rfsalone::writeFile(FILE_NAME, b, n) : rfsalone::removeFile(FILE_NAME)))
                LOG_WARN("RFSentinel: could not keep the WiFi setup on flash: it lasts until the board restarts");
        }
        free(b);
    }
    uint32_t now = millis();
    if (job) {
        if (!mayRun)
            job->cancel = true;
        if (!job->done)
            return false;
        bool ok = !strcmp(job->result, "ok");
        rfsalone::netSent(ok);
        if (ok || !job->cancel) {
            fails = ok ? 0 : fails + 1;
            word = job->result;
            LOG_INFO("RFSentinel: over WiFi: %s", job->result); // never names, hosts or addresses
        }
        delete job;
        job = nullptr;
        lastMs = now;
        return true;
    }
    if (!conf || !mayRun || !radioFree)
        return false;
    uint32_t wait = fails ? (fails > 5 ? MAX_WAIT_MS : MATCH_MS << fails) : 0; // 2, 4, 8, 16, 30 minutes
    if (now - lastMs < (wait > MATCH_MS ? wait : MATCH_MS))
        return false;
    if (!rfsalone::netDue(now - lastMs >= EVERY_MS))
        return false;
    lastMs = now;
    job = new (std::nothrow) Job();
    if (job && (job->count = rfsalone::netPackets(job->packets, MAX_PACKETS))) {
        job->conf = *conf;
        freeRadio();
        if (xTaskCreate(task, "rfs-net", job->conf.tls ? 10240 : 6144, job, 1, nullptr) == pdPASS)
            return false;
        rfsalone::netSent(false);
    } else if (job) {
        delete job; // nothing could be sealed: no clock for an older app, or no packet number
        job = nullptr;
        return false;
    }
    delete job;
    job = nullptr;
    fails++;
    word = "nomemory";
    return true;
}

} // namespace rfsnet

#endif
