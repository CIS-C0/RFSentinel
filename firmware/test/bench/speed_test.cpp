// How fast a device reaches the phone: the board module on simulated air, next to OUI-SPY's node firmware. The module is the
// real code; OUI-SPY is a timing model of its defaults (hop plan, scan duty, one report per device every 10 s, active probes).
// The radio is shared as Espressif describes for a WiFi that isn't connected: Bluetooth decides. How often WiFi still hears
// during a Bluetooth window can't be known without a board, so it is swept.   python3 firmware/test/bench.py speed
// SPDX-License-Identifier: GPL-3.0-only
#include "mesh_fakes.h"
#include <algorithm>
#include <deque>
#include <math.h>
#include <sys/wait.h>
#include <unistd.h>
#include "RFSentinelModule.h"
#include "RfsLed.h"
namespace rfsled { void flash() {} }
uint32_t rebootAtMsec;
#include "RFSentinelModule.cpp"
#include "RfsAlone.cpp"
#include "RfsNet.cpp"

typedef std::string Bytes;
static uint32_t seed = 1;
static double rnd() { seed ^= seed << 13; seed ^= seed >> 17; seed ^= seed << 5; return seed / 4294967296.0; }

// ---- The air: every transmission in time order.
struct Dev {
    bool ble, ap;
    int ch, home;            // home: the access point it talks to
    double from, to, period; // in range between from and to (s); period of its beacon / advert (ms)
};
struct Tx { double at; int dev; uint8_t kind; }; // B beacon, D data, P probe request, A advert
struct World { std::vector<Dev> devs; std::vector<Tx> tx; double secs; };

static int someChannel()
{
    double r = rnd();
    return r < .28 ? 1 : r < .56 ? 6 : r < .84 ? 11 : 1 + (int)(rnd() * 13);
}
static World make(int aps, int clients, int adverts, double secs, double stay, uint32_t s)
{
    seed = s * 7919 + 17;
    World w;
    w.secs = secs;
    auto span = [&](Dev &d) {
        d.from = stay ? rnd() * (secs + stay) - stay : -1;
        d.to = stay ? d.from + stay * (.6 + .8 * rnd()) : secs + 1;
    };
    auto send = [&](double ms, int dev, char kind) {
        const Dev &d = w.devs[dev];
        if (ms >= 0 && ms >= d.from * 1000 && ms < d.to * 1000 && ms < secs * 1000)
            w.tx.push_back({ms, dev, (uint8_t)kind});
    };
    for (int i = 0; i < aps + clients + adverts; i++) {
        Dev d{};
        d.ble = i >= aps + clients;
        d.ap = i < aps;
        span(d);
        if (d.ap) {
            d.ch = someChannel();
            d.period = 102.4;
        } else if (d.ble) {
            double r = rnd();
            d.period = r < .15 ? 100 : r < .4 ? 250 : r < .75 ? 1000 : 2000;
        } else if (aps) {
            d.home = (int)(rnd() * aps);
            d.ch = w.devs[d.home].ch;
        }
        w.devs.push_back(d);
        double phase = rnd() * d.period;
        if (d.ap || d.ble) {
            for (double t = d.from * 1000 + phase; t < secs * 1000 && t < d.to * 1000; t += d.period + (d.ble ? 10 * rnd() : 0))
                send(t + (d.ap ? 1.5 * rnd() * rnd() : 0), i, d.ble ? 'A' : 'B');
        } else {
            double t = d.from * 1000;
            while (t < d.to * 1000 && t < secs * 1000) { // bursts of data, now and then a probe burst
                t += -log(rnd() + 1e-9) * 4000;
                for (int k = 0, n = 1 + (int)(rnd() * 20); k < n; k++)
                    send(t += 5 + 40 * rnd(), i, 'D');
            }
        }
    }
    std::sort(w.tx.begin(), w.tx.end(), [](const Tx &a, const Tx &b) { return a.at < b.at; });
    return w;
}
static double airMs(uint8_t kind) { return kind == 'B' ? 2.2 : kind == 'A' ? .4 : .3; }

