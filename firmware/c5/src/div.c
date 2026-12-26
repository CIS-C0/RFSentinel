// SPDX-License-Identifier: GPL-3.0-only
#include "div.h"

#ifdef RFS_BOARD_DIV
#include <stdio.h>
#include <string.h>

#include "driver/gpio.h"
#include "driver/spi_master.h"
#include "esp_attr.h"
#include "esp_heap_caps.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"

#include "div_logic.h"

static const char *TAG = "rfs-div";

#define TFT_DC 16
#define TFT_BL 7
#define ROWS (320 / DIV_ROW_H)
static spi_device_handle_t tft;
static uint16_t *line; // one text row, DMA memory

static void hold(int pin, int level)
{
    gpio_reset_pin(pin);
    gpio_set_level(pin, level);
    gpio_set_direction(pin, GPIO_MODE_OUTPUT);
}

void divQuiet(void)
{
    // Chip selects high: CC1101, nRF24 1 and 2, SD card, screen, touch.
    static const int HIGH[] = {5, 4, 48, 10, 17, 18};
    // Low: nRF24 1-3 enable (14 also drives the infrared LED), buzzer.
    static const int LOW[] = {15, 47, 14, 2};
    for (unsigned i = 0; i < sizeof HIGH / sizeof HIGH[0]; i++)
        hold(HIGH[i], 1);
    for (unsigned i = 0; i < sizeof LOW / sizeof LOW[0]; i++)
        hold(LOW[i], 0);
    // nRF24 3's chip select also carries the infrared receiver's output: pulled up, never driven against it.
    gpio_reset_pin(21);
    gpio_set_direction(21, GPIO_MODE_INPUT);
    gpio_pullup_en(21);
}

static bool tftSend(bool data, const void *p, size_t n)
{
    spi_transaction_t t = {.length = n * 8, .tx_buffer = p};
    gpio_set_level(TFT_DC, data);
    return spi_device_polling_transmit(tft, &t) == ESP_OK;
}

static bool tftCmd(uint8_t cmd, const uint8_t *arg, size_t n)
{
    static DMA_ATTR uint8_t b[4];
    b[0] = cmd;
    if (!tftSend(false, b, 1))
        return false;
    if (!n)
        return true;
    memcpy(b, arg, n);
    return tftSend(true, b, n);
}

// Row [row] of the page, full width.
static bool tftRow(int row, const char *text)
{
    int y = row * DIV_ROW_H, end = y + DIV_ROW_H - 1;
    const uint8_t xs[] = {0, 0, 0, 239}, ys[] = {y >> 8, y & 0xff, end >> 8, end & 0xff};
    divRow(text, line);
    return tftCmd(0x2A, xs, 4) && tftCmd(0x2B, ys, 4) && tftCmd(0x2C, NULL, 0) &&
           tftSend(true, line, DIV_COLS * 12 * DIV_ROW_H * sizeof *line);
}

void divScreenStart(void)
{
    spi_bus_config_t bus = {.sclk_io_num = 36, .mosi_io_num = 35, .miso_io_num = -1, .quadwp_io_num = -1, .quadhd_io_num = -1,
                            .max_transfer_sz = DIV_COLS * 12 * DIV_ROW_H * 2};
    spi_device_interface_config_t dev = {.clock_speed_hz = 26000000, .spics_io_num = 17, .queue_size = 1};
    gpio_set_direction(TFT_DC, GPIO_MODE_OUTPUT);
    line = heap_caps_malloc(DIV_COLS * 12 * DIV_ROW_H * sizeof *line, MALLOC_CAP_DMA);
    if (!line || spi_bus_initialize(SPI2_HOST, &bus, SPI_DMA_CH_AUTO) != ESP_OK ||
        spi_bus_add_device(SPI2_HOST, &dev, &tft) != ESP_OK) {
        ESP_LOGW(TAG, "screen: SPI did not start");
        tft = NULL;
        return;
    }
    // ILI9341: its reset is the board's own. Sleep out, 16-bit pixels, portrait as the maker mounts it.
    static const uint8_t pixels = 0x55, rotation = 0x88;
    bool ok = tftCmd(0x01, NULL, 0);
    vTaskDelay(pdMS_TO_TICKS(150));
    ok = ok && tftCmd(0x11, NULL, 0);
    vTaskDelay(pdMS_TO_TICKS(150));
    ok = ok && tftCmd(0x3A, &pixels, 1) && tftCmd(0x36, &rotation, 1);
    for (int i = 0; i < ROWS && ok; i++)
        ok = tftRow(i, "");
    ok = ok && tftCmd(0x29, NULL, 0);
    if (!ok) {
        ESP_LOGW(TAG, "screen: not set up");
        tft = NULL;
        return;
    }
    gpio_set_direction(TFT_BL, GPIO_MODE_OUTPUT);
    gpio_set_level(TFT_BL, 1);
    ESP_LOGI(TAG, "screen: set up");
}

// ---- CC1101 (TI datasheet SWRS061). Only the strobes reset, receive and idle are ever sent: no transmit strobe (0x35),
// no power table, and its data pins are left alone.
#define SRES 0x30
#define SRX 0x34
#define SIDLE 0x36
#define BANDS 2
static spi_device_handle_t cc;
static volatile bool listening;
static Burst bursts[BANDS];

