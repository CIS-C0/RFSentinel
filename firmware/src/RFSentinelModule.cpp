// RF Sentinel relay for Meshtastic on ESP32 boards. See RFSentinelModule.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RFSentinelModule.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "NodeDB.h"
#include "RfsWire.h"
#include "detect/LoRaRadioType.h"
#include "nimble/porting/nimble/include/os/os_mbuf.h"
#include <NimBLEDevice.h>
#include <atomic>
#include <stdarg.h>
#include <esp_system.h>
#include <esp_wifi.h>
#include <freertos/ringbuf.h>
#include <freertos/timers.h>
#include <string.h>

using namespace rfs;

RFSentinelModule *rfSentinelModule;

namespace
{

constexpr size_t RING_BYTES = 16 * 1024; // about two seconds of a busy street
constexpr uint16_t WIFI_CAP = 500;       // longest 802.11 frame kept; longer ones are cut and flagged
constexpr uint16_t DATA_CAP = 32;        // data frames: the addresses are all the app needs
constexpr int MIN_FREE_MBUFS = 7;        // leave room for Meshtastic's own Bluetooth traffic
constexpr uint16_t NO_CONN = 0xffff;

// ---- Shared state. Writers: NimBLE host task (control), WiFi task (frames), main loop (the rest).
RingbufHandle_t ring;                        // whole records, ready to send
std::atomic<uint16_t> maxRecord{244};        // largest record the link carries (peer MTU - 3)
std::atomic<uint32_t> wifiHeard, wifiSent, bleHeard, bleSent, dropped;
std::atomic<uint8_t> channel{1};
std::atomic<uint16_t> connHandle{NO_CONN};

// What the phone asked for; the main loop applies it.
std::atomic<bool> configDirty, wantActive, statusNow;
std::atomic<uint8_t> wantFlags{CFG_WIFI | CFG_BLE | CFG_DATA};
std::atomic<uint8_t> dwell10ms{15};         // 150 ms per channel: one and a half beacon intervals
std::atomic<uint16_t> channelMask{0x1fff}; // channels 1 to 13

// What runs now (main loop only).
bool wifiOn, bleOn, wifiBlocked, linkedBefore;
uint8_t *held; // a record taken from the ring that did not fit the last notification
size_t heldLen;
NimBLEServer *server;
NimBLECharacteristic *framesChr;
TimerHandle_t hopTimer;
uint32_t lastStatusMs, lastBleTryMs;

// ---- Duplicate filter: the air repeats itself (beacons ten times a second), the link is narrow.
struct Seen {
    uint32_t key, at;
};
Seen seenWifi[512], seenBle[512]; // one table per writer task, so no lock

uint32_t mix(const uint8_t *p, size_t n, uint32_t h = 2166136261u)
{
    for (size_t i = 0; i < n; i++)
        h = (h ^ p[i]) * 16777619u;
    return h;
}

// True when [key] went through less than [windowMs] ago; otherwise remembers it and lets it through.
bool repeat(Seen *table, uint32_t key, uint32_t now, uint32_t windowMs)
{
    Seen &s = table[(key ^ (key >> 9)) & 511];
    if (s.key == key && now - s.at < windowMs)
        return true;
    s.key = key;
    s.at = now;
    return false;
}

bool push(uint8_t type, const uint8_t *head, size_t headLen, const uint8_t *body, size_t bodyLen)
{
    size_t len = 3 + headLen + bodyLen;
    uint8_t *p = nullptr;
    if (!ring || len > maxRecord || xRingbufferSendAcquire(ring, (void **)&p, len, 0) != pdTRUE || !p) {
        dropped++;
        return false;
    }
    p[0] = type;
    p[1] = (headLen + bodyLen) & 0xff;
    p[2] = (headLen + bodyLen) >> 8;
    memcpy(p + 3, head, headLen);
    if (bodyLen)
        memcpy(p + 3 + headLen, body, bodyLen);
    xRingbufferSendComplete(ring, p);
    return true;
}

// A line for the app's hardware log and the serial log. Never addresses, names or places.
void note(const char *fmt, ...)
{
    char text[96];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(text, sizeof text, fmt, ap);
    va_end(ap);
    LOG_INFO("RFSentinel: %s", text);
    push(REC_NOTE, (const uint8_t *)text, strlen(text), nullptr, 0);
}

// ---- WiFi. The callback runs in the WiFi driver task: filter, copy, return.
bool hasRemoteIdIe(const uint8_t *f, size_t n)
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

void onWifiFrame(void *buf, wifi_promiscuous_pkt_type_t)
{
    const wifi_promiscuous_pkt_t *pkt = (const wifi_promiscuous_pkt_t *)buf;
    size_t n = pkt->rx_ctrl.sig_len;
    n = n > 4 ? n - 4 : 0; // sig_len counts the 4-byte checksum
    const uint8_t *f = pkt->payload;
    if (n < 24)
        return;
    wifiHeard++;
    uint8_t fc = f[0], ftype = (fc >> 2) & 3, sub = fc >> 4;
    uint32_t now = millis(), window = 5000;
    uint32_t key = mix(f + 10, 6, fc * 2654435761u); // sender + frame kind
    if (ftype == 0 && (sub == 10 || sub == 12)) {
        key = mix(f + 4, 6, mix(f + 16, 6, key)); // the app counts deauth floods: up to ten a second per pair
        window = 100;
    } else if (ftype == 0 && (sub == 13 || (sub == 8 && hasRemoteIdIe(f, n)))) {
        window = 1000; // drone Remote ID: a position a second
    } else if (ftype == 2) {
        if (!(wantFlags & CFG_DATA))
            return;
        key = mix(f + 4, 6, key); // a client talking to its router
    } else if (ftype != 0) {
        return;
    }
    if (repeat(seenWifi, key, now, window))
        return;
    uint8_t head[3] = {(uint8_t)pkt->rx_ctrl.channel, (uint8_t)(int8_t)pkt->rx_ctrl.rssi, 0};
    size_t cap = ftype == 2 ? DATA_CAP : WIFI_CAP;
    if (cap > (size_t)maxRecord - 6)
        cap = maxRecord - 6;
    if (n > cap) {
        n = cap;
        head[2] = 1;
    }
    if (push(REC_WIFI, head, 3, f, n))
        wifiSent++;
}

TickType_t dwellTicks()
{
    TickType_t t = pdMS_TO_TICKS(dwell10ms * 10u);
    return t ? t : 1;
}

uint16_t mask()
{
    uint16_t m = channelMask & 0x1fff;
    return m ? m : 0x1fff;
}

void hop(TimerHandle_t)
{
    uint16_t m = mask();
    uint8_t ch = channel;
    for (int i = 0; i < 13; i++) {
        ch = ch % 13 + 1;
        if (m & (1u << (ch - 1)))
            break;
    }
    if (ch != channel) {
        channel = ch;
        esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
    }
}

void stopWifi()
{
    if (hopTimer)
        xTimerStop(hopTimer, 0);
    esp_wifi_set_promiscuous(false);
    esp_wifi_stop();
    esp_wifi_deinit();
    wifiOn = false;
}

bool startWifi()
{
    auto fail = [](const char *step, esp_err_t e) {
        note("WiFi could not start at step %s: %s", step, esp_err_to_name(e));
        stopWifi();
        return false;
    };
    uint8_t first = 1;
    while (!(mask() & (1u << (first - 1))))
        first++;
    channel = first;
    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    cfg.nvs_enable = 0; // nothing of ours is stored
    wifi_promiscuous_filter_t filter = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA};
    esp_err_t e;
    if ((e = esp_wifi_init(&cfg)) != ESP_OK)
        return fail("init", e);
    if ((e = esp_wifi_set_storage(WIFI_STORAGE_RAM)) != ESP_OK)
        return fail("storage", e);
    if ((e = esp_wifi_set_mode(WIFI_MODE_NULL)) != ESP_OK)
        return fail("mode", e);
    if ((e = esp_wifi_start()) != ESP_OK)
        return fail("start", e);
    if ((e = esp_wifi_set_promiscuous_filter(&filter)) != ESP_OK)
        return fail("filter", e);
    if ((e = esp_wifi_set_promiscuous_rx_cb(&onWifiFrame)) != ESP_OK)
        return fail("callback", e);
    if ((e = esp_wifi_set_promiscuous(true)) != ESP_OK)
        return fail("listen", e);
    if ((e = esp_wifi_set_channel(first, WIFI_SECOND_CHAN_NONE)) != ESP_OK)
        return fail("channel", e);
    if (!hopTimer)
        hopTimer = xTimerCreate("rfsHop", dwellTicks(), pdTRUE, nullptr, hop);
    else
        xTimerChangePeriod(hopTimer, dwellTicks(), 0);
    if (!hopTimer || xTimerStart(hopTimer, 0) != pdPASS)
        note("WiFi channel hopping unavailable, staying on channel %d", first);
    note("WiFi listening: %d channels, %d ms each", __builtin_popcount(mask()), dwell10ms * 10);
    wifiOn = true;
    return true;
}

