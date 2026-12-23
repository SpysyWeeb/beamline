"""Tests of tools/gauge/route_gauge.py on a scripted engine and a made-up list of trips.

They import packbuilder/routing/route_lib.py, so they need the routing Python (3.12 with the pinned engine
package); no road data, nothing on the network. Test folders are made under the repository's git-ignored data/
folder (the gauge writes nowhere else) and removed at the end.

    <routing Python> -B -m unittest discover -s tools/gauge/route_tests -v
"""
import contextlib
import io
import json
import shutil
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "packbuilder" / "routing"))
sys.path.insert(0, str(REPO / "tools" / "gauge"))
import route_gauge as G  # noqa: E402
import test_presets as P  # noqa: E402  (its scripted engine and its made-up answers)

R = G.R
LOCS = P.LOCS
RIGHT, SHARP_LEFT, RAMP = 10, 14, 18


def way(time, *types):
    """An answer of one leg: a start, one instruction per given engine type, the arrival."""
    return P.trip((1, 0.1), *[(t, 1.0) for t in types], (4, 0.0), time=float(time))


def one(time, km=2.0, shape=""):
    """An answer of one instruction: by itself the route of way(time, RIGHT, RIGHT), 2 km long."""
    return P.trip((1, 0.1), (RIGHT, km), (4, 0.0), time=float(time), shape=shape)


def scripted(plain, member=None):
    """The plain request answers [plain] (so does every pool request); the pool's third request [member]."""
    return P.FakeActor(lambda req: member if member and P.auto(req).get("maneuver_penalty") == 300 else plain)


class Lots(P.FakeActor):
    """Counts the probes around a stop; none of them finds a lot."""
    probes = 0

    def trace_attributes(self, s):
        self.probes += 1
        raise RuntimeError("no match")


class Cards(unittest.TestCase):
    def test_same_route_from_both_types_is_one_card(self):
        cards = G.cards(scripted(way(600, RIGHT, RIGHT)), LOCS, ())
        self.assertEqual([["Fastest", "Simpler"]], [c["names"] for c in cards])
        self.assertEqual((600.0, 10, 2, 2), tuple(cards[0][k] for k in ("time_s", "minutes", "instructions", "turns")))
        self.assertAlmostEqual(2100.0, cards[0]["length_m"])

    def test_cards_are_the_sheets(self):
        def numbers(resp):
            return (resp["trip"]["summary"]["time"], R.instruction_count(resp))
        a = scripted(way(600, RIGHT, RIGHT, RIGHT), way(540, *[RIGHT] * 7))
        sheet, got = R.run_sheet(a, LOCS), G.cards(a, LOCS, ())
        self.assertEqual([(["Fastest", "Simpler"], *numbers(sheet["fastest"]))], [(c["names"], c["time_s"], c["instructions"]) for c in got])
        self.assertEqual((540.0, 7), numbers(sheet["fastest"]), "the quickest of the set, not the first request's route")

        def answer(req):
            if P.auto(req).get("exclude_tolls"):
                return P.NO_PATH
            return way(610, RIGHT) if P.auto(req).get("maneuver_penalty") == 300 else way(600, RIGHT, RIGHT)
        a = P.FakeActor(answer)
        sheet, got = R.run_sheet(a, LOCS, ("avoid_tolls",)), G.cards(a, LOCS, ("avoid_tolls",))
        self.assertEqual([(["Fastest"], *numbers(sheet["fastest"])), (["Simpler"], *numbers(sheet["simpler"]))],
                         [(c["names"], c["time_s"], c["instructions"]) for c in got])
        self.assertEqual([sheet["_ends"]] * 2, [c["_ends"] for c in got])
        self.assertEqual([], G.cards(P.FakeActor(lambda req: P.NO_PATH), LOCS, ()))

    def test_the_same_route_is_within_half_a_second_and_a_metre_with_as_many_points(self):
        three_points = P.R_encode_pts([(40.0, -77.0), (40.005, -77.0), (40.01, -77.0)])
        for what, other, same in (("0.4 s", one(600.4), True), ("0.6 s", one(600.6), False),
                                  ("0.9 m", one(600, km=2.0009), True), ("1.1 m", one(600, km=2.0011), False),
                                  ("points", one(600, shape=three_points), False)):
            with self.subTest(what):
                self.assertIs(same, G.same_route(G.card(way(600, RIGHT, RIGHT)), G.card(other)))

    def test_real_turns_are_the_engine_types_10_to_15_and_26(self):
        got = G.cards(scripted(way(600, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 26, 27)), LOCS, ())[0]
        self.assertEqual((12, 7), (got["instructions"], got["turns"]))

    def test_both_cards_go_to_one_end(self):
        a = Lots(lambda req: way(600, RIGHT))
        G.cards(a, [LOCS[0], dict(LOCS[1], _poi=True)], ())
        self.assertEqual(2, a.probes, "the stop is looked at once (two probes)")

    def test_shown_minutes_follow_the_app(self):
        # UnitFormatterTest.durations, and the edges of floor(s / 60 + 0.5)
        for s, minutes in ((0, 0), (29, 0), (29.9, 0), (30, 1), (89.9, 1), (90, 2), (12 * 60 + 10, 12), (59 * 60 + 29, 59),
                           (59 * 60 + 30, 60), (59 * 60 + 31, 60), (3900, 65), (7200, 120), (-3, 0), (float("nan"), 0)):
            self.assertEqual(minutes, G.shown_minutes(s), s)


