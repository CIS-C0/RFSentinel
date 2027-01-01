// Runs the board module (src/RFSentinelModule.cpp, src/RfsAlone.cpp) on a computer, on fake radios and flash, under
// sanitizers. Each power-on is its own process; flash lives in a file in between.   python3 firmware/test/bench.py host
// SPDX-License-Identifier: GPL-3.0-only
#include "mesh_fakes.h"
#include <algorithm>
#include <fstream>
#include <mbedtls/gcm.h>
#include <set>
#include <sstream>
#include <sys/wait.h>
#include <thread>
#include <unistd.h>
#define private public
#define protected public
#include "RFSentinelModule.h"
#undef private
#undef protected
#include "RfsLed.h"
static std::atomic<int> ledFlashes;
namespace rfsled { void flash() { ledFlashes++; } }
uint32_t rebootAtMsec;
#include "RFSentinelModule.cpp"
#include "RfsAlone.cpp"
#include "RfsNet.cpp"

typedef std::string Bytes;
static Bytes flashFile;
static int fails;
#define CHECK(x) do { if (!(x)) { printf("    line %d: %s\n", __LINE__, #x); fails++; } } while (0)

static uint32_t rnd() { static uint32_t s = 2463534242u; s ^= s << 13; s ^= s >> 17; s ^= s << 5; return s; }

static void saveFlash()
{
    std::ofstream f(flashFile, std::ios::binary);
    for (auto &e : emuFlash) {
        uint32_t n[2] = {(uint32_t)e.first.size(), (uint32_t)e.second.size()};
        f.write((char *)n, 8);
        f << e.first << e.second;
    }
}
static void loadFlash()
{
    std::ifstream f(flashFile, std::ios::binary);
    uint32_t n[2];
    while (f.read((char *)n, 8)) {
        Bytes k(n[0], 0), v(n[1], 0);
        f.read(&k[0], n[0]);
        f.read(&v[0], n[1]);
        emuFlash[k] = v;
    }
}
// One power-on. True when nothing crashed and every check held.
static bool power(std::function<void()> body)
{
    fflush(stdout);
    pid_t p = fork();
    if (!p) {
        loadFlash();
        try { body(); } catch (PowerCut &) {}
        saveFlash();
        fflush(stdout);
        _exit(fails ? 1 : 0);
    }
    int st;
    waitpid(p, &st, 0);
    if (st && !(WIFEXITED(st) && WEXITSTATUS(st) == 1 && true))
        printf("    the board crashed (status %x)\n", st);
    return st == 0;
}

// ---- The board and its phone.
static RFSentinelModule *board;
static NimBLEServer bleServer;
static NimBLECharacteristic *control, *infoChr;
static std::vector<Bytes> got; // records the phone received
static uint32_t timerAt;

static void take(const uint8_t *p, size_t n)
{
    size_t at = 0;
    while (at + 3 <= n) {
        size_t len = 3 + p[at + 1] + (p[at + 2] << 8);
        if (at + len > n)
            break;
        got.push_back(Bytes((const char *)p + at, len));
        at += len;
    }
    CHECK(at == n); // whole records only
}
static void boot()
{
    emuMicros = [] { // as on the board: doesn't wrap when millis() does
        static std::mutex m;
        static int64_t ms;
        std::lock_guard<std::mutex> g(m);
        return (ms += (uint32_t)(millis() - (uint32_t)ms)) * 1000;
    };
    board = new RFSentinelModule();
    rfsentinelBleSetup(&bleServer);
    control = bleServer.svc.chr[RFS_CONTROL_UUID];
    infoChr = bleServer.svc.chr[RFS_INFO_UUID];
    framesChr->sent = take;
}
static void turn()
{
    int32_t wait = board->runOnce();
    CHECK(wait >= 0);
    emuNow += wait > 0 ? wait : 1;
    emuTasks();
    EmuTimer *t = emuTimer;
    if (t && t->on && emuNow - timerAt >= t->period) {
        timerAt = emuNow;
        t->fn(t);
    }
}
static void run(uint32_t ms) { for (uint32_t t = emuNow; emuNow - t < ms;) turn(); }
static ble_gap_conn_desc desc{1, 24, 0, {true}};
static void write(const Bytes &b)
{
    emuInBleTask = true;
    control->setValue((const uint8_t *)b.data(), b.size());
    control->cb->onWrite(control, &desc);
    emuInBleTask = false;
}
static void subscribe(bool on) { framesChr->subscribed = on; framesChr->cb->onSubscribe(framesChr, &desc, on); }
static const Bytes CONFIG("\x01\x07\x0f\xff\x1f", 5);
static void connect() { emuLink.up = true; subscribe(true); write(CONFIG); }
static void leave() { subscribe(false); emuLink.up = false; }
static Bytes info() { infoChr->cb->onRead(infoChr); return Bytes(infoChr->value.begin(), infoChr->value.end()); }
static bool has(const Bytes &s, const Bytes &t) { return s.find(t) != Bytes::npos; }
static int count(uint8_t type, const Bytes &t = "") { int n = 0; for (auto &r : got) n += (uint8_t)r[0] == type && has(r, t); return n; }

