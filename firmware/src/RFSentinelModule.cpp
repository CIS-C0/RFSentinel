// RF Sentinel relay for Meshtastic on ESP32 boards. See RFSentinelModule.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RFSentinelModule.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "NodeDB.h"
#include "PowerFSM.h"
#include "RfsAlone.h"
#include "RfsLed.h"
#include "RfsNet.h"
#include "RfsWire.h"
#include "gps/RTC.h"
#include "concurrency/LockGuard.h"
#include "detect/LoRaRadioType.h"
#include "nimble/porting/nimble/include/os/os_mbuf.h"
#include "relay.h"
#include "sleep.h"
#include <NimBLEDevice.h>
#include <atomic>
#include <esp_heap_caps.h>
#include <stdarg.h>
#include <esp_system.h>
#include <esp_wifi.h>
#include <freertos/ringbuf.h>
#include <string.h>

using namespace rfs;

RFSentinelModule *rfSentinelModule;

namespace
{

constexpr size_t RING_BYTES = 16 * 1024; // about two seconds of a busy street
constexpr size_t RING_SMALL = 8 * 1024;  // on a board without PSRAM, where WiFi leaves about 20 KB for everything
constexpr size_t WIFI_ROOM = 12 * 1024;  // must be free once WiFi listens, or Meshtastic runs short
constexpr uint16_t WIFI_CAP = 500;       // longest 802.11 frame kept; longer ones are cut and flagged
constexpr uint16_t DATA_CAP = 32;        // data frames: the addresses are all the app needs
constexpr int MIN_FREE_MBUFS = 7;        // leave room for Meshtastic's own Bluetooth traffic
constexpr uint16_t NO_CONN = 0xffff;
constexpr uint32_t WIFI_RETRY_MS = 15000;
constexpr size_t INFO_MAX = 240;              // under the smallest record a link carries (244)
constexpr uint16_t MAX_FRAME = 512;           // largest record batch in one notification or USB frame
constexpr uint32_t SERIAL_KEEP_MS = 45000;   // the app repeats its config every 15 s over USB
constexpr uint32_t GONE_MS = 2 * 60000;      // no word for so long from an app that repeats its wishes: it was closed
constexpr uint32_t CARE_MS = 5000;           // how often [care] looks
constexpr uint32_t DEAF_MS = 5 * 60000;      // no frame on any channel for so long: the WiFi driver is started again
constexpr uint32_t SERIAL_BYTES_PER_MS = 8;  // 70 % of 115200 baud: a UART bridge blocks while it sends

// ---- Shared state. Writers: NimBLE host task (control), WiFi task (frames), main loop (the rest).
RingbufHandle_t ring;                        // whole records, ready to send
std::atomic<uint16_t> maxRecord{244};        // largest record the link carries (peer MTU - 3)
std::atomic<uint32_t> wifiHeard, wifiSent, bleHeard, bleSent, dropped;
std::atomic<uint8_t> channel{1};
std::atomic<uint16_t> connHandle{NO_CONN};

std::atomic<uint32_t> era;     // part of every key of the filters below: a new one, and everything is sent whole again
std::atomic<uint32_t> waiting; // bytes in the ring
std::atomic<uint32_t> beacons; // of networks on the channel listened to
std::atomic<uint8_t> nowFlags{CFG_WIFI | CFG_BLE | CFG_DATA}; // what applies now: the phone's wishes, or the board's own

// What the phone asked for; the main loop applies it.
std::atomic<bool> configDirty, wantActive, statusNow, infoNow;
// The relay was asked for on this subscription. A bonded phone's old subscription comes back by itself when any app on it
// connects (the Meshtastic app), and that alone must not stop the board from watching for itself.
std::atomic<bool> asked;
std::atomic<uint32_t> askedMs;             // its last command
std::atomic<bool> repeats;                 // it says so again every 15 s (app 2.55 and later)
std::atomic<uint8_t> wantFlags{CFG_WIFI | CFG_BLE | CFG_DATA};
std::atomic<uint8_t> dwell10ms{15};         // 150 ms, what every app sends: the board decides itself (STAY_MS)
std::atomic<uint16_t> channelMask{0x1fff}; // channels 1 to 13
std::atomic<uint32_t> phoneTime;           // its clock

// What runs now (main loop only).
bool wifiOn, bleOn, wifiBlocked, linkedBefore, begun;
bool restingNow; // power saving: listening is off for the rest of this minute
bool shut; // Meshtastic switched Bluetooth off, it restarts in seconds: start no radio again
uint8_t *held; // a record taken from the ring that did not fit the last notification
size_t heldLen;
NimBLEServer *server;
NimBLECharacteristic *framesChr;
uint32_t lastStatusMs, lastBleTryMs, lastWifiTryMs, hopMs;
Pace pace; // waitMs 0: the relay hasn't asked for its own
// USB: the app sends [0x94 0xc5 length u16 BE][command] on Meshtastic's serial console (StreamAPI hook);
// records go back framed the same way, between Meshtastic's own frames. Main loop only.
Stream *serialOut;
concurrency::Lock *serialLock;
uint32_t serialUntil, serialBudgetAt, serialBudget;

Seen seenWifi[512], seenBle[512]; // relay.h: one table per writer task, so no lock
Level wifiLevels[256], bleLevels[256];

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
    waiting += len;
    xRingbufferSendComplete(ring, p);
    return true;
}