// ---- What the phone got: per device, when it learned its level.
struct Result { std::vector<std::vector<double>> at; uint32_t bytes = 0, drops = 0; };

struct Radio { // 2.4 GHz, one for all
    double interval = 0, window = 0, since = 0; // Bluetooth scan, ms
    double burstOn = 0, burstEvery = 0;         // OUI-SPY scans 800 ms of every 3000
    double linkEvery = 30, busyUntil = 0;
    bool quietLink = false; // the next connection event is skipped: nothing to send, and the link allows it
    double hears; // how often WiFi still hears during a Bluetooth window
    bool bleAt(double t) const
    {
        if (!interval || t < since)
            return false;
        if (burstEvery && fmod(t - since, burstEvery) >= burstOn)
            return false;
        return fmod(t - since, interval) < window;
    }
    bool hearsWifi(double t, double ms) const
    {
        if (t < busyUntil || (!quietLink && ceil(t / linkEvery) * linkEvery < t + ms))
            return false;
        return !(bleAt(t) || bleAt(t + ms)) || rnd() < hears;
    }
    bool hearsBle(double t) const { return bleAt(t) && t >= busyUntil; }
};

static void macOf(int dev, uint8_t *m) { m[0] = 2; m[1] = 1; m[2] = 2; m[3] = 0; m[4] = dev >> 8; m[5] = dev; }
static Bytes frameOf(const World &w, const Tx &t)
{
    const Dev &d = w.devs[t.dev];
    uint8_t me[6], home[6];
    macOf(t.dev, me);
    macOf(d.ap ? t.dev : d.home, home);
    Bytes f(24, 0);
    f[0] = t.kind == 'B' ? (char)0x80 : (char)0x88;
    if (t.kind == 'D')
        f[1] = 1; // to the router
    for (int i = 0; i < 6; i++) {
        f[4 + i] = t.kind == 'B' ? (char)0xff : (char)home[i];
        f[10 + i] = (char)me[i];
        f[16 + i] = (char)home[i];
    }
    if (t.kind != 'B')
        return f + Bytes(60, 0);
    uint64_t tsf = (uint64_t)(t.at * 1000);
    return f + Bytes((char *)&tsf, 8) + Bytes("\x64\0\x11\0\0\x06", 6) + "net" + Bytes(1, (char)(48 + t.dev % 70)) + "ab" + Bytes(190, (char)0x30);
}

static Result *into;
static double nowMs;
static void take(const Bytes &b)
{
    for (size_t p = 0; p + 3 <= b.size();) {
        const uint8_t *r = (const uint8_t *)b.data() + p;
        size_t n = r[1] | r[2] << 8;
        int dev = -1;
        if (r[0] == 1) // WiFi frame: its sender
            dev = r[3 + 3 + 10 + 4] << 8 | r[3 + 3 + 10 + 5];
        else if (r[0] == 2 || r[0] == 9) // advert, or its signal: address least significant byte first
            dev = r[3 + 2] << 8 | r[3 + 1];
        else if (r[0] == 8) // a WiFi sender's signal
            dev = r[3 + 5] << 8 | r[3 + 6];
        if (dev >= 0 && dev < (int)into->at.size())
            into->at[dev].push_back(nowMs);
        p += 3 + n;
    }
}

