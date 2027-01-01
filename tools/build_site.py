#!/usr/bin/env python3
"""Builds the GitHub Pages website in docs/ from the page sources in site/pages/.

Each page source starts with a metadata comment:

    <!--META {"title": "...", "description": "...", "nav": "faq"} -->

followed by the page body (the part between the header and the footer). The
script wraps every page in the shared template, adds the FAQ structured data
(schema.org FAQPage) for every <details class="faq"> block, writes
docs/sitemap.xml, and fails on any broken internal link or duplicate FAQ id.

    python tools/build_site.py
"""
import datetime
import html
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# cache-bust: Pages lets browsers keep CSS ~10 min, so a changed stylesheet gets a new URL
with open(os.path.join(ROOT, "docs", "assets", "style.css"), "rb") as _f:
    CSS_V = __import__("hashlib").sha1(_f.read()).hexdigest()[:8]
SRC = os.path.join(ROOT, "site", "pages")
OUT = os.path.join(ROOT, "docs")
BASE = "https://cis-c0.github.io/RFSentinel/"
# Hand-written home pages in docs/<code>/ (not built here); the English home links to them.
LANGS = [("fr", "Français"), ("es", "Español"), ("de", "Deutsch")]
REPO = "https://github.com/CIS-C0/RFSentinel"
RELEASES = REPO + "/releases/latest"
DISCORD = "https://discord.gg/NDTjn8HMGq"

GITHUB_SVG = ('<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 .3a12 12 0 0 0-3.8 23.4c.6.1.8-.3.8-.6v-2c-3.3.7-4-1.6-4-1.6-.6-1.4-1.4-1.8-1.4-1.8-1-.7.1-.7.1-.7 1.2.1 1.8 1.2 1.8 1.2 1 1.8 2.8 1.3 3.5 1 0-.8.4-1.3.7-1.6-2.7-.3-5.5-1.3-5.5-5.9 0-1.3.5-2.4 1.2-3.2 0-.3-.5-1.5.2-3.2 0 0 1-.3 3.3 1.2a11.5 11.5 0 0 1 6 0c2.3-1.5 3.3-1.2 3.3-1.2.6 1.7.2 2.9.1 3.2.8.8 1.2 1.9 1.2 3.2 0 4.6-2.8 5.6-5.5 5.9.5.4.9 1.1.9 2.2v3.3c0 .3.1.7.8.6A12 12 0 0 0 12 .3"/></svg>')
DISCORD_SVG = ('<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20.3 4.4A19.8 19.8 0 0 0 15.4 2.9l-.6 1.3a18.3 18.3 0 0 0-5.5 0L8.7 2.9a19.7 19.7 0 0 0-4.9 1.5C.5 9-.3 13.6.1 18.1a19.9 19.9 0 0 0 6 3l1.3-2a12.9 12.9 0 0 1-1.9-.9l.4-.3a14.2 14.2 0 0 0 12.1 0l.4.3c-.6.4-1.2.7-1.9.9l1.3 2a19.8 19.8 0 0 0 6-3c.5-5.2-.8-9.7-3.5-13.7zM8 15.3c-1.2 0-2.2-1.1-2.2-2.4S6.8 10.5 8 10.5s2.2 1.1 2.2 2.4-1 2.4-2.2 2.4zm8 0c-1.2 0-2.2-1.1-2.2-2.4s1-2.4 2.2-2.4 2.2 1.1 2.2 2.4-1 2.4-2.2 2.4z"/></svg>')
DOWNLOAD_SVG = '<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M5 20h14v-2H5v2zM19 9h-4V3H9v6H5l7 7 7-7z"/></svg>'

NAV = [
    ("how-it-works", "how-it-works.html", "How it works"),
    ("hardware", "hardware.html", "Hardware"),
    ("android-auto", "android-auto.html", "Android Auto"),
    ("install", "install.html", "Install"),
    ("qa", "qa.html", "Q&amp;A"),
]

