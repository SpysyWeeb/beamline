"""A boundary relation with member ways missing from the extract is rebuilt (build.py close_gaps): a straight
line that closes a gap may have any length when no part of it lies inside the outline the extract was cut
along; a line through the inside only when a few ways are missing and it is no longer than 0.15 degree; and
a rebuilt boundary outside the state never becomes one of its counties.

    python3 -m unittest discover -s packbuilder/search/tests

Made-up outlines, ways and names on a made-up grid (-0.3 to 4.05 degrees). Needs numpy and shapely (the
build's own packages); skipped without them.
"""
import os
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
from test_no_county import box, made_up_extract, needs_geometry, query, run_index, shapely  # noqa: E402

if shapely is not None:
    import build  # noqa: E402
    import geo  # noqa: E402


def lines(ways, missing=()):
    return [shapely.LineString(pts) for i, pts in enumerate(ways) if i not in missing]


def ring_ways(*points):
    """One way from each point to the next, the last back to the first."""
    return [[a, b] for a, b in zip(points, points[1:] + points[:1])]


def cut():
    """The outline the made-up state's extract was cut along: it stops short of the state's sea line (y -0.3)."""
    return box(-0.05, -0.15, 2.05, 2.05)


def relation(oid, name, ways, missing, first_way, level=6, **tags):
    """An administrative relation the extract did not assemble: its member ways, those of missing left out
    of the extract's member-way geometry."""
    ids = [first_way + i for i in range(len(ways))]
    rel = {"id": oid, "tags": dict(tags, boundary="administrative", admin_level=str(level), name=name),
           "ways": [(w, "outer") for w in ids]}
    geoms = {w: shapely.LineString(pts).wkb for i, (w, pts) in enumerate(zip(ids, ways)) if i not in missing}
    return rel, geoms


@needs_geometry
class CloseGapsTest(unittest.TestCase):
    def outside(self, a, b):
        return geo.outside(cut(), a, b)

    def test_outside(self):
        self.assertTrue(geo.outside(cut(), (0, -0.3), (2, -0.3)))          # wholly outside
        self.assertTrue(geo.outside(cut(), (1.8, 2.3), (2.3, 1.8)))        # touching a corner
        self.assertTrue(geo.outside(cut(), (-0.05, -0.3), (-0.05, 3)))     # along the outline
        self.assertFalse(geo.outside(cut(), (-0.3, 1), (3, 1)))            # through it

    def test_a_line_outside_the_cut_may_be_long(self):
        # the south side (2 degrees, 222 km) lies beyond the cut
        ways = ring_ways((0, 2), (0, -0.3), (2, -0.3), (2, 2))
        poly, added = build.close_gaps(lines(ways, {1}), self.outside)
        self.assertAlmostEqual(4.6, poly.area, places=9)
        self.assertEqual([{(0, -0.3), (2, -0.3)}], [set(a) for a in added])

    def test_a_line_through_the_cut_is_refused(self):
        # the north side, 2 degrees inside the cut
        ways = ring_ways((0, 2), (0, -0.3), (2, -0.3), (2, 2))
        poly, _ = build.close_gaps(lines(ways, {3}), self.outside)
        self.assertIsNone(poly)

    def test_the_nearest_end_is_passed_over_when_its_line_crosses_the_cut(self):
        # a ring (0..4 x 0..1) cut along 0.1..0.9 with two gaps beyond the cut: its whole south side and
        # 0.01 degree of its north side. From the end at (0, 0) the nearest end of the other chain is
        # (2.01, 1), but that line crosses the cut: the gap is closed to (4, 0) instead, along the south side.
        cut = box(-0.05, 0.1, 4.05, 0.9)
        ways = [[(2.0, 1), (0, 1), (0, 0)], [(0, 0), (4, 0)], [(4, 0), (4, 1), (2.01, 1)]]
        refused = []

        def allowed(a, b):
            ok = geo.outside(cut, a, b)
            if not ok:
                refused.append((a, b))
            return ok
        poly, added = build.close_gaps(lines(ways, {1}), allowed)
        self.assertAlmostEqual(4.0, poly.area, places=9)
        self.assertEqual({frozenset({(0, 0), (4, 0)}), frozenset({(2.0, 1), (2.01, 1)})},
                         {frozenset(a) for a in added})
        self.assertEqual([((0, 0), (2.01, 1))], refused)

    def test_a_closed_ring_adds_no_line(self):
        poly, added = build.close_gaps(lines(ring_ways((0, 0), (1, 0), (1, 1), (0, 1))), self.outside)
        self.assertAlmostEqual(1.0, poly.area, places=9)
        self.assertEqual([], added)


