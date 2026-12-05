"""A feature inside the state that lies in no county and no municipality is kept (build.py, geo.py).

    python3 -m unittest discover -s packbuilder/search/tests

Made-up outlines, points, names and ZIP codes on a made-up grid (0 to 3 degrees). Needs numpy and
shapely (the build's own packages); skipped without them. The index step is run on a made-up
extract in a temporary folder: it imports no osmium (only the extract step reads a PBF).
"""
import array
import contextlib
import io
import json
import os
import pickle
import shutil
import sqlite3
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
try:
    import numpy as np
    import shapely
except ImportError:  # the build's packages are not installed here
    np = shapely = None
else:
    import build  # noqa: E402
    import geo  # noqa: E402

needs_geometry = unittest.skipIf(shapely is None, "numpy and shapely are not installed")
PLACE, STREET, POI = 1, 2, 3   # entry.kind (build.py KIND_PLACE, KIND_STREET, KIND_POI)


def box(x0, y0, x1, y1):
    return shapely.box(x0, y0, x1, y1)


def l_shape():
    """An L: the box 0..2 x 0..2 without its notch 1..2 x 1..2."""
    return shapely.Polygon([(0, 0), (2, 0), (2, 1), (1, 1), (1, 2), (0, 2)])


def boundary(oid, level, name, geom, **tags):
    return {"t": "r", "id": oid, "wkb": geom.wkb,
            "tags": dict(tags, boundary="administrative", admin_level=str(level), name=name)}


@needs_geometry
class AdminAreasTest(unittest.TestCase):
    def test_a_state_with_no_county_and_no_municipality(self):
        state = box(0, 0, 2, 2)
        bs = [boundary(1, 4, "State", state)]
        self.assertEqual(([], []), geo.admin_areas(bs, [state], state))

    def test_counties_and_municipalities_inside_the_state(self):
        geoms = [box(0, 0, 2, 2), box(0, 0, 1, 2), box(2.5, 0, 3, 2), box(0.2, 0.2, 0.4, 0.4),
                 box(0.6, 0.6, 0.8, 0.8), box(1, 0, 2, 2)]
        bs = [boundary(1, 4, "State", geoms[0]), boundary(2, 6, "County W", geoms[1]),
              boundary(3, 6, "County X", geoms[2]), boundary(4, 8, "Town M", geoms[3]),
              boundary(5, 7, "Level Seven", geoms[4]), boundary(6, 6, "", geoms[5])]
        # the county outside the state and the unnamed one are left out; level 7 only without level 8
        self.assertEqual(([1], [3]), geo.admin_areas(bs, geoms, geoms[0]))
        # without the town (level 8) the level-7 boundary, index 3 of the shorter list, is the municipality
        self.assertEqual(([1], [3]), geo.admin_areas(bs[:3] + bs[4:], geoms[:3] + geoms[4:], geoms[0]))


@needs_geometry
class LocalityTest(unittest.TestCase):
    def setUp(self):
        self.state = box(0, 0, 2, 2)
        self.counties = [box(0, 0, 1, 2)]
        self.munis = [box(0.2, 0.2, 0.4, 0.4)]

    def codes(self, xs, ys, munis, counties):
        xs, ys = np.array(xs, dtype=float), np.array(ys, dtype=float)
        m, c = geo.assign_points(xs, ys, munis), geo.assign_points(xs, ys, counties)
        only = geo.only_in_state(xs, ys, m, c, self.state)
        return geo.locality_codes(m, c, only, len(munis), len(counties)), only

    def test_municipality_county_state_only_outside(self):
        # in the town (and the county); in the county only; in the state only; outside the state
        (loc, n), only = self.codes([0.3, 0.6, 1.4, 2.4], [0.3, 1.6, 1.0, 1.0], self.munis, self.counties)
        nm = len(self.munis) + 1
        self.assertEqual([0, nm + 0, nm + 1, -1], loc.tolist())
        self.assertEqual(nm + 1 + 1, n)
        self.assertEqual([False, False, True, False], only.tolist())

    def test_no_county_and_no_municipality(self):
        (loc, n), only = self.codes([0.3, 1.4, 2.4], [0.3, 1.0, 1.0], [], [])
        self.assertEqual([1, 1, -1], loc.tolist())
        self.assertEqual(2, n)
        self.assertEqual([True, True, False], only.tolist())

    def test_an_l_shaped_state(self):
        # inside the L (two points); in the notch (inside the outline's box, outside the outline); outside
        xs, ys = np.array([0.5, 1.5, 1.5, 3.0]), np.array([1.5, 0.5, 1.5, 1.0])
        none = np.full(4, -1, dtype=np.int32)
        self.assertEqual([True, True, False, False], geo.only_in_state(xs, ys, none, none, l_shape()).tolist())

    def test_no_vertex_with_a_locality_gives_no_portion(self):
        sidx, starts, ends = geo.way_portions(np.array([0, 0, 1]), np.array([-1, -1, -1]), 2)
        self.assertEqual((0, 0, 0), (len(sidx), len(starts), len(ends)))

    def test_portions_of_two_ways_stay_apart(self):
        # one municipality and five counties (Hawaii has about that): the last county's code must
        # not run into the next way's municipality
        loc, n = geo.locality_codes(np.array([-1, -1, 0, 0]), np.array([4, 4, -1, -1]),
                                    np.zeros(4, bool), n_muni=1, n_county=5)
        sidx, starts, ends = geo.way_portions(np.array([0, 0, 1, 1]), loc, n)
        self.assertEqual([[0, 1], [2, 3]], [sidx[s:e].tolist() for s, e in zip(starts, ends)])


