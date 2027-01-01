// Tests of 0.5.0, part of module_test.cpp: commands, power saving, sending over the home WiFi.
// SPDX-License-Identifier: GPL-3.0-only
#pragma once

// A command as the app seals it (MeshCodec version 6).
static Bytes me() { return Bytes((const char *)rfsalone::origin, 8); }
struct Cmd {
    uint8_t command;
    uint32_t seq, time = 0;
    Bytes target = me(), key = Bytes(32, 'k'), tag = "GRP1";
};
static Bytes be32(uint32_t v) { return {(char)(v >> 24), (char)(v >> 16), (char)(v >> 8), (char)v}; }
static uint32_t at32(const Bytes &b, int i) { return counterOf(Bytes(14, 0) + b.substr(i, 4)); }
static Bytes sealed(const Cmd &c)
{
    static uint32_t counter;
    Bytes h = Bytes("R\x06") + c.tag + "PHONE001" + be32(++counter), tag(16, 0);
    Bytes body = Bytes(1, 0) + be32(c.time) + be32(c.seq) + c.target + Bytes(1, (char)c.command), out(body.size(), 0);
    mbedtls_gcm_context g;
    mbedtls_gcm_init(&g);
    mbedtls_gcm_setkey(&g, MBEDTLS_CIPHER_ID_AES, (const uint8_t *)c.key.data(), 256);
    mbedtls_gcm_crypt_and_tag(&g, MBEDTLS_GCM_ENCRYPT, body.size(), (const uint8_t *)h.data() + 6, 12, (const uint8_t *)h.data(), 18,
                              (const uint8_t *)body.data(), (uint8_t *)&out[0], 16, (uint8_t *)&tag[0]);
    mbedtls_gcm_free(&g);
    return h + out + tag;
}
static void mesh(const Bytes &b) // a packet off the LoRa mesh, on the main loop
{
    meshtastic_MeshPacket p = {};
    p.decoded.payload.size = std::min(b.size(), sizeof p.decoded.payload.bytes);
    memcpy(p.decoded.payload.bytes, b.data(), p.decoded.payload.size);
    emuModule->handleReceived(p);
}
static std::vector<Bytes> states()
{
    std::vector<Bytes> v;
    for (auto &s : emuSent)
        if (s.payload[1] == 7) v.push_back(unseal(s.payload));
    return v;
}
static bool listening() { return emuWifi.promiscuous && emuBle.scanning; }
static Bytes netSetup(bool tls = false)
{
    return Bytes("\1\1", 2) + str("home net") + str("wifi pass") + Bytes(1, tls) + str("broker.test") + Bytes("\x5b\x07", 2) + str("me") +
           str("secret") + Bytes("\1\2\3\4\5\6\xab\xcd", 8);
}
static void giveNet(const Bytes &s) { write(Bytes(1, (char)CMD_NET) + s); }
static void order(int command) { write(Bytes(1, (char)CMD_CONTROL) + Bytes(1, (char)command)); }

// golden/control.txt: the command is the spec's, and the board's answer must be the spec's to the last byte.
static bool goldenControl()
{
    return power([] {
        std::map<Bytes, Bytes> g;
        Bytes k, v, blob;
        std::ifstream f(goldenDir + "/control.txt"), s(goldenDir + "/app_to_board.txt");
        while (f >> k >> v) g[k] = unhex(v);
        while (s >> k >> v)
            if (k == "setup") blob += unhex(v).substr(5);
        CHECK(blob.substr(2, 32) == g["key"] && blob.substr(34, 4) == g["tag"]);
        emuFlash["/prefs/rfsalone.ctr"] = g["board"] + Bytes("\x40\0\0\0", 4);
        emuFlash["/prefs/rfsalone.bin"] = blob;
        emuNow = 61 * 60000;
        emuClock = 1790000000;
        emuAir.util = 50; // the packet after power-on has to wait
        boot(); turn();
        CHECK(emuSent.empty() && rfsalone::on());
        mesh(g["command"]);
        emuAir.util = 0; run(300);
        CHECK(emuSent.size() == 1 && emuSent[0].payload == g["state"]);
    });
}

