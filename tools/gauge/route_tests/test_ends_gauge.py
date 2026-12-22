"""Tests of tools/gauge/ends_gauge.py on a scripted engine, made-up addresses and a made-up map.

They import packbuilder/routing/route_lib.py, so they need the routing Python (3.12 with the pinned engine
package); no road data, nothing on the network. Test folders are made under the repository's git-ignored data/
folder (the gauge writes nowhere else) and removed at the end.

    <routing Python> -B -m unittest discover -s tools/gauge/route_tests -v
"""
import contextlib
import io
import json
import math
import shutil
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "packbuilder" / "routing"))
sys.path.insert(0, str(REPO / "tools" / "gauge"))
import ends_gauge as E  # noqa: E402
import test_presets as P  # noqa: E402  (its scripted engine and its made-up answers)

R = E.R
CASES = REPO / "android" / "routing" / "testdata" / "stop_ties_cases.json"
LAT, LON = 40.5, -77.5              # the made-up house; its street runs east-west 60 m north of it
DY = 1 / 111195.0                   # degrees of latitude in a metre, of longitude at LAT
DX = DY / math.cos(math.radians(LAT))
RIGHT_SIDE, LEFT_SIDE = 5, 6        # the engine's arrival types


def row(kind="address", title="155 Example Street", accuracy="point", north=0.0, **more):
    town = "Exampleton, PA 00000" if kind == "address" else "Exampleton, Pennsylvania"
    return {"title": title, "subtitle": town, "kind": kind, "accuracy": accuracy, "locality_match": None,
            "state_mismatch": False, "lat": LAT + north * DY, "lon": LON, **more}


def truth(cid, number="155", **more):
    return {"id": cid, "number": number, "street_key": "example st", "lat": LAT, "lon": LON, **more}


def line(north, west=-200.0, east=200.0):
    """An east-west line [north] metres north of the house, drawn from [west] to [east]."""
    return [[LAT + north * DY, LON + west * DX], [LAT + north * DY, LON + east * DX]]


class Roads(P.FakeActor):
    """Every route ends at the point asked, over Example Avenue, [last] and an unnamed road of class [road_class]
    and use [use]. The address probe finds "Example Street" [street_m] north of the house."""

    def __init__(self, arrive=RIGHT_SIDE, last="Example Street", road_class="residential", use="road", probe=True, side_s=None,
                 street_m=60.0):
        super().__init__(self.answer_route)
        self.arrive, self.last, self.road_class, self.use, self.side_s = arrive, last, road_class, use, side_s
        self.probe, self.street_m = probe, street_m

    def answer_route(self, req):
        a, b = req["locations"][0], req["locations"][-1]
        sided = "preferred_side" in b
        arrive = RIGHT_SIDE if sided and self.side_s is not None else self.arrive
        t = P.trip((1, 1.0), (10, 0.3), (arrive, 0.0), time=600.0 + (self.side_s or 0.0) * sided,
                   shape=P.R_encode([(a["lat"], a["lon"]), (b["lat"], b["lon"])]))
        t["trip"]["legs"][0]["maneuvers"][1]["street_names"] = ["US 0"]   # the one name all roads of the instruction share
        return t

    def trace_attributes(self, s):
        q = json.loads(s)
        if q["shape_match"] == "edge_walk":
            return json.dumps({"edges": [{"names": ["Example Avenue"], "use": "road", "road_class": "tertiary"},
                                         {"names": [self.last, "US 0"], "use": "road", "road_class": "tertiary"},
                                         {"use": self.use, "road_class": self.road_class}]})
        if not self.probe:
            raise RuntimeError("no match")
        return json.dumps({"shape": P.R_encode(line(self.street_m)), "edges": [
            {"names": ["Example Street"], "road_class": "residential", "use": "road", "begin_shape_index": 0, "end_shape_index": 1}]})


