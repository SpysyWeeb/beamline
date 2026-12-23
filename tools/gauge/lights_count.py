#!/usr/bin/env python3
"""The count of lights: how many of the traffic lights on a route the engine marks, how many the app shows, and how both
compare with the map's own. docs/route-gauge.md ("The count of lights") says how to run it and what each count means.

    <builder Python> -B tools/gauge/lights_count.py map --osm EXTRACT [EXTRACT ...] --out DIR
    <routing Python> -B tools/gauge/lights_count.py run --device DIR --search-pack FILE [FILE ...] --osm FILE --trips FILE
                                                        [--class town] --out DIR

map  the traffic lights of OpenStreetMap extracts and the ways they are on: map_lights.json, what run takes as --osm. It
     reads the extracts with pyosmium, which the address builder's Python has and the routing Python has not.
run  plans each trip with Fastest, counts the lights of its route and writes RESULT.json. It needs the routing Python
     (3.12 with the pinned engine package), and the search files of the states whose extracts map read.

Privacy: a list of trips may hold private places. What run prints and stores are counts and shares: no name, no id of a
trip or place, no position. Both steps write only under the repository's git-ignored data/ folder.
"""
from __future__ import annotations

import argparse
import collections
import itertools
import json
import math
import sys
from pathlib import Path
from typing import NamedTuple

REPO = Path(__file__).resolve().parents[2]
import ends_gauge as E  # noqa: E402  (without the engine package only its parts for the map can be used)
sys.path.insert(0, str(REPO / "packbuilder" / "search"))
from signals import cell, is_signal  # noqa: E402  (standard library only)
A, R = E.A, E.R
if R is not None:
    from route_gauge import by_class, engine, load_trips, share

FORMAT = "beamline-lights-count/1"
ON_WAY_M = 5.0      # a light of the map is on the route within this of a piece of its own way that the route drives

# The numbers of RouteLights (android/nav/session, RouteLights.kt), under its names. A change there is mirrored here.
SAME_JUNCTION_M = 30.0
STRETCH_M = 150_000.0
STRETCH_POINTS = 12_000
NEAR_JUNCTION_M = 20.0
ON_LINE_M = 3.0
CELL_STEP_M = 30.0
CELL_MARGIN = (-0.0004, 0.0004)
PAST_CUT_M = 10.0
SAME_POINT_M = 0.2
DRIVEABLE = ("forward", "backward", "both")

# The kinds of a counted light, by what says it, and of a light of the map. A light of several marks has the first of its kinds.
COUNTED_KINDS = ("junction_mark", "road_mark", "pack")
MAP_KINDS = ("junction", "road")
CROSSING = "crossing"
WAYS = ("engine", "engine_junctions", "app")    # the three ways to count
OUTCOMES = ("counted", "outside", "no_route", "not_walked")


# ------------------------------------------------------------------------------------------------ the map's lights
def is_crossing_signal(tags) -> bool:
    """A signal of a pedestrian crossing that is not tagged as a traffic light."""
    return not is_signal(tags) and (tags.get("crossing") == "traffic_signals" or tags.get("crossing:signals") not in (None, "no"))


def add_extract(kept: dict, nodes, ways) -> None:
    """Adds the lights of one extract to [kept]: node id -> its point, whether it is a crossing's signal, and the ways
    through it, each with the number of roads that leave the node along it. [nodes]: (id, tags, lat, lon); [ways]:
    (id, highway, node ids)."""
    for i, tags, lat, lon in nodes:
        if is_signal(tags) or is_crossing_signal(tags):
            kept.setdefault(i, {"lat": lat, "lon": lon, "crossing": not is_signal(tags), "ways": {}})
    for way, highway, refs in ways:
        arms = collections.Counter()
        for n, ref in enumerate(refs):
            if ref in kept:
                arms[ref] += (n > 0) + (n < len(refs) - 1)
        for ref, n in arms.items():
            kept[ref]["ways"][way] = n if highway in E.HIGHWAYS else 0


