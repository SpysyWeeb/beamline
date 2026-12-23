#!/usr/bin/env python3
"""The routes gauge: plans a list of trips with the project's Python planner on real road data and counts how often
the names on the route sheet's cards are true. docs/route-gauge.md says how to run it and what each letter means.

    <routing Python> -B tools/gauge/route_gauge.py names --device DIR --trips FILE [--options a,b] --out DIR
    <routing Python> -B tools/gauge/route_gauge.py compare RUN_A RUN_B

names    plans every trip of the file and writes RESULT.json (the counts) and cards.json (each trip's cards as
         numbers, in the order of the file: what compare reads) into a folder under data/.
compare  the same trips in two runs, paired: what changed.

Privacy: a list of trips may hold private places. What the gauge prints and stores are counts, shares, times and
lengths: no name, no id of a trip or place, no position; and it writes only under the repository's git-ignored
data/ folder.

It needs the routing Python (3.12 with the pinned engine package) and a device folder written by
packbuilder/routing/packs.py.
"""
from __future__ import annotations

import argparse
import functools
import hashlib
import json
import math
import sys
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "packbuilder" / "routing"))
import route_lib as R  # noqa: E402
from gauge import now_utc, pick, under_data  # noqa: E402  (the address gauge's; standard library only)

FORMAT = "beamline-route-gauge/1"
CLASSES = ("town", "middle", "long")
# Kinds of place the app plans to as a point of interest (it may end in the place's own lot).
POI_KINDS = ("capitol", "city_hall", "courthouse", "library", "airport_terminal", "park_office")
FASTEST, SIMPLER = "Fastest", "Simpler"   # the cards' names (presets.json labels)
REAL_TURNS = {10, 11, 12, 13, 14, 15, 26}  # engine types: right, sharp right, U-turns, sharp left, left, roundabout
CARD_KEYS = ("names", "time_s", "minutes", "instructions", "turns", "length_m", "points")
LETTERS = ("A", "B", "C", "D", "E_instruction", "E_turn")


# ------------------------------------------------------------------------------------------------ one trip
@functools.cache
def presets() -> dict:
    return R.load_preset_file()


def shown_minutes(s: float) -> int:
    """The whole minutes the app shows for a duration: the rounding of shownMinutes (android/feature/drive,
    Presentation.kt: the cards' "+N min") and of UnitTable.duration (android/core/units: the cards' time).
    A change of either is mirrored here."""
    return 0 if math.isnan(s) or s < 0 else math.floor(s / 60.0 + 0.5)


def card(resp: dict) -> dict:
    trip = resp["trip"]
    t = trip["summary"]["time"]
    return {
        "time_s": t,
        "minutes": shown_minutes(t),
        "instructions": R.instruction_count(resp),
        "turns": sum(1 for leg in trip["legs"] for m in leg["maneuvers"] if m["type"] in REAL_TURNS),
        "length_m": trip["summary"]["length"] * 1000.0,
        "points": sum(len(R.decode_polyline6(leg["shape"])) for leg in trip["legs"]),
    }


def same_route(a: dict, b: dict) -> bool:
    """Two cards' routes are the same route (Kotlin: SessionCore.sameRoute and RoutePlanner.sameRoute)."""
    return abs(a["length_m"] - b["length_m"]) < 1.0 and abs(a["time_s"] - b["time_s"]) < 0.5 and a["points"] == b["points"]


def cards(actor, locations: list[dict], option_ids) -> list[dict]:
    """The cards the route sheet shows (route_lib.run_sheet; Kotlin: RoutePlanner.planSheet): Fastest and Simpler, or
    one card with both names. "_ends": where the plan ends."""
    sheet = R.run_sheet(actor, locations, option_ids)
    if "error" in sheet:
        return []
    named_routes = [([FASTEST, SIMPLER], "fastest")] if sheet["one_card"] else [([FASTEST], "fastest"), ([SIMPLER], "simpler")]
    return [{"names": names, **card(sheet[k]), "_ends": sheet["_ends"]} for names, k in named_routes]


def behind_quickest_s(actor, fastest: dict, option_ids) -> tuple[float, float]:
    """How much longer the Fastest card's route takes than the quickest route of the set it was allowed to be, and
    than the quickest one left out for an avoided road (each 0 when none is quicker). The set: the members of Simpler's
    pool with the same options and ends and, where the planner asks them too (no route, or the quickest over a
    fallback_when limit), those of its fallback pool. Allowed: of each avoided road no more than a card may use beside
    the route the plain Fastest request gives (the planner's route_lib.sheet_bound)."""
    pf, ends = presets(), fastest["_ends"]
    pool = R.compose("simpler", option_ids, pf)
    members = R.pool_members(actor, ends, pool, pool["candidates"])
    quickest = min(members, key=lambda m: m["trip"]["summary"]["time"], default=None)
    if quickest is None or any(R.flagged_km(quickest, k.split("_km_over")[0]) > km for k, km in pool.get("fallback_when", {}).items()):
        members += R.pool_members(actor, ends, pool, pool.get("fallback_candidates", []))
    plain = R.run_preset_plain(actor, ends, R.compose("fastest", option_ids, pf))
    bounds = {flag: R.sheet_bound(pf, km, R.flagged_km(plain, flag)) for flag, km in R.sheet_limits(pf, pool).items()}

    def behind(routes: list[dict]) -> float:
        first = min((card(m) for m in routes), key=lambda c: c["time_s"], default=fastest)
        return 0.0 if same_route(first, fastest) else max(0.0, fastest["time_s"] - first["time_s"])
    allowed = [all(R.flagged_km(m, flag) <= km for flag, km in bounds.items()) for m in members]
    return behind([m for m, ok in zip(members, allowed) if ok]), behind([m for m, ok in zip(members, allowed) if not ok])


