// SPDX-License-Identifier: GPL-3.0-only
#include "div.h"

#ifdef RFS_BOARD_DIV
#include "driver/gpio.h"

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
#endif
