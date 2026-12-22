"""Tests of tools/gauge/lights_count.py on a scripted engine, a made-up road and a made-up map.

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
import lights_count as L  # noqa: E402
import test_presets as P  # noqa: E402  (its scripted engine and its made-up answers)

R = L.R
LAT, LON = 40.5, -77.5              # where the made-up road begins; it runs east
DY = 1 / 111195.0                   # degrees of latitude in a metre, of longitude at LAT
DX = DY / math.cos(math.radians(LAT))
MAIN, SIDE = 1, 2                   # way ids


def at(east, north=0.0):
    return (LAT + north * DY, LON + east * DX)


def edge(end, node=False, road=False, junction=None, way=MAIN, **more):
    """One edge of a walk's answer: it ends at shape index [end] with a mark on the junction ([node]) or on the road
    ([road]); [junction]: how the other road there can be driven."""
    at_end = {"traffic_signal": node, **({"intersecting_edges": [{"driveability": junction}]} if junction else {})}
    return {"end_shape_index": end, "way_id": way, "traffic_signal": road, "end_node": at_end, **more}


def light(east, north=0.0, kind="junction", ways=(MAIN,)):
    lat, lon = at(east, north)
    return {"lat": lat, "lon": lon, "kind": kind, "ways": list(ways)}


class Walks(P.FakeActor):
    """The route is the straight road through [easts]; every walk of it answers [edges] (None: the walk fails)."""

    def __init__(self, easts, edges):
        super().__init__(lambda req: P.trip((1, 1.0), (4, 0.0), shape=P.R_encode([at(e) for e in easts])))
        self.edges, self.walks = edges, []

    def trace_attributes(self, s):
        q = json.loads(s)
        if "node.traffic_signal" not in q["filters"]["attributes"] or self.edges is None:
            raise RuntimeError("no match")
        self.walks.append(q)
        return json.dumps({"edges": self.edges})


def read(easts, edges):
    """(the line, its walk) of the straight road through [easts]."""
    line = L.Line([[at(e) for e in easts]])
    return line, L.read_walk(line, L.walk(Walks(easts, edges), line))


def counted(easts, edges, map_lights=(), pack=()):
    line, walked = read(easts, edges)
    return L.count_trip(line, walked, L.by_way(map_lights), lambda cells: [p for p in pack if L.cell(*p) in cells])


def lights(count, way):
    return sum(n for k, n in count.items() if k[:2] == (way, "lights"))


class Marks(unittest.TestCase):
    def lights_of(self, *gaps, **mark):
        """How many lights marks with these gaps between them make."""
        easts = [0.0, 100.0]
        for g in gaps:
            easts.append(easts[-1] + g)
        edges = [edge(i, **(mark or {"node": True})) for i in range(1, len(easts))] + [edge(len(easts))]
        return lights(counted([*easts, easts[-1] + 100.0], edges), "engine")

    def test_marks_under_30_m_apart_are_one_light(self):
        self.assertEqual(2, self.lights_of(10, 400), "three marks, two of them 10 m apart")
        self.assertEqual(3, self.lights_of(40, 400), "three marks, all of them farther apart")
        self.assertEqual(3, self.lights_of(10, 40, 400), "four marks 10 m, 40 m and 400 m apart")
        self.assertEqual(1, self.lights_of(20, 20, 20), "a wide crossing: each is under 30 m from the one before it")
        self.assertEqual((1, 2), (self.lights_of(29.9), self.lights_of(30.1)))

    def test_junction_marks_only_leave_the_marks_on_the_road_out(self):
        got = counted([0, 100, 500, 900, 1000], [edge(1, node=True), edge(2, road=True), edge(3, node=True, road=True), edge(4)])
        self.assertEqual((3, 2), (lights(got, "engine"), lights(got, "engine_junctions")))
        self.assertEqual((2, 1), (got["engine", "lights", "junction_mark"], got["engine", "lights", "road_mark"]))

    def test_the_arrival_is_no_light(self):
        got = counted([0, 500, 1000], [edge(1, node=True), edge(2, node=True)])
        self.assertEqual((1, 1), (lights(got, "engine"), lights(got, "app")))

    def test_the_walk_is_asked_as_the_app_asks_it(self):
        engine = Walks([0, 100, 200], [edge(2)])
        L.walk(engine, L.Line([[at(0), at(100), at(200)]]))
        (q,) = engine.walks
        self.assertEqual(("edge_walk", "auto", "include"), (q["shape_match"], q["costing"], q["filters"]["action"]))
        self.assertEqual([{"lat": a, "lon": b} for a, b in (at(0), at(100), at(200))], q["shape"])
        self.assertEqual(["edge.end_shape_index", "edge.traffic_signal", "node.traffic_signal", "edge.bridge", "edge.tunnel",
                          "edge.road_class", "node.intersecting_edge.driveability", "edge.way_id"], q["filters"]["attributes"])

    def test_each_leg_is_walked_alone_and_a_long_leg_in_pieces(self):
        far = [at(e) for e in (0, 100_000, 140_000, 200_000)]
        self.assertEqual([(0, 2), (2, 3), (4, 5)], L.stretches(L.Line([far, [far[-1], at(200_100)]])))
        many = L.Line([[at(e / 10) for e in range(12_002)]])
        self.assertEqual([(0, 12_000), (12_000, 12_001)], L.stretches(many))

    def test_a_walk_that_fails_is_told_from_a_road_without_lights(self):
        line = L.Line([[at(0), at(100)]])
        self.assertIsNone(L.walk(Walks([0, 100], None), line))
        self.assertIsNone(L.walk(Walks([0, 100], []), line))
        self.assertEqual(0, lights(counted([0, 100], [edge(1)]), "engine"))


class LongRoad:
    """An engine for a leg that is walked in pieces: a straight road through [easts], roads ending at the points [ends]
    (an index into the route), a light at those of [lit]. It answers as the real one: a piece that begins inside a road
    has [ahead] points of its own in front of the asked ones (the first point again, then points beside the road), so all
    its numbers are that many ahead; its last edge ends where the piece ends (at a road's end 5 m or less before it, if
    there is one), with the point there written twice, and has no light, but for [false_light]: the mark of the end of
    the road the piece ends inside of. Another road leaves from every road's end."""

    def __init__(self, easts, ends, lit=(), ahead=1, false_light=False):
        self.line = L.Line([[at(e) for e in easts]])
        self.ends, self.lit, self.ahead, self.false_light, self.walks = ends, lit, ahead, false_light, []

    def trace_attributes(self, s):
        q = json.loads(s)
        self.walks.append(q)
        points = [(p["lat"], p["lon"]) for p in q["shape"]]
        first = self.line.shape.index(points[0])
        last = first + len(points) - 1
        last = next((k for k in self.ends if first < k < last and self.line.along[last] - self.line.along[k] <= 5), last)
        ahead = self.ahead if first and first not in self.ends else 0
        front = [points[0], *((points[0][0] + n * 30 * DY, points[0][1]) for n in range(1, ahead))][:ahead]
        edges = [edge(k - first + ahead, node=k in self.lit, junction="both") for k in self.ends if first < k < last]
        edges.append(edge(last - first + ahead + 1, node=self.false_light and last not in self.ends, junction="both"))
        shape = {"shape": P.R_encode([*front, *points, points[-1]])} if "shape" in q["filters"]["attributes"] else {}
        return json.dumps({"edges": edges, **shape})

    def marks(self, pack=()):
        """What the app shows: [(the route's point it is nearest to, its kind)]."""
        got = L.app_marks(self.line, L.read_walk(self.line, L.walk(self, self.line)), lambda cells: [p for p in pack if L.cell(*p) in cells])
        return [(min(range(len(self.line.along)), key=lambda k: abs(self.line.along[k] - m)), kind) for m, kind in got]


