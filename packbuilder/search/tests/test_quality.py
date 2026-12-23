"""The drawn questions (quality.py): what is asked, what counts as right, and that no house number leaves the tool.

    python3 -m unittest discover -s packbuilder/search/tests -p test_quality.py

A made-up small pack of a made-up piece of Kansas, and a second one beside it: made-up names, ZIP codes and house
numbers. Standard library only: the tables are the builder's own (build.py), filled here by hand.
"""
import contextlib
import io
import json
import os
import re
import shutil
import sqlite3
import sys
import tempfile
import traceback
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
import build  # noqa: E402
import normalize  # noqa: E402
import quality  # noqa: E402
import rules  # noqa: E402

PLACE, STREET, POI = 1, 2, 3
LAT, LON = 38.0, -98.0                             # the middle of the made-up town; the rest lies around it
# (street, numbers, north, east, ZIP, postal town)
HOUSES = [("Alder Street", range(90401, 90411), 0.001, 0.001, "00101", "Exampleton"),
          ("Birch Lane East", range(70301, 70311), 0.1, 0.001, "00101", "Exampleton")]

# (name, type, north, east, municipality): offsets in degrees; a municipality is its own
PLACES = [("Exampleton", "town", 0, 0), ("Sampleville", "village", 0.2, 0), ("Village of Testburg", "village", 0, 0.3),
          ("Mockham", "hamlet", 0.4, -0.3), ("Sampleville", "hamlet", -0.4, 0.3), ("00101", "zip", 0, 0),
          ("Mock County", "county", 0.1, 0.1)]
# (name, other names, category, brand, north, east, municipality, postcode)
SHOPS = [("Fictive Pizza", (), "pizza", None, 0.01, 0, "Exampleton", "00101"),
         ("Mockham Pizza", (), "pizza", None, 0.41, -0.3, None, None),
         ("Toy Museum", ("Doll House",), "museum", None, 0, 0.01, "Exampleton", None)] + [
    (f"Quokka Fuel {i}", ("Quokka Fuel",), "fuel", "Quokka Fuel", 0.02 * i, 0.001, "Exampleton" if i < 3 else None, None)
    for i in range(10)]
# (name, other names, class, length in m, north, east, municipality)
ROADS = [("KS 7", (), "primary", 9000, 0.05, 0.05, None), ("KS 9", (), "primary", 800, 0.05, 0.1, None),
         ("Made-up Freeway", ("I 88",), "motorway", 9000, 0.1, 0.05, None),
         ("Mock Bypass", ("I 44", "KS 44"), "motorway", 9000, 0.1, 0.1, None),
         ("County Road 512", (), "tertiary", 9000, 0.15, 0.05, None),
         ("Alder Street", (), "residential", 900, 0.001, 0.001, "Exampleton"),
         ("Alder Street", (), "residential", 900, 0.05, 0.05, None),
         ("Birch Lane East", (), "residential", 900, 0.1, 0.001, None)]