class Gauge(unittest.TestCase):
    def setUp(self):
        (REPO / "data").mkdir(exist_ok=True)
        self.dir = Path(tempfile.mkdtemp(prefix="ends-gauge-test-", dir=REPO / "data"))
        self.addCleanup(shutil.rmtree, self.dir)

    def files(self, truths, outs, streets=None):
        """The address gauge's files of a made-up draw and run, and the made-up pack's search file."""
        pack = self.dir / "pack"
        pack.mkdir(exist_ok=True)
        if not (pack / "search.sqlite").exists():
            with contextlib.closing(sqlite3.connect(pack / "search.sqlite")) as con:
                con.execute("CREATE TABLE entry(id INTEGER PRIMARY KEY, kind INTEGER, name TEXT)")
                con.executemany("INSERT INTO entry(kind, name) VALUES (?, ?)", [
                    (2, "Example Street"), (2, "5th Street"), (2, "100 Example Lane"), (2, "100 Example Lane"), (2, "7 B"), (3, "84 Example")])
                con.commit()
        (self.dir / "truth-C.jsonl").write_text("".join(json.dumps(t) + "\n" for t in truths))
        (self.dir / "out-C.jsonl").write_text("".join(json.dumps(o) + "\n" for o in outs))
        (self.dir / "run.json").write_text(json.dumps({"sets": {"C": {
            "app": "kept", "pack": str(pack), "pack_version": "1", "seed": 7}}}))
        if streets is not None:
            (self.dir / "streets.json").write_text(json.dumps(E.near_ways(streets, truths)))
        return ["--device", "none", "--truth", str(self.dir / "truth-C.jsonl"), "--rows", str(self.dir / "out-C.jsonl"),
                "--seed", "3"] + (["--osm", str(self.dir / "streets.json")] if streets is not None else [])

    def go(self, *args):
        said = io.StringIO()
        with contextlib.redirect_stdout(said):
            self.assertEqual(0, E.main([str(a) for a in args]))
        return said.getvalue()

    def run_gauge(self, actor, rows, streets=None, out="run", report=True, **house):
        """[rows] as the first rows of as many addresses, planned on [actor]: the RESULT.json."""
        truths = [truth(f"C{i}", **house) for i in range(len(rows))]
        args = self.files(truths, [{"id": f"C{i}", "rows": [r]} for i, r in enumerate(rows)], streets)
        with mock.patch.object(E, "engine", lambda device: (actor, "made-up roads")):
            self.said = self.go("run", *args, "--out", self.dir / out)
        if not report:
            return None
        self.said += self.go("report", "--run", self.dir / out)
        return json.loads((self.dir / out / "RESULT.json").read_text())

    def ends(self, out="run"):
        return [json.loads(s) for s in (self.dir / out / "ends.jsonl").read_text().splitlines()]


class Forms(unittest.TestCase):
    def test_stop_tie_follows_the_case_file(self):
        cases = json.loads(CASES.read_text(encoding="utf-8"))["cases"]
        self.assertGreater(len(cases), 50)
        for c in cases:
            with self.subTest(c["place"]):
                self.assertEqual({k: c[k] for k in ("street", "map_point", "poi")}, E.stop_tie(c["place"]))

    def test_forms_differ_today(self):
        house = row("street")
        tapped, saved = E.location(E.tapped(house)), E.location(E.saved(house))
        self.assertEqual({"lat": LAT, "lon": LON}, tapped, "the second line of a street's house row names no street")
        self.assertEqual({"lat": LAT, "lon": LON, R.STREET_KEY: "Example Street"}, saved)
        address = row("address")
        self.assertEqual(saved, E.location(E.tapped(address)), "an address row names its street in its title")
        self.assertEqual(saved, E.location(E.saved(address)))

    def test_a_saved_place_keeps_six_decimals(self):
        house = row(lat=40.12345678)
        self.assertEqual((40.12345678, 40.123457), (E.tapped(house)["lat"], E.saved(house)["lat"]))

    def test_a_map_point_and_a_business_are_told_to_the_planner(self):
        place = {**E.tapped(row()), "source": "MAP_PIN"}
        self.assertEqual({"lat": LAT, "lon": LON, R.TIE_KEY: "none"}, E.location(place))
        self.assertEqual({"lat": LAT, "lon": LON, R.STREET_KEY: "Example Street", R.POI_KEY: True},
                         E.location({**place, "source": "MAP_POI"}))


