// Test bench only, never in a released image: replaces the ESP32's Bluetooth controller and WiFi driver (which QEMU does
// not emulate) at link time, so the whole firmware, with its real NimBLE host, runs in QEMU.
// - Bluetooth: HCI packets go over UART2 to an emulated controller (Bumble) on the computer; see qemu_ble.py.
// - WiFi: a task at the WiFi driver's priority makes up frames of a busy street and calls the promiscuous callback.
// - Joining a network: any name works, and the frames go over QEMU's Ethernet chip ("-nic user,model=open_eth"), so ESP-IDF's
//   own DHCP, TCP and TLS run against a real broker on the computer; see qemu_net.py.
// Build: python3 bench.py emu-image. SPDX-License-Identifier: GPL-3.0-only
#include <initializer_list>
#include <driver/adc.h>
#include <driver/i2c.h>
#include <driver/uart.h>
#include <hal/uart_ll.h>
#include <esp_bt.h>
#include <esp_heap_caps.h>
#include <esp_event.h>
#include <esp_log.h>
#include <esp_mac.h>
#include <esp_random.h>
#include <esp_private/wifi.h>
#include <esp_wifi.h>
#include <freertos/FreeRTOS.h>
#include <freertos/queue.h>
#include <freertos/semphr.h>
#include <freertos/task.h>
#include <string.h>
#include <nimble/porting/nimble/include/nimble/nimble_port.h>

#define SAY(...) esp_rom_printf("EMU " __VA_ARGS__)
extern "C" int esp_rom_printf(const char *, ...);
static const uart_port_t HCI = UART_NUM_2;
static const esp_vhci_host_callback_t *host;
static volatile bool btOn;

// The chip's serial port without ESP-IDF's driver and its interrupts. With them the whole board stopped within 90 s, 5 times out
// of 5: this file's hciTask stood twice in the list of tasks waiting for room in NimBLE's queue, and FreeRTOS went round in it.
static uart_dev_t *const port = UART_LL_GET_HW(2);

static void writeAll(const uint8_t *p, size_t n)
{
    while (n) {
        size_t k = uart_ll_get_txfifo_len(port);
        if (!k) {
            vTaskDelay(1);
            continue;
        }
        if (k > n)
            k = n;
        uart_ll_write_txfifo(port, p, k);
        p += k;
        n -= k;
    }
}

static void readAll(uint8_t *p, size_t n)
{
    while (n) {
        size_t k = uart_ll_get_rxfifo_len(port);
        if (!k) {
            vTaskDelay(1);
            continue;
        }
        if (k > n)
            k = n;
        uart_ll_read_rxfifo(port, p, k);
        p += k;
        n -= k;
    }
}

// NimBLE's queue with no room left: wait here, not inside FreeRTOS. QEMU hands over the interrupt a task yields with too late: the
// task went on, put itself in the queue's list a second time, and the board stopped. The chip takes that interrupt at once.
// A host that never empties its queue still stops everything here, and the test with it.
static void waitForRoom()
{
    struct ble_npl_eventq *q = nimble_port_get_dflt_eventq();
    while (q && q->q && uxQueueSpacesAvailable(q->q) < 4)
        vTaskDelay(1);
}

static void hciTask(void *)
{
    static uint8_t b[1100];
    while (true) {
        readAll(b, 1);
        size_t head = b[0] == 4 ? 2 : b[0] == 2 ? 4 : 0;
        if (!head) {
            SAY("bad HCI byte %02x\n", b[0]);
            continue;
        }
        readAll(b + 1, head);
        size_t len = b[0] == 4 ? b[2] : b[3] | (b[4] << 8);
        if (1 + head + len > sizeof b) {
            SAY("HCI packet too long\n");
            continue;
        }
        readAll(b + 1 + head, len);
        if (btOn && host) {
            waitForRoom();
            host->notify_host_recv(b, 1 + head + len);
        }
    }
}