static bool commands()
{
    bool a = power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(300);
        CHECK(has(info(), "ctl=1;"));
        leave(); run(500);
        CHECK(listening());
        Bytes first = sealed({2, 100});
        for (size_t n = 0; n < first.size(); n++) mesh(first.substr(0, n));
        mesh(sealed({2, 101, 0, "NOTTHIS1"}));
        mesh(sealed({2, 102, 0, me(), Bytes(32, 'x')}));
        mesh(sealed({2, 103, 0, me(), Bytes(32, 'k'), "GRP2"}));
        mesh(sealed({9, 104}));
        Bytes bad = first;
        bad[20] ^= 1;
        mesh(bad);
        run(5000);
        CHECK(listening() && emuSent.empty() && rfsalone::lastSeq == 0);
        emuFlashFull = true; mesh(first); run(5000); // it could not be kept: nothing happens
        CHECK(listening() && emuSent.empty() && rfsalone::lastSeq == 0);
        emuFlashFull = false; mesh(first); run(500);
        CHECK(!emuWifi.promiscuous && !emuBle.scanning && states().size() == 1 && has(info(), "state=stopped;"));
        Bytes s = states().empty() ? Bytes(40, 0) : states()[0];
        CHECK(at32(s, 5) == 100 && s[9] == 4 && has(s, "stopped") && (uint8_t)s[12] == 87);
        for (int i = 0; i < 280; i++) { mesh(first); mesh(sealed({1, 99})); air(mgmt(0x80, i, "camera")); run(1000); }
        // 560 replays in under 5 minutes: one refusal, next to the packet after power-on. Nothing changed, nothing else sent.
        CHECK(states().size() <= 3 && !emuWifi.promiscuous && rfsalone::lastSeq == 100 && emuSent.size() == states().size());
        for (int i = 0; i < 3; i++) { mesh(first); run(301000); }
        CHECK(states().size() <= 6 && !(states().back()[9] & 4));
        emuClock = 2000000; mesh(sealed({1, 200, 2000601})); mesh(sealed({1, 201, 1999399})); run(500);
        CHECK(!emuWifi.promiscuous && rfsalone::lastSeq == 100);
        mesh(sealed({1, 202, 2000599})); run(3000);
        CHECK(listening() && rfsalone::lastSeq == 202);
        mesh(sealed({3, 203, 2000000})); mesh(sealed({2, 204, 2000000})); run(3000);
        CHECK(states().back()[9] == (2 | 4));
        emuFlashCut = 2; mesh(sealed({1, 205, 2000000})); // the power goes while it is written
        CHECK(false);
    });
    a &= power([] { // before the write counted: the old state, and the command is still good
        boot(); run(3000);
        CHECK(has(info(), "state=stopped;") && has(info(), "ctl=2;") && rfsalone::lastSeq == 204 && !emuWifi.promiscuous && !emuBle.scanning);
        mesh(sealed({1, 204})); run(3000);
        CHECK(!emuWifi.promiscuous);
        mesh(sealed({1, 205})); // the power goes right after it was written, before the main loop did anything
    });
    return a & power([] {
        boot(); run(3000);
        CHECK(rfsalone::lastSeq == 205 && has(info(), "ctl=3;"));
        connect(); run(300); order(3); order(2); run(500); got.clear();
        order(4); order(1); run(500); // both, in this order
        CHECK(count(REC_INFO, "ctl=1;") >= 1);
        order(9); mesh(sealed({2, 300})); run(3000); // over LoRa with a phone linked
        CHECK(has(info(), "ctl=0;") && states().back()[9] == 4);
        order(1); run(300); leave(); run(500);
        CHECK(listening());
        run(70000);
        int hello = 0;
        for (auto &s : states()) hello += !(s[9] & 4) && at32(s, 5) == 300;
        CHECK(hello == 1);
    });
}

static bool powerSaving()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); order(3); run(300);
        CHECK(has(info(), "ctl=3;"));
        run(60000 - emuNow % 60000 + 30000);
        CHECK(listening()); // a phone is linked: nothing changes
        leave();
        run(60000 - emuNow % 60000);
        uint32_t w = 0, b = 0, t0 = emuNow;
        while (emuNow - t0 < 600000) {
            uint32_t t = emuNow;
            turn();
            w += emuWifi.promiscuous ? emuNow - t : 0;
            b += emuBle.scanning ? emuNow - t : 0;
        }
        CHECK(w > 145000 && w < 156000 && b > 145000 && b < 156000);
        run(30000); connect(); run(500);
        CHECK(listening());
    });
}

