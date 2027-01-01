#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Builds RFS-32, the RF Sentinel board firmware: Meshtastic plus the RF Sentinel relay module, and the
relay-only firmware for ESP32-C5 boards (c5/, no Meshtastic).

    python firmware/build.py seeed-xiao-s3 [more envs...] [esp32c5] [esp32s3] [esp32div] [--work DIR] [--out DIR]

Fetches the pinned Meshtastic release into --work (once), adds src/ as a module, patches three
Meshtastic files at exact anchors (the build stops if an anchor moved), and runs PlatformIO.
Images land in --out as rfs32-mesh-<env>.factory.bin (whole flash) and .bin (update).
"""
import argparse
import glob
import json
import os
import re
import shutil
import subprocess
import sys

MESHTASTIC_REPO = "https://github.com/meshtastic/firmware.git"
MESHTASTIC_TAG = "v2.7.26.54e0d8d"  # latest Meshtastic beta; move together with a test on a real board
HERE = os.path.dirname(os.path.abspath(__file__))
PATCHED = ["src/main.cpp", "src/modules/Modules.cpp", "src/nimble/NimbleBluetooth.cpp", "src/mesh/StreamAPI.cpp"]
# More Bluetooth buffers so the relay and Meshtastic's own link do not starve each other (about 3 KB RAM).
# The wrap: room for ESP-IDF's small "ipc" tasks, see RFSentinelModule.cpp.
EXTRA_FLAGS = "-DCONFIG_BT_NIMBLE_MSYS1_BLOCK_COUNT=24 -Wl,--wrap=xTaskCreatePinnedToCore"
JOBS = []
# --emu: a test image for QEMU (test/bench.py). Its Bluetooth controller and WiFi driver are test/bench/EmuRadio.cpp.
EMU = [f"-Wl,--wrap={f}" for f in """esp_bt_controller_mem_release esp_bt_controller_init esp_bt_controller_enable esp_bt_controller_disable
esp_bt_controller_deinit esp_bt_controller_get_status esp_vhci_host_register_callback esp_vhci_host_check_send_available
esp_vhci_host_send_packet esp_ble_tx_power_set esp_ble_tx_power_get esp_wifi_init esp_wifi_set_storage esp_wifi_set_mode esp_wifi_start
esp_wifi_stop esp_wifi_deinit esp_wifi_set_promiscuous esp_wifi_set_promiscuous_filter esp_wifi_set_promiscuous_rx_cb
esp_wifi_set_channel esp_wifi_set_config esp_wifi_get_mac esp_wifi_connect esp_wifi_disconnect esp_wifi_sta_get_ap_info
esp_wifi_internal_reg_rxcb esp_wifi_internal_reg_netstack_buf_cb esp_wifi_internal_tx_by_ref esp_wifi_internal_free_rx_buffer esp_wifi_internal_tx esp_wifi_internal_set_sta_ip esp_light_sleep_start esp_sleep_enable_timer_wakeup
i2c_master_cmd_begin i2c_master_read_from_device i2c_master_write_to_device i2c_master_write_read_device
adc1_get_raw""".split()]

# (file, anchor, text inserted after the anchor). Each anchor must occur exactly once.
PATCHES = [
    # A LoRa chip that doesn't answer: its object is deleted, but the main loop goes on using it and the board restarts for ever.
    ("src/main.cpp", "\n    auto rIf = initLoRa();\n", "    if (!rIf)\n        RadioLibInterface::instance = nullptr;\n"),
    ("src/nimble/NimbleBluetooth.cpp", '#include "NimbleBluetooth.h"\n',
     '#include "modules/esp32/RFSentinelModule.h"\n'),
    ("src/nimble/NimbleBluetooth.cpp", "    batteryService->start();\n",
     "    rfsentinelBleSetup(bleServer); // RF Sentinel relay service\n"),
    ("src/nimble/NimbleBluetooth.cpp", "    isDeInit = true;\n",
     "    rfsentinelBleTeardown();\n"),
    ("src/modules/Modules.cpp", '#include "modules/esp32/PaxcounterModule.h"\n#endif\n',
     '#include "modules/esp32/RFSentinelModule.h"\n'),
    ("src/modules/Modules.cpp", "        paxcounterModule = new PaxcounterModule();\n    }\n#endif\n",
     "#if !MESHTASTIC_EXCLUDE_BLUETOOTH\n    rfSentinelModule = new RFSentinelModule(); // RF Sentinel relay\n#endif\n"),
    # USB: frames that start 0x94 0xc5 go to the relay; weak, so a build without the module just ignores them.
    ("src/mesh/StreamAPI.cpp", "#define HEADER_LEN 4\n",
     "#define RFS_START2 0xc5 // RF Sentinel relay commands\n"
     "void rfsentinelSerialIn(Stream *s, concurrency::Lock *lock, const uint8_t *b, size_t n) __attribute__((weak));\n"),
]

# (file, text, replacement, times it must occur): the two copies of StreamAPI's frame reader.
REPLACES = [
    # The first ESP32 can't go back up from 80 MHz while its radios run: it stays at 240 (care in RFSentinelModule.cpp).
    ("src/main.cpp", "#if !HAS_TFT\n    setCPUFast(false);", "#if !HAS_TFT && !defined(CONFIG_IDF_TARGET_ESP32)\n    setCPUFast(false);", 1),
    ("src/mesh/StreamAPI.cpp", "if (c != START2)", "if (c != START2 && !(c == RFS_START2 && rfsentinelSerialIn))", 2),
    ("src/mesh/StreamAPI.cpp", "handleToRadio(rxBuf + HEADER_LEN, len);",
     "if (rxBuf[1] == RFS_START2)\n                        rfsentinelSerialIn(stream, &streamLock, rxBuf + HEADER_LEN, len);\n"
     "                    else\n                        handleToRadio(rxBuf + HEADER_LEN, len);", 2),
]


def run(cmd, cwd=None, env=None):
    print("+", " ".join(cmd), flush=True)
    subprocess.run(cmd, cwd=cwd, env=env, check=True)


def fetch(work):
    if not os.path.isdir(os.path.join(work, ".git")):
        run(["git", "clone", "--depth", "1", "--branch", MESHTASTIC_TAG, "--recurse-submodules",
             "--shallow-submodules", MESHTASTIC_REPO, work])
    tag = subprocess.run(["git", "describe", "--tags"], cwd=work, capture_output=True, text=True).stdout.strip()
    if tag != MESHTASTIC_TAG:
        sys.exit(f"{work} holds Meshtastic {tag or '?'}, expected {MESHTASTIC_TAG}. Use an empty --work folder.")
    run(["git", "checkout", "--"] + PATCHED, cwd=work)  # undo the previous build's patches


def patch(work, emu):
    modules = os.path.join(work, "src", "modules", "esp32")
    for name in glob.glob(os.path.join(HERE, "src", "*")):
        shutil.copy(name, modules)
    if emu:
        shutil.copy(os.path.join(HERE, "test", "bench", "EmuRadio.cpp"), modules)
        for path in glob.glob(os.path.join(work, "boards", "*.json")):  # the console on the serial port: QEMU has no USB
            with open(path, encoding="utf-8", newline="") as f:
                body = f.read()
            if "USB_CDC_ON_BOOT=1" in body:
                with open(path, "w", encoding="utf-8", newline="") as f:
                    f.write(body.replace("USB_CDC_ON_BOOT=1", "USB_CDC_ON_BOOT=0"))
    elif os.path.exists(os.path.join(modules, "EmuRadio.cpp")):
        os.remove(os.path.join(modules, "EmuRadio.cpp"))
    apply(PATCHES, REPLACES, work)


def apply(patches, replaces, work):
    for rel, anchor, text in patches:
        path = os.path.join(work, rel)
        with open(path, encoding="utf-8", newline="") as f:
            body = f.read()
        crlf = "\r\n" in body
        a, t = (anchor.replace("\n", "\r\n"), text.replace("\n", "\r\n")) if crlf else (anchor, text)
        if body.count(a) != 1:
            sys.exit(f"Patch anchor found {body.count(a)} times in {rel}: {anchor.strip()!r}. "
                     f"Meshtastic changed; update PATCHES in build.py.")
        with open(path, "w", encoding="utf-8", newline="") as f:
            f.write(body.replace(a, a + t))
    for rel, old, new, times in replaces:
        path = os.path.join(work, rel)
        with open(path, encoding="utf-8", newline="") as f:
            body = f.read()
        if "\r\n" in body:
            new = new.replace("\n", "\r\n")
        if body.count(old) != times:
            sys.exit(f"Patch text found {body.count(old)} times in {rel}, expected {times}: {old!r}. "
                     f"Meshtastic changed; update REPLACES in build.py.")
        with open(path, "w", encoding="utf-8", newline="") as f:
            f.write(body.replace(old, new))


def version():
    return re.search(r'FW_VERSION = "([^"]+)"', open(os.path.join(HERE, "src", "RfsWire.h"), encoding="utf-8").read()).group(1)


RELAYS = {"esp32c5": "esp32c5", "esp32s3": "esp32s3", "esp32div": "esp32s3"}  # relay-only env -> esptool chip


def build_relay(work, out, target):
    """ESP-IDF build of c5/, then one image for the whole flash (offset 0) from PlatformIO's own offsets."""
    project = os.path.join(HERE, "c5")
    env = dict(os.environ)
    env["PLATFORMIO_WORKSPACE_DIR"] = os.path.join(os.path.dirname(work), "c5-build")  # outside the repository
    pio = [sys.executable, "-m", "platformio"]
    run(pio + ["run", "-d", project, "-e", target] + JOBS, env=env)
    meta = json.loads(subprocess.run(pio + ["project", "metadata", "-d", project, "-e", target, "--json-output"],
                                     env=env, check=True, capture_output=True, text=True).stdout)[target]
    extra = meta["extra"]
    app = meta["prog_path"].replace(".elf", ".bin")
    parts = [x for img in extra["flash_images"] for x in (img["offset"], img["path"])] + [extra["application_offset"], app]
    os.makedirs(out, exist_ok=True)
    dst = os.path.join(out, f"rfs32-relay-{target}-{version()}.factory.bin")
    run([sys.executable, "-m", "esptool", "--chip", RELAYS[target], "merge-bin", "-o", dst,
         "--flash-mode", "dio", "--flash-size", "4MB"] + parts)
    shutil.copy(meta["prog_path"], dst.replace(".factory.bin", ".elf"))  # to read a crash report with
    print("built", dst, os.path.getsize(dst), "bytes", flush=True)


