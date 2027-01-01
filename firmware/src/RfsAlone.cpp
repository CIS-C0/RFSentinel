// RFS-32 "works without the phone". See RfsAlone.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RfsAlone.h"
#include "configuration.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "Channels.h"
#include "FSCommon.h"
#include "MeshService.h"
#include "NodeDB.h"
#include "PowerStatus.h"
#include "RadioLibInterface.h"
#include "RfsLed.h"
#include "RfsNet.h"
#include "RfsPlan.h"
#include "RfsWire.h"
#include "Router.h"
#include "SPILock.h"
#include "SinglePortModule.h"
#include "airtime.h"
#include "concurrency/LockGuard.h"
#include "gps/RTC.h"
#include <atomic>
#include <esp_heap_caps.h>
#include <esp_random.h>
#include <esp_timer.h>
#include <mbedtls/gcm.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

extern uint32_t rebootAtMsec; // main.h: Meshtastic restarts the board then

namespace rfsalone
{

uint32_t fnv(const uint8_t *p, size_t n)
{
    uint32_t h = 2166136261u;
    for (size_t i = 0; i < n; i++)
        h = (h ^ p[i]) * 16777619u;
    return h;
}

bool writeFile(const char *path, const uint8_t *b, size_t n)
{
    concurrency::LockGuard g(spiLock);
    char fresh[40]; // written beside it, then renamed over it: opening a file to write empties it on flash at once
    snprintf(fresh, sizeof fresh, "%s.new", path);
    auto f = FSCom.open(fresh, FILE_O_WRITE);
    if (!f)
        return false;
    bool ok = f.write(b, n) == n;
    f.close();
    if (ok && FSCom.rename(fresh, path))
        return true;
    FSCom.remove(fresh);
    return false;
}

bool removeFile(const char *path)
{
    concurrency::LockGuard g(spiLock);
    FSCom.remove(path);
    return true;
}

size_t readFile(const char *path, uint8_t *b, size_t cap)
{
    concurrency::LockGuard g(spiLock);
    auto f = FSCom.open(path, FILE_O_READ);
    if (!f)
        return 0;
    size_t n = f.size() <= cap ? f.read(b, f.size()) : 0;
    f.close();
    return n;
}

namespace
{

constexpr size_t MAX_SETUP = 16 * 1024;
constexpr uint16_t MAX_RULES = 1024;
constexpr int MAX_CATS = 32;
constexpr int MAX_SEEN = 48;
constexpr int MAX_OTHERS = 160;             // devices no rule matched: a street holds 70 to 100
constexpr int MIN_OTHERS = 32;              // what a board short of memory keeps
constexpr size_t TABLE_ROOM = 16 * 1024;    // left for Meshtastic beside the tables, on a board without PSRAM
constexpr size_t LINKED_ROOM = 24 * 1024;   // same board, while a phone listens through it: under this the setup waits on flash
constexpr uint8_t EXT_LIVE = 0x01;          // the app reads short packets and packets without a time
constexpr uint32_t COUNTER_BLOCK = 64;      // counters reserved on flash at a time, so a nonce never repeats
constexpr size_t HEADER = 18, TAG = 16, MAX_BODY = 233 - HEADER - TAG - 3; // as the app's MeshCodec
constexpr const char *SETUP_FILE = "/prefs/rfsalone.bin";
constexpr const char *COUNTER_FILE = "/prefs/rfsalone.ctr";
constexpr const char *CONTROL_FILE = "/prefs/rfsctl.bin"; // [last seq u32 LE][bit0 stopped, bit1 power saving]
constexpr const char *BOOTS_FILE = "/prefs/rfsboots.bin";
constexpr const char *CHANNEL = "RFSentinel";
constexpr uint8_t V_DEVICES = 1, V_LIVE = 5, V_COMMAND = 6, V_STATE = 7; // the app's MeshCodec
constexpr uint32_t REFUSED_MS = 5 * 60000;  // a refused command is answered this often at most

enum Kind : uint8_t { PREFIX = 1, CONTAINS = 2, STARTS = 3, PROBE = 4, EXACT = 5, IGNORE = 0x80 };

struct Rule {
    uint8_t kind, conf, cat, patLen, labelLen;
    const char *pat, *label;
};

struct Seen {
    uint8_t mac[6];
    bool wifi, used, clash; // clash: another device has the same short id, so neither may use it
    int8_t rssi, sentRssi;
    uint16_t id;            // [rfsplan::shortId]
    rfsplan::Times at;
    uint32_t netMs;         // last sent over WiFi (RfsNet), 0: never
    uint16_t rule[2]; // where in [blob]: [ruleAt]
    uint8_t rules, nameLen;
    char name[24];
};

// Setup (main loop only).
uint8_t *blob;
size_t blobLen;
std::atomic<bool> enabled;
bool onFlash; // [blob] is what the flash holds
bool starved; // the setup is good, but there was no memory for it: it waits on flash until the phone leaves ([loop])
uint32_t starvedMs;
const uint8_t *msgKey, *groupTag, *chanKey;
const char *name, *cats[MAX_CATS];
uint8_t nameLen, catLen[MAX_CATS], ncat;
bool live;    // the app reads short packets ([EXT_LIVE])
uint8_t hops; // how many times other nodes pass a packet on, 0: the board's own setting
size_t rulesAt; // the first one in [blob]; read where they are, a copy would take as much again
uint16_t nrules;
std::atomic<bool> noWifi; // no memory for WiFi beside the setup: it watches by Bluetooth only
std::atomic<uint32_t> hash; // atomic, as the counts below: the Bluetooth task reads them for the board's details

// Chunks being received (any task) and the finished setup waiting for the main loop.
concurrency::Lock lock;
uint8_t *incoming, *complete;
size_t inTotal, inGot, completeLen;

// Sending (main loop only).
Seen *seen; // MAX_SEEN matches, then nothers other devices; only while the setup is on
int nothers;
uint8_t origin[8];
uint32_t counter, counterEnd, lastSendMs, airMs, lastRefsMs, lastNameMs;
uint32_t restartMs; // when the command to restart came, 0: none
std::atomic<uint32_t> boots, sentPackets;
std::atomic<const char *> why{"off"}; // what the board is doing or waiting for, for the app ([state])
bool warnedChannel, channelTried;

// Control: what a phone asked for, over Bluetooth, USB or LoRa. Kept on flash.
std::atomic<bool> stopped, saving;
std::atomic<uint32_t> wishes; // commands over the phone's own link, one byte each (command + 1), oldest highest
uint32_t lastSeq, refusedMs, netJobMs;
enum Answer : uint8_t { NONE, STATE, ACCEPTED } answer; // a state packet to send
bool saidHello;

Rule ruleAt(size_t p)
{
    Rule r;
    r.kind = blob[p];
    r.conf = blob[p + 1];
    r.cat = blob[p + 2];
    r.patLen = blob[p + 3];
    r.pat = (const char *)blob + p + 4;
    r.labelLen = blob[p + 4 + r.patLen];
    r.label = r.pat + r.patLen + 1;
    return r;
}

// Reads and checks a setup; on success the globals point into [b], which the caller keeps.
bool parse(uint8_t *b, size_t n)
{
    size_t p = 0;
    auto need = [&](size_t k) { return p + k <= n; };
    if (!need(2) || b[0] != 1)
        return false;
    bool on = b[1];
    p = 2;
    if (!on) {
        enabled = false;
        nrules = 0;
        return true;
    }
    if (!need(32 + 4 + 32 + 1))
        return false;
    const uint8_t *mk = b + p, *gt = b + p + 32, *ck = b + p + 36;
    p += 68;
    uint8_t nl = b[p++];
    if (!need(nl + 1) || nl > 24)
        return false;
    const char *nm = (const char *)b + p;
    p += nl;
    uint8_t nc = b[p++];
    if (nc > MAX_CATS)
        return false;
    const char *cs[MAX_CATS];
    uint8_t cl[MAX_CATS];
    for (int i = 0; i < nc; i++) {
        if (!need(1) || !need(1 + b[p]) || b[p] > 20)
            return false;
        cl[i] = b[p];
        cs[i] = (const char *)b + p + 1;
        p += 1 + cl[i];
    }
    if (!need(2))
        return false;
    uint16_t nr = b[p] | (b[p + 1] << 8);
    p += 2;
    if (nr > MAX_RULES)
        return false;
    size_t first = p;
    for (int i = 0; i < nr; i++) {
        if (!need(4))
            return false;
        uint8_t kind = b[p], cat = b[p + 2], patLen = b[p + 3];
        p += 4;
        if (!need(patLen + 1) || (!(kind & IGNORE) && cat >= nc) || !patLen)
            return false;
        p += patLen;
        uint8_t labelLen = b[p++];
        if (!need(labelLen) || labelLen > 32)
            return false;
        p += labelLen;
    }
    // From app 2.56 on, after the rules (older firmware stops before it): [length][flags][hops].
    uint8_t flags = 0, hp = 0;
    if (need(1) && need(1 + b[p])) {
        if (b[p] >= 1)
            flags = b[p + 1];
        if (b[p] >= 2 && b[p + 2] <= 7)
            hp = b[p + 2];
    }
    rulesAt = first;
    live = flags & EXT_LIVE;
    hops = hp;
    nrules = nr;
    msgKey = mk;
    groupTag = gt;
    chanKey = ck;
    name = nm;
    nameLen = nl;
    ncat = nc;
    memcpy(cats, cs, sizeof cs);
    memcpy(catLen, cl, sizeof cl);
    enabled = true;
    return true;
}

void loadCounter()
{
    uint8_t b[12];
    if (readFile(COUNTER_FILE, b, sizeof b) == 12) {
        memcpy(origin, b, 8);
        counter = b[8] | (b[9] << 8) | (b[10] << 16) | ((uint32_t)b[11] << 24);
    } else {
        esp_fill_random(origin, 8); // this board's Sentinel Link id
        counter = 0;
        memset(b + 8, 0, 4);
        memcpy(b, origin, 8);
        writeFile(COUNTER_FILE, b, sizeof b); // kept from now on: the app addresses its commands to it
    }
    counterEnd = counter; // the first packet reserves a block
}

bool nextCounter(uint32_t &c)
{
    if (counter >= counterEnd) {
        uint32_t end = counter + COUNTER_BLOCK;
        uint8_t b[12];
        memcpy(b, origin, 8);
        b[8] = end;
        b[9] = end >> 8;
        b[10] = end >> 16;
        b[11] = end >> 24;
        if (!writeFile(COUNTER_FILE, b, sizeof b))
            return false; // never send with a counter that a reboot could hand out again
        counterEnd = end;
    }
    c = counter++;
    return true;
}

bool hexNibble(char ch, uint8_t &v)
{
    if (ch >= '0' && ch <= '9')
        v = ch - '0';
    else if (ch >= 'A' && ch <= 'F')
        v = ch - 'A' + 10;
    else if (ch >= 'a' && ch <= 'f')
        v = ch - 'a' + 10;
    else
        return false;
    return true;
}

bool prefixMatch(const Rule &r, const uint8_t *mac)
{
    if (r.patLen > 12)
        return false;
    for (int i = 0; i < r.patLen; i++) {
        uint8_t v, m = i & 1 ? mac[i / 2] & 0xf : mac[i / 2] >> 4;
        if (!hexNibble(r.pat[i], v) || v != m)
            return false;
    }
    return true;
}

bool containsNoCase(const char *s, size_t n, const char *t, size_t m, bool startOnly)
{
    if (m > n)
        return false;
    for (size_t i = 0; i + m <= n; i++) {
        if (!strncasecmp(s + i, t, m))
            return true;
        if (startOnly)
            return false;
    }
    return false;
}

bool psram()
{
    return heap_caps_get_free_size(MALLOC_CAP_SPIRAM);
}

// The tables, in PSRAM when the board has some. False: no memory, the board can't watch.
bool makeTables(int most = MAX_OTHERS, size_t room = TABLE_ROOM)
{
    for (int n = most; !seen && n >= MIN_OTHERS; n /= 2) {
        if (!psram() && heap_caps_get_free_size(MALLOC_CAP_INTERNAL) < (MAX_SEEN + n) * sizeof(Seen) + room)
            continue;
        nothers = n;
        seen = (Seen *)heap_caps_calloc_prefer(MAX_SEEN + n, sizeof(Seen), 2, MALLOC_CAP_SPIRAM, MALLOC_CAP_8BIT);
    }
    if (!seen)
        LOG_ERROR("RFSentinel: no memory to watch without the phone");
    return seen;
}

Seen *slot(Seen *table, int n, const uint8_t *mac, uint32_t now)
{
    Seen *empty = nullptr, *oldest = table;
    for (Seen *s = table; s < table + n; s++) {
        if (s->used && !memcmp(s->mac, mac, 6))
            return s;
        if (s->used && now - s->at.lastMs > rfsplan::FORGET_MS)
            s->used = false;
        if (!s->used && !empty)
            empty = s;
        if (now - s->at.lastMs > now - oldest->at.lastMs)
            oldest = s;
    }
    Seen *s = empty ? empty : oldest;
    memset(s, 0, sizeof *s);
    memcpy(s->mac, mac, 6);
    s->used = true;
    s->id = rfsplan::shortId(mac);
    for (Seen *o = seen; o < seen + MAX_SEEN + nothers; o++)
        if (o != s && o->used && o->id == s->id && memcmp(o->mac, mac, 6))
            o->clash = s->clash = true;
    return s;
}

// One heard device: [mac] most significant byte first; [nm] its network or device name; [probe] a network it asked for.
void check(const uint8_t *mac, bool wifi, int8_t rssi, const char *nm, size_t nmLen, const char *probe, size_t probeLen)
{
    auto matches = [&](const Rule &r) {
        switch (r.kind & ~IGNORE) {
        case PREFIX:
            return prefixMatch(r, mac);
        case CONTAINS:
        case STARTS:
            return nmLen && containsNoCase(nm, nmLen, r.pat, r.patLen, (r.kind & ~IGNORE) == STARTS);
        case EXACT:
            return nmLen == r.patLen && !strncasecmp(nm, r.pat, nmLen);
        case PROBE:
            return probeLen == r.patLen && !strncasecmp(probe, r.pat, probeLen);
        }
        return false;
    };
    uint16_t hit[2];
    uint8_t hits = 0;
    size_t p = rulesAt;
    for (uint16_t i = 0; i < nrules; i++) {
        Rule r = ruleAt(p);
        bool trusted = r.kind & IGNORE;
        if ((trusted || hits < 2) && matches(r)) {
            if (trusted) // your whitelist: never sent
                return;
            hit[hits++] = p;
        }
        p += 4 + r.patLen + 1 + r.labelLen;
    }
    uint32_t now = millis();
    Seen *s = hits ? slot(seen, MAX_SEEN, mac, now) : slot(seen + MAX_SEEN, nothers, mac, now);
    if (hits && !s->at.lastMs) // newly seen: flash like the app's alert would
        rfsled::flash();
    s->wifi = wifi;
    s->rssi = rssi;
    s->at.lastMs = now ? now : 1;
    s->rules = hits;
    memcpy(s->rule, hit, sizeof hit);
    if (nmLen) {
        size_t keep = nmLen > sizeof s->name ? sizeof s->name : nmLen;
        if (!s->nameLen) // its name only now: send it whole again
            s->at.fullMs = 0;
        s->nameLen = keep;
        memcpy(s->name, nm, keep);
    }
}

void wifiRecord(const uint8_t *d, size_t n)
{
    if (n < 3 + 24)
        return;
    int8_t rssi = (int8_t)d[1];
    const uint8_t *f = d + 3;
    size_t fl = n - 3;
    uint8_t fc = f[0], type = (fc >> 2) & 3, sub = fc >> 4;
    const char *ssid = nullptr;
    size_t ssidLen = 0;
    size_t ies = type == 0 && (sub == 8 || sub == 5) ? 36 : (type == 0 && sub == 4 ? 24 : 0);
    if (ies && ies + 2 <= fl && f[ies] == 0 && f[ies + 1] <= 32 && ies + 2 + f[ies + 1] <= fl) {
        ssid = (const char *)f + ies + 2;
        ssidLen = f[ies + 1];
    }
    if (sub == 4 && type == 0) // a probe request: the name is one it asks for, not its own
        check(f + 10, true, rssi, nullptr, 0, ssid, ssidLen);
    else
        check(f + 10, true, rssi, ssid, ssidLen, nullptr, 0);
}

void bleRecord(const uint8_t *d, size_t n)
{
    if (n < 9)
        return;
    uint8_t mac[6];
    for (int i = 0; i < 6; i++)
        mac[i] = d[6 - i]; // HCI sends the address least significant byte first
    const uint8_t *ad = d + 9;
    size_t al = n - 9;
    const char *nm = nullptr;
    size_t nmLen = 0;
    for (size_t i = 0; i + 1 < al;) {
        uint8_t len = ad[i];
        if (!len || i + 1 + len > al)
            break;
        uint8_t t = ad[i + 1];
        if ((t == 0x08 || t == 0x09) && (!nm || t == 0x09)) {
            nm = (const char *)ad + i + 2;
            nmLen = len - 1;
        }
        i += 1 + len;
    }
    check(mac, false, (int8_t)d[7], nm, nmLen, nullptr, 0);
}

int channelIndex()
{
    for (int i = 0; i < channels.getNumChannels(); i++) {
        meshtastic_Channel &c = channels.getByIndex(i);
        if (c.role != meshtastic_Channel_Role_DISABLED && !strcasecmp(c.settings.name, CHANNEL) && c.settings.psk.size == 32 &&
            !memcmp(c.settings.psk.bytes, chanKey, 32))
            return i;
    }
    return -1;
}

// The group's channel, added in a free slot the same way the app adds it, when the board doesn't have it yet.
int ensureChannel()
{
    int i = channelIndex();
    if (i >= 0)
        return i;
    int slotIdx = -1;
    for (int k = 1; k < channels.getNumChannels(); k++) {
        meshtastic_Channel &c = channels.getByIndex(k);
        if (c.role != meshtastic_Channel_Role_DISABLED && !strcasecmp(c.settings.name, CHANNEL)) {
            slotIdx = k; // an old RF Sentinel channel (another group) is replaced
            break;
        }
        // Else the first empty slot, as the app does: the Meshtastic app shows every slot skipped below ours as an
        // open "LongFast" channel.
        if (c.role == meshtastic_Channel_Role_DISABLED && slotIdx < 0)
            slotIdx = k;
    }
    if (slotIdx < 0) {
        if (!warnedChannel)
            LOG_WARN("RFSentinel: no free channel slot for Sentinel Link, matches not sent");
        warnedChannel = true;
        return -1;
    }
    meshtastic_Channel c = meshtastic_Channel_init_zero;
    c.index = slotIdx;
    c.has_settings = true;
    c.role = meshtastic_Channel_Role_SECONDARY;
    strncpy(c.settings.name, CHANNEL, sizeof c.settings.name - 1);
    c.settings.psk.size = 32;
    memcpy(c.settings.psk.bytes, chanKey, 32);
    channels.setChannel(c);
    channels.onConfigChanged();
    nodeDB->saveToDisk(SEGMENT_CHANNELS);
    LOG_INFO("RFSentinel: Sentinel Link channel added in slot %d", slotIdx);
    return slotIdx;
}

void put32be(uint8_t *p, uint32_t v)
{
    p[0] = v >> 24;
    p[1] = v >> 16;
    p[2] = v >> 8;
    p[3] = v;
}

void text(uint8_t *body, size_t &n, const char *s, size_t len, size_t max)
{
    if (len > max) {
        len = max;
        while (len && (s[len] & 0xc0) == 0x80) // don't cut a UTF-8 character in two
            len--;
    }
    body[n++] = len;
    memcpy(body + n, s, len);
    n += len;
}

size_t deviceSize(const Seen &s)
{
    size_t n = 9 + (s.nameLen ? 1 + s.nameLen : 0);
    for (int k = 0; k < s.rules; k++) {
        Rule r = ruleAt(s.rule[k]);
        n += 1 + catLen[r.cat] + 1 + 1 + r.labelLen;
    }
    return n;
}

// [mac][flags][signal][age][name][matches], as the app's MeshCodec.
void put(uint8_t *body, size_t &n, Seen &s, uint32_t now)
{
    memcpy(body + n, s.mac, 6);
    n += 6;
    body[n++] = (s.wifi ? 1 : 0) | (s.nameLen ? 2 : 0) | (s.rules << 2);
    body[n++] = (uint8_t)s.rssi;
    uint32_t age = (now - s.at.lastMs) / 1000;
    body[n++] = age > 255 ? 255 : age;
    if (s.nameLen)
        text(body, n, s.name, s.nameLen, 24);
    for (int k = 0; k < s.rules; k++) {
        Rule r = ruleAt(s.rule[k]);
        text(body, n, cats[r.cat], catLen[r.cat], 20);
        body[n++] = r.conf > 100 ? 100 : r.conf;
        text(body, n, r.label, r.labelLen, 32);
    }
}

int64_t phoneStart; // when this board started by the phone's clock, 0: no phone said the time since

// The time for what is sent, 0: not known. A mesh node with a wrong clock gives it to every node around, and the app drops
// what is 15 minutes off: an app that takes packets without a time gets none rather than a doubtful one.
uint32_t clockNow()
{
    return phoneStart ? phoneStart + esp_timer_get_time() / 1000000 : getValidTime(live ? RTCQualityNTP : RTCQualityFromNet);
}

// The start of a body: [flags][time][the board's place, when known][name].
void begin(uint8_t *body, size_t &n, uint32_t unix, bool sayName)
{
    bool pos = (localPosition.latitude_i || localPosition.longitude_i) &&
               (config.position.fixed_position || (unix && localPosition.time && unix - localPosition.time < 900));
    body[n++] = (pos ? 1 : 0) | (sayName ? 2 : 0);
    put32be(body + n, unix); // 0: [clockNow] doesn't know, the app uses its own
    n += 4;
    if (pos) {
        put32be(body + n, (uint32_t)(int32_t)(localPosition.latitude_i / 100));
        put32be(body + n + 4, (uint32_t)(int32_t)(localPosition.longitude_i / 100));
        n += 8;
    }
    if (sayName)
        text(body, n, name, nameLen, 24);
}

bool netDue(const Seen &s, uint32_t now, uint32_t again)
{
    return rfsplan::fullDue({s.at.lastMs, s.netMs, s.netMs}, s.rules || now - s.netMs >= again, false, now);
}

// Whole records: watchlist matches first, then everything else in the room left. [net]: for WiFi, with its own sent times,
// and [again] ms before a repeat.
int pack(uint8_t *body, size_t &n, uint32_t now, bool net, int &matched, uint32_t again = 0)
{
    Seen *end = seen + MAX_SEEN + nothers;
    int count = 0;
    for (int pass = 0; pass < 2; pass++)
        while (true) {
            Seen *best = nullptr;
            auto sent = [&](const Seen &s) { return net ? s.netMs : s.at.fullMs; };
            for (Seen *s = pass ? seen + MAX_SEEN : seen; s < (pass ? end : seen + MAX_SEEN); s++) {
                if (!s->used || !(net ? netDue(*s, now, again) : rfsplan::fullDue(s->at, s->rules, live, now)) ||
                    n + deviceSize(*s) > MAX_BODY)
                    continue;
                // Never sent before the repeats, then the strongest.
                if (!best || (!sent(*s) && sent(*best)) || (!sent(*s) == !sent(*best) && s->rssi > best->rssi))
                    best = s;
            }
            if (!best)
                break;
            put(body, n, *best, now);
            if (net) {
                best->netMs = now;
            } else {
                best->at.sentMs = best->at.fullMs = now;
                best->sentRssi = best->rssi;
            }
            count++;
            matched += !pass;
        }
    return count;
}

// Header, body and tag into [out]; the length, or 0 when it can't be sealed. Every packet, LoRa or WiFi, gets its number here.
size_t seal(uint8_t version, const uint8_t *body, size_t n, uint8_t *out)
{
    uint32_t c;
    if (!nextCounter(c))
        return 0;
    out[0] = 0x52; // the app's MeshCodec: magic, version
    out[1] = version;
    memcpy(out + 2, groupTag, 4);
    memcpy(out + 6, origin, 8);
    put32be(out + 14, c);
    mbedtls_gcm_context gcm;
    mbedtls_gcm_init(&gcm);
    bool ok = mbedtls_gcm_setkey(&gcm, MBEDTLS_CIPHER_ID_AES, msgKey, 256) == 0 &&
              mbedtls_gcm_crypt_and_tag(&gcm, MBEDTLS_GCM_ENCRYPT, n, out + 6, 12, out, HEADER, body, out + HEADER, TAG,
                                        out + HEADER + n) == 0;
    mbedtls_gcm_free(&gcm);
    if (!ok) {
        LOG_ERROR("RFSentinel: could not seal the Sentinel Link packet");
        return 0;
    }
    return HEADER + n + TAG;
}

void transmit(const uint8_t *b, size_t n, int ch, bool reliable, uint32_t now)
{
    meshtastic_MeshPacket *p = router->allocForSending();
    memcpy(p->decoded.payload.bytes, b, n);
    p->decoded.payload.size = n;
    p->decoded.portnum = meshtastic_PortNum_PRIVATE_APP;
    p->channel = ch;
    p->to = NODENUM_BROADCAST;
    if (hops && hops < p->hop_limit) // the app's Hops, at most the board's own
        p->hop_limit = hops;
    p->priority = reliable ? meshtastic_MeshPacket_Priority_RELIABLE : meshtastic_MeshPacket_Priority_BACKGROUND;
    // 16 bytes of LoRa header and about 5 of protobuf around the payload. The gap grows from this at each check.
    airMs = RadioLibInterface::instance->getPacketTime(n + 21);
    service->sendToMesh(p, RX_SRC_LOCAL, false);
    lastSendMs = now;
}

void send(uint32_t now)
{
    Seen *end = seen + MAX_SEEN + nothers;
    int full = 0, refs = 0;
    bool match = false, fresh = false, heard = false;
    for (Seen *s = seen; s < end; s++) {
        if (!s->used)
            continue;
        heard = true;
        if (rfsplan::fullDue(s->at, s->rules, live, now)) {
            full++;
            fresh |= !s->at.fullMs;
            match |= s->rules && !s->at.fullMs;
        }
        if (live && !s->clash && rfsplan::refDue(s->at, s->rssi - s->sentRssi, now))
            refs++;
    }
    if (config.lora.region == meshtastic_Config_LoRaConfig_RegionCode_UNSET)
        why = "noregion";
    else if (!config.lora.tx_enabled || !RadioLibInterface::instance)
        why = "txoff";
    else if (!heard)
        why = "nothing"; // heard no device yet
    else {
        if (!sentPackets)
            why = "ready";
        if (!full && !refs)
            return;
        float duty = config.lora.override_duty_cycle ? 100 : myRegion->dutyCycle;
        float util = airTime->channelUtilizationPercent(), airTx = airTime->utilizationTXPercent();
        if (!live) { // an older app's setup: the pace and packets it knows
            if (lastSendMs && now - lastSendMs < rfsplan::OLD_GAP_MS)
                return;
        } else if (lastSendMs && now - lastSendMs < rfsplan::gapMs(airMs, fresh, match ? 0 : util, airTx, duty)) {
            return;
        }
        if (!rfsplan::allowed(match, util, airTx, duty)) {
            why = "busy";
            return;
        }
        uint32_t unix = clockNow();
        if (!unix && !live) {
            why = "noclock"; // an older app drops a packet without a time
            return;
        }
        int ch = ensureChannel();
        if (ch < 0) {
            why = "nochannel";
            return;
        }
        bool useRefs = live && rfsplan::refsNext(full, refs, now - lastRefsMs) && !match;
        uint8_t body[MAX_BODY];
        size_t n = 0;
        // The name now and then, like the app: the group remembers it, and it takes the room of two devices.
        bool sayName = nameLen && (!live || !lastNameMs || now - lastNameMs >= rfsplan::FULL_AGAIN_LIVE_MS);
        begin(body, n, unix, sayName);
        int count = 0, matched = 0;
        if (useRefs) {
            size_t at = n++;
            for (Seen *s = seen; s < end && n + 3 <= MAX_BODY && count < 255; s++) {
                if (!s->used || s->clash || !rfsplan::refDue(s->at, s->rssi - s->sentRssi, now))
                    continue;
                body[n++] = s->id >> 8;
                body[n++] = s->id;
                body[n++] = (uint8_t)s->rssi;
                s->at.sentMs = now;
                s->sentRssi = s->rssi;
                count++;
            }
            body[at] = count;
            lastRefsMs = now;
        } else {
            count = pack(body, n, now, false, matched);
        }
        uint8_t out[HEADER + MAX_BODY + TAG];
        size_t len = count ? seal(useRefs ? V_LIVE : V_DEVICES, body, n, out) : 0;
        if (!len)
            return;
        transmit(out, len, ch, match, now);
        if (sayName)
            lastNameMs = now;
        sentPackets++;
        why = "sending";
        LOG_INFO("RFSentinel: sent %d device(s), %d matched, to the Sentinel Link group%s", count, matched,
                 useRefs ? ", short" : ""); // never addresses or names
    }
}

const char *stateWord()
{
    if (enabled && stopped)
        return "stopped";
    if (enabled && config.lora.region == meshtastic_Config_LoRaConfig_RegionCode_UNSET)
        return "noregion";
    return enabled && noWifi ? "nowifi" : why.load();
}

uint8_t controlBits()
{
    return (enabled && !stopped ? 1 : 0) | (saving ? 2 : 0) | (rfsnet::on() ? 8 : 0);
}

// False: it could not be kept on flash, and then nothing changes. [seq]: over LoRa, used up by this.
bool act(uint8_t command, const uint32_t *seq)
{
    static_assert(MAX_COMMAND == 5, "a new command is handled here");
    bool stop = command == 1 ? false : command == 2 ? true : stopped.load();
    bool save = command == 3 ? true : command == 4 ? false : saving.load();
    uint32_t s = seq ? *seq : lastSeq;
    if (s != lastSeq || stop != stopped || save != saving) {
        const uint8_t b[5] = {(uint8_t)s, (uint8_t)(s >> 8), (uint8_t)(s >> 16), (uint8_t)(s >> 24),
                              (uint8_t)((stop ? 1 : 0) | (save ? 2 : 0))};
        if (!writeFile(CONTROL_FILE, b, sizeof b))
            return false;
    }
    lastSeq = s;
    stopped = stop;
    saving = save;
    if (command == 5)
        restartMs = millis() | 1;
    return true;
}

// A Sentinel Link packet off the mesh (main loop). Only a command of our group to this board does anything.
void received(const uint8_t *b, size_t n)
{
    constexpr size_t BODY = 1 + 4 + 4 + 8 + 1;
    if (!enabled || n < HEADER + BODY + TAG || n > HEADER + MAX_BODY + TAG || b[0] != 0x52 || b[1] != V_COMMAND ||
        memcmp(b + 2, groupTag, 4))
        return;
    uint8_t body[MAX_BODY];
    size_t len = n - HEADER - TAG;
    mbedtls_gcm_context gcm;
    mbedtls_gcm_init(&gcm);
    bool ok = mbedtls_gcm_setkey(&gcm, MBEDTLS_CIPHER_ID_AES, msgKey, 256) == 0 &&
              mbedtls_gcm_auth_decrypt(&gcm, len, b + 6, 12, b, HEADER, b + HEADER + len, TAG, b + HEADER, body) == 0;
    mbedtls_gcm_free(&gcm);
    if (!ok || memcmp(body + 9, origin, 8) || body[17] > MAX_COMMAND)
        return;
    auto get32 = [&](int i) { return (uint32_t)body[i] << 24 | body[i + 1] << 16 | body[i + 2] << 8 | body[i + 3]; };
    uint32_t unix = clockNow(), seq = get32(5), now = millis();
    int64_t off = (int64_t)get32(1) - unix;
    if (seq <= lastSeq || (unix && (off > 600 || off < -600))) {
        if (!answer && (!refusedMs || now - refusedMs >= REFUSED_MS)) { // tells the app the number to go on from
            answer = STATE;
            refusedMs = now ? now : 1;
        }
        return;
    }
    if (act(body[17], &seq)) {
        answer = ACCEPTED;
        LOG_INFO("RFSentinel: command %u from the group", (unsigned)body[17]);
    }
}

// The state packet that is waiting, as soon as the air time limits let it out.
void sendState(uint32_t now)
{
    if (config.lora.region == meshtastic_Config_LoRaConfig_RegionCode_UNSET || !config.lora.tx_enabled ||
        !RadioLibInterface::instance || (lastSendMs && now - lastSendMs < rfsplan::MIN_GAP_MS) ||
        !rfsplan::allowed(answer == ACCEPTED, airTime->channelUtilizationPercent(), airTime->utilizationTXPercent(),
                          config.lora.override_duty_cycle ? 100 : myRegion->dutyCycle))
        return;
    int ch = ensureChannel();
    if (ch < 0)
        return;
    uint8_t body[MAX_BODY], out[HEADER + MAX_BODY + TAG];
    uint64_t minutes = esp_timer_get_time() / 60000000;
    uint16_t up = minutes > 0xffff ? 0xffff : minutes;
    int battery = powerStatus && powerStatus->getHasBattery() ? powerStatus->getBatteryChargePercent() : 255;
    if (battery > 100 && battery != 255)
        battery = 100; // Meshtastic says 101 on external power
    body[0] = 0;
    put32be(body + 1, clockNow());
    put32be(body + 5, lastSeq);
    body[9] = controlBits() | (answer == ACCEPTED ? 4 : 0);
    body[10] = up >> 8;
    body[11] = up;
    body[12] = battery;
    put32be(body + 13, sentPackets);
    size_t n = 17;
    const char *w = stateWord();
    text(body, n, w, strlen(w), 24);
    size_t len = seal(V_STATE, body, n, out);
    if (!len)
        return;
    transmit(out, len, ch, answer == ACCEPTED, now);
    answer = NONE;
}

class CommandModule : public SinglePortModule
{
  public:
    CommandModule() : SinglePortModule("RFSentinelCommands", meshtastic_PortNum_PRIVATE_APP) {}

