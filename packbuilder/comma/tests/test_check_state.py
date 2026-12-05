"""The checks any state can run, without Valhalla and without a real pack:

- packbuilder/search/tests/check_inputs.py --derive: the four candidates outside a box, the fuel rule, and
  the script run end to end on made-up search files;
- packs-repo/build/check_routes.py --generated-from: the six places, the rule of one generated trip and the
  4-of-5 rule. The script imports the routing builder's packs and route_lib, and route_lib imports Valhalla's
  Python module: this test loads the script with stand-in modules named packs and route_lib in sys.modules
  (put back as they were right after the load) and calls only its pure functions;
- packs-repo/build/check_state.py: each comparison, and the script run end to end on made-up sqlite files, a
  made-up manifest and a made-up state table: one passing pack, failing cases per check, unreadable inputs;
  and that the highest map min_zoom it allows is the app's state_min_zoom (android/app/src/main/assets/rules/
  map-compose.json; this test file stays in the app repository, so it may read the app's file).
The made-up search file is built from the search builder's own schema (SCHEMA, FTS_SQL and INDEX_SQL of
packbuilder/search/build.py, read as text: build.py itself imports packages this test does not need), so
the search part's own query code can look places and gas stations up in it. Made-up state, names and
coordinates; standard library only."""
from __future__ import annotations

import ast
import contextlib
import importlib.util
import io
import json
import math
import os
import sqlite3
import subprocess
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[3]
SEARCH = REPO / "packbuilder" / "search"
BUILD = REPO / "packs-repo" / "build"
sys.path.insert(0, str(SEARCH))
import normalize  # noqa: E402
import query  # noqa: E402


def load(name: str, path: Path, stand_ins: tuple = ()):
    saved = {n: sys.modules.get(n) for n in stand_ins}
    sys.modules.update({n: types.ModuleType(n) for n in stand_ins})
    try:
        spec = importlib.util.spec_from_file_location(name, path)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
    finally:
        for n, m in saved.items():
            if m is None:
                sys.modules.pop(n, None)
            else:
                sys.modules[n] = m
    return mod


check_inputs = load("check_inputs", SEARCH / "tests" / "check_inputs.py")
check_routes = load("check_routes", BUILD / "check_routes.py", stand_ins=("packs", "route_lib"))
check_state = load("check_state", BUILD / "check_state.py")
ENV = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}

# ------------------------------------------------------------------ a made-up state
STATE = {"usps": "ZZ", "fips": "99", "name": "Made-up State", "slug": "made-up-state", "iso": "US-ZZ",
         "osm_relation": 1, "counties": ["001", "003", "005"], "counties_unorganized": [],
         "bbox": [-101.37, 38.21, -99.84, 39.66], "mid_lat": 39}
TOP = ("Ostrevale", 38.912, -100.633)
PLACES = [(TOP[0], "city", TOP[1], TOP[2], 0.93), ("Quillan", "town", 39.301, -100.120, 0.81),
          ("Wickhollow", "town", 38.455, -101.012, 0.78), ("Tarnbury", "village", 39.520, -99.950, 0.70),
          ("Corranby", "village", 38.700, -100.050, 0.66), ("Glimmerholt", "hamlet", 39.050, -101.200, 0.61),
          ("Yarrowind", "hamlet", 38.300, -100.900, 0.55)]
COUNTIES = [("Bellwick County", "county", 38.60, -100.90, 0.5), ("Dunmere County", "county", 39.30, -100.80, 0.5),
            ("Thistlecombe County", "county", 39.00, -100.10, 0.5)]
FUEL = [("Varrowmede Fuel", "fuel", 38.95, -100.60), ("Pellingrove Fuel", "fuel", 39.40, -100.20),
        ("Halvenmoor Fuel", "fuel", 38.30, -100.00), ("Orrinsford Truck Plaza", "truck_stop", 38.40, -101.20)]
CATEGORIES = [(1, "fuel", "Gas station"), (2, "truck_stop", "Truck stop")]
GAS_TOWNS = [("Gasmoor", "city", 39.10, -100.40, 0.90), ("Gaskell", "town", 38.60, -100.20, 0.85),
             ("Gasbury", "town", 39.40, -100.90, 0.84)]                # places whose names start with 'gas'
META_BBOX = "38.20000,39.67000,-101.38000,-99.83000"          # minlat, maxlat, minlon, maxlon
GRAPH_BUILD = "991231-zz-v3.9.1-b1"
MANIFEST = {"manifest_version": 3, "pack_id": "us-zz", "state": "ZZ", "bounds": [-101.365, 38.2145, -99.8432, 39.6512],
            "parts": {"map": {"file": "map.pmtiles", "format": "pmtiles", "format_version": 3, "min_zoom": 0,
                              "max_zoom": 14, "schema_extensions": {"lanes_minzoom": 14, "top_zoom": 14}},
                      "routing": {"file": "routing.tar", "format": "valhalla-tar", "graph_build": GRAPH_BUILD},
                      "routing_index": {"file": "routing.json", "format": "beamline-routing-pack"}}}
INDEX = {"format": "beamline-routing-pack/1", "state": "zz", "graph_build": GRAPH_BUILD,
         "tiles": [{"path": "0/000/012.gph", "level": 0}, {"path": "1/002/345.gph", "level": 1},
                   {"path": "2/000/123/456.gph", "level": 2}, {"path": "2/000/123/457.gph", "level": 2}]}
HOUSE_NUMBERS = {"99001": "points", "99003": "ranges", "99005": "both", "99007": "none"}


def builder_sql() -> dict:
    tree = ast.parse((SEARCH / "build.py").read_text(encoding="utf-8"))
    return {n.targets[0].id: ast.literal_eval(n.value) for n in tree.body
            if isinstance(n, ast.Assign) and len(n.targets) == 1 and isinstance(n.targets[0], ast.Name)
            and n.targets[0].id in ("SCHEMA", "FTS_SQL", "INDEX_SQL")}


SQL = builder_sql()