@needs_geometry
class RebuiltCountyTest(unittest.TestCase):
    """The index step on a made-up state reaching into the sea (0..2 x -0.3..2), cut along an outline that
    stops short of its sea line (-0.05..2.05 x -0.15..2.05), and boundary relations it could not assemble."""

    def setUp(self):
        d = tempfile.mkdtemp(prefix="beamline-cut-")
        self.addCleanup(shutil.rmtree, d, ignore_errors=True)
        poly = os.path.join(d, "kansas.poly")
        with open(poly, "w", encoding="utf-8") as f:
            f.write("kansas\n1\n" + "".join(f"   {x:E}   {y:E}\n" for x, y in shapely.get_coordinates(
                cut().exterior)) + "END\nEND\n")
        old = build.STATES["ks"]["poly"]
        self.addCleanup(build.STATES["ks"].__setitem__, "poly", old)
        build.STATES["ks"]["poly"] = poly

    def build_index(self):
        rels = [
            # the state: its sea line is missing (1 of 4 ways), 2 degrees beyond the cut
            relation(1, "Kansas", ring_ways((0, 2), (0, -0.3), (2, -0.3), (2, 2)), {1}, 1000, level=4,
                     **{"ISO3166-2": "US-KS"}),
            # a county on the coast: its sea line missing, 1 degree beyond the cut
            relation(20, "County C", ring_ways((0, 1), (0, -0.3), (1, -0.3), (1, 1)), {1}, 2000),
            # another, its sea line in 4 short ways, all missing (more than a few): rebuilt all the same
            relation(21, "County D", [[(1, 1), (1, -0.3)]]
                     + [[(1 + i / 4, -0.3), (1.25 + i / 4, -0.3)] for i in range(4)]
                     + [[(2, -0.3), (2, 1)], [(2, 1), (1, 1)]], {1, 2, 3, 4}, 3000),
            # a neighbour's county east of the state, its far side missing: rebuilt, not a county of the state
            relation(22, "County N", ring_ways((2, 0.2), (2.8, 0.2), (2.8, 1), (2, 1)), {1}, 4000),
            # a neighbour's county around the state's corner: the line that would close it crosses the cut
            relation(23, "County X", ring_ways((2.3, 1.6), (2, 1.6), (2, 2), (1.6, 2), (1.6, 2.3), (2.3, 2.3)),
                     {4, 5}, 5000),
            # in the state, 1 of its 6 ways missing and a line of 0.1 degree inside the cut: as before
            relation(24, "County F", [[(0, 1.2), (1, 1.2)], [(1, 1.2), (1, 1.4)], [(1, 1.4), (1, 1.5)],
                                      [(1, 1.5), (1, 2)], [(1, 2), (0, 2)], [(0, 2), (0, 1.2)]], {2}, 6000),
        ]
        ex = made_up_extract(box(0, -0.3, 2, 2), "US-KS", "Kansas")
        ex["boundaries"] = []   # the state relation is not assembled either
        ex["admin_relations"] = [r for r, _ in rels]
        ex["admin_member_ways"] = {w: g for _, gs in rels for w, g in gs.items()}
        return run_index(self, "ks", ex)

    def test_counties_rebuilt_and_kept(self):
        got, counts, db = self.build_index()
        self.assertEqual(3, counts["counties"])
        self.assertEqual([("r20", "County C"), ("r21", "County D"), ("r24", "County F")],
                         query(db, "SELECT p.osm, e.name FROM place p JOIN entry e ON e.id = p.entry_id "
                                   "WHERE p.place_type = 'county' ORDER BY p.osm"))
        self.assertEqual([("osm admin_level=4 boundary",)],
                         query(db, "SELECT value FROM meta WHERE key = 'state_boundary'"))

    def test_the_build_names_each_line_it_added(self):
        _, counts, db = self.build_index()
        outside = " km outside the extract's outline"
        self.assertEqual([
            "r1 Kansas (level 4, approximate: 1/4 member ways missing, gaps closed by straight lines of 222.39"
            + outside + ")",
            "r20 County C (level 6, approximate: 1/4 member ways missing, gaps closed by straight lines of 111.19"
            + outside + ")",
            "r21 County D (level 6, approximate: 4/7 member ways missing, gaps closed by straight lines of 111.19"
            + outside + ")",
            "r22 County N (level 6, approximate: 1/4 member ways missing, gaps closed by straight lines of 88.96"
            + outside + ")",
            "r24 County F (level 6, approximate: 1/6 member ways missing, gaps closed)",
        ], counts["boundaries_rebuilt"])
        self.assertEqual(["r23 County X (level 6, 2/6 member ways missing)"], counts["boundaries_not_rebuilt"])
        meta = dict(query(db, "SELECT key, value FROM meta WHERE key LIKE 'boundaries_%'"))
        self.assertEqual("; ".join(counts["boundaries_rebuilt"]), meta["boundaries_rebuilt"])


if __name__ == "__main__":
    unittest.main()
