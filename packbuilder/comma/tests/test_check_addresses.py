"""packs-repo/build/check_addresses.py, the weekly check of a pack's house-number part, and its place in
packs-repo/build/weekly.py:

- the script on a made-up house-number file and a made-up school list: the counts of what the address
  builder's own lookup answers for each school (an exact point near the list's position, an estimate near
  it, the number at another place, the street only, nothing), the pins' share read from the osm step's
  metrics, a missing or unreadable list or pin count, and that nothing but counts leaves it;
- weekly.py's checks(): the check's counts in the state's result, never deciding while "report_only" is
  true, and with it false only a share under the state's floor failing the state;
- weekly.py's inputs job: the school list fetched when the store lacks it (the web call stood in for), kept
  only with the pinned SHA-256, and never fetched again once the store holds it.
The made-up house-number file has the address builder's own schema (SCHEMA of
packbuilder/addresses/step_build.py, read as text: step_build.py itself imports packages this test does not
need). Made-up streets, towns, ZIPs, positions and schools; standard library only."""
from __future__ import annotations

import argparse
import ast
import contextlib
import hashlib
import importlib.util
import io
import json
import math
import os
import shutil
import sqlite3
import sys
import tempfile
import unittest
import urllib.error
import urllib.request
import zipfile
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import fixtures  # noqa: E402
import test_weekly as tw  # noqa: E402  (its WeeklyTest and FakeSteps; its own tests are not run from here)

REPO = fixtures.REPO
ADDRESSES = REPO / "packbuilder" / "addresses"
SCRIPT = REPO / "packs-repo" / "build" / "check_addresses.py"
sys.path.insert(0, str(ADDRESSES))
from addrlib import geo, normalize  # noqa: E402

weekly = tw.weekly
_SCRIPT = {}


def script():
    """check_addresses.py, loaded once."""
    if "mod" not in _SCRIPT:
        spec = importlib.util.spec_from_file_location("check_addresses", SCRIPT)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        _SCRIPT["mod"] = mod
    return _SCRIPT["mod"]


def builder_schema() -> str:
    tree = ast.parse((ADDRESSES / "step_build.py").read_text(encoding="utf-8"))
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(getattr(t, "id", None) == "SCHEMA" for t in node.targets):
            return ast.literal_eval(node.value)
    raise AssertionError("step_build.py has no SCHEMA")


# ------------------------------------------------------------------ a made-up town and its schools
LAT0, LON0 = 40.7731, -60.6142          # made up, in open sea; the output check looks for "40.77" and "60.61"
TOWN, ZIP, COUNTY = "Exampleton", "99999", "42999"
NUMBERS = ("7301", "7305", "8205", "6351", "5449", "9999", "4077")


def moved(lat, lon, north_m=0.0, east_m=0.0):
    k = math.pi / 180 * geo.R_EARTH
    return lat + north_m / k, lon + east_m / (k * math.cos(math.radians(lat)))


POINTS = {  # street -> [(house number, lat, lon)]
    "Example Street": [("7301", *moved(LAT0, LON0)), ("7305", *moved(LAT0, LON0, east_m=2000))],
    "Example Road": [("8205", *moved(LAT0, LON0, north_m=1000))],
    "Example Court": [("10", *moved(LAT0, LON0, north_m=4000))],
}
EDGES = {  # street -> (edge, its range from, to), the edge west to east
    "Example Lane": ([moved(LAT0, LON0, 2000, -400)[::-1], moved(LAT0, LON0, 2000, 400)[::-1]], 6300, 6398),
    "Example Way": ([moved(LAT0, LON0, 3000, -400)[::-1], moved(LAT0, LON0, 3000, 400)[::-1]], 5400, 5498),
}


def estimate_at(street: str, number: int) -> tuple[float, float]:
    """Where the lookup puts a number of a range: (lat, lon)."""
    line, a, b = EDGES[street]
    cfg = json.loads((ADDRESSES / "addrlib" / "lookup_config.json").read_text(encoding="utf-8"))
    lon, lat = geo.interpolate(line, (number - a) / (b - a), "R", cfg["interpolation_offset_m"])
    return lat, lon