class LongLegs(unittest.TestCase):
    """A leg of more than 150 km. The cases of RouteLightsTest."""
    EASTS = [0, 100_000, 149_000, 151_000, 151_400, 151_800, 152_200, 152_600, 160_000, 180_000, 200_000]
    CUT = 2         # the last point within 150 km
    MARK = "junction_mark"

    def test_a_piece_that_writes_its_first_point_twice_has_its_lights_at_their_own_points(self):
        road = LongRoad(self.EASTS, ends=[1, 3, 4, 6, 8], lit=[1, 3, 6])
        self.assertEqual([(1, self.MARK), (3, self.MARK), (6, self.MARK)], road.marks())
        self.assertEqual([(1, self.MARK), (3, self.MARK), (6, self.MARK)], road.marks(pack=[at(151_000), at(152_200)]),
                         "the packs' lights at the same junctions are the same lights")

    def test_a_piece_five_points_ahead_has_its_lights_at_their_own_points(self):
        self.assertEqual([(3, self.MARK), (4, self.MARK), (8, self.MARK)], LongRoad(self.EASTS, [1, 3, 4, 6, 8], lit=[3, 4, 8], ahead=5).marks())

    def test_a_light_at_the_cut_is_there_once(self):
        road = LongRoad(self.EASTS, ends=[1, self.CUT, 4], lit=[self.CUT])
        self.assertEqual([(self.CUT, self.MARK)], road.marks())
        self.assertEqual([(self.CUT, self.MARK)], road.marks(pack=[at(149_000)]))
        near = [0, 100_000, 149_998, 150_002, 150_006, *self.EASTS[3:]]
        self.assertEqual([(self.CUT, self.MARK), (5, self.MARK)], LongRoad(near, ends=[1, self.CUT, 5], lit=[self.CUT, 5]).marks(),
                         "with the next points only some metres on")
        unlit = LongRoad(self.EASTS, ends=[1, self.CUT, 4])
        self.assertEqual([(self.CUT, "pack")], unlit.marks(pack=[at(149_000, 15)]), "a junction at the cut is one for the packs' lights too")

    def test_a_cut_inside_a_road_has_no_light(self):
        self.assertEqual([(4, self.MARK)], LongRoad(self.EASTS, ends=[1, 4, 6], lit=[4], false_light=True).marks())

    def test_a_packs_light_on_the_road_the_cut_is_in_is_found(self):
        road = LongRoad(self.EASTS, ends=[1, 3, 4])
        for east, point in ((148_900, self.CUT), (149_100, self.CUT)):
            with self.subTest(east):
                self.assertEqual([(point, "pack")], road.marks(pack=[at(east, 1)]))

    def test_a_junction_driven_twice_has_a_light_each_time(self):
        there_and_back = [0, 100_000, 149_000, 151_000, 151_400, 151_800, 151_400, 151_000, 140_000]
        road = LongRoad(there_and_back, ends=[1, 3, 4, 6, 7], lit=[4, 6])
        got = L.read_walk(road.line, L.walk(road, road.line))
        self.assertEqual([4, 6], sorted(got.marks))

    def test_two_points_close_together_are_two(self):
        road = LongRoad([0, 100_000, 149_000, 151_000, 151_000.4, 160_000], ends=[1, 3], lit=[3])
        self.assertEqual([3], sorted(L.read_walk(road.line, L.walk(road, road.line)).marks))

    def test_only_a_piece_after_a_cut_is_asked_for_its_shape(self):
        road = LongRoad(self.EASTS, ends=[1, 3])
        L.walk(road, road.line)
        self.assertEqual([False, True], ["shape" in q["filters"]["attributes"] for q in road.walks])
        short = LongRoad([0, 100_000, 149_000], ends=[1], lit=[1])
        self.assertEqual([(1, self.MARK)], short.marks())
        self.assertEqual([(3, False)], [(len(q["shape"]), "shape" in q["filters"]["attributes"]) for q in short.walks])
        self.assertEqual([(1, "pack")], LongRoad([0, 100_000, 149_000], ends=[1]).marks(pack=[at(100_000), at(120_000)]),
                         "a road numbered past the leg's end is left out")