static bool homeWifi()
{
    bool a = power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(300);
        CHECK(has(info(), "net=0;netst=off;"));
        Bytes good = netSetup();
        for (size_t n = 0; n < good.size(); n++) { giveNet(good.substr(0, n)); turn(); }
        for (int i = 0; i < 20; i++) { giveNet(Bytes("\1\1", 2) + Bytes(380, (char)0xff)); turn(); }
        CHECK(has(info(), "net=0;netst=off;") && !emuFlash.count("/prefs/rfsnet.bin"));
        config.bluetooth.mode = meshtastic_Config_BluetoothConfig_PairingMode_NO_PIN;
        giveNet(good); run(300);
        CHECK(!has(info(), "net") && !rfsnet::on());
        config.bluetooth.mode = 0;
        giveNet(good); run(300);
        char h[40];
        snprintf(h, sizeof h, "net=%x;netst=wait;", (unsigned)hashOf(good));
        CHECK(has(info(), h) && has(info(), "ctl=9;") && info().size() <= INFO_MAX);
    });
    return a & power([] { // kept over a restart; no LoRa region, no phone
        config.lora.region = 0;
        boot(); run(300);
        CHECK(has(info(), "netst=wait;"));
        for (int i = 0; i < 40; i++) { air(mgmt(0x80, i, "net")); run(1000); }
        CHECK(!emuTask.made);
        while (!emuTask.made && emuNow < 400000) { air(mgmt(0x80, 3, "net")); run(200); CHECK(emuBle.scanning); }
        CHECK(emuNow > 299000 && emuNow < 310000); // nothing on the watchlist: every 5 minutes
        while (rfsnet::busy()) { CHECK(emuBle.scanning && !emuWifi.promiscuous); turn(); }
        run(300);
        CHECK(listening() && emuNet.published.size() >= 2 && has(info(), "netst=ok;") && emuSent.empty());
        CHECK(emuNet.ssid == "home net" && emuNet.wifiPass == "wifi pass" && emuNet.authmode == WIFI_AUTH_WPA_PSK && emuNet.host == "broker.test");
        CHECK(emuNet.port == 1883 && !emuNet.tls && emuNet.login == "me:secret" && emuNet.topic == "rfsentinel/010203040506abcd");
        std::set<int> who;
        for (auto &p : emuNet.published) {
            Bytes b = unseal(p);
            CHECK(p[1] == 1 && !b.empty());
            for (int i = 0; i < 40; i++)
                if (has(b, Bytes("\2\1\2\0\0", 5) + Bytes(1, (char)i))) who.insert(i);
        }
        CHECK(who.size() == 40);
        size_t was = emuNet.published.size();
        run(20000); air(mgmt(0x80, 77, "my camera")); run(20000);
        CHECK(emuNet.published.size() == was);
        run(30000); // a new match: a minute after the last visit
        CHECK(emuNet.published.size() > was && has(unseal(emuNet.published.back()), "my camera"));
        emuNet.published.clear(); run(600000);
        CHECK(emuNet.published.empty() && listening()); // nothing new heard: no visit
        connect(); giveNet(netSetup(true)); run(300); leave();
        run(500); air(mgmt(0x80, 78, "camera 2")); run(70000);
        CHECK(emuNet.tls && !emuNet.published.empty());
        // A shorter time from the app: devices still there go out again at that pace, and WiFi listens in between.
        connect(); giveNet(netSetup() + Bytes(1, 1)); run(300); leave(); run(15000);
        emuNet.published.clear();
        int listened = 0;
        for (int i = 0; i < 120; i++) { air(mgmt(0x80, 90, "net")); run(500); listened += emuWifi.promiscuous; }
        CHECK(emuNet.published.size() >= 3 && emuNet.published.size() <= 6 && listened > 40);
        connect(); giveNet(Bytes("\1\0", 2)); run(300);
        CHECK(has(info(), "net=0;netst=off;") && !emuFlash.count("/prefs/rfsnet.bin"));
    });
}

