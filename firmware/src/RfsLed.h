// Alert flash for RFS-32 Mesh: three short flashes on every LED the Meshtastic board defines
// (power, notification, user LEDs, NeoPixel), on a task of its own so nothing waits for it.
#pragma once

namespace rfsled
{
void flash();
}