def named(row: dict, name: str) -> dict | None:
    return next((c for c in row["cards"] if name in c["names"]), None)


def read_trip(actor, locations: list[dict], option_ids) -> dict:
    """One trip's row: its cards, how far Fastest is behind the quickest route it was allowed to be and behind the
    quickest one left out for an avoided road (None without a Fastest card), and the time the planning of the cards took."""
    presets()
    t0 = time.perf_counter()
    cs = cards(actor, locations, option_ids)
    row = {"plan_ms": (time.perf_counter() - t0) * 1000.0, "cards": cs}
    fastest = named(row, FASTEST)
    row["behind_s"], row["left_out_s"] = behind_quickest_s(actor, fastest, option_ids) if fastest else (None, None)
    row["cards"] = [{k: c[k] for k in CARD_KEYS} for c in cs]
    return row


# ------------------------------------------------------------------------------------------------ the counts
def letters(row: dict) -> dict:
    """Each letter for one trip: True, False, or None where it does not apply (A and B need a card named Fastest,
    the others a Fastest card and a Simpler card)."""
    f, s = named(row, FASTEST), named(row, SIMPLER)
    out = dict.fromkeys(LETTERS)
    if f is not None:
        out["A"] = any(f["minutes"] > c["minutes"] for c in row["cards"])
        out["B"] = row["behind_s"] > 0
    if f is not None and s is not None and f is not s:
        out["C"] = s["instructions"] >= f["instructions"]
        out["D"] = s["turns"] > f["turns"]
        out["E_instruction"] = f["instructions"] - s["instructions"] == 1
        out["E_turn"] = f["turns"] - s["turns"] == 1
    return out


def share(count: int, n: int) -> dict:
    return {"count": count, "n": n, "pct": round(100.0 * count / n, 1) if n else None}


def summary(rows: list[dict]) -> dict:
    planned = [r for r in rows if r["cards"]]
    found = [letters(r) for r in planned]
    out = {"planned": len(planned), "failed": len(rows) - len(planned),
           "one_card": share(sum(len(r["cards"]) == 1 for r in planned), len(planned)),
           "two_cards": share(sum(len(r["cards"]) == 2 for r in planned), len(planned))}
    for k in LETTERS:
        out[k] = share(sum(x[k] is True for x in found), sum(x[k] is not None for x in found))
    behind = sorted(r["behind_s"] for r in planned if r["behind_s"] is not None)
    ms = sorted(r["plan_ms"] for r in planned)
    out["behind_quickest_s"] = {"middle": pick(behind, 0.5), "middle_where_b": pick([b for b in behind if b > 0], 0.5),
                                "largest": pick(behind, 1.0)}
    left_out = sorted(r["left_out_s"] for r in planned if r["left_out_s"] is not None)
    out["left_out"] = {"minute": share(sum(s >= 60 for s in left_out), len(left_out)),
                       "five_minutes": share(sum(s >= 300 for s in left_out), len(left_out)), "largest_s": pick(left_out, 1.0)}
    out["plan_ms"] = {"middle": pick(ms, 0.5), "worst_tenth": pick(ms, 0.9)}
    return out


def by_class(rows: list[dict], count) -> dict:
    """[count] of all rows and of each class that has rows."""
    groups = {"all": rows, **{c: [r for r in rows if r["class"] == c] for c in CLASSES}}
    return {k: count(v) for k, v in groups.items() if v or k == "all"}


# ------------------------------------------------------------------------------------------------ names
def engine(device: Path):
    """(the engine on a device folder's roads, the roads' build id)."""
    cfg = json.loads((device / "valhalla.json").read_text(encoding="utf-8"))
    cfg["mjolnir"]["tile_extract"] = str((device / cfg["mjolnir"]["tile_extract"]).resolve())
    builds = {json.loads(p.read_text(encoding="utf-8"))["graph_build"] for p in (device / "packs").glob("*.json")}
    return R.actor(cfg), " ".join(sorted(builds))


