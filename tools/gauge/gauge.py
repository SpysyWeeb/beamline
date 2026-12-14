#!/usr/bin/env python3
"""The address gauge: types thousands of public addresses the way a driver does into the app's own search code,
and counts what the first row of the list is. docs/address-gauge.md says how to run it and how to read it.

    python3 -B tools/gauge/gauge.py draw --set A..H --seed 2028|N|fresh --pack DIR --out DIR
              [--county-points FILE --zip-towns FILE --phone-points FILE] [--schools FILE] [--osm FILE] [--cousub FILE]
    python3 -B tools/gauge/gauge.py run --app current|LABEL [--key s] --pack DIR --cases FILE --out DIR
    python3 -B tools/gauge/gauge.py report --run DIR
    python3 -B tools/gauge/gauge.py compare RUN_A RUN_B [--out DIR]

draw     writes cases-<set>.jsonl (one search per line: id, text, the phone's lat and lon), truth-<set>.jsonl (where
         the house really is) and draw-<set>.json (the seed and counts).
run      runs one cases file through the app's search code (`current`: the tree's code through Gradle; a label: the
         copy kept in data/gauge/apps/<label>/) and keeps its answers as out-<set>.jsonl beside run.json. Set E is not
         typed: its run measures the address file's pins against the outlines directly.
report   RESULT.json in the run folder, and a table: the three outcomes of the first row, their causes, splits.
compare  the same cases in two runs, paired: what turned good or bad.

Privacy: the drawn rows are homes. They are read from files given on the command line and written only under the
repository's git-ignored data/ folder; the gauge refuses any other folder. What it prints and what RESULT.json and
COMPARE.json hold are counts, shares and distances taken together: no address, no position, no place name. A county
row (by its FIPS code) is shown only with MIN_COUNTY cases or more.

Standard library only, except set E's draw (reads the OpenStreetMap file with pyosmium), set E's run (shapely) and
set F's draw (reads the county subdivisions with pyshp and shapely): the address builder's environment has all three.
"""
from __future__ import annotations

import argparse
import collections
import csv
import datetime
import hashlib
import json
import math
import os
import random
import re
import shlex
import sqlite3
import struct
import subprocess
import sys
import zipfile
from contextlib import closing
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
DATA = REPO / "data"
APPS = DATA / "gauge" / "apps"
sys.path.insert(0, str(REPO / "packbuilder" / "addresses"))
from addrlib.geo import R_EARTH, decode_line, haversine_m, interpolate  # noqa: E402  (standard library only)
from addrlib.normalize import house_number, street_key  # noqa: E402

LOOKUP_CONFIG = REPO / "packbuilder" / "addresses" / "addrlib" / "lookup_config.json"
STATES = REPO / "packbuilder" / "states" / "states.json"
SOURCES = Path(__file__).with_name("sources.json")
MAIN_CLASS = "io.github.spysyweeb.beamline.search.bench.BenchMainKt"

SETS = "ABCDEFGH"
FIXED_SEED = 2028
SIZES = {"A": 2000, "B": 500, "C": 1000, "D": 1000, "E": 2000, "F": 2000, "G": 300, "H": 200}
EXACT_M = 150.0        # "Exact address" with the typed number counts as right within this of the truth
ESTIMATE_M = 250.0     # "Estimated address" with the typed number counts as right within this
PIN_M = 10.0           # a pin within this of its own outline is on the building
PIN_SEARCH_M = 1000.0  # the file's point for an outline is looked for within this of it
WINDOW_KM = 40.0       # no town typed and the house farther than this from the phone: "beyond the window"
MIN_COUNTY = 30        # a county row is shown only with this many cases or more
COUNTY_GRADE = 5000    # a county whose address file holds more points than this from other sources than OpenStreetMap
H_FIXED = ("76 gas", "5 guys", "84 lumber", "7 eleven", "5 below", "1 hotel", "11 hill", "40 lake", "main st")
EXACT, ESTIMATED, STREET_ONLY = "Exact address", "Estimated address", "Street only"
NEITHER = ("street_only", "number_elsewhere", "other_row", "empty")
GEOM_PLACEMENT = {"point": "structure", "polygon-centroid": "parcel", "csv": "property"}
NCES_FIELDS = ("NCESSCH", "LEAID", "NAME", "OPSTFIPS", "STREET", "CITY", "STATE", "ZIP", "STFIP", "CNTY", "NMCNTY",
               "LOCALE", "LAT", "LON", "CBSA", "NMCBSA", "CBSATYPE", "CSA", "NMCSA", "CD", "SLDL", "SLDU", "SCHOOLYEAR")
M_PER_DEG = math.pi / 180 * R_EARTH
CELL = 0.01            # degrees: the grid the cause search uses to find edges near a house
_LEADING_NUMBER = re.compile(r"^(\d+[A-Za-z]?(?:-\d+[A-Za-z]?)?)\s+(\S.*)$")
_MUNI_WORD = re.compile(r"\s+(township|borough)$", re.IGNORECASE)


# ------------------------------------------------------------------------------------------------ small helpers
def under_data(path, make=True) -> Path:
    """The folder, when it lies under the repository's data/ folder; refused otherwise."""
    p = Path(path).resolve()
    d = DATA.resolve()
    if p == d or d not in p.parents:
        raise SystemExit("gauge: refused: everything the gauge writes goes into a folder under data/ of the repository")
    if make:
        p.mkdir(parents=True, exist_ok=True)
    return p


def ro(path) -> sqlite3.Connection:
    p = Path(path).resolve()
    if not p.is_file():
        raise SystemExit(f"gauge: no such file: {p.name}")
    return sqlite3.connect(f"file:{p.as_posix()}?mode=ro", uri=True)


def read_jsonl(path) -> list:
    with open(path, encoding="utf-8") as f:
        return [json.loads(line) for line in f if line.strip()]


def write_jsonl(path, items) -> None:
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        for it in items:
            f.write(json.dumps(it, ensure_ascii=False) + "\n")


def now_utc() -> str:
    return datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def dist_m(lat1, lon1, lat2, lon2) -> float:
    return haversine_m(lon1, lat1, lon2, lat2)


def destination(lat, lon, bearing_deg, km):
    """The point km away from (lat, lon) in the given direction (great circle)."""
    d = km * 1000.0 / R_EARTH
    b, p1, l1 = math.radians(bearing_deg), math.radians(lat), math.radians(lon)
    p2 = math.asin(math.sin(p1) * math.cos(d) + math.cos(p1) * math.sin(d) * math.cos(b))
    l2 = l1 + math.atan2(math.sin(b) * math.sin(d) * math.cos(p1), math.cos(d) - math.sin(p1) * math.sin(p2))
    return round(math.degrees(p2), 6), round(math.degrees(l2), 6)


