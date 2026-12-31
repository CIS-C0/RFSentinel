// RFS-32 Relay for ESP32-C5 and ESP32-S3 boards (no Meshtastic): the WiFi (2.4 GHz, and 5 GHz on the C5) and Bluetooth the board hears,
// sent to the RF Sentinel app over Bluetooth or USB. Same service, records and USB framing as the Meshtastic module
// (../src): over USB, on the board's USB-serial bridge (UART0) or its own USB port (USB Serial/JTAG).
// SPDX-License-Identifier: GPL-3.0-only
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>

#include "driver/gpio.h"
#include "driver/rmt_tx.h"
#include "driver/uart.h"
#include "driver/uart_vfs.h"
#include "driver/usb_serial_jtag.h"
#include "esp_attr.h"
#include "esp_event.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_mac.h"
#include "esp_system.h"
#include "esp_task_wdt.h"
#include "esp_timer.h"
#include "esp_wifi.h"
#include "freertos/FreeRTOS.h"
#include "freertos/ringbuf.h"
#include "freertos/task.h"
#include "host/ble_hs.h"
#include "host/util/util.h"
#include "nimble/nimble_port.h"
#include "soc/soc_caps.h"
#ifndef SOC_WIFI_SUPPORT_5G
#define SOC_WIFI_SUPPORT_5G 0 // ESP32-S3: 2.4 GHz only
#endif
#include "nimble/nimble_port_freertos.h"
#include "nvs_flash.h"
#include "os/os_mbuf.h"
#include "services/gap/ble_svc_gap.h"
#include "services/gatt/ble_svc_gatt.h"

#include "RfsWire.h"
#include "relay.h"
#ifdef RFS_BOARD_DIV
#include "div.h"
#define RFS_ENV "esp32div"
#else
#define RFS_ENV CONFIG_IDF_TARGET
#endif

void ble_store_config_init(void);

static const char *TAG = "rfs";

#define RING_BYTES (16 * 1024) // about two seconds of a busy street
#define WIFI_CAP 500           // longest 802.11 frame kept; longer ones are cut and flagged
#define DATA_CAP 32            // data frames: the addresses are all the app needs
#define MIN_FREE_MBUFS 4       // leave the stack room for its own replies
#define NO_CONN 0xffff
#define PASSKEY 123456 // the board has no screen: a fixed PIN, like Meshtastic's default on screenless boards
#define MAX_FRAME 512          // largest record batch in one notification or USB frame
#define SERIAL_KEEP_MS 45000   // the app repeats its config every 15 s over USB
#define USB_STUCK_MS 5000      // the host took nothing for this long: it is gone
#define STRANGER_MS 60000      // time to enter the PIN; the board serves one phone at a time
#define PORT_UART 1            // USB-serial bridge chip on UART0
#define PORT_USJ 2             // the C5's own USB port

// 2.4 GHz, then 5 GHz. Channels the driver refuses are dropped at the first start.
static const uint8_t ALL_CHANNELS[] = {1,   2,   3,   4,   5,   6,   7,   8,   9,   10,  11,  12,  13,  36,
                                       40,  44,  48,  52,  56,  60,  64,  100, 104, 108, 112, 116, 120, 124,
                                       128, 132, 136, 140, 144, 149, 153, 157, 161, 165, 169, 173, 177};

// ---- Shared state. Writers: NimBLE host task (link, control, adverts), WiFi task (frames), main task (the rest).
static RingbufHandle_t ring;
static atomic_uint maxRecord = 20;
static atomic_uint bleMax = 20; // peer MTU - 3
static atomic_uint wifiHeard, wifiSent, bleHeard, bleSent, dropped;
static atomic_uchar channel = 1;
static atomic_uint connHandle = NO_CONN;
static atomic_bool subscribed, secure;
static atomic_bool configDirty, wantActive, statusNow, infoNow;
static atomic_uchar serialPort; // where the last USB command came from: PORT_UART, PORT_USJ or 0
static atomic_uint serialUntil;
static atomic_uchar wantFlags = CFG_WIFI | CFG_BLE | CFG_DATA;
static atomic_uint era;     // part of every key of the filters below: a new one, and everything is sent whole again
static atomic_uint waiting; // bytes in the ring
static atomic_uint beacons; // of networks on the channel listened to
static atomic_uchar dwell10ms = 15;      // 150 ms, what every app sends: the board decides itself (STAY_MS)
static atomic_uint channelMask = 0x1fff; // 2.4 GHz channels 1 to 13; 5 GHz always on

// Main task only.
static bool wifiReady, wifiOn, bleOn, linkedBefore, usbBefore;
static uint8_t usable[sizeof ALL_CHANNELS], usableCount, hopAt;
static uint8_t *held; // a record taken from the ring that did not fit the last notification
static size_t heldLen;
static size_t owed; // bytes of the last USB frame the host has not taken yet
static uint32_t owedMs, hopMs, lastStatusMs, lastBleTryMs, lastWifiTryMs, lastAdvMs;
static Quiet quietWifi, quietBle;
static HopPlan plan;
static uint32_t beaconsBefore;
static Pace pace;
#ifdef RFS_BOARD_DIV
static bool subOk, subToldLinked; // the CC1101 answered; its absence reported on this link
#endif
static atomic_bool v2xOn; // the radio is on 5.9 GHz now, not on WiFi
static uint32_t v2xMs;    // since when it is on one or the other
static atomic_uint connectedMs;
static uint8_t ownAddrType;
static uint16_t infoHandle, controlHandle, framesHandle;
static char deviceName[20];

