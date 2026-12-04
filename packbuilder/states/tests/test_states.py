"""The state table: its generator on made-up Census files, the committed states.json, its agreement with
the hand-kept state lists that are still in the builders, and the pure parts of check_online.py.
Offline, standard library only:

    python3 -m unittest discover -s packbuilder/states/tests

BEAMLINE_STATES_INPUTS (a folder holding the two Census zips states.json was made from) turns on the
test that regenerates the table from them (make_states.py --check); without it that test is skipped.
"""
import ast
import contextlib
import hashlib
import io
import json
import os
import struct
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
STATES_DIR = HERE.parent
REPO = HERE.parents[2]
sys.path.insert(0, str(STATES_DIR))
import check_online  # noqa: E402
import make_states  # noqa: E402

TABLE = json.loads((STATES_DIR / "states.json").read_text(encoding="utf-8"))
STATES = TABLE["states"]


def literal(path: Path, name: str):
    """The literal value a Python file assigns to a module-level name, or None when it assigns none."""
    for node in ast.parse(path.read_text(encoding="utf-8")).body:
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == name for t in node.targets):
            return ast.literal_eval(node.value)
    return None


# ------------------------------------------------------------------ made-up Census files

def make_dbf(fields, rows, deleted=()):
    """A dBase III table of character fields: fields = [(name, length)], rows = [[text, ...]]."""
    header_len, record_len = 32 + 32 * len(fields) + 1, 1 + sum(n for _, n in fields)
    head = struct.pack("<BBBBIHH20x", 3, 126, 1, 1, len(rows), header_len, record_len)
    desc = b"".join(struct.pack("<11sc4xBB14x", name.encode(), b"C", n, 0) for name, n in fields)
    body = b"".join((b"*" if i in deleted else b" ") + b"".join(v.encode().ljust(n) for v, (_, n) in zip(row, fields))
                    for i, row in enumerate(rows))
    return head + desc + b"\r" + body + b"\x1a"


