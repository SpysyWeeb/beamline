"""The two steps that fetch address points page by page (step_extra.py, step_nad.py): a server that lists
no rows, or delivers clearly fewer than it lists, stops the step, and what an earlier run fetched stays.

Standard library only and no network: a stand-in answers in the place of urllib.request.urlopen, and the
county boxes, which need shapely, are made up. common.py makes its data folders when it is imported, so
BEAMLINE_ADDR_DATA points at a temporary folder first.

    python3 -m unittest discover -s packbuilder/addresses/tests -p "test_point_fetch.py" -v
"""
import contextlib
import gzip
import importlib
import io
import json
import os
import re
import shutil
import sqlite3
import sys
import tempfile
import unittest
import urllib.parse
from pathlib import Path
from unittest import mock

HERE = Path(__file__).resolve().parents[1]  # packbuilder/addresses
TMP = common = step_extra = step_nad = None

FIELDS = {"hn": "Num", "prefix": "Pre", "street": "Street", "suffix": "Suf", "postdir": "Post", "unit": "Unit",
          "municipality": "Town", "zip": "Zip"}
SOURCES = [{"tag": tag, "service": f"https://{tag}.invalid/0", "fields": FIELDS} for tag in ("first", "second")]


def setUpModule():
    global TMP, common, step_extra, step_nad
    TMP = tempfile.mkdtemp(prefix="address-points-test-")
    if str(HERE) not in sys.path:
        sys.path.insert(0, str(HERE))
    for name in ("common", "step_extra", "step_nad"):
        sys.modules.pop(name, None)
    with mock.patch.dict(os.environ, BEAMLINE_ADDR_STATE="pa", BEAMLINE_ADDR_DATA=TMP):
        os.environ.pop("BEAMLINE_ADDR_INPUTS", None)
        common = importlib.import_module("common")
        step_extra = importlib.import_module("step_extra")
        step_nad = importlib.import_module("step_nad")


def tearDownModule():
    shutil.rmtree(TMP, ignore_errors=True)


