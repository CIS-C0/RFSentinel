// Checks c5/src/div_logic.h on a computer. Any C11 compiler:
//   gcc -std=c11 -o div_test firmware/test/div_test.c && ./div_test
// SPDX-License-Identifier: GPL-3.0-only
#include "../c5/src/div_logic.h"
#include <stdio.h>
#include <stdlib.h>

#define CHECK(x) do { if (!(x)) { printf("FAILED line %d: %s\n", __LINE__, #x); exit(1); } } while (0)

int main(void)
{
    CHECK(sizeof DIV_FONT / 5 == sizeof DIV_CHARS - 1);
    static uint16_t px[DIV_COLS * 12 * DIV_ROW_H];
    divRow("RF SENTINEL 0.5.0: ABCDEFGHIJKLMNOP", px); // longer than a row: cut
    for (int y = 0; y < 14; y += 2) { // to look at
        for (int x = 0; x < 132; x += 2)
            putchar(px[y * DIV_COLS * 12 + x] ? '#' : ' ');
        putchar('\n');
    }

    Burst b = {0};
    uint32_t t = 0;
    for (int i = 0; i < 2000; i++, t += 5)
        divSample(&b, -105 + i % 5, t);
    CHECK(b.count == 0); // noise alone
    for (int press = 0; press < 3; press++) {
        for (int i = 0; i < 100; i++, t += 5)
            divSample(&b, i % 12 < 8 ? -60 : -104, t); // a remote repeating its frame
        for (int i = 0; i < 400; i++, t += 5)
            divSample(&b, -104, t);
    }
    CHECK(b.count == 3);
    for (int i = 0; i < 20000; i++, t += 5)
        divSample(&b, -60, t);
    CHECK(b.count == 4 && !b.on); // a carrier that stays is counted once, then is the noise
    puts("div: OK");
    return 0;
}
