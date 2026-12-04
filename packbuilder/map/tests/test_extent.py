"""extent.py: the state table read, the .poly box, the tile extent rule and the outline rule. Standard
library only:

    python3 -m unittest discover -s packbuilder/map/tests

BEAMLINE_STATES_INPUTS (a folder holding tl_2026_us_state.zip, the Census state file the map is cut
with) turns on the test that applies the outline rule to every state of that file and compares the boxes
with the state table's bbox; without it that test is skipped.
"""
import json
import os
import sys
import unittest
import zipfile
from pathlib import Path

MAP_DIR = Path(__file__).resolve().parents[1]
REPO = MAP_DIR.parents[1]
sys.path.insert(0, str(MAP_DIR))
import extent  # noqa: E402

# Real boxes [west, south, east, north]. "poly": the envelope of Geofabrik's .poly of the state, the box
# build_pack.py reads; "header": the box in the header of the state's extract, which Planetiler takes when
# it is given no --bounds; "clip": the box of the state's Census TIGER/Line 2026 outline (Pennsylvania's is
# the bounds of its published pack, Alaska's is after the outline rule).
PA = {"poly": [-80.52275, 39.6644, -74.68761, 42.51649], "header": [-81.37832, 38.92139, -74.687612, 42.516493],
      "clip": [-80.519851, 39.719799, -74.689561, 42.516072]}
IL = {"poly": [-91.51608, 36.96731, -87.49264, 42.50941], "header": [-91.51608, 36.96731, -87.49264, 42.50941],
      "clip": [-91.513079, 36.970298, -87.019935, 42.508481]}
AK = {"poly": [-180.0, 49.8089, 180.0, 72.98845], "header": [-180.0, 49.8089, 180.0, 73.79794],
      "clip": [-179.231086, 51.175092, -129.974167, 71.439786]}
TABLE = json.loads((REPO / "packbuilder/states/states.json").read_text(encoding="utf-8"))["states"]


def multipolygon(*parts):
    """A GeoJSON MultiPolygon of one-ring parts, each given as its (west, east) longitudes."""
    return {"type": "MultiPolygon", "coordinates": [
        [[[w, 10.0], [e, 10.0], [e, 11.0], [w, 11.0], [w, 10.0]]] for w, e in parts]}


class ExtentTest(unittest.TestCase):

    def test_pennsylvania_gets_none(self):
        self.assertIsNone(extent.extent_for(PA["poly"], PA["clip"]))
        self.assertIsNone(extent.extent_for(PA["header"], PA["clip"]))

    def test_illinois_gets_the_union(self):
        union = [-91.51608, 36.96731, -87.019935, 42.50941]
        self.assertEqual(union, extent.extent_for(IL["poly"], IL["clip"]))
        self.assertEqual(union, extent.extent_for(IL["header"], IL["clip"]))

    def test_alaska_gets_the_outline_box(self):
        self.assertEqual(AK["clip"], extent.extent_for(AK["poly"], AK["clip"]))
        self.assertEqual(TABLE["ak"]["bbox"], extent.extent_for(AK["poly"], TABLE["ak"]["bbox"]))

    def test_edges(self):
        self.assertIsNone(extent.extent_for([0, 0, 10, 10], [0, 0, 10, 10]), "touching edges are inside")
        self.assertEqual([-10, 2, 5, 8], extent.extent_for([-100, 0, 80, 10], [-10, 2, 5, 8]),
                         "a .poly box 180 degrees wide gives the outline's box")
        self.assertEqual([-101, -1, 10, 10], extent.extent_for([-100, 0, 10, 10], [-101, -1, 5, 5]))