def map_lights(kept: dict) -> list[dict]:
    """The lights that are on a way. "junction": three or more roads for cars leave from there; else "road" (a stop line
    before a junction, a light between junctions); "crossing": the signal of a pedestrian crossing."""
    return [{"lat": x["lat"], "lon": x["lon"], "ways": sorted(x["ways"]),
             "kind": CROSSING if x["crossing"] else "junction" if sum(x["ways"].values()) >= 3 else "road"}
            for x in kept.values() if x["ways"]]


def cmd_map(a) -> int:
    out = A.under_data(a.out)
    osmium = A.need_module("osmium")
    kept: dict = {}
    for f in a.osm:
        with_key = osmium.filter.KeyFilter
        nodes = osmium.FileProcessor(f, osmium.osm.NODE).with_filter(with_key("highway", "crossing", "crossing:signals"))
        ways = osmium.FileProcessor(f, osmium.osm.WAY).with_filter(with_key("highway"))
        add_extract(kept, ((n.id, n.tags, n.location.lat, n.location.lon) for n in nodes),
                    ((w.id, w.tags["highway"], [n.ref for n in w.nodes]) for w in ways))
    lights = map_lights(kept)
    d = {"format": FORMAT, "extracts": [Path(f).name for f in a.osm], "lights": lights}
    (out / "map_lights.json").write_text(json.dumps(d) + "\n", encoding="utf-8")
    print("lights count map: " + ", ".join(f"{k} {n}" for k, n in sorted(collections.Counter(x["kind"] for x in lights).items())))
    return 0


def load_map(path) -> dict:
    try:
        d = json.loads(Path(path).read_text(encoding="utf-8"))
    except ValueError:
        d = {}
    if d.get("format") != FORMAT:
        raise SystemExit("lights count: --osm is not a file the map step wrote")
    return d


def by_way(lights) -> dict:
    """way id -> the map's lights on it."""
    out = collections.defaultdict(list)
    for x in lights:
        for way in x["ways"]:
            out[way].append(x)
    return out


# ------------------------------------------------------------------------------------------------ the route and its walk
class Line:
    """A route's points (all legs), the metres along it of each, and each leg's last index (Kotlin: RouteGeometry)."""

    def __init__(self, legs: list[list]):
        self.shape = [p for leg in legs for p in leg]
        self.along = [0.0, *itertools.accumulate(R.haversine_m(a, b) for a, b in itertools.pairwise(self.shape))]
        self.leg_ends = [n - 1 for n in itertools.accumulate(map(len, legs))]


class EdgeEnd(NamedTuple):
    """One edge of a walk (Kotlin: RouteLights.EdgeEnd): the shape index (as the answer numbers it) where it ends, the
    engine's marks there on the junction ([node]) and on the road before it ([road]), whether another road can be driven
    there, whether it is plain road; its way in the map; and the point where it ends, when the answer has its shape."""
    index: int
    node: bool
    road: bool
    junction: bool
    plain: bool
    way: int | None
    point: tuple[float, float] | None = None


class Walked(NamedTuple):
    marks: dict         # shape index -> the kind of the engine's mark there
    junctions: list     # shape indexes of the junctions on plain road
    plain: list         # for each piece of the line, from point i to point i + 1: is it plain road
    pieces: dict        # way id -> the pieces of the line driven on it


def stretches(line: Line) -> list[tuple[int, int]]:
    """RouteLights.stretches: each leg alone, a long leg cut into pieces; neighbours share a point."""
    out, start = [], 0
    for end in line.leg_ends:
        a = start
        while a < end:
            b = a + 1
            while b < end and b - a < STRETCH_POINTS and line.along[b + 1] - line.along[a] <= STRETCH_M:
                b += 1
            out.append((a, b))
            a = b
        start = end + 1
    return out


def begins_leg(line: Line, first: int) -> bool:
    return first == 0 or first - 1 in line.leg_ends