static uint32_t millis(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

static Seen seenWifi[512], seenBle[512]; // one table per writer task, so no lock
static Level wifiLevels[256], bleLevels[256];

static bool push(uint8_t type, const uint8_t *head, size_t headLen, const uint8_t *body, size_t bodyLen)
{
    size_t len = 3 + headLen + bodyLen;
    uint8_t *p = NULL;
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

static void giveBack(void *item, size_t len)
{
    waiting -= len;
    vRingbufferReturnItem(ring, item);
}

// A line for the app's hardware log and the serial log. Never addresses, names or places.
static void note(const char *fmt, ...)
{
    char text[96];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(text, sizeof text, fmt, ap);
    va_end(ap);
    ESP_LOGI(TAG, "%s", text);
    push(REC_NOTE, (const uint8_t *)text, strlen(text), NULL, 0);
}

// ---- WiFi. The callback runs in the WiFi driver task: filter, copy, return.
static void onWifiFrame(void *buf, wifi_promiscuous_pkt_type_t kind)
{
    const wifi_promiscuous_pkt_t *pkt = (const wifi_promiscuous_pkt_t *)buf;
    size_t n = pkt->rx_ctrl.sig_len;
    n = n > 4 ? n - 4 : 0; // sig_len counts the 4-byte checksum
#if CONFIG_SOC_WIFI_HE_SUPPORT
    if (pkt->rx_ctrl.dump_len && pkt->rx_ctrl.dump_len < n)
        n = pkt->rx_ctrl.dump_len; // what the buffer really holds
#endif
    if (n > 1500)
        n = 1500; // the driver's buffers are 1600 bytes
    const uint8_t *f = pkt->payload;
    if (n < 24)
        return;
    wifiHeard++;
    uint8_t fc = f[0], ftype = (fc >> 2) & 3, sub = fc >> 4;
    uint8_t flags = wantFlags, ch = channel;
    bool levels = flags & CFG_LEVELS;
    uint32_t now = millis(), window = 5000;
    uint32_t key = mix(f + 10, 6, (fc * 2654435761u) ^ era); // sender + frame kind
    bool v2x = v2xOn;
    if (v2x) {
        levels = false;
        if (pkt->rx_ctrl.rx_state || !isV2x(f, n))
            return;
        key ^= n * 2654435761u; // the length tells a warning from a position, and one with the vehicle's role from one without
        window = 400;
    } else if (ftype == 0 && (sub == 10 || sub == 12)) {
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
    beacons += !v2x && beaconOf(f, n, ch);
    uint32_t who = mix(f + 10, 6, FNV ^ era);
    uint8_t rssi = (uint8_t)(int8_t)pkt->rx_ctrl.rssi;
    if (!whole(seenWifi, key, now, window, levels, waiting)) {
        if (levels && waiting <= CROWDED_BYTES && levelDue(wifiLevels, who, now)) {
            uint8_t level[8] = {ch, f[10], f[11], f[12], f[13], f[14], f[15], rssi};
            wifiSent += push(REC_WIFI_LEVEL, level, sizeof level, NULL, 0);
        }
        return;
    }
    uint8_t head[3] = {v2x ? V2X_CHANNEL : ch, rssi, 0};
    size_t cap = ftype == 2 && !v2x ? DATA_CAP : WIFI_CAP;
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
        if (!v2x && tellsLevel(f))
            levelDue(wifiLevels, who, now);
    }
}

static uint32_t mask(void)
{
    uint32_t m = channelMask & 0x1fff;
    return m ? m : 0x1fff;
}

static bool wanted(uint8_t ch) { return ch > 13 || (mask() & (1u << (ch - 1))); }

// On the main task, like every other WiFi call: a timer could change channel while the radio is being stopped.
static void hop(void)
{
    uint32_t now = millis(), stay = stayMs(dwell10ms), heard = beacons;
    if (!wifiOn || v2xOn || now - hopMs < stay)
        return;
    hopMs = now - hopMs < 2 * stay ? hopMs + stay : now; // a turn that came late doesn't make the next stay late too
    hopAt = planNext(&plan, usable, usableCount, mask(), hopAt, heard - beaconsBefore, hopMs);
    beaconsBefore = heard;
    if (usable[hopAt] != channel && esp_wifi_set_channel(usable[hopAt], WIFI_SECOND_CHAN_NONE) == ESP_OK)
        channel = usable[hopAt];
}

#if SOC_WIFI_SUPPORT_5G
// In ESP-IDF's radio library, not in its headers. How to receive 802.11p with them comes from V2X2MAP
// (github.com/pit711/V2X2MAP, MIT, after opentrafficmap/its-g5-receiver-firmware). Receive only, like all of this firmware.
void phy_11p_set(int on, int);
void phy_change_channel(int mhz, int, int, int);
#endif

static void stopWifi(void)
{
    esp_wifi_set_promiscuous(false);
#if SOC_WIFI_SUPPORT_5G
    if (v2xOn)
        phy_11p_set(0, 0);
    v2xOn = false;
#endif
    esp_wifi_stop();
    esp_wifi_deinit();
    wifiOn = false;
}

static bool failWifi(const char *step, esp_err_t e)
{
    note("WiFi could not start at step %s: %s", step, esp_err_to_name(e));
    stopWifi();
    return false;
}

static bool startWifi(void)
{
    lastWifiTryMs = millis();
    wifi_init_config_t cfg = WIFI_INIT_CONFIG_DEFAULT();
    cfg.nvs_enable = 0; // nothing of ours is stored
    wifi_promiscuous_filter_t filter = {.filter_mask = WIFI_PROMIS_FILTER_MASK_MGMT | WIFI_PROMIS_FILTER_MASK_DATA};
    esp_err_t e;
    if ((e = esp_wifi_init(&cfg)) != ESP_OK)
        return failWifi("init", e);
    if ((e = esp_wifi_set_storage(WIFI_STORAGE_RAM)) != ESP_OK)
        return failWifi("storage", e);
    if ((e = esp_wifi_set_mode(WIFI_MODE_NULL)) != ESP_OK)
        return failWifi("mode", e);
    // Listening only: the board never sends on WiFi. "01" is the driver's region-free setting.
    wifi_country_t country = {.cc = "01", .schan = 1, .nchan = 13, .policy = WIFI_COUNTRY_POLICY_MANUAL};
    if ((e = esp_wifi_set_country(&country)) != ESP_OK)
        note("WiFi channels 12 and 13 unavailable: %s", esp_err_to_name(e));
    if ((e = esp_wifi_start()) != ESP_OK)
        return failWifi("start", e);
#if SOC_WIFI_SUPPORT_5G
    if ((e = esp_wifi_set_band_mode(WIFI_BAND_MODE_AUTO)) != ESP_OK)
        note("WiFi 5 GHz unavailable: %s", esp_err_to_name(e));
#endif
    if ((e = esp_wifi_set_promiscuous_filter(&filter)) != ESP_OK)
        return failWifi("filter", e);
    if ((e = esp_wifi_set_promiscuous_rx_cb(&onWifiFrame)) != ESP_OK)
        return failWifi("callback", e);
    if ((e = esp_wifi_set_promiscuous(true)) != ESP_OK)
        return failWifi("listen", e);
    if (!wifiReady) { // first start: keep the channels the driver accepts
        int g5 = 0;
        for (size_t i = 0; i < sizeof ALL_CHANNELS; i++)
            if (esp_wifi_set_channel(ALL_CHANNELS[i], WIFI_SECOND_CHAN_NONE) == ESP_OK) {
                usable[usableCount++] = ALL_CHANNELS[i];
                g5 += ALL_CHANNELS[i] > 14;
            }
        if (!usableCount)
            return failWifi("channels", ESP_ERR_NOT_SUPPORTED);
        note("WiFi channels: %d at 2.4 GHz, %d at 5 GHz", usableCount - g5, g5);
        wifiReady = true;
    }
    if (!v2xMs) // a turn on 5.9 GHz resumes where it left, or the last channels of a pass are never heard
        hopAt = 0;
    while (hopAt + 1 < usableCount && !wanted(usable[hopAt]))
        hopAt++;
    if ((e = esp_wifi_set_channel(usable[hopAt], WIFI_SECOND_CHAN_NONE)) != ESP_OK)
        return failWifi("channel", e);
    channel = usable[hopAt];
    hopMs = millis();
    beaconsBefore = beacons;
    if (!v2xMs) { // not after each turn on 5.9 GHz
        planStart(&plan, usable, usableCount, hopMs);
        note("WiFi listening: %u ms per channel", (unsigned)stayMs(dwell10ms));
    }
    quietReset(&quietWifi, wifiHeard, hopMs);
    wifiOn = true;
    return true;
}

#if SOC_WIFI_SUPPORT_5G
#define BLOCKED 0x56325821u
static RTC_NOINIT_ATTR uint32_t v2xBlocked; // survives a restart, not a power cut

// Takes turns between WiFi and 5.9 GHz while the app asks for both. V2X2MAP found that WiFi may not work after 802.11p
// until the chip restarts, so the driver is started afresh after each turn, and if WiFi stays silent all the same the
// board restarts and leaves 5.9 GHz alone until it is switched off and on in the app.
static void takeTurns(void)
{
    static WifiBack back;
    static bool said;
    bool want = wantFlags & CFG_V2X;
    if (!want && wantActive)
        v2xBlocked = 0;
    if (!want || !wifiOn) {
        if (v2xOn) {
            stopWifi();
            startWifi();
        }
        v2xMs = 0;
        said = false;
        memset(&back, 0, sizeof back);
        return;
    }
    if (v2xBlocked == BLOCKED) {
        if (!said)
            note("5.9 GHz off: WiFi did not come back after it. Switch it off and on to try again");
        said = true;
        return;
    }
    uint32_t now = millis();
    if (!v2xMs) {
        v2xMs = now ? now : 1;
        back.count = wifiHeard;
        note("5.9 GHz on: %d s of every %d s", V2X_MS / 1000, (V2X_MS + V2X_WIFI_MS) / 1000);
    }
    if (now - v2xMs < (v2xOn ? V2X_MS : V2X_WIFI_MS))
        return;
    if (v2xOn) {
        stopWifi();
        if (!startWifi())
            return; // tried again by the main loop
        back.count = wifiHeard;
    } else {
        if (!wifiCameBack(&back, wifiHeard)) {
            v2xBlocked = BLOCKED;
            esp_restart();
        }
        v2xOn = true;
        phy_11p_set(1, 0);
        esp_err_t e = esp_wifi_set_channel(140, WIFI_SECOND_CHAN_NONE); // the nearest one the driver knows
        if (e != ESP_OK) {
            v2xBlocked = BLOCKED;
            said = true;
            note("5.9 GHz off: channel refused: %s", esp_err_to_name(e));
            stopWifi();
            startWifi();
            return;
        }
        phy_change_channel(5900, 1, 0, 0);
        channel = V2X_CHANNEL;
    }
    v2xMs = millis();
    v2xMs = v2xMs ? v2xMs : 1;
}
#else
static void takeTurns(void) {}
#endif

// ---- Bluetooth scan: passive, so the board never asks anyone for more. Runs in the host task.
static int onScan(struct ble_gap_event *ev, void *arg)
{
    if (ev->type != BLE_GAP_EVENT_DISC)
        return 0;
    const struct ble_gap_disc_desc *d = &ev->disc;
    bleHeard++;
    const uint8_t *addr = d->addr.val; // least significant byte first, as HCI sends it
    bool levels = wantFlags & CFG_LEVELS;
    uint32_t now = millis(), byAddr = mix(addr, 6, FNV ^ era);
    uint32_t advert = mix(d->data, d->length_data, byAddr), window = levels ? WHOLE_MS : 2000;
    uint8_t head[9];
    head[0] = d->addr.type;
    memcpy(head + 1, addr, 6);
    head[7] = (uint8_t)d->rssi;
    // At most four a second per device, and the same advert once in [window].
    if (seen(seenBle, byAddr, now, 250) || !whole(seenBle, advert, now, window, levels, waiting)) {
        if (levels && waiting <= CROWDED_BYTES && levelDue(bleLevels, byAddr, now))
            bleSent += push(REC_BLE_LEVEL, head, 8, NULL, 0);
        return 0;
    }
    head[8] = d->event_type;
    bool sent = push(REC_BLE, head, sizeof head, d->data, d->length_data);
    remember(seenBle, byAddr, now, 250, sent);
    remember(seenBle, advert, now, window, sent);
    if (sent) {
        bleSent++;
        levelDue(bleLevels, byAddr, now);
    }
    return 0;
}

static bool startBle(void)
{
    struct ble_gap_disc_params p = {
        .itvl = SCAN_INTERVAL,
        .window = SCAN_WINDOW,
        .filter_policy = 0,
        .limited = 0,
        .passive = 1,
        .filter_duplicates = 0,
    };
    lastBleTryMs = millis();
    int rc = ble_gap_disc_active() ? 0 : ble_gap_disc(ownAddrType, BLE_HS_FOREVER, &p, onScan, NULL);
    if (rc == 0) {
        quietReset(&quietBle, bleHeard, lastBleTryMs);
        note("Bluetooth listening");
        return true;
    }
    note("Bluetooth scan could not start (%d), retrying in 5 s", rc);
    return false;
}

static void stopBle(void)
{
    if (ble_gap_disc_active())
        ble_gap_disc_cancel();
    bleOn = false;
}

static void sendStatus(void)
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
    st.flags = (wifiOn ? ST_WIFI_ON : 0) | (bleOn ? ST_BLE_ON : 0) | (SOC_WIFI_SUPPORT_5G ? ST_5GHZ : 0);
#ifdef RFS_BOARD_DIV
    if (subOk) { // before the status, so the app's status line has both
        uint32_t heard[2];
        divSignals(heard);
        push(REC_SUBGHZ, (const uint8_t *)heard, sizeof heard, NULL, 0);
    }
#endif
    push(REC_STATUS, (const uint8_t *)&st, sizeof st, NULL, 0);
    lastStatusMs = millis();
}

// Stops listening and forgets what was queued for the phone.
static void stopAll(void)
{
    if (wifiOn)
        stopWifi();
    if (bleOn)
        stopBle();
    if (held)
        giveBack(held, heldLen);
    held = NULL;
    size_t n;
    void *p;
    while ((p = xRingbufferReceive(ring, &n, 0)))
        giveBack(p, n);
    owed = 0;
    v2xMs = 0;
    era += NEXT_ERA; // the next phone gets everything again
}

static void apply(bool linked)
{
    bool active = linked && wantActive;
    uint8_t flags = wantFlags;
    bool wantWifi = active && (flags & CFG_WIFI), wantBle = active && (flags & CFG_BLE);
    if (wantWifi && !wifiOn)
        startWifi();
    else if (!wantWifi && wifiOn)
        stopWifi();
    if (wantBle && !bleOn)
        bleOn = startBle();
    else if (!wantBle && bleOn)
        stopBle();
    if (linked)
        sendStatus();
}

// Bytes the USB link takes now without waiting.
static size_t serialRoom(void)
{
    size_t free = 0;
    if (serialPort == PORT_UART)
        uart_get_tx_buffer_free_size(UART_NUM_0, &free);
    else if (serialPort == PORT_USJ)
        free = 4 + MAX_FRAME; // its writes are all or nothing (below)
    return free > 4 ? free - 4 : 0;
}

// False when the host did not take the frame: its buffer is full or the cable is out.
static bool serialSend(uint8_t *frame, size_t used)
{
    frame[0] = RFS_SERIAL_START1;
    frame[1] = RFS_SERIAL_START2;
    frame[2] = used >> 8;
    frame[3] = used & 0xff;
    if (serialPort == PORT_UART)
        return uart_write_bytes(UART_NUM_0, frame, 4 + used) == (int)(4 + used);
    return usb_serial_jtag_is_connected() &&
           usb_serial_jtag_write_bytes(frame, 4 + used, pdMS_TO_TICKS(20)) == (int)(4 + used);
}

// Packs whole records into notifications / USB frames as large as the links allow.
static void drain(bool ble, bool usb)
{
    static uint8_t frame[4 + MAX_FRAME];
    uint8_t *out = frame + 4;
    if (owed && usb && !serialSend(frame, owed)) {
        if (millis() - owedMs < USB_STUCK_MS)
            return;
        dropped++;
        serialUntil = millis(); // the host stopped reading: stop until it asks again
        usb = false;
    }
    owed = 0;
    for (int k = 0; k < 3; k++) {
        if (ble && os_msys_num_free() < MIN_FREE_MBUFS)
            return; // the stack is still sending; try again next turn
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
            held = NULL;
        }
        if (!used)
            return;
        if (usb && !serialSend(frame, used)) {
            owed = used; // a phone busy for a moment: the same frame again next turn
            owedMs = millis();
        }
        if (ble) {
            struct os_mbuf *om = ble_hs_mbuf_from_flat(out, used);
            if (!om || ble_gatts_notify_custom(connHandle, framesHandle, om) != 0) {
                dropped++;
                return;
            }
        }
        if (owed)
            return;
    }
}