class Counts(Gauge):
    def test_one_address_counts_within_5_m(self):
        r = self.run_gauge(Roads(), [row("address"), row("street"), row("street")])["rows"]
        self.assertEqual((1, 3), (r["all"]["one_address"]["count"], r["all"]["one_address"]["n"]))
        self.assertEqual((1, 1), (r["address_row"]["one_address"]["count"], r["address_row"]["addresses"]))
        self.assertEqual((0, 2), (r["street_row"]["one_address"]["count"], r["street_row"]["addresses"]))
        self.assertAlmostEqual(60.0, r["all"]["largest_apart_m"], delta=0.5)
        self.assertEqual(0.0, r["address_row"]["largest_apart_m"])
        for metres, same in ((4.9, 1), (5.1, 0)):
            recs = self.ends()[:1]
            end = recs[0]["saved"]["end"]
            recs[0]["tapped"]["end"] = [end[0] + metres * DY, end[1]]
            self.assertEqual(same, E.summary(recs, False)["one_address"]["count"], metres)

    def test_an_address_without_its_house_first_is_left_out_and_counted(self):
        other = row(title="157 Example Street")
        r = self.run_gauge(Roads(), [row(), other, row(accuracy="street"), row(north=200.0)])
        self.assertEqual({"drawn": 4, "without_answer": 0, "other_first_row": 3, "right_house": 1}, r["addresses"])
        self.assertEqual(1, r["rows"]["all"]["addresses"])

    def test_the_street_point_counts(self):
        f = self.run_gauge(Roads(), [row("street")])["rows"]["all"]
        for key, tapped, saved in (("names_street", 0, 1), ("street_end_offered", 0, 1), ("over_50_m", 0, 1),
                                   ("on_its_street", 1, 1), ("freeway_end", 0, 0)):
            self.assertEqual((tapped, saved), (f["tapped"][key]["count"], f["saved"][key]["count"]), key)
        g = self.run_gauge(Roads(last="Example Avenue", road_class="motorway", probe=False), [row("street")])["rows"]["all"]
        for key, both in (("on_its_street", 0), ("street_end_offered", 0), ("freeway_end", 1)):
            self.assertEqual((both, both), (g["tapped"][key]["count"], g["saved"][key]["count"]), key)
        ramp = self.run_gauge(Roads(road_class="motorway", use="ramp"), [row()])["rows"]["all"]["saved"]["freeway_end"]
        self.assertEqual((0, 1), (ramp["count"], ramp["n"]), "a ramp is not the main line")

    def test_another_spelling_of_the_street_is_the_street(self):
        self.assertEqual(1, self.run_gauge(Roads(last="EXAMPLE ST"), [row()])["rows"]["all"]["saved"]["on_its_street"]["count"])

    def test_estimates_say_the_side_and_the_distance(self):
        r = self.run_gauge(Roads(arrive=LEFT_SIDE), [row(accuracy="interpolated"), row()])["rows"]["address_row"]
        e = r["tapped"]["estimates"]
        self.assertEqual((1, 0, 1, 0), (e["n"], e["right"], e["left"], e["no_side"]))
        self.assertAlmostEqual(60.0, e["end_to_estimate_m"]["middle"], delta=0.5)

    def test_the_arrival_side_costs_the_kept_route_over_the_first(self):
        for side_s, kept, extra in ((25.0, 1, 25.0), (61.0, 0, 0.0)):
            with self.subTest(side_s):
                a = self.run_gauge(Roads(arrive=LEFT_SIDE, side_s=side_s), [row()])["rows"]["all"]["saved"]["arrival_side"]
                self.assertEqual((1, kept, extra, 0), (a["asked"], a["side_kept"], a["extra_s"]["largest"], a["over_limit"]))
        self.assertEqual(0, self.run_gauge(Roads(), [row()])["rows"]["all"]["saved"]["arrival_side"]["asked"])
        rec = self.ends()[0]
        for extra, over in ((60.0, 0), (61.0, 1)):
            rec["saved"]["extra_s"] = extra
            self.assertEqual(over, E.form_summary([rec], "saved", False)["arrival_side"]["over_limit"], extra)

    def test_an_address_without_a_route_is_counted(self):
        a = Roads()
        a.answer = lambda req: P.NO_PATH
        r = self.run_gauge(a, [row()])["rows"]["all"]
        self.assertEqual((0, 1, 0), (r["saved"]["planned"], r["saved"]["failed"], r["one_address"]["n"]))

    def test_street_names_that_begin_with_a_number(self):
        self.assertEqual({"count": 1, "n": 4, "pct": 25.0}, self.run_gauge(Roads(), [row()])["street_names"])

    def test_the_origin_is_the_seeds_and_2_to_10_km_away(self):
        far = [R.haversine_m(E.origin(3, truth(f"C{i}")), (LAT, LON)) / 1000 for i in range(300)]
        self.assertTrue(2.0 <= min(far) < 2.5 and 9.5 < max(far) <= 10.001, (min(far), max(far)))
        self.assertEqual(E.origin(3, truth("C1")), E.origin(3, truth("C1")))
        self.assertNotEqual(E.origin(3, truth("C1")), E.origin(4, truth("C1")))
        a = Roads()
        self.run_gauge(a, [row()], report=False)
        self.assertEqual(1, len({json.dumps(q["locations"][0]) for q in a.requests}), "both forms leave from one origin")