void giveBack(void *item, size_t len)
{
    waiting -= len;
    vRingbufferReturnItem(ring, item);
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
void onWifiFrame(void *buf, wifi_promiscuous_pkt_type_t)
{
    const wifi_promiscuous_pkt_t *pkt = (const wifi_promiscuous_pkt_t *)buf;
    size_t n = pkt->rx_ctrl.sig_len;
    n = n > 4 ? n - 4 : 0; // sig_len counts the 4-byte checksum
    if (n > 1500)
        n = 1500; // the driver's buffers are 1600 bytes
    const uint8_t *f = pkt->payload;
    if (n < 24)
        return;
    wifiHeard++;
    uint8_t fc = f[0], ftype = (fc >> 2) & 3, sub = fc >> 4;
    uint8_t flags = nowFlags, ch = pkt->rx_ctrl.channel;
    bool levels = flags & CFG_LEVELS;
    uint32_t now = millis(), window = 5000;
    uint32_t key = mix(f + 10, 6, (fc * 2654435761u) ^ era); // sender + frame kind
    beacons += beaconOf(f, n, ch);
    if (ftype == 0 && (sub == 10 || sub == 12)) {
        levels = false; // often sent in someone else's name
        key = mix(f + 4, 6, mix(f + 16, 6, key)); // the app counts deauth floods: up to ten a second per pair
        window = 100;
    } else if (ftype == 0 && (sub == 13 || (sub == 8 && hasRemoteIdIe(f, n)))) {
        window = 1000; // drone Remote ID: a position a second
    } else if (ftype == 2) {
        if (!(flags & CFG_DATA))
            return;
        key = mix(f + 4, 6, key); // a client talking to its router
    } else if (ftype != 0) {
        return;
    } else {
        key = withName(key, f, n);
        if (levels && (sub == 8 || sub == 5))
            window = WHOLE_MS;
    }
    uint32_t who = mix(f + 10, 6, FNV ^ era);
    uint8_t rssi = (uint8_t)(int8_t)pkt->rx_ctrl.rssi;
    if (!whole(seenWifi, key, now, window, levels, waiting)) {
        if (levels && waiting <= CROWDED_BYTES && levelDue(wifiLevels, who, now)) {
            uint8_t level[8] = {ch, f[10], f[11], f[12], f[13], f[14], f[15], rssi};
            wifiSent += push(REC_WIFI_LEVEL, level, sizeof level, nullptr, 0);
        }
        return;
    }
    uint8_t head[3] = {ch, rssi, 0};
    size_t cap = ftype == 2 ? DATA_CAP : WIFI_CAP;
    if (cap > (size_t)maxRecord - 6)
        cap = maxRecord - 6;
    if (n > cap) {
        n = cap;
        head[2] = 1;
    }
    bool sent = push(REC_WIFI, head, 3, f, n);
    remember(seenWifi, key, now, window, sent);
    if (sent) {
        wifiSent++;
        if (tellsLevel(f))
            levelDue(wifiLevels, who, now);
    }
}

uint16_t mask()
{
    uint16_t m = channelMask & 0x1fff;
    return m ? m : 0x1fff;
}

constexpr uint8_t CHANNELS[] = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
HopPlan plan; // main loop only
uint32_t beaconsBefore;

uint32_t stay() { return stayMs(dwell10ms); }

// Milliseconds until the next change of channel, [most] at most: the main loop is back in time for it.
int32_t untilHop(int32_t most)
{
    int32_t left = (int32_t)(hopMs + stay() - millis());
    return !wifiOn || left > most ? most : left < 1 ? 1 : left;
}

// On the main loop, like every other WiFi call: a timer could change channel while the driver is being stopped.
void hop()
{
    uint32_t now = millis();
    if (!wifiOn || now - hopMs < stay())
        return;
    hopMs = now - hopMs < 2 * stay() ? hopMs + stay() : now; // a turn that came late doesn't make the next stay late too
    uint32_t heard = beacons;
    uint8_t ch = CHANNELS[planNext(&plan, CHANNELS, sizeof CHANNELS, mask(), channel - 1, heard - beaconsBefore, hopMs)];
    beaconsBefore = heard;
    if (ch != channel) {
        channel = ch;
        esp_wifi_set_channel(ch, WIFI_SECOND_CHAN_NONE);
    }
}

void stopWifi()
{
    esp_wifi_set_promiscuous(false);
    esp_wifi_stop();
    esp_wifi_deinit();
    wifiOn = false;
}

bool alone(bool linked);

bool startWifi()
{
    lastWifiTryMs = millis();
    auto fail = [](const char *step, esp_err_t e) {
        note("WiFi could not start at step %s: %s", step, esp_err_to_name(e));
        stopWifi();
        if (e == ESP_ERR_NO_MEM && alone(linkedBefore) && !rfsalone::wifiFits(false))
            lastWifiTryMs -= WIFI_RETRY_MS; // the setup takes less now: again at once
        return false;
    };
    uint8_t first = 1;
    while (!(mask() & (1u << (first - 1))))
        first++;
    channel = first;
    wifi_promiscuous_filter_t filter = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA};
    esp_err_t e;
    // On its own beside a broker there is as little room as for a visit: with full buffers it sent, but never listened again.
    if ((e = rfsnet::startDriver(alone(linkedBefore))) != ESP_OK)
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
    if (alone(linkedBefore)) {
        bool fits = heap_caps_get_free_size(MALLOC_CAP_INTERNAL) >= WIFI_ROOM || heap_caps_get_free_size(MALLOC_CAP_SPIRAM);
        if (!fits)
            return fail("memory", ESP_ERR_NO_MEM);
        rfsalone::wifiFits(true);
    }
    hopMs = millis();
    beaconsBefore = beacons;
    planStart(&plan, CHANNELS, sizeof CHANNELS, hopMs);
    note("WiFi listening: %d channels, %u ms each", __builtin_popcount(mask()), (unsigned)stay());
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
        bool levels = nowFlags & CFG_LEVELS;
        uint32_t now = millis(), byAddr = mix(addr, 6, FNV ^ era), advert = mix(p, n, byAddr);
        uint32_t window = levels ? WHOLE_MS : 2000;
        uint8_t head[9];
        head[0] = address.getType();
        memcpy(head + 1, addr, 6);
        head[7] = (uint8_t)(int8_t)d->getRSSI();
        // At most four a second per device, and the same advert once in [window].
        if (seen(seenBle, byAddr, now, 250) || !whole(seenBle, advert, now, window, levels, waiting)) {
            if (levels && waiting <= CROWDED_BYTES && levelDue(bleLevels, byAddr, now))
                bleSent += push(REC_BLE_LEVEL, head, 8, nullptr, 0);
            return;
        }
        head[8] = d->getAdvType();
        bool sent = push(REC_BLE, head, sizeof head, p, n);
        remember(seenBle, byAddr, now, 250, sent);
        remember(seenBle, advert, now, window, sent);
        if (sent) {
            bleSent++;
            levelDue(bleLevels, byAddr, now);
        }
    }
} scanCallbacks;