def schools(extra=()) -> list[tuple]:
    """(street address, town, state, ZIP, lat, lon): six made-up schools, then extra."""
    lane, way = estimate_at("Example Lane", 6351), estimate_at("Example Way", 5449)
    return [
        ("7301 Example Street", TOWN, "PA", ZIP, *moved(*POINTS["Example Street"][0][1:], north_m=40)),   # exact
        ("8205 Example Road", TOWN, "PA", ZIP, *moved(*POINTS["Example Road"][0][1:], east_m=120)),       # exact
        ("6351 Example Lane", TOWN, "PA", ZIP, *moved(*lane, north_m=60)),                                # estimate
        ("5449 Example Way", TOWN, "PA", ZIP, *moved(*way, north_m=150)),                                 # estimate
        ("9999 Example Court", TOWN, "PA", ZIP, *moved(LAT0, LON0, north_m=4000)),                        # street
        ("4077 Absent Example Boulevard", "Otherexample", "PA", "99998", *moved(LAT0, LON0, -3000)),     # nothing
        *extra]


FAR = ("7305 Example Street", TOWN, "PA", ZIP, *moved(LAT0, LON0, north_m=10))   # its point lies 2 km east
NOT_DRAWN = [("PO Box 12", TOWN, "PA", ZIP, LAT0, LON0),                          # no house number
             ("7301 Example Street", TOWN, "OH", ZIP, LAT0, LON0)]                # another state's


def write_address_file(path: Path) -> None:
    con = sqlite3.connect(path)
    con.executescript(builder_schema())
    con.execute("INSERT INTO meta VALUES ('state', 'PA')")
    con.execute("INSERT INTO localities (id, zip, city, city_key, city_src, municipality, muni_key, county_fips) "
                "VALUES (1, ?, ?, ?, 'source', 'Example Township', ?, ?)",
                (ZIP, TOWN, normalize.place_key(TOWN), normalize.place_key("Example Township"), COUNTY))
    con.execute("INSERT INTO places VALUES (?, ?, 'postal', ?, ?, 7)", (normalize.place_key(TOWN), TOWN, ZIP, COUNTY))
    sid = aid = 0
    for street in [*POINTS, *EDGES]:
        sid += 1
        key = normalize.street_key(street)
        pts, edge = POINTS.get(street, []), EDGES.get(street)
        lat, lon = (pts[0][1], pts[0][2]) if pts else (edge[0][0][1], edge[0][0][0])
        con.execute("INSERT INTO streets (id, street, street_key, street_core, locality_id, n_points, n_ranges, "
                    "lat_e6, lon_e6) VALUES (?, ?, ?, ?, 1, ?, ?, ?, ?)",
                    (sid, street, key, normalize.street_core(key), len(pts), 1 if edge else 0, round(lat * 1e6),
                     round(lon * 1e6)))
        for hn, la, lo in pts:
            aid += 1
            con.execute("INSERT INTO addresses (id, street_id, hn, hn_int, lat_e6, lon_e6, source) "
                        "VALUES (?, ?, ?, ?, ?, ?, 'osm')", (aid, sid, hn, int(hn), round(la * 1e6), round(lo * 1e6)))
        if edge:
            line, a, b = edge
            con.execute("INSERT INTO edges VALUES (?, ?)", (sid, geo.encode_line(line)))
            con.execute("INSERT INTO ranges (street_id, edge_id, side, hn_from, hn_to, hn_lo, hn_hi, parity, source) "
                        "VALUES (?, ?, 'R', ?, ?, ?, ?, 'B', 'tiger')", (sid, sid, a, b, a, b))
    con.commit()
    con.close()


