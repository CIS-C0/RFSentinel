// What src/RfsNet.cpp uses, for module_test.cpp: one FreeRTOS task taking turns with the main loop, a network that can be
// joined, and an MQTT broker that reads the bytes as MQTT 3.1.1 wants them. SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "esp_fakes.h"
#include <condition_variable>
#include <map>
#include <netdb.h>
#include <netinet/in.h>
#include <thread>
uint32_t millis();

struct EmuTask {
    std::mutex m;
    std::condition_variable cv;
    bool alive = false, turn = false, noRoom = false;
    uint32_t wakeAt = 0;
    int made = 0;
};
inline EmuTask &emuTask = *new EmuTask; // never destroyed: the power goes while the task waits
inline int xTaskCreate(void (*fn)(void *), const char *, uint32_t, void *arg, int, void *)
{
    if (emuTask.noRoom) return pdFALSE;
    if (emuTask.alive) EMU_DIE("two network tasks at once");
    emuTask.alive = true;
    emuTask.made++;
    emuTask.wakeAt = millis();
    std::thread([=] {
        {
            std::unique_lock<std::mutex> l(emuTask.m);
            emuTask.cv.wait(l, [] { return emuTask.turn; });
        }
        fn(arg);
    }).detach();
    return pdPASS;
}
inline void emuYield(bool end, uint32_t ms)
{
    std::unique_lock<std::mutex> l(emuTask.m);
    emuTask.wakeAt = millis() + ms;
    emuTask.alive = !end;
    emuTask.turn = false;
    emuTask.cv.notify_all();
    if (!end) emuTask.cv.wait(l, [] { return emuTask.turn; });
}
inline void vTaskDelay(uint32_t ms) { emuYield(false, ms); }
inline void vTaskDelete(void *) { emuYield(true, 0); }
// The main loop's pause: the task runs until it waits again.
inline void emuTasks()
{
    std::unique_lock<std::mutex> l(emuTask.m);
    if (!emuTask.alive || (int32_t)(millis() - emuTask.wakeAt) < 0) return;
    emuTask.turn = true;
    emuTask.cv.notify_all();
    emuTask.cv.wait(l, [] { return !emuTask.turn; });
}

enum Broker { ANSWERS, NO_TCP, SILENT, BAD_LOGIN, STOPS_READING };
struct EmuNet {
    bool exists = true, dns = true, tls = false, address = true;
    int refusal = 0; // the driver's reason for not joining, with [exists] the network is there
    Broker broker = ANSWERS;
    int logins = 0, authmode = -1, port = 0;
    std::string ssid, wifiPass, host, login, topic;
    std::vector<std::string> published, pages; // pages asked for: "host[:port]/path"
    std::map<std::string, std::string> web;    // their answers; any other page says 204, or nothing without [internet]
    bool internet = true, hangs = false; // [hangs]: connecting never ends
};
inline EmuNet emuNet;

inline int mbedtls_platform_set_calloc_free(void *(*a)(size_t, size_t), void (*f)(void *))
{
    void *big = a(1, 16700), *small = a(10, 20);
    if (!big || !small) EMU_DIE("no memory for TLS");
    f(big), f(small);
    return 0;
}

// Joining, next to the listening calls in esp_fakes.h.
enum { WIFI_IF_STA, WIFI_AUTH_OPEN = 0, WIFI_AUTH_WPA_PSK = 2 };
struct wifi_config_t {
    struct {
        uint8_t ssid[32], password[64];
        struct { int authmode; } threshold;
        struct { bool capable; } pmf_cfg;
        int sae_pwe_h2e, scan_method;
    } sta;
};
enum { WPA3_SAE_PWE_BOTH = 3, WIFI_ALL_CHANNEL_SCAN = 1, WIFI_EVENT = 0, WIFI_EVENT_STA_DISCONNECTED = 5 };
enum { WIFI_REASON_AUTH_EXPIRE = 2, WIFI_REASON_MIC_FAILURE = 14, WIFI_REASON_4WAY_HANDSHAKE_TIMEOUT = 15, WIFI_REASON_NO_AP_FOUND = 201,
       WIFI_REASON_AUTH_FAIL = 202, WIFI_REASON_ASSOC_FAIL = 203, WIFI_REASON_HANDSHAKE_TIMEOUT = 204 };
typedef int esp_event_base_t;
struct wifi_event_sta_disconnected_t { uint8_t reason; };
inline void (*emuDropped)(void *, esp_event_base_t, int32_t, void *);
inline int esp_event_handler_register(int, int, void (*f)(void *, esp_event_base_t, int32_t, void *), void *) { emuDropped = f; return 0; }
struct wifi_ap_record_t { int rssi; };
struct esp_netif_t {};
struct esp_netif_ip_info_t { struct { uint32_t addr; } ip; };
inline int esp_netif_init() { return 0; }
inline int esp_event_loop_create_default() { return 0; }
inline esp_netif_t *esp_netif_create_default_wifi_sta()
{
    static int made;
    if (made++) EMU_DIE("a second network interface");
    static esp_netif_t n;
    return &n;
}
inline int esp_wifi_set_config(int, wifi_config_t *c)
{
    EMU_WIFI_NEEDS(init);
    emuNet.ssid.assign((char *)c->sta.ssid, strnlen((char *)c->sta.ssid, 32));
    emuNet.wifiPass = (char *)c->sta.password;
    emuNet.authmode = c->sta.threshold.authmode;
    return 0;
}
inline int esp_wifi_connect()
{
    EMU_WIFI_NEEDS(started);
    emuWifi.joined = emuNet.exists && !emuNet.refusal;
    wifi_event_sta_disconnected_t why = {(uint8_t)(emuNet.exists ? emuNet.refusal : WIFI_REASON_NO_AP_FOUND)};
    if (!emuWifi.joined && emuDropped)
        emuDropped(nullptr, 0, WIFI_EVENT_STA_DISCONNECTED, &why);
    return 0;
}
inline int esp_wifi_disconnect() { EMU_WIFI_NEEDS(started); emuWifi.joined = false; return 0; }
inline int esp_wifi_sta_get_ap_info(wifi_ap_record_t *) { EMU_WIFI_NEEDS(joined); return 0; }
inline int esp_netif_get_ip_info(esp_netif_t *, esp_netif_ip_info_t *i) { i->ip.addr = emuWifi.joined && emuNet.address ? 0x0100000a : 0; return 0; }

