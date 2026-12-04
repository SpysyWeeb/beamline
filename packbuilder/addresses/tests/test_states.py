"""The address builder's state lookup, file list, KX, "extra" rule and download counts.

Standard library only and no network. common.py, step_download.py and step_extra.py import nothing
outside the standard library, so they are imported as they are; common.py makes its data folders when
it is imported, so BEAMLINE_ADDR_DATA points at a temporary folder first. geoassign.py imports pyshp
and shapely, so it is read as source text, not imported. The download tests replace
urllib.request.urlopen and time.sleep with stand-ins, and the writing of sources.lock.json with one
that fails the test.

    python3 -m unittest discover -s packbuilder/addresses/tests -p "test_states*.py" -v
"""
import ast
import collections
import contextlib
import importlib
import importlib.util
import io
import json
import math
import os
import shutil
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parents[1]  # packbuilder/addresses
ENV = ("BEAMLINE_ADDR_STATE", "BEAMLINE_ADDR_DATA", "BEAMLINE_ADDR_INPUTS", "BEAMLINE_SNAPSHOT")
TMP = common = step_download = step_extra = None

CB_URL = "https://www2.census.gov/geo/tiger/GENZ2025/shp/cb_2025_us_county_500k.zip"
COUSUB_URL = "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_{}_cousub.zip"
ADDRFEAT_URL = "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_{}_addrfeat.zip"

# What the builder had for these three states before it read the state table (sources.json "states").
BEFORE = {
    "pa": {"name": "Pennsylvania", "usps": "PA", "fips": "42", "osm": "pennsylvania",
           "files": ["county_cb", "cousub_pa", "hu_pa", "hu_states"], "county_fips3": [
    "001", "003", "005", "007", "009", "011", "013", "015", "017", "019", "021", "023", "025", "027", "029",
    "031", "033", "035", "037", "039", "041", "043", "045", "047", "049", "051", "053", "055", "057", "059",
    "061", "063", "065", "067", "069", "071", "073", "075", "077", "079", "081", "083", "085", "087", "089",
    "091", "093", "095", "097", "099", "101", "103", "105", "107", "109", "111", "113", "115", "117", "119",
    "121", "123", "125", "127", "129", "131", "133"]},
    "oh": {"name": "Ohio", "usps": "OH", "fips": "39", "osm": "ohio",
           "files": ["county_cb", "cousub_oh"], "county_fips3": [
    "001", "003", "005", "007", "009", "011", "013", "015", "017", "019", "021", "023", "025", "027", "029",
    "031", "033", "035", "037", "039", "041", "043", "045", "047", "049", "051", "053", "055", "057", "059",
    "061", "063", "065", "067", "069", "071", "073", "075", "077", "079", "081", "083", "085", "087", "089",
    "091", "093", "095", "097", "099", "101", "103", "105", "107", "109", "111", "113", "115", "117", "119",
    "121", "123", "125", "127", "129", "131", "133", "135", "137", "139", "141", "143", "145", "147", "149",
    "151", "153", "155", "157", "159", "161", "163", "165", "167", "169", "171", "173", "175"]},
    "ca": {"name": "California", "usps": "CA", "fips": "06", "osm": "california",
           "files": ["county_cb", "cousub_ca"], "county_fips3": [
    "001", "003", "005", "007", "009", "011", "013", "015", "017", "019", "021", "023", "025", "027", "029",
    "031", "033", "035", "037", "039", "041", "043", "045", "047", "049", "051", "053", "055", "057", "059",
    "061", "063", "065", "067", "069", "071", "073", "075", "077", "079", "081", "083", "085", "087", "089",
    "091", "093", "095", "097", "099", "101", "103", "105", "107", "109", "111", "113", "115"]},
}


@contextlib.contextmanager
def state_env(state, snapshot=None):
    """The environment of a step process of one state, with the data folder in TMP."""
    saved = {k: os.environ.get(k) for k in ENV}
    os.environ.update(BEAMLINE_ADDR_STATE=state, BEAMLINE_ADDR_DATA=TMP)
    os.environ.pop("BEAMLINE_ADDR_INPUTS", None)
    if snapshot is None:
        os.environ.pop("BEAMLINE_SNAPSHOT", None)
    else:
        os.environ["BEAMLINE_SNAPSHOT"] = snapshot
    try:
        yield
    finally:
        for k, v in saved.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v


def load_common(state, snapshot=None):
    """common.py imported afresh, as a step process of that state sees it (not registered as "common")."""
    spec = importlib.util.spec_from_file_location(f"common_{state}", HERE / "common.py")
    mod = importlib.util.module_from_spec(spec)
    with state_env(state, snapshot):
        spec.loader.exec_module(mod)
    return mod