def search_file(path: Path, places=PLACES + COUNTIES, bbox: str | None = META_BBOX, unsearchable=(), pois=()) -> None:
    """A search part as the builder writes it: places (name, type, lat, lon, importance[, other name]) and
    POIs (name, category code, lat, lon) of the CATEGORIES, 'gas' naming both. A name in unsearchable gets
    another key and no full-text row, so nothing finds it by its name."""
    db = sqlite3.connect(path)
    db.executescript(SQL["SCHEMA"])
    db.execute(SQL["FTS_SQL"].format(detail="none", prefix="2 3"))
    db.executemany("INSERT INTO category VALUES (?,?,?,?,?,?)", [(i, c, label, "car", 0, 1) for i, c, label in CATEGORIES])
    db.executemany("INSERT INTO category_term VALUES (?,?,?)", [("gas", 1, 1.0), ("gas", 2, 0.9)])
    vocab = {"gas": 1}
    rows = [(*p[:5], p[5] if len(p) > 5 else None, 1) for p in places] + [(n, c, la, lo, 0.2, None, 3) for n, c, la, lo in pois]
    for i, (name, kind, lat, lon, imp, other, k) in enumerate(rows, 1):
        keys = [normalize.key(name) if name not in unsearchable else f"hidden {i}"] + ([normalize.key(other)] if other else [])
        db.execute("INSERT INTO entry VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                   (i, k, name, keys[0], "|".join(keys[1:]) or None, kind, lat, lon, imp, None, None, None, "ZZ"))
        if k == 1:
            db.execute("INSERT INTO place VALUES (?,?,?,?,?)", (i, f"r{i}", kind, 6 if kind == "county" else None, None))
        else:
            db.execute("INSERT INTO poi(entry_id, osm, cats) VALUES (?,?,?)", (i, f"n{i}", kind))
            db.execute("INSERT INTO poi_cat VALUES (?,?)", (next(c for c, code, _ in CATEGORIES if code == kind), i))
        db.execute("INSERT INTO entry_rtree VALUES (?,?,?,?,?)", (i, lat, lat, lon, lon))
        if name not in unsearchable:
            text = " ".join(keys)
            db.execute("INSERT INTO entry_fts(rowid, names) VALUES (?,?)", (i, text))
            for tok in set(text.split()):
                vocab[tok] = vocab.get(tok, 0) + 1
    db.executemany("INSERT INTO vocab VALUES (?,?,?)", [(i, w, c) for i, (w, c) in enumerate(sorted(vocab.items()), 1)])
    meta = [("schema_version", "1"), ("state", "ZZ")] + ([("bbox", bbox)] if bbox is not None else [])
    db.executemany("INSERT INTO meta VALUES (?,?)", meta)
    db.executescript(SQL["INDEX_SQL"])
    db.commit()
    db.close()


def addresses_file(path: Path, counties: dict = HOUSE_NUMBERS) -> None:
    """The house-number tables the check reads: per county one street with points, ranges, both or none."""
    db = sqlite3.connect(path)
    db.executescript("""
        CREATE TABLE localities (id INTEGER PRIMARY KEY, zip TEXT, county_fips TEXT NOT NULL);
        CREATE TABLE streets (id INTEGER PRIMARY KEY, street TEXT NOT NULL, locality_id INTEGER NOT NULL);
        CREATE TABLE addresses (id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, hn TEXT NOT NULL);
        CREATE TABLE ranges (id INTEGER PRIMARY KEY, street_id INTEGER NOT NULL, hn_from INTEGER, hn_to INTEGER);
    """)
    for i, (fips, what) in enumerate(sorted(counties.items()), 1):
        db.execute("INSERT INTO localities VALUES (?,?,?)", (i, None, fips))
        db.execute("INSERT INTO streets VALUES (?,?,?)", (i, f"Made-up Road {i}", i))
        if what in ("points", "both"):
            db.execute("INSERT INTO addresses VALUES (?,?,?)", (i, i, "12"))
        if what in ("ranges", "both"):
            db.execute("INSERT INTO ranges VALUES (?,?,?,?)", (i, i, 1, 99))
    db.commit()
    db.close()


def km(a, b) -> float:
    return query.haversine_km(a[0], a[1], b[0], b[1])


# ------------------------------------------------------------------ check_inputs.py --derive
class NearCandidates(unittest.TestCase):
    def assert_outside(self, box):
        west, south, east, north = box
        got = check_inputs.near_candidates(*box)
        self.assertEqual(["west", "east", "south", "north"], [g[0] for g in got])
        mid_lat, mid_lon = (south + north) / 2, (west + east) / 2
        sides = {"west": (mid_lat, west), "east": (mid_lat, east), "south": (south, mid_lon), "north": (north, mid_lon)}
        for side, lat, lon in got:
            self.assertAlmostEqual(75.0, km((lat, lon), sides[side]), delta=0.05, msg=side)
            self.assertTrue(-180 <= lon <= 180, side)
            inside = south <= lat <= north and west <= lon <= east
            self.assertFalse(inside, side)
        return {g[0]: g[1:] for g in got}

    def test_four_points_75_km_outside(self):
        got = self.assert_outside(STATE["bbox"])
        self.assertEqual(got["west"][0], got["east"][0])
        self.assertEqual(got["south"][1], got["north"][1])
        # the engine flags each of them: 75 km is beyond its coverage margin
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            p = Path(d) / "s.sqlite"
            w, s, e, n = STATE["bbox"]
            search_file(p, bbox=f"{s},{n},{w},{e}")
            eng = query.SearchEngine(str(p))
            self.assertLess(eng.rk["search"]["coverage_margin_km"], 75)
            for side, (lat, lon) in got.items():
                self.assertTrue(eng.out_of_coverage((lat, lon)), side)
            eng.db.close()

    def test_high_latitude(self):
        got = self.assert_outside([-160.0, 62.0, -141.0, 70.0])
        lat_step = got["north"][0] - 70.0
        lon_step = -160.0 - got["west"][1]
        self.assertAlmostEqual(lon_step, lat_step / math.cos(math.radians(66.0)), places=9)
        self.assertGreater(lon_step, 2 * lat_step)

    def test_next_to_the_180th_meridian(self):
        got = self.assert_outside([-179.6, 52.0, -170.0, 56.0])
        self.assertGreater(got["west"][1], 178.0)      # across the line, written east of 0

    def test_points_from_a_search_file(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            p = Path(d) / "s.sqlite"
            search_file(p)
            top, near = check_inputs.derived_points(str(p))
            self.assertEqual(TOP, top)
            self.assertEqual(check_inputs.near_candidates(-101.38, 38.2, -99.83, 39.67), near)
            search_file(Path(d) / "nobox.sqlite", bbox=None)
            self.assertEqual([], check_inputs.derived_points(str(Path(d) / "nobox.sqlite"))[1])

    def test_the_fuel_rule(self):
        gas = {"how": "category", "category": "Gas station"}
        truck = {"how": "category", "category": "Truck stop"}
        town = {"how": "name", "category": "Town"}                  # a place whose name starts with the word
        street = {"how": "name", "category": "Street"}

        def ok(*results):
            return check_inputs.stations({"results": list(results)})

        self.assertTrue(ok(truck, gas, gas))                        # a truck stop may come first
        self.assertTrue(ok(gas))
        self.assertFalse(ok(truck, truck))                          # no gas station
        self.assertFalse(ok())
        # name matches may come first while the fuel found by its category makes up most of the first five
        self.assertTrue(ok(town, town, gas, gas, truck))
        self.assertTrue(ok(town, gas, street, gas, gas))
        self.assertFalse(ok(town, town, town, gas, gas))            # names make up most of them
        self.assertFalse(ok(street, gas))                           # half is not most
        self.assertFalse(ok({**gas, "how": "name"}, gas))           # a station found by its name does not count
        self.assertFalse(ok(town, truck, truck, truck, town))       # no gas station
        self.assertTrue(ok(*[gas] * 5, town, town, town))           # only the first five count
        self.assertFalse(ok(gas, gas, town, town, town, *[gas] * 5))


class DeriveRun(unittest.TestCase):
    """check_inputs.py --derive on made-up search files. They have no store brand, so the one typed line that
    asks for a brand ('walmart' at London) fails in every run here; every other line is asserted."""
    WALMART = "'walmart' at London: brand still found, flagged"

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.d = Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def run_derive(self, *extra, bbox=META_BBOX, pois=FUEL):
        db = self.d / "search.sqlite"
        if not db.exists():
            search_file(db, bbox=bbox, pois=pois)
        r = subprocess.run([sys.executable, str(SEARCH / "tests" / "check_inputs.py"), "--db", str(db), *extra],
                           capture_output=True, text=True, env=ENV, timeout=120)
        self.assertNotIn("Traceback", r.stderr)
        lines = [(ln[:4], ln[5:].split("  (")[0]) for ln in r.stdout.splitlines() if ln[:5] in ("PASS ", "FAIL ")]
        return r.returncode, lines, r

    @staticmethod
    def status(lines, start: str) -> str:
        got = [s for s, text in lines if text.startswith(start)]
        if len(got) != 1:
            raise AssertionError(f"{len(got)} lines start with {start!r}: {lines}")
        return got[0]

    def test_a_pack_with_fuel_outside_every_side(self):
        code, lines, r = self.run_derive("--derive")
        self.assertEqual(1, code)
        self.assertEqual([self.WALMART], [t for s, t in lines if s == "FAIL"], r.stdout)
        for side in ("west", "east", "south", "north"):
            self.assertEqual("PASS", self.status(lines, f"'gas' 75 km outside the {side} side"))
        self.assertEqual("PASS", self.status(lines, "'gas' just outside, 4 candidates: the pack's stations"))
        self.assertEqual("PASS", self.status(lines, f"'gas' inside ({TOP[1]:.4f},{TOP[2]:.4f} {TOP[0]}): not flagged"))
        self.assertIn("1 failed", r.stdout)

    def test_candidates_inside_a_box_round_the_world_are_not_flagged(self):
        code, lines, r = self.run_derive("--derive", bbox="38.20000,39.67000,-180.00000,180.00000")
        self.assertEqual(1, code)
        self.assertEqual("FAIL", self.status(lines, "'gas' 75 km outside the west side"))   # wrapped into the box
        self.assertEqual("FAIL", self.status(lines, "'gas' 75 km outside the east side"))
        self.assertEqual("PASS", self.status(lines, "'gas' 75 km outside the south side"))
        self.assertEqual("PASS", self.status(lines, "'gas' 75 km outside the north side"))

    def test_no_fuel_within_reach_fails(self):
        code, lines, r = self.run_derive("--derive", pois=())
        self.assertEqual("FAIL", self.status(lines, "'gas' just outside, 4 candidates: the pack's stations"))
        for side in ("west", "east", "south", "north"):
            self.assertEqual("PASS", self.status(lines, f"'gas' 75 km outside the {side} side"))
        self.assertIn("(west: no results; east: no results; south: no results; north: no results)", r.stdout)

    def test_a_town_named_like_the_word_may_come_first(self):
        """Just outside the pack every station is far away, and a town whose name starts with 'gas' comes
        first by its name; the stations found by their category follow, and the line names the first."""
        db = self.d / "search.sqlite"
        search_file(db, places=PLACES + GAS_TOWNS[:1] + COUNTIES, pois=FUEL)
        eng = query.SearchEngine(str(db))
        firsts = [eng.search("gas", lat, lon)["results"][0]["title"] for _, lat, lon in check_inputs.derived_points(str(db))[1]]
        eng.db.close()
        self.assertEqual(["Gasmoor"] * 4, firsts)
        code, lines, r = self.run_derive("--derive")
        self.assertEqual([self.WALMART], [t for s, t in lines if s == "FAIL"], r.stdout)
        self.assertIn("(west: Varrowmede Fuel 142.46 km; east: Halvenmoor Fuel 114.47 km;", r.stdout)

    def test_names_ahead_of_most_stations_fail_and_say_what_came(self):
        """Three towns named like the word take three of the first five places at every candidate: the line
        fails and lists each candidate's first five with how each was found, its category and distance."""
        search_file(self.d / "search.sqlite", places=PLACES + GAS_TOWNS + COUNTIES, pois=FUEL)
        code, lines, r = self.run_derive("--derive")
        self.assertEqual("FAIL", self.status(lines, "'gas' just outside, 4 candidates: the pack's stations"))
        line = next(ln for ln in r.stdout.splitlines() if ln.startswith("FAIL 'gas' just outside"))
        self.assertIn("(west: Gasmoor (name, City, 160.63 km), Gasbury (name, Town, 127.12 km), Gaskell (name, Town, "
                      "181.34 km), Varrowmede Fuel (category, Gas station, 142.46 km), Pellingrove Fuel (category, "
                      "Gas station, 183.89 km); east: ", line)
        for side in ("east", "south", "north"):
            self.assertIn(f"; {side}: Gasmoor (name, City, ", line)

    def test_no_bbox_fails_at_once(self):
        code, lines, r = self.run_derive("--derive", bbox=None)
        self.assertEqual(1, code)
        self.assertEqual([("FAIL", "--derive: the pack's most important place and its meta bbox")], lines)

    def test_typed_points_are_refused_with_derive(self):
        for extra in (["--inside", "42.1292,-80.0851"], ["--near", "41.4993,-81.6944"], ["--inside", "1,2"]):
            code, lines, r = self.run_derive("--derive", *extra)
            self.assertEqual(2, code, extra)
            self.assertIn("leave out --inside and --near", r.stderr)
            self.assertEqual([], lines)


# ------------------------------------------------------------------ check_routes.py --generated-from
class GeneratedRoutes(unittest.TestCase):
    def test_the_six_most_important_places(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            p = Path(d) / "s.sqlite"
            # a county and a ZIP area above every place, and a tie at the sixth place settled by id
            search_file(p, places=[("Zantmoor County", "county", 38.5, -100.5, 0.99), ("99001", "zip", 38.6, -100.4, 0.98)]
                        + PLACES[:5] + [("Glimmerholt", "hamlet", 39.05, -101.2, 0.61), ("Ulvercote", "hamlet", 39.1, -101.0, 0.61)]
                        + COUNTIES)
            got = check_routes.generated_places(p)
            self.assertEqual([x[0] for x in PLACES[:5]] + ["Glimmerholt"], [g[0] for g in got])
            self.assertEqual(TOP, got[0])
            few = Path(d) / "few.sqlite"
            search_file(few, places=PLACES[:4] + COUNTIES)
            self.assertEqual(4, len(check_routes.generated_places(few)))

    def test_one_trip(self):
        ok = check_routes.generated_trip_ok
        self.assertEqual((True, ""), ok(True, 26.0, 20.0, [10, 20], 500))
        self.assertTrue(ok(True, 20.0, 20.0, [0, 0], 500)[0])           # the straight line itself
        self.assertTrue(ok(True, 19.5, 20.0, [200, 300], 500)[0])       # shorter by exactly its two end gaps
        why = ok(True, 19.5, 20.0, [200, 299], 500)[1]                   # 1 m shorter than that
        self.assertIn("shorter than the straight line", why)
        self.assertTrue(ok(True, 60.0, 20.0, [0, 0], 500)[0])           # 3 times
        self.assertIn("3.00 times", ok(True, 60.01, 20.0, [0, 0], 500)[1])
        self.assertEqual((False, "no route"), ok(False, None, 20.0, None, 500))
        for gaps in (None, [], [10], [10, None], [10, 20, 30]):
            self.assertIn("no end gaps reported", ok(True, 26.0, 20.0, gaps, 500)[1], gaps)
        self.assertIn("from a road", ok(True, 26.0, 20.0, [10, 501], 500)[1])
        self.assertFalse(ok(True, 1.0, 0.0, [0, 0], 500)[0])

    def test_four_of_five(self):
        v = check_routes.generated_verdict
        self.assertEqual((True, ""), v([True] * 5))
        self.assertEqual((True, ""), v([True, False, True, True, True]))
        self.assertEqual((False, "3 of 5 generated trips passed, at least 4 must"), v([True, False, True, False, True]))
        self.assertIn("fewer than 6 places", v([True] * 4)[1])         # a search part with five places
        self.assertFalse(v([True] * 4)[0])
        self.assertFalse(v([])[0])
        # a state that names its places: one the search part does not have fails it, even with 5 of 5
        self.assertEqual((False, "not in the search part: Nowhere Flats"), v([True] * 5, ["Nowhere Flats"]))

    def test_straight_line(self):
        a, b = PLACES[0][2:4], PLACES[1][2:4]
        self.assertAlmostEqual(km(a, b), check_routes.straight_km(a, b), places=9)

    def test_the_names_a_state_gives(self):
        names = [p[0] for p in PLACES[:6]]
        spec = {"states": {}, "generated_places": {"_comment": "made up", "zz": names}}
        self.assertEqual(names, check_routes.generated_names(spec, "zz"))
        self.assertIsNone(check_routes.generated_names(spec, "yy"))                 # names none: today's rule
        self.assertIsNone(check_routes.generated_names({"states": {}}, "zz"))
        for bad in (names[:5], names + ["Yarrowind"], "Ostrevale", names[:5] + [""], names[:5] + [7]):
            with self.assertRaises(SystemExit, msg=repr(bad)):
                check_routes.generated_names({"generated_places": {"zz": bad}}, "zz")

    def test_named_places(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            p = Path(d) / "s.sqlite"
            # Quillan also as a hamlet (less important) and as a county (more important, but no county is taken);
            # Ulvercote twice at the same importance (the first by id); a ZIP area
            search_file(p, places=PLACES + COUNTIES + [
                ("Quillan", "hamlet", 39.6, -100.0, 0.40), ("Quillan", "county", 38.5, -100.5, 0.99),
                ("Ulvercote", "hamlet", 39.1, -101.0, 0.61), ("Ulvercote", "hamlet", 39.2, -101.1, 0.61),
                ("99001", "zip", 38.6, -100.4, 0.98)])
            got = check_routes.named_places(p, ["Tarnbury", "Quillan", "Ulvercote", "Nowhere Flats", "99001",
                                                "Bellwick County", "tarnbury"])
            self.assertEqual([("Tarnbury", 39.520, -99.950), ("Quillan", 39.301, -100.120), ("Ulvercote", 39.1, -101.0),
                              ("Nowhere Flats", None, None), ("99001", None, None), ("Bellwick County", None, None),
                              ("tarnbury", None, None)], got)   # exactly the name: not another spelling

    def run_main(self, d: Path, spec: dict, no_route: str | None = None) -> tuple[int, list[str], dict]:
        """check_routes.main() with the generated trips on a made-up pack of state zz and the made-up search
        part, Valhalla standing in: every trip routes at 1.2 times the straight line with both ends 10 m from
        a road, but the trip to no_route finds no route. Returns (exit code, printed lines, the report)."""
        (d / "data").mkdir()
        pack = d / "pack"
        pack.mkdir()
        (pack / "routing.json").write_text(json.dumps({"tar": "routing-zz.tar", "graph_build": GRAPH_BUILD}))
        (pack / "routing.tar").write_bytes(b"")
        db, checks = d / "s.sqlite", d / "route_checks.json"
        search_file(db)
        checks.write_text(json.dumps(spec))
        names = {(lat, lon): name for name, _, lat, lon, _ in PLACES}

        def summarize(req):
            a, b = req
            if names.get((b["lat"], b["lon"])) == no_route:
                return {"ok": False, "error": "no route"}
            return {"ok": True, "length_km": round(1.2 * km((a["lat"], a["lon"]), (b["lat"], b["lon"])), 3),
                    "time_s": 60, "endpoint_gap_m": [10, 10]}
        P, R = check_routes.P, check_routes.R
        out = io.StringIO()
        with contextlib.ExitStack() as stack:
            for mod, name, fn in ((P, "install", lambda *a, **k: {}), (P, "engine_config", lambda *a: {}),
                                  (R, "actor", lambda cfg: None), (R, "loc", lambda p: p), (R, "request", lambda locs: locs),
                                  (R, "route", lambda actor, req: req), (R, "summarize", summarize)):
                stack.enter_context(mock.patch.object(mod, name, fn, create=True))
            stack.enter_context(mock.patch.object(check_routes, "REPO", d))
            stack.enter_context(mock.patch.object(sys, "argv", ["check_routes.py", str(pack), "zz", "--generated-from", str(db),
                                                                "--checks", str(checks), "--out", str(d / "routes.json")]))
            stack.enter_context(contextlib.redirect_stdout(out))
            code = check_routes.main()
        return code, out.getvalue().splitlines(), json.loads((d / "routes.json").read_text(encoding="utf-8"))

    def test_a_state_without_names_keeps_the_most_important_places(self):
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            other = {"yy": [p[0] for p in PLACES[1:7]]}   # another state's names
            code, lines, report = self.run_main(Path(d), {"states": {}, "generated_places": other}, "Wickhollow")
        self.assertEqual(0, code)
        self.assertEqual([("Ostrevale", p[0]) for p in PLACES[1:6]], [(r["from"], r["to"]) for r in report["generated"]])
        self.assertEqual({"ok": True, "trips": 5, "passed": 4, "need": 4, "failed": ["Ostrevale -> Wickhollow: no route"]},
                         report["summary"]["generated"])   # which trip failed, kept in the summary

    def test_a_state_with_names(self):
        names = ["Quillan", "Ostrevale", "Nowhere Flats", "Tarnbury", "Corranby", "Yarrowind"]
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:
            code, lines, report = self.run_main(Path(d), {"states": {}, "generated_places": {"zz": names}})
        self.assertEqual(1, code)
        self.assertEqual([("Quillan", n) for n in names[1:]], [(r["from"], r["to"]) for r in report["generated"]])
        self.assertIn("FAIL g2            - km Quillan -> Nowhere Flats: not in the search part: Nowhere Flats", lines)
        self.assertEqual({"ok": False, "trips": 5, "passed": 4, "need": 4, "why": "not in the search part: Nowhere Flats",
                          "failed": ["Quillan -> Nowhere Flats: not in the search part: Nowhere Flats"]},
                         report["summary"]["generated"])
        names = ["Nowhere Flats", "Ostrevale", "Quillan", "Tarnbury", "Corranby", "Yarrowind"]   # the start: every
        with tempfile.TemporaryDirectory(ignore_cleanup_errors=True) as d:                      # trip fails, naming it
            code, lines, report = self.run_main(Path(d), {"states": {}, "generated_places": {"zz": names}})
        self.assertEqual(1, code)
        self.assertEqual(5, sum("not in the search part: Nowhere Flats" in ln for ln in lines if ln.startswith("FAIL g")))
        self.assertEqual(0, report["summary"]["generated"]["passed"])


# ------------------------------------------------------------------ check_state.py, the comparisons
class Comparisons(unittest.TestCase):
    def test_counties_by_count(self):
        c = check_state.county_count
        self.assertTrue(c(3, ["001", "003", "005"])[0])
        self.assertFalse(c(2, ["001", "003", "005"])[0])
        self.assertTrue(c(4, ["001", "003", "005"])[0])
        self.assertEqual({"pack": 3, "table": 5, "unorganized": 2, "need": 3},
                         c(3, ["001", "003", "005", "007", "009"], ["007", "009"])[1])
        self.assertFalse(c(2, ["001", "003", "005", "007", "009"], ["007", "009"])[0])
        self.assertEqual(4, c(4, ["001", "003", "005", "007", "009"], ["007", "011"])[1]["need"])   # 011: not listed
        self.assertEqual((True, {"pack": 0, "table": 1, "unorganized": 1, "need": 0}), c(0, ["001"], ["001"]))
        self.assertFalse(c(5, [])[0])                                   # a table entry without counties
        self.assertFalse(c(5, None)[0])

    def test_house_number_counties(self):
        a = check_state.address_counties
        self.assertTrue(a("99", ["001", "003"], {"99001", "99003"})[0])
        ok, n = a("99", ["001", "003"], {"99001"})
        self.assertFalse(ok)
        self.assertEqual(["99003"], n["missing"])
        ok, n = a("99", ["001", "003"], {"99001", "99003", "99005"})
        self.assertTrue(ok)
        self.assertEqual(["99005"], n["not_in_table"])

    def test_bounds(self):
        b = check_state.bounds_inside
        box = [-101.37, 38.21, -99.84, 39.66]
        rest = [38.2145, -99.8432, 39.6512]
        self.assertTrue(b([-101.365, *rest], box)[0])
        self.assertTrue(b(list(box), box)[0])
        self.assertTrue(b([-101.3595, *rest], box)[0])                  # west 0.0105 in
        self.assertTrue(b([-101.359, *rest], box)[0])                   # 0.011 in
        self.assertFalse(b([-101.35895, *rest], box)[0])                # 0.01105 in
        self.assertFalse(b([-101.3585, *rest], box)[0])                 # 0.0115 in
        self.assertFalse(b([-101.35, *rest], box)[0])                   # 0.02 in
        self.assertFalse(b([-101.365, 38.2145, -99.8432, 39.64], box)[0])   # north 0.02 in
        ok, n = b([-101.371, *rest], box)                                # west outside
        self.assertFalse(ok)
        self.assertLess(n["inward"]["west"], 0)
        for bad in (["-101.365", *rest], [-101.365, *rest, 0.0], [-101.365, *rest][:3], [True, *rest],
                    [-101.365, float("nan"), -99.8432, 39.6512], None, "a box"):
            ok, n = b(bad, box)
            self.assertFalse(ok, bad)
            self.assertEqual("bounds is not four numbers", n["error"])

    def test_map_zooms(self):
        z = check_state.map_zooms
        good = {"min_zoom": 0, "max_zoom": 14, "lanes_minzoom": 14, "top_zoom": 14}
        for low in (0, 1, 8):                       # a state too small for a tile at the lowest zooms starts higher
            with self.subTest(min_zoom=low):
                self.assertTrue(z({**good, "min_zoom": low})[0])
        for low in (9, -1, None, "1", "0", 1.5, 0.0, True, False):
            with self.subTest(min_zoom=low):
                self.assertFalse(z({**good, "min_zoom": low})[0])
        self.assertFalse(z({k: v for k, v in good.items() if k != "min_zoom"})[0])
        for key in ("max_zoom", "lanes_minzoom", "top_zoom"):
            for wrong in (13, 15, None):
                with self.subTest(key=key, value=wrong):
                    self.assertFalse(z({**good, "min_zoom": 1, key: wrong})[0])
        self.assertEqual({"pack": {**good, "min_zoom": 1},
                          "expected": {"min_zoom": "0 to 8", "max_zoom": 14, "lanes_minzoom": 14, "top_zoom": 14}},
                         z({**good, "min_zoom": 1})[1])

    def test_the_highest_min_zoom_is_the_apps_state_min_zoom(self):
        rules = json.loads((REPO / "android" / "app" / "src" / "main" / "assets" / "rules" / "map-compose.json")
                           .read_text(encoding="utf-8"))
        self.assertEqual(rules["state_min_zoom"], check_state.STATE_MIN_ZOOM)

    def test_search_box(self):
        s = check_state.search_box
        box = [-101.37, 38.21, -99.84, 39.66]
        self.assertTrue(s([-101.38, 38.20, -99.83, 39.67], box)[0])
        self.assertTrue(s([-103.37, 36.21, -97.84, 41.66], box)[0])              # 2 degrees beyond every side
        self.assertFalse(s([-103.38, 38.21, -99.84, 39.66], box)[0])             # 2.01 beyond the west
        ok, n = s([-101.38, 38.20, -99.83, 42.17], box)                           # 2.51 beyond the north
        self.assertFalse(ok)
        self.assertEqual(2.51, n["beyond"]["north"])
        self.assertTrue(s([-100.87, 38.21, -99.84, 39.66], box)[0])              # 0.5 inside the west
        self.assertTrue(s([-101.37, 38.61, -99.84, 39.66], box)[0])              # 0.4 inside the south
        self.assertFalse(s([-100.86, 38.21, -99.84, 39.66], box)[0])             # 0.51 inside
        self.assertFalse(s([-100.0, 39.0, -100.0, 39.1], box)[0])                # far smaller than the state
        self.assertFalse(s([-100.5, 39.0, -100.5, 39.0], box)[0])                # one point
        self.assertFalse(s([-99.83, 38.20, -101.38, 39.67], box)[0])             # west and east swapped
        self.assertFalse(s(check_state.meta_box("90,-90,180,-180"), box)[0])
        # a state narrower than the inside margin: a malformed box still lies within the margins
        small = [-100.30, 39.00, -100.10, 39.15]
        self.assertTrue(s([-100.31, 38.99, -100.09, 39.16], small)[0])
        ok, n = s([-100.10, 39.00, -100.30, 39.15], small)                       # west and east swapped
        self.assertFalse(ok)
        self.assertFalse(n["is_box"])
        self.assertFalse(s([-100.20, 39.07, -100.20, 39.07], small)[0])          # one point
        self.assertFalse(s([-100.30, 39.15, -100.10, 39.00], small)[0])          # south and north swapped
        self.assertEqual([-101.38, 38.2, -99.83, 39.67], check_state.meta_box(META_BBOX))
        for bad in ("38.2,39.6,-101.3", "a,b,c,d", "38.2,nan,-101.3,-99.8", None):
            self.assertIsNone(check_state.meta_box(bad), bad)

    def test_routing_levels_and_graph_build(self):
        self.assertEqual((True, {"tiles_by_level": {"0": 1, "1": 1, "2": 2}, "missing_levels": []}),
                         check_state.tile_levels(INDEX))
        ok, n = check_state.tile_levels({"tiles": [t for t in INDEX["tiles"] if t["level"] != 2]})
        self.assertFalse(ok)
        self.assertEqual([2], n["missing_levels"])
        self.assertTrue(check_state.tile_levels({"tiles": INDEX["tiles"] + [{"path": "3/x.gph", "level": 3}]})[0])
        self.assertFalse(check_state.tile_levels({"tiles": []})[0])
        self.assertTrue(check_state.same_graph_build(GRAPH_BUILD, GRAPH_BUILD)[0])
        self.assertFalse(check_state.same_graph_build(GRAPH_BUILD, "991231-zz-v3.9.1-b2")[0])
        for empty in (None, "", "  ", 0, [], {}):
            self.assertFalse(check_state.same_graph_build(empty, empty)[0], repr(empty))
        self.assertFalse(check_state.same_graph_build(GRAPH_BUILD, None)[0])

    def test_found_by_name(self):
        f = check_state.found_by_name
        place = TOP
        near = {"title": TOP[0], "lat": 38.92, "lon": -100.64}
        far = {"title": TOP[0], "lat": 38.94, "lon": -100.633}                    # 3.1 km north
        other = {"title": "Quillan", "lat": 39.3, "lon": -100.12}
        other_near = {"title": "Skellmoor Mill", "lat": 38.915, "lon": -100.630}  # 0.4 km, another name
        self.assertTrue(f(place, [near])[0])
        self.assertTrue(f(place, [other, other, {**near, "title": "ostrevale township"}])[0])
        self.assertFalse(f(place, [far])[0])
        self.assertFalse(f(place, [other_near])[0])
        self.assertFalse(f(place, [other, other, other, near])[0])                # only the first 3 count
        self.assertFalse(f(place, [])[0])


# ------------------------------------------------------------------ check_state.py end to end
class CheckStateRun(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory(ignore_cleanup_errors=True)
        self.d = Path(self._tmp.name)
        self.table = self.d / "states.json"
        self.write_table(STATE)
        self.pack = self.d / "us-zz"
        self.pack.mkdir()
        self.write(self.pack / "manifest.json", MANIFEST)
        self.write(self.pack / "routing.json", INDEX)
        self.search = self.d / "search.sqlite"
        search_file(self.search)
        self.addresses = self.d / "addresses.sqlite"
        addresses_file(self.addresses)
        self.report = self.d / "routing-report.json"
        self.write(self.report, {"graph_build": GRAPH_BUILD, "states": ["zz"]})
        self.out = self.d / "out" / "state-zz.json"

    def tearDown(self):
        self._tmp.cleanup()

    @staticmethod
    def write(path: Path, data) -> None:
        path.write_text(json.dumps(data), encoding="utf-8")

    def write_table(self, entry: dict) -> None:
        self.write(self.table, {"format": "beamline-states/1", "states": {"zz": entry}})

    def argv(self, state="ZZ", routing_report=True) -> list[str]:
        return (["--table", str(self.table), "--state", state, "--pack", str(self.pack), "--search-db", str(self.search),
                 "--addresses-db", str(self.addresses), "--out", str(self.out)]
                + (["--routing-report", str(self.report)] if routing_report else []))

    def run_check(self, **kw):
        r = subprocess.run([sys.executable, str(BUILD / "check_state.py")] + self.argv(**kw), capture_output=True,
                           text=True, env=ENV, timeout=120)
        self.assertNotIn("Traceback", r.stderr)
        self.assertTrue(self.out.is_file(), r.stdout + r.stderr)
        return r.returncode, json.loads(self.out.read_text(encoding="utf-8")), r.stdout

    def run_in_process(self):
        with contextlib.redirect_stdout(io.StringIO()):
            code = check_state.main(self.argv())
        return code, json.loads(self.out.read_text(encoding="utf-8"))

    def assert_failed(self, names: list[str], **kw):
        code, rep, stdout = self.run_check(**kw)
        self.assertEqual(1, code, stdout)
        self.assertEqual(names, rep["failed"], stdout)
        self.assertFalse(rep["ok"])
        for name in names:
            self.assertIn(f"FAIL {name}", stdout)
        return {c["name"]: c for c in rep["checks"]}

    def assert_only_failed(self, name: str, **kw):
        return self.assert_failed([name], **kw)[name]

    def other_search_file(self, **kw) -> None:
        self.search = self.d / f"s{len(list(self.d.glob('s*.sqlite')))}.sqlite"
        search_file(self.search, **kw)

    def test_a_good_pack_passes(self):
        code, rep, stdout = self.run_check()
        self.assertEqual(0, code, stdout)
        self.assertTrue(rep["ok"])
        self.assertEqual(["search_counties", "search_top_place", "addresses_counties", "map_bounds", "map_zooms",
                          "routing_levels", "routing_graph_build", "search_bbox"], [c["name"] for c in rep["checks"]])
        self.assertEqual({"passed"}, {c["result"] for c in rep["checks"]}, stdout)
        by = {c["name"]: c["numbers"] for c in rep["checks"]}
        self.assertEqual(3, by["search_counties"]["pack"])
        self.assertEqual(TOP[0], by["search_top_place"]["found"])
        self.assertEqual([], by["addresses_counties"]["not_in_table"])     # 99007: a street, no house number
        self.assertEqual(str(self.pack / "routing.json"), rep["read"]["routing_index"])
        self.assertEqual("ZZ", rep["state"])

    def test_the_only_skip(self):
        code, rep, stdout = self.run_check(routing_report=False)
        self.assertEqual(0, code, stdout)
        self.assertEqual(["routing_graph_build"], rep["skipped"])
        self.assertIn("SKIP routing_graph_build  (no --routing-report given)", stdout)

    def test_no_routing_index_fails(self):
        (self.pack / "routing.json").unlink()
        failed = self.assert_only_failed("routing_levels")
        self.assertIn("no routing.json", failed["numbers"]["error"])

    def test_a_routing_level_that_is_no_number(self):
        self.write(self.pack / "routing.json", {**INDEX, "tiles": INDEX["tiles"] + [{"level": float("inf")}]})
        self.assertIn("OverflowError", self.assert_only_failed("routing_levels")["numbers"]["error"])

    def test_a_county_missing_from_search(self):
        self.other_search_file(places=PLACES + COUNTIES[:2])
        self.assertEqual({"pack": 2, "table": 3, "unorganized": 0, "need": 3},
                         self.assert_only_failed("search_counties")["numbers"])

    def test_one_county_three_times(self):
        self.other_search_file()
        con = sqlite3.connect(self.search)
        con.execute("UPDATE place SET osm = 'r900' WHERE place_type = 'county'")
        con.commit()
        con.close()
        self.assertEqual(1, self.assert_only_failed("search_counties")["numbers"]["pack"])

    def test_a_table_entry_without_counties(self):
        self.write_table({**STATE, "counties": []})
        self.assertIn("lists no county", self.assert_only_failed("search_counties")["numbers"]["error"])

    def test_a_state_whose_counties_are_all_unorganized(self):
        self.write_table({**STATE, "counties": ["001"], "counties_unorganized": ["001"]})
        self.other_search_file(places=PLACES)
        code, rep, stdout = self.run_check()
        self.assertEqual(0, code, stdout)
        self.assertEqual({"pack": 0, "table": 1, "unorganized": 1, "need": 0}, rep["checks"][0]["numbers"])

    def test_the_most_important_place_not_found_by_its_name(self):
        self.other_search_file(unsearchable=(TOP[0],))
        self.assert_only_failed("search_top_place")

    def test_another_place_near_it_found_under_its_name_is_not_it(self):
        # the most important place hidden; a place 0.4 km away carries its name as another name
        self.other_search_file(places=PLACES + [("Skellmoor Mill", "hamlet", 38.915, -100.630, 0.3, TOP[0])] + COUNTIES,
                               unsearchable=(TOP[0],))
        failed = self.assert_only_failed("search_top_place")
        self.assertEqual(["Skellmoor Mill"], failed["numbers"]["first_results"])

    def test_the_engine_is_asked_as_the_comma_probe_asks(self):
        calls = []

        class Engine:
            db = types.SimpleNamespace(close=lambda: None)

            def search(self, text, lat=None, lon=None, limit=None):
                calls.append((text, lat, lon, limit))
                return {"results": [{"title": TOP[0], "lat": TOP[1], "lon": TOP[2]}]}

        with mock.patch.object(check_state, "search_engine", lambda db: Engine()):
            code, rep = self.run_in_process()
        self.assertEqual(0, code)
        self.assertEqual([(TOP[0], None, None, 8)], calls)

    def test_an_error_of_the_search_code_fails_its_check(self):
        def broken(db):
            raise RuntimeError("an old search file")

        with mock.patch.object(check_state, "search_engine", broken):
            code, rep = self.run_in_process()
        self.assertEqual(1, code)
        self.assertEqual(["search_top_place"], rep["failed"])
        self.assertEqual("RuntimeError: an old search file", rep["checks"][1]["numbers"]["error"])

    def test_a_county_without_house_numbers(self):
        self.addresses = self.addresses.with_name("a2.sqlite")
        addresses_file(self.addresses, {**HOUSE_NUMBERS, "99005": "none"})
        self.assertEqual(["99005"], self.assert_only_failed("addresses_counties")["numbers"]["missing"])

    def test_bounds_too_far_in(self):
        self.write(self.pack / "manifest.json", {**MANIFEST, "bounds": [-101.35, 38.2145, -99.8432, 39.6512]})
        self.assert_only_failed("map_bounds")

    def test_bounds_that_are_not_four_numbers(self):
        for bad in (["-101.365", "38.2145", "-99.8432", "39.6512"], MANIFEST["bounds"] + [0],
                    [True, 38.2145, -99.8432, 39.6512]):
            self.write(self.pack / "manifest.json", {**MANIFEST, "bounds": bad})
            self.assertEqual("bounds is not four numbers", self.assert_only_failed("map_bounds")["numbers"]["error"])

    def with_map(self, **zooms) -> None:
        m = json.loads(json.dumps(MANIFEST))
        m["parts"]["map"].update(zooms)
        self.write(self.pack / "manifest.json", m)

    def test_a_map_that_starts_above_zoom_0_passes(self):
        self.with_map(min_zoom=1)
        code, rep, stdout = self.run_check()
        self.assertEqual(0, code, stdout)
        self.assertIn('PASS map_zooms  ({"pack": {"min_zoom": 1, "max_zoom": 14, "lanes_minzoom": 14, "top_zoom": 14}, '
                      '"expected": {"min_zoom": "0 to 8", "max_zoom": 14, "lanes_minzoom": 14, "top_zoom": 14}})', stdout)

    def test_other_zooms(self):
        self.with_map(min_zoom=1, max_zoom=15)
        self.assertEqual(15, self.assert_only_failed("map_zooms")["numbers"]["pack"]["max_zoom"])
        self.with_map(min_zoom=9)
        self.assertEqual(9, self.assert_only_failed("map_zooms")["numbers"]["pack"]["min_zoom"])

    def test_a_map_without_min_zoom(self):
        m = json.loads(json.dumps(MANIFEST))
        del m["parts"]["map"]["min_zoom"]
        self.write(self.pack / "manifest.json", m)
        self.assertIsNone(self.assert_only_failed("map_zooms")["numbers"]["pack"]["min_zoom"])

    def test_a_malformed_manifest_part_fails_its_check(self):
        self.write(self.pack / "manifest.json", {**MANIFEST, "parts": {**MANIFEST["parts"], "map": []}})
        self.assertIn("AttributeError", self.assert_only_failed("map_zooms")["numbers"]["error"])

    def test_a_routing_level_missing(self):
        self.write(self.pack / "routing.json", {**INDEX, "tiles": [t for t in INDEX["tiles"] if t["level"] != 1]})
        self.assertEqual([1], self.assert_only_failed("routing_levels")["numbers"]["missing_levels"])

    def test_another_graph_build(self):
        self.write(self.report, {"graph_build": "991231-zz-v3.9.1-b2"})
        self.assert_only_failed("routing_graph_build")

    def test_an_empty_graph_build_on_both_sides(self):
        m = json.loads(json.dumps(MANIFEST))
        m["parts"]["routing"]["graph_build"] = ""
        self.write(self.pack / "manifest.json", m)
        self.write(self.report, {"graph_build": ""})
        self.assert_only_failed("routing_graph_build")

    def test_a_search_box_too_wide(self):
        self.other_search_file(bbox="38.20000,39.67000,-103.50000,-99.83000")
        self.assertEqual(2.13, self.assert_only_failed("search_bbox")["numbers"]["beyond"]["west"])

    def test_a_search_box_that_is_no_box_or_too_small(self):
        for bad in ("39.00000,39.00000,-100.50000,-100.50000", "38.20000,39.67000,-99.83000,-101.38000",
                    "90,-90,180,-180", "39.00000,39.10000,-100.00000,-99.90000"):
            self.other_search_file(bbox=bad)
            self.assert_only_failed("search_bbox")

    def test_a_missing_file_fails_its_checks(self):
        self.addresses = self.d / "none.sqlite"
        failed = self.assert_only_failed("addresses_counties")
        self.assertIn("missing", failed["numbers"]["error"])

    def test_a_state_the_table_does_not_have(self):
        checks = self.assert_failed(["search_counties", "addresses_counties", "map_bounds", "search_bbox"], state="YY")
        self.assertIn("cannot be checked: the state table: LookupError", checks["search_counties"]["numbers"]["error"])
        self.assertEqual("YY", json.loads(self.out.read_text(encoding="utf-8"))["state"])

    def test_a_table_that_is_not_json(self):
        self.table.write_text("not a table", encoding="utf-8")
        self.assert_failed(["search_counties", "addresses_counties", "map_bounds", "search_bbox"])

    def test_no_manifest(self):
        (self.pack / "manifest.json").unlink()
        checks = self.assert_failed(["map_bounds", "map_zooms", "routing_graph_build"])
        self.assertIn("the manifest: FileNotFoundError", checks["map_zooms"]["numbers"]["error"])

    def test_a_table_entry_without_its_postal_code(self):
        self.write_table({k: v for k, v in STATE.items() if k != "usps"})
        code, rep, stdout = self.run_check()
        self.assertEqual(0, code, stdout)
        self.assertEqual("ZZ", rep["state"])


if __name__ == "__main__":
    unittest.main()
