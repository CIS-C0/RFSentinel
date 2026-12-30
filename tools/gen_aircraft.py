"""Generates app/src/main/assets/aircraft/law_enforcement.tsv from the two public registries.

Unpack these into tools/data/ first (not committed):
  faa/x/MASTER.txt, faa/x/ACFTREF.txt   https://registry.faa.gov/database/ReleasableAircraft.zip
  tc/x/carscurr.txt, tc/x/carsownr.txt  https://wwwapps.tc.gc.ca/Saf-Sec-Sur/2/CCARCS-RIACC/download/ccarcsdb.zip

Then run:  python tools/gen_aircraft.py
Aircraft registered to people are never listed.
"""
import csv, datetime, os, re

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, 'data')
OUT = os.path.join(HERE, '..', 'app', 'src', 'main', 'assets', 'aircraft', 'law_enforcement.tsv')

# PoliceAircraft.LE_OWNER plus immigration, tighter so farm "customs" firms and surnames stay out.
LE = re.compile(r"POLICE|SHERIFF|HIGHWAY PATROL|STATE PATROL|\bTROOPER|PUBLIC SAFETY|CONSTABLE|MARSHALS\b|"
                r"CUSTOMS (AND|&)|BORDER (PROTECTION|SERVICES)|HOMELAND SECURITY|FEDERAL BUREAU OF INVESTIGATION|"
                r"DRUG ENFORCEMENT|LAW ENFORCEMENT|GENDARMERIE|IMMIGRATION", re.I)
AGENCY = re.compile(r"(POLICE|SHERIFF\S*) (DEPT|DEPARTMENT|OFFICE)\b", re.I)

def rows(path, enc):
    with open(os.path.join(DATA, path), encoding=enc, newline='') as f:
        for r in csv.reader(f):
            yield [v.strip() for v in r]

out = {}
models = {r[0]: f'{r[1]} {r[2]}' for r in rows('faa/x/ACFTREF.txt', 'utf-8-sig')}
faa = rows('faa/x/MASTER.txt', 'utf-8-sig')
col = {name: i for i, name in enumerate(next(faa))}
for r in faa:
    name, kind, hexid = r[col['NAME']], r[col['TYPE REGISTRANT']], r[col['MODE S CODE HEX']].lower()
    # FAA often holds "STATE OF X" as the name and the agency in OTHER NAMES. 1 and 4 are people.
    if not LE.search(name):
        agency = next((r[col[c]] for c in col if c.startswith('OTHER NAMES') and LE.search(r[col[c]])), None)
        name = f'{agency} ({name})' if agency else ''
    # Some agencies are filed as an individual by mistake.
    if hexid and name and (kind not in ('1', '4') or AGENCY.search(name)):
        out[hexid] = ('N' + r[col['N-NUMBER']], name, models.get(r[col['MFR MDL CODE']], ''))

owners = {}
for r in rows('tc/x/carsownr.txt', 'cp1252'):
    if len(r) > 11 and 'Individual' not in r and LE.search(r[1]) \
            and 'Saskatchewan Public Safety Agency' not in r[1]:  # wildfire air fleet, not police
        owners.setdefault(r[0], r[1][:70].strip())
for r in rows('tc/x/carscurr.txt', 'cp1252'):
    if len(r) > 42 and r[0] in owners and re.fullmatch('[01]{24}', r[42]) and int(r[42], 2):
        out[f'{int(r[42], 2):06x}'] = (f'C-{r[0]}', owners[r[0]], f'{r[3]} {r[4]}'.strip())

with open(OUT, 'w', encoding='utf-8', newline='\n') as f:
    f.write('# Law-enforcement aircraft by ICAO 24-bit address (hex), registration, registered owner, type.\n')
    f.write(f'# Sources: FAA Aircraft Registry (public domain) and Transport Canada CCARCS (open data), {datetime.date.today()}.\n')
    f.write('# Owners matched on police / sheriff / patrol / public safety / customs / border / federal agency names.\n')
    f.write('# Built by tools/gen_aircraft.py.\n')
    for k in sorted(out):
        f.write('\t'.join([k] + [' '.join(v.split()) for v in out[k]]) + '\n')
print('aircraft', len(out))
