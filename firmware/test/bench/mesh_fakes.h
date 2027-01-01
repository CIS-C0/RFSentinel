// The parts of Meshtastic that firmware/src uses, for module_test.cpp. SPDX-License-Identifier: GPL-3.0-only
#pragma once
#include "net_fakes.h"
#include <strings.h>
#include <sys/time.h>
#define ARCH_ESP32 1
#define APP_VERSION_SHORT 2.7.26
#define APP_ENV tlora-t3s3-v1
#define optstr2(x) #x
#define optstr(x) optstr2(x)
#define EMU_LOG(...) do { if (0) printf(__VA_ARGS__); } while (0)
#define LOG_INFO EMU_LOG
#define LOG_WARN EMU_LOG
#define LOG_ERROR EMU_LOG
#define LOG_DEBUG EMU_LOG
inline std::atomic<uint32_t> emuNow{1000};
inline uint32_t millis() { return emuNow; }

namespace concurrency
{
struct Lock { std::mutex m; };
struct LockGuard { Lock *l; LockGuard(Lock *l) : l(l) { l->m.lock(); } ~LockGuard() { l->m.unlock(); } };
struct OSThread { OSThread(const char *) {} int32_t disable() { return -1; } virtual int32_t runOnce() = 0; virtual ~OSThread() {} };
} // namespace concurrency
inline concurrency::Lock emuSpi, *spiLock = &emuSpi;

struct Stream {
    std::string out;
    int room = 1000;
    int availableForWrite() { return room; }
    size_t write(const uint8_t *p, size_t n) { out.append((const char *)p, n); return n; }
};

// Flash as LittleFS on ESP-IDF behaves: opened to write, a file is empty at once; its new content counts once it is closed. [emuFlashCut]: the power goes after so many bytes.
inline std::map<std::string, std::string> emuFlash;
inline int emuFlashCut = -1;
inline bool emuFlashFull;
struct PowerCut {};
struct EmuFile {
    std::string path, b;
    bool ok, wr;
    explicit operator bool() const { return ok; }
    size_t size() { return b.size(); }
    size_t read(uint8_t *p, size_t n) { memcpy(p, b.data(), n); return n; }
    size_t write(const uint8_t *p, size_t n)
    {
        if (emuFlashFull) return 0;
        if (emuFlashCut >= 0 && (emuFlashCut -= (int)n) < 0) { emuFlashCut = -1; throw PowerCut(); }
        b.append((const char *)p, n);
        return n;
    }
    void close() { if (wr) emuFlash[path] = b; }
};
#define FILE_O_WRITE 1
#define FILE_O_READ 0
struct EmuFs {
    EmuFile open(const char *p, int w)
    {
        if (w) { emuFlash[p] = ""; return {p, "", true, true}; }
        auto i = emuFlash.find(p);
        return i == emuFlash.end() ? EmuFile{p, "", false, false} : EmuFile{p, i->second, true, false};
    }
    bool remove(const char *p) { return emuFlash.erase(p); }
    bool rename(const char *a, const char *b)
    {
        if (!emuFlash.count(a)) return false;
        emuFlash[b] = emuFlash[a];
        return emuFlash.erase(a);
    }
};
inline EmuFs FSCom;

enum { meshtastic_Config_BluetoothConfig_PairingMode_NO_PIN = 2, meshtastic_Config_LoRaConfig_RegionCode_UNSET = 0, SEGMENT_CHANNELS = 1 };
struct EmuConfig {
    struct { bool wifi_enabled = false; } network;
    struct { int mode = 0; } bluetooth;
    struct { int region = 1; bool tx_enabled = true, override_duty_cycle = false; } lora;
    struct { bool fixed_position = false; } position;
};
inline EmuConfig config;
struct EmuModuleConfig { struct { bool enabled = false; } paxcounter; };
inline EmuModuleConfig moduleConfig;
struct EmuPosition { int32_t latitude_i, longitude_i; uint32_t time; };
inline EmuPosition localPosition;
struct EmuRegion { float dutyCycle = 100; };
inline EmuRegion emuRegion, *myRegion = &emuRegion;
enum LoRaRadioType { NO_RADIO, SX1262_RADIO };
inline LoRaRadioType radioType = SX1262_RADIO;
enum RTCQuality { RTCQualityNone, RTCQualityDevice, RTCQualityFromNet, RTCQualityNTP, RTCQualityGPS };
inline std::atomic<uint32_t> emuClock{0};
inline std::atomic<int> emuClockSets{0}, emuClockSetsInBle{0};
inline thread_local bool emuInBleTask;
inline std::atomic<int> emuClockQuality{RTCQualityGPS}; // where a clock set by a test comes from
inline uint32_t getValidTime(int least) { return emuClockQuality >= least ? emuClock.load() : 0; }
inline void perhapsSetRTC(int q, const timeval *tv)
{
    if (emuClock && q <= emuClockQuality) return; // as gps/RTC.cpp: only a better one counts
    emuClock = (uint32_t)tv->tv_sec; emuClockQuality = q; emuClockSets++;
    if (emuInBleTask) emuClockSetsInBle++;
}

