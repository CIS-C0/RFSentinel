// ESP-IDF, FreeRTOS and NimBLE as far as firmware/src uses them, for a computer. The fakes abort on what would crash or
// hang a real board (freeing scan results while the Bluetooth task still uses them) and count driver calls after a stop.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include <atomic>
#include <chrono>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

#define EMU_DIE(...) do { fprintf(stderr, "EMU CRASH: " __VA_ARGS__); fputc('\n', stderr); abort(); } while (0)

// ---- FreeRTOS ring buffer (whole items) and timers. A tick is a millisecond.
#ifndef pdTRUE
typedef uint32_t TickType_t;
typedef uint32_t BaseType_t;
#define pdTRUE 1
#define pdFALSE 0
#define pdPASS 1
#define portMAX_DELAY 0xffffffffu
#endif
#ifndef pdMS_TO_TICKS
#define pdMS_TO_TICKS(x) (x)
#endif
struct EmuRing {
    std::mutex m;
    size_t cap, used = 0;
    struct Item { std::vector<uint8_t> b; bool ready = false, taken = false; };
    std::vector<Item *> q;
};
typedef EmuRing *RingbufHandle_t;
#define RINGBUF_TYPE_NOSPLIT 0
inline RingbufHandle_t xRingbufferCreate(size_t cap, int) { auto r = new EmuRing; r->cap = cap; return r; }
inline size_t emuItem(size_t n) { return ((n + 3) & ~(size_t)3) + 8; }
inline BaseType_t xRingbufferSendAcquire(RingbufHandle_t r, void **p, size_t n, TickType_t)
{
    std::lock_guard<std::mutex> g(r->m);
    if (n > r->cap / 2 - 8 || r->used + emuItem(n) > r->cap)
        return pdFALSE;
    auto i = new EmuRing::Item;
    i->b.resize(n); // exact size: the sanitizer sees a write past the end
    r->q.push_back(i);
    r->used += emuItem(n);
    *p = i->b.data();
    return pdTRUE;
}
inline BaseType_t xRingbufferSendComplete(RingbufHandle_t r, void *p)
{
    std::lock_guard<std::mutex> g(r->m);
    for (auto i : r->q)
        if (i->b.data() == p)
            i->ready = true;
    return pdTRUE;
}
inline void *xRingbufferReceive(RingbufHandle_t r, size_t *n, TickType_t)
{
    std::lock_guard<std::mutex> g(r->m);
    for (auto i : r->q) {
        if (i->taken)
            continue;
        if (!i->ready)
            return nullptr;
        i->taken = true;
        *n = i->b.size();
        return i->b.data();
    }
    return nullptr;
}
inline void vRingbufferReturnItem(RingbufHandle_t r, void *p)
{
    std::lock_guard<std::mutex> g(r->m);
    for (size_t k = 0; k < r->q.size(); k++)
        if (r->q[k]->b.data() == p && r->q[k]->taken) {
            r->used -= emuItem(r->q[k]->b.size());
            delete r->q[k];
            r->q.erase(r->q.begin() + k);
            return;
        }
    EMU_DIE("a ring item returned twice");
}
struct EmuTimer { std::atomic<TickType_t> period; std::atomic<bool> on; void (*fn)(EmuTimer *); };
typedef EmuTimer *TimerHandle_t;
inline std::atomic<TimerHandle_t> emuTimer{nullptr};
inline TimerHandle_t xTimerCreate(const char *, TickType_t p, int, void *, void (*fn)(TimerHandle_t))
{
    auto t = new EmuTimer;
    t->period = p; t->on = false; t->fn = fn;
    emuTimer = t;
    return t;
}
inline BaseType_t xTimerStart(TimerHandle_t t, TickType_t) { t->on = true; return pdPASS; }
inline BaseType_t xTimerStop(TimerHandle_t t, TickType_t) { t->on = false; return pdPASS; }
inline BaseType_t xTimerChangePeriod(TimerHandle_t t, TickType_t p, TickType_t) { t->period = p; t->on = true; return pdPASS; }