bool startBle()
{
    if (shut)
        return false;
    NimBLEScan *scan = NimBLEDevice::getScan();
    scan->setAdvertisedDeviceCallbacks(&scanCallbacks, true);
    scan->setActiveScan(false);
    scan->setInterval(SCAN_INTERVAL);
    scan->setWindow(SCAN_WINDOW);
    scan->setMaxResults(0); // keep nothing
    scan->setDuplicateFilter(false);
    lastBleTryMs = millis();
    if (scan->isScanning() || scan->start(0, nullptr, true)) {
        note("Bluetooth listening");
        return true;
    }
    note("Bluetooth scan could not start, retrying in 5 s");
    return false;
}

void stopBle()
{
    // Not NimBLEScan::stop() or clearResults(): they free the advert the Bluetooth task may be handing to onResult.
    // Nothing piles up without them: with setMaxResults(0) each advert is freed after its callback.
    ble_gap_disc_cancel();
    bleOn = false;
}

bool noPin() { return config.bluetooth.mode == meshtastic_Config_BluetoothConfig_PairingMode_NO_PIN; }

// [open]: it goes over a Bluetooth link without a PIN, where the app must not send the WiFi password.
size_t infoText(char *text, size_t cap, bool open)
{
    snprintf(text, cap, "rfs=%u;fw=%s;mesh=%s;env=%s;lora=%d;wifi=%d;reset=%d;alone=%x;", (unsigned)PROTOCOL, FW_VERSION,
             optstr(APP_VERSION_SHORT), optstr(APP_ENV), radioType != NO_RADIO,
             !(config.network.wifi_enabled || moduleConfig.paxcounter.enabled), (int)esp_reset_reason(),
             (unsigned)rfsalone::setupHash());
    size_t n = strlen(text);
    n += rfsalone::state(text + n, cap - n);
    if (!open && n < cap)
        n += rfsnet::info(text + n, cap - n, config.network.wifi_enabled || moduleConfig.paxcounter.enabled);
    return n < cap ? n : cap - 1;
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
               (radioType != NO_RADIO ? ST_LORA : 0) | (rfsalone::on() ? ST_ALONE : 0);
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
        giveBack(held, heldLen);
    held = nullptr;
    size_t n;
    while (void *p = ring ? xRingbufferReceive(ring, &n, 0) : nullptr)
        giveBack(p, n);
    era += NEXT_ERA; // the next phone gets everything again
}

} // namespace

