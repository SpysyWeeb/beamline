"""'route N' finds the state road N in every state: the letters before a state road's number are the
state's own (build.py route_aliases).

    python3 -m unittest discover -s packbuilder/search/tests

Made-up roads and a made-up shop in the made-up extract of test_no_county.py; needs numpy and shapely,
skipped without them.
"""
import os
import sys
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.dirname(HERE))
import build  # noqa: E402
import query as engine  # noqa: E402
from test_no_county import box, made_up_extract, needs_geometry, run_index  # noqa: E402

# The postal codes that the search keys write as an everyday word (abbreviations.json): "CO 7" is "county 7".
# A county's road may be called that, so the roads of these states get no other spelling.
EVERYDAY_WORDS = {"co": "county", "mt": "mount", "ne": "northeast"}


class StateTableTest(unittest.TestCase):
    def test_no_state_takes_an_everyday_word_for_its_roads(self):
        """A state that fails here has a postal code that became a word, or a new line in
        STATE_ROAD_PREFIXES: decide what its roads are to be found by, then name it here."""
        self.assertEqual(51, len(build.STATES))
        for state, row in build.STATES.items():
            with self.subTest(state=state):
                own = {"oh": {"state route", "oh"}}.get(state, set() if state in EVERYDAY_WORDS else {state})
                self.assertEqual({"us"} | own, set(build.route_aliases(row["abbr"])))

    def test_pennsylvania_as_before(self):
        self.assertEqual({"us": ["route"], "pa": ["route", "state route"]}, build.route_aliases("PA"))


@needs_geometry
class RouteNamesTest(unittest.TestCase):
    def finder(self, state, iso, name, ref):
        """What a search beside the roads finds first in a made-up state: Long Way carries ref, Other Way
        "US 9", and the shop between them is named after road 2."""
        ex = made_up_extract(box(0, 0, 2, 2), iso, name,
                             roads=[("Long Way", [(0.2, 0.5), (0.5, 0.5), (0.9, 0.5)]),
                                    ("Other Way", [(0.2, 0.9), (0.5, 0.9), (0.9, 0.9)])],
                             pois=[("Route 2 Tires", 0.5, 0.56, {})])
        ex["roads"][0]["ref"], ex["roads"][1]["ref"] = ref, "US 9"
        search = engine.SearchEngine(run_index(self, state, ex)[2])
        self.addCleanup(search.db.close)
        return lambda text: next((r["title"] for r in search.search(text, 0.52, 0.5)["results"]), None)

    def test_two_states_that_write_their_roads_differently(self):
        for state, iso, name, ref in (("md", "US-MD", "Maryland", "MD 2"), ("oh", "US-OH", "Ohio", "SR 2")):
            first = self.finder(state, iso, name, ref)
            for text in ("route 2 ", "rt 2 ", "state route 2 ", "sr 2 ", f"{state} 2 "):
                with self.subTest(state=state, text=text):
                    self.assertEqual("Long Way", first(text))
            with self.subTest(state=state, text="route 9 "):
                self.assertEqual("Other Way", first("route 9 "))

    def test_a_road_of_the_next_state_is_not_this_states_road(self):
        first = self.finder("md", "US-MD", "Maryland", "PA 2")
        self.assertEqual("Route 2 Tires", first("route 2 "))
        self.assertEqual("Long Way", first("pa 2 "))


if __name__ == "__main__":
    unittest.main()