def build(work, env_name, out, emu):
    env = dict(os.environ)
    if emu:
        env["PLATFORMIO_EXTRA_SCRIPTS"] = "pre:" + os.path.join(HERE, "test", "bench", "no_lto.py")
    env["PLATFORMIO_BUILD_FLAGS"] = (env.get("PLATFORMIO_BUILD_FLAGS", "") + " " + " ".join([EXTRA_FLAGS] + (EMU if emu else []))).strip()
    run([sys.executable, "-m", "platformio", "run", "-e", env_name] + JOBS, cwd=work, env=env)
    built = os.path.join(work, ".pio", "build", env_name)
    factory = glob.glob(os.path.join(built, "firmware-*.factory.bin"))
    if len(factory) != 1:
        sys.exit(f"Expected one factory image in {built}, found {len(factory)}")
    if emu:
        os.makedirs(out, exist_ok=True)
        shutil.copy(factory[0], os.path.join(out, f"emu-{env_name}.bin"))  # never named like a release image
        shutil.copy(factory[0].replace(".factory.bin", ".elf"), os.path.join(out, f"emu-{env_name}.elf"))  # to name where it hangs
        return
    update = factory[0].replace(".factory.bin", ".bin")
    os.makedirs(out, exist_ok=True)
    for src, suffix in ((factory[0], ".factory.bin"), (update, ".bin"), (update[:-4] + ".elf", ".elf")):
        dst = os.path.join(out, f"rfs32-mesh-{env_name}-{version()}{suffix}")
        shutil.copy(src, dst)
        print("built", dst, os.path.getsize(dst), "bytes", flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("envs", nargs="+", help="Meshtastic PlatformIO environments, e.g. seeed-xiao-s3 heltec-v3, or the relay-only esp32c5 / esp32s3 / esp32div")
    p.add_argument("--work", default=os.path.join(HERE, "..", "build", "meshtastic"), help="Meshtastic checkout")
    p.add_argument("--out", default=os.path.join(HERE, "..", "build", "firmware"), help="where the images go")
    p.add_argument("--emu", action="store_true", help="test image for QEMU, Meshtastic boards only")
    p.add_argument("--jobs", help="parallel compile jobs (all cores)")
    a = p.parse_args()
    if a.jobs:
        JOBS.extend(["-j", a.jobs])
    work = os.path.abspath(a.work)
    out = os.path.abspath(a.out)
    mesh = [e for e in a.envs if e not in RELAYS]
    for target in [e for e in a.envs if e in RELAYS]:
        build_relay(work, out, target)
    if mesh:
        fetch(work)
        patch(work, a.emu)
    for e in mesh:
        build(work, e, out, a.emu)


if __name__ == "__main__":
    main()