  protected:
    ProcessMessage handleReceived(const meshtastic_MeshPacket &p) override
    {
        received(p.decoded.payload.bytes, p.decoded.payload.size);
        return ProcessMessage::CONTINUE;
    }
};

void use(uint8_t *b, size_t n)
{
    uint8_t *old = blob;
    if (!parse(b, n)) {
        LOG_WARN("RFSentinel: the phone's watch setup was not valid, kept the old one");
        free(b);
        return;
    }
    blob = b;
    blobLen = n;
    starved = noWifi = false;
    hash = enabled ? fnv(b, n) : 0;
    free(old);
    if (seen && !enabled) {
        free(seen);
        seen = nullptr;
    } else if (seen) {
        memset(seen, 0, (MAX_SEEN + nothers) * sizeof(Seen));
    } else if (enabled && !makeTables()) {
        enabled = false;
        starved = true;
        starvedMs = millis();
        why = "waiting";
        return;
    }
    why = enabled ? "ready" : "off";
    lastNameMs = 0;
    warnedChannel = channelTried = false;
    LOG_INFO("RFSentinel: works without the phone: %s, %u rules", enabled ? "on" : "off", (unsigned)nrules);
}

void load()
{
    uint8_t *b = (uint8_t *)malloc(MAX_SETUP);
    if (!b) {
        starved = true; // asked again later
        starvedMs = millis();
        return;
    }
    size_t n = readFile(SETUP_FILE, b, MAX_SETUP);
    onFlash = n;
    if (n) {
        uint8_t *fit = (uint8_t *)realloc(b, n);
        use(fit ? fit : b, n);
    } else {
        free(b);
    }
}

// No memory to watch: gives back what the setup took, or Meshtastic itself runs short. [enabled] is off, so nothing reads it.
void unload()
{
    free(blob);
    blob = nullptr;
    blobLen = nrules = 0;
}

} // namespace

void begin()
{
    loadCounter();
    uint32_t n0 = 0;
    readFile(BOOTS_FILE, (uint8_t *)&n0, sizeof n0);
    boots = ++n0; // starts since the board was last erased: 1 = factory fresh
    writeFile(BOOTS_FILE, (const uint8_t *)&n0, sizeof n0);
    uint8_t c[5];
    if (readFile(CONTROL_FILE, c, sizeof c) == sizeof c) {
        lastSeq = c[0] | (c[1] << 8) | (c[2] << 16) | ((uint32_t)c[3] << 24);
        stopped = c[4] & 1;
        saving = c[4] & 2;
    }
    new CommandModule(); // Meshtastic keeps the list
    load();
    if (starved)
        unload();
}

void chunk(const uint8_t *b, size_t n)
{
    if (n < 4)
        return;
    size_t off = b[0] | (b[1] << 8), total = b[2] | (b[3] << 8);
    b += 4;
    n -= 4;
    if (!total || total > MAX_SETUP)
        return;
    uint8_t *fresh = off == 0 ? (uint8_t *)malloc(total) : nullptr;
    uint8_t *drop = nullptr, *drop2 = nullptr;
    {
        concurrency::LockGuard g(&lock);
        if (off == 0) {
            drop = incoming;
            incoming = fresh;
            inTotal = total;
            inGot = 0;
        }
        if (incoming && off == inGot && total == inTotal && off + n <= inTotal) {
            memcpy(incoming + off, b, n);
            inGot += n;
            if (inGot == inTotal) {
                drop2 = complete; // a setup still waiting is replaced
                complete = incoming;
                completeLen = inTotal;
                incoming = nullptr;
            }
        } else if (off != 0) {
            drop = incoming; // a chunk was lost: wait for the phone to start again
            incoming = nullptr;
        }
    }
    free(drop);
    free(drop2);
}

bool wifiFits(bool fits)
{
    noWifi = false;
    if (fits || !seen || psram())
        return true;
    noWifi = !lessRoom();
    return noWifi;
}

bool lessRoom()
{
    int n = nothers / 2;
    if (!seen || psram() || n < MIN_OTHERS)
        return false;
    free(seen);
    seen = nullptr;
    if (!makeTables(n, 0)) { // no [TABLE_ROOM] asked: more than this was just given back
        enabled = false;
        starved = true;
        starvedMs = millis();
        why = "nomemory";
        unload();
    }
    return true;
}

bool on()
{
    return enabled && nrules && !stopped;
}

void clock(uint32_t unix)
{
    phoneStart = (int64_t)unix - esp_timer_get_time() / 1000000;
}

uint32_t setupHash()
{
    return hash;
}

size_t state(char *text, size_t cap)
{
    char id[17];
    for (int i = 0; i < 8; i++)
        snprintf(id + 2 * i, 3, "%02x", origin[i]);
    return snprintf(text, cap, "state=%s;sent=%u;boots=%u;id=%s;ctl=%x;", stateWord(), (unsigned)sentPackets, (unsigned)boots, id,
                    controlBits());
}

bool wish(uint8_t command)
{
    if (command > MAX_COMMAND)
        return false;
    uint32_t w = wishes;
    while (!wishes.compare_exchange_weak(w, w << 8 | (command + 1)))
        ;
    return true;
}

bool resting()
{
    return saving && millis() % 60000 >= 15000;
}

bool mayRestart()
{
    return live;
}

bool netDue(bool any, uint32_t again)
{
    uint32_t now = millis();
    for (Seen *s = seen; seen && s < seen + MAX_SEEN + nothers; s++)
        if (s->used && (any ? netDue(*s, now, again) : s->rules && !s->netMs))
            return true;
    return false;
}

int netPackets(rfsnet::Packet *to, int max, uint32_t again)
{
    uint32_t now = millis(), unix = clockNow();
    netJobMs = now = now ? now : 1;
    if (!on() || (!unix && !live))
        return 0;
    int made = 0;
    for (; made < max; made++) {
        uint8_t body[MAX_BODY];
        size_t n = 0;
        int matched = 0;
        begin(body, n, unix, nameLen && !made);
        if (!pack(body, n, now, true, matched, again))
            break;
        if (!(to[made].len = seal(V_DEVICES, body, n, to[made].b)))
            return made ? made : -1;
    }
    return made;
}

void netSent(bool ok)
{
    for (Seen *s = seen; !ok && seen && s < seen + MAX_SEEN + nothers; s++)
        if (s->netMs == netJobMs)
            s->netMs = 0;
}

void record(const uint8_t *r, size_t n)
{
    if (!on() || n < 3)
        return;
    size_t len = r[1] | (r[2] << 8);
    if (3 + len > n)
        return;
    if (r[0] == rfs::REC_WIFI)
        wifiRecord(r + 3, len);
    else if (r[0] == rfs::REC_BLE)
        bleRecord(r + 3, len);
}

bool loop(bool linked)
{
    uint8_t *b;
    size_t n;
    {
        concurrency::LockGuard g(&lock);
        b = complete;
        n = completeLen;
        complete = nullptr;
    }
    static bool was; // also changed by a command between two turns
    uint32_t w = wishes.exchange(0);
    for (int i = 0; i < 4; i++, w <<= 8)
        if (w >> 24)
            act((w >> 24) - 1, nullptr);
    if (b) {
        use(b, n);
        bool waits = starved && !blob; // this one was refused: the setup waiting on flash stays
        bool saved = waits || (enabled || starved ? writeFile(SETUP_FILE, blob, blobLen) : removeFile(SETUP_FILE));
        onFlash = saved;
        if (!saved)
            LOG_WARN("RFSentinel: could not keep the watch setup on flash: it lasts until the board restarts");
        if (starved)
            unload();
    }
    uint32_t now = millis();
    static uint32_t roomMs;
    static bool wasLinked;
    bool look = b || !wasLinked || now - roomMs >= 1000; // at once when a phone links: its new setup comes right behind
    wasLinked = linked;
    if (linked && enabled && onFlash && look) { // the phone does the watching now, and may send a new setup
        roomMs = now;
        if (!psram() && heap_caps_get_free_size(MALLOC_CAP_INTERNAL) < LINKED_ROOM) {
            LOG_INFO("RFSentinel: little memory left, the watch setup waits on flash until the phone leaves");
            enabled = false;
            starved = true;
            starvedMs = now;
            why = "waiting";
            free(seen);
            seen = nullptr;
            unload();
        }
    }
    if (starved && !linked && now - starvedMs >= 10000) { // the radios stopped with the phone's link: there is more room now
        starvedMs = now;
        load();
        if (starved) {
            why = "nomemory";
            unload();
        }
    }
    if (enabled && !linked && !channelTried) { // commands come in on it, so it can't wait for the first packet
        channelTried = true;
        ensureChannel();
    }
    if (!saidHello && now >= 60000) {
        saidHello = true;
        if (enabled && !answer)
            answer = STATE;
    }
    if (answer && enabled)
        sendState(now);
    // The answer first, and time to leave the antenna, but a busy channel doesn't hold the restart up for ever.
    int32_t told = now - restartMs; // signed: the command can come after [now] was read
    if (restartMs && (told >= 30000 || (!answer && told >= 1000 && (!lastSendMs || now - lastSendMs >= 8000)))) {
        restartMs = 0;
        rebootAtMsec = now + 2000;
    }
    if (!linked && on())
        send(now);
    bool changed = on() != was;
    was = on();
    return changed;
}

} // namespace rfsalone

#endif