class Server:
    """Stand-in for urllib.request.urlopen. layers: {part of the request that names the layer or the county:
    its number of rows}. Changes to the normal answers, by the same names: listed (the id list it gives),
    outside (how many of a county's rows its own box does not list), counted (the count it gives for a
    county), page_limit (the most rows one page gets), down (every request fails)."""

    def __init__(self, layers, listed=None, outside=None, counted=None, page_limit=None, down=()):
        self.layers, self.listed, self.outside = layers, listed or {}, outside or {}
        self.counted, self.page_limit, self.down = {**layers, **(counted or {})}, page_limit or {}, down
        self.pages = []  # the name of each page asked for
        self.lists = []  # the name of each id list asked for
        # every layer has ids of its own, so that a page of ids names its layer
        self.ids = {name: [1_000_000 * k + i for i in range(n)] for k, (name, n) in enumerate(layers.items(), 1)}

    def __call__(self, req, timeout=None):
        q = {k: v[0] for k, v in urllib.parse.parse_qs(req.data.decode()).items()}
        return io.BytesIO(json.dumps(self.answer(req.full_url, q)).encode())

    def answer(self, url, q):
        if "outStatistics" in q:
            return {"features": [{"attributes": {"State": "PA", "County": c, "n": n}}
                                 for c, n in self.counted.items()]}
        if "returnIdsOnly" in q:
            county = re.search(r"County='(.*)'", q["where"])
            name = county[1] if county else re.search(r"//(\w+)\.", url)[1]
            ids = self.listed.get(name, self.ids[name])
            self.lists.append(name)
            if q.get("geometry") == name:  # the county's own box, see run_step
                ids = ids and ids[self.outside.get(name, 0):]
        else:
            ids = [int(i) for i in q["objectIds"].split(",")]
            name = list(self.layers)[ids[0] // 1_000_000 - 1]
            self.pages.append(name)
        if name in self.down:
            raise OSError("connection reset (stand-in)")
        if "returnIdsOnly" in q:
            return {"objectIds": ids}
        return {"features": [{"attributes": {"OBJECTID": i, "Num": 1, "Street": "Made-up", "County": name},
                              "geometry": {"x": -80.0, "y": 41.0}} for i in ids[:self.page_limit.get(name)]]}


class PointSteps(unittest.TestCase):

    def setUp(self):
        for d in (common.DL, common.WORK, common.METRICS, common.REPORTS):
            shutil.rmtree(d, ignore_errors=True)
            d.mkdir(parents=True)

    def run_step(self, module, server):
        """The step's main() with --force. The box of a county is its name: only the server reads it."""
        with mock.patch.object(module.urllib.request, "urlopen", server), \
                mock.patch.object(module.time, "sleep", lambda s: None), \
                mock.patch.object(step_extra, "sources_for", lambda state: SOURCES), \
                mock.patch.object(step_nad, "county_envelopes", lambda: {c: c for c in server.layers}), \
                mock.patch.object(sys, "argv", ["step", "--force"]), contextlib.redirect_stdout(io.StringIO()):
            module.main()

    def files(self):
        """{path: bytes} of the data folder, without the side files of a download."""
        return {p.relative_to(TMP).as_posix(): p.read_bytes() for p in sorted(Path(TMP).rglob("*"))
                if p.is_file() and p.suffix not in (".part", ".new")}

    def side_files(self):
        return [p.name for p in Path(TMP).rglob("*") if p.suffix in (".part", ".new")]

    def refused(self, module, server, said):
        """The step stops with this message and every file of the run before is as it was."""
        before = self.files()
        with self.assertRaises(SystemExit) as cm:
            self.run_step(module, server)
        self.assertRegex(str(cm.exception.code), said)
        self.assertEqual(before, self.files())

    def rows(self, table, column):
        """{value of the column: rows} of the step's work table."""
        with contextlib.closing(sqlite3.connect(common.WORK / f"{table}_pa.sqlite")) as con:
            return dict(con.execute(f"SELECT {column}, count(*) FROM {table} GROUP BY 1"))


class ExtraStep(PointSteps):

    def setUp(self):
        super().setUp()
        self.run_step(step_extra, Server({"first": 30, "second": 40}))

    def test_a_whole_fetch_replaces_the_old_one(self):
        self.run_step(step_extra, Server({"first": 2500, "second": 41}))
        self.assertEqual({"first": 2500, "second": 41}, self.rows("extra", "source"))
        for tag, n in (("first", 2500), ("second", 41)):
            self.assertEqual(n, len((common.DL / f"extra_{tag}.jsonl").read_text().splitlines()))
        self.assertEqual([], self.side_files())

    def test_a_source_that_lists_no_rows_stops_the_step(self):
        for ids in ([], None):
            with self.subTest(ids=ids):
                self.refused(step_extra, Server({"first": 31, "second": 41}, listed={"second": ids}),
                             "^second: .*lists no rows")

    def test_a_lower_page_limit_stops_the_step(self):
        self.refused(step_extra, Server({"first": 31, "second": 4000}, page_limit={"second": 1000}),
                     "^second: .*2000 of 4000 rows")

    def test_one_row_in_a_hundred_may_be_missing(self):
        """A layer can be edited between its id list and its pages."""
        self.run_step(step_extra, Server({"first": 200, "second": 40}, page_limit={"first": 198}))
        self.assertEqual({"first": 198, "second": 40}, self.rows("extra", "source"))
        self.refused(step_extra, Server({"first": 200, "second": 40}, page_limit={"first": 197}),
                     "^first: .*197 of 200 rows")

    def test_a_server_that_does_not_answer_leaves_the_old_files(self):
        before = self.files()
        with self.assertRaises(RuntimeError):
            self.run_step(step_extra, Server({"first": 31, "second": 41}, down=["second"]))
        self.assertEqual(before, self.files())


class NadStep(PointSteps):

    def setUp(self):
        super().setUp()
        self.run_step(step_nad, Server({"Adams": 300, "Berks": 400}))

    def test_a_whole_fetch_replaces_the_old_one(self):
        server = Server({"Adams": 2500, "Berks": 400})
        self.run_step(step_nad, server)
        self.assertEqual({"Adams": 2500, "Berks": 400}, self.rows("nad", "County"))
        self.assertEqual({"Adams"}, set(server.pages))  # Berks is there with the right number of rows
        self.assertEqual({"Adams": 2500, "Berks": 400},
                         json.loads((common.REPORTS / "nad_pa_county_counts.json").read_text()))
        self.assertEqual([], self.side_files())

    def test_no_county_stops_the_step(self):
        self.refused(step_nad, Server({}), "^Pennsylvania: .*lists no rows")

    def test_a_lower_page_limit_stops_the_step(self):
        self.refused(step_nad, Server({"Adams": 4000, "Berks": 400}, page_limit={"Adams": 1000}),
                     "^Adams: .*2000 of 4000 rows")

    def test_a_county_that_lists_fewer_rows_than_counted_stops_the_step(self):
        """Also a small one, whose rows are under one in a hundred of the state's."""
        for ids in ([], None, list(range(2_000_000, 2_000_060))):
            with self.subTest(ids=ids and len(ids)):
                self.refused(step_nad, Server({"Adams": 10500, "Berks": 100}, listed={"Berks": ids}),
                             f"^Berks: .*only {len(ids or [])} of 100 rows")

    def test_more_rows_listed_than_counted_must_arrive_too(self):
        self.refused(step_nad, Server({"Adams": 4000, "Berks": 400}, counted={"Adams": 1500},
                                      page_limit={"Adams": 1000}), "^Adams: .*2000 of 4000 rows")

    def test_rows_outside_their_countys_box_are_fetched_too(self):
        """The service counts with the state's box: a row far from the county it names is counted, and the
        county's own box does not list it."""
        server = Server({"Adams": 301, "Berks": 401, "Stray": 2}, outside={"Adams": 1, "Stray": 2})
        self.run_step(step_nad, server)
        self.assertEqual({"Adams": 301, "Berks": 401, "Stray": 2}, self.rows("nad", "County"))
        self.assertEqual(["Berks", "Adams", "Adams", "Stray", "Stray"], server.lists)  # asked again only if short

    def test_a_stopped_fetch_goes_on_where_it_stopped(self):
        layers = {"Adams": 301, "Berks": 401}
        before = self.files()
        with self.assertRaises(RuntimeError):
            self.run_step(step_nad, Server(layers, down=["Adams"]))  # the larger county comes first
        self.assertEqual(before, self.files())
        server = Server(layers)
        self.run_step(step_nad, server)
        self.assertEqual(["Adams"], server.pages)
        self.assertEqual(layers, self.rows("nad", "County"))

    def test_a_county_that_is_no_longer_counted_stays_out(self):
        """A stopped run left its new file."""
        with self.assertRaises(RuntimeError):
            self.run_step(step_nad, Server({"Adams": 301, "Berks": 400, "Gone": 500}, down=["Adams"]))
        self.assertEqual(["Gone.jsonl.gz.new"], self.side_files())
        self.run_step(step_nad, Server({"Adams": 301, "Berks": 400}))
        self.assertEqual({"Adams": 301, "Berks": 400}, self.rows("nad", "County"))

    def test_an_outdated_new_file_does_not_replace_an_old_one_that_fits(self):
        """A stopped run left a new file of Berks, and the count is the one of the old file again."""
        with self.assertRaises(RuntimeError):
            self.run_step(step_nad, Server({"Adams": 301, "Berks": 450}, down=["Adams"]))
        self.assertEqual(["Berks.jsonl.gz.new"], self.side_files())
        self.run_step(step_nad, Server({"Adams": 300, "Berks": 400}))
        self.assertEqual({"Adams": 300, "Berks": 400}, self.rows("nad", "County"))

    def test_a_table_that_cannot_be_built_leaves_the_old_one(self):
        table = common.WORK / "nad_pa.sqlite"
        before = table.read_bytes()
        with gzip.open(common.DL / "nad_service" / "Adams.jsonl.gz", "wt") as f:
            f.write("not json\n" * 300)
        with self.assertRaises(ValueError):
            self.run_step(step_nad, Server({"Adams": 300, "Berks": 400}))
        self.assertEqual(before, table.read_bytes())


if __name__ == "__main__":
    unittest.main()