static void keepPace(void)
{
    uint32_t now = millis(), c = connHandle;
    struct ble_gap_conn_desc d;
    if (c == NO_CONN || !paceDue(&pace, now) || ble_gap_conn_find(c, &d) != 0 || !paceAsk(&pace, d.conn_itvl, d.conn_latency, now))
        return;
    struct ble_gap_upd_params p = {
        .itvl_min = PACE_MIN, .itvl_max = PACE_MAX, .latency = LINK_SKIPS, .supervision_timeout = PACE_TIMEOUT};
    ble_gap_update_params(c, &p);
}

// ---- Alert LED. A relay runs on any board, so it flashes every usual LED pin of its chip: an addressable
// (WS2812) LED gets red, a plain LED on the same pin lights while the line is low. Pins used by flash, PSRAM
// or USB are never touched; nothing else on these pins matters to the relay.
#ifdef RFS_BOARD_DIV
static const int LED_PINS[] = {DIV_LED_PIN}; // the usual S3 LED pins drive its other chips
#elif CONFIG_IDF_TARGET_ESP32C5
static const int LED_PINS[] = {27}; // ESP32-C5-DevKitC-1 RGB LED
#elif CONFIG_IDF_TARGET_ESP32S3
static const int LED_PINS[] = {48, 38, 21}; // DevKitC-1 v1.0 and Super Mini, DevKitC-1 v1.1, S3-Zero and XIAO S3
#else
static const int LED_PINS[] = {2};
#endif
static TaskHandle_t ledTask;