// PowerFSM.h and sleep.h, as src/PowerFSM.cpp with power saving or as a router: screen on for 10 minutes, dark for one, then
// asleep with both radios, awake for a moment every 5 minutes. The processor is slowed down once Meshtastic has started.
enum { EVENT_WAKE_TIMER = 2, EVENT_CONTACT_FROM_PHONE = 9, EVENT_INPUT = 17 };
struct State { uint32_t ms; };
inline State stateON{600000}, statePOWER{0}, stateSERIAL{0}, stateDARK{60000}, stateNB{10000}, stateLS{300000};
inline bool emuAsRouter;
struct EmuPowerFsm {
    State *at = &statePOWER;
    uint32_t since = 0;
    void go(State *s) { at = s; since = emuNow; }
    State *getState() const { return at; }
    void trigger(int e)
    {
        if (e == EVENT_CONTACT_FROM_PHONE && at == &stateDARK) go(&stateDARK);
        if (e == EVENT_WAKE_TIMER && at == &stateLS) go(emuAsRouter ? &stateNB : &stateDARK);
        if (e == EVENT_INPUT && at != &stateSERIAL && at != &statePOWER) go(&stateON);
    }
    void time()
    {
        if (!at->ms || emuNow - since < at->ms) return;
        if (at == &stateLS) trigger(EVENT_WAKE_TIMER);
        else go(at == &stateON ? &stateDARK : &stateLS);
    }
};
inline EmuPowerFsm powerFSM;
inline std::atomic<int> emuMhz{80};
inline uint32_t getCpuFrequencyMhz() { return emuMhz; }
inline void setCPUFast(bool on) { emuMhz = on ? 240 : 80; }

typedef enum { meshtastic_Channel_Role_DISABLED, meshtastic_Channel_Role_PRIMARY, meshtastic_Channel_Role_SECONDARY } EmuRole;
struct meshtastic_Channel {
    int index;
    bool has_settings;
    struct { char name[12]; struct { size_t size; uint8_t bytes[32]; } psk; } settings;
    EmuRole role;
};
#define meshtastic_Channel_init_zero {}
struct EmuChannels {
    meshtastic_Channel c[8] = {};
    int getNumChannels() { return 8; }
    meshtastic_Channel &getByIndex(int i) { return c[i]; }
    void setChannel(const meshtastic_Channel &x) { c[x.index] = x; }
    void onConfigChanged() {}
};
inline EmuChannels channels;
struct EmuNodeDb { int saves = 0; void saveToDisk(int) { saves++; } };
inline EmuNodeDb emuNodeDb, *nodeDB = &emuNodeDb;
struct EmuAir { float util = 0, tx = 0; float channelUtilizationPercent() { return util; } float utilizationTXPercent() { return tx; } };
inline EmuAir emuAir, *airTime = &emuAir;
struct RadioLibInterface { static RadioLibInterface *instance; uint32_t getPacketTime(uint32_t n) { return 300 + 7 * n; } };
inline RadioLibInterface emuRadio, *RadioLibInterface::instance = &emuRadio;
enum { meshtastic_PortNum_PRIVATE_APP = 256, meshtastic_MeshPacket_Priority_RELIABLE = 70, meshtastic_MeshPacket_Priority_BACKGROUND = 10, RX_SRC_LOCAL = 0 };
#define NODENUM_BROADCAST 0xffffffffu
struct meshtastic_MeshPacket {
    struct { struct { size_t size; uint8_t bytes[233]; } payload; int portnum; } decoded;
    int channel;
    uint32_t to;
    uint8_t hop_limit;
    int priority;
};
struct EmuRouter { meshtastic_MeshPacket *allocForSending() { auto p = new meshtastic_MeshPacket(); p->hop_limit = 3; return p; } };
inline EmuRouter emuRouter, *router = &emuRouter;
struct EmuSent { uint32_t at; std::string payload; int hops; };
inline std::vector<EmuSent> emuSent;
struct EmuService {
    void sendToMesh(meshtastic_MeshPacket *p, int, bool)
    {
        emuSent.push_back({millis(), std::string((char *)p->decoded.payload.bytes, p->decoded.payload.size), p->hop_limit});
        delete p;
    }
};
inline EmuService emuService, *service = &emuService;

namespace meshtastic
{
struct PowerStatus {
    bool getHasBattery() { return true; }
    uint8_t getBatteryChargePercent() { return 87; }
};
} // namespace meshtastic
inline meshtastic::PowerStatus emuPower, *powerStatus = &emuPower;
enum class ProcessMessage { CONTINUE, STOP };
struct SinglePortModule;
inline SinglePortModule *emuModule;
struct SinglePortModule {
    SinglePortModule(const char *, int) { emuModule = this; }
    virtual ~SinglePortModule() {}
    virtual ProcessMessage handleReceived(const meshtastic_MeshPacket &) = 0;
};