def asked_to(line: Line, last: int) -> int:
    """RouteLights.Stretch.askedTo: the last point asked, past a cut at least PAST_CUT_M farther (or the leg's end), for the
    engine tells of no light at the end of a walk's last edge."""
    to = last
    while to not in line.leg_ends and line.along[to] - line.along[last] < PAST_CUT_M:
        to += 1
    return to


def request(line: Line, first: int, last: int) -> dict:
    """RouteLights.request with its junctions, and each edge's way."""
    attributes = ["edge.end_shape_index", "edge.traffic_signal", "node.traffic_signal", "edge.bridge", "edge.tunnel",
                  "edge.road_class", "node.intersecting_edge.driveability", "edge.way_id"]
    if not begins_leg(line, first):
        attributes.append("shape")
    points = line.shape[first:asked_to(line, last) + 1]
    return {"shape": [{"lat": lat, "lon": lon} for lat, lon in points], "costing": "auto",
            "shape_match": "edge_walk", "filters": {"attributes": attributes, "action": "include"}}


def edge_ends(answer: dict) -> list[EdgeEnd]:
    """RouteLights.edgeEnds."""
    out = []
    shape = R.decode_polyline6(answer.get("shape") or "")
    for e in answer.get("edges") or ():
        index = e.get("end_shape_index")
        if index is None:
            continue
        node = e.get("end_node") or {}
        out.append(EdgeEnd(index, node.get("traffic_signal") is True, e.get("traffic_signal") is True,
                           any(x.get("driveability") in DRIVEABLE for x in node.get("intersecting_edges") or ()),
                           not e.get("bridge") and not e.get("tunnel") and e.get("road_class") != "motorway", e.get("way_id"),
                           shape[index] if 0 <= index < len(shape) else None))
    return out


def walk(actor, line: Line) -> list | None:
    """[(first index, last index, the edges' ends)] of every stretch; None when the engine cannot walk one of them (the app
    then shows no lights of its own there, and here nothing would say which ways are driven)."""
    out = []
    for first, last in stretches(line):
        try:
            ends = edge_ends(json.loads(actor.trace_attributes(json.dumps(request(line, first, last)))))
        except RuntimeError:
            return None
        if not ends:
            return None
        out.append((first, last, ends))
    return out


def end_index(line: Line, first: int, last: int, e: EdgeEnd) -> int | None:
    """RouteLights.endIndex: the route's point where an edge of the walk from [first] to [last] ends; None when there is
    none. After a cut the answer can have points of its own in front, so there the end is the point at the same place, of
    several the one nearest to where the number points."""
    number = first + e.index
    if begins_leg(line, first):
        return number if e.index >= 0 else None
    if e.point is None:
        return None
    to = asked_to(line, last)
    for off in range(max(number - first, to - number) + 1):
        for k in (number - off, number + off):
            if first <= k <= to and R.haversine_m(line.shape[k], e.point) <= SAME_POINT_M:
                return k
    return None


def read_walk(line: Line, walked: list) -> Walked:
    """The first half of RouteLights.build; the route's last point is never a light."""
    final = len(line.shape) - 1
    got = Walked({}, [], [False] * final, {})
    for first, last, ends in walked:
        begin = first
        for n, e in enumerate(ends):
            end = end_index(line, first, last, e)
            if end is None or end > last and last in line.leg_ends:
                continue
            # an end past a cut is the next piece's to tell; the road up to the cut is this one's
            k = min(end, last)
            if (e.node or e.road) and end == k < final:
                got.marks[k] = "junction_mark" if e.node or got.marks.get(k) == "junction_mark" else "road_mark"
            for i in range(begin, k):
                got.plain[i] = e.plain
                got.pieces.setdefault(e.way, []).append(i)
            # the walk's last edge ends at a stop: no junction
            if e.junction and e.plain and n < len(ends) - 1 and 0 < end == k < final:
                got.junctions.append(k)
            begin = max(begin, k)
    return got