def made_up_extract(state_geom, iso, name, boundaries=(), places=(), roads=(), pois=(), addrs=()):
    """An extract as osm_extract.run returns it, with only what the index step reads. A POI is
    (name, lon, lat, tags) or (name, lon, lat, tags, is_area)."""
    strings = {"": 0}

    def sid(s):
        return strings.setdefault(s, len(strings)) if s else 0
    a = {"street": array.array("i"), "city": array.array("i"), "pc": array.array("i"),
         "lon": array.array("d"), "lat": array.array("d")}
    for lon, lat, street, city, pc in addrs:
        a["street"].append(sid(street))
        a["city"].append(sid(city))
        a["pc"].append(sid(pc))
        a["lon"].append(lon)
        a["lat"].append(lat)
    a["strings"] = list(strings)
    poi_rows = []
    for i, (nm, lon, lat, tags, *is_area) in enumerate(pois):
        area = bool(is_area and is_area[0])
        poi_rows.append({"t": "w" if area else "n", "id": 300 + i, "lon": lon, "lat": lat, "area": area,
                         "tags": dict(tags, name=nm), "cats": ["fuel"]})
    return {
        "timestamp": "2026-01-01T00:00:00Z", "admin_relations": [], "admin_member_ways": {},
        "boundaries": [boundary(1, 4, name, state_geom, **{"ISO3166-2": iso})] + list(boundaries),
        "places": [{"t": "n", "id": 100 + i, "lon": lon, "lat": lat, "tags": {"name": nm, "place": kind}}
                   for i, (nm, kind, lon, lat) in enumerate(places)],
        "roads": [{"id": 200 + i, "hw": "residential", "name": nm, "ref": None, "alt": [],
                   "wkb": shapely.LineString(pts).wkb} for i, (nm, pts) in enumerate(roads)],
        "pois": poi_rows, "parks": [], "signals": [], "addr": a,
    }


def run_index(test, state, ex, log=None):
    """Runs the index step on ex; returns {name: (kind, muni name, county name, subtitle)}, the
    step's counts and the database's path (removed when the test ends). The step's output is added to
    the list log when one is given."""
    d = tempfile.mkdtemp(prefix="beamline-no-county-")
    test.addCleanup(shutil.rmtree, d, ignore_errors=True)
    old = build.OUT_DIR, build.WORK_DIR

    def restore():
        build.OUT_DIR, build.WORK_DIR = old
    test.addCleanup(restore)
    build.OUT_DIR, build.WORK_DIR = os.path.join(d, "out"), os.path.join(d, "work")
    os.makedirs(build.WORK_DIR)
    os.makedirs(build.OUT_DIR)
    with open(build.extract_path(state), "wb") as f:
        pickle.dump(ex, f)
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        build.step_index(state, force=True, use_addr_key=False)
    if log is not None:
        log.append(out.getvalue())
    rows = query(build.db_path(state), "SELECT e.name, e.kind, m.name, c.name, e.subtitle FROM entry e "
                 "LEFT JOIN entry m ON m.id = e.muni_id LEFT JOIN entry c ON c.id = e.county_id")
    with open(build.stats_path(state), encoding="utf-8") as f:
        counts = json.load(f)["index"]["counts"]
    got = {}
    for name, kind, muni, county, sub in rows:
        test.assertNotIn(name, got, "made-up names are unique")
        got[name] = (kind, muni, county, sub)
    return got, counts, build.db_path(state)