def need_module(name: str):
    try:
        return __import__(name)
    except ImportError:
        raise SystemExit(f"gauge: this step needs the Python package '{name}' (the address builder's environment has it)")


def number_forms(number) -> set:
    """The typed number as typed and in the builder's canonical form ('760 J' -> '760 j', '760j')."""
    n = (number or "").lower().strip()
    canon = house_number(n)[0] if n else None
    return {f for f in (n, canon) if f}


def share(k: int, n: int) -> dict:
    """A count, its share in percent and its 95 % interval (Wilson)."""
    if not n:
        return {"count": k, "pct": None, "ci95": None}
    z = 1.96
    p = k / n
    centre = (p + z * z / (2 * n)) / (1 + z * z / n)
    half = z * math.sqrt(p * (1 - p) / n + z * z / (4 * n * n)) / (1 + z * z / n)
    return {"count": k, "pct": round(100 * p, 1), "ci95": [round(100 * max(0.0, centre - half), 1),
                                                            round(100 * min(1.0, centre + half), 1)]}


def pick(xs: list, q: float):
    """The q-th share of a sorted list by rank (the median is the middle item), rounded to 0.1."""
    if not xs:
        return None
    return round(xs[min(len(xs) - 1, int(q * len(xs)))], 1)


class Pack:
    """A pack folder: search.sqlite and addresses.sqlite (and the manifest when it was kept)."""

    def __init__(self, folder):
        self.folder = Path(folder).resolve()
        self.search = self.folder / "search.sqlite"
        self.addresses = self.folder / "addresses.sqlite"
        m = self.folder / "manifest.json"
        self.version = str(json.loads(m.read_text(encoding="utf-8"))["pack_version"]) if m.is_file() else self.folder.name

    def state(self) -> dict:
        with closing(ro(self.addresses)) as con:
            code = con.execute("SELECT value FROM meta WHERE key = 'state'").fetchone()[0]
        s = json.loads(STATES.read_text(encoding="utf-8"))["states"][code.lower()]
        return {"usps": s["usps"], "fips": s["fips"], "mid_lat": s["mid_lat"]}


def seed_of(text: str, pack: Pack):
    if text == "fresh":
        h = hashlib.sha256(f"{datetime.date.today().isoformat()}|{pack.version}".encode()).hexdigest()
        return int(h[:8], 16), "fresh"
    n = int(text)
    return n, ("fixed" if n == FIXED_SEED else "given")


def rng_for(set_key: str, seed: int) -> random.Random:
    # Set A takes the seed itself, so that a seed draws the same rows as every earlier reading of set A with it.
    return random.Random(seed if set_key == "A" else f"{set_key}{seed}")


def truth_row(cid, set_key, number, street, form, county, lat, lon, placement, phone, town_typed, **extra) -> dict:
    return {"id": cid, "set": set_key, "number": number, "street_key": street_key(street) if street else None,
            "form": form, "county": county, "lat": lat, "lon": lon, "placement": placement, "town_typed": town_typed,
            "phone_lat": phone[0] if phone else None, "phone_lon": phone[1] if phone else None, **extra}


def case_row(cid, text, phone) -> dict:
    return {"id": cid, "text": text, "lat": phone[0] if phone else None, "lon": phone[1] if phone else None}


def read_phone_points(path) -> dict:
    return {k: (float(v["lat"]), float(v["lon"])) for k, v in json.loads(Path(path).read_text(encoding="utf-8")).items()}


# ------------------------------------------------------------------------------------------------ the draw
def draw_a(a, pack, seed, counts):
    """County address points: the ids of usable rows in id order, a seeded sample, sorted; three typed forms."""
    st = pack.state()
    towns, centres = {}, []
    with open(a.zip_towns, encoding="utf-8", newline="") as f:
        for r in csv.DictReader(f):
            towns.setdefault(r["zip"], r["postal_city"])
            if r["lat"] and r["lon"]:
                centres.append((float(r["lat"]), float(r["lon"]), r["postal_city"]))
    phones = read_phone_points(a.phone_points)
    kx = math.cos(math.radians(st["mid_lat"]))
    cases, truths = [], []
    with closing(ro(a.county_points)) as con:
        ids = [r[0] for r in con.execute("SELECT id FROM pts WHERE status = 'ok' ORDER BY id")]
        drawn = sorted(rng_for("A", seed).sample(ids, min(SIZES["A"], len(ids))))
        for i, pid in enumerate(drawn):
            county, geom, hn_raw, street, city, z, lat, lon = con.execute(
                "SELECT county, geom, hn_raw, street, city, zip, lat, lon FROM pts WHERE id = ?", (pid,)).fetchone()
            if z and z in towns:
                town, how = towns[z], "zip_table"
            elif city:
                town, how = city, "layer_town"
            else:
                town = min(centres, key=lambda t: (t[0] - lat) ** 2 + ((t[1] - lon) * kx) ** 2)[2]
                how = "nearest_zip_centre"
            phone = phones.get(county)
            if phone is None:
                counts["left_out_no_phone_point"] += 1
                continue
            counts["town_from_" + how] += 1
            num = " ".join((hn_raw or "").split())
            street = street or ""
            forms = [("town", f"{num} {street}, {town}, {st['usps']}", True), ("bare", f"{num} {street}", False)]
            if z:
                forms.append(("zip", f"{num} {street} {z}", True))
            else:
                counts["without_zip"] += 1
            for form, text, town_typed in forms:
                cid = f"A{i:05d}.{form}"
                cases.append(case_row(cid, text.lower(), phone))
                truths.append(truth_row(cid, "A", num.lower(), street, form, county, lat, lon,
                                        GEOM_PLACEMENT.get(geom, geom), phone, town_typed))
    return cases, truths


def read_schools(path):
    p = Path(path)
    if zipfile.is_zipfile(p):
        with zipfile.ZipFile(p) as z:
            name = next(n for n in z.namelist() if n.upper().endswith(".TXT"))
            text = z.read(name).decode("utf-8")
    else:
        text = p.read_text(encoding="utf-8")
    rows, bad = [], 0
    for line in text.splitlines():
        f = line.split("|")
        if len(f) != len(NCES_FIELDS):
            bad += 1
            continue
        rows.append(dict(zip(NCES_FIELDS, (x.strip() for x in f))))
    return rows, bad