# Every guide, by what the visitor is after: the menu, guides.html, the footer and "More in ..." all come from here.
GROUPS = [
    ('Police and cameras', [
        ('police-detector.html', 'Detect police with Android', 'Body cams, radios, patrol-vehicle kits, e-ticket printers.'),
        ('flock-camera-detector.html', 'Flock & plate-reader cameras', 'Radio signatures plus the OpenStreetMap / DeFlock camera map.'),
        ('speed-camera-alerts.html', 'Speed & red-light cameras', 'Offline speed, red-light and plate-reader warnings, and routes around them.'),
        ('waze-police-alerts.html', 'Waze police alerts', 'Police reported by Waze drivers, as sound and voice alerts.'),
        ('police-aircraft-tracker.html', 'Police aircraft', 'Police helicopters and planes overhead from ADS-B.'),
        ('imsi-catcher-detector.html', 'Stingray / IMSI catcher signs', "What a non-rooted phone can and can't see."),
    ]),
    ('Your privacy', [
        ('tracker-detector.html', 'AirTags & other trackers', 'Find My, Find Hub, SmartTag, Tile and Chipolo on Android.'),
        ('hidden-camera-detector.html', 'Hidden cameras', 'WiFi spy cams, action cams, and Watch this place for a hotel room.'),
        ('doorbell-camera-detector.html', 'Doorbell & home cameras', 'Ring, Blink, Arlo, Wyze, Eufy and more around you.'),
        ('smart-glasses-detector.html', 'Smart glasses', 'Ray-Ban Meta, Spectacles, Vuzix nearby.'),
        ('drone-detector.html', 'Drones with Remote ID', 'Drone and operator position from the broadcast.'),
    ]),
    ('Attacks and fraud', [
        ('card-skimmer-detector.html', 'Card skimmers', 'Bluetooth skimmers in gas pumps and ATMs.'),
        ('flipper-zero-detector.html', 'Flipper Zero & WiFi attacks', 'Flipper, Pwnagotchi, Pineapple, evil twins, deauth floods.'),
        ('gps-jammer-detector.html', 'GPS jammers', "Jamming and spoofing signs from the phone's own satellite receiver."),
    ]),
    ('Radios and hardware', [
        ('sdr-guide.html', 'RTL-SDR on Android', 'Radio sweep, waterfall, ADS-B without internet, tire sensors.'),
        ('p25-scanner.html', 'P25 scanner', 'Talkgroups and clear P25, DMR and NXDN voice on the phone.'),
        ('tetra-detector.html', 'TETRA detector', 'Emergency-service radios transmitting nearby on 380-385 MHz, with one to three RTL-SDRs.'),
        ('radar-detector-app.html', 'Radar detector app', 'Alerts of a Uniden R4 / R8 / R9w, Valentine One, Radenso DS1 or older Cobra, over Bluetooth.'),
        ('uniden-scanner-android.html', 'Uniden scanner over USB', 'Calls of an SDS100, SDS200, BCD436HP or BCD536HP in the list, with police alerts.'),
        ('pager-decoder.html', 'Pager decoder', 'POCSAG and FLEX pager messages with a USB radio.'),
        ('wifi-monitor-mode-android.html', 'WiFi monitor mode, no root', 'USB adapters on Android: probe requests, client devices, .pcap capture.'),
        ('esp32-firmware.html', 'RFS-32 board firmware & web flasher', 'Our own board firmware: Meshtastic that also relays the WiFi and Bluetooth it hears, or a 2.4 + 5 GHz ESP32-C5 relay. Flash it from the browser in a minute.'),
        ('hardware-technical.html', 'Hardware, technical details', 'Chips, modes and limits of each supported adapter and radio.'),
    ]),
    ('Setup and help', [
        ('car-setup.html', 'Car setup', 'Power USB adapters from one port, place the antennas, keep Android Auto.'),
        ('sentinel-link-setup.html', 'Sentinel Link setup', 'Share detections between phones over Bluetooth, Meshtastic or your own MQTT broker.'),
        ('sentinel-link-troubleshooting.html', 'Sentinel Link troubleshooting', 'Bluetooth, Meshtastic and internet relay: every status line and what to do.'),
        ('tuning-guide.html', 'Fewer false alerts', 'Whitelist your own devices and set what should alert.'),
    ]),
    ('About the app', [
        ('what-is-rf-sentinel.html', 'What is RF Sentinel?', "What it does, what it can't do, and who it is for."),
        ('alternatives.html', 'Compared with other tools', 'Flock You, OUI-Spy, Wardrive Go, Fieldwatch, AirGuard and more, and which ones work together.'),
        ('open-source-tools-android.html', 'rtl_433, dump1090 & more on Android', 'The open-source projects RF Sentinel builds on, credited, and what each one becomes on a phone.'),
        ('sophia-alternative.html', 'Free SØPHIA alternative', 'How RF Sentinel compares with SØPHIA.'),
        ('corsaview-alternative.html', 'Free CorsaView alternative', 'Road alerts instead of car meets: how RF Sentinel compares with CorsaView.'),
    ]),
]
COMPARISONS = ("sophia-alternative.html", "corsaview-alternative.html")