static bool wifiTrouble()
{
    struct T { const char *word; void (*set)(); };
    const T troubles[] = {{"nonet", [] { emuNet.exists = false; }}, {"badpass", [] { emuNet.refusal = 15; }}, {"badpass", [] { emuNet.refusal = 204; }},
                          {"nowifi", [] { emuNet.refusal = 203; }}, {"noip", [] { emuNet.address = false; }},
                          {"nobroker", [] { emuNet.dns = false; }},
                          {"nobroker", [] { emuNet.broker = NO_TCP; }}, {"nobroker", [] { emuNet.broker = SILENT; }},
                          {"nobroker", [] { emuNet.broker = STOPS_READING; }}, {"refused", [] { emuNet.broker = BAD_LOGIN; }},
                          {"nomemory", [] { emuPiece = 3000; }}, {"nomemory", [] { emuTask.noRoom = true; }}};
    bool ok = true;
    for (const T &t : troubles)
        ok &= power([&] {
            boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave(); run(300);
            t.set();
            uint32_t from = emuNow, deaf = 0;
            while (emuNow - from < 3600000) {
                uint32_t n = emuNow;
                if (rnd() % 20 == 0) air(mgmt(0x80, 1, "camera"));
                turn();
                if (!emuWifi.promiscuous) deaf += emuNow - n;
            }
            CHECK(listening() || rfsnet::busy());
            CHECK(has(info(), Bytes("netst=") + t.word + ";") && emuTask.made <= 15 && (emuTask.made >= 6 || emuTask.noRoom) && deaf < 15 * 30000 && !rebootAtMsec); // it never worked: a restart is no cure
            emuNet = EmuNet(); emuPiece = 0; emuTask.noRoom = false;
            for (int i = 0; i < 1900; i++) { air(mgmt(0x80, 1, "camera")); run(1000); }
            CHECK(has(info(), "netst=ok;") && !emuNet.published.empty() && has(unseal(emuNet.published[0]), "camera"));
        });
    // Something wants the board back in the middle of a visit, at every stage of it.
    for (int stage = 0; stage < 60; stage++)
        ok &= power([&] {
            boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave(); run(300);
            emuNet.broker = stage % 2 ? SILENT : ANSWERS;
            air(mgmt(0x80, 1, "camera"));
            for (int i = 0; i < 5000 && !rfsnet::busy(); i++) turn();
            CHECK(rfsnet::busy());
            for (int i = 0; i < stage / 4; i++) turn();
            uint32_t from = emuNow;
            switch (stage % 4) {
            case 0:
            case 1:
                connect();
                while (!listening() && emuNow - from < 20000) turn();
                CHECK(emuNow - from < 2500 && listening());
                break;
            case 2:
                mesh(sealed({2, 1000u + stage * 2})); run(2500); // flash stays between stages: numbers must rise
                CHECK(rfsalone::lastSeq == 1000u + stage * 2);
                CHECK(!emuWifi.init && !emuTask.alive && !emuBle.scanning);
                break;
            case 3:
                rfsentinelBleTeardown(); emuBle.up = false; run(5000);
                CHECK(!emuWifi.init && !emuTask.alive && !emuBle.startsAfterDeinit);
                return;
            }
            emuNet.broker = ANSWERS;
            leave(); mesh(sealed({1, 1001u + stage * 2}));
            for (int i = 0; i < 400; i++) { air(mgmt(0x80, 1, "camera")); run(1000); }
            CHECK(!emuNet.published.empty() && has(info(), "netst=ok;"));
        });
    return ok & power([] { // Meshtastic's own WiFi has the radio
        config.network.wifi_enabled = true;
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300);
        CHECK(has(info(), "netst=busy;"));
        leave(); run(300); advert(1, "\x04\x09" "cam"); run(600000);
        CHECK(!emuTask.made && !emuWifi.inits);
    });
}

