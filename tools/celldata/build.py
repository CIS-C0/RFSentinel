#!/usr/bin/env python3
"""OpenCelliD full export -> 1-degree tiles for RF Sentinel (t/<lat>_<lon>.csv.gz).

Line format: R,mcc,mnc,area,cell,lat,lon,range  (R: G U L N C; lat/lon in 1e-4 degrees).
Usage: build.py cell_towers.csv.gz out_dir
"""
import csv, gzip, io, os, sys, datetime

RADIO = {"GSM": "G", "UMTS": "U", "LTE": "L", "NR": "N", "CDMA": "C"}

def main(src, out):
    tiles = {}
    with gzip.open(src, "rt", newline="") as f:
        r = csv.reader(f)
        head = next(r)
        i = {k: head.index(k) for k in ("radio", "mcc", "net", "area", "cell", "lon", "lat", "range")}
        for row in r:
            try:
                rad = RADIO.get(row[i["radio"]])
                lat = float(row[i["lat"]]); lon = float(row[i["lon"]])
                if rad is None or not (-90 <= lat < 90 and -180 <= lon < 180):
                    continue
                key = f"{int(lat // 1)}_{int(lon // 1)}"
                line = f"{rad},{int(row[i['mcc']])},{int(row[i['net']])},{int(row[i['area']])},{int(row[i['cell']])}," \
                       f"{round(lat * 1e4)},{round(lon * 1e4)},{min(int(float(row[i['range']] or 0)), 65535)}\n"
            except (ValueError, IndexError):
                continue
            tiles.setdefault(key, []).append(line)
    os.makedirs(os.path.join(out, "t"), exist_ok=True)
    total = 0
    for key, lines in tiles.items():
        p = os.path.join(out, "t", key + ".csv.gz")
        with gzip.open(p, "wt", compresslevel=9) as g:
            g.writelines(lines)
        total += os.path.getsize(p)
    with open(os.path.join(out, "t", "index.txt"), "w") as f:
        f.write(f"built {datetime.date.today().isoformat()}, {len(tiles)} tiles, {sum(map(len, tiles.values()))} cells, {total} bytes\n")
    print(f"{len(tiles)} tiles, {total / 1e6:.0f} MB")
    if total > 950e6:
        sys.exit("over GitHub Pages' 1 GB limit")

if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