// ---- Bluetooth: passive scan, so the board never asks anyone for more.
class ScanCallbacks : public NimBLEAdvertisedDeviceCallbacks
{
    void onResult(NimBLEAdvertisedDevice *d) override
    {
        bleHeard++;
        NimBLEAddress address = d->getAddress();
        const uint8_t *addr = address.getNative(); // least significant byte first, as HCI sends it
        const uint8_t *p = d->getPayload();
        size_t n = d->getPayloadLength();
        uint32_t now = millis(), byAddr = mix(addr, 6);
        // At most four a second per device, and the same advert once every two seconds.
        if (repeat(seenBle, byAddr, now, 250) || repeat(seenBle, mix(p, n, byAddr), now, 2000))
            return;
        uint8_t head[9];
        head[0] = address.getType();
        memcpy(head + 1, addr, 6);
        head[7] = (uint8_t)(int8_t)d->getRSSI();
        head[8] = d->getAdvType();
        if (push(REC_BLE, head, sizeof head, p, n))
            bleSent++;
    }
} scanCallbacks;

bool startBle()
{
    NimBLEScan *scan = NimBLEDevice::getScan();
    scan->setAdvertisedDeviceCallbacks(&scanCallbacks, true);
    scan->setActiveScan(false);
    scan->setInterval(160); // listen half the time: the board also keeps its own link and the WiFi radio
    scan->setWindow(80);
    scan->setMaxResults(0); // keep nothing
    scan->setDuplicateFilter(false);
    lastBleTryMs = millis();
    if (scan->isScanning() || scan->start(0, nullptr, false)) {
        note("Bluetooth listening");
        return true;
    }
    note("Bluetooth scan could not start, retrying in 5 s");
    return false;
}