class Letters(unittest.TestCase):
    def read(self, actor, options=()):
        row = G.read_trip(actor, LOCS, options)
        return row, G.summary([row])

    def two(self, fastest, simpler):
        """The counts of two cards the planner would not name so today: the gauge must still see each fault."""
        cards = [{"names": [n], **G.card(resp)} for n, resp in ((G.FASTEST, fastest), (G.SIMPLER, simpler))]
        behind, left_out = G.behind_quickest_s(scripted(fastest, simpler), {**cards[0], "_ends": LOCS}, ())
        row = {"cards": cards, "behind_s": behind, "left_out_s": left_out, "plan_ms": 1.0}
        return row, G.summary([row])

    def test_fastest_slower_than_simpler_is_counted(self):
        row, s = self.two(way(600, *[RIGHT] * 3), way(540, *[RIGHT] * 7))
        self.assertEqual([10, 9], [c["minutes"] for c in row["cards"]])
        self.assertEqual({"count": 1, "n": 1, "pct": 100.0}, s["A"])
        self.assertEqual({"count": 1, "n": 1, "pct": 100.0}, s["B"])
        self.assertEqual((1, 1), (s["C"]["count"], s["D"]["count"]), "7 instructions and 7 turns against 3")
        self.assertEqual((60.0, 60.0), (s["behind_quickest_s"]["middle"], s["behind_quickest_s"]["largest"]))

    def test_the_edges_of_a_b_and_c(self):
        _, s = self.two(way(604, *[RIGHT] * 3), way(601, *[RIGHT] * 3))
        self.assertEqual([0, 1, 1], [s[k]["count"] for k in "ABC"], "3 s behind, the same minutes shown, no instruction saved")
        row, s = self.two(way(600, RIGHT, RIGHT), one(599.6))
        self.assertEqual((0, 0.0), (s["B"]["count"], row["behind_s"]), "0.4 s quicker: the same route")

    def test_one_instruction_less_and_one_turn_less(self):
        _, s = self.two(way(600, RIGHT, RIGHT, RAMP), way(610, RIGHT, SHARP_LEFT))
        self.assertEqual([0, 0, 0, 0, 1, 0], [s[k]["count"] for k in G.LETTERS])
        _, s = self.read(scripted(way(600, RIGHT, RIGHT, RAMP, RAMP), way(610, RIGHT)))
        self.assertEqual([0, 0, 0, 0, 0, 1], [s[k]["count"] for k in G.LETTERS])

    def test_one_card_counts_no_letter_of_two_cards(self):
        _, s = self.read(scripted(way(600, RIGHT)))
        self.assertEqual((1, 0), (s["one_card"]["count"], s["two_cards"]["count"]))
        self.assertEqual({"count": 0, "n": 0, "pct": None}, s["C"])
        _, s = self.read(P.FakeActor(lambda req: P.NO_PATH))
        self.assertEqual((0, 1, 0), (s["planned"], s["failed"], s["A"]["n"]))

    def test_a_fastest_from_the_fallback_is_held_against_the_fallback_set(self):
        def answer(req):
            if P.auto(req).get("exclude_tolls"):
                return P.NO_PATH
            return way(540, *[RIGHT] * 7) if P.auto(req).get("maneuver_penalty") == 300 else way(600, *[RIGHT] * 3)
        fastest = {**G.card(way(600, *[RIGHT] * 3)), "_ends": LOCS}
        self.assertEqual((60.0, 0.0), G.behind_quickest_s(P.FakeActor(answer), fastest, ("avoid_tolls",)))
        _, s = self.read(P.FakeActor(answer), ("avoid_tolls",))
        self.assertEqual((0, 1), (s["B"]["count"], s["B"]["n"]), "the card is that set's quickest")

    @staticmethod
    def road(time, km, flag="highway"):
        return P.trip((1, 0.1), (RIGHT, 1.0), (RIGHT, km, flag), (4, 0.0), time=float(time))

    def test_a_quicker_route_with_more_of_the_avoided_road_is_left_out_and_no_fault(self):
        for flag, option, own_km in (("highway", "avoid_highways", 0.7), ("toll", "avoid_tolls", 0.3)):
            for quick, minute, five in ((600, 1, 1), (601, 1, 0), (840, 1, 0), (841, 0, 0)):
                with self.subTest(flag, quick=quick):
                    _, s = self.read(scripted(self.road(900, own_km, flag), self.road(quick, 8.0, flag)), (option,))
                    self.assertEqual((0, 0.0), (s["B"]["count"], s["behind_quickest_s"]["largest"]), "it was not allowed")
                    self.assertEqual((minute, five, 900.0 - quick), (s["left_out"]["minute"]["count"], s["left_out"]["five_minutes"]["count"],
                                                                     s["left_out"]["largest_s"]))
        _, s = self.read(scripted(self.road(900, 0.7), self.road(600, 8.0)))
        self.assertEqual((0, 0), (s["B"]["count"], s["left_out"]["minute"]["count"]), "without the option it is the Fastest card")

    def test_a_road_that_cannot_be_avoided_may_take_250_m_more_as_in_the_planner(self):
        for flag, own_km, km, numbers in (("highway", 0.7, 0.95, (300.0, 0.0)), ("highway", 0.7, 0.951, (0.0, 300.0)), ("highway", 0.4, 0.6, (0.0, 300.0)),
                                          ("toll", 0.3, 0.55, (300.0, 0.0)), ("toll", 0.3, 0.551, (0.0, 300.0)), ("toll", 0.0, 0.2, (0.0, 300.0))):
            own, quick = self.road(900, own_km, flag), self.road(600, km, flag)
            got = G.behind_quickest_s(scripted(own, quick), {**G.card(own), "_ends": LOCS}, (f"avoid_{flag}s",))
            self.assertEqual(numbers, got, f"{flag}: {own_km} km, the quicker one {km} km")

    def test_a_quicker_allowed_route_of_either_kind_of_request_is_counted(self):
        def answer(req):
            slow = P.auto(req).get("maneuver_penalty") != 300
            if P.auto(req).get("exclude_highways"):
                return self.road(700, 8.0) if slow else self.road(800, 0.4)
            return self.road(900, 0.7) if slow else self.road(850, 0.6)
        for time, behind in ((900, 100.0), (850, 50.0), (800, 0.0)):
            fastest = {**G.card(self.road(time, 0.7 if time == 900 else 0.4)), "_ends": LOCS}
            self.assertEqual((behind, time - 700.0), G.behind_quickest_s(P.FakeActor(answer), fastest, ("avoid_highways",)), time)


