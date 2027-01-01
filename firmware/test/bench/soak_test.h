// Hours on its own, part of module_test.cpp: one trouble at a time, then all of them mixed. A phone far away takes the
// packets by the app's own rules (PhoneLink.packetIn, CounterGuard). Whatever happened before, packets must arrive again
// soon after the trouble ended. SPDX-License-Identifier: GPL-3.0-only
#pragma once

enum Trouble { CALM, PHONE, OTHER_APP, BROKER, ROUTER, FLASH, SCAN_ENDS, WIFI_DEAF, BAD_CLOCK, PIECES, LOW_MEMORY, USB, HANGS, POWER_SAVING, KINDS };
static const char *const TROUBLE[] = {"nothing wrong", "a phone comes and goes", "another app's old subscription", "the broker fails", "the router is off",
    "the flash can't be written", "the Bluetooth scan ends by itself", "the WiFi driver goes deaf", "a mesh node with a wrong clock",
    "memory in pieces", "memory runs low", "the app over USB once, weeks ago", "a visit hangs", "Meshtastic's power saving"};

struct Soak { // outlives the board's restarts: kept beside its flash
    uint32_t wall, accepted, late, replayed, restarts, worst, reported, lastGood, calmFrom, ends, seen, counter;
    int kind;
    uint32_t noWifi, noBle, slow, worstSlow, worstWifi, worstBle; // seconds in a row without listening, and with WiFi on a slow processor
    bool begun, badClock, saving;
};
static const uint32_t SOAK_LIMIT = 12 * 60; // seconds: longer than the longest wait between two tries
static const uint32_t SOAK_EPOCH = 1790000000;

static void keep(const Soak &s) { emuFlash["/test/soak"] = Bytes((const char *)&s, sizeof s); }

static void begins(Soak &s, int kind)
{
    s.kind = kind;
    s.ends = s.wall + 60 + rnd() % 2400;
    switch (kind) {
    case PHONE: connect(); break;
    case OTHER_APP: emuLink.up = true; subscribe(true); break;
    case BROKER: emuNet.broker = (Broker[]){NO_TCP, SILENT, STOPS_READING, BAD_LOGIN}[rnd() % 4]; break;
    case ROUTER: emuNet.exists = false; break;
    case FLASH: emuFlashFull = true; break;
    case SCAN_ENDS: emuBle.scanning = false; s.ends = s.wall; break;
    case WIFI_DEAF: if (emuWifi.promiscuous) emuWifi.deaf = true; s.ends = s.wall; break;
    case BAD_CLOCK: s.badClock = true; s.ends = s.wall; if (!emuClock) { emuClock = SOAK_EPOCH + s.wall + 7200; emuClockQuality = RTCQualityFromNet; } break; // only a board without a clock takes it
    case PIECES: emuPiece = 15000; s.ends = s.wall; break; // for good: only a restart makes it whole
    case LOW_MEMORY: emuFreeHeap = emuTables + 50000; break;
    case USB: { static Stream usb; static concurrency::Lock l; const uint8_t c[] = {CMD_STATUS}; rfsentinelSerialIn(&usb, &l, c, 1); s.ends = s.wall; break; }
    case HANGS: emuNet.hangs = true; break;
    case POWER_SAVING: s.saving = true; emuAsRouter = rnd() % 2; powerFSM.go(rnd() % 2 ? &stateLS : &stateON); s.ends = s.wall; break;
    }
}
static void ends(Soak &s)
{
    if (s.kind == PHONE || s.kind == OTHER_APP) leave();
    emuNet.broker = ANSWERS; emuNet.exists = true; emuNet.hangs = false;
    emuFlashFull = false; emuFreeHeap = 150000;
    s.kind = CALM;
    s.calmFrom = s.wall;
}