def guide_links(rel, name, tag, about=False):
    """All guides as grouped lists of links; [about]: with what each one holds. The home page keeps competitor comparisons out."""
    out = []
    for group, items in GROUPS:
        rows = ""
        for h, t, d in items:
            if name == "index.html" and h in COMPARISONS:
                continue
            cur = ' aria-current="page"' if h == name else ""
            rows += (f'<a href="{rel}{h}"><h3>{html.escape(t)}</h3><p>{html.escape(d)}</p></a>' if about
                     else f'<li><a href="{rel}{h}"{cur}>{html.escape(t)}</a></li>')
        out.append(f'<h2>{group}</h2>\n<div class="rows">{rows}</div>' if about else f'<div><{tag}>{group}</{tag}><ul>{rows}</ul></div>')
    return "\n".join(out)


# What the app does, for the SoftwareApplication structured data (search engines and AI assistants).
FEATURES = [
    "Police body camera detection (Axon, Motorola / WatchGuard, Digital Ally) from Bluetooth LE",
    "Patrol vehicle detection from police gear whose signals move together",
    "Flock Safety and license plate reader (ALPR) camera detection over WiFi and Bluetooth",
    "Offline speed camera, red-light camera and plate reader alerts from OpenStreetMap and DeFlock",
    "Navigation with routes that avoid speed cameras and plate readers",
    "AirTag, Samsung SmartTag, Tile, Chipolo and Google Find Hub tracker detection with follower alerts",
    "Vehicle following detection from tire-pressure (TPMS) sensors with an RTL-SDR",
    "Remote ID drone detection with the pilot's location",
    "Smart glasses detection (Ray-Ban Meta, Snap Spectacles, Vuzix)",
    "Fake cell tower (IMSI catcher, Stingray) signs without root",
    "GPS jamming and spoofing signs",
    "Bluetooth card skimmer detection",
    "Flipper Zero, Pwnagotchi, WiFi Pineapple, evil twin and WiFi deauth attack detection",
    "Hidden WiFi spy camera and action camera detection, Watch this place for hotel rooms",
    "Police helicopter and plane tracking from ADS-B",
    "Waze police reports as sound and voice alerts",
    "RTL-SDR and HackRF support on Android without root: radio sweep, waterfall, ADS-B, P25 scanner, POCSAG / FLEX pager decoder, TETRA detection",
    "USB WiFi adapter monitor mode on Android without root, probe requests, pcap capture",
    "ESP32 OUI-Spy, GhostESP, Marauder and Flipper Zero BFFB support",
    "Radar detector alerts over Bluetooth: Valentine One, Uniden R4 / R8 / R9w, Radenso DS1, older Cobra iRadar (experimental)",
    "Uniden scanner calls over USB: SDS100, SDS200, BCD436HP, BCD536HP (experimental)",
    "Android Auto alerts and car screen",
    "Sentinel Link: share detections between phones over Bluetooth, Meshtastic LoRa or MQTT",
    "Export to CSV, JSON, KML, GPX and GeoJSON",
]

