#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""The emulated test bench of the board firmware (Linux or WSL). See firmware/README.md, "Test without a board".

    python3 firmware/test/bench.py host            the module on fake hardware, under sanitizers
    python3 firmware/test/bench.py speed           how fast a device reaches the phone, next to OUI-SPY
    python3 firmware/test/bench.py native          Meshtastic's Linux build with the module: a small LoRa mesh
    python3 firmware/test/bench.py images FOLDER   release images: checked, flashed as the web flasher does, booted in QEMU
    python3 firmware/test/bench.py qemu IMAGE      the whole firmware in QEMU with an emulated phone (image: build.py --emu)
"""
import argparse
import os
import shutil
import subprocess
import sys

sys.dont_write_bytecode = True

HERE = os.path.dirname(os.path.abspath(__file__))
FW = os.path.dirname(HERE)
STUBS = """configuration.h PowerFSM.h sleep.h NodeDB.h gps/RTC.h concurrency/LockGuard.h concurrency/Lock.h concurrency/OSThread.h detect/LoRaRadioType.h
nimble/porting/nimble/include/os/os_mbuf.h NimBLEDevice.h esp_system.h esp_wifi.h freertos/ringbuf.h freertos/timers.h Channels.h FSCommon.h
MeshService.h RadioLibInterface.h Router.h SPILock.h airtime.h esp_heap_caps.h esp_random.h esp_timer.h
PowerStatus.h SinglePortModule.h WiFiClient.h WiFiClientSecure.h esp_event.h esp_netif.h lwip/netdb.h""".split()


def stubs(out, header, names=STUBS, folder="stubs"):
    for name in names:
        path = os.path.join(out, folder, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            f.write(f'#pragma once\n#include "{header}"\n')
    return os.path.join(out, folder)


def host(a):
    """The hardware-free headers and the whole module, under sanitizers."""
    inc = stubs(a.out, "mesh_fakes.h")
    both = "-fsanitize=address,undefined"
    jobs = [("plan_test", ["g++", "-std=c++17", both], "plan_test.cpp", []),
            ("relay_test", ["gcc", "-std=c11", both, "-I" + a.src], "relay_test.c", [])]
    for name, san in (("module_test", both), ("module_test_threads", "-fsanitize=thread")):
        jobs.append((name, ["g++", "-std=c++17", san, "-I" + a.src, "-I" + inc, "-I" + os.path.join(HERE, "bench")],
                     "bench/module_test.cpp", ["-lmbedcrypto", "-lpthread"]))
    bad = 0
    for name, cmd, source, libs in jobs:
        exe = os.path.join(a.out, name)
        subprocess.run(cmd + ["-g", "-O1", "-fno-sanitize-recover=all", "-o", exe, os.path.join(HERE, source)] + libs, check=True)
        print("==", name, flush=True)
        bad += subprocess.run([exe, a.out, os.path.join(HERE, "golden"), "write" if a.golden else ""]).returncode != 0
    return bad


def speed(a):
    """How fast a device reaches the phone, next to OUI-SPY's node firmware."""
    exe = os.path.join(a.out, "speed_test")
    subprocess.run(["g++", "-std=c++17", "-O2", "-I" + a.src, "-I" + stubs(a.out, "mesh_fakes.h"), "-I" + os.path.join(HERE, "bench"),
                    "-o", exe, os.path.join(HERE, "bench/speed_test.cpp"), "-lmbedcrypto", "-lpthread"], check=True)
    return subprocess.run([exe] + (["old"] if a.old_app else [])).returncode