static uint8_t ccXfer(uint8_t addr, uint8_t value, size_t n)
{
    spi_transaction_t t = {.flags = SPI_TRANS_USE_TXDATA | SPI_TRANS_USE_RXDATA, .length = n * 8, .tx_data = {addr, value}};
    return spi_device_polling_transmit(cc, &t) == ESP_OK ? t.rx_data[1] : 0;
}

static void ccTask(void *arg)
{
    // 26 MHz crystal: 315.00 and 433.92 MHz as FREQ2..0.
    static const uint8_t FREQ[BANDS][3] = {{0x0C, 0x1D, 0x8A}, {0x10, 0xB0, 0x71}};
    int band = 1, ticks = 0;
    bool rx = false;
    for (;;) {
        vTaskDelay(pdMS_TO_TICKS(5));
        if (!listening) {
            if (rx)
                ccXfer(SIDLE, 0, 1);
            rx = false;
            continue;
        }
        if (!rx || ++ticks >= 400) { // 2 s on a band
            band = !band;
            ticks = 0;
            ccXfer(SIDLE, 0, 1);
            for (int i = 0; i < 3; i++)
                ccXfer(0x0D + i, FREQ[band][i], 2);
            ccXfer(SRX, 0, 1); // calibrates itself on the way (MCSM0)
            rx = true;
        } else if (ticks > 3) { // strength settled
            int raw = ccXfer(0x34 | 0xC0, 0, 2); // RSSI, a status register
            divSample(&bursts[band], (int8_t)raw / 2 - 74, (uint32_t)(esp_timer_get_time() / 1000));
        }
    }
}

bool divRadioStart(void)
{
    spi_bus_config_t bus = {.sclk_io_num = 12, .mosi_io_num = 11, .miso_io_num = 13, .quadwp_io_num = -1, .quadhd_io_num = -1};
    spi_device_interface_config_t dev = {.clock_speed_hz = 4000000, .spics_io_num = 5, .queue_size = 1};
    if (spi_bus_initialize(SPI3_HOST, &bus, SPI_DMA_CH_AUTO) != ESP_OK || spi_bus_add_device(SPI3_HOST, &dev, &cc) != ESP_OK) {
        ESP_LOGW(TAG, "CC1101: SPI did not start");
        return false;
    }
    ccXfer(SRES, 0, 1);
    vTaskDelay(pdMS_TO_TICKS(10));
    uint8_t version = ccXfer(0x31 | 0xC0, 0, 2);
    if (version == 0 || version == 0xff) {
        ESP_LOGW(TAG, "CC1101: no answer");
        cc = NULL; // nothing to show on the screen
        return false;
    }
    // On/off keying, about 325 kHz wide, asynchronous with no output pin: only the signal strength is read.
    static const uint8_t SET[][2] = {
        {0x00, 0x2E}, {0x02, 0x2E}, {0x08, 0x32}, {0x0B, 0x06}, {0x10, 0x57}, {0x11, 0x43}, {0x12, 0x30},
        {0x18, 0x18}, {0x1B, 0x07}, {0x1C, 0x00}, {0x1D, 0x91}, {0x21, 0x56}, {0x23, 0xE9}, {0x24, 0x2A},
        {0x25, 0x00}, {0x26, 0x1F}, {0x2C, 0x81}, {0x2D, 0x35}, {0x2E, 0x09},
    };
    for (unsigned i = 0; i < sizeof SET / sizeof SET[0]; i++)
        ccXfer(SET[i][0], SET[i][1], 2);
    if (xTaskCreate(ccTask, "rfs-sub", 2560, NULL, 4, NULL) != pdPASS)
        return false;
    ESP_LOGI(TAG, "CC1101: version %02x, ready", version);
    return true;
}

void divListen(bool on) { listening = on; }

void divSignals(uint32_t out[2])
{
    for (int i = 0; i < BANDS; i++)
        out[i] = bursts[i].count;
}

void divScreen(const char *version, const char *link, bool running, unsigned wifi, unsigned ble)
{
    static int64_t at;
    static char shown[ROWS][DIV_COLS + 1];
    if (!tft || (at && esp_timer_get_time() - at < 1000000))
        return;
    at = esp_timer_get_time();
    char page[ROWS][DIV_COLS + 1] = {0};
    snprintf(page[1], sizeof page[1], " RF SENTINEL");
    snprintf(page[2], sizeof page[2], " RFS-32 %s", version);
    snprintf(page[4], sizeof page[4], " %s", running ? "RELAY RUNNING" : "RELAY PAUSED");
    if (link)
        snprintf(page[5], sizeof page[5], " LINK: %s", link);
    else {
        snprintf(page[5], sizeof page[5], " NOT LINKED");
        snprintf(page[6], sizeof page[6], " PIN 123456");
    }
    snprintf(page[8], sizeof page[8], " WIFI %u", wifi);
    snprintf(page[9], sizeof page[9], " BLE  %u", ble);
    if (cc) {
        snprintf(page[11], sizeof page[11], " 315 MHZ %u", (unsigned)bursts[0].count);
        snprintf(page[12], sizeof page[12], " 433 MHZ %u", (unsigned)bursts[1].count);
    }
    for (int i = 0; i < ROWS; i++)
        if (strcmp(page[i], shown[i]) && tftRow(i, page[i]))
            strcpy(shown[i], page[i]);
}
#endif