void stopBle()
{
    NimBLEScan *scan = NimBLEDevice::getScan();
    scan->stop();
    scan->clearResults();
    bleOn = false;
}

void sendStatus()
{
    Status st;
    st.uptimeS = millis() / 1000;
    st.wifiHeard = wifiHeard;
    st.wifiSent = wifiSent;
    st.bleHeard = bleHeard;
    st.bleSent = bleSent;
    st.dropped = dropped;
    st.freeHeapKb = esp_get_free_heap_size() / 1024;
    st.channel = channel;
    st.flags = (wifiOn ? ST_WIFI_ON : 0) | (bleOn ? ST_BLE_ON : 0) | (wifiBlocked ? ST_WIFI_BLOCKED : 0) |
               (radioType != NO_RADIO ? ST_LORA : 0);
    push(REC_STATUS, (const uint8_t *)&st, sizeof st, nullptr, 0);
    lastStatusMs = millis();
}

// Stops listening and forgets what was queued for the phone.
void stopAll()
{
    if (wifiOn)
        stopWifi();
    if (bleOn)
        stopBle();
    if (held)
        vRingbufferReturnItem(ring, held);
    held = nullptr;
    size_t n;
    while (void *p = ring ? xRingbufferReceive(ring, &n, 0) : nullptr)
        vRingbufferReturnItem(ring, p);
}

