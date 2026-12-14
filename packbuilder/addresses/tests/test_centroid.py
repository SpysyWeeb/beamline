"""The osm step's point of a building outline (centroid) and its self-check of those points (PinCheck).

Needs the address builder's environment (numpy, osmium, shapely, pyshp: requirements.txt), because
step_osm.py imports them. common.py makes its data folders when it is imported, so BEAMLINE_ADDR_DATA
points at a temporary folder and BEAMLINE_ADDR_INPUTS is removed before the step is imported; the folder
is deleted at the end. The outlines are made up: rectangles, a triangle and an L laid out in metres at
round-number positions across the state's range of latitude and longitude.

    <venv>/bin/python -B -m unittest discover -s packbuilder/addresses/tests -p "test_centroid.py" -v
"""
import importlib
import math
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]  # packbuilder/addresses
TMP = step_osm = None
M = 111_320.0  # metres per degree of latitude

# Round-number positions (lon, lat) spread over the state's range.
PLACES = [(-80.0, 40.0), (-79.0, 41.5), (-77.5, 40.5), (-76.5, 41.5), (-75.5, 40.0)]
# Width by depth in metres.
SIZES = [(8, 8), (12, 10), (20, 10)]


def setUpModule():
    global TMP, step_osm
    TMP = tempfile.mkdtemp(prefix="address-centroid-test-")
    saved = {k: os.environ.get(k) for k in ("BEAMLINE_ADDR_DATA", "BEAMLINE_ADDR_INPUTS")}
    os.environ["BEAMLINE_ADDR_DATA"] = TMP
    os.environ.pop("BEAMLINE_ADDR_INPUTS", None)
    if str(HERE) not in sys.path:
        sys.path.insert(0, str(HERE))
    for name in ("common", "geoassign", "step_osm"):
        sys.modules.pop(name, None)
    try:
        step_osm = importlib.import_module("step_osm")
    finally:
        for k, v in saved.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v


def tearDownModule():
    shutil.rmtree(TMP, ignore_errors=True)


def ring(lon0, lat0, corners_m, turn_deg=0.0):
    """A closed ring (last corner = first) of corners given in metres east and north of (lon0, lat0), turned."""
    t = math.radians(turn_deg)
    k = math.cos(math.radians(lat0))
    pts = [(lon0 + (x * math.cos(t) - y * math.sin(t)) / (M * k), lat0 + (x * math.sin(t) + y * math.cos(t)) / M)
           for x, y in corners_m]
    return pts + [pts[0]]


def rectangle(lon0, lat0, w, h, turn_deg=0.0):
    return ring(lon0, lat0, [(-w / 2, -h / 2), (w / 2, -h / 2), (w / 2, h / 2), (-w / 2, h / 2)], turn_deg)


def metres(a, b):
    """Distance in metres between two (lon, lat) a few metres apart."""
    k = math.cos(math.radians((a[1] + b[1]) / 2))
    return math.hypot((a[0] - b[0]) * M * k, (a[1] - b[1]) * M)


def diagonals_cross(r):
    """Where the diagonals of a four-cornered ring cross: the middle of either diagonal (a parallelogram)."""
    return ((r[0][0] + r[2][0]) / 2, (r[0][1] + r[2][1]) / 2)


# The same L in metres: an arm of 20 by 8 and one of 8 by 12 on it; its centre of area is (7.75, 7.75).
L_CORNERS = [(0, 0), (20, 0), (20, 8), (8, 8), (8, 20), (0, 20)]


class Centroid(unittest.TestCase):

    def test_rectangles_at_five_places(self):
        worst = 0.0
        for i, (lon, lat) in enumerate(PLACES):
            for w, h in SIZES:
                r = rectangle(lon, lat, w, h, turn_deg=37 * i)
                d = metres(step_osm.centroid(r), diagonals_cross(r))
                worst = max(worst, d)
                self.assertLess(d, 0.05, f"{w} by {h} m at place {i}: {d:.2f} m from the crossing of the diagonals")
        self.assertLess(worst, 0.05)

    def test_triangle(self):
        lon, lat = -77.0, 41.0
        r = ring(lon, lat, [(0, 0), (15, 0), (0, 9)], turn_deg=20)
        mean = (sum(p[0] for p in r[:3]) / 3, sum(p[1] for p in r[:3]) / 3)
        self.assertLess(metres(step_osm.centroid(r), mean), 0.05)

    def test_clockwise_equals_anticlockwise(self):
        lon, lat = -78.5, 40.5
        anti = ring(lon, lat, L_CORNERS)
        clock = list(reversed(anti))
        want = ring(lon, lat, [(7.75, 7.75)])[0]
        a, c = step_osm.centroid(anti), step_osm.centroid(clock)
        self.assertLess(metres(a, want), 0.05)
        self.assertLess(metres(c, want), 0.05)
        self.assertLess(metres(a, c), 0.01)

    def test_a_repeated_last_corner_changes_nothing(self):
        r = rectangle(-76.0, 40.0, 12, 10, turn_deg=125)
        again = r[:-1] + [r[-2], r[-1]]  # the last corner twice before the ring closes
        self.assertEqual(len(again), len(r) + 1)
        self.assertLess(metres(step_osm.centroid(again), step_osm.centroid(r)), 0.01)
        self.assertLess(metres(step_osm.centroid(again), diagonals_cross(r)), 0.05)

    def test_a_ring_with_no_area_gives_the_vertex_mean(self):
        # out along a line and back: closed, four corners, no area
        a, b = (-77.25, 40.75), (-77.2499, 40.75007)
        c = (a[0] + 2 * (b[0] - a[0]), a[1] + 2 * (b[1] - a[1]))
        r = [a, b, c, a]
        mean = (sum(p[0] for p in r) / 4, sum(p[1] for p in r) / 4)
        got = step_osm.centroid(r)
        self.assertAlmostEqual(got[0], mean[0], places=9)
        self.assertAlmostEqual(got[1], mean[1], places=9)

    def test_an_open_way_gives_the_vertex_mean(self):
        # the L's corners, not closed: their mean lies about 2 m from the L's centre of area
        r = ring(-79.5, 40.25, L_CORNERS)[:-1]
        mean = (sum(p[0] for p in r) / len(r), sum(p[1] for p in r) / len(r))
        got = step_osm.centroid(r)
        self.assertAlmostEqual(got[0], mean[0], places=9)
        self.assertAlmostEqual(got[1], mean[1], places=9)


class PinCheckCounts(unittest.TestCase):

    def test_pin_check_counts(self):
        outlines = [rectangle(-78.0, 40.0, 8, 8, turn_deg=10),
                    ring(-76.0, 41.0, L_CORNERS, turn_deg=50),
                    ring(-79.5, 41.0, [(0, 0), (15, 0), (0, 9)])]
        check = step_osm.PinCheck()
        for r in outlines:
            check.add(r, *step_osm.centroid(r))
        self.assertEqual(check.counts(), {"n": 3, "inside": 3, "within_10m": 3})


if __name__ == "__main__":
    unittest.main()
