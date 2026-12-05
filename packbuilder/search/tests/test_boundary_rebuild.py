"""A boundary relation with member ways missing from the extract is rebuilt (build.py close_gaps): with a
few ways missing as before, with more only when every gap is short (build.SHORT_GAP_M), and a rebuilt
boundary outside the state never becomes one of its counties.

    python3 -m unittest discover -s packbuilder/search/tests

Made-up outlines, ways and names on a made-up grid (0 to 3 degrees; near the equator 0.006 degree of
latitude is 667 m). Needs numpy and shapely (the build's own packages); skipped without them.
"""
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
from test_no_county import box, made_up_extract, needs_geometry, query, run_index, shapely  # noqa: E402

if shapely is not None:
    import build  # noqa: E402

# two short pieces of the east side at each of these heights, 0.003 degree each: the missing ways
GAPS = (0.5, 0.8)


def ring_ways(x0, y0, x1, y1, cut_at=GAPS, piece=0.003):
    """The ring of the box as ways: the south side, the east side cut into pieces (two short pieces at each
    height of cut_at), the north side and the west side. Returns the ways (lists of points) and the
    indexes of the short pieces."""
    ys = [y0]
    for y in cut_at:
        ys += [y, y + piece, y + 2 * piece]
    ys.append(y1)
    east = [[(x1, a), (x1, b)] for a, b in zip(ys, ys[1:])]
    ways = [[(x0, y0), (x1, y0)]] + east + [[(x1, y1), (x0, y1)], [(x0, y1), (x0, y0)]]
    short = [1 + i for i, (a, b) in enumerate(zip(ys, ys[1:])) if abs((b - a) - piece) < 1e-9]
    return ways, short


def relation(oid, name, ways, missing, first_way):
    """An administrative relation (level 6) the extract did not assemble: its member ways, those of
    missing left out of the extract's member-way geometry."""
    ids = [first_way + i for i in range(len(ways))]
    rel = {"id": oid, "tags": {"boundary": "administrative", "admin_level": "6", "name": name},
           "ways": [(w, "outer") for w in ids]}
    geoms = {w: shapely.LineString(pts).wkb for i, (w, pts) in enumerate(zip(ids, ways)) if i not in missing}
    return rel, geoms


@needs_geometry
class CloseGapsTest(unittest.TestCase):
    def lines(self, ways, missing):
        return [shapely.LineString(pts) for i, pts in enumerate(ways) if i not in missing]

    def test_short_gaps_are_bridged_and_measured(self):
        ways, short = ring_ways(0.2, 0.2, 1.0, 1.0)
        poly, bridges = build.close_gaps(self.lines(ways, short), max_gap_m=build.SHORT_GAP_M)
        self.assertEqual(4, len(short))
        self.assertAlmostEqual(0.64, poly.area, places=9)          # the box: the gaps lie on its side
        self.assertEqual([667, 667], sorted(round(m) for m in bridges))

    def test_a_gap_longer_than_the_limit_is_not_bridged(self):
        ways, short = ring_ways(0.2, 0.2, 1.0, 1.0)
        poly, _ = build.close_gaps(self.lines(ways, short), max_gap_m=600)
        self.assertIsNone(poly)

    def test_without_a_metre_limit_the_degree_limit_alone_holds(self):
        # the east side's piece from 0.5 up to `top` is missing: 0.1 degree (11 km) is within 0.15
        # degree and is bridged; 0.2 degree is not
        def ring(top):
            return [[(0.2, 0.2), (1.0, 0.2)], [(1.0, 0.2), (1.0, 0.5)], [(1.0, 0.5), (1.0, top)],
                    [(1.0, top), (1.0, 1.0)], [(1.0, 1.0), (0.2, 1.0)], [(0.2, 1.0), (0.2, 0.2)]]
        poly, bridges = build.close_gaps(self.lines(ring(0.6), {2}))
        self.assertAlmostEqual(0.64, poly.area, places=9)
        self.assertEqual(1, len(bridges))
        self.assertAlmostEqual(11119.5, bridges[0], delta=1)
        poly, _ = build.close_gaps(self.lines(ring(0.7), {2}))
        self.assertIsNone(poly)

    def test_a_closed_ring_adds_no_line(self):
        ways, _ = ring_ways(0.2, 0.2, 1.0, 1.0)
        poly, bridges = build.close_gaps(self.lines(ways, ()), max_gap_m=build.SHORT_GAP_M)
        self.assertAlmostEqual(0.64, poly.area, places=9)
        self.assertEqual([], bridges)