def make_pack(folder, st="KS", state="Kansas", timestamp="2026-01-01T00:00:00Z", north=0.0,
              places=PLACES, shops=SHOPS, roads=ROADS, houses=HOUSES):
    """A pack folder. Every number in it that a later build could give anew (entry ids) comes from the lists' order.
    Everything lies in the nearest county, and in none when that is more than one degree away."""
    os.makedirs(folder)
    db = sqlite3.connect(os.path.join(folder, "search.sqlite"))
    db.executescript(build.SCHEMA)
    db.execute(build.FTS_SQL.format(detail="none", prefix="2 3"))
    rb = rules.RuleBook()
    cat_id = {c["id"]: i for i, c in enumerate(rb.cats, 1)}
    db.executemany("INSERT INTO category VALUES (?,?,?,NULL,0,0)", [(cat_id[c["id"]], c["id"], c["label"]) for c in rb.cats])
    db.executemany("INSERT OR REPLACE INTO category_term VALUES (?,?,?)", [(k, cat_id[c], w) for k, c, w in rb.term_rows()])
    words, entries, munis, counties = {}, [], {}, []

    def add(kind, name, type_, dlat, dlon, other=(), muni=None, brand=None):
        eid, lat, lon = len(entries) + 1, LAT + north + dlat, LON + dlon
        keys = [normalize.key(x) for x in (name, *other)]
        county = min((far, i) for far, i in [(1, None)] + [(abs(lat - la) + abs(lon - lo), i) for i, la, lo in counties])[1]
        entries.append((eid, kind, name, keys[0], "|".join(keys[1:]) or None, type_, lat, lon, 0.5,
                        munis.get(muni), county, brand, state))
        db.execute("INSERT INTO entry_rtree VALUES (?,?,?,?,?)", (eid, lat - 0.004, lat + 0.004, lon - 0.004, lon + 0.004))
        db.execute("INSERT INTO entry_fts(rowid, names) VALUES (?,?)", (eid, " ".join(keys)))
        for w in {w for k in keys for w in k.split()}:
            words[w] = words.get(w, 0) + 1
        return eid

    for name, type_, dlat, dlon in places:
        munis[name] = eid = add(PLACE, name, type_, dlat, dlon)
        db.execute("INSERT INTO place VALUES (?,?,?,NULL,NULL)", (eid, f"n-{st}-{name}-{dlat}", type_))
        if type_ == "county":
            counties.append((eid, LAT + north + dlat, LON + dlon))
    for name, other, cat, brand, dlat, dlon, muni, postcode in shops:
        eid = add(POI, name, cat, dlat, dlon, other, muni, 1 if brand else None)
        db.execute("INSERT INTO poi(entry_id, osm, cats, brand, addr_postcode) VALUES (?,?,?,?,?)",
                   (eid, f"n-{st}-{name}", cat, brand, postcode))
        db.execute("INSERT INTO poi_cat VALUES (?,?)", (cat_id[cat], eid))
    db.execute("INSERT INTO brand SELECT 1, 'Q0', 'Quokka Fuel', count(*) FROM poi WHERE brand IS NOT NULL")
    db.executemany("INSERT INTO brand_alias VALUES (?,1,10)", [("quokka fuel",), ("quokkafuel",)])
    for way, (name, other, class_, length, dlat, dlon, muni) in enumerate(roads):
        eid = add(STREET, name, class_, dlat, dlon, other, muni)
        db.execute("INSERT INTO street VALUES (?,1,?,?,?)", (eid, length, way, name.lower()))
    db.executemany("INSERT INTO entry VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)", entries)
    db.executemany("INSERT INTO vocab(word, freq) VALUES (?,?)", sorted(words.items()))
    db.executemany("INSERT INTO meta VALUES (?,?)", {
        "state": st, "state_name": state, "osm_timestamp": timestamp, "addr_key": '{"table_version": "2"}',
        "bbox": f"{LAT + north - 1},{LAT + north + 1},{LON - 1},{LON + 1}"}.items())
    db.executescript(build.INDEX_SQL)
    db.commit()
    db.close()

    db = sqlite3.connect(os.path.join(folder, "addresses.sqlite"))
    db.executescript("""
        CREATE TABLE meta(key TEXT PRIMARY KEY, value TEXT);
        INSERT INTO meta VALUES ('normalisation_table_version', '2');
        CREATE TABLE localities(id INTEGER PRIMARY KEY, zip TEXT, city TEXT);
        CREATE TABLE streets(id INTEGER PRIMARY KEY, street TEXT, street_key TEXT, locality_id INTEGER,
            n_ranges INTEGER, lat_e6 INTEGER, lon_e6 INTEGER);
        CREATE TABLE addresses(id INTEGER PRIMARY KEY, street_id INTEGER, hn TEXT, lat_e6 INTEGER, lon_e6 INTEGER);
        CREATE VIEW address_rows AS SELECT a.id, a.hn, s.street, s.street_key, l.city, l.zip,
            a.lat_e6 / 1e6 AS lat, a.lon_e6 / 1e6 AS lon FROM addresses a
            JOIN streets s ON s.id = a.street_id JOIN localities l ON l.id = s.locality_id;""")
    for i, (name, numbers, dlat, dlon, zip_, city) in enumerate(houses, 1):
        lat, lon = round((LAT + north + dlat) * 1e6), round((LON + dlon) * 1e6)
        db.execute("INSERT INTO localities VALUES (?,?,?)", (i, zip_, city))
        db.execute("INSERT INTO streets VALUES (?,?,?,?,0,?,?)", (i, name, name.lower(), i, lat, lon))
        db.executemany("INSERT INTO addresses(street_id, hn, lat_e6, lon_e6) VALUES (?,?,?,?)",
                       [(i, str(hn), lat, lon + hn % 100) for hn in numbers])
    db.commit()
    db.close()
    return folder


class QualityTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="beamline-quality-")
        self.addCleanup(shutil.rmtree, self.dir)

    def pack(self, name="us-ks", **kw):
        p = quality.Pack(make_pack(os.path.join(self.dir, name), **kw))
        self.addCleanup(p.engine.db.close)
        return p

    def asked(self, pack=None, n=20):
        """{kind: the questions as they are typed}"""
        by_kind = {}
        for q in quality.questions(pack or self.pack(), n):
            by_kind.setdefault(q.kind, []).append(q.text)
        return by_kind

    def run_tool(self, *args):
        """(what it printed on either stream, how it ended)"""
        out, end = io.StringIO(), None
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            try:
                quality.main(list(args))
            except (SystemExit, RuntimeError) as e:
                end = e
        return out.getvalue(), end


class QuestionsTest(QualityTest):
    def test_each_kind_as_it_is_typed(self):
        asked = self.asked()
        for kind, text in {
            "kind or brand + town": "pizza exampleton", "kind or brand + town + letters": "pizza exampleton ks",
            "kind or brand + town + state name": "quokka fuel exampleton kansas",
            "kind or brand + town, half typed": "pizza examp",
            "town": "testburg", "town + letters": "testburg ks", "town + state name": "testburg kansas",
            "town, half typed": "test",
            "kind or brand + hamlet + state name": "pizza mockham kansas", "hamlet": "mockham",
            "kind or brand + ZIP": "pizza 00101", "brand, typed in the town": "quokka fuel",
            "brand near town": "quokka fuel near exampleton",
            "well-known place + letters": "toy museum ks", "well-known place + state name": "toy museum kansas",
            "place by another of its names": "doll house",
            "state road: route N": "route 7", "state road: ST-N": "ks-7", "state road: Statename route N": "kansas route 7",
            "interstate: i N": "i 88", "interstate: route N": "route 88",
            "interstate: route N, a state or US road has the number too": "route 44",
            "county road: route N": "route 512",
            "street + ZIP, inside a town": "alder street 00101",
            "street + postal town, outside a town": "birch lane east exampleton",
            "number + street + town, inside a town": "90401 alder street exampleton",
            "number + street + town, street ends in a direction": "70301 birch lane east exampleton",
            "whole address, inside a town": "90401 alder street exampleton ks 00101",
            "whole address, USA after it, inside a town": "90401 Alder Street, Exampleton, KS 00101, USA",
            "whole address, nine-digit ZIP, outside a town": "70301 Birch Lane East, Exampleton, KS 00101-1234",
        }.items():
            self.assertIn(text, asked.get(kind, ()), kind)
        self.assertNotIn("route 9", asked["state road: route N"], "a stub of 800 m")
        self.assertNotIn("route 44", asked["state road: route N"], "an interstate has the number too")
        self.assertEqual(["mockham"], asked["hamlet"], "'sampleville' means the village")

    def test_the_state_roads_are_the_ones_the_pack_has(self):
        roads = [("SR 8", (), "primary", 9000, 0.05, 0.05, None), ("SR 9", (), "primary", 9000, 0.05, 0.1, None),
                 ("OK 5", (), "primary", 9000, 0.1, 0.1, None), *ROADS[5:]]
        asked = self.asked(self.pack(st="OK", state="Oklahoma", roads=roads))
        self.assertEqual({"route 8", "route 9"}, set(asked["state road: route N"]))

    def test_the_draw_stays_from_week_to_week(self):
        def drawn(name, **kw):
            return {(kind, text) for kind, texts in self.asked(self.pack(name, **kw), n=2).items() for text in texts}
        shops = SHOPS + [("Placeholder Pizza", (), "pizza", None, 0.201, 0, "Sampleville", None)]
        one = drawn("one")
        two = drawn("two", timestamp="2026-01-08T00:00:00Z", places=PLACES[::-1], shops=SHOPS[::-1])
        self.assertEqual(one, two, "a later map, other entry ids")
        self.assertNotEqual(one, drawn("three", st="OK", state="Kansas"), "another state draws anew")
        four = drawn("four", shops=shops, timestamp="2026-01-08T00:00:00Z")
        changed = {kind for kind, _ in one ^ four}
        self.assertTrue(all("kind or brand" in kind or "place" in kind for kind in changed),
                        f"one more pizza shop moved {changed}")

    def test_the_reference_search_is_asked_and_judged(self):
        table = quality.measure(self.pack(), 20)
        for kind in ("kind or brand + town", "town", "hamlet", "county road: county road N", "interstate: i N",
                     "state road: ST N",
                     "number + street + town, outside a town", "number + street + town, street ends in a direction",
                     "place by another of its names"):
            self.assertGreater(table[kind]["asked"], 0, kind)
            self.assertEqual(table[kind]["asked"], table[kind]["first"], kind)

    def test_houses_on_a_street_the_search_file_does_not_have(self):
        pack = self.pack(houses=[*HOUSES, ("Cedar Court", range(50101, 50121), 0.05, 0.1, "00101", "Exampleton")])
        asked = self.asked(pack)
        self.assertFalse([text for texts in asked.values() for text in texts if "cedar" in text.lower()])
        self.assertEqual(50.0, pack.facts["addresses looked at: % no such street in the search file (not asked)"])


