"""A street in no municipality is linked to the ZIP codes and postal towns of the address points beside it
(build.py, geo.py nearest_same_name).

    python3 -m unittest discover -s packbuilder/search/tests

Made-up county, town, streets and ZIP codes in the made-up extract of test_no_county.py; needs numpy and
shapely, skipped without them.
"""
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import query as engine  # noqa: E402
from test_no_county import boundary, box, made_up_extract, needs_geometry, np, query, run_index, shapely  # noqa: E402

A, B, C, SLIP = "21001", "21002", "21003", "21009"
NEARBY, POSTAL_TOWN, ZIP = 3, 4, 5   # context.source


def beside(street, x0, x1, y, code, town="", n=4):
    """n address points of the street, 40 m north of its line from x0 to x1 at latitude y."""
    return [(x0 + (x1 - x0) * (i + 1) / (n + 1), y + 0.00036, street, town, code) for i in range(n)]


@needs_geometry
class StreetZipTest(unittest.TestCase):
    """One county, and Town M from 1.0 to 1.3 east. Two streets of one name are written "Oak Street" and
    "Oak St", so that a test can tell them apart: the search takes both as "oak street"."""

    def setUp(self):
        ex = made_up_extract(
            box(0, 0, 2, 2), "US-MD", "Maryland",
            boundaries=[boundary(2, 6, "County W", box(0, 0, 2, 2)), boundary(3, 8, "Town M", box(1.0, 0.4, 1.3, 0.6))],
            places=[("Alpha", "village", 0.2, 0.6), ("Beta", "village", 0.4, 0.7), ("Gamma", "village", 1.1, 0.605)],
            roads=[("Oak Street", [(0.10, 0.5), (0.12, 0.5)]), ("Oak St", [(0.60, 0.5), (0.62, 0.5)]),
                   ("Long Road", [(0.1, 1.0), (0.4, 1.0), (0.7, 1.0)]), ("Slant Road", [(0.1, 0.1), (0.5, 0.5)]),
                   ("Border Road", [(0.90, 0.5), (0.9999, 0.5)]), ("Border Rd", [(1.0001, 0.5), (1.10, 0.5)]),
                   ("Alpha Lane", [(0.19, 0.6), (0.20, 0.6), (0.21, 0.6)]), ("Empty Lane", [(0.8, 1.5), (0.82, 1.5)]),
                   ("Town Street", [(1.09, 0.59), (1.10, 0.59), (1.11, 0.59)])],
            # one point of the second street, and two among many of the road through three ZIP codes, have a wrong one
            addrs=beside("oak street", 0.10, 0.12, 0.5, A, "alpha")
            + beside("oak street", 0.60, 0.62, 0.5, B) + beside("oak street", 0.60, 0.62, 0.5, SLIP, n=1)
            + beside("long road", 0.1, 0.3, 1.0, A, n=8) + beside("long road", 0.3, 0.5, 1.0, B, n=8)
            + beside("long road", 0.5, 0.7, 1.0, C, n=8) + beside("long road", 0.40, 0.42, 1.0, SLIP, n=2)
            # the second four lie in the box of Slant Road, kilometres from its line
            + beside("slant road", 0.100, 0.101, 0.1, A) + beside("slant road", 0.40, 0.42, 0.1, SLIP)
            # the second four lie in the town, less than 200 m from the end of the road outside it
            + beside("border road", 0.90, 0.99, 0.5, A) + beside("border road", 1.0001, 1.0015, 0.5, C)
            # half of the points beside each of these two streets name the village it runs by, half another place
            + beside("alpha lane", 0.19, 0.21, 0.6, A, "alpha") + beside("alpha lane", 0.19, 0.21, 0.6, A, "beta")
            + beside("town street", 1.09, 1.11, 0.59, C, "gamma") + beside("town street", 1.09, 1.11, 0.59, C, "town m"))
        self.db = run_index(self, "md", ex)[2]

    def links(self, street, source):
        return dict(query(self.db, "SELECT p.name, c.weight FROM entry e JOIN context c ON c.entry_id = e.id JOIN entry p "
                          f"ON p.id = c.place_id WHERE e.kind = 2 AND e.name = '{street}' AND c.source = {source}"))

    def test_two_streets_of_one_name_in_one_county_keep_their_own_zip(self):
        """And the one point with a wrong ZIP code gives no link."""
        self.assertEqual({A: 1.0}, self.links("Oak Street", ZIP))
        self.assertEqual({B: 1.0}, self.links("Oak St", ZIP))

    def test_a_road_through_three_zips_has_the_three_and_not_the_rare_one(self):
        self.assertEqual({A: 1.0, B: 1.0, C: 1.0}, self.links("Long Road", ZIP))

    def test_points_inside_the_box_of_a_road_but_not_beside_it_do_not_count(self):
        self.assertEqual({A: 1.0}, self.links("Slant Road", ZIP))

    def test_a_road_that_ends_at_a_town_does_not_take_the_towns_zip(self):
        self.assertEqual({A: 1.0}, self.links("Border Road", ZIP))
        self.assertEqual({C: 1.0}, self.links("Border Rd", ZIP))

    def test_the_postal_town(self):
        self.assertEqual({"Alpha": 1.0}, self.links("Oak Street", POSTAL_TOWN))

    def test_a_postal_town_near_by_weighs_no_less_than_a_place_near_by(self):
        """Alpha Lane runs through Alpha: linked with weight 1 as a place near by, 0.5 as the town of half of its
        points."""
        self.assertEqual({"Alpha": 1.0, "Beta": 0.5}, self.links("Alpha Lane", POSTAL_TOWN))
        self.assertEqual({}, self.links("Alpha Lane", NEARBY))

    def test_a_street_in_a_town_keeps_its_own_rule(self):
        """The postal town with its share of the points, though it is near by too; not the town the street is in."""
        self.assertEqual({C: 1.0}, self.links("Town Street", ZIP))
        self.assertEqual({"Gamma": 0.5}, self.links("Town Street", POSTAL_TOWN))

    def test_a_street_without_address_points_has_no_link(self):
        self.assertEqual({}, self.links("Empty Lane", ZIP))

    def test_the_typed_zip_finds_the_street_and_says_it_is_there(self):
        search = engine.SearchEngine(self.db)
        self.addCleanup(search.db.close)
        first = search.search(f"oak street {B} ", 0.5, 0.11)["results"][0]
        self.assertEqual(("Oak St", True), (first["title"], first["in_place"]))


@needs_geometry
class NearestSameNameTest(unittest.TestCase):
    def test_the_nearest_line_of_the_points_own_name_within_the_limit(self):
        import geo
        lines = shapely.linestrings([[(1, 60), (1.1, 60)], [(1, 60.002), (1.1, 60.002)], [(1, 60.001), (1.1, 60.001)]])
        # at 60 degrees north 0.001 degree is 111 m to the north and 56 m to the east
        points = [(1, 1.05, 60.0009), (1, 1.05, 60.0021), (2, 1.05, 60.0), (1, 1.103, 60.0), (1, 1.105, 60.0), (3, 1.05, 60.0)]
        key, x, y = (np.array(v) for v in zip(*points))
        self.assertEqual([0, 1, 2, 0, -1, -1],
                         geo.nearest_same_name(key, x, y, np.array([1, 1, 2]), lines, 200).tolist())
        self.assertEqual([], geo.nearest_same_name(key[:0], x[:0], y[:0], np.array([1, 1, 2]), lines, 200).tolist())


if __name__ == "__main__":
    unittest.main()