// A network with a sign-in page: found while alone, looked for again when the app asks, sent to the phone.
static const char *const TEST_PAGE = "connectivitycheck.gstatic.com/generate_204";
static Bytes moved(const Bytes &to) { return "HTTP/1.1 302 Found\r\nServer: x\r\nlocation:  " + to + "\r\nContent-Length: 0\r\n\r\n"; }
static bool look(Bytes &link) // false: no whole answer within a minute
{
    got.clear();
    write(Bytes(1, (char)CMD_LOOK));
    for (uint32_t from = emuNow; emuNow - from < 60000; turn()) {
        size_t parts = 0, seen = 0, info = 0;
        link = "";
        for (auto &r : got) {
            info += r[0] == REC_INFO && !seen;
            if (r[0] != REC_LINK) continue;
            CHECK((size_t)r[3] == seen);
            seen++;
            parts = r[4];
            link += r.substr(5);
        }
        if (parts && seen == parts) { CHECK(info); return true; }
    }
    return false;
}
static bool signInPage()
{
    const Bytes page = "https://login.test/start?mac=02:01:02:03:04:05&h=" + Bytes(300, 'a') + ";b=1#x";
    bool ok = power([&] {
        Bytes link;
        boot(); connect(); giveSetup(setup(RULES)); run(300);
        CHECK(look(link) && link.empty() && has(info(), "netst=off;") && !emuTask.made); // no WiFi given
        giveNet(netSetup()); run(300); leave(); run(300);
        emuNet.broker = NO_TCP;
        emuNet.internet = false;
        emuNet.web = {{TEST_PAGE, moved("http://10.0.0.1:8080/go")}, {"10.0.0.1:8080/go", moved("/in?a=1#t")}, {"10.0.0.1:8080/in?a=1", moved(page)}};
        for (int i = 0; i < 100; i++) { air(mgmt(0x80, 1, "camera")); run(1000); }
        CHECK(has(info(), "netst=portal;") && emuNet.pages.size() == 3 && listening());
        got.clear(); connect(); run(500);
        CHECK(!count(REC_LINK) && listening()); // only when asked
        CHECK(look(link) && link == page);
        run(500);
        CHECK(listening() && info().size() <= INFO_MAX);
        emuNet.exists = false; // out of reach now: the page seen before is still the best answer
        CHECK(look(link) && link == page && has(info(), "netst=nonet;"));
        emuNet = EmuNet(); // someone signed in
        CHECK(look(link) && link.empty() && has(info(), "netst=open;"));
        leave();
        for (int i = 0; i < 100; i++) { air(mgmt(0x80, 1, "camera")); run(1000); }
        CHECK(has(info(), "netst=ok;") && !emuNet.published.empty());
        connect(); run(300);
        emuTask.noRoom = true;
        CHECK(look(link) && link.empty() && has(info(), "netst=nomemory;"));
        emuTask.noRoom = false; run(300);
        CHECK(listening());
        config.bluetooth.mode = meshtastic_Config_BluetoothConfig_PairingMode_NO_PIN;
        int was = emuTask.made;
        CHECK(!look(link) && emuTask.made == was);
    });
    const Bytes html = "HTTP/1.1 200 OK\r\n\r\n<html><head><title>Hi</title>";
    struct T { Bytes answer, word, link; };
    const T odd[] = {{html + "<META HTTP-EQUIV='refresh' content='0; URL=https://login.test/a?b=1'></head>", "portal", "https://login.test/a?b=1"},
                     {html + "<form>", "portal", ""}, {moved("//login.test/x"), "portal", "http://login.test/x"},
                     {moved("https://login.test/" + Bytes(600, 'a')), "portal", ""}, {moved("ftp://login.test/"), "portal", ""}, {moved(""), "portal", ""},
                     {moved("http://"), "portal", "http://"}, {moved(Bytes("http://") + TEST_PAGE), "portal", Bytes("http://") + TEST_PAGE}, // round and round
                     {Bytes(5000, 'x'), "noweb", ""}, {Bytes(3, '\0'), "noweb", ""}, {"HTTP/1.1", "noweb", ""}, {"HTTP/1.1 200", "portal", ""},
                     {"HTTP/1.1 511 Sign in\r\n\r\n", "portal", ""}, {html + Bytes(100000, '<'), "portal", ""}};
    ok &= power([&] {
        Bytes link;
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300);
        emuNet.internet = false;
        CHECK(look(link) && link.empty() && has(info(), "netst=noweb;"));
        for (const T &t : odd) {
            emuNet = EmuNet(); // forgets the page before: one seen stays the answer while nobody answers
            CHECK(look(link) && link.empty());
            emuNet.internet = false;
            emuNet.web = {{TEST_PAGE, t.answer}};
            CHECK(look(link) && link == t.link && has(info(), "netst=" + t.word + ";"));
            if (link != t.link) printf("    %s\n", t.answer.substr(0, 80).c_str());
        }
    });
    for (int stage = 0; stage < 40; stage++) // the phone goes, or Bluetooth does, in the middle of it
        ok &= power([&] {
            boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300);
            emuNet.web = {{TEST_PAGE, moved(page)}};
            write(Bytes(1, (char)CMD_LOOK));
            for (int i = 0; i < stage / 2; i++) turn();
            if (stage % 2) {
                rfsentinelBleTeardown(); emuBle.up = false; run(5000);
                CHECK(!emuWifi.init && !emuTask.alive);
                return;
            }
            leave(); run(20000);
            CHECK(listening() && (!stage || has(info(), "netst=portal;")));
        });
    return ok;
}