def file_sha256(path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


def draw_b(a, pack, seed, counts):
    """Public schools of the pack's state from the school list, typed as the list writes the address."""
    st = pack.state()
    known = json.loads(SOURCES.read_text(encoding="utf-8"))["school_list"]["sha256"]
    counts["school_list_is_the_named_file"] = int(file_sha256(a.schools) == known)
    rows, bad = read_schools(a.schools)
    counts["list_lines_not_read"] = bad
    phones = read_phone_points(a.phone_points)
    usable = []
    for r in sorted((r for r in rows if r["STFIP"] == st["fips"]), key=lambda r: r["NCESSCH"]):
        m = _LEADING_NUMBER.match(r["STREET"])
        if m and house_number(m.group(1))[0]:
            usable.append((r, m))
        else:
            counts["schools_without_a_house_number"] += 1
    cases, truths = [], []
    for i in sorted(rng_for("B", seed).sample(range(len(usable)), min(SIZES["B"], len(usable)))):
        r, m = usable[i]
        phone = phones.get(r["CNTY"])
        if phone is None:
            counts["left_out_no_phone_point"] += 1
            continue
        cid = f"B{i:05d}.list"
        cases.append(case_row(cid, f"{r['STREET']}, {r['CITY']}, {r['STATE']} {r['ZIP']}", phone))
        truths.append(truth_row(cid, "B", m.group(1).lower(), m.group(2), "list", r["CNTY"], float(r["LAT"]),
                                float(r["LON"]), "geocoded", phone, True))
    return cases, truths


POINT_SQL = ("SELECT a.hn, s.street, l.city, l.municipality, l.county_fips, a.lat_e6, a.lon_e6 FROM addresses a "
             "JOIN streets s ON s.id = a.street_id JOIN localities l ON l.id = s.locality_id WHERE a.id = ?")


def c_points(con, seed) -> list:
    """Set C's houses: per kind of source a seeded sample of the address file's points, each with a direction."""
    rng = rng_for("C", seed)
    out = []
    for (src,) in con.execute("SELECT DISTINCT source FROM addresses ORDER BY source").fetchall():
        ids = [r[0] for r in con.execute("SELECT id FROM addresses WHERE source = ? ORDER BY id", (src,))]
        for aid in sorted(rng.sample(ids, min(SIZES["C"], len(ids)))):
            hn, street, city, muni, county, la, lo = con.execute(POINT_SQL, (aid,)).fetchone()
            out.append({"source": src, "hn": hn, "street": street, "town": city or muni, "county": county,
                        "lat": la / 1e6, "lon": lo / 1e6, "bearing": rng.uniform(0, 360)})
    return out


def draw_c(a, pack, seed, counts):
    cases, truths = [], []
    with closing(ro(pack.addresses)) as con:
        pts = c_points(con, seed)
    for i, p in enumerate(pts):
        counts["source_" + p["source"]] += 1
        for km in (2, 60):
            phone = destination(p["lat"], p["lon"], p["bearing"], km)
            forms = [("bare", f"{p['hn']} {p['street']}", False)]
            if p["town"]:
                forms.insert(0, ("town", f"{p['hn']} {p['street']}, {p['town']}", True))
            elif km == 2:
                counts["without_town"] += 1
            for form, text, town_typed in forms:
                cid = f"C{i:05d}.{form}@{km}km"
                cases.append(case_row(cid, text.lower(), phone))
                truths.append(truth_row(cid, "C", p["hn"], p["street"], f"{form}@{km}km", p["county"], p["lat"],
                                        p["lon"], "stored", phone, town_typed, source=p["source"]))
    return cases, truths


def range_numbers(con, rng, n_want, need_town, counts) -> list:
    """Numbers inside the file's ranges that no point holds (same street key, number and ZIP), with the place the
    lookup puts them (the range's estimate)."""
    off = json.loads(LOOKUP_CONFIG.read_text(encoding="utf-8"))["interpolation_offset_m"]
    ids = [r[0] for r in con.execute("SELECT id FROM ranges ORDER BY id")]
    rng.shuffle(ids)
    out = []
    for rid in ids:
        if len(out) >= n_want:
            break
        sid, edge, side, a, b, lo, hi, par = con.execute(
            "SELECT street_id, edge_id, side, hn_from, hn_to, hn_lo, hn_hi, parity FROM ranges WHERE id = ?",
            (rid,)).fetchone()
        lo = max(lo, 1)
        step, start = 1, lo
        if par in ("O", "E"):
            step = 2
            start = lo if (lo % 2 == 1) == (par == "O") else lo + 1
        if start > hi:
            counts["ranges_without_a_number"] += 1
            continue
        n = rng.choice(range(start, hi + 1, step))
        street, key, city, muni, z, county = con.execute(
            "SELECT s.street, s.street_key, l.city, l.municipality, l.zip, l.county_fips FROM streets s "
            "JOIN localities l ON l.id = s.locality_id WHERE s.id = ?", (sid,)).fetchone()
        if need_town and not (city or muni):
            counts["ranges_without_a_town"] += 1
            continue
        if con.execute("SELECT 1 FROM addresses a JOIN streets s ON s.id = a.street_id JOIN localities l "
                       "ON l.id = s.locality_id WHERE s.street_key = ? AND a.hn = ? AND l.zip IS ? LIMIT 1",
                       (key, str(n), z)).fetchone():
            counts["numbers_held_as_a_point"] += 1
            continue
        geom = decode_line(con.execute("SELECT geom FROM edges WHERE id = ?", (edge,)).fetchone()[0])
        lon, lat = interpolate(geom, 0.5 if a == b else (n - a) / (b - a), side, off)
        out.append({"n": n, "street": street, "town": city or muni, "county": county, "lat": round(lat, 7),
                    "lon": round(lon, 7), "bearing": rng.uniform(0, 360)})
    return out


def draw_d(a, pack, seed, counts):
    cases, truths = [], []
    with closing(ro(pack.addresses)) as con:
        nums = range_numbers(con, rng_for("D", seed), SIZES["D"], False, counts)
    for i, r in enumerate(nums):
        for km in (2, 10):
            phone = destination(r["lat"], r["lon"], r["bearing"], km)
            cid = f"D{i:05d}.bare@{km}km"
            cases.append(case_row(cid, f"{r['n']} {r['street']}".lower(), phone))
            truths.append(truth_row(cid, "D", str(r["n"]), r["street"], f"bare@{km}km", r["county"], r["lat"], r["lon"],
                                    "estimate", phone, False))
    return cases, truths


def municipalities(path, points) -> list:
    """The county subdivision (its NAME) each (lat, lon) lies in, None outside all; from the TIGER file."""
    shapefile = need_module("shapefile")
    shapely = need_module("shapely")
    from shapely.geometry import shape
    r = shapefile.Reader(str(path))
    fields = [f[0] for f in r.fields[1:]]
    names, geoms = [], []
    for sr in r.iterShapeRecords():
        rec = dict(zip(fields, sr.record))
        if rec.get("COUSUBFP") == "00000":  # undefined / water
            continue
        names.append(rec["NAME"])
        geoms.append(shape(sr.shape.__geo_interface__))
    tree = shapely.STRtree(geoms)
    out = []
    for lat, lon in points:
        hits = tree.query(shapely.Point(lon, lat), predicate="within")
        out.append(names[int(hits[0])] if len(hits) else None)
    return out


def draw_f(a, pack, seed, counts):
    with closing(ro(pack.addresses)) as con:
        nums = range_numbers(con, rng_for("F", seed), SIZES["F"], True, counts)
    munis = municipalities(a.cousub, [(r["lat"], r["lon"]) for r in nums])
    cases, truths = [], []
    for i, (r, muni) in enumerate(zip(nums, munis)):
        if muni is None:
            counts["estimates_in_no_municipality"] += 1
        phone = destination(r["lat"], r["lon"], r["bearing"], 2)
        cid = f"F{i:05d}.town"
        cases.append(case_row(cid, f"{r['n']} {r['street']}, {r['town']}".lower(), phone))
        truths.append(truth_row(cid, "F", str(r["n"]), r["street"], "town", r["county"], r["lat"], r["lon"], "estimate",
                                phone, True, muni=muni))
    return cases, truths


def draw_e(a, pack, seed, counts):
    """Buildings of the OpenStreetMap file that carry a house number and a street: a seeded sample of the closed ways."""
    osmium = need_module("osmium")
    shapely = need_module("shapely")
    ids = []
    for w in osmium.FileProcessor(str(a.osm), osmium.osm.WAY).with_filter(osmium.filter.KeyFilter("addr:housenumber")):
        if "building" in w.tags and "addr:street" in w.tags and w.is_closed():
            ids.append(w.id)
    ids.sort()
    drawn = sorted(rng_for("E", seed).sample(ids, min(SIZES["E"], len(ids))))
    got = {}
    fp = (osmium.FileProcessor(str(a.osm), osmium.osm.NODE | osmium.osm.WAY).with_locations()
          .with_filter(osmium.filter.EntityFilter(osmium.osm.WAY)).with_filter(osmium.filter.IdFilter(set(drawn))))
    for w in fp:
        got[w.id] = (w.tags.get("addr:housenumber"), w.tags.get("addr:street"),
                     [(n.lon, n.lat) for n in w.nodes if n.location.valid()])
    truths = []
    for i, wid in enumerate(drawn):
        hn, street, ring = got.get(wid, (None, None, []))
        number = (hn or "").split(";")[0].strip()
        if len(ring) < 4 or not house_number(number)[0]:
            counts["outlines_not_usable"] += 1
            continue
        c = shapely.Polygon(ring).centroid
        truths.append(truth_row(f"E{i:05d}.outline", "E", number.lower(), street, "outline", None, round(c.y, 7),
                                round(c.x, 7), "structure", None, False, outline=[[x, y] for x, y in ring]))
    return [], truths


def draw_g(a, pack, seed, counts):
    """300 of set C's houses typed key by key after the street name, the phone 2 km off as in set C."""
    with closing(ro(pack.addresses)) as con:
        pts = c_points(con, seed)
    cases, truths = [], []
    for i in sorted(rng_for("G", seed).sample(range(len(pts)), min(SIZES["G"], len(pts)))):
        p = pts[i]
        if not p["town"]:
            counts["without_town"] += 1
            continue
        base = f"{p['hn']} {p['street']}".lower()
        full = f"{base}, {p['town']}".lower()
        phone = destination(p["lat"], p["lon"], p["bearing"], 2)
        for j in range(len(base), len(full) + 1):
            cid = f"G{i:05d}.k{j - len(base):02d}"
            cases.append(case_row(cid, full[:j], phone))
            truths.append(truth_row(cid, "G", p["hn"], p["street"], "key", p["county"], p["lat"], p["lon"], "stored",
                                    phone, False, key=j - len(base), source=p["source"]))
    return cases, truths


def draw_h(a, pack, seed, counts):
    """Searches that are not addresses, from the search file, plus the fixed texts."""
    rng = rng_for("H", seed)
    quarter = SIZES["H"] // 4
    with closing(ro(pack.search)) as con:
        places = con.execute("SELECT e.name, e.lat, e.lon FROM entry e JOIN place p ON p.entry_id = e.id WHERE e.kind = 1 "
                             "AND p.place_type IN ('city', 'town', 'village', 'borough', 'hamlet', 'township') "
                             "ORDER BY e.id").fetchall()
        numbered = con.execute("SELECT name, lat, lon FROM entry WHERE kind = 3 AND name GLOB '[0-9]*' ORDER BY id").fetchall()
        words = ([r[0] for r in con.execute("SELECT name FROM brand ORDER BY id")]
                 + [r[0] for r in con.execute("SELECT DISTINCT term FROM category_term ORDER BY term")])
        streets = con.execute("SELECT id, name, name_key, lat, lon, muni_id FROM entry WHERE kind = 2 "
                              "AND muni_id IS NOT NULL ORDER BY id").fetchall()
        items = [("number_name", n, la, lo) for n, la, lo in rng.sample(numbered, min(quarter, len(numbered)))]
        for _ in range(quarter if words and places else 0):
            p = rng.choice(places)
            items.append(("number_word", f"{rng.randint(1, 99)} {rng.choice(words)}", p[1], p[2]))
        crossings, tries = 0, 0
        while streets and crossings < quarter and tries < 50 * quarter:
            tries += 1
            sid, name, key, la, lo, muni = rng.choice(streets)
            box = con.execute("SELECT minlat, maxlat, minlon, maxlon FROM entry_rtree WHERE id = ?", (sid,)).fetchone()
            if not box:
                continue
            others = [r[0] for r in con.execute(
                "SELECT e.name FROM entry_rtree r JOIN entry e ON e.id = r.id WHERE r.minlat <= ? AND r.maxlat >= ? "
                "AND r.minlon <= ? AND r.maxlon >= ? AND e.kind = 2 AND e.muni_id = ? AND e.name_key != ? ORDER BY e.id",
                (box[1], box[0], box[3], box[2], muni, key))]
            if others:
                items.append(("crossing", f"{name} and {rng.choice(others)}", la, lo))
                crossings += 1
        items += [("place", n, la, lo) for n, la, lo in rng.sample(places, min(quarter, len(places)))]
        for t in H_FIXED:
            p = rng.choice(places) if places else (None, None, None)
            items.append(("fixed", t, p[1], p[2]))
    cases, truths = [], []
    for i, (kind, text, la, lo) in enumerate(items):
        phone = destination(la, lo, rng.uniform(0, 360), 2) if la is not None else None
        cid = f"H{i:05d}.{kind}"
        counts["kind_" + kind] += 1
        cases.append(case_row(cid, text.lower(), phone))
        truths.append({"id": cid, "set": "H", "form": kind, "county": None})
    return cases, truths


DRAWS = {"A": draw_a, "B": draw_b, "C": draw_c, "D": draw_d, "E": draw_e, "F": draw_f, "G": draw_g, "H": draw_h}
NEEDS = {"A": ("county_points", "zip_towns", "phone_points"), "B": ("schools", "phone_points"), "E": ("osm",),
         "F": ("cousub",)}


def cmd_draw(a) -> int:
    out = under_data(a.out)
    for k in NEEDS.get(a.set, ()):
        if not getattr(a, k):
            raise SystemExit(f"gauge: set {a.set} needs --{k.replace('_', '-')}")
    pack = Pack(a.pack)
    seed, how = seed_of(a.seed, pack)
    counts = collections.Counter()
    cases, truths = DRAWS[a.set](a, pack, seed, counts)
    write_jsonl(out / f"cases-{a.set}.jsonl", cases)
    write_jsonl(out / f"truth-{a.set}.jsonl", truths)
    meta = {"set": a.set, "seed": seed, "seed_how": how, "pack_version": pack.version, "cases": len(cases),
            "truths": len(truths), "counts": dict(sorted(counts.items())), "made_utc": now_utc()}
    (out / f"draw-{a.set}.json").write_text(json.dumps(meta, indent=1), encoding="utf-8")
    print(f"gauge draw {a.set}: {len(truths)} truths, {len(cases)} cases, seed {seed} ({how})")
    for k, v in sorted(counts.items()):
        print(f"  {k}: {v}")
    return 0


# ------------------------------------------------------------------------------------------------ the run
def note_run(run, set_key, entry) -> None:
    """Record one set's run in <run>/run.json (what report and compare read)."""
    p = Path(run) / "run.json"
    info = json.loads(p.read_text(encoding="utf-8")) if p.exists() else {"sets": {}}
    info["sets"][set_key] = {**entry, "noted_utc": now_utc()}
    p.write_text(json.dumps(info, indent=1), encoding="utf-8")


def run_app(app, key, pack, cases, res) -> int:
    paths = [str(p) for p in (pack.search, pack.addresses, cases, res)]
    if app == "current":
        cmd = ["sh", str(REPO / "tools" / "round" / "gradle.sh"), key, ":core:search-bench:bench",
               "--args=" + " ".join(["gauge", "run"] + [shlex.quote(p) for p in paths])]
        return subprocess.run(cmd, cwd=REPO, env={**os.environ, "BL_SLOT_WAIT": os.environ.get("BL_SLOT_WAIT", "3600")}
                              ).returncode
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]*", app):
        raise SystemExit("gauge: --app is 'current' or the label of a kept copy (letters, digits, '.', '_', '-')")
    folder = APPS / app
    if not (folder / "classpath.txt").is_file():
        raise SystemExit(f"gauge: no kept copy of the app labelled {app} (its classpath.txt is missing)")
    java = Path((folder / "java-home.txt").read_text(encoding="utf-8").strip()) / "bin" / "java"
    jvm = (folder / "jvm-args.txt").read_text(encoding="utf-8").split()
    cp = [x.strip() for x in (folder / "classpath.txt").read_text(encoding="utf-8").splitlines() if x.strip()]
    cmd = [str(java), *jvm, "-cp", ":".join(cp), MAIN_CLASS, "gauge", "run", *paths]
    return subprocess.run(cmd, cwd=folder).returncode