// ESP-IDF, built without the means to change it, gives its "ipc0" and "ipc1" tasks 1 KB of stack. Flash writes on one core
// hold the other one there, and interrupts pile up on it: seen to run over in the emulator, which restarts the board.
#ifdef CONFIG_ESP_IPC_TASK_STACK_SIZE
extern "C" BaseType_t __real_xTaskCreatePinnedToCore(TaskFunction_t f, const char *name, uint32_t stack, void *arg, UBaseType_t prio,
                                                     TaskHandle_t *task, BaseType_t core);
extern "C" __attribute__((used)) BaseType_t __wrap_xTaskCreatePinnedToCore(TaskFunction_t f, const char *name, uint32_t stack, void *arg,
                                                                           UBaseType_t prio, TaskHandle_t *task, BaseType_t core)
{
    bool ipc = name && !strncmp(name, "ipc", 3);
    return __real_xTaskCreatePinnedToCore(f, name, ipc ? std::max<uint32_t>(stack, 1536) : stack, arg, prio, task, core);
}
#endif

namespace
{
// While the board listens or sends, now and then: what Meshtastic or a driver would otherwise stop without a word.
void care(bool working)
{
    static uint32_t lastMs, heardMs, heard;
    static bool fast;
    uint32_t now = millis();
    if (working == fast && now - lastMs < CARE_MS)
        return;
    lastMs = now;
    // Meshtastic keeps the processor at 80 MHz, where by its own note WiFi is unstable. Its sounds set it back to that.
#ifndef CONFIG_IDF_TARGET_ESP32 // the first ESP32 never leaves 240 (build.py): changing it stops its radios
    if (working ? getCpuFrequencyMhz() < 240 : fast)
        setCPUFast(working);
#endif
    fast = working;
    if (!working)
        return;
    // With power saving or as a router it sleeps 11 minutes after the phone's last word, both radios with it.
#if !MESHTASTIC_EXCLUDE_POWER_FSM
    auto up = [] {
        const State *s = powerFSM.getState();
        return s == &stateON || s == &statePOWER || s == &stateSERIAL || s == &stateDARK;
    };
    if (!up()) // asleep already, awake for a moment: a router's other way up is a button
        powerFSM.trigger(EVENT_WAKE_TIMER);
    if (!up())
        powerFSM.trigger(EVENT_INPUT);
#endif
    powerFSM.trigger(EVENT_CONTACT_FROM_PHONE);
    if (bleOn && !NimBLEDevice::getScan()->isScanning()) {
        note("Bluetooth listening had stopped, started again");
        bleOn = false; // [runOnce] starts it
    }
    if (!wifiOn || heard != wifiHeard) {
        heard = wifiHeard;
        heardMs = now;
    } else if (now - heardMs >= DEAF_MS) {
        note("WiFi heard nothing for 5 minutes, started again");
        stopWifi();
        lastWifiTryMs = now - WIFI_RETRY_MS - 1;
        heardMs = now;
    }
}

// With no phone linked and "works without the phone" on, the board listens for itself (RfsAlone).
bool alone(bool linked) { return !linked && !shut && rfsalone::on(); }

void apply(bool linked)
{
    bool active = (linked && wantActive) || (alone(linked) && !restingNow);
    uint8_t flags = alone(linked) ? CFG_WIFI | CFG_BLE | CFG_DATA : (uint8_t)wantFlags;
    nowFlags = flags;
    // The WiFi radio cannot listen while Meshtastic uses it (network or Paxcounter).
    wifiBlocked = config.network.wifi_enabled || moduleConfig.paxcounter.enabled;
    bool wantWifi = active && (flags & CFG_WIFI) && !wifiBlocked && !rfsnet::busy();
    bool wantBle = active && (flags & CFG_BLE);
    if (wantWifi && !wifiOn)
        startWifi();
    else if (!wantWifi && wifiOn)
        stopWifi();
    if (wantBle && !bleOn)
        bleOn = startBle();
    else if (!wantBle && bleOn)
        stopBle();
    if (active && (flags & CFG_WIFI) && wifiBlocked)
        note("WiFi relay off: this board's WiFi or Paxcounter is using the WiFi radio");
    if (linked)
        sendStatus();
}

// Bytes the USB link takes now without stalling the main loop: 0 while the host isn't reading.
size_t serialRoom()
{
    if (serialOut->availableForWrite() <= 0)
        return 0;
    uint32_t now = millis();
    serialBudget += (now - serialBudgetAt) * SERIAL_BYTES_PER_MS;
    serialBudgetAt = now;
    if (serialBudget > 4 + MAX_FRAME)
        serialBudget = 4 + MAX_FRAME;
    return serialBudget > 4 ? serialBudget - 4 : 0;
}

void serialSend(uint8_t *frame, size_t used)
{
    frame[0] = 0x94;
    frame[1] = 0xc5;
    frame[2] = used >> 8;
    frame[3] = used & 0xff;
    {
        concurrency::LockGuard guard(serialLock); // not inside a Meshtastic frame
        serialOut->write(frame, 4 + used);
    }
    serialBudget = serialBudget > 4 + used ? serialBudget - 4 - used : 0;
}

// Meshtastic slows the link to 30-50 ms once its own app has its config: the relay sharing that link would then
// trickle. While the relay runs it keeps the pace of relay.h; when it stops, Meshtastic's slow one comes back.
void keepLinkFast(bool relaying)
{
    uint16_t c = connHandle;
    uint32_t now = millis();
    if (c == NO_CONN || !(relaying ? paceDue(&pace, now) : pace.waitMs != 0))
        return;
    ble_gap_conn_desc d;
    if (ble_gap_conn_find(c, &d) != 0)
        return;
    if (relaying) {
        if (paceAsk(&pace, d.conn_itvl, d.conn_latency, now))
            server->updateConnParams(c, PACE_MIN, PACE_MAX, LINK_SKIPS, PACE_TIMEOUT);
    } else {
        server->updateConnParams(c, 24, 40, 2, 600);
        pace = {};
    }
}

// Packs whole records into notifications / USB frames as large as the links allow.
void drain(bool ble, bool usb)
{
    static uint8_t frame[4 + MAX_FRAME];
    uint8_t *out = frame + 4;
    for (int k = 0; k < 3; k++) {
        if (ble && os_msys_num_free() < MIN_FREE_MBUFS)
            return; // the Bluetooth stack is still sending; try again next turn
        size_t used = 0, room = maxRecord;
        if (usb) {
            size_t r = serialRoom();
            if (r < room)
                room = r;
        }
        while (true) {
            if (!held && !(held = (uint8_t *)xRingbufferReceive(ring, &heldLen, 0)))
                break;
            if (heldLen > maxRecord) {
                dropped++; // too big for the link: it shrank after the record was queued
            } else if (used + heldLen > room) {
                break; // next turn
            } else {
                memcpy(out + used, held, heldLen);
                used += heldLen;
            }
            giveBack(held, heldLen);
            held = nullptr;
        }
        if (!used)
            return;
        if (ble)
            framesChr->notify(out, used);
        if (usb)
            serialSend(frame, used);
    }
}

// A command from the app, over Bluetooth (NimBLE host task) or USB (main loop): record the wish, the main loop acts on it.
void command(const uint8_t *b, size_t n, bool usb)
{
    if (n < 1)
        return;
    switch (b[0]) {
    case CMD_CONFIG:
        if (n >= 2)
            wantFlags = b[1];
        if (n >= 2 && (b[1] & CFG_FRESH))
            era += NEXT_ERA;
        if (n >= 3)
            dwell10ms = b[2] < 5 ? 5 : (b[2] > 100 ? 100 : b[2]); // 50 ms to 1 s
        if (n >= 5)
            channelMask = (b[3] | (b[4] << 8)) & 0x1fff;
        if (n >= 9) // the phone's clock, for the times in what goes over LoRa
            phoneTime = b[5] | (b[6] << 8) | (b[7] << 16) | ((uint32_t)b[8] << 24);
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
    case CMD_INFO:
        infoNow = true;
        break;
    case CMD_ALONE:
        rfsalone::chunk(b + 1, n - 1);
        break;
    case CMD_FLASH:
        rfsled::flash();
        break;
    case CMD_CONTROL:
        if (n >= 2 && rfsalone::wish(b[1]))
            infoNow = true;
        break;
    case CMD_NET:
        if (usb || !noPin())
            rfsnet::setup(b + 1, n - 1);
        break;
    case CMD_LOOK:
        if (usb || !noPin())
            rfsnet::look();
        break;
    }
}

// ---- GATT callbacks (NimBLE host task): record the wish, the main loop acts on it.
class InfoCallbacks : public NimBLECharacteristicCallbacks
{
    void onRead(NimBLECharacteristic *c) override
    {
        char text[INFO_MAX];
        c->setValue((const uint8_t *)text, infoText(text, sizeof text, noPin()));
    }
} infoCallbacks;

class ControlCallbacks : public NimBLECharacteristicCallbacks
{
    void onWrite(NimBLECharacteristic *c, ble_gap_conn_desc *desc) override
    {
        NimBLEAttValue v = c->getValue();
        if (v.length() < 1)
            return;
        connHandle = desc->conn_handle;
        uint32_t now = millis(), ago = now - askedMs;
        repeats = asked && (repeats || (ago > 10000 && ago < 30000));
        askedMs = now;
        asked = true;
        command(v.data(), v.length(), false);
    }
} controlCallbacks;

class FramesCallbacks : public NimBLECharacteristicCallbacks
{
    void onSubscribe(NimBLECharacteristic *, ble_gap_conn_desc *desc, uint16_t subValue) override
    {
        if (asked && connHandle != desc->conn_handle)
            return; // another app: the phone at work stays linked
        asked = false;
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
    if (!ring && !(ring = xRingbufferCreate(heap_caps_get_free_size(MALLOC_CAP_SPIRAM) ? RING_BYTES : RING_SMALL, RINGBUF_TYPE_NOSPLIT))) {
        LOG_ERROR("RFSentinel: no memory for the relay buffer, relay off");
        return disable();
    }
    // The Meshtastic app on the same phone keeps the link up when this one is closed, and nobody unsubscribes.
    uint32_t last = askedMs; // before millis(): a command meanwhile makes it no older
    if (asked && repeats && millis() - last > GONE_MS) {
        asked = repeats = false;
        wantActive = false;
        configDirty = true;
        note("the app stopped answering on a link that stays up: on its own again");
    }
    bool ble = server && framesChr && server->getConnectedCount() > 0 && framesChr->getSubscribedCount() > 0 && asked;
    bool usb = serialOut && (int32_t)(serialUntil - millis()) > 0;
    if (!usb)
        serialOut = nullptr; // for good: after 24 days the counter would say "linked" again
    bool linked = ble || usb;
    if (!begun) {
        begun = true;
        rfsalone::begin();
        rfsnet::begin();
        configDirty = true; // starts listening on its own when the setup says so
    }
    uint32_t unix = phoneTime.exchange(0);
    if (unix) {
        rfsalone::clock(unix);
        if (!getValidTime(RTCQualityFromNet)) {
            struct timeval tv = {(time_t)unix, 0};
            perhapsSetRTC(RTCQualityFromNet, &tv);
        }
    }
    bool answerInfo = infoNow.exchange(false); // before the loop below, so the answer shows what the command changed
    if (rfsalone::loop(linked))
        configDirty = true;
    if (rfsnet::loop(alone(linked), !shut, !config.network.wifi_enabled && !moduleConfig.paxcounter.enabled, [] {
            if (wifiOn)
                stopWifi();
        }))
        configDirty = true; // the radio is back: listen again
    bool rest = alone(linked) && rfsalone::resting();
    if (rest != restingNow) {
        restingNow = rest;
        configDirty = true;
    }
    if (ble) {
        uint16_t c = connHandle, mtu = c == NO_CONN ? 0 : server->getPeerMTU(c);
        maxRecord = mtu > 23 ? (mtu - 3 > MAX_FRAME ? MAX_FRAME : mtu - 3) : 20;
    } else {
        maxRecord = MAX_FRAME; // USB, or the board's own matching
    }
    const char *link = linked ? rfsnet::answer() : nullptr;
    if ((answerInfo || link) && linked) {
        char text[INFO_MAX];
        push(REC_INFO, (const uint8_t *)text, infoText(text, sizeof text, ble && noPin()), nullptr, 0);
    }
    if (link) {
        size_t n = strlen(link), piece = maxRecord > 205 ? 200 : maxRecord - 5;
        uint8_t part[2] = {0, (uint8_t)(n ? (n + piece - 1) / piece : 1)};
        for (; part[0] < part[1]; part[0]++) {
            size_t now = n < piece ? n : piece;
            push(REC_LINK, part, 2, (const uint8_t *)link, now);
            link += now;
            n -= now;
        }
    }
    if (!linked && linkedBefore) {
        stopAll(); // the phone left: stop listening, keep nothing
        wantActive = false;
        connHandle = NO_CONN;
        pace = {};
        configDirty = true; // works without the phone: listens again for itself
        LOG_INFO("RFSentinel: phone left, relay paused");
    }
    if (linked && !linkedBefore) {
        configDirty = true; // the phone asked before it subscribed, or the board was listening for itself
        note("last start: %s, %u s ago, lowest free memory %u KB", resetText(esp_reset_reason()), (unsigned)(millis() / 1000),
             (unsigned)(heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL) / 1024));
        if (rfsnet::restarted()[0])
            note("the board restarted itself, its WiFi sends failed: %s", rfsnet::restarted());
        note("memory now: %u KB free, largest piece %u KB, extra memory %u KB", (unsigned)(heap_caps_get_free_size(MALLOC_CAP_INTERNAL) / 1024),
             (unsigned)(heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL) / 1024), (unsigned)(heap_caps_get_free_size(MALLOC_CAP_SPIRAM) / 1024));
        char line[92];
        for (int i = 0; rfsnet::history(i, line, sizeof line); i++)
            note("%s", line);
    }
    linkedBefore = linked;
    if (configDirty.exchange(false))
        apply(linked);
    hop();
    bool listen = (alone(linked) && !restingNow) || (linked && wantActive);
    care(listen || alone(linked) || rfsnet::busy());
    if (listen && !wifiOn && !wifiBlocked && !rfsnet::busy() && (alone(linked) || (wantFlags & CFG_WIFI)) && millis() - lastWifiTryMs > WIFI_RETRY_MS)
        startWifi();
    if (alone(linked)) {
        if (!restingNow && !bleOn && millis() - lastBleTryMs > 5000)
            bleOn = startBle();
        size_t n;
        while (void *p = xRingbufferReceive(ring, &n, 0)) {
            rfsalone::record((const uint8_t *)p, n);
            giveBack(p, n);
        }
        return untilHop(50);
    }
    if (ble)
        keepLinkFast(wantActive);
    if (!linked || !wantActive) {
        if (statusNow.exchange(false) && linked)
            sendStatus();
        if (linked)
            drain(ble, usb); // notes, status, details
        return usb ? 50 : 250;
    }
    if (wantActive && (wantFlags & CFG_BLE) && !bleOn && millis() - lastBleTryMs > 5000)
        bleOn = startBle();
    if (statusNow.exchange(false) || millis() - lastStatusMs > 1000) // once a second: the app shows a live rate
        sendStatus();
    drain(ble, usb);
    return wifiOn || bleOn ? untilHop(10) : 250;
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
    svc->createCharacteristic(RFS_CONTROL_UUID, wr, 512)->setCallbacks(&controlCallbacks);
    framesChr = svc->createCharacteristic(RFS_FRAMES_UUID, NIMBLE_PROPERTY::NOTIFY | rd, 512);
    framesChr->setCallbacks(&framesCallbacks);
    svc->start();
    LOG_INFO("RFSentinel: relay service ready (firmware %s)", FW_VERSION);
}

void rfsentinelSerialIn(Stream *s, concurrency::Lock *lock, const uint8_t *b, size_t n)
{
    if (!s || !lock)
        return;
    if (serialOut != s) {
        serialOut = s;
        serialBudget = 0;
        serialBudgetAt = millis();
    }
    serialLock = lock;
    serialUntil = millis() + SERIAL_KEEP_MS;
    command(b, n, true);
}

void rfsentinelBleTeardown()
{
    stopAll();
    shut = true;
    wantActive = false;
    framesChr = nullptr;
    server = nullptr;
}

#endif