static void hear(int seconds) { for (int i = 0; i < seconds; i++) { air(mgmt(0x80, 1, "camera")); run(1000); } }
static bool inPieces()
{
    bool ok = power([] { // without PSRAM a visit that found no room gives up half of the devices kept, then starts afresh
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup(true)); run(300); leave(); hear(100);
        size_t tables = emuTables;
        emuPiece = 15000;
        uint32_t from = emuNow;
        while (!rebootAtMsec && emuNow - from < 3600000) hear(1);
        CHECK(emuTables < tables && rebootAtMsec && emuNow - from < 8 * 60000 && !emuFlash["/prefs/rfsagain.bin"].rfind("nomemory, ", 0));
    });
    return ok & power([] { // with PSRAM the big buffers lie there
        emuPsram = 2000000;
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup(true)); run(300); leave(); hear(100);
        emuPiece = 9000; emuFreeHeap = emuWifiTakes + 45000;
        size_t was = emuNet.published.size();
        hear(3600);
        CHECK(!rebootAtMsec && has(info(), "netst=ok;") && emuNet.published.size() > was + 10);
    });
}
static bool flashGone()
{
    return power([] { // it says so, and goes on by itself once the flash can be written
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup() + Bytes(1, 1)); run(300); leave(); hear(100);
        emuFlashFull = true;
        uint32_t from = emuNow;
        while (!has(info(), "netst=noflash;") && emuNow - from < 24 * 3600000) hear(60);
        CHECK(has(info(), "netst=noflash;"));
        emuFlashFull = false;
        hear(10 * 60);
        CHECK(has(info(), "netst=ok;"));
    });
}
static bool twoApps()
{
    return power([] { // another app that subscribes, or leaves, doesn't end the work of the phone that asked
        boot(); connect(); run(300);
        ble_gap_conn_desc other = desc;
        other.conn_handle = 2;
        framesChr->cb->onSubscribe(framesChr, &other, 1); run(300);
        CHECK(emuWifi.promiscuous && emuBle.scanning);
        framesChr->cb->onSubscribe(framesChr, &other, 0); run(300);
        got.clear(); air(mgmt(0x80, 9, "after")); run(300);
        CHECK(count(REC_WIFI, "after") == 1);
    });
}
static bool appGone()
{
    return power([] { // the app was closed, but the Meshtastic app on the same phone keeps the link: nobody unsubscribes
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup());
        for (int i = 0; i < 20; i++) { run(15000); write(CONFIG); } // as the app does, every 15 s
        size_t before = emuNet.published.size();
        CHECK(!before);
        hear(10 * 60);
        CHECK(emuNet.published.size() > before);
        connect(); got.clear(); air(mgmt(0x80, 9, "back")); run(300); // the app is back
        CHECK(count(REC_WIFI, "back") == 1);
    }) && power([] { // an app that never repeats (before 2.55) keeps its relay
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); hear(10 * 60);
        got.clear(); air(mgmt(0x80, 9, "old")); run(300);
        CHECK(count(REC_WIFI, "old") == 1 && emuNet.published.empty());
    });
}
static bool visitedLongAgo()
{
    return power([] { // the phone's visit ends a row of failures: the next one isn't the last straw
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave(); hear(100);
        emuNet.exists = false; hear(20 * 60);
        connect(); run(20 * 60000); leave();
        hear(10 * 60);
        CHECK(!rebootAtMsec);
    });
}
static bool startsAfresh()
{
    struct T { const char *word; uint32_t minutes; void (*set)(); };
    const T dead[] = {{"nomemory", 2, [] { emuPiece = 3000; }}, {"stuck", 5, [] { emuNet.hangs = true; }}};
    bool ok = true;
    for (const T &t : dead) {
        ok &= power([&] {
            boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave(); hear(100);
            CHECK(has(info(), "netst=ok;"));
            t.set();
            uint32_t from = emuNow;
            while (!rebootAtMsec && emuNow - from < 2 * 3600000) hear(1);
            CHECK(rebootAtMsec && emuNow - from >= t.minutes * 60000 && emuNow - from < (t.minutes + 6) * 60000);
            const std::string &kept = emuFlash["/prefs/rfsagain.bin"];
            CHECK(!kept.rfind(t.word, 0) && has(kept, " KB free, largest piece ") && kept.size() < 48);
            emuNet.hangs = false; // the next phone is told what went wrong
            got.clear(); connect(); run(500);
            CHECK(count(REC_NOTE, "sent over WiFi since the start: ") == 1 && count(REC_NOTE, "memory now: ") == 1);
            CHECK(count(REC_NOTE, "WiFi visit ") >= 2);
        });
        ok &= power([&] { // the restart didn't help: no second one
            boot(); t.set(); hear(2 * 3600);
            CHECK(!rebootAtMsec && !emuFlash.count("/prefs/rfsagain.bin"));
            emuNet.hangs = false;
            got.clear(); connect(); run(500);
            CHECK(count(REC_NOTE, Bytes("restarted itself, its WiFi sends failed: ") + t.word) == 1);
        });
    }
    ok &= power([] { // an older app needs the clock a restart loses
        boot(); connect(); giveSetup(setup(RULES, false)); run(300); leave();
        emuClock = 1790000000; hear(100);
        CHECK(has(info(), "netst=ok;"));
        emuNet.exists = false; hear(2 * 3600);
        CHECK(!rebootAtMsec);
    });
    return ok & power([] { // a phone that comes by ends the long wait; sent again within 1.25 times the time, also after a match in between
        boot(); connect(); giveSetup(setup(RULES)); run(300); leave(); hear(100);
        emuNet.exists = false; hear(20 * 60);
        emuNet.exists = true; connect(); run(1000); leave();
        size_t was = emuNet.published.size();
        hear(75);
        CHECK(emuNet.published.size() > was);
        uint32_t last = emuNow, worst = 0;
        for (int i = 0; i < 3600; i++) {
            air(mgmt(0x80, 7, "net"));
            if (i % 290 == 280) air(mgmt(0x80, 100 + i, "camera"));
            size_t n = emuNet.published.size();
            run(1000);
            for (; n < emuNet.published.size(); n++)
                if (has(unseal(emuNet.published[n]), Bytes("\2\1\2\0\0\7", 6))) { worst = std::max(worst, emuNow - last); last = emuNow; }
        }
        CHECK(worst && worst < 400000);
    });
}