def query(db_file, sql):
    db = sqlite3.connect(db_file)
    try:
        return db.execute(sql).fetchall()
    finally:
        db.close()


@needs_geometry
class NoCountyNoMunicipalityTest(unittest.TestCase):
    """A state like the District of Columbia: one state outline (here an L), no county, no municipality."""

    def test_every_feature_inside_is_kept_with_the_state_alone(self):
        ex = made_up_extract(
            l_shape(), "US-DC", "District of Columbia",
            places=[("Place A", "city", 0.5, 0.5), ("Place N", "town", 1.5, 1.5), ("Place X", "town", 3.0, 3.0)],
            roads=[("Street A", [(0.2, 0.5), (0.4, 0.5), (0.6, 0.5)]),
                   ("Road N", [(1.4, 1.5), (1.6, 1.5)]),
                   ("Road X", [(2.6, 0.5), (2.8, 0.5)]),
                   ("Road E", [(2.5, 0.5), (1.8, 0.5), (1.6, 0.5)])],
            pois=[("Gas A", 0.5, 0.6, {}),
                  ("Gas B", 0.6, 0.4, {"addr:housenumber": "1", "addr:street": "Street A"}),
                  ("Gas N", 1.5, 1.6, {}), ("Gas X", 3.0, 3.0, {})],
            addrs=[(0.5 + i * 0.002, 0.5, "street a", "place a", "00101") for i in range(3)]
            + [(1.5 + i * 0.002, 1.5, "road n", "place n", "00102") for i in range(3)]
            + [(3.0 + i * 0.002, 3.0, "road x", "place x", "00103") for i in range(3)])
        got, counts, _ = run_index(self, "dc", ex)
        self.assertEqual({
            "Place A": (PLACE, None, None, "DC"),
            "Street A": (STREET, None, None, "DC"),
            "Road E": (STREET, None, None, "DC"),          # its part inside the state
            "Gas A": (POI, None, None, "DC"),
            "Gas B": (POI, None, None, "1 Street A, DC"),
            "00101": (PLACE, None, None, "ZIP code - Place A, DC"),
        }, got)   # dropped: what lies in the L's notch (N: inside the outline's box, outside the
        #           outline) or outside the box (X)
        self.assertEqual(0, counts["counties"])
        self.assertEqual(0, counts["municipalities"])
        self.assertEqual({"places": 1, "streets": 2, "pois": 2, "address_points": 3}, counts["inside_state_no_county"])


