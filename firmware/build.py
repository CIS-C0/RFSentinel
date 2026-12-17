#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Builds RFS-32, the RF Sentinel board firmware: Meshtastic plus the RF Sentinel relay module, and the
relay-only firmware for ESP32-C5 boards (c5/, no Meshtastic).

    python firmware/build.py seeed-xiao-s3 [more envs...] [esp32c5] [esp32s3] [--work DIR] [--out DIR]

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
PATCHED = ["src/modules/Modules.cpp", "src/nimble/NimbleBluetooth.cpp", "src/mesh/StreamAPI.cpp"]
# More Bluetooth buffers so the relay and Meshtastic's own link do not starve each other (about 3 KB RAM).
EXTRA_FLAGS = "-DCONFIG_BT_NIMBLE_MSYS1_BLOCK_COUNT=24"

# (file, anchor, text inserted after the anchor). Each anchor must occur exactly once.
PATCHES = [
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


def patch(work):
    for name in glob.glob(os.path.join(HERE, "src", "*")):
        shutil.copy(name, os.path.join(work, "src", "modules", "esp32"))
    for rel, anchor, text in PATCHES:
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
    for rel, old, new, times in REPLACES:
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


RELAYS = {"esp32c5": "esp32c5", "esp32s3": "esp32s3"}  # relay-only env -> esptool chip


def build_relay(work, out, target):
    """ESP-IDF build of c5/, then one image for the whole flash (offset 0) from PlatformIO's own offsets."""
    project = os.path.join(HERE, "c5")
    env = dict(os.environ)
    env["PLATFORMIO_WORKSPACE_DIR"] = os.path.join(os.path.dirname(work), "c5-build")  # outside the repository
    pio = [sys.executable, "-m", "platformio"]
    run(pio + ["run", "-d", project, "-e", target], env=env)
    meta = json.loads(subprocess.run(pio + ["project", "metadata", "-d", project, "-e", target, "--json-output"],
                                     env=env, check=True, capture_output=True, text=True).stdout)[target]
    extra = meta["extra"]
    app = meta["prog_path"].replace(".elf", ".bin")
    parts = [x for img in extra["flash_images"] for x in (img["offset"], img["path"])] + [extra["application_offset"], app]
    os.makedirs(out, exist_ok=True)
    dst = os.path.join(out, f"rfs32-relay-{target}-{version()}.factory.bin")
    run([sys.executable, "-m", "esptool", "--chip", RELAYS[target], "merge-bin", "-o", dst,
         "--flash-mode", "dio", "--flash-size", "4MB"] + parts)
    print("built", dst, os.path.getsize(dst), "bytes", flush=True)


def build(work, env_name, out):
    env = dict(os.environ)
    env["PLATFORMIO_BUILD_FLAGS"] = (env.get("PLATFORMIO_BUILD_FLAGS", "") + " " + EXTRA_FLAGS).strip()
    run([sys.executable, "-m", "platformio", "run", "-e", env_name], cwd=work, env=env)
    built = os.path.join(work, ".pio", "build", env_name)
    factory = glob.glob(os.path.join(built, "firmware-*.factory.bin"))
    if len(factory) != 1:
        sys.exit(f"Expected one factory image in {built}, found {len(factory)}")
    update = factory[0].replace(".factory.bin", ".bin")
    os.makedirs(out, exist_ok=True)
    for src, suffix in ((factory[0], ".factory.bin"), (update, ".bin")):
        dst = os.path.join(out, f"rfs32-mesh-{env_name}-{version()}{suffix}")
        shutil.copy(src, dst)
        print("built", dst, os.path.getsize(dst), "bytes", flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("envs", nargs="+", help="Meshtastic PlatformIO environments, e.g. seeed-xiao-s3 heltec-v3, or the relay-only esp32c5 / esp32s3")
    p.add_argument("--work", default=os.path.join(HERE, "..", "build", "meshtastic"), help="Meshtastic checkout")
    p.add_argument("--out", default=os.path.join(HERE, "..", "build", "firmware"), help="where the images go")
    a = p.parse_args()
    work = os.path.abspath(a.work)
    out = os.path.abspath(a.out)
    mesh = [e for e in a.envs if e not in RELAYS]
    for target in [e for e in a.envs if e in RELAYS]:
        build_relay(work, out, target)
    if mesh:
        fetch(work)
        patch(work)
    for e in mesh:
        build(work, e, out)


if __name__ == "__main__":
    main()