static Result rfs32(const World &w, double hears, const Bytes &config)
{
    Result res;
    res.at.resize(w.devs.size());
    into = &res;
    emuMicros = [] { return (int64_t)millis() * 1000; };
    struct Board : RFSentinelModule { using RFSentinelModule::runOnce; };
    auto board = new Board();
    static NimBLEServer s;
    rfsentinelBleSetup(&s);
    std::deque<Bytes> queue;
    framesChr->sent = [&](const uint8_t *p, size_t n) {
        queue.push_back(Bytes((const char *)p, n));
        emuMbufs = 24 - (int)queue.size();
    };
    static ble_gap_conn_desc desc{1, 24, 0, {true}};
    emuLink.up = true;
    emuLink.mtu = 247 + 0;
    framesChr->subscribed = true;
    framesChr->cb->onSubscribe(framesChr, &desc, 1);
    auto control = s.svc.chr[RFS_CONTROL_UUID];
    control->setValue((const uint8_t *)config.data(), config.size());
    control->cb->onWrite(control, &desc);
    Radio radio;
    radio.hears = hears;
    const uint32_t t0 = emuNow;
    double nextTurn = 0, nextEvent = 0;
    size_t i = 0;
    bool scanning = false;
    int skipped = 0;
    for (uint32_t ms = 0; ms < w.secs * 1000; ms++) {
        emuNow = t0 + ms;
        nowMs = ms;
        if (ms >= nextTurn) {
            nextTurn = ms + std::max(1, (int)board->runOnce());
            if (emuBle.scanning && !scanning)
                radio.since = ms;
            scanning = emuBle.scanning;
            radio.interval = scanning ? emuBle.interval * .625 : 0;
            radio.window = emuBle.window * .625;
        }
        for (; i < w.tx.size() && w.tx[i].at < ms + 1; i++) {
            const Tx &t = w.tx[i];
            const Dev &d = w.devs[t.dev];
            if (d.ble) {
                uint8_t m[6];
                macOf(t.dev, m);
                std::reverse(m, m + 6);
                const uint8_t ad[] = {2, 1, 6, 17, 0xff, 0x4c, 0, (uint8_t)t.dev, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13};
                if (radio.hearsBle(t.at))
                    emuAdvert(m, ad, sizeof ad);
            } else if (d.ch == emuWifi.channel && radio.hearsWifi(t.at, airMs(t.kind))) {
                Bytes f = frameOf(w, t);
                emuWifiFrame((const uint8_t *)f.data(), f.size());
            }
        }
        radio.linkEvery = emuLink.itvl * 1.25;
        if (ms >= nextEvent) { // a connection event: 1 ms, and 2.5 ms for each full packet, up to four
            nextEvent = ms + radio.linkEvery;
            bool skip = queue.empty() && skipped < emuLink.latency;
            skipped = skip ? skipped + 1 : 0;
            double used = skip ? 0 : 1;
            for (int k = 0; k < 4 && !queue.empty() && used + 2.5 < radio.linkEvery; k++) {
                used += .4 + queue.front().size() * .0086;
                res.bytes += queue.front().size();
                take(queue.front());
                queue.pop_front();
            }
            emuMbufs = 24 - (int)queue.size();
            radio.busyUntil = ms + used;
            radio.quietLink = queue.empty() && skipped < emuLink.latency;
        }
    }
    res.drops = dropped;
    return res;
}

static Result ouispy(const World &w, double hears)
{
    Result res;
    res.at.resize(w.devs.size());
    Radio radio;
    radio.hears = hears;
    radio.interval = 100;
    radio.window = 99;
    radio.burstOn = 800;
    radio.burstEvery = 3000;
    std::vector<std::pair<int, int>> plan;
    for (int c = 1; c <= 13; c++)
        plan.push_back({c, c == 1 || c == 6 || c == 11 ? 300 : 110});
    for (int c : {1, 6, 11})
        plan.push_back({c, 300});
    std::vector<double> last(w.devs.size(), -1e9);
    size_t at = 0, i = 0;
    double hopAt = 0;
    std::vector<Tx> answers; // to the probe it sends at each hop
    auto report = [&](int dev, double t) {
        if (t - last[dev] < 10000)
            return;
        last[dev] = t;
        res.at[dev].push_back(ceil((t + 1) / radio.linkEvery) * radio.linkEvery);
        res.bytes += 90;
    };
    auto probe = [&](double t) {
        answers.clear();
        for (size_t k = 0; k < w.devs.size(); k++) {
            const Dev &d = w.devs[k];
            if (d.ap && d.ch == plan[at].first && t >= d.from * 1000 && t < d.to * 1000 && rnd() < .8)
                answers.push_back({t + 3 + 30 * rnd(), (int)k, 'B'});
        }
        if (radio.bleAt(t) && rnd() >= hears)
            answers.clear(); // the probe itself did not get out
    };
    probe(0);
    for (uint32_t ms = 0; ms < w.secs * 1000; ms++) {
        if (ms - hopAt >= plan[at].second) {
            at = (at + 1) % plan.size();
            hopAt = ms;
            probe(ms);
        }
        for (auto &t : answers)
            if (t.at >= ms && t.at < ms + 1 && radio.hearsWifi(t.at, 2))
                report(t.dev, t.at);
        for (; i < w.tx.size() && w.tx[i].at < ms + 1; i++) {
            const Tx &t = w.tx[i];
            const Dev &d = w.devs[t.dev];
            if (d.ble ? radio.hearsBle(t.at) : d.ch == plan[at].first && radio.hearsWifi(t.at, airMs(t.kind)))
                report(t.dev, t.at);
        }
        if (ms >= radio.busyUntil && fmod(ms, radio.linkEvery) < 1)
            radio.busyUntil = ms + 1.5;
    }
    return res;
}