def local_xy(lat0, lon0, lat, lon):
    return (lon - lon0) * math.cos(math.radians(lat0)) * M_PER_DEG, (lat - lat0) * M_PER_DEG


def measure_pins(truths, addresses, res) -> int:
    """Set E: for each outline, the address file's point of its number and street nearest to it, and how far that
    point lies from the outline (0 inside), measured by shapely in metres."""
    shapely = need_module("shapely")
    with closing(ro(addresses)) as con, open(res, "w", encoding="utf-8", newline="\n") as f:
        for t in truths:
            lat0, lon0 = t["lat"], t["lon"]
            poly = shapely.Polygon([local_xy(lat0, lon0, y, x) for x, y in t["outline"]])
            best = None
            for la, lo in con.execute("SELECT a.lat_e6, a.lon_e6 FROM addresses a JOIN streets s ON s.id = a.street_id "
                                      "WHERE s.street_key = ? AND a.hn = ?", (t["street_key"], house_number(t["number"])[0])):
                d = poly.distance(shapely.Point(local_xy(lat0, lon0, la / 1e6, lo / 1e6)))
                best = d if best is None or d < best else best
            if best is not None and best > PIN_SEARCH_M:
                best = None
            f.write(json.dumps({"id": t["id"], "pin_m": None if best is None else round(best, 2)}) + "\n")
    return 0


