#!/usr/bin/env python3
"""Make the state table, packbuilder/states/states.json, from the Census county and state files.

    python3 packbuilder/states/make_states.py --county-zip cb_2025_us_county_500k.zip \\
        --state-zip tl_2026_us_state.zip [--relations-from FILE] [--check]

One entry per state and the District of Columbia (STATEFP 01 to 56; the territories are left out),
keyed by the USPS code in lower case:
  usps, fips, name  the state file's STUSPS, STATEFP and NAME (the county file must agree: STUSPS,
                    STATE_NAME)
  slug              the name in lower case with spaces as hyphens (Geofabrik's folder and file name)
  iso               "US-" + usps
  osm_relation      the id of the state's admin_level 4 relation, copied from the relations file by iso
                    (default relations.json beside this file; a state without one is an error)
  counties          the sorted three-digit COUNTYFP codes of the state's records in the county file
  counties_unorganized
                    the sorted codes of those that have no county government and boundary of their own:
                    every Census Area (LSAD 05; only Alaska has them), and the single county equivalent
                    of a state that has exactly one (the District of Columbia, which is its own county
                    equivalent); [] for every other state
  bbox              [west, south, east, north] of the state's outline in the state file, rounded
                    outward to 0.01; the parts of an outline that lie wholly east of 0 degrees are left
                    out when the outline also has parts west of 0 (only Alaska: its islands beyond the
                    180th meridian, stored with longitudes 172 to 180)
  mid_lat           (south + north) / 2 of the rounded bbox, rounded half up to a whole degree
                    (Pennsylvania: (39.71 + 42.52) / 2 = 41.115 gives 41)
The .dbf of both zips is read with a small dBase reader, the .shp of the state zip with a small
shapefile reader (polygon records only). The output has sorted keys, indent 1 and a final newline:
the same inputs give the same bytes. --check writes nothing and exits 1 when the committed file
differs from a fresh run. Standard library only.
"""
from __future__ import annotations

import argparse
import hashlib
import io
import json
import math
import struct
import sys
import zipfile
from decimal import ROUND_CEILING, ROUND_FLOOR, Decimal
from pathlib import Path

HERE = Path(__file__).resolve().parent
OUT = HERE / "states.json"
RELATIONS = HERE / "relations.json"
FORMAT = "beamline-states/1"
LAST_STATEFP = 56   # 01 to 56: the 50 states and DC; 60 and above are the territories
POLYGON = 5         # shapefile shape type; 0 is a null shape
CENSUS_AREA = "05"  # the county file's LSAD of a Census Area, a statistical county equivalent


def zip_member(z: zipfile.ZipFile, suffix: str) -> bytes:
    names = [n for n in z.namelist() if n.lower().endswith(suffix)]
    if len(names) != 1:
        raise SystemExit(f"expected one {suffix} file in the zip, found {len(names)}")
    return z.read(names[0])


def read_dbf(data: bytes) -> list[dict[str, str] | None]:
    """The records of a dBase III table as {field: stripped text}, in file order. A record marked
    deleted is None, so that record i still pairs with shape i of the .shp."""
    count, header_len, record_len = struct.unpack_from("<IHH", data, 4)
    fields, off = [], 32
    while data[off] != 0x0D:
        fields.append((data[off:off + 11].split(b"\0", 1)[0].decode("ascii"), data[off + 16]))
        off += 32
    if 1 + sum(n for _, n in fields) != record_len or header_len + count * record_len > len(data):
        raise SystemExit("the .dbf is damaged (its sizes do not add up)")
    out: list[dict[str, str] | None] = []
    for i in range(count):
        rec = data[header_len + i * record_len:header_len + (i + 1) * record_len]
        if rec[:1] == b"*":
            out.append(None)
            continue
        row, pos = {}, 1
        for name, length in fields:
            row[name] = rec[pos:pos + length].decode("utf-8").strip()
            pos += length
        out.append(row)
    return out