// One colour to the WS2812 on [pin] (GRB), then holds the line low so a plain active-low LED lights too.
static void ledShow(int pin, uint8_t r, uint8_t g, uint8_t b)
{
    rmt_channel_handle_t ch = NULL;
    rmt_encoder_handle_t enc = NULL;
    rmt_tx_channel_config_t cc = {.gpio_num = pin, .clk_src = RMT_CLK_SRC_DEFAULT, .resolution_hz = 10000000,
                                  .mem_block_symbols = 48, .trans_queue_depth = 1};
    rmt_bytes_encoder_config_t ec = {.bit0 = {.level0 = 1, .duration0 = 3, .level1 = 0, .duration1 = 9},
                                     .bit1 = {.level0 = 1, .duration0 = 9, .level1 = 0, .duration1 = 3},
                                     .flags.msb_first = 1};
    if (rmt_new_tx_channel(&cc, &ch) == ESP_OK && rmt_new_bytes_encoder(&ec, &enc) == ESP_OK &&
        rmt_enable(ch) == ESP_OK) {
        const uint8_t grb[3] = {g, r, b};
        rmt_transmit_config_t tc = {0};
        if (rmt_transmit(ch, enc, grb, sizeof grb, &tc) == ESP_OK)
            rmt_tx_wait_all_done(ch, 50);
        rmt_disable(ch);
    }
    if (enc)
        rmt_del_encoder(enc);
    if (ch)
        rmt_del_channel(ch);
    if (r | g | b) {
        gpio_set_direction(pin, GPIO_MODE_OUTPUT);
        gpio_set_level(pin, 0);
    } else {
        gpio_reset_pin(pin);
        gpio_pullup_dis(pin);
    }
}

