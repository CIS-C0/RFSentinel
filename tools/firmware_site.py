#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
"""Puts the built firmware on the site for the web flasher (docs/firmware/, served by GitHub Pages).

    python tools/firmware_site.py <folder with rfs32-*.factory.bin>

Copies the newest factory image of each board, writes one ESP Web Tools manifest per board and
boards.json for the board picker, and removes images of older versions.
"""
import glob
import json
import os
import re
import shutil
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DEST = os.path.join(ROOT, "docs", "firmware")
# PlatformIO environment -> (name on the page, ESP Web Tools chip family). Order = order in the picker.
BOARDS = {
    "seeed-xiao-s3": ("Seeed XIAO ESP32-S3, with or without the Wio-SX1262 kit", "ESP32-S3"),
    "heltec-v3": ("Heltec WiFi LoRa 32 V3", "ESP32-S3"),
    "heltec-v4": ("Heltec WiFi LoRa 32 V4", "ESP32-S3"),
    "tlora-t3s3-v1": ("LilyGO T3-S3", "ESP32-S3"),
    "tbeam-s3-core": ("LilyGO T-Beam Supreme (S3 Core)", "ESP32-S3"),
    "tbeam": ("LilyGO T-Beam", "ESP32"),
    "esp32c5": ("Any ESP32-C5 board: relay only, 2.4 + 5 GHz, no Meshtastic", "ESP32-C5"),
    "esp32s3": ("Any ESP32-S3 board: relay only, 2.4 GHz, no Meshtastic", "ESP32-S3"),
}
NAME = re.compile(r"rfs32-(mesh|relay)-(.+)-(\d+\.\d+\.\d+)\.factory\.bin$")


def vkey(v):
    return tuple(int(x) for x in v.split("."))


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    newest = {}
    for path in glob.glob(os.path.join(sys.argv[1], "rfs32-*.factory.bin")):
        m = NAME.search(os.path.basename(path))
        if not m or m.group(2) not in BOARDS:
            continue
        env, ver = m.group(2), m.group(3)
        if env not in newest or vkey(ver) > vkey(newest[env][1]):
            newest[env] = (path, ver, m.group(1))
    if not newest:
        sys.exit("No rfs32-*.factory.bin for a known board in " + sys.argv[1])
    os.makedirs(DEST, exist_ok=True)
    keep = {"boards.json"}
    boards = []
    for env, (label, chip) in BOARDS.items():
        if env not in newest:
            continue
        path, ver, kind = newest[env]
        image = os.path.basename(path)
        shutil.copy(path, os.path.join(DEST, image))
        manifest = f"manifest-{env}.json"
        what = "RFS-32 Relay" if kind == "relay" else "RFS-32 Mesh (Meshtastic + relay)"
        with open(os.path.join(DEST, manifest), "w", encoding="utf-8", newline="\n") as f:
            json.dump({
                "name": f"{what} for {label.split(':')[0]}",
                "version": ver,
                "new_install_prompt_erase": True,  # the flasher asks; keeping Meshtastic settings is the default answer
                "new_install_improv_wait_time": 0,  # no WiFi setup to offer afterwards
                "builds": [{"chipFamily": chip, "parts": [{"path": image, "offset": 0}]}],
            }, f, indent=2)
            f.write("\n")
        keep.update({image, manifest})
        boards.append({"env": env, "name": label, "version": ver, "manifest": manifest, "image": image})
        print(f"{env}: {image}")
    with open(os.path.join(DEST, "boards.json"), "w", encoding="utf-8", newline="\n") as f:
        json.dump(boards, f, indent=2)
        f.write("\n")
    for old in os.listdir(DEST):
        if old not in keep:
            os.remove(os.path.join(DEST, old))
            print("removed", old)


if __name__ == "__main__":
    main()