def way(name, north, oneway=False, **more):
    return {"names": [name], "oneway": oneway, "line": line(north, **more)}


class WithTheMap(Gauge):
    def the_map(self, streets, actor=None, rows=None):
        r = self.run_gauge(actor or Roads(), rows or [row("street")], streets)["rows"]["all"]
        return r["tapped"]["map"], r["saved"]["map"]

    def test_the_end_against_the_streets_geometry(self):
        tapped, saved = self.the_map([way("Example St", 60.0), way("Example Avenue", 1.0)])
        self.assertEqual((0, 1), (tapped["within_15_m"]["count"], saved["within_15_m"]["count"]))
        self.assertAlmostEqual(60.0, tapped["end_to_street_m"]["middle"], delta=0.5)
        self.assertAlmostEqual(0.0, saved["end_to_street_m"]["middle"], delta=0.5)

    def test_no_named_street_end_is_split(self):
        def split(m):
            return tuple(m[k]["count"] for k in ("no_such_street", "not_matched", "matched"))
        unseen = Roads(probe=False)
        self.assertEqual((0, 1, 0), split(self.the_map([way("Example Street", 60.0)], unseen)[1]))
        self.assertEqual((1, 0, 0), split(self.the_map([way("Example Avenue", 60.0)], unseen)[1]))
        self.assertEqual((1, 0, 0), split(self.the_map([way("Example Street", 310.0)], unseen)[1]), "farther than 300 m")
        self.assertEqual((0, 0, 1), split(self.the_map([way("Example Street", 60.0)])[1]))

    def test_a_divided_road_and_the_line_with_the_house_on_its_left(self):
        # east on the line 40 m north has the house on its right, west on the line 55 m north has it on its left
        near, far = way("Example Street", 40.0, True), way("Example Street", 55.0, True, west=200.0, east=-200.0)
        for streets, n, left in (([near, far], 1, 1), ([near, way("Example Street", 75.0, True, west=200.0, east=-200.0)], 0, 0),
                                 ([near, way("Example Street", 55.0)], 0, 0), ([near, {**far, "names": ["Example Avenue"]}], 0, 0)):
            got = self.the_map(streets)[1]["divided_house_on_left"]
            self.assertEqual((left, n), (got["count"], got["n"]))
        for street_m, where in ((41.0, "on the near line"), (80.0, "on neither line, nearer to the far one")):
            got = self.the_map([near, far], Roads(street_m=street_m))[1]["divided_house_on_left"]
            self.assertEqual((0, 1), (got["count"], got["n"]), f"the end lies {where}")

    def test_without_the_map_nothing_is_said_about_it(self):
        self.assertNotIn("map", self.run_gauge(Roads(), [row()])["rows"]["all"]["saved"])

    def test_a_streets_file_serves_a_part_of_its_draw(self):
        whole = [truth("C0"), truth("C1", lat=LAT + 0.5)]
        self.files(whole, [], [way("Example Street", 60.0)])
        self.assertEqual({"C1": []}, E.load_streets(self.dir / "streets.json", whole[1:]))

    def test_a_streets_file_of_another_draw_is_refused(self):
        args = self.files([truth("C0")], [{"id": "C0", "rows": [row()]}])
        for other in (truth("X"), truth("C0", lat=LAT + 0.01)):   # another draw gives the same ids to other houses
            (self.dir / "streets.json").write_text(json.dumps(E.near_ways([way("Example Street", 60.0)], [other])))
            with self.subTest(other["id"]), self.assertRaisesRegex(SystemExit, "another draw"):
                E.main(["run", *args, "--osm", str(self.dir / "streets.json"), "--out", str(self.dir / "run")])
        (self.dir / "map.osm.pbf").write_bytes(b"\x00\xff")
        with self.assertRaisesRegex(SystemExit, "streets step"):
            E.main(["run", *args, "--osm", str(self.dir / "map.osm.pbf"), "--out", str(self.dir / "run")])


