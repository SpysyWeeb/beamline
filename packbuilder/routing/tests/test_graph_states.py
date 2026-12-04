"""The routing builder's rules that need neither osmium nor Valhalla (graph_states.py): the states
from the state table, the graph's name, the boundary relations, the merge command, each state's cut
on its own, the build report, the shared tiles and the pair check.

    python3 -m unittest discover -s packbuilder/routing/tests      (repo root)

The states, boxes and tile paths here are made up, except where the state table itself is read.
"""
from __future__ import annotations

import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import graph_states as G  # noqa: E402

# The relations fetch_boundaries.py listed by hand before the state table: PA, OH, their neighbours, the US.
EARLIER_RELATIONS = {162109, 162061, 61320, 224951, 162110, 162112, 162068, 161655, 161816, 165789, 148838}


def quiet(fn, *a, **kw):
    with contextlib.redirect_stdout(io.StringIO()):
        return fn(*a, **kw)


class StateTable(unittest.TestCase):
    def setUp(self):
        self.table = G.state_table()

    def test_the_table_has_the_50_states_and_dc(self):
        self.assertEqual(len(self.table), 51)
        self.assertIn("dc", self.table)

    def test_every_key_of_the_table_is_accepted(self):
        got = G.routing_states(",".join(self.table), self.table)
        self.assertEqual(got, {k: e["slug"] for k, e in self.table.items()})

    def test_the_order_given_is_kept(self):
        got = G.routing_states(" pa, oh ,ca", self.table)
        self.assertEqual(list(got), ["pa", "oh", "ca"])
        self.assertEqual(got["pa"], self.table["pa"]["slug"])

    def test_a_key_not_in_the_table_or_none_is_refused(self):
        with self.assertRaises(SystemExit) as cm:
            G.routing_states("pa,xx", self.table)
        self.assertIn("xx", str(cm.exception.code))
        for empty in ("", " , "):
            with self.assertRaises(SystemExit):
                G.routing_states(empty, self.table)


class GraphName(unittest.TestCase):
    def test_up_to_three_states_are_named_by_their_keys(self):
        self.assertEqual(G.graph_name(["pa"]), "pa")
        self.assertEqual(G.graph_name(["pa", "oh"]), "pa-oh")
        self.assertEqual(G.graph_name(["pa", "oh", "ca"]), "pa-oh-ca")
        self.assertEqual(G.graph_name({"pa": "x", "oh": "y"}), "pa-oh")  # the keys of a {key: slug} map

    def test_more_than_three_states_are_named_by_their_count(self):
        self.assertEqual(G.graph_name(["pa", "oh", "ca", "ny"]), "us4")
        self.assertEqual(G.graph_name(list(G.state_table())), "us51")


class Relations(unittest.TestCase):
    def test_every_state_of_the_table_and_the_country(self):
        table = G.state_table()
        rel = G.boundary_relations(table)
        self.assertEqual(len(rel), 52)
        self.assertEqual(set(rel), {e["osm_relation"] for e in table.values()} | {148838})
        self.assertEqual(list(rel)[-1], 148838)
        self.assertEqual(rel[148838], "United States")
        self.assertLessEqual(EARLIER_RELATIONS, set(rel))

    def test_a_made_up_table(self):
        table = {"xa": {"osm_relation": 11, "name": "Alpha"}, "xb": {"osm_relation": 12, "name": "Beta"}}
        self.assertEqual(G.boundary_relations(table), {11: "Alpha", 12: "Beta", 148838: "United States"})


class MapTime(unittest.TestCase):
    def test_a_map_time_and_what_is_not_one(self):
        self.assertTrue(G.is_map_time("2026-11-29T21:20:59Z"))
        for v in ("2026-11-29", "2026-11-29T21:20:59", "data/osm/alpha-261129.osm.pbf", "", "x2026-11-29T21:20:59Z"):
            self.assertFalse(G.is_map_time(v), v)

    def test_a_date_that_does_not_exist_is_refused(self):
        for v in ("2026-13-29T21:20:59Z", "2026-02-30T21:20:59Z", "2026-11-29T24:00:00Z"):
            self.assertFalse(G.is_map_time(v), v)

    def test_digits_other_than_ascii_are_refused(self):
        self.assertFalse(G.is_map_time("\uff12\uff10\uff12\uff16-11-29T21:20:59Z"))  # full-width digits

    def test_text_after_the_z_is_refused(self):
        for v in ("2026-11-29T21:20:59Z junk", "2026-11-29T21:20:59Zx", "2026-11-29T21:20:59Z\n"):
            self.assertFalse(G.is_map_time(v), repr(v))