// ---- Figures, for one kind of device: [first] time from being in range to the phone, [age] how old the phone's level of a
// device in range is on average, [gap] time between two updates, [missed] share never heard while in range (over a second).
struct Sum { double first = 0, age = 0, gap = 0, firstLate = 0; int n = 0, missed = 0; };
static Sum figures(const World &w, const Result &r, char kind)
{
    Sum s;
    std::vector<double> firsts;
    double ageArea = 0, ageTime = 0, seenTime = 0, updates = 0;
    for (size_t i = 0; i < w.devs.size(); i++) {
        const Dev &d = w.devs[i];
        if ((d.ble ? 'A' : d.ap ? 'B' : 'D') != kind)
            continue;
        double a = std::max(0., d.from * 1000), b = std::min(w.secs, d.to) * 1000;
        if (b - a < 1000)
            continue;
        s.n++;
        std::vector<double> at;
        for (double t : r.at[i])
            if (t < b + 100 && (at.empty() || t > at.back()))
                at.push_back(t);
        if (at.empty()) {
            s.missed++;
            continue;
        }
        firsts.push_back(at[0] - a);
        for (size_t k = 0; k < at.size(); k++) {
            double len = (k + 1 < at.size() ? at[k + 1] : std::max(b, at[k])) - at[k];
            ageArea += len * len / 2;
            ageTime += len;
        }
        seenTime += b - at[0];
        updates += at.size();
    }
    std::sort(firsts.begin(), firsts.end());
    for (double f : firsts)
        s.first += f / firsts.size();
    s.firstLate = firsts.empty() ? 0 : firsts[(size_t)(firsts.size() * .95)];
    s.age = ageTime ? ageArea / ageTime : 0;
    s.gap = updates ? seenTime / updates : 0;
    return s;
}

static Result apart(std::function<Result()> f) // its own process: the module keeps its state in globals
{
    int fd[2];
    if (pipe(fd))
        abort();
    if (!fork()) {
        Result r = f();
        FILE *o = fdopen(fd[1], "w");
        fprintf(o, "%u %u %zu\n", r.bytes, r.drops, r.at.size());
        for (auto &v : r.at) {
            fprintf(o, "%zu", v.size());
            for (double t : v)
                fprintf(o, " %.0f", t);
            fputc('\n', o);
        }
        fclose(o);
        _exit(0);
    }
    close(fd[1]);
    FILE *in = fdopen(fd[0], "r");
    Result r;
    size_t n = 0;
    if (fscanf(in, "%u %u %zu", &r.bytes, &r.drops, &n) != 3)
        abort();
    r.at.resize(n);
    for (auto &v : r.at) {
        size_t k = 0;
        if (fscanf(in, "%zu", &k) != 1)
            abort();
        v.resize(k);
        for (auto &t : v)
            if (fscanf(in, "%lf", &t) != 1)
                abort();
    }
    fclose(in);
    wait(nullptr);
    return r;
}