# ------------------------------------------------------------------------------------------------ the lights, as marks
# A mark is (metres along the line, kind); a light is a list of marks.
def foot(p, a, b) -> tuple[float, float]:
    """(how far along the piece from a to b its nearest point to p is, 0 to 1; metres from p to it), as RouteLights.beside
    takes it."""
    kx = math.cos(math.radians(p[0]))
    ax, ay = (a[1] - p[1]) * kx, a[0] - p[0]
    dx, dy = (b[1] - a[1]) * kx, b[0] - a[0]
    den = dx * dx + dy * dy
    t = 0.0 if den == 0.0 else min(1.0, max(0.0, -(ax * dx + ay * dy) / den))
    return t, R.haversine_m(p, (a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t))


def on_piece(line: Line, p, i: int) -> tuple[float, float]:
    """(metres along the line of the nearest point to p on piece i, metres from p to it)."""
    t, d = foot(p, line.shape[i], line.shape[i + 1])
    return line.along[i] + (line.along[i + 1] - line.along[i]) * t, d


def engine_marks(line: Line, walked: Walked) -> list[tuple[float, str]]:
    return [(line.along[k], kind) for k, kind in sorted(walked.marks.items())]


def beside(line: Line, walked: Walked, signals) -> list[float]:
    """RouteLights.beside: where the packs' lights that belong to the route are along it: at a junction of the route, or
    on its line. [signals]: the packs' lights in the given cells."""
    junctions_in, pieces_in = collections.defaultdict(dict), collections.defaultdict(dict)

    def put(into, lat, lon, v):
        for dy, dx in itertools.product(CELL_MARGIN, CELL_MARGIN):
            into[cell(lat + dy, lon + dx)][v] = None

    for k in walked.junctions:
        put(junctions_in, *line.shape[k], k)
    for i, plain in enumerate(walked.plain):
        if plain:
            a, b = line.shape[i], line.shape[i + 1]
            steps = min(1000, max(1, math.ceil((line.along[i + 1] - line.along[i]) / CELL_STEP_M)))
            for n in range(steps + 1):
                t = n / steps
                put(pieces_in, a[0] + (b[0] - a[0]) * t, a[1] + (b[1] - a[1]) * t, i)
    out = []
    for p in signals(junctions_in.keys() | pieces_in.keys()):
        c = cell(*p)
        near = [(d, k) for k in junctions_in.get(c, ()) if (d := R.haversine_m(p, line.shape[k])) <= NEAR_JUNCTION_M]
        if near:
            out.append(line.along[min(near, key=lambda x: x[0])[1]])
            continue
        on_line = [(d, m) for m, d in (on_piece(line, p, i) for i in pieces_in.get(c, ())) if d <= ON_LINE_M]
        if on_line:
            nearest = min(d for d, _ in on_line)
            m = next(m for d, m in reversed(on_line) if d == nearest)     # of equal ones the last, as the original
            if 0.0 < m < line.along[-1] - ON_LINE_M:
                out.append(m)
    return out


def app_marks(line: Line, walked: Walked, signals) -> list[tuple[float, str]]:
    """RouteLights.build: the engine's marks, and the packs' lights that are not within SAME_JUNCTION_M of one."""
    marks = engine_marks(line, walked)
    packs = {m for m in beside(line, walked, signals) if all(abs(x - m) >= SAME_JUNCTION_M for x, _ in marks)}
    return sorted([*marks, *((m, "pack") for m in packs)])


def map_marks(line: Line, walked: Walked, lights_of_way: dict) -> list[tuple[float, str]]:
    """The map's lights on the route: those within ON_WAY_M of a piece of the line driven on one of the light's own ways.
    A light on a bridge above is not: its way is another one, or the same way where it is not driven. A light the route
    passes twice is there twice."""
    pieces: dict = {}
    for way, driven in walked.pieces.items():
        for x in lights_of_way.get(way, ()):
            pieces.setdefault(id(x), (x, []))[1].extend(driven)
    out = []
    for x, driven in pieces.values():
        passes: list = []
        for i in sorted(driven):
            m, d = on_piece(line, (x["lat"], x["lon"]), i)
            if d > ON_WAY_M:
                continue
            if passes and m - passes[-1][0] < SAME_JUNCTION_M:
                passes[-1] = min(passes[-1], (m, d), key=lambda y: y[1])
            else:
                passes.append((m, d))
        out += [(m, x["kind"]) for m, _ in passes]
    return out