def cmd_run(a) -> int:
    out = under_data(a.out)
    cases = Path(a.cases).resolve()
    m = re.fullmatch(r"cases-([A-H])\.jsonl", cases.name)
    if not m or not cases.is_file():
        raise SystemExit("gauge: --cases is a cases-<set>.jsonl file the draw wrote")
    s = m.group(1)
    truth = cases.with_name(f"truth-{s}.jsonl")
    meta = json.loads(cases.with_name(f"draw-{s}.json").read_text(encoding="utf-8"))
    pack = Pack(a.pack)
    res = out / f"out-{s}.jsonl"
    rc = measure_pins(read_jsonl(truth), pack.addresses, res) if s == "E" else run_app(a.app, a.key, pack, cases, res)
    note_run(out, s, {"app": a.app, "pack": str(pack.folder), "pack_version": pack.version, "cases": str(cases),
                      "truth": str(truth), "seed": meta["seed"], "seed_how": meta["seed_how"], "rc": rc})
    print(f"gauge run {s}: app {a.app}, pack {pack.version}, exit code {rc}")
    return rc


# ------------------------------------------------------------------------------------------------ reading a run
def note_of(row) -> str | None:
    """The screen's note of a row: how precise the typed number is (none for a row that is not an address)."""
    if row.get("accuracy") is None:
        return None
    if row.get("state_mismatch"):
        return "Other state"
    if row.get("locality_match") is False:
        return "Other town"
    return {"point": EXACT, "interpolated": ESTIMATED}.get(row["accuracy"], STREET_ONLY)


def has_number(row, forms) -> bool:
    t = (row.get("title") or "").lower()
    return row.get("accuracy") is not None and any(t.startswith(f + " ") for f in forms)