class AppsJoin(unittest.TestCase):
    """The mirror of RouteLights.build: the cases of RouteLightsTest on a made-up road."""

    def test_a_packs_light_counts_at_a_junction_not_60_m_beside_the_line(self):
        road = [0, 500, 1000], [edge(1, junction="both"), edge(2)]
        got = counted(*road, pack=[at(500, 15)])
        self.assertEqual((0, 1, 1), (lights(got, "engine"), lights(got, "app"), got["app", "lights", "pack"]))
        self.assertEqual(0, lights(counted(*road, pack=[at(500, 60)]), "app"))
        self.assertEqual(0, lights(counted(*road, pack=[at(300, 60)]), "app"))

    def test_a_packs_light_belongs_to_a_junction_within_20_m(self):
        road = [0, 500, 1000], [edge(1, junction="both"), edge(2)]
        self.assertEqual((1, 0), tuple(lights(counted(*road, pack=[at(500, north)]), "app") for north in (19.9, 20.1)))

    def test_a_packs_light_between_two_junctions_is_at_the_nearer(self):
        line, walked = read([0, 500, 524, 1000], [edge(1, junction="both"), edge(2, junction="both"), edge(3)])
        for east, junction in ((505, 500), (519, 524)):
            with self.subTest(east):
                self.assertEqual([(junction, "pack")], [(round(m), kind) for m, kind in L.app_marks(line, walked, lambda cells: [at(east)])])

    def test_the_join_follows_the_app(self):
        # the engine: a light at 100; junctions at 100, 300 and 500; the edge that ends at 900 is a bridge
        easts = [0, 100, 300, 500, 700, 900, 1000]
        edges = [edge(1, node=True, junction="both"), edge(2, junction="both"), edge(3, junction="forward"), edge(4, junction="none"),
                 edge(5, junction="both", bridge=True), edge(6)]
        cases = [("15 m from a junction: its light", at(300, 15), 300.0),
                 ("near a road that can only be driven out of", at(500, -15), 500.0),
                 ("30 m from a junction: another junction's", at(500, 30), None),
                 ("on the line between junctions", at(600, 1), 600.0),
                 ("10 m beside the line, no junction there", at(400, 10), None),
                 ("8 m from an edge's end that is no junction", at(700, 8), None),
                 ("on the line, but on a bridge", at(800), None),
                 ("at a junction at the bridge's end", at(900, 5), None),
                 ("the stop line of the engine's own light", at(88), None),
                 ("on the line 2 m before the arrival", at(998), None)]
        line, walked = read(easts, edges)
        for why, p, m in cases:
            with self.subTest(why):
                got = [x for x, kind in L.app_marks(line, walked, lambda cells: [p]) if kind == "pack"]
                self.assertEqual([] if m is None else [m], [round(x, 0) for x in got])
        asked = []
        every = L.app_marks(line, walked, lambda cells: asked.append(1) or [p for _, p, _ in cases if L.cell(*p) in cells])
        self.assertEqual([(100, "junction_mark"), (300, "pack"), (500, "pack"), (600, "pack")], [(round(m), k) for m, k in every])
        self.assertEqual(1, len(asked), "one read of the packs for the whole route")

    def test_no_light_on_a_tunnel_or_a_motorway(self):
        for more in ({"tunnel": True}, {"bridge": True}, {"road_class": "motorway"}):
            with self.subTest(more):
                got = counted([0, 500, 1000], [edge(1, junction="both", **more), edge(2, **more)], pack=[at(500, 5), at(700)])
                self.assertEqual(0, lights(got, "app"))

    def test_the_last_edges_end_is_a_stop_not_a_junction(self):
        got = counted([0, 500, 1000], [edge(1, junction="both")], pack=[at(500, 15)])
        self.assertEqual(0, lights(got, "app"))

    def test_a_light_far_along_a_long_piece_is_found(self):
        got = counted([0, 9000], [edge(1)], pack=[at(3000, 1)])
        self.assertEqual(1, lights(got, "app"), "every cell the piece passes is asked")