// ---- System.
#define MALLOC_CAP_SPIRAM 1
#define MALLOC_CAP_8BIT 2
#define MALLOC_CAP_INTERNAL 4
inline bool emuNoMemory;
inline size_t emuTables, emuWifiTakes, emuWifiHolds; // of emuFreeHeap: RfsAlone's tables, what WiFi takes while it is on
inline void *heap_caps_calloc_prefer(size_t n, size_t s, size_t, ...) { emuTables = n * s; return emuNoMemory ? nullptr : calloc(n, s); }
inline void esp_fill_random(void *p, size_t n) { for (size_t i = 0; i < n; i++) ((uint8_t *)p)[i] = rand(); }
inline size_t heap_caps_get_minimum_free_size(uint32_t) { return 60 * 1024; }
inline uint32_t esp_get_free_heap_size() { return 150 * 1024; }
inline size_t emuFreeHeap = 150000;
inline size_t emuPsram; // 0: a board without
inline size_t heap_caps_get_free_size(uint32_t caps)
{
    size_t used = (emuPsram ? 0 : emuTables) + emuWifiHolds;
    return caps & MALLOC_CAP_SPIRAM ? emuPsram : used > emuFreeHeap ? 0 : emuFreeHeap - used;
}
inline void *heap_caps_calloc(size_t n, size_t s, uint32_t caps) { return caps & MALLOC_CAP_SPIRAM && !emuPsram ? nullptr : calloc(n, s); }
inline size_t emuPiece; // the largest piece of a heap in pieces, 0: half of what is free
inline size_t heap_caps_get_largest_free_block(uint32_t caps) { return caps & MALLOC_CAP_SPIRAM ? emuPsram : emuPiece ? emuPiece : emuFreeHeap / 2; }
inline int64_t emuSteady() { return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now().time_since_epoch()).count(); }
inline int64_t (*emuMicros)() = emuSteady;
inline int64_t esp_timer_get_time() { return emuMicros(); }
typedef enum { ESP_RST_UNKNOWN, ESP_RST_POWERON, ESP_RST_EXT, ESP_RST_SW, ESP_RST_PANIC, ESP_RST_INT_WDT, ESP_RST_TASK_WDT, ESP_RST_WDT,
               ESP_RST_DEEPSLEEP, ESP_RST_BROWNOUT, ESP_RST_SDIO } esp_reset_reason_t;
inline esp_reset_reason_t emuReset = ESP_RST_POWERON;
inline esp_reset_reason_t esp_reset_reason() { return emuReset; }

// ---- WiFi: listening only. setChannelAfterStop counts what a real driver may hang or crash on.
typedef int esp_err_t;
#define ESP_OK 0
#define ESP_ERR_NO_MEM 0x101
inline const char *esp_err_to_name(int e) { return e ? "ESP_FAIL" : "ESP_OK"; }
typedef struct { int nvs_enable, static_rx_buf_num, dynamic_rx_buf_num, static_tx_buf_num, ampdu_rx_enable, ampdu_tx_enable; } wifi_init_config_t;
#define WIFI_INIT_CONFIG_DEFAULT() {1, 8, 32, 8, 1, 1}
typedef struct { uint32_t filter_mask; } wifi_promiscuous_filter_t;
#define WIFI_PROMIS_FILTER_MASK_MGMT 1
#define WIFI_PROMIS_FILTER_MASK_DATA 2
typedef struct { struct { int rssi; unsigned channel, sig_len; } rx_ctrl; uint8_t payload[]; } wifi_promiscuous_pkt_t;
typedef enum { WIFI_PKT_MGMT, WIFI_PKT_DATA } wifi_promiscuous_pkt_type_t;
typedef void (*wifi_promiscuous_cb_t)(void *, wifi_promiscuous_pkt_type_t);
enum { WIFI_STORAGE_RAM, WIFI_MODE_NULL, WIFI_MODE_STA, WIFI_SECOND_CHAN_NONE };
struct EmuWifi {
    std::recursive_mutex m;
    bool init = false, started = false, promiscuous = false, joined = false;
    bool deaf = false; // the driver hands over no frame any more, until it is started again
    std::thread::id owner; // the task that started it: no other may touch it before it is stopped
    int channel = 0, inits = 0, failInits = 0, setChannelAfterStop = 0;
    wifi_promiscuous_cb_t cb = nullptr;
};
inline EmuWifi emuWifi;
#define EMU_WIFI_NEEDS(x) std::lock_guard<std::recursive_mutex> g(emuWifi.m); if (!emuWifi.x) return 1; \
    if (emuWifi.owner != std::this_thread::get_id()) EMU_DIE("two tasks on the WiFi driver")
