#!/usr/bin/env python3
"""The ends gauge: where a trip to a typed address ends, for the row tapped in the list and for the same place saved.
docs/route-gauge.md ("The ends gauge") says how to run it and what each count means.

    <builder Python> -B tools/gauge/ends_gauge.py streets --osm EXTRACT --truth FILE --out DIR
    <routing Python> -B tools/gauge/ends_gauge.py run --device DIR --truth FILE --rows FILE [--osm FILE] --seed N --out DIR
    <routing Python> -B tools/gauge/ends_gauge.py report --run DIR
    <routing Python> -B tools/gauge/ends_gauge.py compare RUN_A RUN_B

streets  the map's named streets around the drawn addresses, from an OpenStreetMap extract: streets.json, what run
         takes as --osm. It reads the extract with pyosmium, which the address builder's Python has and the routing
         Python has not; every other step needs the routing Python (3.12 with the pinned engine package).
run      draws nothing itself: it takes the address gauge's files (the draw's truth-<set>.jsonl, and out-<set>.jsonl
         with run.json beside it), plans to every address whose first row is the right house, and keeps where each
         plan ends as ends.jsonl.
report   RESULT.json in the run folder, and a table.
compare  the same addresses in two runs, paired: what changed.

Privacy: the addresses are homes. Everything is written only under the repository's git-ignored data/ folder.
ends.jsonl and streets.json hold positions and street names and stay there; what is printed, and what run.json and
RESULT.json hold, are counts, shares, times and distances: no address, no position, no street, no case id.
"""
from __future__ import annotations

import argparse
import collections
import contextlib
import json
import math
import random
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO / "packbuilder" / "routing"))
import gauge as A  # noqa: E402  (the address gauge; standard library only)
try:
    import route_lib as R
    from route_gauge import engine, share
except ModuleNotFoundError as e:
    if e.name != "valhalla":
        raise
    R = None   # the address builder's Python has no engine: only the streets step runs there

FORMAT = "beamline-ends-gauge/1"
FORMS = ("tapped", "saved")
# The kinds of a first row that is a house, as the reports name them: a row of the address file, and a street of the
# search file with the number put before its name.
KINDS = {"address": "address_row", "street": "street_row"}
SAME_M = 5.0        # two ends within this of each other are one end
FAR_M = 50.0        # an end farther than this from the place's point is counted
ON_STREET_M = 15.0  # an end within this of a street's line is on it
DIVIDED_M = 60.0    # a divided road is one whose two lines both pass within this of the address
NEAR_M = 600.0      # streets kept around a drawn address: the planner's 300 m, and up to 250 m from there to the row's point
ARRIVED = {5: "right", 6: "left"}   # the engine's arrival types that say a side

# The columns read from the address gauge's files.
TRUTH_KEYS = ("id", "number", "street_key", "lat", "lon")
OUT_KEYS = ("id", "rows")
ROW_KEYS = ("title", "subtitle", "kind", "accuracy", "locality_match", "state_mismatch", "lat", "lon")
RUN_KEYS = ("app", "pack", "pack_version", "seed")


# ------------------------------------------------------------------------------------------------ the two places
# A Python copy of StopTies (android/nav/session, StopTies.kt), tested on the same cases as the original:
# android/routing/testdata/stop_ties_cases.json. Kotlin's \d, \s and [A-Za-z] are ASCII, so re.ASCII.
_COORDINATES = re.compile(r"-?\d{1,3}\.\d+, -?\d{1,3}\.\d+", re.ASCII)
_ADDRESS = re.compile(r"\d+[A-Za-z]?(?:-\d+[A-Za-z]?)?\s+(\S.*)", re.ASCII)   # and a letter after the rest's first sign
_NEAR_LINE = re.compile(r"Near \S.*", re.ASCII)
_STREET_AND_PLACE_TYPES = {
    "motorway", "motorway_link", "trunk", "trunk_link", "primary", "primary_link", "secondary", "secondary_link",
    "tertiary", "tertiary_link", "unclassified", "residential", "living_street", "service", "pedestrian", "track",
    "busway", "road",
    "city", "town", "village", "hamlet", "borough", "township", "county", "locality", "neighbourhood", "quarter",
    "suburb", "island", "zip", "state", "country", "place",
}


