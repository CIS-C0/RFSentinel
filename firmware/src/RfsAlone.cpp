// RFS-32 "works without the phone". See RfsAlone.h.
// SPDX-License-Identifier: GPL-3.0-only
#include "RfsAlone.h"
#include "configuration.h"

#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH

#include "Channels.h"
#include "FSCommon.h"
#include "MeshService.h"
#include "NodeDB.h"
#include "RfsLed.h"
#include "RfsWire.h"
#include "Router.h"
#include "SPILock.h"
#include "concurrency/LockGuard.h"
#include "gps/RTC.h"
#include <esp_random.h>
#include <mbedtls/gcm.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>

namespace rfsalone
{
namespace
{

constexpr size_t MAX_SETUP = 16 * 1024;
constexpr uint16_t MAX_RULES = 1024;
constexpr int MAX_CATS = 32;
constexpr int MAX_SEEN = 24;
constexpr int MAX_OTHERS = 32;              // devices no rule matched: they fill what room the matches leave
constexpr uint32_t OTHER_AGAIN_MS = 5 * 60000; // an unmatched device still around is sent again this often
constexpr uint32_t SEND_GAP_MS = 30000;     // at most one packet every 30 s: LoRa airtime is shared by all
constexpr uint32_t FORGET_MS = 10 * 60000;  // a device not heard for 10 min is sent again as new
constexpr uint32_t COUNTER_BLOCK = 64;      // counters reserved on flash at a time, so a nonce never repeats
constexpr size_t HEADER = 18, TAG = 16, MAX_BODY = 233 - HEADER - TAG - 3; // as the app's MeshCodec
constexpr const char *SETUP_FILE = "/prefs/rfsalone.bin";
constexpr const char *COUNTER_FILE = "/prefs/rfsalone.ctr";
constexpr const char *CHANNEL = "RFSentinel";

enum Kind : uint8_t { PREFIX = 1, CONTAINS = 2, STARTS = 3, PROBE = 4, EXACT = 5, IGNORE = 0x80 };

struct Rule {
    uint8_t kind, conf, cat, patLen, labelLen;
    const char *pat, *label;
};

struct Seen {
    uint8_t mac[6];
    bool wifi, used;
    int8_t rssi;
    uint32_t firstMs, lastMs, sentMs;
    uint16_t rule[2];
    uint8_t rules, nameLen;
    char name[24];
};

// Setup (main loop only).
uint8_t *blob;
size_t blobLen;
bool enabled;
const uint8_t *msgKey, *groupTag, *chanKey;
const char *name, *cats[MAX_CATS];
uint8_t nameLen, catLen[MAX_CATS], ncat;
Rule *rules;
uint16_t nrules;
uint32_t hash;

// Chunks being received (any task) and the finished setup waiting for the main loop.
concurrency::Lock lock;
uint8_t *incoming, *complete;
size_t inTotal, inGot, completeLen;

// Sending (main loop only).
Seen seen[MAX_SEEN], others[MAX_OTHERS];
uint8_t origin[8];
uint32_t counter, counterEnd, lastSendMs;
bool warnedClock, warnedChannel;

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
    auto f = FSCom.open(path, FILE_O_WRITE);
    if (!f)
        return false;
    bool ok = f.write(b, n) == n;
    f.close();
    return ok;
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
    Rule *rs = nr ? (Rule *)malloc(nr * sizeof(Rule)) : nullptr;
    if (nr && !rs)
        return false;
    for (int i = 0; i < nr; i++) {
        Rule &r = rs[i];
        if (!need(4)) {
            free(rs);
            return false;
        }
        r.kind = b[p];
        r.conf = b[p + 1];
        r.cat = b[p + 2];
        r.patLen = b[p + 3];
        p += 4;
        if (!need(r.patLen + 1) || (!(r.kind & IGNORE) && r.cat >= nc) || !r.patLen) {
            free(rs);
            return false;
        }
        r.pat = (const char *)b + p;
        p += r.patLen;
        r.labelLen = b[p++];
        if (!need(r.labelLen) || r.labelLen > 32) {
            free(rs);
            return false;
        }
        r.label = (const char *)b + p;
        p += r.labelLen;
    }
    free(rules);
    rules = rs;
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

template <int N> Seen *slot(Seen (&table)[N], const uint8_t *mac, uint32_t now)
{
    Seen *empty = nullptr, *oldest = &table[0];
    for (auto &s : table) {
        if (s.used && !memcmp(s.mac, mac, 6))
            return &s;
        if (s.used && now - s.lastMs > FORGET_MS)
            s.used = false;
        if (!s.used && !empty)
            empty = &s;
        if (s.lastMs < oldest->lastMs)
            oldest = &s;
    }
    Seen *s = empty ? empty : oldest;
    memset(s, 0, sizeof *s);
    memcpy(s->mac, mac, 6);
    s->used = true;
    s->firstMs = now;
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
    for (uint16_t i = 0; i < nrules; i++) // your whitelist first: a trusted device is never sent
        if ((rules[i].kind & IGNORE) && matches(rules[i]))
            return;
    uint16_t hit[2];
    uint8_t hits = 0;
    for (uint16_t i = 0; i < nrules && hits < 2; i++)
        if (!(rules[i].kind & IGNORE) && matches(rules[i]))
            hit[hits++] = i;
    uint32_t now = millis();
    Seen *s = hits ? slot(seen, mac, now) : slot(others, mac, now);
    if (hits && !s->lastMs) // newly seen: flash like the app's alert would
        rfsled::flash();
    s->wifi = wifi;
    s->rssi = rssi;
    s->lastMs = now;
    s->rules = hits;
    memcpy(s->rule, hit, sizeof hit);
    if (nmLen) {
        s->nameLen = nmLen > sizeof s->name ? sizeof s->name : nmLen;
        memcpy(s->name, nm, s->nameLen);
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
        if (c.role == meshtastic_Channel_Role_DISABLED || !strcasecmp(c.settings.name, CHANNEL)) {
            slotIdx = k; // an old RF Sentinel channel (another group) is replaced
            if (c.role != meshtastic_Channel_Role_DISABLED)
                break;
        }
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
        const Rule &r = rules[s.rule[k]];
        n += 1 + catLen[r.cat] + 1 + 1 + r.labelLen;
    }
    return n;
}

bool otherDue(const Seen &s, uint32_t now)
{
    return s.used && s.lastMs > s.sentMs && (!s.sentMs || now - s.sentMs >= OTHER_AGAIN_MS);
}

void put(uint8_t *body, size_t &n, Seen &s, uint32_t now)
{
    memcpy(body + n, s.mac, 6);
    n += 6;
    body[n++] = (s.wifi ? 1 : 0) | (s.nameLen ? 2 : 0) | (s.rules << 2);
    body[n++] = (uint8_t)s.rssi;
    uint32_t age = (now - s.lastMs) / 1000;
    body[n++] = age > 255 ? 255 : age;
    if (s.nameLen)
        text(body, n, s.name, s.nameLen, 24);
    for (int k = 0; k < s.rules; k++) {
        const Rule &r = rules[s.rule[k]];
        text(body, n, cats[r.cat], catLen[r.cat], 20);
        body[n++] = r.conf > 100 ? 100 : r.conf;
        text(body, n, r.label, r.labelLen, 32);
    }
    s.sentMs = now;
}

void send(uint32_t now)
{
    bool pending = false;
    for (auto &s : seen)
        pending |= s.used && s.lastMs > s.sentMs;
    for (auto &s : others)
        pending |= otherDue(s, now);
    if (!pending || (lastSendMs && now - lastSendMs < SEND_GAP_MS))
        return;
    uint32_t unix = getValidTime(RTCQualityFromNet);
    if (!unix) {
        if (!warnedClock)
            LOG_WARN("RFSentinel: no clock yet (no phone, GPS or mesh time), matches wait");
        warnedClock = true;
        return;
    }
    int ch = ensureChannel();
    if (ch < 0)
        return;
    uint8_t body[MAX_BODY];
    size_t n = 0;
    bool pos = (localPosition.latitude_i || localPosition.longitude_i) &&
               (config.position.fixed_position || (localPosition.time && unix - localPosition.time < 900));
    body[n++] = (pos ? 1 : 0) | (nameLen ? 2 : 0);
    put32be(body + n, unix);
    n += 4;
    if (pos) {
        put32be(body + n, (uint32_t)(int32_t)(localPosition.latitude_i / 100));
        put32be(body + n + 4, (uint32_t)(int32_t)(localPosition.longitude_i / 100));
        n += 8;
    }
    if (nameLen)
        text(body, n, name, nameLen, 24);
    int count = 0, matched = 0;
    for (auto &s : seen) { // watchlist matches first
        if (!s.used || s.lastMs <= s.sentMs || n + deviceSize(s) > MAX_BODY)
            continue;
        put(body, n, s, now);
        count++;
    }
    matched = count;
    while (true) { // then everything else it heard, strongest first, in the room left
        Seen *best = nullptr;
        for (auto &s : others)
            if (otherDue(s, now) && n + deviceSize(s) <= MAX_BODY && (!best || s.rssi > best->rssi))
                best = &s;
        if (!best)
            break;
        put(body, n, *best, now);
        count++;
    }
    uint32_t c;
    if (!count || !nextCounter(c))
        return;
    uint8_t out[HEADER + MAX_BODY + TAG];
    out[0] = 0x52; // the app's MeshCodec: magic, version 1 (devices)
    out[1] = 1;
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
        return;
    }
    meshtastic_MeshPacket *p = router->allocForSending();
    memcpy(p->decoded.payload.bytes, out, HEADER + n + TAG);
    p->decoded.payload.size = HEADER + n + TAG;
    p->decoded.portnum = meshtastic_PortNum_PRIVATE_APP;
    p->channel = ch;
    p->to = NODENUM_BROADCAST;
    service->sendToMesh(p, RX_SRC_LOCAL, false);
    lastSendMs = now;
    LOG_INFO("RFSentinel: sent %d device(s), %d matched, to the Sentinel Link group", count, matched); // never addresses or names
}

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
    hash = enabled ? fnv(b, n) : 0;
    free(old);
    memset(seen, 0, sizeof seen);
    memset(others, 0, sizeof others);
    warnedChannel = false;
    LOG_INFO("RFSentinel: works without the phone: %s, %u rules", enabled ? "on" : "off", (unsigned)nrules);
}

} // namespace

void begin()
{
    loadCounter();
    uint8_t *b = (uint8_t *)malloc(MAX_SETUP);
    if (!b)
        return;
    size_t n = readFile(SETUP_FILE, b, MAX_SETUP);
    if (n) {
        uint8_t *fit = (uint8_t *)realloc(b, n);
        use(fit ? fit : b, n);
    } else {
        free(b);
    }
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

bool on()
{
    return enabled && nrules;
}

uint32_t setupHash()
{
    return hash;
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
    bool was = on();
    if (b) {
        use(b, n);
        bool saved = enabled ? writeFile(SETUP_FILE, blob, blobLen) : removeFile(SETUP_FILE);
        if (!saved)
            LOG_WARN("RFSentinel: could not keep the watch setup on flash: it lasts until the board restarts");
    }
    if (!linked && on())
        send(millis());
    return on() != was;
}

} // namespace rfsalone

#endif
