"""in_place: whether a result is in the place the query's words name (0.1.43, S4; next-round item 29).

    python packbuilder/search/tests/test_in_place.py

Runs against a built search pack: BEAMLINE_SEARCH_DB, else data/search/pa-search.sqlite. Skips when there is
no pack (as the other pack tests do). Public places only.
"""
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
SEARCH = os.path.dirname(HERE)
REPO = os.path.abspath(os.path.join(SEARCH, "..", ".."))
DB = os.environ.get("BEAMLINE_SEARCH_DB") or os.path.join(REPO, "data", "search", "pa-search.sqlite")
sys.path.insert(0, SEARCH)
import query  # noqa: E402

ERIE = (42.1292, -80.0851)
HARRISBURG = (40.2637, -76.8823)


@unittest.skipUnless(os.path.isfile(DB), "no built search pack")
class InPlaceTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.e = query.SearchEngine(DB)

    def test_rows_of_a_named_town_say_whether_they_are_in_it(self):
        r = self.e.search("coffee in corry", *ERIE)
        self.assertTrue(r["results"])
        self.assertTrue(all(isinstance(x["in_place"], bool) for x in r["results"]))
        self.assertTrue(any(x["in_place"] for x in r["results"]), "a coffee place in Corry")
        corry = [x for x in r["results"] if x["in_place"]]
        self.assertTrue(all(query.haversine_km(41.9203, -79.6403, x["lat"], x["lon"]) < 15 for x in corry))

    def test_no_place_named_no_flag(self):
        r = self.e.search("coffee", *ERIE)
        self.assertTrue(r["results"])
        self.assertTrue(all(x["in_place"] is None for x in r["results"]))

    def test_a_town_and_zip_are_the_place(self):
        # S2: "<street>, <town>, pa <zip>": exact street rows, the town's in it
        r = self.e.search("123 peach st, erie, pa 16501", *ERIE)
        self.assertEqual("street", r["results"][0]["kind"])
        self.assertEqual("exact", r["results"][0]["tier"])
        self.assertTrue(r["results"][0]["in_place"])
        self.assertEqual(["Erie", "16501"], [p["match"] for p in r["parse"] if p["as"] == "place"])

    def test_a_village_town_or_zip_has_rows_in_it(self):
        # the review of 0.1.43: a named place that is not a municipality (a village or town in a township, a ZIP)
        # is no row's municipality, so before the fix every row said "not in it" ("None in Hershey") above its rows
        for q, at, (plat, plon) in (("gas in breezewood", HARRISBURG, (39.9990, -78.2404)),
                                    ("coffee in hershey", HARRISBURG, (40.2855, -76.6506)),
                                    ("pizza 16501", ERIE, (42.1208, -80.0958))):
            r = self.e.search(q, *at)
            self.assertTrue(r["results"], q)
            inside = [x for x in r["results"] if x["in_place"]]
            self.assertTrue(inside, q + ": some row is in the place")
            self.assertTrue(all(query.haversine_km(plat, plon, x["lat"], x["lon"]) < 8 for x in inside), q)

    def test_not_in_it_only_when_far(self):
        # a row is said to be outside a place that has no boundary of its own only when it is far from it;
        # near it and not linked to it is not known (None), so the screen keeps "Near <place>"
        far = query.SearchEngine(DB).rk["search"]["in_place_far_km"]
        for q, at in (("gas in breezewood", HARRISBURG), ("coffee in hershey", HARRISBURG), ("pizza 16501", ERIE),
                      ("east pittsburgh pa 15112", HARRISBURG), ("123 peach st 16501", ERIE)):
            r = self.e.search(q, *at)
            named = [p["match"] for p in r["parse"] if p["as"] == "place"]
            self.assertTrue(named, q)
            place = self.e.place_lookup(query.normalize.key(named[0]), at, suffixes=False)[0]
            bb = self.e.bbox_of(place[query.R_ID])
            for x in r["results"]:
                if x["in_place"] is False and x["kind"] == "poi":   # (a street's point is the one nearest the user)
                    d = query.haversine_km(x["lat"], x["lon"], min(max(x["lat"], bb[0]), bb[1]), min(max(x["lon"], bb[2]), bb[3]))
                    self.assertGreater(d, far, f"{q}: {x['title']}")
        r = self.e.search("east pittsburgh pa 15112", *HARRISBURG)
        self.assertFalse(all(x["in_place"] is False for x in r["results"]), "East Pittsburgh's own rows are not 'none in 15112'")


if __name__ == "__main__":
    unittest.main()