class OnTheMap(unittest.TestCase):
    ROAD = [0, 500, 1000], [edge(1), edge(2, way=SIDE)]

    def map_of(self, *map_lights):
        got = counted(*self.ROAD, map_lights=map_lights)
        return got["map", "junction"] + got["map", "road"]

    def test_only_lights_of_the_driven_ways_on_the_line_count(self):
        self.assertEqual(1, self.map_of(light(300)))
        self.assertEqual(0, self.map_of(light(300, ways=[9])), "a way the route does not drive")
        self.assertEqual((1, 0), (self.map_of(light(300, 4.5)), self.map_of(light(300, 5.5))), "5 m from the line")
        self.assertEqual(1, self.map_of(light(500, ways=[MAIN, SIDE, 9])), "one light where two driven ways meet")

    def test_a_light_on_a_bridge_above_does_not_count(self):
        self.assertEqual(0, self.map_of(light(700, ways=[9])), "a way that is not driven")
        self.assertEqual(0, self.map_of(light(700, ways=[MAIN])), "a driven way that crosses above, farther on, where it is not driven")

    def test_a_road_driven_twice_has_its_light_twice(self):
        line = L.Line([[at(e) for e in (0, 300, 600, 300, 0)]])
        walked = L.read_walk(line, L.walk(Walks([], [edge(i) for i in (1, 2, 3, 4)]), line))
        got = L.count_trip(line, walked, L.by_way([light(300)]), lambda cells: [])
        self.assertEqual((2, 2), (got["map", "junction"], got["map", "nodes"]))

    def test_found_and_not_in_the_map(self):
        easts = [0, 100, 500, 900, 1300, 1700, 2000]
        edges = [edge(1, node=True, junction="both"), edge(2, road=True), edge(3, node=True), edge(4, junction="both"), edge(5, road=True), edge(6)]
        on_map = [light(100), light(110), light(520, kind="road"), light(1300, kind="junction"), light(1500, kind="road"),
                  light(1690, kind="crossing"), light(105, kind="crossing"), light(1900, kind="crossing")]
        got = L.summary([{"outcome": "counted", "count": counted(easts, edges, on_map, pack=[at(1300, 10)])}])
        self.assertEqual({"lights": 4, "junction": 2, "road": 2, "nodes": 5}, got["map"], "110 is the light at 100")
        self.assertEqual({"lights": 2, "nodes": 3}, got["crossings"], "the crossing at 105 belongs to the light at 100")

        def of(way):
            w = got[way]
            return w["lights"], w["found"]["count"], w["found"]["n"], w["not_in_map"]["count"], w["not_in_map"]["n"], w["at_crossing"]
        self.assertEqual((4, 2, 4, 2, 4, 1), of("engine"), "900 is not in the map, 1700 is a crossing's")
        self.assertEqual((2, 1, 4, 1, 2, 0), of("engine_junctions"))
        self.assertEqual((5, 3, 4, 2, 5, 1), of("app"), "and the pack's light at 1300")
        kinds = got["app"]["found_by_kind"]
        self.assertEqual({"junction": (2, 2), "road": (1, 2), "crossing": (1, 2)}, {k: (v["count"], v["n"]) for k, v in kinds.items()})
        kinds = got["app"]["not_in_map_by_kind"]
        self.assertEqual({"junction_mark": (1, 2), "road_mark": (1, 2), "pack": (0, 1)}, {k: (v["count"], v["n"]) for k, v in kinds.items()})