static void ledMain(void *arg)
{
    for (;;) {
        ulTaskNotifyTake(pdTRUE, portMAX_DELAY);
        for (int i = 0; i < 3; i++) {
            for (size_t p = 0; p < sizeof LED_PINS / sizeof LED_PINS[0]; p++)
                ledShow(LED_PINS[p], 40, 0, 0);
            vTaskDelay(pdMS_TO_TICKS(150));
            for (size_t p = 0; p < sizeof LED_PINS / sizeof LED_PINS[0]; p++)
                ledShow(LED_PINS[p], 0, 0, 0);
            vTaskDelay(pdMS_TO_TICKS(150));
        }
        ulTaskNotifyTake(pdTRUE, 0); // alerts during the flash don't queue more
    }
}

// A command from the app, over Bluetooth (host task) or USB (serial task): record the wish, the main task acts on it.
static void command(const uint8_t *b, size_t n)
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
    case CMD_FLASH:
        if (ledTask)
            xTaskNotifyGive(ledTask);
        break;
    }
}

static size_t infoText(char *text, size_t cap)
{
    snprintf(text, cap, "rfs=%u;fw=%s;mesh=;env=%s;lora=0;wifi=1;bands=%s;reset=%d;%s", (unsigned)PROTOCOL, FW_VERSION,
             RFS_ENV, SOC_WIFI_SUPPORT_5G ? "2.4+5" : "2.4", (int)esp_reset_reason(), SOC_WIFI_SUPPORT_5G ? "v2x=1;" : "");
    return strlen(text);
}

