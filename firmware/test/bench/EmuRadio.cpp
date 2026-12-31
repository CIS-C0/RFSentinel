// Test bench only, never in a released image: replaces the ESP32's Bluetooth controller and WiFi driver (which QEMU does
// not emulate) at link time, so the whole firmware, with its real NimBLE host, runs in QEMU.
// - Bluetooth: HCI packets go over UART2 to an emulated controller (Bumble) on the computer; see qemu_ble.py.
// - WiFi: a task at the WiFi driver's priority makes up frames of a busy street and calls the promiscuous callback.
// Build: python3 bench.py emu-image. SPDX-License-Identifier: GPL-3.0-only
#include <initializer_list>
#include <driver/adc.h>
#include <driver/i2c.h>
#include <driver/uart.h>
#include <hal/uart_ll.h>
#include <esp_bt.h>
#include <esp_heap_caps.h>
#include <esp_log.h>
#include <esp_random.h>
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

// ---- WiFi. [busy]: inside a call, as the real driver's API lock; memory as the real driver takes it (about 50 KB).
static SemaphoreHandle_t busy;
static wifi_promiscuous_cb_t rx;
static volatile bool wifiInit, wifiStarted, listening;
static volatile uint8_t chan = 1;
static void *driverMemory[11];

static void airTask(void *)
{
    static uint8_t buf[sizeof(wifi_promiscuous_pkt_t) + 400];
    wifi_promiscuous_pkt_t *p = (wifi_promiscuous_pkt_t *)buf;
    while (true) {
        vTaskDelay(pdMS_TO_TICKS(10)); // 4 frames per 10 ms
        xSemaphoreTake(busy, portMAX_DELAY);
        for (int i = 0; i < 4 && listening && rx; i++) {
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

esp_err_t __wrap_esp_wifi_init(const wifi_init_config_t *)
{
    if (!busy) {
        busy = xSemaphoreCreateMutex();
        xTaskCreatePinnedToCore(airTask, "emuWifi", 6656, nullptr, 23, nullptr, 0); // the driver's own priority and stack
    }
    for (auto &m : driverMemory)
        if (!m && !(m = heap_caps_malloc(4600, MALLOC_CAP_INTERNAL | MALLOC_CAP_DMA)))
            return ESP_ERR_NO_MEM;
    wifiInit = true;
    return ESP_OK;
}
esp_err_t __wrap_esp_wifi_set_storage(wifi_storage_t) { return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_set_mode(wifi_mode_t) { return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_start() { wifiStarted = wifiInit; SAY("wifi on\n"); return wifiInit ? ESP_OK : ESP_ERR_WIFI_NOT_INIT; }
esp_err_t __wrap_esp_wifi_stop() { wifiStarted = false; vTaskDelay(pdMS_TO_TICKS(20)); return ESP_OK; }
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
} // extern "C"

// What the task stacks have left, now and then, and why the board started.
static struct Watch {
    Watch() { xTaskCreate(run, "emuWatch", 3072, nullptr, 1, nullptr); }
    static void run(void *)
    {
        SAY("start, reset reason %d\n", (int)esp_reset_reason());
        while (true) {
            vTaskDelay(pdMS_TO_TICKS(15000));
            for (const char *n : {"loopTask", "nimble_host", "Tmr Svc", "emuWifi", "rfs-led"})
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