class MergeCommand(unittest.TestCase):
    def test_osmium_merge_of_the_extracts(self):
        out, a, b = Path("/w/alpha-beta.merged.osm.pbf"), Path("/w/alpha.osm.pbf"), Path("/w/beta.osm.pbf")
        with mock.patch("shutil.which", return_value="/usr/bin/osmium") as which:
            cmd = G.merge_command(out, [a, b])
        which.assert_called_once_with("osmium")
        self.assertEqual(cmd, ["/usr/bin/osmium", "merge", "--verbose", "--overwrite", "--output", out, a, b])

    def test_without_osmium_one_line_names_the_package(self):
        with mock.patch("shutil.which", return_value=None), self.assertRaises(SystemExit) as cm:
            G.merge_command(Path("/w/m.osm.pbf"), [Path("/w/a.osm.pbf"), Path("/w/b.osm.pbf")])
        msg = str(cm.exception.code)
        self.assertIn("osmium-tool", msg)
        self.assertNotIn("\n", msg)


def manifest(state: str, tiles: dict[str, str], build: str = "261130-xa-xb-xc-v3.9.1-b7") -> dict:
    """A made-up pack manifest: tiles {path: sha256}, every tile 100 bytes."""
    return {"state": state, "graph_build": build,
            "tiles": [{"path": p, "level": int(p.split("/")[0]), "bytes": 100, "sha256": s} for p, s in tiles.items()]}


class Cuts(unittest.TestCase):
    """cut_states with a stand-in cut function (build.make_pack needs Valhalla)."""

    def setUp(self):
        self.packs = Path(tempfile.mkdtemp(prefix="routing-cuts-"))
        self.addCleanup(shutil.rmtree, self.packs, True)

    def cutter(self, failing: dict[str, Exception], builds: dict[str, str] | None = None):
        def cut(state):
            out = self.packs / state
            out.mkdir(parents=True, exist_ok=True)
            (out / f"routing-{state}.tar").write_bytes(b"half")  # written before the failure
            if state in failing:
                raise failing[state]
            (out / "manifest.json").write_text("{}")
            return {"tiles": 2, "tar_bytes": 2048, "levels": {"0": {"tiles": 1, "bytes": 100}, "2": {"tiles": 1, "bytes": 100}},
                    "graph_build": (builds or {}).get(state, "261130-xa-xb-xc-v3.9.1-b7"), "returncode": 0}
        return cut

    def test_one_failing_cut_of_three_costs_its_state_only(self):
        cuts = quiet(G.cut_states, ["xa", "xb", "xc"],
                     self.cutter({"xb": RuntimeError("valhalla_build_extract failed for xb, see logs/extract_xb.log")}),
                     self.packs)
        self.assertEqual(list(cuts), ["xa", "xb", "xc"])
        self.assertEqual([cuts[s]["cut"] for s in cuts], ["ok", "failed", "ok"])
        self.assertEqual(cuts["xb"]["error"], "valhalla_build_extract failed for xb, see logs/extract_xb.log")
        self.assertFalse((self.packs / "xb").exists())
        self.assertTrue((self.packs / "xa" / "manifest.json").exists())
        self.assertTrue((self.packs / "xc" / "manifest.json").exists())  # cut after the failure
        self.assertTrue(all(isinstance(c["seconds"], float) for c in cuts.values()))
        self.assertIsNone(G.packs_error(cuts))

    def test_the_folder_of_an_earlier_run_goes_with_a_failed_cut(self):
        (self.packs / "xb").mkdir()
        (self.packs / "xb" / "manifest.json").write_text("{}")
        quiet(G.cut_states, ["xb"], self.cutter({"xb": RuntimeError("failed")}), self.packs)
        self.assertFalse((self.packs / "xb").exists())

    def test_an_error_is_one_line(self):
        cuts = quiet(G.cut_states, ["xa", "xb"],
                     self.cutter({"xa": FileNotFoundError("no file xa.poly\nsecond line"), "xb": RuntimeError("first\nsecond")}),
                     self.packs)
        self.assertEqual(cuts["xa"]["error"], "FileNotFoundError: no file xa.poly")
        self.assertEqual(G.one_line(FileNotFoundError(f"no file {G.REPO / 'data' / 'xa.poly'}")),
                         "FileNotFoundError: no file <repo>/data/xa.poly")
        self.assertEqual(cuts["xb"]["error"], "first")

    def test_no_pack_cut_fails_the_step(self):
        cuts = quiet(G.cut_states, ["xa", "xb"], self.cutter({"xa": RuntimeError("one"), "xb": RuntimeError("two")}),
                     self.packs)
        err = G.packs_error(cuts)
        self.assertIn("no pack was cut", err)
        self.assertIn("xa: one", err)
        self.assertIn("xb: two", err)
        self.assertEqual(list(self.packs.iterdir()), [])
        self.assertIsNone(G.packs_report("261130", "xa-xb", cuts, {})["graph_build"])

    def test_different_graph_builds_fail_the_step_and_name_both(self):
        cuts = quiet(G.cut_states, ["xa", "xb", "xc"],
                     self.cutter({}, {"xa": "261130-us3-v3.9.1-b1", "xb": "261130-us3-v3.9.1-b2", "xc": "261130-us3-v3.9.1-b1"}),
                     self.packs)
        err = G.packs_error(cuts)
        self.assertIn("xa, xc 261130-us3-v3.9.1-b1", err)
        self.assertIn("xb 261130-us3-v3.9.1-b2", err)
        self.assertIsNone(G.packs_report("261130", "us3", cuts, {})["graph_build"])


