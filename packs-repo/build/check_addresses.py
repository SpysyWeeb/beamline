"""The weekly check of a pack's house-number part: counts only.

    python3 build/check_addresses.py --state ST --addresses-db FILE --osm-metrics FILE --schools FILE --seed N
                                     --out FILE
    python3 build/check_addresses.py --fetch-schools PATH

The check (standard library and the address builder's own lookup, packbuilder/addresses/addrlib):
  pins     of the osm step's own check of its outline centres (its metrics' "pin_check": n, inside,
           within_10m), the share within 10 m of the outline. Metrics without it, or no metrics file:
           "pins: not measured".
  schools  up to 500 public schools whose address names the state, drawn by the seed from the school list
           (build/config.json "address_check"), each address as the list writes it asked of the address file
           with the builder's lookup by name, and its first answer judged against the list's position: an
           exact point within 150 m, an estimate within 250 m, the number at another place (an exact point
           or an estimate farther away), the street only, nothing; and the estimates' median distance.
           "number found": the number in an exact point or an estimate, wherever it lies. The draw is the
           one of the app repository's address gauge for its set B (the schools in NCESSCH order, those with
           a leading house number, a sample seeded with "B" and the seed): one seed draws the same schools.
           A school list that is missing or cannot be read: this part is skipped and says so.
It prints and writes counts, shares and distances only: never an address, a name or a position. Exit 0
whatever it finds: what decides is weekly.py's (config "address_check").

--fetch-schools PATH: the school list from its public address (config "address_check" "school_list"), kept
at PATH only when its SHA-256 is the pinned one; otherwise no file is kept, the reason is printed, exit 1.
"""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import re
import statistics
import sys
import urllib.request
import zipfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
CONFIG_FILE = HERE / "config.json"
UA = {"User-Agent": "beamline-packs-build"}   # the weekly build's own (weekly.py), as its other downloads
DRAW = 500
EXACT_M, ESTIMATE_M = 150.0, 250.0
FIELDS = ("NCESSCH", "LEAID", "NAME", "OPSTFIPS", "STREET", "CITY", "STATE", "ZIP", "STFIP", "CNTY", "NMCNTY",
          "LOCALE", "LAT", "LON", "CBSA", "NMCBSA", "CBSATYPE", "CSA", "NMCSA", "CD", "SLDL", "SLDU", "SCHOOLYEAR")
LEADING_NUMBER = re.compile(r"^(\d+[A-Za-z]?(?:-\d+[A-Za-z]?)?)\s+(\S.*)$")
COUNTS = ("exact", "estimate", "elsewhere", "street_only", "nothing")


def addrlib():
    """The address builder's lookup: packbuilder/ lies beside build/ in the packs repository and one folder
    further up where this file is kept under packs-repo/."""
    for root in (HERE.parent, HERE.parent.parent):
        folder = root / "packbuilder" / "addresses"
        if (folder / "addrlib" / "lookup.py").is_file():
            if str(folder) not in sys.path:
                sys.path.insert(0, str(folder))
            from addrlib import geo, lookup, normalize
            return geo, lookup, normalize
    raise FileNotFoundError("packbuilder/addresses/addrlib not found")


