#!/usr/bin/env python3
"""Draws docs/assets/og.png (1280x640), the picture shown when the site or the repository is shared. Needs Pillow and
Windows' Segoe UI. GitHub's own copy is uploaded by hand: repository Settings, General, Social preview."""
import os
from PIL import Image, ImageDraw, ImageFont

DOCS = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "docs")
K = 2  # drawn twice as large, then reduced, for smooth edges
img = Image.new("RGB", (1280 * K, 640 * K), "#111415")
d = ImageDraw.Draw(img)


def font(size, bold=False):
    return ImageFont.truetype("C:/Windows/Fonts/" + ("seguisb.ttf" if bold else "segoeui.ttf"), size * K)


def text(x, y, s, size, color, bold=False):
    d.text((x * K, y * K), s, font=font(size, bold), fill=color)


text(72, 72, "RF Sentinel", 38, "#5ccfc1", True)
text(69, 138, "Police detector", 74, "#f3f6f6", True)
text(69, 224, "for Android", 74, "#f3f6f6", True)
for i, line in enumerate(("Body cameras, patrol-car routers, e-ticket", "printers, plate readers, trackers and drones.")):
    text(72, 346 + i * 42, line, 28, "#cdd5d6")
for i, line in enumerate(("With a small radio: police radios and", "traffic light preemption.")):
    text(72, 470 + i * 42, line, 28, "#5ccfc1")
for x, name in ((730, "main.webp"), (1000, "split-map.webp")):
    w = 246 * K
    shot = Image.open(os.path.join(DOCS, "screenshots", name)).convert("RGB")
    shot = shot.resize((w, shot.height * w // shot.width), Image.LANCZOS)
    mask = Image.new("L", shot.size, 0)
    ImageDraw.Draw(mask).rounded_rectangle((0, 0, shot.width - 1, shot.height - 1), 24 * K, fill=255)
    top = (640 * K - shot.height) // 2
    img.paste(shot, (x * K, top), mask)
    d.rounded_rectangle((x * K, top, x * K + shot.width - 1, top + shot.height - 1), 24 * K, outline="#3a4346", width=2 * K)
img.resize((1280, 640), Image.LANCZOS).save(os.path.join(DOCS, "assets", "og.png"), optimize=True)