NAMES = ("Exampleton City Hall", "Example Street Library", "Sampleville Court House")
TRIPS = {
    "_about": "made up",
    "places": {"xx-exampleton-hall": {"name": NAMES[0], "kind": "city_hall", "state": "XX", "lat": 40.1234567, "lon": -77.7654321},
               "xx-example-library": {"name": NAMES[1], "kind": "library", "state": "XX", "lat": 40.2345678, "lon": -77.6543211},
               "xx-sampleville-court": {"name": NAMES[2], "kind": "courthouse", "state": "XX", "lat": 40.3456789, "lon": -77.5432112}},
    "trips": [{"id": "town-hall-to-library", "from": "xx-exampleton-hall", "to": "xx-example-library", "class": "town"},
              {"id": "middle-library-to-court", "from": "xx-example-library", "to": "xx-sampleville-court", "class": "middle"}],
}
SHARE = {"count", "n", "pct"}
RESULT_KEYS = {"format", "written", "options", "roads", "classes", "all", "town", "middle", "long", "planned", "failed",
               "one_card", "two_cards", "A", "B", "C", "D", "E_instruction", "E_turn", "behind_quickest_s", "plan_ms", "left_out", "minute", "five_minutes", "largest_s",
               "middle_where_b", "largest", "worst_tenth"} | SHARE