def read_shp(data: bytes) -> list[list[tuple[tuple[float, ...], tuple[float, ...]]]]:
    """The records of a polygon shapefile (.shp), in file order: per record its parts (rings), each as
    (longitudes, latitudes). A null record has no parts."""
    code, = struct.unpack_from(">i", data, 0)
    words, = struct.unpack_from(">i", data, 24)
    shape_type, = struct.unpack_from("<i", data, 32)
    if code != 9994 or shape_type != POLYGON or 2 * words != len(data):
        raise SystemExit(f"not a whole polygon shapefile (code {code}, shape type {shape_type})")
    records, off = [], 100
    while off < len(data):
        number, content_words = struct.unpack_from(">ii", data, off)
        body = off + 8
        kind, = struct.unpack_from("<i", data, body)
        parts = []
        if kind == POLYGON:
            n_parts, n_points = struct.unpack_from("<ii", data, body + 36)
            starts = struct.unpack_from(f"<{n_parts}i", data, body + 44)
            xy = struct.unpack_from(f"<{2 * n_points}d", data, body + 44 + 4 * n_parts)
            for k, s in enumerate(starts):
                e = starts[k + 1] if k + 1 < n_parts else n_points
                parts.append((xy[2 * s:2 * e:2], xy[2 * s + 1:2 * e:2]))
        elif kind != 0:
            raise SystemExit(f"shape record {number}: shape type {kind}, expected a polygon")
        records.append(parts)
        off = body + 2 * content_words
    return records


def outline_box(parts) -> tuple[list[float], int]:
    """([west, south, east, north] of an outline's parts, the number of parts left out). A part wholly
    east of 0 degrees (every longitude above 0) is left out when another part reaches west of 0: the
    box of a state that crosses the 180th meridian then stays on its western side instead of going
    round the world."""
    west = any(min(xs) < 0 for xs, _ in parts)
    kept = [(xs, ys) for xs, ys in parts if not (west and min(xs) > 0)]
    box = [min(min(xs) for xs, _ in kept), min(min(ys) for _, ys in kept),
           max(max(xs) for xs, _ in kept), max(max(ys) for _, ys in kept)]
    return box, len(parts) - len(kept)


def round_out(box: list[float]) -> list[float]:
    """A box rounded outward to 0.01 degree: west and south down, east and north up. Each value is
    rounded as the decimal it prints as (repr: -74.6, not the binary -74.599999...), so a value on the
    0.01 grid stays as it is; zero comes out as 0.0, never -0.0."""
    def to(v: float, how: str) -> float:
        return float(Decimal(repr(v)).quantize(Decimal("0.01"), rounding=how)) + 0.0
    w, s, e, n = box
    return [to(w, ROUND_FLOOR), to(s, ROUND_FLOOR), to(e, ROUND_CEILING), to(n, ROUND_CEILING)]


def mid_lat(bbox: list[float]) -> int:
    """(south + north) / 2 of the rounded bbox, rounded half up to a whole degree."""
    return math.floor((bbox[1] + bbox[3]) / 2 + 0.5)


def slug(name: str) -> str:
    return name.lower().replace(" ", "-")