static Bytes mgmt(int fc, int who, const Bytes &ssid)
{
    Bytes f(24, 0);
    f[0] = (char)fc;
    const uint8_t mac[6] = {2, 1, 2, (uint8_t)(who >> 16), (uint8_t)(who >> 8), (uint8_t)who};
    for (int i = 0; i < 6; i++) { f[4 + i] = (char)0xff; f[10 + i] = f[16 + i] = (char)mac[i]; }
    if (fc != 0x40) f += Bytes(12, 0);
    return f + Bytes(1, 0) + Bytes(1, (char)ssid.size()) + ssid;
}
static void air(const Bytes &f, int rssi = -50) { emuWifiFrame((const uint8_t *)f.data(), f.size(), rssi); }
static void advert(int who, const Bytes &ad, int rssi = -60)
{
    uint8_t mac[6] = {(uint8_t)who, (uint8_t)(who >> 8), 3, 4, 5, 0xc2};
    emuAdvert(mac, (const uint8_t *)ad.data(), ad.size(), rssi);
}

struct R { int kind; const char *pat; const char *label; };
static Bytes str(const Bytes &s) { return Bytes(1, (char)s.size()) + s; }
static Bytes setup(std::vector<R> rs, bool isLive = true, int filler = 0)
{
    Bytes b("\1\1", 2);
    b += Bytes(32, 'k') + "GRP1" + Bytes(32, 'c') + str("Board") + Bytes(1, 1) + str("CAMERA");
    size_t n = rs.size() + filler;
    b += (char)n;
    b += (char)(n >> 8);
    for (auto &r : rs) b += Bytes(1, (char)r.kind) + Bytes("\x50\0", 2) + str(r.pat) + str(r.label);
    for (int i = 0; i < filler; i++) {
        char p[13];
        snprintf(p, sizeof p, "FE%04X", i);
        b += Bytes("\1\x50\0", 3) + str(p) + str("filler rule");
    }
    return isLive ? b + Bytes("\2\1\2", 3) : b;
}
static void giveSetup(const Bytes &s)
{
    for (size_t off = 0; off < s.size(); off += 400) {
        const uint8_t h[5] = {CMD_ALONE, (uint8_t)off, (uint8_t)(off >> 8), (uint8_t)s.size(), (uint8_t)(s.size() >> 8)};
        write(Bytes((const char *)h, 5) + s.substr(off, 400));
    }
}
static const std::vector<R> RULES = {{1, "020102AA", "Prefix"}, {2, "cam", "Name"}};
static uint32_t hashOf(const Bytes &s) { return rfsalone::fnv((const uint8_t *)s.data(), s.size()); }

// Opens a packet the way the app does; returns its body, "" when it can't be opened.
static Bytes unseal(const Bytes &p)
{
    if (p.size() < 34) return "";
    Bytes out(p.size() - 34, 0), key(32, 'k');
    const uint8_t *b = (const uint8_t *)p.data();
    mbedtls_gcm_context g;
    mbedtls_gcm_init(&g);
    mbedtls_gcm_setkey(&g, MBEDTLS_CIPHER_ID_AES, (const uint8_t *)key.data(), 256);
    int rc = mbedtls_gcm_auth_decrypt(&g, out.size(), b + 6, 12, b, 18, b + p.size() - 16, 16, b + 18, (uint8_t *)&out[0]);
    mbedtls_gcm_free(&g);
    return rc ? "" : out;
}
static uint32_t counterOf(const Bytes &p) { const uint8_t *b = (const uint8_t *)p.data() + 14; return (uint32_t)b[0] << 24 | b[1] << 16 | b[2] << 8 | b[3]; }

static Bytes goldenDir;
static bool goldenWrite;
static Bytes hexOf(const Bytes &b) { Bytes s; char c[3]; for (uint8_t x : b) { snprintf(c, 3, "%02x", x); s += c; } return s; }
static Bytes unhex(const Bytes &s) { Bytes b; for (size_t i = 0; i + 1 < s.size(); i += 2) b += (char)std::stoi(s.substr(i, 2), nullptr, 16); return b; }
#include "control_test.h"
#include "soak_test.h"