class OutlineRuleTest(unittest.TestCase):

    def test_parts_wholly_east_are_left_out_when_parts_west_exist(self):
        g = multipolygon((-170.0, -160.0), (172.0, 179.9), (-150.0, -140.0), (175.0, 176.0))
        out = extent.drop_parts_east_of_zero(g)
        self.assertEqual("MultiPolygon", out["type"])
        self.assertEqual([g["coordinates"][0], g["coordinates"][2]], out["coordinates"])
        self.assertEqual(4, len(g["coordinates"]), "the input is not changed")

    def test_an_outline_wholly_east_keeps_everything(self):
        g = multipolygon((10.0, 20.0), (30.0, 40.0))
        self.assertIs(g, extent.drop_parts_east_of_zero(g))

    def test_an_outline_wholly_west_keeps_everything(self):
        g = multipolygon((-80.0, -75.0), (-70.0, -69.0))
        self.assertIs(g, extent.drop_parts_east_of_zero(g))

    def test_a_part_across_zero_is_kept(self):
        g = multipolygon((-1.0, 1.0))
        self.assertIs(g, extent.drop_parts_east_of_zero(g))
        g = multipolygon((-1.0, 1.0), (5.0, 6.0))
        self.assertEqual([g["coordinates"][0]], extent.drop_parts_east_of_zero(g)["coordinates"],
                         "a part reaching west of 0 counts as west")
        g = multipolygon((0.0, 1.0), (5.0, 6.0))
        self.assertIs(g, extent.drop_parts_east_of_zero(g), "a part that only touches 0 is not west of it")

    def test_a_part_starting_at_zero_beside_a_west_part_is_kept(self):
        g = multipolygon((-5.0, -4.0), (0.0, 1.0))
        self.assertIs(g, extent.drop_parts_east_of_zero(g), "nothing is wholly east of 0: both parts stay")
        g = multipolygon((-5.0, -4.0), (0.0, 1.0), (5.0, 6.0))
        self.assertEqual(g["coordinates"][:2], extent.drop_parts_east_of_zero(g)["coordinates"],
                         "only the part wholly east of 0 goes")

    def test_a_polygon_is_one_part(self):
        g = {"type": "Polygon", "coordinates": [[[172.0, 52.0], [173.0, 52.0], [173.0, 53.0], [172.0, 52.0]]]}
        self.assertIs(g, extent.drop_parts_east_of_zero(g))

    def test_holes_go_with_their_part(self):
        outer = [[170.0, 50.0], [178.0, 50.0], [178.0, 54.0], [170.0, 54.0], [170.0, 50.0]]
        hole = [[172.0, 51.0], [173.0, 51.0], [173.0, 52.0], [172.0, 51.0]]
        g = {"type": "MultiPolygon", "coordinates": [[outer, hole], multipolygon((-160.0, -150.0))["coordinates"][0]]}
        self.assertEqual([g["coordinates"][1]], extent.drop_parts_east_of_zero(g)["coordinates"])

    @unittest.skipUnless(os.environ.get("BEAMLINE_STATES_INPUTS"),
                         "set BEAMLINE_STATES_INPUTS to a folder holding tl_2026_us_state.zip")
    def test_every_state_outline_agrees_with_the_table_bbox(self):
        sys.path.insert(0, str(REPO / "packbuilder" / "states"))
        import make_states  # its standard-library shapefile reader
        z = zipfile.ZipFile(Path(os.environ["BEAMLINE_STATES_INPUTS"]) / "tl_2026_us_state.zip")
        rows = make_states.read_dbf(make_states.zip_member(z, ".dbf"))
        shapes = make_states.read_shp(make_states.zip_member(z, ".shp"))
        rings = {row["STUSPS"]: parts for row, parts in zip(rows, shapes) if row}
        changed = []
        for key, st in sorted(TABLE.items()):
            # every ring as a part of its own: a hole lies inside its outer ring, so the box is the same
            g = {"type": "MultiPolygon", "coordinates": [[list(zip(xs, ys))] for xs, ys in rings[st["usps"]]]}
            kept = extent.drop_parts_east_of_zero(g)
            if kept is not g:
                changed.append(key)
            points = [p for part in kept["coordinates"] for ring in part for p in ring]
            box = [min(p[0] for p in points), min(p[1] for p in points),
                   max(p[0] for p in points), max(p[1] for p in points)]
            with self.subTest(key):
                self.assertTrue(extent.contains(st["bbox"], box), f"{box} outside {st['bbox']}")
                self.assertLessEqual(max(abs(a - b) for a, b in zip(st["bbox"], box)), 0.011)
        self.assertEqual(["ak"], changed)


class PolyBoxTest(unittest.TestCase):

    def test_box_of_every_section(self):
        text = "\n".join([
            "somewhere", "1", "   -8.052275E+01   3.966440E+01", "   -7.468761E+01   3.990000E+01",
            "   -7.500000E+01   4.251649E+01", "   -8.052275E+01   3.966440E+01", "END",
            "", "2", "-79.1 38.5", "-79.0 38.6", "-79.1 38.5", "END",
            "!3", "-79.06 38.55", "-79.05 38.56", "-79.06 38.55", "END", "END", ""])
        self.assertEqual([-80.52275, 38.5, -74.68761, 42.51649], extent.poly_box(text))

    def test_numeric_section_names_are_not_points(self):
        text = "name\n1\n 10.0 20.0\n 11.0 21.0\n 10.0 20.0\nEND\n2\n 12.0 22.0\n 13.0 23.0\n 12.0 22.0\nEND\nEND\n"
        self.assertEqual([10.0, 20.0, 13.0, 23.0], extent.poly_box(text))

    def test_no_points(self):
        with self.assertRaises(ValueError):
            extent.poly_box("name\nEND\n")


class StateTableTest(unittest.TestCase):

    def test_fifty_one_states(self):
        states = extent.states()
        self.assertEqual(51, len(states))
        self.assertIn("dc", states)
        self.assertNotIn("pr", states)

    def test_paths_from_the_slug(self):
        self.assertEqual({"name": "Pennsylvania", "usps": "PA", "osm": "data/osm/pennsylvania-261130.osm.pbf",
                          "poly": "data/osm/pennsylvania.poly"}, extent.state_files("pa", "261130"))
        self.assertEqual("data/osm/district-of-columbia-261114.osm.pbf", extent.state_files("dc", "261114")["osm"])
        for key, st in extent.states().items():
            files = extent.state_files(key, "261130")
            self.assertEqual(key.upper(), files["usps"])
            self.assertEqual(f"data/osm/{st['slug']}.poly", files["poly"])
            self.assertEqual(f"data/osm/{st['slug']}-261130.osm.pbf", files["osm"])


if __name__ == "__main__":
    unittest.main()