@needs_geometry
class RebuiltCountyTest(unittest.TestCase):
    """The index step on a made-up state (0..2 x 0..2) and four county relations it could not assemble."""

    def build_index(self):
        rels, geoms = [], {}
        ways, short = ring_ways(0.2, 0.2, 1.0, 1.0)
        # in the state; 4 of its 10 ways missing (more than a few), two gaps of 667 m: rebuilt
        rels.append(relation(20, "County R", ways, set(short), 1000))
        # the same outside the state (a neighbour's county): rebuilt, but not a county of the state
        ways_n, short_n = ring_ways(2.2, 0.2, 2.8, 1.0)
        rels.append(relation(21, "County N", ways_n, set(short_n), 2000))
        # in the state, 4 of 10 missing, but the gaps are 0.03 degree (3.3 km): longer than the limit
        ways_l, short_l = ring_ways(1.2, 0.2, 1.8, 1.0, piece=0.015)
        rels.append(relation(22, "County L", ways_l, set(short_l), 3000))
        # in the state, 1 of its 6 ways missing (a few) and a gap of 0.1 degree: rebuilt as before
        ways_f = [[(0.2, 1.2), (1.0, 1.2)], [(1.0, 1.2), (1.0, 1.4)], [(1.0, 1.4), (1.0, 1.5)],
                  [(1.0, 1.5), (1.0, 1.8)], [(1.0, 1.8), (0.2, 1.8)], [(0.2, 1.8), (0.2, 1.2)]]
        rels.append(relation(23, "County F", ways_f, {2}, 4000))
        ex = made_up_extract(box(0, 0, 2, 2), "US-KS", "Kansas")
        ex["admin_relations"] = [r for r, _ in rels]
        ex["admin_member_ways"] = {w: g for _, gs in rels for w, g in gs.items()}
        return run_index(self, "ks", ex)

    def test_counties_rebuilt_and_kept(self):
        got, counts, db = self.build_index()
        self.assertEqual(2, counts["counties"])
        self.assertEqual({"County R", "County F"}, {n for n, v in got.items() if v[3] == "County, KS"})
        self.assertEqual([("r20", "County R"), ("r23", "County F")],
                         query(db, "SELECT p.osm, e.name FROM place p JOIN entry e ON e.id = p.entry_id "
                                   "WHERE p.place_type = 'county' ORDER BY p.osm"))

    def test_the_build_names_each_line_it_added(self):
        _, counts, db = self.build_index()
        self.assertEqual([
            "r20 County R (level 6, approximate: 4/10 member ways missing, gaps closed by straight lines of "
            "0.67, 0.67 km (at most 2 km each))",
            "r21 County N (level 6, approximate: 4/10 member ways missing, gaps closed by straight lines of "
            "0.67, 0.67 km (at most 2 km each))",
            "r23 County F (level 6, approximate: 1/6 member ways missing, gaps closed)",
        ], counts["boundaries_rebuilt"])
        self.assertEqual(["r22 County L (level 6, 4/10 member ways missing)"], counts["boundaries_not_rebuilt"])
        meta = dict(query(db, "SELECT key, value FROM meta WHERE key LIKE 'boundaries_%'"))
        self.assertEqual("; ".join(counts["boundaries_rebuilt"]), meta["boundaries_rebuilt"])


if __name__ == "__main__":
    unittest.main()