class RightTest(QualityTest):
    """What counts as right: for each kind of question a result it must accept, and one it must refuse."""

    def judged(self, pack):
        """yes, no: assert what every question of a kind with that text says of the entry of that name nearest to
        (north, east)."""
        drawn = list(quality.questions(pack, 20))

        def answers(kind, text, name, north, east, changed):
            at = (LAT + north, LON + east)
            row = min(pack.all("SELECT id, kind, type, name, brand_id, lat, lon FROM entry WHERE name = ?", name),
                      key=lambda r: quality.km(*at, *r[5:]))
            r = dict(zip(("id", "kind", "type", "title", "brand_id", "lat", "lon"), row))
            r.update({"kind": {PLACE: "place", STREET: "street", POI: "poi"}[r["kind"]], **changed})
            says = {bool(q.right(r)) for q in drawn if (q.kind, q.text) == (kind, text)}
            self.assertTrue(says, f"not asked: {kind}: {text}")
            return says

        def yes(kind, text, name, north, east, **changed):
            self.assertEqual({True}, answers(kind, text, name, north, east, changed), f"{text}: {name}")

        def no(kind, text, name, north, east, why, **changed):
            self.assertEqual({False}, answers(kind, text, name, north, east, changed), f"{text}: {name}, {why}")
        return yes, no

    def test_a_shop_in_a_town_or_hamlet(self):
        yes, no = self.judged(self.pack(shops=SHOPS + [
            ("Edge Pizza", (), "pizza", None, 0.07, 0, "Exampleton", None), ("Next Pizza", (), "pizza", None, 0.03, 0, None, None)]))
        for kind, text in (("kind or brand + town", "pizza exampleton"), ("kind or brand + town + letters", "pizza exampleton ks")):
            yes(kind, text, "Fictive Pizza", 0, 0)
            yes(kind, text, "Edge Pizza", 0, 0)        # 8 km from the middle, in the municipality
            yes(kind, text, "Next Pizza", 0, 0)        # in no municipality, 3 km from the middle
            no(kind, text, "Toy Museum", 0, 0, "no pizza")
            no(kind, text, "Mockham Pizza", 0, 0, "in another place")
        yes("kind or brand + hamlet", "pizza mockham", "Mockham Pizza", 0, 0)
        no("kind or brand + hamlet", "pizza mockham", "Fictive Pizza", 0, 0, "in another place")
        yes("brand near town", "quokka fuel near exampleton", "Quokka Fuel 2", 0, 0)
        no("brand near town", "quokka fuel near exampleton", "Quokka Fuel 9", 0, 0, "20 km away")
        no("brand near town", "quokka fuel near exampleton", "Fictive Pizza", 0, 0, "another brand")

    def test_a_brand_typed_in_its_town_means_the_nearest_branch(self):
        towns = [p for p in PLACES if p[0] != "Sampleville"]        # all branches are asked for in one town
        yes, no = self.judged(self.pack(places=towns))
        yes("brand, typed in the town", "quokka fuel", "Quokka Fuel 0", 0, 0)
        no("brand, typed in the town", "quokka fuel", "Quokka Fuel 1", 0, 0, "2 km farther")
        no("brand, typed in the town", "quokka fuel", "Toy Museum", 0, 0, "another shop")

    def test_a_shop_with_a_zip(self):
        """The search file has a place for 00101, and none for 00199 and 00198."""
        yes, no = self.judged(self.pack(shops=SHOPS + [
            ("Far Pizza", (), "pizza", None, 0.3, 0, None, "00101"), ("Lone Pizza", (), "pizza", None, -0.3, 0, None, "00199"),
            ("Twin Pizza", (), "pizza", None, -0.6, 0, None, "00199"), ("Other Pizza", (), "pizza", None, 0.6, 0, None, "00198")]))
        for name in ("Fictive Pizza", "Far Pizza"):
            yes("kind or brand + ZIP", "pizza 00101", name, 0, 0)
        for name in ("Lone Pizza", "Twin Pizza"):
            yes("kind or brand + ZIP", "pizza 00199", name, 0, 0)
        no("kind or brand + ZIP", "pizza 00101", "Other Pizza", 0, 0, "another ZIP")
        no("kind or brand + ZIP", "pizza 00101", "Mockham Pizza", 0, 0, "far away, without a ZIP")
        no("kind or brand + ZIP", "pizza 00199", "Other Pizza", 0, 0, "another ZIP; neither is in a municipality")
        no("kind or brand + ZIP", "pizza 00199", "Mockham Pizza", 0, 0, "without a ZIP; neither is in a municipality")
        no("kind or brand + ZIP", "pizza 00101", "Toy Museum", 0, 0, "no pizza")

    def test_a_place_by_its_name(self):
        yes, no = self.judged(self.pack(shops=SHOPS + [("Sample Museum", (), "museum", None, 0, 0.02, "Exampleton", None)]))
        for kind, text in (("town", "testburg"), ("town + state name", "testburg kansas"), ("town, half typed", "test")):
            yes(kind, text, "Village of Testburg", 0, 0)
            no(kind, text, "Exampleton", 0, 0, "another town")
        yes("hamlet", "mockham", "Mockham", 0, 0)
        no("hamlet", "mockham", "Exampleton", 0, 0, "another place")
        no("hamlet", "mockham", "Mockham Pizza", 0, 0, "a shop")
        for kind, text in (("well-known place", "toy museum"), ("well-known place + letters", "toy museum ks"),
                           ("place by another of its names", "doll house")):
            yes(kind, text, "Toy Museum", 0, 0)
            no(kind, text, "Sample Museum", 0, 0, "another museum")

    def test_a_numbered_road(self):
        yes, no = self.judged(self.pack(roads=ROADS + [("County Road 513", (), "tertiary", 9000, 0.15, 0.06, None)]))
        yes("state road: route N", "route 7", "KS 7", 0, 0)
        no("state road: route N", "route 7", "KS 9", 0, 0, "another number")
        no("state road: route N", "route 7", "Exampleton", 0, 0, "a town")
        for kind, text in (("interstate: i N", "i 88"), ("interstate: route N", "route 88")):
            yes(kind, text, "Made-up Freeway", 0, 0)
            no(kind, text, "Mock Bypass", 0, 0, "another interstate")
        yes("county road: route N", "route 512", "County Road 512", 0, 0)
        no("county road: route N", "route 512", "County Road 513", 0, 0, "another number")

    def test_a_county_road_is_the_one_of_its_county(self):
        far = ("County Road 512", (), "tertiary", 900, -0.5, -0.45, None)      # too short to be asked for itself
        yes, no = self.judged(self.pack(places=PLACES + [("Sample County", "county", -0.5, -0.5)], roads=ROADS + [far]))
        for kind, text in (("county road: county road N", "county road 512"), ("county road: route N", "route 512")):
            yes(kind, text, "County Road 512", 0.15, 0.05)
            no(kind, text, "County Road 512", -0.5, -0.45, "in another county")

    def test_a_county_road_without_a_county_is_not_asked_for(self):
        roads = ROADS + [("County Road 600", (), "tertiary", 9000, north, 0.9, None) for north in (0.9, -0.9)]
        asked = self.asked(self.pack(roads=roads))
        self.assertEqual(["county road 512"], asked["county road: county road N"], "of 600 nothing says which one is meant")

    def test_a_street_and_a_house(self):
        roads = ROADS + [("Alder Street", (), "residential", 900, 0.004, 0.001, None)]
        yes, no = self.judged(self.pack(roads=roads, houses=HOUSES + [
            ("Alder Street", range(50101, 50103), 0.05, 0.05, "00102", "Sampleville")]))
        for kind, text in (("street + ZIP, inside a town", "alder street 00101"),
                           ("street + ZIP, same name nearby, inside a town", "alder street 00101"),
                           ("street + postal town, inside a town", "alder street exampleton")):
            yes(kind, text, "Alder Street", 0.001, 0.001)
            yes(kind, text, "Alder Street", 0.004, 0.001)      # the next piece of it, cut at the town's border
            no(kind, text, "Alder Street", 0.05, 0.05, "the street of that name in another ZIP")
            no(kind, text, "Birch Lane East", 0, 0, "another street")
        for kind, text in (("number + street + town, inside a town", "90401 alder street exampleton"),
                           ("whole address, inside a town", "90401 alder street exampleton ks 00101")):
            house = {"house_located": True, "house_number": "90401"}
            yes(kind, text, "Alder Street", 0.001, 0.001, **house)
            no(kind, text, "Alder Street", 0.001, 0.001, "the street without the house", **{**house, "house_located": False})
            no(kind, text, "Alder Street", 0.001, 0.001, "another number", **{**house, "house_number": "90402"})
            no(kind, text, "Alder Street", 0.05, 0.05, "7 km away", **house)