// ---- USB: [0x94 0xc5 length u16 BE][command] frames from the app, on either port.
static void serialFeed(Parser *p, uint8_t port, const uint8_t *b, size_t n)
{
    for (size_t i = 0; i < n; i++) {
        size_t len = feedByte(p, b[i]);
        if (!len)
            continue;
        if (port == PORT_UART)
            esp_log_level_set("*", ESP_LOG_NONE); // log lines would land inside our frames
        serialPort = port;
        serialUntil = millis() + SERIAL_KEEP_MS;
        command(p->buf + 4, len);
    }
}

static bool uartOk, usjOk;

static void serialTask(void *arg)
{
    static Parser uart, usj;
    uint8_t b[64];
    while (true) {
        int n = uartOk ? uart_read_bytes(UART_NUM_0, b, sizeof b, pdMS_TO_TICKS(10)) : 0;
        if (n > 0)
            serialFeed(&uart, PORT_UART, b, n);
        n = usjOk ? usb_serial_jtag_read_bytes(b, sizeof b, pdMS_TO_TICKS(10)) : 0;
        if (n > 0)
            serialFeed(&usj, PORT_USJ, b, n);
        if (!uartOk && !usjOk)
            vTaskDelay(pdMS_TO_TICKS(1000));
    }
}

static void startSerial(void)
{
    // UART0 keeps the console's speed (115200); logs go through the driver so they never cut a frame in two.
    uartOk = uart_driver_install(UART_NUM_0, 1024, 4096, 0, NULL, 0) == ESP_OK;
    if (uartOk)
        uart_vfs_dev_use_driver(UART_NUM_0);
    usb_serial_jtag_driver_config_t usj = USB_SERIAL_JTAG_DRIVER_CONFIG_DEFAULT();
    usj.tx_buffer_size = 4096;
    usjOk = usb_serial_jtag_driver_install(&usj) == ESP_OK;
    if (!uartOk || !usjOk)
        ESP_LOGW(TAG, "USB link: bridge %s, own port %s", uartOk ? "ok" : "unavailable", usjOk ? "ok" : "unavailable");
    xTaskCreate(serialTask, "rfs-usb", 3072, NULL, 5, NULL);
    xTaskCreate(ledMain, "rfs-led", 2560, NULL, 2, &ledTask);
}

// ---- GATT: the same service as the Meshtastic module. Only a bonded, encrypted link reads or steers it.
static ble_uuid128_t svcUuid, infoUuid, controlUuid, framesUuid;

static void uuidFrom(const char *s, ble_uuid128_t *u)
{
    uint8_t b[16];
    int n = 0;
    for (const char *p = s; *p && n < 16; p++) {
        if (*p == '-')
            continue;
        unsigned v;
        sscanf(p, "%2x", &v);
        b[n++] = (uint8_t)v;
        p++;
    }
    u->u.type = BLE_UUID_TYPE_128;
    for (int i = 0; i < 16; i++)
        u->value[i] = b[15 - i]; // NimBLE keeps UUIDs least significant byte first
}

static int onAccess(uint16_t conn, uint16_t attr, struct ble_gatt_access_ctxt *ctxt, void *arg)
{
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR && attr == infoHandle) {
        char text[96];
        return os_mbuf_append(ctxt->om, text, infoText(text, sizeof text)) ? BLE_ATT_ERR_INSUFFICIENT_RES : 0;
    }
    if (ctxt->op == BLE_GATT_ACCESS_OP_READ_CHR)
        return 0; // FRAMES: nothing to read, it notifies
    if (ctxt->op != BLE_GATT_ACCESS_OP_WRITE_CHR || attr != controlHandle)
        return BLE_ATT_ERR_UNLIKELY;
    uint8_t b[32];
    uint16_t n = 0;
    if (ble_hs_mbuf_to_flat(ctxt->om, b, sizeof b, &n) || n < 1)
        return BLE_ATT_ERR_INVALID_ATTR_VALUE_LEN;
    command(b, n);
    return 0;
}

#define LOCKED_READ (BLE_GATT_CHR_F_READ | BLE_GATT_CHR_F_READ_ENC | BLE_GATT_CHR_F_READ_AUTHEN)
#define LOCKED_WRITE (BLE_GATT_CHR_F_WRITE | BLE_GATT_CHR_F_WRITE_ENC | BLE_GATT_CHR_F_WRITE_AUTHEN)

static struct ble_gatt_chr_def chars[] = {
    {.uuid = &infoUuid.u, .access_cb = onAccess, .flags = LOCKED_READ, .val_handle = &infoHandle},
    {.uuid = &controlUuid.u, .access_cb = onAccess, .flags = LOCKED_WRITE, .val_handle = &controlHandle},
    {.uuid = &framesUuid.u, .access_cb = onAccess, .flags = BLE_GATT_CHR_F_NOTIFY | LOCKED_READ, .val_handle = &framesHandle},
    {0},
};

static const struct ble_gatt_svc_def services[] = {
    {.type = BLE_GATT_SVC_TYPE_PRIMARY, .uuid = &svcUuid.u, .characteristics = chars},
    {0},
};

// ---- Link: advertise until the phone connects; bond with the fixed PIN.
static int onGap(struct ble_gap_event *ev, void *arg);