def classify(t, o) -> dict:
    """The outcome of one search from the first row as the screen orders it: exact first, estimate first, or neither
    (street only, the typed number at another place, another row, an empty list)."""
    rows = o.get("rows") or []
    forms = number_forms(t.get("number"))
    rec = {"ms": o.get("ms"), "none_in": bool(o.get("none_in")), "rank": None, "found": False, "d": None}

    def right(r):
        note, d = note_of(r), dist_m(t["lat"], t["lon"], r["lat"], r["lon"])
        return has_number(r, forms) and (note == EXACT and d <= EXACT_M or note == ESTIMATED and d <= ESTIMATE_M)
    rec["rank"] = next((i for i, r in enumerate(rows, 1) if right(r)), None)
    if not rows:
        return {**rec, "outcome": "neither", "why": "empty"}
    first = rows[0]
    note, d = note_of(first), dist_m(t["lat"], t["lon"], first["lat"], first["lon"])
    rec["d"] = d
    numbered = has_number(first, forms)
    if note in (EXACT, ESTIMATED) and numbered:
        rec["found"] = True
        if d <= (EXACT_M if note == EXACT else ESTIMATE_M):
            return {**rec, "outcome": "exact" if note == EXACT else "estimate", "why": None}
        return {**rec, "outcome": "neither", "why": "number_elsewhere"}
    if note == STREET_ONLY:
        return {**rec, "outcome": "neither", "why": "street_only"}
    return {**rec, "outcome": "neither", "why": "other_row"}


def first_row_key(o):
    rows = o.get("rows") or []
    return (rows[0].get("kind"), rows[0].get("title"), rows[0].get("subtitle")) if rows else None


def _parity_ok(par, n) -> bool:
    return not (par == "O" and n % 2 == 0 or par == "E" and n % 2 == 1)


def _estimate(geom, side, a, b, n, off):
    lon, lat = interpolate(geom, 0.5 if a == b else (n - a) / (b - a), side, off)
    return lat, lon


def causes_of(addresses, truths) -> list:
    """Why a search did not put the house first, by asking the address file directly with the builder's own street
    key: the file holds the number near the truth under the typed key (a point within EXACT_M, or a range whose
    estimate lies within ESTIMATE_M): "search rule", or "beyond the window" when no town was typed and the house
    lies more than WINDOW_KM from the phone; only under another key: "spelling"; nowhere near: "no data"."""
    if not truths:
        return []
    off = json.loads(LOOKUP_CONFIG.read_text(encoding="utf-8"))["interpolation_offset_m"]
    cause, pending = {}, []
    with closing(ro(addresses)) as con:
        edge = lambda eid: decode_line(con.execute("SELECT geom FROM edges WHERE id = ?", (eid,)).fetchone()[0])  # noqa: E731
        for t in truths:
            hnn, hni = house_number(t.get("number") or "")
            if hnn is None or not t.get("street_key"):
                cause[t["id"]] = "no data"
                continue
            held = any(dist_m(t["lat"], t["lon"], la / 1e6, lo / 1e6) <= EXACT_M for la, lo in con.execute(
                "SELECT a.lat_e6, a.lon_e6 FROM addresses a JOIN streets s ON s.id = a.street_id "
                "WHERE s.street_key = ? AND a.hn = ?", (t["street_key"], hnn)))
            if not held:
                for eid, side, a, b, par in con.execute(
                        "SELECT r.edge_id, r.side, r.hn_from, r.hn_to, r.parity FROM ranges r JOIN streets s "
                        "ON s.id = r.street_id WHERE s.street_key = ? AND r.hn_lo <= ? AND r.hn_hi >= ?",
                        (t["street_key"], hni, hni)):
                    if _parity_ok(par, hni) and dist_m(t["lat"], t["lon"], *_estimate(edge(eid), side, a, b, hni, off)) <= ESTIMATE_M:
                        held = True
                        break
            if held:
                far = (not t.get("town_typed") and t.get("phone_lat") is not None
                       and dist_m(t["lat"], t["lon"], t["phone_lat"], t["phone_lon"]) > WINDOW_KM * 1000)
                cause[t["id"]] = "beyond the window" if far else "search rule"
            else:
                pending.append((t, hnn, hni))
        for tid in _held_under_another_key(con, pending, off):
            cause[tid] = "spelling"
    for t, _, _ in pending:
        cause.setdefault(t["id"], "no data")
    return [{"id": t["id"], "cause": cause[t["id"]]} for t in truths]


