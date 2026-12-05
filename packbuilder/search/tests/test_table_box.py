"""A state outline whose box runs round the world (Alaska's, from -180 to 180) gives the search part the state
table's bbox instead (build.py table_box): nothing outside that box is kept and meta.bbox is that box. Every
other state keeps its outline's box and everything it held before.

    python3 -m unittest discover -s packbuilder/search/tests

Made-up outlines, points, names and ZIP codes around Alaska's bbox in the state table (the index step reads
the table); the parts beyond the 180th meridian lie at longitudes of 172 to 179 east, as Alaska's islands
there do. Needs numpy and shapely (the build's own packages) for the index step; skipped without them.
"""
import json
import os
import sqlite3
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import build  # noqa: E402
from test_no_county import POI, PLACE, STREET, box, boundary, made_up_extract, needs_geometry, run_index  # noqa: E402

with open(build.STATES_TABLE, encoding="utf-8") as f:
    AK = json.load(f)["states"]["ak"]["bbox"]   # west, south, east, north
EAST = AK[2]


class TableBoxTest(unittest.TestCase):
    def test_an_outline_under_180_degrees_wide_keeps_its_own_box(self):
        # the table is not read: a missing file does no harm
        self.assertIsNone(build.table_box("xx", (-80.5, 39.7, -74.7, 42.3), table="/no/such/table.json"))
        self.assertIsNone(build.table_box("xx", (-90.0, 0.0, 89.99, 1.0), table="/no/such/table.json"))

    def test_an_outline_180_degrees_wide_or_more_takes_the_table_box(self):
        with tempfile.TemporaryDirectory() as d:
            table = os.path.join(d, "states.json")
            with open(table, "w", encoding="utf-8") as f:
                json.dump({"states": {"xx": {"bbox": [-170, 50, -130, 70]}, "yy": {"name": "Y"},
                                      "zz": {"bbox": [-170, 50, -130]}}}, f)
            self.assertEqual([-170, 50, -130, 70], build.table_box("xx", (-180.0, 49.0, 180.0, 73.0), table))
            self.assertEqual([-170, 50, -130, 70], build.table_box("xx", (-90.0, 0.0, 90.0, 1.0), table))
            for key in ("yy", "zz"):   # no bbox, or not four numbers: one line naming the table
                with self.assertRaises(SystemExit) as cm:
                    build.table_box(key, (-180.0, 49.0, 180.0, 73.0), table)
                self.assertTrue(str(cm.exception.code).startswith(f"state table {table}: no usable bbox for {key}"))

    def test_alaska_in_the_table(self):
        self.assertEqual(AK, build.table_box("ak", (-180.0, 49.8, 180.0, 73.0)))


def in_box(lon, lat, slack=0.0) -> bool:
    return AK[0] - slack <= lon <= AK[2] + slack and AK[1] - slack <= lat <= AK[3] + slack


def alaska_like(outline):
    """A made-up state "ak": counties M (inside the box), E (across the box's east side) and W (beyond the
    180th meridian), a town in M, and in each of the three parts a place, a road, a gas station, three
    address points of one ZIP code and a traffic light."""
    ex = made_up_extract(
        outline, "US-AK", "Alaska",
        boundaries=[boundary(2, 6, "County M", box(-170, 55, -150, 65)),
                    boundary(3, 6, "County E", box(EAST - 5, 55, EAST + 1, 65)),
                    boundary(4, 6, "County W", box(172, 52, 179, 54)),
                    boundary(5, 8, "Town M", box(-161, 59, -159, 61), border_type="city")],
        places=[("Place M", "hamlet", -160.0, 60.0), ("Place C", "hamlet", EAST - 1, 60.0),
                ("Place E", "hamlet", EAST + 0.5, 60.0), ("Place W", "hamlet", 175.0, 53.0)],
        roads=[("Road M", [(-160.5, 60.2), (-159.5, 60.2)]),
               ("Road E", [(EAST - 1, 58.0), (EAST - 0.5, 58.0), (EAST + 0.5, 58.0)]),   # across the side
               ("Road B", [(EAST + 0.3, 57.0), (EAST + 0.8, 57.0)]),                    # wholly beyond it
               ("Road W", [(174.0, 53.0), (175.0, 53.0)])],
        pois=[("Gas M", -160.0, 60.5, {}), ("Gas E", EAST + 0.5, 62.0, {}), ("Gas W", 176.0, 53.0, {})],
        addrs=[(-160.0 + i * 0.002, 60.2, "road m", "place m", "00101") for i in range(3)]
        + [(EAST + 0.5 + i * 0.002, 58.0, "road e", "place e", "00102") for i in range(3)]
        + [(174.5 + i * 0.002, 53.0, "road w", "place w", "00103") for i in range(3)])
    ex["signals"] = [(-160.0, 60.21), (EAST + 0.5, 58.01), (174.5, 53.01)]
    return ex