class Report(unittest.TestCase):
    def test_the_report_shape(self):
        cuts = {
            "xc": {"cut": "ok", "seconds": 12.3, "result": {"tiles": 3, "tar_bytes": 4096, "returncode": 0, "wall_s": 12.0,
                                                           "levels": {"0": {"tiles": 1, "bytes": 100}, "2": {"tiles": 2, "bytes": 200}},
                                                           "graph_build": "261130-xc-xa-xb-v3.9.1-b7"}},
            "xa": {"cut": "failed", "seconds": 3.1, "error": "valhalla_build_extract failed for xa, see logs/extract_xa.log"},
            "xb": {"cut": "ok", "seconds": 2.0, "result": {"tiles": 2, "tar_bytes": 2048, "levels": {"2": {"tiles": 2, "bytes": 200}},
                                                          "graph_build": "261130-xc-xa-xb-v3.9.1-b7"}},
        }
        manifests = {"xc": manifest("xc", {"0/000/001.gph": "s1", "2/000/100.gph": "s2", "2/000/101.gph": "s3"}),
                     "xb": manifest("xb", {"2/000/100.gph": "s2", "2/000/200.gph": "s4"})}
        report = G.packs_report("261130", "xc-xa-xb", cuts, manifests)
        self.assertEqual(report, {
            "format": "beamline-routing-build-report/1", "snapshot": "261130", "graph_name": "xc-xa-xb",
            "graph_build": "261130-xc-xa-xb-v3.9.1-b7",
            "states": {"xc": {"cut": "ok", "seconds": 12.3, "tiles": 3, "tar_bytes": 4096,
                              "levels": {"0": {"tiles": 1, "bytes": 100}, "2": {"tiles": 2, "bytes": 200}}},
                       "xa": {"cut": "failed", "seconds": 3.1,
                              "error": "valhalla_build_extract failed for xa, see logs/extract_xa.log"},
                       "xb": {"cut": "ok", "seconds": 2.0, "tiles": 2, "tar_bytes": 2048,
                              "levels": {"2": {"tiles": 2, "bytes": 200}}}},
            "shared_tiles": [{"states": ["xb", "xc"], "tiles": 1, "bytes": 100, "identical": True}]})
        self.assertEqual(list(report), ["format", "snapshot", "graph_name", "graph_build", "states", "shared_tiles"])
        self.assertEqual(list(report["states"]), ["xc", "xa", "xb"])  # the build's order
        self.assertEqual(json.loads(json.dumps(report)), report)


class SharedTiles(unittest.TestCase):
    def test_pairs_that_share_a_tile_path(self):
        manifests = {
            "xc": manifest("xc", {"2/000/300.gph": "s9"}),  # shares no tile with the others
            "xb": manifest("xb", {"0/000/001.gph": "s1", "2/000/101.gph": "s3", "2/000/200.gph": "s4"}),
            "xa": manifest("xa", {"0/000/001.gph": "s1", "2/000/100.gph": "s2", "2/000/101.gph": "s3"}),
        }
        shared = G.shared_tiles(manifests)
        self.assertEqual(shared, [{"states": ["xa", "xb"], "tiles": 2, "bytes": 200, "identical": True}])
        self.assertEqual([p["states"] for p in shared], [["xa", "xb"]])  # the pair list of the pair check

    def test_a_shared_tile_that_differs(self):
        manifests = {"xa": manifest("xa", {"1/000/010.gph": "s1", "2/000/100.gph": "s2"}),
                     "xb": manifest("xb", {"1/000/010.gph": "s1", "2/000/100.gph": "other"})}
        self.assertFalse(G.shared_tiles(manifests)[0]["identical"])

    def test_pairs_are_sorted_by_key(self):
        t = {"0/000/001.gph": "s1"}
        manifests = {k: manifest(k, t) for k in ("xd", "xb", "xc", "xa")}
        self.assertEqual([p["states"] for p in G.shared_tiles(manifests)],
                         [["xa", "xb"], ["xa", "xc"], ["xa", "xd"], ["xb", "xc"], ["xb", "xd"], ["xc", "xd"]])

    def test_one_pack_has_no_pairs(self):
        self.assertEqual(G.shared_tiles({"xa": manifest("xa", {"0/000/001.gph": "s1"})}), [])