def make_shp(records):
    """A polygon shapefile: records = [[ring, ...]], a ring = [(lon, lat), ...]."""
    body = b""
    for number, rings in enumerate(records, 1):
        pts = [p for r in rings for p in r]
        starts = [sum(len(r) for r in rings[:i]) for i in range(len(rings))]
        content = struct.pack("<i4d2i", 5, min(x for x, _ in pts), min(y for _, y in pts),
                              max(x for x, _ in pts), max(y for _, y in pts), len(rings), len(pts))
        content += struct.pack(f"<{len(rings)}i", *starts) + struct.pack(f"<{2 * len(pts)}d", *[c for p in pts for c in p])
        body += struct.pack(">2i", number, len(content) // 2) + content
    header = struct.pack(">7i", 9994, 0, 0, 0, 0, 0, (100 + len(body)) // 2) + struct.pack("<2i8d", 1000, 5, *[0.0] * 8)
    return header + body


def box(w, s, e, n):
    return [(w, s), (e, s), (e, n), (w, n), (w, s)]


# New York, Puerto Rico (a territory), Alaska and the District of Columbia, in that order. Alaska's outline has a mainland part, a part
# west of 0 near the 180th meridian and an island part beyond it (stored with longitudes 172 to 180), made
# to reach further south and north than the others so that it would show on every side of the box.
STATE_ROWS = [["36", "NY", "New York"], ["72", "PR", "Puerto Rico"], ["02", "AK", "Alaska"],
              ["11", "DC", "District of Columbia"]]
OUTLINES = [
    [box(-79.7621, 40.4961, -71.8562, 45.0158), box(-75.0, 42.0, -74.0, 43.0)],   # outer ring and a hole
    [box(-67.95, 17.88, -65.22, 18.52)],
    [box(-168.1, 54.3, -129.9701, 71.4401), box(-179.2311, 51.1752, -176.0, 52.0), box(172.44, 50.0, 179.77, 80.0)],
    [box(-77.1198, 38.7916, -76.9094, 38.9955)],
]
# LSAD: 06 county, 05 Census Area, 04 borough, 13 municipio; 00 is carried by the District of Columbia and by
# Carson City, so one New York county carries it too.
COUNTY_FIELDS = [("STATEFP", 2), ("COUNTYFP", 3), ("NAME", 20), ("STUSPS", 2), ("STATE_NAME", 20), ("LSAD", 2)]
COUNTY_ROWS = [["36", "005", "Bronx", "NY", "New York", "00"], ["36", "001", "Albany", "NY", "New York", "06"],
               ["36", "999", "Gone", "NY", "New York", "06"], ["72", "001", "Adjuntas", "PR", "Puerto Rico", "13"],
               ["02", "016", "Aleutians West", "AK", "Alaska", "05"], ["02", "013", "Aleutians East", "AK", "Alaska", "04"],
               ["36", "003", "Allegany", "NY", "New York", "06"],
               ["11", "001", "District of Columbia", "DC", "District of Columbia", "00"]]
RELATIONS = {"read": "2026-01-02",
             "relations": {"US-AK": 1116270, "US-DC": 162069, "US-NY": 61320, "US-PR": 4422604}}


class Generator(unittest.TestCase):
    """make_states.py on made-up files built here."""

    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = d = Path(tmp.name)
        self.county_zip, self.state_zip, self.relations = d / "counties.zip", d / "states.zip", d / "relations.json"
        self.write_counties(COUNTY_ROWS)
        with zipfile.ZipFile(self.state_zip, "w") as z:
            z.writestr("states.dbf", make_dbf([("STATEFP", 2), ("STUSPS", 2), ("NAME", 100)], STATE_ROWS))
            z.writestr("states.shp", make_shp(OUTLINES))
        self.relations.write_text(json.dumps(RELATIONS), encoding="utf-8")

    def write_counties(self, rows):
        with zipfile.ZipFile(self.county_zip, "w") as z:
            z.writestr("counties.dbf", make_dbf(COUNTY_FIELDS, rows, deleted={2}))
            z.writestr("counties.shp", b"not read")

    def build(self):
        return make_states.build(self.county_zip, self.state_zip, self.relations)

    def test_table(self):
        table, dropped = self.build()
        self.assertEqual(["ak", "dc", "ny"], list(table["states"]), "the territory is dropped; the keys are sorted")
        ny, ak, dc = table["states"]["ny"], table["states"]["ak"], table["states"]["dc"]
        self.assertEqual({"usps": "NY", "fips": "36", "name": "New York", "slug": "new-york", "iso": "US-NY",
                          "osm_relation": 61320, "counties": ["001", "003", "005"], "counties_unorganized": [],
                          "bbox": [-79.77, 40.49, -71.85, 45.02], "mid_lat": 43}, ny,
                         "slug rule, sorted counties (a deleted record left out), bbox rounded outward, mid_lat half up; "
                         "a county with LSAD 00 in a state of several counties is not unorganized")
        self.assertEqual(["013", "016"], ak["counties"])
        self.assertEqual(["016"], ak["counties_unorganized"], "the Census Area (LSAD 05)")
        self.assertEqual({"usps": "DC", "fips": "11", "name": "District of Columbia", "slug": "district-of-columbia",
                          "iso": "US-DC", "osm_relation": 162069, "counties": ["001"], "counties_unorganized": ["001"],
                          "bbox": [-77.12, 38.79, -76.9, 39.0], "mid_lat": 39}, dc,
                         "a state with exactly one county equivalent: it is unorganized")
        self.assertEqual([-179.24, 51.17, -129.97, 71.45], ak["bbox"],
                         "the island part beyond 180 degrees is left out, on all four sides of the box")
        self.assertEqual(61, ak["mid_lat"])
        self.assertEqual({"ak": 1}, dropped)
        self.assertEqual("beamline-states/1", table["format"])
        self.assertEqual({"counties": "counties.zip", "counties_sha256": hashlib.sha256(self.county_zip.read_bytes()).hexdigest(),
                          "states": "states.zip", "states_sha256": hashlib.sha256(self.state_zip.read_bytes()).hexdigest(),
                          "relations": "OpenStreetMap, read 2026-01-02"}, table["source"])

    def test_same_bytes_twice(self):
        first, second = make_states.render(self.build()[0]), make_states.render(self.build()[0])
        self.assertEqual(first, second)
        self.assertTrue(first.endswith(b"}\n") and not first.endswith(b"\n\n"), "one final newline")
        self.assertIn(b'\n "format": "beamline-states/1",\n', first, "indent 1, sorted keys")
        self.assertEqual(self.build()[0], json.loads(first))

    def test_check(self):
        out = self.dir / "states.json"
        args = ["--county-zip", str(self.county_zip), "--state-zip", str(self.state_zip),
                "--relations-from", str(self.relations), "--check"]

        def check():
            with mock.patch.object(make_states, "OUT", out), contextlib.redirect_stdout(io.StringIO()):
                return make_states.main(args)
        self.assertEqual(1, check(), "no file")
        self.assertFalse(out.exists(), "--check writes nothing")
        right = make_states.render(self.build()[0])
        out.write_bytes(right)
        self.assertEqual(0, check(), "the file holds exactly the rendered table")
        wrong = right.replace(b'"mid_lat": 43', b'"mid_lat": 42')
        self.assertNotEqual(right, wrong)
        out.write_bytes(wrong)
        self.assertEqual(1, check(), "the file differs")
        self.assertEqual(wrong, out.read_bytes(), "--check writes nothing")

    def test_county_code_twice_is_an_error(self):
        self.write_counties(COUNTY_ROWS + [["36", "001", "Albany again", "NY", "New York", "06"]])
        with self.assertRaises(SystemExit) as e:
            self.build()
        self.assertIn("COUNTYFP twice", str(e.exception))

    def test_missing_relation_is_an_error(self):
        self.relations.write_text(json.dumps({"read": "2026-01-02", "relations": {"US-NY": 61320}}), encoding="utf-8")
        with self.assertRaises(SystemExit) as e:
            self.build()
        self.assertIn("US-AK", str(e.exception))

    def test_east_parts_kept_without_west_parts(self):
        parts = [((172.0, 175.0, 175.0), (51.0, 51.0, 52.0)), ((176.0, 179.0, 179.0), (52.0, 52.0, 53.0))]
        self.assertEqual(([172.0, 51.0, 179.0, 53.0], 0), make_states.outline_box(parts))

    def test_rounding(self):
        self.assertEqual([-80.52, 39.71, -74.68, 42.52], make_states.round_out([-80.519851, 39.719799, -74.689561, 42.516072]))
        self.assertEqual([-80.5, 39.7, -74.6, 42.5], make_states.round_out([-80.5, 39.7, -74.6, 42.5]), "on the grid: unchanged")
        self.assertEqual("[-0.01, -0.01, 0.0, 0.0]", json.dumps(make_states.round_out([-0.004, -0.004, -0.004, -0.004])),
                         "never -0.0")
        self.assertEqual(41, make_states.mid_lat([-80.52, 39.71, -74.68, 42.52]))
        self.assertEqual(41, make_states.mid_lat([0, 39.0, 1, 42.0]), "40.5: half up")
        self.assertEqual("district-of-columbia", make_states.slug("District of Columbia"))


class CommittedTable(unittest.TestCase):
    """packbuilder/states/states.json as committed."""

    def test_keys_and_unique_fields(self):
        self.assertEqual(51, len(STATES))
        self.assertEqual(sorted(STATES), list(STATES))
        for field in ("usps", "fips", "slug", "iso", "osm_relation"):
            values = [s[field] for s in STATES.values()]
            self.assertEqual(len(values), len(set(values)), field)
        for key, s in STATES.items():
            self.assertEqual(key, s["usps"].lower())
            self.assertEqual("US-" + s["usps"], s["iso"])
            self.assertEqual(s["name"].lower().replace(" ", "-"), s["slug"])
            self.assertTrue(1 <= int(s["fips"]) <= 56 and len(s["fips"]) == 2, key)
        self.assertEqual("beamline-states/1", TABLE["format"])

    def test_counties(self):
        for key, s in STATES.items():
            self.assertEqual(sorted(set(s["counties"])), s["counties"], key)
            self.assertTrue(all(len(c) == 3 and c.isdigit() for c in s["counties"]), key)
        self.assertEqual(3144, sum(len(s["counties"]) for s in STATES.values()))
        counts = {"pa": 67, "oh": 88, "ca": 58, "ct": 9, "dc": 1, "hi": 5, "la": 64, "va": 133, "ak": 30}
        self.assertEqual(counts, {k: len(STATES[k]["counties"]) for k in counts})
        self.assertEqual([str(c) for c in range(110, 200, 10)], STATES["ct"]["counties"], "Connecticut's planning regions")

    def test_counties_unorganized(self):
        self.assertEqual(["016", "050", "063", "066", "070", "105", "158", "180", "198", "240", "290"],
                         STATES["ak"]["counties_unorganized"], "Alaska's Census Areas")
        self.assertEqual(["001"], STATES["dc"]["counties_unorganized"])
        for key, s in STATES.items():
            self.assertTrue(set(s["counties_unorganized"]) <= set(s["counties"]), key)
            if key not in ("ak", "dc"):
                self.assertEqual([], s["counties_unorganized"], key)

    def test_bbox_and_mid_lat(self):
        for key, s in STATES.items():
            w, so, e, n = s["bbox"]
            self.assertTrue(-180 <= w < e <= 180 and -90 <= so < n <= 90, key)
            self.assertEqual(make_states.mid_lat(s["bbox"]), s["mid_lat"], key)
        self.assertEqual(41, STATES["pa"]["mid_lat"])
        live = [-80.519851, 39.719799, -74.689561, 42.516072]   # the bounds of the published Pennsylvania pack
        w, so, e, n = STATES["pa"]["bbox"]
        self.assertTrue(w <= live[0] and so <= live[1] and e >= live[2] and n >= live[3], STATES["pa"]["bbox"])
        for got, want in zip(STATES["pa"]["bbox"], live):
            self.assertLess(abs(got - want), 0.011)

    @unittest.skipUnless(os.environ.get("BEAMLINE_STATES_INPUTS"),
                         "BEAMLINE_STATES_INPUTS is not set (a folder with the two Census zips)")
    def test_check_against_the_census_zips(self):
        folder = Path(os.environ["BEAMLINE_STATES_INPUTS"])
        county, state = folder / TABLE["source"]["counties"], folder / TABLE["source"]["states"]
        if not (county.is_file() and state.is_file()):
            self.skipTest(f"BEAMLINE_STATES_INPUTS has no {county.name} and {state.name}")
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            rc = make_states.main(["--county-zip", str(county), "--state-zip", str(state), "--check"])
        self.assertEqual(0, rc, out.getvalue())


class OldLists(unittest.TestCase):
    """The hand-kept state lists still in the builders agree with the table (each test is skipped once
    its list is gone)."""

    def test_routing_relations(self):
        relations = literal(REPO / "packbuilder" / "routing" / "fetch_boundaries.py", "RELATIONS")
        if relations is None:
            self.skipTest("packbuilder/routing/fetch_boundaries.py has no RELATIONS dictionary any more")
        by_name = {s["name"]: s["osm_relation"] for s in STATES.values()}
        old = {name: rid for rid, name in relations.items() if name != "United States"}
        self.assertEqual(10, len(old))
        self.assertEqual(old, {name: by_name[name] for name in old})

    def test_address_county_lists(self):
        old = json.loads((REPO / "packbuilder" / "addresses" / "sources.json").read_text(encoding="utf-8")).get("states", {})
        lists = {k: v["county_fips3"] for k, v in old.items() if k in ("pa", "oh", "ca") and "county_fips3" in v}
        if not lists:
            self.skipTest("packbuilder/addresses/sources.json has no county lists any more")
        for key, counties in lists.items():
            self.assertEqual(counties, STATES[key]["counties"], key)

    def test_routing_extract_names(self):
        old = literal(REPO / "packbuilder" / "routing" / "common.py", "ALL_STATES")
        if old is None:
            self.skipTest("packbuilder/routing/common.py has no ALL_STATES dictionary any more")
        self.assertEqual(old, {k: STATES[k]["slug"] for k in old})

    def test_weekly_extract_names(self):
        info = json.loads((REPO / "packs-repo" / "build" / "config.json").read_text(encoding="utf-8")).get("state_info", {})
        old = {k: v["geofabrik"] for k, v in info.items() if "geofabrik" in v}
        if not old:
            self.skipTest("packs-repo/build/config.json has no geofabrik names any more")
        self.assertEqual(old, {k: STATES[k]["slug"] for k in old})


LISTING = """<html><body><pre>
<a href="tl_2026_42001_addrfeat.zip">tl_2026_42001_addrfeat.zip</a>  2026-08-12 10:01  1.2M
<a href="tl_2026_42005_addrfeat.zip">tl_2026_42005_addrfeat.zip</a>  2026-08-12 10:01  2.0M
<a href="tl_2026_72001_addrfeat.zip">tl_2026_72001_addrfeat.zip</a>  2026-08-12 10:02  0.4M
<a href="tl_2026_42_cousub.zip">tl_2026_42_cousub.zip</a>
</pre></body></html>"""


class CheckOnline(unittest.TestCase):
    """The parts of check_online.py that need no network, on made-up text."""

    def test_listing(self):
        self.assertEqual({"42": {"001", "005"}, "72": {"001"}}, check_online.listing_counties(LISTING))

    def test_compare_counties(self):
        listed = check_online.listing_counties(LISTING)
        self.assertEqual([], check_online.compare_counties({"pa": {"fips": "42", "counties": ["001", "005"]}}, listed))
        found = check_online.compare_counties({"pa": {"fips": "42", "counties": ["001", "003"]},
                                               "de": {"fips": "10", "counties": ["001"]}}, listed)
        self.assertEqual(3, len(found), found)
        self.assertTrue(found[0].startswith("addrfeat de: county 001 "), found)
        self.assertTrue(any("tl_2026_42005_addrfeat.zip is listed" in f for f in found), found)
        self.assertTrue(any("county 003 of the table has no" in f for f in found), found)

    def test_compare_relations(self):
        states = {"pa": {"osm_relation": 162109, "iso": "US-PA"}, "oh": {"osm_relation": 162061, "iso": "US-OH"},
                  "ny": {"osm_relation": 61320, "iso": "US-NY"}}
        answer = {"elements": [{"type": "relation", "id": 162109, "tags": {"ISO3166-2": "US-PA"}},
                               {"type": "relation", "id": 162061, "tags": {"ISO3166-2": "US-IN"}}]}
        found = check_online.compare_relations(states, answer)
        self.assertEqual(2, len(found), found)
        self.assertIn("relations ny: relation 61320 is not in the answer", found)
        self.assertIn("relations oh: relation 162061 has ISO3166-2 'US-IN', expected 'US-OH'", found)
        self.assertIn("relation(id:61320,162061,162109);", check_online.overpass_query([162109, 61320, 162061]))

    def test_status(self):
        self.assertTrue(all(check_online.status_ok(c) for c in (200, 301, 302, 307)))
        self.assertFalse(any(check_online.status_ok(c) for c in (403, 404, 500, "URLError: timed out")))

    def test_addresses(self):
        self.assertEqual("https://example.org/us/new-york/new-york-latest.osm.pbf",
                         check_online.geofabrik_url("https://example.org/us/", "new-york"))
        self.assertEqual(literal(REPO / "packs-repo" / "build" / "weekly.py", "UA"), check_online.UA)
        files = json.loads((REPO / "packbuilder" / "addresses" / "sources.json").read_text(encoding="utf-8"))["files"]
        cousub = {k[len("cousub_"):]: v["url"] for k, v in files.items() if k.startswith("cousub_")}
        if not cousub:
            self.skipTest("packbuilder/addresses/sources.json has no cousub_ entries any more")
        for key, url in cousub.items():
            self.assertEqual(url, check_online.COUSUB_URL.format(fips=STATES[key]["fips"]), key)


if __name__ == "__main__":
    unittest.main()