inline int esp_wifi_init(const wifi_init_config_t *c)
{
    std::lock_guard<std::recursive_mutex> g(emuWifi.m);
    if (emuWifi.failInits) { emuWifi.failInits--; return 0x101; }
    if (emuWifi.init) EMU_DIE("WiFi started twice");
    emuWifi.owner = std::this_thread::get_id();
    emuWifi.inits++;
    emuWifi.deaf = false;
    emuWifi.init = true;
    emuWifiHolds = emuWifiTakes ? emuWifiTakes - 1600 * (16 - c->static_rx_buf_num - c->static_tx_buf_num) : 0;
    return 0;
}
inline int esp_wifi_set_storage(int) { EMU_WIFI_NEEDS(init); return 0; }
inline int esp_wifi_set_mode(int) { EMU_WIFI_NEEDS(init); return 0; }
inline int esp_wifi_start() { EMU_WIFI_NEEDS(init); emuWifi.started = true; return 0; }
inline int esp_wifi_stop() { EMU_WIFI_NEEDS(init); emuWifi.started = emuWifi.joined = false; return 0; }
inline int esp_wifi_deinit() { EMU_WIFI_NEEDS(init); emuWifi.init = emuWifi.promiscuous = false; emuWifiHolds = 0; return 0; }
inline int esp_wifi_set_promiscuous(bool on) { EMU_WIFI_NEEDS(init); emuWifi.promiscuous = on; return 0; }
inline int esp_wifi_set_promiscuous_filter(const wifi_promiscuous_filter_t *) { EMU_WIFI_NEEDS(init); return 0; }
inline int esp_wifi_set_promiscuous_rx_cb(wifi_promiscuous_cb_t cb) { EMU_WIFI_NEEDS(init); emuWifi.cb = cb; return 0; }
inline int esp_wifi_set_channel(int c, int)
{
    std::lock_guard<std::recursive_mutex> g(emuWifi.m);
    if (!emuWifi.started) { emuWifi.setChannelAfterStop++; return 1; }
    emuWifi.channel = c;
    return 0;
}
// A frame off the air ([f]: no checksum), as the WiFi task hands it over.
inline void emuWifiFrame(const uint8_t *f, size_t n, int rssi = -50)
{
    std::lock_guard<std::recursive_mutex> g(emuWifi.m);
    if (!emuWifi.promiscuous || !emuWifi.cb || emuWifi.deaf)
        return;
    auto p = (wifi_promiscuous_pkt_t *)malloc(sizeof(wifi_promiscuous_pkt_t) + n); // exact size, for the sanitizer
    p->rx_ctrl = {rssi, (unsigned)emuWifi.channel, (unsigned)n + 4};
    memcpy(p->payload, f, n);
    emuWifi.cb(p, WIFI_PKT_MGMT);
    free(p);
}