def lights(marks) -> list[list[tuple[float, str]]]:
    """Marks as lights: one less than SAME_JUNCTION_M after the one before it is the same light (Kotlin: RouteLights.ahead)."""
    out: list = []
    for mark in sorted(marks):
        if out and mark[0] - out[-1][-1][0] < SAME_JUNCTION_M:
            out[-1].append(mark)
        else:
            out.append([mark])
    return out


def is_at(light, others) -> bool:
    """A mark of the light is less than SAME_JUNCTION_M along the line from a mark of one of the others."""
    return any(abs(m - x) < SAME_JUNCTION_M for m, _ in light for other in others for x, _ in other)


def kind_of(light, kinds) -> str:
    return min((kind for _, kind in light), key=kinds.index)


# ------------------------------------------------------------------------------------------------ the counts
def count_trip(line: Line, walked: Walked, lights_of_way: dict, signals) -> collections.Counter:
    """One route's counts, each under a key of what it counts (summary puts them together)."""
    of_map = map_marks(line, walked, lights_of_way)
    roads = lights(x for x in of_map if x[1] != CROSSING)
    signals_of_crossings = [x for x in of_map if x[1] == CROSSING]
    crossings = lights(x for x in signals_of_crossings if not is_at([x], roads))
    c = collections.Counter({("map", "nodes"): len(of_map) - len(signals_of_crossings),
                             ("crossings", "nodes"): len(signals_of_crossings), ("crossings", "lights"): len(crossings)})
    c.update(("map", kind_of(x, MAP_KINDS)) for x in roads)
    marks = engine_marks(line, walked)
    for way, own in zip(WAYS, (marks, [x for x in marks if x[1] == "junction_mark"], app_marks(line, walked, signals))):
        counted = lights(own)
        c.update((way, "lights", kind_of(x, COUNTED_KINDS)) for x in counted)
        missing = [x for x in counted if not is_at(x, roads)]
        c.update((way, "not_in_map", kind_of(x, COUNTED_KINDS)) for x in missing)
        c[way, "at_crossing"] += sum(is_at(x, crossings) for x in missing)
        c.update((way, "found", kind_of(x, MAP_KINDS)) for x in roads if is_at(x, counted))
        c[way, "found", CROSSING] += sum(is_at(x, counted) for x in crossings)
    return c


def summary(rows: list[dict]) -> dict:
    c: collections.Counter = collections.Counter()
    for r in rows:
        c.update(r["count"] or {})
    on_map = sum(c["map", k] for k in MAP_KINDS)
    outcomes = collections.Counter(r["outcome"] for r in rows)
    out = {"trips": {k: outcomes[k] for k in OUTCOMES},
           "map": {"lights": on_map, **{k: c["map", k] for k in MAP_KINDS}, "nodes": c["map", "nodes"]},
           "crossings": {k: c["crossings", k] for k in ("lights", "nodes")}}
    for way in WAYS:
        n = sum(c[way, "lights", k] for k in COUNTED_KINDS)
        out[way] = {"lights": n, "found": share(sum(c[way, "found", k] for k in MAP_KINDS), on_map),
                    "not_in_map": share(sum(c[way, "not_in_map", k] for k in COUNTED_KINDS), n),
                    "at_crossing": c[way, "at_crossing"],
                    "found_by_kind": {**{k: share(c[way, "found", k], c["map", k]) for k in MAP_KINDS},
                                      CROSSING: share(c[way, "found", CROSSING], c["crossings", "lights"])},
                    "not_in_map_by_kind": {k: share(c[way, "not_in_map", k], c[way, "lights", k]) for k in COUNTED_KINDS}}
    return out