static void advertise(void)
{
    struct ble_hs_adv_fields adv = {0}, rsp = {0};
    adv.flags = BLE_HS_ADV_F_DISC_GEN | BLE_HS_ADV_F_BREDR_UNSUP;
    adv.uuids128 = &svcUuid;
    adv.num_uuids128 = 1;
    adv.uuids128_is_complete = 1;
    rsp.name = (const uint8_t *)deviceName;
    rsp.name_len = strlen(deviceName);
    rsp.name_is_complete = 1;
    struct ble_gap_adv_params p = {.conn_mode = BLE_GAP_CONN_MODE_UND, .disc_mode = BLE_GAP_DISC_MODE_GEN};
    int rc;
    if ((rc = ble_gap_adv_set_fields(&adv)) || (rc = ble_gap_adv_rsp_set_fields(&rsp)) ||
        (rc = ble_gap_adv_start(ownAddrType, NULL, BLE_HS_FOREVER, &p, onGap, NULL)))
        ESP_LOGW(TAG, "advertising failed: %d", rc);
}

static void checkSecurity(uint16_t conn)
{
    struct ble_gap_conn_desc d;
    secure = ble_gap_conn_find(conn, &d) == 0 && d.sec_state.encrypted && d.sec_state.authenticated;
}

static int onGap(struct ble_gap_event *ev, void *arg)
{
    switch (ev->type) {
    case BLE_GAP_EVENT_CONNECT:
        if (ev->connect.status != 0) {
            advertise();
            break;
        }
        connectedMs = millis();
        connHandle = ev->connect.conn_handle;
        checkSecurity(connHandle);
        ESP_LOGI(TAG, "phone connected");
        break;
    case BLE_GAP_EVENT_DISCONNECT:
        connHandle = NO_CONN;
        subscribed = false;
        secure = false;
        bleMax = 20;
        configDirty = true;
        ESP_LOGI(TAG, "phone left (reason %d)", ev->disconnect.reason);
        advertise();
        break;
    case BLE_GAP_EVENT_ADV_COMPLETE:
        if (connHandle == NO_CONN)
            advertise();
        break;
    case BLE_GAP_EVENT_SUBSCRIBE:
        if (ev->subscribe.attr_handle == framesHandle) {
            subscribed = ev->subscribe.cur_notify; // the main task stops the relay if no USB link needs it
        }
        break;
    case BLE_GAP_EVENT_MTU: {
        uint16_t mtu = ev->mtu.value;
        bleMax = mtu > 23 ? (mtu - 3 > MAX_FRAME ? MAX_FRAME : mtu - 3) : 20;
        break;
    }
    case BLE_GAP_EVENT_ENC_CHANGE:
        checkSecurity(ev->enc_change.conn_handle);
        ESP_LOGI(TAG, "link %s", secure ? "encrypted" : "not encrypted");
        break;
    case BLE_GAP_EVENT_PASSKEY_ACTION:
        if (ev->passkey.params.action == BLE_SM_IOACT_DISP) {
            struct ble_sm_io pk = {.action = BLE_SM_IOACT_DISP, .passkey = PASSKEY};
            ble_sm_inject_io(ev->passkey.conn_handle, &pk);
        }
        break;
    case BLE_GAP_EVENT_REPEAT_PAIRING: {
        // The phone forgot the board (or was reset): drop the old bond and pair again.
        struct ble_gap_conn_desc d;
        if (ble_gap_conn_find(ev->repeat_pairing.conn_handle, &d) == 0)
            ble_store_util_delete_peer(&d.peer_id_addr);
        return BLE_GAP_REPEAT_PAIRING_RETRY;
    }
    }
    return 0;
}

static void onSync(void)
{
    ble_hs_util_ensure_addr(0);
    ble_hs_id_infer_auto(0, &ownAddrType);
    uint8_t mac[6] = {0};
    ble_hs_id_copy_addr(ownAddrType, mac, NULL);
    snprintf(deviceName, sizeof deviceName, "RFS-Relay-%02X%02X", mac[1], mac[0]);
    ble_svc_gap_device_name_set(deviceName);
    advertise();
    ESP_LOGI(TAG, "advertising as %s", deviceName);
}

static void onReset(int reason)
{
    connHandle = NO_CONN;
    subscribed = false;
    secure = false;
    ESP_LOGW(TAG, "Bluetooth reset (%d)", reason);
}

static void hostTask(void *arg)
{
    nimble_port_run();
    nimble_port_freertos_deinit();
}

static void startBluetooth(void)
{
    ESP_ERROR_CHECK(nimble_port_init());
    ble_hs_cfg.sync_cb = onSync;
    ble_hs_cfg.reset_cb = onReset;
    ble_hs_cfg.store_status_cb = ble_store_util_status_rr;
    ble_hs_cfg.sm_io_cap = BLE_HS_IO_DISPLAY_ONLY;
    ble_hs_cfg.sm_bonding = 1;
    ble_hs_cfg.sm_mitm = 1;
    ble_hs_cfg.sm_sc = 1;
    ble_hs_cfg.sm_our_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    ble_hs_cfg.sm_their_key_dist = BLE_SM_PAIR_KEY_DIST_ENC | BLE_SM_PAIR_KEY_DIST_ID;
    uuidFrom(RFS_SERVICE_UUID, &svcUuid);
    uuidFrom(RFS_INFO_UUID, &infoUuid);
    uuidFrom(RFS_CONTROL_UUID, &controlUuid);
    uuidFrom(RFS_FRAMES_UUID, &framesUuid);
    ble_svc_gap_init();
    ble_svc_gatt_init();
    ESP_ERROR_CHECK(ble_gatts_count_cfg(services));
    ESP_ERROR_CHECK(ble_gatts_add_svcs(services));
    ble_att_set_preferred_mtu(517); // whole beacons fit in one notification
    ble_store_config_init();
    nimble_port_freertos_init(hostTask);
}