def setUpModule():
    global TMP, common, step_download, step_extra
    TMP = tempfile.mkdtemp(prefix="address-states-test-")
    if str(HERE) not in sys.path:
        sys.path.insert(0, str(HERE))
    for name in ("common", "step_download", "step_extra"):
        sys.modules.pop(name, None)
    with state_env("pa"):
        common = importlib.import_module("common")
        step_download = importlib.import_module("step_download")
        step_extra = importlib.import_module("step_extra")


def tearDownModule():
    shutil.rmtree(TMP, ignore_errors=True)


def job_rows(jobs):
    """(lock key, URL, file under the download folder, parallel requests) of step_download.jobs()."""
    return [(k, url, dest.relative_to(common.DL).as_posix(), par) for k, url, dest, par in jobs]


def addrfeat_rows(fips, counties):
    return [(f"addrfeat_{fips}{c}", ADDRFEAT_URL.format(fips + c), f"addrfeat/tl_2026_{fips}{c}_addrfeat.zip", 1)
            for c in counties]


class StateLookup(unittest.TestCase):

    def test_listed_states_as_before(self):
        for key, before in BEFORE.items():
            info = common.state_info(key)
            for field in ("name", "usps", "fips", "osm", "county_fips3"):
                self.assertEqual(before[field], info[field], f"{key} {field}")
            self.assertEqual(before["files"], list(info["files"]), key)

    def test_states_never_listed(self):
        for key, name, usps, fips, osm, n in (("dc", "District of Columbia", "DC", "11", "district-of-columbia", 1),
                                              ("ak", "Alaska", "AK", "02", "alaska", 30),
                                              ("tx", "Texas", "TX", "48", "texas", 254)):
            info = common.state_info(key)
            self.assertEqual((name, usps, fips, osm, n), (info["name"], info["usps"], info["fips"], info["osm"],
                                                          len(info["county_fips3"])), key)
            self.assertEqual(["county_cb", f"cousub_{key}"], list(info["files"]), key)
        self.assertEqual(["001"], common.state_info("dc")["county_fips3"])

    def test_the_process_state(self):
        self.assertEqual("pa", common.STATE_KEY)
        self.assertEqual({"name": "Pennsylvania", "usps": "PA", "fips": "42"}, common.SOURCES["state"])
        self.assertEqual("pennsylvania-261114.osm.pbf", common.osm_pbf().name)
        dc = load_common("dc", snapshot="261205")
        self.assertEqual({"name": "District of Columbia", "usps": "DC", "fips": "11"}, dc.SOURCES["state"])
        self.assertEqual("district-of-columbia-261205.osm.pbf", dc.osm_pbf().name)
        self.assertEqual(dc.state_info("dc"), dc.STATE_INFO)

    def test_unknown_key(self):
        for key in ("pr", "PA", "us"):
            with self.assertRaises(SystemExit, msg=key):
                common.state_info(key)

    def test_no_state_lists_in_sources(self):
        sources = json.loads((HERE / "sources.json").read_text(encoding="utf-8"))
        self.assertNotIn("states", sources)
        self.assertNotIn("osm", sources)
        self.assertEqual([], [k for k in sources["files"] if k.startswith("cousub_")])
        self.assertEqual({"pa": ["hu_pa", "hu_states"]}, sources["extra_files"])


