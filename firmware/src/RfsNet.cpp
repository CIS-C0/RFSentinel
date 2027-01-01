// RFS-32 sending over the home WiFi. See RfsNet.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RfsNet.h"
#include "configuration.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "RfsAlone.h"
#include "concurrency/LockGuard.h"
#include <WiFiClient.h>
#include <WiFiClientSecure.h>
#include <mbedtls/platform.h>
#include <algorithm>
#include <atomic>
#include <esp_event.h>
#include <esp_heap_caps.h>
#include <esp_netif.h>
#include <esp_random.h>
#include <esp_wifi.h>
#include <lwip/netdb.h>
#include <new>
#include <string.h>

extern uint32_t rebootAtMsec; // main.h: Meshtastic restarts the board then

namespace rfsnet
{
namespace
{

constexpr size_t MAX_SETUP = 399;
constexpr const char *FILE_NAME = "/prefs/rfsnet.bin";
constexpr uint32_t JOIN_MS = 15000, REPLY_MS = 8000;
constexpr size_t ADDRESS_MAX = 512; // a longer sign-in address is not passed on
constexpr const char *TEST_URL = "http://connectivitycheck.gstatic.com/generate_204"; // answers 204 when nothing is in the way
constexpr const char *AGAIN_FILE = "/prefs/rfsagain.bin";
constexpr uint32_t MATCH_MS = 60000, EVERY_MS = 5 * 60000;
constexpr uint32_t SLOWEST_MS = 5 * 60000, AWAY_MS = 10 * 60000; // longest wait after failures; the network isn't there: looking costs listening
constexpr uint32_t VISIT_MS = 5 * 60000;                       // every step of a visit has its own limit, together under 4 minutes
constexpr uint32_t RESTART_MS = 30 * 60000;                    // sends that worked before fail for this long: start afresh
constexpr uint32_t NO_MEMORY_MS = 2 * 60000;                   // the same for want of memory: waiting mends nothing

struct Conf {
    char ssid[33], wifiPass[64], host[65], user[65], pass[65], topic[28];
    bool tls;
    uint16_t port;
    uint32_t everyMs;
};

// Internal memory, in KB.
struct Room {
    uint16_t free, piece;
};

// One visit to the network. The task writes [result] then [done]; the main loop writes [cancel] and frees it after [done].
struct Job {
    Conf conf;
    Packet packets[MAX_PACKETS];
    int count;
    bool look;                                   // only looks for a sign-in page, sends nothing
    char link[ADDRESS_MAX + 1], next[ADDRESS_MAX + 1]; // the sign-in page's address, "" = none
    const char *result;
    Room room;                                   // before the radio started, then once joined
    std::atomic<bool> cancel, done;
};

// The last visits since the start, for the app's hardware log: what went wrong while no phone was there to see it.
struct Past {
    const char *result; // null: unused
    uint32_t endMs;
    uint16_t seconds;
    Room room;
};
constexpr int PAST = 6;

Conf *conf;                       // main loop only, null: off
Job *job;                         // main loop only
uint32_t lastMs, fails;
uint32_t failMs;                  // when the first of the failed sends in a row ended
bool failing, everOk;             // since the last send that worked; one worked since the start
bool stuck;                       // main loop only: [job] is past its time and already in [past]
Past past[PAST];                  // main loop only, newest first
uint32_t sends, sendsOk;          // main loop only, since the start
char again[48];                   // why the board restarted itself, "": it didn't
char *signIn;                     // main loop only: the last sign-in address, null: none
bool answered;                    // main loop only: a look() ended and the app doesn't know yet
std::atomic<bool> lookNow;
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
    c.everyMs = p + 8 < n && b[p + 8] ? b[p + 8] * 10000u : EVERY_MS;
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
    failing = false;
    free(signIn);
    signIn = nullptr;
    return true;
}

void failed(uint32_t now)
{
    if (!failing)
        failMs = now;
    failing = true;
    fails++;
}

// What only a power cycle cured: memory in pieces, a task that never ends. Once: not again before a send worked.
void restart(const char *why, uint32_t now)
{
    if (rebootAtMsec || (!everOk && again[0]) || !rfsalone::mayRestart())
        return;
    LOG_WARN("RFSentinel: restarting, sending over WiFi doesn't work any more: %s", why);
    char text[sizeof again];
    snprintf(text, sizeof text, past[0].result ? "%s, %u KB free, largest piece %u KB" : "%s", why, past[0].room.free, past[0].room.piece);
    rfsalone::writeFile(AGAIN_FILE, (const uint8_t *)text, strlen(text));
    rebootAtMsec = now + 3000;
}

Room roomNow()
{
    return {(uint16_t)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024),
            (uint16_t)(heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) / 1024)};
}