class MapStep(unittest.TestCase):
    def test_kinds_of_the_maps_lights(self):
        nodes = [(1, {"highway": "traffic_signals"}), (2, {"highway": "traffic_signals"}), (3, {"highway": "traffic_signals"}),
                 (4, {"highway": "crossing", "crossing": "traffic_signals"}), (5, {"highway": "crossing", "crossing:signals": "yes"}),
                 (6, {"highway": "crossing", "crossing": "marked", "crossing:signals": "no"}), (7, {"highway": "traffic_signals"}),
                 (8, {"highway": "stop"}), (9, {"highway": "traffic_signals"})]
        ways = [(MAIN, "residential", [20, 1, 2, 3, 4, 5, 6, 8, 9]), (SIDE, "service", [30, 1]), (3, "residential", [3, 31]),
                (4, "footway", [32, 2, 33]), (5, "residential", [9, 34])]
        kept = {}
        for _ in range(2):      # a way on a state line is in both states' extracts
            L.add_extract(kept, ((i, tags, LAT, LON) for i, tags in nodes), ways)
        got = L.map_lights(kept)
        self.assertEqual([("junction", [MAIN, SIDE]), ("road", [MAIN, 4]), ("junction", [MAIN, 3]), ("crossing", [MAIN]),
                          ("crossing", [MAIN]), ("road", [MAIN, 5])], [(x["kind"], x["ways"]) for x in got],
                         "node 9: a road cut in two there is no junction; node 7 is on no road")