class CountingTest(QualityTest):
    def test_first_in_five_not_found(self):
        pack = self.pack()
        answers = {"a": [True], "b": [False, False, True], "c": [False] * 6 + [True], "d": [False] * 10, "e": []}
        pack.engine.search = lambda text, lat, lon, limit: {"results": [{"right": x} for x in answers[text]]}
        drawn = [quality.Question("made-up kind", text, (LAT, LON), lambda r: r["right"]) for text in answers]
        with mock.patch.object(quality, "questions", lambda pack, n: iter(drawn)):
            table = quality.measure(pack, 5)
        self.assertEqual({"made-up kind": {"asked": 5, "first": 1, "five": 2, "not_found": 2}}, table)

    def test_a_share_is_rounded_once(self):
        table = {"made-up kind": {"asked": 96, "first": 37, "five": 37, "not_found": 59}}
        state = {"pack": "us-ks", "map_data": "", "kinds": table, "draw": {}}
        printed = quality.report({"about": "", "n": 96, "states": {"ks": state}, "lines": []})
        self.assertIn("| made-up kind | 39 / 39 / 61 |", printed, "38.54 %, not 38.5 and then 38")

    def test_the_report(self):
        folder, out = make_pack(os.path.join(self.dir, "us-ks")), os.path.join(self.dir, "counts.json")
        printed, end = self.run_tool(folder, "--n", "20", "--json", out)
        self.assertIsNone(end)
        head = printed.split("| question")[0]
        self.assertIn("reference search", head)
        self.assertIn("not of the phone", head)
        self.assertRegex(printed, r"\| town \| 100 / 100 / 0 \(3\) \|")
        with open(out, encoding="utf-8") as f:
            counts = json.load(f)
        self.assertIn("not of the phone", counts["about"])
        self.assertEqual({"asked": 3, "first": 3, "five": 3, "not_found": 0}, counts["states"]["ks"]["kinds"]["town"])
        self.assertEqual([], counts["lines"])
        self.assertEqual(printed, self.run_tool(folder, "--n", "20")[0], "the same pack gives the same tables")

    def two_packs(self, north):
        return [make_pack(os.path.join(self.dir, "us-ks")),
                make_pack(os.path.join(self.dir, "us-ok"), st="OK", state="Oklahoma", north=north)]

    def test_two_packs_near_a_state_line(self):
        folders = self.two_packs(-0.1)
        printed, _ = self.run_tool(*folders, "--n", "4", "--json", os.path.join(self.dir, "counts.json"))
        self.assertIn("answers from one pack at a time", printed)
        with open(os.path.join(self.dir, "counts.json"), encoding="utf-8") as f:
            lines = json.load(f)["lines"]
        self.assertEqual([("ks", "ok"), ("ok", "ks")], [(x["state"], x["near"]) for x in lines])
        plain = lines[0]["kinds"]["kind or brand + town"]
        self.assertEqual((4, 4), (plain["asked"], plain["other_names_a_place"]), "the towns of both have the same names")

    def test_what_the_other_state_scores_above(self):
        pack, other = (quality.Pack(folder) for folder in self.two_packs(-0.01))
        self.addCleanup(pack.engine.db.close)
        self.addCleanup(other.engine.db.close)

        def row(p, name, score):
            eid, lat, lon = p.all("SELECT id, lat, lon FROM entry WHERE name = ?", name)[0]
            return {"id": eid, "kind": "poi", "type": "", "title": name, "brand_id": None, "lat": lat, "lon": lon, "score": score}
        town = pack.towns.by_key["exampleton"][0]
        shop = quality.Shop("pizza", "pizza", None, town.lat, town.lon, "", town)
        pack.shops = lambda *_: [shop]
        own = [row(pack, "Mockham Pizza", 0.9), row(pack, "Fictive Pizza", 0.5)]
        for above, results, theirs in (
                (1, own, [row(other, "Toy Museum", 0.6)]),                # no pizza
                (1, own, [row(other, "Mockham Pizza", 0.6)]),             # pizza, but 50 km from the town
                (0, own, [row(other, "Fictive Pizza", 0.6)]),             # a pizza shop near the town, across the line
                (0, own, [row(other, "Toy Museum", 0.4)]),                # below the right one
                (1, own[:1], [row(other, "Toy Museum", 0.1)]),            # the state's own answer has no right one
                (0, own, [])):
            pack.engine.search = lambda *_, results=results, **__: {"results": results, "parse": []}
            other.engine.search = lambda *_, theirs=theirs, **__: {"results": theirs, "parse": []}
            counted = quality.measure_line(pack, other, 1)["kind or brand + town"]
            self.assertEqual({"asked": 1, "first": 0, "other_above": above, "other_names_a_place": 0}, counted,
                             [(r["title"], r["score"]) for r in theirs])

    def test_two_packs_far_apart_have_no_line(self):
        self.assertNotIn("Near a state line", self.run_tool(*self.two_packs(5), "--n", "2")[0])