def build(county_zip: Path, state_zip: Path, relations_file: Path) -> tuple[dict, dict[str, int]]:
    """(the table, {key: parts left out of the bbox} for the states that had any)."""
    relations = json.loads(relations_file.read_text(encoding="utf-8"))
    county_bytes, state_bytes = county_zip.read_bytes(), state_zip.read_bytes()
    with zipfile.ZipFile(io.BytesIO(state_bytes)) as z:
        state_rows, shapes = read_dbf(zip_member(z, ".dbf")), read_shp(zip_member(z, ".shp"))
    with zipfile.ZipFile(io.BytesIO(county_bytes)) as z:
        county_rows = [r for r in read_dbf(zip_member(z, ".dbf")) if r is not None]
    if len(state_rows) != len(shapes):
        raise SystemExit(f"{state_zip.name}: {len(state_rows)} .dbf records but {len(shapes)} shapes")

    counties: dict[str, list[dict[str, str]]] = {}
    for r in county_rows:
        if int(r["STATEFP"]) <= LAST_STATEFP:
            counties.setdefault(r["STATEFP"], []).append(r)
    states, dropped = {}, {}
    for row, parts in zip(state_rows, shapes):
        if row is None or int(row["STATEFP"]) > LAST_STATEFP:
            continue
        fips, usps, name = row["STATEFP"], row["STUSPS"], row["NAME"]
        key, iso = usps.lower(), f"US-{usps}"
        if key in states:
            raise SystemExit(f"{state_zip.name}: {usps} twice")
        mine = counties.pop(fips, [])
        if not mine:
            raise SystemExit(f"{usps} (STATEFP {fips}): no county in {county_zip.name}")
        odd = [c for c in mine if (c["STUSPS"], c["STATE_NAME"]) != (usps, name)]
        if odd:
            raise SystemExit(f"{usps}: {county_zip.name} names STATEFP {fips} {odd[0]['STUSPS']}, {odd[0]['STATE_NAME']!r}")
        codes = sorted(c["COUNTYFP"] for c in mine)
        if len(set(codes)) != len(codes):
            raise SystemExit(f"{usps}: a COUNTYFP twice in {county_zip.name}")
        unorganized = list(codes) if len(codes) == 1 else sorted(c["COUNTYFP"] for c in mine if c["LSAD"] == CENSUS_AREA)
        if iso not in relations["relations"]:
            raise SystemExit(f"{usps}: no relation for {iso} in {relations_file.name}")
        if not parts:
            raise SystemExit(f"{usps}: no outline in {state_zip.name}")
        box, left_out = outline_box(parts)
        bbox = round_out(box)
        if left_out:
            dropped[key] = left_out
        states[key] = {"usps": usps, "fips": fips, "name": name, "slug": slug(name), "iso": iso,
                       "osm_relation": relations["relations"][iso], "counties": codes,
                       "counties_unorganized": unorganized,
                       "bbox": bbox, "mid_lat": mid_lat(bbox)}
    if counties:
        raise SystemExit(f"{county_zip.name}: counties of STATEFP {', '.join(sorted(counties))}, "
                         f"which {state_zip.name} does not have")
    table = {
        "format": FORMAT,
        "source": {"counties": county_zip.name, "counties_sha256": hashlib.sha256(county_bytes).hexdigest(),
                   "states": state_zip.name, "states_sha256": hashlib.sha256(state_bytes).hexdigest(),
                   "relations": f"OpenStreetMap, read {relations['read']}"},
        "states": dict(sorted(states.items())),
    }
    return table, dropped


def render(table: dict) -> bytes:
    return (json.dumps(table, indent=1, sort_keys=True, ensure_ascii=False) + "\n").encode("utf-8")


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--county-zip", type=Path, required=True, help="cb_2025_us_county_500k.zip")
    ap.add_argument("--state-zip", type=Path, required=True, help="tl_2026_us_state.zip")
    ap.add_argument("--relations-from", type=Path, default=RELATIONS,
                    help="JSON with 'read' (the day) and 'relations' (ISO code -> relation id); default relations.json")
    ap.add_argument("--check", action="store_true", help="write nothing; exit 1 when states.json differs")
    a = ap.parse_args(argv)
    table, dropped = build(a.county_zip, a.state_zip, a.relations_from)
    data = render(table)
    n_states = len(table["states"])
    n_counties = sum(len(s["counties"]) for s in table["states"].values())
    if a.check:
        if OUT.is_file() and OUT.read_bytes() == data:
            print(f"states.json is up to date: {n_states} states, {n_counties} counties")
            return 0
        print("states.json differs from a fresh run: run make_states.py without --check and commit the result")
        return 1
    OUT.write_bytes(data)
    print(f"wrote states.json: {n_states} states, {n_counties} counties; parts wholly east of 0 left out: "
          + (", ".join(f"{k} {n}" for k, n in sorted(dropped.items())) or "none"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