def native(a):
    """Meshtastic's portduino build, with the module and (from the same tree) without it."""
    sys.path.insert(0, FW)
    import build
    work = os.path.join(a.out, "meshtastic")
    pio = [sys.executable, "-m", "platformio", "run", "-e", "native", "-j", "4"]
    built = os.path.join(work, ".pio", "build", "native", "meshtasticd")
    ours, stock = (os.path.join(a.out, n) for n in ("meshtasticd-rfs", "meshtasticd-stock"))
    mod = os.path.join(work, "src", "modules", "rfs")
    build.PATCHED.append("variants/native/portduino.ini")
    build.fetch(work)
    # This version is gone from PlatformIO's registry (2027-01): the same one from its own repository.
    build.apply([], [("variants/native/portduino.ini", "lovyan03/LovyanGFX@1.2.21",
                      "https://github.com/lovyan03/LovyanGFX/archive/refs/tags/1.2.21.zip", 1)], work)
    shutil.rmtree(mod, ignore_errors=True)
    if not os.path.exists(stock):
        subprocess.run(pio, cwd=work, check=True)
        shutil.copy(built, stock)
    os.makedirs(mod)
    for name in os.listdir(a.src):
        with open(os.path.join(a.src, name), encoding="utf-8") as f:
            text = f.read()
        if name != "RfsNet.cpp":  # ESP-IDF networking: tested by host, native_glue.cpp stands in here
            text = text.replace("#if defined(ARCH_ESP32) && !MESHTASTIC_EXCLUDE_BLUETOOTH", "#if 1")
        text = text.replace("class Stream;", "#include <Arduino.h>")  # in a namespace there
        if name == "RfsAlone.cpp":  # the simulated radio is another class, and its envelope takes 6 bytes of the packet
            text = text.replace("RadioLibInterface::instance->getPacketTime", "((RadioInterface *)SimRadio::instance)->getPacketTime").replace("RadioLibInterface", "SimRadio").replace('"SimRadio.h"', '"platform/portduino/SimRadio.h"')
            text = text.replace("- TAG - 3;", "- TAG - 9;")
            sent = "    lastSendMs = now;\n"
            assert text.count(sent) == 1
            text = text.replace(sent, sent + '    fprintf(stderr, "\\nBENCH handed over at %u\\n", (unsigned)now);\n')  # native_mesh.py checks the pace on it
        if name == "RFSentinelModule.cpp":
            text = text.replace("serialOut->availableForWrite() <= 0", "false")  # a socket always takes it
            text = text.replace("getCpuFrequencyMhz()", "240")
        with open(os.path.join(mod, name), "w", encoding="utf-8") as f:
            f.write(text)
    shutil.copy(os.path.join(HERE, "bench", "native_glue.cpp"), mod)
    shutil.copy(os.path.join(HERE, "bench", "esp_fakes.h"), mod)
    esp = [s for s in STUBS if s.startswith(("esp_", "freertos/", "nimble/", "NimBLE"))]
    inc = stubs(a.out, "esp_fakes.h", esp, "stubs-native")
    build.apply([p for p in build.PATCHES if "StreamAPI" in p[0]] + [
        ("src/modules/Modules.cpp", "void setupModules()\n{\n", "    extern void rfsNativeStart();\n    rfsNativeStart();\n"),
        ("variants/native/portduino.ini", "  -lyaml-cpp\n", f"  -lmbedcrypto\n  -Uunix\n  -I{inc}\n  -Isrc/modules/rfs\n")], build.REPLACES, work)
    subprocess.run(pio, cwd=work, check=True)
    shutil.copy(built, ours)
    return subprocess.run([sys.executable, os.path.join(HERE, "bench", "native_mesh.py"), ours, stock, a.out]).returncode


def qemu(a):
    """The whole firmware in QEMU."""
    return subprocess.run([sys.executable, os.path.join(HERE, "bench", "qemu_ble.py"), a.image, a.out, str(a.cycles)]).returncode


def net(a):
    """The whole firmware in QEMU, alone, sending over WiFi to a real TLS broker that fails now and then."""
    return subprocess.run([sys.executable, os.path.join(HERE, "bench", "qemu_net.py"), a.image, a.out, str(a.minutes), a.psram or "", *a.how]).returncode


# These get as far as starting Espressif's Bluetooth controller, whose radio QEMU doesn't have (0.4.0 stops there too).
# The relays' is an address fault in r_rw_rf_init. Any other stop is a failure.
NO_RADIO = {"tbeam": "assert failed: esp_bt_controller_init bt.c", "esp32s3": "EXCVADDR: 0x3fc00100", "esp32div": "EXCVADDR: 0x3fc00100"}