// One power-on, until the board restarts itself or [until] (seconds). [only]: a single kind of trouble, KINDS: any.
static bool soakBoot(int only, uint32_t until, uint32_t seed)
{
    return power([&] {
        Soak s = {};
        Bytes was = emuFlash["/test/soak"];
        if (was.size() == sizeof s) memcpy(&s, was.data(), sizeof s);
        for (uint32_t i = 0; i < seed * 7 + s.restarts * 13; i++) rnd();
        boot();
        if (!s.begun) {
            s.begun = true;
            connect(); giveSetup(setup(RULES)); giveNet(netSetup(true) + Bytes(1, 6));
            if (only != BAD_CLOCK) emuClock = SOAK_EPOCH;
            run(300); leave();
        }
        if (s.saving) powerFSM.go(&stateON);
        if (s.badClock) { emuClock = SOAK_EPOCH + s.wall + 7200; emuClockQuality = RTCQualityFromNet; }
        uint32_t next = s.wall + 600 + rnd() % 1800;
        while (s.wall < until && !rebootAtMsec) {
            for (int i = 0; i < 3; i++) air(mgmt(0x80, rnd() % 60, rnd() % 30 ? "net" : "camera"));
            if (rnd() % 4 == 0) advert(rnd() % 40, "\x04\x09" "tag");
            size_t n = emuNet.published.size();
            uint32_t from = emuNow;
            powerFSM.time();
            bool asleep = powerFSM.at == &stateLS;
            if (asleep) emuNow += 1000; // nothing runs
            else run(1000);
            uint32_t sec = (emuNow - from + 500) / 1000;
            s.wall += sec;
            if (emuClock) emuClock += sec;
            for (; n < emuNet.published.size(); n++) { // what the app does with it
                Bytes b = unseal(emuNet.published[n]);
                uint32_t time = b.size() < 5 ? 1 : counterOf(Bytes(14, 0) + b.substr(1, 4)), c = counterOf(emuNet.published[n]);
                int64_t off = (int64_t)time - (SOAK_EPOCH + s.wall);
                bool newer = c > s.counter;
                if (time && (off > 900 || off < -900)) { s.late++; continue; }
                if (newer) s.counter = c;
                if (!time && !newer) { s.replayed++; continue; }
                s.accepted++;
                s.lastGood = s.wall;
            }
            bool visiting = emuTask.alive;
            s.noWifi = !asleep && (visiting || (emuWifi.promiscuous && !emuWifi.deaf)) ? 0 : s.noWifi + sec;
            s.noBle = !asleep && emuBle.scanning ? 0 : s.noBle + sec;
            s.slow = (visiting || emuWifi.promiscuous) && emuMhz < 240 ? s.slow + sec : 0;
            s.worstSlow = std::max(s.worstSlow, s.slow); s.worstWifi = std::max(s.worstWifi, s.noWifi); s.worstBle = std::max(s.worstBle, s.noBle);
            if (emuNet.published.size() > 500) { emuNet.published.clear(); emuSent.clear(); got.clear(); }
            if (s.kind == CALM && !(s.wall < s.ends)) {
                uint32_t silent = s.wall - std::max(s.lastGood, s.calmFrom);
                s.worst = std::max(s.worst, silent);
                if (silent > SOAK_LIMIT && !s.reported) {
                    s.reported = s.wall;
                    Bytes i = info();
                    size_t at = i.find("netst=");
                    printf("    silent since hour %.1f: %s, WiFi %s%s, Bluetooth %s, %u dropped for their time\n", std::max(s.lastGood, s.calmFrom) / 3600.0,
                           i.substr(at, i.find(';', at) - at).c_str(), emuWifi.promiscuous ? "on" : "off", emuWifi.deaf ? " but deaf" : "", emuBle.scanning ? "on" : "off", s.late);
                }
            } else if (s.kind != CALM && s.wall >= s.ends) {
                ends(s);
                next = s.wall + 1200 + rnd() % 3600;
            }
            if (s.kind == CALM && only != CALM && s.wall >= next) {
                begins(s, only < KINDS ? only : 1 + rnd() % (KINDS - 1));
                next = s.wall + 1200 + rnd() % 3600;
                if (only == USB) { run(60000); emuNow += 0x80000000u; }
            }
        }
        if (rebootAtMsec) { // a restart takes ten seconds and mends the radios and the heap
            s.restarts++;
            s.wall += 10;
            if (s.kind == PHONE || s.kind == OTHER_APP || s.kind == HANGS || s.kind == LOW_MEMORY) s.kind = CALM, s.calmFrom = s.wall;
        }
        keep(s);
        fflush(stdout);
        _exit((saveFlash(), fails ? 1 : 0)); // the network task may be in the middle of something
    });
}
static bool soak(int only, int hours, uint32_t seed = 1)
{
    unlink(flashFile.c_str());
    bool ok = true;
    Soak s = {};
    while (ok && s.wall < hours * 3600u && s.restarts < 200) {
        ok &= soakBoot(only, hours * 3600, seed);
        emuFlash.clear(); loadFlash();
        memcpy(&s, emuFlash["/test/soak"].data(), sizeof s);
    }
    emuFlash.clear();
    bool good = ok && s.worst <= SOAK_LIMIT && s.worstWifi <= SOAK_LIMIT && s.worstBle <= SOAK_LIMIT && s.worstSlow < 15;
    printf("    %s %-36s %3d h: %5u packets taken, %u dropped for their time, %u for their number, %u restarts, longest silence %.0f min, not listening to WiFi %.0f, Bluetooth %.0f, %u s on a slow processor\n", good ? "ok  " : "BAD ",
           only < KINDS ? TROUBLE[only] : "all of it", hours, s.accepted, s.late, s.replayed, s.restarts, s.worst / 60.0, s.worstWifi / 60.0, s.worstBle / 60.0, s.worstSlow);
    return good;
}
// Four at a time, each with its own flash.
static bool days()
{
    bool ok = true;
    int running = 0, st;
    const Bytes flash = flashFile;
    for (int i = 0; i < KINDS + 8 || running; ) {
        if (i < KINDS + 8 && running < 4) {
            fflush(stdout);
            if (!fork()) {
                flashFile = flash + std::to_string(i);
                bool good = i < KINDS ? soak(i, 24) : soak(KINDS, 48, i - KINDS + 1);
                unlink(flashFile.c_str());
                fflush(stdout);
                _exit(!good);
            }
            i++, running++;
        } else {
            wait(&st);
            ok &= !st, running--;
        }
    }
    return ok;
}