class Run(unittest.TestCase):
    EDGES = [edge(1, node=True, junction="both"), edge(2)]

    def setUp(self):
        (REPO / "data").mkdir(exist_ok=True)
        self.dir = Path(tempfile.mkdtemp(prefix="lights-count-test-", dir=REPO / "data"))
        self.addCleanup(shutil.rmtree, self.dir)

    def go(self, actor, *more, extracts=("exampleland.osm.pbf",), box=(LAT - 1, LAT + 1, LON - 1, LON + 1)):
        """run over three made-up trips (two town, one middle); the pack covers [box]."""
        places = {"p1": {"name": "Example Hall", "kind": "city_hall", "state": "XX", "lat": LAT, "lon": LON},
                  "p2": {"name": "Exampleton Library", "kind": "library", "state": "XX", "lat": at(1000)[0], "lon": at(1000)[1]}}
        trips = [{"id": f"trip-{n}", "from": "p1", "to": "p2", "class": c} for n, c in enumerate(("town", "middle", "town"))]
        (self.dir / "trips.json").write_text(json.dumps({"places": places, "trips": trips}))
        (self.dir / "map_lights.json").write_text(json.dumps({"format": L.FORMAT, "extracts": list(extracts), "lights": [light(500)]}))
        pack = self.dir / "search.sqlite"
        pack.unlink(missing_ok=True)
        with contextlib.closing(sqlite3.connect(pack)) as con:
            con.execute("CREATE TABLE meta(key TEXT, value TEXT)")
            con.executemany("INSERT INTO meta VALUES (?, ?)", [("bbox", ",".join(map(str, box))), ("osm_source", "maps/exampleland.osm.pbf")])
            con.execute("CREATE TABLE signal(cell INTEGER, lat REAL, lon REAL)")
            con.execute("INSERT INTO signal VALUES (?, ?, ?)", (L.cell(*at(700)), *at(700)))
            con.commit()
        said = io.StringIO()
        with mock.patch.object(L, "engine", lambda device: (actor, "made-up roads")), contextlib.redirect_stdout(said):
            self.assertEqual(0, L.main(["run", "--device", "none", "--search-pack", str(pack), "--osm", str(self.dir / "map_lights.json"),
                                        "--trips", str(self.dir / "trips.json"), "--out", str(self.dir / "out"), *more]))
        text = (self.dir / "out" / "RESULT.json").read_text()
        self.said = said.getvalue() + text
        return json.loads(text)

    def actor(self, edges=EDGES):
        return Walks([0, 500, 1000], edges)

    def test_sums_per_class_and_in_all(self):
        got = self.go(self.actor())["classes"]
        self.assertEqual({"all": 3, "town": 2, "middle": 1}, {k: v["trips"]["counted"] for k, v in got.items()})
        self.assertEqual({"all": (3, 3, 6), "town": (2, 2, 4), "middle": (1, 1, 2)},
                         {k: (v["map"]["lights"], v["engine"]["lights"], v["app"]["lights"]) for k, v in got.items()})
        self.assertEqual({"all", "town"}, set(self.go(self.actor(), "--class", "town")["classes"]))

    def test_the_result_holds_counts_only(self):
        self.go(self.actor())
        for word in ("Example", "trip-", "p1", "40.", "77."):
            self.assertNotIn(word, self.said)

    def test_a_trip_that_leaves_the_packs_is_left_out(self):
        got = self.go(self.actor(), box=(LAT - 1, LAT + 1, LON - 1, LON + 600 * DX))["classes"]["all"]
        self.assertEqual({"counted": 0, "outside": 3, "no_route": 0, "not_walked": 0}, got["trips"])
        self.assertEqual((0, 0), (got["map"]["lights"], got["engine"]["lights"]))

    def test_a_trip_that_cannot_be_walked_is_told(self):
        got = self.go(self.actor(edges=None))["classes"]["all"]
        self.assertEqual({"counted": 0, "outside": 0, "no_route": 0, "not_walked": 3}, got["trips"])

    def test_a_trip_without_a_route_is_told(self):
        actor = self.actor()
        actor.answer = lambda req: P.NO_PATH
        got = self.go(actor)["classes"]["all"]
        self.assertEqual({"counted": 0, "outside": 0, "no_route": 3, "not_walked": 0}, got["trips"])

    def test_the_map_must_hold_the_packs_extract(self):
        with self.assertRaisesRegex(SystemExit, "another extract"):
            self.go(self.actor(), extracts=("elsewhere.osm.pbf",))

    def test_a_file_that_is_no_map_is_refused(self):
        other = self.dir / "other.json"
        other.write_bytes(b"\x00\xff\xfe extract")
        with self.assertRaisesRegex(SystemExit, "map step"):
            L.load_map(other)


if __name__ == "__main__":
    unittest.main()