def number_street(text: str) -> str | None:
    """The street of "number street" (StopTies.ADDRESS), or None."""
    m = _ADDRESS.fullmatch(text.strip())
    return m[1].strip() if m and any(ch.isalpha() for ch in m[1][1:]) else None


def stop_tie(place: dict) -> dict:
    """What StopTies says of a place {"name", "subtitle", "category", "source"}: "street" (the street its address names),
    "map_point" and "poi" (a point of interest)."""
    name, sub, category, source = (place[k] for k in ("name", "subtitle", "category", "source"))
    line = (sub or "").strip()
    pin = source == "MAP_PIN" or bool(_COORDINATES.fullmatch(line)) or (
        source != "MAP_POI" and category is None and bool(_NEAR_LINE.fullmatch(line)))
    if pin:
        return {"street": None, "map_point": True, "poi": False}
    kind = (category or "").strip()
    poi = source == "MAP_POI" or (kind != "" and kind != "address" and kind not in _STREET_AND_PLACE_TYPES)
    parts = ([name] if category == "address" else []) + (sub or "").split(",")
    return {"street": next((s for s in map(number_street, parts) if s), None), "map_point": False, "poi": poi}


def tapped(row: dict) -> dict:
    """The place a tapped row becomes: SearchController.rowsOf (android/feature/search), Place(title, point, SEARCH,
    subtitle or null, categoryId). The gauge's rows give a row's kind, not its category. For a house it is known all
    the same: a row of the address file has the category "address" (SearchService.toResult, android/core/search), a
    street's row the street's road class (SearchEngine, categoryId = the entry's type), and every road class is tied
    alike, so "residential" stands for all of them."""
    return {"name": row["title"], "subtitle": row["subtitle"] or None, "source": "SEARCH", "lat": row["lat"], "lon": row["lon"],
            "category": "address" if row["kind"] == "address" else "residential"}


def saved(row: dict) -> dict:
    """The same place saved as Home and handed back. SearchController.savePick saves the tapped place; SavedStore.save and
    copyOf (android/core/search) name it "Home" and keep its point to six decimals (SavedPlacesFile.round6), its name
    as placeName, its second line and its category; SavedPlace.description and toPlace (android/core/api, Saved.kt)
    give name "Home", subtitle "placeName, second line", source SAVED. A place saved under any name but its own is the
    same but for that name; under its own name (what the save dialog proposes, SavedController.openSave) the
    description leaves the placeName out, and the place carries the tapped row's own words."""
    p = tapped(row)
    return {**p, "name": "Home", "subtitle": ", ".join(x for x in (p["name"], p["subtitle"]) if x), "source": "SAVED",
            "lat": round(p["lat"] * 1e6) / 1e6, "lon": round(p["lon"] * 1e6) / 1e6}


def location(place: dict) -> dict:
    """The planner's stop for a place (SessionCore.placeStop, android/nav/session). No door: a house has none."""
    tie = stop_tie(place)
    out = R.loc(place)
    if tie["street"]:
        out[R.STREET_KEY] = tie["street"]
    if tie["map_point"]:
        out[R.TIE_KEY] = "none"
    if tie["poi"]:
        out[R.POI_KEY] = True
    return out


# ------------------------------------------------------------------------------------------------ the map's streets
HIGHWAYS = {"motorway", "trunk", "primary", "secondary", "tertiary", "unclassified", "residential", "living_street",
            "service", "road", "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link"}
NAME_KEYS = ("name", "alt_name", "official_name", "loc_name", "short_name", "ref")


def way_of(tags, line: list) -> dict | None:
    """A road of the map with its names (its own name first) and its line in the direction of travel; None for a way
    that is no road or has no name."""
    names = [p.strip() for k in NAME_KEYS for p in (tags.get(k) or "").split(";") if p.strip()]
    if tags.get("highway") not in HIGHWAYS or not names or len(line) < 2:
        return None
    oneway = tags.get("oneway")
    return {"names": names, "oneway": oneway in ("yes", "true", "1", "-1", "reverse"),
            "line": line[::-1] if oneway in ("-1", "reverse") else line}