inline int emuResolve(const char *h, const char *, const addrinfo *, addrinfo **out)
{
    static sockaddr_in a;
    static addrinfo i;
    emuNet.host = h;
    if (!emuWifi.joined || !emuNet.dns) return 1;
    a.sin_addr.s_addr = 0x0200000a;
    i.ai_addr = (sockaddr *)&a;
    *out = &i;
    return 0;
}
#define getaddrinfo emuResolve
#define freeaddrinfo(x) (void)(x)
struct IPAddress {
    uint32_t a;
    explicit IPAddress(uint32_t a) : a(a) {}
};

struct WiFiClient {
    std::string in, out; // bytes the broker has not read yet, and its answers
    bool up = false;
    virtual ~WiFiClient() {}
    int open(int port)
    {
        emuNet.port = port;
        while (emuNet.hangs) vTaskDelay(1000);
        if (!emuWifi.joined || (port == 1883 ? emuNet.broker == NO_TCP : !emuNet.internet && emuNet.web.empty())) {
            vTaskDelay(5000);
            return 0;
        }
        up = true;
        return 1;
    }
    int connect(IPAddress, uint16_t port, int32_t) { emuNet.tls = false; return open(port); }
    bool connected() { return up && emuWifi.joined; }
    int available() { return out.size(); }
    int read(uint8_t *b, size_t n) { memcpy(b, out.data(), n); out.erase(0, n); return n; }
    void stop() { up = false; }
    size_t write(const uint8_t *b, size_t n)
    {
        if (!connected()) return 0;
        in.append((const char *)b, n);
        if (in[0] == 'G')
            page();
        else
            while (serve()) {}
        return n;
    }
    void page()
    {
        if (in.size() < 4 || in.compare(in.size() - 4, 4, "\r\n\r\n")) return;
        size_t end = in.find(" HTTP/1.1\r\n"), host = in.find("\r\nHost: ");
        if (in.compare(0, 5, "GET /") || end == std::string::npos || host == std::string::npos) EMU_DIE("not a web request: %s", in.c_str());
        std::string at = in.substr(host + 8, in.find('\r', host + 8) - host - 8) + in.substr(4, end - 4);
        emuNet.pages.push_back(at);
        out += emuNet.web.count(at) ? emuNet.web[at] : emuNet.internet ? "HTTP/1.1 204 No Content\r\n\r\n" : "";
        in.clear();
        up = false; // Connection: close
    }
    std::string str(size_t &p)
    {
        size_t n = (size_t)(uint8_t)in.at(p) << 8 | (uint8_t)in.at(p + 1);
        p += 2 + n;
        return in.substr(p - n, n);
    }
    bool serve()
    {
        size_t n = 0, p = 1;
        for (int shift = 0;; shift += 7) {
            if (p >= in.size()) return false;
            n |= (size_t)(in[p] & 127) << shift;
            if (!(in[p++] & 128)) break;
        }
        if (in.size() < p + n) return false;
        size_t end = p + n;
        uint8_t type = in[0];
        if (emuNet.broker == SILENT) {
            // reads, never answers
        } else if (type == 0x10) {
            if (str(p) != "MQTT" || in[p] != 4) EMU_DIE("not MQTT 3.1.1");
            uint8_t flags = in[p + 1];
            p += 4;
            std::string id = str(p), user = flags & 0x80 ? str(p) : "", pass = flags & 0x40 ? str(p) : "";
            if (!(flags & 2) || (flags & 0x3c) || p != end || id.size() != 16 || id.compare(0, 4, "rfs-")) EMU_DIE("a wrong MQTT connect");
            emuNet.login = user + ":" + pass;
            emuNet.logins++;
            out += std::string("\x20\x02\x00", 3) + (emuNet.broker == BAD_LOGIN ? '\x05' : '\x00');
        } else if (type == 0x30) {
            if (!emuNet.logins) EMU_DIE("published before the login");
            emuNet.topic = str(p);
            if (emuNet.broker == ANSWERS) emuNet.published.push_back(in.substr(p, end - p));
        } else if (type == 0xc0) {
            if (emuNet.broker == ANSWERS) out += std::string("\xd0\x00", 2);
        } else if (type != 0xe0) {
            EMU_DIE("MQTT packet %02x: retained, or not a publish", type);
        }
        in.erase(0, end);
        return true;
    }
};
struct WiFiClientSecure : WiFiClient {
    void setInsecure() {}
    void setTimeout(uint32_t) {}
    void setHandshakeTimeout(unsigned long) {}
    int connect(IPAddress, uint16_t port, const char *host, const char *, const char *, const char *)
    {
        int ok = open(port);
        emuNet.tls = ok && host[0];
        return ok;
    }
};