def images(a):
    """Each rfs32-*.factory.bin in a folder: sound, flashed over --old in two parts with nothing of the user's lost, boots."""
    import glob
    import re
    import time
    from esptool.bin_image import LoadFirmwareImage
    sys.path[:0] = [os.path.join(os.path.dirname(FW), "tools"), os.path.join(HERE, "bench")]
    import firmware_site
    from qemu_ble import Board
    bad = 0
    for path in sorted(glob.glob(os.path.join(a.image, "rfs32-*.factory.bin"))):
        kind, env, version = firmware_site.NAME.search(path).groups()
        chip, chip_id = {"ESP32": ("esp32", 0), "ESP32-S3": ("esp32s3", 9), "ESP32-C5": ("esp32c5", 23)}[firmware_site.BOARDS[env][1]]
        with open(path, "rb") as f:
            new = f.read()
        app = os.path.join(a.out, "app.bin")
        with open(app, "wb") as f:
            f.write(new[0x10000:])
        img = LoadFirmwareImage(chip, app)
        said = {"app at 0x10000, checksum": new[0x10000] == 0xE9 and img.checksum == img.calculate_checksum(),
                "digest": img.stored_digest is not None and img.stored_digest == img.calc_digest,
                "chip": int.from_bytes(new[0x1000C:0x1000E], "little") == chip_id,
                "version": version.encode() in new and b"rfs=%u;fw=" in new}
        size = 1 << 20 << (new[0x10003] >> 4)  # the flash chip the image is made for: with a smaller one it can't start
        parts = firmware_site.parts(new)
        nvs = (len(parts[0][1]), parts[1][0])
        for old in sorted(glob.glob(os.path.join(a.old, f"rfs32-{kind}-{env}-*.factory.bin"))) if a.old else []:
            with open(old, "rb") as f:
                flash = bytearray(f.read())
            flash += os.urandom(size - len(flash))  # settings, setup, everything after the app
            flash[nvs[0]:nvs[1]] = os.urandom(nvs[1] - nvs[0])  # the phones' bonds
            before = bytes(flash)
            for off, data in parts:
                flash[off:off + len(data)] = data
            end = parts[1][0] + len(parts[1][1])
            whole = bytes(flash[:nvs[0]]) == new[:nvs[0]] and bytes(flash[nvs[1]:end]) == new[nvs[1]:]
            kept = flash[nvs[0]:nvs[1]] == before[nvs[0]:nvs[1]] and flash[end:] == before[end:]
            said["over " + re.search(r"-(\d+\.\d+\.\d+)\.", old).group(1)] = whole and kept
        boot = "not emulated (QEMU has no ESP32-C5)"
        if chip != "esp32c5":
            def start(name, image):
                flash = os.path.join(a.out, f"boot-{env}-{name}.bin")
                with open(flash, "wb") as f:
                    f.write(image + b"\xff" * (size - len(image)))
                b = Board(flash, 5572, chip)
                b.start()
                time.sleep(a.seconds)
                alive = b.proc.poll() is None
                b.cut()
                resets = len(re.findall(r"^rst:", b.text(), re.M))
                return alive and resets == 1 and not b.crashes(), f"{resets} reset(s) in {a.seconds} s", b.text()

            said["boot"], boot, console = start("new", new)
            stops = console.count("Rebooting...")
            if stops and env in NO_RADIO and console.count(NO_RADIO[env]) - stops in (0, 1):  # 1: switched off in the middle of a report
                said["boot"], boot = True, "starts, up to the Bluetooth radio QEMU doesn't have"
            if not said["boot"]:
                print(f"{env}, end of its console:\n{console[-5000:]}", flush=True)
                for old in sorted(glob.glob(os.path.join(a.old, f"rfs32-{kind}-{env}-*.factory.bin"))) if a.old else []:
                    with open(old, "rb") as f:
                        _, did, console = start("old", f.read())
                    print(f"the older {os.path.basename(old)}: {did}, end of its console:\n{console[-2500:]}", flush=True)
        ok = all(said.values())
        bad += not ok
        print("PASS" if ok else "FAIL", os.path.basename(path), " ".join(f"{k}:{'ok' if v else 'BAD'}" for k, v in said.items()), "|", boot, flush=True)
    return bad


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("what", choices=["host", "speed", "native", "images", "qemu", "net"])
    p.add_argument("image", nargs="?", help="qemu: the image from build.py --emu; images: the folder")
    p.add_argument("--old", help="images: folder with the images of older versions, to update from")
    p.add_argument("--seconds", type=int, default=40, help="images: how long each one runs")
    p.add_argument("--old-app", action="store_true", help="speed: with an app that doesn't know the short records")
    p.add_argument("--golden", action="store_true", help="host: write golden/board_to_app.txt again")
    p.add_argument("--cycles", type=int, default=40, help="qemu: phone connections in the storm")
    p.add_argument("--minutes", type=float, default=12, help="net: how long it runs")
    p.add_argument("--how", nargs="*", default=[], choices=["plain", "saving"], help="net: without TLS, with Meshtastic's power saving")
    p.add_argument("--psram", help="net: external memory of the board, as 2M")
    p.add_argument("--src", default=os.path.join(FW, "src"), help="module sources, to run the bench on an older version")
    p.add_argument("--out", default="/tmp/rfs-bench", help="working folder")
    a = p.parse_args()
    os.makedirs(a.out, exist_ok=True)
    sys.exit(globals()[a.what](a))


if __name__ == "__main__":
    main()