static bool restartCommand()
{
    bool a = power([] {
        boot(); connect(); giveSetup(setup(RULES)); run(300); leave(); run(500);
        mesh(sealed({5, 500}));
        for (int i = 0; i < 20 && states().empty(); i++) run(500); // the packet after power-on goes first
        CHECK(states().size() == 1 && (states()[0][9] & 4) && at32(states()[0], 5) == 500 && !rebootAtMsec);
        run(9000);
        CHECK(rebootAtMsec && rfsalone::on());
    });
    a &= power([] {
        boot(); run(500);
        mesh(sealed({5, 500})); run(60000);
        CHECK(!rebootAtMsec && listening());
        emuAir.util = 100; mesh(sealed({5, 501})); run(33000); // the answer never gets out
        CHECK(rebootAtMsec);
    });
    return a & power([] {
        boot(); connect(); run(300); order(5); run(500);
        CHECK(!rebootAtMsec);
        run(9000);
        CHECK(rebootAtMsec);
    });
}

extern "C" size_t __sanitizer_get_current_allocated_bytes();
static bool hundredVisits()
{
    return power([] {
        boot(); connect(); giveSetup(setup(RULES)); giveNet(netSetup()); run(300); leave(); run(300);
        size_t early = 0, late = 0;
        for (int i = 0; i < 105; i++) {
            air(mgmt(0x80, 1000 + i, "camera"));
            int was = emuTask.made;
            for (int k = 0; k < 20000 && (emuTask.made == was || rfsnet::busy()); k++) turn();
            CHECK(emuTask.made == was + 1 && !emuNet.published.empty());
            emuNow += 11 * 60000; run(2000); // the devices heard before are forgotten
            std::vector<EmuSent>().swap(emuSent);
            std::vector<Bytes>().swap(emuNet.published);
            std::vector<Bytes>().swap(got);
            (i < 5 ? early : late) = __sanitizer_get_current_allocated_bytes();
        }
        if (late > early + 4096) printf("    %zu bytes, then %zu\n", early, late);
        CHECK(late <= early + 4096);
    });
}