def nearest(line: list, lat: float, lon: float) -> tuple[float, bool]:
    """(metres from the point to the line, whether the point lies on the left of the line's direction there)."""
    pts = [A.local_xy(lat, lon, la, lo) for la, lo in line]
    best = (math.inf, False)
    for (x1, y1), (x2, y2) in zip(pts, pts[1:]):
        dx, dy = x2 - x1, y2 - y1
        length2 = dx * dx + dy * dy
        t = 0.0 if length2 == 0 else max(0.0, min(1.0, -(x1 * dx + y1 * dy) / length2))
        x, y = x1 + t * dx, y1 + t * dy
        if (d := math.hypot(x, y)) < best[0]:
            best = (d, dy * x - dx * y > 0)
    return best


def point_of(t: dict) -> list:
    return [t["lat"], t["lon"]]


def near_ways(ways, truths: list[dict]) -> dict:
    """{"ways": the ways within NEAR_M of a drawn address, "near": case id -> their places in that list, "house": case id ->
    the house's point, which tells one draw from another (every draw of a set uses the same case ids)}."""
    cell = A.CELL
    grid = collections.defaultdict(set)
    for t in truths:
        grid[math.floor(t["lat"] / cell), math.floor(t["lon"] / cell)].add((t["lat"], t["lon"]))
    kept, at = [], {p: [] for points in grid.values() for p in points}
    for w in ways:
        lats, lons = [p[0] for p in w["line"]], [p[1] for p in w["line"]]
        up = NEAR_M / A.M_PER_DEG
        side = up / math.cos(math.radians(max(abs(min(lats)), abs(max(lats)))))
        found = [p for c in A._cells(min(lats) - up, max(lats) + up, min(lons) - side, max(lons) + side)
                 for p in grid.get(c, ()) if nearest(w["line"], *p)[0] <= NEAR_M]
        for p in found:
            at[p].append(len(kept))
        if found:
            kept.append(w)
    return {"format": FORMAT, "ways": kept, "near": {t["id"]: at[t["lat"], t["lon"]] for t in truths},
            "house": {t["id"]: point_of(t) for t in truths}}