FIELDS = ("NCESSCH", "LEAID", "NAME", "OPSTFIPS", "STREET", "CITY", "STATE", "ZIP", "STFIP", "CNTY", "NMCNTY",
          "LOCALE", "LAT", "LON", "CBSA", "NMCBSA", "CBSATYPE", "CSA", "NMCSA", "CD", "SLDL", "SLDU", "SCHOOLYEAR")


def write_school_list(path: Path, rows: list[tuple]) -> None:
    """A made-up list in the public list's form: a zip holding one '|'-separated text file, no header."""
    lines = []
    for i, (street, town, state, z, lat, lon) in enumerate(rows):
        f = dict.fromkeys(FIELDS, "")
        f.update(NCESSCH=f"99{i:010d}", NAME=f"Example School {i}", STREET=street, CITY=town, STATE=state, ZIP=z,
                 STFIP="42" if state == "PA" else "39", CNTY=COUNTY, LAT=f"{lat:.6f}", LON=f"{lon:.6f}",
                 SCHOOLYEAR="2024-2025")
        lines.append("|".join(f[k] for k in FIELDS))
    path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(path, "w") as z:
        z.writestr("SCHOOLS.TXT", "\r\n".join(lines) + "\r\n")


PIN_CHECK = {"n": 2000, "inside": 1900, "within_10m": 1960}


class Inputs:
    """A made-up address file, school list and osm metrics in a folder."""

    def __init__(self, folder: Path, extra=(), pin_check=PIN_CHECK):
        shutil.rmtree(folder, ignore_errors=True)
        folder.mkdir(parents=True)
        self.db, self.schools, self.metrics = folder / "addresses.sqlite", folder / "schools.zip", folder / "osm.json"
        self.out = folder / "out" / "check.json"
        write_address_file(self.db)
        write_school_list(self.schools, schools(extra) + NOT_DRAWN)
        m = {"step": "osm", "objects_with_housenumber": 3}
        if pin_check is not None:
            m["pin_check"] = pin_check
        self.metrics.write_text(json.dumps(m), encoding="utf-8")

    def args(self, **change) -> list[str]:
        a = {"--state": "pa", "--addresses-db": self.db, "--osm-metrics": self.metrics, "--schools": self.schools,
             "--seed": 2028, "--out": self.out}
        a.update({f"--{k.replace('_', '-')}": v for k, v in change.items()})
        return [str(x) for kv in a.items() for x in kv]


def run_script(args: list[str]) -> tuple[int, str, dict | None]:
    """(exit code, stdout and stderr, the report it wrote)."""
    buf = io.StringIO()
    with contextlib.redirect_stdout(buf), contextlib.redirect_stderr(buf):
        rc = script().main(args)
    out = Path(args[args.index("--out") + 1]) if "--out" in args else None
    return rc, buf.getvalue(), json.loads(out.read_text(encoding="utf-8")) if out and out.is_file() else None


class ScriptTest(unittest.TestCase):
    def setUp(self):
        self.d = Path(self.enterContext(tempfile.TemporaryDirectory()))

    def test_planted_counts(self):
        inp = Inputs(self.d / "s")
        rc, said, rep = run_script(inp.args())
        self.assertEqual(rc, 0)
        s = rep["schools"]
        self.assertEqual({k: s[k] for k in ("listed", "drawn", "exact", "estimate", "elsewhere", "street_only",
                                            "nothing", "number_found")},
                         {"listed": 6, "drawn": 6, "exact": 2, "estimate": 2, "elsewhere": 0, "street_only": 1,
                          "nothing": 1, "number_found": 4})
        self.assertAlmostEqual(s["share_number_found"], 0.6667)
        self.assertAlmostEqual(s["estimate_median_m"], 105, delta=3)   # the two estimates: 60 m and 150 m off
        self.assertIn("exact 2, estimate 2, number elsewhere 0, street only 1, nothing 1", " ".join(said.split()))

    def test_a_number_far_from_the_list_is_found_elsewhere(self):
        inp = Inputs(self.d / "s", extra=[FAR])
        _, _, rep = run_script(inp.args())
        s = rep["schools"]
        self.assertEqual((s["drawn"], s["exact"], s["elsewhere"], s["number_found"]), (7, 2, 1, 5))

    def test_no_address_in_any_output(self):
        inp = Inputs(self.d / "s", extra=[FAR])
        _, said, _ = run_script(inp.args())
        text = (said + inp.out.read_text(encoding="utf-8")).lower()
        self.assertTrue(text.strip())
        for word in ("example", "exampleton", "otherexample", ZIP, "99998", COUNTY, "40.77", "60.61", *NUMBERS):
            self.assertNotIn(word, text)

    def test_pin_share_is_read_from_the_metrics(self):
        inp = Inputs(self.d / "s")
        _, said, rep = run_script(inp.args())
        self.assertEqual(rep["pins"], {"measured": True, "n": 2000, "inside": 1900, "within_10m": 1960,
                                       "share_within_10m": 0.98})
        self.assertIn("pins: 2000 checked, 1900 inside, 1960 within 10 m (98.0 %)", said)