def _held_under_another_key(con, pending, off) -> set:
    """The ids of pending cases whose number the file holds near the truth under any key (one pass over the points
    with those numbers, one over the edges near the houses, one over their ranges)."""
    found = set()
    if not pending:
        return found
    pts = collections.defaultdict(list)
    hns = sorted({hnn for _, hnn, _ in pending})
    for hn, la, lo in con.execute("SELECT hn, lat_e6, lon_e6 FROM addresses WHERE hn IN (SELECT value FROM json_each(?))",
                                  (json.dumps(hns),)):
        pts[hn].append((la / 1e6, lo / 1e6))
    for t, hnn, _ in pending:
        if any(dist_m(t["lat"], t["lon"], la, lo) <= EXACT_M for la, lo in pts[hnn]):
            found.add(t["id"])
    rest = [p for p in pending if p[0]["id"] not in found]
    if not rest:
        return found
    near = collections.defaultdict(list)  # grid cell -> indexes into rest whose house lies near that cell
    for k, (t, _, _) in enumerate(rest):
        for c in _cells(t["lat"] - 0.004, t["lat"] + 0.004, t["lon"] - 0.006, t["lon"] + 0.006):
            near[c].append(k)
    edge_cases, blobs = {}, {}
    for eid, blob in con.execute("SELECT id, geom FROM edges"):
        v = struct.unpack("<%di" % (len(blob) // 4), blob)
        lons, lats = v[0::2], v[1::2]
        ks = set()
        for c in _cells(min(lats) / 1e6, max(lats) / 1e6, min(lons) / 1e6, max(lons) / 1e6):
            ks.update(near.get(c, ()))
        if ks:
            edge_cases[eid], blobs[eid] = ks, blob
    if not edge_cases:
        return found
    for eid, side, a, b, lo, hi, par in con.execute(
            "SELECT edge_id, side, hn_from, hn_to, hn_lo, hn_hi, parity FROM ranges "
            "WHERE edge_id IN (SELECT value FROM json_each(?))", (json.dumps(sorted(edge_cases)),)):
        for k in edge_cases[eid]:
            t, _, hni = rest[k]
            if t["id"] in found or not (lo <= hni <= hi) or not _parity_ok(par, hni):
                continue
            if dist_m(t["lat"], t["lon"], *_estimate(decode_line(blobs[eid]), side, a, b, hni, off)) <= ESTIMATE_M:
                found.add(t["id"])
    return found


def _cells(lat0, lat1, lon0, lon1):
    for i in range(math.floor(lat0 / CELL), math.floor(lat1 / CELL) + 1):
        for j in range(math.floor(lon0 / CELL), math.floor(lon1 / CELL) + 1):
            yield i, j


def county_kinds(addresses) -> dict:
    """County FIPS -> 'county_grade' when the file holds more than COUNTY_GRADE points from sources other than
    OpenStreetMap there; every other county is 'osm_only'."""
    with closing(ro(addresses)) as con:
        rows = con.execute("SELECT l.county_fips, count(*) FROM addresses a JOIN streets s ON s.id = a.street_id "
                           "JOIN localities l ON l.id = s.locality_id WHERE a.source != 'osm' GROUP BY l.county_fips")
        return {cf: "county_grade" for cf, n in rows if n > COUNTY_GRADE}


def second_line_wrong(t, row) -> bool:
    """The row's second line names a township or borough that the house is not in."""
    town = (row.get("subtitle") or "").split(",")[0].strip()
    m = _MUNI_WORD.search(town)
    return bool(m) and town[:m.start()].strip().lower() != (t.get("muni") or "").strip().lower()


def summary(rs) -> dict:
    n = len(rs)
    c = collections.Counter(r["outcome"] for r in rs)
    why = collections.Counter(r["why"] for r in rs if r["outcome"] == "neither")
    est = sorted(r["d"] for r in rs if r["outcome"] == "estimate")
    ms = sorted(r["ms"] for r in rs if r["ms"] is not None)
    ranks = collections.Counter(r["rank"] for r in rs)
    return {"n": n, "exact": share(c["exact"], n), "estimate": share(c["estimate"], n), "neither": share(c["neither"], n),
            "neither_split": {k: why[k] for k in NEITHER},
            "number_found": share(sum(1 for r in rs if r["found"]), n),
            "first_right_number_row": {**{str(k): ranks[k] for k in sorted(k for k in ranks if k)}, "none": ranks[None]},
            "estimate_m": {"n": len(est), "median": pick(est, 0.5), "p90": pick(est, 0.9),
                           "over_100m": share(sum(1 for d in est if d > 100), len(est))},
            "none_in_shown": sum(1 for r in rs if r["none_in"]),
            "ms": {"median": pick(ms, 0.5), "p95": pick(ms, 0.95)},
            "causes": dict(sorted(collections.Counter(r["cause"] for r in rs if r["outcome"] == "neither").items()))}


def groups(rs, key) -> dict:
    g = collections.defaultdict(list)
    for r in rs:
        g[key(r)].append(r)
    return dict(sorted(g.items(), key=lambda kv: str(kv[0])))


def report_set(s, truths, outs, addresses) -> dict:
    recs, missing = [], 0
    for t in truths:
        if t["id"] not in outs:
            missing += 1
            continue
        recs.append({**classify(t, outs[t["id"]]), "t": t, "o": outs[t["id"]]})
    cause = {c["id"]: c["cause"] for c in causes_of(addresses, [r["t"] for r in recs if r["outcome"] == "neither"])}
    kinds = county_kinds(addresses)
    for r in recs:
        r["cause"] = cause.get(r["t"]["id"])
    forms = {}
    for form, rs in groups(recs, lambda r: r["t"]["form"]).items():
        f = {"all": summary(rs),
             "by_placement": {p: (summary(x) if p == "structure" else
                                  {"n": len(x), "number_found": share(sum(1 for r in x if r["found"]), len(x))})
                              for p, x in groups(rs, lambda r: r["t"]["placement"]).items()},
             "by_county_kind": {k: summary(x) for k, x in
                                groups(rs, lambda r: kinds.get(r["t"]["county"], "osm_only")).items()},
             "by_county": {c: {"n": len(x), "exact": share(sum(1 for r in x if r["outcome"] == "exact"), len(x)),
                               "estimate": share(sum(1 for r in x if r["outcome"] == "estimate"), len(x)),
                               "neither": share(sum(1 for r in x if r["outcome"] == "neither"), len(x))}
                           for c, x in groups(rs, lambda r: r["t"]["county"]).items()
                           if c is not None and len(x) >= MIN_COUNTY}}
        if s == "F":
            checked = [r for r in rs if r["outcome"] in ("exact", "estimate") and r["t"].get("muni")]
            f["second_line"] = {"checked": len(checked), "names_a_municipality_the_house_is_not_in":
                                share(sum(1 for r in checked if second_line_wrong(r["t"], r["o"]["rows"][0])), len(checked))}
        forms[form] = f
    return {"cases": len(recs), "without_answer": missing, "forms": forms}


def report_pins(truths, outs) -> dict:
    ds = [outs[t["id"]].get("pin_m") for t in truths if t["id"] in outs]
    held = sorted(d for d in ds if d is not None)
    within = sum(1 for d in held if d <= PIN_M)
    return {"cases": len(ds), "without_answer": len(truths) - len(ds), "forms": {"outline": {"all": {
        "n": len(ds), "held": len(held), "inside": share(sum(1 for d in held if d == 0), len(held)),
        "within_10m": share(within, len(held)), "pin_m": {"median": pick(held, 0.5), "p90": pick(held, 0.9)},
        "causes": {"pin": len(held) - within, "no data": len(ds) - len(held)}}}}}


def report_h(truths, outs) -> dict:
    forms = {}
    for form, ts in groups([t for t in truths if t["id"] in outs], lambda t: t["form"]).items():
        k = sum(1 for t in ts if (outs[t["id"]].get("rows") or [{}])[0].get("accuracy") is not None)
        forms[form] = {"all": {"n": len(ts), "address_row_first": share(k, len(ts))}}
    return {"cases": sum(f["all"]["n"] for f in forms.values()), "without_answer": len(truths) - sum(
        f["all"]["n"] for f in forms.values()), "forms": forms}


def load_run(run: Path) -> dict:
    p = run / "run.json"
    if not p.is_file():
        raise SystemExit("gauge: that folder holds no run.json (run the gauge's run step first)")
    return json.loads(p.read_text(encoding="utf-8"))


def outs_of(run: Path, s: str) -> dict:
    return {o["id"]: o for o in read_jsonl(run / f"out-{s}.jsonl")}


def cmd_report(a) -> int:
    run = under_data(a.run, make=False)
    info = load_run(run)
    result = {"made_utc": now_utc(), "sets": {}}
    for s in sorted(info["sets"]):
        si = info["sets"][s]
        truths, outs = read_jsonl(si["truth"]), outs_of(run, s)
        addresses = Path(si["pack"]) / "addresses.sqlite"
        body = (report_pins(truths, outs) if s == "E" else report_h(truths, outs) if s == "H"
                else report_set(s, truths, outs, addresses))
        drawn = Path(si["cases"]).with_name(f"draw-{s}.json")  # the draw's counts: rows left out and why
        counts = json.loads(drawn.read_text(encoding="utf-8")).get("counts", {}) if drawn.is_file() else {}
        result["sets"][s] = {"app": si["app"], "pack_version": si["pack_version"], "seed": si["seed"],
                             "seed_how": si["seed_how"], "draw_counts": counts, **body}
    (run / "RESULT.json").write_text(json.dumps(result, indent=1), encoding="utf-8")
    print_report(result)
    return 0


def _pct(x) -> str:
    return "-" if x is None or x.get("pct") is None else f"{x['pct']:.1f} %"


def print_report(result) -> None:
    for s, r in result["sets"].items():
        print(f"set {s}: app {r['app']}, pack {r['pack_version']}, seed {r['seed']} ({r['seed_how']}), "
              f"{r['cases']} cases, {r['without_answer']} without an answer")
        for form, f in r["forms"].items():
            x = f["all"]
            if s == "E":
                print(f"  {form:<12} n {x['n']:>5}  held {x['held']}  within 10 m {_pct(x['within_10m'])}  "
                      f"inside {_pct(x['inside'])}  causes {x['causes']}")
            elif s == "H":
                print(f"  {form:<12} n {x['n']:>5}  an address row first {_pct(x['address_row_first'])}")
            else:
                sp = x["neither_split"]
                print(f"  {form:<12} n {x['n']:>5}  exact {_pct(x['exact'])}  estimate {_pct(x['estimate'])}  "
                      f"neither {_pct(x['neither'])} (street only {sp['street_only']}, elsewhere {sp['number_elsewhere']}, "
                      f"other row {sp['other_row']}, empty {sp['empty']})  causes {x['causes']}")
                st = f["by_placement"].get("structure")
                if st:
                    print(f"  {'':<12} structure truth n {st['n']}: exact {_pct(st['exact'])}  "
                          f"estimate {_pct(st['estimate'])}  neither {_pct(st['neither'])}")
                if "second_line" in f:
                    print(f"  {'':<12} second line names another municipality: "
                          f"{_pct(f['second_line']['names_a_municipality_the_house_is_not_in'])} "
                          f"of {f['second_line']['checked']}")


# ------------------------------------------------------------------------------------------------ comparing two runs
def compare(run_a, run_b) -> dict:
    run_a, run_b = Path(run_a), Path(run_b)
    ia, ib = load_run(run_a), load_run(run_b)
    res = {}
    for s in sorted(set(ia["sets"]) & set(ib["sets"])):
        oa, ob = outs_of(run_a, s), outs_of(run_b, s)
        ids = sorted(set(oa) & set(ob))
        if s == "H":
            res[s] = {"n": len(ids), "first_row_changed": sum(1 for i in ids if first_row_key(oa[i]) != first_row_key(ob[i]))}
            continue
        c = collections.Counter()
        truths = {t["id"]: t for t in read_jsonl(ia["sets"][s]["truth"])}
        for i in ids:
            if s == "E":
                ga = oa[i].get("pin_m") is not None and oa[i]["pin_m"] <= PIN_M
                gb = ob[i].get("pin_m") is not None and ob[i]["pin_m"] <= PIN_M
                changed = oa[i].get("pin_m") != ob[i].get("pin_m")
            else:
                ga = classify(truths[i], oa[i])["outcome"] != "neither"
                gb = classify(truths[i], ob[i])["outcome"] != "neither"
                changed = first_row_key(oa[i]) != first_row_key(ob[i])
            c["good_to_bad" if ga and not gb else "bad_to_good" if gb and not ga
              else "wrong_to_wrong" if not ga and not gb and changed else "same"] += 1
        res[s] = {"n": len(ids), **{k: c[k] for k in ("good_to_bad", "bad_to_good", "wrong_to_wrong", "same")}}
    return res


def cmd_compare(a) -> int:
    out = under_data(a.out) if a.out else None
    res = compare(a.run_a, a.run_b)
    for s, r in res.items():
        print(f"set {s}: " + ", ".join(f"{k.replace('_', ' ')} {v}" for k, v in r.items()))
    if out:
        (out / "COMPARE.json").write_text(json.dumps({"made_utc": now_utc(), "sets": res}, indent=1), encoding="utf-8")
    return 0


# ------------------------------------------------------------------------------------------------ command line
def main(argv=None) -> int:
    ap = argparse.ArgumentParser(prog="gauge.py", description="The address gauge (docs/address-gauge.md).")
    sub = ap.add_subparsers(dest="cmd", required=True)
    d = sub.add_parser("draw", help="draw one set of cases and their truth")
    d.add_argument("--set", required=True, choices=list(SETS))
    d.add_argument("--seed", default=str(FIXED_SEED), help=f"a number (the trend's is {FIXED_SEED}) or 'fresh'")
    d.add_argument("--pack", required=True, help="the pack folder: search.sqlite and addresses.sqlite")
    d.add_argument("--county-points", help="set A: the county address points (SQLite, table pts)")
    d.add_argument("--zip-towns", help="set A: the postal town of each ZIP (CSV zip, postal_city, county, county_fips3, lat, lon)")
    d.add_argument("--phone-points", help="sets A and B: where the phone stands in each county (JSON by county FIPS)")
    d.add_argument("--schools", help="set B: the public school list named in tools/gauge/sources.json")
    d.add_argument("--osm", help="set E: the OpenStreetMap file of the pack's day")
    d.add_argument("--cousub", help="set F: the state's county subdivisions (TIGER shapefile, zipped)")
    d.add_argument("--out", required=True, help="a folder under data/")
    r = sub.add_parser("run", help="run one cases file through the app's search code")
    r.add_argument("--app", required=True, help="'current' (this tree, through Gradle) or the label of a kept copy")
    r.add_argument("--key", default="s", help="the build key for --app current")
    r.add_argument("--pack", required=True)
    r.add_argument("--cases", required=True)
    r.add_argument("--out", required=True, help="the run folder, under data/")
    p = sub.add_parser("report", help="RESULT.json and a table for a run folder")
    p.add_argument("--run", required=True)
    c = sub.add_parser("compare", help="two runs of the same cases, paired")
    c.add_argument("run_a")
    c.add_argument("run_b")
    c.add_argument("--out", help="a folder under data/ for COMPARE.json")
    a = ap.parse_args(argv)
    return {"draw": cmd_draw, "run": cmd_run, "report": cmd_report, "compare": cmd_compare}[a.cmd](a)


if __name__ == "__main__":
    sys.exit(main())