@needs_geometry
class CountyAndMunicipalityTest(unittest.TestCase):
    """One county over the west half of the state and one town in it. What lies in the county or the
    town keeps the county and the town it has always had (the same rows as before the rule); what
    lies in the state outside the county is kept with the state alone; what lies outside is dropped."""

    def test_county_town_state_and_outside(self):
        ex = made_up_extract(
            box(0, 0, 2, 2), "US-KS", "Kansas",
            boundaries=[boundary(2, 6, "County W", box(0, 0, 1, 2)),
                        boundary(3, 8, "Township M", box(0.2, 0.8, 0.6, 1.2), border_type="township")],
            places=[("Place M", "hamlet", 0.4, 1.0), ("Place W", "hamlet", 0.8, 1.6),
                    ("Place E", "hamlet", 1.6, 1.0), ("Place X", "hamlet", 3.0, 1.0)],
            roads=[("Road M", [(0.3, 0.9), (0.5, 0.9)]), ("Road W", [(0.7, 1.6), (0.9, 1.6)]),
                   ("Road E", [(1.4, 0.6), (1.6, 0.6)]), ("Road X", [(2.8, 0.6), (3.0, 0.6)])],
            pois=[("Gas M", 0.4, 1.1, {}), ("Gas W", 0.8, 1.4, {}), ("Gas E", 1.6, 1.4, {}), ("Gas X", 3.0, 1.4, {})],
            addrs=[(0.4 + i * 0.002, 0.9, "road m", "place m", "00101") for i in range(3)]
            + [(1.5 + i * 0.002, 0.6, "road e", "place e", "00102") for i in range(3)]
            + [(2.9 + i * 0.002, 0.6, "road x", "place x", "00103") for i in range(3)])
        got, counts, _ = run_index(self, "ks", ex)
        self.assertEqual({
            # in the county and the town: as before the rule
            "County W": (PLACE, None, None, "County, KS"),
            "Township M": (PLACE, "Township M", "County W", "Township, County W, KS"),
            "Place M": (PLACE, "Township M", "County W", "Hamlet in Township M, County W"),
            "Place W": (PLACE, None, "County W", "Hamlet in County W"),
            "Road M": (STREET, "Township M", "County W", "Township M, County W"),
            "Road W": (STREET, None, "County W", "County W"),
            "Gas M": (POI, "Township M", "County W", "Township M"),
            "Gas W": (POI, None, "County W", "County W"),
            "00101": (PLACE, None, "County W", "ZIP code - Place M, KS"),
            # in the state, in no county and no town: kept with the state alone
            "Place E": (PLACE, None, None, "KS"),
            "Road E": (STREET, None, None, "KS"),
            "Gas E": (POI, None, None, "KS"),
            "00102": (PLACE, None, None, "ZIP code - Place E, KS"),
        }, got)   # Place X, Road X, Gas X and ZIP 00103 lie outside the state: dropped
        self.assertEqual({"places": 1, "streets": 1, "pois": 1, "address_points": 3}, counts["inside_state_no_county"])


@needs_geometry
class PoiOrderTest(unittest.TestCase):
    """A POI kept only because it lies in the state comes after every POI in a county, whatever the
    extract's order: it never takes the place of its twin in the county (the same name, category and
    cell: one is kept) and never takes an earlier brand id."""

    TWIN_COUNTY = ("Gas T", 0.9999, 1.0, {}, False)        # a node in the county
    TWIN_STATE = ("Gas T", 1.0001, 1.0, {}, True)          # its building, just outside the county
    BRAND_STATE = ("Shop Q", 1.5, 0.5, {"brand": "Brand Q"})
    BRAND_COUNTY = ("Shop P", 0.5, 0.5, {"brand": "Brand P"})
    # the POIs only in the state first, then the other way round
    ORDERS = {"state first": [TWIN_STATE, BRAND_STATE, TWIN_COUNTY, BRAND_COUNTY],
              "county first": [BRAND_COUNTY, TWIN_COUNTY, BRAND_STATE, TWIN_STATE]}

    def runs(self):
        """(order, entries, database) of the index step on each order."""
        out = []
        for label, pois in self.ORDERS.items():
            ex = made_up_extract(box(0, 0, 2, 2), "US-KS", "Kansas",
                                 boundaries=[boundary(2, 6, "County W", box(0, 0, 1, 2))], pois=pois)
            got, _, db = run_index(self, "ks", ex)
            out.append((label, got, db))
        return out

    def test_the_twin_in_the_county_is_kept(self):
        for label, got, db in self.runs():
            with self.subTest(label):
                self.assertEqual((POI, None, "County W", "County W"), got["Gas T"])
                self.assertEqual([(0,)], query(db, "SELECT p.is_area FROM poi p JOIN entry e ON e.id = p.entry_id "
                                                   "WHERE e.name = 'Gas T'"))   # the node, not the building

    def test_the_brand_in_the_county_keeps_number_1(self):
        for label, got, db in self.runs():
            with self.subTest(label):
                self.assertEqual([(1, "Brand P"), (2, "Brand Q")], query(db, "SELECT id, name FROM brand ORDER BY id"))

    def test_the_poi_only_in_the_state_is_the_last_poi(self):
        for label, got, db in self.runs():
            with self.subTest(label):
                ids = dict(query(db, "SELECT name, id FROM entry WHERE kind = 3"))
                self.assertEqual(max(ids.values()), ids["Shop Q"])
                self.assertEqual((POI, None, None, "KS"), got["Shop Q"])


if __name__ == "__main__":
    unittest.main()