class Runs(unittest.TestCase):
    def setUp(self):
        (REPO / "data").mkdir(exist_ok=True)
        self.tmp = Path(tempfile.mkdtemp(prefix="route-gauge-test-", dir=REPO / "data"))
        self.addCleanup(shutil.rmtree, self.tmp)
        self.trips = self.tmp / "trips.json"
        self.trips.write_text(json.dumps(TRIPS), encoding="utf-8")

    def run_gauge(self, actor, out, trips=None):
        said = io.StringIO()
        with mock.patch.object(G, "engine", return_value=(actor, "made-up-roads")), contextlib.redirect_stdout(said):
            G.main(["names", "--device", str(self.tmp), "--trips", str(trips or self.trips), "--out", str(out)])
        return said.getvalue()

    def test_out_must_be_under_data(self):
        actor = Lots(lambda req: way(600, RIGHT))
        for out in (REPO / "tools" / "gauge" / "out", REPO / "data", self.tmp / ".." / ".." / "docs" / "out"):
            with self.assertRaises(SystemExit) as e:
                self.run_gauge(actor, out)
            self.assertIn("refused", str(e.exception))
        self.assertEqual([], actor.requests, "refused before the first trip")
        self.assertFalse((REPO / "tools" / "gauge" / "out").exists())

    def test_result_holds_no_place(self):
        said = self.run_gauge(Lots(lambda req: way(600, RIGHT)), self.tmp / "run")
        written = {p.name: p.read_text(encoding="utf-8") for p in (self.tmp / "run").iterdir()}
        self.assertEqual({"RESULT.json", "cards.json"}, set(written))
        places = TRIPS["places"]
        secret = [*NAMES, *places, *[t["id"] for t in TRIPS["trips"]], *[str(p[k]) for p in places.values() for k in ("lat", "lon")]]
        for text in (said, *written.values()):
            self.assertEqual([], [s for s in secret if s in text])
        result = json.loads(written["RESULT.json"])
        self.assertEqual(2, result["classes"]["all"]["planned"])

        def walk(v):
            if isinstance(v, dict):
                self.assertLessEqual(set(v), RESULT_KEYS)
                for w in v.values():
                    walk(w)
            elif isinstance(v, list):
                self.assertFalse(any(isinstance(w, float) for w in v), "no list of numbers")
        walk(result)

    def test_a_destination_of_a_public_kind_is_a_point_of_interest(self):
        def ends(kind):
            places = {k: dict(v, kind=kind) for k, v in TRIPS["places"].items()}
            self.trips.write_text(json.dumps(dict(TRIPS, places=places)), encoding="utf-8")
            return [[R.POI_KEY in loc for loc in locations] for _, locations in G.load_trips(self.trips)]
        for kind in G.POI_KINDS:
            self.assertEqual([[False, True]] * 2, ends(kind), kind)
        self.assertEqual([[False, False]] * 2, ends("address"))

    def test_a_wrong_trips_file_is_refused_without_naming_a_place(self):
        bad = self.tmp / "bad.json"
        for change in ({"class": "elsewhere"}, {"to": "xx-nowhere"}):
            bad.write_text(json.dumps(dict(TRIPS, trips=[dict(TRIPS["trips"][0], **change)])), encoding="utf-8")
            with self.assertRaises(SystemExit) as e:
                self.run_gauge(Lots(lambda req: way(600, RIGHT)), self.tmp / "run", bad)
            self.assertEqual("route gauge: trip 1 of the trips file has an unknown class or place", str(e.exception))

    def test_compare_pairs_the_same_trips(self):
        a, b = self.tmp / "a", self.tmp / "b"
        self.run_gauge(Lots(lambda req: way(600, RIGHT)), a)
        self.run_gauge(Lots(scripted(way(600, RIGHT, RIGHT), way(610, RIGHT)).answer), b)
        got = G.compare(a, b)["all"]
        self.assertEqual({"came": 2, "went": 0}, got["E_turn"])
        self.assertEqual({"came": 0, "went": 2}, G.compare(b, a)["all"]["E_turn"])
        self.assertEqual({"came": 0, "went": 0}, got["A"])
        self.assertEqual((2, 2, 2), (got["trips"], got["cards_changed"], got["fastest_changed"]))
        self.assertEqual(0, G.compare(a, a)["all"]["fastest_changed"])
        less = self.tmp / "less.json"
        less.write_text(json.dumps(dict(TRIPS, trips=TRIPS["trips"][:1])), encoding="utf-8")
        self.run_gauge(Lots(lambda req: way(600, RIGHT)), self.tmp / "c", less)
        with self.assertRaises(SystemExit):
            G.compare(a, self.tmp / "c")


if __name__ == "__main__":
    unittest.main()