// ---- Tests.
static bool probeNames()
{
    return power([] {
        boot(); connect(); run(200);
        for (int k = 0; k < 3; k++)
            for (auto n : {"home", "work", "cafe"}) air(mgmt(0x40, 1, n));
        run(300);
        CHECK(count(REC_WIFI, "home") == 1 && count(REC_WIFI, "work") == 1 && count(REC_WIFI, "cafe") == 1);
    });
}
static bool refusedByQueue()
{
    return power([] {
        boot(); connect(); run(200);
        for (int k = 0; !dropped; k++) air(mgmt(0x80, 1000 + k, Bytes(32, 'x')));
        while (true) { uint32_t was = dropped; air(mgmt(0x80, 900000 + rnd() % 90000, "")); if (dropped != was) break; } // not even a short one
        air(mgmt(0x80, 7, "late"));
        advert(7, "\x05\x09late");
        run(900);
        air(mgmt(0x80, 7, "late"));
        advert(7, "\x05\x09late");
        run(100);
        CHECK(count(REC_WIFI, "late") == 1);
        CHECK(count(REC_BLE, "late") == 1);
    });
}
static bool windows()
{
    return power([] {
        boot(); connect(); run(200);
        for (uint32_t t = emuNow; emuNow - t < 9000;) { air(mgmt(0x80, 1, "net")); air(mgmt(0xc0, 2, "")); advert(3, "\x04\x09tag"); turn(); }
        run(100);
        int net = count(REC_WIFI, "net"), tag = count(REC_BLE, "tag"), deauth = count(REC_WIFI) - net;
        CHECK(net == 2);
        CHECK(tag >= 4 && tag <= 5);
        CHECK(deauth >= 70 && deauth <= 91);
    });
}
// An app that knows level records: a frame or an advert once, then only its sender's level, often; everything again for a new link.
static const Bytes LEVELS("\x01\x17\x0f\xff\x1f", 5), FRESH("\x01\x37\x0f\xff\x1f", 5);
static bool levelRecords()
{
    return power([] {
        boot(); emuLink.up = true; subscribe(true); write(FRESH); run(200);
        auto listen = [](uint32_t ms) {
            got.clear();
            for (uint32_t t = emuNow; emuNow - t < ms; turn()) {
                air(mgmt(0x80, 1, "net"), -41); air(mgmt(0xc0, 2, ""), -42); advert(3, "\x04\x09tag", -43);
            }
            run(50);
        };
        listen(9000);
        const int most = 9000 / (LEVEL_MS - 16) + 2, least = 9000 / (LEVEL_MS + 40);
        int wifi = count(REC_WIFI_LEVEL, Bytes("\2\1\2\0\0\1\xd7", 7)), ble = count(REC_BLE_LEVEL, Bytes("\3\0\3\4\5\xc2\xd5", 7));
        CHECK(count(REC_WIFI, "net") == 1 && count(REC_BLE, "tag") == 1);
        CHECK(wifi >= least && wifi <= most && ble >= least && ble <= most);
        CHECK(wifi == count(REC_WIFI_LEVEL) && ble == count(REC_BLE_LEVEL)); // none for a deauth, often sent in someone else's name
        CHECK(count(REC_WIFI) >= 70);
        listen(4000);
        CHECK(count(REC_WIFI, "net") == 1 && count(REC_BLE, "tag") == 1); // whole again after ten seconds
        write(LEVELS); listen(1000);
        CHECK(count(REC_WIFI, "net") == 0 && count(REC_BLE, "tag") == 0); // the same link repeats its config
        write(FRESH); listen(1000);
        CHECK(count(REC_WIFI, "net") == 1 && count(REC_BLE, "tag") == 1); // the app started again: it has nothing
        leave(); run(500); emuLink.up = true; subscribe(true); write(LEVELS); run(50); listen(1000);
        CHECK(count(REC_WIFI, "net") == 1 && count(REC_BLE, "tag") == 1);
        write(CONFIG); run(50); listen(4000);
        CHECK(count(REC_WIFI_LEVEL) == 0 && count(REC_BLE_LEVEL) == 0); // an older app gets none
    });
}
static bool crowdedLink()
{
    return power([] {
        boot(); emuLink.up = true; subscribe(true); write(FRESH); run(200);
        air(mgmt(0x80, 1, "old")); run(11000);
        got.clear();
        for (int i = 0; waiting <= CROWDED_BYTES; i++) air(mgmt(0x80, 1000 + i, Bytes(32, 'x')));
        air(mgmt(0x80, 1, "old"));  // due again, but known
        air(mgmt(0x80, 9, "new"));
        run(2000);
        CHECK(waiting == 0);
        CHECK(count(REC_WIFI, "old") == 0 && count(REC_WIFI, "new") == 1);
        air(mgmt(0x80, 1, "old")); run(100);
        CHECK(count(REC_WIFI, "old") == 1);
    });
}
static bool linkPace()
{
    return power([] {
        boot(); emuLink.itvl = 40; connect(); run(100);
        CHECK(emuLink.itvl == PACE_MAX && emuLink.latency == LINK_SKIPS); // at once, not after five seconds
        emuLink.itvl = 40; run(6000);
        CHECK(emuLink.itvl == PACE_MAX); // Meshtastic slowed it down
        write("\x02"); run(500);
        CHECK(emuLink.itvl == 40 && emuLink.latency == 2); // paused: Meshtastic's pace again
    });
}
static bool hopWhileStopping()
{
    return power([] {
        boot(); connect(); run(1000);
        CHECK(emuWifi.promiscuous);
        std::atomic<bool> stop{false};
        std::thread timerTask([&] { while (!stop) { EmuTimer *t = emuTimer; if (t && t->on) t->fn(t); } }); // its own task on a real board
        for (int i = 0; i < 300; i++) { leave(); run(300); connect(); run(100); }
        stop = true;
        timerTask.join();
        CHECK(emuWifi.setChannelAfterStop == 0);
    });
}
static bool hopMask()
{
    return power([] {
        boot(); connect(); write(Bytes("\x01\x03\x0f\x21\x04", 5)); run(600); // channels 1, 6, 11
        std::set<int> heard;
        for (uint32_t t = emuNow; emuNow - t < 1000;) { turn(); heard.insert(emuWifi.channel); }
        CHECK(heard == (std::set<int>{1, 6, 11}));
    });
}
static bool wifiRetry()
{
    return power([] { emuWifi.failInits = 1; boot(); connect(); run(60000); CHECK(emuWifi.promiscuous); });
}
static bool scanStopInCallback()
{
    return power([] {
        boot(); connect(); run(500);
        emuBle.inCallback = true; // the Bluetooth task is inside onResult
        leave(); run(1000);
        CHECK(!emuBle.scanning);
        connect(); run(1000);
        CHECK(emuBle.scanning);
    });
}
static bool bluetoothOff()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(500);
        CHECK(rfsalone::on());
        rfsentinelBleTeardown();
        emuBle.up = false; emuLink.up = false;
        int w = emuWifi.inits;
        run(20000);
        CHECK(emuBle.startsAfterDeinit == 0 && emuWifi.inits == w && !emuWifi.promiscuous);
    });
}
static bool clockTask()
{
    return power([] {
        boot(); emuLink.up = true; subscribe(true); write(CONFIG + Bytes("\x80\x43\x6d\x6a", 4)); run(500);
        CHECK(emuClock == 0x6a6d4380u && emuClockSets == 1 && emuClockSetsInBle == 0);
    });
}
static bool details()
{
    return power([] {
        emuReset = ESP_RST_TASK_WDT;
        boot(); connect(); run(300);
        Bytes t = info();
        CHECK(has(t, "reset=6;") && count(REC_NOTE, "last start: task watchdog") == 1);
        CHECK(has(t, "rfs=1;fw=") && has(t, "state=off;sent=0;boots=1;") && t.size() < 200);
        got.clear(); write("\x04"); run(300);
        CHECK(count(REC_INFO, t) == 1);
    });
}
static bool usb()
{
    return power([] {
        boot();
        Stream s;
        concurrency::Lock l;
        turn(); rfsentinelSerialIn(&s, &l, (const uint8_t *)CONFIG.data(), 5); run(1000);
        for (int i = 0; i < 50; i++) { air(mgmt(0x80, i, "usbnet")); turn(); }
        run(2000);
        size_t at = 0;
        while (at + 4 <= s.out.size()) {
            CHECK(s.out.compare(at, 2, "\x94\xc5") == 0);
            size_t n = (uint8_t)s.out[at + 2] << 8 | (uint8_t)s.out[at + 3];
            take((const uint8_t *)s.out.data() + at + 4, n);
            at += 4 + n;
        }
        CHECK(at == s.out.size() && count(REC_WIFI, "usbnet") == 50);
        s.room = 0; size_t was = s.out.size(); run(3000);
        CHECK(s.out.size() == was); // nobody reads: nothing is written, nothing waits
        s.room = 1000; run(45000);
        CHECK(!emuWifi.promiscuous && !emuBle.scanning);
    });
}
static bool region()
{
    bool a = power([] {
        config.lora.region = 0;
        boot(); connect(); giveSetup(setup(RULES)); run(500);
        CHECK(has(info(), "state=noregion;")); // said while the phone is there, not only once it left
        leave(); run(1000);
        for (int i = 0; i < 20; i++) { air(mgmt(0x80, i, "net")); run(500); }
        CHECK(has(info(), "state=noregion;sent=0;") && emuSent.empty());
    });
    return a & power([] { // Meshtastic restarted with a region; no phone, no clock
        boot(); run(100);
        for (int i = 0; i < 30; i++) { air(mgmt(0x80, i, i ? "net" : "my camera")); run(1000); }
        CHECK(has(info(), "state=sending;") && has(info(), "boots=2;") && !emuSent.empty() && emuNodeDb.saves == 1);
        CHECK(channels.c[1].role == meshtastic_Channel_Role_SECONDARY && !strcmp(channels.c[1].settings.name, "RFSentinel"));
        Bytes b = emuSent.empty() ? "" : unseal(emuSent[0].payload);
        CHECK(has(b, "my camera") && has(b, "CAMERA") && emuSent[0].hops == 2);
    }) & power([] { // more than one packet of strong ordinary devices, then one weak match: the match is in the first packet
        boot(); run(100);
        for (int i = 1; i <= 30; i++) air(mgmt(0x80, i, "net"), -35);
        air(mgmt(0x80, 99, "my camera"), -90);
        run(10000);
        Bytes b = emuSent.empty() ? "" : unseal(emuSent[0].payload);
        CHECK(has(b, "my camera") && has(b, "CAMERA") && has(b, "net"));
    });
}
static bool phoneStorm()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(500);
        for (int i = 0; i < 200; i++) {
            leave(); run(rnd() % 900 + 300);
            if (rnd() % 3 == 0) { emuLink.up = true; subscribe(true); run(rnd() % 400); leave(); }
            connect();
            if (rnd() % 2) { Bytes s = setup(RULES, true, 60); write(Bytes("\x05\0\0", 3) + (char)s.size() + (char)(s.size() >> 8) + s.substr(0, rnd() % 400)); } // gone mid-setup
            run(rnd() % 500);
        }
        leave(); run(1000);
        CHECK(rfsalone::on() && emuWifi.promiscuous && emuBle.scanning);
        emuLink.up = true; subscribe(true); run(1000); // the Meshtastic app alone: the old subscription comes back
        CHECK(emuWifi.promiscuous && emuBle.scanning);
    });
}
static bool powerCutInSetup()
{
    Bytes a = setup(RULES), b = setup(RULES, true, 200);
    bool ok = power([&] { boot(); connect(); giveSetup(a); run(500); });
    for (int cut : {0, 1, 11, 12, 13, 100, 1000, (int)b.size() - 1, (int)b.size(), (int)b.size() + 3}) {
        ok &= power([&] { boot(); connect(); turn(); emuFlashCut = cut; giveSetup(cut % 2 ? a : b); run(500); });
        ok &= power([&] { boot(); turn(); CHECK(rfsalone::on() && (rfsalone::setupHash() == hashOf(a) || rfsalone::setupHash() == hashOf(b))); });
    }
    return ok;
}
static bool nonces()
{
    bool ok = power([] { boot(); connect(); giveSetup(setup(RULES)); run(500); });
    Bytes log = flashFile + ".ctr";
    unlink(log.c_str());
    ok &= power([] { boot(); connect(); giveNet(netSetup()); run(300); }); // both ways out share the numbers
    for (int k = 0; k < 12; k++)
        ok &= power([&] {
            boot();
            try {
                for (int i = 0; i < 100 + k * 37; i++) {
                    if (i == 80) emuFlashCut = k % 3 ? k : -1;
                    air(mgmt(0x80, rnd() & 0xffffff, "n"));
                    run(4000);
                }
            } catch (PowerCut &) {}
            std::ofstream f(log, std::ios::app);
            for (auto &s : emuSent) f << counterOf(s.payload) << "\n";
            for (auto &s : emuNet.published) f << counterOf(s) << "\n";
            CHECK(k < 5 || !emuNet.published.empty() || k % 3);
        });
    std::ifstream f(log);
    std::set<uint32_t> all;
    uint32_t c;
    size_t n = 0;
    while (f >> c) { n++; all.insert(c); }
    if (n < 300 || all.size() != n) printf("    %zu packets, %zu numbers\n", n, all.size());
    return ok && n >= 300 && all.size() == n;
}
static bool sixtyDays()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(500); leave();
        size_t last = 0;
        for (int d = 0; d < 60; d++) {
            for (int i = 0; i < 40; i++) { air(mgmt(0x80, i % 25, "net")); advert(i % 25, "\x04\x09tag"); run(1500); }
            CHECK(emuSent.size() > last && emuWifi.promiscuous && emuBle.scanning);
            last = emuSent.size();
            emuNow += 86400000u - 60000u;
        }
        for (size_t i = 1; i < emuSent.size(); i++) CHECK(emuSent[i].at - emuSent[i - 1].at >= rfsplan::MIN_GAP_MS);
    });
}
static bool littleMemory()
{
    return power([] { // what an ESP32-S3 without PSRAM has beside a 10.8 KB setup
        emuWifiTakes = 50000; emuFreeHeap = 57200;
        boot(); connect(); run(500); giveSetup(setup(RULES)); run(500);
        CHECK(emuWifi.promiscuous && has(info(), "state=waiting;")); // waits on flash: the relay goes on
        leave(); run(30000);
        CHECK(emuWifi.promiscuous && rfsalone::on() && !has(info(), "state=waiting;") && !has(info(), "state=nowifi;")); // smaller tables, WiFi kept
        air(mgmt(0x80, 1, "camera")); run(20000);
        CHECK(!emuSent.empty());
        connect(); run(1500);
        CHECK(emuWifi.promiscuous && has(info(), "state=waiting;") && !has(info(), "alone=0;")); // gives its memory back while the phone listens
        emuFreeHeap = 51200; leave(); run(30000);
        CHECK(!emuWifi.promiscuous && rfsalone::on() && has(info(), "state=nowifi;")); // and it says so when nothing is left to give
        emuFreeHeap = 57200; run(20000);
        CHECK(emuWifi.promiscuous && !has(info(), "state=nowifi;"));
        emuFreeHeap = 150000; connect(); run(200); leave(); run(200);
        CHECK(rfsalone::on());
        emuFreeHeap = 57200; connect(); run(100);
        CHECK(has(info(), "state=waiting;")); // the phone is back within a second: the old setup makes room before the new one comes
    });
}
static bool sendsAndListens()
{
    return power([] { // without PSRAM, beside a broker: what is room enough for a visit is room enough to listen again
        emuWifiTakes = 50000; emuFreeHeap = 64000;
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave();
        for (int i = 0; i < 1800; i++) { air(mgmt(0x80, 1, "camera")); run(1000); }
        CHECK(emuNet.published.size() > 5 && has(info(), "netst=ok;"));
        CHECK(emuWifi.promiscuous && !has(info(), "state=nowifi;"));
    });
}
static bool limits()
{
    return power([] {
        auto cameras = [] { for (int i = 0; i < 30; i++) { air(mgmt(0x80, i, "camera")); run(1000); } };
        boot(); connect(); giveSetup(setup(RULES)); run(500); leave(); run(500);
        emuAir.util = 41; cameras();
        CHECK(emuSent.empty() && has(info(), "state=busy;"));
        emuAir.util = 0; emuRegion.dutyCycle = 10; emuAir.tx = 9.5f; cameras();
        CHECK(emuSent.empty());
        emuAir.tx = 1; cameras();
        CHECK(!emuSent.empty());
        connect(); giveSetup(Bytes("\1\0", 2)); run(500);
        CHECK(has(info(), "alone=0;") && has(info(), "state=off;"));
        emuNoMemory = true; giveSetup(setup(RULES)); run(500);
        CHECK(has(info(), "state=waiting;"));
        leave(); run(15000);
        CHECK(has(info(), "state=nomemory;") && !rfsalone::on());
        emuNoMemory = false; run(11000); // it starts by itself once there is room
        CHECK(!has(info(), "state=nomemory;") && !has(info(), "alone=0;") && rfsalone::on());
        connect(); emuNoMemory = true; giveSetup(Bytes("\1\0", 2)); run(500); giveSetup(setup(RULES)); run(500);
        CHECK(has(info(), "state=waiting;"));
        giveSetup(Bytes("\1\1broken", 8)); run(500); // refused: the one that waits stays
    }) && power([] { // kept on flash: a restart is enough too
        boot(); connect(); run(500);
        CHECK(!has(info(), "state=nomemory;") && !has(info(), "alone=0;") && rfsalone::on());
        giveSetup(Bytes("\1\0", 2)); run(11000); // taken away: it stays off
        CHECK(has(info(), "state=off;"));
    });
}
static bool hostile()
{
    return power([] {
        boot(); connect(); run(300);
        const Bytes good = setup({{1, "020102", "P"}, {2, "cam", "N"}, {3, "abc", "S"}, {4, "home", "Q"}, {5, "exact", "E"}, {0x81, "0203AA", ""}, {1, "02010203040506", "long"}});
        for (int i = 0; i < 60000; i++) {
            Bytes b(rnd() % 80, 0);
            for (auto &c : b) c = (char)rnd();
            switch (rnd() % 8) {
            case 0: if (!b.empty()) b[0] = rnd() % 10; write(b); break;
            case 1: {
                Bytes s = good;
                for (int k = rnd() % 6; k >= 0; k--) s[rnd() % s.size()] = (char)rnd();
                if (rnd() % 2) s.resize(2 + rnd() % (s.size() - 1));
                giveSetup(s);
                break;
            }
            case 2: giveSetup(good); break;
            case 3: {
                Bytes f = mgmt((rnd() % 16) << 4 | (rnd() % 4) << 2, rnd() % 50, "camera") + b;
                if (rnd() % 3 == 0) f.resize(rnd() % f.size());
                if (rnd() % 3 == 0 && !f.empty()) f[rnd() % f.size()] = (char)rnd();
                air(f);
                break;
            }
            case 4: advert(rnd() % 300, b); break;
            case 5: { std::vector<uint8_t> r(b.begin(), b.end()); if (r.size() > 2) { r[0] = 1 + rnd() % 2; r[1] = rnd() % 90; r[2] = 0; } rfsalone::record(r.data(), r.size()); break; }
            case 7: {
                Bytes s = sealed({(uint8_t)(rnd() % 6), rnd()});
                if (rnd() % 2) s[rnd() % s.size()] ^= 1 + rnd() % 255;
                if (rnd() % 3 == 0) s.resize(rnd() % s.size());
                mesh(rnd() % 4 ? s : b);
                break;
            }
            case 6: if (emuLink.up) leave(); else connect(); break;
            }
            if (i % 4 == 0) turn();
        }
        if (!emuLink.up) connect();
        write(CONFIG); giveSetup(good); order(1); run(500);
        CHECK(rfsalone::on());
        leave(); run(1000); got.clear(); connect(); run(1500);
        CHECK(count(REC_STATUS) > 0);
    });
}
static bool threeTasks()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(300);
        std::atomic<bool> stop{false};
        std::thread wifi([&] { for (uint32_t i = 0; !stop; i++) { air(mgmt(0x80, i % 200, "camera")); usleep(50); } });
        std::thread ble([&] {
            for (int i = 0; i < 1500; i++) {
                for (int k = 0; k < 20; k++) advert(i * 7 + k, "\x04\x09tag");
                if (i % 9 == 0) giveSetup(setup(RULES, true, 50 + i % 40));
                if (i % 5 == 0) write("\x04");
                if (i % 11 == 0) info();
                if (i % 13 == 0) { order(1 + i % 4); giveNet(netSetup(i % 2)); }
                if (i % 30 == 29) { leave(); usleep(500); connect(); }
            }
            stop = true;
        });
        while (!stop) { board->runOnce(); emuNow += 20; emuTasks(); usleep(20); }
        wifi.join();
        ble.join();
        connect(); giveSetup(setup(RULES)); order(1); run(1000);
        CHECK(rfsalone::on());
    });
}

