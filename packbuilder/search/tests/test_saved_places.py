"""Tests of packbuilder/search/saved_places.py (docs/architecture-saved-places.md 9 and 10.1 item 16).

    python3 -m unittest discover -s packbuilder/search/tests -p test_saved_places.py

The three fixtures are the ones android/core/search's SavedPlacesTest reads (paths from the
repository root), so the Python and Kotlin readers, name keys and matching are checked against
the same data. Made-up places at public points in Erie only.
"""
from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(REPO / "packbuilder" / "search"))
import saved_places as sp  # noqa: E402

FIX = REPO / "android" / "core" / "search" / "src" / "test" / "resources" / "saved"
V1 = FIX / "saved-places-v1.json"
MATCHING = json.loads((FIX / "saved-matching.json").read_text(encoding="utf-8"))
NAME_KEYS = json.loads((FIX / "saved-name-keys.json").read_text(encoding="utf-8"))["names"]
QUOKKA = {"id": "s1234567890abcdef", "kind": "other", "name": "Quokka Shop", "lat": 42.06875, "lon": -80.09813,
          "place_name": "Millcreek Mall", "subtitle": "5800 Peach Street, Erie", "category": "mall"}


def doc(places, **top):
    d = {"format": "beamline-saved-places/1", "show_on_map": True, "places": places}
    d.update(top)
    return json.dumps(d)


def other(i: int, name: str, **kw):
    p = {"id": "s%016x" % i, "kind": "other", "name": name, "lat": 42.06875, "lon": -80.09813, "place_name": "Millcreek Mall"}
    p.update(kw)
    return p