@needs_geometry
class RoundTheWorldTest(unittest.TestCase):
    def test_only_what_lies_in_the_table_box_is_kept(self):
        log = []
        outline = box(-170, 55, EAST + 1, 65).union(box(172, 52, 179, 54))   # its box: -170 to 179
        got, counts, db_file = run_index(self, "ak", alaska_like(outline), log)
        self.assertEqual({"County M": PLACE, "County E": PLACE, "Town M": PLACE, "Place M": PLACE,
                          "Place C": PLACE, "Road M": STREET, "Road E": STREET, "Gas M": POI, "00101": PLACE},
                         {name: v[0] for name, v in got.items()})
        self.assertEqual("County E", got["Place C"][2])   # the county cut at the box still holds its part inside
        db = sqlite3.connect(db_file)
        try:
            meta = db.execute("SELECT value FROM meta WHERE key = 'bbox'").fetchone()[0]
            points = db.execute("SELECT lon, lat FROM entry UNION ALL SELECT lon, lat FROM signal").fetchall()
            boxes = db.execute("SELECT minlon, minlat, maxlon, maxlat FROM entry_rtree").fetchall()
            n_signals = db.execute("SELECT COUNT(*) FROM signal").fetchone()[0]
        finally:
            db.close()
        self.assertEqual(",".join(f"{v:.5f}" for v in (AK[1], AK[3], AK[0], AK[2])), meta)
        self.assertEqual(1, n_signals)
        for lon, lat in points:
            self.assertTrue(in_box(lon, lat), (lon, lat))
        for x0, y0, x1, y1 in boxes:   # the R*Tree keeps 32-bit floats, rounded outward
            self.assertTrue(in_box(x0, y0, 1e-4) and in_box(x1, y1, 1e-4), (x0, y0, x1, y1))
        line = [ln for ln in log[0].splitlines() if "runs round the world" in ln]
        self.assertEqual(1, len(line), log[0])
        self.assertIn(f"in the state table's bbox {AK} is kept", line[0])
        self.assertIn("left out of the outline: 1 counties and municipalities, 2 place nodes, 6 address points, "
                      "2 ZIP codes, 3 roads, 2 traffic lights, 2 POIs; cut at the box: County E", line[0])

    def test_an_outline_under_180_degrees_wide_keeps_what_lies_beyond_the_table_box(self):
        log = []
        outline = box(-170, 55, EAST + 1, 65)   # Alaska's table box ends at EAST: this outline does not
        got, _, db_file = run_index(self, "ak", alaska_like(outline), log)
        self.assertEqual({"County M", "County E", "Town M", "Place M", "Place C", "Place E", "Road M", "Road E",
                          "Road B", "Gas M", "Gas E", "00101", "00102"}, set(got))
        db = sqlite3.connect(db_file)
        try:
            meta = db.execute("SELECT value FROM meta WHERE key = 'bbox'").fetchone()[0]
            n_signals = db.execute("SELECT COUNT(*) FROM signal").fetchone()[0]
        finally:
            db.close()
        self.assertEqual(f"55.00000,65.00000,-170.00000,{EAST + 1:.5f}", meta)
        self.assertEqual(3, n_signals)   # traffic lights are kept wherever they are in the extract, as before
        self.assertNotIn("runs round the world", log[0])


if __name__ == "__main__":
    unittest.main()
