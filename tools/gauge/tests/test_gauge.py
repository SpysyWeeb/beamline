"""Tests of tools/gauge/gauge.py on made-up packs, made-up drawn rows and made-up app answers.

Standard library only; nothing here touches the network or the Android build. The address file of the
made-up pack is made with the address builder's own schema, read as source text from step_build.py (that
module imports numpy and shapely, so it is not imported). Every test folder is made under the repository's
git-ignored data/ folder (the gauge writes nowhere else) and removed at the end.

    python3 -B -m unittest discover -s tools/gauge/tests -v
"""
import ast
import contextlib
import io
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
GAUGE_PY = REPO / "tools" / "gauge" / "gauge.py"
sys.path.insert(0, str(GAUGE_PY.parent))
import gauge as G  # noqa: E402

# A made-up area. Every name below is invented; the points lie on a made-up grid.
LAT0, LON0 = 40.50, -77.50
PLANTED_TEXT = "17 Planted Example Road"
PLANTED_LAT, PLANTED_LON = 40.7654321, -77.6543210


def builder_schema() -> str:
    tree = ast.parse((REPO / "packbuilder" / "addresses" / "step_build.py").read_text(encoding="utf-8"))
    for node in tree.body:
        if isinstance(node, ast.Assign) and getattr(node.targets[0], "id", "") == "SCHEMA":
            return ast.literal_eval(node.value)
    raise AssertionError("step_build.py has no SCHEMA")


def e6(x):
    return int(round(x * 1e6))


def encode_line(coords):
    import struct
    flat = [v for lon, lat in coords for v in (e6(lon), e6(lat))]
    return struct.pack("<%di" % len(flat), *flat)


class Area:
    """A made-up pack folder: addresses.sqlite (the builder's schema) and an empty search.sqlite."""

    def __init__(self, folder: Path):
        self.folder = folder
        folder.mkdir(parents=True, exist_ok=True)
        self.con = sqlite3.connect(folder / "addresses.sqlite")
        self.con.executescript(builder_schema())
        self.con.execute("INSERT INTO meta VALUES ('state', 'PA')")
        self.con.execute("INSERT INTO localities VALUES (1, '00001', 'Exampleton', 'exampleton', 'source', "
                         "'Example', 'example', '99001')")
        self.streets = {}
        sqlite3.connect(folder / "search.sqlite").close()

    def street(self, name, key):
        if key not in self.streets:
            sid = len(self.streets) + 1
            self.con.execute("INSERT INTO streets VALUES (?, ?, ?, ?, 1, 0, 0, ?, ?)",
                             (sid, name, key, key, e6(LAT0), e6(LON0)))
            self.streets[key] = sid
        return self.streets[key]

    def point(self, name, key, hn, lat, lon, source="osm"):
        sid = self.street(name, key)
        self.con.execute("INSERT INTO addresses (street_id, hn, hn_int, unit, lat_e6, lon_e6, source) "
                         "VALUES (?, ?, ?, NULL, ?, ?, ?)", (sid, str(hn), int(hn), e6(lat), e6(lon), source))

    def range(self, name, key, lo, hi, parity, coords):
        sid = self.street(name, key)
        eid = self.con.execute("SELECT count(*) FROM edges").fetchone()[0] + 1
        self.con.execute("INSERT INTO edges VALUES (?, ?)", (eid, encode_line(coords)))
        self.con.execute("INSERT INTO ranges (street_id, edge_id, side, hn_from, hn_to, hn_lo, hn_hi, parity, source) "
                         "VALUES (?, ?, 'R', ?, ?, ?, ?, ?, 'tiger')", (sid, eid, lo, hi, lo, hi, parity))

    def close(self):
        self.con.commit()
        self.con.close()


def row(title, accuracy, lat, lon, kind="address", locality_match=True, subtitle="Exampleton, PA 00001"):
    return {"title": title, "subtitle": subtitle, "kind": kind, "accuracy": accuracy,
            "locality_match": locality_match if accuracy else None, "state_mismatch": False if accuracy else None,
            "in_place": None, "lead": None, "lat": lat, "lon": lon, "km": 1.0}