// The app's own bytes in, the board's answers out: test/golden, read and written by the app's FirmwareGoldenTest as well.
static bool golden()
{
    return power([] {
        std::ifstream f(goldenDir + "/app_to_board.txt");
        std::multimap<Bytes, Bytes> in;
        Bytes k, v, out;
        while (f >> k >> v) in.insert({k, v});
        CHECK(in.size() >= 10);
        auto one = [&](const char *n) { return in.find(n)->second; };
        srand(1);
        boot();
        framesChr->sent = [&](const uint8_t *p, size_t n) { take(p, n); out += "records " + hexOf(Bytes((const char *)p, n)) + "\n"; };
        emuLink.up = true; subscribe(true); write(unhex(one("config")));
        run(100);
        CHECK(emuClock == 1790000000u);
        auto parts = in.equal_range("setup");
        for (auto i = parts.first; i != parts.second; ++i) write(unhex(i->second));
        air(mgmt(0x80, 9, "golden"), -51);
        const uint8_t mac[6] = {1, 2, 3, 4, 5, 0xc2};
        emuAdvert(mac, (const uint8_t *)"\x04\x09tag", 5, -61);
        run(300);
        write(unhex(one("info")));
        run(300);
        char h[12];
        snprintf(h, sizeof h, "%x", (unsigned)rfsalone::setupHash());
        CHECK(one("hash") == h);
        write(unhex(one("flash")));
        CHECK(ledFlashes == 1);
        out += Bytes("hash ") + h + "\n";
        framesChr->sent = nullptr;
        write(unhex(one("pause"))); run(300);
        CHECK(!emuWifi.promiscuous && !emuBle.scanning);
        leave(); run(500);
        Bytes a = mgmt(0x80, 1, "Flock-1");
        const uint8_t other[6] = {2, 0x77, 0, 0, 0, 1};
        memcpy(&a[10], other, 6);
        for (int i = 0; i < 120; i++) { air(a, -40 - i % 3); air(mgmt(0x80, 5, "Home WiFi")); air(mgmt(0x80, 6, "plain")); run(2500); }
        for (size_t i = 0; i < emuSent.size() && i < 8; i++) if (emuSent[i].payload[1] != 7) out += "packet " + hexOf(emuSent[i].payload) + "\n";
        CHECK(emuSent.size() > 3);
        Bytes serial = unhex(one("serial"));
        CHECK(serial == Bytes("\x94\xc5\x00\x01\x04", 5));
        write(unhex(one("off"))); run(300);
        CHECK(!rfsalone::on());
        Bytes path = goldenDir + "/board_to_app.txt";
        if (goldenWrite) std::ofstream(path, std::ios::binary) << out;
        std::ifstream was(path, std::ios::binary);
        bool same = Bytes(std::istreambuf_iterator<char>(was), {}) == out;
        CHECK(same);
        std::istringstream lines(same ? "" : out); // the new file, for a run whose disk is gone afterwards
        for (Bytes l; std::getline(lines, l);) printf("GOLDEN %s\n", l.c_str());
    });
}

