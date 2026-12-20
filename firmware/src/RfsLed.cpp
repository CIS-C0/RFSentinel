#include "RfsLed.h"
#include "configuration.h"

#if defined(ARCH_ESP32)
#include <Arduino.h>
#include <atomic>
#ifdef HAS_NEOPIXEL
#include <Adafruit_NeoPixel.h>
#endif

namespace rfsled
{
namespace
{
std::atomic<bool> busy{false};

void pins(bool on)
{
    auto set = [on](int pin, int onLevel) {
        pinMode(pin, OUTPUT);
        digitalWrite(pin, on ? onLevel : !onLevel);
    };
#ifdef LED_POWER
    set(LED_POWER, LED_STATE_ON);
#endif
#ifdef LED_NOTIFICATION
    set(LED_NOTIFICATION, LED_STATE_ON);
#endif
#ifdef LED_PIN
    set(LED_PIN, LED_STATE_ON);
#endif
#ifdef PIN_LED1
    set(PIN_LED1, LED_STATE_ON);
#endif
#ifdef PIN_LED2
    set(PIN_LED2, LED_STATE_ON);
#endif
#ifdef PIN_LED3
    set(PIN_LED3, LED_STATE_ON);
#endif
#ifdef HAS_NEOPIXEL
    static Adafruit_NeoPixel px(NEOPIXEL_COUNT, NEOPIXEL_DATA, NEOPIXEL_TYPE);
    static bool begun = false;
    if (!begun) {
        px.begin();
        begun = true;
    }
    px.fill(on ? px.Color(60, 0, 0) : 0, 0, NEOPIXEL_COUNT);
    px.show();
#endif
}

void run(void *)
{
    for (int i = 0; i < 3; i++) {
        pins(true);
        vTaskDelay(pdMS_TO_TICKS(150));
        pins(false);
        vTaskDelay(pdMS_TO_TICKS(150));
    }
#ifdef LED_POWER
    digitalWrite(LED_POWER, LED_STATE_ON); // Meshtastic keeps the power LED on; its status module takes over again
#endif
    busy = false;
    vTaskDelete(nullptr);
}
} // namespace

void flash()
{
    bool idle = false;
    if (busy.compare_exchange_strong(idle, true) && xTaskCreate(run, "rfs-led", 2048, nullptr, 1, nullptr) != pdPASS)
        busy = false;
}
} // namespace rfsled
#else
namespace rfsled
{
void flash() {}
}
#endif