# ------------------------------------------------------------------ in weekly.py: the state's checks
class CheckSteps(tw.FakeSteps):
    """FakeSteps, with build/check_addresses.py run in-process from the repository's root (where steps run)."""

    def run(self, name, script_path, args):
        if script_path.endswith("build/check_addresses.py"):
            with contextlib.chdir(weekly.REPO):
                return run_script(args)[0]
        return super().run(name, script_path, args)


class StateChecks(tw.WeeklyTest):
    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)

    def checks(self, report_only: bool, floors: dict, pin_check=PIN_CHECK, school_list=True):
        """weekly.checks() of Pennsylvania (a first publish) with the made-up files in place: the run, or the
        SystemExit of a failed check."""
        weekly.CONFIG["address_check"].update(report_only=report_only, floors=floors)
        pack = weekly.OUT / "packs" / "us-pa"
        fixtures.fake_pack(pack)
        inp = Inputs(self.tmp / "made", pin_check=pin_check)
        shutil.copyfile(inp.db, pack / "addresses.sqlite")
        metrics = weekly.DATA / "addresses-pa" / "metrics" / "osm.json"
        metrics.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(inp.metrics, metrics)
        item = next(it for it in weekly.shared_items() if it.get("fetch") == "school-list")
        if school_list:
            (weekly.REPO / item["path"]).parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(inp.schools, weekly.REPO / item["path"])
        self.steps = CheckSteps()
        self.patch(weekly, "step", self.steps)
        run = {"packs": {"pa": {}}}
        a = argparse.Namespace(previous_catalog=None, store_release=None, allow_smaller=False)
        tw.quiet(weekly.checks, run, a)
        return run

    def test_report_only_never_fails_the_state(self):
        run = self.checks(True, {"pa": {"number_found": 0.99, "pins_within_10m": 0.99}})
        self.assertTrue(run["checks_passed"])
        c = run["checks"]["pa"]["address_check"]
        self.assertEqual((c["ok"], c["decides"]), (False, False))
        self.assertEqual((c["schools"]["number_found"], c["pins"]["within_10m"]), (4, 1960))   # kept in the result
        self.assertEqual(weekly.failed_checks(run["checks"]["pa"]), [])          # gather does not count it
        cmd = self.steps.cmds["check-addresses-pa"]
        self.assertEqual(cmd[:2], [weekly.py("addresses"), "build/check_addresses.py"])   # the builder's Python
        self.assertEqual(cmd[cmd.index("--seed") + 1], str(weekly.CONFIG["address_check"]["seed"]))
        self.assertFalse(any(os.path.isabs(c) for c in cmd[1:]))

    def test_a_floor_fails_the_state_when_not_report_only(self):
        for floors in ({"pa": {"number_found": 0.99}}, {"pa": {"pins_within_10m": 0.99}}):
            with self.subTest(floors):
                with self.assertRaises(SystemExit):
                    self.checks(False, floors)
                r = self.run_json()["checks"]["pa"]
                self.assertEqual((r["address_check"]["ok"], r["address_check"]["decides"]), (False, True))
                self.assertFalse(r["ok"])
                self.assertEqual([f.split(" ")[0] for f in weekly.failed_checks(r)], ["address_check"])
        run = self.checks(False, {"pa": {"number_found": 0.6, "pins_within_10m": 0.95}, "oh": {"number_found": 1.0}})
        self.assertTrue(run["checks_passed"])                                    # 4 of 6 and 98 %: above both

    def test_missing_list_is_skipped_and_says_so(self):
        inp = Inputs(self.tmp / "s")
        for bad, why in ((self.tmp / "s" / "no-such-list.zip", "missing"), (inp.metrics, "cannot be read")):
            with self.subTest(why):
                rc, said, rep = run_script(inp.args(schools=bad))
                self.assertEqual(rc, 0)
                self.assertEqual(rep["schools"]["skipped"], True)
                self.assertIn(why, rep["schools"]["why"])
                self.assertIn("schools: skipped", said)
                self.assertIn(why, said)
                self.assertEqual(rep["pins"]["within_10m"], 1960)          # the other part still runs
        run = self.checks(False, {"pa": {"number_found": 0.99}}, school_list=False)   # a floor, deciding
        self.assertTrue(run["checks_passed"])
        self.assertIs(run["checks"]["pa"]["address_check"]["schools"]["skipped"], True)

    def test_no_pin_check_is_not_measured_and_never_fails(self):
        inp = Inputs(self.tmp / "s", pin_check=None)
        for metrics in (inp.metrics, self.tmp / "s" / "no-such-metrics.json"):
            with self.subTest(metrics.name):
                rc, said, rep = run_script(inp.args(osm_metrics=metrics))
                self.assertEqual(rc, 0)
                self.assertIs(rep["pins"]["measured"], False)
                self.assertIn("pins: not measured", said)
                self.assertEqual(rep["schools"]["number_found"], 4)          # part (ii) runs as usual
        run = self.checks(False, {"pa": {"pins_within_10m": 0.95}}, pin_check=None)   # a floor, deciding
        self.assertTrue(run["checks_passed"])
        self.assertIs(run["checks"]["pa"]["address_check"]["pins"]["measured"], False)