class FileList(unittest.TestCase):

    def test_pa(self):
        rows = job_rows(step_download.jobs(True, None))
        self.assertEqual([
            ("county_cb", CB_URL, "cb_2025_us_county_500k.zip", 1),
            ("cousub_pa", "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_42_cousub.zip",
             "tl_2026_42_cousub.zip", 1),
            ("hu_pa", "https://www2.census.gov/programs-surveys/popest/tables/2020-2025/housing/totals/CO-EST2025-HU-42.xlsx",
             "CO-EST2025-HU-42.xlsx", 1),
            ("hu_states", "https://www2.census.gov/programs-surveys/popest/tables/2020-2025/housing/totals/NST-EST2025-HU.xlsx",
             "NST-EST2025-HU.xlsx", 1),
        ] + addrfeat_rows("42", BEFORE["pa"]["county_fips3"]), rows)
        self.assertEqual(71, len(rows))
        # without --skip-nad nothing more: the national NAD file is in no state's list
        self.assertEqual(rows, job_rows(step_download.jobs(False, None)))
        self.assertEqual([], step_download.jobs(False, "nad"))

    def test_pa_and_oh_urls_are_the_pinned_ones(self):
        lock = json.loads((HERE / "sources.lock.json").read_text(encoding="utf-8"))
        for key in ("pa", "oh"):
            for k, url, _, _ in step_download.jobs(True, None, common.state_info(key)):
                self.assertIn(k, lock, key)
                self.assertEqual(lock[k]["url"], url, k)

    def test_oh(self):
        rows = job_rows(step_download.jobs(True, None, common.state_info("oh")))
        self.assertEqual([("county_cb", CB_URL, "cb_2025_us_county_500k.zip", 1),
                          ("cousub_oh", COUSUB_URL.format("39"), "tl_2026_39_cousub.zip", 1)]
                         + addrfeat_rows("39", BEFORE["oh"]["county_fips3"]), rows)
        self.assertEqual("https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_39_cousub.zip", rows[1][1])

    def test_new_states(self):
        self.assertEqual([("county_cb", CB_URL, "cb_2025_us_county_500k.zip", 1),
                          ("cousub_dc", "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_11_cousub.zip",
                           "tl_2026_11_cousub.zip", 1),
                          ("addrfeat_11001", "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_11001_addrfeat.zip",
                           "addrfeat/tl_2026_11001_addrfeat.zip", 1)],
                         job_rows(step_download.jobs(True, None, common.state_info("dc"))))
        tx = job_rows(step_download.jobs(True, None, common.state_info("tx")))
        self.assertEqual(2 + 254, len(tx))
        self.assertEqual(("cousub_tx", "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_48_cousub.zip",
                          "tl_2026_48_cousub.zip", 1), tx[1])
        self.assertEqual(addrfeat_rows("48", common.state_info("tx")["county_fips3"]), tx[2:])
        self.assertEqual(("addrfeat_48507", "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_48507_addrfeat.zip",
                          "addrfeat/tl_2026_48507_addrfeat.zip", 1), tx[-1])

    def test_fips_with_a_leading_zero(self):
        ca = job_rows(step_download.jobs(True, None, common.state_info("ca")))
        self.assertEqual([("county_cb", CB_URL, "cb_2025_us_county_500k.zip", 1),
                          ("cousub_ca", "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_06_cousub.zip",
                           "tl_2026_06_cousub.zip", 1)]
                         + addrfeat_rows("06", BEFORE["ca"]["county_fips3"]), ca)
        self.assertEqual(("addrfeat_06001", "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_06001_addrfeat.zip",
                          "addrfeat/tl_2026_06001_addrfeat.zip", 1), ca[2])
        ak = job_rows(step_download.jobs(True, None, common.state_info("ak")))
        self.assertEqual(2 + 30, len(ak))
        self.assertEqual(("cousub_ak", "https://www2.census.gov/geo/tiger/TIGER2026/COUSUB/tl_2026_02_cousub.zip",
                          "tl_2026_02_cousub.zip", 1), ak[1])
        self.assertEqual(("addrfeat_02013", "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_02013_addrfeat.zip",
                          "addrfeat/tl_2026_02013_addrfeat.zip", 1), ak[2])
        self.assertEqual(("addrfeat_02290", "https://www2.census.gov/geo/tiger/TIGER2026/ADDRFEAT/tl_2026_02290_addrfeat.zip",
                          "addrfeat/tl_2026_02290_addrfeat.zip", 1), ak[-1])


class Kx(unittest.TestCase):

    def test_pa_unchanged(self):
        self.assertEqual(math.cos(math.radians(41)), common.KX)
        self.assertEqual(math.cos(math.radians(41.0)).hex(), common.KX.hex())

    def test_other_latitude(self):
        ak = load_common("ak")
        self.assertEqual(61, ak.STATE_INFO["mid_lat"])
        self.assertEqual(math.cos(math.radians(61)), ak.KX)
        self.assertNotEqual(common.KX, ak.KX)

    def test_one_definition(self):
        """KX is set only in common.py; geoassign.py takes it from there (step_build.py and step_nad.py
        import it from geoassign)."""
        for p in sorted(HERE.glob("*.py")):
            tree = ast.parse(p.read_text(encoding="utf-8"))
            sets = [n for n in ast.walk(tree) if isinstance(n, ast.Assign)
                    and any(isinstance(t, ast.Name) and t.id == "KX" for t in n.targets)]
            self.assertEqual(p.name == "common.py", bool(sets), p.name)
        tree = ast.parse((HERE / "geoassign.py").read_text(encoding="utf-8"))
        imports = {(n.module, a.name) for n in ast.walk(tree) if isinstance(n, ast.ImportFrom) for a in n.names}
        self.assertIn(("common", "KX"), imports)