// ---- NimBLE-Arduino 1.4.3: server, characteristics, scan.
struct ble_gap_conn_desc { uint16_t conn_handle, conn_itvl, conn_latency; struct { bool encrypted; } sec_state; };
struct EmuLink { std::atomic<uint16_t> latency{0}; std::atomic<bool> up{false}; std::atomic<uint16_t> mtu{517}, itvl{24}; };
inline EmuLink emuLink;
inline int ble_gap_conn_find(uint16_t c, ble_gap_conn_desc *d) { if (!emuLink.up) return 7; *d = {c, emuLink.itvl, emuLink.latency, {true}}; return 0; }
inline std::atomic<int> emuMbufs{24};
inline int os_msys_num_free() { return emuMbufs; }
namespace NIMBLE_PROPERTY { enum { READ = 1, READ_ENC = 2, READ_AUTHEN = 4, WRITE = 8, WRITE_ENC = 16, WRITE_AUTHEN = 32, NOTIFY = 64 }; }
struct NimBLEAttValue : std::vector<uint8_t> { using std::vector<uint8_t>::vector; size_t length() const { return size(); } };
struct NimBLECharacteristic;
struct NimBLECharacteristicCallbacks {
    virtual ~NimBLECharacteristicCallbacks() {}
    virtual void onRead(NimBLECharacteristic *) {}
    virtual void onWrite(NimBLECharacteristic *, ble_gap_conn_desc *) {}
    virtual void onSubscribe(NimBLECharacteristic *, ble_gap_conn_desc *, uint16_t) {}
};
struct NimBLECharacteristic {
    NimBLECharacteristicCallbacks *cb = nullptr;
    NimBLEAttValue value;
    std::atomic<int> subscribed{0};
    std::function<void(const uint8_t *, size_t)> sent;
    void setCallbacks(NimBLECharacteristicCallbacks *c) { cb = c; }
    size_t getSubscribedCount() { return subscribed; }
    NimBLEAttValue getValue() { return value; }
    void setValue(const uint8_t *p, size_t n) { value.assign(p, p + n); }
    void notify(const uint8_t *p, size_t n)
    {
        if (n + 3 > emuLink.mtu)
            EMU_DIE("notification cut by the link");
        if (sent)
            sent(p, n);
    }
};
struct NimBLEService {
    std::map<std::string, NimBLECharacteristic *> chr;
    NimBLECharacteristic *createCharacteristic(const char *u, uint32_t, size_t = 512) { return chr[u] = new NimBLECharacteristic; }
    void start() {}
};
struct NimBLEServer {
    NimBLEService svc;
    size_t getConnectedCount() { return emuLink.up; }
    uint16_t getPeerMTU(uint16_t) { return emuLink.up ? emuLink.mtu.load() : 0; }
    void updateConnParams(uint16_t, uint16_t, uint16_t max, uint16_t latency, uint16_t) { emuLink.itvl = max; emuLink.latency = latency; }
    NimBLEService *createService(const char *) { return &svc; }
};
struct NimBLEAddress { uint8_t b[6], type; const uint8_t *getNative() const { return b; } uint8_t getType() const { return type; } };
struct NimBLEAdvertisedDevice {
    NimBLEAddress a; std::vector<uint8_t> d; int rssi; uint8_t kind;
    NimBLEAddress getAddress() { return a; }
    uint8_t *getPayload() { return d.data(); }
    size_t getPayloadLength() { return d.size(); }
    int getRSSI() { return rssi; }
    uint8_t getAdvType() { return kind; }
};
struct NimBLEAdvertisedDeviceCallbacks { virtual ~NimBLEAdvertisedDeviceCallbacks() {} virtual void onResult(NimBLEAdvertisedDevice *) = 0; };
struct EmuBle { std::atomic<bool> up{true}, scanning{false}, inCallback{false}; std::atomic<int> starts{0}, startsAfterDeinit{0}, interval{0}, window{0}; }; // 0.625 ms
inline EmuBle emuBle;
inline int ble_gap_disc_active() { return emuBle.scanning; }
inline int ble_gap_disc_cancel() { return emuBle.scanning.exchange(false) ? 0 : 2; }
struct NimBLEScan {
    std::atomic<NimBLEAdvertisedDeviceCallbacks *> cb{nullptr};
    void setAdvertisedDeviceCallbacks(NimBLEAdvertisedDeviceCallbacks *c, bool) { cb = c; }
    void setActiveScan(bool on) { if (on) EMU_DIE("active scan: the board would ask others for more"); }
    void setInterval(uint16_t n) { emuBle.interval = n; }
    void setWindow(uint16_t n) { emuBle.window = n; }
    void setMaxResults(uint8_t) {}
    void setDuplicateFilter(bool) {}
    bool isScanning() { return emuBle.scanning; }
    // As NimBLEScan.cpp: stop() and clearResults() delete the devices of its list from the caller's task, with no lock.
    void clearResults() { if (emuBle.inCallback) EMU_DIE("scan results freed while the Bluetooth task uses one"); }
    bool start(uint32_t, void *, bool keep)
    {
        if (!emuBle.up) { emuBle.startsAfterDeinit++; return false; }
        if (!keep) clearResults();
        emuBle.starts++;
        return emuBle.scanning = true;
    }
    bool stop() { ble_gap_disc_cancel(); clearResults(); return true; }
};
struct NimBLEDevice {
    static NimBLEScan *getScan() { static NimBLEScan s; return &s; }
    static void setMTU(uint16_t) {}
};
// One advertising report, as the Bluetooth host task hands it over. [mac] least significant byte first.
inline void emuAdvert(const uint8_t *mac, const uint8_t *ad, size_t n, int rssi = -60)
{
    if (!emuBle.scanning || !NimBLEDevice::getScan()->cb)
        return;
    NimBLEAdvertisedDevice d{{{mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]}, 1}, std::vector<uint8_t>(ad, ad + n), rssi, 0};
    emuBle.inCallback = true;
    NimBLEDevice::getScan()->cb.load()->onResult(&d);
    emuBle.inCallback = false;
}