// What nothing else would bring back: a lost advertisement, a phone that never pairs, a scan or a radio that went silent.
static void revive(void)
{
    uint32_t now = millis();
    if (connHandle == NO_CONN && now - lastAdvMs > 5000) {
        lastAdvMs = now;
        if (deviceName[0] && ble_hs_synced() && !ble_gap_adv_active())
            advertise();
    }
    if (connHandle != NO_CONN && !secure && (int32_t)(now - connectedMs) > STRANGER_MS) {
        connectedMs = now;
        ble_gap_terminate(connHandle, BLE_ERR_REM_USER_CONN_TERM);
    }
    if (bleOn && !ble_gap_disc_active())
        bleOn = false;
    if (bleOn && stalled(&quietBle, bleHeard, now)) {
        uint32_t limit = quietBle.limitMs;
        note("Bluetooth heard nothing for a while, starting it again");
        stopBle();
        bleOn = startBle();
        quietBle.limitMs = limit;
    }
    if (wifiOn && stalled(&quietWifi, wifiHeard, now)) {
        uint32_t limit = quietWifi.limitMs;
        note("WiFi heard nothing for a while, starting it again");
        stopWifi();
        startWifi();
        quietWifi.limitMs = limit;
    }
}

void app_main(void)
{
#ifdef RFS_BOARD_DIV
    divQuiet();
#endif
    esp_err_t e = nvs_flash_init(); // bonds only
    if (e == ESP_ERR_NVS_NO_FREE_PAGES || e == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        e = nvs_flash_init();
    }
    ESP_ERROR_CHECK(e);
    ESP_ERROR_CHECK(esp_event_loop_create_default());
    ring = xRingbufferCreate(RING_BYTES, RINGBUF_TYPE_NOSPLIT);
    if (!ring)
        esp_restart();
    startBluetooth();
    startSerial();
#ifdef RFS_BOARD_DIV
    divScreenStart();
    subOk = divRadioStart();
#endif
    ESP_LOGI(TAG, "RF Sentinel relay %s ready", FW_VERSION);

    esp_task_wdt_add(NULL); // a main loop stuck in a driver restarts the board
    while (true) {
        esp_task_wdt_reset();
        revive();
        hop();
        bool ble = connHandle != NO_CONN && subscribed && secure;
        bool usb = serialPort && (int32_t)(serialUntil - millis()) > 0;
        bool linked = ble || usb;
        maxRecord = ble ? bleMax : MAX_FRAME;
        if (!usb && usbBefore)
            esp_log_level_set("*", CONFIG_LOG_DEFAULT_LEVEL); // the app left the USB link: logs back on
        usbBefore = usb;
        if (infoNow && linked) {
            infoNow = false;
            char text[96];
            push(REC_INFO, (const uint8_t *)text, infoText(text, sizeof text), NULL, 0);
        }
        if (!linked && linkedBefore) {
            stopAll(); // the phone left: stop listening, keep nothing
            wantActive = false;
            pace = (Pace){0};
            ESP_LOGI(TAG, "relay paused");
        }
        if (linked && !linkedBefore) {
            if (wantActive)
                configDirty = true; // the phone asked before it subscribed
            note("last start: %s, %u s ago, lowest free memory %u KB", resetText(esp_reset_reason()), (unsigned)(millis() / 1000),
                 (unsigned)(heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL) / 1024));
        }
        linkedBefore = linked;
#ifdef RFS_BOARD_DIV
        divScreen(FW_VERSION, ble ? "BLUETOOTH" : usb ? "USB" : NULL, linked && (wifiOn || bleOn), wifiHeard, bleHeard);
#endif
#ifdef RFS_BOARD_DIV
        divListen(linked && wantActive);
        if (linked && !subToldLinked && !subOk)
            note("CC1101 not answering: 315 / 433 MHz off");
        subToldLinked = linked;
#endif
        if (atomic_exchange(&configDirty, false))
            apply(linked);
        uint32_t wait = 250;
        if (linked && wantActive) {
            if ((wantFlags & CFG_BLE) && !bleOn && millis() - lastBleTryMs > 5000)
                bleOn = startBle();
            if ((wantFlags & CFG_WIFI) && !wifiOn && millis() - lastWifiTryMs > 15000)
                startWifi();
            takeTurns();
            if (ble)
                keepPace();
            if (atomic_exchange(&statusNow, false) || millis() - lastStatusMs > 1000) // once a second: the app shows a live rate
                sendStatus();
            wait = wifiOn || bleOn ? 10 : 250;
            uint32_t on = millis() - hopMs, stay = stayMs(dwell10ms);
            if (wifiOn && !v2xOn && stay < on + wait)
                wait = stay > on ? stay - on : 1; // change channel on time
        } else if (linked && atomic_exchange(&statusNow, false)) {
            sendStatus();
        }
        if (linked)
            drain(ble, usb); // records, notes, status, details
        vTaskDelay(pdMS_TO_TICKS(usb && wait > 50 ? 50 : wait));
    }
}