def north(lat, metres):
    return lat + metres / 111_195.0


def write_jsonl(path, items):
    with open(path, "w", encoding="utf-8") as f:
        for it in items:
            f.write(json.dumps(it) + "\n")


def make_run(run, set_key, pack, truths, outs, draw=None):
    """A run folder as `gauge.py run` leaves it: the drawn files beside it, the app's lines, run.json."""
    run.mkdir(parents=True, exist_ok=True)
    drawn = run / "drawn"
    drawn.mkdir(exist_ok=True)
    write_jsonl(drawn / f"truth-{set_key}.jsonl", truths)
    write_jsonl(drawn / f"cases-{set_key}.jsonl",
                [{"id": t["id"], "text": "x", "lat": t.get("phone_lat"), "lon": t.get("phone_lon")} for t in truths])
    (drawn / f"draw-{set_key}.json").write_text(json.dumps(draw or {"set": set_key, "seed": 2028, "seed_how": "fixed"}))
    write_jsonl(run / f"out-{set_key}.jsonl", outs)
    G.note_run(run, set_key, {"app": "test", "pack": str(pack), "pack_version": "test",
                              "cases": str(drawn / f"cases-{set_key}.jsonl"),
                              "truth": str(drawn / f"truth-{set_key}.jsonl"), "seed": 2028, "seed_how": "fixed",
                              "rc": 0})


def truth(i, number, key, lat, lon, set_key="A", form="town", county="99001", placement="structure",
          phone=(LAT0, LON0), town_typed=True):
    return {"id": f"{set_key}{i:05d}.{form}", "set": set_key, "number": str(number), "street_key": key, "form": form,
            "county": county, "lat": lat, "lon": lon, "placement": placement, "town_typed": town_typed,
            "phone_lat": phone[0], "phone_lon": phone[1]}


def out(case_id, rows, ms=5.0):
    return {"id": case_id, "ms": ms, "house_number": None, "named_place": False, "none_in": False, "rows": rows}