# ------------------------------------------------------------------ in weekly.py: the inputs job
LIST_BYTES = b"made-up school list"


class SchoolListInput(tw.WeeklyTest):
    """weekly.py inputs on a store folder: the fetch runs check_addresses.py in-process, its web call stood in
    for (nothing leaves the machine)."""

    def setUp(self):
        super().setUp()
        self.patch(weekly, "REPO", self.tmp)
        self.item = next(it for it in weekly.shared_items() if it.get("fetch") == "school-list")
        self.file = weekly.REPO / self.item["path"]
        self.store = weekly.Store(str(self.tmp / "store"), None)
        self.out = weekly.DATA / "out" / "shared"
        config = self.tmp / "config.json"
        config.write_text(json.dumps({"address_check": {"school_list": {
            "url": "https://example.invalid/schools.zip", "sha256": hashlib.sha256(LIST_BYTES).hexdigest()}}}))
        self.patch(script(), "CONFIG_FILE", config)
        self.calls, self.requests, self.answer = [], [], LIST_BYTES

        def step(run, name, cmd, env=None, check=True, time_limit_s=None, kill=None):
            self.calls.append(name)
            cmd = [str(c) for c in cmd]
            if "build/check_addresses.py" not in cmd:
                raise AssertionError(f"no other step is expected here: {name}")
            with contextlib.chdir(weekly.REPO):
                rc, said, _ = run_script(cmd[cmd.index("build/check_addresses.py") + 1:])
            weekly.LOGS.mkdir(parents=True, exist_ok=True)
            (weekly.LOGS / f"{name}.log").write_text(said, encoding="utf-8")
            return rc
        self.patch(weekly, "step", step)

        def urlopen(req, timeout=None):
            self.requests.append(req)
            if isinstance(self.answer, Exception):
                raise self.answer
            return io.BytesIO(self.answer)
        patcher = mock.patch.object(urllib.request, "urlopen", urlopen)
        patcher.start()
        self.addCleanup(patcher.stop)

    def inputs(self) -> dict:
        tw.quiet(weekly.cmd_inputs, argparse.Namespace(store=str(self.tmp / "store"), store_release=None,
                                                         out=str(self.out)))
        return json.loads((self.out / "shared-inputs.json").read_text())

    def test_the_inputs_job_fetches_a_missing_school_list(self):
        rec = self.inputs()
        name = self.item["name"]
        self.assertEqual(self.calls, [f"fetch-{name}"])
        self.assertEqual(self.file.read_bytes(), LIST_BYTES)
        self.assertEqual(sorted(p.name for p in self.file.parent.iterdir()), [name])   # no part file left
        self.assertEqual((rec["ok"], rec["refreshed"], sorted(rec["assets"])), (True, [name], [name]))
        self.assertEqual((self.out / name).read_bytes(), LIST_BYTES)          # handed on to the state jobs
        (req,) = self.requests
        self.assertEqual(req.full_url, "https://example.invalid/schools.zip")
        self.assertEqual(req.get_header("User-agent"), weekly.UA["User-Agent"])   # the build's own, as its other fetches
        self.file.unlink()                                                       # a state job puts it in place
        tw.quiet(weekly.use_shared_inputs, {}, self.out)
        self.assertEqual(self.file.read_bytes(), LIST_BYTES)

    def test_a_school_list_with_another_checksum_is_not_kept(self):
        name = self.item["name"]
        for answer, said in ((b"other bytes", "SHA-256"), (urllib.error.URLError("made up"), "download failed")):
            with self.subTest(said):
                self.answer, self.calls = answer, []
                rec = self.inputs()
                self.assertEqual(self.calls, [f"fetch-{name}"])
                self.assertFalse(self.file.exists())
                self.assertEqual(list(self.file.parent.iterdir()) if self.file.parent.exists() else [], [])
                self.assertEqual((rec["ok"], rec["refreshed"], rec["assets"]), (True, [], {}))   # the build goes on
                self.assertEqual([k.split(" ")[0] for k in rec["kept"]], [name])
                self.assertIn(said, rec["kept"][0])
                self.assertIn(said, (weekly.LOGS / f"fetch-{name}.log").read_text())

    def store_the_list(self):
        """The store holds the list, and the machine is a fresh one."""
        self.file.parent.mkdir(parents=True)
        self.file.write_bytes(LIST_BYTES)
        idx = self.store.index()
        dest = weekly.DATA / "store-tmp" / "made"
        assets = weekly.export_inputs([self.item], idx, dest)
        weekly.put_inputs(self.store, [(dest, assets, set(assets))], idx)
        shutil.rmtree(self.file.parent)

    def test_a_damaged_school_list_in_the_store_is_fetched_again(self):
        self.store_the_list()
        (self.tmp / "store" / self.item["name"]).write_bytes(LIST_BYTES[:-5])
        rec = self.inputs()
        self.assertEqual(self.calls, [f"fetch-{self.item['name']}"])
        self.assertEqual(self.file.read_bytes(), LIST_BYTES)
        self.assertEqual(sorted(rec["assets"]), [self.item["name"]])             # handed on, so saved over the damaged one

    def test_a_school_list_the_store_holds_is_not_fetched_again(self):
        self.store_the_list()
        rec = self.inputs()
        self.assertEqual((self.calls, self.requests), ([], []))
        self.assertEqual(self.file.read_bytes(), LIST_BYTES)                     # restored from the store
        self.assertIn(self.item["name"], rec["restored"])
        self.assertEqual((rec["refreshed"], rec["assets"]), ([], {}))


if __name__ == "__main__":
    unittest.main()