class SavedPlacesTest(unittest.TestCase):
    def test_fixture_v1_loads_in_store_order(self):
        places = sp.load(V1)
        self.assertEqual([p["name"] for p in places], ["Home", "Work", "Quokka Shop"])
        self.assertEqual(places[0],
                         {"id": "s0a1b2c3d4e5f6071", "kind": "home", "name": "Home", "lat": 42.13646, "lon": -80.08718,
                          "place_name": "Erie Maritime Museum", "subtitle": "100 East Front Street, Erie", "category": "museum"})
        self.assertNotIn("subtitle", places[1])
        self.assertEqual(places[1]["place_name"], "42.08418, -80.17321")

    def test_matching_equals_the_shared_cases(self):
        for case in MATCHING["cases"]:
            with self.subTest(typed=case["typed"]):
                places = sp.load_text(json.dumps(MATCHING["file"]))
                got = [p["name"] for p in sp.matching(places, case["typed"], MATCHING["rules"])]
                self.assertEqual(got, case["expect"])

    def test_matching_never_more_than_max_rows(self):
        places = sp.load_text(json.dumps(MATCHING["file"]))
        for typed in ("m", "mo", "o", "s", "h"):
            self.assertLessEqual(len(sp.matching(places, typed, MATCHING["rules"])), 3)

    def test_name_key_equals_the_shared_list(self):
        for pair in NAME_KEYS:
            with self.subTest(name=pair["name"]):
                self.assertEqual(sp.name_key(pair["name"]), pair["key"])

    def test_name_key_examples_of_sp26(self):
        for name, key in (("Mom's", "moms"), ("moms", "moms"), ("Café", "cafe"), ("cafe", "cafe"), ("Дом", "дом"),
                          ("家", "家"), ("***", ""), ("HOME", "home"), ("Home!", "home"), ("work ", "work"), ("Äpfel", "apfel"),
                          # the zero-width joiner of a family emoji is a format character: dropped
                          ("\U0001F468\u200D\U0001F469\u200D\U0001F467\u200D\U0001F466", "\U0001F468\U0001F469\U0001F467\U0001F466")):
            with self.subTest(name=name):
                self.assertEqual(sp.name_key(name), key)
        self.assertNotEqual(sp.name_key("\U0001F3E0"), sp.name_key("\U0001F3E1"))

    def test_order_by_name_key_then_id(self):
        places = sp.load_text(doc([other(3, "Mom's"), other(2, "apple"), other(1, "Äpfel"),
                                   {"id": "s00000000000000ff", "kind": "work", "name": "Work", "lat": 42.08418, "lon": -80.17321,
                                    "place_name": "42.08418, -80.17321"}]))
        self.assertEqual([p["name"] for p in places], ["Work", "Äpfel", "apple", "Mom's"])

    def test_broken_structure(self):
        for text in (
            '{"format": "beamline-saved-places/1", "places": [{"id": "s1234567890abcdef", "name": "Quokka Shop", "lat": 42.0687',
            doc([dict(QUOKKA, id="s0000000000000001", kind="home"), dict(QUOKKA, id="s0000000000000002", kind="home")]),
            doc([QUOKKA, dict(QUOKKA, name="Other")]),
            doc([dict(QUOKKA, id="x12")]),
            doc([dict(QUOKKA, lat=91)]),
            doc([dict(QUOKKA, name="")]),
            doc([dict(QUOKKA, kind="garage")]),
            json.dumps({"show_on_map": True, "places": [QUOKKA]}),
            doc([dict(QUOKKA, lat="42.06875")]),
            doc([dict(QUOKKA, subtitle=None)]),
            doc([QUOKKA], show_on_map="yes"),
            doc([dict(QUOKKA, lat=True)]),
            '{"format": "beamline-saved-places/1", "places": [{"id": "s1234567890abcdef", "kind": "other", "name": "Q", '
            '"lat": NaN, "lon": -80.09813, "place_name": "M"}]}',
            json.dumps([QUOKKA]),
            doc([QUOKKA], format="beamline-saved-places/x"),
            doc([QUOKKA], format="other-format/1"),
        ):
            with self.subTest(text=text):
                with self.assertRaises(sp.SavedPlacesError) as e:
                    sp.load_text(text)
                self.assertEqual(e.exception.kind, "broken")
                # the error never carries the file's text (PV2)
                self.assertNotIn("quokka", str(e.exception).lower())
                self.assertNotIn("42.068", str(e.exception))

    def test_newer_format(self):
        with self.assertRaises(sp.SavedPlacesError) as e:
            sp.load_text(doc([QUOKKA], format="beamline-saved-places/2"))
        self.assertEqual(e.exception.kind, "newer")

    def test_read_as_they_are(self):
        long_name = "x" * 60
        places = sp.load_text(doc(
            [other(1, long_name), other(2, "Mom's"), other(3, "moms"), other(4, "Home"),
             {"id": "s00000000000000aa", "kind": "home", "name": "House", "lat": 42.13646, "lon": -80.08718,
              "place_name": "Erie Maritime Museum"}]
            + [other(0x1000 + i, "Place %03d" % i) for i in range(120)]))
        names = [p["name"] for p in places]
        self.assertEqual((names[0], places[0]["kind"]), ("Home", "home"))   # a home reads as "Home" whatever it says
        self.assertLessEqual({long_name, "Mom's", "moms"}, set(names))
        self.assertEqual(sum(1 for p in places if p["kind"] == "other"), 124)

    def test_unknown_keys_are_ignored_and_notice_allowed(self):
        places = sp.load_text(doc([dict(QUOKKA, color="blue")], notice="broken", extra={"a": 1}))
        self.assertEqual(places[0]["name"], "Quokka Shop")
        self.assertNotIn("color", places[0])

    def test_check_command_prints_counts_only(self):
        def check(file):
            return subprocess.run([sys.executable, str(REPO / "packbuilder" / "search" / "saved_places.py"), "--check", str(file)],
                                  capture_output=True, text=True)
        ok = check(V1)
        self.assertEqual(ok.returncode, 0)
        self.assertIn("3 places", ok.stdout)
        self.assertIn("home 1, work 1, other 1", ok.stdout)
        for word in ("Quokka", "Millcreek", "Maritime", "42.", "80."):
            self.assertNotIn(word, ok.stdout + ok.stderr)
        with tempfile.TemporaryDirectory() as folder:
            bad = Path(folder) / "saved-places.json"
            bad.write_text("{", encoding="utf-8")
            r = check(bad)
        self.assertEqual(r.returncode, 1)
        self.assertIn("broken", r.stdout)


if __name__ == "__main__":
    unittest.main()
