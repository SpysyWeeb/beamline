"""fetch_sources.py: a download takes the place of the file already there only when it is what it should
be. Standard library only and no network: urllib.request.urlopen is a stand-in, the files are made up.

    python3 -m unittest discover -s packbuilder/map/tests -p test_fetch_sources.py
"""
import contextlib
import gzip
import hashlib
import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

MAP_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(MAP_DIR))
import fetch_sources  # noqa: E402

ERROR_PAGE = b"<html><head><title>Request Rejected</title></head></html>"
WATER, RANKS, STATES = "water-polygons-split-3857.zip", "qrank.csv.gz", "tl_2026_us_state.zip"
FOLDERS = {STATES: "census"}


def made_zip(text: bytes) -> bytes:
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_STORED) as z:
        z.writestr("a.txt", text)
    return buf.getvalue()


GOOD = {WATER: made_zip(b"old water " * 100), RANKS: gzip.compress(bytes(range(256)) * 4, mtime=0),
        STATES: made_zip(b"state outlines")}


class Answer(io.BytesIO):
    """Stand-in for an HTTP answer of a server that knows Range requests ("bytes=A-B")."""

    def __init__(self, body: bytes, asked: str | None):
        first, _, last = (asked or "").removeprefix("bytes=").partition("-")
        part = body[int(first or 0):int(last) + 1 if last else None]
        super().__init__(part)
        self.status = 206 if asked else 200
        self.headers = {"Content-Length": str(len(part)), "Last-Modified": "Sun, 29 Nov 2026 00:00:00 GMT"}
        if asked:
            self.headers["Content-Range"] = f"bytes {first}-{last}/{len(body)}"


class FetchSourcesTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.sources = self.root / "sources"
        pinned = {STATES: ("https://example.invalid/" + STATES, hashlib.sha256(GOOD[STATES]).hexdigest(), "", "")}
        files = {n: ("https://example.invalid/" + n, "", "") for n in (WATER, RANKS)}
        for name, value in {"SOURCES": self.sources, "CENSUS": self.root / "census", "PINNED": pinned,
                            "FILES": files}.items():
            p = mock.patch.object(fetch_sources, name, value)
            p.start()
            self.addCleanup(p.stop)
        self.served = dict(GOOD)                                 # what the servers answer
        self.asked = []                                          # the file names asked for
        for name in GOOD:                                        # the good files of an earlier run
            self.path(name).parent.mkdir(exist_ok=True)
            self.path(name).write_bytes(GOOD[name])
        self.record = {n: {"sha256": hashlib.sha256(GOOD[n]).hexdigest()} for n in files}
        (self.sources / "manifest.json").write_text(json.dumps(self.record))

    def path(self, name) -> Path:
        return self.root / FOLDERS.get(name, "sources") / name

    def fetch(self, *args):
        """fetch_sources.py run with these arguments."""
        def urlopen(req, timeout=None):
            name = req.full_url.rsplit("/", 1)[1]
            self.asked.append(name)
            return Answer(self.served[name], req.get_header("Range"))
        with mock.patch.object(fetch_sources.urllib.request, "urlopen", urlopen), \
                mock.patch.object(fetch_sources.time, "sleep", lambda s: None), \
                mock.patch.object(sys, "argv", ["fetch_sources.py", *args]), contextlib.redirect_stdout(io.StringIO()):
            return fetch_sources.main()

    def manifest(self) -> dict:
        return json.loads((self.sources / "manifest.json").read_text())

    def assert_refused(self, name, body, why, *args):
        """The server answers body for name: the run fails and says why, the old file and its record stay."""
        self.served[name] = body
        with self.assertRaises(SystemExit) as cm:
            self.fetch("--only", name, "--force", *args)
        self.assertIn(why, str(cm.exception))
        self.assertIn("the file already there is kept", str(cm.exception))
        self.assertEqual(GOOD[name], self.path(name).read_bytes())
        self.assertEqual([name], [p.name for p in self.path(name).parent.glob(name + "*")])  # no side file is left
        self.assertEqual(self.record, self.manifest())

    def test_a_refresh_of_one_source_leaves_the_census_files_alone(self):
        self.path(STATES).unlink()                               # not even one that is missing is asked for
        self.served[RANKS] = gzip.compress(bytes(range(256)) * 5, mtime=0)
        self.assertEqual(0, self.fetch("--only", RANKS, "--force"))
        self.assertEqual({RANKS}, set(self.asked))
        self.assertEqual(self.served[RANKS], self.path(RANKS).read_bytes())
        self.assertFalse(self.path(STATES).exists())

    def test_a_census_file_with_the_right_checksum_is_never_fetched_again(self):
        self.served[STATES] = ERROR_PAGE
        self.assertEqual(0, self.fetch("--pinned-only", "--force"))
        self.assertEqual([], self.asked)
        self.assertEqual(GOOD[STATES], self.path(STATES).read_bytes())

    def test_a_census_download_with_another_checksum_does_not_replace_the_file_there(self):
        self.path(STATES).write_bytes(b"the file of another year")
        self.served[STATES] = ERROR_PAGE
        with self.assertRaises(SystemExit) as cm:
            self.fetch("--pinned-only")
        self.assertIn("does not match the pinned", str(cm.exception))
        self.assertEqual(b"the file of another year", self.path(STATES).read_bytes())
        self.served[STATES] = GOOD[STATES]                       # nothing of the refused download is resumed
        self.assertEqual(0, self.fetch("--pinned-only"))
        self.assertEqual(GOOD[STATES], self.path(STATES).read_bytes())

    def test_an_error_page_does_not_replace_a_good_file(self):
        self.assert_refused(WATER, ERROR_PAGE, "not a zip file")
        self.assert_refused(RANKS, ERROR_PAGE, "damaged gzip file")

    def test_a_damaged_file_does_not_replace_a_good_one(self):
        whole = made_zip(b"new water " * 100)
        self.assert_refused(WATER, whole.replace(b"new water", b"nEw water", 1), "damaged zip file")
        self.assert_refused(RANKS, GOOD[RANKS][:-20], "damaged gzip file")

    def test_a_much_smaller_file_does_not_replace_a_good_one(self):
        self.assert_refused(WATER, made_zip(b"new water " * 50), "under 80 % of the")
        self.assert_refused(RANKS, gzip.compress(b"", mtime=0), "empty gzip file")

    def test_a_large_file_fetched_in_parts_is_checked_too(self):
        self.assert_refused(WATER, bytes(64 * 1024 * 1024), "not a zip file", "--segments", "2")

    def test_a_good_newer_file_replaces_the_old_one(self):
        self.served[WATER] = made_zip(b"new water " * 90)
        self.assertEqual(0, self.fetch("--only", WATER, "--force"))
        self.assertEqual(self.served[WATER], self.path(WATER).read_bytes())
        self.assertEqual(hashlib.sha256(self.served[WATER]).hexdigest(), self.manifest()[WATER]["sha256"])


if __name__ == "__main__":
    unittest.main()