TEMPLATE = """<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>{title}</title>
<meta name="description" content="{description}">
<link rel="canonical" href="{url}">
{alternates}<meta name="robots" content="{robots}">
<meta name="color-scheme" content="light dark">
<meta name="theme-color" content="#ffffff" media="(prefers-color-scheme: light)">
<meta name="theme-color" content="#111415" media="(prefers-color-scheme: dark)">
<meta property="og:type" content="{og_type}">
<meta property="og:site_name" content="RF Sentinel">
<meta property="og:title" content="{title}">
<meta property="og:description" content="{description}">
<meta property="og:url" content="{url}">
<meta property="og:image" content="{base}assets/og.png?v=4">
<meta property="og:image:width" content="1280">
<meta property="og:image:height" content="640">
<meta property="og:image:alt" content="RF Sentinel, police detector for Android: the live list and the map">
<meta name="twitter:card" content="summary_large_image">
<meta name="twitter:title" content="{title}">
<meta name="twitter:description" content="{description}">
<meta name="twitter:image" content="{base}assets/og.png?v=4">
<link rel="icon" href="{rel}favicon.svg" type="image/svg+xml">
<link rel="stylesheet" href="{rel}assets/style.css">
{jsonld}
</head>
<body>
<a class="skip" href="#main">Skip to content</a>
<header class="top">
  <div class="wrap">
    <a class="brand" href="{rel}./"><img src="{rel}favicon.svg" alt="" width="28" height="28">RF Sentinel</a>
    <nav class="nav" aria-label="Main">
      <details class="menu{here}"><summary><span class="on-desk">Guides</span><span class="on-phone">Menu</span></summary>
        <div class="panel"><div class="wrap">
          <div class="links">
            <div class="on-phone main-links"><h2>RF Sentinel</h2><ul>{nav_list}<li><a href="{discord}" rel="noopener">Discord</a></li><li><a href="{repo}" rel="noopener">GitHub</a></li></ul></div>
{menu}
          </div>
          <a class="nav-all" href="{rel}guides.html">All guides, with what each one covers</a>
        </div></div>
      </details>
      {nav}
    </nav>
    <div class="social">
      <a class="icon-btn discord" href="{discord}" rel="noopener">{discord_svg}<span class="lbl">Discord</span></a>
      <a class="icon-btn github" href="{repo}" rel="noopener">{github_svg}<span class="lbl">GitHub</span></a>
      <a class="btn primary" href="{releases}" data-apk>Download</a>
    </div>
  </div>
</header>
<main id="main" class="wrap">
{body}
{related}<section class="community" aria-label="Community">
  <a class="dc" href="{discord}" rel="noopener">{discord_svg}<span><strong>Join the Discord</strong>Help, ideas, new signatures, field captures and ESP32 builds.</span></a>
  <a class="gh" href="{repo}" rel="noopener">{github_svg}<span><strong>CIS-C0/RFSentinel on GitHub</strong>Source code, releases, issues. A star helps others find it.</span></a>
</section>
</main>
<footer>
  <div class="wrap">
    <div class="links">
{footer}
      <div>
        <p class="foot-title">Project</p>
        <ul>
          <li><a href="{releases}">Download the APK</a></li>
          <li><a href="{discord}" rel="noopener">Discord server</a></li>
          <li><a href="{repo}" rel="noopener">GitHub repository</a></li>
          <li><a href="{repo}/issues" rel="noopener">Issues &amp; device reports</a></li>
          <li><a href="{repo}/blob/main/docs/SIGNATURES.md" rel="noopener">Signature reference</a></li>
        </ul>
      </div>
    </div>
{languages}    <p class="legal">RF Sentinel is free software under the GNU GPL v3.0. Copyright © 2026 CIS-C0.
    Receive-only: it transmits nothing, and a detection is a signature match, not proof of who is present. Check your local laws.
    Not affiliated with any company or product named on this site; names are used only to describe compatibility and detection.
    No cookies, no analytics, no trackers on this site.</p>
  </div>
</footer>
<script src="{rel}assets/site.js"></script>
</body>
</html>
"""


def text_of(fragment):
    """Plain text of an HTML fragment, for structured data."""
    t = re.sub(r"<[^>]+>", " ", fragment)
    t = html.unescape(t)
    return re.sub(r"\s+", " ", t).strip()


def last_changed(path, today):
    """Date a file last changed: today while it has uncommitted edits, else its last commit."""
    try:
        import subprocess
        rel = os.path.relpath(path, ROOT)
        if subprocess.run(["git", "status", "--porcelain", "--", rel], cwd=ROOT,
                          capture_output=True, text=True).stdout.strip():
            return today
        out = subprocess.run(["git", "log", "-1", "--format=%cs", "--", rel], cwd=ROOT,
                             capture_output=True, text=True).stdout.strip()
        return out or today
    except Exception:
        return today


def app_version():
    """versionName from app/build.gradle.kts, for the app's structured data."""
    m = re.search(r'appVersionName\s*=\s*"([^"]+)"',
                  open(os.path.join(ROOT, "app", "build.gradle.kts"), encoding="utf-8").read())
    return m.group(1) if m else None