class Unexpected(BaseException):
    pass


class ExtraStep(unittest.TestCase):

    def test_sources(self):
        self.assertEqual(["scranton911"], [s["tag"] for s in step_extra.sources_for("pa")])
        for key in ("oh", "ca", "dc", "tx"):
            self.assertEqual([], step_extra.sources_for(key), key)

    def test_skipped_without_a_source(self):
        out = io.StringIO()
        # BaseException, so that the step's retry loop (except Exception, with pauses) cannot hold it
        no_request = mock.Mock(side_effect=Unexpected("no request expected"))
        with mock.patch.object(step_extra, "STATE_KEY", "oh"), \
                mock.patch.object(step_extra.urllib.request, "urlopen", no_request), \
                mock.patch.object(sys, "argv", ["step_extra.py"]), contextlib.redirect_stdout(out):
            self.assertIsNone(step_extra.main())
        self.assertEqual("[extra] skipped: sources.json has no extra point source for oh\n", out.getvalue())
        self.assertFalse((common.WORK / "extra_oh.sqlite").exists())
        self.assertFalse((common.METRICS / "extra.json").exists())
        no_request.assert_not_called()


class FakeCensus:
    """Stand-in for urllib.request.urlopen: every file answers 1000 bytes, except that `flaky` fails on
    its first try and `broken` on every try."""

    def __init__(self, flaky=None, broken=None):
        self.flaky, self.broken = flaky, broken
        self.tries = collections.Counter()
        self.lock = threading.Lock()

    def __call__(self, req, timeout=None):
        with self.lock:
            self.tries[req.full_url] += 1
            n = self.tries[req.full_url]
        if req.full_url == self.broken or (req.full_url == self.flaky and n == 1):
            raise OSError("connection reset (stand-in)")
        return io.BytesIO(b"x" * 1000)