# ------------------------------------------------------------------ pins
def pins(metrics: Path) -> dict:
    """The pins' counts from the osm step's metrics, or why they were not measured."""
    try:
        m = json.loads(Path(metrics).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return {"measured": False, "why": "no osm metrics that can be read"}
    pc, keys = m.get("pin_check") if isinstance(m, dict) else None, ("n", "inside", "within_10m")
    if not (isinstance(pc, dict) and all(type(pc.get(k)) is int for k in keys) and pc["n"] > 0):
        return {"measured": False, "why": "the osm step's metrics have no pin_check"}
    return {"measured": True, "n": pc["n"], "inside": pc["inside"], "within_10m": pc["within_10m"],
            "share_within_10m": round(pc["within_10m"] / pc["n"], 4)}


# ------------------------------------------------------------------ schools
def read_schools(path: Path, state: str) -> list[dict]:
    """The list's schools whose address names the state, in NCESSCH order. Raises when it cannot be read."""
    with zipfile.ZipFile(path) as z:
        name = next((n for n in z.namelist() if n.upper().endswith(".TXT")), None)
        if name is None:
            raise ValueError("no .TXT list in the archive")
        text = z.read(name).decode("utf-8")
    rows = []
    for line in text.splitlines():
        f = line.split("|")
        if len(f) == len(FIELDS):
            r = dict(zip(FIELDS, (x.strip() for x in f)))
            if r["STATE"].upper() == state.upper():
                rows.append(r)
    return sorted(rows, key=lambda r: r["NCESSCH"])


def draw(rows: list[dict], seed: int, house_number) -> tuple[list[dict], int]:
    """(the drawn schools, how many had a leading house number)."""
    usable = [r for r in rows if (m := LEADING_NUMBER.match(r["STREET"])) and house_number(m.group(1))[0]]
    picked = random.Random(f"B{seed}").sample(range(len(usable)), min(DRAW, len(usable)))
    return [usable[i] for i in sorted(picked)], len(usable)


def judge(answers: list[dict], lat: float, lon: float, haversine_m) -> tuple[str, float | None]:
    """The first answer against the list's position: (its count, the distance of a counted estimate)."""
    if not answers:
        return "nothing", None
    a = answers[0]
    if a["accuracy"] not in ("point", "interpolated"):
        return "street_only", None
    d = haversine_m(a["lon"], a["lat"], lon, lat)
    if a["accuracy"] == "point":
        return ("exact" if d <= EXACT_M else "elsewhere"), None
    return ("estimate", d) if d <= ESTIMATE_M else ("elsewhere", None)


def schools(path: Path, state: str, db: Path, seed: int) -> dict:
    if not Path(path).is_file():
        return {"skipped": True, "why": "the school list is missing"}
    geo, lookup, normalize = addrlib()
    try:
        rows = read_schools(path, state)
    except (OSError, ValueError, zipfile.BadZipFile) as e:
        return {"skipped": True, "why": f"the school list cannot be read ({type(e).__name__})"}
    drawn, listed = draw(rows, seed, normalize.house_number)
    if not drawn:
        return {"skipped": True, "why": "the school list has no school of the state with a house number"}
    idx = lookup.AddressIndex(db)
    counts, estimates = dict.fromkeys(COUNTS, 0), []
    try:
        for r in drawn:
            kind, d = judge(idx.geocode(f"{r['STREET']}, {r['CITY']}, {r['STATE']} {r['ZIP']}"), float(r["LAT"]),
                            float(r["LON"]), geo.haversine_m)
            counts[kind] += 1
            if d is not None:
                estimates.append(d)
    finally:
        idx.con.close()
    found = counts["exact"] + counts["estimate"] + counts["elsewhere"]
    return {"listed": listed, "drawn": len(drawn), **counts, "number_found": found,
            "share_number_found": round(found / len(drawn), 4),
            "estimate_median_m": round(statistics.median(estimates), 1) if estimates else None}


# ------------------------------------------------------------------ the school list's download
def fetch_schools(dest: Path) -> str | None:
    """The pinned school list into dest; None when kept, else why not (no file is left)."""
    src = json.loads(CONFIG_FILE.read_text(encoding="utf-8"))["address_check"]["school_list"]
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_name(dest.name + ".part")
    h = hashlib.sha256()
    try:
        with urllib.request.urlopen(urllib.request.Request(src["url"], headers=UA), timeout=300) as r, \
                open(part, "wb") as f:
            for chunk in iter(lambda: r.read(1 << 20), b""):
                h.update(chunk)
                f.write(chunk)
    except OSError as e:
        part.unlink(missing_ok=True)
        return f"the download failed ({type(e).__name__})"
    if h.hexdigest() != src["sha256"]:
        part.unlink()
        return "its SHA-256 is not the pinned one"
    part.replace(dest)
    return None


# ------------------------------------------------------------------ the command
def pct(x) -> str:
    return f"{100 * x:.1f} %"


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--fetch-schools", type=Path, metavar="PATH", help="fetch the pinned school list into PATH")
    ap.add_argument("--state", help="postal code, as PA")
    ap.add_argument("--addresses-db", type=Path, help="the pack's house-number file")
    ap.add_argument("--osm-metrics", type=Path, help="the osm step's metrics (metrics/osm.json)")
    ap.add_argument("--schools", type=Path, help="the school list (config address_check school_list)")
    ap.add_argument("--seed", type=int)
    ap.add_argument("--out", type=Path)
    a = ap.parse_args(argv)
    if a.fetch_schools:
        why = fetch_schools(a.fetch_schools)
        print(f"school list: {'kept' if why is None else 'not kept: ' + why}", flush=True)
        return 0 if why is None else 1
    missing = [k for k in ("state", "addresses_db", "osm_metrics", "schools", "seed", "out") if getattr(a, k) is None]
    if missing:
        ap.error("needs " + ", ".join("--" + k.replace("_", "-") for k in missing))
    p = pins(a.osm_metrics)
    print("pins: " + (f"{p['n']} checked, {p['inside']} inside, {p['within_10m']} within 10 m "
                      f"({pct(p['share_within_10m'])})" if p["measured"] else f"not measured ({p['why']})"), flush=True)
    s = schools(a.schools, a.state, a.addresses_db, a.seed)
    if s.get("skipped"):
        print(f"schools: skipped ({s['why']})", flush=True)
    else:
        median = "none" if s["estimate_median_m"] is None else f"{s['estimate_median_m']} m"
        print(f"schools: {s['drawn']} drawn of {s['listed']}: exact {s['exact']}, estimate {s['estimate']}, "
              f"number elsewhere {s['elsewhere']}, street only {s['street_only']}, nothing {s['nothing']}; number "
              f"found {s['number_found']} ({pct(s['share_number_found'])}); estimates' median distance {median}",
              flush=True)
    report = {"format": "beamline-address-check/1", "state": str(a.state).upper(), "seed": a.seed, "pins": p,
              "schools": s}
    a.out.parent.mkdir(parents=True, exist_ok=True)
    a.out.write_text(json.dumps(report, indent=1) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