class PrivacyTest(QualityTest):
    """A house number with its street is somebody's home."""

    NUMBER = re.compile(r"\b(904|703)\d\d\b")      # every house number of the made-up pack

    def everything_written(self, keep_out):
        for folder, _, files in os.walk(self.dir):
            for name in files:
                if os.path.join(folder, name) not in keep_out:
                    with open(os.path.join(folder, name), encoding="utf-8") as f:
                        yield name, f.read()

    def test_no_house_leaves_the_tool_unless_it_is_asked_for(self):
        folder, work = make_pack(os.path.join(self.dir, "us-ks")), os.path.join(self.dir, "work")
        packs = {os.path.join(folder, f) for f in os.listdir(folder)}
        os.mkdir(work)
        self.addCleanup(os.chdir, os.getcwd())
        os.chdir(work)
        env = {k: v for k, v in os.environ.items() if k != "GITHUB_ACTIONS"}
        with mock.patch.dict(os.environ, {**env, "TMPDIR": work}, clear=True), mock.patch.object(tempfile, "tempdir", work):
            printed, end = self.run_tool(folder, "--n", "20", "--json", "counts.json")
            self.assertIsNone(end)
            self.assertIn("| number + street + town, inside a town | 100 / 100 / 0 (10) |", printed, "houses were asked for")
            self.assertIsNone(self.NUMBER.search(printed))
            self.assertNotIn("alder", printed.lower())
            written = dict(self.everything_written(packs))
            self.assertEqual(["counts.json"], list(written))
            self.assertIsNone(self.NUMBER.search(written["counts.json"]))
            self.assertNotIn("alder", written["counts.json"].lower())

            printed, _ = self.run_tool(folder, "--n", "20", "--draws", "draws.jsonl")
            self.assertIsNone(self.NUMBER.search(printed))
            self.assertIn("90401 alder street exampleton", dict(self.everything_written(packs))["draws.jsonl"])

    def test_the_questions_are_never_written_on_github(self):
        folder, draws = make_pack(os.path.join(self.dir, "us-ks")), os.path.join(self.dir, "draws.jsonl")
        with mock.patch.dict(os.environ, {"GITHUB_ACTIONS": "true"}):
            printed, end = self.run_tool(folder, "--draws", draws)
        self.assertEqual(2, end.code)
        self.assertIn("refused on GitHub", printed)
        self.assertFalse(os.path.exists(draws))

    def test_an_error_does_not_say_the_question(self):
        def broken(engine, text, *_, **__):
            if self.NUMBER.search(text):
                raise ValueError(f"cannot read {text!r}")
            return {"results": [], "parse": []}
        folder = make_pack(os.path.join(self.dir, "us-ks"))
        with mock.patch.object(quality.query.SearchEngine, "search", broken):
            printed, end = self.run_tool(folder, "--n", "20")
        self.assertIsInstance(end, RuntimeError)
        self.assertIsNone(self.NUMBER.search(printed + "".join(traceback.format_exception(end))))


if __name__ == "__main__":
    unittest.main()