struct Test { const char *name; bool (*fn)(); };
static const Test TESTS[] = {
    {"relay: every network name a phone asks for passes, repeats are held back", probeNames},
    {"relay: a record the full queue refused goes out once there is room", refusedByQueue},
    {"relay: repeat windows (network 5 s, deauth 100 ms, advert 2 s)", windows},
    {"WiFi: no channel change while the driver stops", hopWhileStopping},
    {"WiFi: hops over the channels asked for, only those", hopMask},
    {"relay: what the app has comes back as its level, whole again for a new link", levelRecords},
    {"relay: a crowded link carries what is new", crowdedLink},
    {"link: its pace asked at once, given back when paused", linkPace},
    {"WiFi: a start that failed is tried again", wifiRetry},
    {"Bluetooth: the scan can stop while an advert is handled", scanStopInCallback},
    {"Bluetooth: once Meshtastic shut it down, no radio starts again", bluetoothOff},
    {"clock: set from the phone's, not on the Bluetooth task", clockTask},
    {"details: reset reason, state, short enough for every link", details},
    {"USB: whole framed records, no wait on a deaf host, stops after 45 s", usb},
    {"alone: no region, region set, restart: channel made, packets the app opens", region},
    {"alone: 200 phone visits, some cut off mid-setup", phoneStorm},
    {"alone: power cut at any byte of a new setup keeps the old or the new", powerCutInSetup},
    {"alone: no packet number used twice over 12 power cuts", nonces},
    {"alone: 60 days, clock wrap included", sixtyDays},
    {"alone: busy channel, duty cycle, switched off, out of memory", limits},
    {"alone: little memory: smaller tables rather than no WiFi, or it says so", littleMemory},
    {"home WiFi: little memory: it listens again after each visit", sendsAndListens},
    {"control: only new commands of the group to this board count, kept over restarts and power cuts", commands},
    {"control: the answer is the spec's, byte for byte", goldenControl},
    {"power saving: a quarter of the time alone, all of it with a phone", powerSaving},
    {"home WiFi: joins, sends without LoRa, listens again", homeWifi},
    {"home WiFi: every failure and every interruption gives the radio back", wifiTrouble},
    {"home WiFi: a sign-in page is found and its address reaches the phone", signInPage},
    {"home WiFi: restarts itself once when sends stop working, not when they never did", startsAfresh},
    {"control: restarts when told, after its answer, and not again for a recorded command", restartCommand},
    {"home WiFi: 100 visits take no memory", hundredVisits},
    {"home WiFi: memory in pieces", inPieces},
    {"home WiFi: a phone's visit ends a row of failures", visitedLongAgo},
    {"home WiFi: says when the flash stops the sends", flashGone},
    {"relay: another app on the same board changes nothing", twoApps},
    {"home WiFi: the app gone, its link kept by another app", appGone},
    {"on its own for days: after any trouble the packets arrive again", days},
    {"hostile input on every interface (60000 rounds)", hostile},
    {"three tasks at once", threeTasks},
    {"golden: the app's bytes accepted, the board's bytes as the app's test reads them", golden},
};

int main(int argc, char **argv)
{
    flashFile = Bytes(argc > 1 ? argv[1] : "/tmp") + "/flash.bin";
    goldenDir = argc > 2 ? argv[2] : "golden";
    goldenWrite = argc > 3 && !strcmp(argv[3], "write");
    int bad = 0, n = 0;
    for (auto &t : TESTS) {
        if (getenv("RFS_ONLY") && !strstr(t.name, getenv("RFS_ONLY"))) continue;
        unlink(flashFile.c_str());
        bool ok = t.fn();
        printf("%s  %s\n", ok ? "PASS" : "FAIL", t.name);
        bad += !ok;
        n++;
    }
    printf("%d failed of %d\n", bad, n);
    return bad != 0;
}