void remember(const char *result, bool look, Room room, uint32_t now)
{
    std::copy_backward(past, past + PAST - 1, past + PAST);
    past[0] = {result, now, (uint16_t)((now - lastMs) / 1000), room};
    if (!look) {
        sends++;
        sendsOk += !strcmp(result, "ok");
    }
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

// A TLS session's two 16 KB buffers: in PSRAM where there is some, as the internal memory is in pieces after hours of use.
void *tlsMemory(size_t n, size_t size)
{
    void *p = n * size >= 4096 ? heap_caps_calloc(n, size, MALLOC_CAP_SPIRAM | MALLOC_CAP_8BIT) : nullptr;
    return p ? p : heap_caps_calloc(n, size, MALLOC_CAP_INTERNAL | MALLOC_CAP_8BIT);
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
        mbedtls_platform_set_calloc_free(tlsMemory, free);
    }
    dropped = 0;
    if (!netif || startDriver(true) != ESP_OK)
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

bool resolve(const char *host, uint32_t &ip)
{
    addrinfo hints = {}, *found = nullptr;
    hints.ai_family = AF_INET;
    hints.ai_socktype = SOCK_STREAM;
    if (getaddrinfo(host, nullptr, &hints, &found) || !found)
        return false;
    ip = ((sockaddr_in *)found->ai_addr)->sin_addr.s_addr;
    freeaddrinfo(found);
    return true;
}

// A line of a web answer, cut to what fits; in a page ([tags]) each tag ends one. False when nothing more came.
bool line(const Job &j, WiFiClient &c, char *to, size_t cap, bool tags, uint32_t from)
{
    size_t n = 0;
    uint8_t b;
    bool any = false;
    while (millis() - from < REPLY_MS && get(j, c, &b, 1)) {
        any = true;
        if (b == '\n' || (tags && b == '>'))
            break;
        if (b != '\r' && b && n + 1 < cap)
            to[n++] = b;
    }
    to[n] = 0;
    return any;
}

// Where the page [j.link] sends a browser next, into [j.next]; "" when nowhere the phone could follow.
void redirect(Job &j, const char *to)
{
    j.next[0] = 0;
    to += strspn(to, " \t'\"");
    size_t n = strcspn(to, " \t'\""), at = 0;
    if (to[0] == '/') // on the same server, or ("//") only the same scheme
        at = to[1] == '/' ? 5 : 7 + strcspn(j.link + 7, "/?#");
    else if (strncasecmp(to, "http://", 7) && strncasecmp(to, "https://", 8))
        return;
    if (at + n > ADDRESS_MAX)
        return;
    memcpy(j.next, j.link, at);
    memcpy(j.next + at, to, n);
    j.next[at + n] = 0;
}

// "open": the internet answers. "portal": the network answered itself, its page's address is in [j.link] ("" = it gave none).
// "noweb": nobody answered. Pages on plain HTTP are followed, since the first may only exist inside that network.
const char *portal(Job &j)
{
    strcpy(j.link, TEST_URL);
    for (int hop = 0; hop < 5 && !strncasecmp(j.link, "http://", 7) && !j.cancel; hop++) {
        const char *h = j.link + 7, *path = h + strcspn(h, "/?#");
        size_t n = strcspn(h, ":/?#");
        char host[65], text[ADDRESS_MAX + 120];
        uint32_t ip;
        int port = h[n] == ':' ? atoi(h + n + 1) : 80, code = 0;
        WiFiClient c;
        if (n && n < sizeof host && port > 0 && port < 65536) {
            memcpy(host, h, n);
            host[n] = 0;
            if (resolve(host, ip) && !j.cancel && c.connect(IPAddress(ip), port, 5000)) {
                int len = snprintf(text, sizeof text, "GET %s%.*s HTTP/1.1\r\nHost: %.*s\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n",
                                   path[0] == '/' ? "" : "/", (int)strcspn(path, "#"), path, (int)(path - h), h);
                uint32_t from = millis();
                if (len < (int)sizeof text && c.write((const uint8_t *)text, len) == (size_t)len &&
                    line(j, c, text, sizeof text, false, from) && !strncmp(text, "HTTP/", 5))
                    code = atoi(text + strcspn(text, " "));
                j.next[0] = 0;
                while (code && line(j, c, text, sizeof text, false, from) && text[0])
                    if (!strncasecmp(text, "location:", 9))
                        redirect(j, text + 9);
                for (int tag = 0; code == 200 && !j.next[0] && tag < 200 && line(j, c, text, sizeof text, true, from); tag++) {
                    const char *url = strcasestr(text, "refresh") ? strcasestr(text, "url=") : nullptr;
                    if (url)
                        redirect(j, url + 4);
                }
            }
        }
        c.stop();
        if (!hop && (!code || code == 204)) {
            j.link[0] = 0;
            return code ? "open" : "noweb";
        }
        if (!code || !j.next[0]) { // this is the page, or only the phone can reach it
            if (!hop)
                j.link[0] = 0;
            break;
        }
        strcpy(j.link, j.next);
    }
    return "portal";
}

const char *deliver(const Job &j)
{
    // What a TLS session takes at its peak (two 16 KB buffers and the handshake). Meshtastic restarts when it runs out.
    bool outside = heap_caps_get_largest_free_block(MALLOC_CAP_SPIRAM) >= 40000; // the buffers don't count: [tlsMemory]
    if (heap_caps_get_free_size(MALLOC_CAP_INTERNAL) < (!j.conf.tls ? 16000u : outside ? 30000u : 60000u) ||
        heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) < (!j.conf.tls || outside ? 4000u : 18000u))
        return "nomemory";
    uint32_t addr;
    if (!resolve(j.conf.host, addr) || j.cancel)
        return "nobroker";
    IPAddress ip(addr);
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

const char *visit(Job &j)
{
    j.room = roomNow();
    if (const char *trouble = join(j))
        return trouble;
    j.room = roomNow();
    const char *sent = j.look ? "nobroker" : deliver(j);
    if (strcmp(sent, "nobroker") || j.cancel)
        return sent;
    if (heap_caps_get_free_size(MALLOC_CAP_INTERNAL) < 16000u)
        return "nomemory";
    const char *web = portal(j);
    return j.look || !strcmp(web, "portal") ? web : sent;
}

void task(void *p)
{
    Job *j = (Job *)p;
    j->result = visit(*j);
    leave();
    j->done = true; // the main loop frees it: not touched after this
    vTaskDelete(nullptr);
}

// The main loop hands [job] to a task of its own.
bool start(void (*freeRadio)())
{
    job->conf = *conf;
    freeRadio();
    return xTaskCreate(task, "rfs-net", job->conf.tls ? 10240 : 6144, job, 1, nullptr) == pdPASS;
}

} // namespace