def load_trips(path: Path) -> list[tuple[str, list[dict]]]:
    """[(class, [origin, destination])] of a trips file; a destination of a public kind is a point of interest."""
    d = json.loads(path.read_text(encoding="utf-8"))
    out = []
    for n, t in enumerate(d["trips"], 1):
        a, b = d["places"].get(t["from"]), d["places"].get(t["to"])
        if t["class"] not in CLASSES or a is None or b is None:
            raise SystemExit(f"route gauge: trip {n} of the trips file has an unknown class or place")
        out.append((t["class"], [R.loc(a), R.loc(b, **({R.POI_KEY: True} if b["kind"] in POI_KINDS else {}))]))
    return out


def cmd_names(a) -> int:
    out = under_data(a.out)
    option_ids = [o for o in a.options.split(",") if o]
    if unknown := set(option_ids) - {o["id"] for o in presets()["options"]}:
        raise SystemExit(f"route gauge: no such option: {', '.join(sorted(unknown))}")
    trips = load_trips(Path(a.trips))
    actor, roads = engine(Path(a.device))
    rows = []
    for n, (cls, locations) in enumerate(trips, 1):
        rows.append({"class": cls, **read_trip(actor, locations, option_ids)})
        if n % 25 == 0 or n == len(trips):
            print(f"{n} of {len(trips)} trips", flush=True)
    head = {"format": FORMAT, "written": now_utc(), "options": option_ids, "roads": roads}
    result = {**head, "classes": by_class(rows, summary)}
    (out / "RESULT.json").write_text(json.dumps(result, indent=1) + "\n", encoding="utf-8")
    digest = hashlib.sha256(json.dumps(trips).encode()).hexdigest()
    (out / "cards.json").write_text(json.dumps({**head, "trips": digest, "rows": rows}) + "\n", encoding="utf-8")
    print_result(result)
    return 0


def print_result(result: dict) -> None:
    for cls, s in result["classes"].items():
        print(f"\n{cls}: {s['planned']} trips planned, {s['failed']} failed")
        for k in ("one_card", "two_cards", *LETTERS):
            x = s[k]
            print(f"  {k:<14}{x['count']:>5} of {x['n']:<5}" + (f"{x['pct']:5.1f} %" if x["n"] else ""))
        b, p = s["behind_quickest_s"], s["plan_ms"]
        print(f"  Fastest behind the quickest: middle {b['middle']} s, middle where B {b['middle_where_b']} s, largest {b['largest']} s")
        x = s["left_out"]
        print(f"  a quicker route left out for an avoided road: by 1 min or more {x['minute']['count']} of {x['minute']['n']}, "
              f"by 5 min or more {x['five_minutes']['count']}, largest {x['largest_s']} s")
        print(f"  planning a trip: middle {p['middle']} ms, worst tenth {p['worst_tenth']} ms")


# ------------------------------------------------------------------------------------------------ compare
def changes(pairs: list[tuple[dict, dict]]) -> dict:
    out = {"trips": len(pairs)}
    found = [(letters(a), letters(b)) for a, b in pairs]
    for k in LETTERS:
        out[k] = {"came": sum(y[k] is True and x[k] is not True for x, y in found),
                  "went": sum(x[k] is True and y[k] is not True for x, y in found)}
    out["cards_changed"] = sum(len(a["cards"]) != len(b["cards"]) for a, b in pairs)
    fastest = [(named(a, FASTEST), named(b, FASTEST)) for a, b in pairs]
    out["fastest_changed"] = sum((x is None) != (y is None) or (x is not None and not same_route(x, y)) for x, y in fastest)
    return out


def compare(run_a, run_b) -> dict:
    a, b = (json.loads((Path(r) / "cards.json").read_text(encoding="utf-8")) for r in (run_a, run_b))
    if a["trips"] != b["trips"]:
        raise SystemExit("route gauge: the two runs did not plan the same trips")
    pairs = [{"class": x["class"], "pair": (x, y)} for x, y in zip(a["rows"], b["rows"], strict=True)]
    return by_class(pairs, lambda rows: changes([r["pair"] for r in rows]))


def cmd_compare(a) -> int:
    for cls, c in compare(a.run_a, a.run_b).items():
        print(f"\n{cls}: {c['trips']} trips in both runs")
        for k in LETTERS:
            print(f"  {k:<14}{c[k]['came']:>5} came {c[k]['went']:>5} went")
        print(f"  number of cards changed: {c['cards_changed']}; Fastest's route changed: {c['fastest_changed']}")
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Counts how often the names on the route sheet's cards are true.")
    sub = ap.add_subparsers(dest="cmd", required=True)
    n = sub.add_parser("names", help="plan a list of trips and count")
    n.add_argument("--device", required=True, help="a device folder written by packbuilder/routing/packs.py")
    n.add_argument("--trips", required=True, help="a list of trips (tools/gauge/public_trips.json)")
    n.add_argument("--options", default="", help="route options for every trip, by their ids, comma-separated")
    n.add_argument("--out", required=True, help="the run folder, under data/")
    n.set_defaults(run=cmd_names)
    c = sub.add_parser("compare", help="the same trips in two runs")
    c.add_argument("run_a")
    c.add_argument("run_b")
    c.set_defaults(run=cmd_compare)
    a = ap.parse_args(argv)
    return a.run(a)


if __name__ == "__main__":
    sys.exit(main())