# ------------------------------------------------------------------------------------------------ run
class Packs:
    """The search files of the states: their lights (Kotlin: SearchHub.signalsIn) and the area they cover."""

    def __init__(self, files, extracts):
        self.files = [A.ro(f) for f in files]
        meta = [dict(con.execute("SELECT key, value FROM meta")) for con in self.files]
        if any(Path(m["osm_source"]).name not in extracts for m in meta):
            raise SystemExit("lights count: --osm was made from another extract than a search file")
        self.boxes = [tuple(map(float, m["bbox"].split(","))) for m in meta]    # south, north, west, east

    def signals(self, cells) -> set:
        return {p for con in self.files for c in cells for p in con.execute("SELECT lat, lon FROM signal WHERE cell = ?", (c,))}

    def cover(self, points) -> bool:
        return all(any(s <= lat <= n and w <= lon <= e for s, n, w, e in self.boxes) for lat, lon in points)


def read_trip(actor, locations: list[dict], preset: dict, lights_of_way: dict, packs: Packs) -> dict:
    def left_out(why):
        return {"outcome": why, "count": None}
    resp = R.run_preset(actor, locations, preset)
    if "error" in resp:
        return left_out("no_route")
    line = Line([R.decode_polyline6(leg["shape"]) for leg in resp["trip"]["legs"]])
    if not packs.cover(line.shape):
        return left_out("outside")
    walked = walk(actor, line)
    if walked is None:
        return left_out("not_walked")
    return {"outcome": "counted", "count": count_trip(line, read_walk(line, walked), lights_of_way, packs.signals)}


def cmd_run(a) -> int:
    out = A.under_data(a.out)
    on_map = load_map(a.osm)
    packs = Packs(a.search_pack, on_map["extracts"])
    lights_of_way = by_way(on_map["lights"])
    trips = [t for t in load_trips(Path(a.trips)) if a.classes is None or t[0] in a.classes]
    actor, roads = engine(Path(a.device))
    preset = R.compose("fastest", (), R.load_preset_file())
    rows = [{"class": cls, **read_trip(actor, locations, preset, lights_of_way, packs)} for cls, locations in trips]
    result = {"format": FORMAT, "written": A.now_utc(), "roads": roads, "classes": by_class(rows, summary)}
    (out / "RESULT.json").write_text(json.dumps(result, indent=1) + "\n", encoding="utf-8")
    E.print_counts(result["classes"])
    return 0


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="Counts the traffic lights of routes: the engine's, the app's and the map's.")
    sub = ap.add_subparsers(dest="cmd", required=True)
    m = sub.add_parser("map", help="keep the traffic lights of OpenStreetMap extracts (the address builder's Python)")
    m.add_argument("--osm", required=True, nargs="+", help="the states' OpenStreetMap extracts")
    m.add_argument("--out", required=True, help="a folder under data/ for map_lights.json")
    m.set_defaults(step=cmd_map)
    r = sub.add_parser("run", help="plan a list of trips and count the lights of their routes")
    r.add_argument("--device", required=True, help="a device folder written by packbuilder/routing/packs.py")
    r.add_argument("--search-pack", required=True, nargs="+", help="the states' search files (search.sqlite)")
    r.add_argument("--osm", required=True, help="the map step's map_lights.json, made from the extracts of those search files")
    r.add_argument("--trips", required=True, help="a list of trips (tools/gauge/public_trips.json)")
    r.add_argument("--class", dest="classes", nargs="+", choices=("town", "middle", "long"),
                   help="the classes to count; without it all")
    r.add_argument("--out", required=True, help="the run folder, under data/")
    r.set_defaults(step=cmd_run)
    a = ap.parse_args(argv)
    if a.cmd == "run" and R is None:
        raise SystemExit("lights count: this step needs the routing Python (it has the engine package)")
    return a.step(a)


if __name__ == "__main__":
    sys.exit(main())