void apply(bool linked)
{
    bool active = linked && wantActive;
    uint8_t flags = wantFlags;
    // The WiFi radio cannot listen while Meshtastic uses it (network or Paxcounter).
    wifiBlocked = config.network.wifi_enabled || moduleConfig.paxcounter.enabled;
    bool wantWifi = active && (flags & CFG_WIFI) && !wifiBlocked;
    bool wantBle = active && (flags & CFG_BLE);
    if (wantWifi && !wifiOn)
        startWifi();
    else if (!wantWifi && wifiOn)
        stopWifi();
    else if (wifiOn && hopTimer)
        xTimerChangePeriod(hopTimer, dwellTicks(), 0);
    if (wantBle && !bleOn)
        bleOn = startBle();
    else if (!wantBle && bleOn)
        stopBle();
    if (active && (flags & CFG_WIFI) && wifiBlocked)
        note("WiFi relay off: this board's WiFi or Paxcounter is using the WiFi radio");
    if (linked)
        sendStatus();
}

// Packs whole records into notifications as large as the link allows.
void drain()
{
    static uint8_t out[512];
    for (int k = 0; k < 3; k++) {
        if (os_msys_num_free() < MIN_FREE_MBUFS)
            return; // the Bluetooth stack is still sending; try again next turn
        size_t used = 0, room = maxRecord;
        while (true) {
            if (!held && !(held = (uint8_t *)xRingbufferReceive(ring, &heldLen, 0)))
                break;
            if (used + heldLen > room) {
                if (used)
                    break;
                dropped++; // too big even alone: the link shrank after it was queued
            } else {
                memcpy(out + used, held, heldLen);
                used += heldLen;
            }
            vRingbufferReturnItem(ring, held);
            held = nullptr;
        }
        if (!used)
            return;
        framesChr->notify(out, used);
    }
}

// ---- GATT callbacks (NimBLE host task): record the wish, the main loop acts on it.
class InfoCallbacks : public NimBLECharacteristicCallbacks
{
    void onRead(NimBLECharacteristic *c) override
    {
        char text[160];
        snprintf(text, sizeof text, "rfs=%u;fw=%s;mesh=%s;env=%s;lora=%d;wifi=%d;", (unsigned)PROTOCOL, FW_VERSION, optstr(APP_VERSION_SHORT),
                 optstr(APP_ENV), radioType != NO_RADIO, !(config.network.wifi_enabled || moduleConfig.paxcounter.enabled));
        c->setValue((const uint8_t *)text, strlen(text));
    }
} infoCallbacks;

class ControlCallbacks : public NimBLECharacteristicCallbacks
{
    void onWrite(NimBLECharacteristic *c, ble_gap_conn_desc *desc) override
    {
        NimBLEAttValue v = c->getValue();
        const uint8_t *b = v.data();
        size_t n = v.length();
        if (n < 1)
            return;
        connHandle = desc->conn_handle;
        switch (b[0]) {
        case CMD_CONFIG:
            if (n >= 2)
                wantFlags = b[1];
            if (n >= 3)
                dwell10ms = b[2] < 5 ? 5 : (b[2] > 100 ? 100 : b[2]); // 50 ms to 1 s
            if (n >= 5)
                channelMask = (b[3] | (b[4] << 8)) & 0x1fff;
            wantActive = (wantFlags & (CFG_WIFI | CFG_BLE)) != 0;
            configDirty = true;
            break;
        case CMD_PAUSE:
            wantActive = false;
            configDirty = true;
            break;
        case CMD_STATUS:
            statusNow = true;
            break;
        }
    }
} controlCallbacks;