class PairCheck(unittest.TestCase):
    TABLE = {"xa": {"bbox": [-10.0, 20.0, -6.0, 24.0]}, "xb": {"bbox": [-6.0, 21.0, -2.0, 23.5]},
             "xc": {"bbox": [-8.5, 24.0, -7.5, 25.0]}, "xd": {"bbox": [-2.0, 20.0, 0.0, 22.0]}}

    def test_the_centre_of_a_box(self):
        self.assertEqual(G.box_centre([-10.0, 20.0, -6.0, 24.0]), {"lat": 22.0, "lon": -8.0})
        self.assertEqual(G.box_centre([-3.123, 10.5, 1.9, 12.25]), {"lat": 11.375, "lon": -0.6115})

    def centre(self, key):
        return G.box_centre(self.TABLE[key]["bbox"])

    def test_each_pair_routed_between_the_centres(self):
        asked = []

        def route(a, b):
            asked.append((a, b))
            if b == self.centre("xb"):
                return {"trip": {"summary": {"length": 512.34, "time": 18060.0}}}
            if a == self.centre("xb"):
                raise ValueError("bad answer")
            return {"error": {"error_code": 442, "error": "No path could be found for input"}}

        got = G.check_pairs([["xa", "xb"], ["xa", "xd"], ["xb", "xd"]], self.TABLE, route)
        self.assertEqual(got, [
            {"states": ["xa", "xb"], "result": "routed", "detail": "512.3 km, 301 min"},
            {"states": ["xa", "xd"], "result": "not routed", "detail": "442 No path could be found for input"},
            {"states": ["xb", "xd"], "result": "not routed", "detail": "ValueError: bad answer"}])
        self.assertEqual(asked, [({"lat": 22.0, "lon": -8.0}, {"lat": 22.25, "lon": -4.0}),
                                 (self.centre("xa"), self.centre("xd")), (self.centre("xb"), self.centre("xd"))])

    def test_no_road_near_a_centre_is_asked_once_more_with_a_wide_search(self):
        asked = []

        def route(a, b):
            asked.append((a, b))
            if "search_cutoff" in a and "search_cutoff" in b:
                return {"trip": {"summary": {"length": 80.0, "time": 3000.0}}}
            return {"error": "171 No suitable edges near location (HTTP 400)"}

        got = G.check_pairs([["xa", "xc"]], self.TABLE, route)
        self.assertEqual(got, [{"states": ["xa", "xc"], "result": "routed",
                                "detail": "wide search (search_cutoff 150000 m): 80.0 km, 50 min"}])
        wide = [dict(self.centre("xa"), search_cutoff=150_000), dict(self.centre("xc"), search_cutoff=150_000)]
        self.assertEqual(asked, [(self.centre("xa"), self.centre("xc")), tuple(wide)])
        self.assertEqual(G.WIDE_SEARCH_M, 150_000)

    def test_no_road_even_with_the_wide_search(self):
        got = G.check_pairs([["xa", "xc"]], self.TABLE,
                            lambda a, b: {"error": "171 No suitable edges near location (HTTP 400)"})
        self.assertEqual(got, [{"states": ["xa", "xc"], "result": "no road near a centre",
                                "detail": "wide search (search_cutoff 150000 m): 171 No suitable edges near location (HTTP 400)"}])

    def test_a_raised_error_is_not_read_as_an_error_code(self):
        def route(a, b):
            raise RuntimeError("171 made-up text")
        got = G.check_pairs([["xa", "xc"]], self.TABLE, route)
        self.assertEqual(got, [{"states": ["xa", "xc"], "result": "not routed", "detail": "171 made-up text"}])

    def test_other_errors_are_not_asked_again(self):
        asked = []
        G.check_pairs([["xa", "xd"]], self.TABLE, lambda a, b: asked.append(a) or {"error": "442 No path"})
        self.assertEqual(len(asked), 1)

    def test_an_answer_without_a_trip_is_not_routed(self):
        got = G.check_pairs([["xa", "xb"]], self.TABLE, lambda a, b: {"status": "odd"})
        self.assertEqual(got, [{"states": ["xa", "xb"], "result": "not routed", "detail": "KeyError: 'trip'"}])

    def test_no_road_as_a_dict_error(self):
        self.assertEqual(G.pair_result({"error": {"error_code": 171, "error": "No suitable edges near location"}})[0],
                         "no road near a centre")


if __name__ == "__main__":
    unittest.main()