class GaugeTest(unittest.TestCase):
    def setUp(self):
        (REPO / "data").mkdir(exist_ok=True)
        self.tmp = Path(tempfile.mkdtemp(prefix="gauge-test-", dir=REPO / "data"))
        self.pack = self.tmp / "pack"
        self.area = Area(self.pack)

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def quiet(self, args):
        with contextlib.redirect_stdout(io.StringIO()):
            G.main(args)

    def result(self, run):
        self.quiet(["report", "--run", str(run)])
        return json.loads((run / "RESULT.json").read_text(encoding="utf-8"))

    def cli(self, *args):
        p = subprocess.run([sys.executable, "-B", str(GAUGE_PY), *args], capture_output=True, text=True,
                           env={**os.environ, "PYTHONDONTWRITEBYTECODE": "1"})
        return p

    # ------------------------------------------------------------------ outcomes
    def test_planted_outcomes(self):
        self.area.close()
        ts, os_ = [], []
        lat = LAT0
        plan = (["exact"] * 3 + ["estimate"] * 2 + ["street"] + ["elsewhere"] + ["other"] + ["empty"])
        for i, kind in enumerate(plan):
            t = truth(i, 10 + i, "example st", lat, LON0)
            ts.append(t)
            title = f"{10 + i} Example Street"
            rows = {"exact": [row(title, "point", lat, LON0)],
                    "estimate": [row(title, "interpolated", north(lat, 100), LON0)],
                    "street": [row("Example Street", "street", north(lat, 300), LON0)],
                    "elsewhere": [row(title, "point", north(lat, 5000), LON0)],
                    "other": [row("Example Cafe", None, lat, LON0, kind="poi")],
                    "empty": []}[kind]
            os_.append(out(t["id"], rows))
        run = self.tmp / "run"
        make_run(run, "A", self.pack, ts, os_)
        town = self.result(run)["sets"]["A"]["forms"]["town"]["all"]
        self.assertEqual(town["n"], 9)
        self.assertEqual(town["exact"]["count"], 3)
        self.assertEqual(town["estimate"]["count"], 2)
        self.assertEqual(town["neither"]["count"], 4)
        self.assertEqual(town["neither_split"], {"street_only": 1, "number_elsewhere": 1, "other_row": 1, "empty": 1})

    def test_planted_causes(self):
        a = self.area
        p = [(LAT0 + 0.01 * k, LON0) for k in range(5)]
        a.point("Example Street", "example st", 10, *p[0])                       # under the typed key, a point
        a.range("Sample Road", "sample rd", 21, 29, "O",                          # under the typed key, a range
                [(LON0 - 0.001, p[1][0]), (LON0 + 0.001, p[1][0])])
        a.point("Example Street", "example st", 30, *p[2])                       # only under another key
        a.point("Example Street", "example st", 50, *p[4])                       # held, but 50 km off, no town
        a.close()
        far = (LAT0 + 0.45, LON0)                                                # about 50 km north
        ts = [truth(0, 10, "example st", *p[0]),
              truth(1, 25, "sample rd", *p[1]),
              truth(2, 30, "exampel st", *p[2]),
              truth(3, 40, "example st", *p[3]),
              truth(4, 50, "example st", *p[4], form="bare", phone=far, town_typed=False)]
        os_ = [out(t["id"], []) for t in ts]
        run = self.tmp / "run"
        make_run(run, "A", self.pack, ts, os_)
        res = self.result(run)["sets"]["A"]["forms"]
        self.assertEqual(res["town"]["all"]["causes"], {"search rule": 2, "spelling": 1, "no data": 1})
        self.assertEqual(res["bare"]["all"]["causes"], {"beyond the window": 1})
        by_id = {c["id"]: c["cause"] for c in G.causes_of(self.pack / "addresses.sqlite", ts)}
        self.assertEqual([by_id[t["id"]] for t in ts],
                         ["search rule", "search rule", "spelling", "no data", "beyond the window"])

    def test_placement_split(self):
        self.area.close()
        t = truth(0, 12, "example st", LAT0, LON0, placement="parcel")
        o = out(t["id"], [row("12 Example Street", "point", north(LAT0, 200), LON0)])
        run = self.tmp / "run"
        make_run(run, "A", self.pack, [t], [o])
        parcel = self.result(run)["sets"]["A"]["forms"]["town"]["by_placement"]["parcel"]
        self.assertEqual(parcel["number_found"]["count"], 1)
        self.assertNotIn("neither_split", parcel)
        self.assertNotIn("exact", parcel)

    # ------------------------------------------------------------------ the draw
    def county_points(self, path, n, planted=False):
        con = sqlite3.connect(path)
        con.execute("CREATE TABLE pts (id INTEGER PRIMARY KEY, src TEXT, county TEXT, geom TEXT, hn_raw TEXT, "
                    "street TEXT, unit TEXT, city TEXT, zip TEXT, lat REAL, lon REAL, status TEXT)")
        geoms = ["point", "polygon-centroid", "csv"]
        for i in range(1, n + 1):
            con.execute("INSERT INTO pts VALUES (?, 'example-layer', ?, ?, ?, ?, NULL, ?, ?, ?, ?, ?)",
                        (i, "99001" if i % 2 else "99003", geoms[i % 3], f"{i}  ", "Example Street",
                         "Exampleton" if i % 4 else None, "00001" if i % 5 else None,
                         LAT0 + i * 1e-5, LON0, "ok" if i % 7 else "bad"))
        if planted:
            con.execute("INSERT INTO pts VALUES (?, 'example-layer', '99001', 'point', '17', 'Planted Example Road', "
                        "NULL, 'Exampleton', '00001', ?, ?, 'ok')", (n + 1, PLANTED_LAT, PLANTED_LON))
        con.commit()
        con.close()

    def side_files(self):
        z = self.tmp / "zips.csv"
        z.write_text("zip,postal_city,county,county_fips3,lat,lon\n00001,Exampleton,Example,001,40.5,-77.5\n"
                     "00003,Sample Hollow,Example,003,40.6,-77.6\n", encoding="utf-8")
        ph = self.tmp / "phones.json"
        ph.write_text(json.dumps({"99001": {"name": "Example County Courthouse", "lat": 40.55, "lon": -77.45,
                                            "how": "courthouse"},
                                  "99003": {"name": "Sample", "lat": 40.65, "lon": -77.55, "how": "county seat"}}))
        return z, ph

    def draw(self, set_key, seed, out_dir, **files):
        args = ["draw", "--set", set_key, "--seed", str(seed), "--pack", str(self.pack), "--out", str(out_dir)]
        for k, v in files.items():
            args += ["--" + k.replace("_", "-"), str(v)]
        self.quiet(args)
        return ((out_dir / f"cases-{set_key}.jsonl").read_bytes(), (out_dir / f"truth-{set_key}.jsonl").read_bytes())

    def drawable_area(self):
        for i in range(1, 41):
            self.area.point("Example Street", "example st", i, LAT0 + i * 1e-4, LON0, source="osm" if i % 2 else "nad")
        self.area.close()

    def test_same_seed_same_draw(self):
        self.drawable_area()
        cp = self.tmp / "pts.sqlite"
        self.county_points(cp, 2500)
        z, ph = self.side_files()
        files = {"county_points": cp, "zip_towns": z, "phone_points": ph}
        a1 = self.draw("A", 2028, self.tmp / "d1", **files)
        a2 = self.draw("A", 2028, self.tmp / "d2", **files)
        self.assertEqual(a1, a2)
        self.assertGreater(len(a1[0].splitlines()), 4000)
        self.assertEqual(self.draw("C", 2028, self.tmp / "d3"), self.draw("C", 2028, self.tmp / "d4"))

    def test_other_seed_other_draw(self):
        self.drawable_area()
        cp = self.tmp / "pts.sqlite"
        self.county_points(cp, 2500)
        z, ph = self.side_files()
        files = {"county_points": cp, "zip_towns": z, "phone_points": ph}
        self.assertNotEqual(self.draw("A", 2028, self.tmp / "d1", **files), self.draw("A", 7, self.tmp / "d2", **files))
        self.assertNotEqual(self.draw("C", 2028, self.tmp / "d3"), self.draw("C", 7, self.tmp / "d4"))

    # ------------------------------------------------------------------ privacy
    def test_nothing_is_written_outside_data(self):
        self.area.close()
        bad = REPO / "tools" / "gauge" / "tests" / "out-refused"
        try:
            for args in (["draw", "--set", "C", "--pack", str(self.pack), "--out", str(bad)],
                         ["run", "--app", "current", "--pack", str(self.pack), "--cases", str(self.tmp / "cases-C.jsonl"),
                          "--out", str(bad)],
                         ["report", "--run", str(bad)],
                         ["compare", str(self.tmp), str(self.tmp), "--out", str(bad)]):
                p = self.cli(*args)
                self.assertNotEqual(p.returncode, 0, args[0])
                self.assertIn("under data/", p.stderr, args[0])
                self.assertFalse(bad.exists(), args[0])
        finally:
            shutil.rmtree(bad, ignore_errors=True)

    def test_no_address_is_printed(self):
        self.area.close()
        cp = self.tmp / "pts.sqlite"
        self.county_points(cp, 40, planted=True)
        z, ph = self.side_files()
        drawn = self.tmp / "drawn"
        outputs = []
        p = self.cli("draw", "--set", "A", "--seed", "2028", "--pack", str(self.pack), "--county-points", str(cp),
                     "--zip-towns", str(z), "--phone-points", str(ph), "--out", str(drawn))
        self.assertEqual(p.returncode, 0, p.stderr)
        outputs += [p.stdout, p.stderr]
        truths = [json.loads(x) for x in (drawn / "truth-A.jsonl").read_text(encoding="utf-8").splitlines()]
        self.assertIn(PLANTED_TEXT.lower(), (drawn / "cases-A.jsonl").read_text(encoding="utf-8"))
        runs = []
        for name, title in (("r1", PLANTED_TEXT), ("r2", "Planted Example Cafe")):
            run = self.tmp / name
            outs = [out(t["id"], [row(title if "planted" in t["street_key"] else f"{t['number']} Example Street",
                                      "point", PLANTED_LAT, PLANTED_LON)]) for t in truths]
            write_jsonl(run.parent / f"{name}.jsonl", outs)
            run.mkdir()
            shutil.copy(run.parent / f"{name}.jsonl", run / "out-A.jsonl")
            G.note_run(run, "A", {"app": "test", "pack": str(self.pack), "pack_version": "test",
                                  "cases": str(drawn / "cases-A.jsonl"), "truth": str(drawn / "truth-A.jsonl"),
                                  "seed": 2028, "seed_how": "fixed", "rc": 0})
            p = self.cli("report", "--run", str(run))
            self.assertEqual(p.returncode, 0, p.stderr)
            outputs += [p.stdout, p.stderr, (run / "RESULT.json").read_text(encoding="utf-8")]
            runs.append(run)
        cmp_out = self.tmp / "cmp"
        p = self.cli("compare", str(runs[0]), str(runs[1]), "--out", str(cmp_out))
        self.assertEqual(p.returncode, 0, p.stderr)
        outputs += [p.stdout, p.stderr, (cmp_out / "COMPARE.json").read_text(encoding="utf-8")]
        text = "\n".join(outputs).lower()
        for needle in ("planted", "example road", "example street", "exampleton", "40.765", "77.654", "courthouse"):
            self.assertNotIn(needle, text)

    def test_small_county_is_not_shown(self):
        self.area.close()
        ts, os_ = [], []
        for i in range(59):
            county = "99001" if i < 29 else "99003"
            t = truth(i, 10, "example st", LAT0, LON0, county=county)
            ts.append(t)
            os_.append(out(t["id"], [row("10 Example Street", "point", LAT0, LON0)]))
        run = self.tmp / "run"
        make_run(run, "A", self.pack, ts, os_)
        counties = self.result(run)["sets"]["A"]["forms"]["town"]["by_county"]
        self.assertNotIn("99001", counties)
        self.assertEqual(counties["99003"]["n"], 30)

    # ------------------------------------------------------------------ compare
    def test_transitions(self):
        self.area.close()
        good = lambda t: out(t["id"], [row(f"{t['number']} Example Street", "point", t["lat"], t["lon"])])  # noqa: E731
        bad = lambda t, title: out(t["id"], [row(title, None, t["lat"], t["lon"], kind="poi")])  # noqa: E731
        ts = [truth(i, 10 + i, "example st", LAT0, LON0) for i in range(10)]
        # 1 good to bad, 2 bad to good, 3 wrong to wrong, 4 the same
        before = [good(ts[0])] + [bad(t, "Example Cafe") for t in ts[1:6]] + [good(t) for t in ts[6:]]
        after = ([bad(ts[0], "Example Cafe")] + [good(t) for t in ts[1:3]] + [bad(t, "Example Diner") for t in ts[3:6]]
                 + [good(t) for t in ts[6:]])
        make_run(self.tmp / "ra", "A", self.pack, ts, before)
        make_run(self.tmp / "rb", "A", self.pack, ts, after)
        res = G.compare(self.tmp / "ra", self.tmp / "rb")
        self.assertEqual(res["A"], {"n": 10, "good_to_bad": 1, "bad_to_good": 2, "wrong_to_wrong": 3, "same": 4})

    def test_set_h_first_row_changes_are_counted(self):
        self.area.close()
        ts = [{"id": f"H{i:05d}.poi", "set": "H", "form": "poi", "county": None} for i in range(5)]
        first = lambda i, name: out(ts[i]["id"], [row(name, None, LAT0, LON0, kind="poi")])  # noqa: E731
        before = [first(i, "Example Cafe") for i in range(5)]
        after = [first(0, "Example Diner"), first(1, "Example Cafe"), out(ts[2]["id"], []),
                 first(3, "Example Cafe"), first(4, "Example Cafe")]
        make_run(self.tmp / "ra", "H", self.pack, ts, before)
        make_run(self.tmp / "rb", "H", self.pack, ts, after)
        self.assertEqual(G.compare(self.tmp / "ra", self.tmp / "rb")["H"], {"n": 5, "first_row_changed": 2})


if __name__ == "__main__":
    unittest.main()