class FramesCallbacks : public NimBLECharacteristicCallbacks
{
    void onSubscribe(NimBLECharacteristic *, ble_gap_conn_desc *desc, uint16_t subValue) override
    {
        if (subValue)
            connHandle = desc->conn_handle;
        else {
            wantActive = false;
            configDirty = true;
        }
    }
} framesCallbacks;

} // namespace

RFSentinelModule::RFSentinelModule() : concurrency::OSThread("RFSentinel") {}

int32_t RFSentinelModule::runOnce()
{
    if (!ring && !(ring = xRingbufferCreate(RING_BYTES, RINGBUF_TYPE_NOSPLIT))) {
        LOG_ERROR("RFSentinel: no memory for the relay buffer, relay off");
        return disable();
    }
    bool linked = server && framesChr && server->getConnectedCount() > 0 && framesChr->getSubscribedCount() > 0;
    if (linked) {
        uint16_t c = connHandle, mtu = c == NO_CONN ? 0 : server->getPeerMTU(c);
        maxRecord = mtu > 23 ? (mtu - 3 > 512 ? 512 : mtu - 3) : 20;
    }
    if (!linked && linkedBefore) {
        stopAll(); // the phone left: stop listening, keep nothing
        wantActive = false;
        connHandle = NO_CONN;
        LOG_INFO("RFSentinel: phone left, relay paused");
    }
    if (linked && !linkedBefore && wantActive)
        configDirty = true; // the phone asked before it subscribed
    linkedBefore = linked;
    if (configDirty.exchange(false))
        apply(linked);
    if (!linked || !wantActive) {
        if (statusNow.exchange(false) && linked)
            sendStatus();
        if (linked)
            drain(); // notes and status
        return 250;
    }
    if (wantActive && (wantFlags & CFG_BLE) && !bleOn && millis() - lastBleTryMs > 5000)
        bleOn = startBle();
    if (statusNow.exchange(false) || millis() - lastStatusMs > 5000)
        sendStatus();
    drain();
    return wifiOn || bleOn ? 20 : 250;
}

void rfsentinelBleSetup(NimBLEServer *s)
{
    server = s;
    NimBLEDevice::setMTU(517); // whole beacons fit in one notification
    bool pin = config.bluetooth.mode != meshtastic_Config_BluetoothConfig_PairingMode_NO_PIN;
    // Same lock as Meshtastic's own service: with a PIN, only the bonded phone reads or steers the relay.
    uint32_t rd = NIMBLE_PROPERTY::READ | (pin ? NIMBLE_PROPERTY::READ_ENC | NIMBLE_PROPERTY::READ_AUTHEN : 0);
    uint32_t wr = NIMBLE_PROPERTY::WRITE | (pin ? NIMBLE_PROPERTY::WRITE_ENC | NIMBLE_PROPERTY::WRITE_AUTHEN : 0);
    NimBLEService *svc = s->createService(RFS_SERVICE_UUID);
    svc->createCharacteristic(RFS_INFO_UUID, rd)->setCallbacks(&infoCallbacks);
    svc->createCharacteristic(RFS_CONTROL_UUID, wr, 32)->setCallbacks(&controlCallbacks);
    framesChr = svc->createCharacteristic(RFS_FRAMES_UUID, NIMBLE_PROPERTY::NOTIFY | rd, 512);
    framesChr->setCallbacks(&framesCallbacks);
    svc->start();
    LOG_INFO("RFSentinel: relay service ready (firmware %s)", FW_VERSION);
}

void rfsentinelBleTeardown()
{
    stopAll();
    wantActive = false;
    framesChr = nullptr;
    server = nullptr;
}

#endif