def plain_text(fragment):
    """Readable text of a page body for docs/llms-full.txt: headings, lists and Q&A kept as Markdown."""
    t = re.sub(r"<(script|style|svg)\b.*?</\1>", " ", fragment, flags=re.S)
    t = re.sub(r"<h([1-3])[^>]*>(.*?)</h\1>",
               lambda m: "\n\n" + "#" * (int(m.group(1)) + 1) + " " + m.group(2) + "\n", t, flags=re.S)
    t = re.sub(r"<summary>(.*?)</summary>", "\n\nQ: \\1\nA: ", t, flags=re.S)
    t = re.sub(r"<li[^>]*>", "\n- ", t)
    t = re.sub(r"<tr[^>]*>", "\n| ", t)
    t = re.sub(r"</t[dh]>", " | ", t)
    t = re.sub(r'<span class="l"[^>]*>.*?</span>', "", t).replace("<small>", ": ") # the comparison's phone labels and notes
    t = re.sub(r"<(p|div|br|table|ul|ol)\b[^>]*>", "\n", t)
    t = html.unescape(re.sub(r"<[^>]+>", "", t))
    lines = [re.sub(r"[ \t]+", " ", line).strip() for line in t.split("\n")]
    return re.sub(r"\n{3,}", "\n\n", "\n".join(lines)).strip()


def write_llms_full(pages):
    """docs/llms-full.txt: every indexed page as plain text, for AI crawlers and assistants."""
    out = ["# RF Sentinel: full site text", "",
           "> RF Sentinel (also written RFSentinel) is a free, open-source (GPL-3.0) Android app that passively detects "
           "police and surveillance equipment from Bluetooth LE, WiFi, cell data and optional USB radios (RTL-SDR, HackRF, "
           "USB WiFi adapters, ESP32 boards). No root, no account, no analytics. Download: " + RELEASES, ""]
    for name in sorted(pages, key=lambda n: (n != "index.html", n != "what-is-rf-sentinel.html", n)):
        raw = pages[name]
        m = re.match(r"\s*<!--META (\{.*?\}) -->\s*", raw, re.S)
        meta = json.loads(m.group(1))
        if meta.get("noindex"):
            continue
        body = re.sub(r'<div class="cta">.*?</div>', "", raw[m.end():], flags=re.S)
        body = body.replace("{{RELEASES}}", RELEASES).replace("{{REPO}}", REPO).replace("{{DISCORD}}", DISCORD)
        url = BASE if name == "index.html" else BASE + name
        out += ["", "---", "", "# " + meta["title"], "URL: " + url, "", meta["description"], "", plain_text(body)]
    open(os.path.join(OUT, "llms-full.txt"), "w", encoding="utf-8", newline="\n").write("\n".join(out) + "\n")