extern "C" {
esp_err_t __wrap_esp_bt_controller_mem_release(esp_bt_mode_t) { return ESP_OK; }
esp_err_t __wrap_esp_bt_controller_init(esp_bt_controller_config_t *)
{
    static bool begun;
    if (!begun) {
        begun = true;
        uart_config_t c = {};
        c.baud_rate = 921600;
        c.data_bits = UART_DATA_8_BITS;
        c.stop_bits = UART_STOP_BITS_1;
        c.source_clk = UART_SCLK_APB;
        uart_param_config(HCI, &c);
        xTaskCreatePinnedToCore(hciTask, "emuHci", 4096, nullptr, 23, nullptr, 0); // the controller's own priority
    }
    return ESP_OK;
}
esp_err_t __wrap_esp_bt_controller_enable(esp_bt_mode_t) { btOn = true; return ESP_OK; }
esp_err_t __wrap_esp_bt_controller_disable() { btOn = false; SAY("bluetooth off\n"); return ESP_OK; }
esp_err_t __wrap_esp_bt_controller_deinit() { return ESP_OK; }
esp_bt_controller_status_t __wrap_esp_bt_controller_get_status() { return btOn ? ESP_BT_CONTROLLER_STATUS_ENABLED : ESP_BT_CONTROLLER_STATUS_IDLE; }
esp_err_t __wrap_esp_vhci_host_register_callback(const esp_vhci_host_callback_t *cb) { host = cb; return ESP_OK; }
bool __wrap_esp_vhci_host_check_send_available() { return true; }
void __wrap_esp_vhci_host_send_packet(uint8_t *p, uint16_t n)
{
    if (!btOn)
        SAY("CRASH: HCI packet with the controller off\n");
    writeAll(p, n);
    if (host)
        host->notify_host_send_available();
}
esp_err_t __wrap_esp_ble_tx_power_set(esp_ble_power_type_t, esp_power_level_t) { return ESP_OK; }
esp_power_level_t __wrap_esp_ble_tx_power_get(esp_ble_power_type_t) { return ESP_PWR_LVL_P9; }

// ---- WiFi. [busy]: inside a call, as the real driver's API lock; memory as the real driver takes it: about 25 KB and its fixed buffers.
static SemaphoreHandle_t busy;
static wifi_promiscuous_cb_t rx;
static volatile bool wifiInit, wifiStarted, listening;
static volatile uint8_t chan = 1;
static void *driverMemory[28]; // the driver's task stack, then pieces of a buffer's size: [ethBuf] lies in them

static volatile bool asleep;
static uint64_t sleepUs;

static void airTask(void *)
{
    static uint8_t buf[sizeof(wifi_promiscuous_pkt_t) + 400];
    wifi_promiscuous_pkt_t *p = (wifi_promiscuous_pkt_t *)buf;
    while (true) {
        vTaskDelay(pdMS_TO_TICKS(10)); // 4 frames per 10 ms
        xSemaphoreTake(busy, portMAX_DELAY);
        for (int i = 0; i < 4 && listening && rx && !asleep; i++) {
            uint32_t r = esp_random(), who = r % 120;
            memset(buf, 0, sizeof buf);
            uint8_t *f = p->payload;
            f[0] = r & 0x300 ? 0x80 : 0x40; // beacons, some probe requests
            memset(f + 4, 0xff, 6);
            f[10] = f[16] = 2;
            f[14] = f[20] = 0x77;
            f[15] = f[21] = who;
            size_t at = f[0] == 0x80 ? 36 : 24;
            f[at + 1] = 7;
            memcpy(f + at + 2, "emu-net", 7);
            p->rx_ctrl.sig_len = at + 9 + 180 + 4;
            p->rx_ctrl.rssi = -40 - (int)(who % 50);
            p->rx_ctrl.channel = chan;
            rx(p, WIFI_PKT_MGMT);
        }
        xSemaphoreGive(busy);
    }
}

esp_err_t __wrap_esp_wifi_init(const wifi_init_config_t *c)
{
    int left = (25000 - 6656 + 1600 * (c->static_rx_buf_num + c->static_tx_buf_num)) / 1600 + 1;
    if (!busy) {
        busy = xSemaphoreCreateMutex();
        xTaskCreatePinnedToCore(airTask, "emuWifi", 6656, nullptr, 23, nullptr, 0); // the driver's own priority and stack
    }
    bool full = false;
    for (auto &m : driverMemory)
        if (left-- > 0 && !m && !full)
            full = !(m = heap_caps_malloc(&m == driverMemory ? 6656 : 1600, MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA));
    if (full) { // gives back what it took, as the real one
        for (auto &m : driverMemory) {
            heap_caps_free(m);
            m = nullptr;
        }
        return ESP_ERR_NO_MEM;
    }
    wifiInit = true;
    return ESP_OK;
}
esp_err_t __wrap_esp_wifi_set_storage(wifi_storage_t) { return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_set_mode(wifi_mode_t) { return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_start()
{
    wifiStarted = wifiInit;
    SAY("wifi on\n");
    if (wifiInit)
        esp_event_post(WIFI_EVENT, WIFI_EVENT_STA_START, nullptr, 0, 0); // nobody listens before the first visit made the loop
    return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT;
}
static void dropEth();
esp_err_t __wrap_esp_wifi_stop()
{
    dropEth();
    if (wifiStarted)
        esp_event_post(WIFI_EVENT, WIFI_EVENT_STA_STOP, nullptr, 0, 0);
    wifiStarted = false;
    vTaskDelay(pdMS_TO_TICKS(20));
    return ESP_OK;
}
esp_err_t __wrap_esp_wifi_deinit()
{
    if (!wifiInit)
        return ESP_ERR_WIFI_NOT_INIT;
    xSemaphoreTake(busy, portMAX_DELAY);
    listening = wifiInit = false;
    rx = nullptr;
    xSemaphoreGive(busy);
    for (auto &m : driverMemory) {
        heap_caps_free(m);
        m = nullptr;
    }
    SAY("wifi off\n");
    return ESP_OK;
}
esp_err_t __wrap_esp_wifi_set_promiscuous(bool on) { listening = on && wifiStarted; return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_set_promiscuous_filter(const wifi_promiscuous_filter_t *) { return ESP_OK; }
esp_err_t __wrap_esp_wifi_set_promiscuous_rx_cb(wifi_promiscuous_cb_t cb) { rx = cb; return ESP_OK; }
esp_err_t __wrap_esp_wifi_set_channel(uint8_t c, wifi_second_chan_t)
{
    if (!wifiStarted) {
        SAY("CRASH: channel change while the WiFi driver is stopping\n");
        return ESP_ERR_WIFI_NOT_STARTED;
    }
    vTaskDelay(pdMS_TO_TICKS(2)); // the caller waits for the WiFi task
    chan = c;
    return ESP_OK;
}

// ---- The network joined: OpenCores Ethernet, one frame to send at a time, six to receive into, looked at every 2 ms.
// Buffers lie in what the driver would have taken; each frame received costs a piece of the heap, as with the real driver.
#define ETH(o) (*(volatile uint32_t *)(0x600CD000 + (o)))
#define DESC(i, w) ETH(0x400 + 8 * (i) + 4 * (w))
static const int ETH_RX = 6;
static wifi_rxcb_t toStack;
static volatile bool joined;

static uint8_t *ethBuf(int i) { return (uint8_t *)driverMemory[1 + i]; }

static void ethTask(void *)
{
    for (int next = 0;;) {
        vTaskDelay(pdMS_TO_TICKS(2));
        xSemaphoreTake(busy, portMAX_DELAY);
        uint32_t st;
        while (joined && wifiInit && !((st = DESC(1 + next, 0)) & 0x8000)) {
            size_t n = st >> 16;
            void *copy = n && n <= 1600 && toStack ? heap_caps_malloc(n, MALLOC_CAP_INTERNAL) : nullptr;
            if (copy)
                memcpy(copy, ethBuf(1 + next), n);
            DESC(1 + next, 0) = 0x8000 | (next == ETH_RX - 1 ? 0x2000 : 0);
            next = (next + 1) % ETH_RX;
            if (copy) {
                xSemaphoreGive(busy); // the stack may send from inside
                toStack(copy, n, copy);
                xSemaphoreTake(busy, portMAX_DELAY);
            }
        }
        if (!joined)
            next = 0;
        xSemaphoreGive(busy);
    }
}

esp_err_t __wrap_esp_wifi_set_config(wifi_interface_t, wifi_config_t *) { return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_get_mac(wifi_interface_t, uint8_t *mac) { return esp_read_mac(mac, ESP_MAC_WIFI_STA); }
esp_err_t __wrap_esp_wifi_connect()
{
    static bool begun;
    if (!wifiStarted)
        return ESP_ERR_WIFI_NOT_STARTED;
    if (!begun) {
        begun = true;
        xTaskCreatePinnedToCore(ethTask, "emuEth", 4096, nullptr, 23, nullptr, 0);
    }
    vTaskDelay(pdMS_TO_TICKS(300));
    xSemaphoreTake(busy, portMAX_DELAY);
    ETH(0) = 0x800;
    ETH(0) = 0xA420; // everything received, short frames filled up, checksums added; still off
    ETH(0x20) = 1;
    DESC(0, 1) = (uint32_t)ethBuf(0);
    DESC(0, 0) = 0;
    for (int i = 0; i < ETH_RX; i++) {
        DESC(1 + i, 1) = (uint32_t)ethBuf(1 + i);
        DESC(1 + i, 0) = 0x8000 | (i == ETH_RX - 1 ? 0x2000 : 0);
    }
    ETH(0) = 0xA423;
    joined = true;
    xSemaphoreGive(busy);
    wifi_event_sta_connected_t e = {};
    return esp_event_post(WIFI_EVENT, WIFI_EVENT_STA_CONNECTED, &e, sizeof e, pdMS_TO_TICKS(1000));
}
static void dropEth()
{
    if (!busy)
        return;
    xSemaphoreTake(busy, portMAX_DELAY);
    if (joined)
        ETH(0) = 0xA420;
    joined = false;
    xSemaphoreGive(busy);
}
esp_err_t __wrap_esp_wifi_disconnect()
{
    bool was = joined;
    dropEth();
    wifi_event_sta_disconnected_t e = {};
    e.reason = WIFI_REASON_ASSOC_LEAVE;
    return was ? esp_event_post(WIFI_EVENT, WIFI_EVENT_STA_DISCONNECTED, &e, sizeof e, pdMS_TO_TICKS(1000)) : ESP_OK;
}
esp_err_t __wrap_esp_wifi_sta_get_ap_info(wifi_ap_record_t *) { return joined ? ESP_OK : ESP_ERR_WIFI_NOT_CONNECT; }
esp_err_t __wrap_esp_wifi_internal_reg_rxcb(wifi_interface_t, wifi_rxcb_t f) { toStack = f; return ESP_OK; }
void __wrap_esp_wifi_internal_free_rx_buffer(void *b) { heap_caps_free(b); }
int __wrap_esp_wifi_internal_tx(wifi_interface_t, void *b, uint16_t n)
{
    if (!busy || n > 1600)
        return ESP_FAIL;
    xSemaphoreTake(busy, portMAX_DELAY);
    bool ok = joined && !(DESC(0, 0) & 0x8000);
    if (ok) {
        memcpy(ethBuf(0), b, n);
        DESC(0, 0) = (uint32_t)n << 16 | 0x8000 | 0x2000 | 0x1000 | 0x800;
    }
    xSemaphoreGive(busy);
    return ok ? ESP_OK : ESP_ERR_NO_MEM;
}
// With PSRAM the stack hands over its buffers instead of a copy: copied all the same.
esp_err_t __wrap_esp_wifi_internal_reg_netstack_buf_cb(wifi_netstack_buf_ref_cb_t, wifi_netstack_buf_free_cb_t) { return ESP_OK; }
int __wrap_esp_wifi_internal_tx_by_ref(wifi_interface_t i, void *b, size_t n, void *) { return __wrap_esp_wifi_internal_tx(i, b, n); }
esp_err_t __wrap_esp_wifi_internal_set_sta_ip()
{
    SAY("visit %u largest %u\n", (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL), (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL));
    return ESP_OK;
}
} // extern "C"

// Light sleep: QEMU can't wake from it. The main loop stands still as long, and no radio hears or sends anything.
extern "C" esp_err_t __wrap_esp_sleep_enable_timer_wakeup(uint64_t us) { sleepUs = us; return ESP_OK; }
extern "C" esp_err_t __wrap_esp_light_sleep_start()
{
    SAY("asleep for %u s\n", (unsigned)(sleepUs / 1000000));
    dropEth();
    asleep = true;
    vTaskDelay(pdMS_TO_TICKS(sleepUs / 1000));
    asleep = false;
    return ESP_OK;
}

// What the task stacks have left, now and then, and why the board started.
static struct Watch {
    Watch() { xTaskCreate(run, "emuWatch", 3072, nullptr, 1, nullptr); }
    static void run(void *)
    {
        SAY("start, reset reason %d\n", (int)esp_reset_reason());
        while (true) {
            vTaskDelay(pdMS_TO_TICKS(15000));
            for (const char *n : {"loopTask", "nimble_host", "Tmr Svc", "emuWifi", "rfs-led", "ipc0", "ipc1"})
                if (TaskHandle_t t = xTaskGetHandle(n))
                    SAY("stack left %s %u\n", n, (unsigned)uxTaskGetStackHighWaterMark(t));
            SAY("heap %u lowest %u largest %u ok %d\n", (unsigned)heap_caps_get_free_size(MALLOC_CAP_INTERNAL),
                (unsigned)heap_caps_get_minimum_free_size(MALLOC_CAP_INTERNAL), (unsigned)heap_caps_get_largest_free_block(MALLOC_CAP_INTERNAL),
                heap_caps_check_integrity_all(true));
        }
    }
} watch;

// QEMU has no converter either, and the real call waits for its answer for ever: 0 V, a board on USB power without a battery.
extern "C" int __wrap_adc1_get_raw(adc1_channel_t) { return 0; }

// QEMU has no I2C chips, and the real driver waits a second for each address of the scan: "nobody there", at once.
// ESP-IDF's own calls: Arduino's (i2cWrite) can't be replaced, link-time optimization joins them to Wire before --wrap.
extern "C" {
esp_err_t __wrap_i2c_master_cmd_begin(i2c_port_t, i2c_cmd_handle_t, TickType_t) { return ESP_FAIL; }
esp_err_t __wrap_i2c_master_write_to_device(i2c_port_t, uint8_t, const uint8_t *, size_t, TickType_t) { return ESP_FAIL; }
esp_err_t __wrap_i2c_master_read_from_device(i2c_port_t, uint8_t, uint8_t *, size_t, TickType_t) { return ESP_FAIL; }
esp_err_t __wrap_i2c_master_write_read_device(i2c_port_t, uint8_t, const uint8_t *, size_t, uint8_t *, size_t, TickType_t) { return ESP_FAIL; }
}