int main(int argc, char **argv)
{
    bool old = argc > 1 && !strcmp(argv[1], "old"); // an app that doesn't know the short records
    const Bytes config = old ? Bytes("\x01\x07\x0f\xff\x1f", 5) : Bytes("\x01\x37\x0f\xff\x1f", 5);
    struct Scene { const char *name; int aps, clients, adverts; double secs, stay; } scenes[] = {
        {"quiet road, passing", 40, 20, 40, 120, 12}, {"parked, 30 networks", 30, 20, 40, 60, 0},
        {"busy street, passing", 400, 200, 400, 120, 15}, {"packed, standing", 150, 100, 150, 60, 0}};
    const double least[2][2] = {{1.1, 4.5}, {1.1, 7}}; // networks, Bluetooth: first sight, update. A change that makes it slower fails
    int bad = 0;
    double logs[2][2][3] = {}; // first sight, update: networks and Bluetooth, for each share
    for (auto &sc : scenes)
        for (double hears : {0., .5, 1.}) {
            Sum tot[2][3];
            double bytes[2] = {}, drops = 0;
            const int runs = 4;
            for (int s = 1; s <= runs; s++) {
                World w = make(sc.aps, sc.clients, sc.adverts, sc.secs, sc.stay, s);
                Result r[2] = {ouispy(w, hears), apart([&] { return rfs32(w, hears, config); })};
                for (int who = 0; who < 2; who++) {
                    bytes[who] += r[who].bytes / sc.secs / runs;
                    for (int k = 0; k < 3; k++) {
                        Sum f = figures(w, r[who], "BDA"[k]);
                        Sum &t = tot[who][k];
                        t.first += f.first / runs; t.age += f.age / runs; t.gap += f.gap / runs; t.firstLate += f.firstLate / runs;
                        t.n += f.n; t.missed += f.missed;
                    }
                }
                drops += r[1].drops;
            }
            printf("%s | WiFi hears %.0f%% of Bluetooth's time | %.0f B/s, OUI-SPY %.0f | dropped %.0f\n", sc.name, hears * 100, bytes[1], bytes[0], drops);
            for (int k = 0; k < 3; k++) {
                Sum &o = tot[0][k], &m = tot[1][k];
                if (k != 1) {
                    logs[0][k / 2][(int)(hears * 2)] += log(o.first / m.first) / 4;
                    logs[1][k / 2][(int)(hears * 2)] += log(o.gap / m.gap) / 4;
                }
                printf("  %-9s first %5.0f ms (95%%: %5.0f) vs %5.0f (%5.0f) x%-4.1f | level age %5.0f vs %5.0f x%-4.1f | update every %5.0f vs %5.0f x%-4.1f | missed %.1f%% vs %.1f%%\n",
                       k == 0 ? "networks" : k == 1 ? "clients" : "Bluetooth", m.first, m.firstLate, o.first, o.firstLate, o.first / m.first,
                       m.age, o.age, o.age / m.age, m.gap, o.gap, o.gap / m.gap, 100. * m.missed / m.n, 100. * o.missed / o.n);
            }
        }
    for (int k = 0; k < 2; k++)
        printf("OVERALL %-9s first sight x%.2f x%.2f x%.2f | update x%.1f x%.1f x%.1f\n", k ? "Bluetooth" : "networks", exp(logs[0][k][0]),
               exp(logs[0][k][1]), exp(logs[0][k][2]), exp(logs[1][k][0]), exp(logs[1][k][1]), exp(logs[1][k][2]));
    for (int k = 0; k < 2 && !old; k++)
        for (int what = 0; what < 2; what++)
            for (int h = 0; h < 3; h++)
                if (exp(logs[what][k][h]) < least[k][what]) {
                    printf("SLOWER than x%.1f: %s, %s\n", least[k][what], k ? "Bluetooth" : "networks", what ? "update" : "first sight");
                    bad++;
                }
    return bad ? 1 : 0;
}