class Files(Gauge):
    def test_report_holds_no_place(self):
        r = self.run_gauge(Roads(), [row(accuracy="interpolated"), row("street")], [way("Example Street", 60.0)])
        said = self.said + self.go("compare", self.dir / "run", self.dir / "run")
        kept = json.dumps(r) + (self.dir / "run" / "run.json").read_text() + said
        for private in ("Example", "Exampleton", "C0", "C1", "155", "40.5", "77.5", str(self.dir)):
            self.assertNotIn(private, kept)

    def test_a_missing_column_is_named(self):
        good_row = row()
        for what, key in (("draw", "street_key"), ("run", "rows"), ("first row", "accuracy")):
            t, o = truth("C0"), {"id": "C0", "rows": [dict(good_row)]}
            {"draw": t, "run": o, "first row": o["rows"][0]}[what].pop(key)
            args = self.files([t], [o])
            with self.subTest(key), self.assertRaisesRegex(SystemExit, f"{what}.*'{key}'"):
                E.main(["run", *args, "--out", str(self.dir / "run")])
        args = self.files([truth("C0")], [{"id": "C0", "rows": [row()]}])
        (self.dir / "run.json").write_text(json.dumps({"sets": {"C": {"app": "kept", "pack_version": "1", "seed": 7}}}))
        with self.assertRaisesRegex(SystemExit, "run.json.*'pack'"):
            E.main(["run", *args, "--out", str(self.dir / "run")])

    def test_out_must_be_under_data(self):
        args = self.files([truth("C0")], [{"id": "C0", "rows": [row()]}])
        for cmd in (["run", *args], ["streets", "--osm", "none", "--truth", str(self.dir / "truth-C.jsonl")]):
            with self.assertRaisesRegex(SystemExit, "refused"):
                E.main([*cmd, "--out", str(REPO / "tools" / "gauge" / "ends-out")])
        self.assertFalse((REPO / "tools" / "gauge" / "ends-out").exists())
        with self.assertRaisesRegex(SystemExit, "run.json would be written over"):
            E.main(["run", *args, "--out", str(self.dir)])

    def test_compare_pairs_the_same_addresses(self):
        self.run_gauge(Roads(probe=False), [row("street"), row("address")], out="a", report=False)
        self.run_gauge(Roads(), [row("street"), row("address"), row("address")], out="b", report=False)
        c = E.compare(self.dir / "a", self.dir / "b")
        self.assertEqual(2, c["all"]["addresses"])
        self.assertEqual({"came": 0, "went": 1}, c["street_row"]["one_address"])
        self.assertEqual({"came": 1, "went": 0}, c["street_row"]["saved"]["street_end_offered"])
        self.assertEqual((0, 1, 1), (c["street_row"]["tapped"]["moved"], c["street_row"]["saved"]["moved"], c["address_row"]["tapped"]["moved"]))
        info = json.loads((self.dir / "b" / "run.json").read_text())
        (self.dir / "b" / "run.json").write_text(json.dumps({**info, "seed": 4}))
        with self.assertRaisesRegex(SystemExit, "seed"):
            E.compare(self.dir / "a", self.dir / "b")

    def test_compare_refuses_two_draws(self):
        self.run_gauge(Roads(), [row()], out="a", report=False)
        self.run_gauge(Roads(), [row(lat=LAT + 0.01)], out="b", report=False, lat=LAT + 0.01)
        with self.assertRaisesRegex(SystemExit, "another draw"):
            E.compare(self.dir / "a", self.dir / "b")


class Streets(unittest.TestCase):
    def test_only_the_streets_around_an_address_are_kept(self):
        got = E.near_ways([way("Example Street", 60.0), way("Far Street", 700.0), way("Example Avenue", -590.0)],
                          [truth("A"), truth("B", lat=LAT + 0.5), truth("C")])
        self.assertEqual(["Example Street", "Example Avenue"], [w["names"][0] for w in got["ways"]])
        self.assertEqual({"A": [0, 1], "B": [], "C": [0, 1]}, got["near"])
        self.assertEqual({"A": [LAT, LON], "B": [LAT + 0.5, LON], "C": [LAT, LON]}, got["house"])

    def test_the_names_and_the_direction_of_a_way(self):
        pts = [[1.0, 2.0], [3.0, 4.0]]
        self.assertEqual({"names": ["Example Street", "US 0", "PA 0"], "oneway": True, "line": pts},
                         E.way_of({"highway": "primary", "name": "Example Street", "ref": "US 0;PA 0", "oneway": "yes"}, pts))
        self.assertEqual(pts[::-1], E.way_of({"highway": "primary", "name": "Example Street", "oneway": "-1"}, pts)["line"])
        self.assertFalse(E.way_of({"highway": "residential", "name": "Example Street"}, pts)["oneway"])
        for tags in ({"highway": "residential"}, {"highway": "footway", "name": "Example Path"}):
            self.assertIsNone(E.way_of(tags, pts))


if __name__ == "__main__":
    unittest.main()