class DownloadCounts(unittest.TestCase):

    def setUp(self):
        for d in (common.DL, common.METRICS, common.REPORTS):
            shutil.rmtree(d, ignore_errors=True)
            d.mkdir(parents=True)
        self.lock_before = (HERE / "sources.lock.json").read_bytes()

    def tearDown(self):
        self.assertEqual(self.lock_before, (HERE / "sources.lock.json").read_bytes())

    def run_step(self, fake, ends_well=False, downloads=None):
        """step_download.main() for Pennsylvania with the stand-in server and an empty lock (a state never
        fetched before); self.counts = the counts file (None if it was not written), self.out = what the
        step printed. `downloads`: another path for the counts file. The lock is never written: a run that
        should end well saves into a stand-in, any other run fails the test if it gets that far."""
        no_save = mock.Mock(side_effect=AssertionError("sources.lock.json must not be written here"))
        target = downloads or step_download.DOWNLOADS
        self.out = io.StringIO()
        with mock.patch.object(step_download.urllib.request, "urlopen", fake), \
                mock.patch.object(step_download.time, "sleep", lambda s: None), \
                mock.patch.object(step_download, "load_lock", dict), \
                mock.patch.object(step_download, "save_lock", mock.Mock() if ends_well else no_save), \
                mock.patch.object(step_download, "DOWNLOADS", target), \
                mock.patch.object(sys, "argv", ["step_download.py", "--skip-nad"]), \
                contextlib.redirect_stdout(self.out):
            try:
                step_download.main()
            finally:
                self.counts = json.loads(target.read_text(encoding="utf-8")) if target.exists() else None

    def assert_shape(self, files, size, retries, failed):
        seconds = self.counts["census"]["seconds"]
        self.assertIsInstance(seconds, (int, float))
        self.assertGreaterEqual(seconds, 0)
        self.assertEqual({"format": "beamline-address-downloads/1",
                          "census": {"files": files, "bytes": size, "seconds": seconds, "retries": retries,
                                     "failed": failed}}, self.counts)

    def test_failed_run(self):
        """71 files: 69 at the first try, one after a retry, one fails all four tries; the step fails.
        The failing file is the last of the list: once a failed file's turn comes, the downloads not yet
        started are cancelled, so with an earlier one the count would depend on the threads' timing."""
        fake = FakeCensus(flaky=ADDRFEAT_URL.format("42001"), broken=ADDRFEAT_URL.format("42133"))
        with self.assertRaises(RuntimeError):
            self.run_step(fake)
        self.assertEqual(4, fake.tries[ADDRFEAT_URL.format("42133")])
        self.assert_shape(files=70, size=70_000, retries=1 + 3, failed=1)
        self.assertFalse((common.METRICS / "download.json").exists())

    def test_good_run(self):
        """Every file arrives, one after a retry; the step ends well."""
        self.assertEqual(common.REPORTS / "downloads.json", step_download.DOWNLOADS)
        fake = FakeCensus(flaky=CB_URL)
        self.run_step(fake, ends_well=True)
        self.assert_shape(files=71, size=71_000, retries=1, failed=0)
        self.assertTrue((common.METRICS / "download.json").exists())

    def test_report_not_writable_good_step(self):
        """The counts file cannot be written (its folder is missing): one warning, the step still ends well."""
        self.run_step(FakeCensus(), ends_well=True, downloads=Path(TMP) / "no-such-folder" / "downloads.json")
        self.assertIsNone(self.counts)
        self.assertTrue((common.METRICS / "download.json").exists())
        self.assertEqual(1, self.out.getvalue().count("[download] warning: "))

    def test_report_not_writable_failing_step(self):
        """The counts file cannot be written and a download fails: the download's error comes out."""
        broken = ADDRFEAT_URL.format("42133")
        err = None
        try:
            self.run_step(FakeCensus(broken=broken), downloads=Path(TMP) / "no-such-folder" / "downloads.json")
        except Exception as e:
            err = e
        self.assertIsInstance(err, RuntimeError)
        self.assertEqual(f"failed to download {broken}", str(err))
        self.assertEqual(1, self.out.getvalue().count("[download] warning: "))

    def test_files_on_disk_are_not_counted(self):
        (common.DL / "cb_2025_us_county_500k.zip").write_bytes(b"y" * 5)
        (common.DL / "addrfeat").mkdir()
        (common.DL / "addrfeat" / "tl_2026_42001_addrfeat.zip").write_bytes(b"y" * 5)
        fake = FakeCensus()
        self.run_step(fake, ends_well=True)
        self.assert_shape(files=69, size=69_000, retries=0, failed=0)
        self.assertNotIn(CB_URL, fake.tries)

    def test_skipped_as_done(self):
        """A download restored from the store (metrics/download.json present): nothing fetched, all 0."""
        (common.METRICS / "download.json").write_text("{}", encoding="utf-8")
        fake = FakeCensus()
        with self.assertRaises(SystemExit) as cm:
            self.run_step(fake)
        self.assertEqual(0, cm.exception.code)
        self.assertEqual({}, dict(fake.tries))
        self.assertEqual({"format": "beamline-address-downloads/1",
                          "census": {"files": 0, "bytes": 0, "seconds": 0, "retries": 0, "failed": 0}}, self.counts)

    def test_only_census_counted(self):
        for url, counted in (("https://census.gov/a.zip", True),
                             ("https://www2.census.gov/geo/a.zip", True),
                             ("https://notcensus.gov/a.zip", False),
                             ("https://census.gov.example/a.zip", False),
                             ("https://data.transportation.gov/api/views/x/files/y?filename=TXT.zip", False)):
            counts = step_download.CensusCounts()
            counts.add(url, 0.0, 2, 10)
            self.assertEqual((1, 10, 1) if counted else (0, 0, 0), (counts.files, counts.bytes, counts.retries), url)

    def test_seconds_from_first_request_to_last_answer(self):
        """A stand-in clock, as if two downloads ran at once: file A asked at 100.0 and answered at 112.5,
        file B (one retry) asked at 101.0 and answered at 105.0; 12.5 seconds."""
        a, b = ADDRFEAT_URL.format("42001"), ADDRFEAT_URL.format("42003")
        counts = step_download.CensusCounts()
        clock = mock.Mock(side_effect=[100.0, 112.5, 101.0, 105.0])
        with mock.patch.object(step_download.urllib.request, "urlopen", FakeCensus(flaky=b)), \
                mock.patch.object(step_download.time, "sleep", lambda s: None), \
                mock.patch.object(step_download.time, "time", clock), contextlib.redirect_stdout(io.StringIO()):
            step_download.fetch_simple(a, common.DL / "a.zip", counts=counts)
            step_download.fetch_simple(b, common.DL / "b.zip", counts=counts)
        self.assertEqual(4, clock.call_count)
        counts.write(common.REPORTS / "downloads.json")
        self.assertEqual({"format": "beamline-address-downloads/1",
                          "census": {"files": 2, "bytes": 2000, "seconds": 12.5, "retries": 1, "failed": 0}},
                         json.loads((common.REPORTS / "downloads.json").read_text(encoding="utf-8")))


if __name__ == "__main__":
    unittest.main()