void begin()
{
    uint8_t b[MAX_SETUP];
    size_t n = rfsalone::readFile(FILE_NAME, b, sizeof b);
    if (n)
        use(b, n);
    if (rfsalone::readFile(AGAIN_FILE, (uint8_t *)again, sizeof again - 1))
        rfsalone::removeFile(AGAIN_FILE);
}

const char *restarted()
{
    return again;
}

size_t history(int i, char *text, size_t cap)
{
    if (!i)
        return sends ? snprintf(text, cap, "sent over WiFi since the start: %u of %u times", (unsigned)sendsOk, (unsigned)sends) : 0;
    if (i > PAST || !past[i - 1].result)
        return 0;
    const Past &p = past[i - 1];
    return snprintf(text, cap, "WiFi visit %u min ago: %s after %u s, %u KB free, largest piece %u KB",
                    (unsigned)((millis() - p.endMs) / 60000), p.result, p.seconds, p.room.free, p.room.piece);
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

void look()
{
    lookNow = true;
}

const char *answer()
{
    if (!answered)
        return nullptr;
    answered = false;
    return signIn ? signIn : "";
}

int startDriver(bool small)
{
    wifi_init_config_t full = WIFI_INIT_CONFIG_DEFAULT();
    full.nvs_enable = 0; // nothing of ours is stored
    if (small && !heap_caps_get_free_size(MALLOC_CAP_SPIRAM)) { // 13 KB less, and no burst takes 50 KB more
        wifi_init_config_t less = full;
        less.static_rx_buf_num = less.static_tx_buf_num = 4;
        less.dynamic_rx_buf_num = 8;
        less.ampdu_rx_enable = less.ampdu_tx_enable = 0; // they need more buffers than that
        int e = esp_wifi_init(&less);
        if (e == ESP_OK || e == ESP_ERR_NO_MEM)
            return e;
    }
    return esp_wifi_init(&full);
}

bool busy()
{
    return job;
}

bool loop(bool mayRun, bool mayLook, bool radioFree, void (*freeRadio)())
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
        if (!(job->look ? mayLook : mayRun))
            job->cancel = true;
        if (!job->done) {
            if (now - lastMs >= VISIT_MS) {
                if (!stuck)
                    remember("stuck", job->look, job->room, now);
                stuck = true;
                restart("stuck", now);
            }
            return false;
        }
        bool ok = !strcmp(job->result, "ok") || !strcmp(job->result, "open");
        if (!stuck)
            remember(ok || !job->cancel ? job->result : "cut short", job->look, job->room, now);
        stuck = false;
        if (job->look)
            answered = true;
        else
            rfsalone::netSent(ok);
        if (ok || !job->cancel) {
            if (ok)
                fails = 0;
            else if (!job->look)
                failed(now);
            if (ok && !job->look) {
                everOk = true;
                failing = false;
            }
            if (ok || !strcmp(job->result, "portal")) { // any other trouble says nothing about the page seen before
                free(signIn);
                signIn = job->link[0] ? strdup(job->link) : nullptr;
            }
            word = job->result;
            if (!strcmp(word, "nomemory"))
                rfsalone::lessRoom(); // without PSRAM: the next one finds more
            LOG_INFO("RFSentinel: over WiFi: %s", job->result); // never names, hosts or addresses
        }
        delete job;
        job = nullptr;
        lastMs = now;
        return true;
    }
    if (mayLook && lookNow.exchange(false)) {
        answered = true;
        if (!conf || !radioFree)
            return false;
        lastMs = now;
        if ((job = new (std::nothrow) Job())) {
            job->look = true;
            answered = false;
            if (start(freeRadio))
                return false;
        }
        delete job;
        job = nullptr;
        answered = true;
        remember("nomemory", true, roomNow(), now);
        word = "nomemory";
        return true;
    }
    if (!mayRun) { // a phone came by: no long wait after it leaves
        fails = 0;
        failing = false;
    }
    if (!conf || !mayRun || !radioFree)
        return false;
    if (fails && everOk && now - failMs >= (strcmp(word, "nomemory") ? RESTART_MS : NO_MEMORY_MS))
        restart(word, now);
    uint32_t wait = fails ? std::min(strcmp(word, "nonet") ? SLOWEST_MS : AWAY_MS, MATCH_MS << std::min(fails - 1, 4u)) // 1, 2, 4... minutes
                          : std::min(MATCH_MS, conf->everyMs);
    if (now - lastMs < wait)
        return false;
    // A visit for a match shifts the next ones: what is nearly due goes along, or it would wait for twice the time.
    uint32_t repeat = conf->everyMs / 4 * 3;
    if (!rfsalone::netDue(now - lastMs >= conf->everyMs, repeat))
        return false;
    lastMs = now;
    job = new (std::nothrow) Job();
    if (job && (job->count = rfsalone::netPackets(job->packets, MAX_PACKETS, repeat)) > 0) {
        if (start(freeRadio))
            return false;
        rfsalone::netSent(false);
    } else if (job) {
        bool noFlash = job->count < 0;
        delete job; // nothing could be sealed: no clock for an older app, or no packet number
        job = nullptr;
        if (noFlash) {
            rfsalone::netSent(false);
            failed(now);
            word = "noflash";
            LOG_WARN("RFSentinel: over WiFi: the flash can't be written, so no packet has a number");
        }
        return false;
    }
    delete job;
    job = nullptr;
    failed(now);
    remember("nomemory", false, roomNow(), now);
    rfsalone::lessRoom();
    word = "nomemory";
    return true;
}

} // namespace rfsnet

#endif