def build():
    pages = {name: open(os.path.join(SRC, name), encoding="utf-8").read()
             for name in sorted(os.listdir(SRC)) if name.endswith(".html")}
    today = datetime.date.today().isoformat()
    errors = []
    sitemap = []
    for name, raw in pages.items():
        m = re.match(r"\s*<!--META (\{.*?\}) -->\s*", raw, re.S)
        if not m:
            errors.append(f"{name}: missing META comment")
            continue
        meta = json.loads(m.group(1))
        body = raw[m.end():]
        slug = name[:-5]
        url = BASE if slug == "index" else BASE + name
        noindex = meta.get("noindex", False)
        rel = "" if slug != "404" else BASE  # 404 is served from any path

        nav = []
        for key, href, label in NAV:
            cur = ' aria-current="page"' if meta.get("nav") == key else ""
            nav.append(f'<a href="{rel}{href or "./"}"{cur}>{label}</a>')
        group = next((g for g in GROUPS if any(h == name for h, _, _ in g[1])), None)
        crumbs = [f'<a href="{rel}./">Home</a>'] + ([f'<a href="{rel}guides.html">Guides</a>'] if group else [])
        body = re.sub(r'<p class="crumbs">.*?</p>', '<p class="crumbs">' + " / ".join(crumbs + [html.escape(html.unescape(meta.get("crumb", meta["title"])))]) + "</p>", body, count=1, flags=re.S)
        body = body.replace("{{GUIDES}}", guide_links(rel, name, "h3")).replace("{{GUIDES_ABOUT}}", guide_links(rel, name, "h3", about=True))
        related = ""
        if group:
            related = (f'<nav class="related" aria-labelledby="more"><h2 id="more">More in {group[0]}</h2><div class="links"><ul>'
                       + "".join(f'<li><a href="{rel}{h}">{html.escape(t)}</a></li>' for h, t, _ in group[1] if h != name) + "</ul></div></nav>\n")

        # Structured data
        graph = []
        if slug == "index":
            graph.append({
                "@type": "SoftwareApplication",
                "name": "RF Sentinel",
                "alternateName": ["RFSentinel", "RF-Sentinel", "RF Sentinel app", "RF Sentinel Android", "RF Sentinel police scanner"],
                "applicationCategory": "UtilitiesApplication",
                "operatingSystem": "Android 8.0+",
                "description": meta["description"],
                "url": BASE,
                "downloadUrl": RELEASES,
                "installUrl": RELEASES,
                "softwareHelp": BASE + "qa.html",
                "license": "https://www.gnu.org/licenses/gpl-3.0.html",
                "isAccessibleForFree": True,
                "offers": {"@type": "Offer", "price": "0", "priceCurrency": "USD"},
                "codeRepository": REPO,
                "programmingLanguage": "Kotlin",
                "image": BASE + "assets/og.png?v=4",
                "screenshot": BASE + "screenshots/main.jpg",
                "softwareVersion": app_version(),
                "dateModified": last_changed(os.path.join(ROOT, "app", "build.gradle.kts"), today),
                "author": {"@type": "Organization", "name": "CIS-C0", "url": "https://github.com/CIS-C0"},
                "sameAs": [REPO, DISCORD],
                "featureList": FEATURES,
                "keywords": "police detector, body camera detector, Flock camera detector, ALPR detector, AirTag detector, IMSI catcher detector, drone detector, RTL-SDR Android, WiFi monitor mode Android, counter-surveillance app, Flock camera map, avoid Flock cameras, AirTag detector Android, hidden camera detector, Bluetooth skimmer detector, Flipper Zero detector, Remote ID drone detector, police helicopter tracker, Stingray detector, GPS spoofing detector, P25 scanner Android, police scanner without internet, rtl_433 Android, dump1090 Android, RTL-SDR Blog V4 Android, WiFi monitor mode without root",
            })
            graph.append({"@type": "WebSite", "name": "RF Sentinel", "alternateName": ["RFSentinel", "RF-Sentinel"], "url": BASE})
        else:
            if not noindex:
                h1 = re.search(r"<h1[^>]*>(.*?)</h1>", body, re.S)
                graph.append({
                    "@type": "TechArticle",
                    "headline": text_of(h1.group(1)) if h1 else meta["title"],
                    "description": meta["description"],
                    "url": url,
                    "inLanguage": "en",
                    "dateModified": last_changed(os.path.join(SRC, name), today),
                    "author": {"@type": "Organization", "name": "CIS-C0", "url": "https://github.com/CIS-C0"},
                    "about": {"@type": "SoftwareApplication", "name": "RF Sentinel", "url": BASE,
                              "operatingSystem": "Android", "applicationCategory": "UtilitiesApplication"},
                    "isPartOf": {"@type": "WebSite", "name": "RF Sentinel", "url": BASE},
                })
            graph.append({
                "@type": "BreadcrumbList",
                "itemListElement": [
                    {"@type": "ListItem", "position": 1, "name": "RF Sentinel", "item": BASE},
                    {"@type": "ListItem", "position": 2, "name": meta.get("crumb", meta["title"]), "item": url},
                ],
            })
        faqs = re.findall(r'<details class="faq" id="([^"]+)">\s*<summary>(.*?)</summary>\s*<div>(.*?)</div>\s*</details>', body, re.S)
        seen = set()
        for fid, _, _ in faqs:
            if fid in seen:
                errors.append(f"{name}: duplicate FAQ id {fid}")
            seen.add(fid)
        lead = re.search(r'<p class="lead">(.*?)</p>', body, re.S)
        if not noindex and not (lead and "RF Sentinel" in text_of(lead.group(1))):
            errors.append(f"{name}: the lead paragraph doesn't name RF Sentinel")
        # Answers get quoted alone by search engines and AI assistants: each one names the app.
        for fid, _, a in faqs:
            if "RF Sentinel" not in text_of(a):
                errors.append(f"{name}: Q&A answer #{fid} doesn't mention RF Sentinel")
        if faqs:
            graph.append({
                "@type": "FAQPage",
                "mainEntity": [{
                    "@type": "Question",
                    "name": text_of(q),
                    "acceptedAnswer": {"@type": "Answer", "text": text_of(a)},
                } for _, q, a in faqs],
            })
        jsonld = ('<script type="application/ld+json">'
                  + json.dumps({"@context": "https://schema.org", "@graph": graph}, ensure_ascii=False)
                    .replace("</", "<\\/")
                  + "</script>")

        body = (body.replace("{{RELEASES}}", RELEASES).replace("{{REPO}}", REPO)
                .replace("{{DISCORD}}", DISCORD).replace("{{DOWNLOAD_SVG}}", DOWNLOAD_SVG)
                .replace("{{DISCORD_SVG}}", DISCORD_SVG).replace("{{GITHUB_SVG}}", GITHUB_SVG))

        page = TEMPLATE.format(
            title=html.escape(meta["title"]), description=html.escape(meta["description"]),
            url=url, base=BASE, rel=rel, robots="noindex" if noindex else "index, follow, max-image-preview:large",
            og_type="website" if slug == "index" else "article",
            jsonld=jsonld, nav="".join(nav), nav_list="".join(f"<li>{a}</li>" for a in nav),
            menu=guide_links(rel, name, "h2"), footer=guide_links(rel, name, "p").replace("<p>", '<p class="foot-title">'), related=related,
            here=" here" if group or name == "guides.html" else "", body=body.strip(),
            discord=DISCORD, repo=REPO, releases=RELEASES,
            discord_svg=DISCORD_SVG, github_svg=GITHUB_SVG,
            alternates="".join(f'<link rel="alternate" hreflang="{c}" href="{BASE}{p}">\n'
                               for c, p in [("en", "")] + [(c, c + "/") for c, _ in LANGS] + [("x-default", "")]) if slug == "index" else "",
            languages=('    <p class="small">' + " · ".join(f'<a href="{c}/" hreflang="{c}" lang="{c}">{n}</a>' for c, n in LANGS)
                       + "</p>\n") if slug == "index" else "",
        )
        # Internal links must exist (pages, anchors on pages, or files in docs/).
        for href in re.findall(r'(?:href|src)="([^"]+)"', page):
            if href.startswith(("http", "mailto:", "{", "data:")):
                continue
            path, _, anchor = href.partition("#")
            target = path or name
            if target in ("", "./"):
                target = "index.html"
            if target.endswith(".html") and target in pages:
                if anchor:
                    tbody = page if target == name else pages[target]
                    if f'id="{anchor}"' not in tbody:
                        errors.append(f"{name}: broken anchor {href}")
            elif not os.path.exists(os.path.join(OUT, target)):
                errors.append(f"{name}: broken link {href}")

        page = page.replace('assets/style.css"', f'assets/style.css?v={CSS_V}"')
        open(os.path.join(OUT, name), "w", encoding="utf-8", newline="\n").write(page)
        if not noindex:
            prio = "1.0" if slug == "index" else ("0.9" if slug == "qa" else "0.8")
            sitemap.append(f"  <url><loc>{url}</loc><lastmod>{last_changed(os.path.join(SRC, name), today)}</lastmod><priority>{prio}</priority></url>")

    write_llms_full(pages)

    for c, _ in LANGS:
        sitemap.append(f"  <url><loc>{BASE}{c}/</loc><lastmod>{last_changed(os.path.join(OUT, c, 'index.html'), today)}</lastmod><priority>0.8</priority></url>")
    xml = ('<?xml version="1.0" encoding="UTF-8"?>\n'
           '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">\n'
           + "\n".join(sitemap) + "\n</urlset>\n")
    open(os.path.join(OUT, "sitemap.xml"), "w", encoding="utf-8", newline="\n").write(xml)

    if errors:
        print("\n".join(errors))
        sys.exit(1)
    print(f"built {len(pages)} pages, {len(sitemap)} in the sitemap")


if __name__ == "__main__":
    build()