def cmd_streets(a) -> int:
    out = A.under_data(a.out)
    truths = load(a.truth, TRUTH_KEYS, "draw's truth file")
    osmium = A.need_module("osmium")
    ways = (osmium.FileProcessor(str(a.osm), osmium.osm.NODE | osmium.osm.WAY).with_locations()
            .with_filter(osmium.filter.EntityFilter(osmium.osm.WAY)).with_filter(osmium.filter.KeyFilter("highway")))
    named = (way_of(w.tags, [[n.lat, n.lon] for n in w.nodes if n.location.valid()]) for w in ways)
    got = near_ways((w for w in named if w), truths)
    (out / "streets.json").write_text(json.dumps(got, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"ends gauge streets: {len(got['ways'])} ways around {len(got['near'])} drawn addresses")
    return 0


def load_streets(path, truths: list[dict]) -> dict:
    """case id -> the ways around it, from the streets step's file."""
    try:
        d = json.loads(Path(path).read_text(encoding="utf-8"))
    except ValueError:
        d = {}
    if d.get("format") != FORMAT:
        raise SystemExit("ends gauge: --osm is not a file the streets step wrote")
    if any(d["house"].get(t["id"]) != point_of(t) for t in truths):
        raise SystemExit("ends gauge: --osm was made from another draw")
    return {t["id"]: [d["ways"][i] for i in d["near"][t["id"]]] for t in truths}


# ------------------------------------------------------------------------------------------------ the address gauge's files
def need_columns(item: dict, keys, what: str) -> None:
    for k in keys:
        if k not in item:
            raise SystemExit(f"ends gauge: the {what} has no column '{k}' (did the address gauge's format change?)")


def load(path, keys, what: str) -> list[dict]:
    items = A.read_jsonl(path)
    for it in items:
        need_columns(it, keys, what)
    return items


def load_rows(path: Path) -> tuple[dict, dict]:
    """(case id -> its rows, the entry of run.json that made them)."""
    outs = load(path, OUT_KEYS, "run's file of rows")
    for o in outs:
        for r in o["rows"][:1]:
            need_columns(r, ROW_KEYS, "first row of the run's file of rows")
    m = re.fullmatch(r"out-([A-H])\.jsonl", path.name)
    entry = A.load_run(path.parent)["sets"].get(m[1]) if m else None
    if entry is None:
        raise SystemExit("ends gauge: --rows is an out-<set>.jsonl file with the address gauge's run.json beside it")
    need_columns(entry, RUN_KEYS, "run.json beside the rows")
    return {o["id"]: o for o in outs}, {**{k: entry[k] for k in RUN_KEYS}, "set": m[1]}


def street_names(search) -> dict:
    """How many of the search file's street names read as "number street": such a street's own row, without a house
    number, names a street the way an address does."""
    with contextlib.closing(A.ro(search)) as con:
        names = [n for (n,) in con.execute("SELECT DISTINCT name FROM entry WHERE kind = 2")]
    return share(sum(number_street(n) is not None for n in names), len(names))


# ------------------------------------------------------------------------------------------------ one address
def origin(seed: int, t: dict) -> tuple[float, float]:
    """Where the trip to a drawn address begins: 2 to 10 km from the house, the same in every run with this seed."""
    rng = random.Random(f"{seed}|{t['id']}")
    return A.destination(t["lat"], t["lon"], rng.uniform(0.0, 360.0), rng.uniform(2.0, 10.0))


def street_keys(t: dict, title: str) -> dict:
    """The keys of the address's street: the planner's and the address builder's, of the right house's own row."""
    number = max((f for f in A.number_forms(t["number"]) if title.lower().startswith(f + " ")), key=len)
    street = title[len(number):].strip()
    return {"planner": planner_key(street), "builder": {t["street_key"], A.street_key(street)}}


def planner_key(name: str) -> str:
    return R.street_key(name, R.every_request()["address_street"]["words"])


def is_street(names, keys: dict) -> bool:
    """One of the names is the address's street by either key: "there but spelled otherwise" is there."""
    return any(planner_key(n) == keys["planner"] or A.street_key(n) in keys["builder"] for n in names)


def route_edges(actor, shape: list) -> list[dict]:
    """The roads of a leg from its start to its end, each with its names, class and use (asked as route_lib.tail_uses
    asks); empty when the engine cannot say. An instruction's own street names are no answer: they hold only the names
    all of its roads share, so a street that is also a numbered route can be missing there."""
    for match in ("edge_walk", "map_snap"):
        q = R.tail_request(shape, math.inf, match)
        q["filters"]["attributes"] = ["edge.names", "edge.use", "edge.road_class"]
        try:
            edges = json.loads(actor.trace_attributes(json.dumps(q))).get("edges")
        except (RuntimeError, ValueError):
            continue
        if edges:
            return edges
    return []


def side_extra_s(actor, resp: dict, preset: dict) -> float | None:
    """The seconds the arrival-side rule's kept route takes over the route without it; None when the rule asked nothing."""
    if resp.get("arrival_side") != "side":
        return 0.0 if resp.get("arrival_side") else None
    start, end = resp["_ends"]
    end = {k: v for k, v in end.items() if k not in ("preferred_side", "street_side_cutoff")}
    first = R.run_preset_plain(actor, [start, end], preset)
    return resp["trip"]["summary"]["time"] - first["trip"]["summary"]["time"]


def plan(actor, start: tuple, place: dict, preset: dict) -> dict:
    """One form's plan: the end, the ends the planner had to choose from, the last named road, the seconds, and what is
    counted of them; {"failed": True} without a route."""
    loc = location(place)
    resp = R.run_preset(actor, [{"lat": start[0], "lon": start[1]}, loc], preset)
    if "error" in resp:
        return {"failed": True}
    leg = resp["trip"]["legs"][-1]
    shape = R.decode_polyline6(leg["shape"])
    edges = route_edges(actor, shape)
    return {"end": shape[-1], "offered": [[e[R.END_KEY], e["lat"], e["lon"]] for e in R.stop_ends(actor, loc)],
            "last_road": next((e["names"] for e in reversed(edges) if e.get("names")), None),
            "seconds": resp["trip"]["summary"]["time"], "names_street": R.STREET_KEY in loc,
            "side": ARRIVED.get(leg["maneuvers"][-1]["type"]), "extra_s": side_extra_s(actor, resp, preset),
            "side_kept": resp.get("arrival_side") == "side", "last_edge": edges[-1] if edges else None}


def flags(form: dict, keys: dict, pin: tuple) -> dict:
    """The yes-or-no counts of one planned form (None: not known)."""
    edge, last = form["last_edge"], form["last_road"]
    return {"names_street": form["names_street"], "on_its_street": None if last is None else is_street(last, keys),
            "street_end_offered": any(kind == "street" for kind, _, _ in form["offered"]),
            "over_50_m": A.dist_m(*form["end"], *pin) > FAR_M,
            "freeway_end": None if edge is None else edge.get("road_class") == "motorway" and edge.get("use") == "road"}


def divided_lines(ways: list[dict], pin: tuple) -> list[dict]:
    """The one-way lines of the streets that are drawn as two one-way lines of one name with the place beside them: one
    line within DIVIDED_M has the house on its right, another has it on its left."""
    by_name = collections.defaultdict(list)
    for w in ways:
        if w["oneway"]:
            by_name[planner_key(w["names"][0])].append((nearest(w["line"], *pin), w))
    return [{"line": w["line"], "house_left": left} for found in by_name.values()
            if {left for (d, left), _ in found if d <= DIVIDED_M} == {True, False} for (_, left), w in found]


def on_map(rec: dict, ways: list[dict], keys: dict, pin: tuple) -> None:
    """Adds what the map's streets say of an address and of its forms' ends."""
    own = [w["line"] for w in ways if is_street(w["names"], keys)]
    lines = divided_lines(ways, pin)
    rec["street_m"] = min((nearest(x, *pin)[0] for x in own), default=None)
    for f in FORMS:
        if rec[f].get("failed"):
            continue
        end = rec[f]["end"]
        rec[f]["to_street_m"] = min((nearest(x, *end)[0] for x in own), default=None)
        if lines:
            d, left = min((nearest(w["line"], *end)[0], w["house_left"]) for w in lines)
            rec[f]["house_left"] = d <= ON_STREET_M and left


def read_address(actor, t: dict, row: dict, seed: int, ways: list[dict] | None, preset: dict) -> dict:
    start, keys, pin = origin(seed, t), street_keys(t, row["title"]), (row["lat"], row["lon"])
    rec = {"id": t["id"], "house": point_of(t), "kind": KINDS[row["kind"]], "estimate": A.note_of(row) == A.ESTIMATED}
    for f, form in zip(FORMS, (tapped, saved)):
        rec[f] = plan(actor, start, form(row), preset)
        if not rec[f].get("failed"):
            rec[f].update(to_pin_m=A.dist_m(*rec[f]["end"], *pin), flags=flags(rec[f], keys, pin))
    if ways is not None:
        on_map(rec, ways, keys, pin)
    return rec


def cmd_run(a) -> int:
    out = A.under_data(a.out)
    if out == Path(a.rows).resolve().parent:
        raise SystemExit("ends gauge: --out is the address gauge's run folder: its run.json would be written over")
    truths = load(a.truth, TRUTH_KEYS, "draw's truth file")
    rows, made = load_rows(Path(a.rows).resolve())
    ways = load_streets(a.osm, truths) if a.osm else None
    names = street_names(Path(made.pop("pack")) / "search.sqlite")
    asked = [t for t in truths if t["id"] in rows]
    right = [t for t in asked if A.classify(t, rows[t["id"]])["outcome"] != "neither"]
    actor, roads = engine(Path(a.device))
    preset = R.compose("fastest", (), R.load_preset_file())
    recs = []
    for n, t in enumerate(right, 1):
        recs.append(read_address(actor, t, rows[t["id"]]["rows"][0], a.seed, ways[t["id"]] if ways else None, preset))
        if n % 100 == 0 or n == len(right):
            print(f"{n} of {len(right)} addresses", flush=True)
    A.write_jsonl(out / "ends.jsonl", recs)
    info = {"format": FORMAT, "written": A.now_utc(), "app": made["app"], "pack_version": made["pack_version"],
            "set": made["set"], "draw_seed": made["seed"], "seed": a.seed, "roads": roads, "map": ways is not None,
            "addresses": {"drawn": len(truths), "without_answer": len(truths) - len(asked),
                          "other_first_row": len(asked) - len(right), "right_house": len(right)}, "street_names": names}
    (out / "run.json").write_text(json.dumps(info, indent=1) + "\n", encoding="utf-8")
    return 0


# ------------------------------------------------------------------------------------------------ the counts
def middle_and_worst(values) -> dict:
    xs = sorted(values)
    return {"n": len(xs), "middle": A.pick(xs, 0.5), "worst_tenth": A.pick(xs, 0.9), "largest": A.pick(xs, 1.0)}


def of(values) -> dict:
    """The share of True among the values that are known."""
    known = [v for v in values if v is not None]
    return share(sum(known), len(known))


def apart_m(rec: dict) -> float | None:
    return None if any(rec[f].get("failed") for f in FORMS) else A.dist_m(*rec["tapped"]["end"], *rec["saved"]["end"])


def form_summary(recs: list[dict], form: str, with_map: bool) -> dict:
    pairs = [(r, r[form]) for r in recs if not r[form].get("failed")]
    fs = [f for _, f in pairs]
    out = {"planned": len(fs), "failed": len(recs) - len(fs)}
    for k in ("names_street", "on_its_street", "street_end_offered", "over_50_m", "freeway_end"):
        out[k] = of(f["flags"][k] for f in fs)
    extra = [f["extra_s"] for f in fs if f["extra_s"] is not None]
    out["arrival_side"] = {"asked": len(extra), "side_kept": sum(f["side_kept"] for f in fs), "extra_s": middle_and_worst(extra),
                           "over_limit": sum(s > R.every_request()["arrival_side"]["max_extra_s"] for s in extra)}
    est = [f for r, f in pairs if r["estimate"]]
    out["estimates"] = {"n": len(est), "right": sum(f["side"] == "right" for f in est), "left": sum(f["side"] == "left" for f in est),
                        "no_side": sum(f["side"] is None for f in est), "end_to_estimate_m": middle_and_worst(f["to_pin_m"] for f in est)}
    if with_map:
        within = R.every_request()["address_street"]["within_m"]
        split = collections.Counter("matched" if f["flags"]["street_end_offered"] else "not_matched"
                                    if r["street_m"] is not None and r["street_m"] <= within else "no_such_street" for r, f in pairs)
        metres = [f["to_street_m"] for f in fs if f["to_street_m"] is not None]
        out["map"] = {"end_to_street_m": middle_and_worst(metres), "within_15_m": of(m <= ON_STREET_M for m in metres),
                      **{k: share(split[k], len(fs)) for k in ("no_such_street", "not_matched", "matched")},
                      "divided_house_on_left": of(f.get("house_left") for f in fs)}
    return out


def summary(recs: list[dict], with_map: bool) -> dict:
    apart = [d for d in map(apart_m, recs) if d is not None]
    return {"addresses": len(recs), "one_address": of(d <= SAME_M for d in apart), "largest_apart_m": A.pick(sorted(apart), 1.0),
            **{f: form_summary(recs, f, with_map) for f in FORMS}}


def by_kind(recs: list, kind_of, count) -> dict:
    """[count] of all, and of the addresses of each kind of first row."""
    return {"all": count(recs), **{k: count([r for r in recs if kind_of(r) == k]) for k in KINDS.values()}}


def load_ends(run) -> tuple[dict, list[dict]]:
    run = Path(run)
    if not (run / "ends.jsonl").is_file():
        raise SystemExit("ends gauge: that folder holds no run of the ends gauge")
    return json.loads((run / "run.json").read_text(encoding="utf-8")), A.read_jsonl(run / "ends.jsonl")


def cmd_report(a) -> int:
    run = A.under_data(a.run, make=False)
    info, recs = load_ends(run)
    result = {**info, "rows": by_kind(recs, lambda r: r["kind"], lambda rs: summary(rs, info["map"]))}
    (run / "RESULT.json").write_text(json.dumps(result, indent=1) + "\n", encoding="utf-8")
    print(f"app {info['app']}, pack {info['pack_version']}, set {info['set']}, seed {info['seed']}")
    print_counts({"addresses": info["addresses"], "street_names": info["street_names"], **result["rows"]})
    return 0


def print_counts(d: dict, indent: str = "") -> None:
    for k, v in d.items():
        if not isinstance(v, dict):
            print(f"{indent}{k:<24}{v}")
        elif "pct" in v:
            print(f"{indent}{k:<24}{v['count']:>6} of {v['n']:<6}" + (f"{v['pct']:5.1f} %" if v["n"] else ""))
        elif all(not isinstance(x, dict) for x in v.values()):
            print(f"{indent}{k:<24}" + ", ".join(f"{name} {x}" for name, x in v.items()))
        else:
            print(f"{indent}{k}")
            print_counts(v, indent + "  ")


# ------------------------------------------------------------------------------------------------ compare
def came_went(pairs) -> dict:
    pairs = list(pairs)
    return {"came": sum(y is True and x is not True for x, y in pairs), "went": sum(x is True and y is not True for x, y in pairs)}


def changes(pairs: list[tuple[dict, dict]]) -> dict:
    def one(rec):
        d = apart_m(rec)
        return None if d is None else d <= SAME_M
    out = {"addresses": len(pairs), "one_address": came_went((one(x), one(y)) for x, y in pairs)}
    for f in FORMS:
        both = [(x[f], y[f]) for x, y in pairs if not x[f].get("failed") and not y[f].get("failed")]
        out[f] = {"planned_in_both": len(both), "moved": sum(A.dist_m(*x["end"], *y["end"]) > SAME_M for x, y in both),
                  **{k: came_went((x["flags"][k], y["flags"][k]) for x, y in both)
                     for k in ("on_its_street", "street_end_offered", "over_50_m", "freeway_end")}}
    return out


def compare(run_a, run_b) -> dict:
    """What changed from the first run to the second for the addresses both planned, by the first run's kind of row."""
    (ia, a), (ib, b) = load_ends(run_a), load_ends(run_b)
    if ia["seed"] != ib["seed"]:
        raise SystemExit("ends gauge: the two runs have another seed: their trips begin elsewhere")
    second = {r["id"]: r for r in b}
    pairs = [(r, second[r["id"]]) for r in a if r["id"] in second]
    if any(x["house"] != y["house"] for x, y in pairs):
        raise SystemExit("ends gauge: the second run was made from another draw")
    return by_kind(pairs, lambda p: p[0]["kind"], changes)


def cmd_compare(a) -> int:
    print_counts(compare(a.run_a, a.run_b))
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Counts where trips to typed addresses end, tapped and saved.")
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("streets", help="keep the map's streets around the drawn addresses (the address builder's Python)")
    s.add_argument("--osm", required=True, help="the state's OpenStreetMap extract")
    s.add_argument("--truth", required=True, help="the address gauge's truth-<set>.jsonl")
    s.add_argument("--out", required=True, help="a folder under data/ for streets.json")
    s.set_defaults(step=cmd_streets)
    r = sub.add_parser("run", help="plan to every address whose first row is the right house")
    r.add_argument("--device", required=True, help="a device folder written by packbuilder/routing/packs.py")
    r.add_argument("--truth", required=True, help="the address gauge's truth-<set>.jsonl")
    r.add_argument("--rows", required=True, help="the address gauge's out-<set>.jsonl, run.json beside it")
    r.add_argument("--osm", help="the streets step's streets.json of the same draw")
    r.add_argument("--seed", required=True, type=int, help="places the trips' beginnings")
    r.add_argument("--out", required=True, help="the run folder, under data/")
    r.set_defaults(step=cmd_run)
    p = sub.add_parser("report", help="count a run")
    p.add_argument("--run", required=True, help="the run folder")
    p.set_defaults(step=cmd_report)
    c = sub.add_parser("compare", help="the same addresses in two runs")
    c.add_argument("run_a")
    c.add_argument("run_b")
    c.set_defaults(step=cmd_compare)
    a = ap.parse_args(argv)
    if R is None and a.cmd != "streets":
        raise SystemExit("ends gauge: this step needs the routing Python (it has the engine package)")
    return a.step(a)


if __name__ == "__main__":
    sys.exit(main())
